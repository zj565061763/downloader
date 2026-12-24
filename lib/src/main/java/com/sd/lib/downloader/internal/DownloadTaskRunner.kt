package com.sd.lib.downloader.internal

import com.sd.lib.downloader.DownloadInfo
import com.sd.lib.downloader.DownloadRequest
import com.sd.lib.downloader.DownloaderConfig
import com.sd.lib.downloader.exception.DownloadExceptionDirectory
import com.sd.lib.downloader.exception.DownloadException
import com.sd.lib.downloader.exception.DownloadExceptionRenameFile
import com.sd.lib.downloader.exception.DownloadExceptionTempFileNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

/** 单次下载任务的执行流水线，负责缓存复用检查、并发槽申请、断点传输调用与临时文件原子提交 */
internal class DownloadTaskRunner(
  private val config: DownloaderConfig,
  private val store: DownloadStore,
  private val transferRunner: HttpTransferRunner,
  private val semaphore: Semaphore,
) {
  /**
   * 执行单次下载并返回落盘后的目标文件
   * @param request 下载请求参数
   * @param tryClaimCommit 提交落盘前的原子抢占钩子，返回 false 表示任务已被取消
   * @param onProgress 节流后的进度回调
   */
  suspend fun execute(
    request: DownloadRequest,
    tryClaimCommit: () -> Boolean,
    onProgress: (DownloadInfo.Progress) -> Unit,
  ): File {
    // 1. 未开启覆盖时优先检查本地已完成文件，命中后无需占用并发下载槽位
    tryReuseExistingFile(request = request, tryClaimCommit = tryClaimCommit)?.also { cached ->
      return cached
    }

    // 2. 获取并发槽并准备工作区文件
    return semaphore.withPermit {
      tryReuseExistingFile(request = request, tryClaimCommit = tryClaimCommit)?.also { cached ->
        return@withPermit cached
      }

      val workspace = store.prepareWorkspace(request.url) ?: throw DownloadExceptionDirectory()
      if (!request.preferBreakpoint) {
        store.cleanupWorkspaceTemp(workspace)
      }

      val throttler = ProgressThrottler(
        url = request.url,
        strategy = request.progressStrategy ?: config.progressStrategy,
      )
      val transferParams = HttpTransferRunner.Params(
        url = request.url,
        headers = request.headers,
        workspace = workspace,
        preferBreakpoint = request.preferBreakpoint,
        connectTimeout = request.connectTimeout ?: config.connectTimeout,
        readTimeout = request.readTimeout ?: config.readTimeout,
        onProgress = { total, current ->
          throttler.onBytesTransferred(total, current)?.also(onProgress)
        },
      )

      // 3. 执行 HTTP 断点或全量传输到临时文件，失败且未启用断点时自动清理残留文件
      try {
        transferRunner.transfer(transferParams)
      } catch (e: Throwable) {
        cleanupTempIfNotBreakpoint(request = request, workspace = workspace)
        if (e is CancellationException) {
          throw e
        }
        throw DownloadException.wrap(e)
      }

      // 4. 抢占终态提交权并将临时文件原子重命名为目标文件
      currentCoroutineContext().ensureActive()
      if (!tryClaimCommit()) {
        cleanupTempIfNotBreakpoint(request = request, workspace = workspace)
        throw CancellationException("Task cancelled before file commit")
      }
      if (!workspace.tempFile.isFile) {
        throw DownloadExceptionTempFileNotFound()
      }
      if (!store.commitWorkspace(workspace)) {
        cleanupTempIfNotBreakpoint(request = request, workspace = workspace)
        throw DownloadExceptionRenameFile()
      }
      workspace.targetFile
    }
  }

  private fun tryReuseExistingFile(
    request: DownloadRequest,
    tryClaimCommit: () -> Boolean,
  ): File? {
    if (request.overwrite) return null
    val cachedFile = store.existingTargetFile(request.url) ?: return null
    if (!tryClaimCommit()) {
      throw CancellationException("Task cancelled before cache hit commit")
    }
    return cachedFile
  }

  private fun cleanupTempIfNotBreakpoint(
    request: DownloadRequest,
    workspace: DownloadStore.Workspace,
  ) {
    if (!request.preferBreakpoint) {
      store.cleanupWorkspaceTemp(workspace)
    }
  }
}
