package com.swonal.kiosk.db

// --- Swocial (Nostr) deletion requests and the friend_activities rows they remove ---

/** A stored NIP-09 deletion request (kind 5). [relaysOk] counts relays that accepted ours. */
data class StoredNostrDeletion(
    val id: String,
    val authorPubkeyHex: String,
    val createdAtSec: Long,
    val eventJson: String,
    val own: Boolean,
    val relaysOk: Int
)

/** Stores [id] once; a later save of the same request keeps the highest relay count. */
suspend fun SwonalDatabase.saveNostrDeletion(
    id: String,
    authorPubkeyHex: String,
    createdAtSec: Long,
    eventJson: String,
    own: Boolean,
    relaysOk: Int
) = withTx { c ->
    c.prepare(
        """
        INSERT INTO nostr_deletions(id, author_pubkey_hex, created_at_sec, event_json, own, relays_ok, received_at_ms)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET relays_ok = MAX(nostr_deletions.relays_ok, excluded.relays_ok)
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, id)
        s.bindText(2, authorPubkeyHex.lowercase())
        s.bindLong(3, createdAtSec)
        s.bindText(4, eventJson)
        s.bindInt(5, if (own) 1 else 0)
        s.bindInt(6, relaysOk)
        s.bindLong(7, System.currentTimeMillis())
        s.step()
    }
    Unit
}

suspend fun SwonalDatabase.setNostrDeletionRelaysOk(id: String, relaysOk: Int) = withTx { c ->
    c.prepare("UPDATE nostr_deletions SET relays_ok = MAX(relays_ok, ?) WHERE id = ?").useStmt { s ->
        s.bindInt(1, relaysOk)
        s.bindText(2, id)
        s.step()
    }
    Unit
}

suspend fun SwonalDatabase.listNostrDeletions(): List<StoredNostrDeletion> = withDb { c ->
    c.prepare(
        "SELECT id, author_pubkey_hex, created_at_sec, event_json, own, relays_ok FROM nostr_deletions ORDER BY created_at_sec ASC"
    ).useStmt { s ->
        val out = mutableListOf<StoredNostrDeletion>()
        while (s.step()) {
            out += StoredNostrDeletion(
                id = s.getText(0),
                authorPubkeyHex = s.getText(1),
                createdAtSec = s.getLong(2),
                eventJson = s.getText(3),
                own = s.getInt(4) != 0,
                relaysOk = s.getInt(5)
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
 * The ids among [sessionIds] that still exist as workout sessions (any lifter). A session carrying
 * a deletion mark (`deleted_at_ms`, where the schema has that column) counts as gone.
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
