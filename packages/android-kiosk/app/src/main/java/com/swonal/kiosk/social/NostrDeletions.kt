package com.swonal.kiosk.social

import com.swonal.kiosk.db.StoredFriendActivityRecord
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.IsoTime
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

/**
 * NIP-09 deletion requests (kind 5) for Swocial posts: building ours and honouring everyone's.
 *
 * A request lists the posts it deletes as `["e", <event id>]` and, for addressable posts
 * (kinds 30000-39999, such as workouts 30101 and routines 30102), `["a", "<kind>:<pubkey>:<d>"]`,
 * which covers every version of that post up to the request's `created_at`. A request only
 * counts for posts by its own author.
 */
object NostrDeletions {
    const val KIND_DELETION = 5
    const val WORKOUT_D_PREFIX = "swonal-session-"
    const val ROUTINE_D_PREFIX = "swonal-routine-"

    /** One post to delete: its event id when known, and its kind and `d` tag when addressable. */
    data class Target(val eventId: String?, val kind: Int, val dTag: String?)

    fun workoutDTag(sessionId: String): String = WORKOUT_D_PREFIX + sessionId

    fun address(kind: Int, pubkeyHex: String, dTag: String): String =
        "$kind:${pubkeyHex.lowercase(Locale.US)}:$dTag"

    fun isAddressable(kind: Int): Boolean = kind in 30000..39999

    fun dTagOf(ev: NostrSignedEvent): String? =
        ev.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)

    /**
     * The `d` tag a Swonal post carries, rebuilt from its content (the activity cache keeps no tags):
     * `swonal-session-<sessionId>` for a workout, `swonal-routine-<templateId>` for a routine.
     */
    fun dTagFromContent(kind: Int, contentJson: String): String? {
        val obj = runCatching { SwonalJson.parseToJsonElement(contentJson).jsonObject }.getOrNull() ?: return null
        return when (kind) {
            LocalNostrSwocialEngine.KIND_WORKOUT ->
                obj["sessionId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { WORKOUT_D_PREFIX + it }
            LocalNostrSwocialEngine.KIND_ROUTINE ->
                obj["templateId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { ROUTINE_D_PREFIX + it }
            else -> null
        }
    }

    /** The session id a workout post's content names, or null. */
    fun sessionIdOf(contentJson: String): String? =
        runCatching { SwonalJson.parseToJsonElement(contentJson).jsonObject }.getOrNull()
            ?.get("sessionId")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    /** Tags for a deletion request by [authorPubkeyHex]: `e` per known event, `a` per address, one `k` per kind. */
    fun deletionTags(authorPubkeyHex: String, targets: List<Target>): List<List<String>> {
        val tags = mutableListOf<List<String>>()
        val seen = mutableSetOf<String>()
        for (t in targets) {
            t.eventId?.takeIf { it.isNotBlank() }?.let { if (seen.add("e:$it")) tags += listOf("e", it) }
        }
        for (t in targets) {
            val d = t.dTag ?: continue
            if (!isAddressable(t.kind)) continue
            val a = address(t.kind, authorPubkeyHex, d)
            if (seen.add("a:$a")) tags += listOf("a", a)
        }
        targets.map { it.kind }.distinct().sorted().forEach { tags += listOf("k", it.toString()) }
        return tags
    }

    /** A signed kind-5 request deleting [targets]; the key signs here and never leaves the device. */
    fun signDeletion(
        privKeyHex: String,
        targets: List<Target>,
        reason: String,
        createdAtSec: Long = System.currentTimeMillis() / 1000L
    ): NostrSignedEvent {
        require(targets.isNotEmpty()) { "Nothing to delete" }
        val pubkey = NostrCrypto.getPublicKeyHex(privKeyHex)
        return NostrCrypto.signEvent(privKeyHex, KIND_DELETION, deletionTags(pubkey, targets), reason, createdAtSec)
    }

    /** Session ids a request of ours names through workout `a` tags. */
    fun workoutSessionIdsIn(req: NostrSignedEvent): List<String> =
        req.tags.filter { it.size >= 2 && it[0] == "a" }
            .mapNotNull { tag ->
                val parts = tag[1].split(":", limit = 3)
                if (parts.size == 3 && parts[0] == LocalNostrSwocialEngine.KIND_WORKOUT.toString() && parts[2].startsWith(WORKOUT_D_PREFIX)) {
                    parts[2].removePrefix(WORKOUT_D_PREFIX)
                } else {
                    null
                }
            }

    fun eventIdsIn(req: NostrSignedEvent): List<String> =
        req.tags.filter { it.size >= 2 && it[0] == "e" }.map { it[1] }

    /** True if the single request [req] deletes [ev] (same rules as [Index]). */
    fun covers(req: NostrSignedEvent, ev: NostrSignedEvent): Boolean = Index(listOf(req)).isDeleted(ev)

    /**
     * What a set of deletion requests deletes. Each request counts only for posts by its own author.
     * Signatures are not checked here: every caller verifies a request before storing it (or signed
     * it itself), so pass only verified requests.
     */
    class Index(requests: List<NostrSignedEvent>) {
        /** event id -> authors whose requests name it (only the post's own author counts). */
        private val deletedIds = HashMap<String, MutableSet<String>>()
        /** address -> latest `created_at` of a request deleting it. */
        private val deletedAddresses = HashMap<String, Long>()

        init {
            for (req in requests) {
                if (req.kind != KIND_DELETION) continue
                val author = req.pubkey.lowercase(Locale.US)
                for (tag in req.tags) {
                    if (tag.size < 2) continue
                    when (tag[0]) {
                        "e" -> deletedIds.getOrPut(tag[1].lowercase(Locale.US)) { mutableSetOf() }.add(author)
                        "a" -> {
                            val parts = tag[1].split(":", limit = 3)
                            if (parts.size == 3 && parts[1].lowercase(Locale.US) == author) {
                                val key = address(parts[0].toIntOrNull() ?: continue, author, parts[2])
                                val prev = deletedAddresses[key]
                                if (prev == null || req.created_at > prev) deletedAddresses[key] = req.created_at
                            }
                        }
                    }
                }
            }
        }

        val isEmpty: Boolean get() = deletedIds.isEmpty() && deletedAddresses.isEmpty()

        fun isDeleted(eventId: String, authorPubkeyHex: String, kind: Int, dTag: String?, createdAtSec: Long): Boolean {
            val author = authorPubkeyHex.lowercase(Locale.US)
            if (deletedIds[eventId.lowercase(Locale.US)]?.contains(author) == true) return true
            if (dTag != null && isAddressable(kind)) {
                val until = deletedAddresses[address(kind, author, dTag)]
                if (until != null && createdAtSec <= until) return true
            }
            return false
        }

        fun isDeleted(ev: NostrSignedEvent): Boolean =
            isDeleted(ev.id, ev.pubkey, ev.kind, dTagOf(ev), ev.created_at)

        fun isDeleted(row: StoredFriendActivityRecord): Boolean =
            isDeleted(
                row.eventId, row.friendPubkeyHex, row.kind,
                dTagFromContent(row.kind, row.contentJson),
                IsoTime.parseUtcMs(row.createdAt, 0L) / 1000L
            )
    }
}
