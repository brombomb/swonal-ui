package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import com.swonal.kiosk.ui.history.ReadinessPaths
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.swonal.kiosk.R
import com.swonal.kiosk.db.LibraryWorkout
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette

private val workoutCode = Regex("""(?:^| - )WO?(\d+)\s*\((W\d+D\d+)\)?\s*$""", RegexOption.IGNORE_CASE)
private val sourceName = Regex("""^SL:\s*(.+?)\s*-\s*(?:Part\s*\d+/Weeks|WO?\d+\s*\(W)""", RegexOption.IGNORE_CASE)
private fun String.caption() = lowercase().replaceFirstChar { it.uppercase() }

internal class WorkoutCard(val workout: LibraryWorkout) {
    private val code = workoutCode.find(workout.title)?.groupValues
    val source = sourceName.find(workout.title)?.groupValues?.get(1)?.trim() ?: workout.programs
    val name = code?.let { "Workout ${it[1]}" } ?: workout.title
    val sub = code?.let { "WO${it[1]} (${it[2]})" } ?: source.takeUnless { it == name }.orEmpty()
    val area = workout.area?.takeUnless { it.equals("default_value",true) }?.caption().orEmpty()
    val level = if (workout.level.equals("ALL",true)) "All levels" else workout.level.orEmpty().caption()
    val minutes = workout.seconds?.let { (it+59)/60 } ?: 0
    val search = listOf(name,sub,workout.title,workout.programs,source,area,level).joinToString(" ").lowercase()
    fun matchesTime(index: Int) = when (index) {
        1 -> minutes in 1..29
        2 -> minutes in 30..44
        3 -> minutes >= 45
        else -> true
    }
}

internal class WorkoutBrowser(
    context: Context, private val p: SwonalPalette, private val search: EditText,
    private val rows: List<WorkoutCard>, private val saved: List<WorkoutTemplate>,
    private val navigate: (Boolean) -> Unit, private val choose: (LibraryWorkout) -> Unit,
    private val preview: (WorkoutTemplate) -> Unit
) : LinearLayout(context) {
    private val focuses = listOf("All focus areas","Upper body","Lower body","Full body","Core")
    private val levels = listOf("All levels") + rows.map { it.level }.filter { it.isNotBlank() && it!="All levels" }.distinct().sorted()
    private val times = listOf("Any duration","Under 30 min","30–45 min","45+ min")
    private val programs = listOf("All programs") + rows.map { it.source }.filter(String::isNotBlank).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
    private val sorts = listOf("Name A–Z","Name Z–A","Shortest first","Longest first")
    private val filters = listOf(focuses,levels,times,programs,sorts)
    private val selected = IntArray(filters.size)
    private val title = label("",57)
    private val count = label("%,d workouts".format(java.util.Locale.US,rows.size),23,true)
    private val body = LinearLayout(context).apply { orientation = VERTICAL }
    private var browsing = false
    private var choosing = false
    private var expanded = false
    private val query get() = search.text.toString().trim().lowercase()
    val inResults get() = browsing || query.isNotEmpty()
    private fun dp(n:Int) = (resources.displayMetrics.density*n).toInt()
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun label(value:String, size:Int, muted:Boolean=false) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        gravity = Gravity.CENTER_VERTICAL
        typeface = if (muted) SwonalFonts.sansBold(context) else SwonalFonts.sansExtraBold(context)
        setTextColor(if (muted) p.textMuted else p.textPrimary)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private fun View.click(action:()->Unit) {
        isFocusable = true
        setOnClickListener { if (isShown) action() }
    }
    private fun LinearLayout.flex(v:View,weight:Float=1f) = addView(v,LayoutParams(0,-1,weight))
    private fun line() = View(context).apply { setBackgroundColor(0x777f91ac) }
    private fun rule() = body.addView(line(),-1,dp(1))
    private fun LinearLayout.split() = addView(line(),LayoutParams(dp(1),-1).apply {
        topMargin=dp(10); bottomMargin=dp(10); marginStart=dp(18); marginEnd=dp(18)
    })
    private fun border(radius:Float) = GradientDrawable().apply {
        setColor(p.bgElevated)
        cornerRadius = dp(1)*radius
        setStroke(dp(1),0x777f91ac)
    }
    private fun arrow() = android.widget.ImageView(context).apply {
        setImageResource(R.drawable.ic_chevron_right)
        setColorFilter(p.textPrimary)
    }

    init {
        orientation = VERTICAL
        setPadding(dp(33),0,dp(33),dp(22))
        addView(title,-1,dp(85))
        addView(count,-1,dp(42))
        search.apply {
            textSize = 24f
            background = border(12f)
            setPadding(dp(20),0,dp(14),0)
            val icon = androidx.core.graphics.PathParser.createPathFromPathData("M27 27L37 37M30 17A13 13 0 1 1 4 17A13 13 0 1 1 30 17")
            val drawable = android.graphics.drawable.ShapeDrawable(android.graphics.drawable.shapes.PathShape(icon,40f,40f))
            drawable.paint.apply { color = p.textMuted; style = android.graphics.Paint.Style.STROKE; strokeWidth = 3f }
            drawable.setBounds(0,0,dp(34),dp(34))
            setCompoundDrawablesRelative(drawable,null,null,null)
            compoundDrawablePadding = dp(22)
        }
        addView(search,LayoutParams(-1,dp(72)).apply { topMargin=dp(12) })
        addView(body,-1,-2)
        search.doAfterTextChanged { selected.fill(0); expanded=false; render() }
        render()
    }

    fun reset() {
        browsing=false
        choosing=false
        search.setText("")
    }

    private fun render() {
        navigate(inResults)
        title.text = if (inResults) "Browse workouts" else "Choose a workout"
        count.visibility = if (inResults) GONE else VISIBLE
        search.visibility = if (browsing) GONE else VISIBLE
        body.removeAllViews()
        if (!browsing) routines()
        when {
            choosing -> sourceList()
            inResults -> results()
            else -> landing()
        }
        var v = parent
        while (v != null && v !is ScrollView) v = v.parent
        (v as? ScrollView)?.scrollTo(0,0)
    }

    private fun routines() {
        val matches = saved.filter { it.name.contains(query,true) }
        if (matches.isEmpty()) return
        body.addView(label("Saved routines",38),-1,dp(85))
        matches.take(if (expanded) matches.size else 2).forEach { template ->
            body.addView(row().apply {
                addView(android.widget.ImageView(context).apply {
                    setImageResource(R.drawable.ic_dumbbell)
                    setColorFilter(p.textPrimary)
                },dp(69),dp(40))
                split()
                flex(label(template.name,28))
                addView(arrow(),dp(32),dp(36))
                click { preview(template) }
            },-1,dp(78))
            rule()
        }
        if (!expanded && matches.size>2) body.addView(label("More saved routines  ›",21,true).apply {
            click { expanded=true; render() }
        },-1,dp(46))
    }

    private fun open(index:Int,value:Int) {
        selected[index]=value
        browsing=true
        render()
    }

    private fun landing() {
        body.addView(label("Train by focus",38),-1,dp(90))
        val figures = listOf("Upper body","Legs","Full body","Core")
        repeat(2) { r ->
            val pair = row()
            repeat(2) { col ->
                val n = r*2+col
                if (col==1) pair.split()
                pair.flex(row().apply {
                    addView(ExerciseFigure(context,figures[n]),dp(178),dp(174))
                    flex(label(focuses[n+1].replace(" ","\n"),30))
                    addView(arrow(),dp(32),dp(36))
                    click { open(0,n+1) }
                })
            }
            body.addView(pair,-1,dp(189))
            rule()
        }
        body.addView(label("How much time do you have?",38),-1,dp(94))
        val bar = row().apply { background = border(38f) }
        times.drop(1).forEachIndexed { i, text ->
            bar.flex(label(text,24).apply {
                gravity=Gravity.CENTER
                if (i==0) {
                    background=p.accentPillDrawable(resources.displayMetrics.density,38f)
                    setTextColor(p.accentTextColor)
                }
                click { open(2,i+1) }
            })
        }
        body.addView(bar,LayoutParams(-1,dp(63)).apply { bottomMargin=dp(30) })
        rule()
        link("Browse by program","Find individual workouts from a program") { choosing=true; open(3,0) }
        link("All workouts",null) { open(0,0) }
        body.addView(label("ONLY YOUR NEXT SCHEDULED WORKOUT COUNTS TOWARD PROGRAM PROGRESS",17,true).apply {
            gravity=Gravity.CENTER
        },-1,dp(78))
    }

    private fun link(text:String,sub:String?,action:()->Unit) {
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(text,32))
            if (sub!=null) addView(label(sub,24,true))
        }
        body.addView(row().apply {
            flex(column)
            addView(arrow(),dp(36),dp(36))
            click(action)
        },-1,dp(if (sub==null) 86 else 112))
        rule()
    }

    private fun sourceList() {
        body.addView(label("Choose a program",36),-1,dp(82))
        programs.forEachIndexed { i,name ->
            link(name,null) { choosing=false; selected[3]=i; render() }
        }
    }

    private fun filter(index:Int,title:String) = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        addView(label(title,22,true))
        val values = filters[index]
        addView(row().apply {
            flex(label(values[selected[index]],24).apply { maxLines=1 })
            addView(label("⌄",24))
        },-1,dp(43))
        click {
            if (index==3) { choosing=true; render() }
            else PopupMenu(context,this).apply {
                values.forEachIndexed { i,s -> menu.add(0,i,i,s) }
                setOnMenuItemClickListener { selected[index]=it.itemId; render(); true }
                show()
            }
        }
    }

    private fun results() {
        for (i in 0..3) if (selected[i]!=0) {
            body.addView(label(filters[i][selected[i]]+"   ×",25).apply {
                background=border(36f)
                setPadding(dp(20),0,dp(20),0)
                click { selected[i]=0; render() }
            },LayoutParams(-2,dp(64)).apply { topMargin=dp(10) })
        }
        body.addView(row().apply {
            flex(filter(0,"Focus"),1.12f); split(); flex(filter(1,"Level")); split(); flex(filter(2,"Duration"))
        },-1,dp(106))
        body.addView(row().apply {
            flex(filter(3,"Source program"),2f); split(); flex(filter(4,"Sort"))
        },-1,dp(106))
        rule()
        val q = query
        val matches = rows.filter {
            (selected[0]==0 || it.area==focuses[selected[0]]) &&
                (selected[1]==0 || it.level==levels[selected[1]]) &&
                it.matchesTime(selected[2]) && (selected[3]==0 || it.source==programs[selected[3]]) &&
                it.search.contains(q)
        }.sortedWith(when (selected[4]) {
            1 -> compareByDescending { it.name.lowercase() }
            2 -> compareBy { if (it.minutes==0) Int.MAX_VALUE else it.minutes }
            3 -> compareByDescending { it.minutes }
            else -> compareBy { it.name.lowercase() }
        })
        if (matches.isEmpty()) body.addView(label("No matching workouts. Try another filter.",24,true),-1,dp(80))
        more(matches,0)
    }

    private fun more(matches:List<WorkoutCard>,offset:Int) {
        matches.subList(offset,minOf(offset+20,matches.size)).chunked(2).forEach { pair ->
            body.addView(row().apply {
                flex(result(pair.first()))
                split()
                flex(pair.getOrNull(1)?.let { result(it) } ?: View(context))
            },-1,dp(232))
            rule()
        }
        if (matches.size>offset+20) body.addView(label("Show more",26).apply {
            gravity=Gravity.CENTER
            click { body.removeView(this); more(matches,offset+20) }
        },-1,dp(80))
    }

    private fun result(card:WorkoutCard) = row().apply {
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(card.name,34))
            if (card.sub.isNotBlank()) addView(label(card.sub,23,true).apply { maxLines=1 })
            if (card.area.isNotBlank()) addView(label(card.area,24),-1,dp(44))
            val info = listOfNotNull(card.minutes.takeIf { it>0 }?.let { "$it min" },card.level.takeIf { it.isNotBlank() })
            addView(label(info.joinToString(" · "),23))
        }
        flex(column)
        addView(arrow(),dp(32),dp(36))
        click { choose(card.workout) }
    }
}

internal class ExerciseFigure(context: android.content.Context, name: String) : View(context) {
    private val full = name == "Full body"
    private val core = name == "Core"
    val side = if (name == "Back" || "Posterior" in name) 1 else 0
    val lower = name.startsWith("Legs")
    val focus = Regex(when(name) {
        "Full body" -> ".*"
        "Upper body" -> "Biceps|delts|pecs|forearms"
        "Arms" -> "Biceps|Triceps|Forearms"
        "Back" -> "traps|back|lats|erectors|cuff"
        "Chest" -> "Pecs"
        "Core" -> "Abs|Obliques"
        "Shoulders" -> "delt"
        else -> "Glutes|Quads|Hamstrings|Adductors"
    },RegexOption.IGNORE_CASE)
    val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    val regions = ReadinessPaths.regions.filter { it.figure == side }.map {
        val box = android.graphics.RectF()
        it.path.computeBounds(box,true)
        val lit = focus.containsMatchIn(it.muscle)
        it.path to RadialGradient(box.centerX(),box.centerY(),maxOf(1f,box.width(),box.height())*.6f,
            if (lit) 0xffe1e7f1.toInt() else 0xff596477.toInt(),
            if (lit) 0xff788498.toInt() else 0xff232c39.toInt(), Shader.TileMode.CLAMP)
    }
    override fun onDraw(canvas: Canvas) {
        val scale = height / when { full -> 309f; lower -> 118f; core -> 106f; else -> 150f }
        canvas.translate(width/2f,0f)
        canvas.scale(scale,scale)
        canvas.translate(-120f,when { full -> -12f; lower -> -138f; core -> -78f; else -> -23f })
        ink.shader = null
        ink.color = 0xff283243.toInt()
        ReadinessPaths.outline.forEach { canvas.drawPath(it,ink) }
        repeat(2) {
            regions.forEach { (path,shader) -> ink.shader=shader; canvas.drawPath(path,ink) }
            canvas.translate(240f,0f)
            canvas.scale(-1f,1f)
        }
    }
}
