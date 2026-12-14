package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run History's views, so this guards the Ladders and Badges sections' and the award
 * panel's wiring in the source: they render from the tab's own state without a read of their own, a
 * whole row or tile opens the award's panel (pips don't open anything), the panel's earned lines open
 * their workout after it closes, and tappable items are focusable, give press feedback, are one described
 * TalkBack stop and at least 48 dp.
 */
class AwardsCollectionSourceTest {

    // Line endings normalized: Windows checkouts use CRLF.
    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    private val views by lazy { source("AwardsCollection.kt") }
    private val dialog by lazy { source("AwardDetailDialog.kt") }
    private val shared by lazy { source("HistoryAwardsViews.kt") }

    /** The body of [src]'s function declared by [signature], up to its closing brace at [indent]. */
    private fun body(src: String, signature: String, indent: String = "    "): String {
        val start = src.indexOf(signature).also { assertTrue(it >= 0, "missing: $signature") }
        val end = src.indexOf("\n$indent}", start).also { assertTrue(it >= 0, "no end for: $signature") }
        return src.substring(start, end)
    }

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
    fun `the sections and the panel never read on their own`() {
        val forbidden = listOf("awardsFor", "localDb", "withContext", "launch", "Dispatchers", "System.currentTimeMillis", "TimeZone.getDefault")
        for ((name, src) in listOf("AwardsCollection.kt" to views, "AwardDetailDialog.kt" to dialog, "AwardDetailModel.kt" to source("AwardDetailModel.kt"))) {
            for (word in forbidden) {
                assertFalse(Regex("""\b${Regex.escape(word)}\b""").containsMatchIn(src), "$name must show only what it is given: found $word")
            }
        }
        assertTrue(views.contains("TimeZone.getTimeZone(key.tzId)"), "dates use the load key's time zone")
        assertTrue(views.contains("AwardsCollectionModel.ladders(state.earned, state.progress, key.unit, tz)"))
        assertTrue(views.contains("AwardsCollectionModel.badges(state.earned, state.progress, key.unit, tz)"))
        assertTrue(views.contains("AwardDetailModel.args(id, state.earned, state.progress, key.unit, key.tzId)"),
            "the panel gets the same state, unit and zone as the sections")
    }

    @Test
    fun `a whole ladder row or badge tile opens the award's panel through History, and nothing opens a workout from the tab`() {
        assertTrue(views.contains("host.showDialog(AwardDetailDialog.create(args), AwardDetailDialog.TAG)"))
        assertEquals(1, Regex("""host\.showDialog\(""").findAll(views).count())
        assertTrue(views.contains("tappableCard(this, p, density, CARD_RADIUS_DP, { p.surfaceCardDrawable(density, CARD_RADIUS_DP) }) { open(row.id) }"))
        assertTrue(views.contains("tappableCard(this, p, density, CARD_RADIUS_DP, base) { open(tile.id) }"))
        assertEquals(2, Regex("""tappableCard\(""").findAll(views).count(), "only rows and tiles are tappable")
        assertFalse(views.contains("openWorkout("), "workouts open from the panel")
        val pip = body(views, "private fun pip(")
        assertFalse(pip.contains("tappableCard") || pip.contains("setOnClickListener") || pip.contains("isFocusable"), "pips aren't tappable on their own")
        assertFalse(Regex("""isFocusable = true|isClickable = true|setOnClickListener""").containsMatchIn(views), "only tappableCard makes things tappable")
    }

    @Test
    fun `tappable cards are focusable with press feedback and a focus ring`() {
        val tappable = body(shared, "internal fun tappableCard(", indent = "")
        assertTrue(tappable.contains("view.isClickable = true"))
        assertTrue(tappable.contains("view.isFocusable = true"))
        assertTrue(tappable.contains("view.setOnClickListener { onClick() }"))
        assertTrue(tappable.contains("PressFeedback.attachSingle(view)"))
        assertTrue(tappable.contains("addState(intArrayOf(android.R.attr.state_focused), LayerDrawable(arrayOf(base(), ring)))"))
        assertTrue(tappable.contains("setStroke((FOCUS_RING_DP * density).toInt().coerceAtLeast(1), p.textPrimary)"))
    }

    @Test
    fun `rows, tiles and panel lines are one described TalkBack stop with capped text`() {
        assertTrue(views.contains("readAsOneStop(this, row.description)"))
        assertTrue(views.contains("readAsOneStop(this, tile.description)"))
        assertTrue(dialog.contains("readAsOneStop(this, line.description)"))
        assertTrue(dialog.contains("readAsOneStop(this, panel.summary)"))
        assertFalse(views.contains("fun describe("), "one helper for one TalkBack stop: readAsOneStop")
        // readAsOneStop's KDoc no longer says its callers aren't tappable.
        assertFalse(shared.contains("neither view is tappable"))
        // Every text view caps its lines and ellipsizes, except the bar's numbers, which the bar makes room for.
        assertEquals(1, Regex("""TextView\(ctx\)""").findAll(views).count())
        assertTrue(Regex("""private fun line\([^)]*\): TextView = TextView\(ctx\)\.apply \{[^}]*maxLines = 1\s*\n\s*ellipsize = TextUtils\.TruncateAt\.END""").containsMatchIn(views))
        assertTrue(Regex("""text = bar\.text[^}]*maxLines = 1""").containsMatchIn(shared))
        assertEquals(1, Regex("""TextView\(requireContext\(\)\)""").findAll(dialog).count())
        assertTrue(Regex("""private fun text\([^)]*\): TextView = TextView\(requireContext\(\)\)\.apply \{[^}]*maxLines = 1\s*\n\s*ellipsize = TextUtils\.TruncateAt\.END""").containsMatchIn(dialog))
    }

    @Test
    fun `the panel is a History modal that opens a workout only after it closes, and closes itself without its data`() {
        assertTrue(dialog.contains("class AwardDetailDialog : HistoryModalDialog()"), "closes on weight engaged; Back closes it")
        val open = body(dialog, "private fun openWorkout(")
        val dismiss = open.indexOf("dismissAllowingStateLoss()")
        assertTrue(dismiss >= 0 && dismiss < open.indexOf("navigator?.openWorkout(sessionId)"), "the panel closes first")
        assertTrue(open.indexOf("val navigator = parentFragment as? HistoryNavigator") in 0 until dismiss, "History's navigator, taken while still attached")
        assertTrue(open.indexOf("if (repo.isWeightCurrentlyEngaged()) return") in dismiss until open.indexOf("navigator?.openWorkout"))
        assertEquals(1, Regex("""openWorkout\(sessionId\) \}""").findAll(dialog).count(), "only earned lines open a workout")
        assertTrue(dialog.contains("if (sessionId != null) {\n            tappableCard("))
        // Everything comes from the arguments; without them the panel closes.
        assertTrue(dialog.contains("val shown = readArgs(arguments)?.let { AwardDetailModel.panel(it) }"))
        assertTrue(Regex("""super\.onViewCreated\(view, savedInstanceState\)\s*(//[^\n]*\n\s*)*if \(panel == null\) dismissAllowingStateLoss\(\)""").containsMatchIn(dialog))
    }

    @Test
    fun `a badge's earlier line is a muted, described line that isn't a tappable row`() {
        val line = body(dialog, "private fun line(")
        // Only a line with a workout becomes a tappable card; the earlier line has none (the model test checks).
        assertEquals(1, Regex("""tappableCard\(""").findAll(line).count())
        assertTrue(line.contains("if (sessionId != null) {\n            tappableCard("))
        assertTrue(line.contains("} else {\n            background = p.elevatedPillDrawable(density, LINE_RADIUS_DP, interactive = false)\n        }"))
        assertFalse(Regex("""isClickable|isFocusable|setOnClickListener""").containsMatchIn(line), "no row of the panel is made clickable by hand")
        assertTrue(line.contains("AwardDetailModel.LineState.LOCKED, AwardDetailModel.LineState.EARLIER -> true"), "drawn muted")
        assertTrue(line.contains("        }\n        readAsOneStop(this, line.description)"), "read as one stop either way, after the if/else")
    }

    @Test
    fun `touch targets are at least 48 dp`() {
        for ((src, name) in listOf(views to "CARD_MIN_HEIGHT_DP", views to "BADGE_MIN_HEIGHT_DP", dialog to "TOUCH_TARGET_DP")) {
            val value = Regex("""const val $name = (\d+)""").find(src)?.groupValues?.get(1)?.toInt()
            assertTrue(value != null && value >= 48, "$name = $value")
        }
        assertTrue(views.contains("minimumHeight = host.dp(CARD_MIN_HEIGHT_DP)"))
        assertTrue(views.contains("minimumHeight = host.dp(BADGE_MIN_HEIGHT_DP)"))
        assertTrue(dialog.contains("minimumHeight = dp(TOUCH_TARGET_DP)"))
        assertTrue(dialog.contains("layoutParams = LinearLayout.LayoutParams(dp(TOUCH_TARGET_DP), dp(TOUCH_TARGET_DP))"), "the close button")
        assertTrue(dialog.contains("contentDescription = CLOSE"))
    }

    @Test
    fun `the tab's Next up bar, the sections and the panel share one progress bar`() {
        val tab = source("AwardsTab.kt")
        assertTrue(tab.contains("private fun progressBar(fraction: Float): View = awardProgressBar(ctx, p, density, fraction, BAR_RADIUS_DP)"))
        assertTrue(views.contains("awardBarRow(ctx, p, density, bar, DETAIL_SP, color, host.dp(BAR_GAP_DP))"))
        assertTrue(dialog.contains("awardBarRow(requireContext(), p, resources.displayMetrics.density, bar, TEXT_SP, p.textPrimary, dp(BAR_GAP_DP))"))
        assertTrue(shared.contains("addView(awardProgressBar(ctx, p, density, bar.fraction, THIN_BAR_RADIUS_DP),"))
        assertEquals(1, Regex("""fun awardProgressBar\(""").findAll(shared).count())
        assertFalse(views.contains("awardProgressBar(") || dialog.contains("awardProgressBar("), "bars with numbers go through awardBarRow")
    }

    @Test
    fun `every panel argument written is read back, and the close button is a focusable card`() {
        val keys = Regex("""private const val (ARG_[A-Z_]+) = """).findAll(dialog).map { it.groupValues[1] }.toList()
        assertEquals(listOf("ARG_ID", "ARG_UNIT", "ARG_TZ", "ARG_TIERS", "ARG_SESSIONS", "ARG_STARTS", "ARG_EARLIER", "ARG_PROGRESS"), keys)
        val create = body(dialog, "internal fun create(", indent = "        ")
        val read = body(dialog, "private fun readArgs(", indent = "        ")
        for (key in keys) {
            assertTrue(Regex("""put\w+\($key,""").containsMatchIn(create), "create writes $key")
            assertTrue(Regex("""get\w+\($key\)""").containsMatchIn(read), "readArgs reads $key")
        }
        val close = body(dialog, "private fun closeButton(")
        assertTrue(close.contains("tappableCard(this, p, density, CLOSE_RADIUS_DP, { p.elevatedPillDrawable(density, CLOSE_RADIUS_DP) }) { dismiss() }"))
    }

    @Test
    fun `colors come only from the palette`() {
        val hardcoded = Regex("""Color\.|0x[0-9A-Fa-f]{6,8}|"#[0-9A-Fa-f]{3,8}"""")
        for (name in listOf("AwardsCollection.kt", "AwardsCollectionModel.kt", "AwardDetailDialog.kt", "AwardDetailModel.kt")) {
            assertFalse(hardcoded.containsMatchIn(source(name)), "$name must take its colors from the palette")
        }
    }
}
