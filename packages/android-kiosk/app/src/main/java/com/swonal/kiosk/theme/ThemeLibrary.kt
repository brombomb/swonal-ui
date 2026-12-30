package com.swonal.kiosk.theme

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One theme in the household library: a theme pack file stored on the home server (or, without one,
 * on this kiosk), with its id, version, name and author read from the file. A deleted theme stays as
 * a tombstone (no [json]) that keeps its id and version, so an older copy of the file can't bring it
 * back; a later upload with a higher version does. [revision] is the library revision of the last
 * change to this entry.
 */
data class LibraryThemeRecord(
    val id: String,
    val version: Int,
    val name: String,
    val author: String,
    val json: String?,
    val deleted: Boolean,
    val updatedAt: String,
    val revision: Long
)

/** The library as `GET /api/themes` returns it: its [revision] (the highest entry revision, 0 when empty) and every entry. */
data class ThemeLibrarySnapshot(val revision: Long, val themes: List<LibraryThemeRecord>)

/** What a `PUT /api/themes/:id` does with the library, decided by [ThemeLibraryRules.decide]. */
sealed class ThemePutDecision {
    /** A new id: stored (201). */
    object Create : ThemePutDecision()

    /** A higher version, or a deleted theme uploaded again with a higher version: replaces it (200). */
    object Replace : ThemePutDecision()

    /** The same version with the same content (compared in [StrictJson.canonical] form): nothing changes (200). */
    object Unchanged : ThemePutDecision()

    /** The same or a lower version with other content, or not above a deleted theme's version (409). */
    data class Conflict(val message: String) : ThemePutDecision()

    /** A theme that would be live past [ThemeLibraryRules.MAX_THEMES] (409). */
    object Full : ThemePutDecision()
}

/**
 * The library's rules and messages, the same as server-app's `themeLibrary.ts` (the shared contract
 * cases in `packages/theme-packs/contract/` run against both):
 *
 * - new id: stored; same id and a higher version: replaces it; same id, same version and the same
 *   content (canonical JSON): no change; same or lower version with other content: 409 asking to raise
 *   `version`. A deleted theme comes back only with a version above the one it was deleted at.
 * - Built-in ids are reserved (400). At most [MAX_THEMES] live themes; each pack at most
 *   [ThemePackCodec.MAX_BYTES] (the codec's cap). Deleted themes beyond [MAX_TOMBSTONES] are
 *   forgotten oldest first.
 */
object ThemeLibraryRules {
    const val MAX_THEMES = 24
    const val MAX_TOMBSTONES = 100

    const val BODY_ERROR = "body must be a JSON object with the theme pack's JSON text in \"json\""
    const val LIBRARY_FULL = "the theme library is full ($MAX_THEMES themes): delete one first"
    const val SERVER_MANAGED = "this kiosk gets its themes from the home server: add or delete them there"

    fun reserved(id: String) = "id \"$id\" belongs to a built-in pack"
    fun idMismatch(packId: String, urlId: String) = "the pack's id \"$packId\" doesn't match the address's \"$urlId\""
    fun notFound(id: String) = "no theme \"$id\" in the library"
    fun conflict(id: String, stored: Int) = "theme \"$id\" is already at version $stored: raise \"version\" above $stored to replace it"
    fun deletedConflict(id: String, stored: Int) =
        "theme \"$id\" was deleted at version $stored: raise \"version\" above $stored to add it again"

    /** [json] in canonical form, or null when it isn't strict JSON. */
    fun canonicalOf(json: String): String? {
        if (!StrictJson.isValid(json)) return null
        return runCatching { StrictJson.canonical(Json.parseToJsonElement(json)) }.getOrNull()
    }

    fun decide(existing: LibraryThemeRecord?, version: Int, canonical: String, liveCount: Int): ThemePutDecision = when {
        existing == null -> if (liveCount >= MAX_THEMES) ThemePutDecision.Full else ThemePutDecision.Create
        existing.deleted -> when {
            version <= existing.version -> ThemePutDecision.Conflict(deletedConflict(existing.id, existing.version))
            liveCount >= MAX_THEMES -> ThemePutDecision.Full
            else -> ThemePutDecision.Replace
        }
        version > existing.version -> ThemePutDecision.Replace
        version == existing.version && existing.json != null && canonicalOf(existing.json) == canonical -> ThemePutDecision.Unchanged
        else -> ThemePutDecision.Conflict(conflict(existing.id, existing.version))
    }
}

/** A library response: HTTP [status] and its JSON [body]. */
data class ThemeApiResponse(val status: Int, val body: JsonObject)

/**
 * Storage for [ThemeLibraryApi]. [put] and [delete] run [ThemeLibraryRules] and the write in one
 * transaction, so two uploads at once can't both pass the checks.
 */
interface ThemeLibraryStore {
    suspend fun snapshot(): ThemeLibrarySnapshot
    suspend fun get(id: String): LibraryThemeRecord?

    /** Decides with [decide] (given the stored entry and the live count) and applies the decision. Returns it and the entry after. */
    suspend fun put(
        write: LibraryThemeRecord,
        decide: (existing: LibraryThemeRecord?, liveCount: Int) -> ThemePutDecision
    ): Pair<ThemePutDecision, LibraryThemeRecord?>

    /** Marks [id] deleted. Returns whether it changed and the entry after (null when there is none). */
    suspend fun delete(id: String): Pair<Boolean, LibraryThemeRecord?>
}

/**
 * The `/api/themes` endpoints, as server-app's `themeRoutes.ts` answers them (same paths, bodies,
 * status codes and messages):
 *
 * - `GET /api/themes` -> `{revision, maxThemes, themes: [record...]}`, deleted ones included, by id.
 * - `GET /api/themes/:id` -> `{theme: record}` or 404.
 * - `PUT /api/themes/:id` with `{"json": "<pack text>"}` -> 201 (new) or 200 `{theme, changed, warnings}`;
 *   400 / 409 `{error, code, reasons, warnings}`.
 * - `DELETE /api/themes/:id` -> 200 `{theme, changed}`, 404 or 400 (built-in id).
 * - `POST /api/themes/validate` with `{"json": ...}` -> 200 `{ok, error?, reasons, warnings, theme?}`; nothing is stored.
 *
 * A record is `{id, version, name, author, updatedAt, deleted, revision, json}` (`json` null when deleted).
 * [serverManaged]: this kiosk mirrors a home server's library, so PUT and DELETE are refused (409
 * `server_managed`); reads and validate still answer.
 */
object ThemeLibraryApi {

    suspend fun list(store: ThemeLibraryStore): ThemeApiResponse {
        val snap = store.snapshot()
        return ThemeApiResponse(
            200,
            buildJsonObject {
                put("revision", snap.revision)
                put("maxThemes", ThemeLibraryRules.MAX_THEMES)
                put("themes", buildJsonArray { snap.themes.sortedBy { it.id }.forEach { add(recordJson(it)) } })
            }
        )
    }

    suspend fun get(store: ThemeLibraryStore, id: String): ThemeApiResponse {
        val record = store.get(id) ?: return error(404, "not_found", ThemeLibraryRules.notFound(id))
        return ThemeApiResponse(200, buildJsonObject { put("theme", recordJson(record)) })
    }

    suspend fun put(store: ThemeLibraryStore, urlId: String, body: String, serverManaged: Boolean, nowIso: String): ThemeApiResponse {
        if (serverManaged) return error(409, "server_managed", ThemeLibraryRules.SERVER_MANAGED)
        val json = bodyJson(body) ?: return error(400, "bad_request", ThemeLibraryRules.BODY_ERROR)
        if (urlId in ThemePacks.BUILT_IN_IDS) return error(400, "reserved", ThemeLibraryRules.reserved(urlId))
        val pack = when (val parsed = ThemePackCodec.parse(json)) {
            is ThemePackParseResult.Rejected -> return error(400, "invalid", parsed.reason, parsed.reasons)
            is ThemePackParseResult.Ok -> parsed
        }
        if (pack.pack.id != urlId) return error(400, "id_mismatch", ThemeLibraryRules.idMismatch(pack.pack.id, urlId))
        // A pack the codec accepted is strict JSON.
        val canonical = ThemeLibraryRules.canonicalOf(json)!!
        val write = LibraryThemeRecord(
            id = urlId,
            version = pack.pack.version,
            name = pack.pack.name,
            author = pack.pack.author,
            json = json,
            deleted = false,
            updatedAt = nowIso,
            revision = 0L
        )
        val (decision, record) = store.put(write) { existing, live ->
            ThemeLibraryRules.decide(existing, write.version, canonical, live)
        }
        return when (decision) {
            is ThemePutDecision.Conflict -> error(409, "version_conflict", decision.message)
            ThemePutDecision.Full -> error(409, "library_full", ThemeLibraryRules.LIBRARY_FULL)
            else -> ThemeApiResponse(
                if (decision == ThemePutDecision.Create) 201 else 200,
                buildJsonObject {
                    put("theme", recordJson(record!!))
                    put("changed", decision != ThemePutDecision.Unchanged)
                    put("warnings", stringArray(pack.warnings))
                }
            )
        }
    }

    suspend fun delete(store: ThemeLibraryStore, id: String, serverManaged: Boolean): ThemeApiResponse {
        if (serverManaged) return error(409, "server_managed", ThemeLibraryRules.SERVER_MANAGED)
        if (id in ThemePacks.BUILT_IN_IDS) return error(400, "reserved", ThemeLibraryRules.reserved(id))
        val (changed, record) = store.delete(id)
        if (record == null) return error(404, "not_found", ThemeLibraryRules.notFound(id))
        return ThemeApiResponse(200, buildJsonObject {
            put("theme", recordJson(record))
            put("changed", changed)
        })
    }

    fun validate(body: String): ThemeApiResponse {
        val json = bodyJson(body) ?: return error(400, "bad_request", ThemeLibraryRules.BODY_ERROR)
        return ThemeApiResponse(
            200,
            when (val parsed = ThemePackCodec.parse(json)) {
                is ThemePackParseResult.Rejected -> buildJsonObject {
                    put("ok", false)
                    put("error", parsed.reason)
                    put("reasons", stringArray(parsed.reasons))
                    put("warnings", stringArray(emptyList()))
                }
                is ThemePackParseResult.Ok -> buildJsonObject {
                    put("ok", true)
                    put("reasons", stringArray(emptyList()))
                    put("warnings", stringArray(parsed.warnings))
                    put("theme", buildJsonObject {
                        put("id", parsed.pack.id)
                        put("version", parsed.pack.version)
                        put("name", parsed.pack.name)
                        put("author", parsed.pack.author)
                    })
                }
            }
        )
    }

    fun recordJson(r: LibraryThemeRecord): JsonObject = buildJsonObject {
        put("id", r.id)
        put("version", r.version)
        put("name", r.name)
        put("author", r.author)
        put("updatedAt", r.updatedAt)
        put("deleted", r.deleted)
        put("revision", r.revision)
        put("json", if (r.deleted) JsonNull else JsonPrimitive(r.json))
    }

    /** The `json` text of a `{"json": "..."}` body, or null for any other body (strict JSON only, as the server). */
    fun bodyJson(body: String): String? {
        // kotlinx's reader is lenient (unquoted values, raw newlines in strings); the server's isn't.
        if (!StrictJson.isValid(body)) return null
        val obj = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        return (obj["json"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    fun error(status: Int, code: String, message: String, reasons: List<String> = listOf(message)) = ThemeApiResponse(
        status,
        buildJsonObject {
            put("error", message)
            put("code", code)
            put("reasons", stringArray(reasons))
            put("warnings", stringArray(emptyList()))
        }
    )

    private fun stringArray(items: List<String>): JsonArray = buildJsonArray { items.forEach { add(JsonPrimitive(it)) } }
}

/**
 * A live library theme as this kiosk sees it: the stored [record] re-validated with this app's own
 * codec. [pack] is null when this kiosk can't use it ([error] says why: the codec's reason, or an id
 * that doesn't match the entry's); such a theme is listed as "Couldn't load" and never applied.
 */
data class ThemeLibraryEntry(
    val record: LibraryThemeRecord,
    val pack: ThemePack?,
    val error: String?,
    val warnings: List<String> = emptyList()
) {
    val id: String get() = record.id

    companion object {
        /** [record] checked with [ThemePackCodec] (null for a tombstone: it isn't listed). */
        fun of(record: LibraryThemeRecord, parse: (String) -> ThemePackParseResult = ThemePackCodec::parse): ThemeLibraryEntry? {
            if (record.deleted) return null
            val json = record.json ?: return ThemeLibraryEntry(record, null, "the theme has no pack file")
            return when (val r = parse(json)) {
                is ThemePackParseResult.Rejected -> ThemeLibraryEntry(record, null, r.reason)
                is ThemePackParseResult.Ok ->
                    if (r.pack.id != record.id) {
                        ThemeLibraryEntry(record, null, ThemeLibraryRules.idMismatch(r.pack.id, record.id))
                    } else {
                        ThemeLibraryEntry(record, r.pack, null, r.warnings)
                    }
            }
        }
    }
}

/** One choice in the theme picker: a built-in pack, or a library theme (usable or not). */
data class ThemeChoice(
    val id: String,
    val name: String,
    val author: String,
    val builtIn: Boolean,
    /** The pack to preview and apply; null for a library theme this kiosk couldn't load. */
    val pack: ThemePack?,
    /** Why a library theme couldn't be loaded. */
    val error: String?
)

/** Which pack a profile's stored id shows, and what the picker lists. */
object ThemeChoices {
    /**
     * The pack [id] names: a built-in, or a usable library theme. Classic when [id] is missing, unknown,
     * deleted from the library or rejected by this kiosk's codec. The stored id is kept by the caller,
     * so a fixed upload with the same id comes back on its own.
     */
    fun resolve(id: String?, library: List<ThemeLibraryEntry>): ThemePack {
        ThemePacks.byIdOrNull(id)?.let { return it }
        val key = id?.trim().orEmpty()
        if (key.isEmpty()) return ThemePacks.CLASSIC
        return library.firstOrNull { it.id == key }?.pack ?: ThemePacks.CLASSIC
    }

    /**
     * Whether tapping [choiceId] would change nothing for a profile whose stored id is [storedId]
     * (null = none, i.e. Classic). Compared with the stored id, not the shown pack: a profile on a
     * deleted or rejected theme shows Classic, and tapping Classic must still clear that choice.
     */
    fun isCurrentChoice(choiceId: String, storedId: String?): Boolean =
        choiceId == (storedId?.trim()?.takeIf { it.isNotEmpty() } ?: ThemePacks.CLASSIC_ID)

    /**
     * Built-ins first (in their order), then every live library theme by name (case-insensitive), then id.
     * A usable theme shows its checked pack's name and author; one that couldn't load, the record's.
     */
    fun pickerChoices(library: List<ThemeLibraryEntry>): List<ThemeChoice> =
        ThemePacks.BUILT_IN.map { ThemeChoice(it.id, it.name, it.author, builtIn = true, pack = it, error = null) } +
            library.filter { !it.record.deleted && it.id !in ThemePacks.BUILT_IN_IDS }
                .map { ThemeChoice(it.id, it.pack?.name ?: it.record.name, it.pack?.author ?: it.record.author, builtIn = false, pack = it.pack, error = it.error) }
                .sortedWith(compareBy<ThemeChoice>({ it.name.lowercase(java.util.Locale.ROOT) }, { it.id }))
}
