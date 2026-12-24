package com.sd.lib.downloader.internal

import com.sd.lib.downloader.DownloadInfo
import com.sd.lib.downloader.DownloadProgressStrategy

/** 单个下载任务的进度计算与节流器 */
internal class ProgressThrottler(
  private val url: String,
  private val strategy: DownloadProgressStrategy,
) {
  private val _lock = Any()

  private var _total = -1L
  private var _current = 0L
  private var _progress = 0f

  /** 根据最新传输字节数计算进度，满足节流条件时返回 [DownloadInfo.Progress]，否则返回 null */
  fun onBytesTransferred(total: Long, current: Long): DownloadInfo.Progress? {
    val safeCurrent = current.coerceAtLeast(0L)
    synchronized(_lock) {
      if (total <= 0L) {
        return updateUnknownTotalLocked(safeCurrent)
      }
      return updateKnownTotalLocked(total = total, current = safeCurrent)
    }
  }

  private fun updateUnknownTotalLocked(current: Long): DownloadInfo.Progress? {
    if (strategy !is DownloadProgressStrategy.Always || current <= _current) {
      return null
    }
    _total = -1L
    _current = current
    _progress = 0f
    return snapshotLocked()
  }

  private fun updateKnownTotalLocked(total: Long, current: Long): DownloadInfo.Progress? {
    val newProgress = (current.toDouble() / total.toDouble() * 100.0).toFloat().coerceIn(0f, 100f)
    val shouldNotify = when (strategy) {
      is DownloadProgressStrategy.Always -> current > _current
      is DownloadProgressStrategy.WhenProgressIncreased -> {
        (newProgress >= 100f && _progress < 100f) || (newProgress - _progress) >= strategy.increased
      }
    }
    if (!shouldNotify) {
      return null
    }
    _total = total
    _current = current
    _progress = newProgress
    return snapshotLocked()
  }

  private fun snapshotLocked(): DownloadInfo.Progress {
    return DownloadInfo.Progress(
      url = url,
      total = _total,
      current = _current,
      progress = _progress,
    )
  }
}
