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
 * taps, music and voices), with `STREAM_SYSTEM` kept in step. It also raises a silent `STREAM_ALARM`
 * before the safety cue plays there while the Tonal is silent ([ensureAlarmAudible]).
 *
 * It remembers the level the lifter chose and the speaker-icon mute in [SwonalPreferences] and puts
 * them back on [restore] (app start and every return to the kiosk screen), so a level changed by
 * anything else doesn't stick. Every stream call is guarded: Android can refuse one (for example a
 * `SecurityException` under Do Not Disturb); the choice is saved first, so the next [restore] retries.
 *
 * While Silent Mode is on ([setSilentHold]) the stream is held at 0 and the volume controls do nothing;
 * the saved level and mute are kept for when it ends.
 *
 * Main thread only: callers are UI listeners, lifecycle callbacks, and the app's main-thread Silent Mode
 * collector ([followSilentMode]) and volume-change receiver ([undoVolumeRaisesWhileHeld]).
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
     * True while a drag's level is on the stream but not saved yet (see [setLevel]). Silent Mode can lock
     * the bar mid-drag, and the bar then never reports the finger lifting: [setSilentHold] saves it instead.
     */
    private var levelUnsaved = false

    /**
     * True once [state] holds a real level, restored from preferences or adopted from the stream.
     * Until then [state] is a placeholder, and its 0 is not a level anyone chose. It gates only the
     * public actions ([setLevel], [toggleMute], [ensureAudibleForSpeech]), never the stream writes
     * themselves, so a caller can still force the stream to 0 before a level is known (Silent Mode does).
     */
    private var known = false

    /**
     * True while the coach and agent must not be heard (the Tonal is muted, or Silent Mode holds it silent).
     * Playback owners check it before playing a reply by any route, so a stream that something raised
     * behind the mute still plays nothing. While no real level is known yet, the hold or the saved mute
     * decides.
     */
    val speechSilenced: Boolean
        get() = if (known) {
            DeviceVolumePolicy.speechIndex(_state.value) == null
        } else {
            _state.value.silentHold || prefs.deviceVolumeMuted
        }

    /**
     * Puts the saved level (or 0 while muted or held silent) back on the stream. The first run saves the
     * stream's current level instead, without changing the music stream (only `STREAM_SYSTEM` is brought in
     * step), unless Silent Mode holds it at 0. When Android won't report the volume range (or the first
     * run's level), nothing is saved or changed and the next call tries again.
     */
    fun restore() {
        val max = readMaxOrNull() ?: return
        val saved = prefs.deviceVolumeIndex
        // Silent Mode's hold is not saved: it stays as the last setSilentHold() left it.
        val hold = _state.value.silentHold
        if (saved == DeviceVolumePolicy.NONE) {
            // Nothing to adopt yet when the level can't be read: keep the first run pending.
            val current = readIndex() ?: return
            val adopted = DeviceVolumePolicy.clampIndex(current, max)
            lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(DeviceVolumePolicy.NONE, adopted)
            val next = DeviceVolumeState(savedIndex = adopted, maxIndex = max, muted = false, silentHold = hold)
            persist(next)
            // Adopting leaves the stream as it is, unless Silent Mode holds it at 0.
            if (hold) applyToStreams(next) else mirrorSystem(next.effectiveIndex, max)
            publish(next)
            return
        }
        lastAudibleIndex = prefs.deviceVolumeLastAudibleIndex
        levelUnsaved = false
        val next = DeviceVolumeState(
            savedIndex = DeviceVolumePolicy.clampIndex(saved, max),
            maxIndex = max,
            muted = prefs.deviceVolumeMuted,
            silentHold = hold
        )
        applyToStreams(next)
        publish(next)
    }

    /**
     * A volume bar moved to [index]. Unmutes. [persist] is false while dragging (the stream follows
     * the finger) and true on release, so preferences are written once per drag; a change that isn't a
     * drag passes true. Ignored while Silent Mode holds the Tonal silent (the bars are locked then), and
     * while the level is still unknown (Android won't report the range), so nothing scaled against a
     * guessed range is saved: callers scale [index] against [state]'s range, so the call that first makes
     * the range known is dropped too, and the bars re-render with the real range.
     */
    fun setLevel(index: Int, persist: Boolean) {
        if (_state.value.silentHold) return
        val wasKnown = known
        if (!ensureKnown() || !wasKnown) return
        val current = _state.value
        val next = current.copy(savedIndex = DeviceVolumePolicy.clampIndex(index, current.maxIndex), muted = false)
        if (persist) {
            // Only the released level counts as the last audible one: a drag down to 0 passes every
            // low step on its way, and unmuting should go back to where the lifter started, not to 1.
            lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, next.savedIndex)
            persist(next)
        } else {
            levelUnsaved = true
        }
        applyToStreams(next)
        publish(next)
    }

    /**
     * The speaker icon: mute an audible Tonal, or unmute a silent one (see [DeviceVolumePolicy.toggled]).
     * Ignored while Silent Mode holds the Tonal silent (the held 0 must not read as "unmute"), and while
     * the level is still unknown, like [setLevel].
     */
    fun toggleMute() {
        if (_state.value.silentHold) return
        if (!ensureKnown()) return
        val next = DeviceVolumePolicy.toggled(_state.value, lastAudibleIndex)
        lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, next.savedIndex)
        persist(next)
        applyToStreams(next)
        publish(next)
    }

    /**
     * Explicitly mutes or unmutes the Tonal's DEVICE volume (e.g. from Companion's `/api/audio/kiosk-mute`).
     * Respects Silent Mode's hold: while held silent, returns false without modifying saved volume or mute.
     */
    fun setMuted(muted: Boolean): Boolean {
        if (_state.value.silentHold) return false
        if (!ensureKnown()) return false
        val next = DeviceVolumePolicy.setMuted(_state.value, muted, lastAudibleIndex)
        lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, next.savedIndex)
        persist(next)
        applyToStreams(next)
        publish(next)
        return true
    }

    /**
     * A hardware volume key changed the stream itself: keep that level as the lifter's choice. Call it
     * only for a key that changed the stream ([VolumeKeyAdoption] decides). A stream already at the
     * effective level changes nothing, so it can't turn a mute into a level of 0 that the coach would
     * raise. While Silent Mode holds the Tonal silent, the key's change is undone instead: 0 goes back on
     * the stream, even before a level is known, and nothing is saved.
     *
     * Returns false when Android refused a read, so nothing was saved and the caller may try again;
     * true once the stream's level is the saved one. While held it returns false: nothing is adopted (the
     * hold's 0 is put back), and a press that spans the hold starts over from the level it finds once the
     * hold ends ([holdEpoch]), so a change it makes after that is still adopted.
     */
    fun adoptCurrentLevel(): Boolean {
        if (_state.value.silentHold) {
            applyToStreams(_state.value)
            return false
        }
        val current = readIndex() ?: return false
        if (known && current == _state.value.effectiveIndex) return true
        val max = readMaxOrNull() ?: return false
        // restore() never got far enough to load the saved last audible level: load it now, so
        // adopting a key press doesn't overwrite it with nothing.
        if (!known && prefs.deviceVolumeIndex != DeviceVolumePolicy.NONE) {
            lastAudibleIndex = prefs.deviceVolumeLastAudibleIndex
        }
        val next = DeviceVolumeState(
            savedIndex = DeviceVolumePolicy.clampIndex(current, max),
            maxIndex = max,
            muted = false
        )
        lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, next.savedIndex)
        persist(next)
        mirrorSystem(next.effectiveIndex, max)
        publish(next)
        return true
    }

    /**
     * Before the coach or agent speaks: makes the voice audible unless the lifter muted the Tonal or
     * Silent Mode holds it silent. Returns false then (the stream is held at 0, and the caller must not
     * play the reply); otherwise raises a level of 0 to [DeviceVolumePolicy.speechFallbackIndex] (saved,
     * like a slider change), puts a level that drifted back on the stream, and returns true.
     *
     * While no real level is known yet (Android won't report the volume), it changes and saves
     * nothing, except that Silent Mode's hold still puts its 0 back: a placeholder 0 is not a level the
     * lifter chose. It then returns false only when held or when the saved choice is muted.
     */
    fun ensureAudibleForSpeech(): Boolean {
        if (!ensureKnown()) {
            // Silent Mode's hold still puts its 0 back: the stream writes don't need a known level.
            if (_state.value.silentHold) applyToStreams(_state.value)
            return !speechSilenced
        }
        val current = _state.value
        val level = DeviceVolumePolicy.speechIndex(current)
        if (level == null) {
            // Muted or held silent: make sure nothing raised the stream behind it (only writes if it drifted).
            applyToStreams(current)
            return false
        }
        val next = current.copy(savedIndex = level)
        if (next != current) {
            lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, level)
            persist(next)
        }
        applyToStreams(next)
        publish(next)
        return true
    }

    /**
     * Counts the times [setSilentHold] changed the hold. [VolumeKeyAdoption] keeps it with a press's starting
     * level, so a press that spans a hold change (even with no key event while held) starts over from the
     * level it finds instead of adopting the hold's 0. Main thread only, like the rest of the controller.
     */
    var holdEpoch: Int = 0
        private set

    /**
     * Silent Mode on ([hold] true) holds the stream at 0, even before a level is known; off puts back the
     * saved level (or 0 while muted). Never changes the saved level, the mute or the last audible level.
     * It saves in two cases only: a drag the hold interrupted (see [levelUnsaved]) keeps the level that drag
     * reached, and while no level is known yet it runs [restore], which on a first run saves the stream's
     * current level as the lifter's (before the hold's 0 goes on the stream).
     */
    fun setSilentHold(hold: Boolean) {
        val current = _state.value
        if (current.silentHold == hold) return
        holdEpoch++
        if (hold && levelUnsaved) {
            // A drag was under way: keep the level it reached, as its release would have.
            lastAudibleIndex = DeviceVolumePolicy.nextLastAudible(lastAudibleIndex, current.savedIndex)
            persist(current)
        }
        val next = current.copy(silentHold = hold)
        // Not publish(): the hold doesn't make a placeholder level real.
        _state.value = next
        if (known) {
            applyToStreams(next)
            return
        }
        // No level known yet: try to get one first, so a first run adopts the stream's level before the hold's
        // 0 replaces it (restore() carries the hold), and a release puts the saved level back rather than the
        // placeholder. If Android still won't report it, the hold writes its 0 anyway and a release leaves
        // the stream at that 0 for the next restore() (on a first run, that restore then adopts the 0).
        restore()
        if (hold && !known) applyToStreams(_state.value)
    }

    /**
     * Puts Silent Mode's 0 back on the stream if something raised it (writes only when it drifted); does
     * nothing while the hold is off. The coach's and agent's mute / Silent Mode refusals, which return
     * before [ensureAudibleForSpeech], call it, so those refusals re-enforce the hold as a speech check
     * would, and so does the volume-changed receiver ([undoHeldVolumeChange]). Never raises the volume,
     * and never saves or adopts a level.
     */
    fun reapplySilentHold() {
        val current = _state.value
        if (current.silentHold) applyToStreams(current)
    }

    /** The `STREAM_MUSIC` index right now, or null when Android won't report it. */
    fun currentStreamIndex(): Int? = readIndex()

    /**
     * True when [cue] must play on the alarm stream because the music stream can't carry it (see
     * [SafetyCuePolicy]). Reads the stream itself, so anything that holds it at 0 (the speaker-icon
     * mute, a level of 0, or Silent Mode's hold) counts; when Android won't report it,
     * [state]'s muted-or-0 decides.
     */
    fun cueNeedsAlarmStream(cue: SwonalSoundEngine.Cue): Boolean =
        cue == SwonalSoundEngine.Cue.SAFETY_CUTOUT &&
            SafetyCuePolicy.usesAlarm(cue, readIndex(), _state.value.isSilent)

    /**
     * Before the safety cue plays on the alarm stream: raises a silent `STREAM_ALARM` to
     * [SafetyCuePolicy.ALARM_FLOOR_FRACTION] so the cue is heard; an audible one is left alone. Nothing
     * is saved in Swonal's preferences and it is never lowered back, so Android keeps the raised alarm
     * level. Guarded like every stream call, so a refused write can't crash the cue. Do Not Disturb's
     * "Total silence" blocks alarm sound on Android 6 whatever the level is.
     */
    fun ensureAlarmAudible() {
        runCatching {
            val max = volumes.maxIndex(AudioManager.STREAM_ALARM)
            val raise = SafetyCuePolicy.alarmRaiseIndex(volumes.index(AudioManager.STREAM_ALARM), max)
            if (raise != null) volumes.setIndex(AudioManager.STREAM_ALARM, raise)
        }.onFailure { warn("Couldn't make the alarm stream audible", it) }
    }

    /** Retries [restore] while the level is still unknown; true once a real level is known. */
    private fun ensureKnown(): Boolean {
        if (!known) restore()
        return known
    }

    private fun publish(next: DeviceVolumeState) {
        known = true
        _state.value = next
    }

    private fun persist(state: DeviceVolumeState) {
        levelUnsaved = false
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

    /** `STREAM_MUSIC`'s maximum, or null when Android won't report a usable one (read refused, or 0). */
    private fun readMaxOrNull(): Int? {
        val max = runCatching { volumes.maxIndex(AudioManager.STREAM_MUSIC) }
            .onFailure { warn("Couldn't read the device volume range", it) }
            .getOrNull()
        return max?.takeIf { it > 0 }
    }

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
