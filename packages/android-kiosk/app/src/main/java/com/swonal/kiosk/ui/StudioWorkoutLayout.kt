package com.swonal.kiosk.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import com.swonal.kiosk.model.WorkoutSkin
import com.swonal.kiosk.R
import com.swonal.kiosk.databinding.ActivityKioskBinding
import com.swonal.kiosk.theme.SwonalPalette
import kotlin.math.abs
import kotlin.math.roundToInt

/** Changes the presentation of the existing workout views so both layouts share their handlers. */
internal class StudioWorkoutLayout(private val binding: ActivityKioskBinding) {
    private val context = binding.root.context
    private val prefs = context.getSharedPreferences("workout_layout", Context.MODE_PRIVATE)
    private val density = context.resources.displayMetrics.density
    private val target = (48 * density).roundToInt()
    private val dock = binding.workoutReps.parent as LinearLayout
    private data class Readout(
        val view: View, val index: Int, val params: android.view.ViewGroup.LayoutParams,
        val cable: View, val cableParams: android.view.ViewGroup.LayoutParams
    )
    private val readouts = listOf(binding.workoutReps to binding.leftCableBar,
        binding.upNextCard to binding.rightCableBar).map { (view, cable) ->
        Readout(view, dock.indexOfChild(view), view.layoutParams, cable, cable.layoutParams)
    }
    private val chips = mutableListOf<Tile>()
    private var owner: String? = null
    private var activeSkin = WorkoutSkin.classic
    private var menuOpen = false

    init {
        binding.studioMenuToggle.setOnClickListener {
            menuOpen = !menuOpen
            showMenu()
        }
    }

    fun render(profile: String?, skin: WorkoutSkin, colors: SwonalPalette, routine: Boolean, engaged: Boolean) {
        val selected = profile?.takeIf { skin.layout == "minimalist" }
        val flip = skin.repsSide == "right"
        if (owner != selected || activeSkin != skin) {
            for (tile in chips) tile.detach()
            chips.clear()
            if (owner != null) {
                for ((view, index, params) in readouts) {
                    val slot = view.parent as LinearLayout
                    val cable = slot.getChildAt(0)
                    val cableParams = readouts.first { it.cable === cable }.cableParams
                    val slotIndex = binding.dialRow.indexOfChild(slot)
                    slot.removeView(view)
                    slot.removeView(cable)
                    binding.dialRow.removeView(slot)
                    binding.dialRow.addView(cable, slotIndex, cableParams)
                    dock.addView(view, index, params)
                }
            }
            activeSkin = skin
            owner = selected
            menuOpen = skin.menuStartsOpen
            if (selected != null) {
                // Give reps and the next set equal space on either side of the central load dial.
                for ((i, readout) in readouts.withIndex()) {
                    val view = readout.view
                    val side = if (flip) readouts[readouts.lastIndex - i] else readout
                    val cable = side.cable
                    val cableParams = side.cableParams
                    dock.removeView(view)
                    val index = binding.dialRow.indexOfChild(cable)
                    binding.dialRow.removeViewAt(index)
                    val slot = ReadoutSlot(context, cableParams.width)
                    slot.addView(cable, LinearLayout.LayoutParams(cableParams.width, (180 * density).roundToInt()))
                    slot.addView(view, LinearLayout.LayoutParams(-1, -2))
                    binding.dialRow.addView(slot, index, LinearLayout.LayoutParams(0, -2, 1f))
                }
                addTile(binding.workoutReps, "reps", "Reps", R.drawable.ic_rotate_cw)
                addTile(binding.prBadgePill, "record", "Personal record", R.drawable.ic_trophy)
                addTile(binding.telemetryStrip, "telemetry", "Telemetry", R.drawable.ic_activity)
                addTile(binding.upNextCard, "next", "Up next", R.drawable.ic_fast_forward)
            }
            val compactArms = skin.armGuide == "compact" || (skin.armGuide == null && selected != null)
            binding.armSetupDiagram.visibility = if (compactArms) View.GONE else View.VISIBLE
            binding.studioArmSummary.visibility = if (compactArms) View.VISIBLE else View.GONE
            binding.studioMenuToggle.visibility = if (selected == null) View.GONE else View.VISIBLE
            showMenu()
        }
        binding.studioSkipMovement.visibility = if (selected != null && routine && !engaged) View.VISIBLE else View.GONE
        binding.btnFinishWorkout.text = if (selected == null) "Finish" else "End workout"
        binding.setControlDeck.background?.alpha = skin.deckOpacityPercent?.let { it * 255 / 100 }
            ?: if (selected == null) 255 else 155
        binding.studioArmSummary.setTextColor(colors.textPrimary)
        if (selected == null) return
        binding.studioMenuToggle.setTextColor(colors.accentInk)
        for (tile in chips) {
            tile.host.visibility = tile.content.visibility
            tile.icon.imageTintList = ColorStateList.valueOf(colors.accentInk)
        }
    }

    private fun showMenu() {
        binding.studioMenuToggle.text = if (menuOpen) "Close menu" else "Menu"
        binding.secondarySetControls.visibility = if (owner == null || menuOpen) View.VISIBLE else View.GONE
    }

    private fun addTile(content: View, key: String, title: String, drawable: Int) {
        val parent = content.parent as LinearLayout
        val index = parent.indexOfChild(content)
        val original = content.layoutParams as LinearLayout.LayoutParams
        parent.removeViewAt(index)
        val host = StudioTileGesture(context)
        val body = FrameLayout(context)
        body.addView(content, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        host.addView(body, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        val icon = ImageButton(context).apply {
            setImageResource(drawable)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            val pad = (13 * density).roundToInt()
            setPadding(pad, pad, pad, pad)
            contentDescription = "Restore $title"
        }
        host.addView(icon, FrameLayout.LayoutParams(target, target, Gravity.CENTER))
        parent.addView(host, index, original)
        val tile = Tile(content, host, icon, body, original)
        chips.add(tile)
        val prefKey = if (activeSkin.id == WorkoutSkin.minimalist.id) "minimized/$owner/$key"
            else "skin-tile/$owner/${activeSkin.id}/$key"
        fun minimize(value: Boolean) {
            prefs.edit().putBoolean(prefKey, value).apply()
            tile.resize(value)
        }
        tile.resize(prefs.getBoolean(prefKey, key in activeSkin.minimizedTiles))
        host.canSwipe = { body.visibility == View.VISIBLE }
        host.minimize = { minimize(true) }
        icon.setOnClickListener { minimize(false) }
        ViewCompat.addAccessibilityAction(host, "Minimize $title") { _, _ ->
            if (host.canSwipe()) { minimize(true); true } else false
        }
    }

    private inner class Tile(val content: View, val host: StudioTileGesture, val icon: ImageButton,
                             val body: FrameLayout, val original: LinearLayout.LayoutParams) {
        fun resize(minimized: Boolean) {
            host.layoutParams = if (minimized) LinearLayout.LayoutParams(original).apply {
                width = target
                height = target
                weight = 0f
            } else original
            body.visibility = if (minimized) View.GONE else View.VISIBLE
            icon.visibility = if (minimized) View.VISIBLE else View.GONE
        }

        fun detach() {
            val parent = host.parent as LinearLayout
            val index = parent.indexOfChild(host)
            body.removeView(content)
            parent.removeViewAt(index)
            parent.addView(content, index, original)
        }
    }
}


/** Keep a readable number beside the cable when the expanded deck leaves little vertical room. */
private class ReadoutSlot(context: Context, private val normalCableWidth: Int) : LinearLayout(context) {
    private val density = resources.displayMetrics.density

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val short = MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            MeasureSpec.getSize(heightMeasureSpec) < (270 * density).roundToInt()
        orientation = if (short) HORIZONTAL else VERTICAL
        getChildAt(0).layoutParams.width = if (short) (48 * density).roundToInt() else normalCableWidth
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Swipe recognition lives on the panel and leaves vertical scroll and child clicks intact. */
internal class StudioTileGesture(
    context: Context
) : FrameLayout(context) {
    var canSwipe: () -> Boolean = { false }
    var minimize: () -> Unit = {}
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val minimumSwipe = 48 * resources.displayMetrics.density
    private var x = 0f
    private var y = 0f
    private var tracking = false
    private var swiping = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = canSwipe()
                swiping = false
                x = event.rawX
                y = event.rawY
            }
            MotionEvent.ACTION_MOVE -> if (tracking && !swiping) {
                val dx = abs(event.rawX - x)
                val dy = abs(event.rawY - y)
                if (dx > slop && dx > dy * 1.5f) {
                    swiping = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                } else if (dy > slop) tracking = false
            }
            MotionEvent.ACTION_UP -> if (swiping) {
                val dx = event.rawX - x
                if (canSwipe() && abs(dx) >= minimumSwipe) minimize()
                tracking = false
                swiping = false
                return true
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                tracking = false
                swiping = false
            }
        }
        return if (swiping) true else super.dispatchTouchEvent(event) || tracking
    }
}
