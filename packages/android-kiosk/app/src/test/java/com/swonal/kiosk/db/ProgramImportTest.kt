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
import java.util.zip.ZipInputStream
import java.io.ByteArrayInputStream
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ProgramImportTest {
    @Test
    fun onlyVerifiedDemosCanUpgradeLegacyFiles() {
        val dir = Files.createTempDirectory("demo-upgrade").toFile()
        try {
            val old = File(dir, "swonal-form-20261213/bench-press.mp4")
            old.parentFile!!.mkdirs()
            old.writeBytes(ByteArray(64) { 1 })
            val clip = File(dir, "candidate.mp4")
            clip.writeBytes(ByteArray(64) { 2 })
            val pair = DemoUpgrade(CryptoCompat.sha256Hex(old.readBytes()), CryptoCompat.sha256Hex(clip.readBytes()))
            val url = "/media/swonal-form-20261213/bench-press.mp4"
            assertTrue(pair.matches("bench-press", url, dir, clip))
            assertFalse(pair.matches("bench-press", "/media/own.mp4", dir, clip))
            assertFalse(pair.matches("bench-press", url, dir, old))
            assertFalse(ProgramImport.rules.demoUpgrades.getValue("bench-press").matches("bench-press", url, dir, clip))
            val dest = File(dir, "program-bench-press.mp4")
            old.copyTo(dest)
            assertFalse(pair.matches("bench-press", url, dir, clip))
            clip.copyTo(dest, overwrite = true)
            assertTrue(pair.matches("bench-press", url, dir, clip))
            clip.copyTo(old, overwrite = true)
            assertFalse(pair.matches("bench-press", url, dir, clip))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun newMovementsAreExecutableAndRequireCompatibleCableSetup() = runBlocking {
        val root = Files.createTempDirectory("new-movements").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            db.programLibrary.definitions = ExerciseCatalog.parse(File("../../catalog/exercises.json").readText())
            val file = File(root, "upload.db")
            BundledSQLiteDriver().open(file.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                for (fixture in listOf("program-import-test", "program-custom-test")) {
                    File("../../catalog/$fixture.sql").readLines().forEach { c.execSQL(it) }
                }
                c.execSQL("UPDATE movements SET accessory='Rope' WHERE id='curl'")
            }
            suspend fun install() = file.inputStream().use { db.importPrograms(it, file.length()) { true } }
            assertTrue(runCatching { install() }.isFailure)
            assertTrue(db.listExercises().isEmpty())
            BundledSQLiteDriver().open(file.path).use { it.execSQL("UPDATE movements SET accessory='Handles' WHERE id='curl'") }
            suspend fun animated(key: String, version: Int): CatalogResult {
                val archive = File(root, "clips.zip")
                ZipOutputStream(archive.outputStream()).use { zip ->
                    zip.putNextEntry(ZipEntry("program-library.db"))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("animations/$key.mp4"))
                    zip.write(byteArrayOf(0, 0, 0, 32) + "ftypisom".toByteArray() + ByteArray(32) { version.toByte() })
                    zip.closeEntry()
                }
                return archive.inputStream().use { db.importPrograms(it, archive.length()) { true } }
            }
            assertTrue(runCatching { animated("unreferenced", 1) }.isFailure)
            assertEquals(CatalogResult(1, 1, 3), animated("neutral-curl", 1))
            assertEquals(CatalogResult(0, 0, 0), animated("neutral-curl", 2))
            assertEquals(1, File(root, "media/program-neutral-curl.mp4").readBytes().last().toInt())
            db.withTx { it.execSQL("UPDATE exercises SET media_url='/media/own.svg' WHERE name='Wall Reach'") }
            assertEquals(CatalogResult(0, 0, 0), animated("imported-77616c6c", 1))
            assertFalse(File(root, "media/program-imported-77616c6c.mp4").exists())
            assertEquals(CatalogResult(0, 0, 0), animated("bench-press", 1))
            val exercises = db.listExercises()
            assertEquals("/media/program-bench-press.mp4", exercises.single { it.catalogKey == "bench-press" }.mediaUrl)
            val curl = exercises.single { it.catalogKey == "neutral-curl" }
            assertEquals("Keep wrists straight", curl.notes)
            assertEquals("HANDLES", curl.accessory)
            assertEquals("/media/program-neutral-curl.mp4", curl.mediaUrl)
            val reach = exercises.single { it.catalogKey == "imported-77616c6c" }
            assertEquals("BODYWEIGHT", reach.accessory)
            assertEquals("/media/own.svg", reach.mediaUrl)
            val items = db.standaloneWorkout(db.createUser("Test").id, "w").blocks.flatMap { it.items }
            assertEquals(listOf(curl.id, reach.id), items.drop(1).map { it.exerciseId })
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun sharedWorkoutPreservesCommasInProgramNames() = runBlocking {
        val root = Files.createTempDirectory("program-memberships").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            BundledSQLiteDriver().open(requireNotNull(db.programLibrary.file).path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                File("../../catalog/program-import-test.sql").readLines().forEach { c.execSQL(it) }
                c.execSQL("INSERT INTO programs VALUES ('q','Power, Plus','','Beginner',1,1,'test',NULL)")
                c.execSQL("INSERT INTO program_workouts VALUES ('q',1,1,1,'other','w','Press day',120)")
            }
            val workout = db.programLibrary.workouts().single()
            assertEquals(setOf("Test plan", "Power, Plus"), workout.programNames.toSet())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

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
            assertTrue(db.deleteTemplate(template.id))
            val replacement = db.standaloneWorkout(user.id, "w")
            assertNotEquals(template.id, replacement.id)
            assertEquals(replacement.id, db.standaloneWorkout(user.id, "w").id)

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
    fun rejectsUnrunnablePositionsAndUnresolvedMovementKeys() = runBlocking {
        val root = Files.createTempDirectory("invalid-program").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            db.programLibrary.definitions = ExerciseCatalog.parse(File("../../catalog/exercises.json").readText())
            val fixture = File(root, "upload.db")
            BundledSQLiteDriver().open(fixture.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                File("../../catalog/program-import-test.sql").readLines().forEach { c.execSQL(it) }
                c.execSQL("UPDATE workout_sets SET position=3 WHERE workout_id='w'")
            }
            suspend fun install() = fixture.inputStream().use { db.importPrograms(it, fixture.length()) { true } }
            assertTrue(runCatching { install() }.isFailure)
            assertTrue(db.programLibrary.list().isEmpty())
            BundledSQLiteDriver().open(fixture.path).use { c ->
                c.execSQL("UPDATE workout_sets SET position=1 WHERE workout_id='w'")
            }
            val custom = db.createExercise("Bench Press", "Chest")
            assertTrue(runCatching { install() }.isFailure)
            assertTrue(db.programLibrary.list().isEmpty())
            assertEquals(listOf(custom.id), db.listExercises().map { it.id })
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun failedMovementCommitRestoresPreviousCatalogAndClips() = runBlocking {
        val root = Files.createTempDirectory("catalog-rollback").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            db.programLibrary.definitions = ExerciseCatalog.parse(File("../../catalog/exercises.json").readText())
            val fixture = File(root, "upload.db")
            BundledSQLiteDriver().open(fixture.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                File("../../catalog/program-import-test.sql").readLines().forEach { c.execSQL(it) }
            }
            fixture.inputStream().use { db.importPrograms(it, fixture.length()) { true } }
            val installed = requireNotNull(db.programLibrary.file).readBytes()
            BundledSQLiteDriver().open(fixture.path).use { c ->
                c.execSQL("INSERT INTO programs VALUES ('p2','Second','','Beginner',1,1,'test',NULL)")
                c.execSQL("INSERT INTO program_workouts VALUES ('p2',1,1,1,'slot','unused','Push-Up',120)")
            }
            // The exercise insert succeeds, but COMMIT must fail after the catalog rename.
            db.withTx { c ->
                c.execSQL("CREATE TABLE commit_parent(id INTEGER PRIMARY KEY)")
                c.execSQL("CREATE TABLE commit_child(id INTEGER REFERENCES commit_parent(id) DEFERRABLE INITIALLY DEFERRED)")
                c.execSQL("CREATE TRIGGER fail_commit AFTER INSERT ON exercises WHEN NEW.catalog_key='push-up' BEGIN INSERT INTO commit_child VALUES(1); END")
            }
            val archive = File(root, "upload.zip")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("program-library.db"))
                fixture.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("animations/push-up.mp4"))
                zip.write(byteArrayOf(0, 0, 0, 32) + "ftypisom".toByteArray() + ByteArray(32))
                zip.closeEntry()
            }
            assertTrue(runCatching { archive.inputStream().use { db.importPrograms(it, archive.length()) { true } } }.isFailure)
            assertArrayEquals(installed, requireNotNull(db.programLibrary.file).readBytes())
            assertEquals(listOf("p"), db.programLibrary.programIds())
            assertEquals(listOf("bench-press"), db.listExercises().map { it.catalogKey })
            assertFalse(File(root, "media/program-push-up.mp4").exists())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun interruptedPublicationRecoversAccordingToDurableCommitMarker() = runBlocking {
        val root = Files.createTempDirectory("catalog-restart").toFile()
        val path = File(root, "personal.db").path
        try {
            for (committed in listOf(false, true)) {
                val marker = if (committed) "committed" else "interrupted"
                val catalog = File(root, "program-library.db")
                catalog.writeText("new catalog")
                val journal = File(root, ".catalog-import-recovery").apply { mkdir() }
                File(journal, "previous.db").writeText("old catalog")
                File(journal, "marker").writeText("$marker\ntrue\n")
                File(journal, "installed-clip-new").createNewFile()
                val media = File(root, "media").apply { mkdirs() }
                val newClip = File(media, "program-new.mp4").apply { writeText("new") }
                val existingClip = File(media, "program-existing.mp4").apply { writeText("existing") }
                if (committed) SwonalDatabase(path).use { it.setSetting("program_catalog_import_commit_id", marker) }
                SwonalDatabase(path).use { db ->
                    repeat(2) { db.recoverPendingCatalogImport() }
                }
                assertEquals(if (committed) "new catalog" else "old catalog", catalog.readText())
                assertEquals(committed, newClip.exists())
                assertEquals("existing", existingClip.readText())
                assertFalse(journal.exists())
            }
        } finally { root.deleteRecursively() }
    }

    @Test
    fun recoveryDiscardsUnpublishedStagingWithoutTouchingInstalledCatalog() = runBlocking {
        val root = Files.createTempDirectory("catalog-unpublished").toFile()
        SwonalDatabase(File(root, "personal.db").path).use { db ->
            try {
                val catalog = File(root, "program-library.db").apply { writeText("installed") }
                val staging = File(root, ".catalog-import-recovery").apply { mkdir() }
                File(staging, "upload.db").writeText("partial upload")
                val retired = File(root, ".catalog-import-cleanup-${java.util.UUID.randomUUID()}").apply { mkdir() }
                File(retired, "previous.db").writeText("old backup")
                db.recoverPendingCatalogImport()
                assertEquals("installed", catalog.readText())
                assertFalse(staging.exists())
                assertFalse(retired.exists())
            } finally { root.deleteRecursively() }
        }
    }

    @Test
    fun failedCatalogRecoveryKeepsCoreStartupAvailableAndHidesCatalog() = runBlocking {
        val root = Files.createTempDirectory("failed-catalog-recovery").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            val catalog = requireNotNull(db.programLibrary.file)
            BundledSQLiteDriver().open(catalog.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                File("../../catalog/program-import-test.sql").readLines().forEach { c.execSQL(it) }
            }
            assertTrue(db.programLibrary.programIds().isNotEmpty())
            val lifter = db.createUser("Standalone lifter")
            val journal = requireNotNull(db.programLibrary.recoveryJournal).apply { mkdir() }
            File(journal, "marker").writeText("interrupted\ntrue\n")
            // A missing previous.db reliably reproduces a failed recovery copy.
            val engine = com.swonal.kiosk.engine.LocalWorkoutEngine(db)
            engine.initialize("{}", includeDemoUsersAndRoutines = false)
            assertEquals(lifter.id, engine.getSessionState().activeUserId)
            assertTrue(db.programLibrary.programIds().isEmpty())
            assertTrue(db.programLibrary.list().isEmpty())
            assertTrue(db.programLibrary.workouts().isEmpty())
            assertTrue(journal.exists())
            assertTrue(runCatching { db.programLibrary.packageMissing(setOf("p"), File(root, "export.zip")) }.isFailure)
            catalog.copyTo(File(journal, "previous.db"))
            db.recoverPendingCatalogImport()
            assertFalse(journal.exists())
            assertTrue(db.programLibrary.programIds().isNotEmpty())
            assertTrue(db.programLibrary.list().isNotEmpty())
            assertTrue(db.programLibrary.workouts().isNotEmpty())
        } finally { db.close(); root.deleteRecursively() }
    }

    @Test
    fun authorizationDenialsAreDistinctFromCatalogValidationFailures() = runBlocking {
        val root = Files.createTempDirectory("catalog-auth-denial").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            db.programLibrary.definitions = ExerciseCatalog.parse(File("../../catalog/exercises.json").readText())
            val input = File(root, "upload.db")
            BundledSQLiteDriver().open(input.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                File("../../catalog/program-import-test.sql").readLines().forEach { c.execSQL(it) }
            }
            val before = runCatching { input.inputStream().use { db.importPrograms(it, input.length()) { false } } }
            assertTrue(before.exceptionOrNull() is ProgramWriteDenied)
            val atCommit = runCatching { input.inputStream().use {
                db.importPrograms(it, input.length(), unlocked = { false }) { true }
            } }
            assertTrue(atCommit.exceptionOrNull() is ProgramWriteDenied)
            assertFalse(requireNotNull(db.programLibrary.file).exists())
            assertTrue(db.listExercises().isEmpty())
        } finally { db.close(); root.deleteRecursively() }
    }

    @Test
    fun startupRecoveryWaitsForAnActiveCatalogPublication() = runBlocking {
        val root = Files.createTempDirectory("catalog-startup-lock").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            val catalog = File(root, "program-library.db").apply { writeText("new catalog") }
            val journal = File(root, ".catalog-import-recovery").apply { mkdir() }
            File(journal, "previous.db").writeText("old catalog")
            File(journal, "marker").writeText("interrupted\ntrue\n")
            db.programLibrary.importing.lock()
            val started = CompletableDeferred<Unit>()
            val job = launch {
                started.complete(Unit)
                com.swonal.kiosk.engine.LocalWorkoutEngine(db).initialize("{}", includeDemoUsersAndRoutines = false)
            }
            try {
                started.await()
                kotlinx.coroutines.delay(100)
                assertTrue(job.isActive)
                assertEquals("new catalog", catalog.readText())
                assertTrue(journal.exists())
            } finally { db.programLibrary.importing.unlock() }
            withTimeout(5000) { job.join() }
            assertEquals("old catalog", catalog.readText())
            assertFalse(journal.exists())
        } finally { db.close(); root.deleteRecursively() }
    }

    @Test
    fun catalogSyncPartitionsAnAggregateOverTheClipLimit() = runBlocking {
        val root = Files.createTempDirectory("catalog-partitions").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            val catalog = requireNotNull(db.programLibrary.file)
            val media = requireNotNull(db.programLibrary.mediaDir).apply { mkdirs() }
            BundledSQLiteDriver().open(catalog.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                for (program in 1..2) {
                    c.execSQL("INSERT INTO programs VALUES ('p$program','Plan $program','','Beginner',1,1,'test',NULL)")
                    c.execSQL("INSERT INTO workouts(id,title) VALUES ('w$program','Workout $program')")
                    c.execSQL("INSERT INTO program_workouts VALUES ('p$program',1,1,1,'slot','w$program','Workout',120)")
                    val count = if (program == 1) 128 else 129
                    for (position in 1..count) {
                        val key = "move-$program-$position"
                        c.execSQL("INSERT INTO movements(id,name) VALUES ('$key','Move $program $position')")
                        c.execSQL("INSERT INTO movement_matches VALUES ('$key','$key','Move','name')")
                        c.execSQL("INSERT INTO workout_sets(workout_id,position,movement_id,reps,prescription_json) VALUES ('w$program',$position,'$key',8,'{}')")
                        File(media, "program-$key.mp4").writeBytes(ByteArray(64))
                    }
                }
            }
            val clipCounts = mutableListOf<Int>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val body = if (req.method == "GET") "[]" else {
                    val bytes = Buffer().also { req.body!!.writeTo(it) }.readByteArray()
                    assertEquals(CryptoCompat.sha256Hex(bytes), req.header("X-Catalog-SHA256"))
                    val clips = ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                        generateSequence { zip.nextEntry }.count { it.name.startsWith("animations/") }
                    }
                    clipCounts.add(clips)
                    """{"programs":1,"workouts":1,"movementsAdded":1}"""
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            assertFalse(db.syncCatalog(catalogFingerprint(emptyList()), client,
                { Request.Builder().url("https://example.test$it") }, { true }))
            assertEquals(listOf(128, 129), clipCounts)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun cancelledCatalogTransferReleasesTheImportLock() = runBlocking {
        val root = Files.createTempDirectory("catalog-cancel").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            val started = CompletableDeferred<Unit>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                started.complete(Unit)
                while (!chain.call().isCanceled()) Thread.sleep(10)
                throw IOException("Cancelled")
            }.build()
            val job = launch {
                db.syncCatalog(catalogFingerprint(listOf("remote")), client,
                    { Request.Builder().url("https://example.test$it") }, { true })
            }
            withTimeout(5000) { started.await() }
            withTimeout(5000) { job.cancelAndJoin() }
            assertTrue(db.programLibrary.importing.tryLock())
            db.programLibrary.importing.unlock()
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun catalogSyncNotifiesAfterACommittedPartitionEvenIfTheNextFails() = runBlocking {
        val root = Files.createTempDirectory("catalog-partial-download").toFile()
        val db = SwonalDatabase(File(root, "personal.db").path)
        try {
            db.programLibrary.definitions = ExerciseCatalog.parse(File("../../catalog/exercises.json").readText())
            val fixture = File(root, "peer.db")
            BundledSQLiteDriver().open(fixture.path).use { c ->
                ProgramImport.rules.schema.forEach { c.execSQL(it) }
                c.execSQL("PRAGMA user_version=3")
                File("../../catalog/program-import-test.sql").readLines().forEach { c.execSQL(it) }
                c.execSQL("INSERT INTO programs VALUES ('p2','Second','','Beginner',1,1,'test',NULL)")
                c.execSQL("INSERT INTO program_workouts VALUES ('p2',1,1,1,'slot','unused','Push-Up',120)")
            }
            val packet = File(root, "packet.zip")
            val checksum = ProgramLibrary(fixture).packageMissing(setOf("p"), packet)
            val notifications = mutableListOf<List<String>>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK")
                val body = if (req.method == "GET") {
                    response.code(200)
                    """["p","p2"]""".toResponseBody()
                } else {
                    val requestBody = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
                    when (requestBody) {
                        """["p","p2"]""" -> { response.code(413); "{}".toResponseBody() }
                        """["p"]""" -> {
                            response.code(200).header("X-Catalog-SHA256", checksum)
                            packet.readBytes().toResponseBody()
                        }
                        else -> { response.code(500); "{}".toResponseBody() }
                    }
                }
                response.body(body).build()
            }.build()
            val result = runCatching {
                db.syncCatalog(catalogFingerprint(listOf("p", "p2")), client,
                    { Request.Builder().url("https://example.test$it") }, { true },
                    onPartitionCommitted = { notifications.add(db.listExercises().map { it.catalogKey.orEmpty() }) })
            }
            assertTrue(result.isFailure)
            assertEquals(listOf("p"), db.programLibrary.programIds())
            assertEquals(listOf(listOf("bench-press")), notifications)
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
