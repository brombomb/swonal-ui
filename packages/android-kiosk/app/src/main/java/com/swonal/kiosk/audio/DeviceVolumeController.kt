package com.swonal.kiosk.audio

import android.media.AudioManager
import android.util.Log
import androidx.annotation.MainThread
import com.swonal.kiosk.net.SwonalPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Android stream volume access, behind an interface so [DeviceVolumeController] runs in JVM tests. */
interface StreamVolumes {
    fun maxIndex(stream: Int): Int
    fun index(stream: Int): Int

    /** Sets the stream's index with no flags (no system volume UI), as the volume bars always have. */
    fun setIndex(stream: Int, index: Int)
}

class AndroidStreamVolumes(private val audioManager: AudioManager) : StreamVolumes {
    override fun maxIndex(stream: Int): Int = audioManager.getStreamMaxVolume(stream)
    override fun index(stream: Int): Int = audioManager.getStreamVolume(stream)
    override fun setIndex(stream: Int, index: Int) = audioManager.setStreamVolume(stream, index, 0)
}

/**
 * The one owner of the Tonal's DEVICE volume (`STREAM_MUSIC`, which carries every kiosk sound: cues,
 * taps, music and voices), with `STREAM_SYSTEM` kept in step.
 *
 * It remembers the level the lifter chose and the speaker-icon mute in [SwonalPreferences] and puts
 * them back on [restore] (app start and every return to the kiosk screen), so a level changed by
 * anything else doesn't stick. Every stream call is guarded: Android can refuse one (for example a
 * `SecurityException` under Do Not Disturb); the choice is saved first, so the next [restore] retries.
 *
 * Main thread only: callers are UI listeners and lifecycle callbacks.
 */
@MainThread
class DeviceVolumeController(
    private val volumes: StreamVolumes,
    private val prefs: SwonalPreferences
) {
    // Placeholder until restore() reads the stream; SwonalApp calls restore() right after creating this.
    private val _state = MutableStateFlow(DeviceVolumeState(savedIndex = 0, maxIndex = 1, muted = false))
    val state: StateFlow<DeviceVolumeState> = _state.asStateFlow()

    /** The last level above 0, for unmuting a level of 0; [DeviceVolumePolicy.NONE] when there is none. */
    private var lastAudibleIndex: Int = DeviceVolumePolicy.NONE

    /**
     * Puts the saved level (or 0 while muted) back on the stream. The first run saves the stream's
     * current level instead, without changing the music stream (only `STREAM_SYSTEM` is brought in step).
     */
    fun restore() {
        val max = readMax()
        val saved = prefs.deviceVolumeIndex
        if (saved == DeviceVolumePolicy.NONE) {
            val current = readIndex()
            if (current == null) {
                // Nothing to adopt yet: keep the first run pending, the next restore() tries again.
                _state.value = _state.value.copy(maxIndex = max)
                return
            }
            val adopted = DeviceVolumePolicy.clampIndex(current, max)
            lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(DeviceVolumePolicy.NONE, adopted)
            val next = DeviceVolumeState(savedIndex = adopted, maxIndex = max, muted = false)
            persist(next)
            mirrorSystem(next.effectiveIndex, max)
            _state.value = next
            return
        }
        lastAudibleIndex = prefs.deviceVolumeLastAudibleIndex
        val next = DeviceVolumeState(
            savedIndex = DeviceVolumePolicy.clampIndex(saved, max),
            maxIndex = max,
            muted = prefs.deviceVolumeMuted
        )
        applyToStreams(next)
        _state.value = next
    }

    /**
     * A volume bar moved to [index]. Unmutes. [persist] is false while dragging (the stream follows
     * the finger) and true on release, so preferences are written once per drag; a change that isn't a
     * drag passes true.
     */
    fun setLevel(index: Int, persist: Boolean) {
        val current = _state.value
        val next = current.copy(savedIndex = DeviceVolumePolicy.clampIndex(index, current.maxIndex), muted = false)
        if (persist) {
            // Only the released level counts as the last audible one: a drag down to 0 passes every
            // low step on its way, and unmuting should go back to where the lifter started, not to 1.
            lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, next.savedIndex)
            persist(next)
        }
        applyToStreams(next)
        _state.value = next
    }

    /** The speaker icon: mute an audible Tonal, or unmute a silent one (see [DeviceVolumePolicy.toggled]). */
    fun toggleMute() {
        val next = DeviceVolumePolicy.toggled(_state.value, lastAudibleIndex)
        lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, next.savedIndex)
        persist(next)
        applyToStreams(next)
        _state.value = next
    }

    /**
     * A hardware volume key changed the stream itself: keep that level as the lifter's choice. A key
     * that left the stream where it was (key-up, volume down at 0) changes nothing, so it can't turn
     * a mute into a level of 0 that the coach would raise.
     */
    fun adoptCurrentLevel() {
        val current = readIndex() ?: return
        if (current == _state.value.effectiveIndex) return
        val max = readMax()
        val next = DeviceVolumeState(
            savedIndex = DeviceVolumePolicy.clampIndex(current, max),
            maxIndex = max,
            muted = false
        )
        lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, next.savedIndex)
        persist(next)
        mirrorSystem(next.effectiveIndex, max)
        _state.value = next
    }

    /**
     * Before the coach or agent speaks: makes the voice audible unless the lifter muted the Tonal.
     * Returns false while muted (the stream is held at 0, so the voice stays silent); otherwise raises a
     * level of 0 to [DeviceVolumePolicy.speechFallbackIndex] (saved, like a slider change), puts a level
     * that drifted back on the stream, and returns true.
     */
    fun ensureAudibleForSpeech(): Boolean {
        val current = _state.value
        val level = DeviceVolumePolicy.speechIndex(current)
        if (level == null) {
            // Muted: make sure nothing raised the stream behind the mute (only writes if it drifted).
            applyToStreams(current)
            return false
        }
        val next = current.copy(savedIndex = level)
        if (next != current) {
            lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, level)
            persist(next)
        }
        applyToStreams(next)
        _state.value = next
        return true
    }

    private fun persist(state: DeviceVolumeState) {
        prefs.saveDeviceVolume(
            index = state.savedIndex,
            lastAudibleIndex = lastAudibleIndex,
            muted = state.muted
        )
    }

    /** Writes the effective level to `STREAM_MUSIC` and `STREAM_SYSTEM`, each only when it differs. */
    private fun applyToStreams(state: DeviceVolumeState) {
        val target = state.effectiveIndex
        if (readIndex() != target) {
            runCatching { volumes.setIndex(AudioManager.STREAM_MUSIC, target) }
                .onFailure { warn("Couldn't set the device volume to $target", it) }
        }
        mirrorSystem(target, state.maxIndex)
    }

    /** Brings `STREAM_SYSTEM` in step with the music level, writing only when it differs. */
    private fun mirrorSystem(musicIndex: Int, musicMax: Int) {
        runCatching {
            val systemMax = volumes.maxIndex(AudioManager.STREAM_SYSTEM)
            val target = DeviceVolumePolicy.systemIndexFor(musicIndex, musicMax, systemMax)
            val current = runCatching { volumes.index(AudioManager.STREAM_SYSTEM) }.getOrNull()
            if (current != target) volumes.setIndex(AudioManager.STREAM_SYSTEM, target)
        }.onFailure { warn("Couldn't keep the system volume in step", it) }
    }

    private fun readMax(): Int =
        runCatching { DeviceVolumePolicy.safeMax(volumes.maxIndex(AudioManager.STREAM_MUSIC)) }
            .onFailure { warn("Couldn't read the device volume range", it) }
            .getOrElse { _state.value.maxIndex }

    private fun readIndex(): Int? =
        runCatching { volumes.index(AudioManager.STREAM_MUSIC) }
            .onFailure { warn("Couldn't read the device volume", it) }
            .getOrNull()

    // Guarded: android.util.Log isn't available in JVM unit tests, and a log line must never throw.
    private fun warn(message: String, error: Throwable) {
        runCatching { Log.w(TAG, "$message: ${error.javaClass.simpleName}") }
    }

    private companion object {
        const val TAG = "DeviceVolume"
    }
}
