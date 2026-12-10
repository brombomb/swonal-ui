package com.swonal.kiosk.net

import com.swonal.kiosk.engine.LocalAiCoachEngine
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Telling the coach "weight off" (the inline voice button or the coach box) turns the weight off
 * the way the dial's WEIGHT OFF does, even while the kiosk is locked, instead of only replying
 * that it did. Every other prompt, "weight on" included, still goes to the coach and sends
 * nothing to the motor.
 */
class CoachWeightOffTest {

    @ParameterizedTest
    @ValueSource(
        strings = [
            "weight off", "Emergency stop!", "rack it", "kill weight",
            // Next to another command, which the coach's command parser would have picked instead.
            "toggle weight off", "next set rack it", "drop twenty pounds no kill weight"
        ]
    )
    fun `telling the coach to turn the weight off disengages the motor`(prompt: String) = withCoachRepo {
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
        repo.askCoach(prompt)
        awaitDisengage()
        awaitWeightOffMessages(1)

        val ui = repo.uiStateFlow.value
        assertEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, ui.coachReply)
        assertFalse(ui.coachLoading)
        assertNull(ui.coachAction)
        settle()
        assertEquals(emptyList<String>(), motorCommands().filter { it != "disable_weight" })
    }

    @Test
    fun `a locked kiosk still turns the weight off for the coach`() = withCoachRepo {
        lock()
        clear()

        repo.askCoach("weight off")
        awaitDisengage()
        awaitWeightOffMessages(1)
        assertEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, repo.uiStateFlow.value.coachReply)
        assertFalse(repo.uiStateFlow.value.coachLoading)
    }

    @Test
    fun `saying weight off again sends it again and says so again`() = withCoachRepo {
        repo.askCoach("weight off")
        awaitDisengage()
        awaitWeightOffMessages(1)
        clear()

        // The same reply as before, so only the message tells the lifter it went out again.
        repo.askCoach("weight off")
        awaitDisengage()
        awaitWeightOffMessages(1)
    }

    @Test
    fun `a coach answer still on its way never replaces the weight off reply`() {
        val requestArrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val coach = MockWebServer()
        coach.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                release.await(AWAIT_MS, TimeUnit.MILLISECONDS)
                return MockResponse().setResponseCode(200).setBody("""{"message":{"content":"$SLOW_COACH_REPLY"}}""")
            }
        }
        coach.start()
        try {
            withCoachRepo {
                val answerHandled = CountDownLatch(1)
                repo.afterCoachAnswerForTest = { answerHandled.countDown() }
                // A slow coach: a local Ollama that answers only when released.
                repo.localAiCoach.setConfig(provider = "ollama", baseUrl = "http://127.0.0.1:${coach.port}")
                repo.askCoach("Form cue?")
                assertTrue(requestArrived.await(AWAIT_MS, TimeUnit.MILLISECONDS), "the prompt never reached the coach")

                repo.askCoach("weight off")
                awaitDisengage()
                release.countDown()
                assertTrue(answerHandled.await(AWAIT_MS, TimeUnit.MILLISECONDS), "the coach's answer never came back")

                val ui = repo.uiStateFlow.value
                assertEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, ui.coachReply)
                assertFalse(ui.coachLoading)
                assertNull(ui.coachAction)
                // Only the first prompt went to the coach; the weight off never did.
                assertEquals(1, coach.requestCount)
            }
        } finally {
            release.countDown()
            coach.shutdown()
        }
    }

    @Test
    fun `an older prompt's late answer never replaces a newer prompt's`() {
        val arrivals = AtomicInteger(0)
        val firstArrived = CountDownLatch(1)
        val secondArrived = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val coach = MockWebServer()
        coach.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = arrivals.incrementAndGet()
                if (n == 1) firstArrived.countDown() else secondArrived.countDown()
                (if (n == 1) releaseFirst else releaseSecond).await(AWAIT_MS, TimeUnit.MILLISECONDS)
                return MockResponse().setResponseCode(200).setBody("""{"message":{"content":"Answer $n"}}""")
            }
        }
        coach.start()
        try {
            withCoachRepo {
                val answersHandled = Semaphore(0)
                repo.afterCoachAnswerForTest = { answersHandled.release() }
                repo.localAiCoach.setConfig(provider = "ollama", baseUrl = "http://127.0.0.1:${coach.port}")
                repo.askCoach("Form cue?")
                assertTrue(firstArrived.await(AWAIT_MS, TimeUnit.MILLISECONDS), "the first prompt never reached the coach")
                repo.askCoach("My PR?")
                assertTrue(secondArrived.await(AWAIT_MS, TimeUnit.MILLISECONDS), "the second prompt never reached the coach")

                // The first answer comes back while the second is still with the coach: dropped.
                releaseFirst.countDown()
                assertTrue(answersHandled.tryAcquire(AWAIT_MS, TimeUnit.MILLISECONDS), "the first answer never came back")
                assertTrue(repo.uiStateFlow.value.coachLoading, "the first answer ended the second prompt's wait")
                assertNull(repo.uiStateFlow.value.coachReply)

                releaseSecond.countDown()
                assertTrue(answersHandled.tryAcquire(AWAIT_MS, TimeUnit.MILLISECONDS), "the second answer never came back")
                assertEquals("Answer 2", repo.uiStateFlow.value.coachReply)
                assertFalse(repo.uiStateFlow.value.coachLoading)
            }
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            coach.shutdown()
        }
    }

    @Test
    fun `the weight off reply holds no weight off phrase, so a microphone that hears it asks for no second weight off`() {
        // CoachPromptDialog speaks the reply while the kiosk's Voice may still be listening.
        assertFalse(LocalAiCoachEngine.isDisengageCommand(SwonalRepository.COACH_WEIGHT_OFF_REPLY))
    }

    @Test
    fun `a locked kiosk still sends nothing else to the coach`() = withCoachRepo {
        lock()
        clear()

        repo.askCoach("Form cue?")
        settle()
        assertFalse(repo.uiStateFlow.value.coachLoading)
        assertNull(repo.uiStateFlow.value.coachReply)
        assertEquals(emptyList<String>(), motorCommands())
        assertEquals(0, disableRequests())
        assertEquals(emptyList<String>(), messages())
    }

    @Test
    fun `a normal prompt still goes to the coach and sends nothing to the motor`() = withCoachRepo {
        repo.askCoach("Form cue?")
        val reply = awaitCoachReply()
        assertTrue(reply.isNotBlank())
        assertNotEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, reply)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertEquals(0, disableRequests())
    }

    @Test
    fun `telling the coach weight on sends nothing to the motor`() = withCoachRepo {
        repo.askCoach("weight on")
        val reply = awaitCoachReply()
        // The coach answers as before; only a disengage is acted on here, never an engage.
        assertTrue(reply.isNotBlank())
        assertNotEquals(SwonalRepository.COACH_WEIGHT_OFF_REPLY, reply)
        assertNull(repo.uiStateFlow.value.coachAction)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        assertEquals(0, disableRequests())
    }

    private companion object {
        const val AWAIT_MS = CoachRepoHarness.AWAIT_MS
        const val SLOW_COACH_REPLY = "Keep your elbows tucked."
    }
}
