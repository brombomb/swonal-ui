package com.swonal.kiosk.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import com.swonal.kiosk.history.MuscleReadiness
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.history.BodyMapPaths
import com.swonal.kiosk.ui.history.ReadinessPaths

/**
 * Compact, reusable front & back vector muscle map for the live workout screen.
 * Shows recent muscle fatigue (warm amber/coral) alongside the active exercise's focus areas
 * (bright accent for primary muscles, lighter accent for secondary muscles).
 *
 * Allocation-free in [onDraw]: paths are parsed once per process via [ReadinessPaths] and
 * rescaled only when view dimensions change in [onSizeChanged].
 */
class MuscleMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = context.resources.displayMetrics.density
    private val outlineSrc = ReadinessPaths.outline
    private val neutralSrc = ReadinessPaths.neutral
    private val regionSrc = ReadinessPaths.regions

    private val outlineDst = Array(2) { Array(outlineSrc.size) { Path() } }
    private val neutralDst = Array(2) { f -> Array(neutralSrc[f].size * 2) { Path() } }
    private val regionDst = Array(regionSrc.size * 2) { Path() }

    private val regionStates = Array(regionSrc.size) { MuscleFocusMapRules.RegionState.NEUTRAL }
    private val regionFillColors = IntArray(regionSrc.size)
    private val figureLeft = FloatArray(2)
    private val matrix = Matrix()
    private val mirror = ReadinessPaths.mirrored()
    private val mirrorScaled = Matrix()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f, context.resources.displayMetrics)
        typeface = SwonalFonts.sansBold(context)
        textAlign = Paint.Align.CENTER
    }
    private val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8.5f, context.resources.displayMetrics)
        typeface = SwonalFonts.sansSemiBold(context)
    }

    // Read font metrics once (getFontMetrics allocates).
    private val captionAscent = captionPaint.fontMetrics.ascent
    private val captionHeight = captionPaint.fontMetrics.let { it.descent - it.ascent }
    private val legendCenterOffset = legendPaint.fontMetrics.let { (it.ascent + it.descent) / 2f }
    private val legendHeight = maxOf(legendPaint.fontMetrics.let { it.descent - it.ascent }, 7f * density)

    private val figureGap = 6f * density
    private val bottomGap = 4f * density
    private val dotRadius = 3f * density
    private val dotTextGap = 3f * density
    private val itemGap = 6f * density
    private val priWidth = legendPaint.measureText(LABEL_PRIMARY)
    private val secWidth = legendPaint.measureText(LABEL_SECONDARY)
    private val fatWidth = legendPaint.measureText(LABEL_FATIGUE)

    private var palette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private var colors: MuscleFocusMapRules.MapColors = MuscleFocusMapRules.colors(palette)

    private var figureW = 0f
    private var figureH = 0f
    private var scale = 1f
    private var captionBaseline = 0f
    private var legendCenterY = 0f
    private var legendStartX = 0f

    private var lastExercise: Exercise? = null
    private var lastReadiness: MuscleReadiness.Estimate? = null
    private var lastStateKey: String? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        applyTheme(palette)
        refreshRegionFills()
    }

    fun applyTheme(newPalette: SwonalPalette) {
        palette = newPalette
        colors = MuscleFocusMapRules.colors(newPalette)
        captionPaint.color = colors.caption
        legendPaint.color = colors.caption
        refreshRegionFills()
        invalidate()
    }

    fun setFocusAndFatigue(exercise: Exercise?, readiness: MuscleReadiness.Estimate?) {
        val key = buildStateKey(exercise, readiness)
        if (key == lastStateKey) return
        lastStateKey = key
        lastExercise = exercise
        lastReadiness = readiness
        val resolved = MuscleFocusMapRules.resolveRegionStates(exercise, readiness)
        for (i in regionSrc.indices) {
            regionStates[i] = resolved[regionSrc[i].muscle] ?: MuscleFocusMapRules.RegionState.NEUTRAL
        }
        refreshRegionFills()
        contentDescription = MuscleFocusMapRules.description(exercise, readiness)
        invalidate()
    }

    private fun buildStateKey(exercise: Exercise?, readiness: MuscleReadiness.Estimate?): String {
        val sb = StringBuilder(96)
        if (exercise != null) {
            sb.append(exercise.id).append('|')
            sb.append(exercise.catalogKey ?: "").append('|')
            sb.append(exercise.muscleGroup).append('|')
            for (g in exercise.muscleGroups) sb.append(g).append(',')
            val p = exercise.muscleProfile
            if (p != null) {
                sb.append('|')
                for (g in p.primary) sb.append(g).append(',')
                sb.append('|')
                for (g in p.secondary) sb.append(g).append(',')
            }
        }
        sb.append('#')
        if (readiness != null) {
            for (m in readiness.muscles) {
                if (m.recentExposure > 0.0) {
                    sb.append(m.group).append(':').append((m.recentExposure * 10.0).toInt()).append(';')
                }
            }
        }
        return sb.toString()
    }

    private fun refreshRegionFills() {
        for (i in regionStates.indices) {
            regionFillColors[i] = MuscleFocusMapRules.fillColorFor(regionStates[i], colors)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val padL = paddingLeft.toFloat()
        val padR = paddingRight.toFloat()
        val padT = paddingTop.toFloat()
        val padB = paddingBottom.toFloat()
        val availW = (w - padL - padR).coerceAtLeast(0f)
        val footerH = bottomGap + captionHeight + bottomGap + legendHeight
        val availH = (h - padT - padB - footerH).coerceAtLeast(0f)

        val maxHByWidth = ((availW - figureGap) / 2f).coerceAtLeast(0f) * BodyMapPaths.VIEW_HEIGHT / BodyMapPaths.VIEW_WIDTH
        figureH = minOf(availH, maxHByWidth).coerceAtLeast(0f)
        scale = if (figureH > 0f) figureH / BodyMapPaths.VIEW_HEIGHT else 0f
        figureW = BodyMapPaths.VIEW_WIDTH * scale

        val startX = padL + (availW - (2f * figureW + figureGap)) / 2f
        val topY = padT + (availH - figureH) / 2f

        for (f in 0..1) {
            figureLeft[f] = startX + f * (figureW + figureGap)
            matrix.setScale(scale, scale)
            matrix.postTranslate(figureLeft[f] - BodyMapPaths.VIEW_LEFT * scale, topY - BodyMapPaths.VIEW_TOP * scale)
            mirrorScaled.set(mirror)
            mirrorScaled.postConcat(matrix)
            for (i in outlineSrc.indices) {
                outlineSrc[i].transform(matrix, outlineDst[f][i])
            }
            for (i in neutralSrc[f].indices) {
                neutralSrc[f][i].transform(matrix, neutralDst[f][2 * i])
                neutralSrc[f][i].transform(mirrorScaled, neutralDst[f][2 * i + 1])
            }
            for (i in regionSrc.indices) {
                if (regionSrc[i].figure != f) continue
                regionSrc[i].path.transform(matrix, regionDst[2 * i])
                regionSrc[i].path.transform(mirrorScaled, regionDst[2 * i + 1])
            }
        }

        captionBaseline = topY + figureH + bottomGap - captionAscent
        legendCenterY = topY + figureH + bottomGap + captionHeight + bottomGap + legendHeight / 2f
        val totalLegendW = (dotRadius * 2f + dotTextGap) * 3f + priWidth + secWidth + fatWidth + itemGap * 2f
        legendStartX = padL + (availW - totalLegendW) / 2f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (figureH <= 0f) return

        val line = maxOf(scale, 0.85f)
        // 1. Base silhouettes + neutral anatomy
        for (f in 0..1) {
            fillPaint.color = colors.body
            strokePaint.color = colors.outline
            strokePaint.strokeWidth = line
            for (p in outlineDst[f]) {
                canvas.drawPath(p, fillPaint)
                canvas.drawPath(p, strokePaint)
            }
            fillPaint.color = colors.neutralFill
            strokePaint.color = colors.separator
            strokePaint.strokeWidth = 0.75f * line
            for (p in neutralDst[f]) {
                canvas.drawPath(p, fillPaint)
                canvas.drawPath(p, strokePaint)
            }
        }

        // 2. Muscle fills (neutral, fatigue, secondary, primary)
        strokePaint.color = colors.separator
        strokePaint.strokeWidth = 0.75f * line
        for (i in regionSrc.indices) {
            val state = regionStates[i]
            // Draw neutral base under semi-transparent secondary/fatigue fills so it stays solid.
            if (state != MuscleFocusMapRules.RegionState.NEUTRAL && state != MuscleFocusMapRules.RegionState.PRIMARY) {
                fillPaint.color = colors.neutralFill
                canvas.drawPath(regionDst[2 * i], fillPaint)
                canvas.drawPath(regionDst[2 * i + 1], fillPaint)
            }
            fillPaint.color = regionFillColors[i]
            canvas.drawPath(regionDst[2 * i], fillPaint)
            canvas.drawPath(regionDst[2 * i + 1], fillPaint)
            canvas.drawPath(regionDst[2 * i], strokePaint)
            canvas.drawPath(regionDst[2 * i + 1], strokePaint)
        }

        // 3. Crisp highlight outlines on secondary, then primary focus muscles
        strokePaint.color = colors.secondaryStroke
        strokePaint.strokeWidth = 1.15f * line
        for (i in regionSrc.indices) {
            if (regionStates[i] != MuscleFocusMapRules.RegionState.SECONDARY) continue
            canvas.drawPath(regionDst[2 * i], strokePaint)
            canvas.drawPath(regionDst[2 * i + 1], strokePaint)
        }
        strokePaint.color = colors.primaryStroke
        strokePaint.strokeWidth = 1.55f * line
        for (i in regionSrc.indices) {
            if (regionStates[i] != MuscleFocusMapRules.RegionState.PRIMARY) continue
            canvas.drawPath(regionDst[2 * i], strokePaint)
            canvas.drawPath(regionDst[2 * i + 1], strokePaint)
        }

        // 4. Front / Back labels
        canvas.drawText(CAPTION_FRONT, figureLeft[0] + figureW / 2f, captionBaseline, captionPaint)
        canvas.drawText(CAPTION_BACK, figureLeft[1] + figureW / 2f, captionBaseline, captionPaint)

        // 5. Compact 3-dot legend: Pri / Sec / Fat
        val textY = legendCenterY - legendCenterOffset
        var x = legendStartX
        x = drawLegendItem(canvas, x, textY, colors.primaryFill, LABEL_PRIMARY, priWidth)
        x = drawLegendItem(canvas, x + itemGap, textY, colors.secondaryFill, LABEL_SECONDARY, secWidth)
        drawLegendItem(canvas, x + itemGap, textY, colors.fatigueMidFill, LABEL_FATIGUE, fatWidth)
    }

    private fun drawLegendItem(
        canvas: Canvas,
        startX: Float,
        textY: Float,
        dotColor: Int,
        label: String,
        labelWidth: Float
    ): Float {
        fillPaint.color = dotColor
        canvas.drawCircle(startX + dotRadius, legendCenterY, dotRadius, fillPaint)
        val textX = startX + dotRadius * 2f + dotTextGap
        canvas.drawText(label, textX, textY, legendPaint)
        return textX + labelWidth
    }

    private companion object {
        const val CAPTION_FRONT = "FRONT"
        const val CAPTION_BACK = "BACK"
        const val LABEL_PRIMARY = "Pri"
        const val LABEL_SECONDARY = "Sec"
        const val LABEL_FATIGUE = "Fat"
    }
}
