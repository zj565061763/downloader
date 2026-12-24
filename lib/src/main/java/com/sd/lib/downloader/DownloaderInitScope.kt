package com.sd.lib.downloader

import com.sd.lib.downloader.internal.DownloaderSettings
import com.sd.lib.downloader.internal.RootDirectoryProvider
import com.sd.lib.downloader.transport.HttpTransport
import com.sd.lib.downloader.transport.HttpUrlTransport
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** 初始化配置作用域，在 [Downloader.init] 的配置块中调用 */
interface DownloaderInitScope {
  /** 设置是否开启调试日志（Log tag: FDownloader），默认 false */
  fun setDebug(debug: Boolean)

  /**
   * 设置获取下载根目录的方法，首次访问下载目录时惰性调用（[Downloader.init] 与 [Downloader.dirname] 期间不调用）。
   *
   * 默认为应用外部存储 `getExternalFilesDir(null)`（不可用时回退 `filesDir`）下的 `sd.lib.downloader` 目录并按进程隔离。
   * 返回非 null 后本进程一直缓存使用该目录；返回 null 或抛异常时不缓存，下次访问时重新获取。
   */
  fun setDirectory(directory: () -> File?)

  /** 设置全局最大并发下载任务数，默认 3 */
  fun setMaxConcurrentTasks(maxConcurrentTasks: Int)

  /** 设置默认连接超时时间，默认 10 秒 */
  fun setConnectTimeout(timeout: Duration)

  /** 设置默认读取超时时间，默认 15 秒 */
  fun setReadTimeout(timeout: Duration)

  /** 设置默认进度通知策略，默认每增长 1% 通知一次 */
  fun setProgressStrategy(strategy: DownloadProgressStrategy)

  /** 设置自定义 HTTP 传输实现，默认使用 [HttpUrlTransport] */
  fun setTransport(transport: HttpTransport)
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

private const val DEFAULT_MAX_CONCURRENT_TASKS = 3
private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 10
private const val DEFAULT_READ_TIMEOUT_SECONDS = 15

internal class DownloaderInitScopeImpl : DownloaderInitScope {
  private var _isDebug = false
  private var _directory: (() -> File?)? = null
  private var _maxConcurrentTasks = DEFAULT_MAX_CONCURRENT_TASKS
  private var _connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT_SECONDS.seconds
  private var _readTimeout: Duration = DEFAULT_READ_TIMEOUT_SECONDS.seconds
  private var _progressStrategy: DownloadProgressStrategy = DownloadProgressStrategy.WhenProgressIncreased(1f)
  private var _transport: HttpTransport? = null

  override fun setDebug(debug: Boolean) {
    _isDebug = debug
  }

  override fun setDirectory(directory: () -> File?) {
    _directory = directory
  }

  override fun setMaxConcurrentTasks(maxConcurrentTasks: Int) {
    require(maxConcurrentTasks > 0) { "maxConcurrentTasks must be > 0." }
    _maxConcurrentTasks = maxConcurrentTasks
  }

  override fun setConnectTimeout(timeout: Duration) {
    require(timeout.isPositive() && timeout.isFinite()) { "connectTimeout must be positive and finite." }
    _connectTimeout = timeout
  }

  override fun setReadTimeout(timeout: Duration) {
    require(timeout.isPositive() && timeout.isFinite()) { "readTimeout must be positive and finite." }
    _readTimeout = timeout
  }

  override fun setProgressStrategy(strategy: DownloadProgressStrategy) {
    _progressStrategy = strategy
  }

  override fun setTransport(transport: HttpTransport) {
    _transport = transport
  }

  fun buildSettings(defaultDirectoryProvider: () -> File?): DownloaderSettings {
    return DownloaderSettings(
      isDebug = _isDebug,
      rootDirectory = RootDirectoryProvider(_directory ?: defaultDirectoryProvider),
      maxConcurrentTasks = _maxConcurrentTasks,
      connectTimeout = _connectTimeout,
      readTimeout = _readTimeout,
      progressStrategy = _progressStrategy,
      transport = _transport ?: HttpUrlTransport(),
    )
  }
}
