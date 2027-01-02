package com.swonal.kiosk.ui

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.net.SwonalPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class WorkoutScreenStyleWiringTest {

    private fun source(path: String) = File("src/main/java/com/swonal/kiosk/$path").readText()
    private val activity = source("ui/MainActivity.kt")

    private fun function(text: String, signature: String) = text.substringAfter(signature, "").substringBefore("\n    }")

    @Test
    fun `the layout is kept on this kiosk, standard unless a built-in one was picked`() {
        val stored = InMemorySharedPreferences()
        val dir = java.nio.file.Files.createTempDirectory("swonal-style").toFile().apply { deleteOnExit() }
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = stored
            override fun getApplicationContext(): Context = this
        }
        assertEquals("standard", SwonalPreferences(context).workoutScreenLayoutId)
        SwonalPreferences(context).workoutScreenLayoutId = "flow"
        assertEquals("flow", SwonalPreferences(context).workoutScreenLayoutId)
        SwonalPreferences(context).workoutScreenLayoutId = "gone-in-a-later-version"
        assertEquals("standard", SwonalPreferences(context).workoutScreenLayoutId)
    }

    @Test
    fun `the screen is arranged from the chosen file, and a failed build starts over`() {
        val onCreate = function(activity, "override fun onCreate(")
        assertTrue("screenStyle = WorkoutScreenStyle.of(app.prefs.workoutScreenLayoutId)" in onCreate)
        assertTrue("assets.open(screenStyle.asset)" in onCreate)
        val broken = onCreate.substringAfter("if (screen.broken) {").substringBefore("}")
        assertTrue("binding = ActivityKioskBinding.inflate(layoutInflater)" in broken && "screen = BuiltScreen()" in broken)
        assertTrue("screen = BuiltScreen(broken = true)" in source("ui/WorkoutScreenArranger.kt"))
    }

    @Test
    fun `SAFETY a new layout waits for the confirmed weight-off gate and an idle screen`() {
        val rebuild = function(activity, "private fun rebuildForScreenLayout()")
        // Each condition with its field and its sense
        val flat = rebuild.replace(Regex("""\s+"""), " ")
        listOf(
            "weightConfirmedOff = repo.workoutScreenMayChange() && !repo.isWeightCurrentlyEngaged(),",
            "setOpen = repo.setRepCountFlow.value > 0 || repo.setRepHeldFlow.value || repo.setRepReleaseLogPendingFlow.value || " +
                "repo.isSetLogRunning || ui.intervalSeconds != null,",
            "autoCompleteRunning = ui.autoCompleteCountdown != null,",
            "screenCovered = !hasWindowFocus() || supportFragmentManager.isStateSaved || " +
                "supportFragmentManager.fragments.any { it is androidx.fragment.app.DialogFragment } || " +
                "audioPopup?.isShowing == true || modeFanoutPopup?.isShowing == true || panelHost?.isOpen == true || profileMenu?.isShowing == true || " +
                "prCelebration?.visibility == View.VISIBLE || screenSleepController.isSleepingOrWarning || " +
                "app.mediaStageController.stateFlow.value.let { it.isActive && it.isExpanded },",
            "motorWorkRunning = stockHandoffInProgress || startupLockReleaseJob?.isActive == true || " +
                "com.swonal.kiosk.net.AppUpdateManager.isUpdateInProgress.get() || " +
                "com.swonal.kiosk.net.AppUpdateManager.daemonHandoffInProgress.get() || " +
                "com.swonal.kiosk.net.AppUpdateManager.pendingFallbackInstall.get() || " +
                "com.swonal.kiosk.util.DevicePower.actionInProgress.get(),",
            "voiceListening = inlineVoiceActive )"
        ).forEach { assertTrue(it in flat, "the rebuild does not gate on: $it") }
        assertTrue(
            "screenRebuildStarted = rebuildQuietTime.isOver(conditions.allowsRebuild, touching, lastTouchMs, " +
                "SystemClock.elapsedRealtime()) if (screenRebuildStarted) recreate()" in rebuild.replace(Regex("""\s+"""), " ")
        )
        assertEquals(1, Regex("""\brecreate\(\)""").findAll(activity).count(), "recreate() outside the gate")
    }

    @Test
    fun `one rebuild is asked for, not one per poll`() {
        val rebuild = function(activity, "private fun rebuildForScreenLayout()")
        assertTrue("if (screenRebuildStarted) return" in rebuild)
        assertTrue("if (screenRebuildStarted) recreate()" in rebuild)
    }

    @Test
    fun `every touch on the workout screen starts the quiet time again`() {
        val touch = function(activity, "override fun dispatchTouchEvent(")
        assertTrue("lastTouchMs = SystemClock.elapsedRealtime()" in touch)
        assertTrue("touching = ev.actionMasked != MotionEvent.ACTION_UP && ev.actionMasked != MotionEvent.ACTION_CANCEL" in touch)
    }

    @Test
    fun `a rebuild keeps the confirmed attachment and where the camera was dragged`() {
        val save = function(activity, "override fun onSaveInstanceState(")
        val create = function(activity, "override fun onCreate(")
        listOf("STATE_CONFIRMED_EXERCISE", "STATE_CONFIRMED_ACCESSORY", "STATE_CONFIRMED_LIFTER").forEach {
            assertTrue("putString($it" in save && "getString($it)" in create, "$it is not kept")
        }
        assertTrue("putFloatArray(STATE_CAMERA_POSITION" in save && "getFloatArray(STATE_CAMERA_POSITION)" in create)
    }

    @Test
    fun `Layout is the first row of the Workout Screen settings`() {
        val card = source("ui/dialogs/AppSettingsDialog.kt").substringAfter("val screenCard = createSurfaceCard()")
        val layout = card.indexOf("makeLargeToggleRow(\"Layout\"")
        assertTrue(layout in 0 until card.indexOf("makeLargeToggleRow(\"Form Demo Video (PiP)\""))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }
}
