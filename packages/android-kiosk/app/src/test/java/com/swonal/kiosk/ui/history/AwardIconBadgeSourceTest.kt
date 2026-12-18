package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards the award icon badges and the trophy case in the
 * source: a badge is decorative (hidden from TalkBack, never focusable or clickable, so a card stays one
 * stop that reads what it read before), a locked award's icon is dimmed, every place the design names
 * shows one, and the trophy case's tiles are tappable cards that open the award's panel without a read of
 * their own.
 */
class AwardIconBadgeSourceTest {

    // Line endings normalized: Windows checkouts use CRLF.
    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    private val badgeView by lazy { source("AwardIconBadgeView.kt") }
    private val trophyCase by lazy { source("AwardsTrophyCase.kt") }

    /** The body of [src]'s function declared by [signature], up to its closing brace at [indent]. */
    private fun body(src: String, signature: String, indent: String = "    "): String {
        val start = src.indexOf(signature).also { assertTrue(it >= 0, "missing: $signature") }
        val end = src.indexOf("\n$indent}", start).also { assertTrue(it >= 0, "no end for: $signature") }
        return src.substring(start, end)
    }

    @Test
    fun `a badge is hidden from TalkBack and is never a focusable or clickable stop of its own`() {
        val badge = body(badgeView, "internal fun awardIconBadge(", indent = "")
        assertTrue(badge.contains("isFocusable = false"))
        assertTrue(badge.contains("isClickable = false"))
        assertTrue(badge.contains("importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS"))
        assertTrue(badge.contains("importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO\n"), "the icon itself too")
        assertFalse(Regex("""contentDescription|setOnClickListener|isFocusable = true|isClickable = true|tappableCard""").containsMatchIn(badge))
    }

    @Test
    fun `a locked award's icon is dimmed, an earned one is at full opacity`() {
        val badge = body(badgeView, "internal fun awardIconBadge(", indent = "")
        assertTrue(badge.contains("alpha = if (badge.earned) 1f else AwardBadges.LOCKED_ICON_ALPHA"))
        // The icon is dimmed, not the whole badge: the circle stays as drawn.
        assertEquals(1, Regex("""\balpha = """).findAll(badge).count())
        // Earned: the accent tint with its ring; locked: the neutral elevated fill.
        assertTrue(Regex("""if \(badge\.earned\) \{\s*setColor\(p\.accentMuted\)\s*setStroke\([^\n]*ringColor\(p, badge\.metal\)\)""").containsMatchIn(badge))
        assertTrue(Regex("""\} else \{\s*setColor\(p\.bgElevated\)""").containsMatchIn(badge))
        assertTrue(badge.contains("shape = GradientDrawable.OVAL"))
    }

    @Test
    fun `ring colors come from AwardColors for ladders and the accent ink for badges`() {
        val ring = body(badgeView, "private fun ringColor(", indent = "")
        assertTrue(ring.contains("AwardMetal.BRONZE -> AwardColors.metalInk(AwardColors.BRONZE, p.isDark)"))
        assertTrue(ring.contains("AwardMetal.SILVER -> AwardColors.metalInk(AwardColors.SILVER, p.isDark)"))
        assertTrue(ring.contains("AwardMetal.GOLD -> AwardColors.goldInk(p.isDark)"))
        assertTrue(ring.contains("null -> p.accentInk"))
        val hardcoded = Regex("""Color\.|0x[0-9A-Fa-f]{6,8}|"#[0-9A-Fa-f]{3,8}"""")
        for (name in listOf("AwardIconBadgeView.kt", "AwardBadges.kt", "AwardsTrophyCase.kt")) {
            assertFalse(hardcoded.containsMatchIn(source(name)), "$name must take its colors from the palette or AwardColors")
        }
    }

    @Test
    fun `the icon size follows the badge, not the font scale`() {
        val badge = body(badgeView, "internal fun awardIconBadge(", indent = "")
        assertTrue(badge.contains("setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx * ICON_SHARE)"))
    }

    @Test
    fun `every place the design names shows the badge`() {
        val collection = source("AwardsCollection.kt")
        assertTrue(body(collection, "private fun ladderCard(").contains("addView(iconBadge(row.badge), iconParams())"))
        assertTrue(body(collection, "private fun badgeTile(").contains("addView(iconBadge(tile.badge), iconParams())"))
        assertTrue(collection.contains("awardIconBadge(ctx, p, density, badge, host.dp(ICON_DP))"))
        val tab = source("AwardsTab.kt")
        assertTrue(body(tab, "private fun nextUpRow(").contains("addView(awardIconBadge(ctx, p, density, r.badge, host.dp(ICON_DP)),"))
        assertTrue(body(trophyCase, "private fun tile(").contains("awardIconBadge(ctx, p, density, trophy.badge, host.dp(ICON_DP))"))
        val dialog = source("AwardDetailDialog.kt")
        assertTrue(dialog.contains("addView(awardIconBadge(requireContext(), p, resources.displayMetrics.density, shown.badge, dp(ICON_DP)), 0,"),
            "the panel's header starts with the badge")
        // The calendar medals stay as they are.
        assertFalse(source("CalendarAwardMedals.kt").contains("awardIconBadge"))
    }

    @Test
    fun `cards with a badge stay one TalkBack stop reading their own description`() {
        val collection = source("AwardsCollection.kt")
        assertTrue(body(collection, "private fun ladderCard(").contains("readAsOneStop(this, row.description)"))
        assertTrue(body(collection, "private fun badgeTile(").contains("readAsOneStop(this, tile.description)"))
        val nextUp = body(source("AwardsTab.kt"), "private fun nextUpRow(")
        assertTrue(nextUp.contains("contentDescription = r.description"))
        assertTrue(nextUp.contains("importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES"))
        assertTrue(body(trophyCase, "private fun tile(").contains("readAsOneStop(this, trophy.description)"))
    }

    @Test
    fun `the trophy case renders right after the Weekly streak section and before Next up`() {
        val tab = source("AwardsTab.kt")
        val render = Regex("""private fun render\(state: AwardState, key: AwardsTabModel\.LoadKey\) \{([\s\S]*?)\n    }""")
            .find(tab)?.groupValues?.get(1) ?: error("render not found")
        val calls = listOf(
            "renderHeader(AwardsTabModel.header(state, key.weekStart))",
            "AwardsTrophyCase(host, ::sectionTitle).render(body, state, key)",
            "renderNextUp(AwardsTabModel.nextUp(state.progress, state.earned, key.unit))",
            "AwardsCollection(host, ::sectionTitle).render(body, state, key)"
        )
        val at = calls.map { render.indexOf(it) }
        assertTrue(at.all { it >= 0 }, "render lacks a section call: $at")
        assertEquals(at.sorted(), at, "sections are out of order")
        assertEquals(1, Regex("""AwardsTrophyCase\(""").findAll(tab).count())
    }

    @Test
    fun `the trophy case builds its rows in the model and never reads on its own`() {
        assertTrue(trophyCase.contains("AwardsTabModel.trophyCase(state.earned, key.unit)"))
        val forbidden = listOf("awardsFor", "localDb", "withContext", "launch", "Dispatchers", "System.currentTimeMillis", "TimeZone.getDefault")
        for (word in forbidden) {
            assertFalse(Regex("""\b${Regex.escape(word)}\b""").containsMatchIn(trophyCase), "the trophy case shows only what it is given: found $word")
        }
        assertTrue(trophyCase.contains("if (trophies.isEmpty()) {"))
        assertTrue(trophyCase.contains("AwardsTabModel.TROPHY_CASE_EMPTY"))
    }

    @Test
    fun `a trophy tile is a tappable card that opens the award's panel`() {
        val tile = body(trophyCase, "private fun tile(")
        assertTrue(tile.contains("tappableCard(this, p, density, CARD_RADIUS_DP, { p.surfaceCardDrawable(density, CARD_RADIUS_DP) }) { open(trophy.id) }"))
        assertTrue(trophyCase.contains("grid.addView(tile(trophy) { openAwardPanel(host, it, state, key) })"))
        assertFalse(Regex("""isFocusable = true|isClickable = true|setOnClickListener|showDialog""").containsMatchIn(trophyCase),
            "only tappableCard makes a tile tappable, and openAwardPanel opens the panel")
        val min = Regex("""const val TILE_MIN_HEIGHT_DP = (\d+)""").find(trophyCase)?.groupValues?.get(1)?.toInt()
        assertTrue(min != null && min >= 48, "TILE_MIN_HEIGHT_DP = $min")
        assertTrue(tile.contains("minimumHeight = host.dp(TILE_MIN_HEIGHT_DP)"))
        // Every card on the tab opens the panel the same way, through History.
        val collection = source("AwardsCollection.kt")
        assertEquals(1, Regex("""host\.showDialog\(""").findAll(collection).count())
        assertTrue(collection.contains("val open = { id: AwardId -> openAwardPanel(host, id, state, key) }"))
    }

    @Test
    fun `the celebration draws the icon but never announces it`() {
        val overlay = source("PrCelebrationOverlay.kt")
        // The top award's icon sits in the medal or its badge, and the next one's in the "+K more" badge:
        // drawn, never part of the title text.
        assertTrue(body(overlay, "private fun layoutFor(").contains("awardIcon = award.icon"))
        assertTrue(body(overlay, "private fun drawMedal(").contains("canvas.drawText(awardIcon, "))
        assertTrue(body(overlay, "private fun layoutAwardCard(").contains("moreIcon = if (moreText.isEmpty()) \"\" else award.moreIcon"))
        assertEquals(2, Regex("""TextUtils\.ellipsize\(award\.title, """).findAll(overlay).count())
        // The overlay announces only the event's own text (PrCelebrationAwardsTest checks it has no icon).
        assertEquals(listOf("announceForAccessibility(event.announcement)", "announceForAccessibility(PrCelebration.updateAnnouncement(event))"),
            Regex("""announceForAccessibility\([^\n]*\)""").findAll(overlay).map { it.value }.toList())
    }
}
