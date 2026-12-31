package com.swonal.kiosk.model

/** The lines a routine's plan wrote for the coach ([CoachLines], [CoachDay]). */
object CoachScript {
    private val TWO_MORE = Regex("^two more\\s*[,.!]?\\s*(?:then |and )?", RegexOption.IGNORE_CASE)

    fun has(steps: List<RoutineStep>): Boolean =
        steps.firstOrNull()?.coachDays?.isNotEmpty() == true || steps.any { it.coach != null }

    /** [date]'s own entry, else the closest one within the same week, else the one for any day. */
    fun dayFor(steps: List<RoutineStep>, date: String): CoachDay? {
        val days = steps.firstOrNull()?.coachDays.orEmpty()
        val today = dayNumber(date)
        return days.firstOrNull { it.date == date }
            ?: days.filter { d -> near(d, today) }.minByOrNull { kotlin.math.abs(dayNumber(it.date)!! - today!!) }
            ?: days.firstOrNull { it.date == null }
    }

    fun factFor(day: CoachDay?, date: String): String? =
        (if (day?.date == null || day.date == date) day?.fact ?: day?.spareFact else day.spareFact)?.ifBlank { null }

    /** A [CoachLines.next] for a set that was logged before it was said: without its "Two more". */
    fun lateNext(next: String): String? {
        val rest = next.trim().replaceFirst(TWO_MORE, "").ifBlank { return null }
        return rest.replaceFirstChar { it.uppercaseChar() }
    }

    /** The first step of the block with the longest setup time after the first block's; its quiet has room for a fact. */
    fun factStep(steps: List<RoutineStep>): Int? =
        steps.indices.drop(1).filter { steps[it].setupSeconds > 0 }.maxByOrNull { steps[it].setupSeconds }

    /** Everything that can be said on [date] or in the week around it, each as recorded on its own. */
    fun texts(steps: List<RoutineStep>, date: String): List<String> {
        val today = dayNumber(date)
        val days = steps.firstOrNull()?.coachDays.orEmpty().filter { it.date == null || near(it, today) }
        val around = days.flatMap { it.intro.orEmpty() + listOfNotNull(it.fact, it.spareFact) + it.finish.orEmpty() }
        val sets = steps.flatMapIndexed { i, s ->
            val c = s.coach
            listOfNotNull(c?.setup, c?.go, c?.feel, c?.next, c?.next?.takeIf { i < steps.lastIndex }?.let(::lateNext))
        }
        return (around + sets).filter { it.isNotBlank() }.distinct()
    }

    private fun near(day: CoachDay, today: Int?): Boolean {
        val n = dayNumber(day.date) ?: return false
        return today != null && kotlin.math.abs(n - today) <= 6
    }

    /** Days since a fixed day; null unless [date] is YYYY-MM-DD. */
    internal fun dayNumber(date: String?): Int? {
        val p = date?.split('-')?.takeIf { it.size == 3 }?.map { it.toIntOrNull() ?: return null } ?: return null
        val (y, m, d) = p
        if (m !in 1..12 || d !in 1..31) return null
        val yy = if (m <= 2) y - 1 else y
        val mm = if (m <= 2) m + 9 else m - 3
        return 365 * yy + yy / 4 - yy / 100 + yy / 400 + (mm * 306 + 5) / 10 + d - 1
    }
}

/**
 * Decides what the coach says and when, for a routine with a script ([CoachScript]). Fed the workout as it is now,
 * a few times a second ([update]); answers with a line to say, or null. It only listens: nothing here reaches the motor.
 *
 * - The workout comes up: the day's intro. [setupMayStart] turns true once it is over.
 * - A set comes up: its setup line, and in the longest setup the fact, after a quiet moment and if the wait has room for
 *   it. The fact gives way to any other line.
 * - The weight goes on: go. What wasn't said of the setup by then is dropped; a line under way ends first.
 * - Two reps in, a slow first one, or a while if none count: feel, not right on top of go. Two reps left: next, over anything still playing.
 * - The set is logged before next was said: next without its "Two more", then the new set's setup.
 * - The last set is logged and the workout ends: finish.
 * - A set done off the Tonal has no weight or count to go by: go comes as its setup time or rest ends, or right after
 *   its setup line without one, feel a moment later, and next when the set is logged.
 * Each line is said once in a run, so a weight turned off and on in the middle of a set doesn't start it over.
 * Not thread-safe.
 */
class CoachDirector {
    /** What to say, one recording each. [now]: over a line still playing. */
    data class Say(val parts: List<String>, val now: Boolean = false)

    private enum class Moment { SETUP, GO, FEEL, NEXT }

    private var run: List<RoutineStep> = emptyList()
    private var idx = -1
    private var date = ""
    private val said = HashSet<Pair<Int, Moment>>()
    private val queue = ArrayDeque<Say>()
    private var weightWasOn = false
    private var weightOnAt = 0L
    private var quietSince = 0L
    private var lifted = false
    private var introduced = false
    private var introAhead = false
    private var factSaid = false
    /** The step shown is done off the Tonal; [loggedBefore]: those logged when it came up. */
    private var offTonalHere = false
    private var loggedBefore = 0L
    /** The setup time or rest planned before the step shown, from when, and whether its countdown was seen since. */
    private var waitSec = 0
    private var waitFrom = 0L
    private var countdownSeen = false
    private var countdownAt = 0L
    /** The line playing gives way to the next one: the fact, or a line of a step that was skipped. */
    private var givesWay = false

    /** The first block's setup time may run: the intro is over, or there is none. */
    var setupMayStart = false
        private set

    /** The last set of a scripted run was lifted, so its end is the coach's to call. */
    val finishing: Boolean
        get() = CoachScript.has(run) && idx == run.lastIndex && lifted || finished

    private var finished = false

    /** The last thing said, for the speaker button. */
    var last: List<String> = emptyList()
        private set

    /**
     * @param steps the routine shown, compared by identity: started again, it is a new run
     * @param speaking a line is still playing
     * @param offTonal the step shown is done off the Tonal ([OffTonal])
     * @param offTonalSetsLogged goes up with each set done off the Tonal that is logged
     * @param countdownSec left of the break before the step shown, 0 when none is counting down
     */
    fun update(
        steps: List<RoutineStep>, step: Int, weightOn: Boolean, reps: Int, speaking: Boolean, today: String, nowMs: Long,
        offTonal: Boolean = false, offTonalSetsLogged: Long = 0L, countdownSec: Int = 0
    ): Say? {
        if (offTonalHere && offTonalSetsLogged > loggedBefore) lifted = true
        if (!speaking) givesWay = false
        if (steps !== run) follow(steps, step, today)?.let { return say(it) }
        if (!CoachScript.has(run)) return null
        if (speaking) quietSince = nowMs
        if (step != idx) {
            givesWay = givesWay || (speaking && idx >= 0 && !lifted)
            waitSec = run.getOrNull(step)?.setupSeconds?.takeIf { it > 0 }
                ?: if (step == idx + 1 && lifted) run.getOrNull(idx)?.restSeconds ?: 0 else 0
            arrive(step, nowMs)
            offTonalHere = false
            loggedBefore = offTonalSetsLogged
            waitFrom = nowMs
            countdownSeen = false
        }
        if (countdownSec > 0) {
            countdownSeen = true
            countdownAt = nowMs
        }
        offTonalHere = offTonalHere || offTonal
        if (weightOn && !weightWasOn) {
            weightOnAt = nowMs
            queue.clear() // setup talk is late now
        }
        weightWasOn = weightOn
        val here = run.getOrNull(idx) ?: return null
        val busy = speaking && !givesWay
        if (weightOn) {
            lifted = lifted || reps > 0
            during(here, reps, busy, nowMs)?.let { return say(it) }
        }
        if (busy) return null
        if (!introAhead && !setupMayStart) {
            setupMayStart = true
            waitFrom = nowMs
        }
        introAhead = false
        queue.removeFirstOrNull()?.let { return say(it) }
        val leftMs = when {
            waitSec <= 0 -> 0L
            // Paused or changed, a countdown reads 0 for a moment
            countdownSeen -> if (countdownSec > 0) countdownSec * 1000L else countdownAt + COUNTDOWN_GAP_MS - nowMs
            else -> waitFrom + waitSec * 1000L - nowMs // no countdown when rest timers are off
        }
        if (offTonalHere && !lifted && leftMs <= 0) {
            go(here, nowMs)?.let { return say(it) }
            if (nowMs - quietSince >= OFF_TONAL_FEEL_QUIET_MS) once(Moment.FEEL, here.coach?.feel)?.let { return say(it) }
        }
        if (!weightOn && !lifted) factDue(nowMs, leftMs)?.let { return say(it).also { givesWay = true } }
        return null
    }

    private fun during(step: RoutineStep, reps: Int, busy: Boolean, nowMs: Long): Say? {
        val lines = step.coach ?: return null
        val left = step.targetReps - reps
        if (left <= 2 && reps > 0) {
            said += idx to Moment.GO
            said += idx to Moment.FEEL
            // "Two more" is only true with two left
            return if (left == 2) once(Moment.NEXT, lines.next, now = true) else null
        }
        if (busy) return null
        if (reps < GO_BEFORE_REPS) go(step, nowMs)?.let { return it }
        val onFor = nowMs - weightOnAt
        val working = reps >= FEEL_REPS || onFor >= if (reps > 0) FEEL_MS else FEEL_UNCOUNTED_MS
        return if (working && left > FEEL_LEFT && nowMs - quietSince >= FEEL_GAP_MS) once(Moment.FEEL, lines.feel) else null
    }

    private fun go(step: RoutineStep, nowMs: Long): Say? =
        once(Moment.GO, step.coach?.go)?.also { quietSince = nowMs } // feel comes a moment after

    private fun arrive(step: Int, nowMs: Long) {
        val from = idx
        idx = step
        quietSince = nowMs
        queue.clear()
        if (step == from + 1 && lifted) {
            val next = run.getOrNull(from)?.coach?.next
            if (next != null && said.add(from to Moment.NEXT)) CoachScript.lateNext(next)?.let { queue += Say(listOf(it)) }
        }
        lifted = false
        if (step == 0 && !introduced) {
            CoachScript.dayFor(run, date)?.intro.orEmpty().filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.let {
                queue += Say(it)
                introAhead = true
            }
        }
        introduced = true
        once(Moment.SETUP, run.getOrNull(step)?.coach?.setup)?.let { queue += it }
    }

    private fun factDue(nowMs: Long, leftMs: Long): Say? {
        if (factSaid || idx != CoachScript.factStep(run) || nowMs - quietSince < FACT_QUIET_MS) return null
        val fact = CoachScript.factFor(CoachScript.dayFor(run, date), date) ?: return null
        if (leftMs < fact.length * SPEECH_MS_PER_CHAR) return null
        factSaid = true
        return Say(listOf(fact))
    }

    /** A new run, or none: answers with the finish when the one before was just completed. */
    private fun follow(steps: List<RoutineStep>, step: Int, today: String): Say? {
        val finish = if (steps.isEmpty() && run.isNotEmpty() && idx == run.lastIndex && lifted) {
            CoachScript.dayFor(run, date)?.finish.orEmpty().filter { it.isNotBlank() }
        } else {
            emptyList()
        }
        finished = finish.isNotEmpty()
        run = steps
        idx = -1
        date = today
        said.clear()
        queue.clear()
        weightWasOn = false
        lifted = false
        factSaid = false
        introAhead = false
        offTonalHere = false
        introduced = step > 0 // picked up again partway: no welcome
        setupMayStart = false
        return finish.takeIf { it.isNotEmpty() }?.let { Say(it) }
    }

    private fun once(moment: Moment, text: String?, now: Boolean = false): Say? =
        text?.takeIf { it.isNotBlank() && said.add(idx to moment) }?.let { Say(listOf(it), now) }

    private fun say(line: Say): Say = (if (givesWay) line.copy(now = true) else line).also {
        last = it.parts
        givesWay = false
    }

    companion object {
        /** Go is late once this many reps are done. */
        const val GO_BEFORE_REPS = 3
        const val FEEL_REPS = 2
        const val FEEL_MS = 8_000L
        const val FEEL_UNCOUNTED_MS = 15_000L
        const val FEEL_GAP_MS = 1_000L
        /** No form line this close to the end: next is about to come. */
        const val FEEL_LEFT = 4
        const val FACT_QUIET_MS = 10_000L
        /** On the slow side, so a fact started has room to end. */
        const val SPEECH_MS_PER_CHAR = 70L
        const val OFF_TONAL_FEEL_QUIET_MS = 6_000L
        const val COUNTDOWN_GAP_MS = 600L
    }
}
