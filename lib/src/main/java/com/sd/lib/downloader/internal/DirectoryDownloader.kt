package com.sd.lib.downloader.internal

import com.sd.lib.downloader.ActiveDownloadInfo
import com.sd.lib.downloader.DownloadDirScope
import com.sd.lib.downloader.DownloadDirScopeImpl
import com.sd.lib.downloader.DownloadInfo
import com.sd.lib.downloader.DownloadRequest
import com.sd.lib.downloader.Downloader
import kotlinx.coroutines.flow.Flow
import java.io.File

/** 单个子目录的 [Downloader] 实现，仅负责组合存储、事件与任务协调组件 */
internal class DirectoryDownloader(
  override val dirname: String,
  private val store: DownloadStore,
  private val coordinator: TaskCoordinator,
  private val eventHub: DownloadEventHub,
) : Downloader {
  override fun downloadInfoFlow(): Flow<DownloadInfo> {
    return eventHub.flow()
  }

  override fun downloadInfoFlowOf(url: String): Flow<DownloadInfo> {
    return eventHub.flowOf(url = url, activeInfoProvider = coordinator::getActiveInfo)
  }

  override fun submit(request: DownloadRequest): Boolean {
    return coordinator.submit(request)
  }

  override suspend fun await(
    request: DownloadRequest,
    cancelOnCoroutineCancellation: Boolean,
  ): Result<File> {
    return coordinator.await(
      request = request,
      cancelOnCoroutineCancellation = cancelOnCoroutineCancellation,
    )
  }

  override fun cancel(url: String) {
    coordinator.cancel(url)
  }

  override fun cancelAll() {
    coordinator.cancelAll()
  }

  override fun hasTask(url: String): Boolean {
    return coordinator.hasTask(url)
  }

  override fun getDownloadInfo(url: String): ActiveDownloadInfo? {
    return coordinator.getActiveInfo(url)
  }

  override fun getDownloadFile(url: String): File? {
    return store.existingTargetFile(url)
  }

  override fun <T> downloadDir(block: DownloadDirScope.() -> T): T {
    return store.withLock {
      DownloadDirScopeImpl(
        store = store,
        activeKeysProvider = coordinator::occupiedKeys,
      ).block()
    }
  }
}
