package com.swonal.kiosk.net

/**
 * Which sets a reported safety cutout (e.g. bar tilt) counts for, by engagement sequence number. A cutout set
 * is remembered but never auto-adjusted.
 *
 * The daemon's cutout report says nothing about which lift it ended, and it can arrive after the release
 * frame. Normally the engagement still current when it arrives is the one it ended. But if the lifter has
 * already engaged again within [graceMs] of the previous release, the report can belong to either lift, so
 * it counts for both: neither set is adjusted from a cutout it may have had. (The cost, in that rare race, is
 * that one normal set keeps its weight instead of being adjusted.)
 *
 * Every verdict is kept (the last [kept] ones), so a later report never erases an earlier one before that
 * set's save reads it: saves run one at a time, so one can read its verdict well after its grace period.
 *
 * [onReleased] must be called at the release edge, before the next engagement can start (under the
 * telemetry lock), so a report that sees a newer engagement always also sees that release. Times are a
 * monotonic clock in ms. Pure, so it can be unit-tested without Android.
 */
class CutoutAttribution(private val graceMs: Long, private val kept: Int = 32) {
    private data class Release(val seq: Long, val atMs: Long)

    /** Engagement sequence numbers a cutout counts for, oldest first (insertion order). */
    private val cutoutSeqs = LinkedHashSet<Long>()

    @Volatile
    private var lastRelease: Release? = null

    /** The engagement [seq] was released at [nowMs]. */
    fun onReleased(seq: Long, nowMs: Long) {
        if (seq > 0L) lastRelease = Release(seq, nowMs)
    }

    /** A safety cutout was reported while [currentSeq] was the latest engagement. */
    fun onCutout(currentSeq: Long, nowMs: Long) {
        val release = lastRelease
        synchronized(cutoutSeqs) {
            if (release != null && release.seq < currentSeq && nowMs - release.atMs <= graceMs) {
                add(release.seq)
            }
            if (currentSeq > 0L) add(currentSeq)
        }
    }

    private fun add(seq: Long) {
        cutoutSeqs.remove(seq)
        cutoutSeqs.add(seq)
        while (cutoutSeqs.size > kept) {
            val it = cutoutSeqs.iterator()
            it.next()
            it.remove()
        }
    }

    /** True when a reported cutout counts for engagement [seq]. */
    fun isCutout(seq: Long): Boolean = seq > 0L && synchronized(cutoutSeqs) { seq in cutoutSeqs }
}
