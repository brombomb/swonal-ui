package com.swonal.kiosk.ui

import com.swonal.kiosk.db.history.LastTime
import com.swonal.kiosk.db.history.LastTimeSet
import com.swonal.kiosk.util.IsoTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Locale
import java.util.TimeZone

class LastTimeFormatTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private val now = IsoTime.parseUtcMs("2026-12-05T12:00:00.000Z")

    private fun lt(vararg sets: Pair<Double, Int>, prLb: Double? = null, prReps: Int? = null, startedAt: String = "2026-11-28T15:00:00.000Z") =
        LastTime("s", startedAt, sets.map { LastTimeSet(it.first, it.second) }, prLb, prReps)

    private fun fmt(lastTime: LastTime, unit: String = "LB", tz: TimeZone = utc) =
        LastTimeFormat.format(lastTime, unit, now, tz, Locale.US)

    @Test
    fun `weighted sets with the record`() {
        assertEquals(
            "Last time (Nov 28): 60×10, 65×8, 65×8 · PR 70 lb",
            fmt(lt(60.0 to 10, 65.0 to 8, 65.0 to 8, prLb = 70.0))
        )
    }

    @Test
    fun `kilograms and no record`() {
        assertEquals("Last time (Nov 28): 27×10", fmt(lt(60.0 to 10), unit = "KG"))
        assertEquals("Last time (Nov 28): 27×10 · PR 32 kg", fmt(lt(60.0 to 10, prLb = 70.0), unit = "KG"))
    }

    @Test
    fun `bodyweight shows reps and the rep record`() {
        assertEquals("Last time (Nov 28): 10, 12 reps · PR 15 reps", fmt(lt(0.0 to 10, 0.0 to 12, prReps = 15)))
        // A mix marks the bodyweight sets.
        assertEquals("Last time (Nov 28): BW×10, 20×8 · PR 20 lb", fmt(lt(0.0 to 10, 20.0 to 8, prLb = 20.0)))
    }

    @Test
    fun `an unreadable start time shows no date rather than today`() {
        assertEquals("Last time: 60×10", fmt(lt(60.0 to 10, startedAt = "not a time")))
    }

    @Test
    fun `long workouts are capped`() {
        val sets = Array(8) { 50.0 to 10 }
        assertEquals(
            "Last time (Nov 28): 50×10, 50×10, 50×10, 50×10, 50×10, 50×10 +2",
            fmt(lt(*sets))
        )
    }

    @Test
    fun `the day is the workout's local start day, with the year when it isn't this year`() {
        // 03:00 UTC on Nov 29 is still Nov 28 in New York.
        val ny = TimeZone.getTimeZone("America/New_York")
        assertEquals("Last time (Nov 28): 60×10", fmt(lt(60.0 to 10, startedAt = "2026-11-29T03:00:00.000Z"), tz = ny))
        assertEquals("Last time (Dec 30, 2025): 60×10", fmt(lt(60.0 to 10, startedAt = "2025-12-30T15:00:00.000Z")))
    }
}
