package com.swonal.kiosk.audio

import com.swonal.kiosk.model.CoachScript
import com.swonal.kiosk.model.RestTimerPrefs
import com.swonal.kiosk.model.RoutineCues
import com.swonal.kiosk.model.RoutineStep
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/**
 * Every cue the lifters in [voices] can hear, each in their own voice, in the order to record them: the routine under
 * way, the active lifter's own routines, everyone else's own, and last each other's (two can take turns on one
 * routine). A routine with a coach's script ([CoachScript]) says that instead, with its lines for the days around
 * [today] (YYYY-MM-DD).
 */
internal fun cueLines(ui: KioskUiState, voices: Map<String, CueVoice>, today: String = IsoTime.todayLocalDate()): List<CueLine> {
    val exercises = ui.exercises.associateBy { it.id }
    fun lines(userId: String, steps: List<RoutineStep>): List<CueLine> {
        val voice = voices.getValue(userId)
        val restOn = (ui.restTimerPrefsByUser[userId] ?: RestTimerPrefs()).enabled
        val texts = if (CoachScript.has(steps)) CoachScript.texts(steps, today) else steps.indices.flatMap { idx ->
            RoutineCues.partsAt(steps, idx, restOn, exercises::get) { exercise, step -> ui.accessoryFor(exercise, step, userId) }
        }
        return texts.map { CueLine(voice, it) }
    }
    val active = ui.activeUser?.id
    val users = ui.users.map { it.id }.filter { it in voices }.sortedBy { it != active }
    val oneSide = Units.oneSideLookup(ui.exercises)
    val saved = ui.templates.filter { it.archivedAt == null }.map { it.userId to Units.flattenTemplateBlocks(it.blocks, oneSide) }
    return (
        users.flatMap { lines(it, ui.routineSteps) } +
            users.flatMap { user -> saved.filter { it.first == user }.flatMap { lines(user, it.second) } } +
            users.flatMap { user -> saved.filter { it.first != user }.flatMap { lines(user, it.second) } }
        ).distinct()
}

/** What the cues are made from; compared by value or identity, so an unrelated state change starts nothing. */
private class CueInputs(val ui: KioskUiState, settings: Int) {
    private val key = listOf(
        settings, IsoTime.todayLocalDate(), ui.activeUser?.id, ui.users.map { it.id }, ui.restTimerPrefsByUser.mapValues { it.value.enabled },
        ui.rememberedAccessories, ui.preferredAccessories,
        System.identityHashCode(ui.templates), System.identityHashCode(ui.exercises), System.identityHashCode(ui.routineSteps)
    )

    override fun equals(other: Any?) = other is CueInputs && other.key == key
    override fun hashCode() = key.hashCode()
}

/**
 * Keeps [clips] ready for every lifter who picked a voice, whoever is logged in: asks for the missing ones a moment
 * after routines, exercises or a voice change, and again every minute while more come in, less often while none do.
 *
 * @param settings changes when the voice or "Spoken Cues" does
 * @param voiceOf the voice to record for a lifter, or null when none is wanted
 */
fun CoroutineScope.prepareCueClips(
    states: Flow<KioskUiState>, settings: Flow<Int>, clips: CueClips,
    voiceOf: (String) -> CueVoice?, firstRetryMs: Long = FIRST_RETRY_MS, settleMs: Long = SETTLE_MS, server: () -> HttpUrl?
): Job = launch {
    combine(states, settings) { ui, change -> CueInputs(ui, change) }.distinctUntilChanged().collectLatest { inputs ->
        delay(settleMs)
        val voices = inputs.ui.users.mapNotNull { user -> voiceOf(user.id)?.let { user.id to it } }.toMap()
        if (voices.isEmpty()) return@collectLatest
        val lines = withContext(Dispatchers.Default) { cueLines(inputs.ui, voices) }
        var wait = firstRetryMs
        var before = Int.MAX_VALUE
        while (true) {
            val url = server()
            if (url == null) { // none set yet
                delay(firstRetryMs)
                continue
            }
            val missing = clips.fetch(url, lines)
            if (missing == 0) return@collectLatest
            wait = if (missing < before) firstRetryMs else (wait * 2).coerceAtMost(LAST_RETRY_MS)
            before = missing
            delay(wait)
        }
    }
}

private const val SETTLE_MS = 3_000L
private const val FIRST_RETRY_MS = 60_000L
private const val LAST_RETRY_MS = 15 * 60_000L
