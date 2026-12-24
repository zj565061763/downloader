package com.sd.lib.downloader

import kotlin.time.Duration

/** 下载请求参数 */
data class DownloadRequest(
  /** 下载地址 */
  val url: String,
  /** 自定义目标文件名（不含路径，且不能使用保留扩展名 `temp`），为 null 时默认按 [url] 的 MD5 加扩展名命名 */
  val fileName: String? = null,
  /** 自定义 HTTP 请求头 */
  val headers: Map<String, String> = emptyMap(),
  /** 是否开启断点续传，开启后取消或失败时保留临时文件供下次续传 */
  val preferBreakpoint: Boolean = false,
  /** 目标文件已存在时是否重新下载并覆盖，为 false 时直接返回已有文件 */
  val overwrite: Boolean = false,
  /** 连接超时时间，为 null 时使用客户端默认配置 */
  val connectTimeout: Duration? = null,
  /** 读取超时时间，为 null 时使用客户端默认配置 */
  val readTimeout: Duration? = null,
  /** 进度通知策略，为 null 时使用客户端默认配置 */
  val progressStrategy: DownloadProgressStrategy? = null,
) {
  init {
    for (name in headers.keys) {
      require(name.isNotBlank()) { "Header name is blank." }
    }
    if (connectTimeout != null) {
      require(connectTimeout.isPositive() && connectTimeout.isFinite()) {
        "connectTimeout must be positive and finite."
      }
    }
    if (readTimeout != null) {
      require(readTimeout.isPositive() && readTimeout.isFinite()) {
        "readTimeout must be positive and finite."
      }
    }
  }
}
