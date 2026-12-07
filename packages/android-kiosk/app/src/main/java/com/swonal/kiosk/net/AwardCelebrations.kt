package com.swonal.kiosk.net

import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.AwardsGate
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.achievements.SetAwards
import com.swonal.kiosk.db.achievements.awardsEarnedBySet
import com.swonal.kiosk.model.User
import com.swonal.kiosk.ui.history.PrCelebration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.TimeZone

/**
 * Celebrates the awards a set earned, right after it is logged on the kiosk or from the companion.
 *
 * Logging never waits for the check: the kiosk starts it ([afterSetLogged]) once `logSetMutex` is
 * released, and it reads ([awardsEarnedBySet]) on [Dispatchers.IO]. The set's own PR or first-time
 * celebration is not waited for either: it is emitted at once, keyed by the set's id ([emitForSet]).
 * The award then arrives with the same key: an award line on the PR card still playing, or the award
 * card ([PrCelebration.withAwards], [PrCelebration.updateAction]).
 *
 * [AWARD_CHECK_BUDGET_MS] bounds how long the celebration waits for the read. Past it the read is
 * cancelled, but SQL already running finishes under the database lock (only its fold is skipped), as
 * any read's would: a set logged at that moment waits for that SQL, not for the budget.
 *
 * Nothing is shown for the award (the workout's summary still lists it) when:
 *  - awards are off ([AwardsGate]) when the set is logged or when the result arrives;
 *  - the read takes longer than the budget, fails, or reports another lifter or workout;
 *  - a newer set was logged since ([emitForSet] marks each one); a newer set's check also cancels
 *    this one, while an older set's never cancels a newer one's;
 *  - the set's workout is no longer the active one, or the kiosk is locked ([canShow]). Checked
 *    before the read too: a routine's last set finishes its workout before the check starts, and
 *    then nothing is read.
 * No sound is added: the set's own cue has played already (design D7).
 */
internal class AwardCelebrations(
    private val scope: CoroutineScope,
    /** Whether awards show at all; read when a set is logged and again before anything is shown. */
    val enabled: () -> Boolean,
    private val readAwards: suspend (setId: String, nowMs: Long, tz: TimeZone) -> SetAwards?,
    /** Whether a celebration for a set of workout `sessionId` may still show now. Must not block. */
    private val canShow: (sessionId: String) -> Boolean,
    /** Shows a celebration. Must not block or suspend: it runs under [lock]. */
    private val emit: (PrCelebration.Event) -> Unit,
    private val awardTitle: (award: EarnedAward, unit: String) -> String = AwardText::title
) {

    /** A logged set whose awards are to be checked, as captured when it was logged. */
    data class SetToCheck(
        val setId: String,
        val sessionId: String,
        val lifterId: String,
        /** The lifter's weight unit: award titles show in it. */
        val unit: String,
        /** Set only in partner mode, as on the PR card ([celebratedLifterName]). */
        val lifterName: String?,
        val accentHex: String?,
        /** What was shown for the set when it was logged (keyed by [setId]), or null for nothing. */
        val prEvent: PrCelebration.Event?
    ) {
        companion object {
            fun of(ui: KioskUiState, lifter: User, sessionId: String, setId: String, prEvent: PrCelebration.Event?) =
                SetToCheck(setId, sessionId, lifter.id, lifter.weightUnit, celebratedLifterName(ui, lifter), lifter.accentColor, prEvent)
        }
    }

    /** How a check ended (for tests: nothing reads it otherwise). */
    enum class Outcome {
        /** Awards were off when the set was logged: nothing was read. */
        GATE_OFF,
        /**
         * The set earned nothing, or the read found no such set, failed (it logs that itself) or
         * reported another lifter or workout.
         */
        NONE,
        /** The award line or card was emitted. */
        SHOWN,
        /**
         * Not shown: a newer set was logged (before the check started or before its result), the
         * workout changed, the kiosk locked or awards were turned off.
         */
        DROPPED,
        /** The read took longer than the budget and was cancelled. */
        OVER_BUDGET,
        /** The read or the mapping threw: logged, nothing shown. */
        FAILED
    }

    /**
     * Orders a set's celebration against an older set's award: [emitForSet] marks and emits under it,
     * and an award's last staleness check and its emit run under it too. Held only for those
     * non-blocking steps and to swap [job].
     */
    private val lock = Any()

    /** The running check, if any. Guarded by [lock]. */
    private var job: Job? = null

    /** The set logged last ([emitForSet]): a check for any other set shows nothing. Guarded by [lock]. */
    private var newestSetId: String? = null

    /** Unit tests only: the read's time budget instead of [AWARD_CHECK_BUDGET_MS]. */
    @Volatile
    internal var awardCheckBudgetMsForTest: Long? = null

    /** Unit tests only: runs when a check ends (not when a newer one cancels it), with how it ended. */
    @Volatile
    internal var afterAwardCheckForTest: ((Outcome) -> Unit)? = null

    /** Unit tests only: the check started last (still running or not). */
    internal val jobForTest: Job? get() = synchronized(lock) { job }

    /**
     * Marks [setId] as the newest logged set and emits [event] (its PR or first-time celebration, if
     * any) keyed by it; returns the keyed event. Called where a logged set's celebration is decided:
     * always on the kiosk, and for a companion set only with awards on (otherwise it emits unkeyed,
     * as before awards).
     * Both happen under the lock an award's final check takes, so an older set's award is either out
     * before this card or dropped: it can never replace this set's card. No I/O and nothing that
     * waits: an award's emit holds the lock only for a non-blocking check and emit.
     */
    fun emitForSet(event: PrCelebration.Event?, setId: String): PrCelebration.Event? {
        val keyed = event?.withKey(setId)
        synchronized(lock) {
            newestSetId = setId
            keyed?.let(emit)
        }
        return keyed
    }

    /**
     * Starts the award check for [set], once its celebration went out through [emitForSet], and
     * cancels the check of an earlier set. If a newer set was logged meanwhile, [set]'s check is not
     * started and the newer one's is left running. While awards are off, or when [set] can no longer
     * show ([canShow]: its workout ended or the kiosk locked), nothing is read and only any running
     * check is cancelled. Returns at once: the check runs on [scope].
     */
    fun afterSetLogged(set: SetToCheck) {
        val on = enabled()
        val skipped = synchronized(lock) {
            when {
                !on -> {
                    job?.cancel()
                    job = null
                    Outcome.GATE_OFF
                }
                newestSetId != set.setId -> Outcome.DROPPED
                !canShow(set.sessionId) -> {
                    job?.cancel()
                    job = null
                    Outcome.DROPPED
                }
                else -> {
                    job?.cancel()
                    job = scope.launch(Dispatchers.IO) { check(set) }
                    null
                }
            }
        }
        skipped?.let { afterAwardCheckForTest?.invoke(it) }
    }

    private suspend fun check(set: SetToCheck) {
        val budgetMs = awardCheckBudgetMsForTest ?: AWARD_CHECK_BUDGET_MS
        val outcome = try {
            val nowMs = System.currentTimeMillis()
            val tz = TimeZone.getDefault()
            // Not a child of this check: the budget below can end the wait while the read is still
            // blocked under the database lock, and the read is cancelled rather than waited for.
            val read = scope.async(Dispatchers.IO) { readAwards(set.setId, nowMs, tz) }
            val result = try {
                withTimeoutOrNull(budgetMs) { ReadResult(read.await()) }
            } finally {
                // Past the budget, or this check was cancelled by a newer set's: the read's result is
                // no longer wanted. A read that already finished ignores it.
                read.cancel()
            }
            if (result == null) Outcome.OVER_BUDGET else show(set, result.awards)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { android.util.Log.w(TAG, "awards: celebration failed (${e.javaClass.simpleName})") }
            Outcome.FAILED
        }
        if (outcome == Outcome.OVER_BUDGET) {
            runCatching { android.util.Log.i(TAG, "awards: celebration check over $budgetMs ms, skipped") }
        }
        afterAwardCheckForTest?.invoke(outcome)
    }

    /** Emits the celebration for what [set] earned ([awards]) while it may still show. */
    private fun show(set: SetToCheck, awards: SetAwards?): Outcome {
        if (awards == null || awards.userId != set.lifterId || awards.sessionId != set.sessionId) return Outcome.NONE
        if (awards.earned.isEmpty()) return Outcome.NONE
        val lines = awards.earned.map { PrCelebration.AwardLine(awardTitle(it, set.unit), it.points) }
        // Non-null: withAwards returns null only for no awards and no PR event.
        val event = checkNotNull(
            PrCelebration.withAwards(set.prEvent, lines, awards.scoreBefore, awards.scoreAfter, set.lifterName, set.accentHex, set.setId)
        )
        synchronized(lock) {
            if (newestSetId != set.setId || !enabled() || !canShow(set.sessionId)) return Outcome.DROPPED
            emit(event)
        }
        return Outcome.SHOWN
    }

    /** A finished read, told apart from the budget running out (a read can return null itself). */
    private class ReadResult(val awards: SetAwards?)

    companion object {
        /** How long a celebration waits for the award read; past it the award only shows in the summary. */
        const val AWARD_CHECK_BUDGET_MS = 1_500L

        /** The award reads' log tag (db/achievements logs under the same one). */
        private const val TAG = "SwonalAwards"

        /** The repository's checks: [db]'s award read, shown on the kiosk's effects through [emit]. */
        fun of(
            prefs: SwonalPreferences,
            db: SwonalDatabase,
            scope: CoroutineScope,
            uiState: StateFlow<KioskUiState>,
            emit: (PrCelebration.Event) -> Unit
        ) = AwardCelebrations(
            scope = scope,
            enabled = { AwardsGate.enabled(prefs) },
            readAwards = { setId, nowMs, tz -> db.awardsEarnedBySet(setId, nowMs, tz) },
            canShow = { sessionId ->
                val ui = uiState.value
                ui.sessionState.activeSessionId == sessionId && !ui.authRequired
            },
            emit = emit
        )
    }
}

/** Partner mode (Work-In) celebrates by name once it has at least this many lifters. */
private const val PARTNER_MODE_MIN_LIFTERS = 2

/** The name a celebration gives [lifter]: only in partner mode (Work-In with two or more lifters). */
internal fun celebratedLifterName(ui: KioskUiState, lifter: User): String? =
    lifter.name.takeIf { ui.sessionState.partnerModeEnabled && ui.sessionState.partnerUserIds.size >= PARTNER_MODE_MIN_LIFTERS }
