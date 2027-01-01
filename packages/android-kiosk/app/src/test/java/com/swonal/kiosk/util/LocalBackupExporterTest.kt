package com.swonal.kiosk.util

import java.io.File

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.ProgramChange
import com.swonal.kiosk.db.ShelfEdit
import com.swonal.kiosk.db.createProgram
import com.swonal.kiosk.db.changeProgram
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.deleteProgram
import com.swonal.kiosk.db.listPrograms
import com.swonal.kiosk.db.shelf
import com.swonal.kiosk.db.state
import com.swonal.kiosk.db.exportRestoreBundle
import com.swonal.kiosk.model.SwonalJson
import kotlinx.serialization.encodeToString
import com.swonal.kiosk.engine.LocalWorkoutEngine
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class LocalBackupExporterTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `sanitizeFilename strips traversal separators control chars and falls back safely`() {
        assertEquals("swonal-workouts.csv", LocalBackupExporter.sanitizeFilename("swonal-workouts.csv", "fallback.bin"))

        val traversal = LocalBackupExporter.sanitizeFilename("../../etc/passwd", "fallback.bin")
        assertFalse(traversal.contains('/'))
        assertFalse(traversal.contains('\\'))
        assertFalse(traversal.contains(".."))
        assertTrue(traversal.isNotEmpty())

        val winPath = LocalBackupExporter.sanitizeFilename("..\\..\\evil\\dump.db", "fallback.bin")
        assertFalse(winPath.contains('\\'))
        assertFalse(winPath.contains(".."))

        val controlChars = LocalBackupExporter.sanitizeFilename("bad\u0000name\r\n\t.json", "fallback.bin")
        assertEquals("badname.json", controlChars)

        assertEquals("fallback.bin", LocalBackupExporter.sanitizeFilename(null, "fallback.bin"))
        assertEquals("fallback.bin", LocalBackupExporter.sanitizeFilename("   ", "fallback.bin"))
        assertEquals("fallback.bin", LocalBackupExporter.sanitizeFilename(".../..///", "fallback.bin"))

        val longName = "a".repeat(200) + ".csv"
        val capped = LocalBackupExporter.sanitizeFilename(longName, "fallback.csv")
        assertTrue(capped.length <= 128)
        assertTrue(capped.endsWith(".csv"))
    }

    @Test
    fun `timestampedFilename formats prefix timestamp and extension cleanly`() {
        val nowMs = 1_796_633_700_000L
        val expectedStamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        assertEquals(
            "swonal-backup-$expectedStamp.db",
            LocalBackupExporter.timestampedFilename("swonal-backup", "db", nowMs)
        )
        assertEquals(
            "swonal-workouts-$expectedStamp.csv",
            LocalBackupExporter.timestampedFilename("swonal-workouts", ".csv", nowMs)
        )
    }

    @Test
    fun `extractFilenameFromHeaders parses content-disposition and uri fallback`() {
        assertEquals(
            "swonal-backup.db",
            LocalBackupExporter.extractFilenameFromHeaders(
                mapOf("Content-Disposition" to "attachment; filename=\"swonal-backup.db\""),
                "http://127.0.0.1:53013/api/admin/backup/db"
            )
        )
        assertEquals(
            "my workouts.json",
            LocalBackupExporter.extractFilenameFromHeaders(
                mapOf("content-disposition" to "attachment; filename*=UTF-8''my%20workouts.json"),
                "http://127.0.0.1:53013/api/export/sessions.json"
            )
        )
        assertEquals(
            "sessions.csv",
            LocalBackupExporter.extractFilenameFromHeaders(
                emptyMap(),
                "http://127.0.0.1:53013/api/export/sessions.csv?userId=u1"
            )
        )
    }

    @Test
    fun `saveTextExport writes UTF-8 atomically and disambiguates collisions`() = runBlocking {
        val dir = tempDir.resolve("text-exports").toFile()
        val nowMs = 1_796_633_700_000L
        val csv = "exercise,weight,reps\nBench Press,100,8\n"

        val first = LocalBackupExporter.saveTextExportToDir(dir, "swonal-workouts", "csv", csv, nowMs).getOrThrow()
        assertTrue(first.exists())
        assertEquals(csv, first.readText(Charsets.UTF_8))

        val second = LocalBackupExporter.saveTextExportToDir(dir, "swonal-workouts", "csv", csv, nowMs).getOrThrow()
        assertTrue(second.exists())
        assertFalse(first.name == second.name)
        assertEquals(csv, second.readText(Charsets.UTF_8))

        val leftovers = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftovers.isEmpty(), "Expected no leftover .tmp files, found: $leftovers")
    }

    @Test
    fun `saveExternalStream writes bytes closes stream and enforces maxBytes`() = runBlocking {
        val dir = tempDir.resolve("downloads").toFile()
        val payload = "hello swonal backup stream".toByteArray(Charsets.UTF_8)
        val closed = AtomicBoolean(false)
        val trackedStream = object : InputStream() {
            private val delegate = ByteArrayInputStream(payload)
            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
            override fun close() {
                closed.set(true)
                delegate.close()
            }
        }

        val saved = LocalBackupExporter.saveExternalStreamToDir(
            exportDir = dir,
            suggestedFilename = "../nested/swonal-backup.db",
            body = trackedStream,
            maxBytes = 1024L
        ).getOrThrow()
        assertTrue(closed.get(), "InputStream must be closed after save")
        assertTrue(saved.exists())
        assertEquals(dir.canonicalFile, saved.parentFile?.canonicalFile)
        assertEquals(payload.decodeToString(), saved.readText(Charsets.UTF_8))

        // Exceeding maxBytes must fail and clean up temporary files
        val tooLargeDir = tempDir.resolve("downloads-oversize").toFile()
        val oversizeClosed = AtomicBoolean(false)
        val oversizeBytes = ByteArray(2048) { 0x41 }
        val oversizeStream = object : InputStream() {
            private val delegate = ByteArrayInputStream(oversizeBytes)
            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
            override fun close() {
                oversizeClosed.set(true)
                delegate.close()
            }
        }
        val result = LocalBackupExporter.saveExternalStreamToDir(
            exportDir = tooLargeDir,
            suggestedFilename = "huge.db",
            body = oversizeStream,
            maxBytes = 512L
        )
        assertTrue(result.isFailure)
        assertTrue(oversizeClosed.get(), "Oversized InputStream must still be closed")
        assertTrue(tooLargeDir.listFiles().orEmpty().isEmpty(), "No partial or temp files should remain")
    }

    @Test
    fun `saveBackupDb exports a valid readable SQLite snapshot`() = runBlocking {
        val dbPath = tempDir.resolve("source.db").toFile().absolutePath
        val exportDir = tempDir.resolve("sqlite-backups").toFile()
        val db = SwonalDatabase(dbPath)
        try {
            val engine = LocalWorkoutEngine(db)
            val createdUser = db.createUser("Backup Lifter")

            val backupFile = LocalBackupExporter.saveBackupDbToDir(exportDir, engine).getOrThrow()
            assertTrue(backupFile.exists())
            assertTrue(backupFile.length() > 0L)
            assertTrue(backupFile.name.startsWith("swonal-backup-"))
            assertTrue(backupFile.name.endsWith(".db"))

            // Verify the exported file is a real SQLite database containing our data
            val restored = SwonalDatabase(backupFile.absolutePath)
            try {
                val loaded = restored.getUserById(createdUser.id)
                assertEquals("Backup Lifter", loaded?.name)
            } finally {
                restored.close()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `restoreFromBackupFile restores both staged sqlite db and json restore bundles`(@TempDir tmpDir: File) = runBlocking {
        val sourceDbFile = File(tmpDir, "source.db")
        val targetDbFile = File(tmpDir, "target.db")
        val stagingDir = File(tmpDir, "cache")
        val exportDir = File(tmpDir, "exports")
        val sourceDb = SwonalDatabase(sourceDbFile.absolutePath)
        val targetDb = SwonalDatabase(targetDbFile.absolutePath)
        try {
            val sourceEngine = LocalWorkoutEngine(sourceDb)
            val targetEngine = LocalWorkoutEngine(targetDb)
            val lifter = sourceEngine.createUser("Restored Lifter", "#FF007A", "LB")
            val template = sourceDb.createTemplate(lifter.id, "Workout", null, emptyList())
            val program = sourceDb.createProgram(TrainingProgram(lifter.id, "Plan", listOf(listOf(template.id))))
            sourceDb.changeProgram(ProgramChange(lifter.id, program.id, "pause"))
            val deleted = sourceDb.createProgram(TrainingProgram(lifter.id, "Deleted", listOf(listOf(template.id))))
            sourceDb.deleteProgram(ProgramChange(lifter.id, deleted.id, "delete"))
            // Read after the delete: it can rewrite a run that was paused in the millisecond the other one started.
            val paused = sourceDb.listPrograms(lifter.id).single()
            assertEquals("paused", paused.state.status)
            val shelf = sourceDb.shelf(lifter.id, ShelfEdit("favorite", "catalog-program", true))

            val dbBackup = LocalBackupExporter.saveBackupDbToDir(
                exportDir = exportDir,
                engine = sourceEngine,
                stagingDir = stagingDir
            ).getOrThrow()

            // A restore may bring older program slots back, so they are checked for row sides again
            targetDb.setSetting(com.swonal.kiosk.db.SETTING_ROW_SIDES_CHECKED, "[\"plan\"]")
            val summary = LocalBackupExporter.restoreFromBackupFile(
                cacheDir = stagingDir,
                file = dbBackup,
                db = targetDb,
                engine = targetEngine
            ).getOrThrow()
            assertEquals(1, summary.users)
            assertEquals(null, targetDb.getSetting(com.swonal.kiosk.db.SETTING_ROW_SIDES_CHECKED))
            assertEquals("Restored Lifter", targetDb.getUserById(lifter.id)?.name)
            assertEquals(paused.state, targetDb.listPrograms(lifter.id).single().state)
            assertEquals(shelf, targetDb.shelf(lifter.id))
            assertEquals(deleted.id, targetDb.exportRestoreBundle().programDeletions.single().id)
            assertEquals(deleted.id, targetDb.collectSyncPushRequest().programDeletions.single().id, "the server is told")

            val json = File(tmpDir, "backup.json")
            json.writeText(SwonalJson.encodeToString(sourceDb.exportRestoreBundle()))
            val jsonTarget = SwonalDatabase(File(tmpDir, "json-target.db").absolutePath)
            try {
                LocalBackupExporter.restoreFromBackupFile(stagingDir, json, jsonTarget, LocalWorkoutEngine(jsonTarget)).getOrThrow()
                assertEquals(paused.state, jsonTarget.listPrograms(lifter.id).single().state)
                assertEquals(shelf, jsonTarget.shelf(lifter.id))
                assertEquals(deleted.id, jsonTarget.exportRestoreBundle().programDeletions.single().id)
                assertEquals(deleted.id, jsonTarget.collectSyncPushRequest().programDeletions.single().id)
            } finally {
                jsonTarget.close()
            }

            val listed = LocalBackupExporter.listBackupsInDirs(listOf(exportDir))
            assertEquals(1, listed.size)
            assertEquals(dbBackup.name, listed.first().name)
        } finally {
            sourceDb.close()
            targetDb.close()
        }
    }
}
