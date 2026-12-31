package com.swonal.kiosk.ui.views

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import coil.load

internal data class PreviewMove(
    val exercise: Exercise?,
    val accessory: String,
    val cue: String? = exercise?.notes,
    val target: String? = null,
    val setup: String? = null
)

internal open class MovementPreview(
    protected val host: MainActivity, private val owner: LifecycleOwner, protected val p: SwonalPalette,
    private val server: String
) : LinearLayout(host) {
    protected val density = resources.displayMetrics.density
    protected val body = LinearLayout(host).apply { orientation = VERTICAL }
    private var video: Job? = null
    init {
        orientation = VERTICAL
        addView(body,-1,-2)
    }

    protected fun dp(n: Int) = (n * density).toInt()
    protected fun row() = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
    protected fun tile() = GradientDrawable().apply {
        setColor(p.bgElevated)
        setStroke(dp(1), 0x888092ab.toInt())
        cornerRadius = dp(14).toFloat()
    }
    protected fun label(value: String, size: Int, muted: Boolean = false) = TextView(host).apply {
        text = value
        textSize = size.toFloat()
        typeface = if (muted) SwonalFonts.sansBold(context) else SwonalFonts.sansExtraBold(context)
        setTextColor(if (muted) p.textMuted else p.textPrimary)
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    protected fun LinearLayout.flex(view: View, gap: Int = 0) =
        addView(view, LayoutParams(0, -1, 1f).apply { marginStart = dp(gap) })

    protected fun rule() = body.addView(View(host).apply { setBackgroundColor(0x888092ab.toInt()) },
        LayoutParams(-1,dp(2)).apply { topMargin = dp(14); bottomMargin = dp(14) })

    fun stopDemo() {
        video?.cancel()
        video = null
    }

    override fun onDetachedFromWindow() {
        stopDemo()
        super.onDetachedFromWindow()
    }

    protected var setupLabel: TextView? = null
        private set

    fun showMovement(items: List<PreviewMove>, index: Int, firstRow: Int?, action: View,
                     inspect: ((Int) -> Unit)? = null, pick: (Int,Int) -> Unit) {
        val move = items[index]
        val ex = move.exercise
        if (ex != null) host.resolveMediaUrl(server,ex.mediaUrl)?.let { demo(it) }
        val title = row()
        title.flex(label(ex?.name ?: "Movement unavailable",36))
        title.addView(symbol(move.accessory),dp(48),dp(44))
        title.addView(label("  "+AccessoryCatalog.label(move.accessory,true),21,true))
        body.addView(title,-1,dp(84))
        move.cue?.takeIf { it.isNotBlank() }?.let { body.addView(label(it,23,true)) }
        setupLabel = move.setup?.let { label(it, 21, true).also { view -> body.addView(view, -1, dp(44)) } }
        if (inspect != null && ex != null) {
            body.addView(label("${move.target}   ·   Review setup  ›",22).apply {
                setTextColor(p.accentInk)
                isFocusable = true
                setOnClickListener { inspect(index) }
            },-1,dp(56))
        }
        body.addView(action,LayoutParams(-1,dp(66)).apply { topMargin = dp(14) })
        rule()
        movements(items,index,firstRow,pick)
    }

    fun resetContent() {
        stopDemo()
        body.removeAllViews()
    }

    protected fun movements(items: List<PreviewMove>, selected: Int?, firstRow: Int?, pick: (Int,Int) -> Unit) {
        val h = dp(if (selected == null || items.firstOrNull()?.target != null) 76 else 56)
        val list = ListView(host).apply {
            background = tile()
            divider = android.graphics.drawable.ColorDrawable(0x888092ab.toInt())
            dividerHeight = dp(1)
            isNestedScrollingEnabled = true
            adapter = object : BaseAdapter() {
                override fun getCount() = items.size
                override fun getItem(position: Int) = items[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val move = items[position]
                    val line = row()
                    line.layoutParams = android.widget.AbsListView.LayoutParams(-1,h)
                    val chosen = selected == position
                    if (chosen) line.setBackgroundColor(0x227a90bb)
                    line.addView(View(host).apply { if (chosen) setBackgroundColor(p.accentPrimary) },dp(7),-1)
                    val text = LinearLayout(host).apply {
                        orientation = VERTICAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(label(move.exercise?.name ?: "Movement unavailable",if (move.target==null) 26 else 23).apply { maxLines=1 })
                        move.target?.let { addView(label(it,17,true).apply { maxLines=1 }) }
                    }
                    line.flex(text,16)
                    line.addView(symbol(move.accessory),dp(46),dp(38))
                    line.addView(label("   "+AccessoryCatalog.label(move.accessory,true),20,true),dp(156),-1)
                    line.addView(label("›",34),dp(38),-1)
                    return line
                }
            }
            setOnItemClickListener { _,_,position,_ -> pick(position, firstVisiblePosition) }
            val index = selected ?: 0
            setSelection(firstRow ?: if (index < 8) 0 else index - 3)
        }
        body.addView(list,-1,(h+dp(1))*minOf(8,items.size))
        if (items.size>8) body.addView(label("•••    Scroll for more movements  ⌄",21,true).apply {
            gravity = Gravity.CENTER
            setOnClickListener { list.smoothScrollBy(h*6,350) }
        },-1,dp(58))
    }

    private fun demo(url: String) {
        val media = if (url.substringBefore('?').substringAfterLast('.').lowercase() in listOf("mp4","webm")) {
            val screen = PlayerView(host)
            video = owner.lifecycleScope.launch {
                owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    val player = ExoPlayer.Builder(host).build()
                    try {
                        screen.player = player
                        player.volume = 0f
                        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ONE
                        host.prepareFormVideo(player,url)
                        player.playWhenReady = true
                        awaitCancellation()
                    } finally {
                        screen.player = null
                        player.release()
                    }
                }
            }
            screen
        } else android.widget.ImageView(host).apply {
            load(url)
        }
        body.addView(media,-1,dp(342))
    }

    protected fun symbol(kind:String) = object : View(host) {
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = p.textMuted
            style = Paint.Style.STROKE
            strokeWidth = 3f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val path = androidx.core.graphics.PathParser.createPathFromPathData(when(kind) {
            "search" -> "M27 27L37 37M30 17A13 13 0 1 1 4 17A13 13 0 1 1 30 17"
            "shuffle" -> "M4 10H11L28 30H36M31 25L36 30L31 35M4 30H11L28 10H36M31 5L36 10L31 15"
            "BAR" -> "M3 20H37M7 12V28M12 9V31M28 9V31M33 12V28"
            "ROPE" -> "M6 34Q20 -20 34 34M4 34H8M32 34H36"
            "BODYWEIGHT" -> "M6 13H34M20 13V22L10 36M20 22L30 36M20 4V7"
            else -> "M18 10L4 32H36L22 10M9 34H31M24 7A4 4 0 1 1 16 7A4 4 0 1 1 24 7"
        })
        override fun onDraw(canvas: Canvas) {
            val scale = minOf(width,height)/44f
            canvas.translate(width/2f,height/2f)
            canvas.scale(scale,scale)
            canvas.translate(-20f,-20f)
            canvas.drawPath(path,ink)
        }
    }
}
