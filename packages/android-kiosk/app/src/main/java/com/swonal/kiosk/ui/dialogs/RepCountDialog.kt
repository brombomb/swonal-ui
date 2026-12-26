package com.swonal.kiosk.ui.dialogs

import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.model.SetRepsPolicy
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.net.KioskEffect
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Shown when "Complete & Log Set" is tapped with COMPLETED REPS at 0 (upstream issue #16).
 * Prefilled with the step's target reps (10 in Free Lift); the first key press replaces the
 * prefill. "Log Set" only works for 1..500 reps and only logs for the set that opened the prompt
 * (see [com.swonal.kiosk.net.SwonalRepository.confirmRepCount]); Cancel logs nothing. It covers
 * WEIGHT OFF, so it closes if the weight comes on while it is open (KioskEffect.DismissRepPrompt).
 * It also checks for itself ([guardRepPrompt]) when it starts (also when restored on resume) and
 * while it is started, so a close emitted while the Activity was stopped isn't lost; closing itself,
 * it tells the lifter nothing was logged ([closeRepPromptForSafety]). It is bound to
 * its own prompt ([promptId]): if a newer prompt opened before this one's close reached the screen,
 * it closes itself without closing that prompt, and its Log Set logs nothing into the newer set.
 *
 * On an exercise done off the Tonal it is the "Done off the Tonal" card: always shown for Complete Set, it asks
 * for the reps and the weight used (in the lifter's unit, whole numbers; prefilled), and the set is logged at
 * that weight. The keypad edits the box last tapped. A Bodyweight move asks for reps only.
 */
class RepCountDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 350

    private var draftText: String = ""
    private var replaceOnNextDigit: Boolean = true
    private lateinit var draftDisplay: TextView
    private lateinit var logButton: TextView
    /** "Done off the Tonal": the weight entered (display unit, whole numbers), and whether the keypad edits it. */
    private var weightText: String = ""
    private var replaceWeightOnNextDigit: Boolean = true
    /** True once the lifter changed the weight box (any key on it): the prefill's own weight no longer applies. */
    private var weightEdited: Boolean = false
    private var editingWeight: Boolean = false
    private var weightDisplay: TextView? = null
    private var repsBox: LinearLayout? = null
    private var weightBox: LinearLayout? = null
    /** The unit labels beside the two numbers: recolored with them when their box is the selected (accent) one. */
    private var repsUnitLabel: TextView? = null
    private var weightUnitLabel: TextView? = null
    /** Says the weight's range when the number entered is outside it (Log Set is off then). */
    private var weightHint: TextView? = null
    private var guardJob: Job? = null

    /** The prompt this dialog asks about (KioskEffect.ConfirmReps.promptId); kept in its arguments. */
    val promptId: String get() = arguments?.getString(ARG_PROMPT_ID).orEmpty()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val suggested = arguments?.getInt(ARG_SUGGESTED_REPS, SetRepsPolicy.FREE_LIFT_DEFAULT_REPS)
            ?: SetRepsPolicy.FREE_LIFT_DEFAULT_REPS
        draftText = savedInstanceState?.getString(STATE_DRAFT) ?: suggested.toString()
        replaceOnNextDigit = savedInstanceState?.getBoolean(STATE_REPLACE, true) ?: true
        val offTonal = isOffTonal
        val askWeight = offTonal && arguments?.getBoolean(ARG_ASK_WEIGHT, false) == true
        weightText = savedInstanceState?.getString(STATE_WEIGHT_DRAFT) ?: suggestedWeightText()
        replaceWeightOnNextDigit = savedInstanceState?.getBoolean(STATE_WEIGHT_REPLACE, true) ?: true
        weightEdited = savedInstanceState?.getBoolean(STATE_WEIGHT_EDITED, false) ?: false
        // Nothing to prefill (nothing entered or logged for the move, no step weight, no best): the keypad starts on
        // the weight box, which is blank, and Log Set waits for a weight.
        editingWeight = askWeight &&
            (savedInstanceState?.getBoolean(STATE_EDITING_WEIGHT, false) ?: startsOnWeight(arguments?.containsKey(ARG_SUGGESTED_WEIGHT_LB) == true))

        val p = palette
        val d = resources.displayMetrics.density
        val root = createCardRoot(20)
        root.addView(createDialogHeader(if (offTonal) "Done off the Tonal" else "No reps counted"))

        root.addView(TextView(requireContext()).apply {
            text = when {
                askWeight -> "Log what you did: your reps, and the weight you used. Tap a box to change it."
                offTonal -> "This move is done off the Tonal. How many reps did you do?"
                else -> "The rep counter didn't pick up this set. How many reps did you do?"
            }
            textSize = 13f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        val displayBox = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = p.elevatedPillDrawable(d, 14f, p.borderTopHighlight, interactive = false)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        draftDisplay = TextView(requireContext()).apply {
            textSize = 36f
            typeface = SwonalFonts.monoExtraBold(requireContext())
            fontFeatureSettings = "tnum"
            setTextColor(p.textPrimary)
        }
        displayBox.addView(draftDisplay)
        displayBox.addView(TextView(requireContext()).apply {
            text = " REPS"
            textSize = 15f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(p.textMuted)
        }.also { repsUnitLabel = it })
        if (askWeight) {
            // Reps and weight side by side; the keypad edits the one last tapped (outlined).
            val boxes = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            displayBox.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            displayBox.setOnClickListener { selectBox(weight = false) }
            val weightRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(12), dp(16), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { selectBox(weight = true) }
            }
            weightDisplay = TextView(requireContext()).apply {
                textSize = 36f
                typeface = SwonalFonts.monoExtraBold(requireContext())
                fontFeatureSettings = "tnum"
                setTextColor(p.textPrimary)
            }
            weightRow.addView(weightDisplay)
            weightRow.addView(TextView(requireContext()).apply {
                text = " " + unitLabel()
                textSize = 15f
                typeface = SwonalFonts.interBold(requireContext())
                setTextColor(p.textMuted)
            }.also { weightUnitLabel = it })
            boxes.addView(displayBox)
            boxes.addView(weightRow)
            repsBox = displayBox
            weightBox = weightRow
            root.addView(boxes)
            weightHint = TextView(requireContext()).apply {
                text = weightRangeHint(arguments?.getString(ARG_UNIT).orEmpty())
                textSize = 13f
                setTextColor(p.warningText)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            root.addView(weightHint)
        } else {
            root.addView(displayBox)
        }

        val keys = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("Clear", "0", "⌫")
        )
        keys.forEach { keyRow ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            keyRow.forEachIndexed { idx, key ->
                val btn = makePillButton(key, mono = key.length == 1 && key[0].isDigit()) {
                    handleKey(key)
                }.apply {
                    textSize = if (key == "Clear") 13f else 18f
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        if (idx < 2) marginEnd = dp(8)
                    }
                }
                row.addView(btn)
            }
            root.addView(row)
        }

        val actions = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        actions.addView(makePillButton("Cancel") { dismiss() }.apply {
            textSize = 13.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }
        })
        logButton = makeAccentButton("Log Set") {
            val reps = SetRepsPolicy.parseEnteredReps(draftText) ?: return@makeAccentButton
            if (askWeight) {
                val weightLb = enteredWeightLb() ?: return@makeAccentButton
                repo.confirmRepCount(reps, promptId, weightLb)
            } else {
                // Off the Tonal with no weight asked (Bodyweight): logged at the weight it was prefilled with.
                repo.confirmRepCount(reps, promptId)
            }
            dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        actions.addView(logButton)
        root.addView(actions)

        refreshDraft()
        return root
    }

    override fun onStart() {
        super.onStart()
        if (closeIfMayNotStayOpen()) return
        guardJob?.cancel()
        guardJob = lifecycleScope.launch {
            guardRepPrompt(
                mayStayOpen = { repo.repPromptMayStayOpen(promptId) },
                frames = listOf(repo.telemetryFlow, repo.localDaemon.localTelemetry),
                close = ::closeForSafety
            )
        }
    }

    override fun onStop() {
        guardJob?.cancel()
        guardJob = null
        super.onStop()
    }

    /** Closes the dialog (and the prompt, so its count isn't logged) unless it may stay open. */
    private fun closeIfMayNotStayOpen(): Boolean {
        if (repo.repPromptMayStayOpen(promptId)) return false
        closeForSafety()
        return true
    }

    /** Closes the prompt and the dialog, telling the lifter nothing was logged (see [closeRepPromptForSafety]). */
    private fun closeForSafety() {
        closeRepPromptForSafety(
            closePrompt = { repo.closeRepPrompt(promptId) },
            stillShown = isAdded && dialog?.isShowing == true,
            notify = { showRepPromptClosedNotice(requireContext()) },
            dismiss = { if (isAdded) dismissAllowingStateLoss() }
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_DRAFT, draftText)
        outState.putBoolean(STATE_REPLACE, replaceOnNextDigit)
        outState.putString(STATE_WEIGHT_DRAFT, weightText)
        outState.putBoolean(STATE_WEIGHT_REPLACE, replaceWeightOnNextDigit)
        outState.putBoolean(STATE_WEIGHT_EDITED, weightEdited)
        outState.putBoolean(STATE_EDITING_WEIGHT, editingWeight)
    }

    private val isOffTonal: Boolean get() = arguments?.getBoolean(ARG_OFF_TONAL, false) == true

    private fun unitLabel(): String = if (Units.isKg(arguments?.getString(ARG_UNIT).orEmpty())) "KG" else "LB"

    /**
     * The prefilled weight, as a whole number in the lifter's unit, within the range a set can be logged at; blank when
     * there is nothing to prefill ([KioskEffect.OffTonalEntry.suggestedWeightLb] null: never the motor's weight).
     */
    private fun suggestedWeightText(): String {
        val args = arguments ?: return ""
        if (!args.containsKey(ARG_SUGGESTED_WEIGHT_LB)) return ""
        return prefillWeight(args.getDouble(ARG_SUGGESTED_WEIGHT_LB), args.getString(ARG_UNIT).orEmpty()).toString()
    }

    /**
     * The weight entered, in lb (on the dial's 0.5 lb grid), or null if none is or it is outside 5-200 lb. The prefill
     * the lifter didn't touch logs its own weight ([loggedWeightLb]), not the shown whole number converted back.
     */
    private fun enteredWeightLb(): Double? {
        val args = arguments
        val prefillLb = args?.takeIf { it.containsKey(ARG_SUGGESTED_WEIGHT_LB) }?.getDouble(ARG_SUGGESTED_WEIGHT_LB)
        return loggedWeightLb(weightText, args?.getString(ARG_UNIT).orEmpty(), prefillLb.takeUnless { weightEdited })
    }

    private fun selectBox(weight: Boolean) {
        editingWeight = weight
        if (weight) replaceWeightOnNextDigit = true else replaceOnNextDigit = true
        refreshDraft()
    }

    private fun handleKey(key: String) {
        if (editingWeight) {
            weightText = editedText(weightText, key, replaceWeightOnNextDigit)
            replaceWeightOnNextDigit = false
            weightEdited = true
            refreshDraft()
            return
        }
        draftText = when (key) {
            "Clear" -> ""
            "⌫" -> draftText.dropLast(1)
            else -> when {
                replaceOnNextDigit || draftText == "0" -> key
                draftText.length < 3 -> draftText + key
                else -> draftText
            }
        }
        replaceOnNextDigit = false
        refreshDraft()
    }

    private fun refreshDraft() {
        draftDisplay.text = if (draftText.isEmpty()) "0" else draftText
        weightDisplay?.text = if (weightText.isEmpty()) "0" else weightText
        // A number outside the range a set can be logged at is refused, with the range shown, never changed to fit it.
        val weightOk = weightDisplay == null || enteredWeightLb() != null
        val showHint = weightDisplay != null && showsWeightHint(weightText, arguments?.getString(ARG_UNIT).orEmpty())
        weightHint?.visibility = if (showHint) View.VISIBLE else View.GONE
        val valid = SetRepsPolicy.parseEnteredReps(draftText) != null && weightOk
        logButton.isEnabled = valid
        logButton.alpha = if (valid) 1f else 0.4f
        val d = resources.displayMetrics.density
        val p = palette
        // The box the keypad edits is filled with the accent, its number and unit in the accent's text color; the
        // other one is plain.
        if (weightDisplay != null) {
            repsBox?.background = if (editingWeight) p.elevatedPillDrawable(d, 14f, p.borderTopHighlight, interactive = true)
            else p.accentPillDrawable(d, 14f, interactive = false)
            weightBox?.background = if (editingWeight) p.accentPillDrawable(d, 14f, interactive = false)
            else p.elevatedPillDrawable(d, 14f, p.borderTopHighlight, interactive = true)
            val repsSelected = !editingWeight
            draftDisplay.setTextColor(if (repsSelected) p.accentTextColor else p.textPrimary)
            repsUnitLabel?.setTextColor(if (repsSelected) p.accentTextColor else p.textMuted)
            weightDisplay?.setTextColor(if (editingWeight) p.accentTextColor else p.textPrimary)
            weightUnitLabel?.setTextColor(if (editingWeight) p.accentTextColor else p.textMuted)
        }
    }

    companion object {
        private const val ARG_SUGGESTED_REPS = "suggested_reps"
        private const val ARG_PROMPT_ID = "prompt_id"
        private const val STATE_DRAFT = "draft"
        private const val STATE_REPLACE = "replace_on_next_digit"
        private const val ARG_OFF_TONAL = "off_tonal"
        private const val ARG_ASK_WEIGHT = "ask_weight"
        private const val ARG_SUGGESTED_WEIGHT_LB = "suggested_weight_lb"
        private const val ARG_UNIT = "unit"
        private const val STATE_WEIGHT_DRAFT = "weight_draft"
        private const val STATE_WEIGHT_REPLACE = "replace_weight_on_next_digit"
        private const val STATE_WEIGHT_EDITED = "weight_edited"
        private const val STATE_EDITING_WEIGHT = "editing_weight"

        /** The most a weight entry takes, in the lifter's unit (more than any dumbbell; logged sets stop at 200 lb). */
        private const val MAX_WEIGHT_DIGITS = 3

        fun newInstance(suggestedReps: Int, promptId: String, offTonal: KioskEffect.OffTonalEntry? = null): RepCountDialog =
            RepCountDialog().apply {
                arguments = Bundle().apply {
                    putInt(ARG_SUGGESTED_REPS, suggestedReps)
                    putString(ARG_PROMPT_ID, promptId)
                    if (offTonal != null) {
                        putBoolean(ARG_OFF_TONAL, true)
                        putBoolean(ARG_ASK_WEIGHT, offTonal.askWeight)
                        offTonal.suggestedWeightLb?.let { putDouble(ARG_SUGGESTED_WEIGHT_LB, it) }
                        putString(ARG_UNIT, offTonal.unit)
                    }
                }
            }

        /** Whether the keypad starts on the weight box: only when there is no weight to prefill ([hasPrefill] false). */
        internal fun startsOnWeight(hasPrefill: Boolean): Boolean = !hasPrefill

        /** A weight as entered (whole numbers in the lifter's unit), or null for blank or 0. */
        internal fun parseEnteredWeight(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it >= 1 }

        /**
         * The weight [text] (whole numbers in [unit]) logs at, in lb on the dial's 0.5 lb grid, or null when none is
         * entered or it falls outside the range a set can be logged at (5-200 lb): refused, never changed to fit.
         */
        internal fun enteredWeightLb(text: String, unit: String): Double? {
            val shown = parseEnteredWeight(text) ?: return null
            val rawLb = if (Units.isKg(unit)) shown * Units.KG_TO_LB else shown.toDouble()
            val lb = kotlin.math.round(rawLb * 2.0) / 2.0 // as Units.parseDisplayWeightToLb, without its clamp
            return lb.takeIf { it >= Units.MIN_WEIGHT_LB && it <= Units.MAX_WEIGHT_LB }
        }

        /**
         * The weight Log Set logs for [text] in [unit]: the prefill's own weight [prefillLb] (null once the lifter
         * edited the box, even back to the same number: a 3 kg dumbbell then logs as 3 kg) while [text] still shows
         * its prefill ([prefillWeight]) and it can be logged, so a kg lifter who changes only the reps logs 40 lb, not
         * 18 kg converted back (39.5 lb), and a 5 lb prefill shown as 3 kg logs 5 lb, not 6.5; otherwise
         * [enteredWeightLb] (a changed entry is converted and checked against the range as before).
         */
        internal fun loggedWeightLb(text: String, unit: String, prefillLb: Double?): Double? {
            if (prefillLb != null && prefillLb >= Units.MIN_WEIGHT_LB && prefillLb <= Units.MAX_WEIGHT_LB &&
                text.trim() == prefillWeight(prefillLb, unit).toString()
            ) {
                return prefillLb
            }
            return enteredWeightLb(text, unit)
        }

        /**
         * Whether the range hint shows under a weight box holding [text]: whenever Log Set can't log it, so blank and 0
         * (both shown as "0") say why too, not only a number outside the range.
         */
        internal fun showsWeightHint(text: String, unit: String): Boolean = enteredWeightLb(text, unit) == null

        /** The lowest and highest whole numbers in [unit] that [enteredWeightLb] takes. */
        private fun wholeWeightRange(unit: String): IntRange {
            val ok = (1..999).filter { enteredWeightLb(it.toString(), unit) != null }
            return ok.first()..ok.last()
        }

        /** Shown under the boxes when the weight entered can't be logged ([showsWeightHint]), e.g. "Enter 5 to 200 LB.". */
        internal fun weightRangeHint(unit: String): String {
            val range = wholeWeightRange(unit)
            return "Enter ${range.first} to ${range.last} ${if (Units.isKg(unit)) "KG" else "LB"}."
        }

        /** The prefill for [lb]: rounded to a whole number in [unit], within [wholeWeightRange] so it can be logged. */
        internal fun prefillWeight(lb: Double, unit: String): Int {
            val range = wholeWeightRange(unit)
            return Math.round(Units.formatDisplayWeight(lb, unit)).toInt().coerceIn(range.first, range.last)
        }

        /** [text] after keypad [key] ("Clear", "⌫" or a digit); a digit replaces a prefill not yet edited. */
        internal fun editedText(text: String, key: String, replaceOnNextDigit: Boolean): String = when (key) {
            "Clear" -> ""
            "⌫" -> text.dropLast(1)
            else -> when {
                replaceOnNextDigit || text == "0" -> key
                text.length < MAX_WEIGHT_DIGITS -> text + key
                else -> text
            }
        }
    }
}

/** Tells the lifter the "No reps counted" prompt closed and nothing was logged from it. */
internal fun showRepPromptClosedNotice(ctx: Context) {
    Toast.makeText(ctx.applicationContext, REP_PROMPT_CLOSED_NOTICE, Toast.LENGTH_SHORT).show()
}
