package com.swonal.kiosk.ui.history

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.PathParser
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlin.math.ceil

private typealias ReadinessLoad = MuscleReadinessRules.Load

/** Paths of [BodyMapPaths] parsed once per process, shared by the readiness views. */
internal object ReadinessPaths {
    class Region(val figure: Int, val muscle: String, val path: Path)

    val outline: List<Path> by lazy { BodyMapPaths.OUTLINE.map(PathParser::createPathFromPathData) }
    val neutral: List<List<Path>> by lazy {
        BodyMapPaths.FIGURES.map { f -> f.neutral.map(PathParser::createPathFromPathData) }
    }
    val regions: List<Region> by lazy {
        BodyMapPaths.FIGURES.flatMapIndexed { i, f ->
            f.regions.flatMap { r -> r.paths.map { Region(i, r.muscle, PathParser.createPathFromPathData(it)) } }
        }
    }

    /** The mirror (x -> MIRROR_X - x) of a viewBox-space path. */
    fun mirrored(): Matrix = Matrix().apply {
        setScale(-1f, 1f)
        postTranslate(BodyMapPaths.MIRROR_X, 0f)
    }
}

/**
 * The web Companion's front and back muscle figures: every muscle filled with its recent-load color
 * (lower / moderate / higher / none), the [selected] one outlined, tap a muscle to select it.
 * Redraws allocate nothing; paths are rescaled only when the size changes.
 */
@SuppressLint("ViewConstructor")
internal class MuscleRecoveryFigures(
    context: Context,
    private val palette: SwonalPalette,
    private val onSelect: (String) -> Unit
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val outlineSrc = ReadinessPaths.outline
    private val neutralSrc = ReadinessPaths.neutral
    private val regionSrc = ReadinessPaths.regions

    private val outlineDst = Array(2) { Array(outlineSrc.size) { Path() } }
    private val neutralDst = Array(2) { f -> Array(neutralSrc[f].size * 2) { Path() } }
    private val regionDst = Array(regionSrc.size * 2) { Path() }
    private val hitRegions = Array(regionSrc.size * 2) { android.graphics.Region() }
    private val regionColor = IntArray(regionSrc.size) { ReadinessLoad.EMPTY.color }
    private val figureLeft = FloatArray(2)
    private val matrix = Matrix()
    private val mirror = ReadinessPaths.mirrored()
    private val mirrorScaled = Matrix()
    private var figureW = 0f
    private var figureH = 0f
    private var scale = 1f
    private var captionBaseline = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.textMuted
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, context.resources.displayMetrics)
        typeface = SwonalFonts.interBold(context)
        textAlign = Paint.Align.CENTER
    }
    private val captionHeight = caption.fontMetrics.let { it.descent - it.ascent }
    private val captionAscent = caption.fontMetrics.ascent
    private val gap = 16f * density
    private val bodyFill = palette.bgElevated
    private val bodyStroke = 0xFF607895.toInt()
    private val neutralFill = 0xFF304056.toInt()
    private val neutralStroke = 0xFF1D2B40.toInt()
    private val separator = 0xFF1E2B40.toInt()

    private var selected: String? = null

    /** Colors every muscle by [loadOf] and outlines [selectedGroup]. */
    fun setState(loadOf: (String) -> ReadinessLoad, selectedGroup: String?) {
        regionSrc.forEachIndexed { i, r -> regionColor[i] = loadOf(r.muscle).color }
        selected = selectedGroup
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = figureHeightFor(width) + captionHeight + gap / 2f
        setMeasuredDimension(width, resolveSize(ceil(height).toInt(), heightMeasureSpec))
    }

    private fun figureHeightFor(width: Int): Float =
        minOf(MAX_FIGURE_DP * density, ((width - gap) / 2f).coerceAtLeast(0f) * BodyMapPaths.VIEW_HEIGHT / BodyMapPaths.VIEW_WIDTH)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        figureH = figureHeightFor(w)
        scale = figureH / BodyMapPaths.VIEW_HEIGHT
        figureW = BodyMapPaths.VIEW_WIDTH * scale
        val start = (w - (2 * figureW + gap)) / 2f
        val clip = android.graphics.Region(0, 0, w, h)
        for (f in 0..1) {
            figureLeft[f] = start + f * (figureW + gap)
            matrix.setScale(scale, scale)
            matrix.postTranslate(figureLeft[f] - BodyMapPaths.VIEW_LEFT * scale, -BodyMapPaths.VIEW_TOP * scale)
            mirrorScaled.set(mirror)
            mirrorScaled.postConcat(matrix)
            outlineSrc.forEachIndexed { i, p -> p.transform(matrix, outlineDst[f][i]) }
            neutralSrc[f].forEachIndexed { i, p ->
                p.transform(matrix, neutralDst[f][2 * i])
                p.transform(mirrorScaled, neutralDst[f][2 * i + 1])
            }
            regionSrc.forEachIndexed { i, r ->
                if (r.figure != f) return@forEachIndexed
                r.path.transform(matrix, regionDst[2 * i])
                r.path.transform(mirrorScaled, regionDst[2 * i + 1])
                hitRegions[2 * i].setPath(regionDst[2 * i], clip)
                hitRegions[2 * i + 1].setPath(regionDst[2 * i + 1], clip)
            }
        }
        captionBaseline = figureH + gap / 2f - captionAscent
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (figureH <= 0f) return
        val line = maxOf(scale, 1f)
        for (f in 0..1) {
            fill.color = bodyFill
            stroke.color = bodyStroke
            stroke.strokeWidth = line
            for (p in outlineDst[f]) {
                canvas.drawPath(p, fill)
                canvas.drawPath(p, stroke)
            }
            fill.color = neutralFill
            stroke.color = neutralStroke
            stroke.strokeWidth = .8f * line
            for (p in neutralDst[f]) {
                canvas.drawPath(p, fill)
                canvas.drawPath(p, stroke)
            }
        }
        stroke.strokeWidth = .85f * line
        stroke.color = separator
        for (i in regionSrc.indices) {
            fill.color = regionColor[i]
            for (k in 0..1) {
                canvas.drawPath(regionDst[2 * i + k], fill)
                canvas.drawPath(regionDst[2 * i + k], stroke)
            }
        }
        val chosen = selected
        if (chosen != null) {
            stroke.color = 0xFFFFFFFF.toInt()
            stroke.strokeWidth = 1.8f * line
            for (i in regionSrc.indices) {
                if (regionSrc[i].muscle != chosen) continue
                canvas.drawPath(regionDst[2 * i], stroke)
                canvas.drawPath(regionDst[2 * i + 1], stroke)
            }
        }
        for (f in 0..1) canvas.drawText(BodyMapPaths.FIGURES[f].label, figureLeft[f] + figureW / 2f, captionBaseline, caption)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) return true
        if (event.actionMasked != MotionEvent.ACTION_UP) return false
        val x = event.x.toInt()
        val y = event.y.toInt()
        // Topmost (last drawn) muscle under the finger wins.
        for (i in regionSrc.indices.reversed()) {
            if (hitRegions[2 * i].contains(x, y) || hitRegions[2 * i + 1].contains(x, y)) {
                onSelect(regionSrc[i].muscle)
                performClick()
                return true
            }
        }
        return false
    }

    override fun performClick(): Boolean = super.performClick()

    private companion object {
        const val MAX_FIGURE_DP = 340f
    }
}

/** A muscle's small thumbnail for the table (the web's `MuscleThumbnail`): its paths, mirrored, in [color]. */
@SuppressLint("ViewConstructor")
internal class MuscleThumbnailView(context: Context, private val group: String, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val paths = ReadinessPaths.regions.filter { it.muscle == group }
    private val box: RectF = when {
        group == "Calves" -> RectF(83f, 230f, 83f + 74f, 230f + 84f)
        group in ARM -> RectF(40f, 86f, 40f + 160f, 86f + 100f)
        group in LEGS -> RectF(79f, 140f, 79f + 82f, 140f + 98f)
        else -> RectF(64f, 52f, 64f + 112f, 52f + 114f)
    }
    private val matrix = Matrix()
    private val out = Path()
    private val mirror = ReadinessPaths.mirrored()
    private val scratch = Matrix()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        // preserveAspectRatio xMidYMid meet.
        val s = minOf(width / box.width(), height / box.height())
        if (paths.isEmpty()) {
            canvas.drawCircle(width / 2f, height / 2f, 18f * s, paint)
            return
        }
        matrix.setScale(s, s)
        matrix.postTranslate((width - box.width() * s) / 2f - box.left * s, (height - box.height() * s) / 2f - box.top * s)
        for (r in paths.filter { it.figure == paths.first().figure }) {
            r.path.transform(matrix, out)
            canvas.drawPath(out, paint)
            scratch.set(mirror)
            scratch.postConcat(matrix)
            r.path.transform(scratch, out)
            canvas.drawPath(out, paint)
        }
    }

    private companion object {
        val ARM = setOf("Biceps", "Triceps", "Forearms")
        val LEGS = setOf("Glutes", "Hip abductors", "Quads", "Adductors", "Hamstrings")
    }
}
