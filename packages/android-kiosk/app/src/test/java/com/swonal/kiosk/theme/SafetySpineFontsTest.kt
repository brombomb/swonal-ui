package com.swonal.kiosk.theme

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Unit tests can't draw views, so this guards in the source that no theme pack font reaches the
 * safety spine: the load dial (weight, unit, WEIGHT ON / OFF pill), the queued, safety cutout, motor
 * not responding and boot motor banners, and every WEIGHT OFF button. They use fixed Inter
 * (`SwonalFonts.inter*`), JetBrains Mono, or the system font they've always had, never `sans*`.
 */
class SafetySpineFontsTest {

    private val main = File("src/main/java/com/swonal/kiosk")
    private fun source(path: String): String = File(main, path).readText().replace("\r\n", "\n")

    private val bannerIds = listOf("queuedWorkoutBanner", "safetyCutoutBanner", "motorUnreachableBanner", "bootMotorNoticeBanner")

    @Test
    fun `the load dial draws its text in fixed fonts only`() {
        val dial = source("ui/views/LoadDialView.kt")
        val faces = Regex("""typeface = (.+)""").findAll(dial).map { it.groupValues[1].trim() }.toList()
        assertEquals(
            listOf("SwonalFonts.monoExtraBold(context)", "SwonalFonts.interExtraBold(context)", "SwonalFonts.interBlack(context)"),
            faces,
            "weight number, unit label, WEIGHT ON / OFF pill"
        )
        assertFalse(dial.contains("SwonalFonts.sans"), "the dial must not use the pack's font")
        assertFalse(dial.contains("activeFamily") || dial.contains("ThemeFontFamily") || dial.contains("fontFamily"))
        assertFalse(Regex("""\.typeface\s*=""").containsMatchIn(dial.replace(Regex("""(?m)^\s*typeface = SwonalFonts\.\w+\(context\)$"""), "")))
    }

    @Test
    fun `every WEIGHT OFF button uses fixed Inter`() {
        val pattern = Regex("""makePillButton\("([^"]*)"|text = "([^"]*)"""")
        val found = mutableListOf<String>()
        main.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText().replace("\r\n", "\n")
            for (m in pattern.findAll(text)) {
                val label = m.groupValues[1].ifEmpty { m.groupValues[2] }
                // A button labelled WEIGHT OFF (not prose that mentions it).
                if (!label.trim().matches(Regex("(?i)(emergency )?weight off"))) continue
                // The button's own block: up to the next view or button it builds.
                val rest = text.substring(m.range.last)
                val end = Regex("""addView\(|makePillButton\(|makeAccentButton\(|TextView\(requireContext\(\)\)""").find(rest)?.range?.first ?: rest.length
                val block = rest.substring(0, end)
                val face = Regex("""typeface = SwonalFonts\.(\w+)\(""").find(block)?.groupValues?.get(1)
                val where = "${file.name}: \"$label\""
                assertTrue(face != null, "$where sets no typeface (makePillButton's default follows the pack)")
                assertTrue(face!!.startsWith("inter"), "$where uses SwonalFonts.$face")
                found += where
            }
        }
        // The History header, the safety notice, the voice coach, the update screen, Settings and Diagnostics.
        assertEquals(6, found.size, found.joinToString())
    }

    @Test
    fun `the safety banners keep the system font and the main screen never sets their typeface`() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/layout/activity_kiosk.xml"))
        val all = doc.getElementsByTagName("*")
        val spineIds = mutableSetOf("loadDialView")
        for (i in 0 until all.length) {
            val el = all.item(i) as Element
            val id = el.getAttribute("android:id").removePrefix("@+id/")
            if (id !in bannerIds) continue
            val inside = el.getElementsByTagName("*")
            spineIds += id
            for (j in 0 until inside.length) {
                val child = inside.item(j) as Element
                assertEquals("", child.getAttribute("android:fontFamily"), "${child.getAttribute("android:id")} in $id")
                child.getAttribute("android:id").removePrefix("@+id/").takeIf { it.isNotEmpty() }?.let { spineIds += it }
            }
        }
        assertTrue(spineIds.containsAll(listOf("tvSafetyTitle", "btnAckSafety", "tvMotorUnreachableTitle", "tvBootMotorNoticeTitle", "btnStartQueued")), "$spineIds")

        val activity = source("ui/MainActivity.kt")
        for (id in spineIds) {
            assertFalse(Regex("""binding\.$id\.(typeface|setTypeface)""").containsMatchIn(activity), "$id has its typeface set")
        }
        // The functions that set the main screen's typefaces (at start and in place on a pack change)
        // don't name any spine view, even in a list.
        for (fn in listOf("applyTypographyAndClipping", "applyUiFonts")) {
            val start = activity.indexOf("private fun $fn(")
            assertTrue(start >= 0, fn)
            val body = activity.substring(start, activity.indexOf("\n    }\n", start))
            for (id in spineIds) assertFalse(Regex("""binding\.$id\b""").containsMatchIn(body), "$fn names $id")
        }
    }

    @Test
    fun `a pack change re-applies fonts in place without recreating or moving anything`() {
        val activity = source("ui/MainActivity.kt")
        assertFalse(activity.contains("recreate()"))
        val paletteBlock = Regex("""if \(paletteKey != lastPaletteKey\) \{[\s\S]*?\n {8}}""").find(activity)?.value
            ?: error("no palette block")
        assertTrue(paletteBlock.contains("applyPaletteToAllViews(currentPalette)"))
        assertTrue(paletteBlock.contains("if (currentPalette.fontFamily != appliedFontFamily) applyUiFonts(currentPalette.fontFamily)"))
        val start = activity.indexOf("private fun applyUiFonts(")
        val body = activity.substring(start, activity.indexOf("\n    }\n", start))
        // Only typefaces: no visibility, enabled state, layout or click changes.
        for (word in listOf("visibility", "isEnabled", "layoutParams", "setOnClickListener", "isClickable", "alpha")) {
            assertFalse(body.contains(word), "applyUiFonts touches $word")
        }
        // Pack fonts only (the numbers' mono faces are set once, outside it).
        assertTrue(body.contains("SwonalFonts.sans(this, family, FontRole.BOLD)"))
        assertFalse(body.contains("SwonalFonts.inter") || body.contains("SwonalFonts.mono"))
    }

    @Test
    fun `the stock-app overlay is unthemed and keeps Inter`() {
        val overlay = source("service/StockOverlayService.kt")
        assertFalse(overlay.contains("SwonalFonts.sans"))
        assertTrue(overlay.contains("SwonalFonts.interBold("))
    }
}
