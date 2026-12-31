package com.swonal.kiosk.ui.views

import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.BarWeight
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.LifecycleOwner
import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.ui.MainActivity

internal class ExerciseBrowser(
    host: MainActivity, owner: LifecycleOwner,
    p: SwonalPalette, ui: KioskUiState, private val search: EditText,
    private val use: (Exercise) -> Unit
) : MovementPreview(host,owner,p,ui.serverUrl) {
    private val exercises = ui.exercises.sortedBy { it.name.lowercase() }
    private val attachments = exercises.associate { it.id to ui.accessoryFor(it) }
    private fun attachment(ex: Exercise) = attachments.getValue(ex.id)
    private val profileId = ui.activeUser?.id
    private var records = ui.profilePrs
    private var displayed: Exercise? = null

    fun refreshRecords(state: KioskUiState) {
        if (profileId == null || state.activeUser?.id != profileId || records === state.profilePrs) return
        records = state.profilePrs
        displayed?.let { setupLabel?.text = setupFor(it) }
    }

    private fun setupFor(ex: Exercise): String {
        val target = ArmPositionSets.targetCoords(ex)
        val record = records.firstOrNull { it.exerciseId == ex.id }?.oneRepMaxEst ?: return target
        if (record <= 0) return target
        val bar = BarWeight.isBarMove(ex)
        return "$target · 1RM ${BarWeight.compact(record,unit,bar)} ${BarWeight.unitLabel(unit,bar)}"
    }

    private val unit = ui.activeUnit
    private val active = ui.activeExercise?.id
    private val recent = ui.recentSessions.flatMap { session ->
        session.setLogs.filter { it.userId.ifBlank { session.userId } == ui.activeUser?.id }
    }.sortedByDescending { it.timestamp }.map { it.exerciseId }.distinct()
    private var group: String? = null
    private var accessory: String? = null
    private var picked: String? = null
    private val random = row()
    private val query get() = search.text.toString().trim()
    val inGroup get() = group != null || query.isNotEmpty()

    init {
        orientation = VERTICAL
        setPadding(dp(8),dp(8),dp(8),0)
        val input = FrameLayout(host).apply {
            background = tile()
            addView(symbol("search"), FrameLayout.LayoutParams(dp(36),dp(36),Gravity.CENTER_VERTICAL).apply { marginStart=dp(16) })
            search.background = null
            search.textSize = 26f
            search.setPadding(dp(66),0,dp(10),0)
            addView(search,-1,-1)
        }
        random.apply {
            background = tile()
            gravity = Gravity.CENTER
            addView(symbol("shuffle"),dp(40),dp(40))
            addView(label("  Random",24))
            isFocusable = true
        }
        val bar = row()
        bar.flex(input)
        bar.addView(random,LayoutParams(dp(192),-1).apply { marginStart=dp(18) })
        addView(bar,0,LayoutParams(-1,dp(66)))
        body.layoutParams = LayoutParams(-1,-2).apply { topMargin=dp(12) }
        search.doAfterTextChanged { picked = null; render() }
        render()
    }

    fun allGroups() {
        group = null
        picked = null
        search.setText("")
    }

    private fun select(ex: Exercise, firstRow: Int? = null) {
        if (!inGroup) group = ex.muscleGroup
        picked = ex.id
        render(firstRow)
    }

    fun render(firstRow: Int? = null) {
        displayed = null
        stopDemo()
        body.removeAllViews()
        val available = exercises.filter { accessory == null || accessory == attachment(it) }
        val q = query
        val results = available.filter {
            (group.isNullOrEmpty() || group == it.muscleGroup) &&
                (it.name.contains(q,true) || it.muscleGroup.contains(q,true))
        }
        val current = results.firstOrNull { it.id == picked } ?: results.firstOrNull()
        random.isEnabled = results.isNotEmpty()
        random.alpha = if (results.isEmpty()) .45f else 1f
        random.setOnClickListener {
            val skip = if (inGroup) current?.id else active
            results.filter { it.id != skip }.ifEmpty { results }.randomOrNull()?.let { select(it) }
        }
        renderHeader()
        if (!inGroup) groups(available)
        else if (current != null) detail(results,current,firstRow)
        else body.addView(label("No matching movements. Try another accessory or search.",24,true))
        (parent?.parent as? ScrollView)?.scrollTo(0,0)
    }

    private fun renderHeader() {
        val title = group?.takeIf { it.isNotEmpty() } ?: if (query.isEmpty()) "All movements" else "Search results"
        if (inGroup) body.addView(label("‹  All muscle groups",24,true).apply { isFocusable=true; setOnClickListener { allGroups() } },-2,dp(48))
        val header = row()
        if (inGroup) {
            header.flex(label(title,38))
            header.addView(label("Accessory   ",20,true))
        } else header.flex(label("Accessory",26,true))
        header.addView(accessories(),dp(if (inGroup) 245 else 308),dp(56))
        body.addView(header,-1,dp(if (inGroup) 60 else 90))
        rule()
    }

    private fun accessories() = label((accessory?.let { AccessoryCatalog.label(it,true) } ?: "All accessories") + "    ⌄",
        if (inGroup) 21 else 25).apply {
        background = tile()
        gravity = Gravity.CENTER
        isFocusable = true
        setOnClickListener {
            val options = listOf<String?>(null) + exercises.map(::attachment).distinct()
            PopupMenu(host,this).apply {
                options.forEachIndexed { i, key -> menu.add(0,i,0,key?.let { AccessoryCatalog.label(it) } ?: "All accessories") }
                setOnMenuItemClickListener { accessory = options[it.itemId]; picked = null; render(); true }
                show()
            }
        }
    }

    private fun groups(available: List<Exercise>) {
        body.addView(label("Muscle groups",42),-1,dp(88))
        val names = available.map { it.muscleGroup }.distinct().sorted() + ""
        names.chunked(2).forEach { pair ->
            val line = row()
            pair.forEachIndexed { i, name ->
                val button = row().apply {
                    background = p.elevatedPillDrawable(density, 16f)
                    setPadding(dp(10),dp(6),dp(16),dp(6))
                    addView(ExerciseFigure(host, name.ifEmpty { "Full body" }),dp(135),-1)
                    flex(label(name.ifEmpty { "All movements" },32),8)
                    addView(label("›",42))
                    isFocusable = true
                    setOnClickListener { group = name; picked = null; render() }
                }
                line.flex(button, i*18)
            }
            if (pair.size == 1) line.flex(View(host),18)
            body.addView(line,LayoutParams(-1,dp(165)).apply { bottomMargin=dp(18) })
        }
        val last = recent.mapNotNull { id -> available.find { it.id == id } }.take(2)
        if (last.isNotEmpty()) {
            rule()
            body.addView(label("Recently used",38),-1,dp(76))
            movements(last.map { PreviewMove(it, attachment(it)) },null,null) { i,_ -> select(last[i]) }
        }
    }

    private fun detail(items: List<Exercise>, ex: Exercise, firstRow: Int?) {
        val action = label("Use exercise",30).apply {
            gravity = Gravity.CENTER
            background = p.accentPillDrawable(density,14f)
            setTextColor(p.accentTextColor)
            isFocusable = true
            setCompoundDrawablesRelativeWithIntrinsicBounds(0,0,com.swonal.kiosk.R.drawable.ic_chevron_right,0)
            compoundDrawablesRelative[2]?.mutate()?.setTint(p.accentTextColor)
            setPadding(dp(34),0,dp(10),0)
            setOnClickListener { if (isShown) use(ex) }
        }
        displayed = ex
        val moves = items.map { PreviewMove(it, attachment(it), setup = if (it == ex) setupFor(it) else null) }
        showMovement(moves,items.indexOf(ex),firstRow,action) { i,first -> select(items[i],first) }
    }
}
