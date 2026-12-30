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
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class HeartRateConnection { IDLE, SCANNING, CONNECTING, BONDING, STREAMING }

data class HeartRateDevice(
    val address: String,
    val name: String,
    val rssi: Int = 0
)

data class HeartRateStatus(
    val connection: HeartRateConnection = HeartRateConnection.IDLE,
    val message: String = "Scan for a watch or heart rate strap",
    val devices: List<HeartRateDevice> = emptyList(),
    val sensorName: String? = null,
    val sensorAddress: String? = null,
    val bpm: Int? = null,
    /** Connect try within the current sequence (1-based), 0 outside one. */
    val attempt: Int = 0,
    val maxAttempts: Int = 0,
    /** Short text for the ♥ strip while idle (why the last connect stopped), or null for the default. */
    val stripNote: String? = null
)

/** How one connect sequence (one tap, or one background reconnect) ended. */
data class HrSequenceResult(
    val userInitiated: Boolean,
    val ownerUserId: String?,
    val success: Boolean,
    /** Null on success, and when the sequence was cancelled (Disconnect, a new scan). */
    val failure: HrFailure?
)

/**
 * Standard Bluetooth SIG Heart Rate Service (0x180D / 0x2A37) central monitor.
 *
 * Hardened for wearables on Android 6.0 (API 23 / Tonal V1):
 * - Uses `BluetoothDevice.TRANSPORT_LE` on `connectGatt` (dual-mode watches such as Pixel Watch).
 * - One tap (or one background reconnect) runs a **connect sequence**: up to
 *   [HrRetryPolicy.MAX_ATTEMPTS] tries with a short backoff. Android 6 often fails a connect
 *   after ~1 s with GATT 133 (HCI 0x3E); each failed try closes its `BluetoothGatt` and the next
 *   one scans again, matching the remembered address or the name, so a watch that rotated its
 *   Bluetooth address (RPA) is still found. A bonded device that stands for the target is
 *   preferred ([HrDeviceMatcher]).
 * - Pairing: when the watch asks for a secure link, Android starts pairing and sends
 *   `PAIRING_REQUEST` to the Settings app, whose confirmation would stay hidden behind the kiosk.
 *   For a connect the lifter started (weight off), the kiosk brings that confirmation to the
 *   front ([SettingsPairingPrompt]); the bond is then kept, so later sessions need no prompt. A
 *   pairing can ask twice (consent, then passkey): each request gets its dialog ([HrPairingDialogs]).
 *   While the prompt is up the weight state is checked every [WEIGHT_GUARD_MS]: if the weight
 *   comes on, the kiosk comes back to the front and the pairing is cancelled, so WEIGHT OFF is
 *   never covered. Background reconnects never show a prompt.
 * - Heart rate is display and statistics only: nothing here talks to the motor.
 *
 * Main-thread state machine: all Android BLE callbacks are marshaled onto the main Looper.
 */
@SuppressLint("MissingPermission")
class BleHeartRateMonitor(
    private val context: Context,
    private val onSample: (bpm: Int, elapsedMs: Long, sensorName: String, ownerUserId: String?) -> Unit,
    private val onGap: () -> Unit,
    private val onConnected: (address: String, name: String, ownerUserId: String?) -> Unit = { _, _, _ -> },
    /** Whether a pairing prompt may cover the kiosk right now (weight off, screen awake). */
    private val pairingPromptAllowed: () -> Boolean = { false },
    /** Brings the kiosk's own screen back to the front (after, or instead of, a pairing prompt). */
    private val bringKioskToFront: () -> Unit = {},
    /** Whether another lifter remembers a sensor of this name (then it isn't matched by name). */
    private val nameIsShared: (ownerUserId: String?, name: String) -> Boolean = { _, _ -> false }
) : HrAutoMonitor {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val adapter get() = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val _status = MutableStateFlow(HeartRateStatus())
    val status = _status.asStateFlow()

    /** Called on the main thread when a connect sequence ends (success, failure or cancel). */
    override var onSequenceFinished: ((HrSequenceResult) -> Unit)? = null

    /** Called on the main thread when the lifter taps Disconnect (with the owner of the connection). */
    override var onUserDisconnected: ((ownerUserId: String?) -> Unit)? = null

    private val found = linkedMapOf<String, BluetoothDevice>()
    private var scan: Pair<BluetoothLeScanner, ScanCallback>? = null
    private var gatt: BluetoothGatt? = null
    private var subscribed = false
    private var activeDeviceName: String = DEFAULT_SENSOR_NAME
    private var activeDeviceAddress: String? = null
    private var activeOwnerUserId: String? = null
    private var lastReadingElapsedMs: Long? = null
    private var btReceiverRegistered = false

    private class Sequence(
        val target: HrTarget,
        val ownerUserId: String?,
        val userInitiated: Boolean
    ) {
        var attempt = 0
        var bondedAddress: String? = null
        /** Pairings this sequence raised a dialog for (not dialogs: one pairing can need two). */
        var pairingsPrompted = 0

        // Per try (reset by [resetTry]):
        var linkUp = false
        /** Connecting to a bonded watch the scan didn't see. */
        var unseen = false
        var bonding = false
        var awaitingBondToSubscribe = false
        var pairingRequestSeen = false
        var bondingStartedAtMs = 0L

        fun resetTry() {
            linkUp = false
            unseen = false
            bonding = false
            awaitingBondToSubscribe = false
            pairingRequestSeen = false
        }
    }

    private var seq: Sequence? = null

    /** Same-link subscribe retries (upstream #440), reset with each link. */
    private var cccdAttempt = 0

    /** The one pending subscribe: posting again replaces it, so a repeated callback can't queue two. */
    private val subscribeNow = Runnable {
        val connection = gatt ?: return@Runnable
        runCatching { subscribeToHeartRate(connection) }.onFailure { disconnect("Bluetooth connection interrupted") }
    }

    private val listingScanTimeout = Runnable {
        stopScan()
        _status.value = _status.value.copy(
            connection = HeartRateConnection.IDLE,
            message = if (found.isEmpty()) {
                "No sensors found. On Pixel Watch enable Connected Fitness; on Apple Watch start a BLE broadcaster."
            } else {
                "Choose a wearable or sensor"
            }
        )
    }

    private val locateWindowEnded = Runnable { seq?.let { onLocateWindowEnded(it) } }
    private val retryNow = Runnable { seq?.let { nextTry(it) } }

    private val connectTimeout = Runnable {
        val s = seq
        if (s != null) attemptFailed(s, HrFailure(HrFailureKind.TIMEOUT))
        else disconnect("Sensor connection timed out. Make sure heart-rate sharing is active and scan again.")
    }

    private val bondTimeout = Runnable {
        val s = seq ?: return@Runnable
        gatt?.device?.let { SettingsPairingPrompt.cancelPairing(it) }
        attemptFailed(s, HrFailure(HrFailureKind.PAIRING_FAILED))
    }

    /** Connected and subscribed without pairing: the sequence is done even before the first BPM. */
    private val firstSampleGrace = Runnable {
        val s = seq ?: return@Runnable
        if (subscribed && !s.bonding) endSequence(s, null)
    }

    /** No PAIRING_REQUEST reached the kiosk after bonding started: raise a plain "Pair?" consent. */
    private val promptFallback = Runnable {
        val s = seq ?: return@Runnable
        val device = gatt?.device ?: return@Runnable
        if (s.bonding && !s.pairingRequestSeen && promptDevice == null) {
            s.pairingRequestSeen = true // no longer waited for
            maybeShowPrompt(s, device, HrPairingPromptSpec.VARIANT_CONSENT, null)
        }
    }

    /**
     * Runs all through a pairing: if the weight comes on (or the screen sleeps), the pairing is
     * cancelled, and a prompt on screen is covered by the kiosk first, so WEIGHT OFF never is. Also
     * takes a prompt down if no bond result arrives within [PROMPT_MAX_MS] of its latest step, or
     * [HrPairingPolicy.PAIRING_MAX_MS] of its first.
     */
    private val weightGuard = object : Runnable {
        override fun run() {
            val prompt = promptDevice
            val device = prompt ?: gatt?.device?.takeIf { seq?.bonding == true } ?: return
            val now = SystemClock.elapsedRealtime()
            val dialogs = promptDialogs.takeIf { prompt != null }
            val stop = HrPairingPolicy.stop(
                allowed = pairingPromptAllowed(),
                promptAgeMs = dialogs?.stepAgeMs(now),
                promptMaxMs = PROMPT_MAX_MS,
                pairingAgeMs = dialogs?.pairingAgeMs(now)
            )
            if (stop == HrPairingStop.NONE) {
                handler.postDelayed(this, WEIGHT_GUARD_MS)
                return
            }
            // Kiosk to the front first, then stop pairing (the dialog closes itself on "no bond").
            if (prompt != null) bringKioskToFront()
            promptDevice = null
            promptDialogs = null
            SettingsPairingPrompt.cancelPairing(device)
            val kind = if (stop == HrPairingStop.OVERDUE) HrFailureKind.PAIRING_FAILED else HrFailureKind.WEIGHT_ON
            seq?.let { endSequence(it, HrFailure(kind)) }
        }
    }

    private val bringFrontAfterPrompt = Runnable { bringKioskToFront() }

    /** The device whose Settings pairing prompt the kiosk raised and that hasn't resolved yet. */
    private var promptDevice: BluetoothDevice? = null
    /** The dialogs of [promptDevice]'s pairing; set and cleared with it. */
    private var promptDialogs: HrPairingDialogs? = null
    private var kioskPaused = false

    private val staleTimeout = Runnable {
        onGap()
        _status.value = _status.value.copy(bpm = null, message = "Waiting for a fresh reading")
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            intent ?: return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            when (intent.action) {
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                    handler.post { onBondState(device, state) }
                }
                BluetoothDevice.ACTION_PAIRING_REQUEST -> {
                    val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, BluetoothDevice.ERROR)
                    val key = if (intent.hasExtra(BluetoothDevice.EXTRA_PAIRING_KEY)) {
                        intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, Int.MIN_VALUE)
                    } else {
                        null
                    }
                    handler.post { onPairingRequest(device, variant, key) }
                }
            }
        }
    }

    fun missingPermissions(): Array<String> {
        val required = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.filter { appContext.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }

    /** Why a scan/connect can't start right now, or null when Bluetooth, Location and permissions are ready. */
    private fun readinessError(): String? {
        if (missingPermissions().isNotEmpty()) return "Allow Bluetooth scanning permission in Android settings"
        val bluetooth = adapter
        if (bluetooth == null || !appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            return "Bluetooth Low Energy is unavailable on this device"
        }
        if (!bluetooth.isEnabled || bluetooth.bluetoothLeScanner == null) return "Turn on Bluetooth in Android settings"
        if (Build.VERSION.SDK_INT < 31 &&
            Settings.Secure.getInt(appContext.contentResolver, Settings.Secure.LOCATION_MODE, 0) == 0
        ) {
            return "Turn on Location in Android settings to scan BLE sensors on Android 6"
        }
        return null
    }

    /** Bluetooth, Location and permissions are ready for a quiet background connect. */
    override fun isReadyForBackgroundConnect(): Boolean = runCatching { readinessError() == null }.getOrDefault(false)

    /** Not scanning, connecting, pairing or streaming. */
    override val isIdle: Boolean get() = seq == null && gatt == null && scan == null

    /**
     * Without a target: scans for BLE Heart Rate Service (`0x180D`) peripherals and lists them.
     * With [autoConnectAddress] and/or [autoConnectName] (Reconnect): runs a connect sequence to
     * that sensor (scan, connect, retries; handles RPA rotation and prefers a bonded device).
     */
    fun scan(autoConnectAddress: String? = null, autoConnectName: String? = null, ownerUserId: String? = null) {
        val target = HrTarget(autoConnectAddress?.takeIf { it.isNotBlank() }, autoConnectName)
        if (target.address != null || target.usableName != null) {
            startSequence(target, ownerUserId, userInitiated = true, tapped = null)
            return
        }

        disconnect()
        activeOwnerUserId = ownerUserId?.takeIf { it.isNotBlank() }
        readinessError()?.let { disconnect(it); return }
        val scanner = adapter?.bluetoothLeScanner ?: run { disconnect("Turn on Bluetooth in Android settings"); return }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (scan?.second !== this) return@post
                    val uuids = result.scanRecord?.serviceUuids.orEmpty()
                    if (SERVICE_ID !in uuids) return@post
                    val address = result.device.address
                    val name = advertisedName(result) ?: DEFAULT_SENSOR_NAME
                    val isNew = address !in found
                    found[address] = result.device
                    if (isNew) {
                        val devices = _status.value.devices + HeartRateDevice(address, name, result.rssi)
                        _status.value = _status.value.copy(
                            devices = devices,
                            message = "Found ${devices.size} sensor${if (devices.size == 1) "" else "s"} — tap to connect"
                        )
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    if (scan?.second !== this) return@post
                    disconnect("Bluetooth scan failed (code $errorCode). Try again.")
                }
            }
        }

        _status.value = HeartRateStatus(
            connection = HeartRateConnection.SCANNING,
            message = "Scanning for watches & heart rate sensors…"
        )
        if (!startLeScan(scanner, callback)) {
            disconnect("Couldn’t start Bluetooth scan. Try again.")
            return
        }
        handler.postDelayed(listingScanTimeout, SCAN_TIMEOUT_MS)
    }

    /** Stops a listing scan (Scan Wearables). A connect sequence (Reconnect, a tapped sensor) keeps going. */
    fun cancelScan() {
        if (seq != null || _status.value.connection != HeartRateConnection.SCANNING) return
        stopScan()
        _status.value = _status.value.copy(
            connection = HeartRateConnection.IDLE,
            message = if (found.isEmpty()) "Scan stopped" else "Choose a wearable or sensor"
        )
    }

    /** Connects to a sensor tapped in the list (a full connect sequence with retries). */
    fun connect(device: HeartRateDevice, ownerUserId: String? = activeOwnerUserId) {
        startSequence(HrTarget(device.address, device.name), ownerUserId, userInitiated = true, tapped = device)
    }

    /**
     * Quietly reconnects to a remembered sensor (no dialogs, no pairing prompt). Returns false,
     * changing nothing, when the monitor is busy or Bluetooth isn't ready.
     */
    override fun autoConnect(address: String?, name: String?, ownerUserId: String?): Boolean {
        if (!isIdle || !isReadyForBackgroundConnect()) return false
        val target = HrTarget(address?.takeIf { it.isNotBlank() }, name)
        if (target.address == null && target.usableName == null) return false
        return startSequence(target, ownerUserId, userInitiated = false, tapped = null)
    }

    /** Stops looking or connecting as the screen goes to sleep; a connection already streaming stays. */
    override fun pauseForSleep() {
        val s = seq
        when {
            s == null -> cancelScan()
            subscribed && !s.bonding -> endSequence(s, null)
            else -> disconnect()
        }
    }

    /**
     * Drops an automatic search still running for someone other than [userId], and the strip's
     * note about their watch. A connection, and a connect someone tapped, stay.
     */
    override fun onActiveLifterChanged(userId: String) {
        val s = seq
        if (s != null) {
            if (!s.userInitiated && !subscribed && s.ownerUserId != userId) disconnect()
        } else if (isIdle && _status.value.stripNote != null) {
            _status.value = HeartRateStatus()
        }
    }

    fun freshBpm(): Int? {
        val elapsed = lastReadingElapsedMs ?: return null
        if (SystemClock.elapsedRealtime() - elapsed >= HEART_RATE_STALE_MS) return null
        return _status.value.bpm
    }

    /**
     * Ends any scan, connect sequence or connection. [byUser]: the lifter tapped Disconnect, so
     * background reconnects leave this lifter alone until they connect again.
     */
    fun disconnect(message: String = "Scan for a watch or heart rate strap", byUser: Boolean = false) {
        val s = seq
        // Read before [resetConnection] closes what the tap ended.
        val owner = HrDisconnectPolicy.turnedOffFor(s != null, s?.ownerUserId, gatt != null, activeOwnerUserId)
        resetConnection()
        activeDeviceAddress = null
        activeOwnerUserId = null
        found.clear()
        onGap()
        _status.value = HeartRateStatus(message = message)
        if (s != null) {
            onSequenceFinished?.invoke(HrSequenceResult(s.userInitiated, s.ownerUserId, success = false, failure = null))
        }
        if (byUser) onUserDisconnected?.invoke(owner)
    }

    /** The kiosk's screen was covered or came back: how it knows a pairing dialog was closed. */
    fun onKioskPaused() {
        kioskPaused = true
        promptDialogs?.onKioskPaused()
    }

    fun onKioskResumed() {
        kioskPaused = false
        promptDialogs?.onKioskResumed()
    }

    // --- Connect sequence ---

    private fun startSequence(
        target: HrTarget,
        ownerUserId: String?,
        userInitiated: Boolean,
        tapped: HeartRateDevice?
    ): Boolean {
        readinessError()?.let { error ->
            if (userInitiated) disconnect(error)
            return false
        }
        val tappedDevice = tapped?.let { found[it.address] }
        val wasScanning = scan != null
        val previous = seq
        resetConnection()
        if (previous != null) {
            onSequenceFinished?.invoke(
                HrSequenceResult(previous.userInitiated, previous.ownerUserId, success = false, failure = null)
            )
        }
        found.clear()
        activeOwnerUserId = ownerUserId?.takeIf { it.isNotBlank() }
        activeDeviceName = target.usableName ?: tapped?.name?.let { HrDeviceMatcher.usableName(it) } ?: DEFAULT_SENSOR_NAME
        activeDeviceAddress = target.address
        // The previous connection's reading leaves the screen at once.
        onGap()
        val shared = target.usableName?.let { nameIsShared(activeOwnerUserId, it) } == true
        val s = Sequence(target.copy(matchByName = !shared), activeOwnerUserId, userInitiated)
        seq = s
        registerBtReceiver()
        if (tappedDevice != null) {
            // Just seen in the list: no new scan (a retry scans again).
            s.attempt = 1
            s.bondedAddress = bondedAddressFor(s.target)
            connectAfter(s, tappedDevice, HrRetryPolicy.settleMs(wasScanning))
        } else {
            nextTry(s)
        }
        return true
    }

    /** Starts the next try: scan for the target (bonded device preferred), then connect. */
    private fun nextTry(s: Sequence) {
        if (seq !== s) return
        s.attempt++
        s.resetTry()
        s.bondedAddress = bondedAddressFor(s.target)
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) {
            endSequence(s, HrFailure(HrFailureKind.NOT_FOUND), "Turn on Bluetooth in Android settings")
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (scan?.second !== this || seq !== s) return@post
                    if (SERVICE_ID !in result.scanRecord?.serviceUuids.orEmpty()) return@post
                    val name = advertisedName(result)
                    val match = HrDeviceMatcher.match(s.target, result.device.address, name, s.bondedAddress)
                    val elapsed = SystemClock.elapsedRealtime() - startedAt
                    if (!HrDeviceMatcher.accept(match, s.bondedAddress, elapsed)) return@post
                    stopScan()
                    handler.removeCallbacks(locateWindowEnded)
                    HrDeviceMatcher.usableName(name)?.let { activeDeviceName = it }
                    activeDeviceAddress = result.device.address
                    publish(s, HeartRateConnection.CONNECTING, "Connecting to $activeDeviceName…${tryLabel(s)}")
                    connectAfter(s, result.device, HrRetryPolicy.settleMs(scanWasRunning = true))
                }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    if (scan?.second !== this || seq !== s) return@post
                    stopScan()
                    handler.removeCallbacks(locateWindowEnded)
                    attemptFailed(s, HrFailure(HrFailureKind.CONNECT_FAILED, null))
                }
            }
        }
        publish(s, HeartRateConnection.SCANNING, "Looking for $activeDeviceName…${tryLabel(s)}")
        if (!startLeScan(scanner, callback)) {
            attemptFailed(s, HrFailure(HrFailureKind.CONNECT_FAILED, null))
            return
        }
        handler.postDelayed(locateWindowEnded, if (s.attempt == 1) SCAN_TIMEOUT_MS else RETRY_SCAN_WINDOW_MS)
    }

    private fun onLocateWindowEnded(s: Sequence) {
        if (seq !== s || scan == null) return
        stopScan()
        val bonded = s.bondedAddress
        val device = bonded?.let { runCatching { adapter?.getRemoteDevice(it) }.getOrNull() }
        if (device != null && HrRetryPolicy.connectUnseen(bonded, s.userInitiated)) {
            // A bonded device's stored identity can be reached directly even if its adverts were missed.
            activeDeviceAddress = bonded
            s.unseen = true
            connectAfter(s, device, HrRetryPolicy.settleMs(scanWasRunning = true))
        } else {
            attemptFailed(s, HrFailure(HrFailureKind.NOT_FOUND))
        }
    }

    private fun connectAfter(s: Sequence, device: BluetoothDevice, delayMs: Long) {
        if (delayMs <= 0L) {
            connectTry(s, device)
            return
        }
        publish(s, HeartRateConnection.CONNECTING, "Connecting to $activeDeviceName…${tryLabel(s)}")
        handler.postDelayed({ if (seq === s && gatt == null) connectTry(s, device) }, delayMs)
    }

    private fun connectTry(s: Sequence, device: BluetoothDevice) {
        if (seq !== s) return
        closeGatt()
        activeDeviceAddress = device.address
        publish(s, HeartRateConnection.CONNECTING, "Connecting to $activeDeviceName…${tryLabel(s)}")
        val connection = runCatching {
            // TRANSPORT_LE (API 23+) is critical for dual-mode watches like Pixel Watch to avoid GATT 133.
            device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        if (connection == null) {
            attemptFailed(s, HrFailure(HrFailureKind.CONNECT_FAILED, null))
            return
        }
        gatt = connection
        handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
    }

    /** One try failed: close it, then retry after a short backoff, or end the sequence. */
    private fun attemptFailed(s: Sequence, reported: HrFailure) {
        if (seq !== s) return
        val failure = HrRetryPolicy.outcome(reported, s.unseen, s.linkUp)
        cancelTryTimers()
        stopScan()
        takeDownPrompt()
        if (s.bonding) gatt?.device?.let { SettingsPairingPrompt.cancelPairing(it) }
        closeGatt()
        s.resetTry()
        if (HrRetryPolicy.shouldRetry(s.attempt, failure)) {
            val next = s.attempt + 1
            _status.value = statusFor(
                s,
                HeartRateConnection.CONNECTING,
                "${failure.cause().replaceFirstChar { it.uppercase() }} — trying again ($next of ${HrRetryPolicy.MAX_ATTEMPTS})…"
            ).copy(attempt = next)
            handler.postDelayed(retryNow, HrRetryPolicy.backoffMs(s.attempt))
        } else {
            endSequence(s, failure)
        }
    }

    /** Ends [s]: on success ([failure] null) the connection stays; otherwise everything closes. */
    private fun endSequence(s: Sequence, failure: HrFailure?, messageOverride: String? = null) {
        if (seq !== s) return
        seq = null
        cancelTryTimers()
        handler.removeCallbacks(retryNow)
        if (failure != null) {
            takeDownPrompt()
            stopScan()
            if (s.bonding) gatt?.device?.let { SettingsPairingPrompt.cancelPairing(it) }
            closeGatt()
            unregisterBtReceiver()
            activeDeviceAddress = null
            activeOwnerUserId = null
            found.clear()
            onGap()
            _status.value = HeartRateStatus(
                message = messageOverride ?: finalMessage(s, failure),
                sensorName = activeDeviceName,
                stripNote = stripNote(failure)
            )
        } else {
            _status.value = _status.value.copy(attempt = 0, maxAttempts = 0)
        }
        onSequenceFinished?.invoke(HrSequenceResult(s.userInitiated, s.ownerUserId, failure == null, failure))
    }

    private fun finalMessage(s: Sequence, failure: HrFailure): String = when (failure.kind) {
        HrFailureKind.NOT_FOUND ->
            "Couldn’t find $activeDeviceName. Turn on heart-rate sharing on the watch (Connected Fitness), then tap Reconnect."
        HrFailureKind.NO_HEART_RATE_SERVICE ->
            "This device did not offer standard Heart Rate notifications (0x2A37)"
        HrFailureKind.WEIGHT_ON ->
            "Pairing stopped: it needs the weight off. With the weight off, tap Reconnect."
        HrFailureKind.PAIRING_FAILED, HrFailureKind.PAIRING_NEEDED ->
            "$activeDeviceName asked to pair and it didn’t finish. Accept the pairing request on the watch and on the Tonal, then tap Reconnect."
        else ->
            "Couldn’t connect to $activeDeviceName after ${s.attempt} ${if (s.attempt == 1) "try" else "tries"} " +
                "(${failure.cause()}). Check that heart-rate sharing is on, then tap Reconnect."
    }

    private fun stripNote(failure: HrFailure): String? = when (failure.kind) {
        HrFailureKind.PAIRING_FAILED, HrFailureKind.PAIRING_NEEDED -> "Pairing needed · tap to pair"
        HrFailureKind.NOT_FOUND -> HrStripText.notFound(activeDeviceName)
        HrFailureKind.WEIGHT_ON -> "Pairing stopped · tap to retry"
        HrFailureKind.NO_HEART_RATE_SERVICE -> null
        else -> "$activeDeviceName didn’t connect · tap to retry"
    }

    // --- Pairing ---

    private fun isCurrentDevice(device: BluetoothDevice): Boolean =
        gatt?.device?.address?.equals(device.address, ignoreCase = true) == true

    /** The prompt's pairing ended (bonded or not): the dialog closes itself; make sure the kiosk is in front. */
    private fun promptResolved() {
        if (promptDevice == null) return
        promptDevice = null
        promptDialogs = null
        handler.removeCallbacks(weightGuard)
        handler.removeCallbacks(bringFrontAfterPrompt)
        handler.postDelayed(bringFrontAfterPrompt, BRING_FRONT_DELAY_MS)
    }

    /** Cancels a pairing whose prompt is still up (the dialog then closes) and returns to the kiosk. */
    private fun takeDownPrompt() {
        val device = promptDevice ?: return
        // Kiosk to the front first, as [weightGuard] does: WEIGHT OFF doesn't wait for the dialog to close
        bringKioskToFront()
        SettingsPairingPrompt.cancelPairing(device)
        promptResolved()
    }

    private fun onBondState(device: BluetoothDevice, state: Int) {
        if (state != BluetoothDevice.BOND_BONDING &&
            promptDevice?.address?.equals(device.address, ignoreCase = true) == true
        ) {
            promptResolved()
        }
        val s = seq ?: return
        if (!isCurrentDevice(device)) return
        when (state) {
            BluetoothDevice.BOND_BONDING -> onBondingStarted(s, device)
            BluetoothDevice.BOND_BONDED -> onBonded(s)
            BluetoothDevice.BOND_NONE -> if (s.bonding) attemptFailed(s, HrFailure(HrFailureKind.PAIRING_FAILED))
        }
    }

    private fun onBondingStarted(s: Sequence, device: BluetoothDevice) {
        if (s.bonding) return
        s.bonding = true
        s.bondingStartedAtMs = SystemClock.elapsedRealtime()
        handler.removeCallbacks(connectTimeout)
        handler.removeCallbacks(firstSampleGrace)
        handler.postDelayed(bondTimeout, HrPairingPolicy.stepTimeoutMs(0L))
        handler.removeCallbacks(weightGuard)
        handler.postDelayed(weightGuard, WEIGHT_GUARD_MS)
        if (!s.userInitiated) {
            // No prompt may appear in the background: stop pairing; the next try often gets an
            // unencrypted link (the watch rotates its address and allows it), else "Pairing needed".
            SettingsPairingPrompt.cancelPairing(device)
            attemptFailed(s, HrFailure(HrFailureKind.PAIRING_NEEDED))
            return
        }
        if (!pairingPromptAllowed()) {
            SettingsPairingPrompt.cancelPairing(device)
            endSequence(s, HrFailure(HrFailureKind.WEIGHT_ON))
            return
        }
        publish(s, HeartRateConnection.BONDING, "Pairing with $activeDeviceName — accept on the Tonal and on the watch…")
        if (!s.pairingRequestSeen) handler.postDelayed(promptFallback, PROMPT_FALLBACK_MS)
    }

    private fun onPairingRequest(device: BluetoothDevice, variant: Int, key: Int?) {
        val current = isCurrentDevice(device)
        // Never the key or the address.
        Log.i(TAG, "pairing request: variant $variant, key ${key != null}, current sensor $current")
        if (!current) return
        val s = seq
        if (s == null) {
            // Readings can start before the pairing ends: a further step of a pairing whose dialog
            // the kiosk raised (for a connect the lifter started) still needs its own.
            if (promptDevice?.address?.equals(device.address, ignoreCase = true) == true) {
                maybeShowPrompt(null, device, variant, key)
            }
            return
        }
        s.pairingRequestSeen = true
        handler.removeCallbacks(promptFallback)
        if (!s.bonding) onBondingStarted(s, device)
        if (seq !== s || !s.bonding) return
        maybeShowPrompt(s, device, variant, key)
    }

    /** [s] is null once the sequence has finished and only the pairing is left. */
    private fun maybeShowPrompt(s: Sequence?, device: BluetoothDevice, variant: Int, key: Int?) {
        if (s != null && !s.userInitiated) return
        val request = HrPairingRequest.of(variant, key)
        val dialogs = promptDialogs ?: HrPairingDialogs()
        val step = dialogs.next(request, s?.pairingsPrompted ?: 0)
        Log.i(TAG, "pairing request: $step")
        if (step == HrPromptStep.SAME_REQUEST || step == HrPromptStep.STEP_LIMIT) return
        if (!pairingPromptAllowed()) {
            // Between two steps a dialog may still be up: kiosk to the front first.
            if (promptDevice != null) bringKioskToFront()
            SettingsPairingPrompt.cancelPairing(device)
            if (s != null) endSequence(s, HrFailure(HrFailureKind.WEIGHT_ON)) else takeDownPrompt()
            return
        }
        if (step == HrPromptStep.ATTEMPT_LIMIT && s != null) {
            // Already asked (and it didn't finish): don't keep popping dialogs; try without pairing.
            SettingsPairingPrompt.cancelPairing(device)
            attemptFailed(s, HrFailure(HrFailureKind.PAIRING_FAILED))
            return
        }
        // An earlier prompt's return to the kiosk must not cover this one
        handler.removeCallbacks(bringFrontAfterPrompt)
        if (SettingsPairingPrompt.launch(appContext, device, variant, key)) {
            val now = SystemClock.elapsedRealtime()
            dialogs.onShown(request, now, kioskCovered = kioskPaused)
            promptDevice = device
            promptDialogs = dialogs
            if (s != null) {
                if (step == HrPromptStep.FIRST) s.pairingsPrompted++
                // A new step gets its own time, not what the earlier one left.
                handler.removeCallbacks(bondTimeout)
                handler.postDelayed(bondTimeout, HrPairingPolicy.stepTimeoutMs(now - s.bondingStartedAtMs))
                val again = if (step == HrPromptStep.NEXT_STEP) " again" else ""
                publish(s, HeartRateConnection.BONDING, "Tap Pair on the Tonal$again, then accept on $activeDeviceName if it asks.")
            }
            handler.removeCallbacks(weightGuard)
            handler.postDelayed(weightGuard, WEIGHT_GUARD_MS)
        } else if (s != null) {
            publish(s, HeartRateConnection.BONDING, "Accept the pairing request on the watch and on the Tonal…")
        }
    }

    private fun onBonded(s: Sequence) {
        s.bonding = false
        handler.removeCallbacks(bondTimeout)
        handler.removeCallbacks(promptFallback)
        val connection = gatt ?: return
        activeDeviceAddress = connection.device.address
        when {
            s.awaitingBondToSubscribe -> {
                s.awaitingBondToSubscribe = false
                publish(s, HeartRateConnection.CONNECTING, "Paired with $activeDeviceName — enabling heart rate…")
                handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
                handler.removeCallbacks(subscribeNow)
                cccdAttempt = 0
                subscribeToHeartRate(connection)
            }
            subscribed -> {
                onConnected(connection.device.address, activeDeviceName, activeOwnerUserId)
                publish(s, HeartRateConnection.STREAMING, "Paired with $activeDeviceName — waiting for BPM")
                handler.postDelayed(firstSampleGrace, FIRST_SAMPLE_GRACE_MS)
            }
            else -> {
                publish(s, HeartRateConnection.CONNECTING, "Paired with $activeDeviceName — connecting…")
                handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
            }
        }
    }

    // --- Helpers ---

    private fun bondedAddressFor(target: HrTarget): String? {
        val bonded = runCatching {
            adapter?.bondedDevices.orEmpty().map { it.address to runCatching { it.name }.getOrNull() }
        }.getOrDefault(emptyList())
        return HrDeviceMatcher.bondedAddressFor(target, bonded)
    }

    private fun advertisedName(result: ScanResult): String? =
        (result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull())?.takeIf { it.isNotBlank() }

    private fun tryLabel(s: Sequence): String =
        if (s.attempt > 1) " (try ${s.attempt} of ${HrRetryPolicy.MAX_ATTEMPTS})" else ""

    private fun statusFor(s: Sequence, connection: HeartRateConnection, message: String) = HeartRateStatus(
        connection = connection,
        message = message,
        sensorName = activeDeviceName,
        sensorAddress = activeDeviceAddress,
        bpm = _status.value.bpm.takeIf { connection == HeartRateConnection.STREAMING },
        attempt = s.attempt,
        maxAttempts = HrRetryPolicy.MAX_ATTEMPTS
    )

    private fun publish(s: Sequence, connection: HeartRateConnection, message: String) {
        _status.value = statusFor(s, connection, message)
    }

    private fun startLeScan(scanner: BluetoothLeScanner, callback: ScanCallback): Boolean {
        val filter = ScanFilter.Builder().setServiceUuid(SERVICE_ID).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scan = scanner to callback
        return runCatching { scanner.startScan(listOf(filter), settings, callback) }
            .onFailure { scan = null }
            .isSuccess
    }

    private fun stopScan() {
        handler.removeCallbacks(listingScanTimeout)
        val current = scan
        scan = null
        if (current != null) runCatching { current.first.stopScan(current.second) }
    }

    private fun cancelTryTimers() {
        handler.removeCallbacks(locateWindowEnded)
        handler.removeCallbacks(connectTimeout)
        handler.removeCallbacks(bondTimeout)
        handler.removeCallbacks(firstSampleGrace)
        handler.removeCallbacks(promptFallback)
    }

    private fun closeGatt() {
        handler.removeCallbacks(staleTimeout)
        handler.removeCallbacks(subscribeNow)
        cccdAttempt = 0
        val connection = gatt
        gatt = null
        subscribed = false
        lastReadingElapsedMs = null
        runCatching { connection?.disconnect() }
        runCatching { connection?.close() }
    }

    /** Stops everything (scan, sequence, connection, receiver) without touching the status. */
    private fun resetConnection() {
        val s = seq
        seq = null
        cancelTryTimers()
        handler.removeCallbacks(retryNow)
        stopScan()
        takeDownPrompt()
        if (s?.bonding == true) gatt?.device?.let { SettingsPairingPrompt.cancelPairing(it) }
        closeGatt()
        unregisterBtReceiver()
    }

    private fun registerBtReceiver() {
        if (btReceiverRegistered) return
        runCatching {
            val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED).apply {
                // Sent by the Bluetooth service as an ordered broadcast needing BLUETOOTH_ADMIN, which
                // the kiosk holds. Not aborted: the Settings app still gets it (its notification is
                // the fallback).
                addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            }
            appContext.registerReceiver(btReceiver, filter)
            btReceiverRegistered = true
        }
    }

    private fun unregisterBtReceiver() {
        if (!btReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(btReceiver) }
        btReceiverRegistered = false
    }

    @Suppress("DEPRECATION")
    private fun subscribeToHeartRate(connection: BluetoothGatt) {
        val measurement = connection.getService(SERVICE_ID.uuid)?.getCharacteristic(MEASUREMENT_ID)
        val notifications = measurement?.getDescriptor(NOTIFICATION_ID)
        if (measurement == null || notifications == null || !connection.setCharacteristicNotification(measurement, true)) {
            val s = seq
            if (s != null) endSequence(s, HrFailure(HrFailureKind.NO_HEART_RATE_SERVICE))
            else disconnect("This device did not offer standard Heart Rate notifications (0x2A37)")
            return
        }
        notifications.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (!connection.writeDescriptor(notifications)) {
            val s = seq
            if (s != null) attemptFailed(s, HrFailure(HrFailureKind.SETUP_FAILED, null))
            else disconnect("Couldn’t subscribe to heart rate notifications")
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) {
            onCurrent(connection) {
                val s = seq
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (s != null) {
                        val kind = if (s.linkUp) HrFailureKind.LINK_LOST else HrFailureKind.CONNECT_FAILED
                        attemptFailed(s, HrFailure(kind, status.takeIf { it != BluetoothGatt.GATT_SUCCESS }))
                    } else {
                        disconnect("$activeDeviceName disconnected. Tap Reconnect or Scan.")
                    }
                } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                    s?.linkUp = true
                    if (!connection.discoverServices()) {
                        if (s != null) attemptFailed(s, HrFailure(HrFailureKind.SETUP_FAILED, null))
                        else disconnect("Couldn’t read services from $activeDeviceName")
                    }
                }
            }
        }

        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) {
            onCurrent(connection) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val s = seq
                    if (s != null) attemptFailed(s, HrFailure(HrFailureKind.SETUP_FAILED, status))
                    else disconnect("Couldn’t read heart rate service from $activeDeviceName")
                    return@onCurrent
                }
                // Give the old Bluetooth stack a moment before the first subscribe (upstream #440).
                subscribeSoon(SERVICES_SETTLE_MS)
            }
        }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid != NOTIFICATION_ID || descriptor.characteristic.uuid != MEASUREMENT_ID) return
            onCurrent(connection) {
                val s = seq
                when (status) {
                    BluetoothGatt.GATT_SUCCESS -> {
                        handler.removeCallbacks(connectTimeout)
                        subscribed = true
                        val addr = activeDeviceAddress ?: connection.device.address
                        onConnected(addr, activeDeviceName, activeOwnerUserId)
                        if (s != null && s.bonding) {
                            // The watch asked for pairing right after the subscribe (Pixel Watch does):
                            // readings start once the link is encrypted.
                            return@onCurrent
                        }
                        _status.value = (if (s != null) statusFor(s, HeartRateConnection.STREAMING, "") else _status.value)
                            .copy(
                                connection = HeartRateConnection.STREAMING,
                                message = "Connected to $activeDeviceName — waiting for BPM"
                            )
                        if (s != null) handler.postDelayed(firstSampleGrace, FIRST_SAMPLE_GRACE_MS)
                    }
                    BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION,
                    BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION,
                    GATT_AUTH_FAIL -> {
                        // Wearables like Pixel Watch may require bonding before allowing CCCD writes.
                        val device = connection.device
                        if (s == null) {
                            disconnect("$activeDeviceName refused heart rate notifications. Check pairing settings.")
                            return@onCurrent
                        }
                        val step = HrPairingPolicy.onAuthRefused(
                            userInitiated = s.userInitiated,
                            bonding = s.bonding || s.awaitingBondToSubscribe ||
                                device.bondState == BluetoothDevice.BOND_BONDING,
                            bonded = device.bondState == BluetoothDevice.BOND_BONDED,
                            allowed = pairingPromptAllowed()
                        )
                        when (step) {
                            HrAuthStep.PAIRING_NEEDED -> attemptFailed(s, HrFailure(HrFailureKind.PAIRING_NEEDED))
                            HrAuthStep.SETUP_FAILED -> attemptFailed(s, HrFailure(HrFailureKind.SETUP_FAILED, status))
                            HrAuthStep.WEIGHT_ON -> endSequence(s, HrFailure(HrFailureKind.WEIGHT_ON))
                            HrAuthStep.WAIT_FOR_BOND -> {
                                s.awaitingBondToSubscribe = true
                                onBondingStarted(s, device)
                            }
                            HrAuthStep.CREATE_BOND -> {
                                s.awaitingBondToSubscribe = true
                                handler.removeCallbacks(connectTimeout)
                                // Don't count on the "bonding" broadcast: arm the timeout and the
                                // weight check now, or a lost one leaves the sequence waiting for good.
                                if (device.createBond()) onBondingStarted(s, device)
                                else attemptFailed(s, HrFailure(HrFailureKind.PAIRING_FAILED))
                            }
                        }
                    }
                    else -> {
                        // Upstream #440: Android 6 often refuses the first subscribe (Garmin Venu "Broadcast
                        // Heart Rate": 14). Ask again on this link before giving up; the connect timeout still
                        // bounds it. Other statuses are permanent: no same-link retry, and no pairing forced.
                        if (status in CCCD_TRANSIENT_STATUSES && cccdAttempt < CCCD_MAX_RETRIES) {
                            cccdAttempt++
                            _status.value = _status.value.copy(
                                message = "Re-enabling heart rate on $activeDeviceName… (try ${cccdAttempt + 1})"
                            )
                            subscribeSoon(CCCD_RETRY_DELAY_MS)
                        } else if (s != null) {
                            attemptFailed(s, HrFailure(HrFailureKind.SETUP_FAILED, status))
                        } else {
                            disconnect("$activeDeviceName refused heart rate notifications (status $status)")
                        }
                    }
                }
            }
        }

        @Deprecated("Used by the Android 6 Bluetooth stack")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == MEASUREMENT_ID) {
                measurement(connection, characteristic.value?.copyOf() ?: return)
            }
        }

        override fun onCharacteristicChanged(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == MEASUREMENT_ID) measurement(connection, value)
        }
    }

    private fun measurement(connection: BluetoothGatt, data: ByteArray) {
        val elapsed = SystemClock.elapsedRealtime()
        val bpm = decodeHeartRateMeasurement(data)
        onCurrent(connection) {
            if (!subscribed) return@onCurrent
            // The first reading completes the connect sequence. A pairing prompt still up stays
            // (accepting it keeps the bond for next time), guarded by [weightGuard] until it resolves.
            // One that has begun but whose request hasn't come yet still needs the sequence to raise the prompt.
            seq?.let { s -> if (!s.bonding || s.pairingRequestSeen) endSequence(s, null) }
            if (_status.value.connection != HeartRateConnection.STREAMING) {
                _status.value = _status.value.copy(connection = HeartRateConnection.STREAMING)
            }
            handler.removeCallbacks(staleTimeout)
            if (bpm == null || SystemClock.elapsedRealtime() - elapsed >= HEART_RATE_STALE_MS) {
                staleTimeout.run()
                return@onCurrent
            }
            lastReadingElapsedMs = elapsed
            onSample(bpm, elapsed, activeDeviceName, activeOwnerUserId)
            _status.value = _status.value.copy(bpm = bpm, message = "Live from $activeDeviceName", stripNote = null)
            val delayMs = (HEART_RATE_STALE_MS - (SystemClock.elapsedRealtime() - elapsed)).coerceAtLeast(100L)
            handler.postDelayed(staleTimeout, delayMs)
        }
    }

    private fun subscribeSoon(delayMs: Long) {
        handler.removeCallbacks(subscribeNow)
        handler.postDelayed(subscribeNow, delayMs)
    }

    private fun onCurrent(connection: BluetoothGatt, block: () -> Unit) {
        handler.post {
            if (gatt !== connection) return@post
            runCatching(block).onFailure { disconnect("Bluetooth connection interrupted") }
        }
    }

    private companion object {
        const val TAG = "HrPairingPrompt"
        const val SCAN_TIMEOUT_MS = 15_000L
        const val RETRY_SCAN_WINDOW_MS = 8_000L
        const val CONNECT_TIMEOUT_MS = 15_000L

        const val FIRST_SAMPLE_GRACE_MS = 10_000L
        const val PROMPT_FALLBACK_MS = 2_500L
        const val WEIGHT_GUARD_MS = 250L

        /** Takes a prompt down if Android never reports the pairing's end. */
        const val PROMPT_MAX_MS = 45_000L
        const val BRING_FRONT_DELAY_MS = 600L
        const val GATT_AUTH_FAIL = 137

        /** Subscribe refusals worth asking again on the same link (14 = "Unlikely Error", 133 = GATT_ERROR). */
        val CCCD_TRANSIENT_STATUSES = setOf(14, 133)
        const val CCCD_MAX_RETRIES = 3
        const val CCCD_RETRY_DELAY_MS = 450L
        const val SERVICES_SETTLE_MS = 350L

        fun sigUuid(short: String): UUID = UUID.fromString("0000" + short + "-0000-1000-8000-00805f9b34fb")
        val SERVICE_ID = ParcelUuid(sigUuid("180d"))
        val MEASUREMENT_ID = sigUuid("2a37")
        val NOTIFICATION_ID = sigUuid("2902")
    }
}
