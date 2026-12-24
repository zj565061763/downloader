package com.sd.lib.downloader

import android.content.ContextWrapper
import com.sd.lib.downloader.exception.DownloadException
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
import javax.net.ssl.SSLPeerUnverifiedException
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
            headers = mapOf("ETag" to etag, "Content-Length" to slice.size.toString()),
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

      MiniHttpServer().use { cdnServer ->
        cdnServer.handle { request, out ->
          crossOriginAuth = request.headers["authorization"]
          crossOriginCookie = request.headers["cookie"]
          crossOriginCustomHeader = request.headers["x-trace-id"]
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
  fun `DownloadExceptionHttp localizes non-handshake SSLException subclasses`() {
    val exception = DownloadExceptionHttp(cause = SSLPeerUnverifiedException("Hostname mismatch"))
    assertEquals(R.string.lib_downloader_exception_http_ssl, exception.causeResId)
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
