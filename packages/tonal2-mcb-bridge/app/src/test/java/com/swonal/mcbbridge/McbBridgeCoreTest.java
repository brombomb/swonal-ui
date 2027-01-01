package com.swonal.mcbbridge;

import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McbBridgeCoreTest {
    private FakeTransport transport;
    private FakeClock clock;
    private RecordingEvents events;
    private McbBridgeCore core;

    @BeforeEach
    void setUp() {
        transport = new FakeTransport();
        clock = new FakeClock(10_000L);
        events = new RecordingEvents();
        core = new McbBridgeCore(transport, clock, events, BridgeLogger.NOOP);
        // Seed verified Tonal 2 MCB announcement + one fresh racked telemetry sample
        sendDeviceInfo("500-0131", "003", "2.2.0.0");
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
    }

    @Test
    void healthJsonAdvertisesTonal2LimitsAndCapabilities() throws Exception {
        JSONObject health = new JSONObject(core.buildHealthJson());
        assertEquals("ok", health.getString("status"));
        assertEquals("tonal2", health.getString("machine_model"));
        assertEquals("announcement", health.getString("machine_model_source"));
        assertEquals("announcement", health.getString("firmware_verified_by"));
        assertEquals("2.2.0.0", health.getString("firmware_version"));
        assertEquals("500-0131_rev003", health.getString("board"));
        assertTrue(health.isNull("firmware_problem"));
        assertEquals(5.0, health.getDouble("minimum_resistance_lb"), 0.001);
        assertEquals(125.0, health.getDouble("maximum_resistance_lb"), 0.001);
        assertEquals(125.0, health.getDouble("model_max_per_cable_lb"), 0.001);
        assertTrue(health.getBoolean("weight_is_per_cable"));
        assertTrue(health.getBoolean("composite_modes"));
        assertTrue(health.getBoolean("load_acks"));
        assertTrue(health.getBoolean("mcb_bound"));
    }

    @Test
    void firmwareVerificationGatesEngageAndWeightUntilVerified0x1022() throws Exception {
        McbBridgeCore fresh = new McbBridgeCore(transport, clock, events, BridgeLogger.NOOP);
        sendMotorSampleTo(fresh, true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);

        // Before 0x1022 arrives: honest unverified status, no guessed board/firmware, commands refused
        JSONObject before = new JSONObject(fresh.buildHealthJson());
        assertEquals("none", before.getString("firmware_verified_by"));
        assertEquals("bridge", before.getString("machine_model_source"));
        assertTrue(before.isNull("board"));
        assertTrue(before.isNull("firmware_version"));
        assertFalse(before.isNull("firmware_problem"));
        assertFalse(fresh.isFirmwareVerified());

        assertNotNull(fresh.enableWeight());
        McbBridgeCore.CommandResult weightBefore = fresh.setTargetWeight(25.0, "standard", 0, true);
        assertFalse(weightBefore.isOk());
        assertNull(weightBefore.code, "Unverified firmware refusal must be uncoded so kiosk does not retry");

        // Non-MCB peripheral 0x1022 must be ignored
        fresh.handleMcbMessage("{\"msgtype\":4130,\"body\":{\"part_number\":\"500-0010\",\"hardware_revision\":\"001\",\"firmware_version\":\"2.2.0.0\"}}");
        assertFalse(fresh.isFirmwareVerified());

        // Unknown Tonal 2 MCB firmware stays unverified and refuses commands
        fresh.handleMcbMessage("{\"msgtype\":4130,\"body\":{\"part_number\":\"500-0131\",\"hardware_revision\":\"003\",\"firmware_version\":\"9.9.9.9\"}}");
        assertFalse(fresh.isFirmwareVerified());
        JSONObject unknown = new JSONObject(fresh.buildHealthJson());
        assertEquals("none", unknown.getString("firmware_verified_by"));
        assertEquals("9.9.9.9", unknown.getString("firmware_version"));
        assertEquals("500-0131_rev003", unknown.getString("board"));
        assertFalse(unknown.isNull("firmware_problem"));
        assertNotNull(fresh.enableWeight());
        assertFalse(fresh.setTargetWeight(25.0, "standard", 0, true).isOk());

        // WEIGHT OFF must ALWAYS succeed even while firmware is unverified
        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSampleTo(fresh, true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        assertTrue(fresh.disableWeightConfirmed("EMERGENCY_UNVERIFIED"));
        clock.onSleep = null;

        // Verified firmware (2.3.2.0) unlocks setTargetWeight & enableWeight
        fresh.handleMcbMessage("{\"msgtype\":4130,\"body\":{\"part_number\":\"500-0131\",\"hardware_revision\":\"003\",\"firmware_version\":\"2.3.2.0\"}}");
        assertTrue(fresh.isFirmwareVerified());
        assertTrue(fresh.setTargetWeight(25.0, "standard", 0, true).isOk());
        assertNull(fresh.enableWeight());
    }

    @Test
    void setTargetWeightEnforcesBoundsAndClampsModeExtraLoad() throws Exception {
        assertFalse(core.setTargetWeight(4.9, "standard", 0, true).isOk());
        assertFalse(core.setTargetWeight(125.1, "standard", 0, true).isOk());
        assertFalse(core.setTargetWeight(Double.NaN, "standard", 0, true).isOk());
        assertFalse(core.setTargetWeight(Double.POSITIVE_INFINITY, "standard", 0, true).isOk());
        assertTrue(transport.sent.isEmpty());

        // Composite chains+spotter near max per-cable load clamps extra load at 125.0 lb
        assertTrue(core.setTargetWeight(120.0, "chains+spotter", 20, true).isOk());
        assertEquals(1, transport.sent.size());
        JSONObject msg = new JSONObject(transport.sent.get(0));
        assertEquals(McbBridgeCore.MSG_MASS_PROFILE_SET, msg.getInt("msgtype"));
        JSONObject body = msg.getJSONObject("body");
        assertEquals(120.0, body.getDouble("base_weight_lbs"), 0.001);
        assertEquals(5.0, body.getDouble("rom_weight_lbs"), 0.001);
        assertEquals(0, body.getInt("rom_weight_mode"));
        assertEquals(2, body.getInt("spotter_mode"));
        assertEquals(10, body.getInt("control_mode"));

        // Smart Flex + Burnout sets rom_weight_mode=4 and spotter_mode=1
        assertTrue(core.setTargetWeight(40.0, "smart_flex+burnout", 25, true).isOk());
        JSONObject sfBody = new JSONObject(transport.sent.get(1)).getJSONObject("body");
        assertEquals(40.0, sfBody.getDouble("base_weight_lbs"), 0.001);
        assertEquals(10.0, sfBody.getDouble("rom_weight_lbs"), 0.001);
        assertEquals(4, sfBody.getInt("rom_weight_mode"));
        assertEquals(1, sfBody.getInt("spotter_mode"));

        // Eccentric sets ecc_weight_lbs and clamps at 125.0
        assertTrue(core.setTargetWeight(122.0, "eccentric", 50, true).isOk());
        JSONObject eccBody = new JSONObject(transport.sent.get(2)).getJSONObject("body");
        assertEquals(3, eccBody.getInt("ecc_weight_lbs"));
    }

    @Test
    void rejectsUnknownAccessoriesAndUnsupportedProfiles() {
        // Unsupported profile modes rejected with no code and no transport writes
        for (String badProfile : List.of("turbo", "standard+spotter", "chains+eccentric", "spotter+burnout", "drop_set")) {
            McbBridgeCore.CommandResult res = core.setTargetWeight(25.0, badProfile, 10, true);
            assertFalse(res.isOk(), "Expected profile rejected: " + badProfile);
            assertNull(res.code);
        }
        assertTrue(transport.sent.isEmpty());

        // All 12 valid profiles accepted
        for (String goodProfile : McbBridgeCore.VALID_PROFILES) {
            assertTrue(core.setTargetWeight(25.0, goodProfile, 10, true).isOk(), "Expected profile accepted: " + goodProfile);
        }

        // Unsupported accessories rejected in setAccessory and setExpectedAccessory
        for (String badAcc : List.of("BENCH", "FOO", "", "   ")) {
            McbBridgeCore.CommandResult accRes = core.setAccessory(badAcc, true);
            assertFalse(accRes.isOk(), "Expected accessory rejected: " + badAcc);
            assertNull(accRes.code);
            McbBridgeCore.CommandResult expRes = core.setExpectedAccessory(badAcc);
            assertFalse(expRes.isOk(), "Expected expectedAccessory rejected: " + badAcc);
        }
        assertEquals("HANDLES", core.activeAccessory);
        assertNull(core.expectedAccessory);

        // All 5 valid accessories accepted (case-insensitive) and null clears expectedAccessory
        for (String goodAcc : McbBridgeCore.VALID_ACCESSORIES) {
            assertTrue(core.setAccessory(goodAcc.toLowerCase(), true).isOk());
            assertEquals(goodAcc, core.activeAccessory);
            assertTrue(core.setExpectedAccessory(goodAcc.toLowerCase()).isOk());
            assertEquals(goodAcc, core.expectedAccessory);
        }
        assertTrue(core.setExpectedAccessory(null).isOk());
        assertNull(core.expectedAccessory);
    }

    @Test
    void setTargetWeightAndAccessoryReturnCodedRefusalsWhileEngagedOrStale() {
        // Engaged state -> coded ENGAGED refusal
        engageAuthorized(25.0, 10.0, 10.0);
        McbBridgeCore.CommandResult wEng = core.setTargetWeight(30.0, "standard", 0, true);
        assertFalse(wEng.isOk());
        assertEquals(McbBridgeCore.CODE_ENGAGED, wEng.code);

        McbBridgeCore.CommandResult wEngNoFlag = core.setTargetWeight(30.0, "standard", 0, false);
        assertFalse(wEngNoFlag.isOk());
        assertEquals(McbBridgeCore.CODE_ENGAGED, wEngNoFlag.code);

        McbBridgeCore.CommandResult aEng = core.setAccessory("BAR", true);
        assertFalse(aEng.isOk());
        assertEquals(McbBridgeCore.CODE_ENGAGED, aEng.code);

        assertEquals(5.0, core.targetWeightLb, 0.001);
        assertEquals("HANDLES", core.activeAccessory);

        // Stale telemetry state -> coded LINK_LOST refusal
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1);
        clock.advance(McbBridgeCore.TELEMETRY_STALE_MS + 10);
        assertFalse(core.isTelemetryFresh());

        McbBridgeCore.CommandResult wStale = core.setTargetWeight(30.0, "standard", 0, true);
        assertFalse(wStale.isOk());
        assertEquals(McbBridgeCore.CODE_LINK_LOST, wStale.code);

        McbBridgeCore.CommandResult aStale = core.setAccessory("BAR", true);
        assertFalse(aStale.isOk());
        assertEquals(McbBridgeCore.CODE_LINK_LOST, aStale.code);
    }

    @Test
    void setTargetWeightRollsBackWhenTransportRejectsProfile() {
        transport.acceptSends.set(false);
        assertFalse(core.setTargetWeight(50.0, "chains", 20, true).isOk());
        assertEquals(5.0, core.targetWeightLb, 0.001);
        assertEquals("standard", core.profileMode);
        assertEquals(0, core.modifierPct);
    }

    @Test
    void disableWeightRequiresThreeFreshPostCommandRackedFrames() {
        for (int i = 0; i < 5; i++) {
            sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        }
        engageAuthorized(30.0, 5.0, 5.0);
        assertTrue(core.weightEnabled);

        // Only deliver 2 racked frames after RACK is sent -> must fail confirmation and enter FAULT
        AtomicInteger delivered = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (delivered.getAndIncrement() < 2) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(200L);
        };

        assertFalse(core.disableWeightConfirmed("WS_DISABLE"));
        assertEquals("FAULT", core.motorState);
        assertTrue(core.weightEnabled, "Must remain weightEnabled=true when disengage is unconfirmed");

        // A single spurious racked frame while in FAULT must NOT clear FAULT or weightEnabled
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        assertEquals("FAULT", core.motorState);
        assertTrue(core.weightEnabled);
        assertNotNull(core.enableWeight(), "Must refuse engaging while in FAULT");

        // clearFault() receiving 3 consecutive fresh racked frames clears FAULT and weightEnabled
        AtomicInteger clearFrames = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (clearFrames.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };

        assertTrue(core.clearFault());
        assertEquals("IDLE_WEIGHT_OFF", core.motorState);
        assertFalse(core.weightEnabled);
    }

    @Test
    void disableWeightStaysFaultWithWeightEnabledOnTransportFailure() {
        engageAuthorized(35.0, 5.0, 5.0);
        transport.acceptSends.set(false);

        assertFalse(core.disableWeightConfirmed("EMERGENCY"));
        assertEquals("FAULT", core.motorState);
        assertTrue(core.weightEnabled);
    }

    @Test
    void faultRetryLoopRetriesEveryTwoSecondsAndReconnectSchedulesDisengage() {
        engageAuthorized(35.0, 5.0, 5.0);
        core.motorState = "FAULT";

        // First tick in FAULT while board still reports engaged schedules FAULT_RETRY
        core.runSafetyWatchdogTick();
        assertEquals(List.of("FAULT_RETRY"), events.scheduledDisengageReasons);

        // Execute retry that fails to confirm (board stays engaged)
        clock.onSleep = () -> clock.advance(300L);
        core.executeAsyncSafetyDisengage("FAULT_RETRY", "retry1");
        clock.onSleep = null;
        assertEquals("FAULT", core.motorState);
        assertTrue(core.weightEnabled);

        // Refresh telemetry before 2 s retry interval elapses -> must NOT spam retries
        events.scheduledDisengageReasons.clear();
        sendMotorSample(false, 35.0, 35.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        // Advance past FAULT_RETRY_INTERVAL_MS with fresh engaged telemetry -> retries again
        clock.advance(McbBridgeCore.FAULT_RETRY_INTERVAL_MS);
        sendMotorSample(false, 35.0, 35.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertEquals(List.of("FAULT_RETRY"), events.scheduledDisengageReasons);

        // Even when FAULT_RETRY confirms 3 racked frames, motorState MUST remain FAULT until clearFault()
        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        core.executeAsyncSafetyDisengage("FAULT_RETRY", "retry2");
        assertEquals("FAULT", core.motorState);
        assertFalse(core.weightEnabled);

        // Advance past TELEMETRY_STALE_MS while still in FAULT -> MUST still retry WEIGHT OFF when bound
        events.scheduledDisengageReasons.clear();
        core.weightEnabled = true;
        clock.advance(McbBridgeCore.FAULT_RETRY_INTERVAL_MS + McbBridgeCore.TELEMETRY_STALE_MS);
        assertFalse(core.isTelemetryFresh());
        core.runSafetyWatchdogTick();
        assertEquals(List.of("FAULT_RETRY"), events.scheduledDisengageReasons);
        racks.set(0);
        core.executeAsyncSafetyDisengage("FAULT_RETRY", "staleRetry");
        assertEquals("FAULT", core.motorState);

        // Binder reconnect schedules deliberate RECONNECT_DISENGAGE and preserves FAULT
        events.scheduledDisengageReasons.clear();
        core.onTransportConnected();
        assertEquals(List.of("RECONNECT_DISENGAGE"), events.scheduledDisengageReasons);
        racks.set(0);
        core.executeAsyncSafetyDisengage("RECONNECT_DISENGAGE", "reconnect");
        assertEquals("FAULT", core.motorState);
        assertFalse(core.weightEnabled);
    }

    @Test
    void transportDisconnectEntersFaultAndEmitsSafetyEvent() {
        engageAuthorized(40.0, 5.0, 5.0);
        transport.bound.set(false);

        core.onTransportDisconnected();
        assertEquals("FAULT", core.motorState);
        assertTrue(core.weightEnabled);
        assertTrue(events.safetyReasons.contains("MCB_SERVICE_DISCONNECTED"));
    }

    @Test
    void watchdogDisengagesOnClientLossAndHeartbeatTimeout() {
        engageAuthorized(30.0, 5.0, 5.0);
        core.updateHeartbeat();

        // No WS clients connected -> triggers WS_CLIENT_LOST
        events.clientCount = 0;
        core.runSafetyWatchdogTick();
        assertEquals(List.of("WS_CLIENT_LOST"), events.scheduledDisengageReasons);

        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        core.executeAsyncSafetyDisengage("WS_CLIENT_LOST", "test");
        clock.onSleep = null;

        // Re-engage with 1 client and expire heartbeat past 5000 ms while keeping board telemetry fresh
        events.scheduledDisengageReasons.clear();
        events.clientCount = 1;
        engageAuthorized(30.0, 5.0, 5.0);
        core.updateHeartbeat();
        clock.advance(McbBridgeCore.HEARTBEAT_TIMEOUT_MS - 100);
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        clock.advance(200);
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertEquals(List.of("HEARTBEAT_TIMEOUT"), events.scheduledDisengageReasons);
    }

    @Test
    void inactivityCutoffDisengagesAfter45sStationaryAndResetsOnMovement() {
        events.clientCount = 1;
        engageAuthorized(30.0, 10.0, 10.0);

        // Stay stationary (tiny < 2 cm jitter) for 40 s while keeping heartbeat + telemetry fresh
        for (int i = 0; i < 40; i++) {
            clock.advance(1000L);
            core.updateHeartbeat();
            sendMotorSample(false, 30.0, 30.0, 0.0, 10.2, 10.0, 0.0, 0.0, 0);
            core.runSafetyWatchdogTick();
        }
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        // Move cable >= 2.0 cm (1.0 in = 2.54 cm) -> resets 45 s inactivity timer
        clock.advance(1000L);
        core.updateHeartbeat();
        sendMotorSample(false, 30.0, 30.0, 0.0, 11.2, 10.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        // Stay stationary for 44 s after the move -> still no cutout
        for (int i = 0; i < 44; i++) {
            clock.advance(1000L);
            core.updateHeartbeat();
            sendMotorSample(false, 30.0, 30.0, 0.0, 11.2, 10.0, 0.0, 0.0, 0);
            core.runSafetyWatchdogTick();
        }
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        // One more second reaches 45 s stationary -> triggers INACTIVITY_CUTOFF
        clock.advance(1000L);
        core.updateHeartbeat();
        sendMotorSample(false, 30.0, 30.0, 0.0, 11.2, 10.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertEquals(List.of("INACTIVITY_CUTOFF"), events.scheduledDisengageReasons);
    }

    @Test
    void uncommandedEngageGuardDetectsSpontaneousEngageAndCorrelatesLegitimateHandlePresses() {
        events.clientCount = 1;
        core.updateHeartbeat();
        assertTrue(core.setTargetWeight(30.0, "standard", 0, true).isOk());

        // 1. Spontaneous is_racked=false with NO command and NO 0x2003 -> waits 500 ms grace then disengages
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        clock.advance(McbBridgeCore.UNCOMMANDED_LATCH_GRACE_MS - 50);
        core.updateHeartbeat();
        core.runSafetyWatchdogTick();
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        clock.advance(100);
        core.updateHeartbeat();
        core.runSafetyWatchdogTick();
        assertEquals(List.of("UNCOMMANDED_HARDWARE_ENGAGE"), events.scheduledDisengageReasons);

        // Confirm disengage back to IDLE
        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        core.executeAsyncSafetyDisengage("UNCOMMANDED_HARDWARE_ENGAGE", "test");
        clock.onSleep = null;
        events.scheduledDisengageReasons.clear();

        // 2. Authorized enableWeight() survives an in-flight is_racked=true before is_racked=false
        assertNull(core.enableWeight());
        clock.advance(20);
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0); // in-flight pre-engage frame
        clock.advance(20);
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0); // board engaged
        clock.advance(600);
        core.updateHeartbeat();
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertTrue(events.scheduledDisengageReasons.isEmpty(), "In-flight racked frame after enableWeight must not false-trip");

        // Disengage cleanly
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);

        // 3. Legitimate Smart Handle press where 0x2003 arrives BEFORE 0x1024 -> adopted, no disengage
        clock.advance(McbBridgeCore.BUTTON_DEBOUNCE_MS + 50);
        sendHandleButtonPress();
        clock.advance(40);
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        clock.advance(600);
        core.updateHeartbeat();
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertTrue(events.scheduledDisengageReasons.isEmpty());
        assertEquals(1, events.handleActions.size());

        // Disengage cleanly
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);

        // 4. Legitimate Smart Handle press where 0x1024 arrives BEFORE 0x2003 (within 500 ms) -> adopted
        clock.advance(McbBridgeCore.BUTTON_DEBOUNCE_MS + 50);
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        clock.advance(50);
        sendHandleButtonPress();
        clock.advance(600);
        core.updateHeartbeat();
        sendMotorSample(false, 30.0, 30.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertTrue(events.scheduledDisengageReasons.isEmpty());
        assertEquals(2, events.handleActions.size());
    }

    @Test
    void heldSmartHandlePressDisengagesImmediatelyEvenWhen0x1024ArrivesBefore0x2003() {
        events.clientCount = 1;
        core.updateHeartbeat();
        core.offTonalStepHeld = true;

        // Firmware flips is_racked=false BEFORE 0x2003 reaches the bridge -> must disengage immediately
        sendMotorSample(false, 25.0, 25.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        assertEquals(List.of("OFF_TONAL_STEP"), events.scheduledDisengageReasons);

        // Trailing 0x2003 must NOT forward toggle_weight
        clock.advance(20);
        sendHandleButtonPress();
        assertTrue(events.handleActions.isEmpty());
    }

    @Test
    void barTiltCutoutRequiresBarAccessoryAnd250msDwell() {
        events.clientCount = 1;
        core.updateHeartbeat();

        // Handles accessory should NEVER trigger BAR tilt cutout
        engageAuthorized(40.0, 20.0, 0.0); // 50.8 cm delta
        core.runSafetyWatchdogTick();
        clock.advance(500);
        core.updateHeartbeat();
        core.runSafetyWatchdogTick();
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        // Switch to BAR while disengaged, then engage with >= 35 cm delta
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        assertTrue(core.setAccessory("BAR", true).isOk());
        engageAuthorized(40.0, 20.0, 0.0); // 50.8 cm delta
        core.updateHeartbeat();

        core.runSafetyWatchdogTick(); // starts dwell timer
        clock.advance(200);
        core.runSafetyWatchdogTick(); // 200 ms < 250 ms
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        // Drop below threshold -> resets dwell timer
        sendMotorSample(false, 40.0, 40.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        sendMotorSample(false, 40.0, 40.0, 0.0, 20.0, 0.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick(); // restarts dwell
        clock.advance(250);
        core.runSafetyWatchdogTick(); // 250 ms reached -> cutout!
        assertEquals(List.of("BAR_TILT_CUTOUT"), events.scheduledDisengageReasons);
    }

    @Test
    void smartHandleButtonRespectsHoldsWhenOffButNeverBlocksWeightOff() {
        assertTrue(core.setTargetWeight(25.0, "standard", 0, true).isOk());
        // Active hold blocks handle engage while weight is OFF
        core.stepLoadHold = true;
        sendHandleButtonPress();
        assertTrue(events.handleActions.isEmpty(), "Held button press must not forward toggle_weight");
        assertEquals(List.of("STEP_LOAD_PENDING"), events.scheduledDisengageReasons);

        // Engage legitimately, then activate hold: handle press MUST still forward toggle_weight to turn OFF
        core.stepLoadHold = false;
        clock.advance(McbBridgeCore.BUTTON_DEBOUNCE_MS + 50);
        engageAuthorized(25.0, 5.0, 5.0);
        core.stepLoadHold = true;
        sendHandleButtonPress();
        assertEquals(List.of("toggle_weight"), events.handleActions);

        // Rapid duplicate press within 400 ms is debounced
        clock.advance(100);
        sendHandleButtonPress();
        assertEquals(1, events.handleActions.size());
    }

    @Test
    void telemetryTranslationConvertsUnitsClampsArmsAndTracksProfileEcho() throws Exception {
        assertTrue(core.setTargetWeight(25.0, "standard", 0, true).isOk());

        assertNull(core.enableWeight());
        sendMotorSample(false, 27.5, 25.0, -2.5, 10.0, 5.0, 4.0, -2.0, 7);
        core.handleMcbMessage("{\"msgtype\":4131,\"body\":{\"base_weight_lbs\":25.0,\"control_mode\":10}}");
        core.handleMcbMessage("{\"msgtype\":4128,\"body\":{\"left_cart_position\":99,\"right_cart_position\":0}}");
        core.handleMcbMessage("{\"msgtype\":4129,\"body\":{\"left_position\":5,\"right_position\":1,\"left_unlocked\":true,\"right_unlocked\":false}}");
        core.handleMcbMessage("{\"msgtype\":4133,\"body\":{\"side\":0,\"position\":2}}");
        core.handleMcbMessage("{\"msgtype\":4133,\"body\":{\"side\":1,\"position\":1}}");

        JSONObject t = new JSONObject(core.buildTelemetryJson());
        assertTrue(t.getBoolean("weight_enabled"));
        assertEquals(27.5, t.getDouble("applied_resistance_lb"), 0.01);
        assertEquals(25.0, t.getDouble("motor_base_weight_lb"), 0.01);
        assertEquals(-2.5, t.getDouble("spotted_weight_lb"), 0.01);
        assertEquals(7, t.getInt("rep_count"));
        assertEquals(25.4, t.getJSONObject("left_cable").getDouble("position"), 0.05);
        assertEquals(12.7, t.getJSONObject("right_cable").getDouble("position"), 0.05);
        assertEquals(10.2, t.getJSONObject("left_cable").getDouble("velocity"), 0.1);
        assertEquals(14, t.getJSONObject("arm_positions").getJSONObject("height").getInt("left"));
        assertEquals(1, t.getJSONObject("arm_positions").getJSONObject("height").getInt("right"));
        assertTrue(t.getJSONObject("arm_positions").getJSONObject("rotation").getBoolean("left_unlocked"));
        assertEquals(2, t.getJSONObject("arm_positions").getJSONObject("angle").getInt("left"));
        assertEquals("confirmed", core.profileEchoState);
    }

    @Test
    void nativeSleepRequiresActiveAdminAndConfirmedWeightOff() throws Exception {
        assertFalse(core.isNativeSleepAvailable());
        assertFalse(new JSONObject(core.buildHealthJson()).getBoolean("supports_native_sleep"));
        assertNotNull(core.requestNativeSleep());

        AtomicBoolean adminActive = new AtomicBoolean(true);
        AtomicInteger sleepCalls = new AtomicInteger(0);
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() {
                return adminActive.get();
            }

            @Override
            public boolean sleepNow() {
                sleepCalls.incrementAndGet();
                return true;
            }
        });
        assertTrue(core.isNativeSleepAvailable());
        assertTrue(new JSONObject(core.buildHealthJson()).getBoolean("supports_native_sleep"));

        engageAuthorized(25.0, 5.0, 5.0);
        clock.onSleep = () -> clock.advance(250L);
        assertNotNull(core.requestNativeSleep());
        assertEquals(0, sleepCalls.get(), "Must never sleep when WEIGHT OFF is not confirmed");
        assertEquals("FAULT", core.motorState);
        assertTrue(core.weightEnabled);

        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        assertNull(core.requestNativeSleep());
        assertEquals(1, sleepCalls.get());
        assertFalse(core.weightEnabled);
    }

    @Test
    void watchdogDisengagesWhenTelemetryBecomesStaleWhileEngaged() {
        events.clientCount = 1;
        engageAuthorized(35.0, 5.0, 5.0);
        core.updateHeartbeat();

        clock.advance(McbBridgeCore.TELEMETRY_STALE_MS + 100);
        core.updateHeartbeat();
        core.runSafetyWatchdogTick();

        assertEquals(List.of("TELEMETRY_STALE"), events.scheduledDisengageReasons);
    }

    @Test
    void pendingEngageSurvivesInFlightRackedFramesAndTimesOutSafely() throws Exception {
        events.clientCount = 1;
        assertTrue(core.setTargetWeight(30.0, "standard", 0, true).isOk());
        assertNull(core.enableWeight());

        // Deliver two in-flight is_racked=true frames (20 ms, 40 ms) before motor reacts
        clock.advance(20);
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        clock.advance(20);
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);

        // Weight MUST still count as engaged during the in-flight window
        assertTrue(core.isEngaged());
        assertTrue(core.weightEnabled);
        assertEquals("ENGAGED", core.motorState);
        assertEquals(McbBridgeCore.CODE_ENGAGED, core.setTargetWeight(50.0, "standard", 0, true).code);
        assertEquals(McbBridgeCore.CODE_ENGAGED, core.setAccessory("BAR", true).code);
        assertEquals(30.0, core.targetWeightLb, 0.001);

        // toggleWeight() during in-flight window must send WEIGHT OFF (rack_en=1), not WEIGHT ON
        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        assertNull(core.toggleWeight());
        clock.onSleep = null;
        JSONObject lastSent = new JSONObject(transport.sent.get(transport.sent.size() - 1));
        assertEquals(McbBridgeCore.MSG_RACK, lastSent.getInt("msgtype"));
        assertEquals(1, lastSent.getJSONObject("body").getInt("rack_en"));
        assertFalse(core.isEngaged());

        // If board NEVER reports engaged after enableWeight(), watchdog triggers ENGAGE_TIMEOUT at 1.5 s
        events.scheduledDisengageReasons.clear();
        assertNull(core.enableWeight());
        for (int i = 0; i < 14; i++) {
            clock.advance(100);
            core.updateHeartbeat();
            sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            core.runSafetyWatchdogTick();
        }
        assertTrue(events.scheduledDisengageReasons.isEmpty());

        clock.advance(100);
        core.updateHeartbeat();
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();
        assertEquals(List.of("ENGAGE_TIMEOUT"), events.scheduledDisengageReasons);

        racks.set(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        core.executeAsyncSafetyDisengage("ENGAGE_TIMEOUT", "timeout");
        assertFalse(core.isEngaged());
        assertEquals("IDLE_WEIGHT_OFF", core.motorState);
    }

    @Test
    void enableWeightWaitingBehindWeightOffIsRefused() throws Exception {
        engageAuthorized(30.0, 5.0, 5.0);
        int sentBefore = transport.sent.size();

        CountDownLatch inWeightOffWait = new CountDownLatch(1);
        CountDownLatch releaseWeightOff = new CountDownLatch(1);
        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            inWeightOffWait.countDown();
            try {
                releaseWeightOff.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };

        AtomicBoolean offOk = new AtomicBoolean(false);
        Thread offThread = new Thread(() -> offOk.set(core.disableWeightConfirmed("CUTOFF")));
        offThread.start();
        assertTrue(inWeightOffWait.await(3, TimeUnit.SECONDS));

        // Start enableWeight() while WEIGHT OFF holds cmdLock
        AtomicReference<String> enableErr = new AtomicReference<>();
        Thread onThread = new Thread(() -> enableErr.set(core.enableWeight()));
        onThread.start();
        // Give onThread a brief moment to capture weightOffEpoch and block on cmdLock
        Thread.sleep(40);
        releaseWeightOff.countDown();

        offThread.join(3000);
        onThread.join(3000);
        assertTrue(offOk.get());
        assertNotNull(enableErr.get(), "enableWeight waiting behind WEIGHT OFF must be refused");
        assertFalse(core.isEngaged());
        // Only the RACK(rack_en=1) from WEIGHT OFF should have been transmitted — never a trailing WEIGHT ON
        assertEquals(sentBefore + 1, transport.sent.size());
        JSONObject onlyCmd = new JSONObject(transport.sent.get(transport.sent.size() - 1));
        assertEquals(1, onlyCmd.getJSONObject("body").getInt("rack_en"));
    }

    @Test
    void onScreenWeightOnSucceedsDuringStepLoadAndAccessoryHolds() {
        events.clientCount = 1;
        core.stepLoadHold = true;
        core.expectedAccessory = "BAR"; // active is HANDLES -> button hold active

        // On-screen WEIGHT ON must succeed and NOT be disengaged even if a racked frame arrives first
        assertNull(core.enableWeight());
        clock.advance(20);
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        clock.advance(40);
        sendMotorSample(false, 25.0, 25.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        clock.advance(600);
        core.updateHeartbeat();
        sendMotorSample(false, 25.0, 25.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        core.runSafetyWatchdogTick();

        assertTrue(events.scheduledDisengageReasons.isEmpty(), "Screen WEIGHT ON must not trip button-only holds");
        assertEquals("ENGAGED", core.motorState);
        assertTrue(core.weightEnabled);

        // offTonalStepHeld still blocks on-screen WEIGHT ON
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        core.offTonalStepHeld = true;
        assertNotNull(core.enableWeight());
    }

    @Test
    void acceptedEngageMarksPendingEngageUntilFreshSampleResolves() throws Exception {
        assertTrue(core.setTargetWeight(30.0, "standard", 0, true).isOk());
        assertNull(core.enableWeight());

        assertTrue(core.isEngaged());
        assertTrue(core.weightEnabled);
        assertEquals(McbBridgeCore.CODE_ENGAGED, core.setTargetWeight(40.0, "standard", 0, false).code);
        assertEquals(McbBridgeCore.CODE_ENGAGED, core.setAccessory("BAR", false).code);

        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        assertNull(core.toggleWeight());
        JSONObject lastSent = new JSONObject(transport.sent.get(transport.sent.size() - 1));
        assertEquals(McbBridgeCore.MSG_RACK, lastSent.getInt("msgtype"));
        assertEquals(1, lastSent.getJSONObject("body").getInt("rack_en"));
        assertFalse(core.isEngaged());
    }

    @Test
    void setAccessoryRefusedUnconditionallyWhenStaleUnboundOrFault() {
        // Stale telemetry -> coded LINK_LOST even when requireDisengaged=false
        clock.advance(McbBridgeCore.TELEMETRY_STALE_MS + 50);
        McbBridgeCore.CommandResult staleRes = core.setAccessory("BAR", false);
        assertFalse(staleRes.isOk());
        assertEquals(McbBridgeCore.CODE_LINK_LOST, staleRes.code);
        assertEquals("HANDLES", core.activeAccessory);

        // Fresh telemetry + FAULT -> refused even when requireDisengaged=false
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        core.motorState = "FAULT";
        assertFalse(core.setAccessory("BAR", false).isOk());
        assertEquals("HANDLES", core.activeAccessory);

        // Fresh telemetry + IDLE + unbound -> coded LINK_LOST
        core.motorState = "IDLE_WEIGHT_OFF";
        transport.bound.set(false);
        McbBridgeCore.CommandResult unboundRes = core.setAccessory("BAR", false);
        assertFalse(unboundRes.isOk());
        assertEquals(McbBridgeCore.CODE_LINK_LOST, unboundRes.code);
        assertEquals("HANDLES", core.activeAccessory);
    }

    @Test
    void missingOrNonBooleanIsRackedNeverAdvancesFreshnessOrConfirmsWeightOff() {
        engageAuthorized(25.0, 5.0, 5.0);
        clock.onSleep = () -> {
            core.handleMcbMessage("{\"msgtype\":4132,\"body\":{}}");
            core.handleMcbMessage("{\"msgtype\":4132,\"body\":{\"is_racked\":\"true\"}}");
            clock.advance(300L);
        };

        assertFalse(core.disableWeightConfirmed("WS_DISABLE"));
        assertEquals("FAULT", core.motorState);
        assertTrue(core.weightEnabled);
        clock.advance(10L);
        assertFalse(core.isTelemetryFresh(), "Malformed frames must not refresh telemetry timestamp");
    }

    @Test
    void beginShutdownPreventsSubsequentEngageAndMutation() {
        engageAuthorized(25.0, 5.0, 5.0);
        assertTrue(core.beginShutdown());
        assertNotNull(core.enableWeight());
        assertFalse(core.setTargetWeight(20.0, "standard", 0, false).isOk());
        assertFalse(core.setAccessory("BAR", false).isOk());
    }

    @Test
    void smartHandlePressBeforeProfileSyncIsDisengagedUntilProfileSynced() throws Exception {
        events.clientCount = 1;
        core.updateHeartbeat();
        assertFalse(core.profileSyncedToBoard);

        // 1. Handle press right after startup (before any MASS_PROFILE_SET) must be disengaged
        sendHandleButtonPress();
        assertTrue(events.handleActions.isEmpty(), "Unsynced handle press must not forward toggle_weight");
        assertEquals(List.of("PROFILE_NOT_SYNCED"), events.scheduledDisengageReasons);

        // Reset async guard
        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        core.executeAsyncSafetyDisengage("PROFILE_NOT_SYNCED", "unsynced");
        clock.onSleep = null;
        events.scheduledDisengageReasons.clear();

        // 2. Even if 0x1024 is_racked=false arrives BEFORE 0x2003 while unsynced -> immediate PROFILE_NOT_SYNCED
        sendMotorSample(false, 25.0, 25.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        assertEquals(List.of("PROFILE_NOT_SYNCED"), events.scheduledDisengageReasons);
        racks.set(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        core.executeAsyncSafetyDisengage("PROFILE_NOT_SYNCED", "unsynced2");
        clock.onSleep = null;
        events.scheduledDisengageReasons.clear();

        // 3. Bring-up RECONNECT_DISENGAGE writes safe minimum 5 lb profile and marks profileSyncedToBoard=true
        core.onTransportConnected();
        assertFalse(core.profileSyncedToBoard);
        racks.set(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        core.executeAsyncSafetyDisengage("RECONNECT_DISENGAGE", "bringup");
        clock.onSleep = null;
        assertTrue(core.profileSyncedToBoard);
        JSONObject lastMsg = new JSONObject(transport.sent.get(transport.sent.size() - 1));
        assertEquals(McbBridgeCore.MSG_MASS_PROFILE_SET, lastMsg.getInt("msgtype"));
        assertEquals(5.0, lastMsg.getJSONObject("body").getDouble("base_weight_lbs"), 0.001);

        // 4. Now Smart Handle press is accepted normally
        events.scheduledDisengageReasons.clear();
        clock.advance(McbBridgeCore.BUTTON_DEBOUNCE_MS + 50);
        sendHandleButtonPress();
        clock.advance(30);
        sendMotorSample(false, 5.0, 5.0, 0.0, 5.0, 5.0, 0.0, 0.0, 0);
        assertTrue(events.scheduledDisengageReasons.isEmpty());
        assertEquals(List.of("toggle_weight"), events.handleActions);
    }

    @Test
    void maintenanceLockDisengagesBlocksEngagesPersistsAndLapsesAfter15Min() {
        events.clientCount = 1;
        FakeMaintenanceStore store = new FakeMaintenanceStore("boot-1");
        core.setMaintenanceLockStore(store);

        // Acquire while engaged with unconfirmed WEIGHT OFF -> stays locked, returns ok=false
        engageAuthorized(30.0, 5.0, 5.0);
        clock.onSleep = () -> clock.advance(300L);
        McbBridgeCore.MaintenanceLockResult unconfirmed = core.setMaintenanceLock(true);
        assertFalse(unconfirmed.ok);
        assertTrue(unconfirmed.maintenanceLocked);
        assertTrue(core.isMaintenanceLocked());
        assertNotNull(core.enableWeight());

        // Acquire with 3 confirmed racked frames -> ok=true, persisted=true, blocks both screen & handle engage
        AtomicInteger racks = new AtomicInteger(0);
        clock.onSleep = () -> {
            if (racks.getAndIncrement() < 3) {
                sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
            }
            clock.advance(20L);
        };
        assertTrue(core.clearFault());
        racks.set(0);
        McbBridgeCore.MaintenanceLockResult acquired = core.setMaintenanceLock(true);
        assertTrue(acquired.ok);
        assertTrue(acquired.maintenanceLocked);
        assertTrue(acquired.persisted);
        assertNotNull(core.enableWeight());

        // Smart Handle press while maintenance locked must disengage with MAINTENANCE_LOCK
        events.scheduledDisengageReasons.clear();
        clock.advance(McbBridgeCore.BUTTON_DEBOUNCE_MS + 50);
        sendHandleButtonPress();
        assertTrue(events.handleActions.isEmpty());
        assertEquals(List.of("MAINTENANCE_LOCK"), events.scheduledDisengageReasons);

        // WEIGHT OFF must still work while maintenance locked
        racks.set(0);
        assertTrue(core.disableWeightConfirmed("EMERGENCY_WHILE_LOCKED"));

        // Simulated bridge restart on same boot restores lock
        McbBridgeCore restartedSameBoot = new McbBridgeCore(transport, clock, events, BridgeLogger.NOOP);
        restartedSameBoot.setMaintenanceLockStore(store);
        restartedSameBoot.restoreMaintenanceLock();
        assertTrue(restartedSameBoot.isMaintenanceLocked());

        // Simulated reboot (different boot_id) clears kept lock
        FakeMaintenanceStore rebootedStore = new FakeMaintenanceStore("boot-2");
        rebootedStore.saved = store.saved;
        McbBridgeCore afterReboot = new McbBridgeCore(transport, clock, events, BridgeLogger.NOOP);
        afterReboot.setMaintenanceLockStore(rebootedStore);
        afterReboot.restoreMaintenanceLock();
        assertFalse(afterReboot.isMaintenanceLocked());

        // Unreadable lock file fails safe into locked state
        FakeMaintenanceStore corruptStore = new FakeMaintenanceStore("boot-1");
        corruptStore.throwOnLoad = true;
        McbBridgeCore corrupt = new McbBridgeCore(transport, clock, events, BridgeLogger.NOOP);
        corrupt.setMaintenanceLockStore(corruptStore);
        corrupt.restoreMaintenanceLock();
        assertTrue(corrupt.isMaintenanceLocked());

        // Keep period lapses after 15 minutes without explicit release
        clock.advance(McbBridgeCore.MAINTENANCE_LOCK_KEEP_MS + 1000L);
        assertFalse(core.isMaintenanceLocked());

        // Persistence failure on acquire keeps lock held but returns ok=false (503)
        store.failSave = true;
        racks.set(0);
        McbBridgeCore.MaintenanceLockResult saveFailed = core.setMaintenanceLock(true);
        assertFalse(saveFailed.ok);
        assertTrue(saveFailed.maintenanceLocked);
        assertFalse(saveFailed.persisted);
        store.failSave = false;

        // Explicit release unlocks and clears store
        McbBridgeCore.MaintenanceLockResult released = core.setMaintenanceLock(false);
        assertTrue(released.ok);
        assertFalse(released.maintenanceLocked);
        assertFalse(core.isMaintenanceLocked());
        assertNull(store.saved);
    }

    @Test
    void bootReceiverSlotMatchingOnlyStartsOnExactConfiguredSlot() {
        assertTrue(BootReceiver.shouldStartForSlot("_a", "_a"));
        assertTrue(BootReceiver.shouldStartForSlot("_b", "_b"));
        assertFalse(BootReceiver.shouldStartForSlot("_b", "_a"));
        assertFalse(BootReceiver.shouldStartForSlot("_a", "_b"));
        assertFalse(BootReceiver.shouldStartForSlot("", "_a"));
        assertFalse(BootReceiver.shouldStartForSlot(null, "_a"));
        assertFalse(BootReceiver.shouldStartForSlot("_a", "_c"));
    }

    private void engageAuthorized(double appliedLb, double posLIn, double posRIn) {
        assertNull(core.enableWeight());
        sendMotorSample(false, appliedLb, appliedLb, 0.0, posLIn, posRIn, 0.0, 0.0, 0);
    }

    private void sendDeviceInfo(String partNumber, String rev, String fwVersion) {
        String json = "{"
                + "\"msgtype\":" + McbBridgeCore.MSG_DEVICE_INFO + ","
                + "\"body\":{"
                + "\"part_number\":\"" + partNumber + "\","
                + "\"hardware_revision\":\"" + rev + "\","
                + "\"firmware_version\":\"" + fwVersion + "\""
                + "}}";
        core.handleMcbMessage(json);
    }

    private void sendMotorSample(
            boolean isRacked,
            double totalApplied,
            double baseApplied,
            double spotted,
            double posLIn,
            double posRIn,
            double velLIps,
            double velRIps,
            int reps
    ) {
        sendMotorSampleTo(core, isRacked, totalApplied, baseApplied, spotted, posLIn, posRIn, velLIps, velRIps, reps);
    }

    private static void sendMotorSampleTo(
            McbBridgeCore target,
            boolean isRacked,
            double totalApplied,
            double baseApplied,
            double spotted,
            double posLIn,
            double posRIn,
            double velLIps,
            double velRIps,
            int reps
    ) {
        String json = "{"
                + "\"msgtype\":" + McbBridgeCore.MSG_MOTOR_SAMPLE + ","
                + "\"body\":{"
                + "\"is_racked\":" + isRacked + ","
                + "\"total_weight_applied_lbs\":" + totalApplied + ","
                + "\"base_weight_applied_lbs\":" + baseApplied + ","
                + "\"spotted_weight_applied_lbs\":" + spotted + ","
                + "\"position_cable_left_in\":" + posLIn + ","
                + "\"position_cable_right_in\":" + posRIn + ","
                + "\"speed_cable_left_ips\":" + velLIps + ","
                + "\"speed_cable_right_ips\":" + velRIps + ","
                + "\"rep_count\":" + reps
                + "}}";
        target.handleMcbMessage(json);
    }

    private void sendHandleButtonPress() {
        core.handleMcbMessage("{\"msgtype\":" + McbBridgeCore.MSG_BLE_BUTTON_V2 + ",\"body\":{\"button_event\":1}}");
    }

    private static class FakeTransport implements McbBridgeCore.Transport {
        final AtomicBoolean bound = new AtomicBoolean(true);
        final AtomicBoolean acceptSends = new AtomicBoolean(true);
        final List<String> sent = new CopyOnWriteArrayList<>();

        @Override
        public boolean isBound() {
            return bound.get();
        }

        @Override
        public boolean sendJson(String jsonPayload) {
            if (!acceptSends.get()) return false;
            sent.add(jsonPayload);
            return true;
        }
    }

    private static class FakeClock implements McbBridgeCore.Clock {
        private final AtomicLong elapsed;
        Runnable onSleep;

        FakeClock(long initialElapsedMs) {
            this.elapsed = new AtomicLong(initialElapsedMs);
        }

        void advance(long ms) {
            elapsed.addAndGet(ms);
        }

        @Override
        public long elapsedRealtimeMs() {
            return elapsed.get();
        }

        @Override
        public long epochMillis() {
            return 1_700_000_000_000L + elapsed.get();
        }

        @Override
        public void sleepMs(long ms) {
            if (onSleep != null) {
                onSleep.run();
            } else {
                elapsed.addAndGet(ms);
            }
        }
    }

    private static class RecordingEvents implements McbBridgeCore.Events {
        volatile int clientCount = 1;
        final List<String> handleActions = new ArrayList<>();
        final List<String> safetyReasons = new ArrayList<>();
        final List<String> scheduledDisengageReasons = new ArrayList<>();

        @Override
        public void onTelemetryUpdated(boolean force) {}

        @Override
        public void onHandleEvent(String action, JSONObject body) {
            handleActions.add(action);
        }

        @Override
        public void onSafetyEvent(String reason, String source, String message) {
            safetyReasons.add(reason);
        }

        @Override
        public int activeClientCount() {
            return clientCount;
        }

        @Override
        public void scheduleAsyncSafetyDisengage(String reason, String message) {
            scheduledDisengageReasons.add(reason);
        }
    }

    private static class FakeMaintenanceStore implements McbBridgeCore.MaintenanceLockStore {
        final String bootId;
        McbBridgeCore.MaintenanceLockRecord saved;
        boolean throwOnLoad = false;
        boolean failSave = false;

        FakeMaintenanceStore(String bootId) {
            this.bootId = bootId;
        }

        @Override
        public McbBridgeCore.MaintenanceLockRecord load() throws Exception {
            if (throwOnLoad) throw new java.io.IOException("corrupt lock file");
            return saved;
        }

        @Override
        public boolean save(McbBridgeCore.MaintenanceLockRecord record) {
            if (failSave) return false;
            saved = record;
            return true;
        }

        @Override
        public boolean clear() {
            saved = null;
            return true;
        }

        @Override
        public String currentBootId() {
            return bootId;
        }
    }

    @Test
    void bleButtonWhileScreenOffWakesAndRefusesEngage() {
        AtomicBoolean interactive = new AtomicBoolean(false);
        List<String> wakeReasons = new ArrayList<>();
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() { return true; }
            @Override
            public boolean sleepNow() { return true; }
            @Override
            public boolean isScreenInteractive() { return interactive.get(); }
            @Override
            public boolean wakeScreen(String reason) {
                wakeReasons.add(reason);
                return true;
            }
        });

        clock.advance(2_000L);
        core.handleMcbMessage("{\"msgtype\":8195,\"body\":{\"button_event\":1}}");

        assertEquals(List.of("HANDLE_BUTTON"), wakeReasons);
        assertEquals(List.of("SCREEN_OFF_WAKE"), events.scheduledDisengageReasons);
        assertTrue(events.handleActions.isEmpty(), "Smart Handle press while screen is off must not emit engage toggle");
        assertFalse(core.weightEnabled);
    }

    @Test
    void uncommandedEngageWhileScreenOffWakesAndDisengages() {
        AtomicBoolean interactive = new AtomicBoolean(false);
        List<String> wakeReasons = new ArrayList<>();
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() { return true; }
            @Override
            public boolean sleepNow() { return true; }
            @Override
            public boolean isScreenInteractive() { return interactive.get(); }
            @Override
            public boolean wakeScreen(String reason) {
                wakeReasons.add(reason);
                return true;
            }
        });

        clock.advance(2_000L);
        sendMotorSample(false, 25.0, 25.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);

        assertEquals(List.of("ENGAGED_WHILE_ASLEEP"), wakeReasons);
        assertEquals(List.of("SCREEN_OFF"), events.scheduledDisengageReasons);
    }

    @Test
    void enableWeightRefusedWhileScreenOff() {
        AtomicBoolean interactive = new AtomicBoolean(false);
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() { return true; }
            @Override
            public boolean sleepNow() { return true; }
            @Override
            public boolean isScreenInteractive() { return interactive.get(); }
        });

        String err = core.enableWeight();
        assertNotNull(err);
        assertTrue(err.toLowerCase(java.util.Locale.US).contains("display is off"));
        assertTrue(
                transport.sent.stream().noneMatch(s -> s.contains("\"rack_en\":0")),
                "Must never send RACK(0) while display is off"
        );
    }

    @Test
    void bleButtonWeightOffStillAllowedWhileScreenOff() {
        AtomicBoolean interactive = new AtomicBoolean(true);
        List<String> wakeReasons = new ArrayList<>();
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() { return true; }
            @Override
            public boolean sleepNow() { return true; }
            @Override
            public boolean isScreenInteractive() { return interactive.get(); }
            @Override
            public boolean wakeScreen(String reason) {
                wakeReasons.add(reason);
                return true;
            }
        });

        assertNull(core.enableWeight());
        sendMotorSample(false, 10.0, 10.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);

        // Screen turns off while weight is already engaged -> handle press must still turn WEIGHT OFF AND wake
        interactive.set(false);
        clock.advance(2_000L);
        core.handleMcbMessage("{\"msgtype\":8195,\"body\":{\"button_event\":1}}");

        assertEquals(List.of("HANDLE_WEIGHT_OFF"), wakeReasons);
        assertEquals(List.of("toggle_weight"), events.handleActions);
    }

    @Test
    void armChangeWhileScreenOffWakesButUnchangedHeartbeatDoesNot() {
        AtomicBoolean interactive = new AtomicBoolean(false);
        List<String> wakeReasons = new ArrayList<>();
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() { return true; }
            @Override
            public boolean sleepNow() { return true; }
            @Override
            public boolean isScreenInteractive() { return interactive.get(); }
            @Override
            public boolean wakeScreen(String reason) {
                wakeReasons.add(reason);
                return true;
            }
        });

        // Initial baseline frames while screen is off must not wake
        core.handleMcbMessage("{\"msgtype\":4128,\"body\":{\"left_cart_position\":3,\"right_cart_position\":3}}");
        core.handleMcbMessage("{\"msgtype\":4129,\"body\":{\"left_position\":2,\"right_position\":2,\"left_unlocked\":false,\"right_unlocked\":false}}");
        core.handleMcbMessage("{\"msgtype\":4133,\"body\":{\"side\":0,\"position\":1}}");
        // Unchanged 30s heartbeat frames must not wake
        core.handleMcbMessage("{\"msgtype\":4128,\"body\":{\"left_cart_position\":3,\"right_cart_position\":3}}");
        core.handleMcbMessage("{\"msgtype\":4129,\"body\":{\"left_position\":2,\"right_position\":2,\"left_unlocked\":false,\"right_unlocked\":false}}");
        core.handleMcbMessage("{\"msgtype\":4133,\"body\":{\"side\":0,\"position\":1}}");
        assertTrue(wakeReasons.isEmpty(), "Unchanged arm heartbeats must not wake display");

        // Height change wakes
        clock.advance(2_000L);
        core.handleMcbMessage("{\"msgtype\":4128,\"body\":{\"left_cart_position\":4,\"right_cart_position\":3}}");
        // Rotation unlock wakes
        clock.advance(2_000L);
        core.handleMcbMessage("{\"msgtype\":4129,\"body\":{\"left_position\":2,\"right_position\":2,\"left_unlocked\":true,\"right_unlocked\":false}}");
        // Angle change wakes
        clock.advance(2_000L);
        core.handleMcbMessage("{\"msgtype\":4133,\"body\":{\"side\":0,\"position\":2}}");

        assertEquals(List.of("ARM_HEIGHT_MOVED", "ARM_ROTATION_MOVED", "ARM_ANGLE_MOVED"), wakeReasons);
    }

    @Test
    void cablePullWhileScreenOffWakesButSmallJitterDoesNot() {
        AtomicBoolean interactive = new AtomicBoolean(false);
        List<String> wakeReasons = new ArrayList<>();
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() { return true; }
            @Override
            public boolean sleepNow() { return true; }
            @Override
            public boolean isScreenInteractive() { return interactive.get(); }
            @Override
            public boolean wakeScreen(String reason) {
                wakeReasons.add(reason);
                return true;
            }
        });

        // Baseline sample at 0 in
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);
        // Small jitter (~0.5 in = 1.27 cm < 5 cm) must not wake
        clock.advance(100L);
        sendMotorSample(true, 0.0, 0.0, 0.0, 0.5, 0.0, 1.0, 0.0, 0);
        assertTrue(wakeReasons.isEmpty(), "Small cable jitter must not wake display");

        // Deliberate pull (3.0 in = 7.62 cm >= 5 cm) wakes
        clock.advance(2_000L);
        sendMotorSample(true, 0.0, 0.0, 0.0, 3.0, 0.0, 2.0, 0.0, 0);
        assertEquals(List.of("CABLE_MOVED"), wakeReasons);
    }
}
