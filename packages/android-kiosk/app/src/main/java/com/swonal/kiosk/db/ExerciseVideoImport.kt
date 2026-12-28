package com.swonal.kiosk.db

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.FileOutputStream
import androidx.sqlite.SQLiteConnection
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

internal const val MAX_VIDEO_PACK_BYTES = 128L * 1024 * 1024
private const val MAX_CLIPS = 256
private const val MAX_CLIP_BYTES = 4L * 1024 * 1024
private val clipPath = Regex("animations/([a-z0-9]+(?:-[a-z0-9]+)*)\\.mp4")

@Serializable
internal data class ExerciseVideoImportResult(val imported: Int, val skipped: List<String>)

internal fun videoDestination(key: String, bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    return "form-demo-$key-$digest.mp4"
}

internal fun isVideoPackMedia(url: String?): Boolean =
    url?.matches(Regex("/media/form-demo-[a-z0-9]+(?:-[a-z0-9]+)*-[a-f0-9]{64}\\.mp4")) == true

internal fun canImportVideo(key: String, current: String?, stock: String?): Boolean =
    current.isNullOrBlank() || (stock != null && current == stock && stock.endsWith(".svg")) ||
        current == "/media/program-$key.mp4" ||
        current?.matches(Regex("/media/form-demo-${Regex.escape(key)}-[a-f0-9]{64}\\.mp4")) == true

/** Validate all entries before publishing media or changing exercise rows. */
internal fun readVideoPack(archive: File, staging: File): Map<String, File> = ZipFile(archive).use { zip ->
    require(zip.size() in 1..MAX_CLIPS) { "Choose a ZIP with 1–256 animations." }
    val clips = linkedMapOf<String, File>()
    var total = 0L
    for (entry in zip.entries()) {
        val key = clipPath.matchEntire(entry.name)?.groupValues?.get(1)
        require(key != null && key.length <= 128 && key !in clips && entry.size in 32..MAX_CLIP_BYTES) {
            "Invalid or duplicate animation entry."
        }
        total += entry.size
        require(total <= MAX_VIDEO_PACK_BYTES) { "Animations exceed 128 MiB." }
        val file = File(staging, "clip-${clips.size}")
        var written = 0L
        val crc = CRC32()
        zip.getInputStream(entry).use { input ->
            file.outputStream().use { out ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    written += count
                    require(written <= entry.size) { "Invalid animation size." }
                    crc.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                }
            }
        }
        require(written == entry.size && crc.value == entry.crc) { "Corrupt animation." }
        DataInputStream(file.inputStream()).use {
            it.readInt()
            require(it.readInt() == 0x66747970) { "Expected MP4 animation." }
        }
        clips[key] = file
    }
    clips
}

private fun recoverVideoImports(
    db: SQLiteConnection,
    mediaDir: File,
    active: File? = null,
    deleteOrphans: Boolean = false
) {
    val stagingDirs = mediaDir.parentFile?.listFiles().orEmpty().filter {
        it != active && it.isDirectory && it.name.startsWith("video-import-") && it.name.endsWith(".tmp")
    }
    for (staging in stagingDirs) {
        val journal = File(staging, "published")
        if (!journal.isFile) {
            // Only remove unjournaled staging dirs during startup recovery before imports are
            // accepted; another concurrent HTTP/HTTPS import may still be staging its archive.
            if (deleteOrphans) staging.deleteRecursively()
            continue
        }
        for (name in journal.readLines()) {
            if (!isVideoPackMedia("/media/$name")) continue
            val sql = "SELECT 1 FROM exercises WHERE video_pack_media_url = ? OR media_url = ? LIMIT 1"
            val referenced = db.prepare(sql).useStmt {
                it.bindText(1, "/media/$name")
                it.bindText(2, "/media/$name")
                it.step()
            }
            if (!referenced) check(!File(mediaDir, name).exists() || File(mediaDir, name).delete())
        }
        staging.deleteRecursively()
    }
}

internal suspend fun SwonalDatabase.recoverExerciseVideoImports(
    mediaDir: File,
    deleteOrphans: Boolean = false
) = withTx { db ->
    recoverVideoImports(db, mediaDir, deleteOrphans = deleteOrphans)
}

private suspend fun stageVideoArchive(input: InputStream, size: Long, archive: File) {
    archive.outputStream().use { out ->
        val buffer = ByteArray(64 * 1024)
        var left = size
        while (left > 0) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            require(count > 0) { "Incomplete video pack." }
            out.write(buffer, 0, count)
            left -= count
        }
    }
}

private fun publishVideoClip(clip: File, dest: File, staging: File) {
    dest.parentFile?.mkdirs()
    if (!dest.exists()) {
        FileOutputStream(File(staging, "published"), true).use { journal ->
            journal.write((dest.name + "\n").toByteArray())
            journal.fd.sync()
        }
        check(clip.renameTo(dest))
    } else {
        require(dest.isFile) { "Conflicting video file." }
        // A digest filename identifies the validated bytes. Repair a truncated copy atomically.
        if (!dest.readBytes().contentEquals(clip.readBytes())) check(clip.renameTo(dest))
    }
}

internal suspend fun SwonalDatabase.importExerciseVideos(
    input: InputStream, size: Long, mediaDir: File, catalog: BuiltInExerciseCatalog?,
    unlocked: () -> Boolean, overwriteExistingMedia: Boolean = false,
    onCommitted: () -> Unit = {}, authorized: suspend () -> Boolean
): ExerciseVideoImportResult = withContext(Dispatchers.IO) {
    require(size in 1..MAX_VIDEO_PACK_BYTES)
    val staging = File.createTempFile("video-import-", ".tmp", mediaDir.parentFile).apply {
        check(delete() && mkdir())
    }
    try {
        val archive = File(staging, "pack.zip")
        stageVideoArchive(input, size, archive)
        val clips = readVideoPack(archive, staging)
        val stock = catalog?.entries.orEmpty().associate { it.key to it.mediaUrl }
        require(authorized()) { "Authentication required." }
        val result = withTx(afterCommit = { onCommitted() }) { db ->
            require(unlocked()) { "Kiosk is locked." }
            recoverVideoImports(db, mediaDir, staging)
            val skipped = mutableListOf<String>()
            var imported = 0
            for ((key, clip) in clips) {
                val candidates = db.prepare("SELECT id, COALESCE(video_pack_media_url, media_url) FROM exercises WHERE catalog_key = ? AND deleted_at_ms IS NULL").useStmt { s ->
                    s.bindText(1, key)
                    buildList {
                        while (s.step()) add(s.getText(0) to if (s.isNull(1)) null else s.getText(1))
                    }
                }
                val match = candidates.singleOrNull()
                if (match == null || (!overwriteExistingMedia && !canImportVideo(key, match.second, stock[key]))) {
                    skipped.add(key)
                    continue
                }
                val dest = File(mediaDir, videoDestination(key, clip.readBytes()))
                publishVideoClip(clip, dest, staging)
                val url = "/media/${dest.name}"
                if (match.second != url) {
                    // This local media file cannot be played on a peer until it imports its own copy.
                    // Leave the shared URL, timestamp and dirty flag untouched.
                    db.prepare("UPDATE exercises SET video_pack_media_url = ? WHERE id = ?").useStmt { s ->
                        s.bindText(1, url)
                        s.bindText(2, match.first)
                        s.step()
                    }
                }
                imported++
            }
            require(unlocked()) { "Kiosk is locked." }
            ExerciseVideoImportResult(imported, skipped)
        }
        result
    } finally {
        // Recovery must share the DB lock with HTTP and HTTPS importers. An importer
        // that raced us may already have committed a reference to the same digest.
        if (File(staging, "published").isFile) {
            withContext(NonCancellable) {
                runCatching { recoverExerciseVideoImports(mediaDir) }
            }
        } else {
            staging.deleteRecursively()
        }
    }
}
