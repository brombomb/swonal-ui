package com.swonal.kiosk.ui

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Six work intervals, with recovery only between intervals. Uses elapsed time even if a UI tick is delayed. */
internal data class ErgPhase(val round: Int, val work: Boolean, val secondsLeft: Int)
internal fun ergPhase(elapsedMs: Long, workSeconds: Int, restSeconds: Int, rounds: Int): ErgPhase? {
    require(workSeconds > 0 && restSeconds > 0 && rounds > 0)
    val elapsed = elapsedMs.coerceAtLeast(0) / 1000
    val cycle = workSeconds + restSeconds
    if (elapsed >= cycle.toLong() * rounds - restSeconds) return null
    val offset = (elapsed % cycle).toInt()
    return ErgPhase((elapsed / cycle).toInt() + 1, offset < workSeconds,
        if (offset < workSeconds) workSeconds - offset else cycle - offset)
}

internal class ErgIntervals(context: Context) : LinearLayout(context) {
    private val heading = TextView(context)
    private val toggle = Button(context)
    private val reset = Button(context)
    private var started: Long? = null
    private var accumulated = 0L
    private val tick = Runnable { drawTime() }

    init {
        orientation = VERTICAL
        heading.textSize = 19f
        addView(heading)
        addView(LinearLayout(context).apply {
            addView(toggle)
            addView(reset)
        })
        reset.text = "Reset"
        reset.setOnClickListener { clear() }
        toggle.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            val start = started
            if (start == null) started = now else {
                accumulated += now - start
                started = null
            }
            drawTime()
        }
        drawTime()
    }

    fun clear() {
        started = null
        accumulated = 0
        drawTime()
    }

    private fun drawTime() {
        removeCallbacks(tick)
        val elapsed = accumulated + (started?.let { SystemClock.elapsedRealtime() - it } ?: 0)
        val phase = ergPhase(elapsed, 30, 30, 6)
        if (phase == null) {
            started = null
            accumulated = elapsed
        }
        heading.text = when {
            phase == null -> "SkiErg · 6 rounds complete"
            elapsed == 0L && started == null -> "SkiErg · 6 × 30 seconds · 30 seconds rest"
            else -> "Round ${phase.round}/6 · ${if (phase.work) "Work" else "Rest"} · ${phase.secondsLeft}s"
        }
        toggle.text = when {
            started != null -> "Pause timer"
            elapsed == 0L -> "Start intervals"
            else -> "Resume timer"
        }
        toggle.visibility = if (phase == null) View.GONE else View.VISIBLE
        reset.isEnabled = started != null || elapsed > 0
        if (started != null && isShown) postDelayed(tick, 1000 - elapsed % 1000)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE && isAttachedToWindow) post { drawTime() }
    }

    override fun onDetachedFromWindow() { clear(); super.onDetachedFromWindow() }
}

internal fun isSkiErg(name: String?): Boolean =
    name.orEmpty().lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]"), "").contains("skierg")
