package com.swonal.kiosk.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.swonal.kiosk.util.BacklightOff
import com.swonal.kiosk.util.BacklightOffPolicy
import com.swonal.kiosk.util.BacklightRestoreStore
import com.swonal.kiosk.util.RootBacklightIo
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs [BacklightOff] for [ScreenSleepController]: one process-wide worker thread, so root
 * commands never run on the main thread and a turn-off, its re-checks and the restore always run
 * in order. Process-wide because more than one activity hosts a sleep controller.
 *
 * Call [sleep], [wake] and [restoreIfLeftDark] on the main thread.
 */
object ScreenBacklight {
    private const val TAG = "ScreenBacklight"

    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "screen-backlight").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Bumped by every [sleep] and [wake]; queued work for an older sleep does nothing. */
    private val session = AtomicInteger(0)

    @Volatile
    private var asleep = false

    /** True from a [sleep] that may turn the backlight off until the next [wake]. */
    @Volatile
    private var armed = false

    @Volatile
    private var backlight: BacklightOff? = null

    private fun backlight(context: Context): BacklightOff =
        backlight ?: synchronized(this) {
            backlight ?: BacklightOff(
                io = RootBacklightIo(),
                store = PrefsRestoreStore(context.applicationContext),
                log = { Log.w(TAG, it) }
            ).also { backlight = it }
        }

    /** The sleep overlay is up: after it settles, turn the backlight off (if [enabled] and possible). */
    fun sleep(context: Context, enabled: Boolean) {
        val b = backlight(context)
        val id = session.incrementAndGet()
        asleep = true
        armed = false
        if (!enabled || b.unavailable) return
        armed = true
        worker.schedule({
            if (session.get() == id && b.turnOff()) scheduleRecheck(b, id, 0)
        }, BacklightOffPolicy.SETTLE_MS, TimeUnit.MILLISECONDS)
    }

    private fun scheduleRecheck(b: BacklightOff, id: Int, index: Int) {
        val delay = BacklightOffPolicy.recheckDelayMs(index, b.directReadable)
        worker.schedule({
            if (session.get() == id && asleep) {
                b.recheck(stillAsleep = true)
                scheduleRecheck(b, id, index + 1)
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    /**
     * Waking: restores the backlight first (if this sleep turned it off, or an earlier one still
     * owes a restore), then runs [then] on the main thread. [then] runs at once when there is
     * nothing to restore, and never later than [BacklightOffPolicy.RESTORE_WAIT_MS]. While the
     * restore isn't confirmed, checks again after wake ([BacklightOffPolicy.wakeCheckDelayMs]) until
     * the backlight reads on or the screen sleeps again.
     */
    fun wake(then: () -> Unit) {
        val id = session.incrementAndGet()
        asleep = false
        val b = backlight
        val wasArmed = armed
        armed = false
        if (b == null || !BacklightOffPolicy.restoreOnWake(wasArmed, b.restoreValue != null)) {
            then()
            return
        }
        val done = AtomicBoolean(false)
        val finish = Runnable { if (done.compareAndSet(false, true)) then() }
        mainHandler.postDelayed(finish, BacklightOffPolicy.RESTORE_WAIT_MS)
        worker.execute {
            runCatching { b.restore() }.onFailure { Log.w(TAG, "backlight restore failed", it) }
            mainHandler.removeCallbacks(finish)
            mainHandler.post(finish)
            scheduleWakeCheck(b, id, 0)
        }
    }

    /** See [BacklightOff.checkAfterWake]: only while a restore is owed; dropped once a new sleep starts. */
    private fun scheduleWakeCheck(b: BacklightOff, id: Int, index: Int) {
        if (b.restoreValue == null) return
        worker.schedule({
            if (session.get() == id && !asleep) {
                runCatching { b.checkAfterWake(asleep = false) }
                    .onFailure { Log.w(TAG, "backlight check after wake failed", it) }
                scheduleWakeCheck(b, id, index + 1)
            }
        }, BacklightOffPolicy.wakeCheckDelayMs(index), TimeUnit.MILLISECONDS)
    }

    /** Kiosk started or resumed: if the backlight was left at 0 while not asleep, turn it back on. */
    fun restoreIfLeftDark(context: Context) {
        if (asleep) return
        val b = backlight(context)
        worker.execute {
            if (!asleep) runCatching { b.restoreIfLeftDark(asleep = false) }
        }
    }

    /** The restore value, kept across a kiosk crash or force-stop while the backlight is off. */
    private class PrefsRestoreStore(context: Context) : BacklightRestoreStore {
        private val prefs = context.getSharedPreferences("swonal_screen_backlight", Context.MODE_PRIVATE)

        override fun load(): Int? = prefs.getInt(KEY, -1).takeIf { it > 0 }

        override fun save(value: Int?): Boolean =
            // commit(): this runs on the worker thread, and the value must be on disk before going dark.
            if (value == null) prefs.edit().remove(KEY).commit() else prefs.edit().putInt(KEY, value).commit()

        private companion object {
            const val KEY = "restore_value"
        }
    }
}
