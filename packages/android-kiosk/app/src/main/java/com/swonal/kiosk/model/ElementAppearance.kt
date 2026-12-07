package com.swonal.kiosk.model

/** A minimized element keeps its chosen expanded size. Percentages are relative to the stock view. */
data class ElementAppearance(val percent: Int = 100, val minimized: Boolean = false) {
    init { require(percent in SIZES) }

    companion object {
        val SIZES = listOf(75, 90, 100, 125)
        val STOCK = ElementAppearance()
    }
}

/** Update a single element. Revealing it also opens minimized ancestors without changing their sizes. */
internal fun Map<String, ElementAppearance>.editElement(
    key: String, appearance: ElementAppearance, ancestors: List<String>
): Map<String, ElementAppearance> = toMutableMap().apply {
    if (!appearance.minimized) {
        for (ancestor in ancestors) {
            val old = get(ancestor) ?: continue
            if (old.minimized) put(ancestor, old.copy(minimized = false))
        }
    }
    val inheritedSize = ancestors.asReversed().firstNotNullOfOrNull { get(it)?.percent } ?: 100
    if (!appearance.minimized && appearance.percent == inheritedSize) remove(key) else put(key, appearance)
}
