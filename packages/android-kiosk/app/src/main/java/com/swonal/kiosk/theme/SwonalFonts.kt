package com.swonal.kiosk.theme

import android.content.Context
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import com.swonal.kiosk.R

/**
 * The kiosk's bundled typefaces, cached (API 23 compatible: static TTF weights, not variable fonts).
 *
 * - `sans*`: UI text. The active theme pack's [ThemeFontFamily] supplies each [FontRole] (Inter for
 *   Classic), read through [activeFamily] when called, so a view built after a pack change gets the
 *   new font. Views already on screen are re-set by their owner (the main screen re-runs its
 *   typography when the family changes; dialogs rebuild when they reopen).
 * - `inter*`: always Inter, whatever the pack. Only for the safety spine (the load dial's labels and
 *   the WEIGHT OFF buttons) and unthemed surfaces like the stock-app overlay.
 * - `mono*`: JetBrains Mono for numbers (weights, reps, timers), the same in every pack.
 */
object SwonalFonts {
    /** Which family `sans*` uses. The app points this at the active lifter's theme pack at startup. */
    @Volatile var activeFamily: () -> ThemeFontFamily = { ThemeFontFamily.DEFAULT }

    private val faces = HashMap<String, Typeface>()

    // UI text, following the active theme pack.
    fun sansRegular(context: Context): Typeface = sans(context, activeFamily(), FontRole.REGULAR)
    fun sansSemiBold(context: Context): Typeface = sans(context, activeFamily(), FontRole.SEMIBOLD)
    fun sansBold(context: Context): Typeface = sans(context, activeFamily(), FontRole.BOLD)
    fun sansExtraBold(context: Context): Typeface = sans(context, activeFamily(), FontRole.EXTRABOLD)
    fun sansBlack(context: Context): Typeface = sans(context, activeFamily(), FontRole.BLACK)

    /** [family]'s face for [role] (the nearest weight it bundles). */
    fun sans(context: Context, family: ThemeFontFamily, role: FontRole): Typeface =
        load(context, family.resourceFor(role), if (role.weight >= 600) Typeface.DEFAULT_BOLD else Typeface.SANS_SERIF)

    // Built-in Inter, never the pack's font: the safety spine.
    fun interRegular(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.REGULAR)
    fun interSemiBold(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.SEMIBOLD)
    fun interBold(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.BOLD)
    fun interExtraBold(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.EXTRABOLD)
    fun interBlack(context: Context): Typeface = sans(context, ThemeFontFamily.INTER, FontRole.BLACK)

    // Numbers, in every pack.
    fun monoMedium(context: Context): Typeface = load(context, "jetbrains_mono_500", Typeface.MONOSPACE)
    fun monoBold(context: Context): Typeface = load(context, "jetbrains_mono_700", Typeface.MONOSPACE)
    fun monoExtraBold(context: Context): Typeface = load(context, "jetbrains_mono_800", Typeface.MONOSPACE)

    private fun load(context: Context, resourceName: String, fallback: Typeface): Typeface {
        synchronized(faces) { faces[resourceName]?.let { return it } }
        val resId = FontResources.idOf(resourceName) ?: return fallback
        val face = runCatching { ResourcesCompat.getFont(context, resId) }.getOrNull() ?: return fallback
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
