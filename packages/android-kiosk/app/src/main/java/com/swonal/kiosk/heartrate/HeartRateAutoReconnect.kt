package com.swonal.kiosk.heartrate

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** What [HeartRateAutoReconnect] needs from [BleHeartRateMonitor]. */
interface HrAutoMonitor {
    /** Not scanning, connecting, pairing or streaming. */
    val isIdle: Boolean
    var onSequenceFinished: ((HrSequenceResult) -> Unit)?
    var onUserDisconnected: ((ownerUserId: String?) -> Unit)?
    fun isReadyForBackgroundConnect(): Boolean
    fun autoConnect(address: String?, name: String?, ownerUserId: String?): Boolean
    fun pauseForSleep()
    fun onActiveLifterChanged(userId: String)
}

/**
 * Quietly reconnects the active lifter's remembered wearable when the kiosk starts, when the
 * screen wakes from Sleep, and when a lifter's profile becomes active.
 *
 * Bounded and UI-less: one connect sequence per trigger, never a pairing prompt, a per-lifter
 * [HrAutoReconnectPolicy.COOLDOWN_MS] cooldown, and after
 * [HrAutoReconnectPolicy.MAX_CONSECUTIVE_FAILURES] failed tries it waits for a manual connect. It
 * never takes over a connection (so a Work-In lifter switch doesn't steal the watch), never starts
 * while the weight is on or the screen is asleep, stops looking when the screen goes to sleep, and
 * leaves a lifter who tapped Disconnect alone until they connect by hand again (saved, so a
 * restart doesn't forget it). Progress and the outcome show on the ♥ strip through
 * [BleHeartRateMonitor.status]. Nothing here touches the motor.
 */
class HeartRateAutoReconnect(
    private val monitor: HrAutoMonitor,
    /** The active lifter's id (null when there's none). */
    private val activeUserIdFlow: Flow<String?>,
    private val activeUserId: () -> String?,
    /** True while Sleep blanks the screen. */
    private val asleepFlow: StateFlow<Boolean>,
    /** False while the display is off (power button), which [asleepFlow] doesn't cover. */
    private val screenOn: () -> Boolean,
    private val rememberedSensor: (userId: String) -> Pair<String, String>?,
    private val userDisconnected: (userId: String) -> Boolean,
    private val setUserDisconnected: (userId: String, disconnected: Boolean) -> Unit,
    private val weightEngaged: () -> Boolean,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val log: (String) -> Unit = { Log.i(TAG, it) }
) {
    private var started = false
    private var pendingJob: Job? = null

    private val lastAttemptAtMs = HashMap<String, Long>()
    /** Failed background reconnects in a row, per lifter and sensor address. */
    private val failures = HashMap<String, Int>()
    /** The [failures] key each lifter's background try started under: the watch can change its address during it. */
    private val attemptKeys = HashMap<String, String>()

    fun start() {
        if (started) return
        started = true
        monitor.onUserDisconnected = { owner -> if (owner != null) setUserDisconnected(owner, true) }
        monitor.onSequenceFinished = { result -> onSequenceFinished(result) }

        scope.launch {
            var first = true
            activeUserIdFlow.map { it?.takeIf { id -> id.isNotBlank() } }.distinctUntilChanged().collect { uid ->
                if (uid == null) return@collect
                monitor.onActiveLifterChanged(uid)
                if (first) {
                    first = false
                    // Give Bluetooth and the lifter list a moment after a (re)start.
                    trigger(HrAutoTrigger.KIOSK_START, KIOSK_START_DELAY_MS)
                } else {
                    trigger(HrAutoTrigger.PROFILE_ACTIVE, PROFILE_DELAY_MS)
                }
            }
        }
        scope.launch {
            var wasAsleep = false
            asleepFlow.collect { asleep ->
                if (asleep) {
                    pendingJob?.cancel()
                    monitor.pauseForSleep()
                } else if (wasAsleep) {
                    trigger(HrAutoTrigger.WAKE, WAKE_DELAY_MS)
                }
                wasAsleep = asleep
            }
        }
    }

    private fun trigger(trigger: HrAutoTrigger, delayMs: Long) {
        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(delayMs)
            evaluate(trigger)
        }
    }

    private fun evaluate(trigger: HrAutoTrigger) {
        val uid = activeUserId()?.takeIf { it.isNotBlank() }
        val remembered = uid?.let { rememberedSensor(it) }
        val state = HrAutoState(
            activeUserId = uid,
            rememberedAddress = remembered?.first,
            monitorIdle = monitor.isIdle,
            asleep = asleepFlow.value || !screenOn(),
            weightEngaged = runCatching { weightEngaged() }.getOrDefault(true),
            bluetoothReady = monitor.isReadyForBackgroundConnect(),
            userDisconnected = uid != null && userDisconnected(uid),
            consecutiveFailures = failures[failureKey(uid, remembered?.first)] ?: 0,
            lastAttemptAtMs = lastAttemptAtMs[uid],
            nowMs = clock()
        )
        val decision = HrAutoReconnectPolicy.decide(trigger, state)
        if (decision is HrAutoDecision.Skip) {
            log("auto-reconnect ($trigger) skipped: ${decision.reason}")
            return
        }
        if (uid == null || remembered == null) return
        attemptKeys[uid] = failureKey(uid, remembered.first)
        if (monitor.autoConnect(remembered.first, remembered.second, uid)) {
            lastAttemptAtMs[uid] = clock()
            log("auto-reconnect ($trigger) started")
        }
    }

    private fun onSequenceFinished(result: HrSequenceResult) {
        val uid = result.ownerUserId ?: return
        val key = failureKey(uid, rememberedSensor(uid)?.first)
        val startedAs = attemptKeys[uid]?.takeIf { !result.userInitiated } ?: key
        when {
            result.success -> {
                failures.remove(key)
                failures.remove(startedAs)
                // A manual connect is a fresh start for background reconnects.
                if (result.userInitiated) setUserDisconnected(uid, false)
            }
            // A cancelled sequence (no failure) and a tap that didn't work aren't counted.
            !result.userInitiated && result.failure != null -> failures[key] = (failures.remove(startedAs) ?: 0) + 1
        }
    }

    private fun failureKey(uid: String?, address: String?) = "$uid|$address"

    private companion object {
        const val TAG = "HrAutoReconnect"
        const val KIOSK_START_DELAY_MS = 4_000L
        const val PROFILE_DELAY_MS = 1_500L
        const val WAKE_DELAY_MS = 1_000L
    }
}
