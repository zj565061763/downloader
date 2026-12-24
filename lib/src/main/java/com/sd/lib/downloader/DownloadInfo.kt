package com.sd.lib.downloader

import com.sd.lib.downloader.exception.DownloadException
import java.io.File

/** 下载任务状态与结果事件 */
sealed interface DownloadInfo {
  /** 下载地址 */
  val url: String

  /** 任务已初始化（等待并发槽或建立连接中） */
  data class Initialized(override val url: String) : DownloadInfo, ActiveDownloadInfo

  /** 下载传输中 */
  data class Progress(
    override val url: String,
    /** 总字节数，未知时为 -1 */
    val total: Long,
    /** 已传输字节数 */
    val current: Long,
    /** 传输进度百分比 [0f, 100f] */
    val progress: Float,
  ) : DownloadInfo, ActiveDownloadInfo

  /** 下载成功 */
  data class Success(
    override val url: String,
    val file: File,
  ) : DownloadInfo

  /** 下载已取消 */
  data class Cancelled(override val url: String) : DownloadInfo

  /** 下载失败 */
  data class Error(
    override val url: String,
    val exception: DownloadException,
  ) : DownloadInfo
}

/** 进行中的下载状态 */
sealed interface ActiveDownloadInfo : DownloadInfo
