package com.sd.demo.downloader

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.sd.demo.downloader.databinding.SampleDownloadBinding
import com.sd.lib.downloader.DownloadInfo
import com.sd.lib.downloader.DownloadProgressStrategy
import com.sd.lib.downloader.DownloadRequest
import com.sd.lib.downloader.Downloader
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

class SampleDownload : ComponentActivity() {
  private val _binding by lazy { SampleDownloadBinding.inflate(layoutInflater) }
  private val _downloadUrl = "https://dldir1v6.qq.com/weixin/android/weixin8063android2920_0x28003f33_arm64.apk"

  /** 获取子目录下载器 */
  private val _downloader = Downloader.dirname("apk")

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(_binding.root)
    _binding.btnStartDownload.setOnClickListener {
      startDownload()
      logMsg { "hasTask:${_downloader.hasTask(_downloadUrl)}" }
    }
    _binding.btnCancelDownload.setOnClickListener {
      cancelDownload()
    }
    _binding.btnDeleteFiles.setOnClickListener {
      deleteFiles()
    }

    lifecycleScope.launch {
      _downloader.downloadInfoFlowOf(_downloadUrl).collect { info ->
        updateDownloadInfo(info)
        when (info) {
          is DownloadInfo.Error -> {
            logMsg { "$info desc:${info.exception.getDesc(this@SampleDownload)}" }
            logMsg { "hasTask:${_downloader.hasTask(_downloadUrl)}" }
          }
          else -> logMsg { info.toString() }
        }
      }
    }
  }

  /** 开始下载 */
  private fun startDownload() {
    val request = DownloadRequest(
      url = _downloadUrl,
      preferBreakpoint = true,
      connectTimeout = 10.seconds,
      progressStrategy = DownloadProgressStrategy.WhenProgressIncreased(increased = 1f),
    )
    _downloader.submit(request)
  }

  /** 取消下载任务 */
  private fun cancelDownload() {
    _downloader.cancel(_downloadUrl)
  }

  /** 更新下载信息 */
  private fun updateDownloadInfo(info: DownloadInfo) {
    val text = when (info) {
      is DownloadInfo.Initialized -> "开始下载"
      is DownloadInfo.Progress -> "${info.progress.toInt()}%"
      is DownloadInfo.Success -> "下载成功:${info.file}"
      is DownloadInfo.Cancelled -> "已取消下载"
      is DownloadInfo.Error -> "下载失败:${info.exception.getDesc(this@SampleDownload)}"
    }
    _binding.tvProgress.text = text
  }

  private fun deleteFiles() {
    _downloader.downloadDir {
      deleteTempFiles().also { count ->
        logMsg { "deleteTempFiles count:$count" }
      }
      deleteDownloadFiles().also { count ->
        logMsg { "deleteDownloadFiles count:$count" }
      }
    }
  }

  override fun onDestroy() {
    super.onDestroy()
    cancelDownload()
    deleteFiles()
  }
}
