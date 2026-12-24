package com.sd.lib.downloader

import com.sd.lib.downloader.exception.DownloadExceptionIllegalFileName
import com.sd.lib.downloader.internal.extractUrlExtension
import com.sd.lib.downloader.internal.resolveTargetFileName
import com.sd.lib.downloader.internal.urlToKey
import com.sd.lib.downloader.internal.urlToTargetFileName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlFileNamerTest {
  @Test
  fun `extract extension strips query and fragment`() {
    val url = "https://cdn.example.com/app/release.apk?sign=abc.def&t=123#v1.2"
    assertEquals("apk", extractUrlExtension(url))
    assertTrue(urlToTargetFileName(url).endsWith(".apk"))
  }

  @Test
  fun `extract extension returns empty for rest endpoint without extension`() {
    val url = "https://api.example.com/v1/download/12345"
    assertEquals("", extractUrlExtension(url))
    assertFalse(urlToTargetFileName(url).contains('/'))
    assertFalse(urlToTargetFileName(url).contains('.'))
  }

  @Test
  fun `extract extension returns empty for domain root`() {
    assertEquals("", extractUrlExtension("https://example.com"))
    assertEquals("", extractUrlExtension("https://example.com/?file=a.zip"))
  }

  @Test
  fun `extract extension rejects reserved temp extension`() {
    assertEquals("", extractUrlExtension("https://example.com/payload.temp"))
    assertEquals("", extractUrlExtension("https://example.com/payload.TEMP"))
  }

  @Test
  fun `extract extension supports unencoded unicode path`() {
    val url = "https://example.com/安装包/最新版.apk?channel=1"
    assertEquals("apk", extractUrlExtension(url))
  }

  @Test
  fun `extract extension ignores non-ascii characters and trailing directory slash`() {
    assertEquals("", extractUrlExtension("https://example.com/files/v1.2更新包"))
    assertEquals("", extractUrlExtension("https://example.com/doc/1.用户手册?from=app"))
    assertEquals("", extractUrlExtension("https://example.com/api/v1.2/?id=100"))
  }

  @Test
  fun `resolveTargetFileName honors valid custom fileName and rejects illegal names`() {
    val url = "https://example.com/video/stream?id=1"
    val key = urlToKey(url)
    assertEquals(urlToTargetFileName(url), resolveTargetFileName(url = url, key = key, customFileName = null))
    assertEquals("E002_1.mp4", resolveTargetFileName(url = url, key = key, customFileName = "E002_1.mp4"))
    assertEquals("成绩单_2026", resolveTargetFileName(url = url, key = key, customFileName = "成绩单_2026"))

    val illegalNames = listOf(
      "",
      "   ",
      ".",
      "..",
      "../a.mp4",
      "dir/a.mp4",
      "dir\\a.mp4",
      "a\u0000b.mp4",
      "a\nb.mp4",
      "a\rb.mp4",
      "a\tb.mp4",
      "video:01.mp4",
      "video?token=1.mp4",
      "video*.mp4",
      "video\"1\".mp4",
      "video<1>.mp4",
      "video|1.mp4",
      "a.temp",
      "a.TEMP",
    )
    for (badName in illegalNames) {
      assertThrows(DownloadExceptionIllegalFileName::class.java) {
        resolveTargetFileName(url = url, key = key, customFileName = badName)
      }
    }
  }
}
