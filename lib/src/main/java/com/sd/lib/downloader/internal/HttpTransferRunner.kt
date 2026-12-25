package com.sd.lib.downloader.internal

import com.sd.lib.downloader.exception.DownloadException
import com.sd.lib.downloader.exception.DownloadExceptionEmptyFile
import com.sd.lib.downloader.exception.DownloadExceptionHttp
import com.sd.lib.downloader.exception.DownloadExceptionHttpResponseCode
import com.sd.lib.downloader.transport.HttpTransport
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.util.TreeMap
import kotlin.time.Duration

private const val HTTP_RANGE_NOT_SATISFIABLE = 416
private const val BYTES_UNIT_PREFIX = "bytes "

/** HTTP 断点协议与文件流落盘执行器，在任意 [HttpTransport] 之上统一提供 Range/If-Range 校验与完整性保护 */
internal class HttpTransferRunner(
  private val transport: HttpTransport,
) {
  class Params(
    val url: String,
    val headers: Map<String, String>,
    val workspace: DownloadStore.Workspace,
    val preferBreakpoint: Boolean,
    val connectTimeout: Duration,
    val readTimeout: Duration,
    val onProgress: (total: Long, current: Long) -> Unit,
  )

  suspend fun transfer(params: Params) {
    try {
      executeTransfer(params)
    } catch (e: LocalFileIoException) {
      currentCoroutineContext().ensureActive()
      throw DownloadException(cause = e.cause)
    } catch (e: IOException) {
      currentCoroutineContext().ensureActive()
      throw DownloadExceptionHttp(cause = e)
    }
  }

  private suspend fun executeTransfer(params: Params) {
    val tempFile = params.workspace.tempFile
    val etagFile = params.workspace.etagFile
    val existingBytes = if (params.preferBreakpoint && tempFile.isFile) tempFile.length() else 0L
    val strongEtag = if (existingBytes > 0L) readStrongEtag(etagFile) else null

    // 1. 存在有效临时文件且具备强 ETag 时优先发起 Range + If-Range 断点续传请求
    if (existingBytes > 0L && strongEtag != null) {
      val rangeRequest = buildTransportRequest(params, existingBytes, strongEtag)
      var completed = false
      transport.execute(rangeRequest) { response ->
        when (val code = response.code) {
          HttpURLConnection.HTTP_PARTIAL -> {
            completed = writePartialBody(
              params = params,
              response = response,
              existingBytes = existingBytes,
              expectedEtag = strongEtag,
            )
          }
          HttpURLConnection.HTTP_OK -> {
            writeFullBody(params, response)
            completed = true
          }
          HTTP_RANGE_NOT_SATISFIABLE -> {
            tempFile.delete()
            etagFile.delete()
          }
          else -> {
            throw DownloadExceptionHttpResponseCode(code)
          }
        }
      }
      if (completed) {
        return
      }
    }

    // 2. 缺少强 ETag、206 未覆盖到文件末尾或遇到 416 时执行从头开始的全量下载
    val fullRequest = buildTransportRequest(params, 0L, null)
    transport.execute(fullRequest) { response ->
      if (response.code != HttpURLConnection.HTTP_OK) {
        throw DownloadExceptionHttpResponseCode(response.code)
      }
      writeFullBody(params, response)
    }
  }
}

private fun buildTransportRequest(
  params: HttpTransferRunner.Params,
  rangeStart: Long,
  ifRange: String?,
): HttpTransport.Request {
  val mergedHeaders = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
  mergedHeaders.putAll(params.headers)
  mergedHeaders["Accept-Encoding"] = "identity"
  if (rangeStart > 0L && ifRange != null) {
    mergedHeaders["Range"] = "bytes=$rangeStart-"
    mergedHeaders["If-Range"] = ifRange
  } else {
    mergedHeaders.remove("Range")
    mergedHeaders.remove("If-Range")
  }
  return HttpTransport.Request(
    url = params.url,
    headers = mergedHeaders,
    connectTimeout = params.connectTimeout,
    readTimeout = params.readTimeout,
  )
}

/** 从头覆写完整响应流并校验字节数与 Content-Length 一致且非空 */
private suspend fun writeFullBody(
  params: HttpTransferRunner.Params,
  response: HttpTransport.Response,
) {
  val contentLength = parseContentLength(response)
  response.body.use { input ->
    if (contentLength == 0L) {
      throw DownloadExceptionEmptyFile()
    }
    runFileIo { FileOutputStream(params.workspace.tempFile, false) }.use { output ->
      saveStrongEtagIfNeeded(params, response)
      val copied = input.copyStreamTo(
        writeChunk = { buffer, count ->
          runFileIo { output.write(buffer, 0, count) }
        },
        onCopied = { totalCopied -> params.onProgress(contentLength, totalCopied) },
      )
      verifyExpectedLength(expectedBytes = contentLength, copiedBytes = copied)
      if (copied <= 0L) {
        throw DownloadExceptionEmptyFile()
      }
      runFileIo { output.flush() }
      runCatching { output.fd.sync() }
    }
  }
}

/** 从断点偏移处追加写入覆盖至末尾的增量响应流，临时文件长度变更、ETag 变更或响应仅为前缀子区间时返回 false 由调用方回退全量下载 */
private suspend fun writePartialBody(
  params: HttpTransferRunner.Params,
  response: HttpTransport.Response,
  existingBytes: Long,
  expectedEtag: String,
): Boolean {
  val partLength = resolvePartialPartLength(response, existingBytes, expectedEtag) ?: return false
  if (!params.workspace.tempFile.isFile) {
    return false
  }
  val totalLength = existingBytes + partLength
  runFileIo { RandomAccessFile(params.workspace.tempFile, "rw") }.use { output ->
    if (runFileIo { output.length() } != existingBytes) {
      return false
    }
    runFileIo { output.seek(existingBytes) }
    response.body.use { input ->
      val copied = input.copyStreamTo(
        writeChunk = { buffer, count ->
          runFileIo { output.write(buffer, 0, count) }
        },
        onCopied = { partCopied -> params.onProgress(totalLength, existingBytes + partCopied) },
      )
      verifyExpectedLength(expectedBytes = partLength, copiedBytes = copied)
    }
    runCatching { output.fd.sync() }
  }
  return true
}

/** 解析并校验 206 响应的 ETag、Content-Range 与 Content-Length，需回退全量下载时返回 null */
private fun resolvePartialPartLength(
  response: HttpTransport.Response,
  existingBytes: Long,
  expectedEtag: String,
): Long? {
  if (parseStrongEtag(response.header("ETag")) != expectedEtag) {
    return null
  }

  val rawRange = response.header("Content-Range")?.trim()
    ?: throw DownloadExceptionHttp("Missing Content-Range in 206 response")
  if (!rawRange.startsWith(BYTES_UNIT_PREFIX, ignoreCase = true)) {
    throw DownloadExceptionHttp("Invalid Content-Range: $rawRange")
  }

  val spec = rawRange.substring(BYTES_UNIT_PREFIX.length).trim()
  val slashIndex = spec.indexOf('/')
  val dashIndex = spec.indexOf('-')
  if (dashIndex <= 0 || slashIndex <= dashIndex + 1 || slashIndex == spec.lastIndex) {
    throw DownloadExceptionHttp("Invalid Content-Range: $rawRange")
  }

  val start = parseNonNegativeDigits(spec.substring(0, dashIndex))
    ?: throw DownloadExceptionHttp("Invalid Content-Range start: $rawRange")
  val end = parseNonNegativeDigits(spec.substring(dashIndex + 1, slashIndex))
    ?: throw DownloadExceptionHttp("Invalid Content-Range end: $rawRange")
  if (start != existingBytes || end < start || end == Long.MAX_VALUE) {
    throw DownloadExceptionHttp("Invalid Content-Range bounds for offset $existingBytes: $rawRange")
  }

  val rangeLength = end - start + 1L
  val contentLength = parseContentLength(response)
  if (contentLength >= 0L && contentLength != rangeLength) {
    throw DownloadExceptionHttp("Content-Length ($contentLength) mismatches Content-Range ($rawRange)")
  }

  val totalToken = spec.substring(slashIndex + 1)
  if (totalToken == "*") {
    return null
  }
  val total = parseNonNegativeDigits(totalToken)
    ?: throw DownloadExceptionHttp("Invalid Content-Range total: $rawRange")
  if (end >= total) {
    throw DownloadExceptionHttp("Invalid Content-Range total for bounds: $rawRange")
  }
  if (end + 1L < total) {
    return null
  }
  return rangeLength
}

private fun verifyExpectedLength(expectedBytes: Long, copiedBytes: Long) {
  if (expectedBytes >= 0L && copiedBytes != expectedBytes) {
    throw DownloadExceptionHttp("Unexpected EOF: expected $expectedBytes bytes, got $copiedBytes bytes")
  }
}

/** 提取用于 If-Range 的强 ETag 并持久化到伴随文件，无强 ETag 或未启用断点时清理伴随文件 */
private fun saveStrongEtagIfNeeded(
  params: HttpTransferRunner.Params,
  response: HttpTransport.Response,
) {
  val etagFile = params.workspace.etagFile
  val strongEtag = if (params.preferBreakpoint) {
    parseStrongEtag(response.header("ETag"))
  } else {
    null
  }
  if (strongEtag != null) {
    runCatching { etagFile.writeText(strongEtag) }
  } else {
    etagFile.delete()
  }
}

/** 判断工作区是否具备可续传的非空临时文件与有效强 ETag */
internal fun hasResumableBreakpoint(workspace: DownloadStore.Workspace): Boolean {
  return workspace.tempFile.isFile &&
    workspace.tempFile.length() > 0L &&
    readStrongEtag(workspace.etagFile) != null
}

private fun readStrongEtag(etagFile: File): String? {
  if (!etagFile.isFile) return null
  return parseStrongEtag(runCatching { etagFile.readText() }.getOrNull())
}

private fun parseStrongEtag(raw: String?): String? {
  val trimmed = raw?.trim() ?: return null
  if (trimmed.length < 2 || !trimmed.startsWith('"') || !trimmed.endsWith('"')) {
    return null
  }
  if (trimmed.indexOf('"', 1) != trimmed.lastIndex) {
    return null
  }
  if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) {
    return null
  }
  return trimmed
}

private fun parseContentLength(response: HttpTransport.Response): Long {
  val raw = response.header("Content-Length")?.trim()
  if (raw.isNullOrEmpty()) return -1L
  return parseNonNegativeDigits(raw)
    ?: throw DownloadExceptionHttp("Invalid Content-Length: $raw")
}

private class LocalFileIoException(override val cause: IOException) : Exception(cause)

private inline fun <T> runFileIo(block: () -> T): T {
  return try {
    block()
  } catch (e: IOException) {
    throw LocalFileIoException(e)
  }
}

private suspend inline fun InputStream.copyStreamTo(
  writeChunk: (buffer: ByteArray, count: Int) -> Unit,
  onCopied: (totalCopied: Long) -> Unit,
): Long {
  var totalCopied = 0L
  val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
  while (true) {
    currentCoroutineContext().ensureActive()
    val readCount = read(buffer)
    if (readCount < 0) {
      break
    }
    currentCoroutineContext().ensureActive()
    writeChunk(buffer, readCount)
    totalCopied += readCount
    onCopied(totalCopied)
  }
  currentCoroutineContext().ensureActive()
  return totalCopied
}

private fun parseNonNegativeDigits(text: String): Long? {
  if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
  return text.toLongOrNull()
}
