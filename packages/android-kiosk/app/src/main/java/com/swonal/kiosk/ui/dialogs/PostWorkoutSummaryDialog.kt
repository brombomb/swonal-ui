package com.swonal.kiosk.ui.dialogs

import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.heartrate.HeartRateZones
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Effort
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.PerSide
import com.swonal.kiosk.model.PrHit
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.ui.dialogs.summary.StatCell
import com.swonal.kiosk.ui.dialogs.summary.SummaryMotion
import com.swonal.kiosk.ui.dialogs.summary.SummaryViews
import com.swonal.kiosk.ui.dialogs.summary.VsLastTimeChip
import com.swonal.kiosk.ui.dialogs.summary.exerciseBreakdown
import com.swonal.kiosk.ui.dialogs.summary.headerSubline
import com.swonal.kiosk.ui.dialogs.summary.heroValue
import com.swonal.kiosk.ui.dialogs.summary.muscleSplit
import com.swonal.kiosk.ui.dialogs.summary.prCardText
import com.swonal.kiosk.ui.dialogs.summary.setVolumeLb
import com.swonal.kiosk.ui.dialogs.summary.spokenDuration
import com.swonal.kiosk.ui.dialogs.summary.stripDuration
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.util.LocalBackupExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max

/**
 * The post-workout summary (the kiosk's own layout of what `PostWorkoutSummaryModal.tsx` shows): header
 * with the routine, lifter, date and weekly streak; the total weight and its change since the routine's
 * last time; duration, sets, reps and RPE; new PRs with the records they beat; the Strength Score and
 * heart-rate tiles; awards; the muscle split; a collapsible exercise
 * breakdown; then Export (CSV or JSON) and Done.
 * - Survives recreation via `newInstance()` JSON Bundle arguments (the breakdown's open state via the
 *   saved state; the entrance and count-up don't replay; the scroll position and Export's open options reset)
 * - Never taller than the screen: only its middle scrolls, so the header and footer always show
 * - Read-only: Done and the close button only dismiss; Export writes files, as before
 */
class PostWorkoutSummaryDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 640
    override val dismissOnWeightEngaged: Boolean = false

    private var motion: SummaryMotion? = null
    private var breakdownExpanded = false
    /** How hard the last set was, told here: the summary was made before it. 0 = not told. */
    private var lastSetRpe = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val session = arguments?.getString(ARG_SESSION_JSON)?.let {
            runCatching { SwonalJson.decodeFromString<WorkoutSession>(it) }.getOrNull()
        }
        val prHits = arguments?.getString(ARG_PRS_JSON)?.let {
            runCatching { SwonalJson.decodeFromString<List<PrHit>>(it) }.getOrNull()
        }.orEmpty()

        val ui = repo.uiStateFlow.value
        val unit = ui.activeUnit
        // Smart Bar moves show bar totals ([BarWeight]).
        val isBarMove = { exerciseId: String -> BarWeight.isBarMove(exerciseId, ui.exercises) }
        val v = SummaryViews(requireContext(), palette)
        val motion = SummaryMotion(enabled = savedInstanceState == null).also { this.motion = it }
        breakdownExpanded = savedInstanceState?.getBoolean(STATE_BREAKDOWN_EXPANDED, false) ?: false
        lastSetRpe = savedInstanceState?.getInt(STATE_LAST_SET_RPE) ?: 0

        val root = v.card()

        if (session == null) {
            root.post { if (isAdded) dismissAllowingStateLoss() }
            return root
        }

        val content = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(CARD_PADDING_DP), 0, dp(CARD_PADDING_DP), dp(CARD_PADDING_DP))
        }

        // Compute KPIs (preferring server-computed volumeLb when present). Partner mode: only the
        // starter's own sets (a set with no lifter came from an older peer and counts as theirs).
        val ownSets = session.setLogs.filter { it.userId.isEmpty() || it.userId == session.userId }
        val totalSets = PerSide.loggedSetCount(ownSets)
        val totalReps = ownSets.sumOf { HistoryRules.totalReps(it.repsCompleted, it.assistedReps) }
        val totalVolLb = if (session.totalVolume > 0 && ownSets.size == session.setLogs.size) {
            session.totalVolume
        } else {
            ownSets.sumOf { it.volumeLb ?: (it.weightLb * it.repsCompleted) }
        }
        val durationSec = computeDurationSec(session.startedAt, session.completedAt)
        fun avgRpe(): String {
            val told = ownSets.mapNotNull { it.rpe } + listOfNotNull(lastSetRpe.takeIf { it > 0 }?.toDouble())
            return if (told.isNotEmpty()) String.format(Locale.US, "%.1f", told.average()) else "—"
        }

        fun statStrip() = v.statStrip(listOf(
            StatCell("DURATION", stripDuration(durationSec), "Duration", spokenDuration(durationSec)),
            StatCell("SETS", "$totalSets", "Sets"),
            StatCell("REPS", "$totalReps", "Reps"),
            StatCell("AVG RPE", avgRpe(), "Average RPE")
        ))
        var strip = statStrip()

        val header = v.header(
            session.template?.name ?: "Free Lift Session",
            headerSubline(ui.users.firstOrNull { it.id == session.userId }?.name, session.completedAt, session.startedAt, TimeZone.getDefault()),
            onClose = { dismiss() }
        )
        root.addView(header.view, v.matchWidth())

        val hero = v.hero(heroValue(totalVolLb, unit), unit, motion)
        content.addView(hero)
        // The earlier workout's volume counts the owner's own live sets, so this one counts the same sets.
        VsLastTimeChip.attach(this, hero, session, ownSets.sumOf { setVolumeLb(it) }, repo, v)
        ownSets.maxByOrNull { it.timestamp }?.takeIf { it.rpe == null && HistoryRules.totalReps(it.repsCompleted, it.assistedReps) > 0 }?.let { last ->
            content.addView(effortRow(last, ui.exercises, v) {
                val at = content.indexOfChild(strip)
                content.removeViewAt(at)
                strip = statStrip()
                content.addView(strip, at)
            })
        }
        content.addView(strip)
        if (prHits.isNotEmpty()) {
            content.addView(v.prSection(prHits.map { prCardText(it, ownSets, unit, isBarMove) }, motion))
        }

        // Strength (owner only, loads later) and heart rate share a row; either one alone fills it.
        val tiles = v.tileRow()
        content.addView(tiles)
        StrengthSummaryLine.attach(this, tiles, session, repo, v)
        session.heartRateSummary?.let { hr ->
            tiles.addView(v.heartRateTile(hr, { zone -> Color.parseColor(HeartRateZones.zoneColorHex(zone)) }, motion))
        }
        AwardsSummaryCard.attach(this, content, session, repo, v, motion, onOwnerStreak = header.showStreak)

        val scroll = ScrollView(requireContext()).apply { addView(content) }
        if (ownSets.isEmpty()) {
            content.addView(v.note("No sets were logged in this workout."))
        } else {
            muscleSplit(ownSets)?.let { content.addView(v.muscleSection(it, motion)) }
            lateinit var breakdown: View
            breakdown = v.breakdown(exerciseBreakdown(ownSets, prHits, unit, isBarMove), breakdownExpanded) { open ->
                breakdownExpanded = open
                // The breakdown is the last section: bring the rows that just opened into view, but never
                // past its top, so the toggle just tapped stays on screen when the rows are taller than the view.
                if (open) scroll.post { scroll.smoothScrollTo(0, minOf(breakdown.top, content.bottom - scroll.height)) }
            }
            content.addView(breakdown)
        }

        // The one weighted child: when the card would be taller than the screen allows, only this shrinks.
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(View(requireContext()).apply { setBackgroundColor(v.p.borderSubtle) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))

        // Footer: Export (reveals CSV and JSON) + Done
        val appContext = requireContext().applicationContext
        val footerRow = v.horizontal().apply {
            setPadding(dp(CARD_PADDING_DP), dp(12), dp(CARD_PADDING_DP), dp(20))
        }
        val exportOptions = ArrayList<TextView>()
        lateinit var exportToggle: TextView
        val density = resources.displayMetrics.density
        exportToggle = makePillButton("Export") {
            val open = exportOptions.firstOrNull()?.visibility != View.VISIBLE
            exportOptions.forEach { it.visibility = if (open) View.VISIBLE else View.GONE }
            // Drawn as active while its options show, like makePillButton(active = true).
            exportToggle.background = if (open) v.p.accentPillDrawable(density, EXPORT_RADIUS_DP) else v.p.elevatedPillDrawable(density, EXPORT_RADIUS_DP)
            exportToggle.setTextColor(if (open) v.p.accentTextColor else v.p.textPrimary)
            exportToggle.contentDescription = if (open) "Export, options shown" else "Export, options hidden"
        }.apply {
            contentDescription = "Export, options hidden"
            textSize = FOOTER_TEXT_SP
            setPadding(dp(FOOTER_PILL_PADDING_DP), 0, dp(FOOTER_PILL_PADDING_DP), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(FOOTER_HEIGHT_DP)).apply {
                marginEnd = dp(8)
            }
        }
        footerRow.addView(exportToggle)
        fun addExportButton(label: String, ext: String, fetchContent: suspend () -> String) {
            lateinit var btn: TextView
            btn = makePillButton(label) {
                if (!btn.isEnabled) return@makePillButton
                btn.isEnabled = false
                btn.alpha = 0.55f
                viewLifecycleOwner.lifecycleScope.launch {
                    val result = try {
                        val content = withContext(Dispatchers.IO) { fetchContent() }
                        LocalBackupExporter.saveTextExport(appContext, "swonal-workouts", ext, content)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                    if (!isAdded) return@launch
                    btn.isEnabled = true
                    btn.alpha = 1f
                    result.onSuccess { file ->
                        val size = LocalBackupExporter.formatFileSize(file.length())
                        Toast.makeText(
                            requireContext(),
                            "Saved ${file.name} ($size) to ${file.parent}",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            requireContext(),
                            "Export $label failed: ${err.message ?: "unknown error"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.apply {
                contentDescription = "Save workout history as $label"
                textSize = FOOTER_TEXT_SP
                visibility = View.GONE
                setPadding(dp(FOOTER_PILL_PADDING_DP), 0, dp(FOOTER_PILL_PADDING_DP), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(FOOTER_HEIGHT_DP)).apply {
                    marginEnd = dp(8)
                }
            }
            exportOptions.add(btn)
            footerRow.addView(btn)
        }
        addExportButton("CSV", "csv") { repo.localEngine.exportSessionsCsv(session.userId) }
        addExportButton("JSON", "json") { repo.localEngine.exportSessionsJson(session.userId) }
        footerRow.addView(makeAccentButton("Done") {
            dismiss()
        }.apply {
            textSize = DONE_TEXT_SP
            layoutParams = LinearLayout.LayoutParams(0, dp(FOOTER_HEIGHT_DP), 1f)
        })
        root.addView(footerRow, v.matchWidth())

        motion.enter(root)
        return root
    }

    /** The workout's last set, which no rest followed to ask about it in. Leaving it unanswered is fine. */
    private fun effortRow(last: SetLog, exercises: List<Exercise>, v: SummaryViews, onRated: () -> Unit): View {
        val name = exercises.firstOrNull { it.id == last.exerciseId }?.name ?: last.exercise?.name
        val row = v.horizontal().apply { layoutParams = v.matchWidth(8) }
        val box = v.vertical().apply { layoutParams = v.matchWidth(SummaryViews.SECTION_GAP_DP) }
        val title = v.text(if (name.isNullOrBlank()) "How hard was the last set?" else "$name, last set: how hard was it?", FOOTER_TEXT_SP, SwonalFonts.sansBold(requireContext()), v.p.textPrimary)
        box.addView(title)
        fun showRated() {
            val word = Effort.CHOICES.firstOrNull { it.first == lastSetRpe }?.second ?: return
            // Stays where it is: a window that shrinks moves the other buttons under the finger
            for (i in 0 until row.childCount) row.getChildAt(i).apply { isEnabled = false; alpha = if (Effort.CHOICES[i].first == lastSetRpe) 1f else 0.35f }
            title.text = "Last set: ${word.lowercase(Locale.US)} ($lastSetRpe)"
        }
        Effort.CHOICES.forEach { (rpe, word) ->
            row.addView(makePillButton("$rpe\n$word") {
                repo.rateSet(last.id, rpe)
                lastSetRpe = rpe
                showRated()
                onRated()
            }.apply {
                textSize = 13f
                maxLines = 2
                contentDescription = "$rpe, $word"
                setPadding(dp(2), 0, dp(2), 0)
                layoutParams = LinearLayout.LayoutParams(0, dp(FOOTER_HEIGHT_DP), 1f).apply { marginEnd = if (rpe < 10) dp(6) else 0 }
            })
        }
        showRated()
        box.addView(row)
        return box
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_BREAKDOWN_EXPANDED, breakdownExpanded)
        outState.putInt(STATE_LAST_SET_RPE, lastSetRpe)
    }

    override fun onDestroyView() {
        motion?.cancelAll()
        motion = null
        super.onDestroyView()
    }

    private fun computeDurationSec(startedAt: String, completedAt: String?): Long {
        if (startedAt.isBlank() || completedAt.isNullOrBlank()) return 0L
        fun parseIsoMs(iso: String): Long? {
            val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")
            for (pat in patterns) {
                val ms = runCatching {
                    SimpleDateFormat(pat, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(iso)?.time
                }.getOrNull()
                if (ms != null) return ms
            }
            return null
        }
        val s = parseIsoMs(startedAt) ?: return 0L
        val e = parseIsoMs(completedAt) ?: return 0L
        return max(0L, (e - s) / 1000L)
    }

    companion object {
        private const val ARG_SESSION_JSON = "session_json"
        private const val ARG_PRS_JSON = "prs_json"
        private const val STATE_BREAKDOWN_EXPANDED = "breakdown_expanded"
        private const val STATE_LAST_SET_RPE = "last_set_rpe"

        private const val CARD_PADDING_DP = 24
        private const val FOOTER_HEIGHT_DP = 56
        private const val FOOTER_PILL_PADDING_DP = 18
        private const val FOOTER_TEXT_SP = 14f

        /** makePillButton's corner radius, kept when the Export pill switches to active. */
        private const val EXPORT_RADIUS_DP = 10f
        private const val DONE_TEXT_SP = 17f
        fun newInstance(session: WorkoutSession, prHits: List<PrHit>): PostWorkoutSummaryDialog {
            return PostWorkoutSummaryDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_SESSION_JSON, SwonalJson.encodeToString(session))
                    putString(ARG_PRS_JSON, SwonalJson.encodeToString(prHits))
                }
            }
        }
    }
}
