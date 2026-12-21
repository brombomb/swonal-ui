package com.swonal.kiosk.ui.history

import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.db.history.strengthReportFor
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.strength.StrengthScore
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.TimeZone

/**
 * Strength tab (docs/history-design.md §15), starting with the lifter's Strength Score and their Upper
 * body, Lower body and Core cards (each with its muscle groups); more sections are added as one call each
 * in the body builder ([StrengthPanel]'s `render`). Everything comes from [strengthReportFor]; the score is
 * report-only and never changes a weight. A failed read shows an error row, never zeros.
 */
class StrengthTab : HistoryPage {
    override val title: String = "Strength"

    /** Kept on the tab, so a tab switch, a lifter switch or a re-render after an edit comes back to the same place. */
    private val strengthScroll = ScrollMemory()

    /** The last result shown, so coming back to the tab with nothing changed shows it again without a read. */
    private var lastLoaded: StrengthLoaded? = null

    override fun createView(host: HistoryHost, lifterId: String): View =
        StrengthPanel(host, lifterId, strengthScroll, lastLoaded) { lastLoaded = it }.root
}

/** A result and the [StrengthTabModel.LoadKey] it was read with; reusable while the key is unchanged. */
private data class StrengthLoaded(val key: StrengthTabModel.LoadKey, val report: StrengthReport)

/** What the content on screen was rendered from, so an equal result leaves the views untouched. */
/** What the tab shows; [barMoves] ([BarWeight.barMoveIds]): a move becoming a bar move changes how its weights read. */
private data class StrengthShown(
    val report: StrengthReport,
    val unit: String,
    val card: StrengthTabModel.ScoreCard?,
    val barMoves: Set<String>
)

/**
 * The Strength tab's body for one lifter, loaded as [AwardsPanel] loads: one loader ([load]) reads on
 * Dispatchers.IO in the page's scope, one read at a time; a reload asked for while a read runs waits for
 * it, drops its result and then reads the latest state once (on the page's next start if it has stopped
 * meanwhile). A replaced page cancels its scope. A panel built while [cached] still matches shows it
 * without reading. While on screen and STARTED it reloads when anything in its
 * [StrengthTabModel.LoadKey] changes: a set logged, edited or undone (`setsLoggedFlow`), the lifter's
 * weight unit, or the exercise list (an edited group, accessory, place, sides or tracking reclassifies a
 * move). The score doesn't depend on the clock, so there is no timed reload: the "since" date is worded
 * with the kiosk's time zone and year when the panel renders, and any date window a section uses (a
 * 3-month range, say) is likewise taken when the body renders; a zone change while it stays on screen
 * shows on its next build or reload. A reload keeps the content and scroll on screen until its result
 * arrives, and a result equal to the one shown leaves the views untouched.
 */
private class StrengthPanel(
    private val host: HistoryHost,
    private val lifterId: String,
    private val memory: ScrollMemory,
    cached: StrengthLoaded?,
    private val onLoaded: (StrengthLoaded?) -> Unit
) {
    private val ctx = host.context
    private val p = host.palette
    private val density = ctx.resources.displayMetrics.density

    /** The read in flight, if any; the panel never runs two, so stale reads don't queue on the database lock. */
    private var loadJob: Job? = null

    /**
     * A reload was asked for while [loadJob] ran. It runs once that read ends if the panel is still
     * watched ([watchers] > 0); otherwise it waits for the panel's next start.
     */
    private var reloadPending = false

    /**
     * Running watcher sets: above 0 while the panel is attached and STARTED. A count, not a flag, so a
     * stopped set that finishes after its replacement started can't mark the panel unwatched.
     */
    private var watchers = 0

    /** What the content shown (or loading) was read with; null before the first load. */
    private var loadedKey: StrengthTabModel.LoadKey? = null

    /** Content is on screen (not just "Loading…"), so a reload keeps it until the new result arrives. */
    private var hasContent = false

    /** What the content on screen was rendered from, while [hasContent]. */
    private var shown: StrengthShown? = null

    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    private val scroller = ScrollView(ctx)

    val root: View = scroller.apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        isFillViewport = true
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(32))
            addView(body)
        })
        setOnScrollChangeListener { _, _, y, _, _ -> memory.onScrolled(y) }
    }

    init {
        memory.beginView()
        val reusable = cached?.takeIf { it.key == currentKey() }
        when {
            // An empty lifter is no one (strengthReportFor returns null for it): nothing to load or retry.
            lifterId.isEmpty() -> showMessage(StrengthTabModel.NO_PROFILE, retry = false)
            reusable != null -> {
                loadedKey = reusable.key
                if (!show(reusable.report, reusable.key)) load()
            }
            else -> load()
        }
        if (lifterId.isNotEmpty()) watch()
    }

    private fun currentKey(): StrengthTabModel.LoadKey {
        val ui = host.repo.uiStateFlow.value
        return StrengthTabModel.LoadKey(lifterId, host.repo.setsLoggedFlow.value, unitOf(ui), ui.exercises)
    }

    private fun unitOf(ui: KioskUiState): String = ui.users.firstOrNull { it.id == lifterId }?.weightUnit ?: ui.activeUnit

    /**
     * Reads the lifter's Strength Score and renders it; the only place the tab reads. While a read runs, a
     * call only marks a reload pending (see [loadJob]).
     */
    private fun load() {
        if (loadJob?.isActive == true) {
            reloadPending = true
            return
        }
        reloadPending = false
        val key = currentKey()
        loadedKey = key
        if (!hasContent) showMessage(StrengthTabModel.LOADING, retry = false)
        val db = host.repo.localDb
        loadJob = host.scope.launch {
            val report = try {
                withContext(Dispatchers.IO) { db.strengthReportFor(lifterId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("load", e)
                null
            }
            loadJob = null
            if (reloadPending) {
                // A stopped page keeps the reread pending for its next start instead of reading unseen.
                if (watchers > 0) load()
                return@launch
            }
            val ok = report != null && show(report, key)
            if (!ok) showMessage(StrengthTabModel.ERROR, retry = true)
            onLoaded(if (ok && report != null) StrengthLoaded(key, report) else null)
        }
    }

    /** Logs the exception's class only (no ids, names or messages). */
    private fun logFailure(what: String, e: Exception) {
        runCatching { Log.w(TAG, "strength $what failed: ${e.javaClass.simpleName}") }
    }

    /**
     * Reloads while the panel is on screen and STARTED (lifecycle-aware, AGENTS.md §4), as [AwardsPanel]
     * does. Both flows are StateFlows that replay their value on every (re)start, so a change made while
     * the panel was detached or stopped is still caught; a key equal to the one loaded doesn't reload.
     */
    private fun watch() {
        var job: Job? = null
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                job?.cancel()
                val owner = v.findViewTreeLifecycleOwner()
                job = host.scope.launch {
                    val runWatchers: suspend CoroutineScope.() -> Unit = {
                        watchers++
                        launch {
                            try {
                                awaitCancellation()
                            } finally {
                                watchers--
                            }
                        }
                        // A reread held back while stopped runs first; it records what it reads, so the
                        // replayed flows below don't start a second one.
                        if (reloadPending) load()
                        launch {
                            host.repo.uiStateFlow
                                .map { ui -> unitOf(ui) to ui.exercises }
                                .distinctUntilChanged()
                                .combine(host.repo.setsLoggedFlow) { (unit, exercises), sets ->
                                    StrengthTabModel.LoadKey(lifterId, sets, unit, exercises)
                                }
                                .collect { key -> if (key != loadedKey) load() }
                        }
                    }
                    if (owner != null) owner.repeatOnLifecycle(Lifecycle.State.STARTED) { runWatchers() } else runWatchers()
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                job?.cancel()
                job = null
            }
        })
    }

    /**
     * Renders [report]; false (logged) if building the views failed, so the kiosk never crashes on it. A
     * result equal to the one on screen, worded the same, leaves the views as they are.
     */
    private fun show(report: StrengthReport, key: StrengthTabModel.LoadKey): Boolean {
        return try {
            val card = StrengthTabModel.scoreCard(report, System.currentTimeMillis(), TimeZone.getDefault())
            val next = StrengthShown(report, key.unit, card, BarWeight.barMoveIds(key.exercises))
            if (hasContent && next == shown) return true
            render(report, key, card)
            true
        } catch (e: Exception) {
            logFailure("render", e)
            false
        }
    }

    /**
     * Builds the tab's body, top to bottom. Each section is one call, so a later section is one more call
     * here and the existing ones don't change.
     */
    private fun render(report: StrengthReport, key: StrengthTabModel.LoadKey, card: StrengthTabModel.ScoreCard?) {
        memory.beginView()
        body.removeAllViews()
        addScoreCard(card)
        StrengthChartSection.addTo(body, host, report)
        addRegionCards(report.current)
        StrengthMovesSection.addTo(body, host, report, key.unit, key.exercises)
        hasContent = true
        shown = StrengthShown(report, key.unit, card, BarWeight.barMoveIds(key.exercises))
        // After layout, so the content is tall enough to scroll back to where it was.
        scroller.post {
            scroller.scrollTo(0, memory.restoreTarget())
            memory.restored()
        }
    }

    /** The Strength Score with its change since the previous one, or the empty state when there is none yet. */
    private fun addScoreCard(card: StrengthTabModel.ScoreCard?) {
        body.addView(cardView(card?.description ?: "${StrengthTabModel.EMPTY_TITLE}. ${StrengthTabModel.EMPTY_DETAIL}").apply {
            if (card == null) {
                addView(text(StrengthTabModel.EMPTY_TITLE, EMPTY_TITLE_TEXT_SP, p.textPrimary).apply { typeface = SwonalFonts.interBlack(ctx) })
                addView(text(StrengthTabModel.EMPTY_DETAIL, EMPTY_DETAIL_TEXT_SP, p.textMuted).apply {
                    maxLines = 2
                    setPadding(0, host.dp(6), 0, 0)
                })
                return@apply
            }
            addView(text(StrengthTabModel.SCORE_LABEL, LABEL_TEXT_SP, p.textMuted).apply { typeface = SwonalFonts.interBold(ctx) })
            addView(text(card.score, SCORE_TEXT_SP, p.textPrimary).apply {
                typeface = SwonalFonts.interBlack(ctx)
                setPadding(0, host.dp(4), 0, 0)
            })
            addView(text(StrengthTabModel.SCORE_CAPTION, MUTED_TEXT_SP, p.textMuted))
            card.change?.let { change ->
                addView(text(change.text, BODY_TEXT_SP, if (change.up) p.successText else p.textMuted).apply {
                    typeface = SwonalFonts.interSemiBold(ctx)
                    setPadding(0, host.dp(8), 0, 0)
                })
            }
        })
    }

    /** Upper body, Lower body and Core, each with its groups; nothing when there is no score yet. */
    private fun addRegionCards(score: StrengthScore?) {
        if (score == null) return
        StrengthTabModel.regionCards(score).forEach { region ->
            body.addView(cardView(region.description).apply {
                addView(row(region.title, region.value, region.counted, TITLE_TEXT_SP, REGION_SCORE_TEXT_SP, heading = true))
                region.groups.forEach { g -> addView(row(g.label, g.value, g.counted, BODY_TEXT_SP, BODY_TEXT_SP, heading = false)) }
            })
        }
    }

    /** A rounded card that TalkBack reads as one sentence ([description]); not focusable, it isn't clickable. */
    private fun cardView(description: String): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = p.surfaceCardDrawable(density, 16f)
        setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))
        minimumHeight = host.dp(56)
        contentDescription = description
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = host.dp(10) }
    }

    /**
     * A label on the left (heavier for a region's [heading]) and its score (or "Not counted yet", muted and
     * smaller) on the right.
     */
    private fun row(label: String, value: String, counted: Boolean, labelSp: Float, valueSp: Float, heading: Boolean): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = host.dp(ROW_MIN_HEIGHT_DP)
            addView(text(label, labelSp, p.textPrimary).apply {
                typeface = if (heading) SwonalFonts.interBlack(ctx) else SwonalFonts.interBold(ctx)
            },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(text(value, if (counted) valueSp else MUTED_TEXT_SP, if (counted) p.textPrimary else p.textMuted).apply {
                typeface = if (counted) SwonalFonts.monoBold(ctx) else SwonalFonts.interSemiBold(ctx)
                gravity = Gravity.END
                setPadding(host.dp(12), 0, 0, 0)
            })
        }

    /** One line of text, ellipsized; its card speaks for it in TalkBack. */
    private fun text(value: String, size: Float, color: Int): TextView = TextView(ctx).apply {
        text = value
        textSize = size
        setTextColor(color)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Loading or the error row (with Try again); replaces whatever was shown. */
    private fun showMessage(message: String, retry: Boolean) {
        hasContent = false
        shown = null
        body.removeAllViews()
        body.addView(TextView(ctx).apply {
            text = message
            textSize = MUTED_TEXT_SP
            setTextColor(p.textMuted)
            setPadding(0, host.dp(24), 0, host.dp(12))
        })
        if (retry) {
            body.addView(TextView(ctx).apply {
                text = StrengthTabModel.TRY_AGAIN
                textSize = BODY_TEXT_SP
                gravity = Gravity.CENTER
                includeFontPadding = false
                typeface = SwonalFonts.interBold(ctx)
                setTextColor(p.textPrimary)
                background = p.elevatedPillDrawable(density, 10f)
                isClickable = true
                isFocusable = true
                setOnClickListener { load() }
                setPadding(host.dp(20), 0, host.dp(20), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48))
            }.also { PressFeedback.attachSingle(it) })
        }
    }

    private companion object {
        const val TAG = "StrengthTab"
        const val SCORE_TEXT_SP = 56f
        const val TITLE_TEXT_SP = 18f
        const val REGION_SCORE_TEXT_SP = 22f
        const val EMPTY_TITLE_TEXT_SP = 20f
        const val EMPTY_DETAIL_TEXT_SP = 15f
        const val LABEL_TEXT_SP = 11f
        const val BODY_TEXT_SP = 16f
        const val MUTED_TEXT_SP = 14f
        const val ROW_MIN_HEIGHT_DP = 36
    }
}
