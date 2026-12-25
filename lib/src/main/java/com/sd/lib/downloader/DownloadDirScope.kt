package com.sd.lib.downloader

import com.sd.lib.downloader.internal.DownloadStore
import com.sd.lib.downloader.internal.TempCleanupPlan
import java.io.File

/** 下载子目录的文件管理作用域 */
interface DownloadDirScope {
  /** 获取子目录下所有已完成的非空下载文件列表（不含临时文件），目录不存在时返回空列表 */
  fun getDownloadFiles(): List<File>

  /** 根据文件名 [name] 获取已存在的非空下载文件，不存在时返回 null */
  fun getFileByName(name: String): File?

  /** 删除子目录下所有未在使用中的临时文件，返回删除的个数 */
  fun deleteTempFiles(): Int

  /** 删除子目录下满足 [predicate] 的已完成下载文件（不含临时文件），返回删除的个数 */
  fun deleteDownloadFiles(predicate: (File) -> Boolean = { true }): Int

  /** 删除除 [url] 默认命名文件外的所有已完成下载文件，返回删除的个数 */
  fun deleteDownloadFilesExcept(url: String): Int

  /**
   * 将非空 [file] 移动到当前下载子目录并命名为 [name]（为空时沿用原文件名），目标已存在时覆盖。
   *
   * 若 [file] 不存在或为空文件（0 字节），或源文件、目标文件的扩展名为保留的 `temp`，则返回 null。
   */
  fun takeFile(file: File, name: String = ""): File?
}

internal class DownloadDirScopeImpl(
  private val store: DownloadStore,
  private val tempCleanupPlanProvider: () -> TempCleanupPlan,
) : DownloadDirScope {
  override fun getDownloadFiles(): List<File> {
    return store.listDownloadFiles()
  }

  override fun getFileByName(name: String): File? {
    return store.existingNamedFile(name)
  }

  override fun deleteTempFiles(): Int {
    val plan = tempCleanupPlanProvider()
    return store.deleteTempFiles(
      protectedKeys = plan.protectedKeys,
      deferredCleanupKeys = plan.newlyDeferredKeys,
    )
  }

  override fun deleteDownloadFiles(predicate: (File) -> Boolean): Int {
    return store.deleteDownloadFiles(predicate)
  }

  override fun deleteDownloadFilesExcept(url: String): Int {
    return store.deleteDownloadFilesExcept(url)
  }

  override fun takeFile(file: File, name: String): File? {
    return store.takeFile(file, name)
  }
}
