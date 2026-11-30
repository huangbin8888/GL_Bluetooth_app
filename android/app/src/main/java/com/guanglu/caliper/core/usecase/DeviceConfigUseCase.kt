package com.guanglu.caliper.core.usecase

import com.guanglu.caliper.core.database.dao.DeviceDao
import com.guanglu.caliper.core.database.entity.Device
import com.guanglu.caliper.core.model.deviceDisplayName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 连接登记时的显示名决策：已有本地登记名（改名或保存登记写入 customName）时保留，
 * 避免重连把自动名 GL-BLE#尾4位 覆盖回去，导致各处显示回退到旧名。
 *
 * @author AI-Generated
 */
internal fun connectedDeviceName(customName: String?, autoName: String): String =
    customName?.trim()?.takeIf { it.isNotEmpty() } ?: autoName

/**
 * 改名落库后的两个名字段：登记名与自定义名统一为新名。
 * deviceDisplayName 以 customName 优先，两字段一致可保证检测页、连接页、导出读取点同步。
 *
 * @author AI-Generated
 */
internal fun renamedDeviceFields(name: String): Pair<String, String> = name.trim() to name.trim()

/**
 * MAC 到显示名映射，供 deviceNames() Flow 与导出共用；改名落库后随 Room 观察重新发射。
 *
 * @author AI-Generated
 */
internal fun deviceNameMap(devices: List<Device>): Map<String, String> =
    devices.associate { device ->
        device.mac to deviceDisplayName(device.name, device.customName, device.mac)
    }

/**
 * 按 MAC 登记设备端参数。
 *
 * @author AI-Generated
 */
class DeviceConfigUseCase(
    private val dao: DeviceDao,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    fun registerConnected(mac: String, name: String, channelNo: Int) {
        scope.launch {
            val existing = dao.find(mac)
            // 已有本地登记名时不再用自动名覆盖，保护改名/保存登记的结果不被重连回退。
            val displayName = connectedDeviceName(existing?.customName, name)
            dao.upsert(
                (existing ?: Device(mac = mac, name = displayName)).copy(
                    name = displayName,
                    lastConnectedAt = System.currentTimeMillis(),
                    isLastUsed = true,
                    channelNo = channelNo
                )
            )
            dao.clearLastUsed()
            dao.markLastUsed(mac)
        }
    }

    fun saveRegistration(
        mac: String,
        name: String,
        channelNo: Int,
        customName: String?,
        autoEmitSeconds: Int?,
        sleepEnabled: Boolean,
        sleepMinutes: Int?,
        terminator: String
    ) {
        scope.launch {
            val existing = dao.find(mac)
            dao.upsert(
                (existing ?: Device(mac = mac, name = name)).copy(
                    name = name,
                    channelNo = channelNo,
                    customName = customName,
                    autoEmitSeconds = autoEmitSeconds,
                    sleepEnabled = sleepEnabled,
                    sleepMinutes = sleepMinutes,
                    terminator = if (terminator == "TAB") "TAB" else "CR"
                )
            )
        }
    }

    suspend fun load(mac: String): Device? = withContext(Dispatchers.IO) { dao.find(mac) }

    /** 最近连接过的设备，按最后连接时间倒序，用于启动时自动重连。 */
    suspend fun recentDevices(limit: Int): List<Device> = withContext(Dispatchers.IO) { dao.recent(limit) }

    /** NAM 改名成功后同步本地登记名；记录不存在时新建，避免静默跳过导致各处显示旧名。 */
    fun renameDevice(mac: String, name: String) {
        scope.launch {
            val existing = dao.find(mac)
            val (newName, newCustomName) = renamedDeviceFields(name)
            // 与 registerConnected 竞态时记录可能尚未落库：补齐 lastConnectedAt 保证立即出现在已登记列表。
            val base = existing ?: Device(mac = mac, name = newName, lastConnectedAt = System.currentTimeMillis())
            dao.upsert(base.copy(name = newName, customName = newCustomName))
        }
    }
}
