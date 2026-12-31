package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CoachDirectorTest {
    private fun lines(n: String, next: String? = "Two more, then $n next.") = CoachLines("$n setup.", "$n go.", "$n feel.", next)

    private val blocks = listOf(
        WorkoutBlock(
            items = listOf(WorkoutBlockItem("a", sets = 2, targetReps = 10, coach = listOf(lines("A1"), CoachLines(go = "A2 go.", next = "Two more.")))),
            restSeconds = 45, setupSeconds = 60,
            coachDays = listOf(
                CoachDay("2026-12-28", intro = listOf("Welcome.", "Gear."), fact = "Dated fact.", spareFact = "Spare fact.", finish = listOf("Done.")),
                CoachDay("2027-01-04", intro = listOf("Week two."))
            )
        ),
        WorkoutBlock(items = listOf(WorkoutBlockItem("b", sets = 1, targetReps = 10, coach = listOf(lines("B", null)))), restSeconds = 0, setupSeconds = 90)
    )
    private val steps = Units.flattenTemplateBlocks(blocks)
    private val director = CoachDirector()
    private var step = 0
    private var on = false
    private var reps = 0
    private var speaking = false
    private var nowMs = 0L
    private var shown = steps

    private fun tick(seconds: Double = 0.2): List<String>? {
        nowMs += (seconds * 1000).toLong()
        return director.update(shown, step, on, reps, speaking, "2026-12-28", nowMs)?.parts
    }

    private fun toFirstSetup() {
        assertEquals(listOf("Welcome.", "Gear."), tick())
        assertEquals(listOf("A1 setup."), tick())
    }

    private fun lift(to: Int) {
        on = true
        while (reps < to) { reps++; tick() }
    }

    private fun log(next: Int) {
        on = false
        tick()
        reps = 0
        tick()
        step = next
    }

    @Test
    fun `a set done on both sides has one entry, shared over its two steps`() {
        val item = WorkoutBlockItem("c", sets = 1, targetReps = 10, perSide = true, coach = listOf(lines("C")))
        val (first, second) = Units.flattenTemplateBlocks(listOf(WorkoutBlock(items = listOf(item))))
        assertEquals(CoachLines("C setup.", "C go.", "C feel."), first.coach)
        assertEquals(CoachLines(go = "C go.", next = "Two more, then C next."), second.coach)
    }

    @Test
    fun `setup time and rest come from the blocks`() {
        assertEquals(listOf(60, 0, 90), steps.map { it.setupSeconds })
        assertEquals(listOf(45, 90, 0), steps.map { it.restSeconds }, "the last set of a block is followed by the next one's setup")
        assertEquals(2, CoachScript.factStep(steps))
    }

    @Test
    fun `the intro first, then setup time and its line`() {
        assertEquals(listOf("Welcome.", "Gear."), tick())
        speaking = true
        assertNull(tick())
        assertFalse(director.setupMayStart)
        speaking = false
        assertEquals(listOf("A1 setup."), tick())
        assertTrue(director.setupMayStart)
        assertNull(tick())
    }

    @Test
    fun `weight on drops what is unsaid, lets a line end, then go, feel and two more`() {
        tick()
        speaking = true
        on = true
        assertNull(tick(), "the intro plays on")
        speaking = false
        assertEquals(listOf("A1 go."), tick())
        assertNull(tick())
        reps = 2
        assertNull(tick(), "not right on top of go")
        assertEquals(listOf("A1 feel."), tick(1.0))
        reps = 7
        assertNull(tick())
        speaking = true
        reps = 8
        assertEquals(listOf("Two more, then A1 next."), tick(), "on time, also over another line")
        reps = 9
        assertNull(tick())
    }

    @Test
    fun `the weight off and on in the middle of a set repeats nothing`() {
        toFirstSetup()
        on = true
        assertEquals(listOf("A1 go."), tick())
        reps = 4
        assertEquals(listOf("A1 feel."), tick(1.0))
        on = false
        assertNull(tick(20.0))
        on = true
        assertNull(tick())
        assertNull(tick(20.0))
        reps = 8
        assertEquals(listOf("Two more, then A1 next."), tick())
    }

    @Test
    fun `a set ended early still says what is next, without two more`() {
        toFirstSetup()
        lift(5)
        log(next = 1)
        assertEquals(listOf("A1 next."), tick())
        assertNull(tick())
    }

    @Test
    fun `the fact comes in the longest setup once it was quiet, and not over the weight`() {
        toFirstSetup()
        lift(10)
        log(next = 1)
        tick()
        lift(10)
        log(next = 2)
        assertEquals(listOf("B setup."), tick())
        speaking = true
        assertNull(tick(3.0))
        speaking = false
        assertNull(tick(9.0))
        assertEquals(listOf("Dated fact."), tick(2.0))
        assertNull(tick(30.0))
    }

    @Test
    fun `finish only after the last set was lifted`() {
        toFirstSetup()
        step = 2
        tick()
        shown = emptyList()
        assertNull(tick(), "left without lifting it")

        shown = Units.flattenTemplateBlocks(blocks)
        step = 0
        tick()
        step = 2
        tick()
        lift(10)
        assertTrue(director.finishing)
        on = false
        shown = emptyList()
        assertEquals(listOf("Done."), tick())
        assertTrue(director.finishing)
        assertNull(tick())
    }

    private var logged = 5L
    private var countdown = 0

    private fun off(seconds: Double = 0.2, offTonal: Boolean = true): List<String>? {
        nowMs += (seconds * 1000).toLong()
        return director.update(shown, step, false, 0, speaking, "2026-12-28", nowMs, offTonal, logged, countdown)?.parts
    }

    @Test
    fun `a set off the Tonal has its go as setup time ends, and next once it is logged`() {
        assertEquals(listOf("Welcome.", "Gear."), off())
        assertEquals(listOf("A1 setup."), off())
        countdown = 60
        assertNull(off(3.0))
        assertNull(off(70.0), "a countdown made longer is waited for")
        countdown = 0
        assertEquals(listOf("A1 go."), off(0.6))
        assertNull(off(3.0), "feel counts from go")
        assertEquals(listOf("A1 feel."), off(4.0))
        assertNull(off(60.0), "nothing until it is logged")
        logged++
        step = 1
        assertEquals(listOf("A1 next."), off(offTonal = false), "the screen can still show the last move")
        assertNull(off(40.0), "the rest between sets")
        assertEquals(listOf("A2 go."), off(5.0))
    }

    @Test
    fun `off the Tonal the fact comes in the wait, then go, and the finish once logged`() {
        step = 2
        assertEquals(listOf("B setup."), off(offTonal = false))
        assertNull(off(offTonal = false))
        countdown = 60
        assertNull(off(5.0))
        assertEquals(listOf("Dated fact."), off(6.0))
        speaking = true
        assertNull(off())
        countdown = 0
        assertEquals(listOf("B go."), off(0.6), "the fact gives way")
        speaking = false
        assertEquals(listOf("B feel."), off(6.0))
        logged++
        shown = emptyList()
        assertEquals(listOf("Done."), off(offTonal = false))
    }

    @Test
    fun `off the Tonal a countdown skipped early brings go, and no fact after it`() {
        step = 2
        assertEquals(listOf("B setup."), off())
        countdown = 60
        assertNull(off(3.0))
        countdown = 0
        assertEquals(listOf("B go."), off(0.6))
        assertEquals(listOf("B feel."), off(6.0))
        assertNull(off(60.0))
    }

    @Test
    fun `off the Tonal a countdown paused reads 0 for a moment, and is not over`() {
        step = 2
        assertEquals(listOf("B setup."), off())
        countdown = 60
        assertNull(off(3.0))
        countdown = 0
        assertNull(off())
        assertNull(off())
        countdown = 60
        assertNull(off(5.0))
        countdown = 0
        assertNull(off())
        assertEquals(listOf("B go."), off(0.4))
    }

    @Test
    fun `off the Tonal go keeps to the setup time with rest timers off`() {
        step = 2
        assertEquals(listOf("B setup."), off())
        assertEquals(listOf("Dated fact."), off(80.0))
        assertNull(off(9.0))
        assertEquals(listOf("B go."), off(1.5))
    }

    @Test
    fun `off the Tonal a set logged or skipped in its setup time drops go and feel`() {
        assertEquals(listOf("Welcome.", "Gear."), off())
        assertEquals(listOf("A1 setup."), off())
        countdown = 60
        assertNull(off(5.0))
        logged++
        assertNull(off(), "logged, the step not moved on yet")
        countdown = 0
        assertNull(off(20.0))
        step = 1
        assertEquals(listOf("A1 next."), off())
        assertEquals(listOf("A2 go."), off(45.0))
        step = 2
        assertEquals(listOf("B setup."), off())
        countdown = 60
        assertNull(off(5.0))
        countdown = 0
        shown = emptyList()
        assertNull(off(), "ended without a set: no finish")
    }

    @Test
    fun `off the Tonal a rest between rounds is waited out too`() {
        val rounds = Units.flattenTemplateBlocks(listOf(WorkoutBlock(
            items = listOf(WorkoutBlockItem("a", sets = 2, targetReps = 10, coach = listOf(CoachLines(go = "One."), CoachLines(go = "Two.")))),
            restSeconds = 45
        )))
        shown = rounds
        assertEquals(listOf("One."), off())
        logged++
        step = 1
        assertNull(off())
        assertNull(off(40.0), "no countdown seen: by the clock")
        countdown = 10
        assertNull(off(10.0))
        countdown = 0
        assertEquals(listOf("Two."), off(0.6))
    }

    @Test
    fun `feel waits for a rep, or a good while when none are counted`() {
        toFirstSetup()
        on = true
        assertEquals(listOf("A1 go."), tick())
        assertNull(tick(9.0), "no rep yet")
        reps = 1
        assertEquals(listOf("A1 feel."), tick())
        log(next = 2)
        tick()
        tick()
        on = true
        assertEquals(listOf("B go."), tick())
        assertNull(tick(14.0))
        assertEquals(listOf("B feel."), tick(2.0))
    }

    @Test
    fun `the fact gives way to go, and is left out without room for it`() {
        fun update(sec: Double, left: Int) = director.update(shown, step, on, reps, speaking, "2026-12-28", nowMs + (sec * 1000).toLong(), countdownSec = left)
            .also { nowMs += (sec * 1000).toLong() }
        step = 2
        assertEquals(listOf("B setup."), update(0.2, 90)?.parts)
        assertEquals(listOf("Dated fact."), update(11.0, 79)?.parts)
        speaking = true
        assertNull(update(1.0, 78))
        on = true
        assertEquals(CoachDirector.Say(listOf("B go."), now = true), update(0.2, 78))
        assertNull(update(5.0, 0), "go itself is not cut")

        on = false
        speaking = false
        shown = Units.flattenTemplateBlocks(blocks)
        assertEquals(listOf("B setup."), update(0.2, 11)?.parts)
        assertNull(update(11.0, 0))
        assertNull(update(30.0, 0), "the wait is over: silent")
    }

    @Test
    fun `skipping a set cuts its line, logging one lets it end`() {
        toFirstSetup()
        speaking = true
        step = 2
        assertEquals(CoachDirector.Say(listOf("B setup."), now = true), director.update(shown, step, on, reps, speaking, "2026-12-28", nowMs))
        shown = Units.flattenTemplateBlocks(blocks)
        speaking = false
        step = 0
        tick()
        tick()
        lift(8)
        speaking = true
        log(next = 1)
        assertNull(tick())
    }

    @Test
    fun `picked up partway there is no welcome, and a routine without a script is silent`() {
        step = 1
        assertNull(tick())
        assertTrue(director.setupMayStart)
        shown = Units.flattenTemplateBlocks(listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("a", sets = 1)))))
        step = 0
        on = true
        reps = 8
        assertNull(tick())
    }

    @Test
    fun `the day's own entry, else the nearest one, and a dated fact only on its day`() {
        val day = CoachScript.dayFor(steps, "2026-12-28")
        assertEquals("Dated fact.", CoachScript.factFor(day, "2026-12-28"))
        assertEquals("Welcome.", CoachScript.dayFor(steps, "2026-12-30")?.intro?.first())
        assertEquals("Spare fact.", CoachScript.factFor(day, "2026-12-30"))
        assertEquals("Week two.", CoachScript.dayFor(steps, "2027-01-04")?.intro?.first())
        assertNull(CoachScript.dayFor(steps, "2027-02-20"))
        assertEquals(1, CoachScript.dayNumber("2027-01-01")!! - CoachScript.dayNumber("2026-12-31")!!)
    }

    @Test
    fun `everything it can say is recorded ahead`() {
        val texts = CoachScript.texts(steps, "2026-12-28")
        assertTrue(texts.containsAll(listOf("Welcome.", "Gear.", "Dated fact.", "Done.", "A1 go.", "Two more, then A1 next.", "A1 next.")))
        assertFalse("Week two." in texts)
        assertTrue("Week two." in CoachScript.texts(steps, "2026-12-30"))
    }

    @Test
    fun `lines survive being saved`() {
        val json = SwonalJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(WorkoutBlock.serializer()), blocks)
        assertEquals(blocks, SwonalJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(WorkoutBlock.serializer()), json))
    }
}
