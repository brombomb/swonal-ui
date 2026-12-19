package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.model.SwonalJson
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
internal data class ProgramImport(
    val programKeys: Set<String>, val schema: List<String>, val merge: List<String>,
    val validate: String, val keys: String, val workouts: String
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

internal suspend fun SwonalDatabase.addProgramMovements(keys: Set<String>, dirty: Boolean, publish: () -> Unit = {}): Int {
    if (keys.isEmpty()) {
        publish()
        return 0
    }
    val entries = programLibrary.definitions.filter { it.key in keys }
    require(entries.size == keys.size) { "Unrecognized movement" }
    return withTx { c ->
        val result = reconcileExerciseCatalogUnlocked(c, BuiltInExerciseCatalog(entries), dirty, insertOnly = true)
        require(result.errors.isEmpty())
        publish()
        result.inserted
    }
}

// Never extract a path supplied by an archive. Enforce both the declared and actual byte counts.
private fun unpackCatalog(archive: File, output: File) {
    ZipFile(archive).use { zip ->
        require(zip.size() == 1)
        val entry = zip.entries().nextElement()
        require(entry.name.matches(Regex("""[^/\\]+\.(db|sqlite|sqlite3)""", RegexOption.IGNORE_CASE)))
        require(entry.size in 512..ProgramImport.MAX_BYTES)
        val crc = CRC32()
        var written = 0L
        zip.getInputStream(entry).use { input ->
            output.outputStream().use { out ->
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
    }
}

internal suspend fun SwonalDatabase.importPrograms(
    input: InputStream, size: Long, expectedSha256: String? = null, unlocked: () -> Boolean = { true }, authorized: suspend () -> Boolean
): CatalogResult = withContext(Dispatchers.IO) {
    require(size in 512..ProgramImport.MAX_BYTES)
    val target = requireNotNull(programLibrary.file)
    val upload = File.createTempFile("catalog-", ".db", target.parentFile)
    var extracted: File? = null
    var staged: File? = null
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
            File.createTempFile("unpacked-", ".db", target.parentFile).also {
                extracted = it
                unpackCatalog(upload, it)
            }
        } else upload
        val driver = BundledSQLiteDriver()
        driver.open(source.path).use { it.validatePackage() }
        val dest = File.createTempFile("merged-", ".db", target.parentFile)
        staged = dest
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
        val keys = ProgramLibrary(dest).movementKeys()
        require(authorized())
        // Roll back movement inserts if the kiosk locks or publication fails.
        val added = addProgramMovements(keys, true) {
            require(unlocked())
            check(dest.renameTo(target))
        }
        CatalogResult(counts.first, counts.second, added)
    } finally {
        upload.delete()
        extracted?.delete()
        staged?.delete()
    }
}

// Reuse the exact next slot for progress credit. Other starts have a separate stable identity.
internal suspend fun SwonalDatabase.standaloneWorkout(userId: String, workoutId: String) = withContext(Dispatchers.IO) {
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
        require(listUsersUnlocked(c).any { it.id == userId })
        requireKnownExercisesUnlocked(c, blocks)
        val now = System.currentTimeMillis()
        insertTemplateUnlocked(c, id, userId, workout.title.take(120), workout.programs.take(2000),
            SwonalJson.encodeToString(blocks), "[]", now, com.swonal.kiosk.util.IsoTime.formatUtc(now), archived = true)
    }
    requireNotNull(getTemplateById(id))
}
