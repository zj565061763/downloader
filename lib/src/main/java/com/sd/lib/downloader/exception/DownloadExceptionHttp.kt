package com.sd.lib.downloader.exception

import android.content.Context
import com.sd.lib.downloader.R
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/** HTTP 网络传输异常 */
open class DownloadExceptionHttp(
  message: String? = null,
  cause: Throwable? = null,
) : DownloadException(message, cause) {
  override fun formatMessage(context: Context): String? {
    return when (cause) {
      is ConnectException,
      is SocketException,
      is SocketTimeoutException,
      is UnknownHostException,
      is SSLHandshakeException,
      -> ""
      else -> super.formatMessage(context)
    }
  }

  override fun formatCause(context: Context): String {
    return when (cause) {
      is ConnectException -> context.getString(R.string.lib_downloader_exception_http_connect)
      is SocketException -> context.getString(R.string.lib_downloader_exception_http_socket)
      is SocketTimeoutException -> context.getString(R.string.lib_downloader_exception_http_timeout)
      is UnknownHostException -> context.getString(R.string.lib_downloader_exception_http_unknown_host)
      is SSLHandshakeException -> context.getString(R.string.lib_downloader_exception_http_ssl)
      else -> super.formatCause(context)
    }
  }
}

/** HTTP 响应状态码异常 */
class DownloadExceptionHttpResponseCode(val code: Int) : DownloadExceptionHttp() {
  override fun formatMessage(context: Context): String {
    return "${context.getString(R.string.lib_downloader_exception_http_response_code)}($code)"
  }
}
