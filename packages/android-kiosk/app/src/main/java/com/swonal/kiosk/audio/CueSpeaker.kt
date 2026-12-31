package com.swonal.kiosk.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.swonal.kiosk.engine.LocalAiCoachEngine
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Reads cues aloud from recorded clips ([CueClips]) or with Android's own text-to-speech, so it works offline.
 * Starts the speech engine on the first cue that needs it. Main thread only.
 *
 * @param onDucked music down while a cue plays, back up after it
 */
class CueSpeaker(private val context: Context, private val onDucked: (Boolean) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null
    private var pendingFailed: (() -> Unit)? = null
    /** The same for the cue the engine reads now. */
    private var readingFailed: (() -> Unit)? = null
    private var utterance = 0
    private var player: MediaPlayer? = null
    var playing = false
        private set
    private var stoppedAtMs = Long.MIN_VALUE

    /** A cue plays, or waits for the speech engine to start. */
    val busy: Boolean
        get() = playing || pending != null

    /** True while the microphone may hear a cue: while one plays, and until a recognizer has let go of its end. */
    val mayBeHeard: Boolean
        get() = playing || (stoppedAtMs != Long.MIN_VALUE && SystemClock.elapsedRealtime() - stoppedAtMs < ECHO_MS)

    /**
     * Reads [text] in place of any cue still playing: from [clips], its recording, when there is one, else with the
     * speech engine. [onFailed]: this Tonal has no working speech engine.
     */
    fun read(text: String, clips: List<File>? = null, onFailed: () -> Unit = {}) {
        stop()
        if (!clips.isNullOrEmpty()) {
            playing = true
            onDucked(true)
            playClips(clips, utterance) { readWithEngine(text, onFailed) }
        } else {
            readWithEngine(text, onFailed)
        }
    }

    /** Plays [clips] one after another while cue [cue] is the current one. [onBroken]: one can't be played. */
    private fun playClips(clips: List<File>, cue: Int, onBroken: () -> Unit) {
        val next = MediaPlayer()
        player = next
        fun over(action: () -> Unit) {
            if (cue != utterance || player !== next) return
            releasePlayer()
            action()
        }
        val broken = { over { finished(); onBroken() } }
        next.setAudioAttributes(speech())
        next.setOnPreparedListener { if (player === next) next.start() }
        next.setOnErrorListener { _, _, _ -> broken(); true }
        next.setOnCompletionListener {
            over { if (clips.size > 1) playClips(clips.drop(1), cue, onBroken) else finished() }
        }
        try {
            next.setDataSource(clips.first().path)
            next.prepareAsync()
        } catch (e: IOException) {
            Log.w("CueSpeaker", "Clip not playable: ${e.message}")
            broken()
        }
    }

    private fun releasePlayer() {
        val old = player ?: return
        player = null
        old.release()
    }

    private fun speech() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun readWithEngine(text: String, onFailed: () -> Unit) {
        pending = text
        pendingFailed = onFailed
        if (tts == null) {
            tts = TextToSpeech(context.applicationContext) { status -> main.post { onEngine(status) } }
        } else if (ready) {
            playPending()
        }
    }

    /** Silence at once; also drops a cue still waiting for the engine. */
    fun stop() {
        pending = null
        pendingFailed = null
        readingFailed = null
        utterance++
        if (playing) {
            releasePlayer()
            runCatching { tts?.stop() }
            finished()
        }
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    private fun onEngine(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS || engine.setLanguage(Locale.US) < TextToSpeech.LANG_AVAILABLE) {
            val failed = pendingFailed
            shutdown() // the next cue tries again
            failed?.invoke()
            return
        }
        engine.setAudioAttributes(speech())
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = ended(utteranceId, failed = false)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = ended(utteranceId, failed = true)
            private fun ended(id: String?, failed: Boolean) {
                main.post {
                    if (!playing || id != idOf(utterance)) return@post
                    val onFailed = readingFailed
                    readingFailed = null
                    finished()
                    if (failed) onFailed?.invoke()
                }
            }
        })
        keepEngineRunning(engine)
        ready = true
        playPending()
    }

    /**
     * Starts the engine's service besides binding to it, so it outlives this app. The V1's engine (Pico) crashes
     * when its service is destroyed, as happens once the last app lets go of it, and Android then puts a
     * "Pico TTS has stopped" window over the workout screen.
     */
    private fun keepEngineRunning(engine: TextToSpeech) {
        val name = engine.defaultEngine ?: return
        runCatching {
            context.applicationContext.startService(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(name))
        }.onFailure { Log.w("CueSpeaker", "Speech engine not kept running: ${it.message}") }
    }

    private fun playPending() {
        val text = pending ?: return
        val failed = pendingFailed
        pending = null
        pendingFailed = null
        val params = Bundle().apply { putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC) }
        playing = true
        onDucked(true)
        // No weight-off phrase as written: Voice may be listening and would turn it into a weight off
        val queued = tts?.speak(LocalAiCoachEngine.spokenCoachText(text), TextToSpeech.QUEUE_FLUSH, params, idOf(utterance))
        if (queued != TextToSpeech.SUCCESS) {
            finished()
            failed?.invoke()
        } else {
            readingFailed = failed
        }
    }

    private fun finished() {
        playing = false
        stoppedAtMs = SystemClock.elapsedRealtime()
        onDucked(false)
    }

    private fun idOf(n: Int) = "swonal_cue_$n"

    private companion object {
        /** A recognizer reports a phrase only after a pause, so a cue's last words arrive after it ended. */
        const val ECHO_MS = 4_000L
    }
}
