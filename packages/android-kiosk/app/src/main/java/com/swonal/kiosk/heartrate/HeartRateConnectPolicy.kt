package com.swonal.kiosk.heartrate

/**
 * Pure rules behind [BleHeartRateMonitor]'s connect sequences (unit-tested, no Android types):
 * retries, matching a watch whose Bluetooth address rotated, background reconnects, and which
 * Android pairing prompts the Settings app can show.
 */

/** Placeholder name used when a sensor doesn't advertise one; never matched by name. */
const val DEFAULT_SENSOR_NAME = "Heart rate sensor"

/** Why one connect try (or a whole sequence) failed. [retryable] failures get another try. */
enum class HrFailureKind(val retryable: Boolean) {
    /** The link never came up (GATT 133 / HCI 0x3E "connection failed to be established", 8, …). */
    CONNECT_FAILED(true),
    /** No connect callback within the timeout. */
    TIMEOUT(true),
    /** Link dropped after connecting but before the first heart-rate reading. */
    LINK_LOST(true),
    /** Service discovery or the notification subscribe failed. */
    SETUP_FAILED(true),
    /** Android pairing (bonding) was started but ended without a bond (declined, timed out). */
    PAIRING_FAILED(true),
    /** The watch asked for pairing during a background reconnect, where no prompt may be shown. */
    PAIRING_NEEDED(true),
    /** The watch wasn't seen advertising heart rate within the scan window. */
    NOT_FOUND(false),
    /** The device has no standard Heart Rate Measurement characteristic. */
    NO_HEART_RATE_SERVICE(false),
    /** The weight came on while a pairing prompt was up: the prompt was taken down. */
    WEIGHT_ON(false)
}

data class HrFailure(val kind: HrFailureKind, val gattStatus: Int? = null) {
    /** Short cause for status text, e.g. "Bluetooth error 133". */
    fun cause(): String = when (kind) {
        HrFailureKind.CONNECT_FAILED, HrFailureKind.LINK_LOST, HrFailureKind.SETUP_FAILED ->
            gattStatus?.let { "Bluetooth error $it" } ?: "Bluetooth error"
        HrFailureKind.TIMEOUT -> "no answer"
        HrFailureKind.PAIRING_FAILED -> "pairing didn't finish"
        HrFailureKind.PAIRING_NEEDED -> "the watch asked to pair"
        HrFailureKind.NOT_FOUND -> "not found"
        HrFailureKind.NO_HEART_RATE_SERVICE -> "no heart rate service"
        HrFailureKind.WEIGHT_ON -> "weight turned on"
    }
}

object HrRetryPolicy {
    /** Connect tries per tap (or per background reconnect). */
    const val MAX_ATTEMPTS = 4
    private val BACKOFF_MS = longArrayOf(500L, 1_000L, 2_000L)

    /** Wait before the try after [failedAttempt] (1-based): 0.5 s, 1 s, then 2 s. */
    fun backoffMs(failedAttempt: Int): Long =
        BACKOFF_MS[(failedAttempt - 1).coerceIn(0, BACKOFF_MS.lastIndex)]

    /** The pause before connecting: Android 6 often fails (133) a connect issued as a scan stops. */
    fun settleMs(scanWasRunning: Boolean): Long = if (scanWasRunning) SCAN_SETTLE_MS else 0L

    private const val SCAN_SETTLE_MS = 300L

    /**
     * Whether to connect directly to a bonded watch the scan didn't see. Only for a tap: an
     * automatic reconnect stops after the one scan, so an absent watch costs no more than that.
     */
    fun connectUnseen(bondedAddress: String?, userInitiated: Boolean): Boolean =
        userInitiated && bondedAddress != null

    /**
     * What a failed try means. A bonded watch the scan didn't see ([unseen]) and that didn't answer either isn't
     * there: "not found" says what to do, and three more tries would take over a minute to say less.
     */
    fun outcome(failure: HrFailure, unseen: Boolean, linkUp: Boolean): HrFailure =
        if (unseen && !linkUp && failure.kind in listOf(HrFailureKind.CONNECT_FAILED, HrFailureKind.TIMEOUT)) {
            HrFailure(HrFailureKind.NOT_FOUND)
        } else failure

    fun shouldRetry(failedAttempt: Int, failure: HrFailure): Boolean =
        failure.kind.retryable && failedAttempt < MAX_ATTEMPTS
}

/** Wording for the kiosk's ♥ strip. */
object HrStripText {
    /**
     * What to do about a sensor the scan didn't see. A watch stops advertising when its link drops
     * (a Pixel Watch then needs Connect tapped on it again), so looking again isn't enough by itself.
     */
    fun notFound(name: String): String = "$name not found · " +
        if (name.contains("watch", ignoreCase = true)) "start sharing on the watch, then tap here"
        else "check it’s on, then tap here"
}

/** What a connect sequence is looking for: the remembered (or tapped) address and/or name. */
data class HrTarget(
    val address: String?,
    val name: String?,
    /** False when another lifter remembers a sensor of the same name: only the address (or bond) counts then. */
    val matchByName: Boolean = true
) {
    val usableName: String? get() = HrDeviceMatcher.usableName(name)
    val matchName: String? get() = usableName.takeIf { matchByName }
}

enum class HrMatch { BONDED, ADDRESS, NAME, NONE }

object HrDeviceMatcher {
    /**
     * After a bond exists, a name match from another (unbonded) address is only taken once the
     * bonded watch hasn't shown up for this long: the bonded one keeps its identity across address
     * rotation, an unbonded twin (or a second watch with the same name) doesn't.
     */
    const val BONDED_GRACE_MS = 3_000L

    fun usableName(name: String?): String? =
        name?.trim()?.takeIf { it.isNotEmpty() && !it.equals(DEFAULT_SENSOR_NAME, ignoreCase = true) }

    /**
     * How a scanned (or bonded) candidate relates to [target]. [bondedAddress] is the bonded device
     * that stands for the target, if any (see [bondedAddressFor]).
     */
    fun match(target: HrTarget, candidateAddress: String, candidateName: String?, bondedAddress: String?): HrMatch {
        if (bondedAddress != null && candidateAddress.equals(bondedAddress, ignoreCase = true)) return HrMatch.BONDED
        if (target.address != null && candidateAddress.equals(target.address, ignoreCase = true)) return HrMatch.ADDRESS
        val wanted = target.matchName ?: return HrMatch.NONE
        val name = usableName(candidateName) ?: return HrMatch.NONE
        return if (name.equals(wanted, ignoreCase = true)) HrMatch.NAME else HrMatch.NONE
    }

    /**
     * Whether a lifter other than [ownerUserId] remembers a sensor called [name] ([remembered] is
     * (lifter id, sensor name) pairs). A name match could then pick up their watch.
     */
    fun nameShared(ownerUserId: String?, name: String, remembered: List<Pair<String, String>>): Boolean {
        val wanted = usableName(name) ?: return false
        if (ownerUserId == null) return false
        return remembered.any { it.first != ownerUserId && usableName(it.second)?.equals(wanted, ignoreCase = true) == true }
    }

    /** Whether to connect to a candidate now, [elapsedScanMs] into the scan. */
    fun accept(match: HrMatch, bondedAddress: String?, elapsedScanMs: Long): Boolean = when (match) {
        HrMatch.BONDED, HrMatch.ADDRESS -> true
        HrMatch.NAME -> bondedAddress == null || elapsedScanMs >= BONDED_GRACE_MS
        HrMatch.NONE -> false
    }

    /**
     * The bonded device that stands for [target]: the bonded one with the target's address, else
     * the only bonded one with its name. Null when nothing (or more than one same-named device)
     * is bonded. [bonded] is (address, name) pairs from the adapter's bonded list.
     */
    fun bondedAddressFor(target: HrTarget, bonded: List<Pair<String, String?>>): String? {
        target.address?.let { addr ->
            bonded.firstOrNull { it.first.equals(addr, ignoreCase = true) }?.let { return it.first }
        }
        val wanted = target.matchName ?: return null
        val byName = bonded.filter { usableName(it.second)?.equals(wanted, ignoreCase = true) == true }
        return byName.singleOrNull()?.first
    }
}

/** What may start a background reconnect. */
enum class HrAutoTrigger { KIOSK_START, PROFILE_ACTIVE, WAKE }

enum class HrAutoSkip {
    NO_LIFTER, NOTHING_REMEMBERED, BUSY, ASLEEP, WEIGHT_ON, BLUETOOTH_NOT_READY,
    USER_DISCONNECTED, GAVE_UP, COOLDOWN
}

/** Everything the background-reconnect decision looks at, captured at the trigger. */
data class HrAutoState(
    val activeUserId: String?,
    val rememberedAddress: String?,
    /** The monitor is idle: not scanning, connecting, pairing or streaming (for anyone). */
    val monitorIdle: Boolean,
    val asleep: Boolean,
    val weightEngaged: Boolean,
    val bluetoothReady: Boolean,
    /** The lifter tapped Disconnect and hasn't connected by hand since. */
    val userDisconnected: Boolean,
    /** Consecutive failed background reconnects for this lifter + sensor. */
    val consecutiveFailures: Int,
    val lastAttemptAtMs: Long?,
    val nowMs: Long
)

/** Whose automatic reconnect a tap on Disconnect turns off. */
object HrDisconnectPolicy {
    /**
     * The lifter whose connect or connection the tap ended, or null when there was neither (idle,
     * or a scan that only lists sensors): nobody is turned off for those.
     */
    fun turnedOffFor(hasSequence: Boolean, sequenceOwner: String?, hasLink: Boolean, linkOwner: String?): String? =
        when {
            hasSequence -> sequenceOwner
            hasLink -> linkOwner
            else -> null
        }
}

sealed class HrAutoDecision {
    object Attempt : HrAutoDecision()
    data class Skip(val reason: HrAutoSkip) : HrAutoDecision()
}

object HrAutoReconnectPolicy {
    /** After this many failed background reconnects in a row, wait for a manual connect. */
    const val MAX_CONSECUTIVE_FAILURES = 3

    /** No second background reconnect within this time (except at kiosk start). */
    const val COOLDOWN_MS = 30_000L

    fun decide(trigger: HrAutoTrigger, s: HrAutoState): HrAutoDecision {
        val skip = when {
            s.activeUserId.isNullOrBlank() -> HrAutoSkip.NO_LIFTER
            s.rememberedAddress.isNullOrBlank() -> HrAutoSkip.NOTHING_REMEMBERED
            // Never take over a connection (or a scan the lifter started), e.g. on a Work-In switch.
            !s.monitorIdle -> HrAutoSkip.BUSY
            s.asleep -> HrAutoSkip.ASLEEP
            s.weightEngaged -> HrAutoSkip.WEIGHT_ON
            !s.bluetoothReady -> HrAutoSkip.BLUETOOTH_NOT_READY
            s.userDisconnected -> HrAutoSkip.USER_DISCONNECTED
            s.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES -> HrAutoSkip.GAVE_UP
            trigger != HrAutoTrigger.KIOSK_START && s.lastAttemptAtMs != null &&
                s.nowMs - s.lastAttemptAtMs in 0 until COOLDOWN_MS -> HrAutoSkip.COOLDOWN
            else -> null
        }
        return if (skip == null) HrAutoDecision.Attempt else HrAutoDecision.Skip(skip)
    }
}

/** What to do when the watch refuses the subscribe until the link is encrypted. */
enum class HrAuthStep { PAIRING_NEEDED, WAIT_FOR_BOND, SETUP_FAILED, WEIGHT_ON, CREATE_BOND }

/** Why a pairing in progress is stopped, if it is. */
enum class HrPairingStop { NONE, WEIGHT_ON, OVERDUE }

object HrPairingPolicy {
    /** Android's own pairing gives up after 30 s per step; this only catches a lost "bond failed". */
    const val STEP_TIMEOUT_MS = 35_000L

    /** However many steps it has, a pairing is stopped after this. */
    const val PAIRING_MAX_MS = 75_000L

    /** Dialogs for one pairing: consent and passkey, plus the kiosk's own fallback consent. */
    const val MAX_DIALOGS_PER_PAIRING = 3

    /** Pairings one connect sequence raises dialogs for, so a failing watch can't pop them forever. */
    const val MAX_PROMPTED_PAIRINGS = 2

    /** Time left for a step that starts [bondingForMs] into the pairing. */
    fun stepTimeoutMs(bondingForMs: Long): Long =
        minOf(STEP_TIMEOUT_MS, PAIRING_MAX_MS - bondingForMs).coerceAtLeast(0L)

    /**
     * [bonding]: a pairing is already under way. [bonded]: the phone already holds a bond, so
     * pairing again wouldn't help. [allowed]: a pairing may start (weight off, screen on).
     */
    fun onAuthRefused(userInitiated: Boolean, bonding: Boolean, bonded: Boolean, allowed: Boolean): HrAuthStep = when {
        !userInitiated -> HrAuthStep.PAIRING_NEEDED
        bonding -> HrAuthStep.WAIT_FOR_BOND
        bonded -> HrAuthStep.SETUP_FAILED
        !allowed -> HrAuthStep.WEIGHT_ON
        else -> HrAuthStep.CREATE_BOND
    }

    /**
     * Checked all through a pairing, with or without a prompt on screen. [promptAgeMs] is how long
     * the latest step's prompt has been up (null: none) and [pairingAgeMs] how long since the first;
     * only a prompt has time limits of its own.
     */
    fun stop(allowed: Boolean, promptAgeMs: Long?, promptMaxMs: Long, pairingAgeMs: Long? = null): HrPairingStop = when {
        !allowed -> HrPairingStop.WEIGHT_ON
        promptAgeMs != null && promptAgeMs >= promptMaxMs -> HrPairingStop.OVERDUE
        pairingAgeMs != null && pairingAgeMs >= PAIRING_MAX_MS -> HrPairingStop.OVERDUE
        else -> HrPairingStop.NONE
    }
}

/**
 * The extras the Settings app's `BluetoothPairingDialog` needs (Android 6.0, checked against the
 * Tonal's own Settings build): it reads only the device, the pairing variant and, for variants
 * 2 (passkey confirmation), 4 (display passkey) and 5 (display PIN), the key. Without a key those
 * variants log an error and show nothing while the activity stays open, so they're never launched
 * without one.
 */
object HrPairingPromptSpec {
    const val VARIANT_PIN = 0
    const val VARIANT_PASSKEY = 1
    const val VARIANT_PASSKEY_CONFIRMATION = 2
    const val VARIANT_CONSENT = 3
    const val VARIANT_DISPLAY_PASSKEY = 4
    const val VARIANT_DISPLAY_PIN = 5
    const val VARIANT_OOB_CONSENT = 6
    const val VARIANT_PIN_16_DIGITS = 7

    private val SHOWN = setOf(
        VARIANT_PIN, VARIANT_PASSKEY, VARIANT_PASSKEY_CONFIRMATION, VARIANT_CONSENT,
        VARIANT_DISPLAY_PASSKEY, VARIANT_DISPLAY_PIN, VARIANT_OOB_CONSENT, VARIANT_PIN_16_DIGITS
    )
    private val NEEDS_KEY = setOf(VARIANT_PASSKEY_CONFIRMATION, VARIANT_DISPLAY_PASSKEY, VARIANT_DISPLAY_PIN)

    /** True when the dialog would show something for this variant/key (null key = none sent). */
    fun canShow(variant: Int, key: Int?): Boolean =
        variant in SHOWN && (variant !in NEEDS_KEY || (key != null && key != Int.MIN_VALUE))

    fun needsKey(variant: Int): Boolean = variant in NEEDS_KEY
}

/** What a `PAIRING_REQUEST` asks for, as far as telling one request from the next goes. */
data class HrPairingRequest(val variant: Int, val key: Int?) {
    companion object {
        /** [key] only counts for the variants whose dialog shows it. */
        fun of(variant: Int, key: Int?) =
            HrPairingRequest(variant, key.takeIf { HrPairingPromptSpec.needsKey(variant) })
    }
}

/** What to do with a `PAIRING_REQUEST`. */
enum class HrPromptStep {
    /** No dialog yet in this pairing. */
    FIRST,
    /** A further step of the same pairing: show its dialog too, with fresh time. */
    NEXT_STEP,
    /** The request whose dialog is still up (or about to be): don't launch it again. */
    SAME_REQUEST,
    /** This pairing has had all the dialogs it gets. */
    STEP_LIMIT,
    /** The connect sequence has had all the pairings it may prompt for. */
    ATTEMPT_LIMIT
}

/**
 * The Settings dialogs raised for one Android pairing. One pairing can ask more than once (LE Secure
 * Connections on Android 6: a consent, then a passkey confirmation), and each request needs a dialog
 * of its own: Settings reads a request only as its dialog is created.
 *
 * A request is new when it differs from the one on screen, or when that dialog is gone. The dialog
 * counts as gone once it has covered the kiosk and the kiosk has come back.
 */
class HrPairingDialogs {
    private var shown: HrPairingRequest? = null
    private var steps = 0
    private var startedAtMs = 0L
    private var stepAtMs = 0L
    private var coveredKiosk = false
    private var gone = false

    /** [pairingsPrompted]: pairings this connect sequence has already raised a dialog for. */
    fun next(request: HrPairingRequest, pairingsPrompted: Int): HrPromptStep = when {
        shown == null ->
            if (pairingsPrompted >= HrPairingPolicy.MAX_PROMPTED_PAIRINGS) HrPromptStep.ATTEMPT_LIMIT
            else HrPromptStep.FIRST
        request == shown && !gone -> HrPromptStep.SAME_REQUEST
        steps >= HrPairingPolicy.MAX_DIALOGS_PER_PAIRING -> HrPromptStep.STEP_LIMIT
        else -> HrPromptStep.NEXT_STEP
    }

    /** A dialog for [request] was launched. [kioskCovered]: the kiosk was already behind one. */
    fun onShown(request: HrPairingRequest, nowMs: Long, kioskCovered: Boolean) {
        if (shown == null) startedAtMs = nowMs
        shown = request
        steps++
        stepAtMs = nowMs
        coveredKiosk = kioskCovered
        gone = false
    }

    fun onKioskPaused() {
        if (shown != null) coveredKiosk = true
    }

    fun onKioskResumed() {
        if (coveredKiosk) gone = true
    }

    /** How long the latest dialog's step has had. */
    fun stepAgeMs(nowMs: Long): Long = nowMs - stepAtMs

    /** How long since this pairing's first dialog. */
    fun pairingAgeMs(nowMs: Long): Long = nowMs - startedAtMs
}
