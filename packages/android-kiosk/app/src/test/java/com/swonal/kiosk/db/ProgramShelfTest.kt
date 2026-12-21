package com.swonal.kiosk.db

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ProgramShelfTest {
    @Test fun sharedEditsAndSyncAreIsolatedAndRevisionSafe() = runBlocking {
        val dir = Files.createTempDirectory("shelves").toFile()
        val db = SwonalDatabase(dir.resolve("personal.db").path)
        try {
            val a = db.createUser("First").id
            val b = db.createUser("Second").id
            val labels = arrayOf("Advanced","12 wk","4/wk","Strength","Get Lean","30 min","Upper Body","No straps")
            val original = ProgramShelf(a, listOf("trainer"), filters=shelfFilters(labels))
            assertArrayEquals(labels, original.labels())
            val merged = db.shelf(a, ShelfEdit("merge", stars=listOf("phone"), filters=mapOf("Length" to "4"))) { original }
            assertEquals(listOf("trainer","phone"), merged.stars)
            assertEquals("12", merged.filters["Length"])
            val old = db.collectSyncPushRequest()
            db.shelf(a, ShelfEdit("favorite","phone",false))
            db.shelf(a, ShelfEdit("filter",filters=mapOf("Days/week" to "3")))
            repeat(22) { db.shelf(a,ShelfEdit("view","p$it")) }
            val last = db.shelf(a, ShelfEdit("view","p10"))
            assertEquals("p10",last.recent.first())
            assertEquals(20,last.recent.distinct().size)
            db.markPushedClean(old)
            db.applyPulledSync(SyncPullResponse(programShelves=listOf(merged)))
            assertEquals(last,db.collectSyncPushRequest().programShelves.single())
            assertEquals(ProgramShelf(b),db.shelf(b))
            val remote = last.copy(updatedAtMs=last.updatedAtMs+1, stars=listOf("new"))
            db.applyPulledSync(SyncPullResponse(programShelves=listOf(remote)))
            assertEquals(remote,db.shelf(a))
            assertTrue(db.collectSyncPushRequest().programShelves.isEmpty())
            assertTrue(db.shelf(a,ShelfEdit("reset")).filters.isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
