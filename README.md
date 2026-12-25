[![Maven Central](https://img.shields.io/maven-central/v/io.github.zj565061763.android/downloader)](https://central.sonatype.com/search?q=g:io.github.zj565061763.android+downloader)
[![JitPack](https://jitpack.io/v/zj565061763/downloader.svg)](https://jitpack.io/#zj565061763/downloader)

# 特性

- 按子目录隔离作用域：`Downloader.dirname(name)` 的任务状态、`Flow` 与文件管理严格限定在该子目录内，互不串台
- 纯 Kotlin 协程原生设计：提供 `Downloader.init(context) { ... }` 极简初始化、`data class` 请求默认参数、`Duration` 超时、`await` 挂起下载与 `downloadInfoFlow` 状态流
- 冷启动零主线程 I/O：下载目录与进程名推迟到首次访问下载目录时惰性解析并缓存，初始化期间不阻塞 `Application.onCreate`
- 安全断点续传与纯粹传输扩展：默认启用标准 HTTPS 证书校验，自动通过强 `ETag` 校验断点一致性；通过 `HttpTransport` 接入 `OkHttp` 时无需重写断点与落盘逻辑

# Gradle

```kotlin
// Maven Central
implementation("io.github.zj565061763.android:downloader:$version")

// JitPack
implementation("com.github.zj565061763:downloader:$version")

// 需显式引入协程依赖
implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:$coroutines_version")
```

# 关于

变更记录请看 [CHANGELOG.md](CHANGELOG.md)

# 初始化

```kotlin
// 默认初始化
Downloader.init(this)

// 自定义配置初始化
Downloader.init(this) {
  setDebug(true)
  setMaxConcurrentTasks(3)
  setConnectTimeout(10.seconds)
  setReadTimeout(15.seconds)
}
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
    fileName = null,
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
   * 提交下载任务，同一子目录下相同 [DownloadRequest.url] 已在进行中时直接复用该任务
   * @return 任务提交成功或已在下载中返回 true，下载地址为空返回 false
   */
  fun submit(request: DownloadRequest): Boolean

  /**
   * 提交下载任务并挂起等待结果，同一子目录下相同 [DownloadRequest.url] 已在进行中时直接等待并复用该任务结果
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

  /** 获取指定 [url] 按默认命名规则已下载完成的非空文件，不存在时返回 null；若下载时指定了自定义 [DownloadRequest.fileName]，请通过 [downloadDir] 的 [DownloadDirScope.getFileByName] 查询 */
  fun getDownloadFile(url: String): File?

  /** 在当前线程同步访问当前子目录的文件管理作用域 */
  fun <T> downloadDir(block: DownloadDirScope.() -> T): T

  companion object {
    /** 初始化下载器，首次初始化成功返回 true，已初始化过返回 false */
    fun init(
      context: Context,
      initBlock: DownloaderInitScope.() -> Unit = {},
    ): Boolean

    /** 获取子目录名称为 [name] 的下载器实例，[name] 为空时默认使用 "default" */
    fun dirname(name: String = "default"): Downloader
  }
}
```

```kotlin
data class DownloadRequest(
  /** 下载地址 */
  val url: String,
  /** 自定义目标文件名（不含路径，且不能使用保留扩展名 `temp`），为 null 时默认按 [url] 的 MD5 加扩展名命名 */
  val fileName: String? = null,
  /** 自定义 HTTP 请求头 */
  val headers: Map<String, String> = emptyMap(),
  /** 是否开启断点续传，开启后取消或失败时保留临时文件供下次续传 */
  val preferBreakpoint: Boolean = false,
  /** 目标文件已存在时是否重新下载并覆盖，为 false 时直接返回已有文件 */
  val overwrite: Boolean = false,
  /** 连接超时时间，为 null 时使用客户端默认配置 */
  val connectTimeout: Duration? = null,
  /** 读取超时时间，为 null 时使用客户端默认配置 */
  val readTimeout: Duration? = null,
  /** 进度通知策略，为 null 时使用客户端默认配置 */
  val progressStrategy: DownloadProgressStrategy? = null,
)
```

```kotlin
interface DownloaderInitScope {
  /** 设置是否开启调试日志（Log tag: FDownloader），默认 false */
  fun setDebug(debug: Boolean)

  /** 设置获取下载根目录的方法，首次访问下载目录时惰性调用 */
  fun setDirectory(directory: () -> File?)

  /** 设置全局最大并发下载任务数，默认 3 */
  fun setMaxConcurrentTasks(maxConcurrentTasks: Int)

  /** 设置默认连接超时时间，默认 10 秒 */
  fun setConnectTimeout(timeout: Duration)

  /** 设置默认读取超时时间，默认 15 秒 */
  fun setReadTimeout(timeout: Duration)

  /** 设置默认进度通知策略，默认每增长 1% 通知一次 */
  fun setProgressStrategy(strategy: DownloadProgressStrategy)

  /** 设置自定义 HTTP 传输实现，默认使用 [HttpUrlTransport] */
  fun setTransport(transport: HttpTransport)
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
  /** 获取子目录下所有已完成的非空下载文件列表（不含临时文件），目录不存在时返回空列表 */
  fun getDownloadFiles(): List<File>

  /** 根据文件名 [name] 获取已存在的非空下载文件，不存在时返回 null */
  fun getFileByName(name: String): File?

  /** 删除子目录下所有未在使用中的临时文件，返回删除的个数 */
  fun deleteTempFiles(): Int

  /** 删除子目录下满足 [predicate] 的已完成下载文件（不含临时文件），返回删除的个数 */
  fun deleteDownloadFiles(predicate: (File) -> Boolean = { true }): Int

  /** 删除除 [url] 默认命名文件外的所有已完成下载文件，返回删除的个数 */
  fun deleteDownloadFilesExcept(url: String): Int

  /**
   * 将非空 [file] 移动到当前下载子目录并命名为 [name]（为空时沿用原文件名），目标已存在时覆盖。
   *
   * 若 [file] 不存在或为空文件（0 字节），或源文件、目标文件的扩展名为保留的 `temp`，则返回 null。
   */
  fun takeFile(file: File, name: String = ""): File?
}
```
