package com.swonal.kiosk.heartrate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class HeartRateConnectPolicyTest {

    @Nested
    inner class Retry {
        @Test
        fun `GATT 133 and other link failures retry up to 4 tries with a short backoff`() {
            val gatt133 = HrFailure(HrFailureKind.CONNECT_FAILED, 133)
            assertTrue(HrRetryPolicy.shouldRetry(1, gatt133))
            assertTrue(HrRetryPolicy.shouldRetry(3, gatt133))
            assertFalse(HrRetryPolicy.shouldRetry(4, gatt133), "4 tries per tap, then stop")
            assertEquals(listOf(500L, 1_000L, 2_000L), (1..3).map { HrRetryPolicy.backoffMs(it) })
            assertEquals(2_000L, HrRetryPolicy.backoffMs(9), "backoff stays capped")
            assertEquals(500L, HrRetryPolicy.backoffMs(0))
        }

        @Test
        fun `pairing that didn't finish retries, since the next round often connects without it`() {
            assertTrue(HrRetryPolicy.shouldRetry(1, HrFailure(HrFailureKind.PAIRING_FAILED)))
            assertTrue(HrRetryPolicy.shouldRetry(2, HrFailure(HrFailureKind.PAIRING_NEEDED)))
            assertTrue(HrRetryPolicy.shouldRetry(1, HrFailure(HrFailureKind.LINK_LOST, 19)))
            assertTrue(HrRetryPolicy.shouldRetry(1, HrFailure(HrFailureKind.TIMEOUT)))
        }

        @Test
        fun `not found, no heart rate service and weight on end the sequence at once`() {
            assertFalse(HrRetryPolicy.shouldRetry(1, HrFailure(HrFailureKind.NOT_FOUND)))
            assertFalse(HrRetryPolicy.shouldRetry(1, HrFailure(HrFailureKind.NO_HEART_RATE_SERVICE)))
            assertFalse(HrRetryPolicy.shouldRetry(1, HrFailure(HrFailureKind.WEIGHT_ON)))
        }

        @Test
        fun `status text names the Bluetooth error`() {
            assertEquals("Bluetooth error 133", HrFailure(HrFailureKind.CONNECT_FAILED, 133).cause())
            assertEquals("Bluetooth error 62", HrFailure(HrFailureKind.CONNECT_FAILED, 62).cause())
            assertEquals("Bluetooth error", HrFailure(HrFailureKind.SETUP_FAILED, null).cause())
        }
    }

    @Nested
    inner class Matching {
        private val watch = HrTarget("AA:00:00:00:00:01", "Pixel Watch 3")

        @Test
        fun `a watch that rotated its address is still found by name`() {
            assertEquals(HrMatch.NAME, HrDeviceMatcher.match(watch, "BB:00:00:00:00:02", "pixel watch 3", null))
            assertTrue(HrDeviceMatcher.accept(HrMatch.NAME, bondedAddress = null, elapsedScanMs = 0))
        }

        @Test
        fun `same address matches case-insensitively, other names don't match`() {
            assertEquals(HrMatch.ADDRESS, HrDeviceMatcher.match(watch, "aa:00:00:00:00:01", null, null))
            assertEquals(HrMatch.NONE, HrDeviceMatcher.match(watch, "11:22:33:44:55:66", "Polar H10", null))
            assertEquals(HrMatch.NONE, HrDeviceMatcher.match(watch, "11:22:33:44:55:66", null, null))
        }

        @Test
        fun `the placeholder name never matches`() {
            val unnamed = HrTarget("AA:00:00:00:00:01", DEFAULT_SENSOR_NAME)
            assertNull(unnamed.usableName)
            assertEquals(HrMatch.NONE, HrDeviceMatcher.match(unnamed, "AA:BB:CC:DD:EE:FF", DEFAULT_SENSOR_NAME, null))
            assertEquals(HrMatch.NONE, HrDeviceMatcher.match(unnamed, "AA:BB:CC:DD:EE:FF", "  ", null))
        }

        @Test
        fun `a bonded device is preferred, a same-named stranger only after a grace period`() {
            val bonded = "BB:00:00:00:00:02"
            assertEquals(HrMatch.BONDED, HrDeviceMatcher.match(watch, bonded, null, bonded))
            assertTrue(HrDeviceMatcher.accept(HrMatch.BONDED, bonded, 0))
            assertFalse(HrDeviceMatcher.accept(HrMatch.NAME, bonded, 1_000))
            assertTrue(HrDeviceMatcher.accept(HrMatch.NAME, bonded, HrDeviceMatcher.BONDED_GRACE_MS))
            assertFalse(HrDeviceMatcher.accept(HrMatch.NONE, null, 60_000))
        }

        @Test
        fun `bonded lookup takes the address first, else a single bonded device with the name`() {
            val bondedList = listOf(
                "AA:AA:AA:AA:AA:AA" to "Galaxy Buds",
                "BB:00:00:00:00:02" to "Pixel Watch 3"
            )
            assertEquals("BB:00:00:00:00:02", HrDeviceMatcher.bondedAddressFor(watch, bondedList))
            assertEquals(
                "AA:00:00:00:00:01",
                HrDeviceMatcher.bondedAddressFor(watch, bondedList + ("aa:00:00:00:00:01" to "Old name"))
                    ?.uppercase()
            )
            assertNull(HrDeviceMatcher.bondedAddressFor(watch, listOf("AA:AA:AA:AA:AA:AA" to "Galaxy Buds")))
            assertNull(
                HrDeviceMatcher.bondedAddressFor(
                    watch,
                    listOf("01:01:01:01:01:01" to "Pixel Watch 3", "02:02:02:02:02:02" to "Pixel Watch 3")
                ),
                "two bonded watches with the same name: don't guess"
            )
            assertNull(HrDeviceMatcher.bondedAddressFor(HrTarget(null, null), bondedList))
        }
    }

    @Nested
    inner class AnotherLiftersWatch {
        private val watch = HrTarget("AA:00:00:00:00:01", "Pixel Watch 3", matchByName = false)

        @Test
        fun `a name another lifter remembers is shared`() {
            val remembered = listOf("alex" to "Pixel Watch 3", "sam" to "pixel watch 3")
            assertTrue(HrDeviceMatcher.nameShared("alex", "Pixel Watch 3", remembered))
            assertFalse(HrDeviceMatcher.nameShared("alex", "Pixel Watch 3", remembered.take(1)))
            assertFalse(HrDeviceMatcher.nameShared("alex", DEFAULT_SENSOR_NAME, listOf("sam" to DEFAULT_SENSOR_NAME)))
            assertFalse(HrDeviceMatcher.nameShared(null, "Pixel Watch 3", remembered))
        }

        @Test
        fun `a shared name never matches, the address and a bond on it still do`() {
            assertEquals(HrMatch.NONE, HrDeviceMatcher.match(watch, "BB:00:00:00:00:02", "Pixel Watch 3", null))
            assertEquals(HrMatch.ADDRESS, HrDeviceMatcher.match(watch, "AA:00:00:00:00:01", "Pixel Watch 3", null))
            assertNull(HrDeviceMatcher.bondedAddressFor(watch, listOf("BB:00:00:00:00:02" to "Pixel Watch 3")))
            assertEquals("AA:00:00:00:00:01", HrDeviceMatcher.bondedAddressFor(watch, listOf("AA:00:00:00:00:01" to "Pixel Watch 3")))
            assertEquals("Pixel Watch 3", watch.usableName, "still shown by name")
        }

        @Test
        fun `only a tap connects to a bonded watch the scan didn't see`() {
            assertTrue(HrRetryPolicy.connectUnseen("AA:00:00:00:00:01", userInitiated = true))
            assertFalse(HrRetryPolicy.connectUnseen("AA:00:00:00:00:01", userInitiated = false))
            assertFalse(HrRetryPolicy.connectUnseen(null, userInitiated = true))
        }

        @Test
        fun `a bonded watch neither seen nor answering is not found, and not tried again`() {
            for (kind in listOf(HrFailureKind.CONNECT_FAILED, HrFailureKind.TIMEOUT)) {
                val failure = HrFailure(kind, 133)
                val outcome = HrRetryPolicy.outcome(failure, unseen = true, linkUp = false)
                assertEquals(HrFailureKind.NOT_FOUND, outcome.kind)
                assertFalse(HrRetryPolicy.shouldRetry(1, outcome))
                // Seen by the scan, or connected first: a failure like any other
                assertEquals(failure, HrRetryPolicy.outcome(failure, unseen = false, linkUp = false))
                assertEquals(failure, HrRetryPolicy.outcome(failure, unseen = true, linkUp = true))
            }
            val pairing = HrFailure(HrFailureKind.PAIRING_FAILED)
            assertEquals(pairing, HrRetryPolicy.outcome(pairing, unseen = true, linkUp = false))
        }
    }

    @Nested
    inner class AutoReconnect {
        private val ready = HrAutoState(
            activeUserId = "alex",
            rememberedAddress = "AA:00:00:00:00:01",
            monitorIdle = true,
            asleep = false,
            weightEngaged = false,
            bluetoothReady = true,
            userDisconnected = false,
            consecutiveFailures = 0,
            lastAttemptAtMs = null,
            nowMs = 100_000L
        )

        private fun skip(reason: HrAutoSkip) = HrAutoDecision.Skip(reason)

        @Test
        fun `connects the remembered wearable on start, wake and profile switch`() {
            HrAutoTrigger.values().forEach { trigger ->
                assertEquals(HrAutoDecision.Attempt, HrAutoReconnectPolicy.decide(trigger, ready), trigger.name)
            }
        }

        @Test
        fun `nothing to do without a lifter or a remembered wearable`() {
            assertEquals(
                skip(HrAutoSkip.NO_LIFTER),
                HrAutoReconnectPolicy.decide(HrAutoTrigger.KIOSK_START, ready.copy(activeUserId = null))
            )
            assertEquals(
                skip(HrAutoSkip.NOTHING_REMEMBERED),
                HrAutoReconnectPolicy.decide(HrAutoTrigger.PROFILE_ACTIVE, ready.copy(rememberedAddress = null))
            )
        }

        @Test
        fun `never takes over a connection or scan in progress`() {
            assertEquals(
                skip(HrAutoSkip.BUSY),
                HrAutoReconnectPolicy.decide(HrAutoTrigger.PROFILE_ACTIVE, ready.copy(monitorIdle = false))
            )
        }

        @Test
        fun `never while the weight is on or the screen is asleep`() {
            assertEquals(
                skip(HrAutoSkip.WEIGHT_ON),
                HrAutoReconnectPolicy.decide(HrAutoTrigger.PROFILE_ACTIVE, ready.copy(weightEngaged = true))
            )
            assertEquals(
                skip(HrAutoSkip.ASLEEP),
                HrAutoReconnectPolicy.decide(HrAutoTrigger.PROFILE_ACTIVE, ready.copy(asleep = true))
            )
            assertEquals(
                skip(HrAutoSkip.BLUETOOTH_NOT_READY),
                HrAutoReconnectPolicy.decide(HrAutoTrigger.WAKE, ready.copy(bluetoothReady = false))
            )
        }

        @Test
        fun `a lifter who tapped Disconnect is left alone`() {
            assertEquals(
                skip(HrAutoSkip.USER_DISCONNECTED),
                HrAutoReconnectPolicy.decide(HrAutoTrigger.WAKE, ready.copy(userDisconnected = true))
            )
        }

        @Test
        fun `bounded - gives up after repeated failures and keeps a cooldown`() {
            assertEquals(
                skip(HrAutoSkip.GAVE_UP),
                HrAutoReconnectPolicy.decide(
                    HrAutoTrigger.WAKE,
                    ready.copy(consecutiveFailures = HrAutoReconnectPolicy.MAX_CONSECUTIVE_FAILURES)
                )
            )
            val recent = ready.copy(lastAttemptAtMs = ready.nowMs - 5_000L)
            assertEquals(skip(HrAutoSkip.COOLDOWN), HrAutoReconnectPolicy.decide(HrAutoTrigger.WAKE, recent))
            assertEquals(skip(HrAutoSkip.COOLDOWN), HrAutoReconnectPolicy.decide(HrAutoTrigger.PROFILE_ACTIVE, recent))
            val old = ready.copy(lastAttemptAtMs = ready.nowMs - HrAutoReconnectPolicy.COOLDOWN_MS)
            assertEquals(HrAutoDecision.Attempt, HrAutoReconnectPolicy.decide(HrAutoTrigger.WAKE, old))
        }
    }

    @Nested
    inner class PairingPrompt {
        @Test
        fun `confirmation and consent prompts can be raised`() {
            // A Pixel Watch on Android 6 asks with variant 3 (consent) and no key.
            assertTrue(HrPairingPromptSpec.canShow(HrPairingPromptSpec.VARIANT_CONSENT, null))
            assertTrue(HrPairingPromptSpec.canShow(HrPairingPromptSpec.VARIANT_PASSKEY_CONFIRMATION, 123456))
            assertTrue(HrPairingPromptSpec.canShow(HrPairingPromptSpec.VARIANT_PIN, null))
        }

        @Test
        fun `variants that need a key are never raised without one (Settings would show nothing)`() {
            assertFalse(HrPairingPromptSpec.canShow(HrPairingPromptSpec.VARIANT_PASSKEY_CONFIRMATION, null))
            assertFalse(HrPairingPromptSpec.canShow(HrPairingPromptSpec.VARIANT_DISPLAY_PASSKEY, Int.MIN_VALUE))
            assertFalse(HrPairingPromptSpec.canShow(HrPairingPromptSpec.VARIANT_DISPLAY_PIN, null))
            assertFalse(HrPairingPromptSpec.canShow(-1, null))
            assertFalse(HrPairingPromptSpec.canShow(42, 1))
        }
    }

    @Nested
    inner class Pairing {
        private fun step(
            userInitiated: Boolean = true,
            bonding: Boolean = false,
            bonded: Boolean = false,
            allowed: Boolean = true
        ) = HrPairingPolicy.onAuthRefused(userInitiated, bonding, bonded, allowed)

        @Test
        fun `no bond is started while the weight may be on`() {
            assertEquals(HrAuthStep.WEIGHT_ON, step(allowed = false))
            assertEquals(HrAuthStep.CREATE_BOND, step())
            // Otherwise a refused subscribe asks for a tap, waits for the bond or fails the try.
            assertEquals(HrAuthStep.PAIRING_NEEDED, step(userInitiated = false))
            assertEquals(HrAuthStep.WAIT_FOR_BOND, step(bonding = true))
            assertEquals(HrAuthStep.SETUP_FAILED, step(bonded = true))
        }

        @Test
        fun `the weight coming on stops a pairing with or without a prompt`() {
            assertEquals(HrPairingStop.WEIGHT_ON, HrPairingPolicy.stop(false, null, 45_000L))
            assertEquals(HrPairingStop.WEIGHT_ON, HrPairingPolicy.stop(false, 100L, 45_000L))
            assertEquals(HrPairingStop.NONE, HrPairingPolicy.stop(true, null, 45_000L))
            assertEquals(HrPairingStop.NONE, HrPairingPolicy.stop(true, 44_999L, 45_000L))
            assertEquals(HrPairingStop.OVERDUE, HrPairingPolicy.stop(true, 45_000L, 45_000L))
        }

        @Test
        fun `a connect right after a scan waits for the stack to settle`() {
            assertEquals(300L, HrRetryPolicy.settleMs(scanWasRunning = true))
            assertEquals(0L, HrRetryPolicy.settleMs(scanWasRunning = false))
        }
    }

    @Nested
    inner class PairingSteps {
        private val consent = HrPairingRequest.of(HrPairingPromptSpec.VARIANT_CONSENT, null)
        private val passkey = HrPairingRequest.of(HrPairingPromptSpec.VARIANT_PASSKEY_CONFIRMATION, 123456)
        private val dialogs = HrPairingDialogs()

        /** Launches the dialog if the rules say so, as the monitor does. */
        private fun request(request: HrPairingRequest, atMs: Long, pairingsPrompted: Int = 0): HrPromptStep {
            val step = dialogs.next(request, pairingsPrompted)
            if (step == HrPromptStep.FIRST || step == HrPromptStep.NEXT_STEP) {
                dialogs.onShown(request, atMs, kioskCovered = false)
            }
            return step
        }

        private fun answerDialog() {
            dialogs.onKioskResumed()
        }

        @Test
        fun `the second request of one pairing gets a dialog and fresh time (observed with a Pixel Watch)`() {
            // Times from the bond starting: request at once, Pair tapped at 15.2 s, second request at 16.5 s.
            assertEquals(HrPromptStep.FIRST, request(consent, 7L))
            dialogs.onKioskPaused()
            answerDialog() // 15.2 s
            assertEquals(HrPromptStep.NEXT_STEP, request(consent, 16_502L, pairingsPrompted = 1))
            // The old 35 s from the start of bonding cancelled the pairing at 35.1 s.
            assertEquals(35_000L, HrPairingPolicy.stepTimeoutMs(16_502L))
            assertEquals(18_605L, dialogs.stepAgeMs(35_107L))
            assertEquals(HrPairingStop.NONE, HrPairingPolicy.stop(true, dialogs.stepAgeMs(35_107L), 45_000L, dialogs.pairingAgeMs(35_107L)))
        }

        @Test
        fun `a different request is shown even while the first dialog looks open`() {
            assertEquals(HrPromptStep.FIRST, request(consent, 0L))
            dialogs.onKioskPaused()
            assertEquals(HrPromptStep.NEXT_STEP, request(passkey, 1_000L, pairingsPrompted = 1))
        }

        @Test
        fun `a repeated broadcast of the same request is not launched twice`() {
            assertEquals(HrPromptStep.FIRST, request(consent, 0L))
            // Before the dialog has covered the kiosk, a resume says nothing about it.
            answerDialog()
            assertEquals(HrPromptStep.SAME_REQUEST, request(consent, 5L))
            dialogs.onKioskPaused()
            assertEquals(HrPromptStep.SAME_REQUEST, request(consent, 10L))
        }

        @Test
        fun `a key only tells requests apart where the dialog shows it`() {
            val variant = HrPairingPromptSpec.VARIANT_CONSENT
            assertEquals(HrPairingRequest.of(variant, null), HrPairingRequest.of(variant, 0))
            assertFalse(passkey == HrPairingRequest.of(HrPairingPromptSpec.VARIANT_PASSKEY_CONFIRMATION, 654321))
        }

        @Test
        fun `one pairing gets a bounded number of dialogs`() {
            var at = 0L
            val steps = (1..5).map {
                val step = request(consent, at)
                dialogs.onKioskPaused()
                answerDialog()
                at += 1_000L
                step
            }
            assertEquals(
                listOf(HrPromptStep.FIRST, HrPromptStep.NEXT_STEP, HrPromptStep.NEXT_STEP, HrPromptStep.STEP_LIMIT, HrPromptStep.STEP_LIMIT),
                steps
            )
        }

        @Test
        fun `after refused pairings a sequence stops prompting, and second steps don't use up attempts`() {
            // A refused pairing starts over with new dialogs; the count is of pairings.
            assertEquals(HrPromptStep.FIRST, HrPairingDialogs().next(consent, pairingsPrompted = 1))
            assertEquals(HrPromptStep.ATTEMPT_LIMIT, HrPairingDialogs().next(consent, pairingsPrompted = 2))
            // The second allowed pairing still gets its second step.
            assertEquals(HrPromptStep.FIRST, request(consent, 0L, pairingsPrompted = 1))
            assertEquals(HrPromptStep.NEXT_STEP, request(passkey, 1_000L, pairingsPrompted = 2))
        }

        @Test
        fun `the weight coming on between the steps stops the pairing`() {
            request(consent, 0L)
            dialogs.onKioskPaused()
            answerDialog()
            assertEquals(
                HrPairingStop.WEIGHT_ON,
                HrPairingPolicy.stop(false, dialogs.stepAgeMs(1_000L), 45_000L, dialogs.pairingAgeMs(1_000L))
            )
        }

        @Test
        fun `fresh time per step, within an overall limit`() {
            assertEquals(35_000L, HrPairingPolicy.stepTimeoutMs(0L))
            assertEquals(35_000L, HrPairingPolicy.stepTimeoutMs(40_000L))
            assertEquals(15_000L, HrPairingPolicy.stepTimeoutMs(60_000L))
            assertEquals(0L, HrPairingPolicy.stepTimeoutMs(90_000L))
            request(consent, 0L)
            request(passkey, 40_000L)
            assertEquals(HrPairingStop.NONE, HrPairingPolicy.stop(true, dialogs.stepAgeMs(74_999L), 45_000L, dialogs.pairingAgeMs(74_999L)))
            assertEquals(HrPairingStop.OVERDUE, HrPairingPolicy.stop(true, dialogs.stepAgeMs(75_000L), 45_000L, dialogs.pairingAgeMs(75_000L)))
        }
    }

    @Nested
    inner class Disconnect {
        @Test
        fun `only a connect or connection the tap ended turns its lifter off`() {
            assertEquals("sam", HrDisconnectPolicy.turnedOffFor(true, "sam", false, "alex"))
            assertEquals("alex", HrDisconnectPolicy.turnedOffFor(false, null, true, "alex"))
            // Idle, or only listing sensors: nobody, whoever was last.
            assertNull(HrDisconnectPolicy.turnedOffFor(false, null, false, "alex"))
        }
    }

    @Nested
    inner class StripText {
        @Test
        fun `a watch that was not found asks for sharing to be started on it`() {
            assertEquals(
                "Pixel Watch 3 not found · start sharing on the watch, then tap here",
                HrStripText.notFound("Pixel Watch 3")
            )
            assertTrue(HrStripText.notFound("Galaxy WATCH6").contains("start sharing on the watch"))
        }

        @Test
        fun `another sensor gets the general wording`() {
            assertEquals("Polar H10 not found · check it’s on, then tap here", HrStripText.notFound("Polar H10"))
        }
    }
}
