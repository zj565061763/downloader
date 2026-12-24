package com.sd.lib.downloader.internal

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
    } catch (e: IOException) {
      currentCoroutineContext().ensureActive()
      throw DownloadExceptionHttp(cause = e)
    }
  }

  private suspend fun executeTransfer(params: Params) {
    parseHttpUrl(params.url)
    val tempFile = params.workspace.tempFile
    val etagFile = params.workspace.etagFile
    val existingBytes = if (params.preferBreakpoint && tempFile.isFile) tempFile.length() else 0L
    val validator = if (existingBytes > 0L) readValidator(etagFile) else null

    // 1. 存在有效临时文件时优先发起 Range + If-Range 断点续传请求
    if (existingBytes > 0L) {
      val rangeRequest = buildTransportRequest(
        params = params,
        rangeStart = existingBytes,
        ifRange = validator,
      )
      var completed = false
      transport.execute(rangeRequest) { response ->
        when (val code = response.code) {
          HttpURLConnection.HTTP_PARTIAL -> {
            saveValidatorIfNeeded(params, response, keepExistingWhenAbsent = true)
            writePartialBody(response = response, tempFile = tempFile, existingBytes = existingBytes, onProgress = params.onProgress)
            completed = true
          }
          HttpURLConnection.HTTP_OK -> {
            saveValidatorIfNeeded(params, response, keepExistingWhenAbsent = false)
            writeFullBody(response = response, tempFile = tempFile, onProgress = params.onProgress)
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

    // 2. 无断点或遇到 416 时执行从头开始的全量下载
    val fullRequest = buildTransportRequest(
      params = params,
      rangeStart = 0L,
      ifRange = null,
    )
    transport.execute(fullRequest) { response ->
      if (response.code != HttpURLConnection.HTTP_OK) {
        throw DownloadExceptionHttpResponseCode(response.code)
      }
      saveValidatorIfNeeded(params, response, keepExistingWhenAbsent = false)
      writeFullBody(response = response, tempFile = tempFile, onProgress = params.onProgress)
    }
  }
}

private fun buildTransportRequest(
  params: HttpTransferRunner.Params,
  rangeStart: Long,
  ifRange: String?,
): HttpTransport.Request {
  val mergedHeaders = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
  mergedHeaders["Accept-Encoding"] = "identity"
  mergedHeaders.putAll(params.headers)
  if (rangeStart > 0L) {
    mergedHeaders["Range"] = "bytes=$rangeStart-"
    if (!ifRange.isNullOrEmpty()) {
      mergedHeaders["If-Range"] = ifRange
    }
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

/** 从头覆写完整响应流并校验字节数与 Content-Length 一致 */
private suspend fun writeFullBody(
  response: HttpTransport.Response,
  tempFile: File,
  onProgress: (total: Long, current: Long) -> Unit,
) {
  val contentLength = parseContentLength(response)
  response.body.use { input ->
    FileOutputStream(tempFile, false).use { output ->
      val copied = input.copyStreamTo(
        writeChunk = { buffer, count -> output.write(buffer, 0, count) },
        onCopied = { totalCopied -> onProgress(contentLength, totalCopied) },
      )
      verifyExpectedLength(expectedBytes = contentLength, copiedBytes = copied)
      output.flush()
      runCatching { output.fd.sync() }
    }
  }
}

/** 从断点偏移处追加写入增量响应流并校验字节数完整性 */
private suspend fun writePartialBody(
  response: HttpTransport.Response,
  tempFile: File,
  existingBytes: Long,
  onProgress: (total: Long, current: Long) -> Unit,
) {
  val partLength = parseContentLength(response)
  val totalLength = if (partLength >= 0L) existingBytes + partLength else -1L
  response.body.use { input ->
    RandomAccessFile(tempFile, "rw").use { output ->
      output.seek(existingBytes)
      val copied = input.copyStreamTo(
        writeChunk = { buffer, count -> output.write(buffer, 0, count) },
        onCopied = { partCopied -> onProgress(totalLength, existingBytes + partCopied) },
      )
      verifyExpectedLength(expectedBytes = partLength, copiedBytes = copied)
      runCatching { output.fd.sync() }
    }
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

private fun verifyExpectedLength(expectedBytes: Long, copiedBytes: Long) {
  if (expectedBytes >= 0L && copiedBytes != expectedBytes) {
    throw DownloadExceptionHttp("Unexpected EOF: expected $expectedBytes bytes, got $copiedBytes bytes")
  }
}

/** 提取用于 If-Range 的强 ETag 或 Last-Modified 校验标识并持久化到伴随文件 */
private fun saveValidatorIfNeeded(
  params: HttpTransferRunner.Params,
  response: HttpTransport.Response,
  keepExistingWhenAbsent: Boolean,
) {
  val etagFile = params.workspace.etagFile
  if (!params.preferBreakpoint) {
    etagFile.delete()
    return
  }
  val strongEtag = response.header("ETag")
    ?.trim()
    ?.takeIf { it.isNotEmpty() && !it.startsWith("W/", ignoreCase = true) }
  val validator = strongEtag ?: response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
  if (validator != null) {
    runCatching { etagFile.writeText(validator) }
  } else if (!keepExistingWhenAbsent) {
    etagFile.delete()
  }
}

private fun readValidator(etagFile: File): String? {
  if (!etagFile.isFile) return null
  return runCatching { etagFile.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
}

private fun parseContentLength(response: HttpTransport.Response): Long {
  return response.header("Content-Length")
    ?.trim()
    ?.toLongOrNull()
    ?.takeIf { it >= 0L }
    ?: -1L
}
