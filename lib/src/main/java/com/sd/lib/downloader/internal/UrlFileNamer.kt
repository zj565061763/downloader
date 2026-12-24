package com.sd.lib.downloader.internal

import com.sd.lib.downloader.exception.DownloadExceptionIllegalFileName
import com.sd.lib.downloader.exception.DownloadExceptionIllegalUrl
import java.net.MalformedURLException
import java.net.URL
import java.security.MessageDigest

internal const val EXT_TEMP = "temp"
internal const val ETAG_TEMP_SUFFIX = ".etag.temp"
private const val MAX_EXTENSION_LENGTH = 10

/** 校验并解析 HTTP/HTTPS 下载地址，地址为空、格式非法或协议不支持时抛出 [DownloadExceptionIllegalUrl] */
internal fun parseHttpUrl(rawUrl: String): URL {
  if (rawUrl.isBlank()) {
    throw DownloadExceptionIllegalUrl.emptyUrl()
  }
  val url = try {
    URL(rawUrl)
  } catch (e: MalformedURLException) {
    throw DownloadExceptionIllegalUrl(rawUrl, e)
  }
  val protocol = url.protocol.lowercase()
  if (protocol != "http" && protocol != "https") {
    throw DownloadExceptionIllegalUrl("Unsupported protocol: $protocol")
  }
  if (url.host.isNullOrBlank()) {
    throw DownloadExceptionIllegalUrl("Missing host: $rawUrl")
  }
  return url
}

/** 解析目标保存文件名，[customFileName] 为 null 时复用摘要键 [key] 按 [url] 默认规则生成，非 null 但非法时抛出 [DownloadExceptionIllegalFileName] */
internal fun resolveTargetFileName(
  url: String,
  key: String = urlToKey(url),
  customFileName: String?,
): String {
  if (customFileName == null) {
    return formatTargetFileName(url = url, key = key)
  }
  if (!isValidDownloadFileName(customFileName)) {
    throw DownloadExceptionIllegalFileName("Illegal fileName: $customFileName")
  }
  return customFileName
}

/** 将下载地址映射为目标保存文件名（MD5 + 安全扩展名） */
internal fun urlToTargetFileName(url: String): String {
  return formatTargetFileName(url = url, key = urlToKey(url))
}

private fun formatTargetFileName(
  url: String,
  key: String,
): String {
  val ext = extractUrlExtension(url)
  return if (ext.isEmpty()) key else "$key.$ext"
}

/** 将下载地址映射为固定长度的唯一摘要键 */
internal fun urlToKey(url: String): String {
  return md5Hex(url)
}

/** 从 URL 路径末段提取合法扩展名，剥离查询参数与锚点并忽略保留扩展名 */
internal fun extractUrlExtension(url: String): String {
  val cleanUrl = url.substringBefore('#').substringBefore('?')
  val path = if ("://" in cleanUrl) {
    cleanUrl.substringAfter("://").substringAfter('/', "")
  } else {
    cleanUrl
  }
  val fileName = path.substringAfterLast('/')
  val dotIndex = fileName.lastIndexOf('.')
  if (dotIndex <= 0 || dotIndex == fileName.lastIndex) {
    return ""
  }
  val ext = fileName.substring(dotIndex + 1)
  return if (isSafeDownloadExtension(ext)) ext else ""
}

internal fun keyToTempFileName(key: String): String {
  return "$key.$EXT_TEMP"
}

internal fun keyToEtagFileName(key: String): String {
  return "$key$ETAG_TEMP_SUFFIX"
}

/** 判断 [name] 是否为合法的下载目标文件名（单层有效文件名且不使用保留临时后缀） */
internal fun isValidDownloadFileName(name: String): Boolean {
  return isValidSingleFileName(name) && !isTempFileName(name)
}

internal fun isTempFileName(name: String): Boolean {
  val dotIndex = name.lastIndexOf('.')
  if (dotIndex < 0) return false
  return name.substring(dotIndex + 1).equals(EXT_TEMP, ignoreCase = true)
}

private fun isSafeDownloadExtension(ext: String): Boolean {
  return ext.length in 1..MAX_EXTENSION_LENGTH &&
    !ext.equals(EXT_TEMP, ignoreCase = true) &&
    ext.all(::isAsciiLetterOrDigit)
}

internal fun isValidSingleFileName(name: String): Boolean {
  return name.isNotBlank() &&
    name != "." &&
    name != ".." &&
    name.all(::isValidFileNameChar)
}

private fun isValidFileNameChar(ch: Char): Boolean {
  if (ch.code <= 0x1F || ch.code == 0x7F) return false
  return when (ch) {
    '/', '\\', ':', '*', '?', '"', '<', '>', '|' -> false
    else -> true
  }
}

private fun isAsciiLetterOrDigit(ch: Char): Boolean {
  return ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
}

private fun md5Hex(input: String): String {
  val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
  return buildString(digest.size * 2) {
    for (byte in digest) {
      val value = byte.toInt() and 0xff
      if (value < 0x10) {
        append('0')
      }
      append(Integer.toHexString(value))
    }
  }
}
