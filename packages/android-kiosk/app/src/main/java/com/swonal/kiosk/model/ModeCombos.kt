package com.swonal.kiosk.model

import java.util.Locale

/**
 * The one place that reads and writes combined mode strings: a weight mode (Standard, Eccentric,
 * Chains, Smart Flex) with an assist (Spotter or Burnout) travels as one lowercase mode string,
 * weight part first, joined by '+' ("chains+burnout"). Standard with an assist is written as the
 * assist alone ("spotter"), as before. Experimental modes never combine.
 *
 * Input is case-insensitive and is not trimmed (except by [label]). Any string other than one of
 * [COMPOSITE_MODES] or a single Spotter or Burnout (another weight mode, an experimental mode, or
 * anything unknown) is its own weight part, lowercased, with no assist, so it behaves exactly as
 * it did before combined modes.
 */
object ModeCombos {
    const val STANDARD = "standard"

    /** The weight modes, Standard first. */
    val WEIGHT_MODES: List<String> = listOf(STANDARD, "eccentric", "chains", "smart_flex")

    /** The assists. */
    val ASSISTS: List<String> = listOf("spotter", "burnout")

    private const val SEPARATOR = "+"

    /** Every combined mode: each non-Standard weight mode with each assist ("eccentric+spotter" first). */
    val COMPOSITE_MODES: List<String> =
        WEIGHT_MODES.filter { it != STANDARD }.flatMap { weight -> ASSISTS.map { weight + SEPARATOR + it } }

    /** Weight and assist part of every mode that has an assist: [COMPOSITE_MODES] and the single assists. */
    private val PARTS: Map<String, Pair<String, String>> =
        COMPOSITE_MODES.associateWith { it.substringBefore(SEPARATOR) to it.substringAfter(SEPARATOR) } +
            ASSISTS.associateWith { STANDARD to it }

    /** The weight part of [mode]: "chains" for "chains+burnout", "standard" for "spotter", else [mode] lowercased. */
    fun weightPart(mode: String): String {
        val norm = mode.lowercase(Locale.US)
        return PARTS[norm]?.first ?: norm
    }

    /** The assist part of [mode]: "burnout" for "chains+burnout" or "burnout", else null. */
    fun assistPart(mode: String): String? = PARTS[mode.lowercase(Locale.US)]?.second

    /** True for one of [COMPOSITE_MODES] (a single "spotter" or "burnout" is not). */
    fun isComposite(mode: String): Boolean = mode.lowercase(Locale.US) in COMPOSITE_MODES

    /**
     * The mode string for [weight] with [assist], lowercase: [weight] alone when [assist] is null,
     * the assist alone for Standard ("spotter"), else "weight+assist".
     *
     * @throws IllegalArgumentException when [assist] is not one of [ASSISTS], or is given with a
     *   [weight] that is not one of [WEIGHT_MODES] (an experimental mode never takes an assist)
     */
    fun compose(weight: String, assist: String?): String {
        val w = weight.lowercase(Locale.US)
        if (assist == null) return w
        val a = assist.lowercase(Locale.US)
        require(a in ASSISTS) { "Unknown assist: $assist" }
        require(w in WEIGHT_MODES) { "$weight can't take an assist" }
        return if (w == STANDARD) a else w + SEPARATOR + a
    }

    /**
     * Display name of [mode]: "Chains + Burnout" for a combined mode; otherwise each word of the
     * (trimmed) mode capitalized ("Smart Flex", "Spotter"), so an unknown mode keeps its own words.
     */
    fun label(mode: String): String {
        val trimmed = mode.trim()
        val parts = PARTS[trimmed.lowercase(Locale.US)]
        return if (parts != null && parts.first != STANDARD) {
            words(parts.first) + " " + SEPARATOR + " " + words(parts.second)
        } else {
            words(trimmed).ifEmpty { mode }
        }
    }

    private fun words(mode: String): String =
        mode.split('_', ' ').filter { it.isNotEmpty() }.joinToString(" ") { word ->
            word.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }
        }
}
