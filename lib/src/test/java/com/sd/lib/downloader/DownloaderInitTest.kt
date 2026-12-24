package com.sd.lib.downloader

import android.content.ContextWrapper
import com.sd.lib.downloader.exception.DownloadExceptionDirectory
import com.sd.lib.downloader.internal.DownloaderRuntime
import com.sd.lib.downloader.internal.parseCmdlineProcessName
import com.sd.lib.downloader.internal.resolveProcessName
import com.sd.lib.downloader.internal.sanitizeProcessDirName
import com.sd.lib.downloader.transport.HttpTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DownloaderInitTest {
  @get:Rule
  val tempFolder = TemporaryFolder()

  @Test
  fun `Downloader init rolls back on initBlock error and is idempotent after success`() {
    runBlocking {
      val context = ContextWrapper(null)

      // 首次未初始化调用 dirname 应报错
      try {
        Downloader.dirname("apk")
        fail("Expected IllegalStateException before init")
      } catch (_: IllegalStateException) {
      }

      // initBlock 参数校验抛异常时保持未初始化状态，不残留脏配置
      try {
        Downloader.init(context) {
          setMaxConcurrentTasks(0)
        }
        fail("Expected IllegalArgumentException")
      } catch (_: IllegalArgumentException) {
      }

      try {
        Downloader.dirname("apk")
        fail("Expected still uninitialized after failed init")
      } catch (_: IllegalStateException) {
      }

      // 正常初始化返回 true，且 init 与 dirname 调用期间不提前触发目录闭包
      val dirProviderCalls = AtomicInteger(0)
      val rootDir = tempFolder.newFolder("global-init")
      val firstInit = Downloader.init(context) {
        setDirectory {
          dirProviderCalls.incrementAndGet()
          rootDir
        }
        setTransport { _, block ->
          val bytes = "init-ok".toByteArray()
          block(
            object : HttpTransport.Response {
              override val code: Int = 200
              override val body: InputStream get() = ByteArrayInputStream(bytes)
              override fun header(name: String): String? {
                return if (name.equals("Content-Length", ignoreCase = true)) bytes.size.toString() else null
              }
            }
          )
        }
      }
      assertTrue(firstInit)
      assertEquals(0, dirProviderCalls.get())

      // 重复 init 返回 false 且不再执行 initBlock
      var secondBlockExecuted = false
      val secondInit = Downloader.init(context) {
        secondBlockExecuted = true
      }
      assertFalse(secondInit)
      assertFalse(secondBlockExecuted)

      val downloader = Downloader.dirname("apk")
      assertEquals(0, dirProviderCalls.get())

      val downloaded = downloader.await(DownloadRequest("https://example.com/demo.apk")).getOrThrow()
      assertEquals("init-ok", downloaded.readText())
      assertEquals(1, dirProviderCalls.get())
    }
  }

  @Test
  fun `lazy directory provider retries after null or failure and caches once non-null`() {
    runBlocking {
      val providerCalls = AtomicInteger(0)
      val currentDir = AtomicReference<File?>(null)

      DownloaderRuntime.create {
        setDirectory {
          providerCalls.incrementAndGet()
          currentDir.get()
        }
        setTransport { _, block ->
          val bytes = "recovered".toByteArray()
          block(
            object : HttpTransport.Response {
              override val code: Int = 200
              override val body: InputStream get() = ByteArrayInputStream(bytes)
              override fun header(name: String): String? {
                return null
              }
            }
          )
        }
      }.use { runtime ->
        val downloader = runtime.dirname("lazy")
        assertEquals(0, providerCalls.get())

        // 目录暂不可用（返回 null）时下载返回 DownloadExceptionDirectory 且不缓存 null
        val failed = downloader.await(DownloadRequest("https://example.com/a.bin"))
        assertTrue(failed.exceptionOrNull() is DownloadExceptionDirectory)
        val callsAfterNullFailure = providerCalls.get()
        assertTrue(callsAfterNullFailure >= 1)

        // 目录恢复后首次访问即缓存，后续多次下载复用同一根目录不再重复调用 provider
        currentDir.set(tempFolder.newFolder("lazy-root"))
        val file1 = downloader.await(DownloadRequest("https://example.com/a.bin")).getOrThrow()
        val file2 = downloader.await(DownloadRequest("https://example.com/b.bin")).getOrThrow()
        assertEquals("recovered", file1.readText())
        assertEquals("recovered", file2.readText())
        assertEquals(callsAfterNullFailure + 1, providerCalls.get())
      }
    }
  }

  @Test
  fun `process name resolution sanitizes colon and falls back to cmdline safely`() {
    assertEquals("com.example.app", sanitizeProcessDirName("com.example.app"))
    assertEquals("com.example.app-worker", sanitizeProcessDirName("com.example.app:worker"))
    assertNull(sanitizeProcessDirName(""))
    assertNull(sanitizeProcessDirName("."))
    assertNull(sanitizeProcessDirName(".."))
    assertNull(sanitizeProcessDirName("com.example/../escape"))
    assertNull(sanitizeProcessDirName("com.example\\escape"))

    assertEquals("com.example:push", parseCmdlineProcessName("com.example:push\u0000--arg\u0000"))
    val fallback = resolveProcessName(
      systemProvider = { error("ActivityManager IPC failed") },
      cmdlineProvider = { "com.example:bg\u0000" },
    )
    assertEquals("com.example:bg", fallback)
    assertEquals("com.example-bg", sanitizeProcessDirName(fallback))
  }
}
