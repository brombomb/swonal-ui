package com.swonal.kiosk.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.swonal.kiosk.R
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun showWorkoutTileArrangement(
    context: Context,
    order: List<String>,
    label: (String) -> String,
    onOrder: (List<String>) -> Unit,
    onReset: () -> Unit
): AlertDialog {
    val builder = AlertDialog.Builder(context)
    val list = RecyclerView(builder.context)
    val layout = LinearLayoutManager(list.context)
    list.layoutManager = layout
    list.setPadding(list.context.dp(12), 0, list.context.dp(12), 0)
    lateinit var drag: ItemTouchHelper
    val rows = WorkoutTileOrderAdapter(order, label, onOrder, startDrag = { drag.startDrag(it) }) { position ->
        if (position !in layout.findFirstCompletelyVisibleItemPosition()..layout.findLastCompletelyVisibleItemPosition()) {
            list.smoothScrollToPosition(position)
        }
    }
    list.adapter = rows
    drag = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun isLongPressDragEnabled() = false

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder
        ) = rows.move(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
    })
    drag.attachToRecyclerView(list)
    return builder.setTitle(R.string.workout_arrange_tiles)
        .setView(list)
        .setNeutralButton(R.string.workout_tile_reset_order) { _, _ -> onReset() }
        .setPositiveButton(R.string.workout_tiles_done, null)
        .show()
}

private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

private class WorkoutTileOrderAdapter(
    order: List<String>,
    private val label: (String) -> String,
    private val onOrder: (List<String>) -> Unit,
    private val startDrag: (Row) -> Unit,
    private val reveal: (Int) -> Unit
) : RecyclerView.Adapter<WorkoutTileOrderAdapter.Row>() {
    private val tiles = order.toMutableList()
    private val ids = order.withIndex().associate { it.value to it.index.toLong() }

    init { setHasStableIds(true) }

    override fun getItemCount() = tiles.size
    override fun getItemId(position: Int) = ids.getValue(tiles[position])

    class Row(container: LinearLayout) : RecyclerView.ViewHolder(container) {
        private val context = container.context
        val handle = TextView(context).apply {
            text = "≡"
            textSize = 24f
            gravity = Gravity.CENTER
        }
        val title = TextView(context).apply {
            textSize = 16f
            setPadding(context.dp(8), 0, context.dp(4), 0)
        }
        private fun arrow(glyph: String) = Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            text = glyph
            textSize = 22f
            setPadding(0, 0, 0, 0)
        }
        val up = arrow("↑")
        val down = arrow("↓")

        init {
            val target = context.dp(48)
            container.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            container.gravity = Gravity.CENTER_VERTICAL
            container.addView(handle, target, target)
            container.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            container.addView(up, target, target)
            container.addView(down, target, target)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
        val row = Row(LinearLayout(parent.context))
        row.handle.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN && row.bindingAdapterPosition != RecyclerView.NO_POSITION) {
                startDrag(row)
            }
            true
        }
        fun nudge(offset: Int) {
            val from = row.bindingAdapterPosition
            val to = from + offset
            if (move(from, to)) {
                reveal(to)
                row.itemView.announceForAccessibility(parent.context.getString(
                    R.string.workout_tile_position, label(tiles[to]), to + 1, itemCount
                ))
            }
        }
        row.up.setOnClickListener { nudge(-1) }
        row.down.setOnClickListener { nudge(1) }
        return row
    }

    override fun onBindViewHolder(holder: Row, position: Int) {
        val context = holder.itemView.context
        val name = label(tiles[position])
        holder.title.text = name
        holder.handle.contentDescription = context.getString(R.string.workout_tile_drag, name)
        holder.up.contentDescription = context.getString(R.string.workout_tile_move_up, name)
        holder.down.contentDescription = context.getString(R.string.workout_tile_move_down, name)
        val focusUp = holder.up.hasFocus()
        val focusDown = holder.down.hasFocus()
        holder.up.isEnabled = position > 0
        holder.down.isEnabled = position < itemCount - 1
        if (focusUp && !holder.up.isEnabled) holder.down.requestFocus()
        if (focusDown && !holder.down.isEnabled) holder.up.requestFocus()
    }

    fun move(from: Int, to: Int): Boolean {
        if (from !in tiles.indices || to !in tiles.indices || from == to) return false
        tiles.add(to, tiles.removeAt(from))
        notifyItemMoved(from, to)
        // Update boundary controls without recreating the moved rows or losing focus.
        notifyItemRangeChanged(minOf(from, to), abs(to - from) + 1, true)
        onOrder(tiles.toList())
        return true
    }
}
