package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Screens that stay open while the theme changes (a theme pack, theme or accent tap in Settings, or a
 * lifter switch from the Companion) redraw all of themselves with it. Unit tests can't inflate the
 * kiosk's views, so these guard the source.
 */
class ThemeRedrawSourceTest {

    private fun source(path: String) = File("src/main/java/com/swonal/kiosk", path).readText().replace("\r\n", "\n")

    /** The body of `fun name(` in [src], up to the closing brace at its indent. */
    private fun function(src: String, name: String): String {
        val start = src.indexOf("fun $name(")
        assertTrue(start >= 0, "no fun $name")
        val lineStart = src.lastIndexOf('\n', start) + 1
        val indent = src.substring(lineStart, start).takeWhile { it == ' ' }
        val end = src.indexOf("\n$indent}\n", start)
        assertTrue(end > start, "no end of fun $name")
        return src.substring(start, end)
    }

    @Test
    fun `a Settings redraw keeps the Add Household Lifter name and color typed so far`() {
        // CodeRabbit on #366: a theme pack tap redrew the page and emptied both inputs.
        val dialog = source("ui/dialogs/AppSettingsDialog.kt")
        val refresh = function(dialog, "refreshChromeAndBody")
        assertTrue("renderBodyKeepingDrafts()" in refresh, refresh)
        assertFalse(Regex("""(?<!\w)renderBody\(\)""").containsMatchIn(refresh), refresh)
        val keeping = function(dialog, "renderBodyKeepingDrafts")
        val read = keeping.indexOf("addNameInput?.text?.toString()")
        val readColor = keeping.indexOf("addColorInput?.text?.toString()")
        val render = keeping.indexOf("renderBody()")
        assertTrue(read in 0 until render && readColor in 0 until render, keeping)
        assertTrue(keeping.indexOf("addNameInput?.setText(") > render, keeping)
        assertTrue(keeping.indexOf("addColorInput?.setText(") > render, keeping)
    }

    @Test
    fun `an open History redraws its frame and page when the theme pack changes`() {
        // CodeRabbit on #366: History watched only the lock and active workout, so after a lifter switch
        // its header kept the old pack while pages opened later took the new one.
        val history = source("ui/history/HistoryScreen.kt")
        val observer = history.indexOf(".map { Triple(it.activeThemeMode, it.activeAccentHex, it.activeThemePackKey) }")
        assertTrue(observer >= 0, "History doesn't watch the theme")
        val watch = history.substring(observer, minOf(observer + 400, history.length))
        assertTrue("redrawForTheme(theme)" in watch, watch)
        // CodeRabbit on #367: a telemetry frame releasing a held pack font / corners redraws it too.
        assertTrue(".combine(ThemeStyleGate.shownFlow)" in watch, watch)
        val redraw = function(history, "redrawForTheme")
        for (part in listOf("root.setBackgroundColor(p.bgCanvas)", "undoBar.applyPalette(p)", "renderHeader()", "renderPage()")) {
            assertTrue(part in redraw, "$part missing: $redraw")
        }
        // Navigation stays: no back stack or tab reset in the redraw.
        assertFalse("backStack.clear()" in redraw, redraw)
        assertFalse("selectedTab =" in redraw, redraw)
    }

    @Test
    fun `the Music picker redraws its card and header with its body when the theme changes`() {
        // CodeRabbit on #366: the body followed a new pack, the card and header kept the old one.
        val picker = source("ui/dialogs/MusicPickerDialog.kt")
        assertTrue("renderChrome(Triple(slice.themeMode, slice.accentHex, slice.themePackKey) to slice.themeStyle)" in picker)
        // CodeRabbit on #367: the slice carries the shown pack font / corners, so a release redraws it.
        assertTrue(".combine(ThemeStyleGate.shownFlow) { st, style ->" in picker)
        assertTrue("themeStyle = style" in picker)
        val chrome = function(picker, "renderChrome")
        assertTrue("root.background = palette.dialogCardDrawable(" in chrome, chrome)
        // The old header goes and the new one takes its place at the top (Neon review).
        assertTrue("root.removeViewAt(0)" in chrome, chrome)
        assertTrue("root.addView(createDialogHeader(\"Speakers & Playlists\"), 0)" in chrome, chrome)
        // The track cache stays scoped to the lifter and provider alone.
        assertTrue("val scopeKey = \"\${slice.activeUserId}:\${slice.preferredProvider}\"" in picker)
    }

    @Test
    fun `an open Settings redraws its header and page when a held pack style is released`() {
        // CodeRabbit on #367: Settings redrew only 150 ms after a Theme Pack tap, so a release after
        // that left the page on the held font and corners.
        val settings = source("ui/dialogs/AppSettingsDialog.kt")
        assertTrue(
            "ThemeStyleGate.shownFlow.collect { style -> if (style != chromeStyle) redrawForReleasedStyle() }" in settings
        )
        val chrome = function(settings, "refreshChrome")
        assertTrue("chromeStyle = ThemeStyleGate.shown" in chrome, chrome)
        assertFalse("renderBody" in chrome, chrome)
        val refresh = function(settings, "refreshChromeAndBody")
        assertTrue("refreshChrome()" in refresh && "renderBodyKeepingDrafts()" in refresh, refresh)
    }

    @Test
    fun `a released pack style never empties what is typed in Settings`() {
        // CodeRabbit on #367: the release redrew the page under a half-typed API key or server address.
        val settings = source("ui/dialogs/AppSettingsDialog.kt")
        val release = function(settings, "redrawForReleasedStyle")
        val onlyProfiles = release.indexOf("if (activeTab != 0) return")
        val read = release.indexOf("accentHexInput?.text?.toString()")
        val render = release.indexOf("renderBodyKeepingDrafts()")
        assertTrue(onlyProfiles >= 0 && onlyProfiles < read && read < render, release)
        assertTrue(release.indexOf("accentHexInput?.setText(") > render, release)
        assertFalse(Regex("""(?<!\w)renderBody\(\)|refreshChromeAndBody\(\)""").containsMatchIn(release), release)
        assertTrue("accentHexInput = hexInput" in settings)
        assertTrue("accentHexInput = null" in function(settings, "renderBody"))
    }

    @Test
    fun `the heart rate pill takes the pack's corners with a live reading too`() {
        // CodeRabbit on #367: the live branch kept the standard radius the idle one had dropped.
        val pill = source("ui/MainActivity.kt").substringAfter("val tagKey = ").substringBefore("fun openSpotifyPairDialog")
        assertTrue("cornerRadius = p.cornerRadiusPx(12f, d)" in pill, pill)
        assertFalse("12f * d" in pill, pill)
    }
}
