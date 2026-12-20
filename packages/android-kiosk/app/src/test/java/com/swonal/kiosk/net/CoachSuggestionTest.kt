package com.swonal.kiosk.net

import com.swonal.kiosk.engine.LocalAiCoachEngine
import com.swonal.kiosk.model.CoachSuggestedAction
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.model.WsInboundMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What the coach offers to do is what a tap does: "set weight to 50" offers a button that sets
 * 50, labels are in the lifter's unit, a tap applies only the suggestion it was for, and nothing
 * reaches the motor before the tap.
 */
class CoachSuggestionTest {

    @Test
    fun `set weight to X offers a button that sets X, and sends nothing before the tap`() = withCoachRepo {
        repo.askCoach("set weight to 50 pounds")
        assertEquals("Tap to set 50 LB.", awaitCoachReply())
        val action = repo.uiStateFlow.value.coachAction
        assertNotNull(action)
        assertEquals("set_weight_target", action!!.type)
        assertEquals(50.0, action.weightLb)
        assertEquals("Set 50 LB", action.label)
        settle()
        assertEquals(emptyList<String>(), motorCommands())

        repo.executeCoachAction(action)
        val sent = SwonalJson.parseToJsonElement(awaitCommand("set_weight")).jsonObject
        assertEquals(50.0, sent["weight_lb"]!!.jsonPrimitive.double)
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a weight target is refused while the weight is on, and the button stays`() = withCoachRepo {
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        reportWeightOn()
        clear()

        repo.executeCoachAction(action)
        awaitMessage(COACH_LOAD_WEIGHT_ON)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        // Not applied, so still offered: the lifter can tap it once the weight is off.
        assertSame(action, repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a load refused for a stale weight-on frame says the motor can't be reached while its software isn't answering`() =
        withCoachRepo {
            repo.askCoach("set weight to 50 pounds")
            awaitCoachReply()
            val action = repo.uiStateFlow.value.coachAction!!
            reportWeightOn()
            // The daemon's frames stop (its socket stays open): the last one still reads the weight on.
            repo.motorUnansweredStartupGraceMs = 0L
            withTimeoutUntil { repo.isMotorSoftwareUnreachable() }
            assertTrue(repo.isWeightCurrentlyEngaged())
            clear()

            repo.executeCoachAction(action)
            awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
            settle()
            assertFalse(COACH_LOAD_WEIGHT_ON in messages())
            assertEquals(emptyList<String>(), motorCommands())
            assertSame(action, repo.uiStateFlow.value.coachAction)
        }

    @Test
    fun `a load refused after the engaged check says the motor can't be reached while its software isn't answering`() =
        withCoachRepo {
            repo.askCoach("set weight to 50 pounds")
            awaitCoachReply()
            val action = repo.uiStateFlow.value.coachAction!!
            clear()
            // The weight engages between executeCoachAction's own check and the send, and the daemon's
            // frames then stop, the last one reading the weight on: waited for once the send's lock is
            // released, before its refusal is told.
            repo.beforeSetWeightForTest = {
                repo.beforeSetWeightForTest = null
                kotlinx.coroutines.runBlocking { reportWeightOn() }
            }
            repo.afterCoachLoadSendForTest = {
                repo.afterCoachLoadSendForTest = null
                repo.motorUnansweredStartupGraceMs = 0L
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(5_000) {
                        while (!repo.isMotorSoftwareUnreachable()) delay(20)
                    }
                }
                assertTrue(repo.isMotorSoftwareUnreachable(), "the motor software never read as not answering")
            }

            repo.executeCoachAction(action)
            awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
            settle()
            assertFalse(COACH_LOAD_WEIGHT_ON in messages())
            assertEquals(emptyList<String>(), motorCommands())
            assertSame(action, repo.uiStateFlow.value.coachAction)
        }

    @Test
    fun `a step tapped while the dial's weight changes is refused, not sent from the old weight`() = withCoachRepo {
        repo.askCoach("add 5 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        val readAt = repo.telemetryFlow.value.targetWeightLb
        assertEquals(25.0, readAt)
        clear()
        // The tap reads the dial (25 LB), then the lifter's own +40 puts 65 LB on it before the send takes the
        // lock: "+5 LB" from the old weight would send 30 LB, less than the dial then shows.
        repo.beforeCoachLoadLockForTest = {
            repo.beforeCoachLoadLockForTest = null
            repo.stepWeight(40.0)
        }

        repo.executeCoachAction(action)
        awaitMessage(SwonalRepository.COACH_STEP_DIAL_MOVED)
        settle()
        // Only the lifter's own 65 LB went out.
        val sentLb = commands().filter { "\"set_weight\"" in it }
            .map { SwonalJson.parseToJsonElement(it).jsonObject["weight_lb"]!!.jsonPrimitive.double }
        assertEquals(listOf(65.0), sentLb, "a step from $readAt went out over 65 LB")
        assertEquals(65.0, repo.telemetryFlow.value.targetWeightLb)
        // The button stays: a tap now steps from the dial as it is.
        assertSame(action, repo.uiStateFlow.value.coachAction)
        clear()
        repo.executeCoachAction(action)
        val retap = SwonalJson.parseToJsonElement(awaitCommand("set_weight")).jsonObject
        assertEquals(70.0, retap["weight_lb"]!!.jsonPrimitive.double, "the retap didn't step from 65 LB")
        // Nothing it says reads as a command to Voice.
        assertNull(LocalAiCoachEngine.detectVoiceCommand(SwonalRepository.COACH_STEP_DIAL_MOVED))
        assertFalse(LocalAiCoachEngine.isDisengageCommand(SwonalRepository.COACH_STEP_DIAL_MOVED))
    }

    @Test
    fun `a step for the previous lifter tapped as the switch moves the dial is that lifter's, not a retry`() =
        withCoachRepo {
            repo.askCoach("add 5 pounds")
            awaitCoachReply()
            val alexs = repo.uiStateFlow.value.coachAction!!
            clear()
            // No wait for Blake's weight to load: his +40 isn't held back for it (it may still be dropped if it read the
            // dial just before Blake was shown; the coach's lifter check comes first either way).
            repo.switchLoadWaitMs = 0L
            // Between the tap's read and the lock, Blake becomes active and the dial moves (Blake's own +40).
            repo.beforeCoachLoadLockForTest = {
                repo.beforeCoachLoadLockForTest = null
                repo.switchUser("u-blake")
                kotlinx.coroutines.runBlocking { withTimeoutUntil { repo.uiStateFlow.value.activeUser?.id == "u-blake" } }
                repo.stepWeight(40.0)
            }

            repo.executeCoachAction(alexs)
            awaitMessage(SwonalRepository.COACH_ACTION_OTHER_LIFTER)
            settle()
            // Told it was another lifter's, not to tap again: a retap could only be refused.
            assertFalse(SwonalRepository.COACH_STEP_DIAL_MOVED in messages(), messages().toString())
            assertNull(repo.uiStateFlow.value.coachAction)
        }

    @Test
    fun `a load refused after the engaged check keeps its button`() = withCoachRepo {
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        clear()
        // The weight engages between executeCoachAction's own check and the send.
        repo.beforeSetWeightForTest = { kotlinx.coroutines.runBlocking { reportWeightOn() } }

        repo.executeCoachAction(action)
        repo.beforeSetWeightForTest = null
        awaitMessage(COACH_LOAD_WEIGHT_ON)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertSame(action, repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `an Apply tap clears an equal answer the screen never showed`() = withCoachRepo {
        repo.askCoach("add 5 pounds")
        awaitCoachReply()
        val shown = repo.uiStateFlow.value.coachAction!!
        // The same words again: an equal action, which a StateFlow collector may never deliver.
        repo.askCoach("add 5 pounds")
        withTimeoutUntil { repo.uiStateFlow.value.coachAction.let { it != null && it !== shown } }

        repo.executeCoachAction(shown)
        awaitCommand("set_weight")
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a target in a load-adding mode keeps its weight, and the tap trims the mode's extra`() = withCoachRepo {
        // Eccentric at +25%: the dial keeps the lifter's base (Tonal's own rule); the extra is trimmed at the send.
        repo.setWeight(45.0, profileMode = "eccentric", modifierPct = 25)
        awaitCommand("set_weight")
        clear()

        repo.askCoach("set weight to 180 pounds")
        assertEquals("Tap to set 180 LB.", awaitCoachReply())
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(180.0, action.weightLb)

        repo.executeCoachAction(action)
        val sent = SwonalJson.parseToJsonElement(awaitCommand("set_weight")).jsonObject
        assertEquals(180.0, sent["weight_lb"]!!.jsonPrimitive.double)
        // 180 x 1.11 = 199.8 within 200 lb
        assertEquals(11, sent["modifier_pct"]!!.jsonPrimitive.double.toInt())
        awaitMessage("Eccentric trimmed to 11% to keep the peak within 200 LB per cable.")
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a target sent after a change to a load-adding mode keeps its weight and trims the extra`() = withCoachRepo {
        repo.askCoach("set weight to 180 pounds")
        assertEquals("Tap to set 180 LB.", awaitCoachReply())
        val action = repo.uiStateFlow.value.coachAction!!
        repo.setWeight(45.0, profileMode = "eccentric", modifierPct = 25)
        awaitCommand("set_weight")
        clear()

        repo.executeCoachAction(action)
        val sent = SwonalJson.parseToJsonElement(awaitCommand("set_weight")).jsonObject
        assertEquals(180.0, sent["weight_lb"]!!.jsonPrimitive.double)
        assertEquals(11, sent["modifier_pct"]!!.jsonPrimitive.double.toInt())
        awaitMessage("Eccentric trimmed to 11% to keep the peak within 200 LB per cable.")
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a target the daemon's range no longer holds sends nothing, and says so`() = withCoachRepo {
        repo.askCoach("set weight to 150 pounds")
        assertEquals("Tap to set 150 LB.", awaitCoachReply())
        val action = repo.uiStateFlow.value.coachAction!!
        // The daemon reports a 100 LB top (e.g. a light motor test) after the answer.
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":100}""")
        repo.bootstrapAndConnect()
        withTimeoutUntil { repo.uiStateFlow.value.weightLimits.maxLb == 100.0 }
        clear()

        repo.executeCoachAction(action)
        awaitMessage("The dial allows 5–100 LB now. Ask the Coach again.")
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a step past the top of the dial sends nothing, and says so`() = withCoachRepo {
        repo.setWeight(190.0)
        awaitCommand("set_weight")
        repo.askCoach("add 20 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        clear()

        repo.executeCoachAction(action)
        awaitMessage("The dial allows 5–200 LB now. Ask the Coach again.")
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertEquals(190.0, repo.latestTelemetryFrame().targetWeightLb)
    }

    @Test
    fun `another lifter taking over drops the previous lifter's suggestion`() = withCoachRepo {
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!

        repo.switchUser("u-blake")
        withTimeoutUntil { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
        assertNull(repo.uiStateFlow.value.coachAction)
        assertNull(repo.uiStateFlow.value.coachReply)
        clear()

        // A tap on the button as it was shown still sends nothing for Blake.
        repo.executeCoachAction(action)
        awaitMessage(SwonalRepository.COACH_ACTION_OTHER_LIFTER)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
    }

    @Test
    fun `a lifter made active any other way, such as a Work-In rotation, drops the previous lifter's suggestion`() =
        withCoachRepo {
            repo.start()
            repo.askCoach("set weight to 50 pounds")
            awaitCoachReply()
            assertNotNull(repo.uiStateFlow.value.coachAction)

            // The engine makes Blake active, as a Work-In rotation does, with no switchUser.
            repo.localEngine.activateUser(repo.localEngine.findUser("u-blake")!!)
            withTimeoutUntil { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
            withTimeoutUntil { repo.uiStateFlow.value.let { it.coachAction == null && it.coachReply == null } }
        }

    @Test
    fun `a tap on the previous lifter's button sends nothing, even after the next lifter's own answer`() = withCoachRepo {
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val alexs = repo.uiStateFlow.value.coachAction!!
        repo.switchUser("u-blake")
        withTimeoutUntil { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
        // Blake's own answer is published before the screen redraws Alex's button.
        repo.askCoach("set weight to 60 pounds")
        withTimeoutUntil { repo.uiStateFlow.value.coachAction?.weightLb == 60.0 }
        clear()

        repo.executeCoachAction(alexs)
        awaitMessage(SwonalRepository.COACH_ACTION_OTHER_LIFTER)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertEquals(60.0, repo.uiStateFlow.value.coachAction?.weightLb)
    }

    @Test
    fun `a mode change just before the send can't cut a tapped target down`() = withCoachRepo {
        repo.askCoach("set weight to 180 pounds")
        assertEquals("Tap to set 180 LB.", awaitCoachReply())
        val action = repo.uiStateFlow.value.coachAction!!
        clear()
        // After executeCoachAction's own range check, before its send: Eccentric at +25%.
        repo.beforeSetWeightForTest = {
            repo.beforeSetWeightForTest = null
            repo.setWeight(45.0, profileMode = "eccentric", modifierPct = 25)
        }

        repo.executeCoachAction(action)
        // The weight tapped goes out as it is; the mode's extra is trimmed instead (Tonal's own rule).
        awaitMessage("Eccentric trimmed to 11% to keep the peak within 200 LB per cable.")
        settle()
        val loads = commands()
            .map { SwonalJson.parseToJsonElement(it).jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
            .map { it["weight_lb"]!!.jsonPrimitive.double to it["modifier_pct"]!!.jsonPrimitive.double.toInt() }
        assertEquals(listOf(45.0 to 25, 180.0 to 11), loads)
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a target tapped while the motor reports its board link down isn't held, and its button stays`() = withCoachRepo {
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        reportBoardLinkLost()
        clear()

        repo.executeCoachAction(action)
        awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertNull(repo.owedWeightForTest())
        assertSame(action, repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a target tapped on a stale board-link-down frame keeps its button once the daemon is gone`() = withCoachRepo {
        repo.motorLinkGraceMs = 300L
        // Started, so the daemon's frames reach the kiosk's telemetry, and the last one stays shown.
        repo.start()
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        // start() subscribes to the daemon's frames on the IO pool, and a frame sent before that is
        // dropped: sent again until it's shown, as a real daemon streams them.
        withTimeoutOrNull(CoachRepoHarness.AWAIT_MS) {
            while (!repo.telemetryFlow.value.linkLost) {
                reportBoardLinkLost()
                delay(30)
            }
        }
        assertTrue(repo.telemetryFlow.value.linkLost, "the kiosk never showed the board link down")
        // The daemon goes away on that frame, and with it any motor the kiosk still expects.
        repo.localDaemon.stop()
        withTimeoutUntil { !repo.localDaemon.connected.value }
        delay(700) // longer than the grace
        assertTrue(repo.telemetryFlow.value.linkLost, "the last frame no longer reads link_lost: nothing to test")
        clear()

        repo.executeCoachAction(action)
        awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertSame(action, repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a step held for the board link is the lifter's own, and another lifter taking over drops it`() = withCoachRepo {
        assertEquals("u-alex", repo.localEngine.getSessionState().activeUserId)
        repo.askCoach("add 5 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        reportBoardLinkLost()
        clear()

        repo.executeCoachAction(action)
        // Held for Alex, as before, until the link is back.
        withTimeoutUntil { repo.owedWeightForTest() != null }
        val held = repo.owedWeightForTest()
        assertEquals(30.0, held)
        assertEquals(emptyList<String>(), motorCommands())

        repo.switchUser("u-blake")
        withTimeoutUntil { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
        settle()
        assertNull(repo.owedWeightForTest(), "Alex's held step ($held) would still go out for Blake")
        assertEquals(emptyList<String>(), motorCommands())
    }

    @Test
    fun `the lifter a server shows over the engine's gets their own coach load`() = withCoachRepo {
        // Another client picked Blake: the kiosk shows him, its engine still has Alex.
        repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeUserId = "u-blake"))
        )
        assertEquals("u-blake", repo.uiStateFlow.value.activeUser?.id)
        assertEquals("u-alex", repo.localEngine.getSessionState().activeUserId)
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        clear()

        repo.executeCoachAction(action)
        val loads = {
            commands()
                .map { SwonalJson.parseToJsonElement(it).jsonObject }
                .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
                .map { it["weight_lb"]!!.jsonPrimitive.double }
        }
        withTimeoutUntil { loads().isNotEmpty() }
        settle()
        assertEquals(listOf(50.0), loads())
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `the lifter a server shows keeps their coach load after a queued workout copies the state shown`() = withCoachRepo {
        repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeUserId = "u-blake"))
        )
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        // Another client queues a workout: the state shown is a copy, still showing Blake.
        repo.handleServerMessageForTest(
            WsInboundMessage.WorkoutQueued(QueuedWorkoutPayload(userId = "u-blake", templateId = "t1", templateName = "Push"))
        )
        assertEquals("u-blake", repo.uiStateFlow.value.activeUser?.id)
        assertNotNull(repo.uiStateFlow.value.sessionState.queuedWorkout)
        clear()

        repo.executeCoachAction(action)
        val loads = {
            commands()
                .map { SwonalJson.parseToJsonElement(it).jsonObject }
                .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
                .map { it["weight_lb"]!!.jsonPrimitive.double }
        }
        withTimeoutUntil { loads().isNotEmpty() }
        settle()
        assertEquals(listOf(50.0), loads())
    }

    @Test
    fun `a lifter shown only by fallback, under a server state naming no one known, sends nothing for the engine's`() =
        withCoachRepo {
            // The engine has Blake (not started: the screen isn't told), the screen Alex.
            repo.localEngine.activateUser(repo.localEngine.findUser("u-blake")!!)
            // A server state naming a lifter this kiosk doesn't know: the screen falls back to its first lifter.
            repo.handleServerMessageForTest(
                WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeUserId = "u-unknown"))
            )
            assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
            assertEquals("u-blake", repo.localEngine.getSessionState().activeUserId)
            repo.askCoach("set weight to 50 pounds")
            awaitCoachReply()
            val action = repo.uiStateFlow.value.coachAction!!
            clear()

            repo.executeCoachAction(action)
            awaitMessage(SwonalRepository.COACH_ACTION_OTHER_LIFTER)
            settle()
            assertEquals(emptyList<String>(), motorCommands())
        }

    @Test
    fun `a step for a lifter only a server shows isn't held for the board link, and its button stays`() = withCoachRepo {
        // Another client picked Blake: the kiosk shows him, its engine still has Alex.
        repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeUserId = "u-blake"))
        )
        repo.askCoach("add 5 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        reportBoardLinkLost()
        clear()

        repo.executeCoachAction(action)
        awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
        settle()
        // Nothing owed with no lifter to scope it to: no switch could drop it for the next one.
        assertNull(repo.owedWeightForTest())
        assertEquals(emptyList<String>(), motorCommands())
        assertSame(action, repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a load no link carried keeps its button and the load the motor has`() = withCoachRepo {
        repo.setWeight(45.0)
        awaitCommand("set_weight")
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        // The daemon's link drops; the motor is still expected back.
        repo.motorLinkGraceMs = 60_000L
        repo.localDaemon.stop()
        withTimeoutUntil { !repo.localDaemon.connected.value }
        clear()

        val changesBefore = repo.lifterWeightChangesForTest()

        repo.executeCoachAction(action)
        awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
        assertSame(action, repo.uiStateFlow.value.coachAction)
        assertEquals(45.0, repo.latestTelemetryFrame().targetWeightLb)
        // Not the lifter's own change: a switch's or the launch's load still waiting isn't overruled by it.
        assertEquals(changesBefore, repo.lifterWeightChangesForTest())
    }

    @Test
    fun `a target at a range top off the half pound is sent as shown`() = withCoachRepo {
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":60.3}""")
        repo.bootstrapAndConnect()
        withTimeoutUntil { repo.uiStateFlow.value.weightLimits.maxLb == 60.3 }
        repo.askCoach("set weight to 80 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(60.3, action.weightLb)
        clear()

        repo.executeCoachAction(action)
        val loads = {
            commands()
                .map { SwonalJson.parseToJsonElement(it).jsonObject }
                .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
                .map { it["weight_lb"]!!.jsonPrimitive.double }
        }
        withTimeoutUntil { loads().isNotEmpty() }
        settle()
        assertEquals(listOf(60.3), loads())
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a target offered at a range top off the half pound sends nothing once the range grows past it`() = withCoachRepo {
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":60.3}""")
        repo.bootstrapAndConnect()
        withTimeoutUntil { repo.uiStateFlow.value.weightLimits.maxLb == 60.3 }
        repo.askCoach("set weight to 80 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals("Set 60.3 LB", action.label)
        // The range grows after the button showed: the dial would now send 60.5, not the 60.3 offered.
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":60.5}""")
        repo.bootstrapAndConnect()
        withTimeoutUntil { repo.uiStateFlow.value.weightLimits.maxLb == 60.5 }
        clear()

        repo.executeCoachAction(action)
        awaitMessage("The dial allows 5–60.5 LB now. Ask the Coach again.")
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a load put on the dial just after a tap no link carried isn't overwritten by its put-back`() = withCoachRepo {
        repo.setWeight(45.0)
        awaitCommand("set_weight")
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        repo.motorLinkGraceMs = 60_000L
        repo.localDaemon.stop()
        withTimeoutUntil { !repo.localDaemon.connected.value }
        clear()
        // Another path puts a load on the dial under the telemetry lock (say a switch's remembered load,
        // from its own coroutine): it asks for the lock while the tap's send holds it, so it gets it as
        // soon as the tap's lock block returns, and is done before the tap goes on.
        var other: Thread? = null
        repo.beforeSetWeightForTest = {
            repo.beforeSetWeightForTest = null
            other = Thread { repo.withTelemetryLockForTest { repo.setWeight(55.0, allowWhileEngaged = false) } }
                .also { it.start() }
        }
        repo.afterCoachLoadSendForTest = {
            repo.afterCoachLoadSendForTest = null
            other?.join(CoachRepoHarness.AWAIT_MS)
        }

        repo.executeCoachAction(action)
        awaitMessage(MOTOR_UNREACHABLE_NOT_CHANGED)
        assertNotNull(other)
        assertTrue(other?.isAlive == false)
        assertSame(action, repo.uiStateFlow.value.coachAction)
        assertEquals(55.0, repo.latestTelemetryFrame().targetWeightLb)
    }

    @Test
    fun `a step past an off-grid dial's range top sends nothing, not its half-pound rounding`() = withCoachRepo {
        // The dial holds a 55.2 LB top, then the range grows to 60: a +5 step asks for 60.2, past it.
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":55.2}""")
        repo.bootstrapAndConnect()
        withTimeoutUntil { repo.uiStateFlow.value.weightLimits.maxLb == 55.2 }
        repo.setWeight(80.0)
        awaitCommand("set_weight")
        assertEquals(55.2, repo.latestTelemetryFrame().targetWeightLb)
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":60}""")
        repo.bootstrapAndConnect()
        withTimeoutUntil { repo.uiStateFlow.value.weightLimits.maxLb == 60.0 }
        clear()

        repo.executeCoachAction(CoachSuggestedAction(type = "set_weight_delta", deltaLb = 5.0, label = "Adjust +5 LB"))
        awaitMessage("The dial allows 5–60 LB now. Ask the Coach again.")
        settle()
        assertEquals(emptyList<String>(), motorCommands())
    }

    @Test
    fun `a question the next lifter asks as the switch shows them is kept`() = withCoachRepo {
        // The engine shows Blake before the switch reaches the coach's answer, and Blake asks then.
        repo.afterSwitchActivatedForTest = {
            repo.afterSwitchActivatedForTest = null
            repo.handleServerMessageForTest(
                WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeUserId = "u-blake"))
            )
            repo.askCoach("set weight to 60 pounds")
        }

        repo.switchUser("u-blake")
        withTimeoutUntil { repo.uiStateFlow.value.coachAction?.weightLb == 60.0 }
        assertEquals("u-blake", repo.uiStateFlow.value.coachAction?.answeredForUserId)
        assertEquals("u-blake", repo.uiStateFlow.value.activeUser?.id)
    }

    @Test
    fun `a kg lifter's suggestions are labeled in kg`() = withCoachRepo(unit = "KG") {
        repo.askCoach("add 2.5")
        assertEquals("Tap the button for 2.5 KG more.", awaitCoachReply())
        assertEquals("Adjust +2.5 KG", repo.uiStateFlow.value.coachAction?.label)

        repo.askCoach("set weight to 20")
        assertEquals("Tap to set 20 KG.", awaitCoachReply())
        assertEquals("Set 20 KG", repo.uiStateFlow.value.coachAction?.label)
    }

    @Test
    fun `a capped step says it was capped`() = withCoachRepo {
        repo.askCoach("add 50 pounds")
        val reply = awaitCoachReply()
        assertEquals("Coach steps are capped at 20 LB. Tap the button for 20 LB more.", reply)
        assertEquals(20.0, repo.uiStateFlow.value.coachAction?.deltaLb)
    }

    @Test
    fun `an Apply tap for an older suggestion leaves a newer one on screen`() = withCoachRepo {
        repo.askCoach("add 5 pounds")
        awaitCoachReply()
        val older = repo.uiStateFlow.value.coachAction!!
        repo.askCoach("drop 5 pounds")
        withTimeoutUntil { repo.uiStateFlow.value.coachAction?.deltaLb == -5.0 }
        val newer = repo.uiStateFlow.value.coachAction!!

        // The tap was for the older button, which a newer answer had already replaced.
        repo.executeCoachAction(older)
        awaitCommand("set_weight")
        assertSame(newer, repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `mode, log and exercise commands say which control to tap and change nothing`() = withCoachRepo {
        val expected = mapOf(
            "switch to eccentric mode" to "Tap Eccentric in the mode row.",
            "smart flex mode" to "Tap Smart Flex in the mode row.",
            "next exercise" to "Tap Next to move on.",
            "previous exercise" to "Tap Prev to go back.",
            "complete set" to "Tap Complete to log the set.",
            "switch to bench press" to "Tap Routines & Exercises to pick bench press.",
            "weight on" to LocalAiCoachEngine.COACH_DIAL_ENGAGE_REPLY,
            "toggle weight" to LocalAiCoachEngine.COACH_DIAL_TOGGLE_REPLY
        )
        for ((prompt, reply) in expected) {
            repo.askCoach(prompt)
            withTimeoutUntil { repo.uiStateFlow.value.let { !it.coachLoading && it.coachReply == reply } }
            assertNull(repo.uiStateFlow.value.coachAction, prompt)
        }
        settle()
        assertEquals(emptyList<String>(), motorCommands())
    }

    @Test
    fun `skip rest offers its button instead of saying it was skipped`() = withCoachRepo {
        repo.askCoach("skip rest")
        assertEquals("Tap the button to end your rest.", awaitCoachReply())
        assertEquals("skip_rest", repo.uiStateFlow.value.coachAction?.type)
    }

    @Test
    fun `a saved coach config is on the kiosk's state at once, so the coach row follows without a restart`() = withCoachRepo {
        assertNotEquals("ollama", repo.uiStateFlow.value.coachConfig?.provider)
        repo.saveCoachConfig(provider = "ollama", model = "", apiKey = null, baseUrl = "http://127.0.0.1:11434")
        assertEquals("ollama", repo.uiStateFlow.value.coachConfig?.provider)
    }

    @Test
    fun `a locked kiosk saves no coach settings`() = withCoachRepo {
        lock()
        val refused = runCatching {
            repo.saveCoachConfig(provider = "ollama", model = "", apiKey = null, baseUrl = "http://127.0.0.1:11434")
        }
        assertTrue(refused.isFailure)
        assertEquals("local", repo.localAiCoach.getPublicConfig().provider)
    }

    @Test
    fun `sanitizing keeps a weight target inside the daemon's range, in the lifter's unit`() {
        val limits = WeightLimits(minLb = 5.0, maxLb = 60.0)
        val clamped = SwonalRepository.sanitizeCoachAction(
            CoachSuggestedAction(type = "set_weight_target", weightLb = 150.0, label = "Set 150 LB"),
            unit = "LB",
            limits = limits
        )
        assertEquals(60.0, clamped?.weightLb)
        assertEquals("Set 60 LB", clamped?.label)
        assertEquals(60.0, clamped?.offeredLb)
        // The load the dial sends for it as shown, and labeled so: on its half pounds, or a range end that
        // isn't, as itself.
        val rounded = SwonalRepository.sanitizeCoachAction(
            CoachSuggestedAction(type = "set_weight_target", weightLb = 60.3), unit = "LB", limits = WeightLimits(5.0, 61.0)
        )
        assertEquals(60.5, rounded?.offeredLb)
        assertEquals("Set 60.5 LB", rounded?.label)
        assertEquals(
            60.3,
            SwonalRepository.sanitizeCoachAction(
                CoachSuggestedAction(type = "set_weight_target", weightLb = 80.0), unit = "LB", limits = WeightLimits(5.0, 60.3)
            )?.offeredLb
        )

        val kg = SwonalRepository.sanitizeCoachAction(
            CoachSuggestedAction(type = "set_weight_target", weightLb = 44.0, label = "spoofed"),
            unit = "KG"
        )
        assertEquals("Set 20 KG", kg?.label)
        // A kg target off the half pound: the load sent reads as the kg the button shows.
        val kg30 = SwonalRepository.sanitizeCoachAction(
            CoachSuggestedAction(type = "set_weight_target", weightLb = 30.0 / Units.LB_TO_KG), unit = "KG"
        )
        assertEquals("Set 30 KG", kg30?.label)
        assertEquals(66.0, kg30?.offeredLb)
        assertEquals("30", Units.formatCompactWeight(kg30!!.offeredLb!!, "KG"))

        val kgDelta = SwonalRepository.sanitizeCoachAction(
            CoachSuggestedAction(type = "set_weight_delta", deltaLb = -11.0, label = "spoofed"),
            unit = "KG"
        )
        assertEquals("Adjust -5 KG", kgDelta?.label)

        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertNull(SwonalRepository.sanitizeCoachAction(CoachSuggestedAction(type = "set_weight_target", weightLb = bad)))
            assertNull(SwonalRepository.sanitizeCoachAction(CoachSuggestedAction(type = "set_weight_delta", deltaLb = bad)))
        }
        assertNull(SwonalRepository.sanitizeCoachAction(CoachSuggestedAction(type = "set_weight_target")))
        assertNull(SwonalRepository.sanitizeCoachAction(CoachSuggestedAction(type = "set_mode", label = "Eccentric")))
    }

    private suspend fun withTimeoutUntil(condition: () -> Boolean) {
        withTimeout(CoachRepoHarness.AWAIT_MS) {
            while (!condition()) delay(10)
        }
    }
}
