package com.sd.lib.downloader.exception

import android.content.Context
import com.sd.lib.downloader.R
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** HTTP 网络传输异常 */
open class DownloadExceptionHttp(
  message: String? = null,
  cause: Throwable? = null,
) : DownloadException(message, cause) {
  private val _causeResId: Int?
    get() = when (cause) {
      is ConnectException -> R.string.lib_downloader_exception_http_connect
      is SocketException -> R.string.lib_downloader_exception_http_socket
      is SocketTimeoutException -> R.string.lib_downloader_exception_http_timeout
      is UnknownHostException -> R.string.lib_downloader_exception_http_unknown_host
      is SSLException -> R.string.lib_downloader_exception_http_ssl
      else -> null
    }

  override fun formatMessage(context: Context): String? {
    return if (_causeResId != null) "" else super.formatMessage(context)
  }

  override fun formatCause(context: Context): String {
    val resId = _causeResId
    return if (resId != null) context.getString(resId) else super.formatCause(context)
  }
}

/** HTTP 响应状态码异常 */
class DownloadExceptionHttpResponseCode(val code: Int) : DownloadExceptionHttp("HTTP response code: $code") {
  override fun formatMessage(context: Context): String {
    return "${context.getString(R.string.lib_downloader_exception_http_response_code)}($code)"
  }
}
