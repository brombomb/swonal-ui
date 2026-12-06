package com.swonal.kiosk.social

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Body of `POST /api/friends/retract-orphans/:userId`: `{"dryRun": bool, "sessionIds": [..], "eventIds": [..]}`.
 * Fails closed: anything but an explicit `false` is a dry run; a real run needs a non-empty
 * `sessionIds` array; a field it does not know, or of the wrong shape, is a 400
 * (IllegalArgumentException), so a typo never widens a real run.
 */
data class RetractOrphansRequest(
    val dryRun: Boolean,
    val sessionIds: Set<String>?,
    val eventIds: Set<String>?
) {
    companion object {
        private val KNOWN = setOf("dryRun", "sessionIds", "eventIds")
        private val HEX_64 = Regex("^[0-9a-f]{64}$")

        fun parse(body: JsonObject): RetractOrphansRequest {
            val unknown = body.keys - KNOWN
            require(unknown.isEmpty()) { "Unknown field(s): ${unknown.sorted().joinToString()} (allowed: dryRun, sessionIds, eventIds)" }
            val dryRun = (body["dryRun"] as? JsonPrimitive)?.booleanOrNull ?: true
            val sessionIds = stringSet(body, "sessionIds")
            val eventIds = stringSet(body, "eventIds")?.map { it.lowercase() }?.toSet()
            eventIds?.forEach { require(HEX_64.matches(it)) { "eventIds entries must be 64-character hex event ids" } }
            if (!dryRun) {
                require(!sessionIds.isNullOrEmpty()) {
                    "A real run (dryRun false) needs sessionIds: a non-empty array of the session ids a dry run listed"
                }
            }
            return RetractOrphansRequest(dryRun, sessionIds, eventIds)
        }

        private fun stringSet(body: JsonObject, key: String): Set<String>? {
            val el = body[key] ?: return null
            require(el is JsonArray) { "$key must be an array of strings" }
            return el.map { item ->
                require(item is JsonPrimitive && item.isString && item.content.isNotBlank()) { "$key must be an array of non-empty strings" }
                item.content.trim()
            }.toSet()
        }
    }
}
