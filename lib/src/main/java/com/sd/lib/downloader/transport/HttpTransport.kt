package com.sd.lib.downloader.transport

import java.io.InputStream
import kotlin.time.Duration

/** 纯粹的 HTTP GET 传输层接口，负责建立连接并将响应流交给调用方消费，断点续传与文件落盘由库内部统一处理 */
fun interface HttpTransport {
  /**
   * 发起一次 HTTP GET 请求并将打开的 [Response] 交给 [block] 处理，返回前自动释放底层连接资源
   * @param request HTTP 请求参数
   * @param block 响应消费逻辑
   */
  suspend fun execute(
    request: Request,
    block: suspend (Response) -> Unit,
  )

  /** HTTP GET 请求参数 */
  class Request(
    /** 请求地址 */
    val url: String,

    /** 请求头集合（已包含自定义请求头及库内部生成的 Range / If-Range 等协议头） */
    val headers: Map<String, String>,

    /** 连接超时时间 */
    val connectTimeout: Duration,

    /** 读取超时时间 */
    val readTimeout: Duration,
  )

  /** HTTP 响应抽象 */
  interface Response {
    /** HTTP 状态码 */
    val code: Int

    /** 响应体字节流（仅在状态码为 2xx 时由库内部读取） */
    val body: InputStream

    /** 按名称获取响应头（大小写不敏感），不存在时返回 null */
    fun header(name: String): String?
  }
}
