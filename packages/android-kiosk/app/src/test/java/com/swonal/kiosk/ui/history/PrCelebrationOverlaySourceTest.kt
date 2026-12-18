package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run the overlay's View, so these guard its source: every frame (onDraw and what
 * it calls) must allocate nothing, measure no text, use no layers or blurs and never clip with a path
 * (the Tonal's GPU draws HW clip paths through the stencil, slowly and jagged), the trophy and medal
 * are rasterized outside the frame and outside show, the confetti stays within its budget and fades
 * out in its band, and the safety properties (touch-through, keep-clear bands, deferred first show)
 * are still in place.
 */
class PrCelebrationOverlaySourceTest {

    private val src = source("PrCelebrationOverlay.kt")
    private val modelSrc = source("PrCelebration.kt")

    /** A source with LF line ends, so the matching below holds on a CRLF (Windows autocrlf) checkout too. */
    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    /** The body of `fun <name>(`: its `{ ... }` block, or the expression after `=` up to the blank line. */
    private fun body(name: String, src: String = this.src): String {
        val m = Regex("""fun $name\(""").find(src) ?: error("no fun $name")
        var i = m.range.last
        var depth = 0
        while (true) { // Skip the parameter list.
            when (src[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) break
            }
            i++
        }
        val brace = src.indexOf('{', i)
        val eq = src.indexOf('=', i)
        if (eq in 0 until brace) {
            val end = src.indexOf("\n\n", eq).takeIf { it >= 0 } ?: src.length
            return src.substring(eq, end)
        }
        depth = 0
        for (j in brace until src.length) {
            when (src[j]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return src.substring(brace, j + 1)
            }
        }
        error("unbalanced $name")
    }

    /** The `{ ... }` block of every `when (<subject>)` in the file. */
    private fun whenBlocks(subject: String): List<String> =
        Regex("""when \($subject\) \{""").findAll(src).map { m ->
            var depth = 0
            var end = m.range.last
            for (j in m.range.last until src.length) {
                when (src[j]) {
                    '{' -> depth++
                    '}' -> if (--depth == 0) { end = j; break }
                }
            }
            src.substring(m.range.last, end + 1)
        }.toList()

    private val declared: Set<String> =
        Regex("""fun (\w+)\(""").findAll(src).map { it.groupValues[1] }.toSet()

    /** onDraw and every function of this file it reaches. */
    private fun frameFunctions(): Map<String, String> {
        val seen = LinkedHashMap<String, String>()
        val todo = ArrayDeque(listOf("onDraw"))
        while (todo.isNotEmpty()) {
            val name = todo.removeFirst()
            if (name in seen) continue
            val b = body(name)
            seen[name] = b
            Regex("""(?<![.\w])(\w+)\(""").findAll(b).map { it.groupValues[1] }
                .filter { it in declared && it !in seen }
                .forEach { todo.addLast(it) }
        }
        return seen
    }

    @Test
    fun `the frame reaches the drawing helpers`() {
        val names = frameFunctions().keys
        for (expected in listOf(
            "onDraw", "drawConfetti", "drawGlow", "drawTrophy", "drawMedal", "drawShine", "drawCard", "drawPrCard",
            "drawSweep", "drawChip", "applyRise", "withAlpha", "glideOffset", "drawShade", "drawSparkles", "drawStar",
            "drawCardBody", "drawTray", "drawMiniMedal", "drawBadge", "drawAwardText", "drawPoints", "drawAwardCard",
            "drawPips", "drawPlus", "drawToast", "trayAtMs"
        )) {
            assertTrue(expected in names, "$expected not reached from onDraw: $names")
        }
        // Rasterizing, shader building, layout and seeding are never part of a frame.
        for (never in listOf(
            "prepareMedal", "prepareMedalShaders", "prepareTrophy", "prepareSweep", "prepareGlow", "rasterize",
            "applyColors", "awardOf", "layoutFor", "layoutPrCard", "layoutHero", "layoutAwardCard", "layoutCompact",
            "fitEyebrow", "setFont", "baselineAt", "seedConfetti", "emitConfetti", "setShades"
        )) {
            assertTrue(never in declared, "$never is gone: update this test")
            assertFalse(never in names, "$never is reached from onDraw")
        }
    }

    @Test
    fun `nothing in a frame allocates or clips with a path`() {
        val forbidden = listOf(
            "Bitmap.create", "clipPath", "String.format", ".format(", "toString(", "intArrayOf",
            "floatArrayOf", "listOf(", "arrayOf(", "buildString", "StringBuilder", "TextUtils.ellipsize",
            "getDrawable", "\${", "+ \"", "\" +", "measureText", "requestLayout", "colorFilter =", "typeface =",
            "textSize =", "textSize *=", "uppercase(", "setTextSize(", "setTypeface(", "setColorFilter(", "setShader(",
            "letterSpacing", "fontFeatureSettings", "maskFilter", "pathEffect", "xfermode", ".eyebrowName",
            ".awardLine", ".announcement", ".suffix", ".summary", ".tierText", ".moreText", ".metal",
            "awardInks(", "metalColor(", "forEach", ".map {", "post {",
            "postDelayed", "valueOf(", "getString(", "context.", "resources."
        )
        // Any constructor call (a capitalized name called directly; drawRect / clipRect and friends are lowercase).
        val constructors = Regex("""(?<![\w.])[A-Z]\w*\(""")
        // Calls on a class: only the pure model helpers and the allocation-free Color / Math ones.
        val classCalls = Regex("""(?<![\w.])([A-Z]\w*)\.\w+\(""")
        val allowedClasses = setOf("PrCelebration", "Color", "Math")
        // Loops over Int ranges only (until, downTo, .., .indices compile to plain counters): an iterator allocates.
        val iteratorLoop = Regex("""for \(\w+ in (?![^)\n]*(?: until | downTo |\.\.|\.indices))""")
        // The model's helpers a frame calls are held to the same rule.
        val modelHelpers = Regex("""PrCelebration\.(\w+)\(""").findAll(frameFunctions().values.joinToString("\n"))
            .map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf("countedScore", "writeGrouped", "countedTenths", "writeTenths", "backOut", "bandFade", "easeInOut", "easeOut"),
            modelHelpers
        )
        // ...and every model function those reach, transitively (easeOut and the like).
        val modelDeclared = Regex("""fun (\w+)\(""").findAll(modelSrc).map { it.groupValues[1] }.toSet()
        val modelBodies = LinkedHashMap<String, String>()
        val todo = ArrayDeque(modelHelpers)
        while (todo.isNotEmpty()) {
            val name = todo.removeFirst()
            if (name in modelBodies) continue
            val b = body(name, modelSrc)
            modelBodies[name] = b
            Regex("""(?<![.\w])(\w+)\(""").findAll(b).map { it.groupValues[1] }
                .filter { it in modelDeclared && it !in modelBodies }.forEach { todo.addLast(it) }
        }
        assertTrue("easeOut" in modelBodies, "the walk reaches second-level helpers: ${modelBodies.keys}")
        val bodies = frameFunctions() + modelBodies.mapKeys { "PrCelebration.${it.key}" }
        for ((name, b) in bodies) {
            for (f in forbidden) assertFalse(b.contains(f), "$name must not use $f in a frame")
            assertFalse(constructors.containsMatchIn(b), "$name constructs ${constructors.find(b)?.value} in a frame")
            for (m in classCalls.findAll(b)) {
                assertTrue(m.groupValues[1] in allowedClasses, "$name calls ${m.value} in a frame")
            }
            assertFalse(iteratorLoop.containsMatchIn(b), "$name loops with an iterator: ${iteratorLoop.find(b)?.value}")
            // No string templates: a quote followed by text with a $ before the closing quote.
            assertFalse(Regex(""""[^"\n]*\$\w""").containsMatchIn(b), "$name builds a String per frame")
        }
    }

    @Test
    fun `the medal is rasterized once in greys, outside show and the frame`() {
        val prepare = body("prepareMedal")
        assertTrue(prepare.contains("rasterize("))
        assertTrue(prepare.contains("PrCelebration.MEDAL_RASTER_SCALE"))
        // A new size rasterizes the disc (keeping the old set if there is no memory), drops the old ribbon
        // and rebuilds the disc's gradients for it; a missing ribbon is retried on its own.
        val sizeBlock = prepare.indexOf("if (medalBitmap?.width != px) {")
        assertTrue(sizeBlock >= 0, "re-rasterize only when the size changes")
        assertTrue(prepare.contains("R.drawable.ic_award_medal_disc)?.let { rasterize(it, px) } ?: return"))
        val retry = prepare.indexOf("if (ribbonBitmap == null) {")
        val reset = prepare.indexOf("ribbonBitmap = null")
        val shaders = prepare.indexOf("prepareMedalShaders(px)")
        assertTrue(reset in sizeBlock until retry && shaders in sizeBlock until retry)
        assertTrue(prepare.substring(retry).contains("R.drawable.ic_award_ribbon)"))
        // The History calendar's medal icon is not the pop-up's: never drawn (or restyled) here.
        assertFalse(src.contains("R.drawable.ic_award_medal)"))
        // The disc's shading and glint are gradients built here, once per size, never per show or frame.
        val shading = body("prepareMedalShaders")
        assertTrue(shading.contains("RadialGradient(") && shading.contains("LinearGradient("))
        // The metal and the lifter's colour: one prebuilt filter each per show (the trophy case's metal rule).
        val colors = body("applyColors")
        assertTrue(colors.contains("val metal = awardOf(event)?.metal ?: AwardMetal.GOLD"))
        assertTrue(colors.contains("medalPaint.colorFilter = PorterDuffColorFilter(metalColor, PorterDuff.Mode.MULTIPLY)"))
        assertTrue(colors.contains("ribbonPaint.colorFilter = PorterDuffColorFilter(inks.trophy, PorterDuff.Mode.MULTIPLY)"))
        assertTrue(body("show").indexOf("this.event = event") in 0 until body("show").indexOf("applyColors("),
            "the metal is read from the event being shown")
        assertTrue(body("updateInPlace").contains("applyColors("), "an award joining in place recolours the medal")
        assertTrue(body("onAttachedToWindow").contains("prepareMedal()"))
        // Vectors have no gradients on API 23: the medal's are greys only, shaded by the overlay.
        for (name in listOf("ic_award_medal_disc", "ic_award_ribbon")) {
            val xml = File("src/main/res/drawable/$name.xml").readText()
            assertFalse(xml.contains("<gradient") || xml.contains("aapt:attr"), "$name uses a gradient")
            // Every fill and stroke is a colour literal, and every literal is a grey whatever its alpha:
            // #RRGGBB or #AARRGGBB, judged on the red, green and blue only.
            val paints = Regex("""android:(?:fillColor|strokeColor)="([^"]*)"""").findAll(xml).map { it.groupValues[1] }.toList()
            assertTrue(paints.isNotEmpty(), "$name has no fill or stroke to check")
            val literals = Regex("""android:\w+="(#[^"]*)"""").findAll(xml).map { it.groupValues[1] }.toList()
            assertTrue(literals.containsAll(paints), "$name paints with a colour that is not a literal: $paints")
            for (c in literals) {
                val m = Regex("""#(?:[0-9A-Fa-f]{2})?([0-9A-Fa-f]{2})([0-9A-Fa-f]{2})([0-9A-Fa-f]{2})""").matchEntire(c)
                assertTrue(m != null, "$name colour $c is not #RRGGBB or #AARRGGBB")
                val (r, g, b) = m!!.destructured
                assertTrue(r.equals(g, true) && g.equals(b, true), "$name colour $c is not a grey: the filter could not tint it")
            }
        }
        val raster = body("rasterize")
        assertTrue(raster.contains("Bitmap.createBitmap"))
        assertTrue(raster.contains("prepareToDraw()"))
        // Mipmapped before the first draw: the tray's mini medal draws the disc at about a third of its size.
        assertTrue(raster.indexOf("bmp.setHasMipMap(true)") in 0 until raster.indexOf("bmp.prepareToDraw()"))
        assertTrue(raster.contains("OutOfMemoryError"), "no bitmap memory: the card still shows")
        // Drawing the vector can allocate too: it runs inside its own guard, and a failed bitmap is dropped.
        val drawTry = raster.indexOf("try {", raster.indexOf("Bitmap.createBitmap"))
        assertTrue(drawTry in 0 until raster.indexOf("d.draw(Canvas(bmp))"), "the draw is inside a try")
        assertEquals(2, Regex("""catch \(e: OutOfMemoryError\)""").findAll(raster).count())
        assertTrue(raster.indexOf("bmp.recycle()") > raster.lastIndexOf("catch (e: OutOfMemoryError)"), "a half-drawn bitmap is freed")
        for (fn in listOf("show", "applyColors", "updateInPlace", "layoutFor", "startAnimation")) {
            assertFalse(Regex("""prepareMedal|prepareTrophy|rasterize\(|createBitmap""").containsMatchIn(body(fn)), "$fn rasterizes")
        }
        assertEquals(2, Regex("""prepareMedalShaders\(""").findAll(src).count(), "declared, and called only by prepareMedal")
        assertEquals(1, Regex("""Bitmap\.createBitmap""").findAll(src).count())
        // The medal's shine and the card's sweep, each built once at attach.
        assertEquals(2, Regex("""LinearGradient\(""").findAll(src).count())
    }

    @Test
    fun `the trophy is rasterized once and tinted per show by a prebuilt filter`() {
        val prepare = body("prepareTrophy")
        assertTrue(prepare.contains("if (trophyBitmap?.width != px) {"), "the body is rasterized only when the size changes")
        assertTrue(prepare.contains("if (trophyHighlight == null) {"), "a missing highlight is retried on its own")
        // A new body drops the old highlight (never an old-size highlight over a new-size body), and a body
        // with no memory keeps the old pair.
        val sizeBlock = prepare.indexOf("if (trophyBitmap?.width != px) {")
        val reset = prepare.indexOf("trophyHighlight = null")
        assertTrue(reset > sizeBlock && reset < prepare.indexOf("if (trophyHighlight == null) {"))
        assertTrue(prepare.contains("rasterize(it, px) } ?: return"))
        assertTrue(prepare.contains("PrCelebration.MEDAL_RASTER_SCALE"), "rasterized at the pop's peak, only scaled down")
        assertEquals(2, Regex("""rasterize\(""").findAll(prepare).count(), "the grey body and its white highlight")
        // Its own vectors: ic_trophy stays the outline icon the History button and the PR badge tint.
        assertTrue(prepare.contains("R.drawable.ic_trophy_pr)") && prepare.contains("R.drawable.ic_trophy_highlight)"))
        assertFalse(src.contains("R.drawable.ic_trophy)"), "the overlay must not draw (or restyle) the shared outline icon")
        assertTrue(body("onAttachedToWindow").contains("prepareTrophy()"))
        // The lifter's accent: one filter and one glow shader per show, never per frame.
        val colors = body("applyColors")
        assertTrue(colors.contains("trophyPaint.colorFilter = PorterDuffColorFilter(inks.trophy, PorterDuff.Mode.MULTIPLY)"))
        // The glow: the lifter's colour behind a trophy, the medal's metal behind a big award's medal.
        assertTrue(colors.contains("Style.AWARD_BIG -> prepareGlow(metalColor, AWARD_GLOW_CORE_ALPHA, AWARD_GLOW_MID_ALPHA, AWARD_GLOW_MID_AT)"))
        assertTrue(colors.contains("prepareGlow(accent, GLOW_CORE_ALPHA, GLOW_MID_ALPHA, GLOW_MID_AT)"))
        assertTrue(body("prepareGlow").contains("RadialGradient("))
        // The glow's (per show) and the medal's shading (once per size).
        assertEquals(2, Regex("""RadialGradient\(""").findAll(src).count())
        assertTrue(body("show").contains("applyColors("))
        // The glow is no wider than the design's 300 dp circle.
        val glow = Regex("""const val GLOW_DP = (\d+)f""").find(src)?.groupValues?.get(1)?.toInt()
        assertTrue(glow != null && glow <= 300, "GLOW_DP = $glow")
    }

    @Test
    fun `no layers, blurs or shadows anywhere`() {
        for (f in listOf("saveLayer", "setLayerType", "setShadowLayer", "BlurMaskFilter", "clipPath", "requestLayout")) {
            assertFalse(src.contains(f), "the overlay uses $f")
        }
    }

    @Test
    fun `the confetti stays within 72 pieces and fades out in its band`() {
        fun const(name: String): Int = Regex("""const val $name = (\d+)\b""").find(src)?.groupValues?.get(1)?.toInt()
            ?: error("no $name")
        assertEquals(72, const("PARTICLES"))
        assertEquals(const("PARTICLES"), const("TROPHY_BURST") + 2 * const("CORNER_BURST"), "the PR's three emitters")
        assertTrue(const("AWARD_CONFETTI") <= const("PARTICLES"), "the big award's one burst")
        assertTrue(body("seedConfetti").contains("emitConfetti(AWARD_CONFETTI, "))
        // Every emitter writes into the one preallocated set, never past it.
        val emit = body("emitConfetti")
        assertTrue(emit.contains("val end = min(PARTICLES, confettiCount + count)"))
        assertFalse(Regex("""FloatArray\(|IntArray\(""").containsMatchIn(emit))
        assertTrue(body("seedConfetti").contains("confettiCount = 0"))
        val draw = body("drawConfetti")
        assertTrue(draw.contains("for (i in 0 until confettiCount)"))
        assertTrue(draw.contains("PrCelebration.bandFade(y, fadeTop, bandBottom, dp(CONFETTI_FADE_DP))"))
        assertEquals("140", Regex("""const val CONFETTI_FADE_DP = (\d+)f""").find(src)?.groupValues?.get(1), "fade distance (design F7)")
    }

    @Test
    fun `the card sweep moves a prebuilt gradient through the card's own shape`() {
        val sweep = body("drawSweep")
        assertTrue(sweep.contains("canvas.translate("))
        assertTrue(sweep.contains("drawRoundRect("))
        assertTrue(body("onAttachedToWindow").contains("prepareSweep()"))
        val prepare = body("prepareSweep")
        val matrixAt = prepare.indexOf("sweep.setLocalMatrix(")
        val attachAt = prepare.indexOf("sweepPaint.shader = sweep")
        assertTrue(matrixAt in 0 until attachAt, "slant first: before API 26 setLocalMatrix replaces the native shader")
    }

    @Test
    fun `accent text uses the theme's ink, numbers are counted from one buffer`() {
        val colors = body("applyColors")
        // Any hex can be an accent: every colour comes from the tested PrCelebration.prInks, once per show,
        // and the raw accent is read nowhere else (it may carry an alpha byte).
        assertTrue(colors.contains("val inks = PrCelebration.prInks(lifterAccent, palette.isDark, cardFill, cardText, palette.bgCanvas)"))
        assertEquals(1, Regex("""\blifterAccent\b""").findAll(colors).count(), "the raw accent is only handed to prInks")
        for (line in listOf("accent = inks.accent", "heroInk = inks.hero", "chipInk = inks.chip", "onAccent = inks.onAccent")) {
            assertTrue(colors.contains(line), line)
        }
        assertTrue(src.contains("const val CHIP_FILL_ALPHA = PrCelebration.PR_CHIP_FILL_ALPHA"), "the chip drawn is the chip checked")
        val card = body("drawPrCard")
        val chip = body("drawChip")
        for (b in listOf(card, chip)) {
            assertFalse(Regex("""(heroPaint|unitPaint|chipTextPaint|arrowPaint|headlinePaint|detailPaint)\.color = withAlpha\(accent(Ink)?\b""").containsMatchIn(b),
                "PR accent text must use its checked ink (heroInk / chipInk)")
        }
        assertTrue(card.contains("heroPaint.color = withAlpha(heroInk, a)"))
        assertTrue(card.contains("unitPaint.color = withAlpha(heroInk, a)"))
        assertTrue(chip.contains("arrowPaint.color = withAlpha(chipInk, ca)"))
        assertTrue(chip.contains("chipTextPaint.color = withAlpha(chipInk, ca)"))
        assertTrue(card.contains("eyebrowPaint.color = withAlpha(onAccent, a)"))
        assertTrue(card.contains("if (counted != shownCount)"), "the count rewrites its buffer only when the number changes")
        assertTrue(card.contains("leftStart = PrCelebration.writeTenths(counted, leftChars)"))
        assertTrue(card.contains("rightStart = PrCelebration.writeTenths(counted, rightChars)"))
        // The line is measured for the widest number the count passes, so it never moves while counting.
        assertTrue(body("layoutHero").contains("PrCelebration.widestCount(c.countFromTenths, c.countToTenths, c.countStepTenths)"))
    }

    @Test
    fun `the shine moves a prebuilt gradient and is drawn as a circle`() {
        val shine = body("drawShine")
        assertTrue(shine.contains("canvas.translate(bandX, cy)"))
        assertTrue(shine.contains("drawCircle("))
        // The shader is slanted and attached once, after its matrix (API < 26 swaps the native shader).
        val prepare = body("prepareMedalShaders")
        val matrixAt = prepare.indexOf("gradient.setLocalMatrix(")
        val attachAt = prepare.indexOf("shinePaint.shader = gradient")
        assertTrue(matrixAt in 0 until attachAt)
        for ((name, b) in frameFunctions()) {
            assertFalse(b.contains("setLocalMatrix"), "$name changes a shader per frame")
            assertFalse(b.contains(".shader ="), "$name changes a shader per frame")
        }
        assertFalse(src.contains("clipPath"))
    }

    @Test
    fun `every style decision is one exhaustive when over Style`() {
        assertFalse(Regex("""\bisPr\b""").containsMatchIn(src), "style booleans replaced by Style")
        assertTrue(body("onDraw").contains("val st = style"))
        assertTrue(body("show").contains("style = PrCelebration.styleOf(event)"))
        assertTrue(body("show").contains("PrCelebration.durationOf(style)"))
        assertTrue(body("layoutFor").contains("PrCelebration.styleOf(event)"))
        // No `else` in a when over a Style: a new kind must be handled everywhere, or not compile.
        val blocks = whenBlocks("st") + whenBlocks("style")
        assertTrue(blocks.size >= 7, "expected the style whens, found ${blocks.size}")
        for (b in blocks) assertFalse(Regex("""\belse\s*->""").containsMatchIn(b), "else branch in: $b")
    }

    @Test
    fun `the safety properties are kept`() {
        // Touch-through: never consumes a touch.
        val touch = body("onTouchEvent")
        assertTrue(touch.contains("return false"))
        assertFalse(Regex("""return true""").containsMatchIn(touch))
        assertTrue(src.contains("isClickable = false"))
        assertTrue(src.contains("isFocusable = false"))
        // Keep-clear bands are cut out of every frame, before anything is drawn.
        val draw = body("onDraw")
        val clipAt = draw.indexOf("canvas.clipRect(clearRect, Region.Op.DIFFERENCE)")
        val firstDraw = Regex("""\bdraw\w*\(""").find(draw)?.range?.first ?: Int.MAX_VALUE
        assertTrue(clipAt in 0 until firstDraw, "the clip must come before the first draw call")
        // First show waits for a size.
        assertTrue(body("show").contains("if (width == 0 || height == 0)"))
        assertTrue(body("show").contains("post {"))
        // Keyed updates go through the pure decision.
        assertTrue(body("show").contains("PrCelebration.updateAction("))
    }

    @Test
    fun `award cards shorten only the title, never the points or "+K more"`() {
        // Every shortened text in the file: only an award's title, a partner's name, and the PR / first-time text.
        val shortened = Regex("""TextUtils\.ellipsize\(([^,]+),""").findAll(src).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("event.note", "name", "award.title", "c?.exercise ?: event.detail"), shortened)
        // The toast and the tray give the title what the icon and the points chip leave.
        val compact = body("layoutCompact")
        assertTrue(compact.indexOf("pointsRect.set(") in 0 until compact.indexOf("TextUtils.ellipsize(award.title"))
        val big = body("layoutAwardCard")
        assertTrue(big.contains("TextUtils.ellipsize(award.title, awardTitlePaint, textWidth, TextUtils.TruncateAt.END)"))
        assertTrue(big.contains("tierText = award.tierText"))
    }

    @Test
    fun `sparkles stay within their budgets and twinkle at most twice`() {
        fun rows(name: String): Int {
            val m = Regex("""val $name = floatArrayOf\(([^)]*)\)""").find(src) ?: error("no $name")
            val n = m.groupValues[1].split(',').count { it.isNotBlank() }
            assertEquals(0, n % 5, "$name rows of 5")
            return n / 5
        }
        assertTrue(src.contains("const val SPARKLE_FIELDS = 5"))
        assertTrue(src.contains("const val SPARKLE_TIMES = 2"))
        assertTrue(rows("AWARD_SPARKLES") <= 10)
        assertTrue(rows("TRAY_SPARKLES") <= 5)
        assertTrue(rows("TOAST_SPARKLES") <= 3)
        // One prebuilt path, moved by the canvas.
        assertEquals(1, Regex("""\bPath\(""").findAll(src).count())
        assertTrue(body("drawStar").contains("canvas.drawPath(star, fillPaint)"))
    }

    @Test
    fun `the tray is drawn below the card through a clip rectangle, and the block glides, not the confetti`() {
        val tray = body("drawTray")
        val save = tray.indexOf("canvas.save()")
        val clip = tray.indexOf("canvas.clipRect(trayRect.left - edge, cardRect.bottom, trayRect.right + edge, height.toFloat())")
        assertTrue(save in 0 until clip && clip < tray.lastIndexOf("canvas.restore()"))
        // A keyed update that moves the block glides it from where it is drawn now.
        assertTrue(body("layoutFor").contains("glideFromPx = if (keepAnchor) glideOffset(elapsedMs) + shownTop - blockTop else 0f"))
        val draw = body("onDraw")
        for (style in listOf("Style.PR -> {", "Style.AWARD_BIG -> {")) {
            // Only this style's own `{ ... }` branch, so another style's calls can't stand in for it.
            val start = draw.indexOf(style)
            assertTrue(start >= 0, "no $style branch in onDraw")
            var depth = 0
            var end = -1
            for (j in start + style.length - 1 until draw.length) {
                when (draw[j]) {
                    '{' -> depth++
                    '}' -> if (--depth == 0) { end = j; break }
                }
            }
            assertTrue(end > start, "unbalanced $style branch")
            val branch = draw.substring(start, end + 1)
            assertTrue(branch.indexOf("drawConfetti(") in 0 until branch.indexOf("canvas.translate(0f, glide)"), style)
        }
    }

    @Test
    fun `colors come from the theme layer, not inline literals`() {
        assertFalse(Regex("""0x[Ff]{2}[0-9A-Fa-f]{6}""").containsMatchIn(src), "inline ARGB color literal")
        assertFalse(Regex("""Color\.(a?rgb)\(\s*\d""").containsMatchIn(src), "inline Color.rgb/argb literal")
        assertFalse(src.contains("parseColor"))
        assertTrue(src.contains("AwardColors.SHINE"))
        // Award text and rings use the tested inks, chosen once per show.
        val colors = body("applyColors")
        assertTrue(colors.contains("val award = PrCelebration.awardInks(metal, palette.isDark, cardFill, cardText, palette.bgElevated)"))
        for (line in listOf("goldInk = award.gold", "goldChipInk = award.chip", "badgeFill = award.badgeFill",
            "ringInk = award.ring", "pipInk = award.pip")) {
            assertTrue(colors.contains(line), line)
        }
        assertTrue(src.contains("const val AWARD_CHIP_FILL_ALPHA = PrCelebration.AWARD_CHIP_FILL_ALPHA"), "the chip drawn is the chip checked")
        assertTrue(body("drawPoints").contains("pointsPaint.color = withAlpha(goldChipInk, a)"))
        // Rings are drawn at the strength their ink was checked at; gold sparkles use the checked gold.
        assertTrue(body("drawBadge").contains("outlinePaint.color = withAlpha(ringInk, a)"))
        assertTrue(body("drawSparkles").contains("Color.WHITE else goldInk"))
        assertTrue(body("drawAwardText").contains("awardEyebrowPaint.color = withAlpha(goldInk, a)"))
        for ((name, b) in frameFunctions()) {
            assertFalse(Regex("""(Text|Eyebrow|Title|points|plus|tier|more|score)Paint\.color = withAlpha\(AwardColors\.""")
                .containsMatchIn(b), "$name draws text in an unchecked gold")
        }
    }

    @Test
    fun `the playback state machine keeps its guards`() {
        val show = body("show")
        // A deferred first start plays only the latest show, and only if not dismissed meanwhile.
        assertTrue(show.contains("val generation = ++showGeneration"))
        assertTrue(show.contains("post { if (generation == showGeneration && this.event != null) startAnimation() }"))
        // A fresh show clears the old clock, so a pending start counts as playing.
        assertTrue(Regex("""animator\?\.cancel\(\)\s*animator = null\s*elapsedMs = 0f""").containsMatchIn(show))
        assertEquals("= event != null && (animator == null || elapsedMs < durationMs - FADE_MS)",
            body("isPlaying").replace(Regex("""\s+"""), " ").trim())
        // A replaced animator is cancelled and never dismisses the overlay; only the current one ends it.
        val run = body("runAnimator")
        assertTrue(run.contains("val previous = animator"))
        assertTrue(run.contains("previous?.cancel()"))
        assertTrue(run.contains("if (!canceled && animator === animation) dismiss()"))
        // In place: a repeat is ignored, and a not-yet-started show is left to its pending start.
        val update = body("updateInPlace")
        assertTrue(update.contains("if (event == this.event) return"))
        assertTrue(update.contains("if (animator == null) return"))
        assertTrue(update.contains("layoutFor(event, keepAnchor = true)"))
        // The tray slides out once, when the award first joins; a later update never replays it.
        assertTrue(update.contains("if (awardOf(previous) == null) awardAtMs = elapsedMs"))
        // "+N" is the set's own gain, also when an in-place update counts on from the number on screen.
        assertTrue(body("layoutFor").contains("scoreGain = event.scoreTo - event.scoreFrom"))
        assertTrue(body("layoutAwardCard").contains("val gain = scoreGain"))
        // In place, the block is re-checked against the band read afresh (both edges, pure helper).
        val layout = body("layoutFor")
        assertTrue(layout.contains("PrCelebration.blockTop(bandTop, bandBottom, dp(BAND_MARGIN_DP), block, anchorTop)"))
        assertTrue(Regex("""if \(keepAnchor\) return""").containsMatchIn(layout), "an in-place update keeps the burst point")
        assertFalse(update.contains("startAnimation"), "an in-place update never restarts")
        // dismiss keeps the key, so a late same-key update is dropped.
        assertFalse(body("dismiss").contains("lastKey"))
    }
}
