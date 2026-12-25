package com.sd.lib.downloader

import android.content.ContextWrapper
import com.sd.lib.downloader.exception.DownloadException
import com.sd.lib.downloader.exception.DownloadExceptionEmptyFile
import com.sd.lib.downloader.exception.DownloadExceptionHttp
import com.sd.lib.downloader.exception.DownloadExceptionHttpResponseCode
import com.sd.lib.downloader.internal.DownloadStore
import com.sd.lib.downloader.internal.HttpTransferRunner
import com.sd.lib.downloader.transport.HttpTransport
import com.sd.lib.downloader.transport.HttpUrlTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

class HttpUrlTransportAndTransferTest {
  @get:Rule
  val tempFolder = TemporaryFolder()

  private lateinit var _server: MiniHttpServer
  private val _runner = HttpTransferRunner(HttpUrlTransport())

  @Before
  fun setUp() {
    _server = MiniHttpServer()
  }

  @After
  fun tearDown() {
    _server.close()
  }

  @Test
  fun `breakpoint resumes with 206 when If-Range ETag matches`() {
    runBlocking {
      val fullPayload = "0123456789ABCDEF".toByteArray()
      val etag = "\"v1\""

      _server.handle { request, out ->
        if (request.headers["range"] == "bytes=6-" && request.headers["if-range"] == etag) {
          val slice = fullPayload.copyOfRange(6, fullPayload.size)
          writeHttpResponse(
            out = out,
            status = "206 Partial Content",
            headers = mapOf(
              "ETag" to etag,
              "Content-Range" to "bytes 6-${fullPayload.lastIndex}/${fullPayload.size}",
              "Content-Length" to slice.size.toString(),
            ),
            body = slice,
          )
        } else {
          writeHttpResponse(out, "500 Internal Server Error")
        }
      }

      val ws = newWorkspace("bp").apply {
        tempFile.writeBytes(fullPayload.copyOfRange(0, 6))
        etagFile.writeText(etag)
      }

      _runner.transfer(newParams("/file.bin", ws, true))
      assertArrayEquals(fullPayload, ws.tempFile.readBytes())
    }
  }

  @Test
  fun `breakpoint requires strong ETag and ignores missing, weak ETag, or Last-Modified validators`() {
    runBlocking {
      val newPayload = "BBBB2222".toByteArray()
      val observedRanges = ArrayList<String?>()

      _server.handle { request, out ->
        observedRanges.add(request.headers["range"])
        writeHttpResponse(
          out = out,
          status = "200 OK",
          headers = mapOf(
            "ETag" to "W/\"weak-v2\"",
            "Last-Modified" to "Wed, 21 Oct 2015 07:28:00 GMT",
            "Content-Length" to newPayload.size.toString(),
          ),
          body = newPayload,
        )
      }

      // 分别验证：无校验文件、旧校验文件保存了日期字符串、旧校验文件保存了弱 ETag
      val initialValidators = listOf(
        null,
        "Wed, 21 Oct 2015 07:28:00 GMT",
        "W/\"weak-v1\"",
      )
      for ((index, validator) in initialValidators.withIndex()) {
        val ws = newWorkspace("bp-strong-only-$index").apply {
          tempFile.writeText("AAAA")
          if (validator != null) {
            etagFile.writeText(validator)
          }
        }

        _runner.transfer(newParams("/strong-only-$index.bin", ws, true))
        assertArrayEquals(newPayload, ws.tempFile.readBytes())
        assertFalse(ws.etagFile.exists())
      }
      assertEquals(listOf<String?>(null, null, null), observedRanges)
    }
  }

  @Test
  fun `206 returning valid partial sub-range or unknown total automatically falls back to full 200 download`() {
    runBlocking {
      val fullPayload = "0123456789".toByteArray()
      val etag = "\"v1\""

      for ((index, contentRange) in listOf("bytes 4-5/10", "bytes 4-5/*").withIndex()) {
        val observedRanges = ArrayList<String?>()
        _server.handle { request, out ->
          val range = request.headers["range"]
          observedRanges.add(range)
          if (range != null) {
            writeHttpResponse(
              out = out,
              status = "206 Partial Content",
              headers = mapOf(
                "ETag" to etag,
                "Content-Range" to contentRange,
                "Content-Length" to "2",
              ),
              body = "45".toByteArray(),
            )
          } else {
            writeHttpResponse(
              out = out,
              status = "200 OK",
              headers = mapOf(
                "ETag" to etag,
                "Content-Length" to fullPayload.size.toString(),
              ),
              body = fullPayload,
            )
          }
        }

        val ws = newWorkspace("sub-range-fallback-$index").apply {
          tempFile.writeText("0123")
          etagFile.writeText(etag)
        }

        _runner.transfer(newParams("/sub-range-$index.bin", ws, true))
        assertEquals(listOf<String?>("bytes=4-", null), observedRanges)
        assertArrayEquals(fullPayload, ws.tempFile.readBytes())
        assertEquals(etag, ws.etagFile.readText())
      }
    }
  }

  @Test
  fun `206 falls back to full 200 download if temp file was evicted during request`() {
    runBlocking {
      val fullPayload = "ABCDEFGHIJ".toByteArray()
      val etag = "\"v1\""
      val observedRanges = ArrayList<String?>()
      val tempRecreatedBeforeFallback = AtomicBoolean(false)
      val ws = newWorkspace("evicted-during-range").apply {
        tempFile.writeBytes(fullPayload.copyOfRange(0, 6))
        etagFile.writeText(etag)
      }

      _server.handle { request, out ->
        val range = request.headers["range"]
        observedRanges.add(range)
        if (range == "bytes=6-") {
          // 模拟 Range 请求发出后、响应落盘前缓存目录临时文件被系统或外部清理
          ws.tempFile.delete()
          val slice = fullPayload.copyOfRange(6, fullPayload.size)
          writeHttpResponse(
            out = out,
            status = "206 Partial Content",
            headers = mapOf(
              "ETag" to etag,
              "Content-Range" to "bytes 6-${fullPayload.lastIndex}/${fullPayload.size}",
              "Content-Length" to slice.size.toString(),
            ),
            body = slice,
          )
        } else {
          tempRecreatedBeforeFallback.set(ws.tempFile.exists())
          writeHttpResponse(
            out = out,
            status = "200 OK",
            headers = mapOf(
              "ETag" to etag,
              "Content-Length" to fullPayload.size.toString(),
            ),
            body = fullPayload,
          )
        }
      }

      _runner.transfer(newParams("/evicted.bin", ws, true))
      assertEquals(listOf<String?>("bytes=6-", null), observedRanges)
      assertFalse(tempRecreatedBeforeFallback.get())
      assertArrayEquals(fullPayload, ws.tempFile.readBytes())
      assertEquals(etag, ws.etagFile.readText())
    }
  }

  @Test
  fun `206 with missing, weak, or mismatched ETag falls back to full 200 download instead of splicing`() {
    runBlocking {
      val newPayload = "BBBB2222".toByteArray()
      val responseEtags = listOf(null, "W/\"v1\"", "\"v2\"")

      for ((index, responseEtag) in responseEtags.withIndex()) {
        val observedRanges = ArrayList<String?>()
        _server.handle { request, out ->
          val range = request.headers["range"]
          observedRanges.add(range)
          if (range != null) {
            val headers = LinkedHashMap<String, String>()
            if (responseEtag != null) {
              headers["ETag"] = responseEtag
            }
            headers["Content-Range"] = "bytes 4-7/8"
            headers["Content-Length"] = "4"
            writeHttpResponse(
              out = out,
              status = "206 Partial Content",
              headers = headers,
              body = "2222".toByteArray(),
            )
          } else {
            writeHttpResponse(
              out = out,
              status = "200 OK",
              headers = mapOf(
                "ETag" to "\"v2\"",
                "Content-Length" to newPayload.size.toString(),
              ),
              body = newPayload,
            )
          }
        }

        val ws = newWorkspace("ignore-if-range-$index").apply {
          tempFile.writeText("AAAA")
          etagFile.writeText("\"v1\"")
        }

        _runner.transfer(newParams("/ignore-if-range-$index.bin", ws, true))
        assertEquals(listOf<String?>("bytes=4-", null), observedRanges)
        assertArrayEquals(newPayload, ws.tempFile.readBytes())
        assertEquals("\"v2\"", ws.etagFile.readText())
      }
    }
  }

  @Test
  fun `206 with malformed or misaligned Content-Range throws DownloadExceptionHttp`() {
    runBlocking {
      val etag = "\"v1\""
      val invalidResponses = listOf(
        mapOf("ETag" to etag, "Content-Range" to "bytes 0-5/6", "Content-Length" to "6") to "012345".toByteArray(),
        mapOf("ETag" to etag, "Content-Range" to "bytes 0-5/*", "Content-Length" to "6") to "012345".toByteArray(),
        mapOf("ETag" to etag, "Content-Range" to "bytes 4-10/10", "Content-Length" to "7") to "4567890".toByteArray(),
        mapOf("ETag" to etag, "Content-Range" to "bytes 4-5/abc", "Content-Length" to "2") to "45".toByteArray(),
        mapOf("ETag" to etag, "Content-Length" to "6") to "456789".toByteArray(),
        mapOf("ETag" to etag, "Content-Range" to "bytes 4-9/10", "Content-Length" to "2") to "45".toByteArray(),
        mapOf("ETag" to etag, "Content-Range" to "bytes 4-5/*", "Content-Length" to "9") to "45".toByteArray(),
      )

      for ((index, pair) in invalidResponses.withIndex()) {
        val (headers, body) = pair
        val customRunner = HttpTransferRunner { _, block ->
          block(
            object : HttpTransport.Response {
              override val code: Int = 206
              override val body: InputStream get() = ByteArrayInputStream(body)
              override fun header(name: String): String? {
                return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
              }
            }
          )
        }

        val ws = newWorkspace("bad-range-$index").apply {
          tempFile.writeText("0123")
          etagFile.writeText(etag)
        }

        try {
          customRunner.transfer(newParams("/bad-range-$index.bin", ws, true))
          fail("Expected DownloadExceptionHttp for case $index")
        } catch (_: DownloadExceptionHttp) {
        }
        assertEquals("0123", ws.tempFile.readText())
      }
    }
  }

  @Test
  fun `breakpoint overwrites from scratch when remote file changed and server returns 200`() {
    runBlocking {
      val newPayload = "NEW_VERSION_PAYLOAD".toByteArray()
      val newEtag = "\"v2\""

      _server.handle { _, out ->
        writeHttpResponse(
          out = out,
          status = "200 OK",
          headers = mapOf("ETag" to newEtag, "Content-Length" to newPayload.size.toString()),
          body = newPayload,
        )
      }

      val ws = newWorkspace("bp-changed").apply {
        tempFile.writeText("OLD_PARTIAL")
        etagFile.writeText("\"v1\"")
      }

      _runner.transfer(newParams("/updated.bin", ws, true))
      assertArrayEquals(newPayload, ws.tempFile.readBytes())
      assertEquals(newEtag, ws.etagFile.readText())
    }
  }

  @Test
  fun `416 range not satisfiable automatically falls back to full 200 download`() {
    runBlocking {
      val payload = "FRESH_DATA".toByteArray()
      _server.handle { request, out ->
        if (request.headers.containsKey("range")) {
          writeHttpResponse(out, "416 Range Not Satisfiable")
        } else {
          writeHttpResponse(
            out = out,
            status = "200 OK",
            headers = mapOf("Content-Length" to payload.size.toString()),
            body = payload,
          )
        }
      }

      val ws = newWorkspace("416").apply {
        tempFile.writeText("TOO_LONG_STALE_TEMP_FILE")
        etagFile.writeText("\"old\"")
      }

      _runner.transfer(newParams("/fallback.bin", ws, true))
      assertArrayEquals(payload, ws.tempFile.readBytes())
    }
  }

  @Test
  fun `follows 302 redirect and downloads target payload`() {
    runBlocking {
      val payload = "REDIRECTED_OK".toByteArray()
      _server.handle { request, out ->
        if (request.path == "/start") {
          writeHttpResponse(
            out,
            "302 Found",
            mapOf("Location" to "http://127.0.0.1:${_server.port}/final"),
          )
        } else {
          writeHttpResponse(
            out = out,
            status = "200 OK",
            headers = mapOf("Content-Length" to payload.size.toString()),
            body = payload,
          )
        }
      }

      val ws = newWorkspace("redirect")
      _runner.transfer(newParams("/start", ws))
      assertArrayEquals(payload, ws.tempFile.readBytes())
    }
  }

  @Test
  fun `same-origin redirect keeps auth headers while cross-origin redirect strips sensitive headers`() {
    runBlocking {
      val payload = "SIGNED_CDN_PAYLOAD".toByteArray()
      var sameOriginAuth: String? = null
      var crossOriginAuth: String? = "UNSET"
      var crossOriginCookie: String? = "UNSET"
      var crossOriginCustomHeader: String? = null
      var observedAcceptEncoding: String? = null

      MiniHttpServer().use { cdnServer ->
        cdnServer.handle { request, out ->
          crossOriginAuth = request.headers["authorization"]
          crossOriginCookie = request.headers["cookie"]
          crossOriginCustomHeader = request.headers["x-trace-id"]
          observedAcceptEncoding = request.headers["accept-encoding"]
          writeHttpResponse(
            out = out,
            status = "200 OK",
            headers = mapOf("Content-Length" to payload.size.toString()),
            body = payload,
          )
        }

        _server.handle { request, out ->
          when (request.path) {
            "/step1" -> {
              writeHttpResponse(
                out,
                "302 Found",
                mapOf("Location" to "http://127.0.0.1:${_server.port}/step2"),
              )
            }
            "/step2" -> {
              sameOriginAuth = request.headers["authorization"]
              writeHttpResponse(
                out,
                "302 Found",
                mapOf("Location" to "http://127.0.0.1:${cdnServer.port}/file.bin"),
              )
            }
            else -> {
              writeHttpResponse(out, "404 Not Found")
            }
          }
        }

        val ws = newWorkspace("cross-origin-redirect")
        _runner.transfer(
          HttpTransferRunner.Params(
            url = "http://127.0.0.1:${_server.port}/step1",
            headers = mapOf(
              "Authorization" to "Bearer secret-token",
              "Cookie" to "sid=123",
              "X-Trace-Id" to "trace-99",
              "Accept-Encoding" to "gzip",
            ),
            workspace = ws,
            preferBreakpoint = false,
            connectTimeout = 5.seconds,
            readTimeout = 5.seconds,
            onProgress = { _, _ -> },
          )
        )

        assertArrayEquals(payload, ws.tempFile.readBytes())
        assertEquals("Bearer secret-token", sameOriginAuth)
        assertNull(crossOriginAuth)
        assertNull(crossOriginCookie)
        assertEquals("trace-99", crossOriginCustomHeader)
        assertEquals("identity", observedAcceptEncoding)
      }
    }
  }

  @Test
  fun `non-200 status throws DownloadExceptionHttpResponseCode`() {
    runBlocking {
      _server.handle { _, out ->
        writeHttpResponse(out, "404 Not Found")
      }

      val ws = newWorkspace("404")
      try {
        _runner.transfer(newParams("/missing", ws))
        fail("Expected DownloadExceptionHttpResponseCode")
      } catch (e: DownloadExceptionHttpResponseCode) {
        assertEquals(404, e.code)
        assertTrue(e.message.orEmpty().contains("404"))
      }
    }
  }

  @Test
  fun `coroutine cancellation aborts streaming download well before completion`() {
    runBlocking {
      val firstChunkReceived = CompletableDeferred<Unit>()
      _server.handle { _, out ->
        val headerText = "HTTP/1.1 200 OK\r\nContent-Length: 102400\r\nConnection: close\r\n\r\n"
        out.write(headerText.toByteArray())
        val chunk = ByteArray(1024)
        try {
          repeat(100) {
            out.write(chunk)
            out.flush()
            Thread.sleep(50L)
          }
        } catch (_: Exception) {
        }
      }

      val ws = newWorkspace("cancel")
      val job = launch(Dispatchers.IO) {
        _runner.transfer(
          HttpTransferRunner.Params(
            url = "http://127.0.0.1:${_server.port}/slow",
            headers = emptyMap(),
            workspace = ws,
            preferBreakpoint = false,
            connectTimeout = 10.seconds,
            readTimeout = 10.seconds,
            onProgress = { _, current ->
              if (current > 0L) {
                firstChunkReceived.complete(Unit)
              }
            },
          )
        )
      }

      firstChunkReceived.await()
      withTimeout(2_000L) {
        job.cancel()
        job.join()
      }
      assertTrue(job.isCancelled)
    }
  }

  @Test
  fun `truncated response throws DownloadExceptionHttp instead of saving partial file as complete`() {
    runBlocking {
      _server.handle { _, out ->
        writeHttpResponse(
          out = out,
          status = "200 OK",
          headers = mapOf("Content-Length" to "1000"),
          body = ByteArray(10),
        )
      }

      val ws = newWorkspace("truncated")
      try {
        _runner.transfer(newParams("/truncated", ws))
        fail("Expected DownloadExceptionHttp")
      } catch (_: DownloadExceptionHttp) {
      } catch (e: CancellationException) {
        throw e
      }
    }
  }

  @Test
  fun `local file open or write failure throws base DownloadException instead of DownloadExceptionHttp`() {
    runBlocking {
      val payload = "LOCAL_DISK_ERROR_TEST".toByteArray()
      _server.handle { _, out ->
        writeHttpResponse(
          out = out,
          status = "200 OK",
          headers = mapOf("Content-Length" to payload.size.toString()),
          body = payload,
        )
      }

      // 将 tempFile 预置为目录以触发本地 FileOutputStream 打开失败的 IOException
      val ws = newWorkspace("disk-io-error").apply {
        tempFile.mkdirs()
      }
      try {
        _runner.transfer(newParams("/disk-error.bin", ws))
        fail("Expected DownloadException")
      } catch (e: DownloadException) {
        assertFalse(e is DownloadExceptionHttp)
        assertTrue(e.cause is IOException)
        assertTrue(e.getDesc(ContextWrapper(null)).contains("IOException") || e.getDesc(ContextWrapper(null)).contains("FileNotFoundException"))
      }
    }
  }

  @Test
  fun `200 full rewrite does not overwrite old etag before old temp file is truncated`() {
    runBlocking {
      var callCount = 0
      val customRunner = HttpTransferRunner { request, block ->
        callCount++
        if (callCount == 1) {
          // 首次续传服务端返回 200 新版本响应头，但在打开响应流阶段即失败（此时旧 temp 尚未截断）
          assertEquals("bytes=6-", request.headers["Range"])
          assertEquals("\"v1\"", request.headers["If-Range"])
          block(
            object : HttpTransport.Response {
              override val code: Int = 200
              override val body: InputStream
                get() = throw IOException("Stream open failed before truncation")

              override fun header(name: String): String? {
                return if (name.equals("ETag", ignoreCase = true)) "\"v2\"" else null
              }
            }
          )
        } else {
          // 再次重试时仍应携带旧版 If-Range "v1"，从而触发服务端返回完整新版内容而非按 "v2" 错误 206 拼接
          assertEquals("bytes=6-", request.headers["Range"])
          assertEquals("\"v1\"", request.headers["If-Range"])
          val newBytes = "NEW_VERSION_2_FULL".toByteArray()
          block(
            object : HttpTransport.Response {
              override val code: Int = 200
              override val body: InputStream get() = ByteArrayInputStream(newBytes)
              override fun header(name: String): String? {
                return when {
                  name.equals("ETag", ignoreCase = true) -> "\"v2\""
                  name.equals("Content-Length", ignoreCase = true) -> newBytes.size.toString()
                  else -> null
                }
              }
            }
          )
        }
      }

      val ws = newWorkspace("atomic-etag").apply {
        tempFile.writeText("OLD_V1")
        etagFile.writeText("\"v1\"")
      }

      try {
        customRunner.transfer(newParams("/app.apk", ws, true))
        fail("Expected DownloadExceptionHttp")
      } catch (_: DownloadExceptionHttp) {
      }
      assertEquals("OLD_V1", ws.tempFile.readText())
      assertEquals("\"v1\"", ws.etagFile.readText())

      customRunner.transfer(newParams("/app.apk", ws, true))
      assertEquals("NEW_VERSION_2_FULL", ws.tempFile.readText())
      assertEquals("\"v2\"", ws.etagFile.readText())
    }
  }

  @Test
  fun `200 response with zero bytes throws DownloadExceptionEmptyFile and Content-Length zero preserves existing breakpoint`() {
    runBlocking {
      _server.handle { request, out ->
        if (request.path == "/empty-with-length") {
          writeHttpResponse(
            out = out,
            status = "200 OK",
            headers = mapOf("ETag" to "\"empty\"", "Content-Length" to "0"),
          )
        } else {
          out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        }
      }

      // 1. 响应头声明 Content-Length: 0 时在截断临时文件前直接失败，保留已有的断点进度与强 ETag
      val bpWorkspace = newWorkspace("empty-with-length").apply {
        tempFile.writeText("PARTIAL_PROGRESS")
        etagFile.writeText("\"v1\"")
      }
      try {
        _runner.transfer(newParams("/empty-with-length", bpWorkspace, true))
        fail("Expected DownloadExceptionEmptyFile for /empty-with-length")
      } catch (_: DownloadExceptionEmptyFile) {
      }
      assertEquals("PARTIAL_PROGRESS", bpWorkspace.tempFile.readText())
      assertEquals("\"v1\"", bpWorkspace.etagFile.readText())

      // 2. 无 Content-Length 头的空响应流同样抛出 DownloadExceptionEmptyFile
      val chunkedEmptyWorkspace = newWorkspace("empty-without-length")
      try {
        _runner.transfer(newParams("/empty-without-length", chunkedEmptyWorkspace))
        fail("Expected DownloadExceptionEmptyFile for /empty-without-length")
      } catch (_: DownloadExceptionEmptyFile) {
      }
    }
  }

  private fun newWorkspace(name: String): DownloadStore.Workspace {
    val dir = tempFolder.newFolder(name)
    return DownloadStore.Workspace(
      targetFile = dir.resolve("target.bin"),
      tempFile = dir.resolve("target.temp"),
      etagFile = dir.resolve("target.etag.temp"),
    )
  }

  private fun newParams(
    path: String,
    workspace: DownloadStore.Workspace,
    preferBreakpoint: Boolean = false,
  ): HttpTransferRunner.Params {
    return HttpTransferRunner.Params(
      url = "http://127.0.0.1:${_server.port}$path",
      headers = emptyMap(),
      workspace = workspace,
      preferBreakpoint = preferBreakpoint,
      connectTimeout = 5.seconds,
      readTimeout = 5.seconds,
      onProgress = { _, _ -> },
    )
  }
}

private class MiniHttpRequest(
  val path: String,
  val headers: Map<String, String>,
)

private class MiniHttpServer : Closeable {
  private val _serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
  private val _executor = Executors.newCachedThreadPool()

  @Volatile
  private var _handler: ((MiniHttpRequest, OutputStream) -> Unit)? = null

  val port: Int get() = _serverSocket.localPort

  fun handle(handler: (MiniHttpRequest, OutputStream) -> Unit) {
    _handler = handler
  }

  override fun close() {
    runCatching { _serverSocket.close() }
    _executor.shutdownNow()
  }

  private fun acceptLoop() {
    while (!_serverSocket.isClosed) {
      val socket = try {
        _serverSocket.accept()
      } catch (_: Exception) {
        break
      }
      _executor.execute { serveSocket(socket) }
    }
  }

  private fun serveSocket(socket: Socket) {
    socket.use { client ->
      val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
      val requestLine = reader.readLine() ?: return
      val path = requestLine.split(' ').getOrNull(1).orEmpty()
      val headers = LinkedHashMap<String, String>()
      while (true) {
        val line = reader.readLine()
        if (line.isNullOrEmpty()) break
        val colon = line.indexOf(':')
        if (colon > 0) {
          headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
      }
      val out = client.getOutputStream()
      _handler?.invoke(MiniHttpRequest(path, headers), out)
      out.flush()
    }
  }

  init {
    _executor.execute(::acceptLoop)
  }
}

private fun writeHttpResponse(
  out: OutputStream,
  status: String,
  headers: Map<String, String> = emptyMap(),
  body: ByteArray = ByteArray(0),
) {
  val headerText = buildString {
    append("HTTP/1.1 ").append(status).append("\r\n")
    append("Connection: close\r\n")
    if ("Content-Length" !in headers) {
      append("Content-Length: ").append(body.size).append("\r\n")
    }
    for ((k, v) in headers) {
      append(k).append(": ").append(v).append("\r\n")
    }
    append("\r\n")
  }
  out.write(headerText.toByteArray(Charsets.ISO_8859_1))
  if (body.isNotEmpty()) {
    out.write(body)
  }
}
