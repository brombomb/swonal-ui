package com.swonal.kiosk.theme

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * `packages/theme-packs/` holds what server-app's TypeScript port of the codec is checked against:
 * `constants.json` (every constant the contrast check and the codec use, and the derived accent
 * colors) and `builtins/<id>.json` (each built-in pack as [ThemePackCodec.serialize] writes it).
 * Both are generated from the Kotlin source here, never edited by hand: this test fails when they
 * are stale. To regenerate after changing a constant or a built-in, run it with
 * `UPDATE_THEME_PACK_FILES=1` (e.g. `UPDATE_THEME_PACK_FILES=1 ./gradlew :app:testDebugUnitTest
 * --tests '*ThemePackSharedFilesTest'`) and commit the files with the change; server-app's
 * `themePackParity.test.ts` then shows what the TypeScript side must follow.
 */
class ThemePackSharedFilesTest {

    private val dir = File("../../theme-packs")
    private val update = System.getenv("UPDATE_THEME_PACK_FILES") == "1"
    private val pretty = Json { prettyPrint = true }

    private fun hex(color: Int) = ThemePackCodec.formatHexColor(color)

    private fun colors(map: Map<ThemeColorKey, Int>): JsonObject = buildJsonObject {
        ThemeColorKey.values().forEach { key -> map[key]?.let { put(key.jsonKey, hex(it)) } }
    }

    private fun constants(): String {
        val obj = buildJsonObject {
            put("generatedBy", "packages/android-kiosk ThemePackSharedFilesTest (do not edit by hand)")
            put("format", ThemePackCodec.FORMAT)
            put("schemaVersion", ThemePackCodec.SCHEMA_VERSION)
            put("maxBytes", ThemePackCodec.MAX_BYTES)
            put("maxNameLength", ThemePackCodec.MAX_NAME_LENGTH)
            put("maxAuthorLength", ThemePackCodec.MAX_AUTHOR_LENGTH)
            put("strictJsonMaxDepth", StrictJson.MAX_DEPTH)
            put("loneSurrogateReason", ThemePackCodec.LONE_SURROGATE)
            put("warnings", buildJsonObject {
                put("unknownFont", ThemePackCodec.UNKNOWN_FONT_WARNING)
                put("unknownCorners", ThemePackCodec.UNKNOWN_CORNERS_WARNING)
            })
            put("colorKeys", buildJsonArray { ThemeColorKey.values().forEach { add(kotlinx.serialization.json.JsonPrimitive(it.jsonKey)) } })
            put("fontFamilies", buildJsonArray {
                ThemeFontFamily.values().forEach { f -> add(buildJsonObject { put("id", f.id); put("displayName", f.displayName) }) }
            })
            put("defaultFontFamily", ThemeFontFamily.DEFAULT.id)
            put("corners", buildJsonArray {
                ThemeCorners.values().forEach { c -> add(buildJsonObject { put("id", c.id); put("displayName", c.displayName) }) }
            })
            put("defaultCorners", ThemeCorners.DEFAULT.id)
            put("builtInIds", buildJsonArray { ThemePacks.BUILT_IN.forEach { add(kotlinx.serialization.json.JsonPrimitive(it.id)) } })
            put("classic", buildJsonObject {
                put("dark", colors(ThemePacks.CLASSIC_DARK))
                put("light", colors(ThemePacks.CLASSIC_LIGHT))
            })
            put("contrast", buildJsonObject {
                put("minText", ThemeContrast.MIN_TEXT)
                put("minLarge", ThemeContrast.MIN_LARGE)
                put("canvasLuminanceSplit", ThemePackValidator.CANVAS_LUMINANCE_SPLIT)
                put("classicShare", ThemePackValidator.CLASSIC_SHARE)
                put("gradientSteps", ThemeContrast.GRADIENT_STEPS)
            })
            // Floats, as the exact double each one is (TypeScript rounds them back with Math.fround).
            put("dial", buildJsonObject {
                put("unitLabelAlpha", DialLook.UNIT_LABEL_ALPHA.toDouble())
                put("idleMajorTickAlpha", DialLook.IDLE_MAJOR_TICK_ALPHA.toDouble())
                put("pillPulseMinAlpha", DialLook.PILL_PULSE_MIN_ALPHA.toDouble())
                put("spotlightIdleAlpha", DialLook.SPOTLIGHT_IDLE_ALPHA.toDouble())
                put("spotlightEngagedGain", DialLook.SPOTLIGHT_ENGAGED_GAIN.toDouble())
                put("diskGlowMaxAlpha", DialLook.DISK_GLOW_MAX_ALPHA.toDouble())
            })
            // The mode's fixed colors, the same in every pack (from Classic's palette with the first swatch).
            put("fixed", buildJsonObject {
                listOf(true, false).forEach { isDark ->
                    val p = SwonalThemeTokens.resolveVariant(isDark, SwonalThemeTokens.ACCENT_SWATCHES.first().hex, ThemePacks.CLASSIC)
                    put(if (isDark) "dark" else "light", buildJsonObject {
                        put("warningBg", hex(p.warningBg))
                        put("warningText", hex(p.warningText))
                        put("criticalBg", hex(p.criticalBg))
                        put("criticalText", hex(p.criticalText))
                        put("successBg", hex(p.successBg))
                        put("successText", hex(p.successText))
                        put("dialPillIdleBg", hex(p.dialPillIdleBg))
                        put("dialPillIdleText", hex(p.dialPillIdleText))
                        put("awardGoldInk", hex(AwardColors.goldInk(isDark)))
                    })
                }
            })
            // Each swatch and the accent colors the palette derives from it, per mode.
            put("swatches", buildJsonArray {
                SwonalThemeTokens.ACCENT_SWATCHES.forEach { s ->
                    add(buildJsonObject {
                        put("name", s.name)
                        put("hex", s.hex)
                        listOf(true, false).forEach { isDark ->
                            val p = SwonalThemeTokens.resolveVariant(isDark, s.hex, ThemePacks.CLASSIC)
                            put(if (isDark) "dark" else "light", buildJsonObject {
                                put("accentPrimary", hex(p.accentPrimary))
                                put("accentGlow", hex(p.accentGlow))
                                put("accentMuted", hex(p.accentMuted))
                                put("accentInk", hex(p.accentInk))
                                put("accentText", hex(p.accentTextColor))
                            })
                        }
                    })
                }
            })
            put("library", buildJsonObject {
                put("maxThemes", ThemeLibraryRules.MAX_THEMES)
                put("maxTombstones", ThemeLibraryRules.MAX_TOMBSTONES)
            })
        }
        return pretty.encodeToString(JsonObject.serializer(), obj) + "\n"
    }

    private fun check(file: File, expected: String) {
        if (update) {
            file.parentFile.mkdirs()
            file.writeText(expected)
            return
        }
        val actual = if (file.exists()) file.readText() else "(missing)"
        assertEquals(
            expected,
            actual,
            "${file.path} is stale: regenerate it with UPDATE_THEME_PACK_FILES=1 (see this test's comment)"
        )
    }

    @Test
    fun `constants json matches the Kotlin constants`() {
        check(File(dir, "constants.json"), constants())
    }

    @Test
    fun `each built-in is exported as serialize writes it`() {
        ThemePacks.BUILT_IN.forEach { pack ->
            check(File(dir, "builtins/${pack.id}.json"), ThemePackCodec.serialize(pack)!! + "\n")
        }
        val files = File(dir, "builtins").listFiles().orEmpty().map { it.name }.sorted()
        assertEquals(ThemePacks.BUILT_IN.map { "${it.id}.json" }.sorted(), files, "one file per built-in, no others")
    }
}
