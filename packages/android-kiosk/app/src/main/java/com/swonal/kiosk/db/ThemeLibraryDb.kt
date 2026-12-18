package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import com.swonal.kiosk.theme.LibraryThemeRecord
import com.swonal.kiosk.theme.ThemeLibraryRules
import com.swonal.kiosk.theme.ThemeLibrarySnapshot
import com.swonal.kiosk.theme.ThemeLibraryStore
import com.swonal.kiosk.theme.ThemePutDecision
import com.swonal.kiosk.util.IsoTime

// --- Household theme library (table theme_library) ---

private const val THEME_COLUMNS = "id, version, name, author, json, deleted, updated_at, revision"

private fun SwonalDatabase.readThemeRow(s: SQLiteStatement) = LibraryThemeRecord(
    id = s.getText(0),
    version = s.getLong(1).toInt(),
    name = s.getText(2),
    author = s.getText(3),
    json = getNullableText(s, 4),
    deleted = s.getLong(5) != 0L,
    updatedAt = s.getText(6),
    revision = s.getLong(7)
)

private fun SwonalDatabase.allThemesUnlocked(c: SQLiteConnection): List<LibraryThemeRecord> =
    c.prepare("SELECT $THEME_COLUMNS FROM theme_library ORDER BY id").useStmt { s ->
        buildList { while (s.step()) add(readThemeRow(s)) }
    }

private fun SwonalDatabase.themeUnlocked(c: SQLiteConnection, id: String): LibraryThemeRecord? =
    c.prepare("SELECT $THEME_COLUMNS FROM theme_library WHERE id = ?").useStmt { s ->
        s.bindText(1, id)
        if (s.step()) readThemeRow(s) else null
    }

private fun themeRevisionUnlocked(c: SQLiteConnection): Long =
    c.prepare("SELECT COALESCE(MAX(revision), 0) FROM theme_library").useStmt { s -> if (s.step()) s.getLong(0) else 0L }

private fun liveThemeCountUnlocked(c: SQLiteConnection): Int =
    c.prepare("SELECT COUNT(*) FROM theme_library WHERE deleted = 0").useStmt { s -> if (s.step()) s.getLong(0).toInt() else 0 }

private fun writeThemeUnlocked(c: SQLiteConnection, r: LibraryThemeRecord) {
    c.prepare(
        """
        INSERT INTO theme_library($THEME_COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET version = excluded.version, name = excluded.name, author = excluded.author,
            json = excluded.json, deleted = excluded.deleted, updated_at = excluded.updated_at, revision = excluded.revision
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, r.id)
        s.bindLong(2, r.version.toLong())
        s.bindText(3, r.name)
        s.bindText(4, r.author)
        if (r.json == null) s.bindNull(5) else s.bindText(5, r.json)
        s.bindLong(6, if (r.deleted) 1L else 0L)
        s.bindText(7, r.updatedAt)
        s.bindLong(8, r.revision)
        s.step()
    }
}

/** Forgets the oldest tombstones beyond [ThemeLibraryRules.MAX_TOMBSTONES]. */
private fun purgeTombstonesUnlocked(c: SQLiteConnection) {
    c.prepare(
        """
        DELETE FROM theme_library WHERE deleted = 1 AND id NOT IN (
            SELECT id FROM theme_library WHERE deleted = 1 ORDER BY revision DESC LIMIT ?
        )
        """.trimIndent()
    ).useStmt { s ->
        s.bindLong(1, ThemeLibraryRules.MAX_TOMBSTONES.toLong())
        s.step()
    }
}

suspend fun SwonalDatabase.themeLibrarySnapshot(): ThemeLibrarySnapshot = withDb { c ->
    // The revision is the highest of the rows read, so the list and its revision always agree.
    val themes = allThemesUnlocked(c)
    ThemeLibrarySnapshot(themes.maxOfOrNull { it.revision } ?: 0L, themes)
}

/**
 * Replaces the whole library with the home server's ([records], tombstones included) and remembers
 * where it came from ([source], the server URL, and its [etag]) in one transaction.
 */
suspend fun SwonalDatabase.replaceThemeLibrary(
    records: List<LibraryThemeRecord>,
    source: String,
    etag: String?,
    ifLocalWrites: Long? = null
): Boolean = withTx { c ->
    // A local write since the caller looked (a theme added on this kiosk after a switch to
    // standalone, while a fetch was in flight) wins: nothing is replaced.
    if (ifLocalWrites != null && localWritesUnlocked(c) != ifLocalWrites) return@withTx false
    c.execSQL("DELETE FROM theme_library")
    records.forEach { writeThemeUnlocked(c, it) }
    setSettingUnlocked(c, THEME_LIBRARY_SOURCE_SETTING, source)
    setSettingUnlocked(c, THEME_LIBRARY_ETAG_SETTING, etag.orEmpty())
    true
}

private fun SwonalDatabase.localWritesUnlocked(c: SQLiteConnection): Long =
    c.prepare("SELECT value_json FROM app_settings WHERE key = ?").useStmt { s ->
        s.bindText(1, THEME_LIBRARY_LOCAL_WRITES_SETTING)
        if (s.step()) s.getText(0).toLongOrNull() ?: 0L else 0L
    }

private fun nonEmptySettingUnlocked(c: SQLiteConnection, key: String): String? =
    c.prepare("SELECT value_json FROM app_settings WHERE key = ?").useStmt { s ->
        s.bindText(1, key)
        if (s.step()) s.getText(0) else null
    }?.takeIf { it.isNotEmpty() }

/**
 * What a fetch starts from, read together so a local write can't land between the reads: the server
 * URL the library is a copy of ([source]) and its [etag], both null once the library was written here
 * (standalone), since it no longer matches any server's; and how many times the library was written
 * here ([localWrites], PUT/DELETE), so a fetch replaces it only if that is unchanged.
 */
data class ThemeLibrarySyncState(val source: String?, val etag: String?, val localWrites: Long)

suspend fun SwonalDatabase.themeLibrarySyncState(): ThemeLibrarySyncState = withDb { c ->
    ThemeLibrarySyncState(
        nonEmptySettingUnlocked(c, THEME_LIBRARY_SOURCE_SETTING),
        nonEmptySettingUnlocked(c, THEME_LIBRARY_ETAG_SETTING),
        localWritesUnlocked(c)
    )
}

/** [ThemeLibrarySyncState.source] and [ThemeLibrarySyncState.etag]. */
suspend fun SwonalDatabase.themeLibrarySource(): Pair<String?, String?> =
    themeLibrarySyncState().let { it.source to it.etag }

/** A local write: the library is this kiosk's own now, not a copy of a server's (no source, no ETag). */
private fun SwonalDatabase.forgetThemeSourceUnlocked(c: SQLiteConnection) {
    setSettingUnlocked(c, THEME_LIBRARY_SOURCE_SETTING, "")
    setSettingUnlocked(c, THEME_LIBRARY_ETAG_SETTING, "")
    setSettingUnlocked(c, THEME_LIBRARY_LOCAL_WRITES_SETTING, (localWritesUnlocked(c) + 1).toString())
}

internal const val THEME_LIBRARY_SOURCE_SETTING = "theme_library_source"
internal const val THEME_LIBRARY_ETAG_SETTING = "theme_library_etag"
internal const val THEME_LIBRARY_LOCAL_WRITES_SETTING = "theme_library_local_writes"

/** [ThemeLibraryStore] on this kiosk's database (standalone mode, and reads in server sync mode). */
class DbThemeLibraryStore(private val db: SwonalDatabase) : ThemeLibraryStore {
    override suspend fun snapshot(): ThemeLibrarySnapshot = db.themeLibrarySnapshot()

    override suspend fun get(id: String): LibraryThemeRecord? = db.withDb { c -> db.run { themeUnlocked(c, id) } }

    override suspend fun put(
        write: LibraryThemeRecord,
        decide: (existing: LibraryThemeRecord?, liveCount: Int) -> ThemePutDecision
    ): Pair<ThemePutDecision, LibraryThemeRecord?> = db.withTx { c ->
        val existing = db.run { themeUnlocked(c, write.id) }
        when (val decision = decide(existing, liveThemeCountUnlocked(c))) {
            ThemePutDecision.Create, ThemePutDecision.Replace -> {
                val stored = write.copy(revision = themeRevisionUnlocked(c) + 1)
                writeThemeUnlocked(c, stored)
                db.run { forgetThemeSourceUnlocked(c) }
                decision to stored
            }
            else -> decision to existing
        }
    }

    override suspend fun delete(id: String): Pair<Boolean, LibraryThemeRecord?> = db.withTx { c ->
        val existing = db.run { themeUnlocked(c, id) } ?: return@withTx false to null
        if (existing.deleted) return@withTx false to existing
        val tombstone = existing.copy(
            json = null,
            deleted = true,
            updatedAt = IsoTime.nowIso(),
            revision = themeRevisionUnlocked(c) + 1
        )
        writeThemeUnlocked(c, tombstone)
        purgeTombstonesUnlocked(c)
        db.run { forgetThemeSourceUnlocked(c) }
        true to tombstone
    }
}
