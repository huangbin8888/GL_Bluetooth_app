package com.guanglu.caliper.core.bluetooth

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.guanglu.caliper.core.bluetooth.device.GuangluCaliperHandler
import com.welie.blessed.BluetoothCentralManager
import com.welie.blessed.BluetoothCentralManagerCallback
import com.welie.blessed.BluetoothPeripheral
import com.welie.blessed.BluetoothPeripheralCallback
import com.welie.blessed.ConnectionState
import com.welie.blessed.GattStatus
import com.welie.blessed.HciStatus
import com.welie.blessed.WriteType
import java.util.concurrent.ConcurrentHashMap

/**
 * blessed-android 传输适配器：设备扫描、连接、通知订阅、命令写入与连接状态查询。
 *
 * @author AI-Generated
 */
class BlessedTransport(
    context: Context,
    private val namePrefix: String = GuangluCaliperHandler.NAME_PREFIX,
    private val onDiagnostic: (String) -> Unit = {},
    private val shouldResumeScan: () -> Boolean = { false }
) : BleTransport {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val peripherals = ConcurrentHashMap<String, BluetoothPeripheral>()
    private val callbacks = ConcurrentHashMap<String, BleConnectionCallback>()
    private val seenInScan = ConcurrentHashMap<String, String>()

    @Volatile
    private var onDevice: (ScannedDevice) -> Unit = {}

    /** 连接前暂停扫描；连接成功后按策略恢复，避免"重新广播自动连接"永久失效。 */
    @Volatile
    private var scanPausedByConnect = false

    private val centralCallback: BluetoothCentralManagerCallback = object : BluetoothCentralManagerCallback() {
        override fun onDiscoveredPeripheral(peripheral: BluetoothPeripheral, scanResult: ScanResult) {
            val cachedName = peripheral.name
            val advertisedName = scanResult.scanRecord?.deviceName
            val name = GuangluCaliperHandler.pickBroadcastName(cachedName, advertisedName)
            if (name == null || !GuangluCaliperHandler.matchesBroadcastName(name, namePrefix)) {
                onDiagnostic("SCAN_SKIP ${peripheral.address} cached=$cachedName advertised=$advertisedName")
                return
            }
            val macKey = peripheral.address.trim().uppercase()
            val previousName = seenInScan.put(macKey, name)
            if (previousName == name) {
                onDiagnostic("SCAN_DEDUP $macKey name=$name")
                return
            }
            val identity = GuangluCaliperHandler.stableScanKey(name, peripheral.address)
            onDiagnostic("SCAN_HIT $macKey name=$name identity=$identity rssi=${scanResult.rssi}")
            onDevice(ScannedDevice(peripheral.address, name, scanResult.rssi, identity))
        }

        override fun onConnectedPeripheral(peripheral: BluetoothPeripheral) {
            peripherals[peripheral.address] = peripheral
            onDiagnostic("CONNECT_OK ${peripheral.address}")
            if (scanPausedByConnect) {
                scanPausedByConnect = false
                if (shouldResumeScan()) {
                    onDiagnostic("SCAN_RESUME_AFTER_CONNECT ${peripheral.address}")
                    central.scanForPeripherals()
                }
            }
        }

        override fun onConnectionFailed(peripheral: BluetoothPeripheral, status: HciStatus) {
            onDiagnostic("CONNECT_FAIL ${peripheral.address} $status")
            peripherals.remove(peripheral.address)
            callbacks.remove(peripheral.address)
                ?.onConnectionFailed(peripheral.address, status.toString())
        }

        override fun onDisconnectedPeripheral(peripheral: BluetoothPeripheral, status: HciStatus) {
            peripherals.remove(peripheral.address)
            callbacks.remove(peripheral.address)
                ?.onDisconnected(peripheral.address, status.toString())
        }
    }

    private val peripheralCallback = object : BluetoothPeripheralCallback() {
        override fun onServicesDiscovered(peripheral: BluetoothPeripheral) {
            val characteristic = peripheral.getCharacteristic(
                GuangluCaliperHandler.SERVICE_UUID,
                GuangluCaliperHandler.CHARACTERISTIC_UUID
            )
            if (characteristic == null) {
                callbacks[peripheral.address]
                    ?.onConnectionFailed(peripheral.address, "CHARACTERISTIC_MISSING")
                return
            }
            if (!peripheral.setNotify(characteristic, true)) {
                callbacks[peripheral.address]
                    ?.onConnectionFailed(peripheral.address, "NOTIFY_SUBSCRIBE_REJECTED")
                return
            }
            callbacks[peripheral.address]?.onReady(peripheral.address)
        }

        override fun onNotificationStateUpdate(
            peripheral: BluetoothPeripheral,
            characteristic: BluetoothGattCharacteristic,
            status: GattStatus
        ) {
            if (status != GattStatus.SUCCESS) {
                callbacks[peripheral.address]
                    ?.onConnectionFailed(peripheral.address, "NOTIFY_STATE_$status")
            }
        }

        override fun onCharacteristicUpdate(
            peripheral: BluetoothPeripheral,
            value: ByteArray,
            characteristic: BluetoothGattCharacteristic,
            status: GattStatus
        ) {
            if (status == GattStatus.SUCCESS) {
                callbacks[peripheral.address]?.onBytes(peripheral.address, value)
            }
        }

        override fun onCharacteristicWrite(
            peripheral: BluetoothPeripheral,
            value: ByteArray,
            characteristic: BluetoothGattCharacteristic,
            status: GattStatus
        ) {
            callbacks[peripheral.address]
                ?.onWriteCompleted(peripheral.address, status == GattStatus.SUCCESS)
        }
    }

    private val central = BluetoothCentralManager(appContext, centralCallback, mainHandler)

    override fun startScan(onDevice: (ScannedDevice) -> Unit) {
        seenInScan.clear()
        this.onDevice = onDevice
        scanPausedByConnect = false
        onDiagnostic("SCAN_START")
        central.scanForPeripherals()
    }

    override fun stopScan() {
        central.stopScan()
        scanPausedByConnect = false
        onDiagnostic("SCAN_STOP")
    }

    override fun connect(mac: String, callback: BleConnectionCallback) {
        // 连接前停止扫描；成功后由 onConnectedPeripheral 按策略恢复。
        central.stopScan()
        scanPausedByConnect = true
        onDiagnostic("CONNECT_REQ $mac")
        callbacks[mac] = callback
        val peripheral = central.getPeripheral(mac)
        peripherals[mac] = peripheral
        central.connectPeripheral(peripheral, peripheralCallback)
    }

    override fun disconnect(mac: String) {
        peripherals.remove(mac)?.let { central.cancelConnection(it) }
        callbacks.remove(mac)
    }

    override fun write(mac: String, bytes: ByteArray): Boolean {
        if (!isConnected(mac)) return false
        val peripheral = peripherals[mac] ?: return false
        val characteristic = peripheral.getCharacteristic(
            GuangluCaliperHandler.SERVICE_UUID,
            GuangluCaliperHandler.CHARACTERISTIC_UUID
        ) ?: return false
        return peripheral.writeCharacteristic(characteristic, bytes, WriteType.WITHOUT_RESPONSE)
    }

    override fun isConnected(mac: String): Boolean =
        peripherals[mac]?.state == ConnectionState.CONNECTED
}
