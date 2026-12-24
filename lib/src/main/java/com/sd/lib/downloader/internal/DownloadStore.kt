package com.sd.lib.downloader.internal

import java.io.File
import java.io.IOException

/** 单个下载子目录的文件存储管理器，目录路径惰性求值且所有目录级读写通过实例锁串行化 */
internal class DownloadStore(
  private val directoryProvider: () -> File?,
) {
  private val _lock = Any()

  constructor(directory: File) : this(directoryProvider = { directory })

  /** 单次下载任务对应的工作文件集合 */
  class Workspace(
    val targetFile: File,
    val tempFile: File,
    val etagFile: File,
  )

  /** 确保目录存在并返回 [url] 对应的目标文件、临时文件与断点校验文件 */
  fun prepareWorkspace(url: String): Workspace? {
    synchronized(_lock) {
      val dir = ensureDirectoryLocked() ?: return null
      val key = urlToKey(url)
      return Workspace(
        targetFile = dir.resolve(urlToTargetFileName(url)),
        tempFile = dir.resolve(keyToTempFileName(key)),
        etagFile = dir.resolve(keyToEtagFileName(key)),
      )
    }
  }

  /** 查询 [url] 已下载完成的目标文件，不存在时返回 null */
  fun existingTargetFile(url: String): File? {
    if (url.isBlank()) return null
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return null
      val file = dir.resolve(urlToTargetFileName(url))
      return file.takeIf { it.isFile }
    }
  }

  /** 根据文件名查询当前目录下已存在的非临时文件，不存在或名称非法时返回 null */
  fun existingNamedFile(name: String): File? {
    if (!isValidSingleFileName(name) || isTempFileName(name)) return null
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return null
      return dir.resolve(name).takeIf { it.isFile }
    }
  }

  /** 将下载完成的临时文件原子替换为目标文件，并清理断点校验文件 */
  fun commitWorkspace(workspace: Workspace): Boolean {
    synchronized(_lock) {
      if (!workspace.tempFile.isFile) return false
      if (workspace.targetFile.exists()) {
        workspace.targetFile.deleteRecursively()
      }
      val renamed = workspace.tempFile.renameTo(workspace.targetFile)
      if (renamed) {
        workspace.etagFile.delete()
      }
      return renamed
    }
  }

  /** 清理工作区中的临时数据文件与断点校验文件 */
  fun cleanupWorkspaceTemp(workspace: Workspace) {
    synchronized(_lock) {
      workspace.tempFile.delete()
      workspace.etagFile.delete()
    }
  }

  /** 将外部或已下载的 [source] 移动到当前目录并重命名为 [targetName]（为空时保留原名） */
  fun takeFile(source: File, targetName: String): File? {
    val finalName = targetName.ifEmpty { source.name }
    if (!isValidSingleFileName(finalName) || isTempFileName(finalName)) return null

    synchronized(_lock) {
      if (!source.isFile || isTempFileName(source.name)) return null
      val dir = ensureDirectoryLocked() ?: return null
      val destination = dir.resolve(finalName)
      if (isSameFile(source, destination)) {
        return destination
      }
      if (destination.exists()) {
        destination.deleteRecursively()
      }
      if (source.renameTo(destination)) {
        return destination
      }
      return moveByCopyLocked(source = source, destination = destination)
    }
  }

  /** 删除不属于 [activeKeys] 的所有临时文件，返回删除的主临时文件个数 */
  fun deleteTempFiles(activeKeys: Set<String>): Int {
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return 0
      val files = dir.listFiles() ?: return 0
      val protectedNames = HashSet<String>(activeKeys.size * 2)
      for (key in activeKeys) {
        protectedNames.add(keyToTempFileName(key))
        protectedNames.add(keyToEtagFileName(key))
      }

      var count = 0
      for (file in files) {
        if (!isTempFileName(file.name) || file.name in protectedNames) {
          continue
        }
        val isSidecar = file.name.endsWith(ETAG_TEMP_SUFFIX, ignoreCase = true)
        if (file.deleteRecursively() && !isSidecar) {
          count++
        }
      }
      return count
    }
  }

  /** 删除当前目录下所有非临时文件（可选排除 [exceptUrl] 对应的文件），返回删除个数 */
  fun deleteDownloadFiles(exceptUrl: String? = null): Int {
    val exceptName = exceptUrl?.takeIf { it.isNotBlank() }?.let(::urlToTargetFileName)
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return 0
      val files = dir.listFiles() ?: return 0
      var count = 0
      for (file in files) {
        if (isTempFileName(file.name) || file.name == exceptName) {
          continue
        }
        if (file.deleteRecursively()) {
          count++
        }
      }
      return count
    }
  }

  /** 在当前目录锁保护下执行自定义批量操作 */
  fun <T> withLock(block: () -> T): T {
    synchronized(_lock) {
      return block()
    }
  }

  private fun resolveExistingDirectoryLocked(): File? {
    val dir = runCatching { directoryProvider() }.getOrNull() ?: return null
    return dir.takeIf { it.isDirectory }
  }

  private fun ensureDirectoryLocked(): File? {
    val dir = runCatching { directoryProvider() }.getOrNull() ?: return null
    if (dir.isDirectory) return dir
    if (dir.isFile && !dir.delete()) return null
    return if (dir.mkdirs() || dir.isDirectory) dir else null
  }
}

/** 跨挂载点 renameTo 失败时回退为复制后删除源文件 */
private fun moveByCopyLocked(source: File, destination: File): File? {
  return try {
    source.copyTo(destination, overwrite = true)
    source.delete()
    destination
  } catch (_: IOException) {
    destination.delete()
    null
  }
}

private fun isSameFile(first: File, second: File): Boolean {
  if (first == second) return true
  return try {
    first.canonicalFile == second.canonicalFile
  } catch (_: IOException) {
    first.absoluteFile == second.absoluteFile
  }
}
