package com.swonal.kiosk.ui.look

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.media3.ui.PlayerView
import com.swonal.kiosk.R

/**
 * The exercise's demo clip, behind everything else on the workout screen. Its edges fade out, and on the dark theme
 * its black background disappears into the screen's.
 */
internal class LookClip(ctx: Context) : FrameLayout(ctx) {
    val image = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = View.GONE
    }
    val player: PlayerView = LayoutInflater.from(ctx).inflate(R.layout.look_demo_player, this, false) as PlayerView
    private val fade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val fadeSides = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(image, LayoutParams(-1, -1))
        addView(player, LayoutParams(-1, -1))
    }

    fun setDark(dark: Boolean) {
        val paint = if (dark) Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN) } else null
        setLayerType(View.LAYER_TYPE_HARDWARE, paint)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val solid = 0xFF000000.toInt()
        val inks = intArrayOf(0, solid, solid, 0)
        val stops = floatArrayOf(0f, EDGE, 1f - EDGE, 1f)
        fade.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), inks, stops, Shader.TileMode.CLAMP)
        fadeSides.shader = LinearGradient(0f, 0f, w.toFloat(), 0f, inks, stops, Shader.TileMode.CLAMP)
    }

    /** Only this view's own layer is faded: what is behind it is drawn elsewhere. */
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fade)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fadeSides)
    }

    /** Never takes a touch. */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean = false

    private companion object {
        const val EDGE = 0.18f
    }
}
