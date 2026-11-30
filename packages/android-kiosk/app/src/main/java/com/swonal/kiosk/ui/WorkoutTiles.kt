package com.swonal.kiosk.ui

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import com.google.android.material.chip.Chip
import com.swonal.kiosk.R
import com.swonal.kiosk.databinding.ActivityKioskBinding
import kotlin.math.abs

class WorkoutTiles(
    private val binding: ActivityKioskBinding,
    private val onChanged: () -> Unit = {}
) {
    private enum class Tile(val key: String, val label: Int) {
        TOOLBAR("toolbar", R.string.workout_tile_toolbar),
        EXERCISE("exercise", R.string.workout_tile_exercise),
        NAVIGATION("navigation", R.string.workout_tile_navigation),
        DEMO("demo", R.string.workout_tile_demo),
        CABLES("cables", R.string.workout_tile_cables),
        LOAD("load", R.string.workout_tile_load),
        STEPPERS("steppers", R.string.workout_tile_steppers),
        RECORDS("records", R.string.workout_tile_records),
        SYMMETRY("symmetry", R.string.workout_tile_symmetry),
        VELOCITY("velocity", R.string.workout_tile_velocity),
        REPS("reps", R.string.workout_tile_reps),
        SET_ACTIONS("set_actions", R.string.workout_tile_set_actions),
        UP_NEXT("up_next", R.string.workout_tile_up_next),
        MODE_HINT("mode_hint", R.string.workout_tile_mode_hint),
        MODES("modes", R.string.workout_tile_modes),
        COACH("coach", R.string.workout_tile_coach),
        AUDIO("audio", R.string.workout_tile_audio)
    }

    private val context = binding.root.context
    private val preferences = context.getSharedPreferences("workout_tiles", Context.MODE_PRIVATE)
    private var profileKey = "trainer"
    private val byKey = Tile.values().associateBy { it.key }
    private val defaultOrder = byKey.keys.toList()
    private val arrangement = WorkoutTilesOrder(binding)
    private var hidden = loadHidden()
    private var order = loadOrder()
    private var weightEngaged = false
    private var telemetryAvailable = false
    private var coachAvailable = false
    private var musicAvailable = false
    private var editor: AlertDialog? = null
    private val editChip = Chip(context).apply {
        setText(R.string.workout_edit_tiles)
        setOnClickListener { showEditor() }
        binding.tileRestoreStrip.addView(this)
    }
    private val restoreChips = Tile.values().associateWith { tile ->
        val chip = Chip(context).apply {
            text = context.getString(tile.label)
            contentDescription = context.getString(R.string.workout_tile_restore, text)
            isCheckable = false
            setEnsureMinTouchTargetSize(true)
            setChipIconResource(R.drawable.ic_chevron_right)
            chipIconTint = textColors
            isChipIconVisible = true
            setOnClickListener { saveHidden(hidden - tile.key) }
            val swipe = WorkoutTilesSwipe(this, restore = true, profile = { profileKey }) { { performClick(); Unit } }
            setOnTouchListener { _, event -> swipe.dispatch(event, ::onTouchEvent) }
        }
        binding.tileRestoreStrip.addView(chip)
        chip
    }

    init {
        val profile = { profileKey }
        fun hide(tile: Tile): () -> Unit = { saveHidden(hidden + tile.key) }

        fun metricAt(x: Float): View {
            // Include the card padding and divider, even when just one metric is visible.
            val symmetry = binding.symmetryTile
            val velocity = binding.velocityTile
            fun distance(view: View) = abs(x - (view.left + view.right) / 2f)
            val chooseSymmetry = symmetry.isShown && (!velocity.isShown || distance(symmetry) <= distance(velocity))
            return if (chooseSymmetry) symmetry else velocity
        }
        binding.telemetryStrip.onTileSwipe(profile, feedbackView = ::metricAt) { x ->
            hide(if (metricAt(x) === binding.symmetryTile) Tile.SYMMETRY else Tile.VELOCITY)
        }
        for (cable in listOf(binding.leftCableBar, binding.rightCableBar)) {
            val swipe = WorkoutTilesSwipe(cable, restore = false, profile = profile) { hide(Tile.CABLES) }
            cable.setOnTouchListener { _, event -> swipe.dispatch(event, cable::onTouchEvent) }
        }
        binding.topStatusBar.onTileSwipe(profile, binding.profilePillsContainer.parent as View) { hide(Tile.TOOLBAR) }
        binding.exerciseHeaderCard.onTileSwipe(profile) { hide(Tile.EXERCISE) }
        binding.btnPrevExercise.onTileSwipe(profile) { hide(Tile.NAVIGATION) }
        binding.btnNextExercise.onTileSwipe(profile) { hide(Tile.NAVIGATION) }
        binding.loadTileHandle.setOnClickListener { showEditor() }
        binding.loadTileHandle.onTileSwipe(profile, enabled = { !weightEngaged }, feedbackView = { binding.loadDialFrame }) { hide(Tile.LOAD) }
        binding.weightSteppers.onTileSwipe(profile) { hide(Tile.STEPPERS) }
        binding.completedRepsTile.onTileSwipe(profile) { hide(Tile.REPS) }
        binding.setActionsTile.onTileSwipe(profile) { hide(Tile.SET_ACTIONS) }
        binding.modeDescriptionTile.onTileSwipe(profile) { hide(Tile.MODE_HINT) }
        binding.resistanceModesTile.onTileSwipe(profile) { hide(Tile.MODES) }
        // When reordered, the metrics are independent rows outside the shared telemetry strip.
        // In the native layout the strip owns both metrics and their surrounding padding.
        binding.symmetryTile.onTileSwipe(profile, enabled = { arrangement.isCustom }) { hide(Tile.SYMMETRY) }
        binding.velocityTile.onTileSwipe(profile, enabled = { arrangement.isCustom }) { hide(Tile.VELOCITY) }
        binding.personalRecordsTile.onTileSwipe(profile) { hide(Tile.RECORDS) }
        binding.upNextCard.onTileSwipe(profile) { hide(Tile.UP_NEXT) }
        binding.inlineCoachRow.onTileSwipe(profile) { hide(Tile.COACH) }
        binding.musicDock.onTileSwipe(profile, binding.deviceVolumeSeek, binding.musicVolumeSeek) {
            hide(Tile.AUDIO)
        }
    }

    fun render(profileId: String?, telemetryAvailable: Boolean, coachAvailable: Boolean, musicAvailable: Boolean) {
        val key = profileId?.let { "profile:$it" } ?: "trainer"
        if (profileKey != key) {
            dismissEditor()
            profileKey = key
            hidden = loadHidden()
            order = loadOrder()
        }
        this.telemetryAvailable = telemetryAvailable
        this.coachAvailable = coachAvailable
        this.musicAvailable = musicAvailable
        applyLayout()
    }

    fun setWeightEngaged(engaged: Boolean) {
        if (weightEngaged != engaged) {
            weightEngaged = engaged
            applyLayout()
        }
    }

    fun showEditor() {
        if (editor?.isShowing == true) return
        val tiles = order.map(byKey::getValue)
        val labels = tiles.map { tile ->
            val name = context.getString(tile.label)
            when {
                (tile == Tile.SYMMETRY || tile == Tile.VELOCITY) && !telemetryAvailable ->
                    context.getString(R.string.workout_tile_telemetry_off, name)
                (tile == Tile.COACH && !coachAvailable) || (tile == Tile.AUDIO && !musicAvailable) ->
                    context.getString(R.string.workout_tile_needs_setup, name)
                else -> name
            }
        }.toTypedArray()
        val checked = BooleanArray(tiles.size) { tiles[it].key !in hidden }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.workout_edit_tiles)
            .setCustomTitle(LayoutInflater.from(context).inflate(R.layout.workout_tile_gesture_hint, null))
            .setMultiChoiceItems(labels, checked) { _, index, show ->
                val key = tiles[index].key
                saveHidden(if (show) hidden - key else hidden + key)
            }
            .setNeutralButton(R.string.workout_tiles_show_all) { _, _ ->
                saveHidden(emptySet())
            }
            .setNegativeButton(R.string.workout_arrange_tiles) { _, _ -> showArrangement() }
            .setPositiveButton(R.string.workout_tiles_done, null)
            .create()
        editor = dialog
        dialog.setOnDismissListener { if (editor === dialog) editor = null }
        dialog.show()
    }

    fun dismissEditor() {
        editor?.dismiss()
    }

    private fun loadHidden(): Set<String> =
        preferences.getStringSet(profileKey, emptySet()).orEmpty().toSet()

    private fun showArrangement() {
        editor = showWorkoutTileArrangement(context, order, { context.getString(byKey.getValue(it).label) },
            onOrder = ::saveOrder, onReset = { saveOrder(defaultOrder) })
    }

    private fun loadOrder(): List<String> {
        val saved = preferences.getString("order/$profileKey", null) ?: return defaultOrder
        return (saved.split(',').filter(byKey::containsKey) + defaultOrder).distinct()
    }

    private fun saveOrder(newOrder: List<String>) {
        if (order == newOrder) return
        order = newOrder.toList()
        preferences.edit().putString("order/$profileKey", order.joinToString(",")).apply()
        applyLayout()
        onChanged()
    }

    private fun saveHidden(tiles: Set<String>) {
        if (tiles == hidden) return
        hidden = tiles
        preferences.edit().putStringSet(profileKey, tiles).apply()
        applyLayout()
        onChanged()
    }

    private fun applyLayout() {
        for ((tile, chip) in restoreChips) {
            chip.show(tile.key in hidden)
        }
        val custom = order != defaultOrder
        val fixedEditor = custom || Tile.TOOLBAR.key in hidden
        editChip.show(fixedEditor)
        binding.tileRestoreStrip.show(fixedEditor || restoreChips.keys.any { it.key in hidden })

        val visible = byKey.keys.toMutableSet().apply {
            removeAll(hidden)
            if (!telemetryAvailable) removeAll(listOf(Tile.SYMMETRY.key, Tile.VELOCITY.key))
            if (!coachAvailable) remove(Tile.COACH.key)
            if (!musicAvailable) remove(Tile.AUDIO.key)
            if (weightEngaged) add(Tile.LOAD.key)
        }
        arrangement.apply(order, defaultOrder, visible)
        fun shows(tile: Tile) = tile.key in visible
        binding.topStatusBar.show(shows(Tile.TOOLBAR))
        binding.exerciseHeaderCard.show(shows(Tile.EXERCISE))
        binding.btnPrevExercise.show(shows(Tile.NAVIGATION))
        binding.btnNextExercise.show(shows(Tile.NAVIGATION))
        binding.formDemoSlot.show(shows(Tile.DEMO))
        if (!custom) binding.stepperDemoRow.show(shows(Tile.NAVIGATION) || shows(Tile.DEMO))
        binding.loadDialFrame.show(shows(Tile.LOAD))
        binding.leftCableBar.show(shows(Tile.CABLES))
        binding.rightCableBar.show(shows(Tile.CABLES))
        binding.weightSteppers.show(shows(Tile.STEPPERS))
        binding.personalRecordsTile.show(shows(Tile.RECORDS))
        if (!custom) binding.centerLoadStage.show(listOf(Tile.LOAD, Tile.CABLES, Tile.STEPPERS, Tile.RECORDS).any(::shows))

        val symmetry = shows(Tile.SYMMETRY)
        val velocity = shows(Tile.VELOCITY)
        binding.symmetryTile.show(symmetry)
        binding.velocityTile.show(velocity)
        binding.telemetryDivider.show(symmetry && velocity)
        binding.telemetryStrip.show(symmetry || velocity)

        binding.completedRepsTile.show(shows(Tile.REPS))
        binding.setActionsTile.show(shows(Tile.SET_ACTIONS))
        binding.upNextCard.show(shows(Tile.UP_NEXT))
        binding.modeDescriptionTile.show(shows(Tile.MODE_HINT))
        binding.resistanceModesTile.show(shows(Tile.MODES))
        binding.inlineCoachRow.show(shows(Tile.COACH))
        binding.musicDock.show(shows(Tile.AUDIO))
        if (!custom) {
            val deckTop = shows(Tile.REPS) || shows(Tile.SET_ACTIONS) || shows(Tile.UP_NEXT)
            val deckBottom = shows(Tile.MODE_HINT) || shows(Tile.MODES) || shows(Tile.COACH)
            binding.setControlDeck.show(deckTop || deckBottom)
            binding.deckDivider.show(deckTop && deckBottom)
            val actions = binding.setActionsTile
            val params = actions.layoutParams as LinearLayout.LayoutParams
            val weight = if (shows(Tile.UP_NEXT)) 0f else 1f
            if (params.weight != weight) {
                params.weight = weight
                actions.layoutParams = params
            }
            val button = binding.btnCompleteSet
            val buttonParams = button.layoutParams as LinearLayout.LayoutParams
            if (buttonParams.weight != weight) {
                buttonParams.weight = weight
                button.layoutParams = buttonParams
            }
        }
    }

    private fun View.show(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }
}
