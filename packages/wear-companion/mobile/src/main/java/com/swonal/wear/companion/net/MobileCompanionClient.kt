package com.swonal.wear.companion.net

import com.swonal.wear.shared.SwonalNetworkClient
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.SwonalWorkoutSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Refusal or error reported by the Kiosk, server-app, or motor daemon over `/ws`. */
data class RemoteCommandError(
    val id: Long,
    val code: String?,
    val command: String?,
    val message: String
)

/**
 * Android Phone Companion remote client extending [SwonalNetworkClient].
 *
 * Hardware Safety Invariants:
 * - Never mutates weight or accessory while `liveState.value.weightEnabled` is true.
 * - Clamps target weight strictly to `5.0..200.0 lb` and modifier to `0..100%`.
 * - Sends `require_disengaged = true` on `set_accessory`.
 * - Intentionally does not expose blind `enable_weight`; emergency `sendDisableWeight()`
 *   remains unconditionally available at all times.
 */
class MobileCompanionClient : SwonalNetworkClient() {

    private val errorSeq = AtomicLong(0L)
    private val _lastRemoteError = MutableStateFlow<RemoteCommandError?>(null)
    val lastRemoteError: StateFlow<RemoteCommandError?> = _lastRemoteError.asStateFlow()

    fun clearRemoteError() {
        _lastRemoteError.value = null
    }

    override fun onWsError(code: String?, command: String?, message: String) {
        // Surface refusals of weight/accessory commands and command-less daemon errors (e.g., an
        // older daemon refusing a combined profile such as chains+spotter); never silently switch modes.
        if (command == null || command == "set_weight" || command == "set_accessory") {
            _lastRemoteError.value = RemoteCommandError(
                id = errorSeq.incrementAndGet(),
                code = code,
                command = command,
                message = message
            )
        }
    }

    fun setWeight(weightLb: Double, profile: String? = null, modifierPct: Int? = null): Boolean {
        if (liveState.value.weightEnabled) return false
        if (!weightLb.isFinite()) return false
        val clampedWeight = weightLb.coerceIn(MIN_WEIGHT_LB, MAX_WEIGHT_LB)
        val normalizedProfile = profile?.trim()?.lowercase(Locale.US)?.takeIf { it in VALID_PROFILES }
        val payload = buildJsonObject {
            put("type", "set_weight")
            put("weight_lb", clampedWeight)
            if (normalizedProfile != null) put("profile", normalizedProfile)
            if (modifierPct != null) put("modifier_pct", modifierPct.coerceIn(0, 100))
        }
        return sendWsJson(SwonalWearJson.encodeToString(payload))
    }

    fun setAccessory(accessory: String): Boolean {
        if (liveState.value.weightEnabled) return false
        val normalized = accessory.trim().uppercase(Locale.US)
        if (normalized !in VALID_ACCESSORIES) return false
        val payload = buildJsonObject {
            put("type", "set_accessory")
            put("accessory", normalized)
            put("require_disengaged", true)
        }
        return sendWsJson(SwonalWearJson.encodeToString(payload))
    }

    fun resetReps(): Boolean = sendWsJson("""{"type":"reset_reps"}""")

    fun switchUser(userId: String): Boolean {
        if (userId.isBlank()) return false
        val payload = buildJsonObject {
            put("type", "set_active_user")
            put("userId", userId)
        }
        return sendWsJson(SwonalWearJson.encodeToString(payload))
    }

    fun skipRestTimer(): Boolean = sendWsJson("""{"type":"skip_rest_timer"}""")

    fun startRestTimer(seconds: Int): Boolean {
        val clamped = seconds.coerceIn(10, 600)
        val payload = buildJsonObject {
            put("type", "start_rest_timer")
            put("seconds", clamped)
        }
        return sendWsJson(SwonalWearJson.encodeToString(payload))
    }

    suspend fun startSession(
        baseUrl: String,
        apiToken: String,
        userId: String,
        templateId: String? = null
    ): Result<SwonalWorkoutSession> {
        if (liveState.value.weightEnabled) {
            return Result.failure(IllegalStateException("Turn weight OFF before starting a workout"))
        }
        val body = buildJsonObject {
            put("userId", userId)
            if (!templateId.isNullOrBlank()) put("templateId", templateId)
        }
        return postJson(baseUrl, apiToken, "/api/sessions", SwonalWearJson.encodeToString(body))
            .mapCatching { raw ->
                SwonalWearJson.decodeFromString(SwonalWorkoutSession.serializer(), raw)
            }
    }

    suspend fun completeSession(
        baseUrl: String,
        apiToken: String,
        sessionId: String
    ): Result<Unit> {
        if (liveState.value.weightEnabled) {
            return Result.failure(IllegalStateException("Turn weight OFF before finishing a workout"))
        }
        return postJson(baseUrl, apiToken, "/api/sessions/$sessionId/complete", "{}").map { }
    }

    suspend fun logSet(
        baseUrl: String,
        apiToken: String,
        sessionId: String?,
        userId: String,
        exerciseId: String,
        mode: String,
        modifierPct: Int,
        weightLb: Double,
        repsCompleted: Int
    ): Result<Unit> {
        val body = buildJsonObject {
            put("userId", userId)
            put("exerciseId", exerciseId)
            put("mode", mode.lowercase(Locale.US))
            put("modifierPct", modifierPct.coerceIn(0, 100))
            put("weightLb", weightLb.coerceIn(MIN_WEIGHT_LB, MAX_WEIGHT_LB))
            put("repsCompleted", repsCompleted.coerceAtLeast(1))
        }
        val path = if (!sessionId.isNullOrBlank()) "/api/sessions/$sessionId/sets" else "/api/sets"
        return postJson(baseUrl, apiToken, path, SwonalWearJson.encodeToString(body)).map { }
    }

    companion object {
        const val MIN_WEIGHT_LB = 5.0
        const val MAX_WEIGHT_LB = 200.0
        // Includes the combined modes (a weight mode with Spotter or Burnout) as the kiosk and server-app write
        // them. A profile not listed is left out of set_weight: a kiosk then loads the mode it shows, while
        // through server-app the motor daemon loads Standard.
        val VALID_PROFILES = setOf(
            "standard", "spotter", "burnout", "eccentric", "chains", "smart_flex",
            "eccentric+spotter", "eccentric+burnout", "chains+spotter", "chains+burnout",
            "smart_flex+spotter", "smart_flex+burnout",
        )
        val VALID_ACCESSORIES = setOf("HANDLES", "BAR", "ROPE", "STRAPS")
    }
}
