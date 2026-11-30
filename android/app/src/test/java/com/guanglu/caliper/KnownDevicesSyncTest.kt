package com.guanglu.caliper

import com.guanglu.caliper.core.database.entity.Device
import com.guanglu.caliper.core.model.knownDeviceLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 连接页"已登记卡尺"摘要同步：摘要映射必须复用 customName 优先的显示名策略，
 * 保证 NAM 改名落库后一次性查询与 Room Flow 两条路径都返回新名。
 *
 * @author AI-Generated
 */
class KnownDevicesSyncTest {

    private val mac = "AA:BB:CC:DD:EE:FF"

    @Test fun summary_uses_renamed_fields_when_both_persisted() {
        // renameDevice 落库后 name/customName 均为新名，摘要应显示新名。
        val devices = listOf(
            Device(mac = mac, name = "GL-BLE#9999", customName = "GL-BLE#9999", lastConnectedAt = 100L)
        )
        val summary = knownDeviceSummaries(devices).single()
        assertEquals(mac, summary.mac)
        assertEquals("GL-BLE#9999", summary.name)
        assertEquals(100L, summary.lastConnectedAt)
    }

    @Test fun summary_prefers_custom_name_over_stale_registered_name() {
        // 残留旧登记名但 customName 已改：摘要仍取 customName，避免显示旧名。
        val devices = listOf(
            Device(mac = mac, name = "GL-BLE#OLD", customName = "新名称", lastConnectedAt = 100L)
        )
        assertEquals("新名称", knownDeviceSummaries(devices).single().name)
    }

    @Test fun summary_uses_registered_name_when_custom_name_blank() {
        val devices = listOf(
            Device(mac = mac, name = "GL-BLE#9999", customName = "  ", lastConnectedAt = 100L)
        )
        assertEquals("GL-BLE#9999", knownDeviceSummaries(devices).single().name)
    }

    @Test fun summary_falls_back_to_mac_tail_when_names_missing() {
        val devices = listOf(Device(mac = mac, name = "", lastConnectedAt = 100L))
        assertEquals("GL-BLE#EEFF", knownDeviceSummaries(devices).single().name)
    }

    @Test fun summary_row_label_carries_the_renamed_value() {
        // 连接页行文字经 knownDeviceLabel 渲染，必须包含新名。
        val summary = knownDeviceSummaries(
            listOf(Device(mac = mac, name = "GL-BLE#9999", customName = "GL-BLE#9999"))
        ).single()
        val label = knownDeviceLabel(summary.name, summary.mac)
        assertTrue(label.startsWith("GL-BLE#9999"))
        assertTrue(label.contains(mac))
    }

    @Test fun summary_preserves_input_order_and_size() {
        val devices = listOf(
            Device(mac = "AA:01", name = "卡尺A", lastConnectedAt = 300L),
            Device(mac = "BB:02", name = "卡尺B", lastConnectedAt = 200L)
        )
        val summaries = knownDeviceSummaries(devices)
        assertEquals(2, summaries.size)
        assertEquals("卡尺A", summaries[0].name)
        assertEquals("卡尺B", summaries[1].name)
    }
}
