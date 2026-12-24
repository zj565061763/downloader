package com.sd.lib.downloader

import com.sd.lib.downloader.internal.DownloadStore
import com.sd.lib.downloader.internal.urlToKey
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
    val store = DownloadStore(tempFolder.newFolder("apk"))
    val url = "https://example.com/app.apk"
    val workspace = checkNotNull(store.prepareWorkspace(url))

    workspace.tempFile.writeText("binary-content")
    workspace.etagFile.writeText("\"etag-v1\"")

    assertTrue(store.commitWorkspace(workspace))
    assertFalse(workspace.tempFile.exists())
    assertFalse(workspace.etagFile.exists())
    assertEquals("binary-content", store.existingTargetFile(url)?.readText())
  }

  @Test
  fun `deleteTempFiles skips active keys and cleans inactive sidecar without double counting`() {
    val store = DownloadStore(tempFolder.newFolder("cache"))
    val activeUrl = "https://example.com/active.bin"
    val staleUrl = "https://example.com/stale.bin"

    val activeWs = checkNotNull(store.prepareWorkspace(activeUrl))
    activeWs.tempFile.writeText("active")
    activeWs.etagFile.writeText("\"e1\"")

    val staleWs = checkNotNull(store.prepareWorkspace(staleUrl))
    staleWs.tempFile.writeText("stale")
    staleWs.etagFile.writeText("\"e2\"")

    val deleted = store.deleteTempFiles(activeKeys = setOf(urlToKey(activeUrl)))
    assertEquals(1, deleted)
    assertTrue(activeWs.tempFile.exists())
    assertTrue(activeWs.etagFile.exists())
    assertFalse(staleWs.tempFile.exists())
    assertFalse(staleWs.etagFile.exists())
  }

  @Test
  fun `takeFile moves normal file and rejects temp or path traversal`() {
    val externalDir = tempFolder.newFolder("external")
    val store = DownloadStore(tempFolder.newFolder("exe"))

    val normalSource = externalDir.resolve("raw.bin").apply { writeText("payload") }
    val moved = store.takeFile(source = normalSource, targetName = "setup.exe")
    assertNotNull(moved)
    assertEquals("payload", store.existingNamedFile("setup.exe")?.readText())
    assertFalse(normalSource.exists())

    val anotherSource = externalDir.resolve("other.bin").apply { writeText("data") }
    assertNull(store.takeFile(source = anotherSource, targetName = "bad.temp"))
    assertNull(store.takeFile(source = anotherSource, targetName = "../escape.exe"))
    assertTrue(anotherSource.exists())
  }
}
