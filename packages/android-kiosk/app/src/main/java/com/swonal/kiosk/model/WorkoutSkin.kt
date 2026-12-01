package com.swonal.kiosk.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream

@Serializable
data class WorkoutSkin(
    val schemaVersion: Int,
    val id: String,
    val name: String,
    val version: Int,
    val layout: String,
    val accent: String? = null,
    val colorMode: String? = null,
    val repsSide: String = "left",
    val armGuide: String? = null,
    val menuStartsOpen: Boolean = false,
    val deckOpacityPercent: Int? = null,
    val minimizedTiles: Set<String> = emptySet(),
    val backdropImage: String? = null,
    val tileOrder: List<String> = emptyList(),
    val tileScalePercent: Map<String, Int> = emptyMap()
) {
    companion object {
        private val tileIds = setOf("reps", "next", "record", "telemetry", "arms")
        val classic = WorkoutSkin(1, "classic", "Classic", 1, "classic")
        val minimalist = WorkoutSkin(1, "minimalist", "Minimalist", 1, "minimalist")
        val starter = WorkoutSkin(1, "my-skin", "My skin", 1, "minimalist", "#55CDBA", "dark", "right")
        private val format = Json { prettyPrint = true }
        const val maxBytes = 256 * 1024

        fun read(input: InputStream): String {
            val buffer = ByteArray(maxBytes + 1)
            var offset = 0
            while (offset < buffer.size) {
                val count = input.read(buffer, offset, buffer.size - offset)
                if (count < 0) break
                offset += count
            }
            require(offset <= maxBytes) { "Skin files must fit within 256 KB." }
            return buffer.decodeToString(0, offset, throwOnInvalidSequence = true)
        }

        fun parse(text: String): WorkoutSkin {
            require(text.toByteArray().size <= maxBytes) { "Skin files must fit within 256 KB." }
            val skin = format.decodeFromString(serializer(), text)
            with(skin) {
                require(schemaVersion == 1) { "This build supports skin format 1." }
                require(id.matches(Regex("[a-z][a-z0-9-]{0,47}")) && id !in setOf(classic.id, minimalist.id)) {
                    "Use a unique lowercase skin ID, with optional digits and hyphens."
                }
                require(name.isNotBlank() && name == name.trim() && name.length <= 48 && name.none(Char::isISOControl)) {
                    "Use a skin name of 1 to 48 printable characters."
                }
                require(!name.equals(classic.name, true) && !name.equals(minimalist.name, true)) { "Choose a name other than Classic or Minimalist." }
                require(version >= 1) { "Version must be a positive integer." }
                require(layout in setOf("classic", "minimalist")) { "Choose classic or minimalist for layout." }
                require(accent == null || accent.matches(Regex("#[0-9a-fA-F]{6}"))) { "Use #RRGGBB for accent." }
                require(colorMode in setOf(null, "light", "dark", "system")) { "Choose light, dark, or system for colorMode." }
                require(armGuide in setOf(null, "compact", "diagram")) { "Choose compact or diagram for armGuide." }
                require(deckOpacityPercent == null || deckOpacityPercent in 40..100) { "Deck opacity must be 40 to 100 percent." }
                require(minimizedTiles.all { it in tileIds }) { "Unknown tile in minimizedTiles." }
                require(tileOrder.all { it in tileIds } && tileOrder.distinct().size == tileOrder.size) {
                    "List each supported tile at most once in tileOrder."
                }
                require(tileScalePercent.all { (key, percent) -> key in tileIds && percent in 75..150 }) {
                    "Use a supported tile ID and a scale of 75 to 150 percent."
                }
                require(layout == "minimalist" ||
                    (!menuStartsOpen && minimizedTiles.isEmpty() && tileOrder.isEmpty() && tileScalePercent.isEmpty())) {
                    "Menu and tile presets require the minimalist layout."
                }
                require(repsSide == "left" || (layout == "minimalist" && repsSide == "right")) {
                    "repsSide can be left or, for the minimalist layout, right."
                }
            }
            return skin
        }
    }

    fun document(): String = format.encodeToString(serializer(), this)

    fun validateUpdate(previous: WorkoutSkin?) {
        require(previous == null || this == previous || (id == previous.id && version > previous.version)) {
            "Increase the version above ${previous?.version} to update this skin."
        }
    }
}
