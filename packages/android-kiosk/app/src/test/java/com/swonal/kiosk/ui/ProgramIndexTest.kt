package com.swonal.kiosk.ui

import com.swonal.kiosk.db.LibraryProgram
import com.swonal.kiosk.ui.dialogs.ProgramCriteria
import com.swonal.kiosk.ui.dialogs.ProgramSearch
import com.swonal.kiosk.ui.dialogs.programInitialOf
import com.swonal.kiosk.ui.dialogs.programsByGoal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ProgramIndexTest {
    @Test
    fun indexGroupsTitlesWithoutDependingOnCaseOrLeadingSpaces() {
        val names = listOf("12 Weeks to Jacked", "  built for the Mound", "Balance", "Élan", "!Go", " ")
        val groups = names.groupBy(::programInitialOf)
        assertEquals(listOf(names[0], names[4], names[5]), groups["#"])
        assertEquals(names.slice(1..2), groups["B"])
        assertEquals(listOf("Élan"), groups["É"])
    }

    private val example = LibraryProgram("sample", "Power", "Beginner", "", 4, 3, 12, null,
        "Strength", "Build Muscle,Improve Fitness", 1800, "Handles,Rope", "UPPER BODY,CORE")

    @Test
    fun largeLibrarySearchPrioritizesTitlesAndMatchesMovementsAndGoalsAcrossFields() {
        val plans = List(1500) { example.copy(id = it.toString(), name = "Power Build $it") } + example
        val search = ProgramSearch(plans, mapOf("1208" to "Single-Arm Deadlift"))
        assertEquals(1501, search.find("").size)
        assertEquals(example, search.find("power").first())
        assertEquals("1208", search.find("deadlift BEGINNER single arm muscle").single().id)
        assertEquals(0, search.find("deadlift advanced").size)
        assertEquals("1208", search.find("build 1208").single().id)
    }

    @Test
    fun filtersCombineAndRejectMissingDurationsAndExcludedEquipment() {
        val criteria = ProgramCriteria(arrayOf("Beginner", "4 wk", "3/wk", "Strength", "Improve Fitness",
            "30 min", "Core", "No bar"))
        val plans = listOf(example, example.copy(maxSeconds = null), example.copy(maxSeconds = 1801),
            example.copy(equipment = "Handles,StraightBar"), example.copy(regions = "LOWER BODY"),
            example.copy(workoutsPerWeek = 2), example.copy(weeks = 14), example.copy(level = "Advanced"))
        assertEquals(listOf(example), plans.filter(criteria::matches))
        assertEquals(plans, plans.filter(ProgramCriteria(Array(8) { "" })::matches))
    }

    @Test
    fun goalsIncludeEveryMatchingProgramOnceAndKeepCatalogOrder() {
        val plans = listOf(example.copy(id = "1", goals = "Get Lean"), example,
            example.copy(id = "3", goals = "Build Muscle, Build Muscle"), example.copy(id = "4", goals = null),
            example.copy(id = "5", goals = "Mobility"))
        val groups = programsByGoal(plans)
        assertEquals(listOf("Build Muscle", "Improve Fitness", "Get Lean", "Mobility", "Other programs"), groups.keys.toList())
        assertEquals(listOf(example, plans[2]), groups["Build Muscle"])
        assertEquals(listOf(example), groups["Improve Fitness"])
        assertEquals(plans.toSet(), groups.values.flatten().toSet())
    }

    @Test
    fun goalRowsReflectCurrentFiltersAndIncludeMatchesBeyondTheFirstPage() {
        val plans = List(1500) { example.copy(id = it.toString(), goals = if (it % 2 == 0) "Get Lean" else "Build Muscle") }
        val groups = programsByGoal(plans.drop(500))
        assertEquals(500, groups.getValue("Get Lean").size)
        assertEquals("1499", groups.getValue("Build Muscle").last().id)
        assertEquals(emptySet<String>(), programsByGoal(emptyList()).keys)
    }
}
