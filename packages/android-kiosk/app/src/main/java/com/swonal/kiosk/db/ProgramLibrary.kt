package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.SwonalJson
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class LibraryProgram(
    val id: String, val name: String, val level: String, val description: String,
    val weeks: Int, val workoutsPerWeek: Int, val workouts: Int, val coaches: String?, val trainingType: String?,
    val goals: String?, val maxSeconds: Int?, val equipment: String?, val regions: String?
)

@Serializable
data class LibraryDay(
    val number: Int, val week: Int, val day: Int, val workoutId: String,
    val title: String, val seconds: Int?, val cadence: String? = null
)

@Serializable
data class LibrarySet(
    val position: Int, val block: Int?, val movement: String, val reps: Int?, val seconds: Int?,
    val side: String?, val modes: String?, val weightPercentage: Double?, val warmUp: Int?,
    val catalogKey: String?, val matchMethod: String?, val exerciseId: String?, val swonalName: String?, val sourceRound: Int? = null, val repetition: Int? = null, val repetitionTotal: Int? = null, val practice: Int? = null, val note: String? = null
)

/** Optional, user-provided catalog beside the workout database. Source IDs never drive a routine. */
class ProgramLibrary(internal val file: File?) {
    internal var mediaDir = file?.parentFile?.resolve("media")
    internal val importing = Mutex()
    internal val recoveryJournal get() = file?.parentFile?.resolve(".catalog-import-recovery")
    internal val recoveryPending get() = recoveryJournal?.exists() == true
    internal var definitions: List<CatalogExercise> = emptyList()

    internal suspend fun programIds() = read("SELECT id FROM programs ORDER BY id COLLATE BINARY", null) { it.getText(0) }

    suspend fun workouts() = read(ProgramImport.rules.workouts, null) { s ->
        LibraryWorkout(s.getText(0), s.getText(1), if (s.isNull(2)) null else s.getInt(2),
            if (s.isNull(3)) null else s.getText(3), if (s.isNull(4)) null else s.getText(4), s.getText(5),
            SwonalJson.decodeFromString<List<String>>(s.getText(6)))
    }

    // A setup supplies trusted V1 positions only. A variant keeps independent weight history.
    internal suspend fun movementEntries(catalog: List<CatalogExercise> = definitions): List<CatalogExercise> {
        val known = catalog.associateBy { it.key }
        return read(ProgramImport.rules.keys, null) { row ->
            val key = row.getText(0)
            known[key] ?: run {
                require(key.length in 1..265 && (3..5).none { row.isNull(it) })
                val name = row.getText(1)
                val notes = row.getText(2)
                val attachment = row.getText(3)
                val sides = row.getText(4)
                val setup = row.getText(6)
                require(name.length in 1..100 && notes.length <= 2000)
                val id = java.util.UUID.nameUUIDFromBytes("swonal:movement:$key".toByteArray()).toString()
                val base = if (setup.isEmpty() && attachment == "BODYWEIGHT") {
                    CatalogExercise(id, key, name = name, muscleGroup = "Other", muscleGroups = listOf("Other"),
                        accessory = attachment, recommendedHeight = 1, recommendedRotation = 4, recommendedAngle = 2,
                        allowedHeights = emptyList(), allowedRotations = emptyList(), allowedAngles = emptyList(),
                        unilateral = false, place = "off-tonal", notes = notes, mediaUrl = "")
                } else requireNotNull(known[setup]) { "Missing V1 setup" }
                require(base.accessory == attachment)
                base.copy(id = id, key = key, rev = 1, name = name, notes = notes, mediaUrl = "",
                    sides = sides, unilateral = sides != "together", tracking = row.getText(5), muscleProfile = null)
            }
        }.distinct()
    }

    private suspend fun <T> read(sql: String, id: String?, row: (androidx.sqlite.SQLiteStatement) -> T): List<T> =
        withContext(Dispatchers.IO) {
            if (file == null || recoveryPending || !file.isFile) return@withContext emptyList()
            val c = BundledSQLiteDriver().open(file.absolutePath)
            try {
                if (recoveryPending) return@withContext emptyList()
                c.execSQL("PRAGMA query_only=ON")
                c.execSQL("PRAGMA trusted_schema=OFF")
                val version = c.prepare("PRAGMA user_version").useStmt { it.step(); it.getInt(0) }
                if (version != 3) return@withContext emptyList()
                val query = if (sql.contains("/*rounds*/") &&
                    c.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='workout_sets'").useStmt { it.step() })
                    sql.replace("/*rounds*/",", w.round,w.repetition,w.repetition_total,w.practice, " +
                        "CASE WHEN json_valid(w.prescription_json) THEN CASE WHEN json_type(w.prescription_json,'$.note')='text' " +
                        "THEN substr(json_extract(w.prescription_json,'$.note'),1,500) END END")
                        .replace("/*join*/","JOIN workout_sets w ON w.workout_id=d.workoutId AND w.position=d.position")
                else sql.replace("/*rounds*/",", NULL,NULL,NULL,NULL,NULL")
                c.prepare(query).useStmt { s ->
                    if (id != null) s.bindText(1, id)
                    buildList { while (s.step()) add(row(s)) }
                }
            } finally {
                c.close()
            }
        }

    suspend fun sets(id: String, exercises: List<Exercise>): List<LibrarySet> {
        val local = exercises.groupBy { it.catalogKey }
        return read("""
            SELECT d.position,d.block,d.movement,d.reps,d.seconds,d.side,d.modes,d.weightPercentage,d.warmUp,d.catalogKey,d.matchMethod /*rounds*/
            FROM set_details d /*join*/ WHERE d.workoutId=? ORDER BY d.position
        """.trimIndent(), id) { s ->
            fun number(i: Int) = if (s.isNull(i)) null else s.getInt(i)
            fun text(i: Int) = if (s.isNull(i)) null else s.getText(i)
            val key = text(9)
            val exercise = key?.let { local[it]?.singleOrNull() }
            LibrarySet(s.getInt(0), number(1), s.getText(2), number(3), number(4), text(5), text(6),
                if (s.isNull(7)) null else s.getDouble(7), number(8), key, text(10), exercise?.id, exercise?.name,number(11),number(12),number(13),number(14),text(15))
        }
    }

    internal suspend fun programMovements() = read("""
        SELECT d.program_id, group_concat(DISTINCT coalesce(x.swonal_name, m.name))
        FROM program_workouts d
        JOIN workout_sets s ON s.workout_id = d.workout_id
        JOIN movements m ON m.id = s.movement_id
        JOIN movement_matches x ON x.movement_id = m.id
        WHERE x.method <> 'rest'
        GROUP BY d.program_id
    """.trimIndent(), null) { it.getText(0) to it.getText(1) }.toMap()

    suspend fun list() = read("""
        SELECT id,name,level,description,weeks,workoutsPerWeek,workouts,coaches,trainingType,goals,maxSeconds,equipment,regions
        FROM program_summary ORDER BY name COLLATE NOCASE
    """.trimIndent(), null) { s ->
        fun text(i: Int) = if (s.isNull(i)) null else s.getText(i)
        LibraryProgram(s.getText(0), s.getText(1), s.getText(2), s.getText(3), s.getInt(4), s.getInt(5), s.getInt(6),
            text(7), text(8), text(9), if (s.isNull(10)) null else s.getInt(10), text(11), text(12))
    }

    suspend fun days(id: String) = read("""
        SELECT number,week,day,workout_id,title,duration_seconds,
            (SELECT group_concat(weekday) FROM program_cadence c WHERE c.program_id=program_workouts.program_id) AS cadence
        FROM program_workouts WHERE program_id=? ORDER BY number
    """.trimIndent(), id) { s ->
        LibraryDay(s.getInt(0), s.getInt(1), s.getInt(2), s.getText(3), s.getText(4), if (s.isNull(5)) null else s.getInt(5), if (s.isNull(6)) null else s.getText(6))
    }
}

@Serializable
data class LibraryWorkout(val id: String, val title: String, val seconds: Int?, val level: String?,
                          val area: String?, val programs: String, val programNames: List<String>)
