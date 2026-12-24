[![Maven Central](https://img.shields.io/maven-central/v/io.github.zj565061763.android/downloader)](https://central.sonatype.com/search?q=g:io.github.zj565061763.android+downloader)
[![JitPack](https://jitpack.io/v/zj565061763/downloader.svg)](https://jitpack.io/#zj565061763/downloader)

# 特性

- 按子目录隔离作用域：`Downloader.dirname(name)` 的任务状态、`Flow` 与文件管理严格限定在该子目录内，互不串台
- 纯 Kotlin 协程原生设计：使用 `data class` 默认参数、`Duration` 超时、`await` 挂起下载与 `downloadInfoFlow` 响应式状态流
- 安全断点续传：默认启用系统标准 HTTPS 证书校验，断点续传自动校验服务端 `ETag` / `Last-Modified`，远端文件更新时自动全量重下
- 纯粹传输层扩展与多实例支持：内置零第三方网络库依赖的 `HttpUrlTransport`，通过 `HttpTransport` 接入 `OkHttp` 时无需重写断点与落盘逻辑；支持通过 `DownloaderClient` 创建多套独立配置实例

# Gradle

```kotlin
// Maven Central
implementation("io.github.zj565061763.android:downloader:$version")

// JitPack
implementation("com.github.zj565061763:downloader:$version")

// 需显式引入协程依赖
implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:$coroutines_version")
```

# 初始化

```kotlin
// 全局默认实例初始化
DownloaderConfig.init(
  DownloaderConfig(
    context = this,
    isDebug = true,
    maxConcurrentTasks = 3,
  )
)

// 按需创建独立配置实例（可选）
val customClient = DownloaderClient(
  DownloaderConfig(
    context = this,
    maxConcurrentTasks = 1,
    transport = customTransport,
  )
)
val modelDownloader = customClient.dirname("model")
```

# 下载示例

```kotlin
private val _downloader = Downloader.dirname("apk")

// 监听当前子目录指定 URL 的状态流（也可使用 downloadInfoFlow() 监听该子目录全部任务）
lifecycleScope.launch {
  _downloader.downloadInfoFlowOf(downloadUrl).collect { info ->
    // 处理 Initialized / Progress / Success / Cancelled / Error
  }
}

// 方式一：提交任务并挂起等待结果
lifecycleScope.launch {
  val request = DownloadRequest(
    url = downloadUrl,
    preferBreakpoint = true,
    overwrite = false,
    connectTimeout = 10.seconds,
  )
  _downloader.await(request)
    .onSuccess { file -> }
    .onFailure { error -> }
}

// 方式二：仅异步提交或取消任务
_downloader.submit(DownloadRequest(url = downloadUrl, preferBreakpoint = true))
_downloader.cancel(downloadUrl)
```

# 核心接口

```kotlin
interface Downloader {
  /** 当前下载器对应的子目录名称 */
  val dirname: String

  /** 监听当前子目录所有下载任务的状态流 */
  fun downloadInfoFlow(): Flow<DownloadInfo>

  /** 监听当前子目录指定 [url] 的下载状态流，订阅时若任务正在进行中会立即发送一次当前活跃状态 */
  fun downloadInfoFlowOf(url: String): Flow<DownloadInfo>

  /**
   * 提交下载任务
   * @return 任务提交成功或已在下载中返回 true，下载地址为空返回 false
   */
  fun submit(request: DownloadRequest): Boolean

  /**
   * 提交下载任务并挂起等待结果
   * @param request 下载请求
   * @param cancelOnCoroutineCancellation 当前协程取消时是否联动取消下载任务，默认 false
   */
  suspend fun await(
    request: DownloadRequest,
    cancelOnCoroutineCancellation: Boolean = false,
  ): Result<File>

  /** 取消指定 [url] 的下载任务 */
  fun cancel(url: String)

  /** 取消当前子目录所有进行中的下载任务 */
  fun cancelAll()

  /** 指定 [url] 是否有进行中的下载任务 */
  fun hasTask(url: String): Boolean

  /** 获取指定 [url] 进行中的下载状态，无任务时返回 null */
  fun getDownloadInfo(url: String): ActiveDownloadInfo?

  /** 获取指定 [url] 已下载完成的文件，不存在时返回 null */
  fun getDownloadFile(url: String): File?

  /** 访问当前子目录的文件管理作用域 */
  fun <T> downloadDir(block: DownloadDirScope.() -> T): T

  companion object {
    /** 获取子目录名称为 [name] 的下载器实例，[name] 为空时默认使用 "default" */
    fun dirname(name: String = "default"): Downloader
  }
}
```

```kotlin
sealed interface DownloadInfo {
  val url: String

  /** 任务已初始化（等待并发槽或建立连接中） */
  data class Initialized(override val url: String) : DownloadInfo, ActiveDownloadInfo

  /** 下载传输中 */
  data class Progress(
    override val url: String,
    val total: Long,
    val current: Long,
    val progress: Float,
  ) : DownloadInfo, ActiveDownloadInfo

  /** 下载成功 */
  data class Success(
    override val url: String,
    val file: File,
  ) : DownloadInfo

  /** 下载已取消 */
  data class Cancelled(override val url: String) : DownloadInfo

  /** 下载失败 */
  data class Error(
    override val url: String,
    val exception: DownloadException,
  ) : DownloadInfo
}

sealed interface ActiveDownloadInfo : DownloadInfo
```

```kotlin
interface DownloadDirScope {
  /** 删除子目录下所有未在使用中的临时文件，返回删除的个数 */
  fun deleteTempFiles(): Int

  /** 删除子目录下所有已完成的下载文件（不含临时文件），返回删除的个数 */
  fun deleteDownloadFiles(): Int

  /** 删除除 [url] 对应文件外的所有已完成下载文件，返回删除的个数 */
  fun deleteDownloadFilesExcept(url: String): Int

  /** 根据文件名 [name] 获取已存在的下载文件，不存在时返回 null */
  fun getFileByName(name: String): File?

  /**
   * 将 [file] 移动到当前下载子目录并命名为 [name]（为空时沿用原文件名），目标已存在时覆盖。
   *
   * 若 [file] 不存在，或源文件、目标文件的扩展名为保留的 `temp`，则返回 null。
   */
  fun takeFile(file: File, name: String = ""): File?
}
```
