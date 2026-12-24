package com.sd.lib.downloader

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import com.sd.lib.downloader.transport.HttpTransport
import com.sd.lib.downloader.transport.HttpUrlTransport
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** 下载器配置 */
class DownloaderConfig(
  /** 下载根目录 */
  val directory: File,
  /** 是否开启调试日志（Log tag: FDownloader） */
  val isDebug: Boolean = false,
  /** 最大并发下载任务数 */
  val maxConcurrentTasks: Int = DEFAULT_MAX_CONCURRENT_TASKS,
  /** 默认连接超时时间 */
  val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT_SECONDS.seconds,
  /** 默认读取超时时间 */
  val readTimeout: Duration = DEFAULT_READ_TIMEOUT_SECONDS.seconds,
  /** 默认进度通知策略 */
  val progressStrategy: DownloadProgressStrategy = DownloadProgressStrategy.WhenProgressIncreased(1f),
  /** 自定义 HTTP 传输实现，默认使用 [HttpUrlTransport] */
  val transport: HttpTransport = HttpUrlTransport(),
) {
  /** 基于 Android [context] 创建配置，自动推导按进程隔离的应用专属下载根目录 */
  constructor(
    context: Context,
    isDebug: Boolean = false,
    maxConcurrentTasks: Int = DEFAULT_MAX_CONCURRENT_TASKS,
    connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT_SECONDS.seconds,
    readTimeout: Duration = DEFAULT_READ_TIMEOUT_SECONDS.seconds,
    progressStrategy: DownloadProgressStrategy = DownloadProgressStrategy.WhenProgressIncreased(1f),
    transport: HttpTransport = HttpUrlTransport(),
  ) : this(
    directory = context.applicationContext.defaultDownloadDir(),
    isDebug = isDebug,
    maxConcurrentTasks = maxConcurrentTasks,
    connectTimeout = connectTimeout,
    readTimeout = readTimeout,
    progressStrategy = progressStrategy,
    transport = transport,
  )

  init {
    require(maxConcurrentTasks > 0) { "maxConcurrentTasks must be > 0." }
    require(connectTimeout.isPositive() && connectTimeout.isFinite()) {
      "connectTimeout must be positive and finite."
    }
    require(readTimeout.isPositive() && readTimeout.isFinite()) {
      "readTimeout must be positive and finite."
    }
  }

  companion object {
    private const val DEFAULT_MAX_CONCURRENT_TASKS = 3
    private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 10
    private const val DEFAULT_READ_TIMEOUT_SECONDS = 15

    /** 初始化全局默认下载器配置，仅首次调用生效 */
    fun init(config: DownloaderConfig) {
      DownloaderRegistry.init(config)
    }
  }
}

/** 下载进度通知节流策略 */
sealed interface DownloadProgressStrategy {
  /** 每次读取到字节都通知进度 */
  data object Always : DownloadProgressStrategy

  /** 进度百分比增量达到 [increased]（范围 (0f, 100f]）时通知进度 */
  data class WhenProgressIncreased(val increased: Float) : DownloadProgressStrategy {
    init {
      require(increased > 0f && increased <= 100f) { "increased must be in (0f, 100f]." }
    }
  }
}

/** 推导应用专属默认下载根目录，多进程场景按进程名隔离 */
private fun Context.defaultDownloadDir(): File {
  val rootDir = getExternalFilesDir(null) ?: filesDir
  val baseDir = rootDir.resolve("sd.lib.downloader")
  val process = currentProcessName()
  return if (process.isNullOrEmpty()) baseDir else baseDir.resolve(process.replace(":", "_"))
}

private fun Context.currentProcessName(): String? {
  return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
    Application.getProcessName()
  } else {
    val pid = Process.myPid()
    (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
      ?.runningAppProcesses
      ?.firstOrNull { it.pid == pid }
      ?.processName
  }
}
