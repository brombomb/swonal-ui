package com.swonal.kiosk.ui.dialogs

import java.io.File
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** JVM source guard for the dialog lifecycle wiring; Android views aren't available to these tests. */
class ProgramDialogOwnerSourceTest {
    private val source = File("src/main/java/com/swonal/kiosk/ui/dialogs/WorkoutLibraryDialog.kt").readText()

    @Test
    fun `open programs are rebuilt when repository identity or lock changes`() {
        val observer = source.substringAfter("override fun onViewCreated(").substringBefore("override fun onDestroyView()")
        assertTrue(observer.contains("repo.uiStateFlow.collect"))
        assertTrue(observer.contains("refreshProgramOwner()"))
        val refresh = source.substringAfter("private fun refreshProgramOwner()").substringBefore("private fun canRecover(")
        assertTrue(refresh.contains("renderedProgramUserId != state.activeUser?.id"))
        assertTrue(refresh.contains("renderedProgramLocked != state.authRequired"))
        assertTrue(refresh.contains("selectedTab != 2"))
        assertTrue(refresh.contains("repo.isWeightCurrentlyEngaged()"))
        assertTrue(refresh.contains("renderContent()"))
        val programs = source.substringAfter("private fun renderPrograms()").substringBefore("private fun renderProgramDay(")
        assertTrue(programs.contains("renderedProgramUserId = state.activeUser?.id"))
        assertTrue(programs.contains("renderedProgramLocked = state.authRequired"))
        assertTrue(programs.contains("Unlock to view programs"))
        assertTrue(programs.contains("host.parent == contentContainer"))
        assertTrue(programs.contains("r.uiStateFlow.value.activeUser?.id == user.id"))
    }

    @Test
    fun `catalog navigation remains available while the captured lifter becomes stale`() {
        val catalog = source.substringAfter("private fun loadLibrary(").substringBefore("private fun showLibrary(")
        val back = catalog.substringAfter("makePillButton(\"My Programs\")").substringBefore("val loading")
        assertTrue(back.contains("host.isAttachedToWindow"))
        assertTrue(back.contains("renderContent()"))
        assertTrue(!back.contains("if (ready())"))
        assertTrue(catalog.contains("ready() && loading.parent == host"))
    }
}
