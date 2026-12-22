package com.swonal.kiosk.ui.dialogs

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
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
import com.swonal.kiosk.model.WorkoutBlockItem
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

    private data class DraftItem(
        var exerciseId: String,
        var sets: Int = 3,
        var targetReps: Int = 10,
        var targetWeightDisplay: Double = 45.0,
        /**
         * The canonical lb the step was saved with, or null for a new step: saved again as is while
         * [targetWeightDisplay] still shows it ([Units.routineStepWeightLbToSave]).
         */
        val savedWeightLb: Double? = null,
        var mode: String = "standard",
        var modifierPct: Int = 0,
        /** HANDLES / BAR / ROPE, or null to follow the lifter's default (then the exercise's own). */
        var accessory: String? = null,
        var autoWeight: Boolean = false,
        val setTargets: List<com.swonal.kiosk.model.SetTarget>? = null,
        val note: String? = null,
        val sourceSet: String? = null,
        val programLoadPct: Double? = null,
        val targetSeconds: Int? = null,
        /** Each set as Side 1 + Side 2; null = follow the exercise (one-side moves: yes). See [WorkoutBlockItem.perSide]. */
        var perSide: Boolean? = null
    ) {
        /** What of a program's prescription this item has, for [Units.perSideByDefault]. */
        fun prescription() = WorkoutBlockItem(
            exerciseId = exerciseId, setTargets = setTargets, sourceSet = sourceSet,
            // As saved: a load % goes when the lifter types a weight
            programLoadPct = programLoadPct.takeIf { autoWeight }, targetSeconds = targetSeconds
        )
    }

    private data class DraftBlock(
        var blockType: String = "STRAIGHT_SET",
        var restSeconds: Int = 60,
        val items: MutableList<DraftItem> = mutableListOf()
    )

    private var editingTemplateId: String? = null
    private var draftName: String = ""
    private var draftDescription: String = ""
    private val selectedDays = mutableSetOf<Int>()
    private val draftBlocks = mutableListOf<DraftBlock>()

    /**
     * The unit the drafts' weights are in: the active unit when the builder opened (the same unit
     * [saveRoutine] gets). The step labels and the keypad use it, so a lifter switch from the
     * Companion mid-edit doesn't relabel the drafts in another unit.
     */
    private var draftUnit = "LB"

    /**
     * Identifies this instance's drafts to the step keypad. Not saved: a recreated builder rebuilds its
     * drafts, gets a new token, and so refuses (and closes) a keypad opened for the old drafts.
     */
    internal val draftToken: String = UUID.randomUUID().toString()

    /** Set once [closeWithLibraryForWeight] has run, so a second call doesn't toast again. */
    private var closedForWeight = false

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
            parsed.forEach { blk ->
                draftBlocks += DraftBlock(
                    blockType = blk.blockType,
                    restSeconds = blk.restSeconds,
                    items = blk.items.map { item ->
                        DraftItem(
                            exerciseId = item.exerciseId,
                            sets = item.sets,
                            targetReps = item.targetReps,
                            targetWeightDisplay = Units.formatDisplayWeight(item.targetWeightLb, unit),
                            savedWeightLb = item.targetWeightLb,
                            mode = item.mode,
                            // What the motor command applies: a % saved above the mode's cap by
                            // another client shows (and saves) as the cap, not as a % never lifted.
                            modifierPct = Units.effectiveModifierPct(item.mode, item.modifierPct),
                            accessory = Accessories.normalize(item.accessory),
                            autoWeight = item.autoWeight,
                            setTargets = item.setTargets, note = item.note,
                            sourceSet = item.sourceSet,
                            programLoadPct = item.programLoadPct,
                            targetSeconds = item.targetSeconds,
                            perSide = item.perSide
                        )
                    }.toMutableList()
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
                        DraftItem(
                            exerciseId = firstEx,
                            targetWeightDisplay = Units.formatDisplayWeight(
                                repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB), unit
                            ),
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
            typeface = SwonalFonts.interExtraBold(requireContext())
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
                        DraftItem(
                            exerciseId = defaultEx,
                            targetWeightDisplay = Units.formatDisplayWeight(
                                repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB), unit
                            ),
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
            saveRoutine(unit)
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
                typeface = SwonalFonts.interBold(requireContext())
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
                    itemRow.addView(makeSectionLabel("$exName · ${item.sets} sets"))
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
                        item.exerciseId = chosenId
                        // A pick made for the previous move doesn't carry over: the new one follows its own sides.
                        item.perSide = null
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
                    nameRow.addView(makePillButton("Remove") {
                        blk.items.removeAt(iIdx)
                        renderBlocks()
                    }.apply {
                        textSize = 10.5f
                        setTextColor(p.criticalText)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
                    })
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
                val weightLabel =
                    if (item.autoWeight) "AUTO" else "${RoutineStepKeypad.formatDisplay(item.targetWeightDisplay)} $unit"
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
                        blk.items += DraftItem(
                            exerciseId = chosenId,
                            targetWeightDisplay = Units.formatDisplayWeight(
                                repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB), unit
                            ),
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
    private fun openKeypad(field: RoutineStepField, bIdx: Int, iIdx: Int, item: DraftItem?, name: String) {
        if (!isAdded) return
        val value = when (field) {
            RoutineStepField.WEIGHT -> item?.targetWeightDisplay
            RoutineStepField.SETS -> item?.sets?.toDouble()
            RoutineStepField.REPS -> item?.targetReps?.toDouble()
            RoutineStepField.REST -> draftBlocks.getOrNull(bIdx)?.restSeconds?.coerceAtLeast(0)?.toDouble()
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
            offerAuto = repo.uiStateFlow.value.autoAdjustWeights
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
            val what = if (result.field == RoutineStepField.REST) "block" else "step"
            Toast.makeText(requireContext(), "That $what changed, so the new value wasn't used", Toast.LENGTH_SHORT).show()
            return
        }
        if (result.field == RoutineStepField.REST) {
            (block ?: return).restSeconds = result.value.toInt()
        } else {
            val step = item ?: return
            when (result.field) {
                RoutineStepField.SETS -> step.sets = result.value.toInt()
                RoutineStepField.REPS -> step.targetReps = result.value.toInt()
                RoutineStepField.WEIGHT -> {
                    // AUTO keeps the step's weight; a number makes the step fixed at it.
                    step.autoWeight = result.auto
                    if (!result.auto) step.targetWeightDisplay = result.value
                }
                RoutineStepField.REST -> Unit // handled above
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

    private fun makeAccessoryPill(item: DraftItem, exerciseAccessory: String, userDefault: String?): TextView {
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

    private fun saveRoutine(unit: String) {
        val cleanName = draftName.trim()
        if (cleanName.isEmpty()) {
            Toast.makeText(requireContext(), "Enter a routine name", Toast.LENGTH_SHORT).show()
            return
        }
        val uid = repo.uiStateFlow.value.activeUser?.id ?: return
        val blocks = draftBlocks.mapNotNull { blk ->
            val validItems = blk.items.filter { it.exerciseId.isNotBlank() }.map { item ->
                WorkoutBlockItem(
                    exerciseId = item.exerciseId,
                    sets = item.setTargets?.size ?: item.sets.coerceIn(1, 20),
                    setTargets = item.setTargets, note = item.note,
                    targetReps = item.targetReps.coerceIn(1, 200),
                    mode = item.mode,
                    modifierPct = Units.routineItemModifierPct(item.mode, item.modifierPct),
                    // In canonical lb (saved with CANONICAL_UNIT below). AUTO items store 45 lb as the
                    // first-time weight for lifters with Auto-Adjust OFF (and for clients that don't
                    // know the flag).
                    targetWeightLb = if (item.autoWeight) {
                        if (item.programLoadPct != null) Units.MIN_WEIGHT_LB else AutoAdjust.FIXED_DEFAULT_WEIGHT_LB
                    } else {
                        Units.routineStepWeightLbToSave(item.targetWeightDisplay, unit, item.savedWeightLb)
                    },
                    accessory = Accessories.normalize(item.accessory),
                    autoWeight = item.autoWeight,
                    sourceSet = item.sourceSet,
                    programLoadPct = item.programLoadPct.takeIf { item.autoWeight },
                    targetSeconds = item.targetSeconds,
                    perSide = item.perSide
                )
            }
            if (validItems.isEmpty()) null else WorkoutBlock(blk.blockType, blk.restSeconds, validItems)
        }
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

        /** How faint a step button is while it can't be tapped (the assist when the mode can't take one). */
        private const val DISABLED_STEPPER_ALPHA = 0.35f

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
