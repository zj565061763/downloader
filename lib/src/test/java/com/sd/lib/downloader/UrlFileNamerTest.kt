package com.sd.lib.downloader

import com.sd.lib.downloader.internal.extractUrlExtension
import com.sd.lib.downloader.internal.urlToTargetFileName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
