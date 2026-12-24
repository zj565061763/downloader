package com.sd.lib.downloader

import com.sd.lib.downloader.exception.DownloadExceptionCancellation
import com.sd.lib.downloader.transport.HttpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class DownloaderArchitectureTest {
  @get:Rule
  val tempFolder = TemporaryFolder()

  @Test
  fun `different dirnames isolate tasks files and events for identical url`() = runBlocking {
    val transport = HttpTransport { request, block ->
      delay(30L)
      val payload = "payload:${request.url}".toByteArray()
      block(FakeHttpResponse(code = 200, bytes = payload))
    }

    DownloaderClient(
      DownloaderConfig(
        directory = tempFolder.newFolder("root"),
        transport = transport,
      )
    ).use { client ->
      val apkDownloader = client.dirname("apk")
      val cacheDownloader = client.dirname("cache")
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

  @Test
  fun `cancel followed immediately by await does not leak old cancellation to new caller`() = runBlocking {
    val attemptCounter = AtomicInteger(0)
    val firstStarted = CompletableDeferred<Unit>()

    val transport = HttpTransport { _, block ->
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
      block(FakeHttpResponse(code = 200, bytes = "attempt-$attempt".toByteArray()))
    }

    DownloaderClient(
      DownloaderConfig(
        directory = tempFolder.newFolder("root"),
        transport = transport,
      )
    ).use { client ->
      val downloader = client.dirname("apk")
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

  @Test
  fun `Initialized always precedes Success even on instant local cache hits`() = runBlocking {
    val transport = HttpTransport { _, block ->
      block(FakeHttpResponse(code = 200, bytes = "cached".toByteArray()))
    }

    DownloaderClient(
      DownloaderConfig(
        directory = tempFolder.newFolder("root"),
        transport = transport,
      )
    ).use { client ->
      val downloader = client.dirname("order")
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

  @Test
  fun `custom HttpTransport automatically inherits Range and If-Range breakpoint resume`() = runBlocking {
    val fullBytes = "0123456789ABCDEF".toByteArray()
    val etag = "\"etag-1\""
    val callIndex = AtomicInteger(0)

    val customTransport = HttpTransport { request, block ->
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
            code = 200,
            headers = mapOf("ETag" to etag, "Content-Length" to fullBytes.size.toString()),
            stream = truncatedStream,
          )
        )
      } else {
        // 第二次应自动收到库内注入的 Range 与 If-Range 请求头并完成 206 续传
        assertEquals("bytes=6-", request.headers["Range"])
        assertEquals(etag, request.headers["If-Range"])
        val remaining = fullBytes.copyOfRange(6, fullBytes.size)
        block(
          FakeHttpResponse(
            code = 206,
            headers = mapOf("ETag" to etag, "Content-Length" to remaining.size.toString()),
            bytes = remaining,
          )
        )
      }
    }

    DownloaderClient(
      DownloaderConfig(
        directory = tempFolder.newFolder("root"),
        transport = customTransport,
      )
    ).use { client ->
      val downloader = client.dirname("custom-transport")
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

  @Test
  fun `existing file is reused by default and replaced when overwrite is true`() = runBlocking {
    val transportCalls = AtomicInteger(0)
    val transport = HttpTransport { _, block ->
      val call = transportCalls.incrementAndGet()
      block(FakeHttpResponse(code = 200, bytes = "version-$call".toByteArray()))
    }

    DownloaderClient(
      DownloaderConfig(
        directory = tempFolder.newFolder("root"),
        transport = transport,
      )
    ).use { client ->
      val downloader = client.dirname("files")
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

  @Test
  fun `maxConcurrentTasks limits parallelism across multiple dirnames within a client`() = runBlocking {
    val currentActive = AtomicInteger(0)
    val maxObserved = AtomicInteger(0)

    val transport = HttpTransport { _, block ->
      val active = currentActive.incrementAndGet()
      maxObserved.updateAndGet { prev -> maxOf(prev, active) }
      try {
        delay(50L)
        block(FakeHttpResponse(code = 200, bytes = "ok".toByteArray()))
      } finally {
        currentActive.decrementAndGet()
      }
    }

    DownloaderClient(
      DownloaderConfig(
        directory = tempFolder.newFolder("root"),
        maxConcurrentTasks = 2,
        transport = transport,
      )
    ).use { client ->
      val d1 = client.dirname("dir1")
      val d2 = client.dirname("dir2")

      val jobs = (1..6).map { index ->
        val target = if (index % 2 == 0) d1 else d2
        async { target.await(DownloadRequest("https://example.com/file-$index.bin")) }
      }
      jobs.forEach { assertTrue(it.await().isSuccess) }
      assertEquals(2, maxObserved.get())
    }
  }

  @Test
  fun `cancelOnCoroutineCancellation controls whether background download survives caller cancellation`() = runBlocking {
    val started = CompletableDeferred<Unit>()
    val releaseFinish = CompletableDeferred<Unit>()

    val transport = HttpTransport { _, block ->
      started.complete(Unit)
      releaseFinish.await()
      block(FakeHttpResponse(code = 200, bytes = "done".toByteArray()))
    }

    DownloaderClient(
      DownloaderConfig(
        directory = tempFolder.newFolder("root"),
        transport = transport,
      )
    ).use { client ->
      val downloader = client.dirname("bg")
      val url = "https://example.com/movie.mp4"

      val callerJob = launch {
        downloader.await(DownloadRequest(url), cancelOnCoroutineCancellation = false)
      }
      started.await()
      callerJob.cancelAndJoin()

      assertTrue(downloader.hasTask(url))
      releaseFinish.complete(Unit)
      val joinedFile = downloader.await(DownloadRequest(url)).getOrThrow()
      assertEquals("done", joinedFile.readText())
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
  ) : this(code = code, headers = headers, stream = ByteArrayInputStream(bytes))

  override val body: InputStream get() = stream

  override fun header(name: String): String? {
    return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
  }
}
