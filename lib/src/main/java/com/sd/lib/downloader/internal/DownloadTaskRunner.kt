package com.sd.lib.downloader.internal

import com.sd.lib.downloader.DownloadInfo
import com.sd.lib.downloader.DownloadRequest
import com.sd.lib.downloader.exception.DownloadException
import com.sd.lib.downloader.exception.DownloadExceptionDirectory
import com.sd.lib.downloader.exception.DownloadExceptionEmptyFile
import com.sd.lib.downloader.exception.DownloadExceptionRenameFile
import com.sd.lib.downloader.exception.DownloadExceptionTempFileNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

/** 单次下载任务的执行流水线，负责缓存复用检查、并发槽申请、断点传输调用与临时文件原子提交 */
internal class DownloadTaskRunner(
  private val settings: DownloaderSettings,
  private val store: DownloadStore,
  private val transferRunner: HttpTransferRunner,
  private val semaphore: Semaphore,
) {
  /**
   * 执行单次下载并返回落盘后的目标文件
   * @param request 下载请求参数
   * @param key 下载地址对应的唯一摘要键
   * @param tryClaimCommit 提交落盘前的原子抢占钩子，返回 false 表示任务已被取消
   * @param onProgress 节流后的进度回调
   */
  suspend fun execute(
    request: DownloadRequest,
    key: String,
    tryClaimCommit: () -> Boolean,
    onProgress: (DownloadInfo.Progress) -> Unit,
  ): File {
    parseHttpUrl(request.url)
    val targetFileName = resolveTargetFileName(
      url = request.url,
      key = key,
      customFileName = request.fileName,
    )

    // 1. 未开启覆盖时优先检查本地已完成文件，命中后无需占用并发下载槽位
    tryReuseExistingFile(request.overwrite, targetFileName, tryClaimCommit)?.also { cached ->
      return cached
    }

    // 2. 获取并发槽并准备工作区文件
    return semaphore.withPermit {
      tryReuseExistingFile(request.overwrite, targetFileName, tryClaimCommit)?.also { cached ->
        return@withPermit cached
      }

      val workspace = store.prepareWorkspace(
        key = key,
        targetFileName = targetFileName,
      ) ?: throw DownloadExceptionDirectory()
      if (!request.preferBreakpoint) {
        store.cleanupWorkspaceTemp(workspace)
      }

      val throttler = ProgressThrottler(
        request.url,
        request.progressStrategy ?: settings.progressStrategy,
      )
      val transferParams = HttpTransferRunner.Params(
        url = request.url,
        headers = request.headers,
        workspace = workspace,
        preferBreakpoint = request.preferBreakpoint,
        connectTimeout = request.connectTimeout ?: settings.connectTimeout,
        readTimeout = request.readTimeout ?: settings.readTimeout,
        onProgress = { total, current ->
          throttler.onBytesTransferred(total, current)?.also(onProgress)
        },
      )

      // 3. 执行 HTTP 断点或全量传输到临时文件，失败且无有效断点字节时自动清理残留文件
      try {
        transferRunner.transfer(transferParams)
      } catch (e: Throwable) {
        cleanupTempIfNotResumable(request, workspace)
        if (e is CancellationException) throw e
        throw DownloadException.wrap(e)
      }

      // 4. 在目录锁内抢占终态提交权并将非空临时文件原子重命名为目标文件
      val coroutineContext = currentCoroutineContext()
      store.withLock {
        if (!coroutineContext.isActive || !tryClaimCommit()) {
          cleanupTempIfNotResumable(request, workspace)
          throw CancellationException("Task cancelled before file commit")
        }
        if (!workspace.tempFile.isFile) {
          store.cleanupWorkspaceTemp(workspace)
          throw DownloadExceptionTempFileNotFound()
        }
        if (workspace.tempFile.length() <= 0L) {
          store.cleanupWorkspaceTemp(workspace)
          throw DownloadExceptionEmptyFile()
        }
        if (!store.commitWorkspace(workspace, request.overwrite)) {
          cleanupTempIfNotResumable(request, workspace)
          throw DownloadExceptionRenameFile()
        }
      }
      workspace.targetFile
    }
  }

  fun cleanupTempByKey(key: String) {
    store.cleanupTempByKey(key)
  }

  private fun tryReuseExistingFile(
    overwrite: Boolean,
    targetFileName: String,
    tryClaimCommit: () -> Boolean,
  ): File? {
    if (overwrite) return null
    return store.withLock {
      val cachedFile = store.existingNamedFile(targetFileName) ?: return@withLock null
      if (!tryClaimCommit()) {
        throw CancellationException("Task cancelled before cache hit commit")
      }
      cachedFile
    }
  }

  private fun cleanupTempIfNotResumable(
    request: DownloadRequest,
    workspace: DownloadStore.Workspace,
  ) {
    if (!request.preferBreakpoint || !workspace.tempFile.isFile || workspace.tempFile.length() <= 0L) {
      store.cleanupWorkspaceTemp(workspace)
    }
  }
}
