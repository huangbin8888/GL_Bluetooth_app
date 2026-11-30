package com.guanglu.caliper.core.bluetooth.channel

import com.guanglu.caliper.core.bluetooth.FrameBuffer
import com.guanglu.caliper.core.bluetooth.device.CaliperDevice
import com.guanglu.caliper.core.model.CaliperFrame
import com.guanglu.caliper.core.model.FrameIntegrityPolicy

interface FrameSink {
    fun onMeasurement(frame: CaliperFrame.Measurement)
    /** priority=true 用于 DAT0 握手回包，插队到全局命令队列队首。 */
    fun onWrite(bytes: ByteArray, priority: Boolean = false)
    fun onAck(frame: CaliperFrame.Ack)
    fun onNameReport(frame: CaliperFrame.NameReport)
    fun onUnknown(text: String)
}

/**
 * 单通道状态机，按通道持有独立 FrameBuffer。
 *
 * @author AI-Generated
 */
class ChannelSlot(
    private val driver: CaliperDevice,
    private val sink: FrameSink,
    private val onDiagnostic: (String) -> Unit = {}
) {
    private val buffer = FrameBuffer()

    fun onBytes(bytes: ByteArray, nowMs: Long = System.currentTimeMillis()) {
        val ascii = String(bytes, Charsets.US_ASCII)
        for (text in buffer.feed(ascii, nowMs)) handle(text)
    }

    /** 由上层每 60ms 轮询；空闲超时后把尾帧交出去解析，可疑截尾帧只记诊断。 */
    fun onIdle(nowMs: Long = System.currentTimeMillis()) {
        if (!buffer.shouldFlush(nowMs)) return
        val text = buffer.flush() ?: return
        if (FrameIntegrityPolicy.isSuspiciousTail(text)) {
            onDiagnostic("SUSPICIOUS_TAIL_DROP $text")
            return
        }
        handle(text)
    }

    private fun handle(text: String) {
        when (val frame = driver.accept(text)) {
            is CaliperFrame.Measurement -> {
                sink.onMeasurement(frame)
                // 完整帧解析成功后回握手回包；ACK 优先于用户命令，避免饿死。
                driver.ackBytesFor(frame)?.let { sink.onWrite(it, priority = true) }
            }
            is CaliperFrame.Ack -> sink.onAck(frame)
            is CaliperFrame.NameReport -> sink.onNameReport(frame)
            is CaliperFrame.Unknown -> sink.onUnknown(text)
        }
    }
}
