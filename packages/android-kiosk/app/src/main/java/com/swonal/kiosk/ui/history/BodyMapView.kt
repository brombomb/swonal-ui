package com.swonal.kiosk.ui.history

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.View
import androidx.core.graphics.PathParser
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlin.math.ceil

/** Pure rules for the Summary body map, kept apart from the view so they can be unit-tested. */
internal object BodyMapShading {

    /** Shading strengths for a trained muscle; [LEVELS] is the period's heaviest. */
    const val LEVELS = 4

    /** At most this many muscles are named in the map's description, heaviest first. */
    const val DESCRIBED_MUSCLES = 5

    /** The muscle tone (neutral regions): the palette's muted text color at this alpha. */
    const val MUSCLE_TONE_ALPHA = 0.3f

    /** The silhouette's outline: the palette's muted text color at this alpha. */
    const val OUTLINE_ALPHA = 0.5f

    /**
     * The accent laid over the muscle tone at each level, 1..[LEVELS] (index 0 unused). The values
     * match the Calendar's day shades (CalendarTab), so the two History heat scales read alike.
     */
    private val LEVEL_ALPHAS = floatArrayOf(0f, 0.25f, 0.45f, 0.7f, 1f)

    /** The accent's alpha at [level] (1..[LEVELS]); 0 for an untrained muscle. */
    fun alpha(level: Int): Float = LEVEL_ALPHAS[level.coerceIn(0, LEVELS)]

    /**
     * 0 for no load, else 1..[LEVELS] by [load]'s share of [max] (the period's heaviest shaded
     * muscle) in quarters: up to a quarter of the heaviest is 1, the heaviest itself is [LEVELS].
     */
    fun level(load: Double, max: Double): Int {
        if (load <= 0.0 || max <= 0.0) return 0
        return ceil(load / max * LEVELS).toInt().coerceIn(1, LEVELS)
    }

    /** The muscles of [load] the map can shade, heaviest first (ties by name), with load above zero. */
    fun shaded(load: Map<String, Double>): List<Pair<String, Double>> =
        load.filter { (muscle, sets) -> sets > 0.0 && muscle in BodyMapPaths.MUSCLES }
            .toList()
            .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })

    /** Each map muscle's level in [load] (see [level]); muscles without load are left out. */
    fun levels(load: Map<String, Double>): Map<String, Int> {
        val shaded = shaded(load)
        val max = shaded.firstOrNull()?.second ?: return emptyMap()
        return shaded.associate { (muscle, sets) -> muscle to level(sets, max) }
    }

    /**
     * What the map says to a screen reader: "Muscles trained: Quads, Glutes, Pecs", naming at most
     * [DESCRIBED_MUSCLES] heaviest first and counting the rest; "No sets yet" when the period has no
     * sets ([hasSets] false); and "none shown on the map" when its sets work no muscle the map draws
     * (e.g. only a custom exercise's broad tags, or none at all).
     */
    fun description(load: Map<String, Double>, hasSets: Boolean): String {
        if (!hasSets) return "No sets yet"
        val shaded = shaded(load)
        if (shaded.isEmpty()) return "Muscles trained: none shown on the map"
        val named = shaded.take(DESCRIBED_MUSCLES).joinToString(", ") { it.first }
        val more = shaded.size - DESCRIBED_MUSCLES
        return if (more > 0) "Muscles trained: $named, and $more more" else "Muscles trained: $named"
    }

    /** The map's colors, from the palette only. */
    data class Colors(val body: Int, val outline: Int, val muscleTone: Int, val separator: Int, val accent: Int)

    /**
     * The silhouette uses the elevated surface, the muscle tone and outline the muted text color,
     * the lines between muscles the card's own surface, and shading the accent ink (the accent on
     * dark, darkened for contrast on light).
     */
    fun colors(p: SwonalPalette): Colors = Colors(
        body = p.bgElevated,
        outline = ColorMath.withAlpha(p.textMuted, OUTLINE_ALPHA),
        muscleTone = ColorMath.withAlpha(p.textMuted, MUSCLE_TONE_ALPHA),
        separator = p.bgSurfaceSolid,
        accent = p.accentInk
    )
}

/**
 * Display-only front and back figures for a Summary period, each muscle shaded by its load
 * ([BodyMapShading]) with a small "Lighter ■■■■ More" legend underneath. The regions are too small
 * for 48 dp touch targets, so nothing is tappable; the numbers stay in the bars below it.
 * Paths are parsed once per process and scaled into this view's own paths only when its size
 * changes, so drawing allocates nothing.
 */
@SuppressLint("ViewConstructor") // Built in code only, with its palette.
internal class BodyMapView(context: Context, palette: SwonalPalette) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val colors = BodyMapShading.colors(palette)

    private val outlineSrc = UNIT.outline
    private val neutralSrc = UNIT.neutral
    private val regionSrc = UNIT.regions

    // The scaled copies, filled by onSizeChanged. Outline: per figure. Neutral and regions: per figure,
    // then mirrored, in the order of the source lists.
    private val outlinePaths = Array(outlineSrc.size) { Path() }
    private val neutralPaths = Array(neutralSrc.size * 2) { Path() }
    private val regionPaths = Array(regionSrc.size * 2) { Path() }

    /** The accent's color laid over each region (0 = untrained), by [regionSrc] index; set by [setLoad]. */
    private val regionShade = IntArray(regionSrc.size)

    private val figureMatrix = Matrix()
    private val mirror = Matrix()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.textMuted
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, CAPTION_SP, context.resources.displayMetrics)
        typeface = SwonalFonts.interBold(context)
        textAlign = Paint.Align.CENTER
    }
    private val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.textMuted
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, LEGEND_SP, context.resources.displayMetrics)
        typeface = SwonalFonts.interSemiBold(context)
    }

    // Font metrics are read once here: Paint.getFontMetrics() allocates, so never in onDraw.
    private val captionAscent = captionPaint.fontMetrics.ascent
    private val captionHeight = captionPaint.fontMetrics.let { it.descent - it.ascent }
    private val legendCenterOffset = legendPaint.fontMetrics.let { (it.ascent + it.descent) / 2f }
    private val legendHeight = maxOf(legendPaint.fontMetrics.let { it.descent - it.ascent }, SWATCH_DP * density)
    private val gap = GAP_DP * density
    private val swatch = SWATCH_DP * density
    private val swatchGap = SWATCH_GAP_DP * density
    private val legendTextGap = LEGEND_TEXT_GAP_DP * density
    private val lighterWidth = legendPaint.measureText(LIGHTER)
    private val moreWidth = legendPaint.measureText(MORE)

    /** The legend's swatch shades, level 1..LEVELS at index level - 1. */
    private val legendShades = IntArray(BodyMapShading.LEVELS) { ColorMath.withAlpha(colors.accent, BodyMapShading.alpha(it + 1)) }

    // Layout, set by onSizeChanged.
    private var figureWidth = 0f
    private var figureHeight = 0f
    private val figureLeft = FloatArray(BodyMapPaths.FIGURES.size)
    private var bodyStroke = 1f
    private var muscleStroke = 1f
    private var captionBaseline = 0f
    private var legendLeft = 0f
    private var legendTop = 0f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setLoad(emptyMap(), hasSets = false)
    }

    /**
     * Shades the map for [load] (muscle -> weighted sets) and updates its description; [hasSets]
     * says whether the period has any sets at all (its load can be empty even then).
     */
    fun setLoad(load: Map<String, Double>, hasSets: Boolean) {
        val levels = BodyMapShading.levels(load)
        regionSrc.forEachIndexed { i, region ->
            val level = levels[region.muscle] ?: 0
            regionShade[i] = if (level == 0) 0 else ColorMath.withAlpha(colors.accent, BodyMapShading.alpha(level))
        }
        contentDescription = BodyMapShading.description(load, hasSets)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val figure = minOf(MAX_FIGURE_HEIGHT_DP * density, figureHeightFor(width))
        val height = figure + belowFigures()
        setMeasuredDimension(width, resolveSize(ceil(height).toInt(), heightMeasureSpec))
    }

    /** The tallest the figures can be side by side in [width]. */
    private fun figureHeightFor(width: Int): Float =
        ((width - gap) / 2f).coerceAtLeast(0f) * BodyMapPaths.VIEW_HEIGHT / BodyMapPaths.VIEW_WIDTH

    /** The height under the figures: the captions and the legend, with their gaps. */
    private fun belowFigures(): Float = gap / 2f + captionHeight + gap + legendHeight

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        figureHeight = minOf((h - belowFigures()).coerceAtLeast(0f), figureHeightFor(w))
        val scale = figureHeight / BodyMapPaths.VIEW_HEIGHT
        figureWidth = BodyMapPaths.VIEW_WIDTH * scale
        val start = (w - (2 * figureWidth + gap)) / 2f
        bodyStroke = (BODY_STROKE_UNITS * scale).coerceAtLeast(1f)
        muscleStroke = (MUSCLE_STROKE_UNITS * scale).coerceAtLeast(1f)
        for (f in figureLeft.indices) {
            val left = start + f * (figureWidth + gap)
            figureLeft[f] = left
            figureMatrix.setScale(scale, scale)
            figureMatrix.postTranslate(left - BodyMapPaths.VIEW_LEFT * scale, -BodyMapPaths.VIEW_TOP * scale)
            mirror.setScale(-1f, 1f)
            mirror.postTranslate(BodyMapPaths.MIRROR_X, 0f)
            mirror.postConcat(figureMatrix)
            outlineSrc.forEachIndexed { i, src -> if (src.figure == f) src.path.transform(figureMatrix, outlinePaths[i]) }
            neutralSrc.forEachIndexed { i, src ->
                if (src.figure == f) {
                    src.path.transform(figureMatrix, neutralPaths[2 * i])
                    src.path.transform(mirror, neutralPaths[2 * i + 1])
                }
            }
            regionSrc.forEachIndexed { i, src ->
                if (src.figure == f) {
                    src.path.transform(figureMatrix, regionPaths[2 * i])
                    src.path.transform(mirror, regionPaths[2 * i + 1])
                }
            }
        }
        captionBaseline = figureHeight + gap / 2f - captionAscent
        val legendWidth = lighterWidth + 2 * legendTextGap +
            BodyMapShading.LEVELS * swatch + (BodyMapShading.LEVELS - 1) * swatchGap + moreWidth
        legendLeft = (w - legendWidth) / 2f
        legendTop = figureHeight + gap / 2f + captionHeight + gap
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (figureHeight <= 0f) return
        // Silhouettes.
        fill.color = colors.body
        for (p in outlinePaths) canvas.drawPath(p, fill)
        stroke.color = colors.outline
        stroke.strokeWidth = bodyStroke
        for (p in outlinePaths) canvas.drawPath(p, stroke)
        // Neutral anatomy and every muscle in the muscle tone, then each trained muscle's shade over it.
        fill.color = colors.muscleTone
        for (p in neutralPaths) canvas.drawPath(p, fill)
        for (p in regionPaths) canvas.drawPath(p, fill)
        for (i in regionShade.indices) {
            val shade = regionShade[i]
            if (shade == 0) continue
            fill.color = shade
            canvas.drawPath(regionPaths[2 * i], fill)
            canvas.drawPath(regionPaths[2 * i + 1], fill)
        }
        stroke.color = colors.separator
        stroke.strokeWidth = muscleStroke
        for (p in neutralPaths) canvas.drawPath(p, stroke)
        for (p in regionPaths) canvas.drawPath(p, stroke)
        // Captions.
        for (f in figureLeft.indices) {
            canvas.drawText(BodyMapPaths.FIGURES[f].label, figureLeft[f] + figureWidth / 2f, captionBaseline, captionPaint)
        }
        drawLegend(canvas)
    }

    /** "Lighter ■■■■ More": each swatch is the muscle tone with that level's shade over it, as on the figure. */
    private fun drawLegend(canvas: Canvas) {
        val textBaseline = legendTop + legendHeight / 2f - legendCenterOffset
        canvas.drawText(LIGHTER, legendLeft, textBaseline, legendPaint)
        var x = legendLeft + lighterWidth + legendTextGap
        val top = legendTop + (legendHeight - swatch) / 2f
        val radius = swatch * SWATCH_CORNER_FRACTION
        for (shade in legendShades) {
            fill.color = colors.body
            canvas.drawRoundRect(x, top, x + swatch, top + swatch, radius, radius, fill)
            fill.color = colors.muscleTone
            canvas.drawRoundRect(x, top, x + swatch, top + swatch, radius, radius, fill)
            fill.color = shade
            canvas.drawRoundRect(x, top, x + swatch, top + swatch, radius, radius, fill)
            x += swatch + swatchGap
        }
        canvas.drawText(MORE, x - swatchGap + legendTextGap, textBaseline, legendPaint)
    }

    /** A parsed path in viewBox units, on figure 0 (front) or 1 (back). */
    private class UnitPath(val figure: Int, val path: Path, val muscle: String = "")

    /** Every path of [BodyMapPaths], parsed once. */
    private class UnitPaths(val outline: List<UnitPath>, val neutral: List<UnitPath>, val regions: List<UnitPath>)

    private companion object {
        const val LIGHTER = "Lighter"
        const val MORE = "More"

        /** The tallest a figure gets, so the map doesn't push the bars far down the 24" portrait screen. */
        const val MAX_FIGURE_HEIGHT_DP = 280f
        const val GAP_DP = 16f
        const val CAPTION_SP = 13f
        const val LEGEND_SP = 12f
        const val SWATCH_DP = 14f
        const val SWATCH_GAP_DP = 4f
        const val SWATCH_CORNER_FRACTION = 0.25f
        const val LEGEND_TEXT_GAP_DP = 8f

        /** Stroke widths in viewBox units, as the web map draws them. */
        const val BODY_STROKE_UNITS = 1f
        const val MUSCLE_STROKE_UNITS = 0.85f

        /** Parsed on first use, then shared: the views only ever read these and transform copies. */
        val UNIT: UnitPaths by lazy {
            fun parse(d: String): Path = PathParser.createPathFromPathData(d)
            val figures = BodyMapPaths.FIGURES
            UnitPaths(
                outline = figures.indices.flatMap { f -> BodyMapPaths.OUTLINE.map { UnitPath(f, parse(it)) } },
                neutral = figures.indices.flatMap { f -> figures[f].neutral.map { UnitPath(f, parse(it)) } },
                regions = figures.indices.flatMap { f ->
                    figures[f].regions.flatMap { r -> r.paths.map { UnitPath(f, parse(it), r.muscle) } }
                }
            )
        }
    }
}
