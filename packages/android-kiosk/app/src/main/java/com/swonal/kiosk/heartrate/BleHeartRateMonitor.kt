package com.swonal.kiosk.heartrate

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal enum class HeartRateConnection { IDLE, SCANNING, CONNECTING, STREAMING }

internal data class HeartRateDevice(val address: String, val name: String)

internal data class HeartRateStatus(
    val connection: HeartRateConnection = HeartRateConnection.IDLE,
    val message: String = "Scan for a heart rate sensor",
    val devices: List<HeartRateDevice> = emptyList(),
    val sensor: String? = null,
    val bpm: Int? = null
)

/** Main-thread state machine. Android's BLE callbacks are posted back to the main thread. */
@SuppressLint("MissingPermission")
internal class BleHeartRateMonitor(
    private val context: Context,
    private val onSample: (Int, Long) -> Unit,
    private val onGap: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val adapter get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val _status = MutableStateFlow(HeartRateStatus())
    val status = _status.asStateFlow()
    private val found = linkedMapOf<String, BluetoothDevice>()
    private var scan: Pair<BluetoothLeScanner, ScanCallback>? = null
    private var gatt: BluetoothGatt? = null
    private var lastReadingElapsedMs: Long? = null
    private val scanTimeout = Runnable {
        stopScan()
        _status.value = _status.value.copy(
            connection = HeartRateConnection.IDLE,
            message = if (found.isEmpty()) "No sensors found. Wear the strap or start broadcasting."
            else "Choose a sensor"
        )
    }
    private val connectTimeout = Runnable { disconnect("Sensor connection timed out. Scan to try again.") }
    private val staleTimeout = Runnable {
        onGap()
        _status.value = _status.value.copy(bpm = null, message = "Waiting for a fresh reading")
    }

    fun missingPermissions(): Array<String> {
        val required = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }

    fun scan() {
        disconnect()
        if (missingPermissions().isNotEmpty()) {
            disconnect("Allow Bluetooth scanning in Android settings")
            return
        }
        val bluetooth = adapter
        if (bluetooth == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            disconnect("Bluetooth Low Energy is unavailable")
            return
        }
        val scanner = bluetooth.bluetoothLeScanner
        if (scanner == null) {
            disconnect("Turn on Bluetooth in Android settings")
            return
        }
        if (Build.VERSION.SDK_INT < 31 &&
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, 0) == 0
        ) {
            disconnect("Turn on Location in Android settings to scan on this tablet")
            return
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (scan?.second !== this || SERVICE_ID !in result.scanRecord?.serviceUuids.orEmpty()) return@post
                    val address = result.device.address
                    if (address in found) return@post
                    val name = result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull()
                    found[address] = result.device
                    val devices = _status.value.devices + HeartRateDevice(
                        address, name?.takeIf { it.isNotBlank() } ?: "Heart rate sensor · " + address.takeLast(5)
                    )
                    _status.value = _status.value.copy(devices = devices, message = "Choose a sensor")
                }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    if (scan?.second === this) disconnect("Scan failed. Check Bluetooth and try again.")
                }
            }
        }
        scan = scanner to callback
        _status.value = HeartRateStatus(HeartRateConnection.SCANNING, "Scanning for heart rate sensors…")
        runCatching {
            // Filter in the callback for compatibility with older controllers.
            scanner.startScan(emptyList(), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            handler.postDelayed(scanTimeout, 10_000L)
        }.onFailure { disconnect("Couldn’t start Bluetooth scan") }
    }

    fun connect(device: HeartRateDevice) {
        val remote = found[device.address] ?: return
        disconnect()
        _status.value = HeartRateStatus(HeartRateConnection.CONNECTING, "Connecting to " + device.name + "…", sensor = device.name)
        gatt = runCatching { remote.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (gatt == null) disconnect("Couldn’t connect. Scan to try again.")
        else handler.postDelayed(connectTimeout, 20_000L)
    }

    fun freshAgeMs(): Long? = lastReadingElapsedMs?.let { SystemClock.elapsedRealtime() - it }
        ?.takeIf { it in 0 until HEART_RATE_STALE_MS }

    fun freshBpm(): Int? {
        val readAt = lastReadingElapsedMs ?: return null
        return _status.value.bpm.takeIf { SystemClock.elapsedRealtime() - readAt < HEART_RATE_STALE_MS }
    }

    fun cancelScan() {
        if (scan != null || _status.value.devices.isNotEmpty()) disconnect()
    }

    fun disconnect(message: String = "Scan for a heart rate sensor") {
        stopScan()
        handler.removeCallbacks(connectTimeout)
        handler.removeCallbacks(staleTimeout)
        val connection = gatt
        gatt = null
        lastReadingElapsedMs = null
        runCatching { connection?.disconnect() }
        runCatching { connection?.close() }
        found.clear()
        onGap()
        _status.value = HeartRateStatus(message = message)
    }

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        val current = scan
        scan = null
        if (current != null) runCatching { current.first.stopScan(current.second) }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) {
            onCurrent(connection) {
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    disconnect("Sensor disconnected. Scan to reconnect.")
                } else if (newState == BluetoothProfile.STATE_CONNECTED && !connection.discoverServices()) {
                    disconnect("Couldn’t read sensor services")
                }
            }
        }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) {
            onCurrent(connection) {
                val measurement = connection.getService(SERVICE_ID.uuid)?.getCharacteristic(MEASUREMENT_ID)
                val notifications = measurement?.getDescriptor(NOTIFICATION_ID)
                if (status != BluetoothGatt.GATT_SUCCESS || measurement == null || notifications == null ||
                    !connection.setCharacteristicNotification(measurement, true)
                ) {
                    disconnect("This sensor did not offer heart rate notifications")
                    return@onCurrent
                }
                notifications.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (!connection.writeDescriptor(notifications)) disconnect("Couldn’t subscribe to heart rate")
            }
        }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != NOTIFICATION_ID || descriptor.characteristic.uuid != MEASUREMENT_ID) return
            onCurrent(connection) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    handler.removeCallbacks(connectTimeout)
                    _status.value = _status.value.copy(
                        connection = HeartRateConnection.STREAMING, message = "Waiting for a reading"
                    )
                } else {
                    disconnect("Sensor refused heart rate notifications. Check its pairing settings.")
                }
            }
        }

        @Deprecated("Used by the Android 6 Bluetooth stack")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == MEASUREMENT_ID) measurement(connection, characteristic.value?.copyOf() ?: return)
        }

        override fun onCharacteristicChanged(
            connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
        ) {
            if (characteristic.uuid == MEASUREMENT_ID) measurement(connection, value)
        }
    }

    private fun measurement(connection: BluetoothGatt, data: ByteArray) {
        val elapsed = SystemClock.elapsedRealtime()
        val bpm = decodeHeartRateMeasurement(data)
        onCurrent(connection) {
            if (_status.value.connection != HeartRateConnection.STREAMING) return@onCurrent
            handler.removeCallbacks(staleTimeout)
            if (bpm == null || SystemClock.elapsedRealtime() - elapsed >= HEART_RATE_STALE_MS) {
                staleTimeout.run()
                return@onCurrent
            }
            lastReadingElapsedMs = elapsed
            onSample(bpm, elapsed)
            _status.value = _status.value.copy(bpm = bpm, message = "Receiving heart rate")
            handler.postAtTime(staleTimeout, SystemClock.uptimeMillis() + HEART_RATE_STALE_MS -
                (SystemClock.elapsedRealtime() - elapsed))
        }
    }

    private fun onCurrent(connection: BluetoothGatt, block: () -> Unit) {
        handler.post {
            if (gatt !== connection) return@post
            runCatching(block).onFailure { disconnect("Bluetooth connection interrupted") }
        }
    }

    private companion object {
        fun sigUuid(short: String): UUID = UUID.fromString("0000" + short + "-0000-1000-8000-00805f9b34fb")
        val SERVICE_ID = ParcelUuid(sigUuid("180d"))
        val MEASUREMENT_ID = sigUuid("2a37")
        val NOTIFICATION_ID = sigUuid("2902")
    }
}
