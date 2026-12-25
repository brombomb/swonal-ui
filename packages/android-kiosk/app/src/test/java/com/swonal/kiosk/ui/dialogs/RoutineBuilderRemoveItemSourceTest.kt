package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show the routine builder, so this guards its source: an item with per-set targets (from a
 * training program) returns early from the row builder, and must still offer Remove as every other item does.
 */
class RoutineBuilderRemoveItemSourceTest {

    private val source =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/RoutineBuilderDialog.kt").readText().replace("\r\n", "\n")

    @Test
    fun `an item with per-set targets offers Remove in a block of two or more`() {
        val perSetRow = source.substringAfter("if (item.setTargets != null) {", "").substringBefore("return@itemLoop", "")
        assertTrue(perSetRow.contains("if (blk.items.size > 1) {"))
        assertTrue(perSetRow.substringAfter("if (blk.items.size > 1) {", "").substringBefore("} else {", "").contains("makeRemoveItemPill(blk, iIdx)"))
    }

    @Test
    fun `both rows use the one Remove pill`() {
        assertEquals(2, Regex("""addView\(makeRemoveItemPill\(blk, iIdx\)\)""").findAll(source).count())
        assertEquals(1, Regex("""makePillButton\("Remove"\)""").findAll(source).count())
        assertTrue(source.substringAfter("private fun makeRemoveItemPill", "").substringBefore("}.apply {", "").contains("if (!doubleTap && blk.items.size > 1 && iIdx in blk.items.indices) {"))
    }

    @Test
    fun `a double tap can't also remove the item that moved up`() {
        val pill = source.substringAfter("private fun makeRemoveItemPill", "").substringBefore("}.apply {", "")
        assertTrue(pill.contains("val doubleTap = SystemClock.uptimeMillis() - lastItemRemovedAtMs < REMOVE_ITEM_GUARD_MS"))
        // The guard starts once the new rows are drawn, only after a real removal, and lives on the dialog, not on
        // the pill they replace.
        val removal = pill.substringAfter("iIdx in blk.items.indices) {", "").substringBefore("\n        }", "")
        assertTrue(removal.substringAfter("renderBlocks()", "").contains("lastItemRemovedAtMs = SystemClock.uptimeMillis()"))
        val guardMs = Regex("""REMOVE_ITEM_GUARD_MS = (\d+)L""").find(source)?.groupValues?.get(1)?.toLong()
        assertTrue(guardMs != null && guardMs in 300L..1000L, "longer than a double tap, not in the way of deliberate taps: $guardMs")
        assertTrue(source.contains("\n    private var lastItemRemovedAtMs = 0L\n"))
    }

    @Test
    fun `the Remove pill is a 48dp touch target`() {
        val pill = source.substringAfter("private fun makeRemoveItemPill", "").substringBefore("private fun ", "")
        assertTrue(pill.contains("LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))"))
    }
}
