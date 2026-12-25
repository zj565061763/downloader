# Changelog

## 2.0.1

### ✨ Improvements

- 新增 `DownloadExceptionEmptyFile`，服务端返回 0 字节空响应时按下载失败处理，不再保存为空文件
- `getDownloadFile`、`getFileByName`、`getDownloadFiles` 忽略 0 字节文件，目标路径存在 0 字节残留文件时 `overwrite = false` 也会重新下载覆盖
- `takeFile` 拒绝接管 0 字节空文件并返回 `null`
- `deleteDownloadFiles` 与 `deleteDownloadFilesExcept` 支持清理目录中的 0 字节残留文件

### 🐛 Bug Fixes

- 开启 `preferBreakpoint = true` 但服务端未返回强 `ETag` 时，下载失败或取消后自动清理无法续传的临时文件

## 2.0.0

### ⚠️ Breaking Changes

- 移除 `DownloaderConfig` 与 `DownloaderConfig.Builder`，改由 `Downloader.init(context) { ... }`（`DownloaderInitScope`）初始化
- 下载根目录配置改为惰性提供方法 `setDirectory { ... }`（`() -> File?`），首次访问下载目录时调用
- 私有进程的默认下载目录名将 `:` 替换为 `-`（如 `com.example-worker`），取代原来的 `com.example_worker`
- `Downloader.dirname(name)` 的下载任务、状态查询、取消与状态流改为按子目录独立隔离，伴生对象上的全局 `downloadInfoFlow()` 和 `downloadInfoFlowOf(url)` 移为 `Downloader` 实例方法
- 移除 `DownloadInfoCallback`、`registerCallback`、`unregisterCallback` 与扩展函数 `addTaskAwait`，统一使用 `downloadInfoFlow()`、`downloadInfoFlowOf(url)` 与 `await`
- `Downloader.addTask` 更名为 `submit`，`cancelTask` 更名为 `cancel`，新增 `dirname` 属性与 `cancelAll()`，`Downloader.dirname(name = "default")` 支持默认参数并移除 `@Jvm*` 注解
- `DownloadRequest` 由 `Builder` 改为带默认参数的 `data class`，超时时间改为 `kotlin.time.Duration`
- `DownloadRequest` 新增 `overwrite`（默认 `false`），目标文件已存在时默认直接复用已有文件，不再默认重新下载覆盖
- `DownloadProgressNotifyStrategy` 更名为 `DownloadProgressStrategy`，请求字段由 `progressNotifyStrategy` 改为 `progressStrategy`
- `DownloadInfo` 移除 `Cancelling`，新增独立终态 `DownloadInfo.Cancelled`（取消任务不再发出 `DownloadInfo.Error`）；`AccessibleDownloadInfo` 更名为 `ActiveDownloadInfo` 并继承 `DownloadInfo`
- `DownloadDirScope` 的 `deleteAllTempFile`、`deleteAllDownloadFile`、`deleteAllDownloadFileExcept`、`getDownloadFileByName` 分别更名为 `deleteTempFiles`、`deleteDownloadFiles`、`deleteDownloadFilesExcept`、`getFileByName`，`takeFile` 的 `name` 参数默认为空串
- 移除 `DownloadExecutor` 与 `HttpRequest`，改为通过 `DownloaderInitScope.setTransport(HttpTransport)` 自定义单次 HTTP GET 传输
- 默认传输层 `HttpUrlTransport` 改为使用系统标准 HTTPS 证书与主机名校验，不再默认信任所有证书
- 默认文件命名规则在提取扩展名前先剥离 URL 的 `?query` 与 `#fragment`，且仅保留路径末段长度 1~10 的 ASCII 字母数字扩展名（保留后缀 `temp` 除外）
- 移除 `DownloadExceptionIllegalRequestEmptyUrl`、`DownloadExceptionCreateTempFile`、`DownloadExceptionCreateDownloadFile`、`DownloadExceptionSubmitTask`，新增 `DownloadExceptionIllegalUrl`、`DownloadExceptionIllegalFileName`、`DownloadExceptionDirectory`

### ✨ Improvements

- 支持通过 JitPack 引入，依赖坐标为 `com.github.zj565061763:downloader`，版本号填写 Git 标签
- `Downloader.init` 与 `Downloader.dirname` 不再在调用线程上获取默认下载目录和进程名，避免主线程磁盘 I/O
- `DownloadRequest` 新增自定义目标文件名 `fileName`、自定义请求头 `headers` 与独立的读取超时 `readTimeout`
- `DownloadProgressStrategy` 新增 `Always` 策略，支持每次读取到字节都通知进度
- `downloadInfoFlowOf(url)` 在订阅时若任务正在进行中，立即发送一次当前活跃状态（`Initialized` 或 `Progress`）
- `await` 新增 `cancelOnCoroutineCancellation` 参数（默认 `false`），支持在当前协程取消时联动取消下载任务
- `DownloadDirScope` 新增 `getDownloadFiles()` 获取已完成文件列表，`deleteDownloadFiles` 支持传入过滤条件 `predicate`
- 断点续传结合服务端返回的强 `ETag` 发送 `If-Range` 校验，缺少强 `ETag`、远端文件变更、`206` 未携带一致强 `ETag` 或未覆盖至已知末尾、以及范围失效返回 `416` 时自动回退为全量下载
- 自定义 `HttpTransport` 自动具备 `Range` / `If-Range` 断点续传、响应长度完整性校验与原子落盘能力，无需重复实现
- 默认传输层支持跨协议重定向（如 `http` 跳转到 `https`），跨域重定向时自动剥离 `Authorization`、`Proxy-Authorization` 与 `Cookie` 请求头
- `takeFile` 在跨存储挂载点或直接重命名失败时，自动回退为拷贝至同目录临时文件后原子覆盖目标文件

### 🐛 Bug Fixes

- 不同 `dirname` 下载相同 URL 时共用全局任务表导致状态串台，取消其中一个子目录的任务会误取消另一子目录的同 URL 任务
- 默认传输层把读取超时误设为连接超时，且连接超时包裹整个连接阶段在慢速网络下可能误中断；现在连接超时与读取超时独立生效
- 服务端返回 `Content-Length` 但响应流提前断开，或 `206` 续传返回的 `Content-Range` 非法时，不完整的临时文件不再被当作下载成功保存
- 下载完成或 `takeFile` 覆盖已有文件时先删除旧文件再重命名，重命名失败会导致旧文件丢失，目标路径为同名目录时还会误删整个目录；现在改为同目录原子替换，遇到同名目录直接失败并保留原目录与原文件
- 取消下载任务时立即断开底层网络连接；取消后紧接着调用 `deleteTempFiles` 时，待释放的临时文件也会被清理
- 取消任务后立即重新下载同一 URL 时，可能收到上一次取消的失败结果或与尚未关闭的文件读写冲突
- 在已取消的协程中调用挂起下载时仍会提交后台任务；现在 `await` 直接抛出 `CancellationException`，不提交任务
- 开启 R8 混淆后，无自定义消息且无 `cause` 的 `DownloadException.getDesc` 会输出混淆后的类名，且 `DownloadExceptionCancellation.getDesc` 返回空串；现在统一返回可读描述
- 本地文件打开或写入失败（如磁盘写满）不再误归类为网络异常 `DownloadExceptionHttp`
- 非 `SSLHandshakeException` 的其他 `SSLException` 现已统一映射为 SSL 连接失败描述
- Android 7.0–8.1 系统服务取不到进程名时多个进程会共用同一默认下载目录；现在回退读取 `/proc/self/cmdline` 获取进程名
- 修复与其他 Android 库一起打包时可能出现的 Kotlin 模块元数据文件重名问题
- 将发布 POM 中的许可证由 Apache 2.0 更正为 MIT，与仓库的 `LICENSE` 一致

### Migration

- `DownloaderConfig.init(DownloaderConfig.Builder()...build(context))` 改为 `Downloader.init(context) { ... }`，自定义目录改为 `setDirectory { dir }`，自定义并发数改为 `setMaxConcurrentTasks(n)`
- 自定义 `DownloadExecutor` 的，改为实现 `HttpTransport` 并通过 `setTransport(...)` 配置
- `DownloadRequest.Builder()...build(url)` 改为 `DownloadRequest(url = ..., preferBreakpoint = ..., connectTimeout = 10.seconds)`，目标文件已存在时如需重新下载覆盖，显式传入 `overwrite = true`
- `DownloadProgressNotifyStrategy` 改为 `DownloadProgressStrategy`，请求属性由 `progressNotifyStrategy` 改为 `progressStrategy`
- `registerCallback` / `unregisterCallback` 及伴生对象上的 `Downloader.downloadInfoFlow()` / `Downloader.downloadInfoFlowOf(url)`，统一改为在 `Downloader.dirname(...)` 实例上调用 `downloadInfoFlow()` 或 `downloadInfoFlowOf(url)`
- `addTask(request)` 改为 `submit(request)`，`addTaskAwait(request)` 改为 `await(request)`，`cancelTask(url)` 改为 `cancel(url)`
- 处理 `DownloadInfo` 时移除 `Cancelling` 分支并新增 `DownloadInfo.Cancelled` 分支；原来在 `DownloadInfo.Error` 中判断 `DownloadExceptionCancellation` 的改为监听 `DownloadInfo.Cancelled`（`await` 仍在取消时返回含 `DownloadExceptionCancellation` 的失败 `Result`）；`AccessibleDownloadInfo` 改为 `ActiveDownloadInfo`
- `DownloadDirScope` 的 `deleteAllTempFile`、`deleteAllDownloadFile`、`deleteAllDownloadFileExcept`、`getDownloadFileByName` 分别改为 `deleteTempFiles`、`deleteDownloadFiles`、`deleteDownloadFilesExcept`、`getFileByName`
- 捕获已移除异常子类的，改为捕获 `DownloadExceptionIllegalUrl`、`DownloadExceptionDirectory` 或基类 `DownloadException`
- 私有进程的默认下载目录名由 `com.example_worker` 变为 `com.example-worker`，按目录名识别进程的需同步调整
- 旧版本对含 `?query`、`#fragment` 或非常规后缀的 URL 生成的缓存文件不会命中新默认文件名，需要时可通过 `deleteDownloadFiles` 清理
