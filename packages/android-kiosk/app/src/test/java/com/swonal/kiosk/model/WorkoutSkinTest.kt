package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WorkoutSkinTest {
    @Test fun `document survives sharing and keeps native layout options`() {
        val skin = WorkoutSkin.starter.copy(armGuide = "diagram", deckOpacityPercent = 68,
            menuStartsOpen = true, minimizedTiles = setOf("next", "telemetry"))
        assertEquals(skin, WorkoutSkin.parse(WorkoutSkin.read(skin.document().byteInputStream())))
    }

    @Test fun `a stable identity permits upgrades and identical reimports`() {
        val installed = WorkoutSkin.starter
        installed.validateUpdate(installed)
        installed.copy(version = 2, accent = "#112233").validateUpdate(installed)
        for (bad in listOf(installed.copy(version = 0), installed.copy(name = "Replacement"),
            installed.copy(id = "other", version = 2))) {
            assertThrows(IllegalArgumentException::class.java) { bad.validateUpdate(installed) }
        }
    }

    @Test fun `unsupported fields or incompatible presentations cannot install`() {
        val template = WorkoutSkin.starter
        for (bad in listOf(template.copy(schemaVersion = 2), template.copy(id = "classic"),
            template.copy(accent = "red"), template.copy(layout = "classic", repsSide = "right"),
            template.copy(deckOpacityPercent = 0), template.copy(minimizedTiles = setOf("weight-off")))) {
            assertThrows(IllegalArgumentException::class.java) { WorkoutSkin.parse(bad.document()) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WorkoutSkin.parse(template.document().replaceFirst("{", """{"unknown":true,"""))
        }
    }

    @Test fun `reader enforces the file size before decode`() {
        val bytes = ByteArray(WorkoutSkin.maxBytes + 1)
        assertThrows(IllegalArgumentException::class.java) { WorkoutSkin.read(bytes.inputStream()) }
    }
}
