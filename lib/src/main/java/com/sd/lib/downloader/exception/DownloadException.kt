package com.sd.lib.downloader.exception

import android.content.Context
import com.sd.lib.downloader.R

/** 下载异常基类 */
open class DownloadException(
  message: String? = null,
  cause: Throwable? = null,
) : Exception(message, cause) {

  /** 获取本地化可读的异常描述 */
  fun getDesc(context: Context): String {
    val formattedMessage = formatMessage(context).orEmpty()
    val formattedCause = formatCause(context)
    return when {
      formattedMessage.isNotEmpty() && formattedCause.isNotEmpty() -> "$formattedMessage $formattedCause"
      formattedMessage.isNotEmpty() -> formattedMessage
      formattedCause.isNotEmpty() -> formattedCause
      else -> "DownloadException"
    }
  }

  /** 格式化主异常信息 */
  protected open fun formatMessage(context: Context): String? {
    return message
  }

  /** 格式化底层原因信息 */
  protected open fun formatCause(context: Context): String {
    return cause?.toString().orEmpty()
  }

  companion object {
    internal fun wrap(throwable: Throwable): DownloadException {
      return if (throwable is DownloadException) throwable else DownloadException(cause = throwable)
    }
  }
}

/** 下载地址为空或格式非法 */
class DownloadExceptionIllegalUrl private constructor(
  private val messageResId: Int,
  message: String?,
  cause: Throwable?,
) : DownloadException(message, cause) {
  constructor(
    message: String? = null,
    cause: Throwable? = null,
  ) : this(R.string.lib_downloader_exception_illegal_url, message, cause)

  override fun formatMessage(context: Context): String {
    return context.getString(messageResId)
  }

  companion object {
    internal fun emptyUrl(): DownloadExceptionIllegalUrl {
      return DownloadExceptionIllegalUrl(R.string.lib_downloader_exception_empty_url, "url is blank", null)
    }
  }
}

/** 自定义保存文件名非法（如空白、含路径分隔符或使用保留临时扩展名） */
class DownloadExceptionIllegalFileName internal constructor(
  message: String,
) : DownloadException(message) {
  override fun formatMessage(context: Context): String {
    return context.getString(R.string.lib_downloader_exception_illegal_file_name)
  }
}

/** 下载得到的文件为空（0 字节） */
class DownloadExceptionEmptyFile internal constructor() : DownloadException("Downloaded file is empty") {
  override fun formatMessage(context: Context): String {
    return context.getString(R.string.lib_downloader_exception_empty_file)
  }
}

/** 创建或访问下载目录失败 */
class DownloadExceptionDirectory internal constructor() : DownloadException() {
  override fun formatMessage(context: Context): String {
    return context.getString(R.string.lib_downloader_exception_directory)
  }
}

/** 下载完成后未找到临时文件 */
class DownloadExceptionTempFileNotFound internal constructor() : DownloadException() {
  override fun formatMessage(context: Context): String {
    return context.getString(R.string.lib_downloader_exception_temp_file_not_found)
  }
}

/** 临时文件重命名为目标文件失败 */
class DownloadExceptionRenameFile internal constructor() : DownloadException() {
  override fun formatMessage(context: Context): String {
    return context.getString(R.string.lib_downloader_exception_rename_file)
  }
}

/** 下载任务被取消 */
class DownloadExceptionCancellation internal constructor() : DownloadException() {
  override fun formatMessage(context: Context): String {
    return context.getString(R.string.lib_downloader_exception_cancelled)
  }
}
