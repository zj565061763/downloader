package com.sd.lib.downloader

import com.sd.lib.downloader.internal.DownloaderRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

internal inline fun withTestRuntime(
  initBlock: DownloaderInitScope.() -> Unit = {},
  block: (DownloaderRuntime) -> Unit,
) {
  val initScope = DownloaderInitScopeImpl().apply(initBlock)
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  val runtime = DownloaderRuntime(initScope.buildSettings { null }, scope)
  try {
    block(runtime)
  } finally {
    scope.cancel()
  }
}
