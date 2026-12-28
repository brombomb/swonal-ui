package com.swonal.kiosk.util

import com.swonal.kiosk.model.DaemonHealth
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * "Deep sleep" (opt-in): the daemon lets go of the motor port, then the tablet's screen really goes off. On a
 * Tonal V1 that cuts the motor board's USB power, and the board parks as it does under stock Tonal.
 *
 * Order matters both ways. Going to sleep, the daemon answers first: it only sleeps once the board confirmed
 * the weight off, and only then does the screen go off. Waking, nothing counts as awake until the daemon has
 * brought the motor back and fresh telemetry reads the weight off; [Ops.onPhase] keeps engages refused until
 * then. Whatever goes wrong on the way in ends in the plain screen sleep, with the motor awake.
 *
 * One per process, so a recreated activity finds the phase it left. Main thread only ([Ops] switches threads
 * itself). No android.* imports, so it runs in JVM unit tests.
 */
class DeepSleepCoordinator(private val ops: Ops) {

    enum class Phase { AWAKE, ENTERING, ASLEEP, WAKING }

    /** The daemon's answer to a sleep request. */
    sealed class SleepReply {
        object Asleep : SleepReply()
        /** It said no: the motor is awake. */
        data class Refused(val reason: String) : SleepReply()
        /** No answer in time: it may still go to sleep. */
        data class Unknown(val reason: String) : SleepReply()
    }

    /** The daemon's answer to a wake request. */
    sealed class WakeReply {
        object Awake : WakeReply()
        /**
         * Nothing to wake, and no failure: handed over to the Stock app meanwhile, or awake already with the
         * weight on (a handle press after the daemon had confirmed it off). WEIGHT OFF must show at once then.
         */
        object NothingToWake : WakeReply()
        data class Failed(val reason: String) : WakeReply()
        /** Not awake, but it may be soon: no answer (restarting), or it is reconnecting. */
        data class NotYet(val reason: String) : WakeReply()
    }

    sealed class Entered {
        /** The motor sleeps and the screen went off, or a tap already asked for the wake. */
        object Asleep : Entered()
        /** The motor is awake: the plain screen sleep goes on. */
        data class MotorAwake(val reason: String) : Entered()
        /** The motor slept, the screen stayed on, and the motor didn't wake up again. */
        data class WakeFailed(val reason: String) : Entered()
    }

    sealed class Woken {
        object Awake : Woken()
        data class Failed(val reason: String) : Woken()
    }

    interface Ops {
        /** Whether the daemon offers deep sleep now ([DeepSleepPolicy.offered]). */
        suspend fun offered(): Boolean
        suspend fun sleepMotor(): SleepReply
        /** [screenStaysOn]: no screen-off was sent, so the daemon has none to wait for before it wakes. */
        suspend fun wakeMotor(screenStaysOn: Boolean): WakeReply
        /** Whether telemetry received from now on reads the weight off. */
        suspend fun freshWeightOff(): Boolean
        /** Whether the kiosk is the app on screen: never turn the screen off over another one. */
        fun isKioskInFront(): Boolean
        /** False if the command certainly did not go out (no root): no screen-off is coming then. */
        suspend fun turnScreenOff(): Boolean
        suspend fun turnScreenOn()
        fun isScreenOn(): Boolean
        /** Keeps the CPU running with the screen off, so the daemon can watch the motor port. */
        fun keepCpuAwake(awake: Boolean)
        /** Engages are refused in every phase but [Phase.AWAKE]. */
        fun onPhase(phase: Phase)
        fun nowMs(): Long
    }

    var phase = Phase.AWAKE
        private set

    private val mutex = Mutex()
    private var wakeWanted = false

    /**
     * Whether this sleep's screen-off was sent. It may still be on its way when a wake starts (a WEIGHT
     * OFF, a mode switch), so the daemon lets it happen before it brings the motor up.
     */
    private var screenOffSent = false

    /** How the last wake ended, for a caller that waited for one already running. */
    private var lastWoken: Woken = Woken.Awake

    /** A failed wake no screen has told the lifter about: the activity that asked may be gone. */
    private var unreported: String? = null

    /** The failed wake still to be told, once. */
    fun takeFailure(): String? = unreported.also { unreported = null }

    /**
     * Whether a screen starting now wakes the motor. While waking, always. While going to sleep, only one
     * with no cover ([coverUp]): an activity made anew meanwhile, which the screen-off would go out over.
     */
    fun wakeOnStart(coverUp: Boolean): Boolean = phase == Phase.WAKING || (phase == Phase.ENTERING && !coverUp)

    private fun enterPhase(next: Phase) {
        phase = next
        ops.onPhase(next)
    }

    /** Puts the motor to sleep and turns the screen off. Call with the sleep overlay already up. */
    suspend fun enter(): Entered = withContext(NonCancellable) {
        mutex.withLock {
            if (phase != Phase.AWAKE) return@withLock Entered.Asleep
            wakeWanted = false
            screenOffSent = false
            lastWoken = Woken.Awake
            enterPhase(Phase.ENTERING)
            if (!ops.offered()) return@withLock stayAwake("not offered by the daemon")
            if (wakeWanted) return@withLock stayAwake("the screen was tapped")
            if (!ops.isKioskInFront()) return@withLock stayAwake(NOT_IN_FRONT)
            when (val reply = ops.sleepMotor()) {
                is SleepReply.Refused -> return@withLock stayAwake(reply.reason)
                // It may sleep after all, with the screen on: make sure it ends up awake.
                is SleepReply.Unknown -> return@withLock wakeWithScreenOn(reply.reason)
                SleepReply.Asleep -> Unit
            }
            if (!ops.isKioskInFront()) return@withLock wakeWithScreenOn(NOT_IN_FRONT)
            ops.keepCpuAwake(true)
            if (!wakeWanted) {
                screenOffSent = true
                if (!ops.turnScreenOff()) {
                    screenOffSent = false
                    return@withLock wakeWithScreenOn("the screen couldn't be turned off")
                }
                val deadline = ops.nowMs() + SCREEN_OFF_WAIT_MS
                // Also with a wake asked for: the command is out, so let the screen go off before it comes back.
                while (ops.isScreenOn()) {
                    if (ops.nowMs() >= deadline) return@withLock wakeWithScreenOn("the screen stayed on")
                    delay(SCREEN_POLL_MS)
                }
            }
            enterPhase(Phase.ASLEEP)
            Entered.Asleep
        }
    }

    /** Wakes the motor. Returns once it is awake with the weight off, or it is clear that it isn't. */
    suspend fun wake(): Woken {
        if (phase == Phase.AWAKE) return Woken.Awake
        wakeWanted = true
        return withContext(NonCancellable) {
            mutex.withLock { if (phase == Phase.AWAKE) lastWoken else wakeLocked() }
        }
    }

    private fun stayAwake(reason: String): Entered {
        enterPhase(Phase.AWAKE)
        return Entered.MotorAwake(reason)
    }

    private suspend fun wakeWithScreenOn(reason: String): Entered = when (val woken = wakeLocked()) {
        Woken.Awake -> Entered.MotorAwake(reason)
        is Woken.Failed -> Entered.WakeFailed(woken.reason)
    }

    private suspend fun wakeLocked(): Woken = runWake().also {
        lastWoken = it
        unreported = (it as? Woken.Failed)?.reason
    }

    private suspend fun runWake(): Woken {
        enterPhase(Phase.WAKING)
        try {
            if (!ops.isScreenOn()) {
                // The tap came just as the screen went off, which cuts the motor's power: back on first,
                // and time for the motor port to go and come back.
                ops.turnScreenOn()
                delay(SCREEN_ON_SETTLE_MS)
            }
            val deadline = ops.nowMs() + WAKE_RETRY_MS
            // The daemon says why only once: after that it is in FAULT, and may still reconnect.
            var failure: String? = null
            while (true) {
                val reason = when (val reply = ops.wakeMotor(screenStaysOn = !screenOffSent)) {
                    WakeReply.Awake -> if (ops.freshWeightOff()) return Woken.Awake else "the motor isn't reporting the weight off"
                    WakeReply.NothingToWake -> return Woken.Awake
                    is WakeReply.Failed -> reply.reason.also { if (failure == null) failure = it }
                    is WakeReply.NotYet -> reply.reason
                }
                if (ops.nowMs() >= deadline) return Woken.Failed(failure ?: reason)
                delay(WAKE_RETRY_EVERY_MS)
            }
        } finally {
            // Also after a failed wake. Engages then stay refused by the daemon (FAULT), or by the kiosk's
            // own check for fresh weight-off telemetry.
            ops.keepCpuAwake(false)
            enterPhase(Phase.AWAKE)
        }
    }

    private companion object {
        const val SCREEN_OFF_WAIT_MS = 2_000L
        const val SCREEN_POLL_MS = 50L
        const val SCREEN_ON_SETTLE_MS = 1_500L
        const val NOT_IN_FRONT = "another app is on screen"
        const val WAKE_RETRY_MS = 10_000L
        const val WAKE_RETRY_EVERY_MS = 500L
    }
}

/** What the kiosk reads from the daemon to offer deep sleep. */
object DeepSleepPolicy {
    /** The daemon's `motor_state` (and `/health` state) while the motor is in deep sleep. */
    const val MOTOR_STATE_SLEEPING = "SLEEPING"
    private const val MOTOR_STATE_IDLE = "IDLE_WEIGHT_OFF"
    private const val MOTOR_STATE_STOCK = "STOCK_MODE"
    private const val MOTOR_STATE_ENGAGED = "ACTIVE_WEIGHT_ON"

    /**
     * Whether to offer deep sleep: the daemon has it, on a Tonal V1, with the motor firmware verified (without
     * that every wake would end in FAULT). An older daemon reports none of this: not offered.
     */
    fun offered(health: DaemonHealth?): Boolean =
        health != null && "deep" in health.sleepModes.orEmpty() && health.machineModel == "tonal1" &&
            (health.mockMode || health.firmwareVerifiedBy.let { it != null && it != "none" })

    /** The daemon's reply to a wake request: its HTTP [code] (null: no answer), and the [state] or [detail] in it. */
    fun wakeReply(code: Int?, state: String?, detail: String?): DeepSleepCoordinator.WakeReply = when {
        code == null -> DeepSleepCoordinator.WakeReply.NotYet("the motor software isn't answering")
        code in 200..299 && state == MOTOR_STATE_IDLE -> DeepSleepCoordinator.WakeReply.Awake
        code in 200..299 && (state == MOTOR_STATE_STOCK || state == MOTOR_STATE_ENGAGED) -> DeepSleepCoordinator.WakeReply.NothingToWake
        code in 200..299 -> DeepSleepCoordinator.WakeReply.NotYet("the motor reports ${state ?: "no state"}")
        else -> DeepSleepCoordinator.WakeReply.Failed(detail ?: "HTTP $code")
    }

    /** The daemon's reply to a sleep request, as [wakeReply]. */
    fun sleepReply(code: Int?, state: String?, detail: String?): DeepSleepCoordinator.SleepReply = when {
        code == null -> DeepSleepCoordinator.SleepReply.Unknown("the motor software didn't answer in time")
        code in 200..299 && state == MOTOR_STATE_SLEEPING -> DeepSleepCoordinator.SleepReply.Asleep
        code in 400..499 -> DeepSleepCoordinator.SleepReply.Refused(detail ?: "HTTP $code")
        else -> DeepSleepCoordinator.SleepReply.Unknown(detail ?: "HTTP $code, state $state")
    }
}
