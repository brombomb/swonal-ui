package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.integrations.HevyExerciseInference
import com.swonal.kiosk.integrations.HevyExerciseMapping
import com.swonal.kiosk.integrations.HevyWeightConverter
import com.swonal.kiosk.integrations.HevyWeightMode
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.OffTonal
import com.swonal.kiosk.model.RoutineStep
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Native touchscreen dialog shown from an active routine step (only while weight is OFF) so the
 * lifter can decide right on the Tonal wall screen whether to:
 * 1. Do the move Off-Tonal (dumbbells / bodyweight — cables stay off),
 * 2. Skip the exercise (advances past all remaining sets of this exercise), or
 * 3. Swap to a similar On-Tonal alternative (updates the active routine step live and persists the
 *    choice to `hevy_exercise_mappings` when the exercise came from Hevy).
 */
class RoutineStepSwapDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 600
    override val dismissKeyboardOnOutsideTap: Boolean = true

    private lateinit var bodyContainer: LinearLayout
    private lateinit var searchResultsContainer: LinearLayout
    private var currentMapping: HevyExerciseMapping? = null
    private var searchQuery: String = ""
    private var busy: Boolean = false

    // Step identity captured when the dialog opens so a background set-log advance never
    // redirects Skip or Swap onto the next exercise in the routine, and a mid-workout sync
    // reordering the routine template never redirects a mapping save onto another Hevy exercise.
    private var openedStepsRef: List<RoutineStep>? = null
    private var openedStepIdx: Int = -1
    private var openedHevyTemplateId: String? = null
    private var openedTemplateId: String? = null

    private val argExerciseId: String
        get() = arguments?.getString(ARG_EXERCISE_ID).orEmpty()

    private fun isOpenedStepStillActive(): Boolean {
        val stepsRef = openedStepsRef ?: return false
        val ui = repo.uiStateFlow.value
        return ui.routineSteps === stepsRef &&
            ui.currentStepIdx == openedStepIdx &&
            ui.activeExerciseId == argExerciseId.ifBlank { ui.activeExerciseId }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val root = createCardRoot(20)
        val ui = repo.uiStateFlow.value
        if (openedStepsRef == null && ui.routineSteps.isNotEmpty()) {
            openedStepsRef = ui.routineSteps
            openedStepIdx = ui.currentStepIdx
            openedHevyTemplateId = ui.currentStep?.hevyTemplateId
            openedTemplateId = ui.activeTemplateId
        }
        val activeEx = ui.exercises.firstOrNull { it.id == argExerciseId } ?: ui.activeExercise

        root.addView(createDialogHeader(activeEx?.name ?: "Exercise Options"))

        bodyContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(wrapScrollable(bodyContainer, 760))
        renderContent()
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Safety invariant: immediately auto-dismiss if cables engage on either telemetry stream.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (repo.isWeightCurrentlyEngaged()) {
                    dismissAllowingStateLoss()
                    return@repeatOnLifecycle
                }
                launch {
                    repo.telemetryFlow.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissAllowingStateLoss()
                        }
                    }
                }
                launch {
                    repo.localDaemon.localTelemetry.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissAllowingStateLoss()
                        }
                    }
                }
                launch {
                    repo.uiStateFlow.collect { uiNow ->
                        if (openedStepsRef != null && (uiNow.routineSteps !== openedStepsRef || uiNow.currentStepIdx != openedStepIdx)) {
                            dismissAllowingStateLoss()
                        }
                    }
                }
                launch {
                    val hevyTid = openedHevyTemplateId?.trim()?.takeIf { it.isNotEmpty() }
                    val found = if (hevyTid != null) {
                        runCatching { repo.localHevyClient.getMapping(hevyTid) }.getOrNull()
                    } else {
                        // Legacy routine synced before per-item hevyTemplateId existed: only match if
                        // the active template is a Hevy-linked routine without per-item IDs.
                        val exId = argExerciseId.ifBlank { repo.uiStateFlow.value.activeExercise?.id.orEmpty() }
                        val tplId = openedTemplateId
                        if (!tplId.isNullOrBlank() && exId.isNotBlank()) {
                            runCatching {
                                repo.localHevyClient.findLegacyMappingForHevyTemplate(tplId, exId)
                            }.getOrNull()
                        } else null
                    }
                    if (isAdded && found != currentMapping) {
                        currentMapping = found
                        renderContent()
                    }
                }
            }
        }
    }

    private fun renderContent() {
        if (!isAdded) return
        val p = palette
        val d = resources.displayMetrics.density
        val ui = repo.uiStateFlow.value
        val activeEx = ui.exercises.firstOrNull { it.id == argExerciseId } ?: ui.activeExercise
        val mapping = currentMapping
        val isOffTonalNow = OffTonal.isOffTonal(activeEx)
        val unit = ui.activeUnit

        bodyContainer.removeAllViews()

        // Subtitle: Hevy source info or current place/accessory
        val subtitleText = buildString {
            if (mapping != null) {
                append("Hevy: ${mapping.hevyTitle}")
                val kg = mapping.lastWeightKg
                if (kg != null && kg > 0.0) {
                    val rawLb = HevyWeightConverter.rawHevyLb(kg)
                    if (rawLb != null) append("  ·  Last logged: ${Units.formatCompactWeight(rawLb, unit)} ${if (Units.isKg(unit)) "kg" else "lb"}")
                }
            } else if (activeEx != null) {
                append(if (isOffTonalNow) "Currently Off-Tonal (cables stay off)" else "Currently On-Tonal (${activeEx.accessory})")
            }
            if (mapping != null) {
                append("\nYour choice updates this workout now and saves for future Hevy syncs.")
            }
        }
        if (subtitleText.isNotEmpty()) {
            bodyContainer.addView(TextView(requireContext()).apply {
                text = subtitleText
                textSize = 13f
                setTextColor(p.textMuted)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            })
        }

        // Row 1: Do Off-Tonal | Skip Exercise
        val primaryRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val offTonalBtn = makePillButton(
            label = if (isOffTonalNow) "✓ Doing Off-Tonal" else "Do Off-Tonal",
            active = isOffTonalNow
        ) {
            if (!busy) chooseOffTonal(activeEx, mapping)
        }.apply {
            textSize = 13.5f
            isEnabled = !busy
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(8) }
        }
        val skipBtn = makePillButton("Skip Exercise →", active = false) {
            if (!busy && !repo.isWeightCurrentlyEngaged() && isOpenedStepStillActive()) {
                repo.skipCurrentRoutineExercise(
                    expectedSteps = openedStepsRef,
                    expectedStepIdx = openedStepIdx
                )
                dismissAllowingStateLoss()
            }
        }.apply {
            textSize = 13.5f
            isEnabled = !busy
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
        }
        primaryRow.addView(offTonalBtn)
        primaryRow.addView(skipBtn)
        bodyContainer.addView(primaryRow)

        // Row 1b: Do THIS Move On Tonal (Pick Attachment: Handles / Rope / Bar)
        bodyContainer.addView(makeSectionLabel("Do This Move On Tonal — Pick Attachment"))
        val attachRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val currentAcc = activeEx?.accessory?.uppercase(Locale.US)
        val attachChoices = listOf(
            Accessories.HANDLES to "Handles",
            Accessories.ROPE to "Rope",
            Accessories.BAR to "Bar"
        )
        attachChoices.forEachIndexed { idx, (accCode, label) ->
            val active = !isOffTonalNow && currentAcc == accCode
            attachRow.addView(makePillButton(
                label = if (active) "✓ $label" else label,
                active = active
            ) {
                if (!busy) chooseOnTonalWithAttachment(activeEx, mapping, accCode)
            }.apply {
                textSize = 13.5f
                isEnabled = !busy
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                    if (idx < attachChoices.lastIndex) marginEnd = dp(8)
                }
            })
        }
        bodyContainer.addView(attachRow)

        // Row 2: Per Arm vs Total ÷ 2 (only when linked to a Hevy mapping with a logged weight)
        val hevyKg = mapping?.lastWeightKg
        if (mapping != null && hevyKg != null && hevyKg > 0.0) {
            val perArmLb = HevyWeightConverter.hevyKgToSwonalLb(hevyKg, HevyWeightMode.PER_ARM, isOffTonalNow)
            val totalLb = HevyWeightConverter.hevyKgToSwonalLb(hevyKg, HevyWeightMode.TOTAL, isOffTonalNow)
            bodyContainer.addView(makeSectionLabel("Hevy Weight Conversion"))
            val modeRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14) }
            }
            val perArmLabel = "Per Arm" + (perArmLb?.let { " (${formatWeightPreview(it, unit, activeEx)})" } ?: "")
            val totalLabel = "Total ÷ 2" + (totalLb?.let { " (${formatWeightPreview(it, unit, activeEx)})" } ?: "")
            modeRow.addView(makePillButton(perArmLabel, active = mapping.weightMode == HevyWeightMode.PER_ARM) {
                if (!busy && mapping.weightMode != HevyWeightMode.PER_ARM) {
                    updateHevyWeightMode(mapping, HevyWeightMode.PER_ARM)
                }
            }.apply {
                textSize = 12.5f
                isEnabled = !busy
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }
            })
            modeRow.addView(makePillButton(totalLabel, active = mapping.weightMode == HevyWeightMode.TOTAL) {
                if (!busy && mapping.weightMode != HevyWeightMode.TOTAL) {
                    updateHevyWeightMode(mapping, HevyWeightMode.TOTAL)
                }
            }.apply {
                textSize = 12.5f
                isEnabled = !busy
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            })
            bodyContainer.addView(modeRow)
        }

        // Row 3: Suggested Tonal Alternatives (1-tap swap onto Tonal cables!)
        val lookupTitle = mapping?.hevyTitle ?: activeEx?.name.orEmpty()
        val suggestions = HevyExerciseInference.suggestTonalAlternatives(lookupTitle, ui.exercises, limit = 5)
        bodyContainer.addView(makeSectionLabel("Do On Tonal — Suggested Alternatives"))
        if (suggestions.isEmpty()) {
            bodyContainer.addView(TextView(requireContext()).apply {
                text = "No close built-in match found. Search all Tonal moves below."
                textSize = 12.5f
                setTextColor(p.textMuted)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            })
        } else {
            for (alt in suggestions) {
                bodyContainer.addView(buildAlternativeRow(alt, activeEx, mapping, unit, d))
            }
        }

        // Row 4: Search All Tonal Moves
        bodyContainer.addView(makeSectionLabel("Or Pick Any Tonal Exercise").apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(6)
        })
        val searchBox = makeInput("Search Tonal exercises (e.g. Bench, Row, Curl)...", searchQuery).apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { bottomMargin = dp(8) }
            doAfterTextChanged { editable ->
                searchQuery = editable?.toString().orEmpty()
                renderSearchResults(activeEx, mapping, unit, d)
            }
        }
        bodyContainer.addView(searchBox)

        searchResultsContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        bodyContainer.addView(searchResultsContainer)
        renderSearchResults(activeEx, mapping, unit, d)
    }

    private fun renderSearchResults(
        activeEx: Exercise?,
        mapping: HevyExerciseMapping?,
        unit: String,
        density: Float
    ) {
        if (!::searchResultsContainer.isInitialized) return
        searchResultsContainer.removeAllViews()
        val q = searchQuery.trim().lowercase(Locale.US)
        if (q.length < 2) return
        val tonalAll = repo.uiStateFlow.value.exercises
            .filter { !OffTonal.isOffTonal(it) }
            .filter {
                it.name.lowercase(Locale.US).contains(q) ||
                    it.muscleGroup.lowercase(Locale.US).contains(q) ||
                    it.accessory.lowercase(Locale.US).contains(q)
            }
            .sortedBy { it.name }
            .take(12)

        if (tonalAll.isEmpty()) {
            searchResultsContainer.addView(TextView(requireContext()).apply {
                text = "No Tonal exercises matching \"$searchQuery\""
                textSize = 12.5f
                setTextColor(palette.textMuted)
                setPadding(dp(4), dp(6), dp(4), dp(6))
            })
            return
        }
        for (ex in tonalAll) {
            searchResultsContainer.addView(buildAlternativeRow(ex, activeEx, mapping, unit, density))
        }
    }

    private fun buildAlternativeRow(
        alt: Exercise,
        activeEx: Exercise?,
        mapping: HevyExerciseMapping?,
        unit: String,
        density: Float
    ): View {
        val p = palette
        val isSelected = activeEx?.id == alt.id && !OffTonal.isOffTonal(activeEx)
        val suggestedMode = if (mapping != null) {
            if (mapping.isOffTonal) {
                HevyExerciseInference.suggestedWeightModeForSwonalExercise(alt, mapping.weightMode)
            } else {
                mapping.weightMode
            }
        } else HevyWeightMode.PER_ARM
        val previewLb = mapping?.lastWeightKg?.let { kg ->
            HevyWeightConverter.hevyKgToSwonalLb(kg, suggestedMode, isOffTonal = false)
        }

        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (isSelected) p.accentPillDrawable(density, 12f) else p.elevatedPillDrawable(density, 12f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true
            isEnabled = !busy
            minimumHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener {
                if (!busy) chooseTonalAlternative(alt, mapping, suggestedMode)
            }
        }

        val textCol = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(requireContext()).apply {
            text = (if (isSelected) "✓ " else "") + alt.name
            textSize = 14.5f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(if (isSelected) p.accentTextColor else p.textPrimary)
        })
        val meta = buildString {
            append(alt.accessory)
            append(" · ")
            append(alt.muscleGroup)
            if (previewLb != null) {
                append(" · ")
                append(formatWeightPreview(previewLb, unit, alt))
            }
        }
        textCol.addView(TextView(requireContext()).apply {
            text = meta
            textSize = 11.5f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(if (isSelected) p.accentTextColor else p.textMuted)
        })
        row.addView(textCol)

        row.addView(TextView(requireContext()).apply {
            text = if (isSelected) "ACTIVE" else "USE ▶"
            textSize = 11.5f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(if (isSelected) p.accentTextColor else p.accentInk)
        })
        return row
    }

    private fun formatWeightPreview(perArmLb: Double, unit: String, ex: Exercise?): String {
        val bar = BarWeight.isBarMove(ex)
        val num = BarWeight.compact(perArmLb, unit, bar)
        val label = BarWeight.unitWord(unit, bar)
        val suffix = if (!bar && ex != null && !OffTonal.isOffTonal(ex)) "/arm" else ""
        return "$num $label$suffix"
    }

    private fun chooseOnTonalWithAttachment(
        activeEx: Exercise?,
        mapping: HevyExerciseMapping?,
        accessory: String
    ) {
        if (repo.isWeightCurrentlyEngaged()) {
            dismissAllowingStateLoss()
            return
        }
        busy = true
        renderContent()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                var targetExId: String? = null
                var targetWeightLb: Double? = null
                if (mapping != null) {
                    val updated = repo.localHevyClient.updateMapping(
                        hevyTemplateId = mapping.hevyTemplateId,
                        isOffTonal = false,
                        tonalAccessory = accessory
                    )
                    targetExId = updated.swonalExerciseId
                    targetWeightLb = updated.lastWeightLb
                    repo.refreshAppState()
                    repo.notifyDirtySync()
                    repo.emitLocalBroadcast("exercises_updated")
                    repo.emitLocalBroadcast("templates_updated")
                } else if (activeEx != null) {
                    val label = accessory.lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) }
                    val (recH, recR, recA) = HevyExerciseInference.inferArmPositions(activeEx.name)
                    val targetEx = if (activeEx.catalogKey == null) {
                        repo.localDb.updateExercise(
                            exerciseId = activeEx.id,
                            accessory = accessory,
                            recommendedHeight = if (activeEx.recommendedHeight == 4 && activeEx.recommendedRotation == 2 && activeEx.recommendedAngle == 1) recH else null,
                            recommendedRotation = if (activeEx.recommendedHeight == 4 && activeEx.recommendedRotation == 2 && activeEx.recommendedAngle == 1) recR else null,
                            recommendedAngle = if (activeEx.recommendedHeight == 4 && activeEx.recommendedRotation == 2 && activeEx.recommendedAngle == 1) recA else null,
                            place = ExerciseFields.PLACE_TONAL
                        ) ?: activeEx
                    } else {
                        val candidateName = "${activeEx.name} ($label)"
                        repo.uiStateFlow.value.exercises.firstOrNull {
                            !OffTonal.isOffTonal(it) && it.name.equals(candidateName, ignoreCase = true)
                        } ?: repo.localDb.createExercise(
                            name = candidateName,
                            muscleGroup = activeEx.muscleGroup,
                            accessory = accessory,
                            recommendedHeight = activeEx.recommendedHeight,
                            recommendedRotation = activeEx.recommendedRotation,
                            recommendedAngle = activeEx.recommendedAngle,
                            unilateral = activeEx.unilateral,
                            notes = activeEx.notes,
                            muscleGroups = activeEx.muscleGroups,
                            place = ExerciseFields.PLACE_TONAL,
                            sides = activeEx.sides,
                            tracking = activeEx.tracking
                        )
                    }
                    targetExId = targetEx.id
                    repo.refreshAppState()
                    repo.notifyDirtySync()
                    repo.emitLocalBroadcast("exercises_updated")
                }
                if (targetExId != null && !repo.isWeightCurrentlyEngaged() && isOpenedStepStillActive()) {
                    repo.swapActiveRoutineExercise(
                        newExerciseId = targetExId,
                        newTargetWeightLb = targetWeightLb,
                        expectedSteps = openedStepsRef,
                        expectedStepIdx = openedStepIdx
                    )
                }
                if (isAdded) {
                    val nice = accessory.lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) }
                    Toast.makeText(requireContext(), "Switched to On-Tonal ($nice)", Toast.LENGTH_SHORT).show()
                    dismissAllowingStateLoss()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                busy = false
                if (isAdded) {
                    Toast.makeText(requireContext(), t.message ?: "Failed to switch attachment", Toast.LENGTH_LONG).show()
                    renderContent()
                }
            }
        }
    }

    private fun chooseOffTonal(activeEx: Exercise?, mapping: HevyExerciseMapping?) {
        if (repo.isWeightCurrentlyEngaged()) {
            dismissAllowingStateLoss()
            return
        }
        if (OffTonal.isOffTonal(activeEx)) {
            dismissAllowingStateLoss()
            return
        }
        busy = true
        renderContent()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (mapping != null) {
                    val updated = repo.localHevyClient.updateMapping(
                        hevyTemplateId = mapping.hevyTemplateId,
                        isOffTonal = true
                    )
                    repo.refreshAppState()
                    repo.notifyDirtySync()
                    repo.emitLocalBroadcast("exercises_updated")
                    repo.emitLocalBroadcast("templates_updated")
                    val targetExId = updated.swonalExerciseId
                    if (targetExId != null && !repo.isWeightCurrentlyEngaged() && isOpenedStepStillActive()) {
                        repo.swapActiveRoutineExercise(
                            newExerciseId = targetExId,
                            newTargetWeightLb = updated.lastWeightLb,
                            expectedSteps = openedStepsRef,
                            expectedStepIdx = openedStepIdx
                        )
                    }
                } else if (activeEx != null) {
                    // Non-Hevy routine exercise: create/find an off-Tonal variant so built-in catalog stays intact.
                    val existingOff = repo.uiStateFlow.value.exercises.firstOrNull {
                        OffTonal.isOffTonal(it) && it.name.equals("${activeEx.name} (Off-Tonal)", ignoreCase = true)
                    }
                    val offEx = existingOff ?: repo.localDb.createExercise(
                        name = "${activeEx.name} (Off-Tonal)",
                        muscleGroup = activeEx.muscleGroup,
                        accessory = if (activeEx.accessory.equals(Accessories.BODYWEIGHT, ignoreCase = true)) Accessories.BODYWEIGHT else Accessories.HANDLES,
                        unilateral = activeEx.unilateral,
                        notes = activeEx.notes,
                        muscleGroups = activeEx.muscleGroups,
                        place = ExerciseFields.PLACE_OFF_TONAL,
                        sides = activeEx.sides,
                        tracking = activeEx.tracking
                    )
                    repo.refreshAppState()
                    repo.notifyDirtySync()
                    if (!repo.isWeightCurrentlyEngaged() && isOpenedStepStillActive()) {
                        repo.swapActiveRoutineExercise(
                            newExerciseId = offEx.id,
                            expectedSteps = openedStepsRef,
                            expectedStepIdx = openedStepIdx
                        )
                    }
                }
                if (isAdded) {
                    Toast.makeText(requireContext(), "Switched to Off-Tonal (cables stay off)", Toast.LENGTH_SHORT).show()
                    dismissAllowingStateLoss()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                busy = false
                if (isAdded) {
                    Toast.makeText(requireContext(), t.message ?: "Failed to switch to Off-Tonal", Toast.LENGTH_LONG).show()
                    renderContent()
                }
            }
        }
    }

    private fun chooseTonalAlternative(alt: Exercise, mapping: HevyExerciseMapping?, weightMode: String) {
        if (repo.isWeightCurrentlyEngaged()) {
            dismissAllowingStateLoss()
            return
        }
        busy = true
        renderContent()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                var targetWeightLb: Double? = null
                if (mapping != null) {
                    val updated = repo.localHevyClient.updateMapping(
                        hevyTemplateId = mapping.hevyTemplateId,
                        swonalExerciseId = alt.id,
                        updateSwonalExerciseId = true,
                        isOffTonal = false,
                        weightMode = weightMode
                    )
                    targetWeightLb = updated.lastWeightLb
                    repo.refreshAppState()
                    repo.notifyDirtySync()
                    repo.emitLocalBroadcast("exercises_updated")
                    repo.emitLocalBroadcast("templates_updated")
                }
                if (!repo.isWeightCurrentlyEngaged() && isOpenedStepStillActive()) {
                    repo.swapActiveRoutineExercise(
                        newExerciseId = alt.id,
                        newTargetWeightLb = targetWeightLb,
                        expectedSteps = openedStepsRef,
                        expectedStepIdx = openedStepIdx
                    )
                }
                if (isAdded) {
                    Toast.makeText(requireContext(), "Swapped to ${alt.name} (${alt.accessory})", Toast.LENGTH_SHORT).show()
                    dismissAllowingStateLoss()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                busy = false
                if (isAdded) {
                    Toast.makeText(requireContext(), t.message ?: "Failed to swap exercise", Toast.LENGTH_LONG).show()
                    renderContent()
                }
            }
        }
    }

    private fun updateHevyWeightMode(mapping: HevyExerciseMapping, nextMode: String) {
        if (repo.isWeightCurrentlyEngaged()) {
            dismissAllowingStateLoss()
            return
        }
        busy = true
        renderContent()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val updated = repo.localHevyClient.updateMapping(
                    hevyTemplateId = mapping.hevyTemplateId,
                    weightMode = nextMode
                )
                currentMapping = updated
                repo.refreshAppState()
                repo.notifyDirtySync()
                repo.emitLocalBroadcast("templates_updated")
                val exId = updated.swonalExerciseId
                if (exId != null && !repo.isWeightCurrentlyEngaged() && isOpenedStepStillActive()) {
                    repo.swapActiveRoutineExercise(
                        newExerciseId = exId,
                        newTargetWeightLb = updated.lastWeightLb,
                        expectedSteps = openedStepsRef,
                        expectedStepIdx = openedStepIdx
                    )
                    // Update openedStepsRef so subsequent weight-mode toggles in the same open dialog stay valid.
                    openedStepsRef = repo.uiStateFlow.value.routineSteps
                }
                busy = false
                if (isAdded) renderContent()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                busy = false
                if (isAdded) {
                    Toast.makeText(requireContext(), t.message ?: "Failed to update weight mode", Toast.LENGTH_LONG).show()
                    renderContent()
                }
            }
        }
    }

    companion object {
        const val TAG = "routine_step_swap"
        private const val ARG_EXERCISE_ID = "exercise_id"

        fun newInstance(exerciseId: String): RoutineStepSwapDialog =
            RoutineStepSwapDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_EXERCISE_ID, exerciseId)
                }
            }
    }
}
