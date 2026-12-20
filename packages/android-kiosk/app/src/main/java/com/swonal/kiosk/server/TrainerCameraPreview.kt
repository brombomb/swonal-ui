package com.swonal.kiosk.server

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.swonal.kiosk.util.Base64Compat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Latest in-memory image only, independent of the motor telemetry and command sockets. */
class TrainerCameraPreview {
    data class Metrics(val reps: String, val timing: String, val joint: String, val cue: String)

    data class Frame(
        val profileId: String,
        val image: Bitmap,
        val metrics: Metrics?,
        val receivedAt: Long,
        val authGeneration: Long
    )

    private val latest = MutableStateFlow<Frame?>(null)
    val frames = latest.asStateFlow()
    private var activeGeneration: Any? = null
    private var lastRequest = -MIN_INTERVAL_MS

    @Synchronized
    fun start() {
        activeGeneration = Any()
        lastRequest = -MIN_INTERVAL_MS
        latest.value = null
    }

    @Synchronized
    fun admit(now: Long = SystemClock.elapsedRealtime()): Any? {
        val generation = activeGeneration ?: return null
        if (now - lastRequest < MIN_INTERVAL_MS) return null
        lastRequest = now
        return generation
    }

    fun decode(jpeg: String): Bitmap? {
        val bytes = runCatching { Base64Compat.decode(jpeg) }.getOrNull() ?: return null
        if (bytes.size < 4 || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..MAX_EDGE || bounds.outHeight !in 1..MAX_EDGE) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    @Synchronized
    fun publish(generation: Any, frame: Frame) {
        if (generation !== activeGeneration) return
        val current = latest.value
        if (current == null || frame.receivedAt > current.receivedAt) {
            latest.value = frame
        }
    }

    fun expire(frame: Frame?) {
        latest.compareAndSet(frame, null)
    }

    @Synchronized
    fun stop() {
        activeGeneration = null
        latest.value = null
    }

    companion object {
        const val FRESH_MS = 1_250L
        const val MAX_REQUEST_BYTES = 90_000L
        private const val MAX_EDGE = 480
        private const val MIN_INTERVAL_MS = 145L
    }
}
