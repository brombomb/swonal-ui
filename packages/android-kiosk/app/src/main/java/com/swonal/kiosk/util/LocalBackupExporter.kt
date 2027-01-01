package com.swonal.kiosk.util

import android.content.Context
import com.swonal.kiosk.db.RestoreBundleDto
import com.swonal.kiosk.db.SETTING_ROW_SIDES_CHECKED
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.exportRestoreBundle
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Native on-device exporter for SQLite DB backups, CSV/JSON workout exports,
 * and external download streams.
 *
 * Strictly Android 6.0 (API 23) compatible — uses [SimpleDateFormat] with [Locale.US]
 * instead of `java.time.*`.
 */
object LocalBackupExporter {

    const val DEFAULT_MAX_EXTERNAL_BYTES: Long = 256L * 1024L * 1024L
    private const val BACKUPS_DIR_NAME = "backups"
    private const val MAX_FILENAME_LENGTH = 128

    /**
     * Returns a persistent writable directory for exported backups:
     * prefers app-scoped external storage (`getExternalFilesDir("backups")`),
     * falling back to internal `filesDir/backups`.
     */
    fun resolveExportDir(context: Context): File {
        val externalDir = runCatching { context.getExternalFilesDir(BACKUPS_DIR_NAME) }.getOrNull()
        if (externalDir != null && ensureWritableDir(externalDir)) {
            return externalDir
        }
        return File(context.filesDir, BACKUPS_DIR_NAME).apply { mkdirs() }
    }

    private fun ensureWritableDir(dir: File): Boolean {
        return try {
            (dir.exists() || dir.mkdirs()) && dir.isDirectory && dir.canWrite()
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Strips path separators, `..` traversal sequences, control characters, and
     * filesystem-unsafe characters from [raw], returning [fallback] if nothing safe remains.
     */
    fun sanitizeFilename(raw: String?, fallback: String): String {
        val safeFallback = sanitizeCore(fallback).ifEmpty { "swonal-export.bin" }
        val cleaned = sanitizeCore(raw)
        return cleaned.ifEmpty { safeFallback }
    }

    private fun sanitizeCore(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim()) {
            when {
                ch.code < 0x20 || ch.code == 0x7F -> continue
                ch == '/' || ch == '\\' || ch == ':' || ch == '*' ||
                    ch == '?' || ch == '"' || ch == '<' || ch == '>' || ch == '|' -> sb.append('_')
                else -> sb.append(ch)
            }
        }
        var s = sb.toString()
        while (s.contains("..")) {
            s = s.replace("..", "_")
        }
        s = s.replace(Regex("_+"), "_")
            .trim(' ', '.', '_')
        if (s.isEmpty()) return ""
        if (s.length > MAX_FILENAME_LENGTH) {
            val dotIdx = s.lastIndexOf('.')
            s = if (dotIdx in 1 until s.length - 1 && (s.length - dotIdx) <= 16) {
                val ext = s.substring(dotIdx)
                val base = s.substring(0, (MAX_FILENAME_LENGTH - ext.length).coerceAtLeast(1))
                base + ext
            } else {
                s.substring(0, MAX_FILENAME_LENGTH)
            }
        }
        return s.trim(' ', '.', '_')
    }

    /**
     * Builds a timestamped filename like `swonal-backup-20261207-085500.db`.
     */
    fun timestampedFilename(
        prefix: String,
        ext: String,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val safePrefix = sanitizeFilename(prefix, "swonal-export").trimEnd('.')
        val safeExt = sanitizeCore(ext.trim().trimStart('.')).trim('.')
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        return if (safeExt.isEmpty()) {
            "$safePrefix-$stamp"
        } else {
            "$safePrefix-$stamp.$safeExt"
        }
    }

    /**
     * Formats byte counts into a compact human-readable string (e.g. `"412 KB"`, `"2.4 MB"`).
     */
    fun formatFileSize(bytes: Long): String {
        val clamped = bytes.coerceAtLeast(0L)
        return when {
            clamped < 1024L -> "$clamped B"
            clamped < 1024L * 1024L -> "${((clamped + 512L) / 1024L).coerceAtLeast(1L)} KB"
            else -> String.format(Locale.US, "%.1f MB", clamped / (1024.0 * 1024.0))
        }
    }

    /**
     * Extracts a suggested download filename from HTTP `Content-Disposition` headers or request URI.
     */
    fun extractFilenameFromHeaders(headers: Map<String, String>?, uri: String?): String? {
        val disposition = headers?.entries
            ?.firstOrNull { it.key.equals("content-disposition", ignoreCase = true) }
            ?.value

        if (!disposition.isNullOrBlank()) {
            // RFC 5987: filename*=UTF-8''encoded-name.ext
            val extMatch = Regex("""filename\*\s*=\s*(?:[^']*)'[^']*'([^;\r\n]+)""", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (extMatch != null) {
                val decoded = runCatching {
                    URLDecoder.decode(extMatch.groupValues[1].trim().trim('"'), "UTF-8")
                }.getOrNull()
                if (!decoded.isNullOrBlank()) return decoded
            }

            // Standard: filename="swonal-backup.db" or filename=swonal-backup.db
            val quotedMatch = Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (quotedMatch != null && quotedMatch.groupValues[1].isNotBlank()) {
                return quotedMatch.groupValues[1].trim()
            }
            val bareMatch = Regex("""filename\s*=\s*([^;\r\n]+)""", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (bareMatch != null && bareMatch.groupValues[1].isNotBlank()) {
                return bareMatch.groupValues[1].trim().trim('"')
            }
        }

        if (!uri.isNullOrBlank()) {
            val withoutQuery = uri.substringBefore('?').substringBefore('#')
            val lastSeg = withoutQuery.substringAfterLast('/')
            if (lastSeg.isNotBlank() && lastSeg.contains('.')) {
                return runCatching { URLDecoder.decode(lastSeg, "UTF-8") }.getOrDefault(lastSeg)
            }
        }
        return null
    }

    data class RestoreSummary(
        val users: Int,
        val templates: Int,
        val sessions: Int,
        val prs: Int
    )

    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    private fun isValidSqliteFile(file: File): Boolean {
        if (!file.isFile || file.length() < SQLITE_MAGIC.size) return false
        return runCatching {
            val header = ByteArray(SQLITE_MAGIC.size)
            FileInputStream(file).use { fis ->
                if (fis.read(header) != SQLITE_MAGIC.size) return@runCatching false
            }
            header.contentEquals(SQLITE_MAGIC)
        }.getOrDefault(false)
    }

    /**
     * Exports a consistent SQLite snapshot via `VACUUM INTO` staged on internal ext4 storage
     * (avoiding Android 6.0 FUSE file-locking failures), validates the SQLite header, and copies
     * atomically into the export directory (falling back to internal `filesDir/backups`).
     */
    suspend fun saveBackupDb(
        context: Context,
        engine: LocalWorkoutEngine
    ): Result<File> = saveBackupDbToDir(
        exportDir = resolveExportDir(context),
        engine = engine,
        stagingDir = context.cacheDir,
        fallbackDir = File(context.filesDir, BACKUPS_DIR_NAME)
    )

    internal suspend fun saveBackupDbToDir(
        exportDir: File,
        engine: LocalWorkoutEngine,
        nowMs: Long = System.currentTimeMillis(),
        stagingDir: File? = null,
        fallbackDir: File? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        var vacuumStageFile: File? = null
        var copyTmpFile: File? = null
        try {
            val stageParent = stagingDir?.takeIf { it.exists() || it.mkdirs() } ?: exportDir
            if (!stageParent.exists() && !stageParent.mkdirs()) {
                return@withContext Result.failure(IOException("Cannot create staging directory: ${stageParent.absolutePath}"))
            }
            vacuumStageFile = File(stageParent, ".swonal-vacuum-${System.nanoTime()}.db")
            engine.exportSqliteBackup(vacuumStageFile)
            if (!isValidSqliteFile(vacuumStageFile)) {
                return@withContext Result.failure(IOException("Backup file was empty or invalid SQLite after export"))
            }

            val filename = timestampedFilename("swonal-backup", "db", nowMs)
            val targetDir = when {
                ensureWritableDir(exportDir) -> exportDir
                fallbackDir != null && ensureWritableDir(fallbackDir) -> fallbackDir
                else -> return@withContext Result.failure(IOException("Cannot write to backup directory: ${exportDir.absolutePath}"))
            }

            fun copyInto(dir: File): File {
                val dest = resolveUniqueFile(dir, filename)
                val tmp = File.createTempFile(".swonal-db-", ".tmp", dir)
                copyTmpFile = tmp
                FileInputStream(vacuumStageFile).use { fis ->
                    FileOutputStream(tmp).use { fos ->
                        fis.copyTo(fos, bufferSize = 64 * 1024)
                        fos.flush()
                    }
                }
                moveAtomically(tmp, dest)
                copyTmpFile = null
                return dest
            }

            val finalFile = try {
                copyInto(targetDir)
            } catch (primaryErr: IOException) {
                copyTmpFile?.let { runCatching { it.delete() } }
                copyTmpFile = null
                if (fallbackDir != null && fallbackDir.canonicalPath != targetDir.canonicalPath && ensureWritableDir(fallbackDir)) {
                    copyInto(fallbackDir)
                } else {
                    throw primaryErr
                }
            }
            Result.success(finalFile)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            copyTmpFile?.let { runCatching { it.delete() } }
            vacuumStageFile?.let { runCatching { it.delete() } }
        }
    }

    /**
     * Exports a complete, restorable [RestoreBundleDto] JSON snapshot (`swonal-backup-*.json`).
     */
    suspend fun saveFullJsonBackup(
        context: Context,
        db: SwonalDatabase
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val bundle = db.exportRestoreBundle()
            val json = SwonalJson.encodeToString(RestoreBundleDto.serializer(), bundle)
            saveTextExportToDir(resolveExportDir(context), "swonal-backup", "json", json)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Lists local `.db` and `.json` backup files from both external and internal backup directories,
     * deduplicated and sorted newest-first.
     */
    fun listLocalBackups(context: Context): List<File> {
        val dirs = linkedSetOf<File>()
        runCatching { context.getExternalFilesDir(BACKUPS_DIR_NAME) }.getOrNull()?.let { dirs += it }
        dirs += File(context.filesDir, BACKUPS_DIR_NAME)
        return listBackupsInDirs(dirs)
    }

    internal fun listBackupsInDirs(dirs: Collection<File>): List<File> {
        val seen = HashSet<String>()
        val out = mutableListOf<File>()
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || f.name.startsWith(".")) return@forEach
                val lower = f.name.lowercase(Locale.US)
                if (!lower.endsWith(".db") && !lower.endsWith(".json")) return@forEach
                val key = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                if (seen.add(key)) out += f
            }
        }
        return out.sortedByDescending { it.lastModified() }
    }

    /**
     * Restores a local `.json` ([RestoreBundleDto]) or `.db` (SQLite) backup into [db] via
     * [SwonalDatabase.applyPulledSync] with `rebuildWholePrLog = true`.
     *
     * Never swaps or closes the live database connection; `.db` files are staged to a temporary
     * copy in [cacheDir], read via a temporary [SwonalDatabase], and merged cleanly.
     */
    suspend fun restoreFromBackupFile(
        cacheDir: File,
        file: File,
        db: SwonalDatabase,
        engine: LocalWorkoutEngine
    ): Result<RestoreSummary> = withContext(Dispatchers.IO) {
        var stagedDbFile: File? = null
        try {
            if (!file.isFile || file.length() <= 0L) {
                return@withContext Result.failure(IOException("Backup file is missing or empty"))
            }
            val lower = file.name.lowercase(Locale.US)
            val bundle: RestoreBundleDto = when {
                lower.endsWith(".json") -> {
                    val raw = file.readText(Charsets.UTF_8).trim()
                    runCatching { SwonalJson.decodeFromString(RestoreBundleDto.serializer(), raw) }
                        .getOrElse { err ->
                            return@withContext Result.failure(
                                IllegalArgumentException("Not a restorable Swonal backup JSON (${err.message})")
                            )
                        }
                }
                lower.endsWith(".db") -> {
                    if (!isValidSqliteFile(file)) {
                        return@withContext Result.failure(IllegalArgumentException("File is not a valid SQLite database"))
                    }
                    cacheDir.mkdirs()
                    val tmp = File(cacheDir, ".swonal-restore-${System.nanoTime()}.db")
                    stagedDbFile = tmp
                    FileInputStream(file).use { fis ->
                        FileOutputStream(tmp).use { fos ->
                            fis.copyTo(fos, bufferSize = 64 * 1024)
                            fos.flush()
                        }
                    }
                    val sourceDb = SwonalDatabase(tmp.absolutePath, db.cipher)
                    try {
                        sourceDb.exportRestoreBundle()
                    } finally {
                        runCatching { sourceDb.close() }
                    }
                }
                else -> return@withContext Result.failure(IllegalArgumentException("Unsupported backup format: ${file.name}"))
            }

            val pull = SyncPullResponse(
                serverTimeMs = System.currentTimeMillis(),
                users = bundle.users,
                exercises = bundle.exercises,
                templates = bundle.templates,
                sessions = bundle.sessions,
                setLogs = bundle.setLogs,
                personalRecords = bundle.personalRecords,
                friends = bundle.friends,
                programs = bundle.programs,
                programDeletions = bundle.programDeletions,
                programShelves = bundle.programShelves
            )
            db.applyPulledSync(pull, rebuildWholePrLog = true, restoreLocalVideoPacks = true, fromBackup = true) { engine.inProgressSessionIds() }
            // The backup may hold program slots from before row sides: check them again at the next start
            db.deleteSetting(SETTING_ROW_SIDES_CHECKED)
            Result.success(
                RestoreSummary(
                    users = bundle.users.count { it.deletedAtMs == null },
                    templates = bundle.templates.count { it.deletedAtMs == null },
                    sessions = bundle.sessions.count { it.deletedAtMs == null },
                    prs = bundle.personalRecords.size
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            stagedDbFile?.let { runCatching { it.delete() } }
        }
    }

    /**
     * Writes UTF-8 text atomically (`.tmp` + rename) on [Dispatchers.IO].
     */
    suspend fun saveTextExport(
        context: Context,
        prefix: String,
        ext: String,
        content: String
    ): Result<File> = saveTextExportToDir(resolveExportDir(context), prefix, ext, content)

    internal suspend fun saveTextExportToDir(
        exportDir: File,
        prefix: String,
        ext: String,
        content: String,
        nowMs: Long = System.currentTimeMillis()
    ): Result<File> = withContext(Dispatchers.IO) {
        var tmpFile: File? = null
        try {
            if (!exportDir.exists() && !exportDir.mkdirs()) {
                return@withContext Result.failure(IOException("Cannot create export directory: ${exportDir.absolutePath}"))
            }
            val destFile = resolveUniqueFile(exportDir, timestampedFilename(prefix, ext, nowMs))
            tmpFile = File.createTempFile(".swonal-export-", ".tmp", exportDir)
            FileOutputStream(tmpFile).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
            }
            moveAtomically(tmpFile, destFile)
            tmpFile = null
            Result.success(destFile)
        } catch (ce: CancellationException) {
            tmpFile?.let { runCatching { it.delete() } }
            throw ce
        } catch (t: Throwable) {
            tmpFile?.let { runCatching { it.delete() } }
            Result.failure(t)
        }
    }

    /**
     * Streams an external download [InputStream] to disk on [Dispatchers.IO]
     * with a bounded byte limit ([maxBytes]) and atomic `.tmp` rename. Always closes [body].
     */
    suspend fun saveExternalStream(
        context: Context,
        suggestedFilename: String?,
        body: InputStream,
        maxBytes: Long = DEFAULT_MAX_EXTERNAL_BYTES
    ): Result<File> = saveExternalStreamToDir(resolveExportDir(context), suggestedFilename, body, maxBytes)

    internal suspend fun saveExternalStreamToDir(
        exportDir: File,
        suggestedFilename: String?,
        body: InputStream,
        maxBytes: Long = DEFAULT_MAX_EXTERNAL_BYTES,
        nowMs: Long = System.currentTimeMillis()
    ): Result<File> = withContext(Dispatchers.IO) {
        var tmpFile: File? = null
        try {
            if (maxBytes <= 0L) {
                runCatching { body.close() }
                return@withContext Result.failure(IllegalArgumentException("maxBytes must be positive"))
            }
            if (!exportDir.exists() && !exportDir.mkdirs()) {
                runCatching { body.close() }
                return@withContext Result.failure(IOException("Cannot create download directory: ${exportDir.absolutePath}"))
            }
            val fallback = timestampedFilename("swonal-download", "bin", nowMs)
            val safeName = sanitizeFilename(suggestedFilename, fallback)
            val destFile = resolveUniqueFile(exportDir, safeName)
            tmpFile = File.createTempFile(".swonal-dl-", ".tmp", exportDir)

            var totalBytes = 0L
            body.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        totalBytes += read
                        if (totalBytes > maxBytes) {
                            throw IOException("Download exceeds maximum size limit (${formatFileSize(maxBytes)})")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            moveAtomically(tmpFile, destFile)
            tmpFile = null
            Result.success(destFile)
        } catch (ce: CancellationException) {
            tmpFile?.let { runCatching { it.delete() } }
            runCatching { body.close() }
            throw ce
        } catch (t: Throwable) {
            tmpFile?.let { runCatching { it.delete() } }
            runCatching { body.close() }
            Result.failure(t)
        }
    }

    private fun resolveUniqueFile(dir: File, filename: String): File {
        val candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dotIdx = filename.lastIndexOf('.')
        val base = if (dotIdx > 0) filename.substring(0, dotIdx) else filename
        val ext = if (dotIdx > 0) filename.substring(dotIdx) else ""
        var index = 1
        while (index < 10_000) {
            val next = File(dir, "$base-$index$ext")
            if (!next.exists()) return next
            index++
        }
        return File(dir, "$base-${System.nanoTime()}$ext")
    }

    private fun moveAtomically(src: File, dest: File) {
        if (src.renameTo(dest)) return
        // Fallback if filesystem does not allow atomic rename across mounts
        src.inputStream().use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
                output.flush()
            }
        }
        src.delete()
    }
}
