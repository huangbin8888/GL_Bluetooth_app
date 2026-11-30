package com.guanglu.caliper

import com.guanglu.caliper.core.database.entity.Device
import com.guanglu.caliper.core.model.autoDeviceName
import com.guanglu.caliper.core.model.channelDeviceTag
import com.guanglu.caliper.core.model.deviceDisplayName
import com.guanglu.caliper.core.model.measurementDeviceName
import com.guanglu.caliper.core.usecase.connectedDeviceName
import com.guanglu.caliper.core.usecase.deviceNameMap
import com.guanglu.caliper.core.usecase.renamedDeviceFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 蓝牙改名同步：改名落库字段决策、连接登记名保护与各读取点一致性的回归测试。
 *
 * @author AI-Generated
 */
class DeviceConfigUseCaseTest {

    private val mac = "AA:BB:CC:DD:EE:FF"

    @Test fun rename_fields_keep_name_and_custom_name_identical() {
        val (name, customName) = renamedDeviceFields("GL-BLE#9999")
        assertEquals("GL-BLE#9999", name)
        assertEquals("GL-BLE#9999", customName)
    }

    @Test fun rename_trims_whitespace_before_persisting() {
        val (name, customName) = renamedDeviceFields("  GL-BLE#9999  ")
        assertEquals("GL-BLE#9999", name)
        assertEquals("GL-BLE#9999", customName)
    }

    @Test fun rename_is_visible_through_display_name_policy() {
        val (name, customName) = renamedDeviceFields("GL-BLE#9999")
        // 即便库里残留旧登记名，改名写入的 customName 必须优先。
        assertEquals("GL-BLE#9999", deviceDisplayName("GL-BLE#0187", customName, mac))
        assertEquals("GL-BLE#9999", deviceDisplayName(name, null, mac))
    }

    @Test fun device_name_map_emits_renamed_value_for_all_read_points() {
        val renamed = Device(mac = mac, name = "GL-BLE#9999", customName = "GL-BLE#9999")
        val names = deviceNameMap(listOf(renamed))
        // 检测页表格、通道 chip、导出共用该映射。
        assertEquals("GL-BLE#9999", names[mac])
        assertEquals("GL-BLE#9999", measurementDeviceName(names, mac))
        assertEquals("#9999", channelDeviceTag(names, mac))
    }

    @Test fun device_name_map_keeps_stale_name_when_not_renamed() {
        val stale = Device(mac = mac, name = "GL-BLE#0187")
        assertEquals("GL-BLE#0187", deviceNameMap(listOf(stale))[mac])
    }

    @Test fun reconnect_keeps_registered_custom_name() {
        assertEquals("我的卡尺", connectedDeviceName("我的卡尺", "GL-BLE#E:FF"))
        assertEquals("GL-BLE#9999", connectedDeviceName("GL-BLE#9999", "GL-BLE#E:FF"))
    }

    @Test fun reconnect_uses_auto_name_when_no_custom_name() {
        assertEquals("GL-BLE#E:FF", connectedDeviceName(null, "GL-BLE#E:FF"))
        assertEquals("GL-BLE#E:FF", connectedDeviceName("  ", "GL-BLE#E:FF"))
    }

    @Test fun renamed_custom_name_survives_reconnect_auto_name() {
        val (_, customName) = renamedDeviceFields("GL-BLE#9999")
        val afterReconnect = connectedDeviceName(customName, "GL-BLE#E:FF")
        assertEquals("GL-BLE#9999", deviceDisplayName(afterReconnect, customName, mac))
    }

    @Test fun first_connect_auto_name_is_compact_and_reaches_all_read_points() {
        // 旧实现 mac.takeLast(4) 生成 GL-BLE#E:FF；首次连接必须用 autoDeviceName 生成 GL-BLE#EEFF。
        val autoName = autoDeviceName(mac)
        assertEquals("GL-BLE#EEFF", autoName)
        assertTrue(!autoName.contains(":"))

        val registered = Device(mac = mac, name = autoName)
        val names = deviceNameMap(listOf(registered))
        // 检测页表格、通道 chip、导出共用同一份映射。
        assertEquals("GL-BLE#EEFF", names[mac])
        assertEquals("GL-BLE#EEFF", measurementDeviceName(names, mac))
        assertEquals("#EEFF", channelDeviceTag(names, mac))
    }

    @Test fun legacy_colon_auto_name_is_normalized_for_table_and_chip() {
        val legacyName = "GL-BLE#${mac.takeLast(4)}"
        assertEquals("GL-BLE#E:FF", legacyName)
        val names = mapOf(mac to legacyName)
        assertEquals("GL-BLE#EEFF", measurementDeviceName(names, mac))
        assertEquals("#EEFF", channelDeviceTag(names, mac))
    }

    @Test fun reconnect_uses_compact_auto_name_when_no_custom_name() {
        assertEquals("GL-BLE#EEFF", connectedDeviceName(null, autoDeviceName(mac)))
        assertEquals("GL-BLE#EEFF", connectedDeviceName("  ", autoDeviceName(mac)))
    }
}
