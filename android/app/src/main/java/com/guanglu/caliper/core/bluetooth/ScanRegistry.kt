package com.guanglu.caliper.core.bluetooth

import java.util.LinkedHashMap

/**
 * 扫描结果去重登记：以稳定设备标识与规范化 MAC 双键合并，重复广播原地更新。
 *
 * @author AI-Generated
 */
class ScanRegistry {
    private val map = LinkedHashMap<String, ScannedDevice>()
    private val macKeys = LinkedHashMap<String, String>()

    val size: Int
        get() = map.size

    val devices: List<ScannedDevice>
        get() = map.values.toList()

    /** 被合并掉的重复广播次数。 */
    var mergedCount: Int = 0
        private set

    /** 加入一台设备；同标识或同 MAC 已存在时原地更新并返回 false。 */
    fun add(device: ScannedDevice): Boolean {
        val key = device.identity.ifBlank { device.mac.trim().uppercase() }
        val mac = device.mac.trim().uppercase()
        val existing = when {
            map.containsKey(key) -> key
            macKeys.containsKey(mac) -> macKeys.getValue(mac)
            else -> null
        }
        if (existing != null) {
            // 同一 MAC 改名后 identity 会变：先摘掉旧键，再以新 identity 入表，
            // 并把所有指向旧键的 MAC 重新映射，避免列表里残留陈旧条目。
            if (existing != key) {
                map.remove(existing)
                val iterator = macKeys.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.value == existing) entry.setValue(key)
                }
            }
            map[key] = device
            macKeys[mac] = key
            mergedCount++
            return false
        }
        map[key] = device
        macKeys[mac] = key
        return true
    }

    fun clear() {
        map.clear()
        macKeys.clear()
        mergedCount = 0
    }
}
