package com.swonal.kiosk.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Zero-latency native SoundPool audio cues matching `packages/server-app/src/client/src/utils/soundEngine.ts`.
 * Synthesizes waveform PCM WAVs off the Main thread with atomic writes and load-completion tracking.
 */
class SwonalSoundEngine(context: Context) {
    private enum class Wave { SINE, TRIANGLE, SAWTOOTH }

    private data class ToneSpec(
        val freqHz: Double,
        val durationSec: Double,
        val wave: Wave,
        val gainPeak: Double,
        val delaySec: Double
    )

    private val appContext = context.applicationContext
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(6)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()

    /**
     * A second, alarm-usage pool (`STREAM_ALARM` on API 23) holding only [ALARM_CUES], for when the
     * music stream is held silent (see [SafetyCuePolicy]). Its own sample ids and readiness: a SoundPool's
     * ids mean nothing in another pool.
     */
    private val alarmPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(1)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()

    private val soundIds = ConcurrentHashMap<Cue, Int>()
    private val readySampleIds: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val alarmSoundIds = ConcurrentHashMap<Cue, Int>()
    private val readyAlarmSampleIds: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())

    @Volatile
    var muted: Boolean = false

    @Volatile
    private var released: Boolean = false

    private val poolLock = Any()

    enum class Cue {
        WEIGHT_ENGAGE,
        WEIGHT_DISENGAGE,
        REP_COMPLETE,
        /** A routine set's last reps before the final one (see RepCuePolicy): a higher rep beep. */
        REP_CLOSING_IN,
        /**
         * The rep that reaches a routine set's target: a quick rising double beep. Not the
         * set-complete chime, which plays when the set is logged (reps past the target still count).
         */
        REP_TARGET_REACHED,
        COUNTDOWN_TICK,
        COUNTDOWN_FINAL,
        SET_COMPLETE,
        PERSONAL_RECORD,
        SAFETY_CUTOUT,
        ARM_ALIGNED,
        TAP
    }

    init {
        soundPool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) {
                readySampleIds.add(sampleId)
            }
        }
        alarmPool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) {
                readyAlarmSampleIds.add(sampleId)
            }
        }
        initScope.launch { initializeSamples() }
    }

    private fun initializeSamples() {
        val dir = File(appContext.cacheDir, "swonal_chimes_$CACHE_VERSION")
        runCatching { dir.mkdirs() }
        // Clean up any legacy unversioned directory
        runCatching { File(appContext.cacheDir, "swonal_chimes").deleteRecursively() }

        val specs = mapOf(
            Cue.WEIGHT_ENGAGE to listOf(
                ToneSpec(523.25, 0.14, Wave.TRIANGLE, 0.65, 0.00),
                ToneSpec(659.25, 0.20, Wave.TRIANGLE, 0.78, 0.08)
            ),
            Cue.WEIGHT_DISENGAGE to listOf(
                ToneSpec(440.00, 0.14, Wave.SINE, 0.60, 0.00),
                ToneSpec(329.63, 0.18, Wave.SINE, 0.60, 0.07)
            ),
            Cue.REP_COMPLETE to listOf(
                ToneSpec(880.00, 0.10, Wave.SINE, 0.55, 0.00)
            ),
            Cue.REP_CLOSING_IN to listOf(
                ToneSpec(1174.66, 0.10, Wave.SINE, 0.60, 0.00)
            ),
            Cue.REP_TARGET_REACHED to listOf(
                ToneSpec(1174.66, 0.08, Wave.SINE, 0.60, 0.00),
                ToneSpec(1567.98, 0.14, Wave.SINE, 0.65, 0.08)
            ),
            Cue.COUNTDOWN_TICK to listOf(
                ToneSpec(660.00, 0.10, Wave.SINE, 0.60, 0.00)
            ),
            Cue.COUNTDOWN_FINAL to listOf(
                ToneSpec(1046.50, 0.30, Wave.SINE, 0.75, 0.00)
            ),
            Cue.SET_COMPLETE to listOf(
                ToneSpec(523.25, 0.14, Wave.TRIANGLE, 0.65, 0.00),
                ToneSpec(659.25, 0.14, Wave.TRIANGLE, 0.70, 0.09),
                ToneSpec(783.99, 0.28, Wave.TRIANGLE, 0.80, 0.18)
            ),
            Cue.PERSONAL_RECORD to listOf(
                ToneSpec(523.25, 0.14, Wave.TRIANGLE, 0.70, 0.00),
                ToneSpec(659.25, 0.14, Wave.TRIANGLE, 0.75, 0.10),
                ToneSpec(783.99, 0.14, Wave.TRIANGLE, 0.80, 0.20),
                ToneSpec(1046.50, 0.42, Wave.TRIANGLE, 0.88, 0.30)
            ),
            Cue.SAFETY_CUTOUT to listOf(
                ToneSpec(310.00, 0.20, Wave.SAWTOOTH, 0.75, 0.00),
                ToneSpec(230.00, 0.32, Wave.SAWTOOTH, 0.85, 0.22)
            ),
            Cue.ARM_ALIGNED to listOf(
                ToneSpec(659.25, 0.10, Wave.TRIANGLE, 0.55, 0.00),
                ToneSpec(880.00, 0.16, Wave.TRIANGLE, 0.65, 0.07)
            ),
            Cue.TAP to listOf(
                ToneSpec(1200.00, 0.018, Wave.SINE, 0.20, 0.00)
            )
        )

        specs.forEach { (cue, tones) ->
            if (released) return
            runCatching {
                val file = File(dir, "${cue.name.lowercase()}.wav")
                if (!file.exists() || file.length() <= 44L) {
                    val tmp = File(dir, "${cue.name.lowercase()}.wav.tmp")
                    writeWavFile(tmp, renderPcm(tones))
                    if (!tmp.renameTo(file)) {
                        tmp.copyTo(file, overwrite = true)
                        tmp.delete()
                    }
                }
                val id = synchronized(poolLock) {
                    if (released) return
                    soundPool.load(file.absolutePath, 1)
                }
                if (id > 0) soundIds[cue] = id
                if (cue in ALARM_CUES) {
                    val alarmId = synchronized(poolLock) {
                        if (released) return
                        alarmPool.load(file.absolutePath, 1)
                    }
                    if (alarmId > 0) alarmSoundIds[cue] = alarmId
                }
            }
        }
    }

    fun play(cue: Cue) {
        if (muted || released) return
        val id = soundIds[cue] ?: return
        if (!readySampleIds.contains(id)) return
        synchronized(poolLock) {
            if (released) return
            runCatching { soundPool.play(id, 1f, 1f, 1, 0, 1f) }
        }
    }

    /**
     * Plays [cue] on the alarm stream instead of the music stream, for the safety cutout while the
     * music stream is held silent ([SafetyCuePolicy]). Only [ALARM_CUES] are loaded there; any other cue
     * plays nothing. The Sound Mute ([muted]) still silences it, as it always has.
     */
    fun playOnAlarm(cue: Cue) {
        if (muted || released) return
        val id = alarmSoundIds[cue] ?: return
        if (!readyAlarmSampleIds.contains(id)) return
        synchronized(poolLock) {
            if (released) return
            runCatching { alarmPool.play(id, 1f, 1f, 1, 0, 1f) }
        }
    }

    /**
     * Subtle, tactile click feedback scaled gently through USAGE_MEDIA so it
     * naturally tracks the device hardware volume rather than deafening the user.
     */
    fun playTap() {
        if (muted || released) return
        val id = soundIds[Cue.TAP] ?: return
        if (!readySampleIds.contains(id)) return
        synchronized(poolLock) {
            if (released) return
            runCatching { soundPool.play(id, 0.20f, 0.20f, 1, 0, 1f) }
        }
    }

    fun release() {
        initScope.cancel()
        synchronized(poolLock) {
            if (released) return
            released = true
            readySampleIds.clear()
            soundIds.clear()
            readyAlarmSampleIds.clear()
            alarmSoundIds.clear()
            runCatching { soundPool.release() }
            runCatching { alarmPool.release() }
        }
    }

    private fun renderPcm(tones: List<ToneSpec>): ShortArray {
        val sampleRate = 22050
        val totalSec = tones.maxOf { it.delaySec + it.durationSec } + 0.03
        val numSamples = (totalSec * sampleRate).toInt().coerceAtLeast(1)
        val mix = DoubleArray(numSamples)

        for (tone in tones) {
            val startIdx = (tone.delaySec * sampleRate).toInt()
            val len = (tone.durationSec * sampleRate).toInt().coerceAtLeast(1)
            val attackLen = max(1, (0.015 * sampleRate).toInt())
            val decayLen = max(1, len - attackLen)
            val lnAttackRatio = ln(tone.gainPeak / 0.001)
            val lnDecayRatio = ln(0.001 / tone.gainPeak)

            for (i in 0 until len) {
                val idx = startIdx + i
                if (idx >= numSamples) break
                val t = i.toDouble() / sampleRate
                val phase = (t * tone.freqHz) % 1.0
                val sample = when (tone.wave) {
                    Wave.SINE -> sin(2.0 * PI * phase)
                    Wave.TRIANGLE -> if (phase < 0.25) phase * 4.0 else if (phase < 0.75) 2.0 - phase * 4.0 else phase * 4.0 - 4.0
                    Wave.SAWTOOTH -> 2.0 * phase - 1.0
                }
                val env = if (i < attackLen) {
                    0.001 * exp(lnAttackRatio * (i.toDouble() / attackLen))
                } else {
                    tone.gainPeak * exp(lnDecayRatio * ((i - attackLen).toDouble() / decayLen))
                }
                mix[idx] += sample * env * 2.2
            }
        }

        return ShortArray(numSamples) { idx ->
            val clamped = max(-1.0, min(1.0, mix[idx]))
            (clamped * Short.MAX_VALUE).toInt().toShort()
        }
    }

    private fun writeWavFile(file: File, pcm: ShortArray) {
        val sampleRate = 22050
        val dataSize = pcm.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }
        val body = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) body.putShort(s)

        FileOutputStream(file).use { out ->
            out.write(header.array())
            out.write(body.array())
        }
    }

    companion object {
        private const val CACHE_VERSION = "v3"

        /** The only cues loaded into the alarm pool: the safety cutout must be heard through a mute. */
        val ALARM_CUES: Set<Cue> = setOf(Cue.SAFETY_CUTOUT)
    }
}
