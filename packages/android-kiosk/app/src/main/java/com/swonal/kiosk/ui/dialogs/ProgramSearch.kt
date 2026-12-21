package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.db.LibraryProgram
import java.util.Locale

private val separator = Regex("[^\\p{L}\\p{N}]+")
private fun normalized(value: String) = separator.replace(value.lowercase(Locale.ROOT), " ").trim()

internal fun programInitialOf(title: String): String {
    val first = title.trimStart().firstOrNull()
    return if (first != null && first.isLetter()) first.uppercaseChar().toString() else "#"
}

/** Built once per library visit. No SQL or per-set scans while typing. */
internal class ProgramSearch(plans: List<LibraryProgram>, movements: Map<String, String>) {
    private class Entry(val plan: LibraryProgram, exercises: String?) {
        val title = normalized(plan.name)
        val tags = normalized(listOfNotNull(plan.level, plan.trainingType, plan.goals, plan.regions,
            plan.equipment, "${plan.weeks} weeks ${plan.weeks} wk ${plan.workoutsPerWeek} days",
            plan.description, exercises).joinToString(" "))
    }

    private val entries = plans.map { Entry(it, movements[it.id]) }

    fun find(query: String): List<LibraryProgram> {
        val text = normalized(query)
        if (text.isEmpty()) return entries.map { it.plan }
        val words = text.split(' ').distinct()
        val exact = mutableListOf<LibraryProgram>()
        val prefix = mutableListOf<LibraryProgram>()
        val title = mutableListOf<LibraryProgram>()
        val matches = mutableListOf<LibraryProgram>()
        for (entry in entries) {
            when {
                entry.title == text -> exact
                entry.title.startsWith(text) -> prefix
                words.all { it in entry.title } -> title
                words.all { it in entry.title || it in entry.tags } -> matches
                else -> continue
            }.add(entry.plan)
        }
        return exact + prefix + title + matches
    }
}

internal class ProgramCriteria(private val selected: Array<String>) {
    private val maxSeconds = selected[5].substringBefore(" ").toIntOrNull()?.times(60)
    private val excluded = when (selected[7]) {
        "No bar" -> "StraightBar"
        "No rope" -> "Rope"
        "No bench" -> "Bench"
        "No roller" -> "Roller"
        "No straps" -> "AnkleStraps"
        else -> null
    }

    fun matches(plan: LibraryProgram): Boolean =
        (selected[0].isEmpty() || selected[0] == plan.level) &&
            (selected[1].isEmpty() || selected[1] == "${plan.weeks} wk") &&
            (selected[2].isEmpty() || selected[2] == "${plan.workoutsPerWeek}/wk") &&
            (selected[3].isEmpty() || selected[3] == plan.trainingType) &&
            (selected[4].isEmpty() || selected[4] in plan.goals.orEmpty().split(",")) &&
            (maxSeconds == null || (plan.maxSeconds ?: Int.MAX_VALUE) <= maxSeconds) &&
            (selected[6].isEmpty() || plan.regions.orEmpty().split(",").any { it.equals(selected[6], true) }) &&
            (excluded == null || excluded !in plan.equipment.orEmpty().split(","))
}
