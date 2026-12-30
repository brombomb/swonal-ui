package com.swonal.kiosk.db

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ExerciseVideoImportTest {
    @TempDir lateinit var temp: File

    private fun pack(vararg clips: Pair<String, Int>): File = File(temp, "pack.zip").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, marker) in clips) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(byteArrayOf(0, 0, 0, 32) + "ftypisom".toByteArray() + ByteArray(32) { marker.toByte() })
                zip.closeEntry()
            }
        }
    }

    @Test fun `pack imports by stable key and preserves custom media`() = runBlocking {
        val catalog = ExerciseCatalogTest.builtIn()
        val entry = catalog.entries.first { it.key == "barbell-bicep-curl" }
        val custom = catalog.entries.first { it.key != entry.key }
        val mediaDir = File(temp, "media").apply { mkdir() }
        SwonalDatabase(File(temp, "test.db").path).use { db ->
            db.seedIfEmpty("{}", false, catalog)
            db.updateExercise(custom.id, mediaUrl = "/media/custom.mp4", updateMediaUrl = true)
            suspend fun install(marker: Int, overwrite: Boolean = false): ExerciseVideoImportResult {
                val archive = pack("animations/${entry.key}.mp4" to marker, "animations/${custom.key}.mp4" to marker,
                    "animations/unknown.mp4" to marker)
                return archive.inputStream().use { db.importExerciseVideos(it, archive.length(), mediaDir, catalog, { true }, overwrite) { true } }
            }
            assertEquals(ExerciseVideoImportResult(1, listOf(custom.key, "unknown")), install(1))
            val first = db.getExerciseById(entry.id)!!.mediaUrl!!
            db.markPushedClean(db.collectSyncPushRequest())
            db.updateExercise(entry.id, mediaUrl = first, updateMediaUrl = true)
            assertTrue(db.collectSyncPushRequest().exercises.none { it.id == entry.id })
            db.updateExercise(entry.id, notes = "Shared note")
            val shared = db.collectSyncPushRequest().exercises.single { it.id == entry.id }
            assertEquals(entry.mediaUrl, shared.mediaUrl)
            assertEquals(null, shared.videoPackMediaUrl)
            assertEquals(first, db.getExerciseById(entry.id)!!.mediaUrl)
            val backup = db.exportRestoreBundle().exercises.single { it.id == entry.id }
            assertEquals(first, backup.videoPackMediaUrl)
            SwonalDatabase(File(temp, "restore.db").path).use { restored ->
                restored.seedIfEmpty("{}", false, catalog)
                restored.applyPulledSync(SyncPullResponse(exercises = listOf(backup)), restoreLocalVideoPacks = true)
                assertEquals(first, restored.getExerciseById(entry.id)!!.mediaUrl)
            }
            assertTrue(File(mediaDir, first.substringAfterLast('/')).isFile)
            assertEquals("/media/custom.mp4", db.getExerciseById(custom.id)!!.mediaUrl)
            install(1)
            assertEquals(1, mediaDir.listFiles()!!.size)
            val original = File(mediaDir, first.substringAfterLast('/'))
            val bytes = original.readBytes()
            original.writeBytes(bytes.copyOf(12))
            assertEquals(ExerciseVideoImportResult(1, listOf(custom.key, "unknown")), install(1))
            assertTrue(original.readBytes().contentEquals(bytes))
            install(2)
            assertNotEquals(first, db.getExerciseById(entry.id)!!.mediaUrl)
            assertEquals(2, mediaDir.listFiles()!!.size)
            assertEquals(ExerciseVideoImportResult(2, listOf("unknown")), install(2, overwrite = true))
            val overwritten = db.getExerciseById(custom.id)!!.mediaUrl!!
            assertNotEquals("/media/custom.mp4", overwritten)
            assertTrue(File(mediaDir, overwritten.substringAfterLast('/')).isFile)
            assertEquals(3, mediaDir.listFiles()!!.size)
            val customShared = db.exportRestoreBundle().exercises.single { it.id == custom.id }
            assertEquals("/media/custom.mp4", customShared.mediaUrl)
            db.applyPulledSync(SyncPullResponse(exercises = listOf(customShared.copy(
                mediaUrl = "/media/form-demo-${custom.key}-${"a".repeat(64)}.mp4", updatedAtMs = Long.MAX_VALUE / 2
            ))))
            assertEquals("/media/custom.mp4", db.exportRestoreBundle().exercises.single { it.id == custom.id }.mediaUrl)
            db.updateExercise(custom.id, mediaUrl = "/media/manual.mp4", updateMediaUrl = true)
            assertEquals("/media/manual.mp4", db.getExerciseById(custom.id)!!.mediaUrl)
            assertEquals(null, db.exportRestoreBundle().exercises.single { it.id == custom.id }.videoPackMediaUrl)
        }
    }

    @Test fun `rollback removes unpublished clips and cancellation after commit preserves them`() = runBlocking {
        val catalog = ExerciseCatalogTest.builtIn()
        val entry = catalog.entries.first { it.key == "barbell-bicep-curl" }
        val mediaDir = File(temp, "media").apply { mkdir() }
        val archive = pack("animations/${entry.key}.mp4" to 1)
        SwonalDatabase(File(temp, "rollback.db").path).use { db ->
            db.seedIfEmpty("{}", false, catalog)
            var checks = 0
            var committed = 0
            val failed = runCatching { archive.inputStream().use {
                db.importExerciseVideos(it, archive.length(), mediaDir, catalog,
                    unlocked = { ++checks == 1 }, onCommitted = { committed++ }) { true }
            } }
            assertTrue(failed.isFailure)
            assertEquals(0, committed)
            assertEquals(entry.mediaUrl, db.getExerciseById(entry.id)?.mediaUrl)
            assertTrue(mediaDir.listFiles()!!.isEmpty())

            lateinit var importing: Job
            importing = launch(start = CoroutineStart.LAZY) {
                archive.inputStream().use {
                    db.importExerciseVideos(it, archive.length(), mediaDir, catalog, unlocked = { true },
                        onCommitted = { committed++; importing.cancel() }) { true }
                }
            }
            importing.start()
            importing.join()
            assertTrue(importing.isCancelled)
            assertEquals(1, committed)
            val installed = db.getExerciseById(entry.id)!!.mediaUrl!!
            assertTrue(File(mediaDir, installed.substringAfterLast('/')).isFile)
            assertNotEquals(entry.mediaUrl, installed)
        }
    }

    @Test fun `recovers interrupted publication without deleting committed media`() = runBlocking {
        val catalog = ExerciseCatalogTest.builtIn()
        val entry = catalog.entries.first { it.key == "barbell-bicep-curl" }
        val mediaDir = File(temp, "media").apply { mkdir() }
        val archive = pack("animations/${entry.key}.mp4" to 1)
        SwonalDatabase(File(temp, "recovery.db").path).use { db ->
            db.seedIfEmpty("{}", false, catalog)
            archive.inputStream().use { db.importExerciseVideos(it, archive.length(), mediaDir, catalog, { true }) { true } }
            val committed = db.getExerciseById(entry.id)!!.mediaUrl!!.substringAfterLast('/')
            val orphan = "form-demo-${entry.key}-${"a".repeat(64)}.mp4"
            File(mediaDir, orphan).writeText("orphan")
            val staging = File(temp, "video-import-crashed.tmp").apply { mkdir() }
            File(staging, "published").writeText("$orphan\n$committed\n")
            db.recoverExerciseVideoImports(mediaDir)
            db.recoverExerciseVideoImports(mediaDir)
            assertEquals(listOf(committed), mediaDir.listFiles()!!.map { it.name })
            assertTrue(!staging.exists())
        }
    }

    @Test fun `invalid archive paths are rejected`() {
        val staging = File(temp, "staging").apply { mkdir() }
        assertThrows(IllegalArgumentException::class.java) {
            readVideoPack(pack("animations/../escape.mp4" to 1), staging)
        }
    }
}
