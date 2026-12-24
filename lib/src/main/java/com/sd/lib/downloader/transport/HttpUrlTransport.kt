package com.sd.lib.downloader.transport

import com.sd.lib.downloader.exception.DownloadExceptionHttp
import com.sd.lib.downloader.exception.DownloadExceptionHttpResponseCode
import com.sd.lib.downloader.exception.DownloadExceptionIllegalUrl
import com.sd.lib.downloader.internal.parseHttpUrl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

private const val MAX_REDIRECTS = 5
private const val HTTP_TEMP_REDIRECT = 307
private const val HTTP_PERM_REDIRECT = 308

/** 基于系统 [HttpURLConnection] 的默认 HTTP 传输实现，启用标准证书校验并支持跨协议重定向与协程取消断连 */
class HttpUrlTransport : HttpTransport {
  override suspend fun execute(
    request: HttpTransport.Request,
    block: suspend (HttpTransport.Response) -> Unit,
  ) {
    val activeConnection = AtomicReference<HttpURLConnection?>(null)
    coroutineScope {
      val abortWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
          awaitCancellation()
        } finally {
          if (!this@coroutineScope.isActive) {
            disconnectAsync(activeConnection.getAndSet(null))
          }
        }
      }
      try {
        val connection = openConnectionWithRedirects(
          request = request,
          activeConnection = activeConnection,
        )
        block(UrlConnectionResponse(connection))
      } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw DownloadExceptionHttp(cause = e)
      } finally {
        abortWatcher.cancel()
        disconnectAsync(activeConnection.getAndSet(null))
      }
    }
  }
}

private class UrlConnectionResponse(
  private val connection: HttpURLConnection,
) : HttpTransport.Response {
  override val code: Int = connection.responseCode

  override val body: InputStream
    get() = connection.inputStream

  override fun header(name: String): String? {
    return connection.getHeaderField(name)
  }
}

/** 打开 HTTP 连接并自动跟随最多 [MAX_REDIRECTS] 次重定向，跨域重定向时自动剥离敏感鉴权头 */
private suspend fun openConnectionWithRedirects(
  request: HttpTransport.Request,
  activeConnection: AtomicReference<HttpURLConnection?>,
): HttpURLConnection {
  var currentUrl = parseHttpUrl(request.url)
  var preserveSensitiveHeaders = true
  repeat(MAX_REDIRECTS + 1) {
    currentCoroutineContext().ensureActive()
    val connection = (currentUrl.openConnection() as HttpURLConnection).apply {
      requestMethod = "GET"
      instanceFollowRedirects = false
      connectTimeout = request.connectTimeout.toTimeoutMillisInt()
      readTimeout = request.readTimeout.toTimeoutMillisInt()
      setRequestProperty("Accept-Encoding", "identity")
      for ((name, value) in request.headers) {
        if (preserveSensitiveHeaders || !isSensitiveRedirectHeader(name)) {
          setRequestProperty(name, value)
        }
      }
    }
    disconnectAsync(activeConnection.getAndSet(connection))

    val code = connection.responseCode
    currentCoroutineContext().ensureActive()
    if (!isRedirectCode(code)) {
      return connection
    }

    val location = connection.getHeaderField("Location")
    if (location.isNullOrBlank()) {
      throw DownloadExceptionHttpResponseCode(code)
    }
    val nextUrl = resolveRedirectUrl(currentUrl, location)
    if (!isSameOrigin(currentUrl, nextUrl)) {
      preserveSensitiveHeaders = false
    }
    currentUrl = nextUrl
  }
  throw DownloadExceptionHttp("Too many redirects")
}

private fun resolveRedirectUrl(base: URL, location: String): URL {
  val target = try {
    URL(base, location)
  } catch (e: MalformedURLException) {
    throw DownloadExceptionIllegalUrl(message = location, cause = e)
  }
  val protocol = target.protocol.lowercase()
  if (protocol != "http" && protocol != "https") {
    throw DownloadExceptionIllegalUrl(message = "Unsupported redirect protocol: $protocol")
  }
  if (target.host.isNullOrBlank()) {
    throw DownloadExceptionIllegalUrl(message = "Missing redirect host: $location")
  }
  return target
}

private fun isRedirectCode(code: Int): Boolean {
  return code == HttpURLConnection.HTTP_MOVED_PERM ||
    code == HttpURLConnection.HTTP_MOVED_TEMP ||
    code == HttpURLConnection.HTTP_SEE_OTHER ||
    code == HTTP_TEMP_REDIRECT ||
    code == HTTP_PERM_REDIRECT
}

private fun isSensitiveRedirectHeader(name: String): Boolean {
  return name.equals("Authorization", ignoreCase = true) ||
    name.equals("Proxy-Authorization", ignoreCase = true) ||
    name.equals("Cookie", ignoreCase = true)
}

/** 异步断开连接，避免在主线程或取消调用方线程上执行阻塞的网络关闭操作 */
private fun disconnectAsync(connection: HttpURLConnection?) {
  if (connection == null) return
  Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
    runCatching { connection.disconnect() }
  })
}

private fun isSameOrigin(first: URL, second: URL): Boolean {
  return first.protocol.equals(second.protocol, ignoreCase = true) &&
    first.host.equals(second.host, ignoreCase = true) &&
    effectivePort(first) == effectivePort(second)
}

private fun effectivePort(url: URL): Int {
  return if (url.port != -1) url.port else url.defaultPort
}

private fun Duration.toTimeoutMillisInt(): Int {
  return inWholeMilliseconds.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
}
