package com.guanglu.caliper

import com.guanglu.caliper.core.bluetooth.BleConnectionCallback
import com.guanglu.caliper.core.bluetooth.BleTransport
import com.guanglu.caliper.core.bluetooth.CommandQueue
import com.guanglu.caliper.core.bluetooth.ScannedDevice
import com.guanglu.caliper.core.bluetooth.channel.ChannelEvent
import com.guanglu.caliper.core.bluetooth.channel.ChannelManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 连接无回调时不会永久占用串行连接队列。
 *
 * @author AI-Generated
 */
class ConnectTimeoutTest {

    private class FakeTransport : BleTransport {
        val connects = CopyOnWriteArrayList<String>()
        val disconnects = CopyOnWriteArrayList<String>()
        @Volatile
        var callback: BleConnectionCallback? = null

        override fun startScan(onDevice: (ScannedDevice) -> Unit) = Unit
        override fun stopScan() = Unit
        override fun connect(mac: String, callback: BleConnectionCallback) {
            connects.add(mac)
            this.callback = callback
        }
        override fun disconnect(mac: String) {
            disconnects.add(mac)
        }
        override fun write(mac: String, bytes: ByteArray): Boolean = true
        override fun isConnected(mac: String): Boolean = false
    }

    private fun waitForDisconnect(events: CopyOnWriteArrayList<ChannelEvent>) {
        val deadline = System.currentTimeMillis() + 2_000L
        while (events.none { it is ChannelEvent.Disconnected } &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10L)
        }
    }

    @Test fun stale_connection_does_not_block_the_next_device() {
        val transport = FakeTransport()
        val events = CopyOnWriteArrayList<ChannelEvent>()
        val manager = ChannelManager(
            transport = transport,
            commandQueue = CommandQueue { _, _ -> true },
            onMeasurement = { _, _, _ -> },
            onEvent = { events.add(it) },
            connectTimeoutMs = 80L
        )
        try {
            assertTrue(manager.requestConnect("AA:BB"))
            assertEquals(listOf("AA:BB"), transport.connects.toList())
            waitForDisconnect(events)
            assertTrue(events.any { it is ChannelEvent.Disconnected })
            // 超时不仅要释放槽位，还要断开底层 peripheral，杜绝幽灵连接。
            assertTrue(transport.disconnects.contains("AA:BB"))
            assertTrue(manager.requestConnect("CC:DD"))
            assertEquals(listOf("AA:BB", "CC:DD"), transport.connects.toList())
        } finally {
            manager.close()
        }
    }

    @Test fun late_on_ready_after_timeout_is_dropped_and_disconnected() {
        val transport = FakeTransport()
        val events = CopyOnWriteArrayList<ChannelEvent>()
        val diagnostics = CopyOnWriteArrayList<String>()
        val manager = ChannelManager(
            transport = transport,
            commandQueue = CommandQueue { _, _ -> true },
            onMeasurement = { _, _, _ -> },
            onEvent = { events.add(it) },
            onDiagnostic = { diagnostics.add(it) },
            connectTimeoutMs = 80L
        )
        try {
            assertTrue(manager.requestConnect("AA:BB"))
            waitForDisconnect(events)
            assertTrue(events.any { it is ChannelEvent.Disconnected })
            val before = transport.disconnects.count { it == "AA:BB" }

            // 超时后才到的服务发现回调：槽位已释放，必须反向断开而不是建幽灵连接。
            transport.callback?.onReady("AA:BB")

            assertTrue(diagnostics.any { it.contains("LATE_READY_DROP") && it.contains("AA:BB") })
            assertTrue(transport.disconnects.count { it == "AA:BB" } > before)
            assertEquals(0, manager.onlineCount())
        } finally {
            manager.close()
        }
    }
}
