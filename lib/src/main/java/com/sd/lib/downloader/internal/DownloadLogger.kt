package com.sd.lib.downloader.internal

import android.util.Log
import com.sd.lib.downloader.DownloadInfo

private const val LOG_TAG = "FDownloader"

/** 下载库内部日志输出器 */
internal class DownloadLogger(
  val isDebug: Boolean,
) {
  inline fun log(dirname: String, message: () -> String) {
    if (isDebug) {
      Log.i(LOG_TAG, "[$dirname] ${message()}")
    }
  }

  fun logEvent(dirname: String, info: DownloadInfo) {
    log(dirname) { formatDownloadInfo(info) }
  }
}

private fun formatDownloadInfo(info: DownloadInfo): String {
  val detail = when (info) {
    is DownloadInfo.Initialized -> "Initialized"
    is DownloadInfo.Progress -> "Progress ${info.progress}% (${info.current}/${info.total})"
    is DownloadInfo.Success -> "Success file:${info.file.absolutePath}"
    is DownloadInfo.Cancelled -> "Cancelled"
    is DownloadInfo.Error -> "Error exception:${info.exception}"
  }
  return "event ${info.url} -> $detail"
}
