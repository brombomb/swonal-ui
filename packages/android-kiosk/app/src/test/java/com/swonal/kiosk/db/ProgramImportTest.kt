package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.sync.syncCatalog
import com.swonal.kiosk.util.CryptoCompat
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ProgramImportTest {
    @Test
    fun onlyReferencedMovementsAndWorkoutsAreAddedOnce() = runBlocking {
        val root = Files.createTempDirectory("program-import").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            db.programLibrary.definitions = ExerciseCatalog.parse(File("../../catalog/exercises.json").readText())
            val file = File(root, "upload.db")
            BundledSQLiteDriver().open(file.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                File("../../catalog/program-import-test.sql").readLines().forEach { c.execSQL(it) }
            }
            suspend fun install() = file.inputStream().use { db.importPrograms(it, file.length()) { true } }
            file.inputStream().use { input ->
                assertTrue(runCatching { db.importPrograms(input, file.length(), unlocked = { false }) { true } }.isFailure)
            }
            assertTrue(db.listExercises().isEmpty())
            assertTrue(db.programLibrary.list().isEmpty())
            suspend fun zipInstall(vararg names: String): CatalogResult {
                val archive = File(root, "package.zip")
                ZipOutputStream(archive.outputStream()).use { zip ->
                    for (name in names) {
                        zip.putNextEntry(ZipEntry(name))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                return archive.inputStream().use { db.importPrograms(it, archive.length()) { true } }
            }
            assertTrue(runCatching { zipInstall("../unsafe.db") }.isFailure)
            assertTrue(runCatching { zipInstall("one.db", "two.db") }.isFailure)
            assertTrue(db.listExercises().isEmpty())
            assertEquals(CatalogResult(1, 1, 1), zipInstall("program-library.db"))
            assertEquals("bench-press", db.listExercises().single().catalogKey)
            val user = db.createUser("Test")
            val template = db.standaloneWorkout(user.id, "w")
            assertEquals(8, template.blocks.single().items.single().targetReps)
            assertTrue(db.listPrograms(user.id).isEmpty())
            assertEquals(template.id, db.standaloneWorkout(user.id, "w").id)
            val plan = db.enrollLibraryProgram(user.id, "p")
            assertNotEquals(template.id, plan.nextActiveTemplateId())
            assertEquals(plan.nextActiveTemplateId(), db.standaloneWorkout(user.id, "w").id)
            db.withTx { it.execSQL("UPDATE exercises SET name='Edited'") }
            BundledSQLiteDriver().open(file.path).use { it.execSQL("UPDATE workouts SET title='Changed'") }
            assertEquals(CatalogResult(0, 0, 0), install())
            assertEquals("Edited", db.listExercises().single().name)
            assertEquals("Press day", db.programLibrary.workouts().single().title)
            BundledSQLiteDriver().open(file.path).use { it.execSQL("DROP VIEW set_details") }
            assertTrue(runCatching { install() }.isFailure)
            assertEquals("Test plan", db.programLibrary.list().single().name)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun catalogSyncChecksHashesRetriesAndSkipsUnchangedPlans() = runBlocking {
        val root = Files.createTempDirectory("catalog-peer").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            db.programLibrary.definitions = ExerciseCatalog.parse(File("../../catalog/exercises.json").readText())
            val fixture = File(root, "peer.db")
            BundledSQLiteDriver().open(fixture.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                File("../../catalog/program-import-test.sql").readLines().forEach { c.execSQL(it) }
            }
            val packet = File(root, "packet.zip")
            val checksum = ProgramLibrary(fixture).packageMissing(setOf("p"), packet)
            var corrupt = true
            var missing = false
            var requests = 0
            var pushed = false
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                requests++
                val req = chain.request()
                val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                val body = when {
                    req.method == "GET" -> (if (missing) "[]" else """["p"]""").toResponseBody()
                    req.url.encodedPath.endsWith("/export") -> {
                        response.header("X-Catalog-SHA256", if (corrupt) "wrong" else checksum)
                        packet.readBytes().toResponseBody()
                    }
                    else -> {
                        val bytes = Buffer().also { req.body!!.writeTo(it) }.readByteArray()
                        pushed = CryptoCompat.sha256Hex(bytes) == req.header("X-Catalog-SHA256")
                        """{"programs":1,"workouts":1,"movementsAdded":1}""".toResponseBody()
                    }
                }
                response.body(body).build()
            }.build()
            suspend fun sync() = db.syncCatalog(catalogFingerprint(if (missing) emptyList() else listOf("p")),
                client, { Request.Builder().url("https://example.test$it") }, { true })
            assertTrue(runCatching { sync() }.isFailure)
            assertTrue(db.programLibrary.programIds().isEmpty())
            corrupt = false
            assertTrue(sync())
            assertEquals(listOf("p"), db.programLibrary.programIds())
            assertEquals(1, db.listExercises().size)
            val prior = requests
            assertFalse(sync())
            assertEquals(prior, requests)
            missing = true
            assertFalse(sync())
            assertTrue(pushed)
            assertFalse(root.listFiles()!!.any { it.name.startsWith("sync-") })
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }
}
