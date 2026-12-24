package com.sd.lib.downloader.internal

import com.sd.lib.downloader.ActiveDownloadInfo
import com.sd.lib.downloader.DownloadInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription

/** 单个子目录下载器的状态流分发中心 */
internal class DownloadEventHub(
  private val dirname: String,
  private val logger: DownloadLogger,
) {
  private val _events = MutableSharedFlow<DownloadInfo>(extraBufferCapacity = Int.MAX_VALUE)

  /** 分发一条状态事件到所有活跃的 Flow 订阅者 */
  fun emit(info: DownloadInfo) {
    logger.logEvent(dirname, info)
    _events.tryEmit(info)
  }

  /** 监听当前子目录的所有状态事件流 */
  fun flow(): Flow<DownloadInfo> {
    return _events.asSharedFlow()
  }

  /** 监听指定 [url] 的状态事件流，订阅时若任务正在进行中则立即补发一次当前活跃状态 */
  fun flowOf(
    url: String,
    activeInfoProvider: (String) -> ActiveDownloadInfo?,
  ): Flow<DownloadInfo> {
    return flow {
      var pendingDedupeSnapshot: ActiveDownloadInfo? = null
      _events
        .onSubscription {
          activeInfoProvider(url)?.also { active ->
            pendingDedupeSnapshot = active
            this@flow.emit(active)
          }
        }
        .filter { it.url == url }
        .collect { info ->
          val snapshot = pendingDedupeSnapshot
          if (snapshot != null) {
            if (isNotNewerThanSnapshot(info, snapshot)) {
              return@collect
            }
            pendingDedupeSnapshot = null
          }
          emit(info)
        }
    }
  }
}

/** 判断缓冲区中的事件 [info] 是否不晚于订阅瞬间已补发的活跃快照 [snapshot] */
private fun isNotNewerThanSnapshot(
  info: DownloadInfo,
  snapshot: ActiveDownloadInfo,
): Boolean {
  return when (snapshot) {
    is DownloadInfo.Initialized -> info is DownloadInfo.Initialized
    is DownloadInfo.Progress -> {
      info is DownloadInfo.Initialized ||
        (info is DownloadInfo.Progress && info.current <= snapshot.current)
    }
  }
}
