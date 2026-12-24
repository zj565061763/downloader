package com.sd.lib.downloader

import com.sd.lib.downloader.internal.DirectoryDownloader
import com.sd.lib.downloader.internal.DownloadEventHub
import com.sd.lib.downloader.internal.DownloadLogger
import com.sd.lib.downloader.internal.DownloadStore
import com.sd.lib.downloader.internal.DownloadTaskRunner
import com.sd.lib.downloader.internal.HttpTransferRunner
import com.sd.lib.downloader.internal.TaskCoordinator
import com.sd.lib.downloader.internal.isValidSingleFileName
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Semaphore
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val DEFAULT_DIRNAME = "default"

/**
 * 独立的下载器客户端容器，内部持有隔离的协程作用域、并发限流池、根目录与传输实现。
 *
 * 常规场景可直接使用 [DownloaderConfig.init] 配合 [Downloader.dirname] 访问全局默认实例；
 * 需要多套独立并发度、存储目录或自定义传输层时可单独创建本类实例，不再使用时调用 [close] 释放协程资源。
 */
class DownloaderClient internal constructor(
  private val config: DownloaderConfig,
  dispatcher: CoroutineDispatcher,
) : Closeable {
  private val _scope = CoroutineScope(SupervisorJob() + dispatcher)
  private val _semaphore = Semaphore(config.maxConcurrentTasks)
  private val _logger = DownloadLogger(config.isDebug)
  private val _transferRunner = HttpTransferRunner(config.transport)

  private val _downloaders = ConcurrentHashMap<String, DirectoryDownloader>()
  private val _closed = AtomicBoolean(false)

  /** 基于指定 [config] 创建独立的下载器客户端容器 */
  constructor(config: DownloaderConfig) : this(config = config, dispatcher = Dispatchers.IO)

  /** 获取或创建当前容器下子目录名称为 [name]（为空时默认 "default"）的 [Downloader] */
  fun dirname(name: String = DEFAULT_DIRNAME): Downloader {
    check(!_closed.get()) { "DownloaderClient is already closed." }
    val normalized = normalizeDirname(name)
    _downloaders[normalized]?.also { existing ->
      return existing
    }
    val created = createDirectoryDownloader(normalized)
    return _downloaders.putIfAbsent(normalized, created) ?: created
  }

  /** 取消当前容器下所有子目录正在进行的下载任务 */
  fun cancelAll() {
    for (downloader in _downloaders.values) {
      downloader.cancelAll()
    }
  }

  /** 取消所有进行中的下载任务并关闭内部协程作用域 */
  override fun close() {
    if (_closed.compareAndSet(false, true)) {
      cancelAll()
      _scope.cancel()
    }
  }

  private fun createDirectoryDownloader(dirname: String): DirectoryDownloader {
    val store = DownloadStore(config.directory.resolve(dirname))
    val eventHub = DownloadEventHub(dirname = dirname, logger = _logger)
    val runner = DownloadTaskRunner(
      config = config,
      store = store,
      transferRunner = _transferRunner,
      semaphore = _semaphore,
    )
    val coordinator = TaskCoordinator(
      dirname = dirname,
      scope = _scope,
      runner = runner,
      eventHub = eventHub,
      logger = _logger,
    )
    return DirectoryDownloader(
      dirname = dirname,
      store = store,
      coordinator = coordinator,
      eventHub = eventHub,
    )
  }
}

/** 全局默认 [DownloaderClient] 注册表 */
internal object DownloaderRegistry {
  @Volatile
  private var sClient: DownloaderClient? = null

  fun init(config: DownloaderConfig) {
    if (sClient != null) return
    synchronized(this) {
      if (sClient == null) {
        sClient = DownloaderClient(config)
      }
    }
  }

  fun get(): DownloaderClient {
    return sClient ?: synchronized(this) {
      checkNotNull(sClient) { "You should call DownloaderConfig.init() before using Downloader." }
    }
  }
}

private fun normalizeDirname(name: String): String {
  val trimmed = name.trim().ifEmpty { DEFAULT_DIRNAME }
  require(isValidSingleFileName(trimmed)) { "Invalid dirname: $name" }
  return trimmed
}
