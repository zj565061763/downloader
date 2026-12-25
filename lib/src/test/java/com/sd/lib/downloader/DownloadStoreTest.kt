package com.sd.lib.downloader

import com.sd.lib.downloader.internal.DownloadStore
import com.sd.lib.downloader.internal.copyAndReplaceAtomically
import com.sd.lib.downloader.internal.urlToKey
import com.sd.lib.downloader.internal.urlToTargetFileName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadStoreTest {
  @get:Rule
  val tempFolder = TemporaryFolder()

  @Test
  fun `commitWorkspace renames temp to target and deletes etag sidecar`() {
    val dir = tempFolder.newFolder("apk")
    val store = DownloadStore { dir }
    val url = "https://example.com/app.apk"
    val workspace = checkNotNull(store.prepareUrlWorkspace(url))

    workspace.tempFile.writeText("binary-content")
    workspace.etagFile.writeText("\"etag-v1\"")

    assertTrue(store.commitWorkspace(workspace, false))
    assertFalse(workspace.tempFile.exists())
    assertFalse(workspace.etagFile.exists())
    assertEquals("binary-content", store.existingTargetFile(url)?.readText())

    // 临时文件缺失时提交返回 false，且不破坏已存在的目标文件
    assertFalse(store.commitWorkspace(workspace, false))
    assertFalse(store.commitWorkspace(workspace, true))
    assertEquals("binary-content", store.existingTargetFile(url)?.readText())

    // 未开启覆盖时若目标文件已存在，保留已有目标文件并清理本次临时文件与伴随文件
    workspace.tempFile.writeText("should-not-overwrite")
    workspace.etagFile.writeText("\"etag-ignored\"")
    assertTrue(store.commitWorkspace(workspace, false))
    assertFalse(workspace.tempFile.exists())
    assertFalse(workspace.etagFile.exists())
    assertEquals("binary-content", store.existingTargetFile(url)?.readText())

    // 开启覆盖时原子替换已存在的目标文件并清理新伴随文件
    workspace.tempFile.writeText("binary-content-v2")
    workspace.etagFile.writeText("\"etag-v2\"")
    assertTrue(store.commitWorkspace(workspace, true))
    assertFalse(workspace.tempFile.exists())
    assertFalse(workspace.etagFile.exists())
    assertEquals("binary-content-v2", store.existingTargetFile(url)?.readText())
  }

  @Test
  fun `commitWorkspace and takeFile reject existing directory target without deleting it`() {
    val externalDir = tempFolder.newFolder("external-dir")
    val dir = tempFolder.newFolder("protected-dir")
    val store = DownloadStore { dir }

    val occupiedDir = dir.resolve("occupied").apply {
      mkdirs()
      resolve("keep.txt").writeText("important-data")
    }

    val ws = checkNotNull(
      store.prepareUrlWorkspace(
        url = "https://example.com/occupied",
        targetFileName = "occupied",
      )
    )
    ws.tempFile.writeText("downloaded-bytes")
    assertFalse(store.commitWorkspace(ws, false))
    assertFalse(store.commitWorkspace(ws, true))
    assertTrue(occupiedDir.isDirectory)
    assertEquals("important-data", occupiedDir.resolve("keep.txt").readText())

    val externalSource = externalDir.resolve("source.bin").apply { writeText("source-bytes") }
    assertNull(store.takeFile(externalSource, "occupied"))
    assertNull(
      copyAndReplaceAtomically(
        source = externalSource,
        destination = occupiedDir,
      )
    )
    assertTrue(occupiedDir.isDirectory)
    assertEquals("important-data", occupiedDir.resolve("keep.txt").readText())
    assertEquals("source-bytes", externalSource.readText())

    val occupiedRootFile = tempFolder.newFile("occupied-root-file").apply { writeText("keep-file") }
    val fileOccupiedStore = DownloadStore { occupiedRootFile }
    assertNull(fileOccupiedStore.prepareUrlWorkspace("https://example.com/a.bin"))
    assertNull(fileOccupiedStore.takeFile(externalSource, "moved.bin"))
    assertTrue(occupiedRootFile.isFile)
    assertEquals("keep-file", occupiedRootFile.readText())
    assertEquals("source-bytes", externalSource.readText())
  }

  @Test
  fun `deleteTempFiles skips active keys and cleans inactive sidecar without double counting`() {
    val dir = tempFolder.newFolder("cache")
    val store = DownloadStore { dir }
    val activeUrl = "https://example.com/active.bin"
    val staleUrl = "https://example.com/stale.bin"

    val activeWs = checkNotNull(store.prepareUrlWorkspace(activeUrl))
    activeWs.tempFile.writeText("active")
    activeWs.etagFile.writeText("\"e1\"")

    val staleWs = checkNotNull(store.prepareUrlWorkspace(staleUrl))
    staleWs.tempFile.writeText("stale")
    staleWs.etagFile.writeText("\"e2\"")

    val tempNamedDir = dir.resolve("backup.temp").apply {
      mkdirs()
      resolve("important.txt").writeText("keep-dir")
    }

    val deleted = store.deleteTempFiles(
      protectedKeys = setOf(urlToKey(activeUrl)),
      deferredCleanupKeys = emptySet(),
    )
    assertEquals(1, deleted)
    assertTrue(activeWs.tempFile.exists())
    assertTrue(activeWs.etagFile.exists())
    assertFalse(staleWs.tempFile.exists())
    assertFalse(staleWs.etagFile.exists())
    assertTrue(tempNamedDir.isDirectory)
    assertEquals("keep-dir", tempNamedDir.resolve("important.txt").readText())
  }

  @Test
  fun `takeFile moves normal file and rejects temp or path traversal`() {
    val externalDir = tempFolder.newFolder("external")
    val dir = tempFolder.newFolder("exe")
    val store = DownloadStore { dir }

    val normalSource = externalDir.resolve("raw.bin").apply { writeText("payload") }
    val moved = store.takeFile(normalSource, "setup.exe")
    assertNotNull(moved)
    assertEquals("payload", store.existingNamedFile("setup.exe")?.readText())
    assertFalse(normalSource.exists())

    val anotherSource = externalDir.resolve("other.bin").apply { writeText("data") }
    assertNull(store.takeFile(anotherSource, "bad.temp"))
    assertNull(store.takeFile(anotherSource, "../escape.exe"))
    assertNull(store.takeFile(anotherSource, "bad?query.exe"))
    assertTrue(anotherSource.exists())
  }

  @Test
  fun `copyAndReplaceAtomically replaces target via temp file and preserves old target on failure`() {
    val externalDir = tempFolder.newFolder("cross-mount-src")
    val targetDir = tempFolder.newFolder("cross-mount-dst")
    val destination = targetDir.resolve("bundle.apk").apply { writeText("old-valid") }

    val missingSource = externalDir.resolve("missing.apk")
    assertNull(
      copyAndReplaceAtomically(
        source = missingSource,
        destination = destination,
      )
    )
    assertEquals("old-valid", destination.readText())
    assertEquals(listOf("bundle.apk"), targetDir.list()?.toList())

    val newSource = externalDir.resolve("fresh.apk").apply { writeText("new-valid") }
    val replaced = copyAndReplaceAtomically(
      source = newSource,
      destination = destination,
    )
    assertEquals(destination, replaced)
    assertEquals("new-valid", destination.readText())
    assertFalse(newSource.exists())
    assertEquals(listOf("bundle.apk"), targetDir.list()?.toList())
  }

  @Test
  fun `listDownloadFiles excludes temp files and deleteDownloadFiles supports predicate and exceptUrl`() {
    val nonExistentDir = tempFolder.root.resolve("not-created-yet")
    val nonExistentStore = DownloadStore { nonExistentDir }
    assertTrue(nonExistentStore.listDownloadFiles().isEmpty())

    val dir = tempFolder.newFolder("videos")
    val store = DownloadStore { dir }
    val defaultUrl = "https://example.com/default.mp4"
    val defaultWs = checkNotNull(store.prepareUrlWorkspace(defaultUrl))
    defaultWs.tempFile.writeText("default-video")
    assertTrue(store.commitWorkspace(defaultWs, false))

    val customSeg1 = checkNotNull(
      store.prepareUrlWorkspace(
        url = "https://example.com/1",
        targetFileName = "V1_1.mp4",
      )
    )
    customSeg1.tempFile.writeText("seg-1")
    assertTrue(store.commitWorkspace(customSeg1, false))

    val customSeg2 = checkNotNull(
      store.prepareUrlWorkspace(
        url = "https://example.com/2",
        targetFileName = "V1_2.mp4",
      )
    )
    customSeg2.tempFile.writeText("seg-2")
    assertTrue(store.commitWorkspace(customSeg2, false))

    // 写入未完成的临时文件、伴随文件与子目录，验证均不出现在已完成文件列表且不被误删
    val activeWs = checkNotNull(store.prepareUrlWorkspace("https://example.com/active.mp4"))
    activeWs.tempFile.writeText("downloading")
    activeWs.etagFile.writeText("\"etag\"")
    val nestedDir = dir.resolve("nested").apply { mkdirs() }

    val listedNames = store.listDownloadFiles().map { it.name }.sorted()
    assertEquals(listOf(defaultWs.targetFile.name, "V1_1.mp4", "V1_2.mp4").sorted(), listedNames)

    val deletedByPredicate = store.deleteDownloadFiles { file -> file.name == "V1_2.mp4" }
    assertEquals(1, deletedByPredicate)
    assertNull(store.existingNamedFile("V1_2.mp4"))
    assertNotNull(store.existingNamedFile("V1_1.mp4"))
    assertTrue(activeWs.tempFile.exists())
    assertTrue(nestedDir.isDirectory)

    val deletedExceptDefault = store.deleteDownloadFilesExcept(defaultUrl)
    assertEquals(1, deletedExceptDefault)
    assertNull(store.existingNamedFile("V1_1.mp4"))
    assertNotNull(store.existingTargetFile(defaultUrl))
    assertTrue(activeWs.tempFile.exists())
    assertTrue(activeWs.etagFile.exists())
    assertTrue(nestedDir.isDirectory)
  }

  @Test
  fun `zero-byte files are ignored on lookup, rejected by commit and takeFile, overwritten on heal, and cleaned by deleteDownloadFiles`() {
    val externalDir = tempFolder.newFolder("external-empty")
    val dir = tempFolder.newFolder("non-empty-contract")
    val store = DownloadStore { dir }
    val url = "https://example.com/video.mp4"
    val ws = checkNotNull(
      store.prepareUrlWorkspace(
        url = url,
        targetFileName = "video.mp4",
      )
    )

    // 1. 0 字节临时文件禁止提交落盘
    ws.tempFile.createNewFile()
    assertFalse(store.commitWorkspace(ws, false))
    assertFalse(store.commitWorkspace(ws, true))
    assertNull(store.existingNamedFile("video.mp4"))
    ws.tempFile.delete()

    // 2. 0 字节外部源文件禁止通过 takeFile 或 copyAndReplaceAtomically 接管
    val emptyExternal = externalDir.resolve("empty.mp4").apply { createNewFile() }
    assertNull(store.takeFile(emptyExternal, "video.mp4"))
    assertNull(
      copyAndReplaceAtomically(
        source = emptyExternal,
        destination = dir.resolve("video.mp4"),
      )
    )
    assertTrue(emptyExternal.exists())

    // 3. 目录中意外残留的 0 字节目标文件在精确查询与列表枚举中均被忽略，但在 overwrite = false 提交时可被有效文件覆盖自愈
    val staleEmptyTarget = dir.resolve("video.mp4").apply { createNewFile() }
    val orphanEmptyFile = dir.resolve("orphan.mp4").apply { createNewFile() }
    assertNull(store.existingNamedFile("video.mp4"))
    assertTrue(store.listDownloadFiles().isEmpty())

    ws.tempFile.writeText("healed-mp4")
    assertTrue(store.commitWorkspace(ws, false))
    assertEquals("healed-mp4", store.existingNamedFile("video.mp4")?.readText())
    assertEquals(listOf("video.mp4"), store.listDownloadFiles().map { it.name })

    // 4. deleteDownloadFilesExcept 不豁免 0 字节的同名默认目标文件，deleteDownloadFiles 亦清理所有非临时残留文件
    val emptyDefaultUrl = "https://example.com/stale-default.apk"
    val staleEmptyDefaultTarget = dir.resolve(urlToTargetFileName(emptyDefaultUrl)).apply { createNewFile() }
    assertTrue(staleEmptyDefaultTarget.exists())
    assertTrue(orphanEmptyFile.exists())

    val deletedExceptCount = store.deleteDownloadFilesExcept(emptyDefaultUrl)
    assertEquals(3, deletedExceptCount)
    assertFalse(staleEmptyDefaultTarget.exists())
    assertFalse(staleEmptyTarget.exists())
    assertFalse(orphanEmptyFile.exists())
  }
}

private fun DownloadStore.prepareUrlWorkspace(
  url: String,
  targetFileName: String = urlToTargetFileName(url),
): DownloadStore.Workspace? {
  return prepareWorkspace(
    key = urlToKey(url),
    targetFileName = targetFileName,
  )
}
