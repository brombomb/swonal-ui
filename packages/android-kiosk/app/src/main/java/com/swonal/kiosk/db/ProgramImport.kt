package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.CryptoCompat
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
internal data class ProgramImport(
    val demoUpgrades: Map<String, DemoUpgrade>,
    val programKeys: Set<String>, val schema: List<String>, val merge: List<String>,
    val validate: String, val keys: String, val workouts: String, val animationKeys: String
) {
    companion object {
        const val MAX_BYTES = 128L * 1024 * 1024
        val rules by lazy {
            val stream = checkNotNull(ProgramImport::class.java.getResourceAsStream("/program-import.json"))
            SwonalJson.decodeFromString<ProgramImport>(stream.bufferedReader().use { it.readText() })
        }
    }
}

@Serializable
internal data class CatalogResult(val programs: Int, val workouts: Int, val movementsAdded: Int)

private fun SQLiteConnection.validatePackage() {
    execSQL("PRAGMA trusted_schema=OFF")
    execSQL("PRAGMA query_only=ON")
    fun scalar(sql: String) = prepare(sql).useStmt { if (it.step()) it.getText(0) else null }
    require(scalar("PRAGMA user_version") == "3")
    // Check every object before using any view supplied in an uploaded file.
    val ddl = prepare("SELECT sql FROM sqlite_master WHERE sql IS NOT NULL LIMIT 18").useStmt { s ->
        buildList { while (s.step()) add(s.getText(0)) }
    }
    require(ddl.sorted() == ProgramImport.rules.schema.sorted())
    require(scalar("PRAGMA quick_check(1)") == "ok" && scalar("PRAGMA foreign_key_check") == null)
    prepare(ProgramImport.rules.validate).useStmt { s ->
        require(s.step() && s.getInt(0) in 1..5000 && s.getInt(1) in 1..50000)
    }
}

internal suspend fun SwonalDatabase.addProgramMovements(entries: List<CatalogExercise>, dirty: Boolean, animation: (String, String?) -> String? = { _, _ -> null }, validateKeys: Boolean = false, afterCommit: () -> Unit = {}, commitId: String? = null, publish: () -> Unit = {}): Int {
    if (entries.isEmpty() && commitId == null) {
        publish()
        afterCommit()
        return 0
    }
    return withTx(afterCommit = { afterCommit() }) { c ->
        val result = reconcileExerciseCatalogUnlocked(c, BuiltInExerciseCatalog(entries), dirty, insertOnly = true, animation = animation)
        require(result.errors.isEmpty())
        if (validateKeys) {
            c.prepare("SELECT 1 FROM exercises WHERE catalog_key = ? LIMIT 1").useStmt { stmt ->
                for (entry in entries) {
                    stmt.bindText(1, entry.key)
                    // A keyed soft deletion must remain authoritative. A name collision without a key is not resolvable.
                    require(stmt.step()) { "Unresolved movement: ${entry.name}" }
                    stmt.reset()
                }
            }
        }
        publish()
        if (commitId != null) setSettingUnlocked(c, CATALOG_COMMIT_ID, commitId)
        result.inserted
    }
}

// Only generated destinations are used. All staged files disappear on rejection.
internal val animationKey = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
internal const val MAX_ANIMATIONS = 256
internal const val MAX_CLIP = 4L * 1024 * 1024

private fun unpackCatalog(archive: File, output: File, clips: MutableMap<String, File>) {
    ZipFile(archive).use { zip ->
        require(zip.size() in 1..(MAX_ANIMATIONS + 1))
        var database = false
        var total = 0L
        for (entry in zip.entries()) {
            val key = entry.name.removePrefix("animations/").removeSuffix(".mp4")
            val target = if (entry.name.matches(Regex("""[^/\\]+\.(db|sqlite|sqlite3)""", RegexOption.IGNORE_CASE))) {
                require(!database && entry.size in 512..ProgramImport.MAX_BYTES)
                database = true
                output
            } else {
                require(entry.name == "animations/$key.mp4" && key.length <= 128 && animationKey.matches(key))
                require(key !in clips && entry.size in 32..MAX_CLIP)
                File.createTempFile("clip-", ".tmp", output.parentFile).also { clips[key] = it }
            }
            total += entry.size
            require(total <= ProgramImport.MAX_BYTES)
            val crc = CRC32()
            var written = 0L
            zip.getInputStream(entry).use { input ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        written += count
                        require(written <= entry.size)
                        crc.update(buffer, 0, count)
                        out.write(buffer, 0, count)
                    }
                }
            }
            require(written == entry.size && crc.value == entry.crc)
            if (target != output) {
                val header = java.io.DataInputStream(target.inputStream()).use { it.readInt(); it.readInt() }
                require(header == 0x66747970) // MP4 ftyp
            }
        }
        require(database)
    }
}

@Serializable
internal data class DemoUpgrade(val legacy: String, val approved: String) {
    fun matches(key: String, url: String, dir: File, clip: File): Boolean {
        if (url != "/media/swonal-form-20261213/$key.mp4") return false
        val old = File(dir, "swonal-form-20261213/$key.mp4")
        val destination = File(dir, "program-$key.mp4")
        fun matchesFile(file: File, expected: String) = file.isFile && file.length() in 32..MAX_CLIP &&
            CryptoCompat.sha256Hex(file.readBytes()) == expected
        return matchesFile(old, legacy) && matchesFile(clip, approved) &&
            (!destination.exists() || matchesFile(destination, approved))
    }
}

internal fun SQLiteConnection.animationKeys() = prepare(ProgramImport.rules.animationKeys).useStmt { s ->
    buildSet { while (s.step()) add(s.getText(0)) }
}

private const val CATALOG_COMMIT_ID = "program_catalog_import_commit_id"

// The marker is committed in the same database transaction as the catalog's movements.
// A process restart can therefore distinguish a completed import from an interrupted publication.
internal suspend fun SwonalDatabase.recoverPendingCatalogImport() {
    val target = programLibrary.file ?: return
    val journal = requireNotNull(programLibrary.recoveryJournal)
    // Retired journals have no live files and may remain if the process died during cleanup.
    target.parentFile?.listFiles()?.filter { it.name.startsWith(".catalog-import-cleanup-") }?.forEach { retired ->
        val suffix = retired.name.removePrefix(".catalog-import-cleanup-")
        if (runCatching { UUID.fromString(suffix).toString() == suffix }.getOrDefault(false)) retired.deleteRecursively()
    }
    if (!journal.exists()) return
    val marker = File(journal, "marker")
    if (marker.isFile) {
        val (id, hadCatalog) = marker.readLines()
        if (getSetting(CATALOG_COMMIT_ID) != id) {
            if (hadCatalog == "true") {
                val recovery = File.createTempFile("recover-catalog-", ".db", target.parentFile)
                try {
                    File(journal, "previous.db").copyTo(recovery, overwrite = true)
                    check(recovery.renameTo(target)) { "Could not recover the previous catalog" }
                } finally {
                    recovery.delete()
                }
            } else {
                check(!target.exists() || target.delete())
            }
            val mediaDir = programLibrary.mediaDir
            for (entry in journal.listFiles().orEmpty()) {
                if (!entry.name.startsWith("installed-clip-")) continue
                val key = entry.name.removePrefix("installed-clip-")
                check(animationKey.matches(key))
                val clip = File(requireNotNull(mediaDir), "program-$key.mp4")
                check(!clip.exists() || clip.delete())
            }
        }
    }
    // Preserve the journal until recovery is complete, including when interrupted during cleanup.
    val retired = File(journal.parentFile, ".catalog-import-cleanup-${UUID.randomUUID()}")
    check(journal.renameTo(retired))
    retired.deleteRecursively()
}

internal suspend fun SwonalDatabase.importPrograms(
    input: InputStream, size: Long, expectedSha256: String? = null, unlocked: () -> Boolean = { true }, authorized: suspend () -> Boolean
): CatalogResult = withContext(Dispatchers.IO) {
    require(size in 512..ProgramImport.MAX_BYTES)
    val target = requireNotNull(programLibrary.file)
    recoverPendingCatalogImport()
    val journal = requireNotNull(programLibrary.recoveryJournal)
    val importId = UUID.randomUUID().toString()
    // Keep all staging files inside the journal, including during download and validation.
    // Without a marker, recovery can discard the entire unpublished staging directory.
    check(journal.mkdir())
    val upload = File(journal, "upload.db")
    val clips = mutableMapOf<String, File>()
    try {
        val digest = expectedSha256?.let { java.security.MessageDigest.getInstance("SHA-256") }
        upload.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            var left = size
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                require(n > 0)
                digest?.update(buffer, 0, n)
                out.write(buffer, 0, n)
                left -= n
            }
        }
        if (digest != null) require(digest.digest().joinToString("") { "%02x".format(it) } == expectedSha256)
        val zipped = upload.inputStream().use { it.read() == 0x50 && it.read() == 0x4b }
        val source = if (zipped) {
            File(journal, "unpacked.db").also { unpackCatalog(upload, it, clips) }
        } else upload
        val driver = BundledSQLiteDriver()
        driver.open(source.path).use {
            it.validatePackage()
            if (clips.isNotEmpty()) require(it.animationKeys().containsAll(clips.keys))
        }
        val dest = File(journal, "merged.db")
        if (target.exists()) target.copyTo(dest, overwrite = true)
        val counts = driver.open(dest.path).use { db ->
            db.execSQL("PRAGMA trusted_schema=OFF")
            if (!target.exists()) {
                ProgramImport.rules.schema.forEach { db.execSQL(it) }
                db.execSQL("PRAGMA user_version=3")
            }
            db.prepare("ATTACH DATABASE ? AS incoming").useStmt { it.bindText(1, source.path); it.step() }
            db.execSQL("BEGIN")
            ProgramImport.rules.merge.forEach { db.execSQL(it) }
            db.execSQL("COMMIT")
            db.execSQL("DETACH DATABASE incoming")
            db.validatePackage()
            db.prepare("SELECT (SELECT count(*) FROM new_programs), (SELECT count(*) FROM new_workouts)").useStmt {
                check(it.step())
                it.getInt(0) to it.getInt(1)
            }
        }
        val entries = ProgramLibrary(dest).movementEntries(programLibrary.definitions)
        if (!authorized()) throw ProgramWriteDenied()
        // Record every new destination before it can be published. No existing clip is replaced.
        val hadCatalog = target.exists()
        if (hadCatalog) target.copyTo(File(journal, "previous.db"))
        val pendingMarker = File(journal, "marker.tmp")
        pendingMarker.writeText("$importId\n$hadCatalog\n")
        check(pendingMarker.renameTo(File(journal, "marker")))
        fun installClip(key: String, protectedUrl: String?): String? {
            val clip = clips[key] ?: return null
            val dir = requireNotNull(programLibrary.mediaDir)
            if (protectedUrl != null &&
                ProgramImport.rules.demoUpgrades[key]?.matches(key, protectedUrl, dir, clip) != true
            ) return null
            dir.mkdirs()
            val file = File(dir, "program-$key.mp4")
            if (!file.exists()) {
                check(File(journal, "installed-clip-$key").createNewFile())
                check(clip.renameTo(file))
            }
            return "/media/${file.name}"
        }
        val added = addProgramMovements(entries, true, ::installClip, validateKeys = true, commitId = importId) {
            requireProgramWrite(unlocked)
            check(dest.renameTo(target))
        }
        CatalogResult(counts.first, counts.second, added)
    } finally {
        withContext(NonCancellable) { recoverPendingCatalogImport() }
    }
}

// Reuse the exact next slot for progress credit. Other starts have a separate stable identity.
internal suspend fun SwonalDatabase.standaloneWorkout(userId: String, workoutId: String, authorized: () -> Boolean = { true }) = withContext(Dispatchers.IO) {
    requireProgramWrite(authorized)
    val workout = programLibrary.workouts().first { it.id == workoutId }
    for (plan in listPrograms(userId)) {
        val next = plan.nextActiveTemplateId() ?: continue
        val libraryId = plan.state.libraryId ?: continue
        if (plan.completed in plan.state.overrides) continue
        if (programLibrary.days(libraryId).getOrNull(plan.completed)?.workoutId == workoutId) {
            return@withContext requireNotNull(getTemplateById(next)).also { require(it.userId == userId) }
        }
    }
    val id = UUID.nameUUIDFromBytes("swonal:workout:$userId:$workoutId".toByteArray()).toString()
    getTemplateById(id)?.let { return@withContext it.also { require(it.userId == userId) } }
    val exercises = listExercises()
    val blocks = libraryBlocks(programLibrary.sets(workout.id, exercises), exercises.associateBy { it.id })
    withTx { c ->
        requireProgramWrite(authorized)
        var replacement = 0
        var slotId = id
        while (true) {
            liveTemplateUnlocked(c, slotId)?.let { if (it.userId == userId) return@withTx it }
            val exists = c.prepare("SELECT 1 FROM workout_templates WHERE id = ?").useStmt { stmt ->
                stmt.bindText(1, slotId)
                stmt.step()
            }
            if (!exists) break
            replacement++
            slotId = UUID.nameUUIDFromBytes("$id:$replacement".toByteArray()).toString()
        }
        require(listUsersUnlocked(c).any { it.id == userId })
        requireKnownExercisesUnlocked(c, blocks)
        val now = System.currentTimeMillis()
        insertTemplateUnlocked(c, slotId, userId, workout.title.take(120), workout.programs.take(2000),
            SwonalJson.encodeToString(blocks), "[]", now, com.swonal.kiosk.util.IsoTime.formatUtc(now), archived = true)
        requireProgramWrite(authorized)
        requireNotNull(liveTemplateUnlocked(c, slotId))
    }
}
