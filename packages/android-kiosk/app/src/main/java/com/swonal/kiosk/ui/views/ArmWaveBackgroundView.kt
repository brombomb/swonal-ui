package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.swonal.kiosk.model.ArmGuide
import com.swonal.kiosk.model.ArmGuideArm
import com.swonal.kiosk.model.ArmGuideState
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full-screen background layer rendering sleek, living vertical edge-hugging waves along the left
 * and right bezels behind all workout UI cards.
 *
 * - Vertical position along the edge = arm height (`1..railTop`, Tonal V1 `H1..H9`)
 * - Inward wave crest depth = arm rotation (`R2..R6`, kept shallow along the screen edges)
 * - Aggressive, strictly-monotonic crest tilt = arm angle (`A1` down .. `A3` level .. `A5` up)
 * - Muted blue = target position, muted amber = current position
 * - When an arm matches target, its waves merge into glowing green, hold briefly, then fade out
 *   while sliding back off the side of the screen.
 * - Android 6.0 (API 23) / Mali-T860 safe:
 *   - Never toggles `visibility = GONE/VISIBLE` during arm movement (zero `requestLayout()` flicker)
 *   - Strictly monotonic Y along the wave path (zero self-intersecting stroke cusps in HWUI)
 *   - Allocation-free `onDraw()` paced at ~30 fps while active, 0% CPU when idle
 *   - Non-clickable/non-focusable background view: never intercepts touches or obstructs `WEIGHT OFF`.
 */
class ArmWaveBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private val density = context.resources.displayMetrics.density

    private var guideState: ArmGuideState? = null
    private var lastExerciseKey: String? = null
    private var active: Boolean = false
    private var lastFrameMs: Long = 0L
    private var elapsedSec: Float = 0f
    private var animScheduled: Boolean = false

    internal val leftAnim = SideAnim()
    internal val rightAnim = SideAnim()

    // Pre-allocated drawing objects (zero GC pressure in onDraw)
    private val fillPath = Path()
    private val ridgePath = Path()
    private val subPath = Path()
    private val scratchXY = FloatArray(2)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val midPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // Pre-allocated deterministic particle pool (split between left/right and target/current)
    private val particles: Array<Particle> = Array(PARTICLE_COUNT) { idx ->
        val h1 = hashFloat(idx * 17 + 3)
        val h2 = hashFloat(idx * 31 + 11)
        val h3 = hashFloat(idx * 47 + 7)
        val h4 = hashFloat(idx * 61 + 19)
        Particle(
            isLeft = idx % 2 == 0,
            isTarget = (idx % 4) < 2,
            yNorm = h1,
            vy = (h2 - 0.5f) * 0.085f,
            xOffsetDp = (h3 - 0.3f) * 12f,
            sizeDp = 1.2f + h4 * 2.0f,
            baseAlpha = 0.32f + h2 * 0.60f,
            phase = h1 * TWO_PI,
            nearCrest = h3 < 0.62f,
            crestRelY = (h4 - 0.5f) * 0.22f
        )
    }

    private val frameTick = Runnable {
        animScheduled = false
        if (isAttachedToWindow && visibility == VISIBLE) {
            invalidate()
        }
    }

    fun applyPalette(newPalette: SwonalPalette) {
        palette = newPalette
        if (leftAnim.isVisuallyPresent || rightAnim.isVisuallyPresent) {
            invalidate()
        }
    }

    /**
     * Updates the live arm guide state.
     *
     * @param state Current arm guide state (null when no exercise or off-Tonal).
     * @param showLive True when telemetry is live, weight is disengaged, and guides are not manually hidden.
     * @param exerciseKey Active exercise identifier; changing exercises resets animation state so an
     *   already-aligned next exercise never plays a stale green merge transition.
     */
    fun update(state: ArmGuideState?, showLive: Boolean, exerciseKey: String? = null) {
        if (exerciseKey != lastExerciseKey) {
            lastExerciseKey = exerciseKey
            leftAnim.resetHidden()
            rightAnim.resetHidden()
        }
        guideState = state
        active = showLive && state != null

        if (!active || state == null) {
            val wasDrawing = leftAnim.isVisuallyPresent || rightAnim.isVisuallyPresent
            leftAnim.resetHidden()
            rightAnim.resetHidden()
            stopLoop()
            if (wasDrawing) invalidate()
            return
        }

        val railTop = state.railTop.coerceAtLeast(ArmGuide.RAIL_TOP_V1)
        syncSideTargets(leftAnim, state.left, state, railTop)
        syncSideTargets(rightAnim, state.right, state, railTop)

        val anyNeedsAnimation = leftAnim.wantsVisible || rightAnim.wantsVisible ||
            leftAnim.isVisuallyPresent || rightAnim.isVisuallyPresent
        if (anyNeedsAnimation) {
            if (!animScheduled) {
                lastFrameMs = SystemClock.uptimeMillis()
                scheduleNextFrame()
            }
        } else {
            stopLoop()
        }
    }

    /** Immediately hides both waves (e.g. when switching to Dot Guide mode). */
    fun hideImmediately() {
        val wasDrawing = leftAnim.isVisuallyPresent || rightAnim.isVisuallyPresent
        active = false
        guideState = null
        leftAnim.resetHidden()
        rightAnim.resetHidden()
        stopLoop()
        if (wasDrawing) invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopLoop()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Fast-path: nothing to draw and nothing emerging -> 0 work, 0 frames scheduled
        if (!leftAnim.wantsVisible && !rightAnim.wantsVisible &&
            !leftAnim.isVisuallyPresent && !rightAnim.isVisuallyPresent
        ) {
            stopLoop()
            return
        }

        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) {
            0.033f
        } else {
            ((now - lastFrameMs) / 1000f).coerceIn(0.001f, 0.06f)
        }
        lastFrameMs = now
        elapsedSec += dt

        val state = guideState
        val railTop = (state?.railTop ?: ArmGuide.RAIL_TOP_V1).coerceAtLeast(ArmGuide.RAIL_TOP_V1)

        stepSideAnim(leftAnim, dt)
        stepSideAnim(rightAnim, dt)

        val leftPresent = leftAnim.isVisuallyPresent
        val rightPresent = rightAnim.isVisuallyPresent
        if (!leftPresent && !rightPresent) {
            stopLoop()
            return
        }

        val isLight = !palette.isDark
        val alphaMult = if (isLight) 0.80f else 1.0f

        if (leftPresent) {
            drawSide(canvas, isLeft = true, anim = leftAnim, railTop = railTop, w = w, h = h, alphaMult = alphaMult)
        }
        if (rightPresent) {
            drawSide(canvas, isLeft = false, anim = rightAnim, railTop = railTop, w = w, h = h, alphaMult = alphaMult)
        }

        drawParticles(canvas, dt, railTop, w, h, alphaMult)

        if (leftAnim.wantsVisible || rightAnim.wantsVisible || leftPresent || rightPresent) {
            scheduleNextFrame()
        } else {
            stopLoop()
        }
    }

    private fun drawSide(
        canvas: Canvas,
        isLeft: Boolean,
        anim: SideAnim,
        railTop: Int,
        w: Float,
        h: Float,
        alphaMult: Float
    ) {
        val vis = anim.visibility
        if (vis <= 0.004f) return

        val easedSlide = easeOutCubic(anim.slideProgress)
        val maxSlidePx = w * (MAX_DEPTH_FRAC + 0.04f)
        val slideOffsetPx = (if (isLeft) -1f else 1f) * (1f - easedSlide) * maxSlidePx

        val targetColor = lerpColor(COLOR_BLUE, COLOR_GREEN, anim.mergeT)
        val currentColor = lerpColor(COLOR_AMBER, COLOR_GREEN, anim.mergeT)
        val phaseBase = if (isLeft) 0f else 2.1f

        canvas.save()
        canvas.translate(slideOffsetPx, 0f)

        // Target wave (Muted Blue -> merges to Green)
        drawSingleEdgeWave(
            canvas = canvas,
            isLeft = isLeft,
            heightVal = anim.tgtH,
            rotVal = anim.tgtR,
            angleVal = anim.tgtA,
            railTop = railTop,
            color = targetColor,
            opacity = vis * alphaMult,
            flash = anim.flash,
            phaseSeed = phaseBase,
            w = w,
            h = h
        )

        // Current wave (Muted Amber -> blends into Target as mergeT -> 1)
        val curVis = vis * (1f - anim.mergeT * 0.78f) * alphaMult
        if (curVis > 0.004f) {
            drawSingleEdgeWave(
                canvas = canvas,
                isLeft = isLeft,
                heightVal = anim.curH,
                rotVal = anim.curR,
                angleVal = anim.curA,
                railTop = railTop,
                color = currentColor,
                opacity = curVis,
                flash = anim.flash * 0.85f,
                phaseSeed = phaseBase + 1.3f,
                w = w,
                h = h
            )
        }

        canvas.restore()
    }

    private fun drawSingleEdgeWave(
        canvas: Canvas,
        isLeft: Boolean,
        heightVal: Float,
        rotVal: Float,
        angleVal: Float,
        railTop: Int,
        color: Int,
        opacity: Float,
        flash: Float,
        phaseSeed: Float,
        w: Float,
        h: Float
    ) {
        val centerY = heightToY(heightVal, railTop, h)
        val edgeX = if (isLeft) 0f else w

        fillPath.rewind()
        ridgePath.rewind()
        subPath.rewind()

        fillPath.moveTo(edgeX, 0f)
        for (i in 0..WAVE_SAMPLES) {
            val s = (i.toFloat() / WAVE_SAMPLES) * h
            computeCrestPoint(
                s = s,
                centerY = centerY,
                viewWidth = w,
                viewHeight = h,
                rotation = rotVal,
                angle = angleVal,
                maxDepthFrac = MAX_DEPTH_FRAC,
                timeSec = elapsedSec,
                phaseOffset = phaseSeed,
                depthScale = 1.0f,
                outXY = scratchXY
            )
            val x = if (isLeft) scratchXY[0] else (w - scratchXY[0])
            val y = scratchXY[1]
            fillPath.lineTo(x, y)
            if (i == 0) ridgePath.moveTo(x, y) else ridgePath.lineTo(x, y)

            // Secondary living silk filament
            computeCrestPoint(
                s = s,
                centerY = centerY,
                viewWidth = w,
                viewHeight = h,
                rotation = rotVal,
                angle = angleVal,
                maxDepthFrac = MAX_DEPTH_FRAC,
                timeSec = elapsedSec * 1.07f,
                phaseOffset = phaseSeed + 1.5f,
                depthScale = 0.78f,
                outXY = scratchXY
            )
            val sx = if (isLeft) scratchXY[0] else (w - scratchXY[0])
            val sy = scratchXY[1]
            if (i == 0) subPath.moveTo(sx, sy) else subPath.lineTo(sx, sy)
        }
        fillPath.lineTo(edgeX, h)
        fillPath.close()

        // 1. Soft translucent volumetric fill tucked along the bezel
        fillPaint.color = withAlpha(color, (0.20f + flash * 0.16f) * opacity)
        canvas.drawPath(fillPath, fillPaint)

        // 2. Ambient glow at the angled crest tip
        computeCrestPoint(
            s = centerY,
            centerY = centerY,
            viewWidth = w,
            viewHeight = h,
            rotation = rotVal,
            angle = angleVal,
            maxDepthFrac = MAX_DEPTH_FRAC,
            timeSec = elapsedSec,
            phaseOffset = phaseSeed,
            depthScale = 1.0f,
            outXY = scratchXY
        )
        val tipDepth = scratchXY[0]
        val tipX = if (isLeft) tipDepth else (w - tipDepth)
        val tipY = scratchXY[1]
        val glowX = if (isLeft) tipDepth * 0.82f else (w - tipDepth * 0.82f)

        val outerGlowR = (40f + flash * 22f) * density
        glowPaint.color = withAlpha(color, (0.12f + flash * 0.14f) * opacity)
        canvas.drawCircle(glowX, tipY, outerGlowR, glowPaint)
        glowPaint.color = withAlpha(color, (0.20f + flash * 0.18f) * opacity)
        canvas.drawCircle(glowX, tipY, outerGlowR * 0.50f, glowPaint)

        // 3. Secondary drifting silk filament
        subPaint.color = withAlpha(color, 0.28f * opacity)
        subPaint.strokeWidth = 1.8f * density
        canvas.drawPath(subPath, subPaint)

        // 4. Primary glowing ridge (kept <= 9dp halo so Mali-T860 HWUI tessellates cleanly)
        haloPaint.color = withAlpha(color, (0.15f + flash * 0.14f) * opacity)
        haloPaint.strokeWidth = (9.5f + flash * 4.5f) * density
        canvas.drawPath(ridgePath, haloPaint)

        midPaint.color = withAlpha(color, (0.38f + flash * 0.22f) * opacity)
        midPaint.strokeWidth = (4.2f + flash * 1.8f) * density
        canvas.drawPath(ridgePath, midPaint)

        val brightColor = brightenColor(color, 68)
        corePaint.color = withAlpha(brightColor, (0.88f + flash * 0.12f) * opacity)
        corePaint.strokeWidth = 1.8f * density
        canvas.drawPath(ridgePath, corePaint)

        // 5. Directional energy wisp off the sharp crest tip
        val effectiveAngle = if (angleVal < 0.5f) 3f else angleVal
        val angleNorm = ((effectiveAngle - 3f) / 2f).coerceIn(-1f, 1f)
        if (abs(angleNorm) > 0.12f) {
            val dirX = if (isLeft) 1f else -1f
            val len = 18f * density * abs(angleNorm)
            val endX = tipX + dirX * (len * 0.45f)
            val endY = tipY - angleNorm * len * 1.3f
            midPaint.color = withAlpha(brightColor, 0.48f * opacity)
            midPaint.strokeWidth = 2.0f * density
            canvas.drawLine(tipX, tipY, endX, endY, midPaint)
        }
    }

    private fun drawParticles(
        canvas: Canvas,
        dt: Float,
        railTop: Int,
        w: Float,
        h: Float,
        alphaMult: Float
    ) {
        val maxSlidePx = w * (MAX_DEPTH_FRAC + 0.04f)
        for (p in particles) {
            val anim = if (p.isLeft) leftAnim else rightAnim
            val vis = anim.visibility
            if (vis <= 0.01f) continue

            val heightVal = if (p.isTarget) anim.tgtH else anim.curH
            val rotVal = if (p.isTarget) anim.tgtR else anim.curR
            val angleVal = if (p.isTarget) anim.tgtA else anim.curA

            val effectiveAngle = if (angleVal < 0.5f) 3f else angleVal
            val angleBias = -((effectiveAngle - 3f) / 2f) * 0.075f

            if (p.nearCrest) {
                p.crestRelY += (p.vy * 0.7f + angleBias) * dt
                if (abs(p.crestRelY) > 0.16f) {
                    p.crestRelY = if (p.crestRelY > 0f) -0.14f else 0.14f
                }
            } else {
                p.yNorm = (p.yNorm + (p.vy + angleBias * 0.4f) * dt + 1f) % 1f
            }

            val centerY = heightToY(heightVal, railTop, h)
            val s = if (p.nearCrest) {
                (centerY + p.crestRelY * h).coerceIn(12f, h - 12f)
            } else {
                p.yNorm * h
            }

            computeCrestPoint(
                s = s,
                centerY = centerY,
                viewWidth = w,
                viewHeight = h,
                rotation = rotVal,
                angle = angleVal,
                maxDepthFrac = MAX_DEPTH_FRAC,
                timeSec = elapsedSec,
                phaseOffset = if (p.isTarget) 0f else 1.3f,
                depthScale = 1.0f,
                outXY = scratchXY
            )

            val easedSlide = easeOutCubic(anim.slideProgress)
            val slideOffsetPx = (if (p.isLeft) -1f else 1f) * (1f - easedSlide) * maxSlidePx
            val shimmerX = sin(elapsedSec * 2.2f + p.phase) * 3.5f * density
            val depthPx = scratchXY[0]
            val rawX = if (p.isLeft) {
                depthPx + p.xOffsetDp * density * 0.45f + shimmerX
            } else {
                w - depthPx - p.xOffsetDp * density * 0.45f - shimmerX
            }
            val x = rawX + slideOffsetPx
            val y = scratchXY[1]

            val col = if (p.isTarget) {
                lerpColor(COLOR_BLUE, COLOR_GREEN, anim.mergeT)
            } else {
                lerpColor(COLOR_AMBER, COLOR_GREEN, anim.mergeT)
            }

            val crestFade = if (p.nearCrest) {
                max(0f, 1f - abs(p.crestRelY) / 0.16f)
            } else {
                sin((y / h) * Math.PI.toFloat()).coerceAtLeast(0f)
            }
            val finalAlpha = p.baseAlpha * crestFade * vis * alphaMult * (0.85f + anim.flash * 0.45f)
            if (finalAlpha <= 0.01f) continue

            val rPx = p.sizeDp * density * (1f + anim.flash * 0.5f)
            particlePaint.color = withAlpha(col, finalAlpha * 0.34f)
            canvas.drawCircle(x, y, rPx * 2.5f, particlePaint)
            particlePaint.color = withAlpha(brightenColor(col, 75), finalAlpha)
            canvas.drawCircle(x, y, rPx, particlePaint)
        }
    }

    private fun scheduleNextFrame() {
        if (animScheduled) return
        animScheduled = true
        postDelayed(frameTick, FRAME_INTERVAL_MS)
    }

    private fun stopLoop() {
        removeCallbacks(frameTick)
        animScheduled = false
        lastFrameMs = 0L
    }

    internal class SideAnim {
        var initialized = false
        var aligned = false
        var wantsVisible = false
        var slideProgress = 0f
        var visibility = 0f
        var mergeT = 0f
        var flash = 0f
        var holdSec = 0f

        var curH = 5f
        var curR = 4f
        var curA = 3f
        var tgtH = 5f
        var tgtR = 4f
        var tgtA = 3f

        var goalCurH = 5f
        var goalCurR = 4f
        var goalCurA = 3f
        var goalTgtH = 5f
        var goalTgtR = 4f
        var goalTgtA = 3f

        val isVisuallyPresent: Boolean
            get() = visibility > 0.005f && slideProgress > 0.005f

        fun resetHidden() {
            initialized = false
            aligned = false
            wantsVisible = false
            slideProgress = 0f
            visibility = 0f
            mergeT = 0f
            flash = 0f
            holdSec = 0f
        }
    }

    private class Particle(
        val isLeft: Boolean,
        val isTarget: Boolean,
        var yNorm: Float,
        val vy: Float,
        val xOffsetDp: Float,
        val sizeDp: Float,
        val baseAlpha: Float,
        val phase: Float,
        val nearCrest: Boolean,
        var crestRelY: Float
    )

    companion object {
        private const val TWO_PI = (Math.PI * 2.0).toFloat()
        private const val WAVE_SAMPLES = 48
        private const val PARTICLE_COUNT = 40
        private const val FRAME_INTERVAL_MS = 33L // ~30 fps, smooth and Mali-T860 friendly

        /** Sleek shallow edge-hugging max depth (18% of screen width). */
        internal const val MAX_DEPTH_FRAC = 0.18f
        private const val EMERGE_SPEED = 2.4f
        private const val EXIT_SPEED = 1.65f
        private const val FADE_IN_SPEED = 3.2f
        private const val FADE_OUT_SPEED = 1.35f
        private const val MERGE_HOLD_SEC = 0.65f

        // Muted cerulean blue (target), muted warm amber (current), serene emerald green (merged)
        internal const val COLOR_BLUE = 0xFF5C98DA.toInt()
        internal const val COLOR_AMBER = 0xFFDE9C4A.toInt()
        internal const val COLOR_GREEN = 0xFF4ACE8A.toInt()

        internal fun syncSideTargets(
            anim: SideAnim,
            arm: ArmGuideArm,
            state: ArmGuideState,
            railTop: Int
        ) {
            if (!arm.used) {
                anim.wantsVisible = false
                anim.aligned = false
                return
            }

            val liveH = arm.height.coerceIn(1, railTop).toFloat()
            val liveR = if (arm.stored) {
                1.5f
            } else {
                arm.rotation.coerceIn(
                    ArmPositionSets.ROTATION_LOCKS.first,
                    ArmPositionSets.ROTATION_LOCKS.last
                ).toFloat()
            }
            val liveA = if (arm.angle == ArmPositionSets.ANGLE_FOLDED) {
                3f
            } else {
                arm.angle.coerceIn(
                    ArmPositionSets.ANGLE_RANGE.first,
                    ArmPositionSets.ANGLE_RANGE.last
                ).toFloat()
            }

            val tgtH = nearestTarget(arm.height, state.heights, arm.height)
                .coerceIn(1, railTop).toFloat()
            val tgtR = nearestTarget(arm.rotation, state.rotations, ArmPositionSets.ROTATION_LOCKS.first)
                .coerceIn(ArmPositionSets.ROTATION_LOCKS.first, ArmPositionSets.ROTATION_LOCKS.last)
                .toFloat()
            val tgtA = nearestTarget(arm.angle, state.angles, 3)
                .coerceIn(ArmPositionSets.ANGLE_RANGE.first, ArmPositionSets.ANGLE_RANGE.last)
                .toFloat()

            anim.goalCurH = liveH
            anim.goalCurR = liveR
            anim.goalCurA = liveA
            anim.goalTgtH = tgtH
            anim.goalTgtR = tgtR
            anim.goalTgtA = tgtA

            if (!anim.initialized) {
                anim.curH = liveH
                anim.curR = liveR
                anim.curA = liveA
                anim.tgtH = tgtH
                anim.tgtR = tgtR
                anim.tgtA = tgtA
                anim.initialized = true
                anim.aligned = arm.matched
                anim.wantsVisible = !arm.matched
                if (arm.matched) {
                    anim.slideProgress = 0f
                    anim.visibility = 0f
                    anim.mergeT = 1f
                }
                return
            }

            if (arm.matched) {
                if (!anim.aligned) {
                    anim.aligned = true
                    if (anim.slideProgress > 0.05f || anim.visibility > 0.05f) {
                        anim.flash = 1.0f
                        anim.holdSec = 0f
                    }
                }
                anim.wantsVisible = false
            } else {
                anim.aligned = false
                anim.holdSec = 0f
                anim.wantsVisible = true
            }
        }

        internal fun stepSideAnim(anim: SideAnim, dt: Float) {
            if (!anim.initialized) return

            val posLerp = min(1f, dt * 8.5f)
            anim.curH = lerp(anim.curH, anim.goalCurH, posLerp)
            anim.curR = lerp(anim.curR, anim.goalCurR, posLerp)
            anim.curA = lerp(anim.curA, anim.goalCurA, posLerp)
            anim.tgtH = lerp(anim.tgtH, anim.goalTgtH, posLerp)
            anim.tgtR = lerp(anim.tgtR, anim.goalTgtR, posLerp)
            anim.tgtA = lerp(anim.tgtA, anim.goalTgtA, posLerp)

            if (anim.wantsVisible) {
                anim.slideProgress = min(1f, anim.slideProgress + dt * EMERGE_SPEED)
                anim.visibility = min(1f, anim.visibility + dt * FADE_IN_SPEED)
                anim.mergeT = max(0f, anim.mergeT - dt * 4.5f)
                anim.flash = max(0f, anim.flash - dt * 3.0f)
            } else if (anim.aligned && anim.isVisuallyPresent) {
                anim.mergeT = min(1f, anim.mergeT + dt * 4.2f)
                anim.flash = max(0f, anim.flash - dt * 1.45f)
                anim.holdSec += dt
                if (anim.holdSec >= MERGE_HOLD_SEC) {
                    anim.slideProgress = max(0f, anim.slideProgress - dt * EXIT_SPEED)
                    anim.visibility = max(0f, anim.visibility - dt * FADE_OUT_SPEED)
                }
            } else {
                anim.slideProgress = max(0f, anim.slideProgress - dt * EXIT_SPEED)
                anim.visibility = max(0f, anim.visibility - dt * FADE_OUT_SPEED)
            }
        }

        internal fun nearestTarget(current: Int, allowed: List<Int>, fallback: Int): Int {
            if (allowed.isEmpty()) return fallback
            var best = allowed[0]
            var bestDist = abs(current - best)
            for (i in 1 until allowed.size) {
                val candidate = allowed[i]
                val dist = abs(current - candidate)
                if (dist < bestDist) {
                    best = candidate
                    bestDist = dist
                }
            }
            return best
        }

        /** Maps rail height `1..railTop` (`1` bottom .. `railTop` top) to canvas Y coordinate. */
        internal fun heightToY(height: Float, railTop: Int, viewHeight: Float): Float {
            val span = max(1, railTop - 1).toFloat()
            val norm = ((height - 1f) / span).coerceIn(0f, 1f)
            return lerp(viewHeight * 0.85f, viewHeight * 0.15f, norm)
        }

        /**
         * Strictly-monotonic vertical edge wave point `{ depthPx, yPx }` at rail sample `s in [0..viewHeight]`.
         * Combines a tight asymmetric skewed Gaussian waist with a bounded parametric Y deflection so
         * `A1..A5` angles read sharply while guaranteeing `y(s)` never folds back on itself (HWUI safe).
         */
        internal fun computeCrestPoint(
            s: Float,
            centerY: Float,
            viewWidth: Float,
            viewHeight: Float,
            rotation: Float,
            angle: Float,
            maxDepthFrac: Float,
            timeSec: Float,
            phaseOffset: Float,
            depthScale: Float,
            outXY: FloatArray
        ) {
            val maxDepth = viewWidth * maxDepthFrac
            val baseDepth = viewWidth * 0.020f

            val rotNorm = ((rotation - 2f) / 4f).coerceIn(0f, 1f)
            val crestAmp = lerp(maxDepth * 0.44f, maxDepth, rotNorm) * depthScale

            val effectiveAngle = if (angle < 0.5f) 3f else angle
            val angleNorm = ((effectiveAngle - 3f) / 2f).coerceIn(-1f, 1f)

            val dy = s - centerY
            val baseSpread = max(16f, viewHeight * 0.038f)
            // Skewed waist: steeper leading slope in the target angle direction, longer trailing sweep
            val upperSpread = baseSpread * (1f - angleNorm * 0.42f)
            val lowerSpread = baseSpread * (1f + angleNorm * 0.42f)
            val activeSpread = max(12f, if (dy < 0f) upperSpread else lowerSpread)

            val ratio = dy / activeSpread
            val bell = exp(-0.5 * ratio * ratio).toFloat()
            val sharpBell = bell * (0.62f + 0.38f * bell)

            val sNorm = if (viewHeight > 0f) s / viewHeight else 0f
            val drift1 = sin(sNorm * 16f - timeSec * 2.4f + phaseOffset) * (1.8f + 2.8f * bell)
            val drift2 = sin(sNorm * 28f + timeSec * 3.2f + phaseOffset * 1.6f) * (0.9f + 1.5f * bell)
            val breathe = 1f + sin(timeSec * 2.0f + phaseOffset) * 0.04f

            val crestDepth = crestAmp * sharpBell * breathe
            val depth = max(2f, baseDepth + crestDepth + (drift1 + drift2) * (0.38f + 0.62f * bell))

            // Bounded parametric tip sweep derived from the compressed spread:
            // max |d(sharpBell)/d(dy)| <= 0.69 / minSpread, so 1.15 * minSpread guarantees
            // |d(yDeflect)/ds| <= 0.80 < 1.0 and strict monotonicity at every pixel.
            val minSpread = max(12f, baseSpread * (1f - abs(angleNorm) * 0.42f))
            val maxDeflect = minSpread * 1.15f
            val yDeflect = -angleNorm * sharpBell * maxDeflect
            val y = (s + yDeflect).coerceIn(0f, viewHeight)

            outXY[0] = depth
            outXY[1] = y
        }

        internal fun easeOutCubic(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            val inv = 1f - c
            return 1f - inv * inv * inv
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun lerpColor(c1: Int, c2: Int, t: Float): Int {
            val f = t.coerceIn(0f, 1f)
            val r = lerp(Color.red(c1).toFloat(), Color.red(c2).toFloat(), f).roundToInt()
            val g = lerp(Color.green(c1).toFloat(), Color.green(c2).toFloat(), f).roundToInt()
            val b = lerp(Color.blue(c1).toFloat(), Color.blue(c2).toFloat(), f).roundToInt()
            return Color.rgb(r, g, b)
        }

        private fun brightenColor(color: Int, delta: Int): Int = Color.rgb(
            min(255, Color.red(color) + delta),
            min(255, Color.green(color) + delta),
            min(255, Color.blue(color) + delta)
        )

        private fun withAlpha(color: Int, alphaFrac: Float): Int {
            val a = (alphaFrac.coerceIn(0f, 1f) * 255f).roundToInt()
            return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
        }

        private fun hashFloat(seed: Int): Float {
            var x = seed
            x = (x xor (x ushr 16)) * 0x45d9f3b
            x = (x xor (x ushr 16)) * 0x45d9f3b
            x = x xor (x ushr 16)
            return ((x and 0x7FFFFFFF) % 10000) / 10000f
        }
    }
}
