package com.swonal.kiosk.ui.dialogs

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.R
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.AutoAdjust
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.PerSide
import com.swonal.kiosk.model.RestTimerSettings
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Native Kiosk Routine Builder Dialog (100% offline-first):
 * - Create, Edit, and Delete custom multi-block routines (Straight Set / Superset / Circuit)
 * - 7-day schedule pills, exercise selector with muscle filter, sets/reps/weight/mode controls
 * - Per-exercise accessory pick (Handles / Bar / Rope), or "Default" to follow the lifter's setting
 */
class RoutineBuilderDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 660

    var onSaved: (() -> Unit)? = null

    private data class DraftBlock(
        var blockType: String = "STRAIGHT_SET",
        var restSeconds: Int = 60,
        /** Null: none, the block before keeps its rest. 0 (from the API): no break at all. */
        var setupSeconds: Int? = null,
        val items: MutableList<RoutineStepDraft> = mutableListOf()
    )

    private var editingTemplateId: String? = null
    private var draftName: String = ""
    private var draftDescription: String = ""
    private val selectedDays = mutableSetOf<Int>()
    private val draftBlocks = mutableListOf<DraftBlock>()
    /** What the plan wrote for the coach about the whole routine; kept as is, also when its first block goes ([WorkoutBlock.coachDays]). */
    private var draftCoachDays: List<com.swonal.kiosk.model.CoachDay>? = null

    /**
     * The unit the drafts' weights are shown and typed in: the active unit when the builder opened (the
     * drafts themselves hold per-arm lb). The step labels and the keypad use it, so a lifter switch from
     * the Companion mid-edit doesn't relabel the drafts in another unit.
     */
    private var draftUnit = "LB"

    /**
     * Identifies this instance's drafts to the step keypad. Not saved: a recreated builder rebuilds its
     * drafts, gets a new token, and so refuses (and closes) a keypad opened for the old drafts.
     */
    internal val draftToken: String = UUID.randomUUID().toString()

    /** Set once [closeWithLibraryForWeight] has run, so a second call doesn't toast again. */
    private var closedForWeight = false

    /** When Remove last took an item out of a block (uptime), for the double-tap guard. */
    private var lastItemRemovedAtMs = 0L

    private lateinit var blocksContainer: LinearLayout
    private lateinit var scheduleContainer: LinearLayout

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ui = repo.uiStateFlow.value
        val unit = ui.activeUnit
        draftUnit = unit
        editingTemplateId = arguments?.getString(ARG_TEMPLATE_ID)?.takeIf { it.isNotBlank() }
        val existing = editingTemplateId?.let { tid -> ui.templates.firstOrNull { it.id == tid } }

        if (existing != null && draftBlocks.isEmpty()) {
            draftName = existing.name
            draftDescription = existing.description.orEmpty()
            selectedDays.addAll(existing.scheduleDays)
            val parsed = existing.blocks.ifEmpty {
                runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(existing.blocksJson) }.getOrDefault(emptyList())
            }
            draftCoachDays = parsed.firstOrNull()?.coachDays
            parsed.forEach { blk ->
                draftBlocks += DraftBlock(
                    blockType = blk.blockType,
                    restSeconds = blk.restSeconds,
                    setupSeconds = blk.setupSeconds?.takeIf { it > 0 },
                    items = blk.items.map { RoutineStepDraft.fromSaved(it) }.toMutableList()
                )
            }
        }
        if (draftBlocks.isEmpty()) {
            val firstEx = ui.exercises.firstOrNull()?.id.orEmpty()
            draftBlocks += DraftBlock(
                blockType = "STRAIGHT_SET",
                restSeconds = repo.uiStateFlow.value.restTimerPrefs.defaultSec,
                items = if (firstEx.isNotEmpty()) {
                    mutableListOf(
                        RoutineStepDraft(
                            exerciseId = firstEx,
                            targetWeightLb = repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB),
                            autoWeight = repo.uiStateFlow.value.autoAdjustWeights
                        )
                    )
                } else {
                    mutableListOf()
                }
            )
        }

        val root = createCardRoot(18)
        root.addView(createDialogHeader(if (existing != null) "Edit Routine" else "New Routine"))

        val body = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }

        body.addView(makeSectionLabel("Routine Details"))
        val nameInput = makeInput("Routine Name (e.g. Push Power)", draftName).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                bottomMargin = dp(8)
            }
            addTextChangedListener(simpleWatcher { draftName = it })
        }
        val descInput = makeInput("Notes / Focus (optional)", draftDescription).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                bottomMargin = dp(8)
            }
            addTextChangedListener(simpleWatcher { draftDescription = it })
        }
        body.addView(nameInput)
        body.addView(descInput)

        body.addView(makeSectionLabel("Weekly Schedule"))
        scheduleContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        body.addView(scheduleContainer)
        renderScheduleRow()

        val blockHeader = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        blockHeader.addView(TextView(requireContext()).apply {
            text = "WORKOUT BLOCKS (${unit})"
            textSize = 11f
            letterSpacing = 0.08f
            typeface = SwonalFonts.sansExtraBold(requireContext())
            setTextColor(palette.textMuted)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        blockHeader.addView(makePillButton("+ Add Block", active = true) {
            val defaultEx = repo.uiStateFlow.value.exercises.firstOrNull()?.id.orEmpty()
            draftBlocks += DraftBlock(
                blockType = "STRAIGHT_SET",
                restSeconds = repo.uiStateFlow.value.restTimerPrefs.defaultSec,
                items = if (defaultEx.isNotEmpty()) {
                    mutableListOf(
                        RoutineStepDraft(
                            exerciseId = defaultEx,
                            targetWeightLb = repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB),
                            autoWeight = repo.uiStateFlow.value.autoAdjustWeights
                        )
                    )
                } else {
                    mutableListOf()
                }
            )
            renderBlocks()
        }.apply {
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
        })
        body.addView(blockHeader)

        blocksContainer = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        body.addView(blocksContainer)
        renderBlocks()

        root.addView(wrapScrollable(body, 480))

        val footer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        if (existing != null) {
            footer.addView(makePillButton("Delete") {
                AlertDialog.Builder(requireContext())
                    .setTitle("Delete '${existing.name}'?")
                    .setMessage("This removes the saved routine from your library. To only hide it from the list, use Archive in the Workout Library instead.")
                    .setPositiveButton("Delete") { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            repo.localEngine.deleteTemplate(existing.id)
                            repo.refreshAppState()
                            repo.notifyDirtySync()
                            onSaved?.invoke()
                            dismiss()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }.apply {
                setTextColor(palette.criticalText)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
                    marginEnd = dp(8)
                }
            })
        }
        footer.addView(makeAccentButton(if (existing != null) "Save Changes" else "Create Routine") {
            saveRoutine()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
        })
        root.addView(footer)

        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // The step keypad is a child dialog; its result is applied while this view lives.
        childFragmentManager.setFragmentResultListener(RoutineStepKeypadDialog.REQUEST_KEY, viewLifecycleOwner) { _, result ->
            applyKeypadResult(result)
        }
    }

    private fun renderScheduleRow() {
        val p = palette
        val d = resources.displayMetrics.density
        val labels = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        scheduleContainer.removeAllViews()
        labels.forEachIndexed { dayIdx, label ->
            val active = dayIdx in selectedDays
            scheduleContainer.addView(TextView(requireContext()).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                typeface = SwonalFonts.monoBold(requireContext())
                setTextColor(if (active) p.accentTextColor else p.textMuted)
                background = if (active) p.accentPillDrawable(d, 8f) else p.elevatedPillDrawable(d, 8f)
                layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                    if (dayIdx < labels.lastIndex) marginEnd = dp(4)
                }
                setOnClickListener {
                    if (active) selectedDays.remove(dayIdx) else selectedDays.add(dayIdx)
                    renderScheduleRow()
                }
            })
        }
    }

    private fun renderBlocks() {
        if (!isAdded) return
        val p = palette
        val d = resources.displayMetrics.density
        val ui = repo.uiStateFlow.value
        val unit = draftUnit
        val exMap = ui.exercises.associateBy { it.id }

        blocksContainer.removeAllViews()
        draftBlocks.forEachIndexed { bIdx, blk ->
            val card = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = p.elevatedPillDrawable(d, 12f, interactive = false)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }

            val topRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            val blockName = "Block ${bIdx + 1}"
            topRow.addView(TextView(requireContext()).apply {
                text = blockName
                textSize = 12.5f
                typeface = SwonalFonts.sansBold(requireContext())
                setTextColor(p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val blockTypes = listOf("STRAIGHT_SET", "SUPERSET", "CIRCUIT")
            topRow.addView(makePillButton(blk.blockType.replace('_', ' '), mono = true) {
                val cur = blockTypes.indexOf(blk.blockType)
                blk.blockType = blockTypes[(cur + 1) % blockTypes.size]
                renderBlocks()
            }.apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                    marginEnd = dp(6)
                }
            })
            topRow.addView(makePillButton(RestTimerSettings.builderLabel(blk.restSeconds), mono = true) {
                openKeypad(RoutineStepField.REST, bIdx, RoutineStepKeypad.NO_ITEM_INDEX, null, blockName)
            }.apply {
                textSize = 10.5f
                contentDescription =
                    typeNumberDescription("Rest", if (blk.restSeconds <= 0) "Off" else "${blk.restSeconds} seconds")
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                    marginEnd = dp(6)
                }
            })
            topRow.addView(makePillButton(if (blk.setupSeconds == null) "Setup Off" else "Setup ${blk.setupSeconds}s", mono = true) {
                openKeypad(RoutineStepField.SETUP, bIdx, RoutineStepKeypad.NO_ITEM_INDEX, null, blockName)
            }.apply {
                textSize = 10.5f
                contentDescription =
                    typeNumberDescription("Setup time", if (blk.setupSeconds == null) "Off" else "${blk.setupSeconds} seconds")
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                    marginEnd = dp(6)
                }
            })
            topRow.addView(makePillButton("Copy", mono = true) {
                duplicateBlock(bIdx)
            }.apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                    if (draftBlocks.size > 1) marginEnd = dp(6)
                }
            })
            if (draftBlocks.size > 1) {
                topRow.addView(makePillButton("✕") {
                    draftBlocks.removeAt(bIdx)
                    renderBlocks()
                }.apply {
                    textSize = 11f
                    setTextColor(p.criticalText)
                    layoutParams = LinearLayout.LayoutParams(dp(32), dp(30))
                })
            }
            card.addView(topRow)

            blk.items.forEachIndexed itemLoop@ { iIdx, item ->
                val exName = exMap[item.exerciseId]?.name ?: "Pick Exercise"
                val itemRow = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(6), dp(8), dp(8))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(6)
                    }
                }

                // A single reps/mode picker would silently overwrite a variable prescription.
                if (item.setTargets != null) {
                    val heading = makeSectionLabel("$exName · ${item.sets} sets")
                    if (blk.items.size > 1) {
                        // Its sets can't be edited here, but the item can still leave the block.
                        itemRow.addView(LinearLayout(requireContext()).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                topMargin = dp(10)
                                bottomMargin = dp(6)
                                marginEnd = dp(6)
                            })
                            addView(makeRemoveItemPill(blk, iIdx))
                        })
                    } else {
                        itemRow.addView(heading)
                    }
                    item.setTargets.forEachIndexed { n, target ->
                        val seconds = target.seconds ?: item.targetSeconds.takeIf { target.reps == null }
                        val reps = target.reps ?: if (target.seconds != null) 1 else item.targetReps
                        val details = listOfNotNull(
                            "$reps reps".takeIf { seconds == null || reps != 1 || target.reps != null },
                            seconds?.let { "$it sec" },
                            (target.programLoadPct ?: item.programLoadPct)?.let { "$it%" },
                            target.mode ?: item.mode, target.note ?: item.note)
                        itemRow.addView(makeSectionLabel("${n+1}. " + details.joinToString(" · ")))
                    }
                    card.addView(itemRow)
                    return@itemLoop
                }
                val nameRow = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(4)
                    }
                }
                nameRow.addView(makePillButton(exName) {
                    pickExercise { chosenId ->
                        // The step keeps its per-arm weight; the new move shows it as a bar total or not.
                        // A pick made for the previous move doesn't carry over: the new one follows its own sides.
                        // The same move picked again keeps it.
                        if (chosenId != item.exerciseId) item.perSide = null
                        item.exerciseId = chosenId
                        renderBlocks()
                    }
                }.apply {
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) }
                })
                val itemEx = exMap[item.exerciseId]
                // One-side moves run each set as Side 1 + Side 2; a pill can make it one side only.
                val oneSideMove = itemEx?.sides == ExerciseFields.SIDES_ONE_SIDE
                val splitsByDefault = Units.perSideByDefault(item.prescription(), oneSideMove)
                val showsSidesPick = PerSide.offersPick(item.perSide, oneSideMove)
                // Bodyweight moves take no attachment, so they get no picker (unless one was already saved).
                if (itemEx != null && (!itemEx.accessory.equals(Accessories.BODYWEIGHT, ignoreCase = true) || item.accessory != null)) {
                    nameRow.addView(makeAccessoryPill(item, itemEx.accessory, routineOwnerDefault()).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                            if (blk.items.size > 1 || showsSidesPick) marginEnd = dp(6)
                        }
                    })
                }
                if (showsSidesPick) {
                    val sidesLabel = PerSide.pickLabel(item.perSide, splitsByDefault)
                    nameRow.addView(makePillButton(sidesLabel, active = item.perSide != null) {
                        item.perSide = PerSide.togglePick(item.perSide, splitsByDefault)
                        renderBlocks()
                    }.apply {
                        textSize = 10.5f
                        contentDescription = "Sides: $sidesLabel. Tap to change."
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                            if (blk.items.size > 1) marginEnd = dp(6)
                        }
                    })
                }
                if (blk.items.size > 1) {
                    nameRow.addView(makeRemoveItemPill(blk, iIdx))
                }
                itemRow.addView(nameRow)

                // Sets, reps and weight open a keypad; weight mode, assist and % cycle on each tap. All
                // 48dp tall, the kiosk's touch-target minimum.
                val paramHeight = dp(48)
                val paramsRow = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                paramsRow.addView(makeStepperButton("${item.sets} sets", typeNumberDescription("Sets", "${item.sets}")) {
                    openKeypad(RoutineStepField.SETS, bIdx, iIdx, item, exName)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 1f).apply { marginEnd = dp(4) }
                })
                paramsRow.addView(makeStepperButton("${item.targetReps} reps", typeNumberDescription("Reps", "${item.targetReps}")) {
                    openKeypad(RoutineStepField.REPS, bIdx, iIdx, item, exName)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 1f).apply { marginEnd = dp(4) }
                })
                // Number and "TOTAL" from one reading of the library ([RoutineStepDraft]).
                val weightLabel = item.weightLabel(unit, item.isBarMove(ui.exercises))
                paramsRow.addView(makeStepperButton(weightLabel, typeNumberDescription("Weight", weightLabel)) {
                    openKeypad(RoutineStepField.WEIGHT, bIdx, iIdx, item, exName)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 1.2f).apply { marginEnd = dp(4) }
                })
                // Weight mode and assist: two buttons, one mode string (RoutineStepModes). The assist
                // button stays in place, dimmed, when the mode can't take one, so the row doesn't shift.
                val showsModifierPct = Units.modeSupportsModifier(item.mode)
                val modeLabel = RoutineStepModes.weightLabel(item.mode)
                paramsRow.addView(makeStepperButton(modeLabel, RoutineStepModes.weightDescription(item.mode)) {
                    val nextMode = RoutineStepModes.nextWeightMode(item.mode, ui.experimentalModesEnabled)
                    item.mode = nextMode
                    item.modifierPct = Units.routineModifierPctForModeChange(nextMode, item.modifierPct)
                    renderBlocks()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 1.4f).apply { marginEnd = dp(4) }
                })
                val takesAssist = RoutineStepModes.takesAssist(item.mode)
                val assistLabel = RoutineStepModes.assistLabel(item.mode)
                // Only the assist changes: the weight part, and so its %, stays as it is.
                paramsRow.addView(makeStepperButton(assistLabel, RoutineStepModes.assistDescription(item.mode)) {
                    item.mode = RoutineStepModes.nextAssistMode(item.mode)
                    renderBlocks()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 0.8f).apply {
                        if (showsModifierPct) marginEnd = dp(4)
                    }
                    if (!takesAssist) {
                        isEnabled = false
                        alpha = DISABLED_STEPPER_ALPHA
                    }
                })
                if (showsModifierPct) {
                    paramsRow.addView(makeStepperButton("+${item.modifierPct}%") {
                        item.modifierPct = Units.nextRoutineModifierPct(item.mode, item.modifierPct)
                        renderBlocks()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, paramHeight, 0.9f)
                    })
                }
                itemRow.addView(paramsRow)
                card.addView(itemRow)
            }

            card.addView(makePillButton("+ Add Exercise to Block") {
                val defaultEx = ui.exercises.firstOrNull()?.id.orEmpty()
                if (defaultEx.isNotEmpty()) {
                    pickExercise { chosenId ->
                        blk.items += RoutineStepDraft(
                            exerciseId = chosenId,
                            targetWeightLb = repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB),
                            autoWeight = repo.uiStateFlow.value.autoAdjustWeights
                        )
                        renderBlocks()
                    }
                }
            }.apply {
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)).apply {
                    topMargin = dp(2)
                }
            })

            blocksContainer.addView(card)
        }
    }

    /** Takes the item at [iIdx] out of [blk]. For blocks of two or more items: the last one leaves with its block (✕). */
    private fun makeRemoveItemPill(blk: DraftBlock, iIdx: Int): TextView = makePillButton("Remove") {
        // A removal redraws the rows, so the second tap of a double tap lands on the next item's new pill. The
        // time is kept on the dialog because the pill itself is replaced.
        val doubleTap = SystemClock.uptimeMillis() - lastItemRemovedAtMs < REMOVE_ITEM_GUARD_MS
        if (!doubleTap && blk.items.size > 1 && iIdx in blk.items.indices) {
            blk.items.removeAt(iIdx)
            renderBlocks()
            lastItemRemovedAtMs = SystemClock.uptimeMillis() // after the redraw, which takes part of the time
        }
    }.apply {
        textSize = 10.5f
        setTextColor(palette.criticalText)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
    }

    /** Inserts a deep copy of the block directly below the original, so it can be tweaked in place. */
    private fun duplicateBlock(bIdx: Int) {
        val src = draftBlocks.getOrNull(bIdx) ?: return
        draftBlocks.add(
            bIdx + 1,
            src.copy(items = src.items.map { it.copy() }.toMutableList())
        )
        renderBlocks()
        Toast.makeText(requireContext(), "Copied as Block ${bIdx + 2}", Toast.LENGTH_SHORT).show()
    }

    private fun makeStepperButton(label: String, description: String? = null, onClick: () -> Unit): TextView =
        makePillButton(label, mono = true, onClick = onClick).apply {
            textSize = 10.5f
            if (description != null) contentDescription = description
        }

    /** Spoken label of a builder button that opens the keypad, e.g. "Sets: 3. Tap to type a number." */
    private fun typeNumberDescription(name: String, value: String): String = "$name: $value. Tap to type a number."

    /**
     * Opens the keypad for [field] of the step [item] (block [bIdx], position [iIdx]), titled with
     * [name]; for [RoutineStepField.REST], of block [bIdx] itself ([item] null; a negative rest,
     * which the button shows as Off, opens as 0). Not while weight is engaged (the keypad would cover
     * WEIGHT OFF), and only one at a time.
     */
    private fun openKeypad(field: RoutineStepField, bIdx: Int, iIdx: Int, item: RoutineStepDraft?, name: String) {
        if (!isAdded) return
        // The keypad shows, takes and returns the weight under this one reading of the bar status.
        val bar = item != null && item.isBarMove(repo.uiStateFlow.value.exercises)
        val value = when (field) {
            RoutineStepField.WEIGHT -> item?.shownWeight(draftUnit, bar)
            RoutineStepField.SETS -> item?.sets?.toDouble()
            RoutineStepField.REPS -> item?.targetReps?.toDouble()
            RoutineStepField.REST -> draftBlocks.getOrNull(bIdx)?.restSeconds?.coerceAtLeast(0)?.toDouble()
            RoutineStepField.SETUP -> draftBlocks.getOrNull(bIdx)?.let { (it.setupSeconds ?: 0).toDouble() }
        } ?: return
        if (repo.isWeightCurrentlyEngaged()) {
            Toast.makeText(requireContext(), RoutineStepKeypad.weightOnMessage(field), Toast.LENGTH_SHORT).show()
            return
        }
        val fm = childFragmentManager
        if (fm.isStateSaved || fm.findFragmentByTag(RoutineStepKeypadDialog.TAG) != null) return
        RoutineStepKeypadDialog.newInstance(
            draftToken = draftToken,
            field = field,
            blockIndex = bIdx,
            itemIndex = iIdx,
            exerciseId = item?.exerciseId.orEmpty(),
            name = name,
            unit = draftUnit,
            value = value,
            auto = item?.autoWeight == true,
            offerAuto = repo.uiStateFlow.value.autoAdjustWeights,
            barTotal = bar
        ).showNow(fm, RoutineStepKeypadDialog.TAG)
    }

    /**
     * Puts a keypad value into the step (or, for rest, the block) it was opened for. Refused (and the
     * lifter told) unless [RoutineStepKeypad.fitsDrafts]: it was opened for these drafts ([draftToken])
     * and the block, or the step with the same exercise and unit, is still there.
     */
    private fun applyKeypadResult(bundle: Bundle) {
        if (!isAdded) return
        val result = RoutineStepKeypadDialog.readResult(bundle) ?: return
        val block = draftBlocks.getOrNull(result.blockIndex)
        val item = block?.items?.getOrNull(result.itemIndex)
        if (!RoutineStepKeypad.fitsDrafts(
                field = result.field,
                keypadToken = result.draftToken,
                builderToken = draftToken,
                blockExists = block != null,
                stepExerciseId = item?.exerciseId,
                resultExerciseId = result.exerciseId,
                resultUnit = result.unit,
                draftUnit = draftUnit
            )
        ) {
            val what = if (result.field.ofBlock) "block" else "step"
            Toast.makeText(requireContext(), "That $what changed, so the new value wasn't used", Toast.LENGTH_SHORT).show()
            return
        }
        if (result.field == RoutineStepField.REST) {
            (block ?: return).restSeconds = result.value.toInt()
        } else if (result.field == RoutineStepField.SETUP) {
            // 0 = no setup time: the rest after the block before stays
            (block ?: return).setupSeconds = result.value.toInt().takeIf { it > 0 }
        } else {
            val step = item ?: return
            when (result.field) {
                RoutineStepField.SETS -> step.sets = result.value.toInt()
                RoutineStepField.REPS -> step.targetReps = result.value.toInt()
                RoutineStepField.WEIGHT -> {
                    // AUTO keeps the step's weight; a number makes the step fixed at it, read as the keypad
                    // showed it (a bar total or per arm). Refused if the move became, or stopped being, a bar
                    // move while the keypad was open.
                    val barNow = step.isBarMove(repo.uiStateFlow.value.exercises)
                    if (!step.applyWeightEntry(result.value, draftUnit, result.auto, result.barTotal, barNow, repo.uiStateFlow.value.weightLimits)) {
                        Toast.makeText(requireContext(), BAR_STATUS_CHANGED_MESSAGE, Toast.LENGTH_SHORT).show()
                    }
                }
                RoutineStepField.REST, RoutineStepField.SETUP -> Unit // handled above
            }
        }
        renderBlocks()
    }

    /**
     * Weight engaged while the keypad was open: closes this builder and the Workout Library under
     * it (same fragment manager), so WEIGHT OFF is exposed. Unsaved edits are lost; a toast says so.
     */
    internal fun closeWithLibraryForWeight() {
        if (closedForWeight || !isAdded || isRemoving) return
        closedForWeight = true
        val fm = parentFragmentManager
        val appContext = requireContext().applicationContext
        dismissAllowingStateLoss()
        fm.fragments.filterIsInstance<WorkoutLibraryDialog>()
            .filter { it.isAdded && !it.isRemoving }
            .forEach { it.dismissAllowingStateLoss() }
        Toast.makeText(appContext, "Weight turned on, so the routine builder closed without saving", Toast.LENGTH_LONG).show()
    }

    /**
     * Tapping cycles Default -> HANDLES -> BAR -> ROPE -> Default. "Default" shows what the item will
     * use right now (the lifter's default, else the exercise's own), so the choice is never hidden.
     */
    /**
     * The default a "Default" pick resolves to when this routine runs: its owner's (a routine runs
     * for the lifter it belongs to), or the active lifter's for a new routine, which saves as theirs.
     */
    private fun routineOwnerDefault(): String? {
        val ui = repo.uiStateFlow.value
        val owner = editingTemplateId?.let { tid -> ui.templates.firstOrNull { it.id == tid }?.userId } ?: ui.activeUser?.id
        return owner?.let { ui.preferredAccessories[it] }
    }

    private fun makeAccessoryPill(item: RoutineStepDraft, exerciseAccessory: String, userDefault: String?): TextView {
        val picked = Accessories.normalize(item.accessory)
        val label = picked ?: "Default · ${Accessories.resolve(exerciseAccessory, null, userDefault)}"
        return makePillButton(label, active = picked != null, mono = true) {
            item.accessory = Accessories.cycle(item.accessory)
            renderBlocks()
        }.apply {
            textSize = 10.5f
            contentDescription = "Accessory: $label. Tap to change."
        }
    }

    private fun pickExercise(onChosen: (String) -> Unit) {
        val exercises = repo.uiStateFlow.value.exercises
        if (exercises.isEmpty()) return
        val names = exercises.map { "${it.name} (${it.muscleGroup})" }.toTypedArray()
        val builder = AlertDialog.Builder(requireContext())
        var picker: AlertDialog? = null
        builder
            .setCustomTitle(makePickerTitle(builder, "Select Exercise") { picker?.dismiss() })
            .setItems(names) { _, which ->
                exercises.getOrNull(which)?.let { onChosen(it.id) }
            }
        picker = builder.show()
    }

    /**
     * Title row for a system AlertDialog with an X close button on the right.
     * Colors come from the AlertDialog's own theme so the title and X match the
     * dialog's light/dark background.
     */
    private fun makePickerTitle(builder: AlertDialog.Builder, title: String, onClose: () -> Unit): View {
        val ctx = builder.context
        val attrs = ctx.obtainStyledAttributes(
            intArrayOf(android.R.attr.textColorPrimary, android.R.attr.selectableItemBackgroundBorderless)
        )
        val textColor = attrs.getColor(0, Color.BLACK)
        val closeBackground = attrs.getDrawable(1)
        attrs.recycle()

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(14), dp(12), dp(4))
            addView(TextView(ctx).apply {
                text = title
                textSize = 20f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(textColor)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(textColor)
                background = closeBackground
                contentDescription = "Close"
                isClickable = true
                isFocusable = true
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                setOnClickListener { onClose() }
            })
        }
    }

    private fun saveRoutine() {
        val cleanName = draftName.trim()
        if (cleanName.isEmpty()) {
            Toast.makeText(requireContext(), "Enter a routine name", Toast.LENGTH_SHORT).show()
            return
        }
        val uid = repo.uiStateFlow.value.activeUser?.id ?: return
        // The routine's own lines sit on its first block, whichever that is now
        val blocks = draftBlocks.mapNotNull { blk ->
            // Each step's per-arm lb as it is held: saving never reads the library, so a move that became, or
            // stopped being, a bar move since a weight was shown can't change what is saved ([RoutineStepDraft]).
            val validItems = blk.items.filter { it.exerciseId.isNotBlank() }.map { it.toBlockItem() }
            if (validItems.isEmpty()) null else WorkoutBlock(
                blk.blockType, blk.restSeconds, validItems, setupSeconds = blk.setupSeconds
            )
        }.mapIndexed { i, b -> if (i == 0) b.copy(coachDays = draftCoachDays) else b }
        if (blocks.isEmpty()) {
            Toast.makeText(requireContext(), "Add at least one exercise", Toast.LENGTH_SHORT).show()
            return
        }

        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val tid = editingTemplateId
                if (tid != null) {
                    repo.localEngine.updateTemplate(
                        templateId = tid,
                        name = cleanName,
                        description = draftDescription.trim().ifEmpty { null },
                        blocks = blocks,
                        unit = CANONICAL_UNIT,
                        scheduleDays = selectedDays.sorted()
                    )
                } else {
                    repo.localEngine.createTemplate(
                        userId = uid,
                        name = cleanName,
                        description = draftDescription.trim().ifEmpty { null },
                        blocks = blocks,
                        unit = CANONICAL_UNIT,
                        scheduleDays = selectedDays.sorted()
                    )
                }
            }.onSuccess {
                repo.refreshAppState()
                repo.notifyDirtySync()
                Toast.makeText(requireContext(), "Routine '$cleanName' saved", Toast.LENGTH_SHORT).show()
                onSaved?.invoke()
                dismiss()
            }.onFailure { err ->
                Toast.makeText(requireContext(), err.message ?: "Failed to save routine", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun simpleWatcher(onUpdate: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            onUpdate(s?.toString().orEmpty())
        }
    }

    companion object {
        private const val ARG_TEMPLATE_ID = "template_id"

        /** The unit the engine gets with the saved steps: each step's weight is converted to canonical lb first. */
        private const val CANONICAL_UNIT = "LB"

        /** Toast when a step's move became, or stopped being, a bar move while its weight keypad was open. */
        internal const val BAR_STATUS_CHANGED_MESSAGE =
            "That step's move changed to or from a Smart Bar move, so the new weight wasn't used"

        /** How faint a step button is while it can't be tapped (the assist when the mode can't take one). */
        private const val DISABLED_STEPPER_ALPHA = 0.35f

        /** Longer than a double tap (Android counts one up to 300 ms), short enough to remove several items in a row. */
        private const val REMOVE_ITEM_GUARD_MS = 400L

        fun newInstance(templateId: String? = null, onSaved: (() -> Unit)? = null): RoutineBuilderDialog {
            return RoutineBuilderDialog().apply {
                this.onSaved = onSaved
                arguments = Bundle().apply {
                    if (!templateId.isNullOrBlank()) putString(ARG_TEMPLATE_ID, templateId)
                }
            }
        }
    }
}
