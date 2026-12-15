package com.swonal.kiosk.audio

/**
 * Keeps the safety-cutout cue audible when the DEVICE volume can't carry it.
 *
 * Every kiosk cue plays on `STREAM_MUSIC`, which the speaker-icon mute holds at 0. The safety cutout
 * alone then moves to the alarm stream (`AudioAttributes.USAGE_ALARM`, `STREAM_ALARM` on API 23),
 * which the mute doesn't touch. Every other cue, taps, music and the coach / agent voices stay silent.
 * While the music stream is audible the cue stays on it, so the lifter's level still sets its loudness.
 *
 * Pure rules, kept free of Android types so JVM tests cover them.
 */
internal object SafetyCuePolicy {
    /** The level a silent alarm stream is raised to before the safety cue plays on it (60%, like speech). */
    const val ALARM_FLOOR_FRACTION = DeviceVolumePolicy.SPEECH_FALLBACK_FRACTION

    /**
     * True when [cue] has to play on the alarm stream: it is the safety cutout and the music stream is
     * silent ([musicIndex] 0). A music level Android won't report falls back to [stateSilent] (the
     * controller's muted-or-0 state).
     */
    fun usesAlarm(cue: SwonalSoundEngine.Cue, musicIndex: Int?, stateSilent: Boolean): Boolean {
        if (cue != SwonalSoundEngine.Cue.SAFETY_CUTOUT) return false
        return if (musicIndex != null) musicIndex <= 0 else stateSilent
    }

    /**
     * The alarm stream index to set before the cue plays, or null to leave it alone: only a silent
     * alarm stream ([alarmIndex] 0) is raised, to [ALARM_FLOOR_FRACTION] of [alarmMax] (at least 1).
     */
    fun alarmRaiseIndex(alarmIndex: Int, alarmMax: Int): Int? {
        if (alarmMax <= 0 || alarmIndex > 0) return null
        return (alarmMax * ALARM_FLOOR_FRACTION).toInt().coerceIn(1, alarmMax)
    }
}
