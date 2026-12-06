package com.swonal.kiosk.social

import com.swonal.kiosk.model.SwonalJson
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The retract-orphans body fails closed: a typo can never turn into "retract every orphan". */
class RetractOrphansRequestTest {

    private fun parse(json: String) = RetractOrphansRequest.parse(SwonalJson.parseToJsonElement(json).jsonObject)

    private fun refused(json: String) {
        assertThrows(IllegalArgumentException::class.java) { parse(json) }
    }

    @Test
    fun `anything but an explicit false is a dry run`() {
        assertTrue(parse("{}").dryRun)
        assertTrue(parse("""{"dryRun":true}""").dryRun)
        assertTrue(parse("""{"dryRun":"no"}""").dryRun)
        assertTrue(parse("""{"dryRun":0}""").dryRun)
        assertTrue(parse("""{"dryRun":null}""").dryRun)
        assertNull(parse("{}").sessionIds)
    }

    @Test
    fun `a real run needs a non-empty sessionIds array`() {
        refused("""{"dryRun":false}""")
        refused("""{"dryRun":false,"sessionIds":[]}""")
        refused("""{"dryRun":false,"sessionIds":"abc"}""")
        refused("""{"dryRun":false,"sessionIds":["abc",""]}""")
        refused("""{"dryRun":false,"sessionIds":["abc",1]}""")
        val ok = parse("""{"dryRun":false,"sessionIds":[" abc ","def"]}""")
        assertEquals(false, ok.dryRun)
        assertEquals(setOf("abc", "def"), ok.sessionIds)
    }

    @Test
    fun `a misspelled field is refused, not ignored`() {
        refused("""{"dryRun":false,"sessionIDs":["abc"]}""")
        refused("""{"dryRun":false,"session_ids":["abc"]}""")
        refused("""{"dryrun":false}""")
    }

    @Test
    fun `eventIds must be hex event ids`() {
        refused("""{"dryRun":false,"sessionIds":["a"],"eventIds":["xyz"]}""")
        refused("""{"dryRun":false,"sessionIds":["a"],"eventIds":"${"ab".repeat(32)}"}""")
        val id = "AB".repeat(32)
        assertEquals(setOf(id.lowercase()), parse("""{"dryRun":false,"sessionIds":["a"],"eventIds":["$id"]}""").eventIds)
    }
}
