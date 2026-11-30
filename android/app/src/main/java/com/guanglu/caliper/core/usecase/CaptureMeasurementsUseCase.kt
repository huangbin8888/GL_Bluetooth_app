package com.guanglu.caliper.core.usecase

import android.os.SystemClock
import com.guanglu.caliper.core.database.dao.MeasurementDao
import com.guanglu.caliper.core.database.entity.Measurement
import com.guanglu.caliper.core.datastore.SettingsRepository
import com.guanglu.caliper.core.model.CaliperFrame
import com.guanglu.caliper.core.model.MeasurementDraft
import com.guanglu.caliper.core.model.Source
import com.guanglu.caliper.core.model.Units
import com.guanglu.caliper.core.model.isOverLimit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * 收帧、换算、去重与批量落库。
 *
 * 落库失败不会静默丢数据：回灌缓冲后按指数退避有限次重试，close 前先冲刷缓冲。
 *
 * @author AI-Generated
 */
class CaptureMeasurementsUseCase(
    private val dao: MeasurementDao,
    private val settings: SettingsRepository,
    private val clocks: Clocks = Clocks(),
    private val onStored: (Int, Boolean) -> Unit = { _, _ -> },
    private val onDiagnostic: (String) -> Unit = {},
    private val onStoreFailed: (String) -> Unit = {},
    private val retryBaseDelayMs: Long = 500L,
    private val maxFlushRetries: Int = 6
) {
    class Clocks(
        val wall: () -> Long = { System.currentTimeMillis() },
        val elapsed: () -> Long = { SystemClock.elapsedRealtime() }
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val debouncer = Debouncer(settings.debounceDeltaUm10, settings.debounceWindowMs)
    private val buffer = mutableListOf<Measurement>()
    private val lock = Any()
    private val seq = AtomicInteger(0)
    private val mFlushSignal = Channel<Unit>(Channel.CONFLATED)
    private val flushMutex = Mutex()

    @Volatile
    private var closed = false
    @Volatile
    private var retryAttempts = 0
    @Volatile
    private var retryGeneration = 0
    @Volatile
    private var retryJob: Job? = null

    init {
        scope.launch {
            for (signal in mFlushSignal) {
                flush()
            }
        }
    }

    fun onFrame(
        channelNo: Int,
        mac: String,
        frame: CaliperFrame.Measurement,
        source: Source? = null
    ) {
        if (closed) return
        val elapsed = clocks.elapsed()
        if (!debouncer.shouldAccept(channelNo, frame.valueUm10, elapsed)) {
            onDiagnostic("DEDUP CH$channelNo ${frame.rawValue}")
            return
        }
        val verdict = Units.judge(frame.valueUm10, settings.lowerLimitUm10, settings.upperLimitUm10)
        val resolvedSource = source ?: (if (frame.needsAck) Source.DAT0 else Source.DAT1)
        val draft = MeasurementDraft(
            channelNo = channelNo,
            deviceMac = mac,
            valueUm10 = frame.valueUm10,
            rawValue = frame.rawValue,
            rawUnit = frame.unit,
            sign = frame.sign,
            source = resolvedSource,
            capturedAt = clocks.wall(),
            elapsedRealtime = elapsed,
            verdict = verdict
        )
        val entity = toEntity(draft, settings.activeBatchId, seq.incrementAndGet())
        synchronized(lock) { buffer.add(entity) }
        mFlushSignal.trySend(Unit)
    }

    /** HID 键盘录入帧走同一条落库链路。 */
    fun onHidFrame(channelNo: Int, mac: String, frame: CaliperFrame.Measurement) =
        onFrame(channelNo, mac, frame, Source.HID)

    /** 常规冲刷：成功回调切回主线程；失败时回灌并调度有限次重试。 */
    suspend fun flush() = flushBatch(deliverToMain = true)

    private suspend fun flushBatch(deliverToMain: Boolean) {
        flushMutex.withLock {
            val batch = synchronized(lock) {
                val copy = buffer.toList()
                buffer.clear()
                copy
            }
            if (batch.isEmpty()) {
                retryAttempts = 0
                return@withLock
            }
            val result = runCatching { dao.insertAll(batch) }
            if (result.isFailure) {
                synchronized(lock) { buffer.addAll(0, batch) }
                val reason = result.exceptionOrNull()?.javaClass?.simpleName ?: "数据库异常"
                onDiagnostic("STORE_FAIL $reason kept=${batch.size}")
                if (!closed) {
                    scheduleRetry(retryAttempts + 1)
                    onStoreFailed("数据保存失败（$reason），本批 ${batch.size} 条已保留并将自动重试")
                } else {
                    onStoreFailed("数据保存失败（$reason），本批 ${batch.size} 条已保留待重试")
                }
                return@withLock
            }
            retryAttempts = 0
            retryGeneration++
            val ids = result.getOrThrow()
            val overLimit = batch.any { isOverLimit(it.verdict) }
            if (deliverToMain) {
                withContext(Dispatchers.Main) { onStored(ids.size, overLimit) }
            } else {
                onStored(ids.size, overLimit)
            }
        }
    }

    /** 指数退避重试；到达上限后保留缓冲并明确告知，绝不无限重试。 */
    private fun scheduleRetry(attempt: Int) {
        if (closed) return
        retryAttempts = attempt
        if (attempt > maxFlushRetries) {
            onDiagnostic("STORE_RETRY_GIVEUP kept=${pendingCount()}")
            onStoreFailed("数据保存失败，已保留 ${pendingCount()} 条待重试；请检查存储后重试")
            return
        }
        retryJob?.cancel()
        val generation = ++retryGeneration
        val delayMs = retryBaseDelayMs * (1L shl (attempt - 1))
        onDiagnostic("STORE_RETRY attempt=$attempt delay=${delayMs}ms kept=${pendingCount()}")
        retryJob = scope.launch {
            delay(delayMs)
            if (generation == retryGeneration && !closed) flush()
        }
    }

    /** 当前缓冲中尚未落库的条数，供诊断与验收断言队列可归零。 */
    fun pendingCount(): Int = synchronized(lock) { buffer.size }

    fun resetDebounce() = debouncer.clearAll()

    /** 先冲刷缓冲再取消协程，避免已承诺保留的数据在进程结束时静默丢失。 */
    fun close() {
        closed = true
        retryJob?.cancel()
        runCatching { runBlocking { flushBatch(deliverToMain = false) } }
            .onFailure { error -> onDiagnostic("STORE_CLOSE_FAIL ${error.javaClass.simpleName}") }
        mFlushSignal.close()
        scope.cancel()
    }

    companion object {
        fun toEntity(draft: MeasurementDraft, batchId: Long, seq: Int): Measurement = Measurement(
            batchId = batchId,
            seq = seq,
            channelNo = draft.channelNo,
            deviceMac = draft.deviceMac,
            valueUm10 = draft.valueUm10,
            rawValue = draft.rawValue,
            rawUnit = draft.rawUnit.toString(),
            sign = draft.sign.toString(),
            capturedAt = draft.capturedAt,
            elapsedRealtime = draft.elapsedRealtime,
            verdict = draft.verdict.name,
            note = draft.note,
            source = draft.source.name,
            legacyChannel = draft.legacyChannel
        )
    }
}
