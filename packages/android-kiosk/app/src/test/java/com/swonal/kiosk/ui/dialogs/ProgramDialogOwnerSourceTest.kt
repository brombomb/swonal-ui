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

    @Test
    fun `deleting a program asks first and runs behind the shared write guard`() {
        val controls = source.substringAfter("private fun LinearLayout.runControls(").substringBefore("private fun renderPrograms()")
        val change = controls.substringAfter("fun change(").substringBefore("val options")
        assertTrue(change.substringBefore("pending=true").contains("repo.isWeightCurrentlyEngaged()) return"))
        assertTrue(change.contains("r.canEditProgramForActiveLifter(plan.userId)"))
        assertTrue(change.contains("deleteProgram(fields, allowed)"))
        val confirm = controls.substringAfter("val confirmDelete=")
        assertTrue(confirm.contains("R.string.program_delete_confirm) to {change(\"delete\")}"))
        assertTrue(controls.split("change(\"delete\")").size == 2, "only the confirm button deletes")
        assertTrue(confirm.indexOf("addView(confirmDelete)") < confirm.indexOf("if(!active) return"), "any run can be deleted")
    }

    @Test
    fun `only the next unfinished active day offers the validated preview`() {
        val day = source.substringAfter("private fun renderProgramDay(").substringBefore("private fun programCard(")
        assertTrue(day.contains("done == null && index == focus.completed && template != null && focus.state.status == \"active\""))
        assertTrue(day.contains("host.programRow(startNextButton(focus, template))"))
        assertTrue(source.substringAfter("private fun startNextButton(").substringBefore("private fun startCurrentProgramWorkout(")
            .contains("startCurrentProgramWorkout(plan, next.id)"))
    }

    @Test
    fun `late exercise records refresh in place for the displayed profile after telemetry recovers`() {
        val browser = File("src/main/java/com/swonal/kiosk/ui/views/ExerciseBrowser.kt").readText()
        val refresh = browser.substringAfter("fun refreshRecords(").substringBefore("private fun setupFor(")
        assertTrue(refresh.contains("state.activeUser?.id != profileId"))
        assertTrue(refresh.contains("records = state.profilePrs"))
        assertTrue(refresh.contains("setupLabel?.text = setupFor(it)") && !refresh.contains("render("))
        assertTrue(source.contains("refreshExerciseRecords()\n                        delay(250L)"))
        val helper = source.substringAfter("private fun refreshExerciseRecords()", "")
            .substringBefore("private fun ")
        val guardedRefresh = """
            if (isResumed && !state.authChecking && !state.authRequired && repo.workoutScreenMayChange()) {
                browser.refreshRecords(state)
            }
        """.trimIndent()
        assertTrue(helper.filterNot(Char::isWhitespace).contains(guardedRefresh.filterNot(Char::isWhitespace)),
            "Refresh records only inside the positive telemetry and authorization guard")
    }

    @Test
    fun `queue changes refresh home but dismiss only profile pages and preserve drafts`() {
        val collector = source.substringAfter("launch { repo.uiStateFlow.collect").substringBefore("launch { repo.localDaemon.connected")
        assertTrue(collector.contains("(selectedTab <= -2 && it.sessionState.queuedWorkout != null)"))
        assertTrue(collector.contains("selectedTab == -1 && (homePartnerMode"))
        assertTrue(collector.contains("homeQueued != (it.sessionState.queuedWorkout != null)"))
        assertTrue(collector.contains("it.authRequired || it.safetyEvent != null"))
        assertTrue(source.contains("live.sessionState.queuedWorkout != null"))
    }

    @Test
    fun `both home partner actions only start work in and recheck at tap`() {
        val home = source.substringAfter("private fun renderHome()").substringBefore("private fun loadHomeProgram")
        assertTrue(home.contains("canStartWorkIn = ui.users.size > 1 && !homePartnerMode"))
        assertTrue(home.contains("if (canStartWorkIn) header.addView"))
        assertTrue(home.contains("if (canStartWorkIn) rowOf"))
        assertTrue(home.substringBefore("target.performClick()").contains(
            "id == R.id.btnPartnerMode && repo.uiStateFlow.value.sessionState.partnerModeEnabled) return"))
    }

    @Test
    fun `wake picker waits for both motor warnings and retries on clearance`() {
        val host = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        val wake = host.substringAfter("private fun motorWarningVisible()").substringBefore("private fun showHome(")
        assertTrue(wake.contains("motorUnreachableFlow.value"))
        assertTrue(wake.contains("bootMotorNoticeBanner.visibility == View.VISIBLE"))
        assertTrue(wake.contains("if (library.isWakePicker)"))
        assertTrue(wake.substringAfter("private fun showPendingProfiles()").substringBefore("val fm =")
            .contains("if (motorWarningVisible()) return"))
        assertTrue(host.contains("if (unreachable) deferWakePickerForMotorWarning() else showPendingProfiles()"))
        assertTrue(host.substringAfter("app.prefs.bootMotorNoticeDismissed = true").trimStart().startsWith("onBootMotorNoticeChanged()"))
        assertTrue(host.substringAfter("private fun onBootMotorNoticeChanged()").substringBefore("}").contains("showPendingProfiles()"))
        assertTrue(source.contains("if (isWakePicker) (activity as? MainActivity)?.deferWakePickerForMotorWarning()"))
    }

    @Test
    fun `search leaves the safety bar above the library and refused exercise picks keep the browser open`() {
        val layout = source.substringAfter("override fun onCreateView(").substringBefore("override fun onSaveInstanceState(")
        assertTrue(layout.contains("safetyBar.addView(makePillButton(\"WEIGHT OFF\")"))
        assertTrue(layout.substringAfter("addView(safetyBar,").substringBefore("setMargins").contains("Gravity.TOP"))
        assertTrue(source.contains("if (repo.selectFreeExercise(exercise, expectedUserId = owner)) dismiss()"))
    }
}
