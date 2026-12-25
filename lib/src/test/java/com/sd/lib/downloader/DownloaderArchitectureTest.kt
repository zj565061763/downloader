package com.sd.lib.downloader

import android.content.ContextWrapper
import com.sd.lib.downloader.exception.DownloadException
import com.sd.lib.downloader.exception.DownloadExceptionCancellation
import com.sd.lib.downloader.exception.DownloadExceptionEmptyFile
import com.sd.lib.downloader.exception.DownloadExceptionHttp
import com.sd.lib.downloader.exception.DownloadExceptionIllegalFileName
import com.sd.lib.downloader.exception.DownloadExceptionIllegalUrl
import com.sd.lib.downloader.exception.DownloadExceptionTempFileNotFound
import com.sd.lib.downloader.internal.DownloadEventHub
import com.sd.lib.downloader.internal.DownloadLogger
import com.sd.lib.downloader.transport.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DownloaderArchitectureTest {
  @get:Rule
  val tempFolder = TemporaryFolder()

  @Test
  fun `different dirnames isolate tasks files and events for identical url`() {
    runBlocking {
      val root = tempFolder.newFolder("root")
      withTestRuntime({
        setDirectory { root }
        setTransport { request, block ->
          delay(30L)
          val payload = "payload:${request.url}".toByteArray()
          block(FakeHttpResponse(200, payload))
        }
      }) { runtime ->
        val apkDownloader = runtime.dirname("apk")
        val cacheDownloader = runtime.dirname("cache")
        val apkEvents = CopyOnWriteArrayList<DownloadInfo>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
          apkDownloader.downloadInfoFlow().collect { info -> apkEvents.add(info) }
        }

        val sameUrl = "https://cdn.example.com/shared.apk?token=1.2"
        val deferredApk = async { apkDownloader.await(DownloadRequest(sameUrl)) }
        val deferredCache = async { cacheDownloader.await(DownloadRequest(sameUrl)) }

        val apkFile = deferredApk.await().getOrThrow()
        val cacheFile = deferredCache.await().getOrThrow()
        collector.cancelAndJoin()

        assertNotEquals(apkFile.absolutePath, cacheFile.absolutePath)
        assertEquals(apkFile, apkDownloader.getDownloadFile(sameUrl))
        assertEquals(cacheFile, cacheDownloader.getDownloadFile(sameUrl))

        val successEvents = apkEvents.filterIsInstance<DownloadInfo.Success>()
        assertEquals(1, successEvents.size)
        assertEquals(apkFile, successEvents.single().file)
      }
    }
  }

  @Test
  fun `cancel followed immediately by await does not leak old cancellation to new caller`() {
    runBlocking {
      val attemptCounter = AtomicInteger(0)
      val firstStarted = CompletableDeferred<Unit>()
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setTransport { _, block ->
          val attempt = attemptCounter.incrementAndGet()
          if (attempt == 1) {
            firstStarted.complete(Unit)
            try {
              delay(10_000L)
            } finally {
              // 模拟旧任务被取消后的慢速收尾
              Thread.sleep(40L)
            }
          }
          block(FakeHttpResponse(200, "attempt-$attempt".toByteArray()))
        }
      }) { runtime ->
        val downloader = runtime.dirname("apk")
        val url = "https://example.com/update.apk"

        val firstCall = async { downloader.await(DownloadRequest(url)) }
        firstStarted.await()

        downloader.cancel(url)
        assertFalse(downloader.hasTask(url))

        val secondResult = downloader.await(DownloadRequest(url))
        val firstResult = firstCall.await()

        assertTrue(firstResult.exceptionOrNull() is DownloadExceptionCancellation)
        assertTrue(secondResult.isSuccess)
        assertEquals("attempt-2", secondResult.getOrThrow().readText())
      }
    }
  }

  @Test
  fun `Initialized always precedes Success even on instant local cache hits`() {
    runBlocking {
      val root = tempFolder.newFolder("root")
      withTestRuntime({
        setDirectory { root }
        setTransport { _, block ->
          block(FakeHttpResponse(200, "cached".toByteArray()))
        }
      }) { runtime ->
        val downloader = runtime.dirname("order")
        val url = "https://example.com/fast.json"
        downloader.await(DownloadRequest(url)).getOrThrow()

        // 连续触发 50 次本地缓存瞬时命中，验证事件序列始终严格满足 Initialized -> Success
        repeat(50) {
          val eventsDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            downloader.downloadInfoFlow().take(2).toList()
          }
          downloader.await(DownloadRequest(url)).getOrThrow()
          val events = eventsDeferred.await()

          assertEquals(2, events.size)
          assertTrue(events[0] is DownloadInfo.Initialized)
          assertTrue(events[1] is DownloadInfo.Success)
        }
      }
    }
  }

  @Test
  fun `custom HttpTransport automatically inherits Range and If-Range breakpoint resume`() {
    runBlocking {
      val fullBytes = "0123456789ABCDEF".toByteArray()
      val etag = "\"etag-1\""
      val callIndex = AtomicInteger(0)
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setTransport { request, block ->
          if (callIndex.incrementAndGet() == 1) {
            // 第一次传输写出前 6 个字节后中途断流失败
            val truncatedStream = object : InputStream() {
              private var _pos = 0
              override fun read(): Int {
                if (_pos >= 6) throw java.io.IOException("Network dropped")
                return fullBytes[_pos++].toInt() and 0xff
              }
            }
            block(
              FakeHttpResponse(
                200,
                mapOf("ETag" to etag, "Content-Length" to fullBytes.size.toString()),
                truncatedStream,
              )
            )
          } else {
            // 第二次应自动收到库内注入的 Range 与 If-Range 请求头并完成 206 续传
            assertEquals("bytes=6-", request.headers["Range"])
            assertEquals(etag, request.headers["If-Range"])
            val remaining = fullBytes.copyOfRange(6, fullBytes.size)
            block(
              FakeHttpResponse(
                206,
                remaining,
                mapOf(
                  "ETag" to etag,
                  "Content-Range" to "bytes 6-${fullBytes.lastIndex}/${fullBytes.size}",
                  "Content-Length" to remaining.size.toString(),
                ),
              )
            )
          }
        }
      }) { runtime ->
        val downloader = runtime.dirname("custom-transport")
        val req = DownloadRequest(
          url = "https://example.com/bundle.pak",
          preferBreakpoint = true,
        )

        val firstAttempt = downloader.await(req)
        assertTrue(firstAttempt.isFailure)

        val secondAttempt = downloader.await(req)
        assertTrue(secondAttempt.isSuccess)
        assertEquals("0123456789ABCDEF", secondAttempt.getOrThrow().readText())
      }
    }
  }

  @Test
  fun `existing file is reused by default and replaced when overwrite is true`() {
    runBlocking {
      val transportCalls = AtomicInteger(0)
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setTransport { _, block ->
          val call = transportCalls.incrementAndGet()
          block(FakeHttpResponse(200, "version-$call".toByteArray()))
        }
      }) { runtime ->
        val downloader = runtime.dirname("files")
        val url = "https://example.com/config.json"

        val first = downloader.await(DownloadRequest(url)).getOrThrow()
        assertEquals("version-1", first.readText())
        assertEquals(1, transportCalls.get())

        val cached = downloader.await(DownloadRequest(url)).getOrThrow()
        assertEquals("version-1", cached.readText())
        assertEquals(1, transportCalls.get())

        val overwritten = downloader.await(DownloadRequest(url = url, overwrite = true)).getOrThrow()
        assertEquals("version-2", overwritten.readText())
        assertEquals(2, transportCalls.get())
      }
    }
  }

  @Test
  fun `maxConcurrentTasks limits parallelism across multiple dirnames within a runtime`() {
    runBlocking {
      val currentActive = AtomicInteger(0)
      val maxObserved = AtomicInteger(0)
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setMaxConcurrentTasks(2)
        setTransport { _, block ->
          val active = currentActive.incrementAndGet()
          maxObserved.updateAndGet { prev -> maxOf(prev, active) }
          try {
            delay(50L)
            block(FakeHttpResponse(200, "ok".toByteArray()))
          } finally {
            currentActive.decrementAndGet()
          }
        }
      }) { runtime ->
        val d1 = runtime.dirname("dir1")
        val d2 = runtime.dirname("dir2")

        val jobs = (1..6).map { index ->
          val target = if (index % 2 == 0) d1 else d2
          async { target.await(DownloadRequest("https://example.com/file-$index.bin")) }
        }
        jobs.forEach { assertTrue(it.await().isSuccess) }
        assertEquals(2, maxObserved.get())
      }
    }
  }

  @Test
  fun `cancelOnCoroutineCancellation controls whether background download survives caller cancellation`() {
    runBlocking {
      val surviveUrl = "https://example.com/movie-survive.mp4"
      val linkedCancelUrl = "https://example.com/movie-linked-cancel.mp4"
      val surviveStarted = CompletableDeferred<Unit>()
      val releaseSurvive = CompletableDeferred<Unit>()
      val linkedStarted = CompletableDeferred<Unit>()
      val linkedExited = CompletableDeferred<Unit>()
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setTransport { request, block ->
          if (request.url == surviveUrl) {
            surviveStarted.complete(Unit)
            releaseSurvive.await()
            block(FakeHttpResponse(200, "done".toByteArray()))
          } else {
            try {
              linkedStarted.complete(Unit)
              awaitCancellation()
            } finally {
              linkedExited.complete(Unit)
            }
          }
        }
      }) { runtime ->
        val downloader = runtime.dirname("bg")

        // cancelOnCoroutineCancellation = false 时，调用协程取消不影响后台任务继续完成
        val surviveCaller = launch {
          downloader.await(DownloadRequest(surviveUrl), false)
        }
        surviveStarted.await()
        surviveCaller.cancelAndJoin()

        assertTrue(downloader.hasTask(surviveUrl))
        releaseSurvive.complete(Unit)
        val joinedFile = downloader.await(DownloadRequest(surviveUrl)).getOrThrow()
        assertEquals("done", joinedFile.readText())

        // cancelOnCoroutineCancellation = true 时，调用协程取消联动取消下载任务且不落盘目标文件
        val linkedEvents = CopyOnWriteArrayList<DownloadInfo>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
          downloader.downloadInfoFlowOf(linkedCancelUrl).collect { linkedEvents.add(it) }
        }
        val linkedCaller = launch {
          downloader.await(DownloadRequest(linkedCancelUrl), true)
        }
        linkedStarted.await()
        linkedCaller.cancelAndJoin()
        linkedExited.await()
        yield()
        collector.cancelAndJoin()

        assertFalse(downloader.hasTask(linkedCancelUrl))
        assertEquals(
          listOf(DownloadInfo.Initialized(linkedCancelUrl), DownloadInfo.Cancelled(linkedCancelUrl)),
          linkedEvents,
        )
        assertNull(downloader.getDownloadFile(linkedCancelUrl))
      }
    }
  }

  @Test
  fun `await in already cancelled coroutine throws CancellationException without starting task or emitting events`() {
    runBlocking {
      val transportCalled = AtomicInteger(0)
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setTransport { _, block ->
          transportCalled.incrementAndGet()
          block(FakeHttpResponse(200, "unexpected".toByteArray()))
        }
      }) { runtime ->
        val downloader = runtime.dirname("pre-cancelled")
        val events = CopyOnWriteArrayList<DownloadInfo>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
          downloader.downloadInfoFlow().collect { events.add(it) }
        }

        val url = "https://example.com/orphan.bin"
        for (testUrl in listOf(url, "   ")) {
          var threwCancellation = false
          launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            try {
              downloader.await(DownloadRequest(testUrl))
            } catch (_: CancellationException) {
              threwCancellation = true
            }
          }.join()
          assertTrue("Expected CancellationException for '$testUrl'", threwCancellation)
        }

        collector.cancelAndJoin()
        assertFalse(downloader.hasTask(url))
        assertEquals(0, transportCalled.get())
        assertTrue(events.isEmpty())
      }
    }
  }

  @Test
  fun `custom HttpTransport rejects illegal urls uniformly without touching directory or transport`() {
    runBlocking {
      val transportCalled = AtomicInteger(0)
      val dirCalled = AtomicInteger(0)
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory {
          dirCalled.incrementAndGet()
          root
        }
        setTransport { _, block ->
          transportCalled.incrementAndGet()
          block(FakeHttpResponse(200, "unexpected".toByteArray()))
        }
      }) { runtime ->
        val downloader = runtime.dirname("validation")

        for (badUrl in listOf("   ", "cdn.example.com/app.apk", "ftp://example.com/app.apk")) {
          val failure = downloader.await(DownloadRequest(badUrl)).exceptionOrNull()
          assertTrue("Expected DownloadExceptionIllegalUrl for '$badUrl'", failure is DownloadExceptionIllegalUrl)
        }

        assertEquals(0, transportCalled.get())
        assertEquals(0, dirCalled.get())
      }
    }
  }

  @Test
  fun `commit failure after claiming termination completes with Error and cleans up active slot`() {
    runBlocking {
      val root = tempFolder.newFolder("root")
      val shouldDeleteTempBeforeCommit = AtomicInteger(1)

      withTestRuntime({
        setDirectory { root }
        setTransport { _, block ->
          block(FakeHttpResponse(200, "payload".toByteArray()))
          if (shouldDeleteTempBeforeCommit.getAndDecrement() > 0) {
            root.resolve("commit-fail").listFiles()?.forEach { it.delete() }
          }
        }
      }) { runtime ->
        val downloader = runtime.dirname("commit-fail")
        val url = "https://example.com/app.apk"
        val events = CopyOnWriteArrayList<DownloadInfo>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
          downloader.downloadInfoFlowOf(url).collect { events.add(it) }
        }

        val failedResult = withTimeout(2_000L) {
          downloader.await(DownloadRequest(url))
        }
        assertTrue(failedResult.exceptionOrNull() is DownloadExceptionTempFileNotFound)
        assertFalse(downloader.hasTask(url))
        assertTrue(events.last() is DownloadInfo.Error)

        val retryFile = withTimeout(2_000L) {
          downloader.await(DownloadRequest(url)).getOrThrow()
        }
        collector.cancelAndJoin()
        assertEquals("payload", retryFile.readText())
      }
    }
  }

  @Test
  fun `downloadInfoFlowOf replays current active snapshot on late subscription and filters other urls`() {
    runBlocking {
      val targetTransferEntered = CompletableDeferred<Unit>()
      val releaseTarget = CompletableDeferred<Unit>()
      val root = tempFolder.newFolder("root")
      val targetUrl = "https://example.com/target.bin"
      val otherUrl = "https://example.com/other.bin"

      withTestRuntime({
        setDirectory { root }
        setTransport { request, block ->
          if (request.url == targetUrl) {
            targetTransferEntered.complete(Unit)
            releaseTarget.await()
          }
          block(FakeHttpResponse(200, "ok:${request.url}".toByteArray()))
        }
      }) { runtime ->
        val downloader = runtime.dirname("flow-of")
        val targetDeferred = async { downloader.await(DownloadRequest(targetUrl)) }
        targetTransferEntered.await()

        val collected = CopyOnWriteArrayList<DownloadInfo>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
          downloader.downloadInfoFlowOf(targetUrl).collect { collected.add(it) }
        }
        assertEquals(1, collected.size)
        assertTrue(collected[0] is DownloadInfo.Initialized)

        downloader.await(DownloadRequest(otherUrl)).getOrThrow()
        assertEquals(1, collected.size)

        releaseTarget.complete(Unit)
        targetDeferred.await().getOrThrow()
        collector.cancelAndJoin()

        assertTrue(collected.all { it.url == targetUrl })
        assertEquals(1, collected.count { it is DownloadInfo.Initialized })
        assertTrue(collected.last() is DownloadInfo.Success)
      }
    }
  }

  @Test
  fun `downloadInfoFlowOf drops stale buffered events older than replayed snapshot without blocking subsequent task`() {
    runBlocking {
      val hub = DownloadEventHub("flow-dedupe", DownloadLogger(false))
      val url = "https://example.com/midway.bin"
      val total = 65_536L
      val p24k = DownloadInfo.Progress(url = url, total = total, current = 24_576L, progress = 37.5f)
      val p32k = DownloadInfo.Progress(url = url, total = total, current = 32_768L, progress = 50f)
      val p40k = DownloadInfo.Progress(url = url, total = total, current = 40_960L, progress = 62.5f)
      val success = DownloadInfo.Success(url, File("done.bin"))
      val nextInit = DownloadInfo.Initialized(url)
      val nextP8k = DownloadInfo.Progress(url = url, total = total, current = 8_192L, progress = 12.5f)

      val collectedDeferred = async(start = CoroutineStart.UNDISPATCHED) {
        hub.flowOf(url) {
          // 模拟订阅槽位已注册、读取当前快照前后台连续推入缓冲区的旧事件
          hub.emit(DownloadInfo.Initialized(url))
          hub.emit(p24k)
          hub.emit(p32k)
          p32k
        }.take(5).toList()
      }

      hub.emit(p40k)
      hub.emit(success)
      hub.emit(nextInit)
      hub.emit(nextP8k)

      assertEquals(listOf(p32k, p40k, success, nextInit, nextP8k), collectedDeferred.await())
    }
  }

  @Test
  fun `cancel followed immediately by deleteTempFiles removes breakpoint temp files after teardown`() {
    runBlocking {
      val firstChunkWritten = CompletableDeferred<Unit>()
      val teardownFinished = CompletableDeferred<Unit>()
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setProgressStrategy(DownloadProgressStrategy.Always)
        setTransport { _, block ->
          val stream = object : InputStream() {
            private val _header = "partial-data".toByteArray()
            private var _pos = 0

            override fun read(): Int {
              if (_pos < _header.size) {
                return _header[_pos++].toInt() and 0xff
              }
              Thread.sleep(2_000L)
              return -1
            }
          }
          try {
            block(
              FakeHttpResponse(
                200,
                mapOf("ETag" to "\"v1\"", "Content-Length" to "1024"),
                stream,
              )
            )
          } finally {
            // 模拟后台 IO 断连与流关闭的异步收尾耗时
            Thread.sleep(50L)
            teardownFinished.complete(Unit)
          }
        }
      }) { runtime ->
        val downloader = runtime.dirname("cleanup")
        val url = "https://example.com/large.apk"
        val progressObserver = launch(start = CoroutineStart.UNDISPATCHED) {
          downloader.downloadInfoFlowOf(url).collect { info ->
            if (info is DownloadInfo.Progress && info.current > 0L) {
              firstChunkWritten.complete(Unit)
            }
          }
        }

        downloader.submit(DownloadRequest(url = url, preferBreakpoint = true))
        firstChunkWritten.await()

        downloader.cancel(url)
        val firstDeleteCount = downloader.downloadDir { deleteTempFiles() }
        val secondDeleteCount = downloader.downloadDir { deleteTempFiles() }
        assertEquals(1, firstDeleteCount)
        assertEquals(0, secondDeleteCount)

        teardownFinished.await()
        // 等待 finally 中的延迟清理执行完毕
        withTimeout(2_000L) {
          while (!root.resolve("cleanup").list().isNullOrEmpty()) {
            delay(10L)
          }
        }
        progressObserver.cancelAndJoin()
        assertTrue(root.resolve("cleanup").list().isNullOrEmpty())
      }
    }
  }

  @Test
  fun `concurrent progress and cancel never emit Progress after Cancelled`() {
    runBlocking {
      val root = tempFolder.newFolder("root")
      withTestRuntime({
        setDirectory { root }
        setProgressStrategy(DownloadProgressStrategy.Always)
        setTransport { _, block ->
          val totalBytes = 64 * 1024
          val stream = object : InputStream() {
            private var _remaining = totalBytes

            override fun read(b: ByteArray, off: Int, len: Int): Int {
              if (_remaining <= 0) return -1
              val step = minOf(64, len, _remaining)
              _remaining -= step
              Thread.yield()
              return step
            }

            override fun read(): Int {
              if (_remaining <= 0) return -1
              _remaining--
              return 1
            }
          }
          block(
            FakeHttpResponse(
              200,
              mapOf("Content-Length" to totalBytes.toString()),
              stream,
            )
          )
        }
      }) { runtime ->
        val downloader = runtime.dirname("strict-order")
        repeat(30) { round ->
          val url = "https://example.com/stream-$round.bin"
          val events = CopyOnWriteArrayList<DownloadInfo>()
          val firstProgress = CompletableDeferred<Unit>()
          val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            downloader.downloadInfoFlowOf(url).collect { info ->
              events.add(info)
              if (info is DownloadInfo.Progress) {
                firstProgress.complete(Unit)
              }
            }
          }

          downloader.submit(DownloadRequest(url))
          withTimeout(2_000L) { firstProgress.await() }
          downloader.cancel(url)
          delay(15L)
          collector.cancelAndJoin()

          assertTrue(events.first() is DownloadInfo.Initialized)
          val cancelledIndex = events.indexOfFirst { it is DownloadInfo.Cancelled }
          assertTrue(cancelledIndex > 0)
          assertEquals(events.lastIndex, cancelledIndex)
        }
      }
    }
  }

  @Test
  fun `cancel right after transfer finishes cleans up non-breakpoint temp file before commit`() {
    runBlocking {
      val root = tempFolder.newFolder("root")
      val url = "https://example.com/non-breakpoint.apk"
      lateinit var downloader: Downloader

      withTestRuntime({
        setDirectory { root }
        setTransport { _, block ->
          block(FakeHttpResponse(200, "full-payload".toByteArray()))
          // 模拟传输与刷盘刚结束、即将进入提交阶段时外部触发取消
          downloader.cancel(url)
        }
      }) { runtime ->
        downloader = runtime.dirname("cancel-before-commit")
        val result = downloader.await(DownloadRequest(url = url, preferBreakpoint = false))

        assertTrue(result.exceptionOrNull() is DownloadExceptionCancellation)
        withTimeout(2_000L) {
          while (!root.resolve("cancel-before-commit").list().isNullOrEmpty()) {
            delay(10L)
          }
        }
        assertTrue(root.resolve("cancel-before-commit").list().isNullOrEmpty())
      }
    }
  }

  @Test
  fun `cancel while waiting for directory lock before commit cancels task and preserves existing file`() {
    runBlocking {
      withTimeout(5_000L) {
        val root = tempFolder.newFolder("root")
        val url = "https://example.com/lock-wait.apk"
        val readyForLock = CompletableDeferred<Unit>()
        val lockAcquired = CompletableDeferred<Unit>()
        val transferExiting = CompletableDeferred<Unit>()
        val releaseDirLock = CountDownLatch(1)
        val shouldBlockCommit = AtomicBoolean(false)

        withTestRuntime({
          setDirectory { root }
          setTransport { _, block ->
            val payload = if (shouldBlockCommit.get()) "new-overwritten" else "old-preserved"
            block(FakeHttpResponse(200, payload.toByteArray()))
            if (shouldBlockCommit.get()) {
              readyForLock.complete(Unit)
              lockAcquired.await()
              transferExiting.complete(Unit)
            }
          }
        }) { runtime ->
          val downloader = runtime.dirname("lock-cancel")
          val initialFile = downloader.await(DownloadRequest(url)).getOrThrow()
          assertEquals("old-preserved", initialFile.readText())

          shouldBlockCommit.set(true)
          val overwriteCall = async {
            downloader.await(DownloadRequest(url = url, overwrite = true, preferBreakpoint = false))
          }
          readyForLock.await()

          val lockHolder = launch(Dispatchers.IO) {
            downloader.downloadDir {
              lockAcquired.complete(Unit)
              releaseDirLock.await(5, TimeUnit.SECONDS)
            }
          }

          transferExiting.await()
          // 让下载协程从 transfer 返回并进入 store.withLock 等待目录锁
          delay(30L)

          downloader.cancel(url)
          assertFalse(downloader.hasTask(url))

          releaseDirLock.countDown()
          lockHolder.join()

          val result = overwriteCall.await()
          assertTrue(result.exceptionOrNull() is DownloadExceptionCancellation)
          withTimeout(2_000L) {
            while (root.resolve("lock-cancel").list().orEmpty().size != 1) {
              delay(10L)
            }
          }
          assertEquals("old-preserved", initialFile.readText())
        }
      }
    }
  }

  @Test
  fun `DownloadException getDesc avoids runtime class simpleName to stay readable under R8`() {
    val context = ContextWrapper(null)
    val wrappedIo = DownloadException(cause = IOException("No space left on device"))
    assertEquals("java.io.IOException: No space left on device", wrappedIo.getDesc(context))

    val unmappedHttpIo = DownloadExceptionHttp(cause = EOFException("peer closed"))
    assertEquals("java.io.EOFException: peer closed", unmappedHttpIo.getDesc(context))

    val bare = DownloadException()
    assertEquals("DownloadException", bare.getDesc(context))
  }

  @Test
  fun `custom fileName commits directly to named file, reuses cache across urls, and supports dir listing and predicate cleanup`() {
    runBlocking {
      val transportCalls = AtomicInteger(0)
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setTransport { request, block ->
          val call = transportCalls.incrementAndGet()
          block(FakeHttpResponse(200, "video-$call:${request.url}".toByteArray()))
        }
      }) { runtime ->
        val downloader = runtime.dirname("mp4")
        val events = CopyOnWriteArrayList<DownloadInfo>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
          downloader.downloadInfoFlow().collect { info -> events.add(info) }
        }

        val urlHost1Seg2 = "http://192.168.100.196:1949/file/20261224/E002_100_2.mp4"
        val urlHost1Seg1 = "http://192.168.100.196:1949/file/20261224/E002_100_1.mp4"
        val urlHost2Seg1 = "http://192.168.100.200:1949/file/20261224/E002_100_1.mp4"

        val seg2File = downloader.await(
          DownloadRequest(
            url = urlHost1Seg2,
            fileName = "E002_100_2.mp4",
          )
        ).getOrThrow()
        val seg1File = downloader.await(
          DownloadRequest(
            url = urlHost1Seg1,
            fileName = "E002_100_1.mp4",
          )
        ).getOrThrow()

        assertEquals("E002_100_2.mp4", seg2File.name)
        assertEquals("E002_100_1.mp4", seg1File.name)
        assertEquals(2, transportCalls.get())

        // 切换小站 IP 后 URL 变化，但相同 fileName 在 overwrite = false 下直接复用已缓存的目标文件
        val reusedFromNewHost = downloader.await(
          DownloadRequest(
            url = urlHost2Seg1,
            fileName = "E002_100_1.mp4",
          )
        ).getOrThrow()
        assertEquals(seg1File, reusedFromNewHost)
        assertEquals("video-2:$urlHost1Seg1", reusedFromNewHost.readText())
        assertEquals(2, transportCalls.get())

        // 开启 overwrite = true 时重新下载并原子替换同名目标文件
        val overwritten = downloader.await(
          DownloadRequest(
            url = urlHost2Seg1,
            fileName = "E002_100_1.mp4",
            overwrite = true,
          )
        ).getOrThrow()
        assertEquals(seg1File, overwritten)
        assertEquals("video-3:$urlHost2Seg1", overwritten.readText())
        assertEquals(3, transportCalls.get())

        collector.cancelAndJoin()
        val successFiles = events.filterIsInstance<DownloadInfo.Success>().map { it.file.name }
        assertTrue(successFiles.all { it == "E002_100_1.mp4" || it == "E002_100_2.mp4" })

        // 验证目录枚举无 MD5 孤儿文件或临时文件残留，支持前缀排序查找与谓词删除
        val firstSegment = downloader.downloadDir {
          val allNames = getDownloadFiles().map { it.name }.sorted()
          assertEquals(listOf("E002_100_1.mp4", "E002_100_2.mp4"), allNames)
          getDownloadFiles()
            .filter { it.name.startsWith("E002_100_") && it.name.endsWith(".mp4") }
            .minByOrNull { it.name }
        }
        assertEquals(seg1File, firstSegment)

        val deletedCount = downloader.downloadDir {
          deleteDownloadFiles { file -> file.name != "E002_100_1.mp4" }
        }
        assertEquals(1, deletedCount)
        assertEquals(listOf("E002_100_1.mp4"), downloader.downloadDir { getDownloadFiles().map { it.name } })
      }
    }
  }

  @Test
  fun `concurrent downloads from different urls to same fileName keep first committed file when overwrite is false`() {
    runBlocking {
      val bothEnteredTransport = AtomicInteger(0)
      val bothReady = CompletableDeferred<Unit>()
      val releaseSecond = CompletableDeferred<Unit>()
      val root = tempFolder.newFolder("root")
      val url1 = "http://192.168.100.196:1949/file/segment.mp4"
      val url2 = "http://192.168.100.200:1949/file/segment.mp4"

      withTestRuntime({
        setDirectory { root }
        setTransport { request, block ->
          if (bothEnteredTransport.incrementAndGet() == 2) {
            bothReady.complete(Unit)
          }
          bothReady.await()
          if (request.url == url2) {
            releaseSecond.await()
            block(FakeHttpResponse(200, "second-should-not-overwrite".toByteArray()))
          } else {
            block(FakeHttpResponse(200, "first-committed".toByteArray()))
          }
        }
      }) { runtime ->
        val downloader = runtime.dirname("concurrent-same-name")
        val firstDeferred = async {
          downloader.await(DownloadRequest(url = url1, fileName = "segment.mp4", overwrite = false))
        }
        val secondDeferred = async {
          downloader.await(DownloadRequest(url = url2, fileName = "segment.mp4", overwrite = false))
        }

        val firstFile = firstDeferred.await().getOrThrow()
        assertEquals("first-committed", firstFile.readText())

        releaseSecond.complete(Unit)
        val secondFile = secondDeferred.await().getOrThrow()
        assertEquals(firstFile, secondFile)
        assertEquals("first-committed", secondFile.readText())
        assertEquals(listOf("segment.mp4"), root.resolve("concurrent-same-name").list()?.toList())
      }
    }
  }

  @Test
  fun `illegal custom fileName fails with DownloadExceptionIllegalFileName without touching directory or transport`() {
    runBlocking {
      val transportCalled = AtomicInteger(0)
      val dirCalled = AtomicInteger(0)
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory {
          dirCalled.incrementAndGet()
          root
        }
        setTransport { _, block ->
          transportCalled.incrementAndGet()
          block(FakeHttpResponse(200, "unexpected".toByteArray()))
        }
      }) { runtime ->
        val downloader = runtime.dirname("illegal-filename")
        val url = "https://example.com/video.mp4"
        val illegalFileNames = listOf(
          "",
          "   ",
          ".",
          "..",
          "../video.mp4",
          "sub/video.mp4",
          "sub\\video.mp4",
          "video?token=1.mp4",
          "video:1.mp4",
          "video\n.mp4",
          "video.temp",
          "video.TEMP",
        )

        for (badName in illegalFileNames) {
          val eventsDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            downloader.downloadInfoFlowOf(url).take(2).toList()
          }
          val failure = downloader.await(
            DownloadRequest(
              url = url,
              fileName = badName,
            )
          ).exceptionOrNull()
          val events = eventsDeferred.await()

          assertTrue("Expected DownloadExceptionIllegalFileName for '$badName', got $failure", failure is DownloadExceptionIllegalFileName)
          assertEquals(2, events.size)
          assertTrue(events[0] is DownloadInfo.Initialized)
          assertTrue(events[1] is DownloadInfo.Error)
        }

        assertEquals(0, transportCalled.get())
        assertEquals(0, dirCalled.get())
      }
    }
  }

  @Test
  fun `empty response fails with DownloadExceptionEmptyFile without leaving temp files and stale zero-byte target heals on default download`() {
    runBlocking {
      val transportCalls = AtomicInteger(0)
      val shouldReturnEmpty = AtomicBoolean(true)
      val root = tempFolder.newFolder("root")

      withTestRuntime({
        setDirectory { root }
        setTransport { _, block ->
          transportCalls.incrementAndGet()
          if (shouldReturnEmpty.get()) {
            block(
              FakeHttpResponse(
                200,
                ByteArray(0),
                mapOf("ETag" to "\"empty-v1\"", "Content-Length" to "0"),
              )
            )
          } else {
            block(FakeHttpResponse(200, "valid-video-bytes".toByteArray()))
          }
        }
      }) { runtime ->
        val downloader = runtime.dirname("empty-guard")
        val url = "https://example.com/segment_1.mp4"

        // 1. 服务端返回 0 字节（即使开启 preferBreakpoint = true）时报错并清理无用的 0 字节临时文件与伴随文件
        val emptyFailure = downloader.await(
          DownloadRequest(
            url = url,
            fileName = "segment_1.mp4",
            preferBreakpoint = true,
          )
        ).exceptionOrNull()
        assertTrue(
          "Expected DownloadExceptionEmptyFile, got $emptyFailure",
          emptyFailure is DownloadExceptionEmptyFile,
        )
        assertNull(downloader.downloadDir { getFileByName("segment_1.mp4") })
        assertTrue(root.resolve("empty-guard").list().isNullOrEmpty())

        // 2. 目录中预先残留 0 字节同名目标文件时，默认 overwrite = false 不会误命中空文件，而是重新下载覆盖自愈
        val staleZeroTarget = root.resolve("empty-guard").apply { mkdirs() }.resolve("segment_1.mp4").apply {
          createNewFile()
        }
        assertTrue(staleZeroTarget.isFile && staleZeroTarget.length() == 0L)
        assertNull(downloader.downloadDir { getFileByName("segment_1.mp4") })
        assertTrue(downloader.downloadDir { getDownloadFiles() }.isEmpty())

        shouldReturnEmpty.set(false)
        val healedFile = downloader.await(
          DownloadRequest(
            url = url,
            fileName = "segment_1.mp4",
          )
        ).getOrThrow()
        assertEquals(2, transportCalls.get())
        assertEquals("valid-video-bytes", healedFile.readText())
        assertEquals(healedFile, downloader.downloadDir { getFileByName("segment_1.mp4") })
      }
    }
  }

  @Test
  fun `preferBreakpoint cleans up partial temp file on failure or cancel when response lacks strong ETag`() {
    runBlocking {
      val root = tempFolder.newFolder("root")
      val currentHeaders = AtomicReference<Map<String, String>>(emptyMap())
      val cancelAfterFirstChunk = AtomicBoolean(false)
      val cancelUrl = "https://example.com/unresumable-cancel.bin"
      lateinit var downloader: Downloader

      withTestRuntime({
        setDirectory { root }
        setTransport { _, block ->
          val partialBytes = "partial-without-strong-etag".toByteArray()
          val stream = object : InputStream() {
            private var _pos = 0
            override fun read(): Int {
              if (_pos < partialBytes.size) {
                return partialBytes[_pos++].toInt() and 0xff
              }
              if (cancelAfterFirstChunk.get()) {
                downloader.cancel(cancelUrl)
                Thread.sleep(50L)
                return -1
              }
              throw IOException("Stream interrupted")
            }
          }
          block(
            FakeHttpResponse(
              200,
              currentHeaders.get() + ("Content-Length" to (partialBytes.size * 2).toString()),
              stream,
            )
          )
        }
      }) { runtime ->
        downloader = runtime.dirname("no-strong-etag")
        val headerCases = listOf(
          mapOf("Last-Modified" to "Wed, 21 Oct 2015 07:28:00 GMT"),
          mapOf("ETag" to "W/\"weak-v1\""),
        )

        for ((index, headers) in headerCases.withIndex()) {
          currentHeaders.set(headers)
          val result = downloader.await(
            DownloadRequest(
              url = "https://example.com/unresumable-$index.bin",
              preferBreakpoint = true,
            )
          )
          assertTrue(result.exceptionOrNull() is DownloadExceptionHttp)
          assertTrue(root.resolve("no-strong-etag").list().isNullOrEmpty())
        }

        cancelAfterFirstChunk.set(true)
        val cancelledResult = downloader.await(
          DownloadRequest(
            url = cancelUrl,
            preferBreakpoint = true,
          )
        )
        assertTrue(cancelledResult.exceptionOrNull() is DownloadExceptionCancellation)
        withTimeout(2_000L) {
          while (!root.resolve("no-strong-etag").list().isNullOrEmpty()) {
            delay(10L)
          }
        }
        assertTrue(root.resolve("no-strong-etag").list().isNullOrEmpty())
      }
    }
  }
}

private class FakeHttpResponse(
  override val code: Int,
  private val headers: Map<String, String> = emptyMap(),
  private val stream: InputStream,
) : HttpTransport.Response {
  constructor(
    code: Int,
    bytes: ByteArray,
    headers: Map<String, String> = mapOf("Content-Length" to bytes.size.toString()),
  ) : this(code, headers, ByteArrayInputStream(bytes))

  override val body: InputStream get() = stream

  override fun header(name: String): String? {
    return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
  }
}
