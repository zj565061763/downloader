package com.sd.lib.downloader.internal

import android.content.Context
import com.sd.lib.downloader.DownloaderInitScope
import com.sd.lib.downloader.DownloaderInitScopeImpl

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
      val settings = initScope.buildSettings { appContext.defaultDownloadDir() }
      _runtime = DownloaderRuntime(settings)
      return true
    }
  }

  fun runtime(): DownloaderRuntime {
    _runtime?.also { return it }
    synchronized(this) {
      return checkNotNull(_runtime) { "You should call Downloader.init() before this." }
    }
  }
}
