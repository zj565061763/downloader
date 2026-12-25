package com.sd.lib.downloader.internal

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** 单个下载子目录的文件存储管理器，目录路径惰性求值且所有目录级读写通过实例锁串行化 */
internal class DownloadStore(
  private val directoryProvider: () -> File?,
) {
  private val _lock = Any()

  /** 单次下载任务对应的工作文件集合 */
  class Workspace(
    val targetFile: File,
    val tempFile: File,
    val etagFile: File,
  )

  /** 确保目录存在并返回摘要键 [key] 与目标文件名 [targetFileName] 对应的工作区文件集合 */
  fun prepareWorkspace(
    key: String,
    targetFileName: String,
  ): Workspace? {
    synchronized(_lock) {
      val dir = ensureDirectoryLocked() ?: return null
      return Workspace(
        targetFile = dir.resolve(targetFileName),
        tempFile = dir.resolve(keyToTempFileName(key)),
        etagFile = dir.resolve(keyToEtagFileName(key)),
      )
    }
  }

  /** 查询 [url] 按默认规则命名且已下载完成的非空目标文件，不存在时返回 null */
  fun existingTargetFile(url: String): File? {
    if (url.isBlank()) return null
    return existingNamedFile(urlToTargetFileName(url))
  }

  /** 根据文件名查询当前目录下已存在的非空非临时文件，不存在或名称非法时返回 null */
  fun existingNamedFile(name: String): File? {
    if (!isValidDownloadFileName(name)) return null
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return null
      return dir.resolve(name).takeIf { it.isNonEmptyFile() }
    }
  }

  /** 返回当前目录下所有已完成的非空非临时文件列表，目录不存在时返回空列表 */
  fun listDownloadFiles(): List<File> {
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return emptyList()
      val files = dir.listFiles() ?: return emptyList()
      val result = ArrayList<File>(files.size)
      for (file in files) {
        if (file.isNonEmptyFile() && !isTempFileName(file.name)) {
          result.add(file)
        }
      }
      return result
    }
  }

  /** 将下载完成的非空临时文件原子提交为目标文件，未开启 [overwrite] 且有效非空目标文件已存在时直接复用已有文件并清理临时文件 */
  fun commitWorkspace(
    workspace: Workspace,
    overwrite: Boolean,
  ): Boolean {
    synchronized(_lock) {
      if (!workspace.tempFile.isNonEmptyFile()) return false
      if (!overwrite && workspace.targetFile.isNonEmptyFile()) {
        workspace.tempFile.delete()
        workspace.etagFile.delete()
        return true
      }
      if (!replaceFile(source = workspace.tempFile, target = workspace.targetFile)) {
        return false
      }
      workspace.etagFile.delete()
      return true
    }
  }

  /** 清理工作区中的临时数据文件与断点校验文件 */
  fun cleanupWorkspaceTemp(workspace: Workspace) {
    synchronized(_lock) {
      workspace.tempFile.delete()
      workspace.etagFile.delete()
    }
  }

  /** 清理指定摘要键 [key] 对应的临时数据文件与断点校验文件 */
  fun cleanupTempByKey(key: String) {
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return
      dir.resolve(keyToTempFileName(key)).delete()
      dir.resolve(keyToEtagFileName(key)).delete()
    }
  }

  /** 将外部或已下载的非空 [source] 移动到当前目录并重命名为 [targetName]（为空时保留原名） */
  fun takeFile(source: File, targetName: String): File? {
    val finalName = targetName.ifEmpty { source.name }
    if (!isValidDownloadFileName(finalName)) return null

    synchronized(_lock) {
      if (!source.isNonEmptyFile() || isTempFileName(source.name)) return null
      val dir = ensureDirectoryLocked() ?: return null
      val destination = dir.resolve(finalName)
      if (isSameFile(source, destination)) {
        return destination
      }
      if (destination.isDirectory) {
        return null
      }
      if (source.renameTo(destination)) {
        return destination
      }
      return copyAndReplaceAtomically(
        source = source,
        destination = destination,
      )
    }
  }

  /** 删除不属于 [protectedKeys] 的临时文件并计入 [deferredCleanupKeys] 中待收尾删除的主临时文件，返回清理的主临时文件个数 */
  fun deleteTempFiles(
    protectedKeys: Set<String>,
    deferredCleanupKeys: Set<String>,
  ): Int {
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return 0
      val files = dir.listFiles() ?: return 0
      val protectedNames = HashSet<String>(protectedKeys.size * 2)
      for (key in protectedKeys) {
        protectedNames.add(keyToTempFileName(key))
        protectedNames.add(keyToEtagFileName(key))
      }
      val deferredMainTempNames = HashSet<String>(deferredCleanupKeys.size)
      for (key in deferredCleanupKeys) {
        deferredMainTempNames.add(keyToTempFileName(key))
      }

      var count = 0
      for (file in files) {
        if (!file.isFile || !isTempFileName(file.name)) {
          continue
        }
        if (file.name in protectedNames) {
          if (file.name in deferredMainTempNames) {
            count++
          }
          continue
        }
        val isSidecar = file.name.endsWith(ETAG_TEMP_SUFFIX, ignoreCase = true)
        if (file.delete() && !isSidecar) {
          count++
        }
      }
      return count
    }
  }

  /** 删除当前目录下满足 [predicate] 的已完成非临时文件，返回删除个数 */
  fun deleteDownloadFiles(predicate: (File) -> Boolean): Int {
    synchronized(_lock) {
      val dir = resolveExistingDirectoryLocked() ?: return 0
      val files = dir.listFiles() ?: return 0
      var count = 0
      for (file in files) {
        if (!file.isFile || isTempFileName(file.name)) {
          continue
        }
        if (predicate(file) && file.delete()) {
          count++
        }
      }
      return count
    }
  }

  /** 删除除 [url] 默认命名文件外的所有已完成非临时文件，返回删除个数 */
  fun deleteDownloadFilesExcept(url: String): Int {
    val exceptName = url.takeIf { it.isNotBlank() }?.let(::urlToTargetFileName)
    return deleteDownloadFiles { file ->
      file.name != exceptName || !file.isNonEmptyFile()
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
    return if (dir.mkdirs() || dir.isDirectory) dir else null
  }
}

/** 跨挂载点或覆盖重命名失败时，先拷贝到同目录临时文件落盘再原子替换为目标文件 */
internal fun copyAndReplaceAtomically(
  source: File,
  destination: File,
): File? {
  if (!source.isNonEmptyFile() || destination.isDirectory) return null
  val parentDir = destination.parentFile ?: return null
  val tempFile = try {
    File.createTempFile("take_", ".$EXT_TEMP", parentDir)
  } catch (_: IOException) {
    return null
  }
  try {
    source.inputStream().use { input ->
      FileOutputStream(tempFile, false).use { output ->
        input.copyTo(output)
        output.flush()
        runCatching { output.fd.sync() }
      }
    }
    if (!replaceFile(source = tempFile, target = destination)) {
      return null
    }
    source.delete()
    return destination
  } catch (_: IOException) {
    return null
  } finally {
    if (tempFile.exists()) {
      tempFile.delete()
    }
  }
}

/** 通过同目录 rename 原子替换目标文件，源文件非有效非空文件或目标为目录时直接拒绝 */
private fun replaceFile(
  source: File,
  target: File,
): Boolean {
  if (!source.isNonEmptyFile() || target.isDirectory) return false
  return source.renameTo(target)
}

private fun File.isNonEmptyFile(): Boolean {
  return isFile && length() > 0L
}

private fun isSameFile(first: File, second: File): Boolean {
  if (first == second) return true
  return try {
    first.canonicalFile == second.canonicalFile
  } catch (_: IOException) {
    first.absoluteFile == second.absoluteFile
  }
}
