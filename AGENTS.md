# AGENTS.md

## 项目概览

- `:lib` 是面向纯 Kotlin 协程设计的轻量级 Android 文件下载库（`namespace = com.sd.lib.downloader`，`minSdk = 21`）。
- `:app` 是演示下载、挂起等待、取消与目录文件接管（`takeFile`）的示例工程。
- `kotlinx-coroutines` 在 `:lib` 中声明为 `compileOnly`，发布时不强制传递协程版本，由宿主工程显式引入。

## 构建与验证命令

- 运行 `:lib` 单元测试与 Lint 检查：`./gradlew :lib:check`
- 构建 `:lib` Release AAR 与 `:app` Debug 安装包：`./gradlew :lib:assembleRelease :app:assembleDebug`
- 验证 `:app` Release R8 混淆构建：`./gradlew :app:assembleRelease -x :app:lintVitalRelease`（`app` 中 `lifecycle:2.9.3` 与 AGP `8.7.3` 自带 Lint 存在元数据兼容问题，验证混淆时跳过 `:app:lintVitalRelease`）

## 架构分层与模块职责

| 层级 | 文件 | 职责 |
|---|---|---|
| 门面与初始化配置 | `Downloader.kt`、`DownloaderInitScope.kt`、`DownloadRequest.kt`、`DownloadInfo.kt`、`DownloadDirScope.kt` | 定义唯一公开门面（`Downloader.init` + `Downloader.dirname`）、初始化 DSL 作用域、请求数据类、状态密封接口及目录文件管理作用域 |
| 运行时与任务协调 | `internal/DownloaderRegistry.kt`、`internal/DownloaderRuntime.kt`、`internal/DirectoryDownloader.kt`、`internal/TaskCoordinator.kt`、`internal/DownloadEventHub.kt` | 管理全局运行时注册表、协程作用域与并发信号量，协调单目录活跃任务去重、终态原子抢占、取消重下串行衔接，并通过 `MutableSharedFlow` 分发状态流 |
| 执行流水线与断点协议 | `internal/DownloadTaskRunner.kt`、`internal/HttpTransferRunner.kt`、`internal/ProgressThrottler.kt` | 处理本地已完成文件复用、并发信号量申请、进度节流、`Range`/`If-Range` 断点续传协议、`Content-Length` 完整性校验与原子重命名落盘 |
| 底层 HTTP 传输 SPI | `transport/HttpTransport.kt`、`transport/HttpUrlTransport.kt` | 抽象纯粹的单次 HTTP GET 请求与响应流消费；默认实现基于 `HttpURLConnection`，处理标准 TLS 校验、跨协议重定向与协程取消异步断连 |
| 目录存储与命名 | `internal/RootDirectoryProvider.kt`、`internal/DownloadStore.kt`、`internal/UrlFileNamer.kt`、`internal/DownloadLogger.kt` | 惰性解析并缓存根目录与安全进程目录，按子目录独立加锁管理目标文件与临时文件，剥离查询参数和锚点后提取安全扩展名并映射 MD5 文件名 |
| 异常体系 | `exception/DownloadException.kt`、`exception/DownloadExceptionHttp.kt` | 提供统一以 `DownloadExceptionXXXX` 命名的异常层级与本地化错误描述 |

## 核心实现约束

- **冷启动零主线程磁盘 I/O**：`Downloader.init` 与 `Downloader.dirname` 仅保存目录获取闭包，禁止在初始化时同步调用 `getExternalFilesDir`、`filesDir` 或读取进程名；所有路径解析推迟到首次访问 `DownloadStore` 时由 `RootDirectoryProvider` 惰性求值（下载任务在 `Dispatchers.IO` 触发，同步文件查询或管理方法在调用线程触发），返回非 `null` 后缓存，返回 `null` 或抛异常时不缓存以便下次重试。
- **多进程目录隔离规范**：进程名获取在系统服务异常或为空时回退读取 `/proc/self/cmdline`；进程名中的 `:` 必须替换为 `-`（避免与合法含 `_` 的进程名冲突），含 `/`、`\` 或为 `.`、`..` 时按未获取到进程名处理。
- **初始化原子性**：`Downloader.init` 在锁内执行 `initBlock`，`initBlock` 抛异常时必须保持未初始化状态，不残留半初始化数据；首次成功后重复调用返回 `false`。
- **子目录隔离**：每个 `dirname` 拥有独立的 `DirectoryDownloader`、`DownloadStore`、`TaskCoordinator` 与 `DownloadEventHub`，同一 `DownloaderRuntime` 下的各子目录仅共享协程作用域与 `Semaphore` 总并发上限。
- **单向锁顺序**：只允许按 `DownloadStore._lock -> TaskCoordinator._lock` 的顺序嵌套获取锁（例如 `deleteTempFiles` 查询活跃键），`TaskCoordinator._lock` 锁内禁止调用 `DownloadStore` 或触发外部逻辑。
- **单一终态裁决**：每个 `TaskSlot` 通过单一原子标记 `tryClaimTermination` 抢占终态，保证 `Success`、`Error`、`Cancelled` 严格互斥，且任务一旦被取消绝不再将临时文件提交为目标文件。
- **事件严格保序**：任务协程必须以 `CoroutineStart.LAZY` 创建，先通过 `emitInitializedOnce` 发出 `Initialized` 事件后再调用 `job.start()`，取消路径同样先确保已发出 `Initialized` 再发出 `Cancelled`。
- **取消重下文件串行化**：`cancel` 会立即将任务移出 `_activeTasks`，仍在读写区间的任务保留在 `_inFlightIo` 中直至流关闭及延迟临时文件清理完成，同一 URL 紧接着发起新任务时必须先在 `NonCancellable` 下等待上一读写区间收尾完毕，再读写对应的临时文件。
- **传输 SPI 与断点落盘分离**：公开的 `HttpTransport` 仅负责单次 HTTP 连接与响应流生命周期，`http`/`https` 地址合法性校验、断点续传协议（仅在存在强 `ETag` 时发送 `Range` + `If-Range`，并对 `206` 强制校验强 `ETag` 一致性、本地临时文件断点长度与 `Content-Range` 起点、区间长度及总长度，缺少或不一致强 `ETag`、请求期间临时文件被清理或长度变化、`200`、`206` 未覆盖到确定末尾（含总长 `*`）或 `416` 时回退全量下载，失败或取消时亦仅在同时具备非空临时文件与有效强 `ETag` 时保留断点文件）、`.etag.temp` 读写、截断检测与 `fd.sync()` 统一封装在内部执行层中，不向公开接口泄漏临时伴随文件。
- **原子落盘与目录保护**：`DownloadStore` 提交或 `takeFile` 覆盖目标文件时仅通过同目录 `renameTo` 原子替换（目标文件或下载子目录路径已被异类目录/文件占用时直接拒绝，`deleteTempFiles` 亦仅删除普通文件，严禁 `deleteRecursively` 误删已有目录或覆盖删除非预期文件）；`commitWorkspace` 在存储锁内原子检查 `overwrite = false`，并发落盘同名文件时保留先完成的目标文件并清理后完成任务的临时文件。
- **网络安全与断连线程约束**：`HttpUrlTransport` 必须使用系统默认 HTTPS 证书与主机名校验（禁止信任所有证书），跨域重定向（协议、主机或端口变化）时自动剥离 `Authorization`、`Proxy-Authorization` 与 `Cookie` 鉴权头；协程取消时通过 `Dispatchers.IO.dispatch` 异步执行 `connection.disconnect()`，避免阻塞调用方线程或触发 `NetworkOnMainThreadException`。
- **URL 扩展名与目标文件命名**：未指定 `DownloadRequest.fileName` 时，URL 映射文件名前先剥离 `#fragment` 与 `?query`，仅从路径末段提取长度 1~10 的字母数字扩展名并生成 `<md5>.<ext>`；指定非 `null` 的 `fileName` 时直接作为目标保存文件名（临时文件与断点伴随文件仍按 URL 摘要键隔离），若 `fileName` 为空白、`.`/`..`、含控制字符（`0x00..0x1F`、`0x7F`）或路径/FAT 保留字符（`/`、`\`、`:`、`*`、`?`、`"`、`<`、`>`、`|`）则在执行入口直接以 `DownloadExceptionIllegalFileName` 失败，禁止静默回退默认 MD5 命名。
- **非空有效文件契约**：所有已完成目标文件必须非空（`length > 0`）；HTTP `200` 响应流为 0 字节（含 `Content-Length: 0` 或无长度头空流）时直接清理无用临时文件并以 `DownloadExceptionEmptyFile` 失败，`getDownloadFile`、`getFileByName`、`getDownloadFiles`、`takeFile` 及 `overwrite = false` 缓存复用统一忽略或拒绝 0 字节文件（遇到残留 0 字节目标文件时自动覆盖自愈），`deleteDownloadFiles` 与 `deleteDownloadFilesExcept` 仍清理包含 0 字节残留文件在内的所有非临时文件（`deleteDownloadFilesExcept` 仅豁免非空有效目标文件）。
- **保留临时后缀**：`temp` 为保留扩展名（主临时文件 `<md5>.temp` 与断点校验伴随文件 `<md5>.etag.temp` 共用），目标下载文件、`DownloadRequest.fileName` 与 `takeFile` 均禁止使用 `temp` 后缀，`DownloadDirScope.getDownloadFiles` 与 `deleteDownloadFiles` 严格屏蔽临时文件。
- **纯 Kotlin API 风格**：对外保持纯 Kotlin 惯用写法（`DownloaderInitScope` 配置块、`data class` 默认参数、`Duration`、`Flow`、`Result`、`fun interface`），不引入 `Builder`、传统回调注册接口或 `@Jvm*` 注解。
- **异常命名规范**：所有下载异常子类统一以 `DownloadExceptionXXXX` 前缀命名。

## 设计取舍与审查免报项

以下设计均属结合真实场景的刻意取舍，代码审查时不再作为问题报告：

- **断点续传不绑定重定向最终 URL**：断点校验仅依赖入口 URL 对应的强 `ETag`，不记录或比对重定向后的最终响应 URL，避免破坏 CDN 动态节点调度与临时预签名刷新场景下的正常续传，同时保持公开 `HttpTransport` 接口纯粹。
- **`fd.sync()` 尽力刷盘**：真实写入错误已由 `write`/`flush`/`close` 同步捕获并终止提交，而部分 Android 外部存储 FUSE 或定制挂载层不支持 `fsync` 会抛出 `SyncFailedException`，因此 `output.fd.sync()` 统一用 `runCatching` 包裹做尽力刷盘，不作为提交硬条件。
- **`takeFile` 拷贝回退尽力删源文件**：`copyAndReplaceAtomically` 在目标文件原子替换成功后即返回目标 `File`，后续 `source.delete()` 仅做尽力清理，不因源目录不可写导致删除失败而返回 `null` 误导调用方，也不为此扩大 `File?` 返回类型。
- **同子目录同 `url` 活跃任务直接复用**：单个 `dirname` 内 `url` 为活跃任务唯一主键，同一 `url` 正在下载时后续 `submit`/`await` 直接复用进行中的任务与结果（忽略后发请求的 `fileName`、`headers` 等参数差异），不额外报错以免污染进行中任务的 `url` 状态流或引入冗余冲突状态。
- **同名子目录冲突仅在落盘时拦截**：下载子目录由库专属管理且不创建子目录，目标文件名与已有子目录重名仅在 `commitWorkspace` 原子重命名阶段拒绝并返回 `DownloadExceptionRenameFile`，不在 `prepareWorkspace` 预先增加额外磁盘检查分支。
- **`deleteTempFiles` 按任务粒度计数且对外隐藏内部收尾细节**：返回值统计本次立即删除与已登记待流关闭后自动删除的主临时文件数（`.etag.temp` 伴随文件不单独计数），公开 KDoc 与 `README.md` 保持简洁，不向使用者暴露内部伴随文件与异步延迟清理细节。
- **`dirname` 保持原始大小写不做归一化或磁盘探测**：`Downloader.dirname` 按调用方传入的名称原样区分实例（仅做 `trim` 与合法单层名称校验），不强制转换大小写以免破坏 Android 大小写敏感目录（如 `filesDir`）下的历史文件路径兼容性，亦不在 `dirname` 阶段访问磁盘探测大小写不敏感冲突以严守冷启动零 I/O 约束。
- **强制请求 `Accept-Encoding: identity` 但不拦截响应 `Content-Encoding`**：请求头统一强制覆盖为 `Accept-Encoding: identity` 以避免动态传输压缩破坏原始字节流与 `Range` 偏移，但响应侧不拒绝携带 `Content-Encoding` 的响应，避免误伤对象存储（如 OSS/S3）配置了静态 `Content-Encoding` 元数据的文件原样下载。
- **`cancel`/`cancelAll` 锁外发送取消事件不引入每 URL 事件排队锁**：`cancel` 与 `cancelAll` 在锁内移除活跃任务后于锁外依次发送 `Cancelled` 事件，严守锁内不触发外部事件分发的原则，不为 `cancelAll` 未返回期间并发抢发整批 `submit` 的苛刻时序引入额外同步锁或排队状态。
- **`DownloadEventHub` 保持无界 `MutableSharedFlow` 保序广播**：使用单一 `MutableSharedFlow(extraBufferCapacity = Int.MAX_VALUE)` 严格保证 `Initialized -> Progress -> 终态` 保序且不丢终态事件（默认 `1%` 进度节流单任务最多约 100 条事件），不为显式开启 `Always` 且下游暂停消费的反模式引入可能丢终态的 `DROP_OLDEST` 或复杂多订阅者优先级队列。
- **调试日志默认关闭且开启后输出完整 URL**：`isDebug` 默认为 `false`（生产默认零日志），开发者显式调用 `setDebug(true)` 旨在排查具体请求与鉴权参数问题，不对调试日志中的 URL 做摘要替换或参数裁剪以免丧失可调试性。
- **`ProgressThrottler` 采用轻量 `Float` 近似节流**：进度事件仅用于 UI 刷新限流（下载完成始终以 `DownloadInfo.Success` 或 `await` 返回为准），保持现有 `Float` 百分比计算，不为消除微小二进制浮点舍入误差引入额外高精度运算。
- **`.etag.temp` 伴随文件尽力持久化**：`.etag.temp` 与主临时文件位于同一私有子目录，全量写入时对伴随文件的更新或清理做尽力持久化，不为人为单独篡改伴随文件权限或目录类型的构造场景中断主文件下载。
- **`parseHttpUrl` 仅做轻量协议与非空主机预检**：入口与重定向 URL 校验依托 `java.net.URL` 仅检查 `http`/`https` 协议及非空 `host`，深层主机名与端口合法性交由底层传输建连处理，不引入严格 `URI` 或复杂主机名解析以免误伤未编码中文路径、特殊查询参数或含下划线的内网主机地址。
- **`DownloadRequest.headers` 不做入队防御性深拷贝**：`DownloadRequest` 为不可变 `data class` 且 `headers` 声明为只读 `Map`，不为调用方提交异步请求后原地篡改外部 `MutableMap` 的反模式增加入队拷贝开销。
- **不默认注入 `Cache-Control: no-cache` 或设置 `useCaches = false`**：`DownloadRequest.overwrite` 仅控制下载器本地目标文件的复用与覆盖，而显式注入 `Cache-Control: no-cache` 或设置 `HttpURLConnection.useCaches = false`（底层同样自动发送 `Cache-Control: no-cache` 请求头）会穿透 CDN 与代理缓存策略，调用方若挂载了全局 `HttpResponseCache` 且需强制刷新可通过 `DownloadRequest.headers` 按需传入 `Cache-Control`。
- **本地文件流 `.use` 关闭不拆解包裹 `runFileIo`**：`FileOutputStream` 与 `RandomAccessFile` 无用户态缓冲，写入与刷盘错误已由 `runFileIo` 同步捕获，保持标准 `.use` 简洁关闭，不为本地 `close(fd)` 单独抛 `IOException` 的假想场景拆解手写 `try/finally`（亦避免外层包裹 `runFileIo` 误捕网络流读取异常）。
- **未消费响应体直接 `disconnect` 不额外关闭流**：`HttpUrlTransport` 在跟随重定向、非 `2xx` 失败或放弃 `206` 续传时统一通过 `disconnectAsync` 异步关闭底层连接（AOSP `HttpURLConnection` 固定为 HTTP/1.1 且已强制 `Accept-Encoding: identity`，`disconnect()` 直接关闭 Socket 且不产生 `GzipSource`），不为极罕见的全局 `HttpResponseCache` 缓存命中边缘场景额外打开并关闭 `inputStream`/`errorStream`，避免未就绪连接反向触发阻塞请求以及放弃 `206` 大流时触发底层 `Util.discard` 同步抽干阻塞。
- **`writeFullBody` 直接截断覆写不延迟到首块字节读取后**：携带 `Range` + `If-Range` 请求却进入 `200` 全量下载说明远端文件已变更或服务端不支持 `Range`（旧断点在协议上本已失效，而建连失败、响应头异常或 `206` 首字节读取超时均不会进入 `writeFullBody`），`writeFullBody` 在打开输出流时直接截断旧临时文件并同步更新 `.etag.temp` 以杜绝跨版本字节拼接，不为“收到无 `Content-Length` 的 `200` 头后恰在首字节前失败且假定旧断点仍可续传”的构造场景拆解首块预读逻辑。

## 测试覆盖对照

| 测试类 | 覆盖范围 |
|---|---|
| `DownloaderInitTest` | `Downloader.init` 首次/重复调用返回值、`initBlock` 异常回滚不残留、`init`/`dirname` 期间目录惰性不提前触发、目录返回 `null` 后恢复缓存，以及进程名 `cmdline` 回退与 `:` 转 `-` 路径消毒 |
| `UrlFileNamerTest` | 带查询参数/锚点的 URL 扩展名提取、无后缀 REST 接口、域名根路径、末尾 `/` 目录路径、保留 `.temp` 后缀过滤、中文路径解析、非 ASCII 扩展名过滤，以及自定义 `fileName` 合法解析与非法名称拦截 |
| `DownloadStoreTest` | 工作区原子覆盖/不覆盖提交与缺失保旧及伴随文件清理、0 字节文件查询忽略与接管拒绝及自愈覆盖、目录与文件同名冲突保护、`deleteTempFiles` 跳过活跃任务键与 `.temp` 子目录、`listDownloadFiles` 已完成文件枚举与临时文件/子目录过滤、带谓词 `deleteDownloadFiles` 与 `deleteDownloadFilesExcept`、`takeFile` 移动文件、跨挂载点临时文件原子替换及失败保旧与非法后缀/路径穿越拦截 |
| `DownloaderArchitectureTest` | 跨 `dirname` 同 URL 隔离、取消后立即 `await` 重下不串旧取消结果、取消后立即 `deleteTempFiles` 收尾清理断点临时文件、传输刚结束或等待目录锁提交前取消拦截落盘并清理非断点临时文件、缺少强 `ETag` 时中断自动清理无效断点临时文件、并发取消下 `Progress` 不晚于 `Cancelled` 与缓存瞬时命中下 `Initialized -> Success` 保序、`downloadInfoFlowOf` 进行中快照补发与防进度倒退去重及 URL 过滤、落盘提交失败异常收敛与槽位清理、自定义 `HttpTransport` 自动继承 `Range`/`If-Range` 断点续传与统一非法 URL 拦截、自定义 `fileName` 直接落盘与跨 URL 缓存复用及并发同名不覆盖、0 字节响应拦截清理与残留空目标文件默认自愈、非法自定义 `fileName` 零 I/O 统一拦截、`DownloadException.getDesc` 免混淆可读输出、`overwrite` 覆盖策略、跨目录并发上限、已取消协程调用 `await` 零副作用快速失败与调用协程取消解耦及联动取消 |
| `HttpUrlTransportAndTransferTest` | `206` 断点续传、请求期间临时文件被清理回退、`Content-Range` 校验及合法子区间回退全量下载、仅使用强 `ETag` 续传并忽略弱 `ETag`/`Last-Modified` 防版本拼接、远端 `ETag` 变更 `200` 全量重写及截断前异常保旧 `ETag`、`416` 自动回退、同源/跨域 `302` 重定向鉴权头处理与强制 `Accept-Encoding: identity` 保护、非 `2xx` 状态码异常与消息包含状态码、0 字节响应流 `DownloadExceptionEmptyFile` 拦截、本地文件写入异常与 `DownloadExceptionHttp` 区分、流式传输协程取消与响应提前断流完整性校验 |
