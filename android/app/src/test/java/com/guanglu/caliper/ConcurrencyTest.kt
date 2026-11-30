package com.guanglu.caliper

import com.guanglu.caliper.core.bluetooth.CommandQueue
import com.guanglu.caliper.core.bluetooth.channel.ChannelAllocator
import com.guanglu.caliper.core.usecase.Debouncer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConcurrencyTest {

    @Test fun seventh_device_gets_last_slot_and_eighth_is_rejected() {
        val allocator = ChannelAllocator()
        for (i in 1..7) assertEquals(i, allocator.acquire("MAC$i"))
        assertNull(allocator.acquire("MAC8"))
        assertEquals(7, allocator.onlineCount())
    }

    @Test fun releasing_one_channel_does_not_disturb_the_others() {
        val allocator = ChannelAllocator()
        repeat(7) { allocator.acquire("MAC${it + 1}") }
        assertEquals(3, allocator.release("MAC3"))
        assertEquals(6, allocator.onlineCount())
        assertEquals(1, allocator.slotOf("MAC1"))
        assertEquals(7, allocator.slotOf("MAC7"))
        assertEquals(3, allocator.acquire("MAC8"))
    }

    @Test fun device_limit_downgrade_is_enforced() {
        val allocator = ChannelAllocator()
        allocator.setDeviceLimit(3)
        assertEquals(1, allocator.acquire("A"))
        assertEquals(2, allocator.acquire("B"))
        assertEquals(3, allocator.acquire("C"))
        assertNull(allocator.acquire("D"))
        assertEquals(3, allocator.deviceLimit)
    }

    @Test fun command_queue_writes_serially() {
        val writes = mutableListOf<String>()
        val queue = CommandQueue { mac, bytes ->
            writes += "$mac:${String(bytes, Charsets.US_ASCII)}"
            true
        }
        queue.submit("A", "MEAS".toByteArray())
        queue.submit("B", "CLR".toByteArray())
        assertEquals(listOf("A:MEAS"), writes)
        queue.onWriteCompleted(true)
        assertEquals(listOf("A:MEAS", "B:CLR"), writes)
    }

    @Test fun cancelling_one_channel_keeps_other_commands() {
        val writes = mutableListOf<String>()
        val results = mutableListOf<Pair<String, Boolean>>()
        val queue = CommandQueue { mac, bytes ->
            writes += "$mac:${String(bytes, Charsets.US_ASCII)}"
            true
        }
        queue.submit("A", "MEAS".toByteArray()) { results += "A:MEAS" to it }
        queue.submit("A", "CLR".toByteArray()) { results += "A:CLR" to it }
        queue.submit("B", "MOD:1".toByteArray()) { results += "B:MOD:1" to it }

        // F1 修复后：cancelFor 释放属于 A 的 inFlight 并立即 drain，B 无需等待多余回调。
        queue.cancelFor("A")

        assertEquals(listOf("A:MEAS", "B:MOD:1"), writes)
        assertEquals(listOf("A:MEAS" to false), results)
        assertFalse(writes.contains("A:CLR"))

        // 被取消的 A:MEAS 不再产生回调；仅 B 的写回调有效。
        queue.onWriteCompleted(true)
        assertEquals(listOf("A:MEAS" to false, "B:MOD:1" to true), results)
    }

    @Test fun seven_channels_with_the_same_reading_each_get_a_row() {
        val debouncer = Debouncer()
        for (channel in 1..7) {
            assertTrue(debouncer.shouldAccept(channel, 155150L, 1000L))
        }
        assertFalse(debouncer.shouldAccept(1, 155150L, 1100L))
        debouncer.clear(1)
        assertTrue(debouncer.shouldAccept(1, 155150L, 1100L))
        assertFalse(debouncer.shouldAccept(2, 155150L, 1100L))
    }

    @Test fun debounce_honours_value_delta_and_time_window() {
        val debouncer = Debouncer()
        assertTrue(debouncer.shouldAccept(1, 155150L, 1000L))
        assertFalse(debouncer.shouldAccept(1, 155155L, 1200L))
        assertTrue(debouncer.shouldAccept(1, 155155L, 1400L))
        assertTrue(debouncer.shouldAccept(1, 155300L, 1450L))
    }

    @Test fun cancelling_in_flight_mac_releases_the_global_queue() {
        val writes = mutableListOf<String>()
        val results = mutableListOf<Boolean>()
        val queue = CommandQueue { mac, bytes ->
            writes += "$mac:${String(bytes, Charsets.US_ASCII)}"
            true
        }
        queue.submit("A", "MEAS".toByteArray()) { results += it }
        queue.submit("A", "CLR".toByteArray()) { results += it }
        queue.submit("B", "MOD:1".toByteArray()) { results += it }
        assertEquals(listOf("A:MEAS"), writes)

        // A 在写回调返回前断连：必须释放 inFlight，后面的 B 才能继续推进。
        queue.cancelFor("A")

        assertEquals(listOf("A:MEAS", "B:MOD:1"), writes)
        assertEquals(listOf(false), results)
        assertEquals(1, queue.pendingCount())
    }

    @Test fun write_timeout_watchdog_advances_a_stuck_queue() {
        var now = 1_000L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val writes = mutableListOf<String>()
        val results = mutableListOf<Boolean>()
        val queue = CommandQueue(
            clock = { now },
            schedule = { delayMs, task -> scheduled += delayMs to task },
            writeTimeoutMs = 3_000L
        ) { mac, bytes ->
            writes += "$mac:${String(bytes, Charsets.US_ASCII)}"
            true
        }
        queue.submit("A", "MEAS".toByteArray()) { results += it }
        queue.submit("B", "CLR".toByteArray()) { results += it }
        assertEquals(listOf("A:MEAS"), writes)
        assertEquals(3_000L, scheduled.last().first)

        // 没有写回调：时钟跨过超时后由看门狗推进下一条。
        now += 3_000L
        scheduled.last().second()

        assertEquals(listOf("A:MEAS", "B:CLR"), writes)
        assertEquals(listOf(false), results)
        assertEquals(1, queue.pendingCount())
    }

    @Test fun priority_ack_is_written_before_queued_user_commands() {
        val writes = mutableListOf<String>()
        val queue = CommandQueue { mac, bytes ->
            writes += "$mac:${String(bytes, Charsets.US_ASCII)}"
            true
        }
        queue.submit("A", "MEAS".toByteArray())
        queue.submit("B", "CLR".toByteArray())
        queue.submit("A", "DAT0:OK".toByteArray(), priority = true)
        queue.onWriteCompleted(true)
        queue.onWriteCompleted(true)
        assertEquals(listOf("A:MEAS", "A:DAT0:OK", "B:CLR"), writes)
    }
}
