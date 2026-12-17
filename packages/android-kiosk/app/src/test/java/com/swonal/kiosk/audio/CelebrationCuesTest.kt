package com.swonal.kiosk.audio

import com.swonal.kiosk.audio.SwonalSoundEngine.Cue
import com.swonal.kiosk.audio.SwonalSoundEngine.ToneSpec
import com.swonal.kiosk.audio.SwonalSoundEngine.Wave
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The kiosk's celebration sounds (PR fanfare, award twinkle and ding) as approved in the sound mockups,
 * the cache version that makes them replace the old WAVs, and which streams the step-aside may stop.
 */
class CelebrationCuesTest {

    private val engineSource =
        File("src/main/java/com/swonal/kiosk/audio/SwonalSoundEngine.kt").readText().replace("\r\n", "\n")

    /** [Hz, seconds, wave, peak, delay] as the mockups list them. */
    private fun tone(hz: Double, sec: Double, wave: Wave, peak: Double, delay: Double) = ToneSpec(hz, sec, wave, peak, delay)

    private fun bell(hz: Double, delay: Double, sec: Double, peak: Double) =
        listOf(tone(hz, sec, Wave.SINE, peak, delay), tone(hz * 2.76, sec * 0.35, Wave.SINE, peak * 0.35, delay))

    private fun assertTones(expected: List<ToneSpec>, actual: List<ToneSpec>) {
        assertEquals(expected.size, actual.size, "tone count")
        expected.zip(actual).forEachIndexed { i, (e, a) ->
            assertEquals(e.wave, a.wave, "tone $i wave")
            assertEquals(e.freqHz, a.freqHz, 0.01, "tone $i Hz")
            assertEquals(e.durationSec, a.durationSec, 1e-9, "tone $i duration")
            assertEquals(e.gainPeak, a.gainPeak, 1e-9, "tone $i peak")
            assertEquals(e.delaySec, a.delaySec, 1e-9, "tone $i delay")
        }
    }

    @Test
    fun `the PR fanfare is the mockup's pickup, chord and bells`() {
        val expected = listOf(
            tone(392.0, .11, Wave.TRIANGLE, .36, 0.0), tone(523.25, .11, Wave.TRIANGLE, .38, .09),
            tone(659.25, .11, Wave.TRIANGLE, .40, .18), tone(523.25, .85, Wave.TRIANGLE, .24, .30),
            tone(659.25, .85, Wave.TRIANGLE, .20, .30), tone(783.99, .90, Wave.TRIANGLE, .20, .30),
            tone(1046.5, .95, Wave.SINE, .30, .30), tone(1049.64, .95, Wave.SINE, .12, .30)
        ) + bell(1567.98, .44, .45, .10) + bell(2093.0, .56, .50, .08)
        assertTones(expected, SwonalSoundEngine.PR_FANFARE)
    }

    @Test
    fun `the big award twinkle and the small award ding are the mockup's bells`() {
        val twinkle = bell(783.99, 0.0, .30, .34) + bell(1046.5, .07, .32, .34) + bell(1318.51, .14, .34, .34) +
            bell(1567.98, .21, .70, .36) + listOf(tone(783.99, .70, Wave.TRIANGLE, .16, .21), tone(523.25, .70, Wave.TRIANGLE, .14, .21))
        assertTones(twinkle, SwonalSoundEngine.AWARD_TWINKLE)
        assertTones(bell(1046.5, 0.0, .28, .32) + bell(1567.98, .08, .50, .34), SwonalSoundEngine.AWARD_DING)
    }

    @Test
    fun `the engine plays those tones for the PR and award cues`() {
        assertTrue(engineSource.contains("Cue.PERSONAL_RECORD to PR_FANFARE,"))
        assertTrue(engineSource.contains("Cue.AWARD_BIG to AWARD_TWINKLE,"))
        assertTrue(engineSource.contains("Cue.AWARD_SMALL to AWARD_DING,"))
    }

    @Test
    fun `changed tones bump the cache version, and older versions' WAVs are deleted`() {
        assertEquals("v4", SwonalSoundEngine.CACHE_VERSION)
        assertTrue(SwonalSoundEngine.isStaleCacheDir("swonal_chimes"))
        assertTrue(SwonalSoundEngine.isStaleCacheDir("swonal_chimes_v3"))
        assertTrue(SwonalSoundEngine.isStaleCacheDir("swonal_chimes_v2"))
        assertFalse(SwonalSoundEngine.isStaleCacheDir("swonal_chimes_v4"))
        assertFalse(SwonalSoundEngine.isStaleCacheDir("image_cache"))
        assertFalse(SwonalSoundEngine.isStaleCacheDir("swonal_updates"))
        // The engine deletes exactly those at start-up.
        val init = engineSource.substringAfter("private fun initializeSamples() {").substringBefore("val specs = mapOf(")
        assertTrue(init.contains("appContext.cacheDir.listFiles()?.forEach { if (isStaleCacheDir(it.name)) it.deleteRecursively() }"), init)
    }

    @Test
    fun `the step-aside stops only celebration cues, never safety, weight, rep, countdown or set-complete cues`() {
        assertEquals(setOf(Cue.PERSONAL_RECORD, Cue.AWARD_BIG, Cue.AWARD_SMALL), SwonalSoundEngine.CELEBRATION_CUES)
        assertEquals(setOf(Cue.AWARD_BIG, Cue.AWARD_SMALL), SwonalSoundEngine.AWARD_CUES)
        // The award cues play on the music stream: muted (and silent with it) like every cue but the cutout.
        assertEquals(setOf(Cue.SAFETY_CUTOUT), SwonalSoundEngine.ALARM_CUES)
        val stop = engineSource.substringAfter("fun stopCelebrationCues()").substringBefore("\n    }\n")
        assertTrue(stop.contains("celebrationStreams.drain { stream -> runCatching { soundPool.stop(stream) } }"), stop)
        assertFalse(stop.contains("alarmPool"), "the alarm pool (safety cutout) is never stopped")
        assertFalse(Regex("autoPause|stop\\(id|soundPool\\.release").containsMatchIn(stop), stop)
        // Only celebration cues' streams are recorded.
        val play = engineSource.substringAfter("    fun play(cue: Cue) {").substringBefore("\n    }\n")
        assertTrue(play.contains("if (stream != 0 && cue in CELEBRATION_CUES) celebrationStreams.add(stream)"), play)
    }

    @Test
    fun `a tap, lift or lock stops every celebration stream, even the same cue started twice`() {
        val streams = CelebrationStreams()
        // Two PR sets logged close together: the first fanfare is still playing when the second starts.
        streams.add(11)
        streams.add(12)
        val stopped = mutableListOf<Int>()
        streams.drain { stopped += it }
        assertEquals(listOf(11, 12), stopped)
        // Drained: a second stop has nothing left to stop.
        stopped.clear()
        streams.drain { stopped += it }
        assertEquals(emptyList<Int>(), stopped)
        // Bounded: only the newest MAX are kept (older ones have long ended).
        val max = CelebrationStreams.MAX
        repeat(max + 3) { streams.add(100 + it) }
        streams.drain { stopped += it }
        assertEquals((103 until 100 + max + 3).toList(), stopped)
    }

    @Test
    fun `the engine's KDoc says the celebration cues differ from the web on purpose`() {
        assertTrue(engineSource.contains("except the celebration cues ([CELEBRATION_CUES]), which are kiosk-only on purpose"))
    }
}
