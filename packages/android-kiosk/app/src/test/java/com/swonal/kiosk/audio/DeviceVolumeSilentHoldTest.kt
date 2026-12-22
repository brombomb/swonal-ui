package com.swonal.kiosk.audio

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import com.swonal.kiosk.net.SwonalPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * Silent Mode's hold on [DeviceVolumeController]: the stream stays at 0 and the controls do nothing while held,
 * and the lifter's saved level, mute and last audible level come back untouched when it ends.
 */
class DeviceVolumeSilentHoldTest {

    /** STREAM_MUSIC 0..15 and STREAM_SYSTEM 0..7, recording every write. */
    private class FakeStreams(var music: Int = 9) : StreamVolumes {
        var system: Int = 0
        val musicWrites = mutableListOf<Int>()
        /** How many of the next music reads fail (Android refusing). */
        var failingReads = 0
        /** Android won't report the music range while true. */
        var rangeRefused = false
        override fun maxIndex(stream: Int): Int {
            if (stream != AudioManager.STREAM_MUSIC) return SYSTEM_MAX
            if (rangeRefused) throw IllegalStateException("refused")
            return MUSIC_MAX
        }
        override fun index(stream: Int): Int {
            if (stream != AudioManager.STREAM_MUSIC) return system
            if (failingReads > 0) {
                failingReads--
                throw IllegalStateException("refused")
            }
            return music
        }
        override fun setIndex(stream: Int, index: Int) {
            if (stream == AudioManager.STREAM_MUSIC) {
                music = index
                musicWrites += index
            } else {
                system = index
            }
        }
    }

    private val memory = InMemorySharedPreferences()
    private val prefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-silent-hold-test-").toFile(), memory))
    private val streams = FakeStreams()
    private val controller = DeviceVolumeController(streams, prefs).apply { restore() }

    @Test
    fun `the hold puts 0 on the stream and keeps the saved level and mute`() {
        controller.setLevel(12, persist = true)
        controller.setSilentHold(true)

        assertEquals(0, streams.music, "music held at 0")
        assertEquals(0, streams.system, "system clicks follow")
        val held = controller.state.value
        assertTrue(held.silentHold)
        assertEquals(12, held.savedIndex, "saved level kept")
        assertFalse(held.muted, "not muted by the hold")
        assertEquals(0, held.effectiveIndex)
        assertTrue(held.isSilent)
        assertEquals(12, prefs.deviceVolumeIndex, "nothing saved by the hold")
        assertFalse(prefs.deviceVolumeMuted)

        controller.setSilentHold(false)
        assertEquals(12, streams.music, "saved level back")
        assertFalse(controller.state.value.silentHold)
    }

    @Test
    fun `ending the hold on a muted Tonal keeps it muted`() {
        controller.toggleMute()
        controller.setSilentHold(true)
        controller.setSilentHold(false)
        assertEquals(0, streams.music, "still muted")
        assertTrue(controller.state.value.muted)
        assertEquals(9, controller.state.value.savedIndex)
        // And unmuting afterwards goes back to the level from before.
        controller.toggleMute()
        assertEquals(9, streams.music)
    }

    @Test
    fun `taps and the volume bars do nothing while held`() {
        controller.setSilentHold(true)
        streams.musicWrites.clear()

        controller.toggleMute()
        controller.setLevel(15, persist = false)
        controller.setLevel(15, persist = true)

        assertEquals(0, streams.music)
        assertTrue(streams.musicWrites.isEmpty(), "no writes")
        assertEquals(9, controller.state.value.savedIndex)
        assertFalse(controller.state.value.muted, "the held 0 didn't read as a mute or an unmute")
        assertEquals(9, prefs.deviceVolumeIndex)

        controller.setSilentHold(false)
        assertEquals(9, streams.music, "the level from before the hold")
    }

    @Test
    fun `a tap while held doesn't read the held 0 as an unmute`() {
        controller.toggleMute()
        controller.setSilentHold(true)
        controller.toggleMute()
        assertTrue(controller.state.value.muted, "still muted")
        assertTrue(prefs.deviceVolumeMuted)

        controller.setSilentHold(false)
        assertEquals(0, streams.music, "muted Tonal stays silent once the hold ends")
    }

    @Test
    fun `a volume key during the hold is undone`() {
        controller.setSilentHold(true)
        streams.music = 6 // the key changed the stream itself
        assertFalse(controller.adoptCurrentLevel(), "held: nothing adopted, so the press keeps its starting level")

        assertEquals(0, streams.music, "0 put back")
        assertEquals(9, controller.state.value.savedIndex, "the key's level not adopted")
        assertEquals(9, prefs.deviceVolumeIndex)
    }

    @Test
    fun `coach and agent stay silent while held`() {
        controller.setLevel(0, persist = true)
        controller.setSilentHold(true)

        assertFalse(controller.ensureAudibleForSpeech())
        assertEquals(0, streams.music)
        assertEquals(0, controller.state.value.savedIndex, "no 60% raise saved")
        assertNull(DeviceVolumePolicy.speechIndex(controller.state.value))
    }

    @Test
    fun `restore keeps the hold`() {
        controller.setSilentHold(true)
        streams.music = 11 // stock Tonal changed it while Swonal was away
        controller.restore()
        assertEquals(0, streams.music)
        assertTrue(controller.state.value.silentHold)
        assertEquals(9, controller.state.value.savedIndex)
    }

    @Test
    fun `a drag the hold interrupts keeps the level it reached`() {
        controller.setLevel(4, persist = false) // finger still down
        controller.setSilentHold(true) // the bar locks: its release never comes
        assertEquals(4, prefs.deviceVolumeIndex, "saved as a release would have")
        assertEquals(4, prefs.deviceVolumeLastAudibleIndex)

        // A later restore (back on screen) shows the same level as the controller does.
        controller.setSilentHold(false)
        controller.restore()
        assertEquals(4, streams.music)
    }

    @Test
    fun `a press that spans the hold never saves the hold's 0, even when the restore write is refused`() {
        val keys = VolumeKeyAdoption(controller)
        keys.beforeKey(pressStart = true) // the press starts at the saved 9
        controller.setSilentHold(true)
        keys.cancelPress() // the hold consumes the press's next event
        controller.setSilentHold(false)
        streams.music = 0 // Android refused the restore write
        keys.beforeKey(pressStart = false) // a repeat after the hold
        keys.afterKey(pressEnded = true)

        assertEquals(9, controller.state.value.savedIndex, "the hold's 0 not adopted")
        assertEquals(9, prefs.deviceVolumeIndex)
    }

    @Test
    fun `after the hold, a real key change from the refused 0 is still adopted`() {
        val keys = VolumeKeyAdoption(controller)
        keys.beforeKey(pressStart = true)
        controller.setSilentHold(true)
        keys.cancelPress()
        controller.setSilentHold(false)
        streams.music = 0 // Android refused the restore write
        keys.beforeKey(pressStart = false) // the next event records 0
        streams.music = 3 // the key raised the stream itself
        keys.afterKey(pressEnded = false)

        assertEquals(3, controller.state.value.savedIndex, "the lifter's own change is kept")
        assertEquals(3, prefs.deviceVolumeIndex)
    }

    /** A press that adopted 8, then Silent Mode on and off by touch with no key event in between. */
    private fun pressAcrossAHoldFlipWithARefusedRestore(): VolumeKeyAdoption {
        val keys = VolumeKeyAdoption(controller)
        keys.beforeKey(pressStart = true) // the press starts at the saved 9
        streams.music = 8 // the key lowered the stream itself
        keys.afterKey(pressEnded = false) // adopted: the press's level is now 8
        assertEquals(8, controller.state.value.savedIndex)
        controller.setSilentHold(true)
        controller.setSilentHold(false) // both by touch: no key event reaches the held branch
        streams.music = 0 // Android refused the restore write
        return keys
    }

    @Test
    fun `a key-up after a hold flip with no key event between never saves the hold's 0`() {
        val keys = pressAcrossAHoldFlipWithARefusedRestore()
        keys.beforeKey(pressStart = false) // the key-up
        keys.afterKey(pressEnded = true)

        assertEquals(8, controller.state.value.savedIndex, "the hold's 0 not adopted")
        assertEquals(8, prefs.deviceVolumeIndex)
    }

    @Test
    fun `after a hold flip with no key event between, a real key change from the refused 0 is still adopted`() {
        val keys = pressAcrossAHoldFlipWithARefusedRestore()
        keys.beforeKey(pressStart = false) // a repeat: starts over from the 0 it finds
        streams.music = 1 // the key raised the stream itself
        keys.afterKey(pressEnded = false)

        assertEquals(1, controller.state.value.savedIndex, "the lifter's own change is kept")
        assertEquals(1, prefs.deviceVolumeIndex)
    }

    @Test
    fun `a key event already posted when the hold flips adopts nothing, even with no key event before it runs`() {
        val keys = VolumeKeyAdoption(controller)
        keys.beforeKey(pressStart = true) // the press starts at the saved 9
        streams.music = 7 // the key's change lands...
        controller.setSilentHold(true) // ...then Silent Mode on and off by touch before the posted afterKey runs
        controller.setSilentHold(false)
        streams.music = 0 // Android refused the restore write
        keys.afterKey(pressEnded = false) // the posted afterKey, with no beforeKey since the flip

        assertEquals(9, controller.state.value.savedIndex, "neither the hold's 0 nor the key's 7 adopted across the flip")
        assertEquals(9, prefs.deviceVolumeIndex)
    }

    @Test
    fun `the hold epoch moves only when the hold changes`() {
        val start = controller.holdEpoch
        controller.setSilentHold(false) // already off
        assertEquals(start, controller.holdEpoch)
        controller.setSilentHold(true)
        assertEquals(start + 1, controller.holdEpoch)
        controller.setSilentHold(true) // already on
        assertEquals(start + 1, controller.holdEpoch)
        controller.setSilentHold(false)
        assertEquals(start + 2, controller.holdEpoch)
    }

    @Test
    fun `a key that left the held stream at 0 writes nothing`() {
        controller.setSilentHold(true)
        streams.musicWrites.clear()
        controller.adoptCurrentLevel() // key-up, or volume down at 0
        assertTrue(streams.musicWrites.isEmpty())
        assertEquals(9, prefs.deviceVolumeIndex)
    }

    @Test
    fun `speech while held puts back a 0 something raised`() {
        controller.setSilentHold(true)
        streams.music = 5 // raised behind the hold
        assertFalse(controller.ensureAudibleForSpeech())
        assertEquals(0, streams.music)
        assertEquals(9, controller.state.value.savedIndex)
    }

    @Test
    fun `a volume change broadcast while held puts 0 back once, and its own broadcast writes nothing`() {
        controller.setSilentHold(true)
        val writesBefore = memory.writes
        streams.music = 5 // a key in a window Swonal doesn't intercept
        streams.musicWrites.clear()

        controller.undoHeldVolumeChange(AudioManager.STREAM_MUSIC, 5)
        assertEquals(0, streams.music, "undone")
        assertEquals(listOf(0), streams.musicWrites)

        // The 0 just written sends a broadcast of its own: nothing more is written.
        controller.undoHeldVolumeChange(AudioManager.STREAM_MUSIC, 0)
        controller.undoHeldVolumeChange(NO_EXTRA, NO_EXTRA)
        assertEquals(listOf(0), streams.musicWrites, "no write loop")
        assertEquals(writesBefore, memory.writes, "nothing saved")
        assertEquals(9, controller.state.value.savedIndex)
    }

    @Test
    fun `a system volume raise alone is undone while held, without touching the music stream`() {
        controller.setSilentHold(true)
        assertEquals(0, streams.system, "the hold puts system clicks at 0 too")
        val writesBefore = memory.writes
        streams.system = 5 // another app, or a key Swonal didn't see, raised only STREAM_SYSTEM
        streams.musicWrites.clear()

        controller.undoHeldVolumeChange(AudioManager.STREAM_SYSTEM, 5)
        assertEquals(0, streams.system, "undone")
        assertTrue(streams.musicWrites.isEmpty(), "the music stream was already at 0: not written")
        controller.undoHeldVolumeChange(AudioManager.STREAM_SYSTEM, 0) // the undo's own broadcast
        assertEquals(0, streams.system)
        assertEquals(writesBefore, memory.writes, "nothing saved")
        assertEquals(9, controller.state.value.savedIndex)

        controller.setSilentHold(false)
        streams.system = 6
        controller.undoHeldVolumeChange(AudioManager.STREAM_SYSTEM, 6)
        assertEquals(6, streams.system, "left alone without the hold")
    }

    @Test
    fun `a refused reply puts back a 0 something raised while held, and never writes when the hold is off`() {
        controller.setSilentHold(true)
        val writesBefore = memory.writes
        streams.music = 7 // a write Android refused, or something that raised the stream
        streams.musicWrites.clear()

        controller.reapplySilentHold()
        assertEquals(0, streams.music, "the hold's 0 is back")
        controller.reapplySilentHold()
        assertEquals(listOf(0), streams.musicWrites, "written once, only while it drifted")
        assertEquals(writesBefore, memory.writes, "nothing saved")
        assertEquals(9, controller.state.value.savedIndex)

        controller.setSilentHold(false)
        streams.musicWrites.clear()
        controller.reapplySilentHold()
        assertEquals(9, streams.music, "never lowers (or raises) the stream without the hold")
        assertTrue(streams.musicWrites.isEmpty())
    }

    @Test
    fun `while held, only the safety cue moves to the alarm stream, even when the music level can't be read`() {
        val safety = SwonalSoundEngine.Cue.SAFETY_CUTOUT
        assertFalse(controller.cueNeedsAlarmStream(safety), "an audible Tonal plays it at the lifter's level")

        controller.setSilentHold(true)
        assertTrue(controller.cueNeedsAlarmStream(safety), "the hold's 0 on the stream")
        assertFalse(controller.cueNeedsAlarmStream(SwonalSoundEngine.Cue.REP_COMPLETE), "other cues stay silent")
        assertFalse(controller.cueNeedsAlarmStream(SwonalSoundEngine.Cue.TAP))

        // Android refused the hold's 0 and won't report the level now: the held state still decides.
        streams.music = 9
        streams.failingReads = 1
        assertTrue(controller.cueNeedsAlarmStream(safety), "held counts as silent when the level can't be read")

        // The safety cue raising the alarm stream sends a volume-changed broadcast of its own: no hold write.
        streams.music = 0
        streams.musicWrites.clear()
        controller.undoHeldVolumeChange(AudioManager.STREAM_ALARM, 4)
        assertTrue(streams.musicWrites.isEmpty(), "an alarm-stream raise isn't undone")

        controller.setSilentHold(false)
        streams.failingReads = 1
        assertFalse(controller.cueNeedsAlarmStream(safety), "released: back on the music stream")
    }

    @Test
    fun `a volume change broadcast does nothing when Silent Mode is off`() {
        val writesBefore = memory.writes
        streams.music = 5 // another app, or a key Swonal didn't see
        streams.musicWrites.clear()
        controller.undoHeldVolumeChange(AudioManager.STREAM_MUSIC, 5)
        assertEquals(5, streams.music, "left alone")
        assertTrue(streams.musicWrites.isEmpty())
        assertEquals(writesBefore, memory.writes, "not adopted or saved")
        assertEquals(9, controller.state.value.savedIndex)
    }

    @Test
    fun `speech is silenced while held`() {
        assertFalse(controller.speechSilenced)
        controller.setSilentHold(true)
        assertTrue(controller.speechSilenced)
        controller.setSilentHold(false)
        assertFalse(controller.speechSilenced)
    }

    @Test
    fun `before a level is known the hold still writes 0, silences speech, and a release brings the saved level`() {
        prefs.saveDeviceVolume(index = 11, lastAudibleIndex = 11, muted = false)
        val fresh = FakeStreams(music = 7).apply { rangeRefused = true }
        val early = DeviceVolumeController(fresh, prefs).apply { restore() } // range refused: level unknown
        early.setSilentHold(true)
        assertEquals(0, fresh.music, "held at 0 though no level is known")
        assertTrue(early.speechSilenced)

        fresh.music = 6 // something raised it
        assertFalse(early.ensureAudibleForSpeech(), "no speech while held")
        assertEquals(0, fresh.music, "and the 0 is put back")

        // A refused reply's re-apply works before a level is known too, and adopts or saves nothing.
        val writesBefore = memory.writes
        fresh.music = 5
        early.reapplySilentHold()
        assertEquals(0, fresh.music, "re-applied with no level known")
        assertEquals(writesBefore, memory.writes, "nothing saved")
        assertEquals(11, prefs.deviceVolumeIndex, "the saved level is untouched")

        fresh.rangeRefused = false
        early.setSilentHold(false)
        assertEquals(11, fresh.music, "the saved level, not the placeholder")
        assertEquals(11, early.state.value.savedIndex)
        assertFalse(early.speechSilenced)
    }

    @Test
    fun `a hold during a pending first run adopts the stream's level before writing 0`() {
        val firstRunPrefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-silent-first-run-").toFile()))
        val fresh = FakeStreams(music = 9).apply { failingReads = 1 }
        val first = DeviceVolumeController(fresh, firstRunPrefs).apply { restore() } // read refused: still pending
        first.setSilentHold(true)
        assertEquals(9, firstRunPrefs.deviceVolumeIndex, "the stream's level is adopted as the lifter's, not the hold's 0")
        assertEquals(0, fresh.music, "and the hold keeps the Tonal silent")
        first.restore() // back on screen: still held, the adopted level stays
        assertEquals(0, fresh.music)
        assertEquals(9, firstRunPrefs.deviceVolumeIndex)
        first.setSilentHold(false)
        assertEquals(9, fresh.music)
    }

    @Test
    fun `a restore drops an unsaved drag, so a later hold writes no preferences`() {
        controller.setLevel(4, persist = false)
        controller.restore() // back on screen: the saved 9 is put back, the drag is gone
        val writesBefore = memory.writes
        controller.setSilentHold(true)
        assertEquals(writesBefore, memory.writes, "the hold saved nothing")
        assertEquals(9, prefs.deviceVolumeIndex)
        controller.setSilentHold(false)
        assertEquals(9, streams.music)
    }

    @Test
    fun `setting the same hold twice writes nothing`() {
        controller.setSilentHold(true)
        streams.musicWrites.clear()
        controller.setSilentHold(true)
        assertTrue(streams.musicWrites.isEmpty())
    }

    /** In-memory preferences that count committed edits ([writes]). */
    private class InMemorySharedPreferences : SharedPreferences {
        var writes = 0
            private set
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
                writes++
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: File, prefs: SharedPreferences = InMemorySharedPreferences()): Context {
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        const val MUSIC_MAX = 15
        const val SYSTEM_MAX = 7
    }
}
