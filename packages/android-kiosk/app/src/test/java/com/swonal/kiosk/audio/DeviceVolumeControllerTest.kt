package com.swonal.kiosk.audio

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import com.swonal.kiosk.net.SwonalPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class DeviceVolumeControllerTest {

    @TempDir
    lateinit var dir: File

    private val music = AudioManager.STREAM_MUSIC
    private val system = AudioManager.STREAM_SYSTEM

    private val alarm = AudioManager.STREAM_ALARM

    /** STREAM_MUSIC 0..15, STREAM_SYSTEM and STREAM_ALARM 0..7, like the Tonal; every write is recorded. */
    private class FakeStreamVolumes(musicIndex: Int) : StreamVolumes {
        val max = mutableMapOf(
            AudioManager.STREAM_MUSIC to 15,
            AudioManager.STREAM_SYSTEM to 7,
            AudioManager.STREAM_ALARM to 7
        )
        val current = mutableMapOf(
            AudioManager.STREAM_MUSIC to musicIndex,
            AudioManager.STREAM_SYSTEM to 5,
            AudioManager.STREAM_ALARM to 3
        )
        val writes = mutableListOf<Pair<Int, Int>>()
        var failWrites = false
        var failReads = false
        var failMaxReads = false

        override fun maxIndex(stream: Int): Int {
            if (failMaxReads) throw SecurityException("range refused")
            return max.getValue(stream)
        }
        override fun index(stream: Int): Int {
            if (failReads) throw SecurityException("read refused")
            return current.getValue(stream)
        }
        override fun setIndex(stream: Int, index: Int) {
            if (failWrites) throw SecurityException("write refused")
            writes += stream to index
            current[stream] = index
        }

        fun musicWrites(): List<Int> = writes.filter { it.first == AudioManager.STREAM_MUSIC }.map { it.second }
    }

    private fun prefs(): SwonalPreferences = SwonalPreferences(testContext(dir))

    @Test
    fun `the first start saves the current level without changing it`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val prefs = prefs()
        val controller = DeviceVolumeController(volumes, prefs)

        controller.restore()

        assertEquals(DeviceVolumeState(savedIndex = 7, maxIndex = 15, muted = false), controller.state.value)
        assertEquals(emptyList<Int>(), volumes.musicWrites(), "the first start must not change the volume")
        assertEquals(7, prefs.deviceVolumeIndex)
        assertEquals(7, prefs.deviceVolumeLastAudibleIndex)
        assertFalse(prefs.deviceVolumeMuted)
        // System clicks follow the music level (7 of 15 -> 3 of 7).
        assertEquals(3, volumes.current[system])
    }

    @Test
    fun `the first start at 0 saves no audible level`() {
        val prefs = prefs()
        DeviceVolumeController(FakeStreamVolumes(musicIndex = 0), prefs).restore()

        assertEquals(0, prefs.deviceVolumeIndex)
        assertEquals(DeviceVolumePolicy.NONE, prefs.deviceVolumeLastAudibleIndex)
    }

    @Test
    fun `restore puts the saved level back after something else changed it`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()

        volumes.current[music] = 2 // stock Tonal or the system changed it
        controller.restore()

        assertEquals(7, volumes.current[music])
        assertEquals(listOf(7), volumes.musicWrites())
    }

    @Test
    fun `restore leaves the stream alone when it is already right`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()
        controller.restore()

        assertEquals(emptyList<Int>(), volumes.musicWrites())
    }

    @Test
    fun `a new process puts back the level saved by the last one`() {
        val prefs = prefs()
        val first = DeviceVolumeController(FakeStreamVolumes(musicIndex = 7), prefs)
        first.restore()
        first.setLevel(11, persist = true)

        val afterRestart = FakeStreamVolumes(musicIndex = 3)
        DeviceVolumeController(afterRestart, prefs).restore()

        assertEquals(11, afterRestart.current[music])
    }

    @Test
    fun `a saved level above the maximum is clamped`() {
        val prefs = prefs()
        prefs.saveDeviceVolume(index = 20, lastAudibleIndex = 20, muted = false)
        val volumes = FakeStreamVolumes(musicIndex = 3)
        val controller = DeviceVolumeController(volumes, prefs)

        controller.restore()

        assertEquals(15, controller.state.value.savedIndex)
        assertEquals(15, volumes.current[music])
    }

    @Test
    fun `the speaker icon mutes both streams and the mute survives a restart`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()

        controller.toggleMute()

        assertEquals(DeviceVolumeState(savedIndex = 7, maxIndex = 15, muted = true), controller.state.value)
        assertEquals(0, volumes.current[music])
        assertEquals(0, volumes.current[system])
        assertTrue(prefs.deviceVolumeMuted)
        assertEquals(7, prefs.deviceVolumeIndex)

        val afterRestart = FakeStreamVolumes(musicIndex = 9)
        val restarted = DeviceVolumeController(afterRestart, prefs)
        restarted.restore()
        assertTrue(restarted.state.value.muted)
        assertEquals(0, afterRestart.current[music])
    }

    @Test
    fun `a second tap restores the level from before`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()

        controller.toggleMute()
        controller.toggleMute()

        assertEquals(DeviceVolumeState(savedIndex = 7, maxIndex = 15, muted = false), controller.state.value)
        assertEquals(7, volumes.current[music])
        assertEquals(3, volumes.current[system])
        assertFalse(prefs.deviceVolumeMuted)
    }

    @Test
    fun `dragging moves the stream but saves only on release`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()

        controller.setLevel(10, persist = false)
        assertEquals(10, volumes.current[music])
        assertEquals(7, prefs.deviceVolumeIndex, "saved before the finger lifted")

        controller.setLevel(10, persist = true)
        assertEquals(10, prefs.deviceVolumeIndex)
        assertEquals(10, prefs.deviceVolumeLastAudibleIndex)
    }

    @Test
    fun `dragging while muted unmutes`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        controller.toggleMute()

        controller.setLevel(5, persist = false)
        assertFalse(controller.state.value.muted)
        assertEquals(5, volumes.current[music])

        controller.setLevel(5, persist = true)
        assertFalse(prefs.deviceVolumeMuted)
    }

    @Test
    fun `after dragging to 0, a tap goes back to the level the drag started from`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()

        listOf(5, 3, 1, 0).forEach { controller.setLevel(it, persist = false) }
        controller.setLevel(0, persist = true)
        controller.toggleMute()

        assertEquals(DeviceVolumeState(savedIndex = 7, maxIndex = 15, muted = false), controller.state.value)
        assertEquals(7, volumes.current[music])
    }

    @Test
    fun `a tap on a Tonal that was always at 0 goes to half volume`() {
        val volumes = FakeStreamVolumes(musicIndex = 0)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()

        controller.toggleMute()

        assertEquals(8, controller.state.value.savedIndex)
        assertEquals(8, volumes.current[music])
    }

    @Test
    fun `a volume key's level is kept and clears the mute`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        controller.toggleMute()

        volumes.current[music] = 1 // volume up from 0
        controller.adoptCurrentLevel()

        assertEquals(DeviceVolumeState(savedIndex = 1, maxIndex = 15, muted = false), controller.state.value)
        assertEquals(1, prefs.deviceVolumeIndex)
        assertFalse(prefs.deviceVolumeMuted)
        assertEquals(0, volumes.current[system]) // 1 of 15 -> 0 of 7
    }

    @Test
    fun `volume down while muted stays muted, so the coach can't raise it`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        controller.toggleMute()

        controller.adoptCurrentLevel() // volume down at 0: the stream stays at 0

        assertEquals(DeviceVolumeState(savedIndex = 7, maxIndex = 15, muted = true), controller.state.value)
        assertTrue(prefs.deviceVolumeMuted)
        assertFalse(controller.ensureAudibleForSpeech())
        assertEquals(0, volumes.current[music])
    }

    @Test
    fun `a key that left the stream where it was changes nothing`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        val writesBefore = volumes.writes.size

        controller.adoptCurrentLevel() // key-up after the stream already matched

        assertEquals(writesBefore, volumes.writes.size)
        assertEquals(7, prefs.deviceVolumeIndex)
    }

    @Test
    fun `speech while muted puts back a stream something raised behind the mute`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()
        controller.toggleMute()

        volumes.current[music] = 4 // raised outside the controller
        assertFalse(controller.ensureAudibleForSpeech())

        assertEquals(0, volumes.current[music])
        assertTrue(controller.state.value.muted)
    }

    @Test
    fun `a refused stream write neither crashes nor loses the choice`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()

        volumes.failWrites = true
        controller.toggleMute()
        assertTrue(controller.state.value.muted)
        assertTrue(prefs.deviceVolumeMuted)
        assertEquals(7, volumes.current[music])

        // The next return to the screen tries again.
        volumes.failWrites = false
        controller.restore()
        assertEquals(0, volumes.current[music])
    }

    @Test
    fun `a refused read on the first start saves nothing until a later restore`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)

        volumes.failReads = true
        controller.restore()
        assertEquals(DeviceVolumePolicy.NONE, prefs.deviceVolumeIndex)
        assertEquals(emptyList<Pair<Int, Int>>(), volumes.writes)

        volumes.failReads = false
        controller.restore()
        assertEquals(7, prefs.deviceVolumeIndex)
    }

    @Test
    fun `a first start without a usable range saves nothing until the range can be read`() {
        listOf<(FakeStreamVolumes) -> Unit>(
            { it.max[music] = 0 },
            { it.failMaxReads = true }
        ).forEach { breakRange ->
            val prefs = prefs()
            val volumes = FakeStreamVolumes(musicIndex = 7)
            val controller = DeviceVolumeController(volumes, prefs)
            breakRange(volumes)

            controller.restore()
            assertEquals(DeviceVolumePolicy.NONE, prefs.deviceVolumeIndex)
            assertEquals(emptyList<Pair<Int, Int>>(), volumes.writes)

            volumes.max[music] = 15
            volumes.failMaxReads = false
            controller.restore()
            assertEquals(7, prefs.deviceVolumeIndex)
            assertEquals(DeviceVolumeState(savedIndex = 7, maxIndex = 15, muted = false), controller.state.value)
        }
    }

    @Test
    fun `before a real level is known, speech, taps and drags change and save nothing`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        volumes.failMaxReads = true
        controller.restore()

        // The placeholder 0 is not a chosen 0: no 60% fallback is saved.
        assertTrue(controller.ensureAudibleForSpeech())
        controller.toggleMute()
        controller.setLevel(3, persist = true)
        assertEquals(DeviceVolumePolicy.NONE, prefs.deviceVolumeIndex)
        assertFalse(prefs.deviceVolumeMuted)
        assertEquals(emptyList<Pair<Int, Int>>(), volumes.writes)

        // The next action once the range can be read starts from the device's real level.
        volumes.failMaxReads = false
        controller.toggleMute()
        assertEquals(DeviceVolumeState(savedIndex = 7, maxIndex = 15, muted = true), controller.state.value)
        assertEquals(0, volumes.current[music])
    }

    @Test
    fun `a bar change scaled against the placeholder range is dropped when it first makes the range known`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        volumes.failMaxReads = true
        controller.restore()

        // The bar's range is still the placeholder's 1, so a tap at 80% arrives as index 1.
        volumes.failMaxReads = false
        controller.setLevel(1, persist = true)

        assertEquals(DeviceVolumeState(savedIndex = 7, maxIndex = 15, muted = false), controller.state.value)
        assertEquals(7, prefs.deviceVolumeIndex)
        assertEquals(7, volumes.current[music])
    }

    @Test
    fun `a saved mute holds speech back even while the range can't be read`() {
        val prefs = prefs()
        DeviceVolumeController(FakeStreamVolumes(musicIndex = 7), prefs).apply {
            restore()
            toggleMute()
        }

        val volumes = FakeStreamVolumes(musicIndex = 0)
        volumes.failMaxReads = true
        val restarted = DeviceVolumeController(volumes, prefs)
        restarted.restore()

        assertTrue(restarted.speechSilenced)
        assertFalse(restarted.ensureAudibleForSpeech())
        assertTrue(prefs.deviceVolumeMuted)
    }

    @Test
    fun `a volume key before the saved level was restored keeps the saved last audible level`() {
        val prefs = prefs()
        DeviceVolumeController(FakeStreamVolumes(musicIndex = 7), prefs).apply {
            restore()
            setLevel(10, persist = true)
        }

        val volumes = FakeStreamVolumes(musicIndex = 10)
        volumes.failMaxReads = true
        val restarted = DeviceVolumeController(volumes, prefs)
        restarted.restore()

        // Volume down to 0 once the range can be read, before any restore succeeded.
        volumes.failMaxReads = false
        volumes.current[music] = 0
        restarted.adoptCurrentLevel()
        assertEquals(10, prefs.deviceVolumeLastAudibleIndex)

        restarted.toggleMute()
        assertEquals(10, volumes.current[music], "unmuting should go back to the lifter's level")
    }

    @Test
    fun `the safety cue needs the alarm stream only while the music stream is silent`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()
        val safety = SwonalSoundEngine.Cue.SAFETY_CUTOUT
        assertFalse(controller.cueNeedsAlarmStream(safety), "an audible Tonal plays it at the lifter's level")

        controller.toggleMute()
        assertTrue(controller.cueNeedsAlarmStream(safety))
        assertFalse(controller.cueNeedsAlarmStream(SwonalSoundEngine.Cue.REP_COMPLETE), "other cues stay silent")
        assertFalse(controller.cueNeedsAlarmStream(SwonalSoundEngine.Cue.TAP))

        // A level of 0 is just as silent, and so is a stream something else held at 0.
        controller.setLevel(0, persist = true)
        assertTrue(controller.cueNeedsAlarmStream(safety))
        controller.setLevel(7, persist = true)
        volumes.current[music] = 0
        assertTrue(controller.cueNeedsAlarmStream(safety))
    }

    @Test
    fun `making the alarm stream audible raises only a silent one and never touches the music stream`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()
        controller.toggleMute()
        val musicWritesBefore = volumes.musicWrites()

        controller.ensureAlarmAudible()
        assertEquals(emptyList<Pair<Int, Int>>(), volumes.writes.filter { it.first == alarm }, "an audible alarm level is left alone")

        volumes.current[alarm] = 0
        controller.ensureAlarmAudible()
        assertEquals(4, volumes.current[alarm], "a silent alarm stream rises to 60% (4 of 7)")
        assertEquals(musicWritesBefore, volumes.musicWrites(), "the music stream stays held at 0")
        assertEquals(0, volumes.current[music])
    }

    @Test
    fun `a refused alarm stream write doesn't crash`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()
        volumes.current[alarm] = 0
        volumes.failWrites = true

        controller.ensureAlarmAudible()

        assertEquals(0, volumes.current[alarm])
    }

    @Test
    fun `speech is silenced only while muted`() {
        val volumes = FakeStreamVolumes(musicIndex = 0)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()
        assertFalse(controller.speechSilenced, "an unmuted 0 still lets the coach raise it")

        controller.toggleMute() // 0 -> half volume
        controller.toggleMute() // mute
        assertTrue(controller.speechSilenced)
    }

    @Test
    fun `a volume key that changed the stream is adopted`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        val keys = VolumeKeyAdoption(controller)

        keys.beforeKey(pressStart = true)
        volumes.current[music] = 8 // the system handled volume up
        keys.afterKey(pressEnded = false)

        assertEquals(8, prefs.deviceVolumeIndex)
        assertEquals(8, controller.state.value.savedIndex)
    }

    @Test
    fun `a volume key that changed nothing keeps the mute, even with the stream left audible`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        controller.toggleMute()
        volumes.current[music] = 15 // a refused write or an outside change left it at the top

        val keys = VolumeKeyAdoption(controller)
        keys.beforeKey(pressStart = true) // volume up at the maximum: nothing moves
        keys.afterKey(pressEnded = false)
        keys.beforeKey(pressStart = false)
        keys.afterKey(pressEnded = true)

        assertTrue(controller.state.value.muted)
        assertTrue(prefs.deviceVolumeMuted)
        assertEquals(7, prefs.deviceVolumeIndex)
    }

    @Test
    fun `a key change that lands late in the press is still adopted on key-up`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        val keys = VolumeKeyAdoption(controller)

        keys.beforeKey(pressStart = true)
        keys.afterKey(pressEnded = false) // not landed yet
        volumes.current[music] = 6
        keys.beforeKey(pressStart = false)
        keys.afterKey(pressEnded = true)

        assertEquals(6, prefs.deviceVolumeIndex)
    }

    @Test
    fun `a key change Android refused to adopt mid-press is adopted on key-up`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        val keys = VolumeKeyAdoption(controller)

        keys.beforeKey(pressStart = true)
        volumes.current[music] = 8 // the system handled volume up
        volumes.failMaxReads = true // the adoption's range read is refused
        keys.afterKey(pressEnded = false)
        assertEquals(7, prefs.deviceVolumeIndex)

        volumes.failMaxReads = false // reads recover before the key is released
        keys.beforeKey(pressStart = false)
        keys.afterKey(pressEnded = true)

        assertEquals(8, prefs.deviceVolumeIndex)
        assertEquals(8, controller.state.value.savedIndex)
    }

    @Test
    fun `a key-up without its key-down adopts nothing`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        controller.toggleMute()
        volumes.current[music] = 4 // changed outside Swonal

        val keys = VolumeKeyAdoption(controller)
        keys.beforeKey(pressStart = false)
        keys.afterKey(pressEnded = true)

        assertTrue(prefs.deviceVolumeMuted)
    }

    @Test
    fun `speech stays silent while muted`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()
        controller.toggleMute()
        val writesBefore = volumes.writes.size

        assertFalse(controller.ensureAudibleForSpeech())

        assertEquals(writesBefore, volumes.writes.size)
        assertEquals(0, volumes.current[music])
        assertTrue(prefs.deviceVolumeMuted)
    }

    @Test
    fun `speech raises an unmuted 0 to 60 percent and saves it`() {
        val prefs = prefs()
        val volumes = FakeStreamVolumes(musicIndex = 0)
        val controller = DeviceVolumeController(volumes, prefs)
        controller.restore()

        assertTrue(controller.ensureAudibleForSpeech())

        assertEquals(9, volumes.current[music])
        assertEquals(9, prefs.deviceVolumeIndex)
        assertEquals(9, controller.state.value.savedIndex)
    }

    @Test
    fun `speech puts back a level that drifted, and leaves a right one alone`() {
        val volumes = FakeStreamVolumes(musicIndex = 7)
        val controller = DeviceVolumeController(volumes, prefs())
        controller.restore()

        assertTrue(controller.ensureAudibleForSpeech())
        assertEquals(emptyList<Int>(), volumes.musicWrites())

        volumes.current[music] = 0
        assertTrue(controller.ensureAudibleForSpeech())
        assertEquals(7, volumes.current[music])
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
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }
}
