package com.sd.lib.downloader

import android.content.Context
import com.sd.lib.downloader.internal.DownloaderRegistry
import kotlinx.coroutines.flow.Flow
import java.io.File

/** 按子目录隔离的下载器门面，使用前需先调用 [Downloader.init] 完成全局初始化 */
interface Downloader {
  /** 当前下载器对应的子目录名称 */
  val dirname: String

  /** 监听当前子目录所有下载任务的状态流 */
  fun downloadInfoFlow(): Flow<DownloadInfo>

  /** 监听当前子目录指定 [url] 的下载状态流，订阅时若任务正在进行中会立即发送一次当前活跃状态 */
  fun downloadInfoFlowOf(url: String): Flow<DownloadInfo>

  /**
   * 提交下载任务，同一子目录下相同 [DownloadRequest.url] 已在进行中时直接复用该任务
   * @return 任务提交成功或已在下载中返回 true，下载地址为空返回 false
   */
  fun submit(request: DownloadRequest): Boolean

  /**
   * 提交下载任务并挂起等待结果，同一子目录下相同 [DownloadRequest.url] 已在进行中时直接等待并复用该任务结果
   * @param request 下载请求
   * @param cancelOnCoroutineCancellation 当前协程取消时是否联动取消下载任务，默认 false
   */
  suspend fun await(
    request: DownloadRequest,
    cancelOnCoroutineCancellation: Boolean = false,
  ): Result<File>

  /** 取消指定 [url] 的下载任务 */
  fun cancel(url: String)

  /** 取消当前子目录所有进行中的下载任务 */
  fun cancelAll()

  /** 指定 [url] 是否有进行中的下载任务 */
  fun hasTask(url: String): Boolean

  /** 获取指定 [url] 进行中的下载状态，无任务时返回 null */
  fun getDownloadInfo(url: String): ActiveDownloadInfo?

  /** 获取指定 [url] 按默认命名规则已下载完成的非空文件，不存在时返回 null；若下载时指定了自定义 [DownloadRequest.fileName]，请通过 [downloadDir] 的 [DownloadDirScope.getFileByName] 查询 */
  fun getDownloadFile(url: String): File?

  /** 在当前线程同步访问当前子目录的文件管理作用域 */
  fun <T> downloadDir(block: DownloadDirScope.() -> T): T

  companion object {
    /**
     * 初始化下载器，[initBlock] 中不能调用 [Downloader] 的任何方法（包括嵌套调用 [init]）。
     *
     * 初始化期间其他线程调用 [Downloader.dirname] 会等待初始化完成，因此 [initBlock] 内不能等待这些线程，否则会死锁。
     * @return true 表示首次初始化成功，false 表示已经初始化过
     */
    fun init(
      context: Context,
      initBlock: DownloaderInitScope.() -> Unit = {},
    ): Boolean {
      return DownloaderRegistry.init(context, initBlock)
    }

    /** 获取子目录名称为 [name] 的下载器实例，[name] 为空时默认使用 "default" */
    fun dirname(name: String = "default"): Downloader {
      return DownloaderRegistry.runtime().dirname(name)
    }
  }
}
