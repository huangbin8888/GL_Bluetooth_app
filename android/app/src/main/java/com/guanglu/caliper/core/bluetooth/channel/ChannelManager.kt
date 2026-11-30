package com.guanglu.caliper.core.bluetooth.channel

import com.guanglu.caliper.core.bluetooth.BleConnectionCallback
import com.guanglu.caliper.core.bluetooth.BleTransport
import com.guanglu.caliper.core.bluetooth.CommandQueue
import com.guanglu.caliper.core.bluetooth.ScannedDevice
import com.guanglu.caliper.core.bluetooth.device.CaliperCommand
import com.guanglu.caliper.core.bluetooth.device.CaliperDevice
import com.guanglu.caliper.core.bluetooth.device.GuangluCaliperHandler
import com.guanglu.caliper.core.model.CaliperFrame
import com.guanglu.caliper.core.model.ChannelPalette
import com.guanglu.caliper.core.model.NAM_QUERY_TIMEOUT_MS
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.schedule

private const val CONNECT_TIMEOUT_MS = 15_000L
private const val STUCK_CHECK_INTERVAL_MS = 500L
internal const val NAM_TIMEOUT_MS = 3_000L

sealed class ChannelEvent {
    data class Connected(val channelNo: Int, val mac: String) : ChannelEvent()
    data class Disconnected(val channelNo: Int, val mac: String, val reason: String) : ChannelEvent()
    data class Rejected(val mac: String, val reason: String) : ChannelEvent()
    data class LimitReached(val actual: Int) : ChannelEvent()
    data class Ack(val channelNo: Int, val command: String, val ok: Boolean) : ChannelEvent()
    data class NamResult(
        val channelNo: Int,
        val mac: String,
        val name: String,
        val ok: Boolean,
        val reason: String = ""
    ) : ChannelEvent()

    /** 查询卡尺真实广播名的回包；ok=false 时为写失败或超时。 */
    data class NameReport(
        val channelNo: Int,
        val mac: String,
        val name: String,
        val ok: Boolean,
        val reason: String = ""
    ) : ChannelEvent()
}

/**
 * 7 路并发总控：槽位分配、串行连接、串行命令与断连隔离。
 *
 * @author AI-Generated
 */
class ChannelManager(
    private val transport: BleTransport,
    private val commandQueue: CommandQueue,
    private val driver: CaliperDevice = GuangluCaliperHandler,
    private val onMeasurement: (Int, String, CaliperFrame.Measurement) -> Unit,
    private val onEvent: (ChannelEvent) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    private val connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
    private val namTimeoutMs: Long = NAM_TIMEOUT_MS,
    private val nameQueryTimeoutMs: Long = NAM_QUERY_TIMEOUT_MS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : BleConnectionCallback {

    val allocator = ChannelAllocator()
    private val pendingConnections = ArrayDeque<String>()
    private val slots = ConcurrentHashMap<String, ChannelSlot>()
    private val lastCommand = ConcurrentHashMap<String, ByteArray>()
    private val retryCount = ConcurrentHashMap<String, Int>()
    private val connectTimers = ConcurrentHashMap<String, TimerTask>()
    private val namTimers = ConcurrentHashMap<String, TimerTask>()
    private val nameQueryTimers = ConcurrentHashMap<String, TimerTask>()
    private val lastActivity = ConcurrentHashMap<String, Long>()
    private val pendingNam = ConcurrentHashMap<String, String>()
    private val pendingNameQuery = ConcurrentHashMap<String, Int>()
    private val retryTimer = Timer("cmd-retry", true)

    /** 连接代次令牌：超时任务与迟到 onReady 都凭它判断自己是否已过期。 */
    private val connGen = ConcurrentHashMap<String, Long>()
    private val connectionSequence = AtomicLong(0L)

    /** ERR 重试必须携带当时下发的原始字节，不能用"最新命令"替代。 */
    private val retryBytes = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    private var connectingMac: String? = null

    @Volatile
    private var lastStuckCheckMs: Long = Long.MIN_VALUE

    fun startScan(onDevice: (ScannedDevice) -> Unit) = transport.startScan(onDevice)
    fun stopScan() = transport.stopScan()
    fun onlineCount(): Int = allocator.onlineCount()
    fun channelSlots(): Map<Int, String> = allocator.slots()

    /** 连接前先申请槽位；第 8 台或超出机型上限直接拒绝并给出明确事件。已在线或已在排队/连接中的 MAC 直接返回，避免重复占槽。 */
    @Synchronized
    fun requestConnect(mac: String): Boolean {
        if (allocator.slotOf(mac) != null) return true
        if (mac == connectingMac || pendingConnections.contains(mac)) return true
        if (allocator.acquire(mac) == null) {
            onEvent(
                ChannelEvent.Rejected(
                    mac,
                    "通道已满（上限 ${allocator.deviceLimit} 台），第 ${allocator.deviceLimit + 1} 台未连接"
                )
            )
            return false
        }
        pendingConnections.addLast(mac)
        pumpConnections()
        return true
    }

    /** 已排队与正在连接（未拿到槽位）的设备 MAC 集合，用于自动重连去重。 */
    @Synchronized
    fun pendingMacs(): Set<String> = buildSet {
        addAll(pendingConnections)
        connectingMac?.let { add(it) }
    }

    @Synchronized
    private fun pumpConnections() {
        if (connectingMac != null) return
        val mac = pendingConnections.removeFirstOrNull() ?: return
        connectingMac = mac
        val token = connectionSequence.incrementAndGet()
        connGen[mac] = token
        armConnectTimeout(mac, token)
        transport.connect(mac, this)
    }

    private fun armConnectTimeout(mac: String, token: Long) {
        connectTimers.remove(mac)?.cancel()
        val task = retryTimer.schedule(connectTimeoutMs) {
            // 代次不匹配说明这轮连接已被新请求取代，旧定时器不得误伤新连接。
            if (connGen[mac] != token) return@schedule
            if (connectingMac == mac) {
                connectingMac = null
                connectTimers.remove(mac)
                val slotNo = allocator.release(mac) ?: 0
                slots.remove(mac)
                // 先撤掉待确认项，再 cancelFor 释放 inFlight，避免写失败回调产生迟到事件。
                clearNam(mac)
                clearNameQuery(mac)
                commandQueue.cancelFor(mac)
                // 超时也要断开底层 peripheral，否则迟到 onReady 与 GATT 配额都会留下幽灵连接。
                onDiagnostic("CONNECT_TIMEOUT_DISCONNECT $mac token=$token")
                transport.disconnect(mac)
                onEvent(
                    ChannelEvent.Disconnected(
                        slotNo,
                        mac,
                        "连接超时（${connectTimeoutMs / 1000}s 未收到服务发现回调）"
                    )
                )
                pumpConnections()
            }
        }
        connectTimers[mac] = task
    }

    private fun clearConnectTimeout(mac: String) {
        connectTimers.remove(mac)?.cancel()
    }

    /** 60ms 帧尾 flush 轮询入口，由 AppContainer 的定时器驱动；同时执行空闲自动断连。 */
    fun pollIdle(nowMs: Long = clock(), idleTimeoutMs: Long? = null) {
        slots.values.forEach { it.onIdle(nowMs) }
        // 看门狗兜底：即使写回调完全丢失，也能在节流窗口内推进全局队列。
        if (nowMs - lastStuckCheckMs >= STUCK_CHECK_INTERVAL_MS) {
            lastStuckCheckMs = nowMs
            commandQueue.checkStuck(nowMs)
        }
        val timeout = idleTimeoutMs ?: return
        if (timeout <= 0L) return
        val targets = slots.keys.filter { mac ->
            val last = lastActivity[mac] ?: nowMs
            nowMs - last > timeout
        }
        targets.forEach { mac ->
            val minutes = timeout / 60_000L
            disconnect(mac, "空闲自动断连（${minutes} 分钟无数据）")
        }
    }

    fun sendCommand(channelNo: Int, command: CaliperCommand): Boolean {
        val mac = allocator.macOf(channelNo) ?: return false
        val bytes = driver.commandBytes(command)
        lastCommand[mac] = bytes
        retryBytes[retryKey(mac, ackCommandOf(command))] = bytes
        retryCount[mac] = 0
        commandQueue.submit(mac, bytes)
        onDiagnostic("TX CH$channelNo $mac ${String(bytes, Charsets.US_ASCII)}")
        return true
    }

    /** ACK 回包里的命令名与下发枚举的对应关系；MOD 的两种模式共用 MOD 回包。 */
    private fun ackCommandOf(command: CaliperCommand): String = when (command) {
        CaliperCommand.MEAS -> "MEAS"
        CaliperCommand.CLR -> "CLR"
        CaliperCommand.MOD_MANUAL, CaliperCommand.MOD_CONTINUOUS -> "MOD"
    }

    private fun retryKey(mac: String, command: String): String = "$mac|$command"

    /** 对指定通道下发 NAM 名称，写入失败与回包超时都给出明确结果。 */
    fun applyNam(channelNo: Int, name: String): Boolean {
        val mac = allocator.macOf(channelNo) ?: return false
        if (!GuangluCaliperHandler.validateNam(name)) return false
        val bytes = GuangluCaliperHandler.buildNamCommand(name)
        pendingNam[mac] = name
        commandQueue.submit(mac, bytes) { ok ->
            if (!ok) failNam(mac, channelNo, name, "写入失败（通道未连接或特征不可写）")
        }
        onDiagnostic("TX CH$channelNo $mac ${String(bytes, Charsets.US_ASCII)}")
        scheduleNamTimeout(mac, channelNo, name)
        return true
    }

    /** 下发 NAM 查询读取卡尺真实广播名；写失败与超时都给出明确结果。 */
    fun queryNam(channelNo: Int): Boolean {
        val mac = allocator.macOf(channelNo)
        if (mac == null) {
            onDiagnostic("NAM_QUERY_NO_CHANNEL CH$channelNo")
            return false
        }
        val bytes = GuangluCaliperHandler.buildNamQueryCommand()
        pendingNameQuery[mac] = channelNo
        commandQueue.submit(mac, bytes) { ok ->
            if (!ok) failNameQuery(mac, channelNo, "查询写入失败（通道未连接或特征不可写）")
        }
        onDiagnostic("TX CH$channelNo $mac ${String(bytes, Charsets.US_ASCII)}")
        scheduleNameQueryTimeout(mac, channelNo)
        return true
    }

    private fun scheduleNameQueryTimeout(mac: String, channelNo: Int) {
        nameQueryTimers.remove(mac)?.cancel()
        nameQueryTimers[mac] = retryTimer.schedule(nameQueryTimeoutMs) {
            if (pendingNameQuery.remove(mac) == null) return@schedule
            nameQueryTimers.remove(mac)
            onDiagnostic("NAM_QUERY_TIMEOUT $mac")
            onEvent(
                ChannelEvent.NameReport(
                    channelNo,
                    mac,
                    "",
                    false,
                    "卡尺未回名称查询（${nameQueryTimeoutMs / 1000} 秒超时）"
                )
            )
        }
    }

    private fun failNameQuery(mac: String, channelNo: Int, cause: String) {
        if (pendingNameQuery.remove(mac) == null) {
            onDiagnostic("NAM_QUERY_LATE_FAIL $mac $cause")
            return
        }
        nameQueryTimers.remove(mac)?.cancel()
        onDiagnostic("NAM_QUERY_FAIL $mac $cause")
        onEvent(ChannelEvent.NameReport(channelNo, mac, "", false, cause))
    }

    private fun clearNameQuery(mac: String) {
        pendingNameQuery.remove(mac)
        nameQueryTimers.remove(mac)?.cancel()
    }

    private fun scheduleNamTimeout(mac: String, channelNo: Int, name: String) {
        namTimers.remove(mac)?.cancel()
        namTimers[mac] = retryTimer.schedule(namTimeoutMs) {
            if (pendingNam.remove(mac) == null) return@schedule
            namTimers.remove(mac)
            onDiagnostic("NAM_TIMEOUT $mac")
            onEvent(
                ChannelEvent.NamResult(
                    channelNo,
                    mac,
                    name,
                    false,
                    "设备未回 NAM 回包（${namTimeoutMs / 1000} 秒超时）"
                )
            )
        }
    }

    private fun failNam(mac: String, channelNo: Int, name: String, cause: String) {
        if (pendingNam.remove(mac) == null) return
        namTimers.remove(mac)?.cancel()
        onDiagnostic("NAM_FAIL $mac $cause")
        onEvent(ChannelEvent.NamResult(channelNo, mac, name, false, cause))
    }

    private fun clearNam(mac: String) {
        pendingNam.remove(mac)
        namTimers.remove(mac)?.cancel()
    }

    @Synchronized
    fun disconnect(mac: String, reason: String = "用户断开") {
        clearConnectTimeout(mac)
        if (connectingMac == mac) connectingMac = null
        pendingConnections.remove(mac)
        transport.disconnect(mac)
        val slot = allocator.release(mac) ?: 0
        slots.remove(mac)
        clearNam(mac)
        clearNameQuery(mac)
        connGen.remove(mac)
        commandQueue.cancelFor(mac)
        lastCommand.remove(mac)
        lastActivity.remove(mac)
        onEvent(ChannelEvent.Disconnected(slot, mac, reason))
    }

    /** 断开全部在线通道并取消所有排队 / 进行中的连接，返回断开与取消的设备数。 */
    @Synchronized
    fun disconnectAll(): Int {
        val macs = slots.keys.toList() + pendingConnections.toList() + listOfNotNull(connectingMac)
        val unique = macs.distinct()
        unique.forEach { mac -> disconnect(mac, "用户断开") }
        return unique.size
    }

    fun setDeviceLimit(limit: Int) = allocator.setDeviceLimit(limit)

    /** 释放所有通道、待发命令与重试任务。 */
    fun close() {
        connectTimers.values.forEach { it.cancel() }
        connectTimers.clear()
        namTimers.values.forEach { it.cancel() }
        namTimers.clear()
        nameQueryTimers.values.forEach { it.cancel() }
        nameQueryTimers.clear()
        retryTimer.cancel()
        pendingConnections.clear()
        connectingMac = null
        // 先撤掉待确认项，再 cancelFor，避免释放 inFlight 时产生迟到事件。
        pendingNam.clear()
        pendingNameQuery.clear()
        val macs = slots.keys.toList()
        slots.clear()
        macs.forEach { mac ->
            transport.disconnect(mac)
            commandQueue.cancelFor(mac)
            allocator.release(mac)
        }
        lastCommand.clear()
        retryBytes.clear()
        retryCount.clear()
        lastActivity.clear()
        connGen.clear()
    }

    // ---- BleConnectionCallback ----

    override fun onReady(mac: String) {
        // 一次性令牌：超时后仍保留到迟到 onReady 到达，以便反向断开幽灵连接。
        val token = connGen.remove(mac) ?: run {
            onDiagnostic("READY_NO_TOKEN $mac")
            return
        }
        clearConnectTimeout(mac)
        if (connectingMac != mac) {
            onDiagnostic("LATE_READY_DROP $mac token=$token reason=not_connecting")
            transport.disconnect(mac)
            clearNam(mac)
            clearNameQuery(mac)
            commandQueue.cancelFor(mac)
            return
        }
        connectingMac = null
        val slotNo = allocator.slotOf(mac)
        if (slotNo == null) {
            onDiagnostic("LATE_READY_DROP $mac token=$token reason=slot_released")
            transport.disconnect(mac)
            clearNam(mac)
            clearNameQuery(mac)
            commandQueue.cancelFor(mac)
            pumpConnections()
            return
        }
        slots[mac] = ChannelSlot(
            driver = driver,
            sink = sinkFor(mac),
            onDiagnostic = { message -> onDiagnostic("$message mac=$mac") }
        )
        lastActivity[mac] = clock()
        onEvent(ChannelEvent.Connected(slotNo, mac))
        pumpConnections()
    }

    override fun onBytes(mac: String, bytes: ByteArray) {
        val text = String(bytes, Charsets.US_ASCII)
        onDiagnostic("RX $mac $text")
        lastActivity[mac] = clock()
        slots[mac]?.onBytes(bytes)
    }

    override fun onDisconnected(mac: String, reason: String) {
        clearConnectTimeout(mac)
        if (connectingMac == mac) connectingMac = null
        val slotNo = allocator.release(mac) ?: 0
        slots.remove(mac)
        clearNam(mac)
        clearNameQuery(mac)
        connGen.remove(mac)
        commandQueue.cancelFor(mac)
        lastCommand.remove(mac)
        onEvent(ChannelEvent.Disconnected(slotNo, mac, reason))
        pumpConnections()
    }

    override fun onConnectionFailed(mac: String, reason: String) {
        clearConnectTimeout(mac)
        val slotNo = allocator.release(mac) ?: 0
        slots.remove(mac)
        clearNam(mac)
        clearNameQuery(mac)
        connGen.remove(mac)
        commandQueue.cancelFor(mac)
        connectingMac = null
        onDiagnostic("CONNECT_FAIL $mac $reason")
        // 错误指向资源耗尽时下调机型上限。
        val looksLikeLimit = listOf("133", "RESOURCE", "LIMIT", "MAX", "TOO_MANY")
            .any { reason.uppercase().contains(it) }
        val online = allocator.onlineCount()
        if (looksLikeLimit && online in 1 until ChannelPalette.MAX_CHANNELS) {
            allocator.setDeviceLimit(online)
            onEvent(ChannelEvent.LimitReached(online))
        } else {
            onEvent(ChannelEvent.Disconnected(slotNo, mac, reason))
        }
        pumpConnections()
    }

    override fun onWriteCompleted(mac: String, success: Boolean) {
        commandQueue.onWriteCompleted(success)
        if (!success) onDiagnostic("WRITE_FAIL $mac")
    }

    // ---- 内部 ----

    private fun sinkFor(mac: String) = object : FrameSink {
        override fun onMeasurement(frame: CaliperFrame.Measurement) {
            val channelNo = allocator.slotOf(mac) ?: return
            onMeasurement(channelNo, mac, frame)
        }

        override fun onWrite(bytes: ByteArray, priority: Boolean) {
            commandQueue.submit(mac, bytes, priority = priority)
        }

        override fun onNameReport(frame: CaliperFrame.NameReport) {
            val pending = pendingNameQuery.remove(mac)
            if (pending == null) {
                onDiagnostic("NAM_QUERY_UNSOLICITED $mac ${frame.name}")
                return
            }
            nameQueryTimers.remove(mac)?.cancel()
            onDiagnostic("NAM_QUERY_REPLY $mac ${frame.name}")
            onEvent(ChannelEvent.NameReport(pending, mac, frame.name, frame.name.isNotBlank()))
        }

        override fun onAck(frame: CaliperFrame.Ack) {
            val channelNo = allocator.slotOf(mac) ?: return
            if (frame.command == GuangluCaliperHandler.COMMAND_NAM) {
                val name = pendingNam.remove(mac).orEmpty()
                namTimers.remove(mac)?.cancel()
                val ok = frame.ok && name.isNotEmpty()
                val reason = when {
                    name.isEmpty() -> "收到 NAM 回包但无待处理改名"
                    frame.ok -> "设备回 NAM:OK"
                    else -> "设备回 NAM:ERR"
                }
                onEvent(ChannelEvent.NamResult(channelNo, mac, name, ok, reason))
                return
            }
            onEvent(ChannelEvent.Ack(channelNo, frame.command, frame.ok))
            if (!frame.ok && frame.retryable) {
                retry(mac, frame.command, retryBytes[retryKey(mac, frame.command)])
            }
        }

        override fun onUnknown(text: String) {
            onDiagnostic("UNKNOWN $mac $text")
        }
    }

    /** 采集与模式指令的 ERR 回包按指数退避重试 2 次，重发失败命令的原始字节。 */
    private fun retry(mac: String, command: String, commandBytes: ByteArray?) {
        val attempt = (retryCount[mac] ?: 0) + 1
        if (attempt > 2) {
            onDiagnostic("RETRY_GIVEUP $mac $command")
            return
        }
        val bytes = commandBytes ?: lastCommand[mac] ?: run {
            onDiagnostic("RETRY_NO_BYTES $mac $command")
            return
        }
        retryCount[mac] = attempt
        val delay = 500L * (1L shl (attempt - 1))
        onDiagnostic("RETRY $mac $command attempt=$attempt delay=${delay}ms bytes=${String(bytes, Charsets.US_ASCII)}")
        retryTimer.schedule(delay) {
            commandQueue.submit(mac, bytes)
        }
    }
}
