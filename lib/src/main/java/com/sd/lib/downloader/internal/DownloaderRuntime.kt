package com.sd.lib.downloader.internal

import android.content.Context
import com.sd.lib.downloader.DownloadProgressStrategy
import com.sd.lib.downloader.Downloader
import com.sd.lib.downloader.DownloaderInitScope
import com.sd.lib.downloader.DownloaderInitScopeImpl
import com.sd.lib.downloader.transport.HttpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Semaphore
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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
) : Closeable {
  private val _scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _semaphore = Semaphore(settings.maxConcurrentTasks)
  private val _logger = DownloadLogger(settings.isDebug)
  private val _transferRunner = HttpTransferRunner(settings.transport)

  private val _downloaders = ConcurrentHashMap<String, DirectoryDownloader>()
  private val _closed = AtomicBoolean(false)

  fun dirname(name: String = DEFAULT_DIRNAME): Downloader {
    check(!_closed.get()) { "DownloaderRuntime is already closed." }
    val normalized = normalizeDirname(name)
    _downloaders[normalized]?.also { existing ->
      return existing
    }
    val created = createDirectoryDownloader(normalized)
    return _downloaders.putIfAbsent(normalized, created) ?: created
  }

  override fun close() {
    if (_closed.compareAndSet(false, true)) {
      for (downloader in _downloaders.values) {
        downloader.cancelAll()
      }
      _scope.cancel()
    }
  }

  private fun createDirectoryDownloader(dirname: String): DirectoryDownloader {
    val store = DownloadStore(
      directoryProvider = { settings.rootDirectory.get()?.resolve(dirname) },
    )
    val eventHub = DownloadEventHub(dirname = dirname, logger = _logger)
    val runner = DownloadTaskRunner(
      settings = settings,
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

  companion object {
    /** 创建独立运行时实例（供单元测试隔离使用） */
    fun create(initBlock: DownloaderInitScope.() -> Unit = {}): DownloaderRuntime {
      val scope = DownloaderInitScopeImpl().apply(initBlock)
      return DownloaderRuntime(
        settings = scope.buildSettings(defaultDirectoryProvider = { null }),
      )
    }
  }
}

/** 全局默认运行时注册表 */
internal object DownloaderRegistry {
  @Volatile
  private var _runtime: DownloaderRuntime? = null

  fun init(
    context: Context,
    initBlock: DownloaderInitScope.() -> Unit,
  ): Boolean {
    synchronized(this) {
      if (_runtime != null) return false
      val initScope = DownloaderInitScopeImpl().apply(initBlock)
      val appContext = context.applicationContext ?: context
      val settings = initScope.buildSettings(
        defaultDirectoryProvider = { appContext.defaultDownloadDir() },
      )
      _runtime = DownloaderRuntime(settings)
      return true
    }
  }

  fun get(): DownloaderRuntime {
    _runtime?.also { return it }
    synchronized(this) {
      return checkNotNull(_runtime) { "You should call Downloader.init() before this." }
    }
  }
}

private fun normalizeDirname(name: String): String {
  val trimmed = name.trim().ifEmpty { DEFAULT_DIRNAME }
  require(isValidSingleFileName(trimmed)) { "Invalid dirname: $name" }
  return trimmed
}
