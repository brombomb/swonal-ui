package com.swonal.kiosk.ui

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.util.DeepSleepCoordinator
import com.swonal.kiosk.util.DeepSleepPolicy
import com.swonal.kiosk.util.RootShell

/** [DeepSleepCoordinator]'s way to the daemon and to Android. */
class DeepSleepOps(context: Context, private val repo: SwonalRepository) : DeepSleepCoordinator.Ops {
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val cpuLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "swonal:deep-sleep")
        .apply { setReferenceCounted(false) }

    override suspend fun offered(): Boolean = DeepSleepPolicy.offered(repo.localDaemon.fetchDirectHealth())

    override suspend fun sleepMotor(): DeepSleepCoordinator.SleepReply =
        repo.localDaemon.sleepMotorDirect().also { Log.i(TAG, "Motor sleep: $it") }

    override suspend fun wakeMotor(screenStaysOn: Boolean): DeepSleepCoordinator.WakeReply =
        repo.localDaemon.wakeMotorDirect(screenStaysOn).also { Log.i(TAG, "Motor wake: $it") }

    override suspend fun freshWeightOff(): Boolean = repo.awaitFreshWeightOff()

    override fun isKioskInFront(): Boolean = repo.isUiAliveForWatchdog()

    // KEYCODE_SLEEP and KEYCODE_WAKEUP: each only ever goes one way (the power key would toggle).
    override suspend fun turnScreenOff(): Boolean = screenKey(223)

    override suspend fun turnScreenOn() {
        screenKey(224)
    }

    /** False only if the command ran and failed: after a timeout the key may still arrive. */
    private suspend fun screenKey(code: Int): Boolean {
        val result = RootShell.runWithTimeout("input keyevent $code", SCREEN_COMMAND_MS)
        if (result?.isSuccess != true) Log.w(TAG, "Screen key $code failed: ${result?.stderr ?: "timed out"}")
        return result == null || result.isSuccess
    }

    override fun isScreenOn(): Boolean = power.isInteractive

    // No timeout on purpose: a night's sleep has no known length, and the Tonal runs on mains power.
    @android.annotation.SuppressLint("WakelockTimeout")
    override fun keepCpuAwake(awake: Boolean) {
        runCatching { if (awake) cpuLock.acquire() else if (cpuLock.isHeld) cpuLock.release() }
            .onFailure { Log.w(TAG, "CPU wake lock", it) }
    }

    override fun onPhase(phase: DeepSleepCoordinator.Phase) = repo.setMotorAsleep(
        asleep = phase != DeepSleepCoordinator.Phase.AWAKE,
        linkLossPlanned = phase == DeepSleepCoordinator.Phase.ASLEEP
    )

    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    private companion object {
        const val TAG = "DeepSleep"
        const val SCREEN_COMMAND_MS = 5_000L
    }
}
