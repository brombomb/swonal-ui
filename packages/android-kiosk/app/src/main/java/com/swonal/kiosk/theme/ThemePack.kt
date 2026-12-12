package com.swonal.kiosk.theme

/**
 * The [SwonalPalette] colors a theme pack may set, with their key in the pack's JSON. Nothing else
 * is themeable: the accent (the profile's swatch), the warning / critical / success colors, the
 * heart-rate zone and award colors, and the dial's WEIGHT ON / WEIGHT OFF pill have no key here, so
 * no pack can change them.
 */
enum class ThemeColorKey(val jsonKey: String) {
    CANVAS("canvas"),
    CANVAS_CENTER("canvasCenter"),
    SURFACE_TOP("surfaceTop"),
    SURFACE_BOTTOM("surfaceBottom"),
    SURFACE_SOLID("surfaceSolid"),
    ELEVATED("elevated"),
    SECONDARY_BAR("secondaryBar"),
    DIALOG("dialog"),
    TEXT_PRIMARY("textPrimary"),
    TEXT_MUTED("textMuted"),
    BORDER_SUBTLE("borderSubtle"),
    BORDER_TOP_HIGHLIGHT("borderTopHighlight"),
    BORDER_BOTTOM_FADE("borderBottomFade"),
    GRID_LINE("gridLine"),
    NOTCH_TICK("notchTick"),
    DIAL_IDLE_CENTER("dialIdleCenter"),
    DIAL_IDLE_MID("dialIdleMid"),
    DIAL_IDLE_EDGE("dialIdleEdge");

    companion object {
        private val byJsonKey = values().associateBy { it.jsonKey }

        fun fromJsonKey(key: String): ThemeColorKey? = byJsonKey[key]
    }
}

/**
 * A theme pack: colors for the dark variant and, optionally, the light one, plus a UI font family and
 * a corner style for both. A variant sets any subset of [ThemeColorKey]; every color it leaves out is
 * Classic's for that mode. The profile's light/dark/system mode picks the variant, and a pack without
 * a light variant shows Classic light in light mode. The profile's accent swatch applies on top of
 * either. The load dial, the safety banners and the WEIGHT OFF controls keep the built-in fonts and
 * the warning / critical drawables keep their corners whatever the pack says.
 */
data class ThemePack(
    val id: String,
    val name: String,
    val version: Int = 1,
    val author: String = "",
    val dark: Map<ThemeColorKey, Int> = emptyMap(),
    val light: Map<ThemeColorKey, Int>? = null,
    val fontFamily: ThemeFontFamily = ThemeFontFamily.DEFAULT,
    val corners: ThemeCorners = ThemeCorners.DEFAULT
) {
    /**
     * A `typography.family` / `shape.corners` value from the file that this app doesn't know (a pack
     * from a newer app): [fontFamily] / [corners] fell back to the default, and `ThemePackCodec.serialize`
     * writes the value back, so a parsed pack round-trips unchanged. Only the codec sets them, on the
     * pack it parsed. They aren't constructor properties on purpose: `copy()` (any edit, such as
     * choosing a font or corners) drops them, so an edited pack can never write an unknown value back
     * over a choice; they're not part of equals either.
     */
    var unknownFontFamilyId: String? = null
        internal set
    var unknownCornersId: String? = null
        internal set

    val hasLight: Boolean
        get() = light != null

    // Merged once per pack and variant (not part of equals/hashCode): every palette resolve reads these.
    private val mergedDark: Map<ThemeColorKey, Int> by lazy { ThemePacks.CLASSIC_DARK + dark }
    private val mergedLight: Map<ThemeColorKey, Int> by lazy {
        light?.let { ThemePacks.CLASSIC_LIGHT + it } ?: ThemePacks.CLASSIC_LIGHT
    }

    /** Every [ThemeColorKey] for the dark ([isDark]) or light variant: this pack's, else Classic's. */
    fun colorsFor(isDark: Boolean): Map<ThemeColorKey, Int> = if (isDark) mergedDark else mergedLight
}

/** The built-in theme packs. Classic (the default) is today's palette; it sets no colors of its own. */
object ThemePacks {
    const val CLASSIC_ID = "classic"

    private fun c(argb: Long): Int = argb.toInt()

    /** Classic dark: the base colors `SwonalThemeTokens.resolve` has always used in dark mode. */
    val CLASSIC_DARK: Map<ThemeColorKey, Int> = mapOf(
        ThemeColorKey.CANVAS to c(0xFF06090E),
        ThemeColorKey.CANVAS_CENTER to c(0xFF0A101D),
        ThemeColorKey.SURFACE_TOP to c(0xE0101726),
        ThemeColorKey.SURFACE_BOTTOM to c(0xEB0A0F1A),
        ThemeColorKey.SURFACE_SOLID to c(0xF00C121E),
        ThemeColorKey.ELEVATED to c(0xB81A2438),
        ThemeColorKey.SECONDARY_BAR to c(0xC7121A2A),
        ThemeColorKey.DIALOG to c(0xF50A0F19),
        ThemeColorKey.TEXT_PRIMARY to c(0xFFF8FAFC),
        ThemeColorKey.TEXT_MUTED to c(0xFF94A3B8),
        ThemeColorKey.BORDER_SUBTLE to c(0x12FFFFFF),
        ThemeColorKey.BORDER_TOP_HIGHLIGHT to c(0x24FFFFFF),
        ThemeColorKey.BORDER_BOTTOM_FADE to c(0x08FFFFFF),
        ThemeColorKey.GRID_LINE to c(0x0CFFFFFF),
        ThemeColorKey.NOTCH_TICK to c(0x40FFFFFF),
        ThemeColorKey.DIAL_IDLE_CENTER to c(0xF21C273C),
        ThemeColorKey.DIAL_IDLE_MID to c(0xFA0C121E),
        ThemeColorKey.DIAL_IDLE_EDGE to c(0xFF070A12)
    )

    /** Classic light: the base colors `SwonalThemeTokens.resolve` has always used in light mode. */
    val CLASSIC_LIGHT: Map<ThemeColorKey, Int> = mapOf(
        ThemeColorKey.CANVAS to c(0xFFE9EEF5),
        ThemeColorKey.CANVAS_CENTER to c(0xFFFFFFFF),
        ThemeColorKey.SURFACE_TOP to c(0xF5FFFFFF),
        ThemeColorKey.SURFACE_BOTTOM to c(0xF0F7F9FC),
        ThemeColorKey.SURFACE_SOLID to c(0xF7FFFFFF),
        ThemeColorKey.ELEVATED to c(0xD9E2E8F0),
        ThemeColorKey.SECONDARY_BAR to c(0xE0EEF2F8),
        ThemeColorKey.DIALOG to c(0xF7FFFFFF),
        ThemeColorKey.TEXT_PRIMARY to c(0xFF0F172A),
        ThemeColorKey.TEXT_MUTED to c(0xFF475569),
        ThemeColorKey.BORDER_SUBTLE to c(0x290F172A),
        ThemeColorKey.BORDER_TOP_HIGHLIGHT to c(0x240F172A),
        ThemeColorKey.BORDER_BOTTOM_FADE to c(0x380F172A),
        ThemeColorKey.GRID_LINE to c(0x090F172A),
        ThemeColorKey.NOTCH_TICK to c(0x400F172A),
        ThemeColorKey.DIAL_IDLE_CENTER to c(0xFFFFFFFF),
        ThemeColorKey.DIAL_IDLE_MID to c(0xFFF1F5F9),
        ThemeColorKey.DIAL_IDLE_EDGE to c(0xFFE2E8F0)
    )

    /** Today's look: Classic colors, Inter, standard corners. */
    val CLASSIC = ThemePack(
        id = CLASSIC_ID,
        name = "Classic",
        author = "swonal",
        dark = emptyMap(),
        light = emptyMap(),
        fontFamily = ThemeFontFamily.INTER,
        corners = ThemeCorners.STANDARD
    )

    /**
     * Warm graphite: brown-black surfaces with warm white text; a warm paper look in light mode.
     * Round corners suit its soft, warm look; Inter stays.
     */
    val GRAPHITE = ThemePack(
        id = "graphite",
        name = "Graphite",
        author = "swonal",
        fontFamily = ThemeFontFamily.INTER,
        corners = ThemeCorners.ROUND,
        dark = mapOf(
            ThemeColorKey.CANVAS to c(0xFF0F0E0C),
            ThemeColorKey.CANVAS_CENTER to c(0xFF1B1915),
            ThemeColorKey.SURFACE_TOP to c(0xE01F1C18),
            ThemeColorKey.SURFACE_BOTTOM to c(0xEB161411),
            ThemeColorKey.SURFACE_SOLID to c(0xF01A1815),
            ThemeColorKey.ELEVATED to c(0xB82E2A24),
            ThemeColorKey.SECONDARY_BAR to c(0xC7211E1A),
            ThemeColorKey.DIALOG to c(0xF5141210),
            ThemeColorKey.TEXT_PRIMARY to c(0xFFF9F5EE),
            ThemeColorKey.TEXT_MUTED to c(0xFFADA496),
            ThemeColorKey.BORDER_SUBTLE to c(0x14FFF1DC),
            ThemeColorKey.BORDER_TOP_HIGHLIGHT to c(0x26FFF1DC),
            ThemeColorKey.BORDER_BOTTOM_FADE to c(0x08FFF1DC),
            ThemeColorKey.GRID_LINE to c(0x0CFFF1DC),
            ThemeColorKey.NOTCH_TICK to c(0x40FFF1DC),
            ThemeColorKey.DIAL_IDLE_CENTER to c(0xF22C2823),
            ThemeColorKey.DIAL_IDLE_MID to c(0xFA1A1815),
            ThemeColorKey.DIAL_IDLE_EDGE to c(0xFF0C0B0A)
        ),
        light = mapOf(
            ThemeColorKey.CANVAS to c(0xFFEEEAE3),
            ThemeColorKey.CANVAS_CENTER to c(0xFFFBF9F6),
            ThemeColorKey.SURFACE_TOP to c(0xF5FFFDF9),
            ThemeColorKey.SURFACE_BOTTOM to c(0xF0F7F3ED),
            ThemeColorKey.SURFACE_SOLID to c(0xF7FFFDF9),
            ThemeColorKey.ELEVATED to c(0xD9E5DED3),
            ThemeColorKey.SECONDARY_BAR to c(0xE0F0EBE3),
            ThemeColorKey.DIALOG to c(0xF7FFFDF9),
            ThemeColorKey.TEXT_PRIMARY to c(0xFF1F1A14),
            ThemeColorKey.TEXT_MUTED to c(0xFF5A5045),
            ThemeColorKey.BORDER_SUBTLE to c(0x291F1A14),
            ThemeColorKey.BORDER_TOP_HIGHLIGHT to c(0x241F1A14),
            ThemeColorKey.BORDER_BOTTOM_FADE to c(0x381F1A14),
            ThemeColorKey.GRID_LINE to c(0x091F1A14),
            ThemeColorKey.NOTCH_TICK to c(0x401F1A14),
            ThemeColorKey.DIAL_IDLE_CENTER to c(0xFFFFFDF9),
            ThemeColorKey.DIAL_IDLE_MID to c(0xFFF4EFE8),
            ThemeColorKey.DIAL_IDLE_EDGE to c(0xFFE6DFD4)
        )
    )

    /**
     * Deep navy: blue-black surfaces with cool white text; a soft blue-grey in light mode. Barlow (a
     * road-sign grotesk) and sharp corners give it a crisp, instrument-panel look.
     */
    val MIDNIGHT = ThemePack(
        id = "midnight",
        name = "Midnight",
        author = "swonal",
        fontFamily = ThemeFontFamily.BARLOW,
        corners = ThemeCorners.SHARP,
        dark = mapOf(
            ThemeColorKey.CANVAS to c(0xFF050C22),
            ThemeColorKey.CANVAS_CENTER to c(0xFF0A193E),
            ThemeColorKey.SURFACE_TOP to c(0xE00E1E44),
            ThemeColorKey.SURFACE_BOTTOM to c(0xEB091634),
            ThemeColorKey.SURFACE_SOLID to c(0xF00B193B),
            ThemeColorKey.ELEVATED to c(0xB8142852),
            ThemeColorKey.SECONDARY_BAR to c(0xC70E2049),
            ThemeColorKey.DIALOG to c(0xF5081533),
            ThemeColorKey.TEXT_PRIMARY to c(0xFFF5F8FF),
            ThemeColorKey.TEXT_MUTED to c(0xFFA3B6DE),
            ThemeColorKey.BORDER_SUBTLE to c(0x14CFE0FF),
            ThemeColorKey.BORDER_TOP_HIGHLIGHT to c(0x29CFE0FF),
            ThemeColorKey.BORDER_BOTTOM_FADE to c(0x0ACFE0FF),
            ThemeColorKey.GRID_LINE to c(0x0CCFE0FF),
            ThemeColorKey.NOTCH_TICK to c(0x47CFE0FF),
            ThemeColorKey.DIAL_IDLE_CENTER to c(0xF21B3266),
            ThemeColorKey.DIAL_IDLE_MID to c(0xFA0B193B),
            ThemeColorKey.DIAL_IDLE_EDGE to c(0xFF050C22)
        ),
        light = mapOf(
            ThemeColorKey.CANVAS to c(0xFFE0E7F5),
            ThemeColorKey.CANVAS_CENTER to c(0xFFF5F8FD),
            ThemeColorKey.SURFACE_TOP to c(0xF5FCFDFF),
            ThemeColorKey.SURFACE_BOTTOM to c(0xF0EFF3FB),
            ThemeColorKey.SURFACE_SOLID to c(0xF7FCFDFF),
            ThemeColorKey.ELEVATED to c(0xD9D3DDF0),
            ThemeColorKey.SECONDARY_BAR to c(0xE0E6ECF8),
            ThemeColorKey.DIALOG to c(0xF7FCFDFF),
            ThemeColorKey.TEXT_PRIMARY to c(0xFF0B1A3D),
            ThemeColorKey.TEXT_MUTED to c(0xFF3D4F78),
            ThemeColorKey.BORDER_SUBTLE to c(0x290B1A3D),
            ThemeColorKey.BORDER_TOP_HIGHLIGHT to c(0x240B1A3D),
            ThemeColorKey.BORDER_BOTTOM_FADE to c(0x380B1A3D),
            ThemeColorKey.GRID_LINE to c(0x090B1A3D),
            ThemeColorKey.NOTCH_TICK to c(0x400B1A3D),
            ThemeColorKey.DIAL_IDLE_CENTER to c(0xFFFCFDFF),
            ThemeColorKey.DIAL_IDLE_MID to c(0xFFEBF0FA),
            ThemeColorKey.DIAL_IDLE_EDGE to c(0xFFD6DFF1)
        )
    )

    /**
     * High contrast: opaque pure black (or white) surfaces, full-strength text and strong borders, in
     * Atkinson Hyperlegible Next (letterforms drawn to tell apart for low vision) with standard corners.
     */
    val HIGH_CONTRAST = ThemePack(
        id = "high-contrast",
        name = "High Contrast",
        author = "swonal",
        fontFamily = ThemeFontFamily.ATKINSON_HYPERLEGIBLE_NEXT,
        corners = ThemeCorners.STANDARD,
        dark = mapOf(
            ThemeColorKey.CANVAS to c(0xFF000000),
            ThemeColorKey.CANVAS_CENTER to c(0xFF000000),
            ThemeColorKey.SURFACE_TOP to c(0xFF0B0B0B),
            ThemeColorKey.SURFACE_BOTTOM to c(0xFF0B0B0B),
            ThemeColorKey.SURFACE_SOLID to c(0xFF0B0B0B),
            ThemeColorKey.ELEVATED to c(0xFF1C1C1C),
            ThemeColorKey.SECONDARY_BAR to c(0xFF121212),
            ThemeColorKey.DIALOG to c(0xFF060606),
            ThemeColorKey.TEXT_PRIMARY to c(0xFFFFFFFF),
            ThemeColorKey.TEXT_MUTED to c(0xFFD0D0D0),
            ThemeColorKey.BORDER_SUBTLE to c(0x73FFFFFF),
            ThemeColorKey.BORDER_TOP_HIGHLIGHT to c(0xA6FFFFFF),
            ThemeColorKey.BORDER_BOTTOM_FADE to c(0x59FFFFFF),
            ThemeColorKey.GRID_LINE to c(0x14FFFFFF),
            ThemeColorKey.NOTCH_TICK to c(0x99FFFFFF),
            ThemeColorKey.DIAL_IDLE_CENTER to c(0xFF1A1A1A),
            ThemeColorKey.DIAL_IDLE_MID to c(0xFF0B0B0B),
            ThemeColorKey.DIAL_IDLE_EDGE to c(0xFF000000)
        ),
        light = mapOf(
            ThemeColorKey.CANVAS to c(0xFFFFFFFF),
            ThemeColorKey.CANVAS_CENTER to c(0xFFFFFFFF),
            ThemeColorKey.SURFACE_TOP to c(0xFFFFFFFF),
            ThemeColorKey.SURFACE_BOTTOM to c(0xFFFFFFFF),
            ThemeColorKey.SURFACE_SOLID to c(0xFFFFFFFF),
            ThemeColorKey.ELEVATED to c(0xFFEBEBEB),
            ThemeColorKey.SECONDARY_BAR to c(0xFFF4F4F4),
            ThemeColorKey.DIALOG to c(0xFFFFFFFF),
            ThemeColorKey.TEXT_PRIMARY to c(0xFF000000),
            ThemeColorKey.TEXT_MUTED to c(0xFF333333),
            ThemeColorKey.BORDER_SUBTLE to c(0x8C000000),
            ThemeColorKey.BORDER_TOP_HIGHLIGHT to c(0xA6000000),
            ThemeColorKey.BORDER_BOTTOM_FADE to c(0x73000000),
            ThemeColorKey.GRID_LINE to c(0x12000000),
            ThemeColorKey.NOTCH_TICK to c(0x99000000),
            ThemeColorKey.DIAL_IDLE_CENTER to c(0xFFFFFFFF),
            ThemeColorKey.DIAL_IDLE_MID to c(0xFFF4F4F4),
            ThemeColorKey.DIAL_IDLE_EDGE to c(0xFFE4E4E4)
        )
    )

    /** Every built-in pack, in picker order (Classic first). */
    val BUILT_IN: List<ThemePack> = listOf(CLASSIC, GRAPHITE, MIDNIGHT, HIGH_CONTRAST)

    private val byId: Map<String, ThemePack> = BUILT_IN.associateBy { it.id }

    /** Ids a pack file may not use, so a file can never stand in for a built-in. */
    val BUILT_IN_IDS: Set<String> = byId.keys

    fun byIdOrNull(id: String?): ThemePack? = id?.let { byId[it.trim()] }

    /** The pack [id] names, or Classic when [id] is missing, blank or not a known pack. */
    fun byIdOrClassic(id: String?): ThemePack = byIdOrNull(id) ?: CLASSIC
}
