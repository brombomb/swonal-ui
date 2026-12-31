package com.swonal.kiosk.social

import com.swonal.kiosk.db.StoredFriendRecord
import com.swonal.kiosk.db.StoredNostrDeletion
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.deleteFriend
import com.swonal.kiosk.db.deleteFriendActivitiesByEventIds
import com.swonal.kiosk.db.existingSessionIds
import com.swonal.kiosk.db.getFriendActivityByEventId
import com.swonal.kiosk.db.getNostrCredentials
import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.db.listFriendActivities
import com.swonal.kiosk.db.listFriendActivitiesBy
import com.swonal.kiosk.db.listNostrDeletions
import com.swonal.kiosk.db.listFriends
import com.swonal.kiosk.db.saveNostrDeletion
import com.swonal.kiosk.db.saveNostrIdentity
import com.swonal.kiosk.db.recordNostrDeletionSend
import com.swonal.kiosk.db.updateFriendLastSeen
import com.swonal.kiosk.db.upsertFriend
import com.swonal.kiosk.db.upsertFriendActivity
import com.swonal.kiosk.model.PerSide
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** A deletion request for workout posts, just sent. [relayResults]: relay -> "ok" or why not. */
@Serializable
data class SwocialRetraction(
    val deletionEventId: String,
    val sessionIds: List<String>,
    val eventIds: List<String>,
    val relaysOk: Int,
    val relayResults: Map<String, String>
)

/**
 * One of the lifter's earlier deletion requests: each relay's answer so far, the relays still to
 * accept it, and (after a relay scan) retracted posts a relay still serves (event id -> relays).
 */
@Serializable
data class SwocialRetractionStatus(
    val deletionEventId: String,
    val createdAt: String,
    val sessionIds: List<String>,
    val eventIds: List<String>,
    val relayStatus: Map<String, String>,
    val relaysOk: Int,
    val pendingRelays: List<String>,
    val attempts: Int,
    val nextRetryAt: String? = null,
    val gaveUp: Boolean = false,
    val stillServedBy: Map<String, List<String>> = emptyMap()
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
 * posts and still exist (never retracted). [ignoredSessionIds]: requested ids not retracted, each with
 * its reason in [ignoredReasons]. [ignoredEventIds]: given event ids left out. [retracted]: all of the
 * lifter's deletion requests with each relay's answer.
 */
@Serializable
data class SwocialOrphanReport(
    val dryRun: Boolean,
    val pubkeyHex: String,
    val npub: String,
    val relaysQueried: List<String>,
    val orphans: List<SwocialOrphanPost>,
    val keptSessionIds: List<String>,
    val ignoredSessionIds: List<String> = emptyList(),
    val ignoredReasons: Map<String, String> = emptyMap(),
    val ignoredEventIds: List<String> = emptyList(),
    val retraction: SwocialRetraction? = null,
    val retracted: List<SwocialRetractionStatus> = emptyList()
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
    private val identityMutex = Mutex()

    private val wsClient: OkHttpClient = httpClientOverride ?: OkHttpClient.Builder().apply {
        connectTimeout(4, TimeUnit.SECONDS)
        readTimeout(5, TimeUnit.SECONDS)
        writeTimeout(4, TimeUnit.SECONDS)
        if (tlsConfig != null) {
            sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
        }
    }.build()

    suspend fun getOrCreateIdentity(userId: String): LocalNostrIdentity = identityMutex.withLock {
        val creds = db.getNostrCredentials(userId)
            ?: throw IllegalArgumentException("User not found: $userId")
        val relays = creds.relays.ifEmpty { DEFAULT_RELAYS }
        if (!creds.privKeyHex.isNullOrBlank() && !creds.pubKeyHex.isNullOrBlank() && !creds.npub.isNullOrBlank()) {
            return@withLock LocalNostrIdentity(
                userId = creds.userId,
                userName = creds.userName,
                npub = creds.npub,
                pubkeyHex = creds.pubKeyHex,
                shareWorkouts = creds.shareWorkouts,
                relays = relays
            )
        }
        val (privHex, pubHex, npub) = withContext(Dispatchers.Default) {
            val existingPriv = creds.privKeyHex?.trim()?.takeIf { it.length == 64 }
            val derivedFromExisting = existingPriv?.let { priv ->
                runCatching {
                    val pub = NostrCrypto.getPublicKeyHex(priv)
                    Triple(priv, pub, NostrCrypto.npubEncode(pub))
                }.getOrNull()
            }
            derivedFromExisting ?: run {
                val priv = NostrCrypto.generateSecretKeyHex()
                val pub = NostrCrypto.getPublicKeyHex(priv)
                Triple(priv, pub, NostrCrypto.npubEncode(pub))
            }
        }
        db.saveNostrIdentity(userId, privHex, pubHex, npub, relays, null)
        LocalNostrIdentity(userId, creds.userName, npub, pubHex, creds.shareWorkouts, relays)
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

        // Partner mode: share only this lifter's sets (no lifter = older peer, counts as theirs).
        val ownSets = session.setLogs.filter { it.userId.isEmpty() || it.userId == session.userId }
        val setsCount = PerSide.loggedSetCount(ownSets)
        val repsCount = ownSets.sumOf { HistoryRules.totalReps(it.repsCompleted, it.assistedReps) }
        val ownVolumeLb = if (ownSets.size == session.setLogs.size) session.totalVolume else ownSets.sumOf { it.volumeLb ?: (it.weightLb * it.repsCompleted) }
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
            put("totalVolumeLb", round(ownVolumeLb).toInt())
            put("totalSets", setsCount)
            put("setsCount", setsCount)
            put("repsCount", repsCount)
            put("prCount", prs.size)
            put("durationSec", durationSec)
            put("prs", buildJsonArray { prs.forEach { add(JsonPrimitive(it)) } })
            put("summaryText", "Completed $routineName: ${round(ownVolumeLb).toInt()} lb across $setsCount sets! 💪")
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
        // A removed lifter is given no routines.
        require(db.getUserById(userId) != null) { "User not found: $userId" }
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

        // Our requests some relay has not accepted go out again alongside the query (backoff, capped).
        val perRelay = coroutineScope {
            val resend = async { runCatching { resendPendingDeletions(ident, force = false) } }
            val served = queryPerRelay(ident.relays, listOf(postFilter, reactionFilter, deletionFilter), timeoutMs = 4500L)
            resend.await()
            served
        }
        val servedBy = HashMap<String, MutableSet<String>>()
        perRelay.forEach { (relay, evs) -> evs.forEach { servedBy.getOrPut(it.id) { mutableSetOf() } += relay } }
        val events = perRelay.values.flatten().distinctBy { it.id }.filter { NostrCrypto.verifyEvent(it) }
        val watchedSet = watched.toSet()
        val selfLower = ident.pubkeyHex.lowercase(Locale.US)
        for (del in events.filter { it.kind == NostrDeletions.KIND_DELETION }) {
            val author = del.pubkey.lowercase(Locale.US)
            if (author !in watchedSet) continue
            // A request of ours a relay serves is on that relay.
            val own = author == selfLower
            db.saveNostrDeletion(
                del.id, author, del.created_at, encodeEvent(del), own = own,
                relayStatus = if (own) servedBy[del.id].orEmpty().associateWith { RELAY_OK } else emptyMap()
            )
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
     * The lifter's identity and private key as stored, without creating either (null when the lifter
     * has no key: nothing was ever posted). Refuses when the stored public key is not the one the
     * private key gives: posts would be looked up under one key and deletions signed by another.
     */
    private suspend fun signingIdentity(userId: String): Pair<LocalNostrIdentity, String>? {
        val creds = db.getNostrCredentials(userId) ?: throw IllegalArgumentException("User not found: $userId")
        val privHex = creds.privKeyHex?.takeIf { it.isNotBlank() } ?: return null
        val storedPub = creds.pubKeyHex?.takeIf { it.isNotBlank() } ?: return null
        val derived = NostrCrypto.getPublicKeyHex(privHex)
        check(derived.equals(storedPub, ignoreCase = true)) {
            "This lifter's stored Swocial public key does not match their private key; refusing to scan or sign"
        }
        val ident = LocalNostrIdentity(
            userId = creds.userId,
            userName = creds.userName,
            npub = NostrCrypto.npubEncode(derived),
            pubkeyHex = derived,
            shareWorkouts = creds.shareWorkouts,
            relays = creds.relays.ifEmpty { DEFAULT_RELAYS }
        )
        return ident to privHex
    }

    /**
     * Retracts this lifter's Swocial posts for [sessionIds]: one signed kind-5 deletion request
     * (`e` per post, `a` per session address, `k` 30101) sent to the lifter's relays, and the posts
     * removed from the local feed. Only posts in the local feed are known here; a session with none
     * (never shared, or already retracted) is skipped, and null is returned when nothing is left.
     * Works whether sharing is on or off. Never creates a key. Throws for an unknown lifter or a key
     * mismatch.
     *
     * The request is stored before it is sent, so the feed hides the posts at once. Relays that did
     * not accept it are sent the same signed request again on later feed syncs (with backoff, at most
     * [MAX_SEND_ATTEMPTS] sends).
     */
    suspend fun retractWorkoutPosts(userId: String, sessionIds: Collection<String>): SwocialRetraction? {
        val wanted = sessionIds.filter { it.isNotBlank() }.toSet()
        if (wanted.isEmpty()) return null
        val (ident, privHex) = signingIdentity(userId) ?: return null
        val deletions = loadDeletionIndex()
        val posts = ownWorkoutRows(ident)
            .filterNot { deletions.isDeleted(it) }
            .mapNotNull { row -> NostrDeletions.sessionIdOf(row.contentJson)?.takeIf { it in wanted }?.let { it to row.eventId } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, ids) -> ids.toSet() }
        if (posts.isEmpty()) return null
        return retract(ident, privHex, posts)
    }

    /**
     * [retractWorkoutPosts] for callers that delete workouts: never throws (an unknown lifter, a key
     * mismatch, an offline relay or any other failure is logged and returns null), so the delete
     * itself never fails here.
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

    /** One of the lifter's workout posts seen by a scan (local feed and/or relays). */
    private data class ScanPost(
        val eventId: String,
        val sessionId: String,
        val createdAtSec: Long,
        val content: String,
        val onRelay: Boolean,
        val inFeed: Boolean
    )

    /** userId -> posts the last relay scan saw (event id -> post), so a real run can name them by id. */
    private val lastScanPosts = java.util.concurrent.ConcurrentHashMap<String, Map<String, ScanPost>>()

    /**
     * Finds this lifter's workout posts whose session no longer exists on this Tonal, in the local feed
     * and (when [checkRelays]) on the lifter's relays, and reports the lifter's earlier retractions
     * with each relay's answer (and, after a relay scan, which relays still serve a retracted post).
     * Posts already retracted are not orphans; a post with no session id never is one.
     *
     * With [dryRun] (the default) nothing is sent. A real run needs [onlySessionIds] (non-empty): only
     * orphans among them are retracted, in one request; each other requested id is reported in
     * `ignoredSessionIds` with the reason. With [knownEventIds] (the event ids a dry run listed) a
     * real run does not query the relays again: posts are taken from the local feed and from this
     * Tonal's last scan, and an id that is neither is reported in `ignoredEventIds`. A real run also
     * sends earlier requests again to the relays that have not accepted them.
     */
    suspend fun retractOrphanWorkoutPosts(
        userId: String,
        dryRun: Boolean = true,
        onlySessionIds: Set<String>? = null,
        knownEventIds: Set<String>? = null,
        checkRelays: Boolean = true
    ): SwocialOrphanReport {
        if (!dryRun) {
            require(!onlySessionIds.isNullOrEmpty()) {
                "A real run needs sessionIds: the non-empty list of session ids from a dry run"
            }
        }
        val (ident, privHex) = signingIdentity(userId)
            ?: throw IllegalArgumentException("This lifter has no Swocial key, so nothing was ever posted")
        val self = ident.pubkeyHex.lowercase(Locale.US)
        val useRelays = checkRelays && knownEventIds == null

        // Only a real run sends anything, including earlier requests some relay has not accepted.
        if (!dryRun) resendPendingDeletions(ident, force = true)

        val servedBy = HashMap<String, MutableSet<String>>()
        val relayEvents = LinkedHashMap<String, NostrSignedEvent>()
        if (useRelays) {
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
            for ((relay, events) in queryPerRelay(ident.relays, filters, timeoutMs = 6000L)) {
                for (ev in events) {
                    if (!ev.pubkey.equals(self, ignoreCase = true)) continue
                    if (ev.id !in relayEvents) {
                        if (!NostrCrypto.verifyEvent(ev)) continue
                        relayEvents[ev.id] = ev
                    }
                    servedBy.getOrPut(ev.id) { mutableSetOf() } += relay
                }
            }
            // Our requests a relay serves are on that relay.
            relayEvents.values.filter { it.kind == NostrDeletions.KIND_DELETION }.forEach { del ->
                db.saveNostrDeletion(
                    del.id, self, del.created_at, encodeEvent(del), own = true,
                    relayStatus = servedBy[del.id].orEmpty().associateWith { RELAY_OK }
                )
            }
        }
        val deletions = loadDeletionIndex()

        // Every post of ours this scan knows: event id -> post.
        val posts = LinkedHashMap<String, ScanPost>()
        fun add(p: ScanPost) {
            val prev = posts[p.eventId]
            posts[p.eventId] = if (prev == null) p else prev.copy(onRelay = prev.onRelay || p.onRelay, inFeed = prev.inFeed || p.inFeed)
        }
        val deletedIds = mutableSetOf<String>()
        for (row in ownWorkoutRows(ident)) {
            val sid = NostrDeletions.sessionIdOf(row.contentJson) ?: continue
            add(ScanPost(row.eventId, sid, IsoTime.parseUtcMs(row.createdAt, 0L) / 1000L, row.contentJson, onRelay = false, inFeed = true))
            if (deletions.isDeleted(row)) deletedIds += row.eventId
        }
        for (ev in relayEvents.values) {
            if (ev.kind != KIND_WORKOUT) continue
            val sid = NostrDeletions.sessionIdOf(ev.content) ?: continue
            add(ScanPost(ev.id, sid, ev.created_at, ev.content, onRelay = true, inFeed = false))
            if (deletions.isDeleted(ev)) deletedIds += ev.id
        }
        val ignoredEventIds = mutableListOf<String>()
        if (knownEventIds != null) {
            val remembered = lastScanPosts[userId].orEmpty()
            for (id in knownEventIds) {
                if (id in posts) continue
                val p = remembered[id]
                if (p == null) ignoredEventIds += id else add(p)
            }
        }
        if (useRelays) lastScanPosts[userId] = posts.filterValues { it.onRelay || it.inFeed }

        val live = posts.values.filter { it.eventId !in deletedIds }
        val bySession = live.groupBy { it.sessionId }
        val existing = db.existingSessionIds(bySession.keys + onlySessionIds.orEmpty())
        val orphans = bySession
            .filterKeys { it !in existing }
            .map { (sessionId, list) -> orphanPost(sessionId, list) }
            .sortedBy { it.postedAt }
        val selected = if (onlySessionIds == null) orphans else orphans.filter { it.sessionId in onlySessionIds }

        val ownRequests = ownDeletionRequests(self)
        val retractedSessions = ownRequests.flatMap { NostrDeletions.workoutSessionIdsIn(it.second) }.toSet()
        val ignoredReasons = linkedMapOf<String, String>()
        for (id in onlySessionIds.orEmpty().sorted()) {
            if (selected.any { it.sessionId == id }) continue
            ignoredReasons[id] = when {
                id in existing -> "session still exists on this Tonal"
                id in retractedSessions -> "already retracted (see retracted)"
                useRelays -> "no post of it found in the local feed or on the relays"
                else -> "no post of it known here (local feed, last scan, eventIds given)"
            }
        }
        if (knownEventIds != null) {
            // A given id whose post belongs to a session that is not retracted here is left out.
            for (id in knownEventIds) {
                if (id in ignoredEventIds) continue
                val sid = posts[id]?.sessionId
                if (sid == null || selected.none { it.sessionId == sid }) ignoredEventIds += id
            }
        }

        val retraction = if (!dryRun && selected.isNotEmpty()) {
            retract(ident, privHex, selected.associate { it.sessionId to it.eventIds.toSet() })
        } else {
            null
        }
        val stillServed = relayEvents.values.filter { it.kind == KIND_WORKOUT && it.id in deletedIds }
        return SwocialOrphanReport(
            dryRun = dryRun,
            pubkeyHex = self,
            npub = ident.npub,
            relaysQueried = if (useRelays) ident.relays else emptyList(),
            orphans = selected,
            keptSessionIds = bySession.keys.filter { it in existing }.sorted(),
            ignoredSessionIds = ignoredReasons.keys.toList(),
            ignoredReasons = ignoredReasons,
            ignoredEventIds = ignoredEventIds.distinct().sorted(),
            retraction = retraction,
            retracted = ownDeletionRequests(self).map { (stored, req) ->
                retractionStatus(stored, req, ident.relays, stillServed.filter { NostrDeletions.covers(req, it) }
                    .associate { it.id to servedBy[it.id].orEmpty().sorted() })
            }.sortedByDescending { it.createdAt }
        )
    }

    private fun orphanPost(sessionId: String, list: List<ScanPost>): SwocialOrphanPost {
        val sorted = list.sortedByDescending { it.createdAtSec }
        val latest = sorted.first()
        val payload = runCatching { SwonalJson.parseToJsonElement(latest.content).jsonObject }.getOrNull()
        return SwocialOrphanPost(
            sessionId = sessionId,
            eventIds = sorted.map { it.eventId },
            postedAt = IsoTime.formatUtc(latest.createdAtSec * 1000L),
            routineName = payload?.get("routineName")?.jsonPrimitive?.contentOrNull,
            completedAt = payload?.get("completedAt")?.jsonPrimitive?.contentOrNull,
            totalVolumeLb = payload?.get("totalVolumeLb")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toInt(),
            setsCount = payload?.get("setsCount")?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
            seenOnRelays = sorted.any { it.onRelay },
            inLocalFeed = sorted.any { it.inFeed }
        )
    }

    private suspend fun ownDeletionRequests(selfLower: String): List<Pair<StoredNostrDeletion, NostrSignedEvent>> =
        db.listNostrDeletions()
            .filter { it.own && it.authorPubkeyHex == selfLower }
            .mapNotNull { d -> decodeEvent(d.eventJson)?.let { d to it } }

    private fun retractionStatus(
        d: StoredNostrDeletion,
        req: NostrSignedEvent,
        relays: List<String>,
        stillServedBy: Map<String, List<String>>
    ): SwocialRetractionStatus {
        val pending = relays.filter { d.relayStatus[it] != RELAY_OK }
        val gaveUp = pending.isNotEmpty() && d.attempts >= MAX_SEND_ATTEMPTS
        return SwocialRetractionStatus(
            deletionEventId = d.id,
            createdAt = IsoTime.formatUtc(d.createdAtSec * 1000L),
            sessionIds = NostrDeletions.workoutSessionIdsIn(req),
            eventIds = NostrDeletions.eventIdsIn(req),
            relayStatus = d.relayStatus,
            relaysOk = d.relaysOk,
            pendingRelays = pending,
            attempts = d.attempts,
            nextRetryAt = if (pending.isNotEmpty() && !gaveUp) IsoTime.formatUtc(nextAttemptMs(d)) else null,
            gaveUp = gaveUp,
            stillServedBy = stillServedBy
        )
    }

    private suspend fun retract(ident: LocalNostrIdentity, privHex: String, posts: Map<String, Set<String>>): SwocialRetraction {
        val targets = posts.flatMap { (sessionId, eventIds) ->
            val d = NostrDeletions.workoutDTag(sessionId)
            eventIds.map { NostrDeletions.Target(it, KIND_WORKOUT, d) } + NostrDeletions.Target(null, KIND_WORKOUT, d)
        }
        val req = NostrDeletions.signDeletion(privHex, targets, DELETION_REASON)
        check(req.pubkey.equals(ident.pubkeyHex, ignoreCase = true)) { "Signing key changed; refusing" }
        val eventIds = posts.values.flatten().distinct()
        db.saveNostrDeletion(req.id, req.pubkey, req.created_at, encodeEvent(req), own = true)
        db.deleteFriendActivitiesByEventIds(eventIds)
        val results = publish(ident.relays, req)
        runCatching { db.recordNostrDeletionSend(req.id, results, clock()) }
        return SwocialRetraction(
            deletionEventId = req.id,
            sessionIds = posts.keys.sorted(),
            eventIds = eventIds.sorted(),
            relaysOk = results.values.count { it == RELAY_OK },
            relayResults = results
        )
    }

    private fun nextAttemptMs(d: StoredNostrDeletion): Long {
        val shift = (d.attempts - 1).coerceIn(0, 20)
        return d.lastAttemptMs + minOf(RESEND_BASE_MS shl shift, RESEND_MAX_MS)
    }

    /**
     * Sends this lifter's stored deletion requests again, each only to the lifter's relays that have
     * not accepted it, all at once. Without [force], only those whose backoff has passed; never one
     * already sent [MAX_SEND_ATTEMPTS] times unless [force] (an explicit real run). Best effort.
     */
    private suspend fun resendPendingDeletions(ident: LocalNostrIdentity, force: Boolean) {
        val self = ident.pubkeyHex.lowercase(Locale.US)
        val now = clock()
        val due = runCatching { db.listNostrDeletions() }.getOrDefault(emptyList())
            .filter { it.own && it.authorPubkeyHex == self }
            .mapNotNull { d ->
                val missing = ident.relays.filter { d.relayStatus[it] != RELAY_OK }
                when {
                    missing.isEmpty() -> null
                    force -> d to missing
                    d.attempts >= MAX_SEND_ATTEMPTS -> null
                    now < nextAttemptMs(d) -> null
                    else -> d to missing
                }
            }
        if (due.isEmpty()) return
        coroutineScope {
            due.map { (d, missing) ->
                async {
                    runCatching {
                        val ev = decodeEvent(d.eventJson) ?: return@runCatching
                        db.recordNostrDeletionSend(d.id, publish(missing, ev), clock())
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun loadDeletionIndex(): NostrDeletions.Index =
        NostrDeletions.Index(db.listNostrDeletions().mapNotNull { decodeEvent(it.eventJson) })

    /** Drops cached posts and reactions of [authors] that a stored deletion request deletes. */
    private suspend fun purgeDeletedActivities(authors: List<String>, deletions: NostrDeletions.Index) {
        if (deletions.isEmpty) return
        val gone = db.listFriendActivitiesBy(authors).filter { deletions.isDeleted(it) }.map { it.eventId }
        if (gone.isNotEmpty()) db.deleteFriendActivitiesByEventIds(gone)
    }

    private suspend fun ownWorkoutRows(ident: LocalNostrIdentity) =
        db.listFriendActivitiesBy(listOf(ident.pubkeyHex), KIND_WORKOUT)

    private fun encodeEvent(ev: NostrSignedEvent): String = SwonalJson.encodeToString(NostrSignedEvent.serializer(), ev)

    private fun decodeEvent(json: String): NostrSignedEvent? =
        runCatching { SwonalJson.decodeFromString(NostrSignedEvent.serializer(), json) }.getOrNull()

    /** Clock for the retry backoff (tests move it). */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /** Test seams, per relay: stand in for the network in unit tests. */
    internal var publishOverrideForTest: (suspend (String, NostrSignedEvent) -> String)? = null
    internal var queryOverrideForTest: (suspend (String, List<JsonObject>) -> List<NostrSignedEvent>)? = null

    /** Sends [event] to each relay at once; per relay its answer (see [publishToRelay]). Never throws. */
    private suspend fun publish(relays: List<String>, event: NostrSignedEvent): Map<String, String> = coroutineScope {
        relays.map { relay ->
            async {
                val result = try {
                    publishOverrideForTest?.invoke(relay, event) ?: publishToRelay(relay, event)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    "error: ${t.message ?: t.javaClass.simpleName}"
                }
                relay to result
            }
        }.awaitAll().toMap()
    }

    /**
     * Sends [event] to one relay and waits for its `OK` (NIP-01): [RELAY_OK], "rejected: <why>",
     * "no reply" (sent, no answer in time) or "unreachable".
     */
    private suspend fun publishToRelay(relayUrl: String, event: NostrSignedEvent): String = withContext(Dispatchers.IO) {
        val frame = SwonalJson.encodeToString(
            buildJsonArray {
                add(JsonPrimitive("EVENT"))
                add(SwonalJson.encodeToJsonElement(NostrSignedEvent.serializer(), event))
            }
        )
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
        result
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

    /** Queries every relay at once; per relay the events it served before EOSE or [timeoutMs]. */
    private suspend fun queryPerRelay(
        relays: List<String>,
        filters: List<JsonObject>,
        timeoutMs: Long
    ): Map<String, List<NostrSignedEvent>> = coroutineScope {
        relays.map { relay ->
            async {
                val events = try {
                    queryOverrideForTest?.invoke(relay, filters) ?: queryRelay(relay, filters, timeoutMs)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    emptyList()
                }
                relay to events
            }
        }.awaitAll().toMap()
    }

    private suspend fun query(relays: List<String>, filters: List<JsonObject>, timeoutMs: Long): List<NostrSignedEvent> =
        queryPerRelay(relays, filters, timeoutMs).values.flatten().distinctBy { it.id }

    private suspend fun queryRelay(
        relayUrl: String,
        filters: List<JsonObject>,
        timeoutMs: Long
    ): List<NostrSignedEvent> = withContext(Dispatchers.IO) {
        val byId = java.util.concurrent.ConcurrentHashMap<String, NostrSignedEvent>()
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
            try {
                done.await()
            } finally {
                runCatching { ws.close(1000, null) }
            }
        }
        byId.values.toList()
    }

    companion object {
        const val KIND_WORKOUT = 30101
        const val KIND_ROUTINE = 30102
        const val KIND_REACTION = 7
        const val RELAY_OK = StoredNostrDeletion.RELAY_STATUS_OK
        const val DELETION_REASON = "deleted workout"
        /** Sends of one deletion request, the first included, before feed syncs stop retrying it. */
        const val MAX_SEND_ATTEMPTS = 8
        /** Retry backoff after the n-th send: 1 min, 2, 4 ... up to 6 h. */
        const val RESEND_BASE_MS = 60_000L
        const val RESEND_MAX_MS = 6L * 60 * 60 * 1000
        private const val TAG = "SwocialRetract"
        val DEFAULT_RELAYS = listOf(
            "wss://relay.damus.io",
            "wss://nos.lol",
            "wss://relay.snort.social",
            "wss://relay.primal.net"
        )
    }
}
