package com.swonal.kiosk.theme

import com.swonal.kiosk.R
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The bundled font families a theme pack may pick: the allow-list, role resolution and the font files. */
class ThemeFontsTest {

    private val fontDir = File("src/main/res/font")
    private val sansSource by lazy { File("src/main/java/com/swonal/kiosk/theme/SwonalFonts.kt").readText().replace("\r\n", "\n") }

    @Test
    fun `the allow-list ids are fixed and resolve`() {
        // The web validator must accept exactly these ids (and the default is Inter).
        assertEquals(listOf("inter", "atkinson-hyperlegible-next", "barlow"), ThemeFontFamily.values().map { it.id })
        assertEquals(ThemeFontFamily.INTER, ThemeFontFamily.DEFAULT)
        for (family in ThemeFontFamily.values()) assertEquals(family, ThemeFontFamily.fromId(family.id))
        for (id in listOf("Inter", "INTER", " inter", "", "roboto", "atkinson", "monospace", "jetbrains-mono")) {
            assertNull(ThemeFontFamily.fromId(id), id)
        }
    }

    @Test
    fun `every role resolves to a bundled font file and R font id for every family`() {
        for (family in ThemeFontFamily.values()) for (role in FontRole.values()) {
            val name = family.resourceFor(role)
            assertTrue(File(fontDir, "$name.ttf").isFile, "$family $role: res/font/$name.ttf")
            val id = FontResources.idOf(name)
            assertNotNull(id, "$family $role: $name has no R.font id")
            assertEquals(R.font::class.java.getField(name).getInt(null), id, name)
        }
        // And every font file is one FontResources knows (no stray or unused file in the APK).
        val files = fontDir.listFiles()!!.map { it.name }.filter { it.endsWith(".ttf") }.map { it.removeSuffix(".ttf") }.toSet()
        assertEquals(files, FontResources.names)
        val used = ThemeFontFamily.values().flatMap { it.files.values }.toSet() +
            setOf("jetbrains_mono_500", "jetbrains_mono_700", "jetbrains_mono_800")
        assertEquals(used, files)
    }

    @Test
    fun `a missing weight uses the nearest one, heavier on a tie, so bold roles never get lighter than bold`() {
        val atkinson = ThemeFontFamily.ATKINSON_HYPERLEGIBLE_NEXT
        assertEquals(400, atkinson.weightFor(FontRole.REGULAR))
        assertEquals(600, atkinson.weightFor(FontRole.SEMIBOLD))
        assertEquals(700, atkinson.weightFor(FontRole.BOLD))
        assertEquals(800, atkinson.weightFor(FontRole.EXTRABOLD))
        assertEquals(800, atkinson.weightFor(FontRole.BLACK)) // no 900
        // The rule weightFor uses, on weights no bundled family has.
        assertEquals(700, ThemeFontFamily.nearestWeight(setOf(400, 700), 600))
        assertEquals(700, ThemeFontFamily.nearestWeight(setOf(400, 700), 550)) // a tie goes heavier
        assertEquals(400, ThemeFontFamily.nearestWeight(setOf(400, 700), 500))
        assertEquals(700, ThemeFontFamily.nearestWeight(setOf(400, 700), 900))
        for (family in ThemeFontFamily.values()) for (role in FontRole.values()) {
            assertEquals(ThemeFontFamily.nearestWeight(family.files.keys, role.weight), family.weightFor(role))
        }
        // The contrast check treats bold accent text as large text, so no family may make it lighter.
        for (family in ThemeFontFamily.values()) for (role in FontRole.values()) {
            val w = family.weightFor(role)
            if (role.weight >= 700) assertTrue(w >= 700, "$family $role uses $w")
            assertTrue(w >= role.weight - 100, "$family $role uses $w")
        }
        // Inter and Barlow have every role's exact weight.
        for (role in FontRole.values()) {
            assertEquals(role.weight, ThemeFontFamily.INTER.weightFor(role))
            assertEquals(role.weight, ThemeFontFamily.BARLOW.weightFor(role))
        }
    }

    @Test
    fun `no family is more than 5 percent wider than Inter at any role, so labels sized for Inter still fit`() {
        val samples = listOf(
            "0123456789 ABCDEFGHIJKLMNOPQRSTUVWXYZ abcdefghijklmnopqrstuvwxyz",
            "WEIGHT OFF START WORKOUT COMPLETE SET ACKNOWLEDGE DISMISS",
            "Bench Press Romanian Deadlift Single Arm Row Up next"
        )
        for (family in ThemeFontFamily.values()) for (role in FontRole.values()) for (text in samples) {
            val inter = TtfWidths(File(fontDir, "${ThemeFontFamily.INTER.resourceFor(role)}.ttf")).emWidth(text)
            val other = TtfWidths(File(fontDir, "${family.resourceFor(role)}.ttf")).emWidth(text)
            assertTrue(other <= inter * 1.05, "$family $role is ${"%.1f".format((other / inter - 1) * 100)}% wider than Inter on \"$text\"")
        }
        // Sanity: the reader measures what fontTools does (Inter 400 on the first sample: 38.155 em).
        assertEquals(38.155, TtfWidths(File(fontDir, "inter_400.ttf")).emWidth(samples[0]), 0.001)
    }

    /**
     * Line height: Android lays out text lines from the font's hhea ascender and descender. A taller
     * line box makes multi-line text taller. Atkinson Hyperlegible Next's is 1.300 em against Inter's
     * 1.210 (+7.4%), Barlow's 1.200; the bound is +10%. Such a change can't move the dial under load:
     * a pack's font only applies while the weight is confirmed off (ThemeStyleGate), and the dial's
     * own text never changes font. Fixed-height controls with a pack font are on the device check list.
     */
    @Test
    fun `no family's line box is more than 10 percent taller than Inter's`() {
        for (family in ThemeFontFamily.values()) for (role in FontRole.values()) {
            val inter = TtfWidths(File(fontDir, "${ThemeFontFamily.INTER.resourceFor(role)}.ttf")).emLineBox()
            val other = TtfWidths(File(fontDir, "${family.resourceFor(role)}.ttf")).emLineBox()
            assertTrue(other <= inter * 1.10, "$family $role line box ${"%.3f".format(other)} em vs Inter ${"%.3f".format(inter)}")
        }
        assertEquals(1.210, TtfWidths(File(fontDir, "inter_400.ttf")).emLineBox(), 0.001)
        assertEquals(1.300, TtfWidths(File(fontDir, "atkinson_hyperlegible_next_400.ttf")).emLineBox(), 0.001)
    }

    /** Advance widths from a TTF's cmap (format 4, Windows Unicode BMP), hhea and hmtx tables. */
    private class TtfWidths(file: File) {
        private val b = java.nio.ByteBuffer.wrap(file.readBytes())
        private val tables: Map<String, Int> = (0 until u16(4)).associate { i ->
            val rec = 12 + 16 * i
            String(ByteArray(4) { b.get(rec + it) }, Charsets.US_ASCII) to b.getInt(rec + 8)
        }
        private val unitsPerEm = u16(tables.getValue("head") + 18)
        private val numberOfHMetrics = u16(tables.getValue("hhea") + 34)
        private val cmap4: Int = tables.getValue("cmap").let { cmap ->
            (0 until u16(cmap + 2)).map { cmap + 4 + 8 * it }
                .first { u16(it) == 3 && u16(it + 2) == 1 }
                .let { cmap + b.getInt(it + 4) }
                .also { require(u16(it) == 4) { "cmap subtable isn't format 4" } }
        }

        private fun u16(at: Int): Int = b.getShort(at).toInt() and 0xFFFF

        private fun glyph(c: Char): Int {
            val segX2 = u16(cmap4 + 6)
            val ends = cmap4 + 14
            val starts = ends + segX2 + 2
            val deltas = starts + segX2
            val offsets = deltas + segX2
            for (i in 0 until segX2 / 2) {
                if (c.code > u16(ends + 2 * i)) continue
                val start = u16(starts + 2 * i)
                if (c.code < start) return 0
                val delta = u16(deltas + 2 * i)
                val ro = u16(offsets + 2 * i)
                if (ro == 0) return (c.code + delta) and 0xFFFF
                val g = u16(offsets + 2 * i + ro + 2 * (c.code - start))
                return if (g == 0) 0 else (g + delta) and 0xFFFF
            }
            return 0
        }

        /** hhea ascender minus descender (the line box Android lays text out with), in em. */
        fun emLineBox(): Double {
            val hhea = tables.getValue("hhea")
            return (b.getShort(hhea + 4).toInt() - b.getShort(hhea + 6).toInt()).toDouble() / unitsPerEm
        }

        fun emWidth(text: String): Double = text.sumOf { c ->
            val g = glyph(c)
            u16(tables.getValue("hmtx") + 4 * minOf(g, numberOfHMetrics - 1))
        }.toDouble() / unitsPerEm
    }

    @Test
    fun `Inter maps each role to the file SwonalFonts always used`() {
        assertEquals(
            listOf("inter_400", "inter_600", "inter_700", "inter_800", "inter_900"),
            FontRole.values().map { ThemeFontFamily.INTER.resourceFor(it) }
        )
    }

    @Test
    fun `sans follows the active family, inter is always Inter, mono is JetBrains Mono in every pack`() {
        fun body(fn: String): String = Regex("""fun $fn\(context: Context\): Typeface =([^\n]+)""").find(sansSource)?.groupValues?.get(1)
            ?: error("no $fn")
        for (role in listOf("Regular", "SemiBold", "Bold", "ExtraBold", "Black")) {
            assertTrue(body("sans$role").contains("activeFamily()"), "sans$role")
            assertTrue(body("inter$role").contains("ThemeFontFamily.INTER,"), "inter$role")
            assertTrue(!body("inter$role").contains("activeFamily"), "inter$role")
        }
        assertTrue(body("monoMedium").contains("\"jetbrains_mono_500\""))
        assertTrue(body("monoBold").contains("\"jetbrains_mono_700\""))
        assertTrue(body("monoExtraBold").contains("\"jetbrains_mono_800\""))
        for (fn in listOf("monoMedium", "monoBold", "monoExtraBold")) {
            assertTrue(!body(fn).contains("activeFamily") && !body(fn).contains("ThemeFontFamily"), fn)
        }
        // No family offers a monospace face, so a pack can't reach the numbers.
        for (family in ThemeFontFamily.values()) assertTrue(family.files.values.none { it.contains("mono") }, "$family")
    }

    @Test
    fun `fonts follow the active lifter's pack`() {
        val st = com.swonal.kiosk.net.KioskUiState(
            users = listOf(com.swonal.kiosk.model.User(id = "u1", name = "A"), com.swonal.kiosk.model.User(id = "u2", name = "B")),
            sessionState = com.swonal.kiosk.model.SharedSessionState(activeUserId = "u1"),
            themePackByUser = mapOf("u1" to "high-contrast")
        )
        assertEquals(ThemeFontFamily.ATKINSON_HYPERLEGIBLE_NEXT, st.activeThemePack.fontFamily)
        assertEquals(ThemeFontFamily.ATKINSON_HYPERLEGIBLE_NEXT, st.palette(true).fontFamily)
        val other = st.copy(sessionState = com.swonal.kiosk.model.SharedSessionState(activeUserId = "u2"))
        assertEquals(ThemeFontFamily.INTER, other.activeThemePack.fontFamily)
        assertEquals(ThemeCorners.STANDARD, other.palette(true).corners)
    }

    /**
     * SIL OFL 1.1 asks every copy of a font to carry its copyright notice and license (CodeRabbit on
     * #367): each bundled family has its license text, and the build puts those texts in the APK.
     */
    @Test
    fun `every bundled font family ships its license text in the APK assets`() {
        val licenses = mapOf(
            "inter" to "Inter-OFL.txt",
            "jetbrains_mono" to "JetBrainsMono-OFL.txt",
            "atkinson_hyperlegible_next" to "AtkinsonHyperlegibleNext-OFL.txt",
            "barlow" to "Barlow-OFL.txt"
        )
        val families = fontDir.listFiles().orEmpty().map { it.name.substringBeforeLast('_') }.toSet()
        assertEquals(licenses.keys, families, "a font family in res/font without a license here, or the reverse")
        val source = File("../licenses/fonts")
        // Written by syncFontLicenseAssets (app/build.gradle.kts), which runs before every build, into a
        // directory the build adds to the main assets; and the unit tests rerun when a text changes.
        val packaged = File("build/generated/fontLicenseAssets/licenses/fonts")
        // The build script without its comments, so a commented-out line doesn't count.
        val gradle = withoutComments(File("build.gradle.kts").readText())
        assertTrue(gradle.contains("val fontLicenseAssetsDir = layout.buildDirectory.dir(\"generated/fontLicenseAssets\")"), "the license texts moved")
        assertTrue(gradle.contains("android.sourceSets.getByName(\"main\").assets.srcDir(fontLicenseAssetsDir)"), "the license texts aren't in the APK's assets")
        val sync = block(gradle, "val syncFontLicenseAssets by tasks.registering")
        assertTrue(sync.contains("outputs.dir(fontLicenseAssetsDir)") && sync.contains("fontLicenseAssetsDir.get()"), "syncFontLicenseAssets doesn't write the packaged directory")
        // Wired to run before every build, so a clean build has the texts (not just a warm build directory).
        val preBuild = block(gradle, "tasks.matching { it.name == \"preBuild\" }.configureEach")
        assertTrue(Regex("""dependsOn\([^)]*\bsyncFontLicenseAssets\b""").containsMatchIn(preBuild), "syncFontLicenseAssets doesn't run before the build")
        val unitTests = block(gradle, "unitTests.all")
        assertTrue(unitTests.contains("it.inputs.dir(file(\"../licenses/fonts\"))"), "the unit tests don't rerun when a license text changes")
        assertTrue(unitTests.contains("it.inputs.file(file(\"build.gradle.kts\"))"), "the unit tests don't rerun when these build lines change")
        for (name in licenses.values + "SOURCES.txt") {
            val text = File(source, name).readText()
            if (name != "SOURCES.txt") {
                assertTrue(text.startsWith("Copyright"), "$name has no copyright notice")
                assertTrue(text.contains("SIL OPEN FONT LICENSE Version 1.1"), "$name is not the OFL 1.1 text")
            }
            val copy = File(packaged, name)
            assertTrue(copy.exists(), "${copy.path} missing: syncFontLicenseAssets did not run or skipped it")
            assertEquals(text, copy.readText(), name)
        }
    }

    /**
     * [source] with its line comments and (nested) block comments blanked out, newlines kept; comment
     * markers inside a string literal (a URL, a glob) are left alone.
     */
    private fun withoutComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> {
                    while (i < source.length && source[i] != '\n') i++
                }
                source.startsWith("/*", i) -> {
                    var depth = 0
                    while (i < source.length) {
                        if (source.startsWith("/*", i)) { depth++; i += 2; continue }
                        if (source.startsWith("*/", i)) { i += 2; if (--depth == 0) break; continue }
                        if (source[i] == '\n') out.append('\n')
                        i++
                    }
                    out.append(' ')
                }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    out.append(source, i, end)
                    i = end
                }
                source[i] == '"' -> {
                    var k = i + 1
                    while (k < source.length && source[k] != '"' && source[k] != '\n') k += if (source[k] == '\\') 2 else 1
                    val end = minOf(k + 1, source.length)
                    out.append(source, i, end)
                    i = end
                }
                else -> out.append(source[i++])
            }
        }
        return out.toString()
    }

    /** The `{ ... }` block that follows the first [head] in [source] (comments already removed), braces balanced. */
    private fun block(source: String, head: String): String {
        val start = source.indexOf(head)
        assertTrue(start >= 0, "no $head in app/build.gradle.kts")
        val open = source.indexOf('{', start + head.length)
        assertTrue(open >= 0 && source.substring(start + head.length, open).isBlank(), "$head isn't followed by a block")
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(open, i + 1)
            }
        }
        throw AssertionError("$head's braces don't balance")
    }
}
