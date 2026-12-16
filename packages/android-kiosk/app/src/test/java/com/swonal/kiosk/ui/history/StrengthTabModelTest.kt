package com.swonal.kiosk.ui.history

import com.swonal.kiosk.strength.StrengthGroup
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthRegion
import com.swonal.kiosk.strength.StrengthReport
import com.swonal.kiosk.strength.StrengthScore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale
import java.util.TimeZone

class StrengthTabModelTest {

    private val utc = TimeZone.getTimeZone("UTC")

    /** 2026-03-03T12:00:00Z, 2026-03-10T12:00:00Z, 2026-03-17T12:00:00Z and "now" 2026-03-20T12:00:00Z. */
    private val mar3 = 1_772_539_200_000L
    private val mar10 = mar3 + 7 * DAY_MS
    private val mar17 = mar3 + 14 * DAY_MS
    private val now = mar3 + 17 * DAY_MS

    private fun score(overall: Int, regions: Map<StrengthRegion, Int> = emptyMap(), groups: Map<StrengthGroup, Int> = emptyMap()) =
        StrengthScore(overall, regions, groups)

    private fun point(id: String, ms: Long, overall: Int) = StrengthPoint(id, ms, score(overall), setOf(StrengthGroup.CHEST))

    private fun report(current: StrengthScore?, history: List<StrengthPoint>) = StrengthReport(current, history, emptyList())

    @Test
    fun `the test dates are the days they claim`() {
        assertEquals("Mar 3", StrengthTabModel.dayLabel(mar3, now, utc))
        assertEquals("Mar 10", StrengthTabModel.dayLabel(mar10, now, utc))
        assertEquals("Mar 17", StrengthTabModel.dayLabel(mar17, now, utc))
    }

    @Test
    fun `no score yet gives no score card (the tab shows the empty state)`() {
        assertNull(StrengthTabModel.scoreCard(report(null, emptyList()), now, utc))
        assertEquals("No Strength Score yet", StrengthTabModel.EMPTY_TITLE)
        assertEquals("Do any workout to get your first Strength Score.", StrengthTabModel.EMPTY_DETAIL)
        assertEquals("STRENGTH SCORE", StrengthTabModel.SCORE_LABEL)
        assertEquals("Average of the parts you train", StrengthTabModel.SCORE_CAPTION)
    }

    @Test
    fun `the first score has no change line`() {
        val card = StrengthTabModel.scoreCard(report(score(512), listOf(point("a", mar3, 512))), now, utc)!!
        assertEquals("512", card.score)
        assertNull(card.change)
        assertEquals("Strength Score 512", card.description)
    }

    @Test
    fun `a rise shows the up arrow and the previous point's date`() {
        val history = listOf(point("a", mar3, 480), point("b", mar10, 504), point("c", mar17, 512))
        val card = StrengthTabModel.scoreCard(report(score(512), history), now, utc)!!
        val change = card.change!!
        assertEquals("▲ 8 since Mar 10", change.text)
        assertTrue(change.up)
        assertEquals("Strength Score 512, up 8 since Mar 10", card.description)
    }

    @Test
    fun `a fall shows the down arrow and the amount without a sign`() {
        val history = listOf(point("a", mar3, 515), point("b", mar10, 512))
        val change = StrengthTabModel.change(history, now, utc)!!
        assertEquals("▼ 3 since Mar 3", change.text)
        assertFalse(change.up)
        assertEquals("down 3 since Mar 3", change.description)
    }

    @Test
    fun `no change between the two latest points shows nothing, whatever came before`() {
        val history = listOf(point("a", mar3, 400), point("b", mar10, 512), point("c", mar17, 512))
        assertNull(StrengthTabModel.change(history, now, utc))
        assertNull(StrengthTabModel.change(emptyList(), now, utc))
    }

    @Test
    fun `a date in an earlier year carries its year`() {
        val lastYear = mar3 - 365 * DAY_MS
        val history = listOf(point("a", lastYear, 500), point("b", mar10, 510))
        assertEquals("▲ 10 since Mar 3, 2025", StrengthTabModel.change(history, now, utc)!!.text)
    }

    @Test
    fun `the date is the local day in the kiosk's time zone`() {
        // 2026-03-03T02:00Z is still Mar 2 in New York.
        val lateEvening = mar3 - 10 * HOUR_MS
        val history = listOf(point("a", lateEvening, 500), point("b", mar10, 501))
        assertEquals("▲ 1 since Mar 2", StrengthTabModel.change(history, now, TimeZone.getTimeZone("America/New_York"))!!.text)
        assertEquals("▲ 1 since Mar 3", StrengthTabModel.change(history, now, utc)!!.text)
    }

    @Test
    fun `one region only - the others and their groups read not counted yet`() {
        val s = score(480, mapOf(StrengthRegion.UPPER to 480), mapOf(StrengthGroup.CHEST to 500, StrengthGroup.ARMS to 460))
        val cards = StrengthTabModel.regionCards(s)
        assertEquals(listOf(StrengthRegion.UPPER, StrengthRegion.LOWER, StrengthRegion.CORE), cards.map { it.region })
        assertEquals(listOf("Upper body", "Lower body", "Core"), cards.map { it.title })

        val upper = cards[0]
        assertEquals("480", upper.value)
        assertTrue(upper.counted)
        assertEquals(listOf("Chest", "Back", "Shoulders", "Arms"), upper.groups.map { it.label })
        assertEquals(listOf("500", "Not counted yet", "Not counted yet", "460"), upper.groups.map { it.value })
        assertEquals(listOf(true, false, false, true), upper.groups.map { it.counted })
        assertEquals("Upper body: 480. Chest: 500. Back: Not counted yet. Shoulders: Not counted yet. Arms: 460", upper.description)

        val lower = cards[1]
        assertEquals("Not counted yet", lower.value)
        assertFalse(lower.counted)
        assertEquals(listOf(StrengthGroup.LEGS_SQUAT, StrengthGroup.LEGS_HINGE), lower.groups.map { it.group })
        assertTrue(lower.groups.none { it.counted })

        val core = cards[2]
        assertEquals("Not counted yet", core.value)
        assertEquals(listOf("Core"), core.groups.map { it.label })
        assertEquals("Not counted yet", core.groups.single().value)
    }

    @Test
    fun `all regions show their scores and every trained group`() {
        val s = score(
            500,
            mapOf(StrengthRegion.UPPER to 520, StrengthRegion.LOWER to 610, StrengthRegion.CORE to 370),
            StrengthGroup.values().associateWith { 300 + it.ordinal }
        )
        val cards = StrengthTabModel.regionCards(s)
        assertEquals(listOf("520", "610", "370"), cards.map { it.value })
        assertTrue(cards.all { it.counted })
        assertEquals(StrengthGroup.values().toList(), cards.flatMap { r -> r.groups.map { it.group } })
        assertEquals(StrengthGroup.values().map { (300 + it.ordinal).toString() }, cards.flatMap { r -> r.groups.map { it.value } })
    }

    @Test
    fun `numbers are ASCII digits whatever the device locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("1024", StrengthTabModel.number(1024))
            assertEquals("Mar 3", StrengthTabModel.dayLabel(mar3, now, utc))
        } finally {
            Locale.setDefault(saved)
        }
    }

    private companion object {
        const val HOUR_MS = 60L * 60L * 1000L
        const val DAY_MS = 24L * HOUR_MS
    }
}
