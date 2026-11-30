package com.guanglu.caliper.core.bluetooth

import java.util.Timer
import kotlin.concurrent.schedule

/**
 * 7 路共用的串行 GATT 命令队列。
 *
 * 任何等待外部回调的状态都必须有超时或取消路径：断连时释放 inFlight，写回调丢失时由看门狗推进。
 *
 * @author AI-Generated
 */
class CommandQueue(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit = { delayMs, task ->
        DEFAULT_TIMER.schedule(delayMs) { task() }
    },
    private val writeTimeoutMs: Long = 3_000L,
    private val write: (String, ByteArray) -> Boolean
) {

    private class Entry(
        val mac: String,
        val bytes: ByteArray,
        val onResult: (Boolean) -> Unit
    ) {
        /** 实际写出时刻；0 表示尚未写出。 */
        var sentAtMs: Long = 0L
    }

    private val queue = ArrayDeque<Entry>()
    private var inFlight: Entry? = null

    /** priority=true 时插队到队首，供 DAT0 握手 ACK 使用，避免用户命令被高频 ACK 饿死。 */
    @Synchronized
    fun submit(
        mac: String,
        bytes: ByteArray,
        priority: Boolean = false,
        onResult: (Boolean) -> Unit = {}
    ) {
        val entry = Entry(mac, bytes, onResult)
        if (priority) queue.addFirst(entry) else queue.addLast(entry)
        drain()
    }

    /** 由 BlessedTransport.onCharacteristicWrite 回调驱动。 */
    @Synchronized
    fun onWriteCompleted(success: Boolean) {
        val entry = inFlight ?: return
        inFlight = null
        entry.onResult(success)
        drain()
    }

    /** 清除指定通道的待发命令；若断连的正是 inFlight，立即释放并推进全局队列。 */
    @Synchronized
    fun cancelFor(mac: String) {
        val it = queue.iterator()
        while (it.hasNext()) {
            if (it.next().mac == mac) it.remove()
        }
        val current = inFlight
        if (current?.mac == mac) {
            inFlight = null
            current.onResult(false)
            drain()
        }
    }

    /** 写回调超时兜底：释放卡住的 inFlight，防止单通道断连拖死全部 7 路。 */
    @Synchronized
    fun checkStuck(nowMs: Long = clock()) {
        val entry = inFlight ?: return
        if (entry.sentAtMs <= 0L || nowMs - entry.sentAtMs < writeTimeoutMs) return
        inFlight = null
        entry.onResult(false)
        drain()
    }

    @Synchronized
    fun pendingCount(): Int = queue.size + if (inFlight == null) 0 else 1

    private fun drain() {
        while (inFlight == null) {
            val entry = queue.removeFirstOrNull() ?: return
            inFlight = entry
            entry.sentAtMs = clock()
            if (!write(entry.mac, entry.bytes)) {
                inFlight = null
                entry.onResult(false)
            } else {
                schedule(writeTimeoutMs) { checkStuck() }
            }
        }
    }

    companion object {
        /** 默认看门狗定时器：守护线程，不阻止进程退出。 */
        private val DEFAULT_TIMER = Timer("cmd-watchdog", true)
    }
}
