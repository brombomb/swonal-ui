package com.swonal.kiosk.model

/** How hard a set felt (RPE), as the buttons name it. */
object Effort {
    val CHOICES = listOf(6 to "Easy", 7 to "Moderate", 8 to "Hard", 9 to "Very hard", 10 to "All out")

    /**
     * Whether [last] is asked about: the last set of its exercise in this workout, not rated yet. In a routine no step from
     * [stepIdx] on is of that exercise; in Free Lift the lifter moved on to another one.
     */
    fun asksAbout(last: SetLog?, sessionId: String?, steps: List<RoutineStep>, stepIdx: Int, exerciseId: String?): Boolean {
        if (last == null || sessionId == null || last.sessionId != sessionId || last.rpe != null) return false
        if (last.repsCompleted + (last.assistedReps ?: 0) < 1) return false
        return if (steps.isEmpty()) exerciseId != null && exerciseId != last.exerciseId
        else steps.drop(stepIdx.coerceAtLeast(0)).none { it.exerciseId == last.exerciseId }
    }
}

/** What the lifter is asked for the coach, one question at a time. Every one can be waved off, and nothing waits for it. */
sealed class CoachQuestion(val key: String) {
    /** After the last set of an exercise: how hard it was. */
    class Felt(val set: SetLog) : CoachQuestion(set.id)

    /** Before the first set of a routine: how they feel. */
    class Before(val sessionId: String, val ask: CheckIn.Question) : CoachQuestion("$sessionId $ask")

    companion object {
        /**
         * The question to show now, if any, for the lifter [lifterId]: only ever about their own set. [sets]: the workout's
         * sets, everyone's. [checkIn]: what was answered before this
         * workout. [skipped]: the sets and workouts whose question was answered or waved off.
         */
        fun next(
            sessionId: String?, lifterId: String, sets: List<SetLog>, steps: List<RoutineStep>, stepIdx: Int, exerciseId: String?,
            checkIn: CheckIn, skipped: Set<String>
        ): CoachQuestion? {
            if (sessionId == null) return null
            val logged = sets.filter { it.sessionId == sessionId }
            val own = logged.filter { it.userId.isBlank() || it.userId == lifterId }.maxByOrNull { it.timestamp }
            if (own != null) return if (own.id !in skipped && Effort.asksAbout(own, sessionId, steps, stepIdx, exerciseId)) Felt(own) else null
            if (logged.isNotEmpty() || steps.isEmpty() || stepIdx > 0 || sessionId in skipped) return null
            return checkIn.next()?.let { Before(sessionId, it) }
        }
    }
}
