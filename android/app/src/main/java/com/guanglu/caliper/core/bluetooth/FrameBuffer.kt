package com.guanglu.caliper.core.bluetooth

import com.guanglu.caliper.core.bluetooth.device.GuangluCaliperHandler

/**
 * 按帧头切分字节流，空闲 60ms 后交出尾帧。
 *
 * @author AI-Generated
 */
class FrameBuffer(
    private val idleFlushMs: Long = 60L,
    private val frameStart: Regex = GuangluCaliperHandler.FRAME_START_PATTERN,
    private val maxPendingLength: Int = 8192,
    private val maxPendingAgeMs: Long = 1_000L
) {
    private var pending: String = ""
    private var lastAppendMs: Long = 0L
    private var firstPendingMs: Long = 0L

    /**
     * 追加一段 ASCII 字节流，返回已经可以确认为完整帧的文本。
     *
     * pending 有硬上限且有绝对存在时长上限：连续噪声不会让半帧无限拼接或滞留。
     */
    fun feed(ascii: String, nowMs: Long = System.currentTimeMillis()): List<String> {
        if (ascii.isEmpty()) return emptyList()
        if (pending.isEmpty()) firstPendingMs = nowMs
        pending += ascii
        if (pending.length > maxPendingLength) {
            // 超限保留尾部；只从最后一个完整帧头之后开始，避免把截断的旧帧拼进新读数。
            pending = pending.takeLast(maxPendingLength)
            val lastHeader = frameStart.findAll(pending).lastOrNull()?.range?.first
            if (lastHeader != null && lastHeader > 0) pending = pending.substring(lastHeader)
            firstPendingMs = nowMs - maxPendingAgeMs
        }
        lastAppendMs = nowMs
        val starts = frameStart.findAll(pending).map { it.range.first }.toList()
        if (starts.isEmpty()) return emptyList()
        val complete = mutableListOf<String>()
        for (i in 0 until starts.size - 1) {
            val text = pending.substring(starts[i], starts[i + 1]).trim()
            if (text.isNotEmpty()) complete += text
        }
        pending = pending.substring(starts.last())
        return complete
    }

    /** 空闲超时或绝对超时后交出尾帧。 */
    fun flush(): String? {
        if (pending.isEmpty()) return null
        val text = pending.trim()
        pending = ""
        firstPendingMs = 0L
        return text.ifEmpty { null }
    }

    fun shouldFlush(nowMs: Long = System.currentTimeMillis()): Boolean =
        pending.isNotEmpty() && (
            nowMs - lastAppendMs >= idleFlushMs ||
                (firstPendingMs > 0L && nowMs - firstPendingMs >= maxPendingAgeMs)
            )

    fun hasPending(): Boolean = pending.isNotEmpty()

    /** 供测试与诊断观察 pending 是否始终受控。 */
    fun pendingLength(): Int = pending.length
}
