package com.swonal.kiosk.audio

import kotlin.math.roundToInt

/**
 * The Tonal's DEVICE volume as Swonal keeps it: the level the lifter chose, the speaker-icon mute, and
 * Silent Mode's hold.
 *
 * [savedIndex] is an Android `STREAM_MUSIC` index (0..[maxIndex]), so a restore is exact, with no
 * percent rounding in between.
 */
data class DeviceVolumeState(
    /** The level the lifter chose, 0..[maxIndex]. Kept while muted, so unmuting can go back to it. */
    val savedIndex: Int,
    /** `STREAM_MUSIC`'s maximum index, at least 1. */
    val maxIndex: Int,
    /** The speaker icon's mute: the stream is held at 0 while it is on. */
    val muted: Boolean,
    /**
     * Silent Mode's hold (the active lifter, or a Work-In partner, has Silent Mode on): the stream is held
     * at 0 and the volume controls are locked. Never saved, and never changes [savedIndex] or [muted], so
     * releasing it brings back exactly what the lifter had.
     */
    val silentHold: Boolean = false
) {
    /** The index the stream should be at: 0 while muted or held silent, else [savedIndex]. */
    val effectiveIndex: Int
        get() = if (muted || silentHold) 0 else savedIndex

    /** [effectiveIndex] as the 0..100 percent the volume bar shows. */
    val effectivePercent: Int
        get() = DeviceVolumePolicy.percentForIndex(effectiveIndex, maxIndex)

    /** True when `STREAM_MUSIC` carries no sound: muted, held silent, or the level itself is 0. */
    val isSilent: Boolean
        get() = effectiveIndex == 0
}

/**
 * Pure DEVICE volume rules shared by the volume bars, the speaker icon and the coach / agent voices,
 * kept free of Android types so JVM tests cover them.
 */
internal object DeviceVolumePolicy {
    /** Persisted index meaning "nothing saved yet" (first run) or "no audible level yet". */
    const val NONE = -1

    /** The level the coach and agent raise an unmuted 0 to before speaking (their long-standing 60%). */
    const val SPEECH_FALLBACK_FRACTION = 0.6f

    /** Unmuting a level of 0 with no audible level ever saved lands here (half volume). */
    const val DEFAULT_UNMUTE_PERCENT = 50

    private const val PERCENT_MAX = 100

    /** A safe maximum index: Android reports at least 1 for STREAM_MUSIC, but never divide by 0. */
    fun safeMax(maxIndex: Int): Int = maxIndex.coerceAtLeast(1)

    fun clampIndex(index: Int, maxIndex: Int): Int = index.coerceIn(0, safeMax(maxIndex))

    /** The stream index for a volume bar position (0..100), rounded to the nearest step. */
    fun indexForPercent(percent: Int, maxIndex: Int): Int {
        val max = safeMax(maxIndex)
        val pct = percent.coerceIn(0, PERCENT_MAX)
        return ((pct / PERCENT_MAX.toFloat()) * max).roundToInt().coerceIn(0, max)
    }

    /** The volume bar position (0..100) for a stream index. */
    fun percentForIndex(index: Int, maxIndex: Int): Int {
        val max = safeMax(maxIndex)
        return ((clampIndex(index, max) / max.toFloat()) * PERCENT_MAX).roundToInt().coerceIn(0, PERCENT_MAX)
    }

    /**
     * The `STREAM_SYSTEM` index that keeps system clicks in step with the music level, so system UI
     * never blasts louder than the music the lifter chose.
     */
    fun systemIndexFor(musicIndex: Int, musicMax: Int, systemMax: Int): Int {
        val mMax = safeMax(musicMax)
        val sMax = safeMax(systemMax)
        return ((clampIndex(musicIndex, mMax) / mMax.toFloat()) * sMax).roundToInt().coerceIn(0, sMax)
    }

    /** The last audible level after the level became [index]: [index] when audible, else unchanged. */
    fun nextLastAudible(lastAudibleIndex: Int, index: Int): Int = if (index > 0) index else lastAudibleIndex

    /** The level an unmute of a 0 level goes to: the last audible level, else half volume (at least 1). */
    fun unmuteIndex(lastAudibleIndex: Int, maxIndex: Int): Int {
        val max = safeMax(maxIndex)
        if (lastAudibleIndex > 0) return lastAudibleIndex.coerceAtMost(max)
        return indexForPercent(DEFAULT_UNMUTE_PERCENT, max).coerceAtLeast(1)
    }

    /**
     * The speaker icon tap: an audible Tonal mutes (the level is kept); a silent one (muted, or a level
     * of 0) unmutes, and a level of 0 goes back to [unmuteIndex].
     */
    fun toggled(state: DeviceVolumeState, lastAudibleIndex: Int): DeviceVolumeState =
        if (state.effectiveIndex > 0) {
            state.copy(muted = true)
        } else {
            val level = if (state.savedIndex > 0) state.savedIndex else unmuteIndex(lastAudibleIndex, state.maxIndex)
            state.copy(savedIndex = level, muted = false)
        }

    /**
     * Sets an explicit mute state (e.g. from Companion): muting keeps [DeviceVolumeState.savedIndex],
     * unmuting restores [DeviceVolumeState.savedIndex] or [unmuteIndex] when the saved level is 0.
     */
    fun setMuted(state: DeviceVolumeState, muted: Boolean, lastAudibleIndex: Int): DeviceVolumeState =
        if (muted) {
            if (state.muted) state else state.copy(muted = true)
        } else {
            val level = if (state.savedIndex > 0) state.savedIndex else unmuteIndex(lastAudibleIndex, state.maxIndex)
            state.copy(savedIndex = level, muted = false)
        }

    /** The coach / agent fallback for an unmuted level of 0: 60% of the maximum, at least 1. */
    fun speechFallbackIndex(maxIndex: Int): Int {
        val max = safeMax(maxIndex)
        return (max * SPEECH_FALLBACK_FRACTION).toInt().coerceIn(1, max)
    }

    /**
     * The level the coach or agent may speak at, or null to stay silent: muted or held silent stays
     * silent, an unmuted 0 rises to [speechFallbackIndex], anything else is kept.
     */
    fun speechIndex(state: DeviceVolumeState): Int? = when {
        state.muted || state.silentHold -> null
        state.savedIndex == 0 -> speechFallbackIndex(state.maxIndex)
        else -> state.savedIndex
    }
}
