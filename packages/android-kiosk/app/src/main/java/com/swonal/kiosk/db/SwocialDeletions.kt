package com.swonal.kiosk.db

import com.swonal.kiosk.model.SwonalJson
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

// --- Swocial (Nostr) deletion requests and the friend_activities rows they remove ---

/**
 * A stored NIP-09 deletion request (kind 5). [relayStatus]: relay -> its last answer to ours ("ok",
 * "rejected: ...", "no reply", "unreachable", "error: ..."); an "ok" is never replaced. [attempts]
 * counts sends (the first included); [lastAttemptMs] is when the last one went out.
 */
data class StoredNostrDeletion(
    val id: String,
    val authorPubkeyHex: String,
    val createdAtSec: Long,
    val eventJson: String,
    val own: Boolean,
    val relayStatus: Map<String, String>,
    val attempts: Int,
    val lastAttemptMs: Long
) {
    val relaysOk: Int get() = relayStatus.values.count { it == RELAY_STATUS_OK }

    companion object {
        const val RELAY_STATUS_OK = "ok"
    }
}

private fun decodeStatus(json: String): Map<String, String> =
    runCatching { SwonalJson.decodeFromString(MapSerializer(String.serializer(), String.serializer()), json) }.getOrDefault(emptyMap())

private fun encodeStatus(status: Map<String, String>): String =
    SwonalJson.encodeToString(MapSerializer(String.serializer(), String.serializer()), status)

/** Merges [update] into [current]: an "ok" stays "ok"; anything else takes the newer answer. */
internal fun mergeRelayStatus(current: Map<String, String>, update: Map<String, String>): Map<String, String> {
    val out = LinkedHashMap(current)
    for ((relay, status) in update) {
        if (out[relay] == StoredNostrDeletion.RELAY_STATUS_OK) continue
        out[relay] = status
    }
    return out
}

/** Stores request [id] once. A save of one we already have only merges [relayStatus] into it. */
suspend fun SwonalDatabase.saveNostrDeletion(
    id: String,
    authorPubkeyHex: String,
    createdAtSec: Long,
    eventJson: String,
    own: Boolean,
    relayStatus: Map<String, String> = emptyMap()
) = withTx { c ->
    val existing = c.prepare("SELECT relay_status_json FROM nostr_deletions WHERE id = ?").useStmt { s ->
        s.bindText(1, id)
        if (s.step()) s.getText(0) else null
    }
    if (existing != null) {
        if (relayStatus.isNotEmpty()) {
            c.prepare("UPDATE nostr_deletions SET relay_status_json = ? WHERE id = ?").useStmt { s ->
                s.bindText(1, encodeStatus(mergeRelayStatus(decodeStatus(existing), relayStatus)))
                s.bindText(2, id)
                s.step()
            }
        }
        return@withTx
    }
    c.prepare(
        """
        INSERT INTO nostr_deletions(id, author_pubkey_hex, created_at_sec, event_json, own, relay_status_json, attempts, last_attempt_ms, received_at_ms)
        VALUES (?, ?, ?, ?, ?, ?, 0, 0, ?)
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, id)
        s.bindText(2, authorPubkeyHex.lowercase())
        s.bindLong(3, createdAtSec)
        s.bindText(4, eventJson)
        s.bindInt(5, if (own) 1 else 0)
        s.bindText(6, encodeStatus(relayStatus))
        s.bindLong(7, System.currentTimeMillis())
        s.step()
    }
    Unit
}

/** Records one send of request [id]: merges the relays' answers and counts the attempt. */
suspend fun SwonalDatabase.recordNostrDeletionSend(id: String, results: Map<String, String>, nowMs: Long = System.currentTimeMillis()) = withTx { c ->
    val current = c.prepare("SELECT relay_status_json FROM nostr_deletions WHERE id = ?").useStmt { s ->
        s.bindText(1, id)
        if (s.step()) s.getText(0) else null
    } ?: return@withTx
    c.prepare("UPDATE nostr_deletions SET relay_status_json = ?, attempts = attempts + 1, last_attempt_ms = ? WHERE id = ?").useStmt { s ->
        s.bindText(1, encodeStatus(mergeRelayStatus(decodeStatus(current), results)))
        s.bindLong(2, nowMs)
        s.bindText(3, id)
        s.step()
    }
    Unit
}

suspend fun SwonalDatabase.listNostrDeletions(): List<StoredNostrDeletion> = withDb { c ->
    c.prepare(
        "SELECT id, author_pubkey_hex, created_at_sec, event_json, own, relay_status_json, attempts, last_attempt_ms FROM nostr_deletions ORDER BY created_at_sec ASC"
    ).useStmt { s ->
        val out = mutableListOf<StoredNostrDeletion>()
        while (s.step()) {
            out += StoredNostrDeletion(
                id = s.getText(0),
                authorPubkeyHex = s.getText(1),
                createdAtSec = s.getLong(2),
                eventJson = s.getText(3),
                own = s.getInt(4) != 0,
                relayStatus = decodeStatus(s.getText(5)),
                attempts = s.getInt(6),
                lastAttemptMs = s.getLong(7)
            )
        }
        out
    }
}

/** Every cached activity by [pubkeys] (all kinds, or only [kind]); no limit, newest first. */
suspend fun SwonalDatabase.listFriendActivitiesBy(pubkeys: Collection<String>, kind: Int? = null): List<StoredFriendActivityRecord> = withDb { c ->
    val keys = pubkeys.map { it.lowercase() }.distinct()
    if (keys.isEmpty()) return@withDb emptyList()
    val placeholders = keys.joinToString(",") { "?" }
    val kindFilter = if (kind != null) " AND kind = ?" else ""
    c.prepare(
        """
        SELECT id, friend_pubkey_hex, friend_display_name, event_id, kind, created_at, content_json, received_at
        FROM friend_activities
        WHERE friend_pubkey_hex IN ($placeholders)$kindFilter
        ORDER BY created_at DESC
        """.trimIndent()
    ).useStmt { s ->
        keys.forEachIndexed { i, k -> s.bindText(i + 1, k) }
        if (kind != null) s.bindInt(keys.size + 1, kind)
        val out = mutableListOf<StoredFriendActivityRecord>()
        while (s.step()) {
            out += StoredFriendActivityRecord(
                id = s.getText(0),
                friendPubkeyHex = s.getText(1),
                friendDisplayName = getNullableText(s, 2),
                eventId = s.getText(3),
                kind = s.getInt(4),
                createdAt = s.getText(5),
                contentJson = s.getText(6),
                receivedAt = s.getText(7)
            )
        }
        out
    }
}

/** Removes cached activities by event id; returns how many rows went. */
suspend fun SwonalDatabase.deleteFriendActivitiesByEventIds(eventIds: Collection<String>): Int = withTx { c ->
    var removed = 0
    for (id in eventIds.distinct()) {
        c.prepare("DELETE FROM friend_activities WHERE event_id = ?").useStmt { s ->
            s.bindText(1, id)
            s.step()
        }
        removed += queryLongUnlocked(c, "SELECT changes()").toInt()
    }
    removed
}

/**
 * The ids among [sessionIds] that still exist as workout sessions (any lifter; a prepared row counts).
 * Sessions are deleted outright today; if the schema gains a deletion mark (`deleted_at_ms`, as the
 * History delete work proposes), a marked session counts as gone.
 */
suspend fun SwonalDatabase.existingSessionIds(sessionIds: Collection<String>): Set<String> = withDb { c ->
    val ids = sessionIds.distinct()
    if (ids.isEmpty()) return@withDb emptySet()
    val hasDeletionMark = c.prepare("PRAGMA table_info(workout_sessions)").useStmt { s ->
        var found = false
        while (s.step()) if (s.getText(1) == "deleted_at_ms") found = true
        found
    }
    val notDeleted = if (hasDeletionMark) " AND deleted_at_ms IS NULL" else ""
    val out = mutableSetOf<String>()
    for (chunk in ids.chunked(400)) {
        val placeholders = chunk.joinToString(",") { "?" }
        c.prepare("SELECT id FROM workout_sessions WHERE id IN ($placeholders)$notDeleted").useStmt { s ->
            chunk.forEachIndexed { i, id -> s.bindText(i + 1, id) }
            while (s.step()) out += s.getText(0)
        }
    }
    out
}
