package com.swonal.kiosk.integrations

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class RoomPreset(val label: String, val entityId: String)

@Serializable
data class RoomPresetConfig(
    val presets: List<RoomPreset> = emptyList(),
    val stopEntityId: String = "",
    val selectedEntityId: String = ""
)

/** HA owns the lighting/visualizer automation; this client never controls music or resistance. */
object RoomPresets {
    private val entity = Regex("^(scene|script)\\.[a-z0-9_]{1,120}$")

    fun parse(text: String, stop: String, selected: String = ""): RoomPresetConfig {
        val presets = text.lineSequence().filter { it.isNotBlank() }.map { line ->
            val parts = line.split('=', limit = 2)
            require(parts.size == 2) { "Use one Label = script.entity or scene.entity per line." }
            RoomPreset(parts[0].trim(), parts[1].trim()).also {
                require(it.label.length in 1..40 && it.label.none { c -> c.isISOControl() }) { "Labels must contain 1–40 printable characters." }
                require(entity.matches(it.entityId)) { "Room styles must target a scene or script." }
            }
        }.toList()
        require(presets.size <= 8) { "Add at most eight room styles." }
        require(presets.map { it.entityId }.distinct().size == presets.size) { "Each room style needs a different entity." }
        val stopId = stop.trim()
        require(stopId.isEmpty() || entity.matches(stopId)) { "Restore must target a scene or script." }
        require(stopId.isEmpty() || presets.none { it.entityId == stopId }) { "Restore must be different from a style." }
        return RoomPresetConfig(presets, stopId, selected.takeIf { id -> presets.any { it.entityId == id } }.orEmpty())
    }

    suspend fun activate(entityId: String, send: suspend (String, String, JsonObject) -> Boolean): Boolean {
        require(entity.matches(entityId)) { "Room styles must target a scene or script." }
        // script.turn_on returns promptly even for a long-running automation.
        return send(entityId.substringBefore('.'), "turn_on", buildJsonObject { put("entity_id", entityId) })
    }
}
