package com.sd.lib.downloader.internal

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File

/** 惰性获取并缓存下载根目录，首次获取到非 null 目录后在当前进程内复用 */
internal class RootDirectoryProvider(
  private val provider: () -> File?,
) {
  @Volatile
  private var _cachedDirectory: File? = null

  fun get(): File? {
    _cachedDirectory?.also { return it }
    synchronized(this) {
      _cachedDirectory?.also { return it }
      val resolved = runCatching { provider() }.getOrNull() ?: return null
      _cachedDirectory = resolved
      return resolved
    }
  }
}

/** 推导应用专属默认下载根目录，在后台首次访问时执行并按安全进程名隔离 */
internal fun Context.defaultDownloadDir(): File? {
  val rootDir = getExternalFilesDir(null) ?: filesDir ?: return null
  val baseDir = rootDir.resolve("sd.lib.downloader")
  val processDir = sanitizeProcessDirName(currentProcessName())
  return if (processDir == null) baseDir else baseDir.resolve(processDir)
}

/** 将进程名转换为合法单层目录名，冒号替换为连字符以避免与含下划线的进程名冲突 */
internal fun sanitizeProcessDirName(processName: String?): String? {
  if (processName.isNullOrBlank()) return null
  val sanitized = processName.trim().replace(':', '-')
  return if (isValidSingleFileName(sanitized)) sanitized else null
}

/** 获取当前进程名，系统服务调用失败或为空时回退读取 /proc/self/cmdline */
private fun Context.currentProcessName(): String? {
  return resolveProcessName(
    systemProvider = { processNameFromSystem() },
    cmdlineProvider = { File("/proc/self/cmdline").readText() },
  )
}

internal fun resolveProcessName(
  systemProvider: () -> String?,
  cmdlineProvider: () -> String,
): String? {
  val fromSystem = runCatching { systemProvider() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
  if (fromSystem != null) {
    return fromSystem
  }
  return runCatching { parseCmdlineProcessName(cmdlineProvider()) }.getOrNull()
}

internal fun parseCmdlineProcessName(cmdline: String): String? {
  return cmdline.substringBefore('\u0000').trim().takeIf { it.isNotEmpty() }
}

private fun Context.processNameFromSystem(): String? {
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
