package com.swonal.kiosk.theme

/**
 * The weights the kiosk's UI text uses. A theme pack's [ThemeFontFamily] supplies each one; numbers
 * (weights, reps, timers) are JetBrains Mono in every pack and have no role here.
 */
enum class FontRole(val weight: Int) {
    REGULAR(400),
    SEMIBOLD(600),
    BOLD(700),
    EXTRABOLD(800),
    BLACK(900)
}

/**
 * The UI font families a theme pack may pick, by its `typography.family` id. Every one is bundled in
 * the APK as static TTF weights (API 23 has no variable fonts), under the SIL Open Font License; a
 * pack can only name one, never ship or download a font. [files] maps each bundled weight to its
 * `res/font` resource name.
 *
 * A family without a role's exact weight uses its nearest weight, the heavier one on a tie. That
 * rule alone wouldn't keep bold at bold (400/600/900 gives 600 for 700), but every family here has a
 * 700, and ThemeFontsTest checks that no bold role resolves lighter than bold (the contrast check
 * counts bold accent text as large text).
 * Every family here is no wider than Inter at the weight each role uses, so labels sized for Inter
 * still fit.
 */
enum class ThemeFontFamily(val id: String, val displayName: String, val files: Map<Int, String>) {
    /** Today's UI font, and the default. */
    INTER(
        "inter",
        "Inter",
        mapOf(400 to "inter_400", 600 to "inter_600", 700 to "inter_700", 800 to "inter_800", 900 to "inter_900")
    ),

    /** Atkinson Hyperlegible Next (Braille Institute): letterforms drawn to tell apart for low vision. No 900. */
    ATKINSON_HYPERLEGIBLE_NEXT(
        "atkinson-hyperlegible-next",
        "Atkinson Hyperlegible",
        mapOf(
            400 to "atkinson_hyperlegible_next_400",
            600 to "atkinson_hyperlegible_next_600",
            700 to "atkinson_hyperlegible_next_700",
            800 to "atkinson_hyperlegible_next_800"
        )
    ),

    /** Barlow: a slightly rounded grotesk after California highway signs; narrower than Inter. */
    BARLOW(
        "barlow",
        "Barlow",
        mapOf(400 to "barlow_400", 600 to "barlow_600", 700 to "barlow_700", 800 to "barlow_800", 900 to "barlow_900")
    );

    /** The bundled weight [role] uses: exact if there is one, else the nearest (heavier on a tie). */
    fun weightFor(role: FontRole): Int = nearestWeight(files.keys, role.weight)

    private val resourceByRole: Map<FontRole, String> by lazy { FontRole.values().associateWith { files.getValue(weightFor(it)) } }

    /** The `res/font` resource name for [role]. */
    fun resourceFor(role: FontRole): String = resourceByRole.getValue(role)

    companion object {
        val DEFAULT = INTER

        private val byId = values().associateBy { it.id }

        /** The family with exactly this id (ids are lowercase), or null for any other value. */
        fun fromId(id: String): ThemeFontFamily? = byId[id]

        /** Of [available] weights, the one nearest [target], the heavier on a tie. */
        fun nearestWeight(available: Set<Int>, target: Int): Int =
            available.minWithOrNull(compareBy<Int>({ kotlin.math.abs(it - target) }, { -it }))
                ?: error("no weights")
    }
}

/**
 * A theme pack's corner style (`shape.corners`): how the palette's drawables scale their corner radii.
 * [STANDARD] is today's radii exactly. Sharp keeps a small rounding so controls still read as
 * controls; Round never grows a corner past [ROUND_MAX_DP] (and never shrinks one that already is,
 * like a capsule's), and Android draws any radius over half a view's shorter side as exactly half,
 * so a round button becomes a capsule at most, never a blob.
 */
enum class ThemeCorners(val id: String, val displayName: String) {
    SHARP("sharp", "Sharp corners"),
    STANDARD("standard", "Standard corners"),
    ROUND("round", "Round corners");

    /** The radius, in dp, to draw for a design radius of [baseDp]. */
    fun radiusDp(baseDp: Float): Float = when (this) {
        STANDARD -> baseDp
        SHARP -> maxOf(baseDp * SHARP_FACTOR, minOf(baseDp, SHARP_MIN_DP))
        ROUND -> if (baseDp >= ROUND_MAX_DP) baseDp else minOf(baseDp * ROUND_FACTOR, ROUND_MAX_DP)
    }

    companion object {
        val DEFAULT = STANDARD

        const val SHARP_FACTOR = 0.35f
        const val SHARP_MIN_DP = 2f
        const val ROUND_FACTOR = 1.5f
        const val ROUND_MAX_DP = 28f

        private val byId = values().associateBy { it.id }

        /** The style with exactly this id (ids are lowercase), or null for any other value. */
        fun fromId(id: String): ThemeCorners? = byId[id]
    }
}
