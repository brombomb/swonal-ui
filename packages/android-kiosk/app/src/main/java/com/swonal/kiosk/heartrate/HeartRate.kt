package com.swonal.kiosk.heartrate

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

internal const val HEART_RATE_STALE_MS = 8_000L

/** Lower bounds of Zones 2–5. Values below the first boundary are Zone 1. */
@Serializable
data class HeartRateZones(val lowerBounds: List<Int>) {
    init {
        require(lowerBounds.size == 4 && lowerBounds.all { it in 40..240 } &&
            lowerBounds.zipWithNext().all { (lower, upper) -> lower < upper })
    }

    fun zone(bpm: Int): Int = 1 + lowerBounds.count { bpm >= it }
}

@Serializable
data class HeartRateSummary(
    val averageBpm: Int,
    val peakBpm: Int,
    val sampleCount: Int,
    val monitoredMs: Long,
    val zoneMs: List<Long>,
    val zones: HeartRateZones?
)

internal fun decodeHeartRateMeasurement(bytes: ByteArray): Int? {
    if (bytes.size < 2) return null
    val flags = bytes[0].toInt() and 0xff
    // A sensor that reports contact support must also report skin contact.
    if (flags and 0x06 == 0x04) return null
    val low = bytes[1].toInt() and 0xff
    val bpm = if (flags and 0x01 == 0) low else {
        if (bytes.size < 3) return null
        low + ((bytes[2].toInt() and 0xff) shl 8)
    }
    return bpm.takeIf { it in 25..250 }
}

/** Holds in-progress summaries until the corresponding workout is completed. */
internal class HeartRateRecorder(
    saved: Map<String, HeartRateCheckpoint> = emptyMap(),
    private val persist: (Map<String, HeartRateCheckpoint>) -> Unit = {}
) {
    private val sessions = linkedMapOf<String, HeartRateAccumulator>()
    init {
        saved.entries.toList().takeLast(4).forEach { (id, checkpoint) ->
            sessions[id] = HeartRateAccumulator(checkpoint.userId, checkpoint.zones, checkpoint)
        }
    }

    private var currentSessionId: String? = null

    @Synchronized
    fun record(sessionId: String, userId: String, zones: HeartRateZones?, bpm: Int, elapsedMs: Long) {
        if (currentSessionId != sessionId) {
            pause()
            currentSessionId = sessionId
        }
        val session = sessions.getOrPut(sessionId) {
            if (sessions.size >= 4) sessions.remove(sessions.keys.first())
            HeartRateAccumulator(userId, zones)
        }
        if (session.userId == userId) {
            session.record(bpm, elapsedMs)
            persist(sessions.mapValues { it.value.checkpoint() })
        } else session.pause()
    }

    @Synchronized
    fun pause() {
        sessions[currentSessionId]?.pause()
        currentSessionId = null
    }

    @Synchronized
    fun snapshot(sessionId: String): Pair<String, HeartRateSummary>? {
        val session = sessions[sessionId] ?: return null
        return session.summary()?.let { session.userId to it }
    }
}

@Serializable
internal data class HeartRateCheckpoint(
    val userId: String, val zones: HeartRateZones?, val sum: Long, val count: Int,
    val peak: Int, val duration: Long, val zoneMs: List<Long>
) {
    init {
        require(zoneMs.size == 5 && zoneMs.all { it >= 0 } && count >= 0 && duration >= 0)
    }
}

internal class HeartRateAccumulator(val userId: String, val zones: HeartRateZones?, saved: HeartRateCheckpoint? = null) {
    private var sumBpm = saved?.sum ?: 0L
    private var count = saved?.count ?: 0
    private var peak = saved?.peak ?: 0
    private var monitoredMs = saved?.duration ?: 0L
    private val zoneMs = saved?.zoneMs?.toLongArray() ?: LongArray(5)

    fun checkpoint() = HeartRateCheckpoint(userId, zones, sumBpm, count, peak, monitoredMs, zoneMs.toList())

    private var previous: Pair<Long, Int>? = null

    fun record(bpm: Int, elapsedMs: Long) {
        val last = previous
        if (last != null && elapsedMs <= last.first) return
        if (last != null) {
            val gap = elapsedMs - last.first
            if (gap <= HEART_RATE_STALE_MS) {
                monitoredMs += gap
                zones?.let { zoneMs[it.zone(last.second) - 1] += gap }
            }
        }
        previous = elapsedMs to bpm
        sumBpm += bpm
        count++
        peak = maxOf(peak, bpm)
    }

    fun pause() {
        previous = null
    }

    fun summary(): HeartRateSummary? = if (count == 0) null else HeartRateSummary(
        (sumBpm.toDouble() / count).roundToInt(), peak, count, monitoredMs, zoneMs.toList(), zones
    )
}
