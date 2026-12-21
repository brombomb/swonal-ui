package com.swonal.kiosk.audio

import android.media.AudioManager
import com.swonal.kiosk.model.SharedSessionState
import com.swonal.kiosk.model.User
import com.swonal.kiosk.net.KioskUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [followSilentMode]: the hold follows the lifter (and Work-In partners), once per change; [raisesHeldVolume]:
 * which volume changes are undone while held.
 */
class SilentModeHoldTest {

    private val users = listOf(User(id = "alex", name = "Alex"), User(id = "sam", name = "Sam"))

    @Test
    fun `the hold follows lifter switches, Work-In and the setting, once per change`() {
        val state = MutableStateFlow(
            KioskUiState(
                users = users,
                sessionState = SharedSessionState(activeUserId = "alex"),
                silentModeByUser = mapOf("sam" to true)
            )
        )
        val holds = mutableListOf<Boolean>()
        // Unconfined: each state change is collected right away, on this thread.
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            scope.followSilentMode(state) { holds += it }
            assertEquals(listOf(false), holds, "Alex is active, without Silent Mode")

            state.update { it.copy(sessionState = SharedSessionState(activeUserId = "sam")) }
            assertEquals(listOf(false, true), holds, "Sam has it on")

            state.update { it.copy(activeExerciseId = "bench") }
            assertEquals(listOf(false, true), holds, "an unrelated change sets nothing")

            state.update {
                it.copy(
                    sessionState = SharedSessionState(
                        activeUserId = "alex",
                        partnerModeEnabled = true,
                        partnerUserIds = listOf("alex", "sam")
                    )
                )
            }
            assertEquals(listOf(false, true), holds, "Work-In with Sam: still held, not set again")

            state.update { it.copy(silentModeByUser = mapOf("sam" to false)) }
            assertEquals(listOf(false, true, false), holds, "Sam turned it off")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a music or system volume change is undone while held, and only then`() {
        assertTrue(raisesHeldVolume(held = true, streamType = AudioManager.STREAM_MUSIC, index = 5))
        assertTrue(raisesHeldVolume(held = true, streamType = NO_EXTRA, index = NO_EXTRA), "extras missing")
        assertFalse(raisesHeldVolume(held = false, streamType = AudioManager.STREAM_MUSIC, index = 5), "not held")
        assertFalse(
            raisesHeldVolume(held = true, streamType = AudioManager.STREAM_MUSIC, index = 0),
            "Silent Mode's own 0: nothing to undo"
        )
        // The hold puts STREAM_SYSTEM at 0 too (system clicks follow the music level), so a raise of it alone is undone.
        assertTrue(raisesHeldVolume(held = true, streamType = AudioManager.STREAM_SYSTEM, index = 5), "system stream")
        assertFalse(raisesHeldVolume(held = true, streamType = AudioManager.STREAM_SYSTEM, index = 0), "the hold's own 0")
        assertFalse(raisesHeldVolume(held = false, streamType = AudioManager.STREAM_SYSTEM, index = 5), "not held")
        assertFalse(raisesHeldVolume(held = true, streamType = AudioManager.STREAM_RING, index = 5), "other streams")
        assertFalse(
            raisesHeldVolume(held = true, streamType = AudioManager.STREAM_ALARM, index = 4),
            "the safety cue's alarm stream, raised while held, is left alone"
        )
    }
}
