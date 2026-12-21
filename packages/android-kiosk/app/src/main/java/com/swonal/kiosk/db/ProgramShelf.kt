package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.model.SwonalJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private val keys = listOf("Level", "Length", "Days/week", "Training type", "Goal", "Max time", "Body area", "Exclude gear")
internal fun shelfFilterKey(index: Int) = keys[index]
private val gear = mapOf("No bar" to "StraightBar", "No rope" to "Rope", "No bench" to "Bench",
    "No roller" to "Roller", "No straps" to "AnkleStraps")

internal fun shelfFilters(values: Array<String>) = keys.mapIndexed { i, key ->
    val value = values[i]
    key to when (i) {
        1, 5 -> value.substringBefore(" ")
        2 -> value.substringBefore("/")
        6 -> value.uppercase()
        7 -> gear[value].orEmpty()
        else -> value
    }
}.toMap().filterValues { it.isNotEmpty() }

@Serializable
data class ProgramShelf(
    val userId: String,
    val stars: List<String> = emptyList(),
    val recent: List<String> = emptyList(),
    val filters: Map<String, String> = emptyMap(),
    val updatedAtMs: Long = 0
) {
    fun labels() = keys.mapIndexed { i, key ->
        val v = filters[key].orEmpty()
        if (v.isEmpty()) "" else when (i) {
            1 -> "$v wk"
            2 -> "$v/wk"
            5 -> "$v min"
            6 -> listOf("Full Body","Upper Body","Lower Body","Core").find { it.equals(v,true) }.orEmpty()
            7 -> gear.entries.find { it.value == v }?.key.orEmpty()
            else -> v
        }
    }.toTypedArray()

    internal fun applyEdit(edit: ShelfEdit): ProgramShelf {
        require(edit.stars.size <= 5000 && edit.recent.size <= 20)
        require((edit.stars + edit.recent + listOfNotNull(edit.id)).all { it.length in 1..128 })
        require(edit.filters.all { it.key in keys && it.value.length <= 128 })
        val id = edit.id
        val next = when (edit.action) {
            "favorite" -> {
                require(id != null && edit.enabled != null)
                copy(stars = if (edit.enabled) (stars + id).distinct() else stars - id)
            }
            "view" -> copy(recent = (listOf(requireNotNull(id)) + recent).distinct().take(20))
            "filter" -> copy(filters = (filters + edit.filters).filterValues { it.isNotEmpty() })
            "reset" -> copy(filters = emptyMap())
            "merge" -> copy(stars = (stars + edit.stars).distinct(),
                recent = (recent + edit.recent).distinct().take(20),
                filters = if (updatedAtMs == 0L && filters.isEmpty()) edit.filters.filterValues { it.isNotEmpty() } else filters)
            else -> throw IllegalArgumentException("Unknown shelf action")
        }
        require(next.stars.size <= 5000)
        return next.copy(updatedAtMs = maxOf(System.currentTimeMillis(), updatedAtMs + 1))
    }
}

@Serializable
data class ShelfEdit(val action: String, val id: String? = null, val enabled: Boolean? = null,
    val filters: Map<String, String> = emptyMap(), val stars: List<String> = emptyList(),
    val recent: List<String> = emptyList())

internal fun readShelves(c: SQLiteConnection, dirty: Boolean = false, user: String? = null): List<ProgramShelf> {
    val where = if (user != null) " WHERE user_id=?" else if (dirty) " WHERE dirty_sync=1" else ""
    return c.prepare("SELECT data FROM program_shelves$where").useStmt { s ->
        if (user != null) s.bindText(1, user)
        buildList { while (s.step()) add(SwonalJson.decodeFromString(ProgramShelf.serializer(), s.getText(0))) }
    }
}

internal fun storeShelf(c: SQLiteConnection, value: ProgramShelf, dirty: Boolean) {
    c.prepare("""INSERT INTO program_shelves(user_id,data,updated_at_ms,dirty_sync) VALUES(?,?,?,?)
        ON CONFLICT(user_id) DO UPDATE SET data=excluded.data,updated_at_ms=excluded.updated_at_ms,
        dirty_sync=excluded.dirty_sync WHERE excluded.updated_at_ms >= program_shelves.updated_at_ms""").useStmt {
        it.bindText(1,value.userId)
        it.bindText(2,SwonalJson.encodeToString(value))
        it.bindLong(3,value.updatedAtMs)
        it.bindInt(4,if (dirty) 1 else 0)
        it.step()
    }
}

internal suspend fun SwonalDatabase.shelf(user: String, edit: ShelfEdit? = null,
    authorized: () -> Boolean = { true }, legacy: () -> ProgramShelf = { ProgramShelf(user) }): ProgramShelf {
    fun access(c: SQLiteConnection): ProgramShelf {
        require(liveUserExistsUnlocked(c,user)) { "Profile unavailable" }
        val old = readShelves(c,user=user).firstOrNull() ?: legacy()
        if (edit == null) return old
        requireProgramWrite(authorized)
        val version = c.prepare("SELECT updated_at_ms FROM users WHERE id=?").useStmt {
            it.bindText(1,user)
            check(it.step())
            it.getLong(0)
        }
        return old.applyEdit(edit).also {
            storeShelf(c,it,!isUntouchedDemoSeedUser(user,version))
            requireProgramWrite(authorized)
        }
    }
    return if (edit == null) withDb(::access) else withTx(block = ::access)
}
