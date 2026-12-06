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

    /** Value to write back on wake; non-null only while this class holds the backlight at 0. */
    var restoreValue: Int? = null
        private set

    /** Set once turning the backlight off can't work in this process (no root, no node, driver ignores 0). */
    @Volatile
    var unavailable: Boolean = false
        private set

    /** Whether the node can be read without root (null until tried). Decides how often [recheck] runs. */
    @Volatile
    var directReadable: Boolean? = null
        private set

    val isHoldingOff: Boolean get() = restoreValue != null

    /** Turns the backlight off. True when the node now reads 0 and [restore] will put it back. */
    fun turnOff(): Boolean {
        if (unavailable) return false
        if (isHoldingOff) return true
        val n = findNode() ?: return false
        // Marker first, so a kiosk killed right after the write still restores on its next start.
        store.save(BacklightOffPolicy.restoreValue(n.value, n.max))
        val r = io.writeZero(n.path)
        if (r == null) {
            store.save(null)
            rootFailed("couldn't write the backlight node ${n.path}")
            return false
        }
        consecutiveRootFailures = 0
        if (r.after != 0) {
            // The driver ignored 0 (or the node can't be read back): don't leave it in an unknown state.
            store.save(null)
            val back = BacklightOffPolicy.restoreValue(r.before, n.max)
            if (r.after == null) io.restoreIfZero(n.path, back)
            giveUp("${n.path} reads ${r.after} after writing 0; keeping the dimmed screen")
            return false
        }
        val value = BacklightOffPolicy.restoreValue(r.before, n.max)
        restoreValue = value
        store.save(value)
        return true
    }

    /**
     * Puts the backlight back if [turnOff] turned it off. Only writes when the node still reads 0,
     * so it never overrides a value Android has written since. True if it was holding the backlight.
     */
    fun restore(): Boolean {
        val value = restoreValue ?: return false
        restoreValue = null
        val n = node
        if (n == null) {
            store.save(null)
            return true
        }
        val after = io.restoreIfZero(n.path, value)
        if (after == null) {
            // Keep the marker: the next kiosk start tries again (see restoreIfLeftDark).
            rootFailed("couldn't restore the backlight node ${n.path}")
        } else {
            consecutiveRootFailures = 0
            store.save(null)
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
        val r = io.writeZero(n.path) ?: return false
        val reasserted = r.before != null && BacklightOffPolicy.needsReassert(r.before)
        if (reasserted) log("backlight was rewritten to ${r.before} while asleep; set it to 0 again")
        return reasserted
    }

    /**
     * On kiosk start or resume while not asleep: restores a backlight left at 0 (e.g. the kiosk was
     * killed while dark; the Tonal has no power button). Only uses root when this class left a
     * marker, or when a direct (non-root) read shows 0. True if it wrote the backlight.
     */
    fun restoreIfLeftDark(asleep: Boolean): Boolean {
        if (asleep) return false
        if (isHoldingOff) return restore()
        val pending = store.load()
        val known = node
        val directZero = known != null && io.readDirect(known.path) == 0
        if (pending == null && !directZero) return false
        val n = findNode()
        if (n == null) {
            store.save(null)
            return false
        }
        val after = io.restoreIfZero(n.path, BacklightOffPolicy.restoreValue(pending, n.max)) ?: return false
        store.save(null)
        log("backlight was left at 0 while awake; restored it to $after")
        return true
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

/** Survives a kiosk crash: the value to restore while the backlight is held at 0, else null. */
interface BacklightRestoreStore {
    fun load(): Int?
    fun save(value: Int?)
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
