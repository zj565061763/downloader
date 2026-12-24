package com.sd.lib.downloader.internal

import com.sd.lib.downloader.DownloadProgressStrategy
import com.sd.lib.downloader.Downloader
import com.sd.lib.downloader.transport.HttpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

private const val DEFAULT_DIRNAME = "default"

/** 内部不可变的下载器运行配置 */
internal class DownloaderSettings(
  val isDebug: Boolean,
  val rootDirectory: RootDirectoryProvider,
  val maxConcurrentTasks: Int,
  val connectTimeout: Duration,
  val readTimeout: Duration,
  val progressStrategy: DownloadProgressStrategy,
  val transport: HttpTransport,
)

/** 内部下载器运行时容器，统一管理共享协程作用域、全局并发信号量与各子目录下载器实例 */
internal class DownloaderRuntime(
  private val settings: DownloaderSettings,
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
  private val _semaphore = Semaphore(settings.maxConcurrentTasks)
  private val _logger = DownloadLogger(settings.isDebug)
  private val _transferRunner = HttpTransferRunner(settings.transport)

  private val _downloaders = ConcurrentHashMap<String, DirectoryDownloader>()

  fun dirname(name: String = DEFAULT_DIRNAME): Downloader {
    val normalized = normalizeDirname(name)
    _downloaders[normalized]?.also { existing ->
      return existing
    }
    val created = createDirectoryDownloader(normalized)
    return _downloaders.putIfAbsent(normalized, created) ?: created
  }

  private fun createDirectoryDownloader(dirname: String): DirectoryDownloader {
    val store = DownloadStore { settings.rootDirectory.get()?.resolve(dirname) }
    val eventHub = DownloadEventHub(dirname, _logger)
    val runner = DownloadTaskRunner(
      settings = settings,
      store = store,
      transferRunner = _transferRunner,
      semaphore = _semaphore,
    )
    val coordinator = TaskCoordinator(
      dirname = dirname,
      scope = scope,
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

private fun normalizeDirname(name: String): String {
  val trimmed = name.trim().ifEmpty { DEFAULT_DIRNAME }
  require(isValidSingleFileName(trimmed)) { "Invalid dirname: $name" }
  return trimmed
}
