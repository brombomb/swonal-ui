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
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.OffTonal
import com.swonal.kiosk.model.RoutineStep
import com.swonal.kiosk.model.TelemetryFrame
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
 * - Vertical position along the edge = arm height (`1..railTop`, Tonal V1 `H1..H9`). When an
 *   exercise accepts a height range (e.g. `H3–6`), the target wave stretches into a glowing plateau
 *   spanning the entire valid band with a highlight on the recommended notch.
 * - Inward wave crest depth = arm rotation (`R2..R6`, kept shallow along the screen edges). When a
 *   rotation range is allowed (e.g. `R3–5`), a soft inner/outer depth corridor is rendered.
 * - Aggressive, strictly-monotonic crest tilt = arm angle (`A1` down .. `A3` level .. `A5` up).
 * - Unilateral moves (`ONE SIDE AT A TIME`):
 *   - When both arms are candidates, the left and right target waves gently alternate breath so
 *     "either side" reads immediately.
 *   - When another unilateral move exists in the same routine block with a different arm position,
 *     the idle arm displays a softer indigo-blue pre-stage wave recommending that next position.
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
    private var effectiveRailTop: Int = ArmGuide.RAIL_TOP_V1
    private var active: Boolean = false
    private var unilateralBothCandidates: Boolean = false

    /** True while either side is visible or actively emerging (including pre-stage waves). */
    val hasVisibleWaves: Boolean
        get() = leftAnim.wantsVisible || rightAnim.wantsVisible ||
            leftAnim.isVisuallyPresent || rightAnim.isVisuallyPresent
    private var lastFrameMs: Long = 0L
    private var elapsedSec: Float = 0f
    private var animScheduled: Boolean = false

    internal val leftAnim = SideAnim()
    internal val rightAnim = SideAnim()

    // Pre-allocated drawing objects (zero GC pressure in onDraw)
    private val fillPath = Path()
    private val ridgePath = Path()
    private val subPath = Path()
    private val corridorInnerPath = Path()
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
     * @param activeExercise Active exercise metadata (for recommended notch + unilateral flag).
     * @param nextUnilateralExercise Optional next distinct unilateral exercise in the same routine
     *   block to pre-stage on the idle arm.
     * @param liveFrame Live telemetry frame (used to check whether the idle arm already matches
     *   [nextUnilateralExercise]).
     */
    fun update(
        state: ArmGuideState?,
        showLive: Boolean,
        exerciseKey: String? = null,
        activeExercise: Exercise? = null,
        nextUnilateralExercise: Exercise? = null,
        liveFrame: TelemetryFrame? = null,
        forceShow: Boolean = false
    ) {
        if (exerciseKey != lastExerciseKey) {
            val wasDrawingBeforeReset = leftAnim.isVisuallyPresent || rightAnim.isVisuallyPresent
            lastExerciseKey = exerciseKey
            leftAnim.resetHidden()
            rightAnim.resetHidden()
            if (wasDrawingBeforeReset) invalidate()
        }
        guideState = state
        active = showLive && state != null

        if (!active || state == null) {
            val wasDrawing = leftAnim.isVisuallyPresent || rightAnim.isVisuallyPresent
            leftAnim.resetHidden()
            rightAnim.resetHidden()
            unilateralBothCandidates = false
            effectiveRailTop = ArmGuide.RAIL_TOP_V1
            stopLoop()
            if (wasDrawing) invalidate()
            return
        }

        val railTop = computeRailTop(state, nextUnilateralExercise)
        effectiveRailTop = railTop
        val isOneSide = activeExercise != null && isOneSideExercise(activeExercise)
        unilateralBothCandidates = isOneSide &&
            state.left.used && state.right.used &&
            !state.left.matched && !state.right.matched

        val leftPrestage = nextUnilateralExercise != null && isOneSide && !state.left.used
        val rightPrestage = nextUnilateralExercise != null && isOneSide && !state.right.used

        if (leftPrestage && liveFrame != null) {
            syncPrestageSide(leftAnim, isLeft = true, nextEx = nextUnilateralExercise!!, frame = liveFrame, railTop = railTop, forceShow = forceShow)
        } else {
            syncSideTargets(leftAnim, state.left, state, activeExercise, railTop, forceShow = forceShow)
        }

        if (rightPrestage && liveFrame != null) {
            syncPrestageSide(rightAnim, isLeft = false, nextEx = nextUnilateralExercise!!, frame = liveFrame, railTop = railTop, forceShow = forceShow)
        } else {
            syncSideTargets(rightAnim, state.right, state, activeExercise, railTop, forceShow = forceShow)
        }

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
        lastExerciseKey = null
        unilateralBothCandidates = false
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

        val railTop = effectiveRailTop.coerceAtLeast(ArmGuide.RAIL_TOP_V1)

        stepSideAnim(leftAnim, dt)
        stepSideAnim(rightAnim, dt)

        val leftPresent = leftAnim.isVisuallyPresent
        val rightPresent = rightAnim.isVisuallyPresent
        if (!leftPresent && !rightPresent) {
            if (leftAnim.wantsVisible || rightAnim.wantsVisible) {
                scheduleNextFrame()
            } else {
                stopLoop()
            }
            return
        }

        val isLight = !palette.isDark
        val alphaMult = if (isLight) 0.80f else 1.0f

        // Option A: gentle alternating breath when both arms are candidates on a unilateral move
        val leftBreath = alternatingBreathMultiplier(isLeft = true, active = unilateralBothCandidates, timeSec = elapsedSec)
        val rightBreath = alternatingBreathMultiplier(isLeft = false, active = unilateralBothCandidates, timeSec = elapsedSec)

        if (leftPresent) {
            drawSide(canvas, isLeft = true, anim = leftAnim, railTop = railTop, w = w, h = h, alphaMult = alphaMult * leftBreath)
        }
        if (rightPresent) {
            drawSide(canvas, isLeft = false, anim = rightAnim, railTop = railTop, w = w, h = h, alphaMult = alphaMult * rightBreath)
        }

        drawParticles(canvas, dt, railTop, w, h, alphaMult, leftBreath, rightBreath)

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

        // Pre-stage waves on the idle arm use a softer indigo-blue + gentler opacity
        val baseTargetColor = if (anim.isPrestage) COLOR_PRESTAGE_BLUE else COLOR_BLUE
        val prestageAlpha = if (anim.isPrestage) 0.64f + 0.12f * sin(elapsedSec * 1.8f) else 1.0f

        val targetColor = lerpColor(baseTargetColor, COLOR_GREEN, anim.mergeT)
        val currentColor = lerpColor(COLOR_AMBER, COLOR_GREEN, anim.mergeT)
        val phaseBase = if (isLeft) 0f else 2.1f

        canvas.save()
        canvas.translate(slideOffsetPx, 0f)

        // Target wave (Muted Blue / Indigo Pre-stage -> merges to Green) with optional range plateau & rotation corridor
        drawTargetEdgeWave(
            canvas = canvas,
            isLeft = isLeft,
            anim = anim,
            railTop = railTop,
            color = targetColor,
            opacity = vis * alphaMult * prestageAlpha,
            flash = anim.flash,
            phaseSeed = phaseBase,
            w = w,
            h = h
        )

        // Current wave (Muted Amber -> blends into Target as mergeT -> 1)
        val curVis = vis * (1f - anim.mergeT * 0.78f) * alphaMult * (if (anim.isPrestage) 0.72f else 1.0f)
        if (curVis > 0.004f) {
            drawSingleEdgeWave(
                canvas = canvas,
                isLeft = isLeft,
                heightMin = anim.curH,
                heightMax = anim.curH,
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

    private fun drawTargetEdgeWave(
        canvas: Canvas,
        isLeft: Boolean,
        anim: SideAnim,
        railTop: Int,
        color: Int,
        opacity: Float,
        flash: Float,
        phaseSeed: Float,
        w: Float,
        h: Float
    ) {
        val hasRotCorridor = (anim.tgtRMax - anim.tgtRMin) >= 0.45f
        val outerRot = if (hasRotCorridor) anim.tgtRMax else anim.tgtR

        // Primary outer ridge (with height plateau when tgtHMin < tgtHMax)
        drawSingleEdgeWave(
            canvas = canvas,
            isLeft = isLeft,
            heightMin = anim.tgtHMin,
            heightMax = anim.tgtHMax,
            rotVal = outerRot,
            angleVal = anim.tgtA,
            railTop = railTop,
            color = color,
            opacity = opacity,
            flash = flash,
            phaseSeed = phaseSeed,
            w = w,
            h = h,
            angleRangeMin = anim.tgtAMin,
            angleRangeMax = anim.tgtAMax
        )

        // Rotation corridor: soft inner bound filament at tgtRMin so valid depth band reads clearly
        if (hasRotCorridor) {
            val topY = heightToY(anim.tgtHMax, railTop, h)
            val bottomY = heightToY(anim.tgtHMin, railTop, h)
            corridorInnerPath.rewind()
            for (i in 0..WAVE_SAMPLES) {
                val s = (i.toFloat() / WAVE_SAMPLES) * h
                computeRangeCrestPoint(
                    s = s,
                    topY = topY,
                    bottomY = bottomY,
                    viewWidth = w,
                    viewHeight = h,
                    rotation = anim.tgtRMin,
                    angle = anim.tgtA,
                    maxDepthFrac = MAX_DEPTH_FRAC,
                    timeSec = elapsedSec * 1.03f,
                    phaseOffset = phaseSeed + 0.7f,
                    depthScale = 1.0f,
                    outXY = scratchXY
                )
                val x = if (isLeft) scratchXY[0] else (w - scratchXY[0])
                val y = scratchXY[1]
                if (i == 0) corridorInnerPath.moveTo(x, y) else corridorInnerPath.lineTo(x, y)
            }
            subPaint.color = withAlpha(brightenColor(color, 45), 0.52f * opacity)
            subPaint.strokeWidth = 1.6f * density
            canvas.drawPath(corridorInnerPath, subPaint)
        }

        // Height plateau sweet-spot highlight at the recommended notch
        if ((anim.tgtHMax - anim.tgtHMin) >= 0.45f) {
            val recY = heightToY(anim.tgtHRec, railTop, h)
            val topY = heightToY(anim.tgtHMax, railTop, h)
            val bottomY = heightToY(anim.tgtHMin, railTop, h)
            computeRangeCrestPoint(
                s = recY,
                topY = topY,
                bottomY = bottomY,
                viewWidth = w,
                viewHeight = h,
                rotation = outerRot,
                angle = anim.tgtA,
                maxDepthFrac = MAX_DEPTH_FRAC,
                timeSec = elapsedSec,
                phaseOffset = phaseSeed,
                depthScale = 1.0f,
                outXY = scratchXY
            )
            val rx = if (isLeft) scratchXY[0] else (w - scratchXY[0])
            val ry = scratchXY[1]
            val bright = brightenColor(color, 85)
            glowPaint.color = withAlpha(color, 0.28f * opacity)
            canvas.drawCircle(rx, ry, 13f * density, glowPaint)
            glowPaint.color = withAlpha(bright, 0.85f * opacity)
            canvas.drawCircle(rx, ry, 3.6f * density, glowPaint)
        }
    }

    private fun drawSingleEdgeWave(
        canvas: Canvas,
        isLeft: Boolean,
        heightMin: Float,
        heightMax: Float,
        rotVal: Float,
        angleVal: Float,
        railTop: Int,
        color: Int,
        opacity: Float,
        flash: Float,
        phaseSeed: Float,
        w: Float,
        h: Float,
        angleRangeMin: Float = angleVal,
        angleRangeMax: Float = angleVal
    ) {
        val topY = heightToY(heightMax, railTop, h)
        val bottomY = heightToY(heightMin, railTop, h)
        val midY = (topY + bottomY) * 0.5f
        val edgeX = if (isLeft) 0f else w

        fillPath.rewind()
        ridgePath.rewind()
        subPath.rewind()

        fillPath.moveTo(edgeX, 0f)
        for (i in 0..WAVE_SAMPLES) {
            val s = (i.toFloat() / WAVE_SAMPLES) * h
            computeRangeCrestPoint(
                s = s,
                topY = topY,
                bottomY = bottomY,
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
            computeRangeCrestPoint(
                s = s,
                topY = topY,
                bottomY = bottomY,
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

        // 2. Ambient glow at the crest center
        computeRangeCrestPoint(
            s = midY,
            topY = topY,
            bottomY = bottomY,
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

        // 4. Primary glowing ridge (kept <= 9.5dp halo so Mali-T860 HWUI tessellates cleanly)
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

        // 5. Directional energy wisp(s) off the crest tip (fans across min..max if angle range)
        drawAngleWisp(canvas, isLeft, tipX, tipY, angleVal, brightColor, 0.48f * opacity)
        if ((angleRangeMax - angleRangeMin) >= 0.45f) {
            drawAngleWisp(canvas, isLeft, tipX, tipY, angleRangeMin, color, 0.30f * opacity)
            drawAngleWisp(canvas, isLeft, tipX, tipY, angleRangeMax, color, 0.30f * opacity)
        }
    }

    private fun drawAngleWisp(
        canvas: Canvas,
        isLeft: Boolean,
        tipX: Float,
        tipY: Float,
        angleVal: Float,
        color: Int,
        alpha: Float
    ) {
        val effectiveAngle = if (angleVal < 0.5f) 3f else angleVal
        val angleNorm = ((effectiveAngle - 3f) / 2f).coerceIn(-1f, 1f)
        if (abs(angleNorm) <= 0.12f) return
        val dirX = if (isLeft) 1f else -1f
        val len = 18f * density * abs(angleNorm)
        val endX = tipX + dirX * (len * 0.45f)
        val endY = tipY - angleNorm * len * 1.3f
        midPaint.color = withAlpha(color, alpha)
        midPaint.strokeWidth = 2.0f * density
        canvas.drawLine(tipX, tipY, endX, endY, midPaint)
    }

    private fun drawParticles(
        canvas: Canvas,
        dt: Float,
        railTop: Int,
        w: Float,
        h: Float,
        alphaMult: Float,
        leftBreath: Float,
        rightBreath: Float
    ) {
        val maxSlidePx = w * (MAX_DEPTH_FRAC + 0.04f)
        for (p in particles) {
            val anim = if (p.isLeft) leftAnim else rightAnim
            val vis = anim.visibility
            if (vis <= 0.01f) continue

            val breath = if (p.isLeft) leftBreath else rightBreath
            val prestageScale = if (anim.isPrestage) 0.65f else 1.0f

            val hMin = if (p.isTarget) anim.tgtHMin else anim.curH
            val hMax = if (p.isTarget) anim.tgtHMax else anim.curH
            val rotVal = if (p.isTarget) anim.tgtRMax else anim.curR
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

            val topY = heightToY(hMax, railTop, h)
            val bottomY = heightToY(hMin, railTop, h)
            val centerY = (topY + bottomY) * 0.5f
            val s = if (p.nearCrest) {
                (centerY + p.crestRelY * h).coerceIn(12f, h - 12f)
            } else {
                p.yNorm * h
            }

            computeRangeCrestPoint(
                s = s,
                topY = topY,
                bottomY = bottomY,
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

            val baseTgtCol = if (anim.isPrestage) COLOR_PRESTAGE_BLUE else COLOR_BLUE
            val col = if (p.isTarget) {
                lerpColor(baseTgtCol, COLOR_GREEN, anim.mergeT)
            } else {
                lerpColor(COLOR_AMBER, COLOR_GREEN, anim.mergeT)
            }

            val crestFade = if (p.nearCrest) {
                max(0f, 1f - abs(p.crestRelY) / 0.16f)
            } else {
                sin((y / h) * Math.PI.toFloat()).coerceAtLeast(0f)
            }
            val finalAlpha = p.baseAlpha * crestFade * vis * alphaMult * breath * prestageScale * (0.85f + anim.flash * 0.45f)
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
        var isPrestage = false
        var slideProgress = 0f
        var visibility = 0f
        var mergeT = 0f
        var flash = 0f
        var holdSec = 0f

        var curH = 5f
        var curR = 4f
        var curA = 3f
        var tgtH = 5f
        var tgtHMin = 5f
        var tgtHMax = 5f
        var tgtHRec = 5f
        var tgtR = 4f
        var tgtRMin = 4f
        var tgtRMax = 4f
        var tgtA = 3f
        var tgtAMin = 3f
        var tgtAMax = 3f

        var goalCurH = 5f
        var goalCurR = 4f
        var goalCurA = 3f
        var goalTgtH = 5f
        var goalTgtHMin = 5f
        var goalTgtHMax = 5f
        var goalTgtHRec = 5f
        var goalTgtR = 4f
        var goalTgtRMin = 4f
        var goalTgtRMax = 4f
        var goalTgtA = 3f
        var goalTgtAMin = 3f
        var goalTgtAMax = 3f

        val isVisuallyPresent: Boolean
            get() = visibility > 0.005f && slideProgress > 0.005f

        fun resetHidden() {
            initialized = false
            aligned = false
            wantsVisible = false
            isPrestage = false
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

        // Muted cerulean blue (active target), soft indigo-blue (up-next unilateral pre-stage),
        // muted warm amber (current), serene emerald green (merged)
        internal const val COLOR_BLUE = 0xFF5C98DA.toInt()
        internal const val COLOR_PRESTAGE_BLUE = 0xFF7B8AD6.toInt()
        internal const val COLOR_AMBER = 0xFFDE9C4A.toInt()
        internal const val COLOR_GREEN = 0xFF4ACE8A.toInt()

        /** True only for true single-arm ("one-side") moves; "alternating" moves use both arms. */
        internal fun isOneSideExercise(ex: Exercise): Boolean =
            ex.unilateral && ex.sides != com.swonal.kiosk.model.ExerciseFields.SIDES_ALTERNATING

        /**
         * Finds the next distinct one-side Tonal exercise in the same routine block (`blockIndex`)
         * whose target arm position differs from [activeExercise], so the idle arm can pre-stage it.
         */
        internal fun nextOtherUnilateralInBlock(
            activeExercise: Exercise?,
            routineSteps: List<RoutineStep>,
            currentStepIdx: Int,
            exercises: List<Exercise>
        ): Exercise? {
            if (activeExercise == null || !isOneSideExercise(activeExercise)) return null
            if (routineSteps.isEmpty() || currentStepIdx !in routineSteps.indices) return null
            val currentBlock = routineSteps[currentStepIdx].blockIndex
            val byId = exercises.associateBy { it.id }
            val activeCoords = ArmPositionSets.targetCoords(activeExercise)

            // Routine rounds are already expanded into individual steps: search strictly forward
            // so completed steps in the same block are never suggested again.
            for (idx in (currentStepIdx + 1) until routineSteps.size) {
                val step = routineSteps[idx]
                if (step.blockIndex != currentBlock) break
                if (step.exerciseId == activeExercise.id) continue
                val candidate = byId[step.exerciseId] ?: continue
                if (!isOneSideExercise(candidate) || OffTonal.isOffTonal(candidate)) continue
                if (ArmPositionSets.targetCoords(candidate) == activeCoords) continue
                return candidate
            }
            return null
        }

        /**
         * Returns the contiguous run `[min, max]` in [allowed] that contains [target].
         * Prevents drawing a height plateau across unaccepted gaps (e.g. `[4, 6]` won't cover `5`).
         */
        internal fun contiguousRunBounds(target: Int, allowed: List<Int>): Pair<Int, Int> {
            if (allowed.isEmpty()) return target to target
            val sorted = allowed.distinct().sorted()
            val idx = sorted.indexOf(target)
            if (idx < 0) return target to target
            var lo = idx
            var hi = idx
            while (lo > 0 && sorted[lo - 1] == sorted[lo] - 1) lo--
            while (hi + 1 < sorted.size && sorted[hi + 1] == sorted[hi] + 1) hi++
            return sorted[lo] to sorted[hi]
        }

        internal fun computeRailTop(state: ArmGuideState, nextUnilateral: Exercise?): Int {
            val nextMaxH = nextUnilateral?.let { ArmPositionSets.heightSet(it).maxOrNull() } ?: 0
            return max(state.railTop, max(ArmGuide.RAIL_TOP_V1, nextMaxH))
                .coerceAtMost(ArmPositionSets.HEIGHT_RANGE.last)
        }

        internal fun alternatingBreathMultiplier(isLeft: Boolean, active: Boolean, timeSec: Float): Float {
            if (!active) return 1f
            val wave = sin(timeSec * 2.4f)
            val phase = if (isLeft) (0.5f + 0.5f * wave) else (0.5f - 0.5f * wave)
            return 0.46f + 0.54f * phase
        }

        internal fun syncSideTargets(
            anim: SideAnim,
            arm: ArmGuideArm,
            state: ArmGuideState,
            activeExercise: Exercise? = null,
            railTop: Int = state.railTop,
            forceShow: Boolean = false
        ) {
            anim.isPrestage = false
            if (!arm.used) {
                anim.wantsVisible = false
                anim.aligned = false
                return
            }

            val liveH = arm.height.coerceIn(1, railTop).toFloat()
            val liveR = if (arm.stored) {
                1.0f
            } else {
                arm.rotation.coerceIn(
                    ArmPositionSets.ROTATION_LOCKS.first,
                    ArmPositionSets.ROTATION_LOCKS.last
                ).toFloat()
            }
            val liveA = if (arm.angle == ArmPositionSets.ANGLE_FOLDED) {
                0f
            } else {
                arm.angle.coerceIn(
                    ArmPositionSets.ANGLE_RANGE.first,
                    ArmPositionSets.ANGLE_RANGE.last
                ).toFloat()
            }

            val tgtHInt = nearestTarget(arm.height, state.heights, arm.height).coerceIn(1, railTop)
            val (runMinH, runMaxH) = contiguousRunBounds(tgtHInt, state.heights)
            val tgtH = tgtHInt.toFloat()
            val tgtHMin = runMinH.coerceIn(1, railTop).toFloat()
            val tgtHMax = runMaxH.coerceIn(1, railTop).toFloat()
            val tgtHRec = (activeExercise?.recommendedHeight?.takeIf { it in runMinH..runMaxH } ?: tgtHInt)
                .coerceIn(1, railTop).toFloat()

            val tgtR = nearestTarget(arm.rotation, state.rotations, ArmPositionSets.ROTATION_LOCKS.first)
                .coerceIn(ArmPositionSets.ROTATION_LOCKS.first, ArmPositionSets.ROTATION_LOCKS.last)
                .toFloat()
            val tgtRMin = (state.rotations.minOrNull() ?: tgtR.roundToInt())
                .coerceIn(ArmPositionSets.ROTATION_LOCKS.first, ArmPositionSets.ROTATION_LOCKS.last)
                .toFloat()
            val tgtRMax = (state.rotations.maxOrNull() ?: tgtR.roundToInt())
                .coerceIn(ArmPositionSets.ROTATION_LOCKS.first, ArmPositionSets.ROTATION_LOCKS.last)
                .toFloat()

            val tgtA = nearestTarget(arm.angle, state.angles, 3)
                .coerceIn(ArmPositionSets.ANGLE_RANGE.first, ArmPositionSets.ANGLE_RANGE.last)
                .toFloat()
            val tgtAMin = (state.angles.minOrNull() ?: tgtA.roundToInt())
                .coerceIn(ArmPositionSets.ANGLE_RANGE.first, ArmPositionSets.ANGLE_RANGE.last)
                .toFloat()
            val tgtAMax = (state.angles.maxOrNull() ?: tgtA.roundToInt())
                .coerceIn(ArmPositionSets.ANGLE_RANGE.first, ArmPositionSets.ANGLE_RANGE.last)
                .toFloat()

            applyTargetsToAnim(
                anim = anim,
                liveH = liveH, liveR = liveR, liveA = liveA,
                tgtH = tgtH, tgtHMin = tgtHMin, tgtHMax = tgtHMax, tgtHRec = tgtHRec,
                tgtR = tgtR, tgtRMin = tgtRMin, tgtRMax = tgtRMax,
                tgtA = tgtA, tgtAMin = tgtAMin, tgtAMax = tgtAMax,
                matched = arm.matched,
                forceShow = forceShow
            )
        }

        internal fun syncPrestageSide(
            anim: SideAnim,
            isLeft: Boolean,
            nextEx: Exercise,
            frame: TelemetryFrame,
            railTop: Int,
            forceShow: Boolean = false
        ) {
            anim.isPrestage = true
            val arms = frame.armPositions
            val rawH = if (isLeft) arms.height.left else arms.height.right
            val rawR = if (isLeft) arms.rotation.left else arms.rotation.right
            val rawA = if (isLeft) arms.angle.left else arms.angle.right
            val unlocked = if (isLeft) {
                arms.height.leftUnlocked || arms.rotation.leftUnlocked || arms.angle.leftUnlocked
            } else {
                arms.height.rightUnlocked || arms.rotation.rightUnlocked || arms.angle.rightUnlocked
            }

            val heights = ArmPositionSets.heightSet(nextEx)
            val rotations = ArmPositionSets.rotationSet(nextEx)
            val angles = ArmPositionSets.angleSet(nextEx)

            val matched = !unlocked &&
                ArmPositionSets.heightMatches(nextEx, rawH) &&
                ArmPositionSets.rotationMatches(nextEx, rawR) &&
                ArmPositionSets.angleMatches(nextEx, rawA)

            val liveH = (if (rawH > 0) rawH else anim.curH.roundToInt()).coerceIn(1, railTop).toFloat()
            val liveR = when {
                rawR in ArmPositionSets.ROTATION_LOCKS -> rawR.toFloat()
                rawR == 1 -> 1.0f
                else -> anim.curR
            }
            val liveA = if (rawA == ArmPositionSets.ANGLE_FOLDED) {
                0f
            } else {
                rawA.coerceIn(ArmPositionSets.ANGLE_RANGE.first, ArmPositionSets.ANGLE_RANGE.last).toFloat()
            }

            val tgtHInt = nearestTarget(liveH.roundToInt(), heights, nextEx.recommendedHeight).coerceIn(1, railTop)
            val (runMinH, runMaxH) = contiguousRunBounds(tgtHInt, heights)
            val tgtH = tgtHInt.toFloat()
            val tgtHMin = runMinH.coerceIn(1, railTop).toFloat()
            val tgtHMax = runMaxH.coerceIn(1, railTop).toFloat()
            val tgtHRec = (nextEx.recommendedHeight.takeIf { it in runMinH..runMaxH } ?: tgtHInt)
                .coerceIn(1, railTop).toFloat()

            val tgtR = nearestTarget(liveR.roundToInt(), rotations, ArmPositionSets.ROTATION_LOCKS.first)
                .coerceIn(ArmPositionSets.ROTATION_LOCKS.first, ArmPositionSets.ROTATION_LOCKS.last).toFloat()
            val tgtRMin = (rotations.minOrNull() ?: tgtR.roundToInt())
                .coerceIn(ArmPositionSets.ROTATION_LOCKS.first, ArmPositionSets.ROTATION_LOCKS.last).toFloat()
            val tgtRMax = (rotations.maxOrNull() ?: tgtR.roundToInt())
                .coerceIn(ArmPositionSets.ROTATION_LOCKS.first, ArmPositionSets.ROTATION_LOCKS.last).toFloat()

            val tgtA = nearestTarget(liveA.roundToInt(), angles, 3)
                .coerceIn(ArmPositionSets.ANGLE_RANGE.first, ArmPositionSets.ANGLE_RANGE.last).toFloat()
            val tgtAMin = (angles.minOrNull() ?: tgtA.roundToInt())
                .coerceIn(ArmPositionSets.ANGLE_RANGE.first, ArmPositionSets.ANGLE_RANGE.last).toFloat()
            val tgtAMax = (angles.maxOrNull() ?: tgtA.roundToInt())
                .coerceIn(ArmPositionSets.ANGLE_RANGE.first, ArmPositionSets.ANGLE_RANGE.last).toFloat()

            applyTargetsToAnim(
                anim = anim,
                liveH = liveH, liveR = liveR, liveA = liveA,
                tgtH = tgtH, tgtHMin = tgtHMin, tgtHMax = tgtHMax, tgtHRec = tgtHRec,
                tgtR = tgtR, tgtRMin = tgtRMin, tgtRMax = tgtRMax,
                tgtA = tgtA, tgtAMin = tgtAMin, tgtAMax = tgtAMax,
                matched = matched,
                forceShow = forceShow
            )
        }

        private fun applyTargetsToAnim(
            anim: SideAnim,
            liveH: Float, liveR: Float, liveA: Float,
            tgtH: Float, tgtHMin: Float, tgtHMax: Float, tgtHRec: Float,
            tgtR: Float, tgtRMin: Float, tgtRMax: Float,
            tgtA: Float, tgtAMin: Float, tgtAMax: Float,
            matched: Boolean,
            forceShow: Boolean = false
        ) {
            anim.goalCurH = liveH
            anim.goalCurR = liveR
            anim.goalCurA = liveA
            anim.goalTgtH = tgtH
            anim.goalTgtHMin = tgtHMin
            anim.goalTgtHMax = tgtHMax
            anim.goalTgtHRec = tgtHRec
            anim.goalTgtR = tgtR
            anim.goalTgtRMin = tgtRMin
            anim.goalTgtRMax = tgtRMax
            anim.goalTgtA = tgtA
            anim.goalTgtAMin = tgtAMin
            anim.goalTgtAMax = tgtAMax

            if (!anim.initialized) {
                anim.curH = liveH; anim.curR = liveR; anim.curA = liveA
                anim.tgtH = tgtH; anim.tgtHMin = tgtHMin; anim.tgtHMax = tgtHMax; anim.tgtHRec = tgtHRec
                anim.tgtR = tgtR; anim.tgtRMin = tgtRMin; anim.tgtRMax = tgtRMax
                anim.tgtA = tgtA; anim.tgtAMin = tgtAMin; anim.tgtAMax = tgtAMax
                anim.initialized = true
                anim.aligned = matched
                anim.wantsVisible = !matched || forceShow
                if (matched && !forceShow) {
                    anim.slideProgress = 0f
                    anim.visibility = 0f
                    anim.mergeT = 1f
                }
                return
            }

            if (matched) {
                if (!anim.aligned) {
                    anim.aligned = true
                    if (anim.slideProgress > 0.05f || anim.visibility > 0.05f) {
                        anim.flash = 1.0f
                        anim.holdSec = 0f
                    }
                }
                anim.wantsVisible = forceShow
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
            anim.tgtHMin = lerp(anim.tgtHMin, anim.goalTgtHMin, posLerp)
            anim.tgtHMax = lerp(anim.tgtHMax, anim.goalTgtHMax, posLerp)
            anim.tgtHRec = lerp(anim.tgtHRec, anim.goalTgtHRec, posLerp)
            anim.tgtR = lerp(anim.tgtR, anim.goalTgtR, posLerp)
            anim.tgtRMin = lerp(anim.tgtRMin, anim.goalTgtRMin, posLerp)
            anim.tgtRMax = lerp(anim.tgtRMax, anim.goalTgtRMax, posLerp)
            anim.tgtA = lerp(anim.tgtA, anim.goalTgtA, posLerp)
            anim.tgtAMin = lerp(anim.tgtAMin, anim.goalTgtAMin, posLerp)
            anim.tgtAMax = lerp(anim.tgtAMax, anim.goalTgtAMax, posLerp)

            if (anim.wantsVisible) {
                anim.slideProgress = min(1f, anim.slideProgress + dt * EMERGE_SPEED)
                anim.visibility = min(1f, anim.visibility + dt * FADE_IN_SPEED)
                if (anim.aligned) {
                    anim.mergeT = min(1f, anim.mergeT + dt * 4.2f)
                } else {
                    anim.mergeT = max(0f, anim.mergeT - dt * 4.5f)
                }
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

        /** Single-point convenience overload delegating to [computeRangeCrestPoint]. */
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
        ) = computeRangeCrestPoint(
            s = s,
            topY = centerY,
            bottomY = centerY,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            rotation = rotation,
            angle = angle,
            maxDepthFrac = maxDepthFrac,
            timeSec = timeSec,
            phaseOffset = phaseOffset,
            depthScale = depthScale,
            outXY = outXY
        )

        /**
         * Strictly-monotonic vertical edge wave point `{ depthPx, yPx }` at rail sample `s in [0..viewHeight]`.
         * When `topY < bottomY` (an acceptable height range like `H3–6`), forms a smooth flat-topped
         * plateau across `[topY, bottomY]` with angled slopes outside the band.
         */
        internal fun computeRangeCrestPoint(
            s: Float,
            topY: Float,
            bottomY: Float,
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

            // Stored rotation (R1, < 2) renders visibly shallower than R2 so R1 never overlaps an R2 target.
            val crestAmp = if (rotation < 2f) {
                val storedFrac = ((rotation - 1f).coerceIn(0f, 1f))
                lerp(maxDepth * 0.16f, maxDepth * 0.44f, storedFrac) * depthScale
            } else {
                val rotNorm = ((rotation - 2f) / 4f).coerceIn(0f, 1f)
                lerp(maxDepth * 0.44f, maxDepth, rotNorm) * depthScale
            }

            // Folded angle (A0, < 0.5) sweeps downward (like folded away) so it stays distinct from level A3.
            val angleNorm = if (angle < 0.5f) {
                -1f
            } else {
                ((angle - 3f) / 2f).coerceIn(-1f, 1f)
            }

            val loY = min(topY, bottomY)
            val hiY = max(topY, bottomY)
            val dy = when {
                s < loY -> s - loY
                s > hiY -> s - hiY
                else -> 0f
            }

            val baseSpread = max(16f, viewHeight * 0.038f)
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
