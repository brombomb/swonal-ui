package com.swonal.kiosk.theme

import android.content.Context
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import com.swonal.kiosk.R

/**
 * The kiosk's bundled typefaces, cached (API 23 compatible: static TTF weights, not variable fonts).
 *
 * - `sans*`: UI text. The theme pack's [ThemeFontFamily] the screens show ([ThemeStyleGate]: the
 *   active lifter's, once the weight is confirmed off) supplies each [FontRole] (Inter for Classic),
 *   read through [activeFamily] when called, so a view built after a change gets the new font. Views
 *   already on screen are re-set by their owner (the main screen re-runs its typography when the
 *   family changes; dialogs rebuild when they reopen).
 * - `inter*`: always Inter, whatever the pack. Only for the safety spine (the load dial's labels and
 *   the WEIGHT OFF buttons) and unthemed surfaces like the stock-app overlay.
 * - `mono*`: JetBrains Mono, the same in every pack, where a screen already sets numbers in it (the
 *   dial's weight, the cable bars, timers, set tables). Numbers a screen has always set in Inter
 *   (the PR pop-up's weight, a chart caption, a summary tile) are UI text like the words around
 *   them and use `sans*`: a pack changes their font, never their size, and Classic stays Inter.
 */
object SwonalFonts {
    /** Which family `sans*` uses. The app points this at [ThemeStyleGate.shown] at startup. */
    @Volatile var activeFamily: () -> ThemeFontFamily = { ThemeFontFamily.DEFAULT }

    private val faces = HashMap<String, Typeface>()

    // UI text, following the active theme pack.
    fun sansRegular(context: Context): Typeface = sans(context, activeFamily(), FontRole.REGULAR)
    fun sansSemiBold(context: Context): Typeface = sans(context, activeFamily(), FontRole.SEMIBOLD)
    fun sansBold(context: Context): Typeface = sans(context, activeFamily(), FontRole.BOLD)
    fun sansExtraBold(context: Context): Typeface = sans(context, activeFamily(), FontRole.EXTRABOLD)
    fun sansBlack(context: Context): Typeface = sans(context, activeFamily(), FontRole.BLACK)

    /**
     * [family]'s face for [role] (the nearest weight it bundles). If a pack family's file fails to
     * load, the same role in Inter, so the text keeps the weight and metrics it was laid out for.
     */
    fun sans(context: Context, family: ThemeFontFamily, role: FontRole): Typeface {
        val system = if (role.weight >= 600) Typeface.DEFAULT_BOLD else Typeface.SANS_SERIF
        val inter = { load(context, ThemeFontFamily.INTER.resourceFor(role)) ?: system }
        if (family == ThemeFontFamily.INTER) return inter()
        return load(context, family.resourceFor(role)) ?: inter()
    }

    // Built-in Inter, never the pack's font: the safety spine.
    fun interRegular(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.REGULAR)
    fun interSemiBold(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.SEMIBOLD)
    fun interBold(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.BOLD)
    fun interExtraBold(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.EXTRABOLD)
    fun interBlack(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.BLACK)

    // JetBrains Mono, in every pack.
    fun monoMedium(context: Context): Typeface = load(context, "jetbrains_mono_500") ?: Typeface.MONOSPACE
    fun monoBold(context: Context): Typeface = load(context, "jetbrains_mono_700") ?: Typeface.MONOSPACE
    fun monoExtraBold(context: Context): Typeface = load(context, "jetbrains_mono_800") ?: Typeface.MONOSPACE

    /** The bundled font [resourceName], cached, or null if it can't be loaded. */
    private fun load(context: Context, resourceName: String): Typeface? {
        synchronized(faces) { faces[resourceName]?.let { return it } }
        val resId = FontResources.idOf(resourceName) ?: return null
        val face = runCatching { ResourcesCompat.getFont(context, resId) }.getOrNull() ?: return null
        synchronized(faces) { faces[resourceName] = face }
        return face
    }
}

/** Every bundled font's `R.font` id by resource name: the names [ThemeFontFamily.files] and [SwonalFonts] use. */
object FontResources {
    private val ids: Map<String, Int> = mapOf(
        "inter_400" to R.font.inter_400,
        "inter_600" to R.font.inter_600,
        "inter_700" to R.font.inter_700,
        "inter_800" to R.font.inter_800,
        "inter_900" to R.font.inter_900,
        "atkinson_hyperlegible_next_400" to R.font.atkinson_hyperlegible_next_400,
        "atkinson_hyperlegible_next_600" to R.font.atkinson_hyperlegible_next_600,
        "atkinson_hyperlegible_next_700" to R.font.atkinson_hyperlegible_next_700,
        "atkinson_hyperlegible_next_800" to R.font.atkinson_hyperlegible_next_800,
        "barlow_400" to R.font.barlow_400,
        "barlow_600" to R.font.barlow_600,
        "barlow_700" to R.font.barlow_700,
        "barlow_800" to R.font.barlow_800,
        "barlow_900" to R.font.barlow_900,
        "jetbrains_mono_500" to R.font.jetbrains_mono_500,
        "jetbrains_mono_700" to R.font.jetbrains_mono_700,
        "jetbrains_mono_800" to R.font.jetbrains_mono_800
    )

    val names: Set<String> get() = ids.keys

    fun idOf(resourceName: String): Int? = ids[resourceName]
}
