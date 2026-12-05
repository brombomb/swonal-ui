package com.swonal.kiosk.social

import com.swonal.kiosk.db.StoredFriendRecord
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.deleteFriend
import com.swonal.kiosk.db.deleteFriendActivitiesByEventIds
import com.swonal.kiosk.db.existingSessionIds
import com.swonal.kiosk.db.getFriendActivityByEventId
import com.swonal.kiosk.db.getNostrCredentials
import com.swonal.kiosk.db.listFriendActivities
import com.swonal.kiosk.db.listFriendActivitiesBy
import com.swonal.kiosk.db.listNostrDeletions
import com.swonal.kiosk.db.listFriends
import com.swonal.kiosk.db.saveNostrDeletion
import com.swonal.kiosk.db.saveNostrIdentity
import com.swonal.kiosk.db.setNostrDeletionRelaysOk
import com.swonal.kiosk.db.updateFriendLastSeen
import com.swonal.kiosk.db.upsertFriend
import com.swonal.kiosk.db.upsertFriendActivity
import com.swonal.kiosk.model.SharedExerciseRef
import com.swonal.kiosk.model.SharedRoutineExercises
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.round

@Serializable
data class LocalNostrIdentity(
    val userId: String,
    val userName: String,
    val npub: String,
    val pubkeyHex: String,
    val shareWorkouts: Boolean,
    val relays: List<String>
)

@Serializable
data class LocalFeedReaction(
    val id: String,
    val authorPubkey: String,
    val authorName: String,
    val emoji: String,
    val createdAt: String
)

@Serializable
data class LocalFeedItem(
    val id: String,
    val kind: Int,
    val authorPubkey: String,
    val authorName: String,
    val createdAt: String,
    val payload: JsonObject,
    val reactions: List<LocalFeedReaction> = emptyList()
)

/** A sent (or queued) deletion request for workout posts. [relayResults]: relay -> "ok" or why not. */
@Serializable
data class SwocialRetraction(
    val deletionEventId: String,
    val sessionIds: List<String>,
    val eventIds: List<String>,
    val relaysOk: Int,
    val relayResults: Map<String, String>
)

/** One of the lifter's workout posts whose session is gone from this Tonal. */
@Serializable
data class SwocialOrphanPost(
    val sessionId: String,
    val eventIds: List<String>,
    val postedAt: String,
    val routineName: String? = null,
    val completedAt: String? = null,
    val totalVolumeLb: Int? = null,
    val setsCount: Int? = null,
    val seenOnRelays: Boolean,
    val inLocalFeed: Boolean
)

/**
 * Result of [LocalNostrSwocialEngine.retractOrphanWorkoutPosts]. [keptSessionIds]: sessions that have
 * posts and still exist (never retracted). [ignoredSessionIds]: requested ids that are not orphans.
 */
@Serializable
data class SwocialOrphanReport(
    val dryRun: Boolean,
    val pubkeyHex: String,
    val relaysQueried: List<String>,
    val orphans: List<SwocialOrphanPost>,
    val keptSessionIds: List<String>,
    val ignoredSessionIds: List<String> = emptyList(),
    val retraction: SwocialRetraction? = null
)

/**
 * Serverless decentralized P2P Swocial engine backed by [SwonalDatabase] and OkHttp WebSockets.
 * Zero central server required — signs/verifies BIP-340 Schnorr events directly on the Tonal.
 */
class LocalNostrSwocialEngine(
    private val db: SwonalDatabase,
    tlsConfig: SwonalTlsConfig? = null,
    httpClientOverride: OkHttpClient? = null
) {
    private val wsClient: OkHttpClient = httpClientOverride ?: OkHttpClient.Builder().apply {
        connectTimeout(4, TimeUnit.SECONDS)
        readTimeout(5, TimeUnit.SECONDS)
        writeTimeout(4, TimeUnit.SECONDS)
        if (tlsConfig != null) {
            sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
        }
    }.build()

    suspend fun getOrCreateIdentity(userId: String): LocalNostrIdentity {
        val creds = db.getNostrCredentials(userId)
            ?: throw IllegalArgumentException("User not found: $userId")
        val relays = creds.relays.ifEmpty { DEFAULT_RELAYS }
        if (!creds.privKeyHex.isNullOrBlank() && !creds.pubKeyHex.isNullOrBlank() && !creds.npub.isNullOrBlank()) {
            return LocalNostrIdentity(
                userId = creds.userId,
                userName = creds.userName,
                npub = creds.npub,
                pubkeyHex = creds.pubKeyHex,
                shareWorkouts = creds.shareWorkouts,
                relays = relays
            )
        }
        val privHex = NostrCrypto.generateSecretKeyHex()
        val pubHex = NostrCrypto.getPublicKeyHex(privHex)
        val npub = NostrCrypto.npubEncode(pubHex)
        db.saveNostrIdentity(userId, privHex, pubHex, npub, relays, null)
        return LocalNostrIdentity(userId, creds.userName, npub, pubHex, creds.shareWorkouts, relays)
    }

    suspend fun updateIdentitySettings(
        userId: String,
        shareWorkouts: Boolean? = null,
        relays: List<String>? = null
    ): LocalNostrIdentity {
        getOrCreateIdentity(userId)
        val cleanRelays = relays
            ?.map { it.trim() }
            ?.filter { it.startsWith("wss://") || it.startsWith("ws://") }
            ?.takeIf { it.isNotEmpty() }
            ?: getOrCreateIdentity(userId).relays
        db.saveNostrIdentity(userId, null, null, null, cleanRelays, shareWorkouts)
        return getOrCreateIdentity(userId)
    }

    suspend fun listFriends(userId: String): List<StoredFriendRecord> = db.listFriends(userId)

    suspend fun addFriend(userId: String, npubOrHex: String, displayName: String?): StoredFriendRecord {
        val (pubHex, npub) = NostrCrypto.normalizePubkey(npubOrHex)
        val ident = getOrCreateIdentity(userId)
        require(!ident.pubkeyHex.equals(pubHex, ignoreCase = true)) {
            "Cannot add yourself as a friend"
        }
        val finalName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: "Lifter-${pubHex.take(6)}"
        return db.upsertFriend(userId, npub, pubHex, finalName, SwonalJson.encodeToString(DEFAULT_RELAYS))
    }

    suspend fun removeFriend(userId: String, friendId: String): Boolean = db.deleteFriend(userId, friendId)

    suspend fun publishWorkout(session: WorkoutSession, prs: List<String> = emptyList()): NostrSignedEvent? {
        val ident = getOrCreateIdentity(session.userId)
        if (!ident.shareWorkouts) return null
        val creds = db.getNostrCredentials(session.userId) ?: return null
        val privHex = creds.privKeyHex ?: return null

        val setsCount = session.setLogs.size
        val repsCount = session.setLogs.sumOf { it.repsCompleted }
        val startedMs = IsoTime.parseUtcMs(session.startedAt, System.currentTimeMillis())
        val completedMs = session.completedAt?.let { IsoTime.parseUtcMs(it, System.currentTimeMillis()) } ?: System.currentTimeMillis()
        val durationSec = ((completedMs - startedMs) / 1000L).coerceAtLeast(0L)
        val routineName = session.template?.name ?: "Free Lift"

        val payload = buildJsonObject {
            put("type", "workout_completion")
            put("sessionId", session.id)
            put("userName", ident.userName)
            put("routineName", routineName)
            put("templateName", routineName)
            put("totalVolumeLb", round(session.totalVolume).toInt())
            put("totalSets", setsCount)
            put("setsCount", setsCount)
            put("repsCount", repsCount)
            put("prCount", prs.size)
            put("durationSec", durationSec)
            put("prs", buildJsonArray { prs.forEach { add(JsonPrimitive(it)) } })
            put("summaryText", "Completed $routineName: ${round(session.totalVolume).toInt()} lb across $setsCount sets! 💪")
            put("completedAt", IsoTime.formatUtc(completedMs))
        }
        val tags = listOf(
            listOf("d", "swonal-session-${session.id}"),
            listOf("t", "swonal"),
            listOf("t", "workout"),
            listOf("app", "swonal"),
            listOf("title", routineName)
        )
        val ev = NostrCrypto.signEvent(privHex, KIND_WORKOUT, tags, SwonalJson.encodeToString(payload))
        db.upsertFriendActivity(
            friendPubkeyHex = ident.pubkeyHex,
            friendDisplayName = ident.userName,
            eventId = ev.id,
            kind = ev.kind,
            createdAtIso = IsoTime.formatUtc(ev.created_at * 1000L),
            contentJson = ev.content
        )
        publishToRelays(ident.relays, ev)
        return ev
    }

    suspend fun publishRoutine(userId: String, template: WorkoutTemplate): NostrSignedEvent {
        val ident = getOrCreateIdentity(userId)
        val privHex = db.getNostrCredentials(userId)?.privKeyHex ?: error("Missing Nostr private key")
        // Exercise ids are per install: names let another install match them (see SharedExerciseRef).
        val exerciseRefs = db.getSharedExerciseRefs(SharedRoutineExercises.exerciseIds(template.blocks))
        val payload = buildJsonObject {
            put("type", "routine_share")
            put("templateId", template.id)
            put("name", template.name)
            put("description", template.description.orEmpty())
            put("authorName", ident.userName)
            put("blocks", SwonalJson.encodeToJsonElement(ListSerializer(WorkoutBlock.serializer()), template.blocks))
            put("exercises", SwonalJson.encodeToJsonElement(ListSerializer(SharedExerciseRef.serializer()), exerciseRefs))
            put("sharedAt", IsoTime.nowIso())
        }
        val tags = listOf(
            listOf("d", "swonal-routine-${template.id}"),
            listOf("t", "swonal"),
            listOf("t", "routine"),
            listOf("app", "swonal"),
            listOf("title", template.name)
        )
        val ev = NostrCrypto.signEvent(privHex, KIND_ROUTINE, tags, SwonalJson.encodeToString(payload))
        db.upsertFriendActivity(
            friendPubkeyHex = ident.pubkeyHex,
            friendDisplayName = ident.userName,
            eventId = ev.id,
            kind = ev.kind,
            createdAtIso = IsoTime.formatUtc(ev.created_at * 1000L),
            contentJson = ev.content
        )
        publishToRelays(ident.relays, ev)
        return ev
    }

    suspend fun importRoutine(userId: String, eventId: String): WorkoutTemplate {
        val activity = db.getFriendActivityByEventId(eventId)
            ?: throw IllegalArgumentException("Shared routine not found in activity cache")
        require(activity.kind == KIND_ROUTINE) { "Event is not a shared routine" }
        val parsed = runCatching { SwonalJson.parseToJsonElement(activity.contentJson).jsonObject }.getOrNull()
            ?: throw IllegalArgumentException("Corrupt routine payload in activity record")
        val friendAuthor = activity.friendDisplayName?.takeIf { it.isNotBlank() } ?: "Friend"
        val rName = parsed["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val name = if (rName != null) "$rName (from $friendAuthor)" else "Shared Routine (from $friendAuthor)"
        val desc = parsed["description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "Shared peer-to-peer via Nostr by $friendAuthor"
        val blocksEl = parsed["blocks"]
        val blocks = when {
            blocksEl is JsonArray -> runCatching { SwonalJson.decodeFromJsonElement<List<WorkoutBlock>>(blocksEl) }.getOrNull()
            blocksEl != null -> runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(blocksEl.jsonPrimitive.content) }.getOrNull()
            else -> emptyList()
        } ?: throw IllegalArgumentException("Corrupt routine payload in activity record")
        // A shared routine usually comes from another install, whose exercise ids don't exist here.
        // Match them by the names the payload carries; refuse (UnknownExerciseException -> HTTP 400)
        // if any can't be matched, rather than store steps that would run against the wrong movement.
        return db.createTemplate(
            userId, name, desc, blocks,
            sharedExercises = SharedRoutineExercises.parseRefs(parsed["exercises"])
        )
    }

    suspend fun publishReaction(
        userId: String,
        targetEventId: String,
        targetPubkey: String,
        emoji: String
    ): NostrSignedEvent {
        val ident = getOrCreateIdentity(userId)
        val privHex = db.getNostrCredentials(userId)?.privKeyHex ?: error("Missing Nostr private key")
        val cleanEmoji = emoji.trim().ifBlank { "💪" }
        val contentJson = SwonalJson.encodeToString(
            buildJsonObject {
                put("emoji", cleanEmoji)
                put("targetEventId", targetEventId)
                put("targetPubkey", targetPubkey)
            }
        )
        val ev = NostrCrypto.signEvent(
            privKeyHex = privHex,
            kind = KIND_REACTION,
            tags = listOf(listOf("e", targetEventId), listOf("p", targetPubkey), listOf("k", KIND_WORKOUT.toString())),
            content = contentJson
        )
        db.upsertFriendActivity(
            friendPubkeyHex = ident.pubkeyHex,
            friendDisplayName = ident.userName,
            eventId = ev.id,
            kind = ev.kind,
            createdAtIso = IsoTime.formatUtc(ev.created_at * 1000L),
            contentJson = contentJson
        )
        publishToRelays(ident.relays, ev)
        return ev
    }

    suspend fun syncFeed(userId: String): Int {
        val ident = getOrCreateIdentity(userId)
        resendPendingDeletions(ident)
        val friends = db.listFriends(userId)
        val friendMap = friends.associateBy { it.pubkeyHex.lowercase(Locale.US) }
        val watched = (friends.map { it.pubkeyHex.lowercase(Locale.US) } + ident.pubkeyHex.lowercase(Locale.US)).distinct()
        if (watched.isEmpty()) return 0

        val postFilter = buildJsonObject {
            put("kinds", buildJsonArray { add(JsonPrimitive(KIND_WORKOUT)); add(JsonPrimitive(KIND_ROUTINE)); add(JsonPrimitive(KIND_REACTION)) })
            put("authors", buildJsonArray { watched.forEach { add(JsonPrimitive(it)) } })
            put("limit", 100)
        }
        val reactionFilter = buildJsonObject {
            put("kinds", buildJsonArray { add(JsonPrimitive(KIND_REACTION)) })
            put("#p", buildJsonArray { watched.forEach { add(JsonPrimitive(it)) } })
            put("limit", 100)
        }
        // Deletion requests (NIP-09) by the same people, so a post they deleted stays gone even
        // where a relay still serves it.
        val deletionFilter = buildJsonObject {
            put("kinds", buildJsonArray { add(JsonPrimitive(NostrDeletions.KIND_DELETION)) })
            put("authors", buildJsonArray { watched.forEach { add(JsonPrimitive(it)) } })
            put("limit", 200)
        }

        val events = query(ident.relays, listOf(postFilter, reactionFilter, deletionFilter), timeoutMs = 4500L)
            .filter { NostrCrypto.verifyEvent(it) }
        val watchedSet = watched.toSet()
        val selfLower = ident.pubkeyHex.lowercase(Locale.US)
        for (del in events.filter { it.kind == NostrDeletions.KIND_DELETION }) {
            val author = del.pubkey.lowercase(Locale.US)
            if (author !in watchedSet) continue
            // One served by a relay is on at least that relay: no need to send ours again.
            db.saveNostrDeletion(del.id, author, del.created_at, encodeEvent(del), own = author == selfLower, relaysOk = if (author == selfLower) 1 else 0)
        }
        val deletions = loadDeletionIndex()
        purgeDeletedActivities(watched, deletions)

        var count = 0
        for (ev in events) {
            if (ev.kind == NostrDeletions.KIND_DELETION) continue
            if (deletions.isDeleted(ev)) continue
            val authorLower = ev.pubkey.lowercase(Locale.US)
            val friend = friendMap[authorLower]
            val isSelf = authorLower.equals(ident.pubkeyHex, ignoreCase = true)
            val displayName = friend?.displayName ?: if (isSelf) "${ident.userName} (You)" else null
            val createdIso = IsoTime.formatUtc(ev.created_at * 1000L)
            db.upsertFriendActivity(authorLower, displayName, ev.id, ev.kind, createdIso, ev.content)
            if (friend != null) {
                val prevMs = IsoTime.parseUtcMs(friend.lastSeenAt, 0L)
                if (ev.created_at * 1000L > prevMs) {
                    db.updateFriendLastSeen(userId, authorLower, createdIso)
                }
            }
            count++
        }
        return count
    }

    suspend fun getFeed(userId: String, limit: Int = 50): List<LocalFeedItem> {
        val ident = getOrCreateIdentity(userId)
        val friends = db.listFriends(userId)
        val friendMap = mutableMapOf<String, String>()
        friends.forEach { friendMap[it.pubkeyHex.lowercase(Locale.US)] = it.displayName }
        friendMap[ident.pubkeyHex.lowercase(Locale.US)] = "${ident.userName} (You)"

        val allowed = friendMap.keys.toList()
        if (allowed.isEmpty()) return emptyList()
        val deletions = loadDeletionIndex()
        val allRows = db.listFriendActivities(allowed, limit = 200)
            .let { rows -> if (deletions.isEmpty) rows else rows.filterNot { deletions.isDeleted(it) } }
        val reactionsByTarget = mutableMapOf<String, MutableList<LocalFeedReaction>>()

        for (r in allRows.filter { it.kind == KIND_REACTION }.sortedBy { it.createdAt }) {
            val parsed = runCatching { SwonalJson.parseToJsonElement(r.contentJson).jsonObject }.getOrNull()
            val targetId = parsed?.get("targetEventId")?.jsonPrimitive?.contentOrNull ?: continue
            val emoji = parsed["emoji"]?.jsonPrimitive?.contentOrNull ?: "💪"
            val authorLower = r.friendPubkeyHex.lowercase(Locale.US)
            val list = reactionsByTarget.getOrPut(targetId) { mutableListOf() }
            list += LocalFeedReaction(
                id = r.eventId,
                authorPubkey = authorLower,
                authorName = friendMap[authorLower] ?: r.friendDisplayName ?: "Friend",
                emoji = emoji,
                createdAt = r.createdAt
            )
        }

        return allRows
            .filter { it.kind == KIND_WORKOUT || it.kind == KIND_ROUTINE }
            .take(limit)
            .map { act ->
                val authorLower = act.friendPubkeyHex.lowercase(Locale.US)
                val payload = runCatching { SwonalJson.parseToJsonElement(act.contentJson).jsonObject }
                    .getOrElse { buildJsonObject { put("raw", act.contentJson) } }
                LocalFeedItem(
                    id = act.eventId,
                    kind = act.kind,
                    authorPubkey = authorLower,
                    authorName = friendMap[authorLower] ?: act.friendDisplayName ?: "Friend",
                    createdAt = act.createdAt,
                    payload = payload,
                    reactions = reactionsByTarget[act.eventId].orEmpty()
                )
            }
    }

    // --- Retracting workout posts (NIP-09 deletion requests) ---

    /**
     * Retracts this lifter's Swocial posts for [sessionIds]: one signed kind-5 deletion request
     * (`e` per post, `a` per session address, `k` 30101) sent to the lifter's relays, and the posts
     * removed from the local feed. A session with no post in the local feed is skipped (nothing was
     * shared, or nothing is known to retract). Works whether sharing is on or off.
     *
     * The request is stored before it is sent, so the feed hides the posts at once and a request no
     * relay accepted is sent again on the next feed sync. Throws if the lifter has no Nostr key.
     */
    suspend fun retractWorkoutPosts(userId: String, sessionIds: Collection<String>): SwocialRetraction? {
        val wanted = sessionIds.filter { it.isNotBlank() }.toSet()
        if (wanted.isEmpty()) return null
        val ident = getOrCreateIdentity(userId)
        val posts = ownWorkoutRows(ident)
            .mapNotNull { row -> NostrDeletions.sessionIdOf(row.contentJson)?.takeIf { it in wanted }?.let { it to row.eventId } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, ids) -> ids.toSet() }
        if (posts.isEmpty()) return null
        return retract(ident, posts)
    }

    /**
     * [retractWorkoutPosts] for callers that delete workouts: never throws (a missing key, an offline
     * relay or any other failure is logged and returns null), so the delete itself never fails here.
     */
    suspend fun retractWorkoutPostsBestEffort(userId: String, sessionIds: Collection<String>): SwocialRetraction? =
        try {
            retractWorkoutPosts(userId, sessionIds)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            runCatching { android.util.Log.w(TAG, "Retracting workout posts failed: ${t.message}", t) }
            null
        }

    /**
     * Finds this lifter's workout posts whose session no longer exists on this Tonal (deleted, or a
     * deletion mark where the schema has one), in the local feed and (when [checkRelays]) on the
     * lifter's relays. Posts already retracted are left out; a post with no session id is never one.
     * With [dryRun] (the default) nothing is sent: the report lists what would be retracted. Otherwise
     * the orphans (only those in [onlySessionIds], when given) are retracted in one request.
     */
    suspend fun retractOrphanWorkoutPosts(
        userId: String,
        dryRun: Boolean = true,
        onlySessionIds: Set<String>? = null,
        checkRelays: Boolean = true
    ): SwocialOrphanReport {
        val ident = getOrCreateIdentity(userId)
        val self = ident.pubkeyHex.lowercase(Locale.US)

        // A dry run sends nothing, not even an earlier request still waiting for a relay.
        if (!dryRun) resendPendingDeletions(ident)
        val relayPosts = if (checkRelays) {
            val filters = listOf(
                buildJsonObject {
                    put("kinds", buildJsonArray { add(JsonPrimitive(KIND_WORKOUT)) })
                    put("authors", buildJsonArray { add(JsonPrimitive(self)) })
                    put("limit", 500)
                },
                buildJsonObject {
                    put("kinds", buildJsonArray { add(JsonPrimitive(NostrDeletions.KIND_DELETION)) })
                    put("authors", buildJsonArray { add(JsonPrimitive(self)) })
                    put("limit", 500)
                }
            )
            val found = query(ident.relays, filters, timeoutMs = 6000L)
                .filter { it.pubkey.equals(self, ignoreCase = true) && NostrCrypto.verifyEvent(it) }
            found.filter { it.kind == NostrDeletions.KIND_DELETION }.forEach {
                db.saveNostrDeletion(it.id, self, it.created_at, encodeEvent(it), own = true, relaysOk = 1)
            }
            found.filter { it.kind == KIND_WORKOUT }
        } else {
            emptyList()
        }
        val deletions = loadDeletionIndex()

        // sessionId -> post facts, from both sources.
        data class Post(val eventId: String, val createdAtSec: Long, val content: String, val onRelay: Boolean, val inFeed: Boolean)
        val bySession = linkedMapOf<String, MutableMap<String, Post>>()
        fun add(sessionId: String?, p: Post) {
            if (sessionId == null) return
            val m = bySession.getOrPut(sessionId) { linkedMapOf() }
            val prev = m[p.eventId]
            m[p.eventId] = if (prev == null) p else prev.copy(onRelay = prev.onRelay || p.onRelay, inFeed = prev.inFeed || p.inFeed)
        }
        for (row in ownWorkoutRows(ident)) {
            if (deletions.isDeleted(row)) continue
            add(NostrDeletions.sessionIdOf(row.contentJson), Post(row.eventId, IsoTime.parseUtcMs(row.createdAt, 0L) / 1000L, row.contentJson, onRelay = false, inFeed = true))
        }
        for (ev in relayPosts) {
            if (deletions.isDeleted(ev)) continue
            add(NostrDeletions.sessionIdOf(ev.content), Post(ev.id, ev.created_at, ev.content, onRelay = true, inFeed = false))
        }

        val existing = db.existingSessionIds(bySession.keys)
        val orphans = bySession
            .filterKeys { it !in existing }
            .map { (sessionId, postsById) ->
                val posts = postsById.values.sortedByDescending { it.createdAtSec }
                val latest = posts.first()
                val payload = runCatching { SwonalJson.parseToJsonElement(latest.content).jsonObject }.getOrNull()
                SwocialOrphanPost(
                    sessionId = sessionId,
                    eventIds = posts.map { it.eventId },
                    postedAt = IsoTime.formatUtc(latest.createdAtSec * 1000L),
                    routineName = payload?.get("routineName")?.jsonPrimitive?.contentOrNull,
                    completedAt = payload?.get("completedAt")?.jsonPrimitive?.contentOrNull,
                    totalVolumeLb = payload?.get("totalVolumeLb")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toInt(),
                    setsCount = payload?.get("setsCount")?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                    seenOnRelays = posts.any { it.onRelay },
                    inLocalFeed = posts.any { it.inFeed }
                )
            }
            .sortedBy { it.postedAt }
        val selected = if (onlySessionIds == null) orphans else orphans.filter { it.sessionId in onlySessionIds }
        val notOrphans = onlySessionIds?.filter { id -> orphans.none { it.sessionId == id } }?.sorted().orEmpty()

        val retraction = if (!dryRun && selected.isNotEmpty()) {
            retract(ident, selected.associate { it.sessionId to it.eventIds.toSet() })
        } else {
            null
        }
        return SwocialOrphanReport(
            dryRun = dryRun,
            pubkeyHex = self,
            relaysQueried = if (checkRelays) ident.relays else emptyList(),
            orphans = selected,
            keptSessionIds = bySession.keys.filter { it in existing }.sorted(),
            ignoredSessionIds = notOrphans,
            retraction = retraction
        )
    }

    private suspend fun retract(ident: LocalNostrIdentity, posts: Map<String, Set<String>>): SwocialRetraction {
        val privHex = db.getNostrCredentials(ident.userId)?.privKeyHex ?: error("Missing Nostr private key")
        val targets = posts.flatMap { (sessionId, eventIds) ->
            val d = NostrDeletions.workoutDTag(sessionId)
            eventIds.map { NostrDeletions.Target(it, KIND_WORKOUT, d) } + NostrDeletions.Target(null, KIND_WORKOUT, d)
        }
        val req = NostrDeletions.signDeletion(privHex, targets, DELETION_REASON)
        val eventIds = posts.values.flatten().distinct()
        db.saveNostrDeletion(req.id, req.pubkey, req.created_at, encodeEvent(req), own = true, relaysOk = 0)
        db.deleteFriendActivitiesByEventIds(eventIds)
        val results = try {
            publish(ident.relays, req)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            runCatching { android.util.Log.w(TAG, "Deletion request not sent (sent again on the next sync): ${t.message}", t) }
            ident.relays.associateWith { "error: ${t.message ?: t.javaClass.simpleName}" }
        }
        val ok = results.values.count { it == RELAY_OK }
        if (ok > 0) db.setNostrDeletionRelaysOk(req.id, ok)
        return SwocialRetraction(
            deletionEventId = req.id,
            sessionIds = posts.keys.sorted(),
            eventIds = eventIds.sorted(),
            relaysOk = ok,
            relayResults = results
        )
    }

    /** Sends again this lifter's deletion requests that no relay accepted yet. Best effort. */
    private suspend fun resendPendingDeletions(ident: LocalNostrIdentity) {
        val self = ident.pubkeyHex.lowercase(Locale.US)
        val pending = runCatching { db.listNostrDeletions() }.getOrDefault(emptyList())
            .filter { it.own && it.relaysOk == 0 && it.authorPubkeyHex == self }
        for (p in pending) {
            val ev = runCatching { SwonalJson.decodeFromString(NostrSignedEvent.serializer(), p.eventJson) }.getOrNull() ?: continue
            val ok = runCatching { publish(ident.relays, ev) }.getOrDefault(emptyMap()).values.count { it == RELAY_OK }
            if (ok > 0) runCatching { db.setNostrDeletionRelaysOk(p.id, ok) }
        }
    }

    private suspend fun loadDeletionIndex(): NostrDeletions.Index = NostrDeletions.Index(
        db.listNostrDeletions().mapNotNull { runCatching { SwonalJson.decodeFromString(NostrSignedEvent.serializer(), it.eventJson) }.getOrNull() }
    )

    /** Drops cached posts and reactions of [authors] that a stored deletion request deletes. */
    private suspend fun purgeDeletedActivities(authors: List<String>, deletions: NostrDeletions.Index) {
        if (deletions.isEmpty) return
        val gone = db.listFriendActivitiesBy(authors).filter { deletions.isDeleted(it) }.map { it.eventId }
        if (gone.isNotEmpty()) db.deleteFriendActivitiesByEventIds(gone)
    }

    private suspend fun ownWorkoutRows(ident: LocalNostrIdentity) =
        db.listFriendActivitiesBy(listOf(ident.pubkeyHex), KIND_WORKOUT)

    private fun encodeEvent(ev: NostrSignedEvent): String = SwonalJson.encodeToString(NostrSignedEvent.serializer(), ev)

    /** Test seams: stand in for the relays (no network in unit tests). */
    internal var publishOverrideForTest: (suspend (List<String>, NostrSignedEvent) -> Map<String, String>)? = null
    internal var queryOverrideForTest: (suspend (List<String>, List<JsonObject>) -> List<NostrSignedEvent>)? = null

    private suspend fun publish(relays: List<String>, event: NostrSignedEvent): Map<String, String> =
        publishOverrideForTest?.invoke(relays, event) ?: publishToRelaysWithAck(relays, event)

    private suspend fun query(relays: List<String>, filters: List<JsonObject>, timeoutMs: Long): List<NostrSignedEvent> =
        queryOverrideForTest?.invoke(relays, filters) ?: queryRelays(relays, filters, timeoutMs)

    /**
     * Sends [event] to each relay and waits for its `OK` (NIP-01). Per relay: [RELAY_OK], "rejected: <why>",
     * "no reply" (sent, no answer in time) or "unreachable".
     */
    private suspend fun publishToRelaysWithAck(relays: List<String>, event: NostrSignedEvent): Map<String, String> = withContext(Dispatchers.IO) {
        val frame = SwonalJson.encodeToString(
            buildJsonArray {
                add(JsonPrimitive("EVENT"))
                add(SwonalJson.encodeToJsonElement(NostrSignedEvent.serializer(), event))
            }
        )
        coroutineScope {
            relays.map { relayUrl ->
                async {
                    val outcome = CompletableDeferred<String>()
                    val sentFlag = java.util.concurrent.atomic.AtomicBoolean(false)
                    val ws = runCatching {
                        wsClient.newWebSocket(Request.Builder().url(relayUrl).build(), object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                sentFlag.set(webSocket.send(frame))
                            }
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val arr = runCatching { SwonalJson.parseToJsonElement(text).jsonArray }.getOrNull() ?: return
                                if (arr.getOrNull(0)?.jsonPrimitive?.contentOrNull != "OK") return
                                if (arr.getOrNull(1)?.jsonPrimitive?.contentOrNull != event.id) return
                                val accepted = arr.getOrNull(2)?.jsonPrimitive?.contentOrNull == "true"
                                val msg = arr.getOrNull(3)?.jsonPrimitive?.contentOrNull.orEmpty()
                                outcome.complete(if (accepted) RELAY_OK else "rejected: $msg")
                            }
                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                outcome.complete(if (sentFlag.get()) "no reply" else "unreachable")
                            }
                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                                outcome.complete(if (sentFlag.get()) "no reply" else "unreachable")
                            }
                        })
                    }.getOrNull()
                    val result = withTimeoutOrNull(6000L) { outcome.await() } ?: if (sentFlag.get()) "no reply" else "unreachable"
                    runCatching { ws?.close(1000, null) }
                    relayUrl to result
                }
            }.awaitAll().toMap()
        }
    }

    private suspend fun publishToRelays(relays: List<String>, event: NostrSignedEvent) = withContext(Dispatchers.IO) {
        val frame = SwonalJson.encodeToString(
            buildJsonArray {
                add(JsonPrimitive("EVENT"))
                add(SwonalJson.encodeToJsonElement(NostrSignedEvent.serializer(), event))
            }
        )
        coroutineScope {
            relays.map { relayUrl ->
                async {
                    withTimeoutOrNull(3500L) {
                        val done = CompletableDeferred<Unit>()
                        val req = Request.Builder().url(relayUrl).build()
                        val ws = wsClient.newWebSocket(req, object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send(frame)
                                done.complete(Unit)
                            }
                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                                done.complete(Unit)
                            }
                        })
                        done.await()
                        runCatching { ws.close(1000, null) }
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun queryRelays(
        relays: List<String>,
        filters: List<JsonObject>,
        timeoutMs: Long
    ): List<NostrSignedEvent> = withContext(Dispatchers.IO) {
        val byId = java.util.concurrent.ConcurrentHashMap<String, NostrSignedEvent>()
        coroutineScope {
            relays.map { relayUrl ->
                async {
                    withTimeoutOrNull(timeoutMs) {
                        val subId = "sw_${UUID.randomUUID().toString().take(8)}"
                        val reqFrame = SwonalJson.encodeToString(
                            buildJsonArray {
                                add(JsonPrimitive("REQ"))
                                add(JsonPrimitive(subId))
                                filters.forEach { add(it) }
                            }
                        )
                        val done = CompletableDeferred<Unit>()
                        val req = Request.Builder().url(relayUrl).build()
                        val ws = wsClient.newWebSocket(req, object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send(reqFrame)
                            }
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val arr = runCatching { SwonalJson.parseToJsonElement(text).jsonArray }.getOrNull() ?: return
                                val msgType = arr.getOrNull(0)?.jsonPrimitive?.contentOrNull ?: return
                                when (msgType) {
                                    "EVENT" -> {
                                        val evEl: JsonElement = arr.getOrNull(2) ?: return
                                        runCatching {
                                            val ev = SwonalJson.decodeFromJsonElement(NostrSignedEvent.serializer(), evEl)
                                            byId[ev.id] = ev
                                        }
                                    }
                                    "EOSE" -> {
                                        webSocket.close(1000, null)
                                        done.complete(Unit)
                                    }
                                }
                            }
                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                done.complete(Unit)
                            }
                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                                done.complete(Unit)
                            }
                        })
                        done.await()
                        runCatching { ws.close(1000, null) }
                    }
                }
            }.awaitAll()
        }
        byId.values.toList()
    }

    companion object {
        const val KIND_WORKOUT = 30101
        const val KIND_ROUTINE = 30102
        const val KIND_REACTION = 7
        const val RELAY_OK = "ok"
        const val DELETION_REASON = "deleted workout"
        private const val TAG = "SwocialRetract"
        val DEFAULT_RELAYS = listOf(
            "wss://relay.damus.io",
            "wss://nos.lol",
            "wss://relay.snort.social",
            "wss://relay.primal.net"
        )
    }
}
