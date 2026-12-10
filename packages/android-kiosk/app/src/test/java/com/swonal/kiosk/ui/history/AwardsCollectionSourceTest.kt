package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards the Ladders and Badges sections' wiring in the
 * source: they render in the tab's own pass without a read of their own, only earned items open a
 * workout, and tappable items are focusable, give press feedback and have a description.
 */
class AwardsCollectionSourceTest {

    // Line endings normalized: Windows checkouts use CRLF.
    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    private val views by lazy { source("AwardsCollection.kt") }

    @Test
    fun `the sections render right after Next up, from the tab's state and key`() {
        val tab = source("AwardsTab.kt")
        assertTrue(
            Regex("""renderNextUp\([^\n]*\)\n\s*AwardsCollection\(host, ::sectionTitle\)\.render\(body, state, key\)\n""").containsMatchIn(tab),
            "AwardsTab.render must call the sections right after renderNextUp"
        )
        assertEquals(1, Regex("""AwardsCollection\(""").findAll(tab).count())
    }

    @Test
    fun `the sections never read on their own`() {
        for (forbidden in listOf("awardsFor", "localDb", "withContext", "launch", "Dispatchers", "System.currentTimeMillis", "TimeZone.getDefault")) {
            assertFalse(
                Regex("""\b${Regex.escape(forbidden)}\b""").containsMatchIn(views),
                "AwardsCollection must render only from the state and key it is given: found $forbidden"
            )
        }
        assertTrue(views.contains("TimeZone.getTimeZone(key.tzId)"), "dates use the load key's time zone")
        assertTrue(views.contains("AwardsCollectionModel.ladders(state.earned, key.unit, tz)"))
        assertTrue(views.contains("AwardsCollectionModel.badges(state.earned, key.unit, tz)"))
    }

    @Test
    fun `only earned items open a workout, through History's navigator`() {
        assertEquals(1, Regex("""openWorkout\(""").findAll(views).count(), "one place opens a workout")
        assertTrue(views.contains("view.setOnClickListener { host.navigator.openWorkout(sessionId) }"))
        assertTrue(views.contains("if (pip.sessionId != null) opensWorkout(this, pip.sessionId, PIP_RADIUS_DP)"))
        assertTrue(views.contains("if (tile.sessionId != null) opensWorkout(this, tile.sessionId, CARD_RADIUS_DP)"))
        assertEquals(2, Regex("""opensWorkout\(this,""").findAll(views).count())
    }

    @Test
    fun `tappable items are focusable with press feedback and a focused look`() {
        val body = Regex("""private fun opensWorkout\(view: View, sessionId: String, radiusDp: Float\) \{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL)
            .find(views)?.groupValues?.get(1)
        assertTrue(body != null, "opensWorkout not found")
        assertTrue(body!!.contains("view.isClickable = true"))
        assertTrue(body.contains("view.isFocusable = true"))
        assertTrue(body.contains("PressFeedback.attachSingle(view)"))
        assertTrue(body.contains("android.R.attr.state_focused"))
        assertTrue(body.contains("focusRing(radiusDp)"), "the focused state draws the focus ring")
        assertTrue(views.contains("setStroke(host.dp(FOCUS_RING_DP), p.textPrimary)"))
        // Nothing else takes D-pad focus: greyed items aren't tappable.
        assertEquals(1, Regex("""isFocusable = true""").findAll(views).count())
        assertEquals(1, Regex("""isClickable = true""").findAll(views).count())
    }

    @Test
    fun `pips and tiles are one described TalkBack stop with ellipsized text`() {
        assertTrue(views.contains("describe(this, pip.description)"))
        assertTrue(views.contains("describe(this, tile.description)"))
        assertTrue(views.contains("view.contentDescription = description"))
        assertTrue(views.contains("IMPORTANT_FOR_ACCESSIBILITY_NO"))
        // Two text builders, line() and the ladder's name, and both cap and ellipsize their text.
        assertEquals(2, Regex("""TextView\(ctx\)""").findAll(views).count())
        assertTrue(Regex("""private fun line\([^)]*\): TextView = TextView\(ctx\)\.apply \{[^}]*maxLines = 1\s*\n\s*ellipsize = TextUtils\.TruncateAt\.END""").containsMatchIn(views))
        assertTrue(Regex("""text = row\.name[^}]*maxLines = 1\s*\n\s*ellipsize = TextUtils\.TruncateAt\.END""").containsMatchIn(views))
    }

    @Test
    fun `touch targets are at least 48 dp`() {
        for (name in listOf("PIP_MIN_HEIGHT_DP", "BADGE_MIN_HEIGHT_DP")) {
            val value = Regex("""const val $name = (\d+)""").find(views)?.groupValues?.get(1)?.toInt()
            assertTrue(value != null && value >= 48, "$name = $value")
        }
        assertTrue(views.contains("minimumHeight = host.dp(PIP_MIN_HEIGHT_DP)"))
        assertTrue(views.contains("minimumHeight = host.dp(BADGE_MIN_HEIGHT_DP)"))
    }

    @Test
    fun `colors come only from the palette`() {
        assertFalse(Regex("""Color\.|0x[0-9A-Fa-f]{6,8}|"#[0-9A-Fa-f]{3,8}"""").containsMatchIn(views))
        assertFalse(Regex("""0x[0-9A-Fa-f]{6,8}|"#[0-9A-Fa-f]{3,8}"""").containsMatchIn(source("AwardsCollectionModel.kt")))
    }
}
