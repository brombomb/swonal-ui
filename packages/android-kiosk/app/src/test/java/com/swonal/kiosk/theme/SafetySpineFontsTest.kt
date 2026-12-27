package com.swonal.kiosk.theme

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Unit tests can't draw views, so this guards in the source that no theme pack font or corner style
 * reaches the safety spine: the load dial (weight, unit, WEIGHT ON / OFF pill), the queued, safety
 * cutout, motor not responding and boot motor banners, and every WEIGHT OFF button. They use fixed
 * Inter (`SwonalFonts.inter*`), JetBrains Mono, or the system font they've always had, never
 * `sans*`, and drawables with today's radii. It also guards that a pack's font and corners reach the
 * screens only through [ThemeStyleGate].
 *
 * Limits: the WEIGHT OFF scan finds buttons whose label is a string literal at the call
 * (`makePillButton("WEIGHT OFF")`, `text = "WEIGHT OFF"`); it checks there are no string resources or
 * constants holding that label, and lists the known call sites so one added elsewhere is noticed.
 */
class SafetySpineFontsTest {

    private val main = File("src/main/java/com/swonal/kiosk")
    private fun source(path: String): String = File(main, path).readText().replace("\r\n", "\n")
    private val sources by lazy {
        main.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.relativeTo(main).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }
    }

    private val bannerIds = listOf("queuedWorkoutBanner", "safetyCutoutBanner", "motorUnreachableBanner", "bootMotorNoticeBanner", "startPointBanner")
    private val weightOffLabel = Regex("(?i)(emergency )?weight off")

    /**
     * Annotations and modifiers that may start a declaration's line. A function or property the
     * scanner can't see escapes every check below, so this lists them all (`suspend fun`,
     * `protected open fun`, `operator fun`, `private const val`, `data class`, …).
     */
    private val mods = "(?:@\\w+(?:\\([^)\\n]*\\))? )*(?:(?:private|internal|public|protected|override|open|abstract|final|" +
        "inline|suspend|operator|infix|tailrec|external|const|lateinit|data|enum|sealed|inner|companion|annotation|value) )*"

    /** A function declaration: indent, then name. The receiver may be generic or nullable (`Map<K, V>?.x`). */
    private val funDecl = Regex("""(?m)^( *)$mods""" + """fun (?:<[^>]*> )?(?:[\w.]+(?:<[^>\n]*>)?\??\.)?(\w+)\(""")

    /** Every function in [text]: its name and the range of its body. */
    private fun functionRanges(text: String): List<Pair<String, IntRange>> = funDecl.findAll(text).map { m ->
        val indent = m.groupValues[1]
        // Ends at its closing brace, or at the next declaration at the same or a lower indent
        // (an expression body has no brace of its own).
        val close = Regex("""(?m)^$indent}$""").find(text, m.range.last)?.range?.last ?: text.length
        val next = Regex("""(?m)^ {0,${indent.length}}$mods(?:fun|val|var|class|object|interface|typealias|init|constructor)\b""")
            .find(text, m.range.last)?.range?.first ?: text.length
        m.groupValues[2] to (m.range.first until minOf(close, next))
    }.toList()

    /** Every function in [text] by name with its body. */
    private fun functions(text: String): List<Pair<String, String>> =
        functionRanges(text).map { (name, range) -> name to text.substring(range) }

    /** The innermost function around [offset] in [text], or "<top>" outside any. */
    private fun enclosing(text: String, offset: Int): String =
        functionRanges(text).filter { offset in it.second }.maxByOrNull { it.second.first }?.first ?: "<top>"

    /**
     * Where [text] calls or references applyUiFonts: the function around each call site, "<top>" for
     * one outside any function (an `init` block, a property initializer).
     */
    private fun applyUiFontsCallers(text: String): Set<String> =
        Regex("""(?<!fun )\bapplyUiFonts\(|::applyUiFonts\b""").findAll(text).map { enclosing(text, it.range.first) }.toSet()

    private fun body(text: String, name: String): String =
        functions(text).firstOrNull { it.first == name }?.second ?: error("no fun $name")

    /** The text right after the call that starts at [open] (the index of its opening parenthesis). */
    private fun afterCall(text: String, open: Int): String {
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return text.substring(i + 1)
            }
        }
        return ""
    }

    @Test
    fun `the load dial draws its text in fixed fonts only`() {
        val dial = source("ui/views/LoadDialView.kt")
        val faces = Regex("""typeface = (.+)""").findAll(dial).map { it.groupValues[1].trim() }.toList()
        assertEquals(
            listOf(
                "SwonalFonts.monoExtraBold(context)", "SwonalFonts.interExtraBold(context)", "SwonalFonts.interBlack(context)",
                "SwonalFonts.interExtraBold(context)"
            ),
            faces,
            "weight number, unit label, WEIGHT ON / OFF pill, the off-Tonal motor line"
        )
        assertFalse(dial.contains("SwonalFonts.sans"), "the dial must not use the pack's font")
        assertFalse(dial.contains("activeFamily") || dial.contains("ThemeFontFamily") || dial.contains("fontFamily"))
        assertFalse(dial.contains("ThemeStyle") || dial.contains("corners") || dial.contains("cornerRadiusPx"))
        // No other way of setting a face: `paint.typeface = …`, `setTypeface(…)`, a text appearance.
        val rest = dial.replace(Regex("""(?m)^\s*typeface = SwonalFonts\.\w+\(context\)$"""), "")
        assertFalse(Regex("""\.typeface\s*=|setTypeface\(|setTextAppearance\(|Typeface\.create""").containsMatchIn(rest))
    }

    @Test
    fun `every WEIGHT OFF button uses fixed Inter and a safety drawable`() {
        val pattern = Regex("""makePillButton\("([^"]*)"|text = "([^"]*)"""")
        val found = mutableListOf<String>()
        for ((path, text) in sources) {
            for (m in pattern.findAll(text)) {
                val label = m.groupValues[1].ifEmpty { m.groupValues[2] }
                // A button labelled WEIGHT OFF (not prose that mentions it).
                if (!label.trim().matches(weightOffLabel)) continue
                // The button's own block: up to the next view or button it builds.
                val rest = text.substring(m.range.last)
                val end = Regex("""addView\(|makePillButton\(|makeAccentButton\(|TextView\(requireContext\(\)\)""").find(rest)?.range?.first ?: rest.length
                val block = rest.substring(0, end)
                val where = "${File(path).name}: \"$label\""
                val face = Regex("""typeface = SwonalFonts\.(\w+)\(""").find(block)?.groupValues?.get(1)
                assertTrue(face != null, "$where sets no typeface (makePillButton's default follows the pack)")
                assertTrue(face!!.startsWith("inter"), "$where uses SwonalFonts.$face")
                // Its own background, a critical drawable (today's radius, fixed colors), not makePillButton's
                // elevated pill (the pack's colors and corners).
                assertTrue(Regex("""background = p\.criticalBannerDrawable\(""").containsMatchIn(block), "$where background")
                found += File(path).name
            }
        }
        // The known WEIGHT OFF buttons. One added elsewhere shows up here: check it, then add it.
        assertEquals(
            listOf(
                "AgentCallDialog.kt", "AppSettingsDialog.kt", "AuthLockDialog.kt", "DiagnosticsDialog.kt",
                "HistoryScreen.kt", "SafetyDisclaimerDialog.kt", "UpdateDialog.kt"
            ),
            found.sorted()
        )
        // The scan only sees literal labels: no string resource or constant holds one.
        File("src/main/res").walkTopDown().filter { it.isFile && it.extension == "xml" && it.parentFile.name.startsWith("values") }.forEach {
            assertFalse(Regex("""(?i)>\s*(emergency )?weight off\s*<""").containsMatchIn(it.readText()), it.name)
        }
        for ((path, text) in sources) {
            assertFalse(Regex("""const val \w+ = "(?i:(emergency )?weight off)"""").containsMatchIn(text), path)
        }
    }

    @Test
    fun `the safety banners keep the system font and today's corners`() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/layout/activity_kiosk.xml"))
        val all = doc.getElementsByTagName("*")
        val spineIds = mutableSetOf("loadDialView")
        for (i in 0 until all.length) {
            val el = all.item(i) as Element
            val id = el.getAttribute("android:id").removePrefix("@+id/")
            if (id !in bannerIds) continue
            val inside = el.getElementsByTagName("*")
            spineIds += id
            // The banner itself and everything in it.
            for (child in listOf(el) + (0 until inside.length).map { inside.item(it) as Element }) {
                for (attr in listOf("android:fontFamily", "app:fontFamily", "android:textAppearance", "style", "android:theme")) {
                    assertEquals("", child.getAttribute(attr), "$attr on ${child.getAttribute("android:id")} in $id")
                }
                child.getAttribute("android:id").removePrefix("@+id/").takeIf { it.isNotEmpty() }?.let { spineIds += it }
            }
        }
        assertTrue(spineIds.containsAll(listOf("tvSafetyTitle", "btnAckSafety", "tvMotorUnreachableTitle", "tvBootMotorNoticeTitle", "btnStartQueued")), "$spineIds")

        val activity = source("ui/MainActivity.kt")
        for (id in spineIds) {
            assertFalse(Regex("""binding\.$id\.(typeface|setTypeface|setTextAppearance)""").containsMatchIn(activity), "$id has its font set")
        }
        // The functions that set the main screen's typefaces don't name any spine view, even in a list.
        for (fn in listOf("applyTypographyAndClipping", "applyUiFonts")) {
            val b = body(activity, fn)
            for (id in spineIds) assertFalse(Regex("""binding\.$id\b""").containsMatchIn(b), "$fn names $id")
        }
        // No helper walks a view tree setting fonts (it could reach a banner): no function both walks
        // children and sets a font. A dialog is its own window and can't reach the main screen's banners,
        // and builds its rows with `typeface =` inside a new view's `apply {}`, so there only a font set on
        // a found view counts (`child.typeface =`, `(v as? TextView)?.setTypeface(`, `it!!.typeface =`).
        val setsFont = Regex("""typeface|setTypeface\(|setTextAppearance\(""")
        val setsFontOnAView = Regex("""[\w)\]?!]\s*\.\s*(typeface\s*=|setTypeface\(|setTextAppearance\()""")
        for ((path, text) in sources) {
            val rule = if (path.startsWith("ui/dialogs/")) setsFontOnAView else setsFont
            for ((name, b) in functions(text)) {
                val walks = b.contains("getChildAt(") || Regex("""\.children\b""").containsMatchIn(b)
                assertFalse(walks && rule.containsMatchIn(b), "$path $name")
            }
        }
        // Banner backgrounds, anywhere in MainActivity: a safety drawable, or (in applyPaletteToAllViews,
        // where `banner` is checked below) the palette with today's corners. Nothing else sets or tints them.
        // styleSafetyBanner: the same corners for a bar tilt, which is a plain notice.
        val paint = body(activity, "applyPaletteToAllViews")
        val calmPaint = body(activity, "styleSafetyBanner")
        assertTrue(calmPaint.contains("val banner = p.standardCorners()"))
        for (id in spineIds) {
            Regex("""binding\.$id\.background\s*=(.*)""").findAll(activity).forEach { m ->
                val fn = enclosing(activity, m.range.first)
                // The floating warnings put an opaque surface behind the same drawable (overCards, checked below).
                val call = Regex("""^ (?:overCards\()?(\w+)\.(\w+)\(""").find(m.groupValues[1])
                assertTrue(call != null, "$id background in $fn is${m.groupValues[1]}")
                val (receiver, drawable) = call!!.destructured
                assertTrue(
                    (receiver == "banner" && fn in setOf("applyPaletteToAllViews", "styleSafetyBanner")) || drawable == "criticalBannerDrawable" || drawable == "warningPillDrawable",
                    "$id background in $fn is $receiver.$drawable"
                )
            }
            assertFalse(
                Regex("""binding\.$id\??\.(setBackground\w*|backgroundTint\w*|background\??\.)""").containsMatchIn(activity),
                "$id background set or changed another way"
            )
        }
        val overCards = body(activity, "overCards")
        assertTrue(overCards.contains("cornerRadius = 14f * d"), overCards)
        assertFalse(overCards.contains("cornerRadiusPx"), overCards)
        assertTrue(paint.contains("val banner = p.standardCorners()"))
        assertTrue(paint.contains("binding.queuedWorkoutBanner.background = banner."))
    }

    @Test
    fun `a pack's font and corners reach the screens only through the weight-off gate`() {
        val activity = source("ui/MainActivity.kt")
        // The one recreate() (a newly picked workout screen layout) is itself held for the confirmed-off signal,
        // and the new activity takes the same ThemeStyleGate.shown.
        assertEquals(1, Regex("""\brecreate\(\)""").findAll(activity).count())
        val rebuild = body(activity, "rebuildForScreenLayout")
        assertTrue("weightConfirmedOff = repo.workoutScreenMayChange()" in rebuild)
        assertTrue("rebuildQuietTime.isOver(conditions.allowsRebuild, " in rebuild)
        assertTrue("if (screenRebuildStarted) recreate()" in rebuild)
        // applyUiFonts runs at start and from renderThemePalette, nowhere else.
        assertEquals(setOf("applyTypographyAndClipping", "renderThemePalette"), applyUiFontsCallers(activity))
        assertTrue(body(activity, "applyTypographyAndClipping").contains("applyUiFonts(ThemeStyleGate.shown.fontFamily)"))
        // The main screen's palette takes the gate's style, decided with the confirmed-off signal.
        val render = body(activity, "renderThemePalette")
        assertTrue(Regex("""ThemeStyleGate\.update\(.*themeStyleMayChange\(\)\)""").containsMatchIn(render))
        assertTrue(render.contains(".withStyle(style)"))
        assertFalse(Regex("""currentPalette = ui\.palette\([^)]*\)\s*$""", RegexOption.MULTILINE).containsMatchIn(activity))
        // A held style is retried on telemetry frames, only when they read the weight off.
        // Every telemetry collector (server frames, the local daemon's frames, a reconciled server
        // frame) reports through onWeightObserved, which retries the held style before anything else.
        assertEquals(1, Regex("""if \(!engagedNow\) applyHeldThemeStyle\(\)""").findAll(activity).count())
        val observed = body(activity, "onWeightObserved")
        val hook = observed.indexOf("if (!engagedNow) applyHeldThemeStyle()")
        assertTrue(hook >= 0 && (observed.indexOf("return").let { it < 0 || it > hook }), "onWeightObserved retries the held style first")
        assertEquals(3, Regex("""\.collect \{[^{}]*?onWeightObserved\(""").findAll(activity).count())
        val held = body(activity, "applyHeldThemeStyle")
        assertTrue(held.contains("if (!app.repository.themeStyleMayChange()) return"))
        assertTrue(held.contains("renderDiscreteUiState(ui, "), "a held style applies with a full render (keyed drawables)")
        // It runs on every frame reading the weight off: no ThemeStyle built per frame (CodeRabbit on #367).
        assertTrue(held.contains("if (ThemeStyleGate.isShowing(ui.activeThemePack)) return"), held)
        assertFalse(Regex("""\bThemeStyle(\.of)?\(""").containsMatchIn(held), "applyHeldThemeStyle allocates a ThemeStyle per frame")
        assertFalse(activity.contains("isWeightConfirmedOff()"), "the gate uses the stricter themeStyleMayChange()")
        // applyUiFonts only sets typefaces.
        val fonts = body(activity, "applyUiFonts")
        for (word in listOf("visibility", "isEnabled", "layoutParams", "setOnClickListener", "isClickable", "alpha")) {
            assertFalse(fonts.contains(word), "applyUiFonts touches $word")
        }
        assertFalse(fonts.contains("SwonalFonts.inter") || fonts.contains("SwonalFonts.mono") || fonts.contains("activeFamily"))
        // The profile pills use the palette being rendered.
        val pill = body(activity, "profilePill")
        assertFalse(Regex("""SwonalFonts\.sans(Regular|SemiBold|Bold|ExtraBold|Black)\(""").containsMatchIn(pill), "profilePill reads the live font")
        assertEquals(2, Regex("""SwonalFonts\.sans\(this@MainActivity, p\.fontFamily, """).findAll(pill).count())

        // Every other palette and the sans* fonts follow the same gate.
        assertTrue(source("SwonalApp.kt").contains("SwonalFonts.activeFamily = { com.swonal.kiosk.theme.ThemeStyleGate.shown.fontFamily }"))
        for (path in listOf("ui/dialogs/DialogUiHelper.kt", "ui/ScreenSleepController.kt")) {
            assertTrue(source(path).contains(".withStyle(ThemeStyleGate.shown)"), path)
        }
        for ((path, text) in sources) {
            if (path == "ui/MainActivity.kt") continue
            Regex("""\.palette\(""").findAll(text).forEach { m ->
                val after = afterCall(text, m.range.last).trimStart()
                assertTrue(after.startsWith(".withStyle(ThemeStyleGate.shown)"), "$path: .palette( without the gate")
            }
        }
    }

    /**
     * Outside the theme package and the repository, a pack's font or corners may only be read in
     * the places listed here: the gated main-screen palette, the fonts it applies, and the picker's
     * per-pack previews (each theme tile, built-in or library, in `makeThemeChoiceTile`). Anything else (reading the active pack's style, resolving a palette by pack,
     * a pack-family face) could show a pack's style that hasn't passed the weight-off gate.
     */
    @Test
    fun `a pack's style is read only in the allowed places`() {
        val main = "ui/MainActivity.kt"
        val settings = "ui/dialogs/AppSettingsDialog.kt"
        val rules = listOf(
            Triple("the active pack", Regex("""activeThemePack\b"""), setOf("$main:renderThemePalette", "$main:applyHeldThemeStyle")),
            Triple("a palette resolved by mode, accent and pack", Regex("""SwonalThemeTokens\.resolve\((?!"dark", "#00F0FF"\))|resolveVariant\("""), emptySet()),
            Triple("a face from a given family", Regex("""SwonalFonts\.sans\("""), setOf("$main:applyUiFonts", "$main:profilePill", "$settings:makeThemeChoiceTile")),
            Triple("a pack's font or corners", Regex("""\bpack\.(fontFamily|corners)\b|ThemePacks\.\w+(\([^)]*\))?\.(fontFamily|corners)\b|ThemeStyle\.of\("""),
                setOf("$main:renderThemePalette", "$main:applyHeldThemeStyle", "$settings:makeThemeChoiceTile")),
            Triple("a scaled radius", Regex("""\.radiusDp\("""), setOf("$settings:makeThemePackPreview")),
            Triple("the gate's decision", Regex("""ThemeStyleGate\.update\("""), setOf("$main:renderThemePalette"))
        )
        val seen = mutableSetOf<String>()
        for ((path, text) in sources) {
            if (path.startsWith("theme/") || path == "net/SwonalRepository.kt") continue
            for ((what, pattern, allowed) in rules) for (m in pattern.findAll(text)) {
                val where = "$path:${enclosing(text, m.range.first)}"
                assertTrue(where in allowed, "$what at $where (line ${text.substring(0, m.range.first).count { it == '\n' } + 1})")
                seen += where
            }
        }
        // The allow-list is used (a stale entry would hide nothing, but says the code moved).
        assertTrue(seen.containsAll(setOf("$main:renderThemePalette", "$main:applyUiFonts", "$main:profilePill", "$settings:makeThemeChoiceTile", "$settings:makeThemePackPreview")), "$seen")
        // In the repository, only KioskUiState resolves by pack, for palette() (which callers gate).
        val repo = source("net/SwonalRepository.kt")
        assertEquals(1, Regex("""SwonalThemeTokens\.resolve\(""").findAll(repo).count())
        assertEquals("palette", enclosing(repo, repo.indexOf("SwonalThemeTokens.resolve(")))
    }

    /** The scanner the checks above rely on sees every kind of function, and code outside any. */
    @Test
    fun `the function scanner sees suspend, open and receiver functions and code outside any`() {
        val snippet = """
            |class X {
            |    init {
            |        applyUiFonts(a)
            |    }
            |
            |    private suspend fun sneaky() {
            |        applyUiFonts(a)
            |    }
            |
            |    override suspend fun quick() = applyUiFonts(b)
            |    protected open fun later() {
            |        val f = ::applyUiFonts
            |    }
            |    @Suppress("x") operator fun plus(o: X) = this
            |    private suspend inline fun <T> T.ext() = Unit
            |    private fun Map<String, String>?.withEntry(k: String) = this
            |    val after = applyUiFonts(c)
            |}
        """.trimMargin()
        assertEquals(listOf("sneaky", "quick", "later", "plus", "ext", "withEntry"), functions(snippet).map { it.first })
        assertEquals("<top>", enclosing(snippet, snippet.indexOf("applyUiFonts(a)")))
        assertEquals("sneaky", enclosing(snippet, snippet.lastIndexOf("applyUiFonts(a)")))
        assertEquals("<top>", enclosing(snippet, snippet.indexOf("applyUiFonts(c)")), "an expression body ends at the next declaration")
        // So the caller check above fails on each of them.
        assertEquals(setOf("<top>", "sneaky", "quick", "later"), applyUiFontsCallers(snippet))
    }

    @Test
    fun `the stock-app overlay is unthemed and keeps Inter`() {
        val overlay = source("service/StockOverlayService.kt")
        assertFalse(overlay.contains("SwonalFonts.sans"))
        assertTrue(overlay.contains("SwonalFonts.interBold("))
    }
}
