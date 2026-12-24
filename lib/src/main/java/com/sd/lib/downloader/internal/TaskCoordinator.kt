package com.sd.lib.downloader.internal

import com.sd.lib.downloader.ActiveDownloadInfo
import com.sd.lib.downloader.DownloadInfo
import com.sd.lib.downloader.DownloadRequest
import com.sd.lib.downloader.exception.DownloadException
import com.sd.lib.downloader.exception.DownloadExceptionCancellation
import com.sd.lib.downloader.exception.DownloadExceptionIllegalUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 单个子目录的任务生命周期协调器，维护活跃任务表并保证事件严格保序与取消重下串行衔接 */
internal class TaskCoordinator(
  private val dirname: String,
  private val scope: CoroutineScope,
  private val runner: DownloadTaskRunner,
  private val eventHub: DownloadEventHub,
  private val logger: DownloadLogger,
) {
  /** 仅保护 [_activeTasks] 与 [_teardownJobs]，锁内禁止访问 [DownloadStore] 以保证单向锁顺序 */
  private val _lock = Any()

  private val _activeTasks = HashMap<String, TaskSlot>()
  private val _teardownJobs = HashMap<String, Job>()

  /** 提交下载任务，成功入队或已在下载中返回 true，URL 为空返回 false */
  fun submit(request: DownloadRequest): Boolean {
    if (request.url.isBlank()) {
      rejectBlankUrl(request.url)
      return false
    }
    getOrCreateSlot(request)
    return true
  }

  /** 提交下载任务并挂起等待结果 */
  suspend fun await(
    request: DownloadRequest,
    cancelOnCoroutineCancellation: Boolean,
  ): Result<File> {
    if (request.url.isBlank()) {
      val exception = rejectBlankUrl(request.url)
      return Result.failure(exception)
    }
    val slot = getOrCreateSlot(request)
    return try {
      slot.result.await()
    } catch (e: kotlinx.coroutines.CancellationException) {
      if (cancelOnCoroutineCancellation) {
        cancelSlot(slot)
      }
      throw e
    }
  }

  /** 取消指定 [url] 的进行中下载任务 */
  fun cancel(url: String) {
    val slot = synchronized(_lock) {
      val current = _activeTasks[url] ?: return
      if (!current.tryClaimTermination()) {
        return
      }
      _activeTasks.remove(url)
      trackTeardownJobLocked(key = current.key, job = current.job)
      current
    }
    finalizeCancellation(slot)
  }

  /** 取消当前子目录所有进行中的下载任务 */
  fun cancelAll() {
    val cancelledSlots = synchronized(_lock) {
      if (_activeTasks.isEmpty()) return
      val claimed = ArrayList<TaskSlot>(_activeTasks.size)
      val iterator = _activeTasks.values.iterator()
      while (iterator.hasNext()) {
        val slot = iterator.next()
        if (slot.tryClaimTermination()) {
          iterator.remove()
          trackTeardownJobLocked(key = slot.key, job = slot.job)
          claimed.add(slot)
        }
      }
      claimed
    }
    for (slot in cancelledSlots) {
      finalizeCancellation(slot)
    }
  }

  fun hasTask(url: String): Boolean {
    synchronized(_lock) {
      return _activeTasks.containsKey(url)
    }
  }

  fun getActiveInfo(url: String): ActiveDownloadInfo? {
    synchronized(_lock) {
      return _activeTasks[url]?.activeInfo
    }
  }

  /** 返回当前仍在使用或收尾临时文件的所有 URL 摘要键集合 */
  fun occupiedKeys(): Set<String> {
    synchronized(_lock) {
      if (_activeTasks.isEmpty() && _teardownJobs.isEmpty()) {
        return emptySet()
      }
      val keys = HashSet<String>(_activeTasks.size + _teardownJobs.size)
      for (slot in _activeTasks.values) {
        keys.add(slot.key)
      }
      keys.addAll(_teardownJobs.keys)
      return keys
    }
  }

  private fun cancelSlot(target: TaskSlot) {
    val cancelled = synchronized(_lock) {
      if (_activeTasks[target.url] !== target || !target.tryClaimTermination()) {
        false
      } else {
        _activeTasks.remove(target.url)
        trackTeardownJobLocked(key = target.key, job = target.job)
        true
      }
    }
    if (cancelled) {
      finalizeCancellation(target)
    }
  }

  private fun getOrCreateSlot(request: DownloadRequest): TaskSlot {
    val url = request.url
    val newSlot: TaskSlot
    val previousTeardown: Job?

    synchronized(_lock) {
      val existing = _activeTasks[url]
      if (existing != null) {
        return existing
      }
      val key = urlToKey(url)
      previousTeardown = _teardownJobs[key]
      newSlot = TaskSlot(url = url, key = key)
      newSlot.job = scope.launch(start = CoroutineStart.LAZY) {
        runSlot(slot = newSlot, request = request, previousTeardown = previousTeardown)
      }
      _activeTasks[url] = newSlot
      logger.log(dirname) { "submit $url activeSize:${_activeTasks.size}" }
    }

    // 先确保发出 Initialized 事件，再启动延迟协程，杜绝多核并发下终态早于 Initialized 发出
    newSlot.emitInitializedOnce(eventHub)
    newSlot.job.start()
    return newSlot
  }

  /** 串行等待同 URL 上一次被取消任务的收尾后再执行本次下载，防止并发读写同一临时文件 */
  private suspend fun runSlot(
    slot: TaskSlot,
    request: DownloadRequest,
    previousTeardown: Job?,
  ) {
    if (previousTeardown != null) {
      withContext(NonCancellable) {
        previousTeardown.join()
      }
    }

    try {
      val file = runner.execute(
        request = request,
        tryClaimCommit = slot::tryClaimTermination,
        onProgress = { progress ->
          if (!slot.isTerminated) {
            slot.activeInfo = progress
            eventHub.emit(progress)
          }
        },
      )
      removeActiveSlot(slot)
      eventHub.emit(DownloadInfo.Success(url = slot.url, file = file))
      slot.complete(Result.success(file))
    } catch (e: Throwable) {
      if (slot.tryClaimTermination()) {
        removeActiveSlot(slot)
        val exception = DownloadException.wrap(e)
        eventHub.emit(DownloadInfo.Error(url = slot.url, exception = exception))
        slot.complete(Result.failure(exception))
      }
    }
  }

  private fun removeActiveSlot(slot: TaskSlot) {
    synchronized(_lock) {
      if (_activeTasks[slot.url] === slot) {
        _activeTasks.remove(slot.url)
        logger.log(dirname) { "finish ${slot.url} activeSize:${_activeTasks.size}" }
      }
    }
  }

  private fun trackTeardownJobLocked(key: String, job: Job) {
    if (job.isCompleted) return
    _teardownJobs[key] = job
    job.invokeOnCompletion {
      synchronized(_lock) {
        if (_teardownJobs[key] === job) {
          _teardownJobs.remove(key)
        }
      }
    }
  }

  private fun finalizeCancellation(slot: TaskSlot) {
    slot.emitInitializedOnce(eventHub)
    logger.log(dirname) { "cancel ${slot.url}" }
    slot.job.cancel()
    eventHub.emit(DownloadInfo.Cancelled(slot.url))
    slot.complete(Result.failure(DownloadExceptionCancellation()))
  }

  private fun rejectBlankUrl(url: String): DownloadExceptionIllegalUrl {
    val exception = DownloadExceptionIllegalUrl("url is blank")
    logger.log(dirname) { "reject blank url" }
    eventHub.emit(DownloadInfo.Error(url = url, exception = exception))
    return exception
  }

  private class TaskSlot(
    val url: String,
    val key: String,
  ) {
    private val _result = CompletableDeferred<Result<File>>()
    private val _initializedEmitted = AtomicBoolean(false)
    private val _terminated = AtomicBoolean(false)

    val result: Deferred<Result<File>> get() = _result
    val isTerminated: Boolean get() = _terminated.get()

    @Volatile
    var activeInfo: ActiveDownloadInfo = DownloadInfo.Initialized(url)

    lateinit var job: Job

    fun emitInitializedOnce(eventHub: DownloadEventHub) {
      if (_initializedEmitted.compareAndSet(false, true)) {
        eventHub.emit(DownloadInfo.Initialized(url))
      }
    }

    fun tryClaimTermination(): Boolean {
      return _terminated.compareAndSet(false, true)
    }

    fun complete(outcome: Result<File>) {
      _result.complete(outcome)
    }
  }
}
