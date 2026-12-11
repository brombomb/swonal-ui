package com.swonal.kiosk.model

import com.swonal.kiosk.net.KioskUiState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Silent Mode's rule: the active lifter's own setting, or in a Work-In any partner's. */
class SilentModeTest {

    private val solo = SharedSessionState(activeUserId = "alex")
    private fun workIn(vararg ids: String) =
        SharedSessionState(activeUserId = ids.first(), partnerModeEnabled = true, partnerUserIds = ids.toList())

    @Test
    fun `a single lifter is silent only with their own setting on`() {
        assertTrue(SilentMode.isActive("alex", solo, mapOf("alex" to true)))
        assertFalse(SilentMode.isActive("alex", solo, mapOf("alex" to false)))
        assertFalse(SilentMode.isActive("alex", solo, emptyMap()), "never set = Off")
        assertFalse(SilentMode.isActive("alex", solo, mapOf("sam" to true)), "another lifter's setting doesn't count")
        assertFalse(SilentMode.isActive(null, solo, mapOf("alex" to true)), "no active lifter")
    }

    @Test
    fun `in a Work-In either partner's setting keeps the Tonal silent`() {
        val session = workIn("alex", "sam")
        assertTrue(SilentMode.isActive("alex", session, mapOf("sam" to true)), "the partner has it")
        assertTrue(SilentMode.isActive("sam", session, mapOf("sam" to true)), "the active lifter has it")
        assertTrue(SilentMode.isActive("alex", workIn("alex", "sam", "jo"), mapOf("jo" to true)), "any partner")
        assertFalse(SilentMode.isActive("alex", session, mapOf("alex" to false, "sam" to false)))
    }

    @Test
    fun `partners don't count while partner mode is off`() {
        val session = SharedSessionState(activeUserId = "alex", partnerModeEnabled = false, partnerUserIds = listOf("alex", "sam"))
        assertFalse(SilentMode.isActive("alex", session, mapOf("sam" to true)))
    }

    @Test
    fun `fewer than two partners is not a Work-In`() {
        val session = SharedSessionState(activeUserId = "alex", partnerModeEnabled = true, partnerUserIds = listOf("sam"))
        assertFalse(SilentMode.isActive("alex", session, mapOf("sam" to true)))
    }

    @Test
    fun `the Settings label`() {
        assertEquals("On", SilentMode.label(true))
        assertEquals("Off", SilentMode.label(false))
    }

    @Test
    fun `KioskUiState shows the active lifter's setting and applies the rule`() {
        val users = listOf(User(id = "alex", name = "Alex"), User(id = "sam", name = "Sam"))
        val alexOnly = KioskUiState(users = users, sessionState = solo, silentModeByUser = mapOf("sam" to true))
        assertFalse(alexOnly.silentMode)
        assertFalse(alexOnly.silentModeActive)

        val samActive = alexOnly.copy(sessionState = SharedSessionState(activeUserId = "sam"))
        assertTrue(samActive.silentMode)
        assertTrue(samActive.silentModeActive)

        val together = alexOnly.copy(sessionState = workIn("alex", "sam"))
        assertFalse(together.silentMode, "Alex's own row stays Off")
        assertTrue(together.silentModeActive, "but the Work-In is silent")

        assertFalse(KioskUiState().silentModeActive, "default state: no lifters, nothing set")
    }
}
