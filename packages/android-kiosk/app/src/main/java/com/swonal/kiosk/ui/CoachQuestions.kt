package com.swonal.kiosk.ui

import com.swonal.kiosk.model.CheckIn
import com.swonal.kiosk.model.CoachQuestion
import com.swonal.kiosk.model.Effort
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.ui.views.CoachQuestionView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Asks [CoachQuestion]s in [view]: only with the weight off, and never while a set waits to be logged. Main thread only. */
internal class CoachQuestions(private val repo: SwonalRepository, private val view: CoachQuestionView) {
    private var sets: List<SetLog> = emptyList()

    fun observe(scope: CoroutineScope) {
        scope.launch {
            // Also when another workout is shown: one picked up again has its sets already
            combine(repo.setsLoggedFlow, repo.uiStateFlow.map { it.sessionState.activeSessionId }.distinctUntilChanged()) { _, id -> id }.collectLatest { session ->
                sets = try {
                    session?.let { id -> withContext(Dispatchers.IO) { repo.localDb.getSessionWithLogs(id) } }?.setLogs.orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                render()
            }
        }
        scope.launch { repo.uiStateFlow.collect { render() } }
        scope.launch { repo.setRepCountFlow.collect { render() } }
    }

    private var weightSeen = false

    /** Called on every telemetry frame. */
    fun onWeight(engaged: Boolean) {
        if (engaged == weightSeen) return
        weightSeen = engaged
        render()
    }

    private fun render() {
        if (!view.placed) return
        when (val q = question()) {
            null -> view.clear()
            is CoachQuestion.Felt -> {
                val name = repo.uiStateFlow.value.exercises.firstOrNull { it.id == q.set.exerciseId }?.name
                view.show(
                    q.key, if (name == null) "How hard was it?" else "How hard was it? $name",
                    Effort.CHOICES.map { (rpe, word) -> "$rpe\n$word" to { ifStillAsked(q) { repo.rateSet(q.set.id, rpe); done(q.set.id) } } },
                    onSkip = { done(q.set.id) }
                )
            }
            is CoachQuestion.Before -> view.show(
                q.key, q.ask.ask,
                q.ask.answers.map { (value, word) ->
                    word to {
                        ifStillAsked(q) {
                            val now = (checkIns[q.sessionId] ?: CheckIn()).with(q.ask, value)
                            checkIns[q.sessionId] = now
                            repo.saveCheckIn(q.sessionId, now)
                            render()
                        }
                    }
                },
                onSkip = { done(q.sessionId) }
            )
        }
    }

    /** An answer counts only for the question as it stands: not once another lifter is up, or the weight is on. */
    private fun ifStillAsked(q: CoachQuestion, answer: () -> Unit) = if (question()?.key == q.key) answer() else render()

    private fun question(): CoachQuestion? {
        val ui = repo.uiStateFlow.value
        if (ui.authRequired || ui.authChecking || repo.isWeightCurrentlyEngaged() || repo.setRepCountFlow.value > 0) return null
        val session = ui.sessionState.activeSessionId
        return CoachQuestion.next(
            session, ui.sessionState.activeUserId, sets, ui.routineSteps, ui.currentStepIdx, ui.activeExercise?.id, checkIns[session] ?: CheckIn(), skipped
        )
    }

    private fun done(id: String) {
        skipped += id
        render()
    }

    private companion object {
        /** Kept for the process, so a redrawn activity (a theme change) doesn't ask again. */
        val skipped = HashSet<String>()
        val checkIns = HashMap<String, CheckIn>()
    }
}
