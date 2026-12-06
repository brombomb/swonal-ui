package com.swonal.kiosk.util

/**
 * "Turn the screen fully off while sleeping": while the sleep overlay is up, write 0 to the
 * backlight's sysfs node as root, and put the old value back on wake.
 *
 * Why: the sleep overlay asks Android for brightness 0, but Android 6 clamps a window brightness
 * override to `config_screenBrightnessSettingMinimum` (10/255 on a Tonal V1), so the "asleep"
 * screen still glows. A real screen-off (SLEEP key, `lockNow`, `goToSleep`) isn't an option: on a
 * Tonal V1 it also switches off the 5 V rail of the USB hub in front of the motor board, so the
 * motor link drops for the whole sleep. Writing the backlight node directly keeps Android awake
 * (touch keeps working, the overlay swallows the waking tap) and the motor link up.
 *
 * Pure logic, no android.* imports, so it runs in JVM unit tests. Every method blocks on the root
 * shell, so call them from one worker thread (see `com.swonal.kiosk.ui.ScreenBacklight`).
 * When anything fails (no root, no node, the driver ignores 0) it gives up quietly and the
 * overlay's dimmed screen stays as it was before this feature.
 */
class BacklightOff(
    private val io: BacklightIo,
    private val store: BacklightRestoreStore,
    private val log: (String) -> Unit
) {
    private var node: BacklightNode? = null
    private var nodeSearched = false
    private var consecutiveRootFailures = 0
    private val warned = mutableSetOf<String>()

    /**
     * Value to write back if the node reads 0. Non-null from the moment this class may have put the
     * backlight at 0 (a zero write that worked, or one whose outcome is unknown, e.g. a timed-out
     * `su`) until a read-back shows the backlight on again. The saved marker follows the same rule.
     */
    var restoreValue: Int? = null
        private set

    /** The last restore value, for the checks after wake ([checkAfterWake]). */
    private var lastRestoreValue: Int? = null

    /** A zero write timed out during this sleep, so it may still land late (see [BoundedShell]). */
    private var zeroWriteMayLand = false

    /** Set once turning the backlight off can't work in this process (no root, no node, driver ignores 0). */
    @Volatile
    var unavailable: Boolean = false
        private set

    /** Whether the node can be read without root (null until tried). Decides how often [recheck] runs. */
    @Volatile
    var directReadable: Boolean? = null
        private set

    /** True while a confirmed zero write holds the backlight off (from [turnOff] until [restore]). */
    var isHoldingOff: Boolean = false
        private set

    /** Turns the backlight off. True when the node now reads 0 and [restore] will put it back. */
    fun turnOff(): Boolean {
        if (unavailable) return false
        if (isHoldingOff) return true
        val n = findNode() ?: return false
        zeroWriteMayLand = false
        val planned = restoreValue ?: BacklightOffPolicy.restoreValue(n.value, n.max)
        // Marker first, so a kiosk killed right after the write still restores on its next start.
        // Without it on disk, don't go dark at all.
        if (!store.save(planned)) {
            warnOnce("couldn't save the backlight restore value; keeping the dimmed screen")
            return false
        }
        setRestoreValue(planned)
        val r = io.writeZero(n.path)
        if (r == null) {
            // Unknown outcome: the write may have run (or may still run late). Keep the marker and
            // the restore value; restoring only writes when the node reads 0.
            zeroWriteMayLand = true
            rootFailed("couldn't write the backlight node ${n.path}")
            return false
        }
        consecutiveRootFailures = 0
        if (r.after != 0) {
            // The driver ignored 0 (or the node can't be read back): don't leave it in an unknown state.
            val back = BacklightOffPolicy.restoreValue(r.before, n.max)
            if (r.after == null) {
                setRestoreValue(back)
                store.save(back)
                confirmRestored(io.restoreIfZero(n.path, back))
            } else {
                clearRestore()
            }
            giveUp("${n.path} reads ${r.after} after writing 0; keeping the dimmed screen")
            return false
        }
        // Prefer the level read just now; a node already at 0 (left dark earlier) keeps the planned value.
        val value = if (r.before != null && r.before > 0) BacklightOffPolicy.restoreValue(r.before, n.max) else planned
        setRestoreValue(value)
        store.save(value)
        isHoldingOff = true
        return true
    }

    /**
     * Puts the backlight back if [turnOff] may have turned it off. Only writes when the node still
     * reads 0, so it never overrides a value Android has written since. Keeps the restore value and
     * the marker until a read-back shows the backlight on. True if there was something to restore.
     */
    fun restore(): Boolean {
        val value = restoreValue ?: return false
        isHoldingOff = false
        val n = node ?: return false
        val after = io.restoreIfZero(n.path, value)
        if (after == null) {
            // Keep the marker: the checks after wake and the next kiosk start try again.
            rootFailed("couldn't restore the backlight node ${n.path}")
        } else {
            consecutiveRootFailures = 0
            if (!confirmRestored(after)) warnOnce("${n.path} still reads $after after restoring it")
        }
        return true
    }

    /**
     * While still asleep, writes 0 again if something (Android) has rewritten the backlight.
     * Does nothing once awake. True when it had to re-assert 0.
     */
    fun recheck(stillAsleep: Boolean): Boolean {
        if (!BacklightOffPolicy.shouldRecheck(stillAsleep, isHoldingOff)) return false
        val n = node ?: return false
        if (directReadable != false) {
            val v = io.readDirect(n.path)
            directReadable = v != null
            if (v != null && !BacklightOffPolicy.needsReassert(v)) return false
        }
        val r = io.writeZero(n.path)
        if (r == null) {
            zeroWriteMayLand = true
            return false
        }
        val reasserted = r.before != null && BacklightOffPolicy.needsReassert(r.before)
        if (reasserted) log("backlight was rewritten to ${r.before} while asleep; set it to 0 again")
        return reasserted
    }

    /**
     * A few seconds after wake (see [BacklightOffPolicy.WAKE_CHECK_MS]): if the restore isn't
     * confirmed yet, or a zero write timed out during the sleep and may have landed after the
     * restore, puts the backlight back if it reads 0. Nothing to do otherwise (no root call).
     * True if it ran a root restore.
     */
    fun checkAfterWake(asleep: Boolean): Boolean {
        if (asleep || isHoldingOff) return false
        if (restoreValue == null && !zeroWriteMayLand) return false
        val n = node ?: return false
        val direct = io.readDirect(n.path)
        if (direct != null && direct > 0) {
            // Readable without root and on: nothing to do.
            if (restoreValue != null) confirmRestored(direct)
            return false
        }
        val value = restoreValue ?: lastRestoreValue ?: BacklightOffPolicy.restoreValue(null, n.max)
        val after = io.restoreIfZero(n.path, value) ?: return true
        if (restoreValue != null) confirmRestored(after)
        return true
    }

    /**
     * On kiosk start or resume while not asleep: restores a backlight left at 0 (e.g. the kiosk was
     * killed while dark; the Tonal has no power button). Only uses root when this class left a
     * marker (or still owes a restore), or when a direct (non-root) read shows 0. The marker is
     * cleared only when the backlight reads on, or when the node list confirms there is no backlight
     * node; a root failure keeps it for the next start. True if the backlight now reads on.
     */
    fun restoreIfLeftDark(asleep: Boolean): Boolean {
        if (asleep) return false
        if (restoreValue != null) return restore() && restoreValue == null
        val pending = store.load()
        val known = node
        val directZero = known != null && io.readDirect(known.path) == 0
        if (pending == null && !directZero) return false
        val n = findNode()
        if (n == null) {
            // Only a node list that worked and found nothing means there's nothing to restore.
            if (nodeSearched) store.save(null)
            return false
        }
        val after = io.restoreIfZero(n.path, BacklightOffPolicy.restoreValue(pending, n.max)) ?: return false
        if (after <= 0) return false
        store.save(null)
        log("backlight was left at 0 while awake; restored it to $after")
        return true
    }

    private fun setRestoreValue(value: Int) {
        restoreValue = value
        lastRestoreValue = value
    }

    /** Clears the restore value and the marker when [after] (a read-back) shows the backlight on. */
    private fun confirmRestored(after: Int?): Boolean {
        if (after == null || after <= 0) return false
        clearRestore()
        return true
    }

    private fun clearRestore() {
        restoreValue = null
        store.save(null)
    }

    private fun findNode(): BacklightNode? {
        if (nodeSearched) return node
        val listing = io.listNodes()
        if (listing == null) {
            rootFailed("root shell unavailable")
            return null
        }
        consecutiveRootFailures = 0
        nodeSearched = true
        node = BacklightOffPolicy.selectNode(listing)
        if (node == null) giveUp("no backlight node found")
        return node
    }

    private fun rootFailed(reason: String) {
        consecutiveRootFailures++
        if (consecutiveRootFailures >= BacklightOffPolicy.ROOT_FAILURES_BEFORE_GIVING_UP) {
            giveUp("$reason; keeping the dimmed screen")
        } else {
            warnOnce(reason)
        }
    }

    private fun giveUp(reason: String) {
        unavailable = true
        warnOnce(reason)
    }

    private fun warnOnce(reason: String) {
        if (warned.add(reason)) log(reason)
    }
}

/** A backlight brightness file and its values when listed (null when unreadable). */
data class BacklightNode(val path: String, val value: Int?, val max: Int?)

/** What the node read just before and just after writing 0 (null when unreadable). */
data class BacklightWrite(val before: Int?, val after: Int?)

/** Device access for [BacklightOff]. Every method returns null when the shell failed or timed out. */
interface BacklightIo {
    /** Existing [BacklightOffPolicy.CANDIDATES] nodes, in candidate order. Root. */
    fun listNodes(): List<BacklightNode>?

    /** Reads the node, writes 0, reads it again. Root. */
    fun writeZero(path: String): BacklightWrite?

    /** Writes [value] only if the node reads 0, then returns what it reads. Root. */
    fun restoreIfZero(path: String, value: Int): Int?

    /** Reads the node without root; null if this app isn't allowed to. */
    fun readDirect(path: String): Int?
}

/** Survives a kiosk crash: the value to restore while the backlight may be at 0, else null. */
interface BacklightRestoreStore {
    fun load(): Int?

    /** True once [value] is on disk (or removed, for null). */
    fun save(value: Int?): Boolean
}

object BacklightOffPolicy {
    /** The usual LED-class backlight (Tonal V1 / MediaTek), then any backlight-class device. */
    const val LED_BACKLIGHT = "/sys/class/leds/lcd-backlight/brightness"
    const val BACKLIGHT_CLASS_GLOB = "/sys/class/backlight/*/brightness"
    val CANDIDATES: List<String> = listOf(LED_BACKLIGHT, BACKLIGHT_CLASS_GLOB)

    /** Used when the node's max_brightness can't be read. */
    const val DEFAULT_MAX_BRIGHTNESS = 255

    /**
     * Wait after the overlay appears before writing 0: Android 6 ramps the backlight down to its
     * clamped minimum (about 1.2 s from full), and a write during the ramp would be overwritten.
     */
    const val SETTLE_MS = 1_500L

    /** On wake, the overlay waits at most this long for the restore before it goes anyway. */
    const val RESTORE_WAIT_MS = 2_500L

    /**
     * Checks after wake (delays from the restore): a zero write that timed out during the sleep can
     * still run late and darken the screen again, and a restore that failed gets another try.
     */
    val WAKE_CHECK_MS: List<Long> = listOf(3_000L, 10_000L)

    /** Bound for each root command. */
    const val ROOT_TIMEOUT_MS = 2_000L

    /** Re-check interval while asleep when the node can be read without root (cheap file read). */
    const val DIRECT_RECHECK_MS = 5_000L

    /** Re-check intervals while asleep when only root can read the node: back off, then every 5 min. */
    val ROOT_RECHECK_MS: List<Long> = listOf(2_000L, 5_000L, 15_000L, 60_000L, 300_000L)

    const val ROOT_FAILURES_BEFORE_GIVING_UP = 2

    /** The LED backlight if listed, else the first backlight-class node; only nodes that could be read. */
    fun selectNode(listing: List<BacklightNode>): BacklightNode? {
        val readable = listing.filter { it.value != null }
        return readable.firstOrNull { it.path == LED_BACKLIGHT }
            ?: readable.firstOrNull { isBacklightClassNode(it.path) }
    }

    private fun isBacklightClassNode(path: String): Boolean {
        val prefix = "/sys/class/backlight/"
        val suffix = "/brightness"
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) return false
        val device = path.substring(prefix.length, path.length - suffix.length)
        return device.isNotEmpty() && '/' !in device && '*' !in device
    }

    /** The value read before sleeping when it's a real level, else max_brightness (or 255). */
    fun restoreValue(before: Int?, max: Int?): Int {
        val m = max?.takeIf { it > 0 } ?: DEFAULT_MAX_BRIGHTNESS
        return if (before != null && before in 1..m) before else m
    }

    fun shouldRecheck(stillAsleep: Boolean, holdingOff: Boolean): Boolean = stillAsleep && holdingOff

    fun needsReassert(value: Int): Boolean = value != 0

    /** Delay before re-check number [index] (0-based) while asleep. */
    fun recheckDelayMs(index: Int, directReadable: Boolean?): Long =
        if (directReadable == true) {
            DIRECT_RECHECK_MS
        } else {
            ROOT_RECHECK_MS[index.coerceIn(0, ROOT_RECHECK_MS.size - 1)]
        }
}
