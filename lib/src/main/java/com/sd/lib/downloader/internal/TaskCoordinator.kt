package com.sd.lib.downloader.internal

import com.sd.lib.downloader.ActiveDownloadInfo
import com.sd.lib.downloader.DownloadInfo
import com.sd.lib.downloader.DownloadRequest
import com.sd.lib.downloader.exception.DownloadException
import com.sd.lib.downloader.exception.DownloadExceptionCancellation
import com.sd.lib.downloader.exception.DownloadExceptionIllegalUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 临时文件清理计划，区分需保护的读写中键与本次新增登记的收尾后延迟清理键 */
internal class TempCleanupPlan(
  val protectedKeys: Set<String>,
  val newlyDeferredKeys: Set<String>,
)

/** 单个子目录的任务生命周期协调器，维护活跃任务表并保证事件严格保序与取消重下串行衔接 */
internal class TaskCoordinator(
  private val dirname: String,
  private val scope: CoroutineScope,
  private val runner: DownloadTaskRunner,
  private val eventHub: DownloadEventHub,
  private val logger: DownloadLogger,
) {
  /** 仅保护 [_activeTasks] 与 [_inFlightIo]，锁内禁止访问 [DownloadStore] 以保证单向锁顺序 */
  private val _lock = Any()

  private val _activeTasks = HashMap<String, TaskSlot>()
  private val _inFlightIo = HashMap<String, TaskSlot>()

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
    currentCoroutineContext().ensureActive()
    if (request.url.isBlank()) {
      val exception = rejectBlankUrl(request.url)
      return Result.failure(exception)
    }
    val slot = getOrCreateSlot(request)
    return try {
      slot.result.await()
    } catch (e: CancellationException) {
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

  /** 返回当前必须保护的临时文件键集合，并将无活跃任务接管的收尾中键标记为收尾完成后自动删除 */
  fun prepareTempCleanup(): TempCleanupPlan {
    synchronized(_lock) {
      if (_activeTasks.isEmpty() && _inFlightIo.isEmpty()) {
        return TempCleanupPlan(
          protectedKeys = emptySet(),
          newlyDeferredKeys = emptySet(),
        )
      }
      val activeKeys = HashSet<String>(_activeTasks.size)
      for (slot in _activeTasks.values) {
        activeKeys.add(slot.key)
      }
      val protectedKeys = HashSet<String>(activeKeys.size + _inFlightIo.size)
      protectedKeys.addAll(activeKeys)
      protectedKeys.addAll(_inFlightIo.keys)

      var newlyDeferredKeys: MutableSet<String>? = null
      for ((key, ioSlot) in _inFlightIo) {
        if (key !in activeKeys && !ioSlot.cleanupTempOnIoExit) {
          ioSlot.cleanupTempOnIoExit = true
          val deferred = newlyDeferredKeys ?: HashSet<String>().also { newlyDeferredKeys = it }
          deferred.add(key)
        }
      }
      return TempCleanupPlan(
        protectedKeys = protectedKeys,
        newlyDeferredKeys = newlyDeferredKeys ?: emptySet(),
      )
    }
  }

  private fun cancelSlot(target: TaskSlot) {
    val cancelled = synchronized(_lock) {
      if (_activeTasks[target.url] !== target || !target.tryClaimTermination()) {
        false
      } else {
        _activeTasks.remove(target.url)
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

    synchronized(_lock) {
      val existing = _activeTasks[url]
      if (existing != null) {
        return existing
      }
      newSlot = TaskSlot(url = url, key = urlToKey(url))
      newSlot.job = scope.launch(start = CoroutineStart.LAZY) {
        runSlot(newSlot, request)
      }
      _activeTasks[url] = newSlot
      logger.log(dirname) { "submit $url activeSize:${_activeTasks.size}" }
    }

    // 先确保发出 Initialized 事件，再启动延迟协程，杜绝多核并发下终态早于 Initialized 发出
    newSlot.emitInitializedOnce(eventHub)
    newSlot.job.start()
    return newSlot
  }

  /** 串行衔接同键任务的磁盘读写，确保被取消任务的流关闭与延迟清理完成后再允许新任务进入 */
  private suspend fun runSlot(
    slot: TaskSlot,
    request: DownloadRequest,
  ) {
    if (!enterIo(slot)) {
      return
    }

    var claimedByRunner = false
    val claimCommit = {
      val claimed = slot.tryClaimTermination()
      if (claimed) {
        claimedByRunner = true
      }
      claimed
    }

    val outcome = try {
      val file = runner.execute(
        request = request,
        key = slot.key,
        tryClaimCommit = claimCommit,
      ) { progress ->
        slot.emitProgressIfActive(progress, eventHub)
      }
      Result.success(file)
    } catch (e: Throwable) {
      if (!claimedByRunner && !slot.tryClaimTermination()) {
        return
      }
      Result.failure(DownloadException.wrap(e))
    } finally {
      exitIo(slot)
    }

    removeActiveSlot(slot)
    outcome.fold(
      onSuccess = { file ->
        slot.emitTerminal(DownloadInfo.Success(slot.url, file), eventHub)
      },
      onFailure = { error ->
        slot.emitTerminal(DownloadInfo.Error(slot.url, DownloadException.wrap(error)), eventHub)
      },
    )
    slot.complete(outcome)
  }

  private suspend fun enterIo(slot: TaskSlot): Boolean {
    while (true) {
      val previousIo = synchronized(_lock) {
        if (slot.isTerminated) return false
        val current = _inFlightIo[slot.key]
        if (current == null) {
          _inFlightIo[slot.key] = slot
          return true
        }
        current.ioFinished
      }
      withContext(NonCancellable) {
        previousIo.await()
      }
    }
  }

  private fun exitIo(slot: TaskSlot) {
    val shouldCleanup = synchronized(_lock) {
      if (!slot.cleanupTempOnIoExit) {
        if (_inFlightIo[slot.key] === slot) {
          _inFlightIo.remove(slot.key)
        }
        false
      } else {
        true
      }
    }
    if (!shouldCleanup) {
      slot.completeIo()
      return
    }
    try {
      runner.cleanupTempByKey(slot.key)
    } finally {
      synchronized(_lock) {
        if (_inFlightIo[slot.key] === slot) {
          _inFlightIo.remove(slot.key)
        }
      }
      slot.completeIo()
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

  private fun finalizeCancellation(slot: TaskSlot) {
    slot.emitInitializedOnce(eventHub)
    logger.log(dirname) { "cancel ${slot.url}" }
    slot.job.cancel()
    slot.emitTerminal(DownloadInfo.Cancelled(slot.url), eventHub)
    slot.complete(Result.failure(DownloadExceptionCancellation()))
  }

  private fun rejectBlankUrl(url: String): DownloadExceptionIllegalUrl {
    val exception = DownloadExceptionIllegalUrl.emptyUrl()
    logger.log(dirname) { "reject blank url" }
    eventHub.emit(DownloadInfo.Error(url, exception))
    return exception
  }

  private class TaskSlot(
    val url: String,
    val key: String,
  ) {
    private val _result = CompletableDeferred<Result<File>>()
    private val _ioFinished = CompletableDeferred<Unit>()
    private val _terminated = AtomicBoolean(false)
    private var _initializedEmitted = false

    val result: Deferred<Result<File>> get() = _result
    val ioFinished: Deferred<Unit> get() = _ioFinished
    val isTerminated: Boolean get() = _terminated.get()

    /** 仅在 [TaskCoordinator._lock] 锁内读写 */
    var cleanupTempOnIoExit = false

    @Volatile
    var activeInfo: ActiveDownloadInfo = DownloadInfo.Initialized(url)
      private set

    lateinit var job: Job

    fun emitInitializedOnce(eventHub: DownloadEventHub) {
      synchronized(this) {
        if (!_initializedEmitted) {
          _initializedEmitted = true
          eventHub.emit(DownloadInfo.Initialized(url))
        }
      }
    }

    fun emitProgressIfActive(progress: DownloadInfo.Progress, eventHub: DownloadEventHub) {
      synchronized(this) {
        if (_terminated.get()) return
        emitInitializedOnce(eventHub)
        activeInfo = progress
        eventHub.emit(progress)
      }
    }

    fun emitTerminal(info: DownloadInfo, eventHub: DownloadEventHub) {
      synchronized(this) {
        emitInitializedOnce(eventHub)
        eventHub.emit(info)
      }
    }

    fun tryClaimTermination(): Boolean {
      return _terminated.compareAndSet(false, true)
    }

    fun complete(outcome: Result<File>) {
      _result.complete(outcome)
    }

    fun completeIo() {
      _ioFinished.complete(Unit)
    }
  }
}
