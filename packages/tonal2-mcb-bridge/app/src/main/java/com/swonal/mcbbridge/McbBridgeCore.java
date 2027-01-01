package com.swonal.mcbbridge;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java Tonal 2 MCB protocol translator and hardware safety state machine.
 *
 * <p>Enforces Swonal's hardware safety invariants independently of Android's Service/Binder runtime
 * so every invariant is deterministically unit-tested on the JVM:
 * <ul>
 *   <li>Resistance bounds: 5.0..125.0 lb per cable (Tonal 2), including mode extra load.</li>
 *   <li>Strict allowlists for attachment names and profile modes (standard + 6 composite modes).</li>
 *   <li>Honest hardware/firmware verification from {@code 0x1022} before allowing engages or loads.</li>
 *   <li>Unconditional WEIGHT OFF ({@code msgtype=4136, rack_en=1}), confirmed only after
 *       {@link #DISENGAGE_SETTLE_SAMPLES} consecutive fresh {@code 0x1024} frames with explicit
 *       boolean {@code is_racked=true} arriving after the command was transmitted.</li>
 *   <li>Never clears {@code FAULT} or reports {@code IDLE_WEIGHT_OFF} when disengage is
 *       unconfirmed or interrupted; retries WEIGHT OFF every 2 s while engaged in {@code FAULT},
 *       and always sends a deliberate WEIGHT OFF on Binder connect/reconnect.</li>
 *   <li>Monotonic-clock watchdogs: stale telemetry disengage, 5 s heartbeat timeout, WebSocket
 *       client loss disengage, 45 s stationary inactivity cutoff, BAR tilt cutout
 *       ({@code >= 35 cm} for {@code >= 250 ms}), and uncommanded-engage guard (correlated with
 *       legitimate non-held Smart Handle/Bar presses, immediately disengaging held/FAULT presses
 *       regardless of {@code 0x1024}/{@code 0x2003} arrival order).</li>
 * </ul>
 */
public class McbBridgeCore {
    // Verified from libmcb-service.so McbDevice::processDownstreamMessage
    public static final int MSG_END_SET = 18;           // 0x0012
    public static final int MSG_MASS_PROFILE_SET = 19;  // 0x0013
    public static final int MSG_CART_POSITION = 0x1020; // 4128
    public static final int MSG_COL_ROTATION = 0x1021;  // 4129
    public static final int MSG_DEVICE_INFO = 0x1022;   // 4130
    public static final int MSG_PROFILE_ECHO = 0x1023;  // 4131
    public static final int MSG_MOTOR_SAMPLE = 0x1024;  // 4132
    public static final int MSG_ARM_POSITION = 0x1025;  // 4133
    public static final int MSG_RACK = 0x1028;          // 4136
    public static final int MSG_BLE_CONN_V2 = 0x2000;   // 8192
    public static final int MSG_BLE_BUTTON_V2 = 0x2003; // 8195

    // Hardware safety limits (Tonal 2 per-cable)
    public static final double MIN_WEIGHT_LB = 5.0;
    public static final double MAX_WEIGHT_LB = 125.0;
    public static final long TELEMETRY_STALE_MS = 1500L;
    public static final long HEARTBEAT_TIMEOUT_MS = 5000L;
    public static final long INACTIVITY_CUTOFF_MS = 45_000L;
    public static final double INACTIVITY_MOVE_THRESHOLD_CM = 2.0;
    public static final double INACTIVITY_VEL_THRESHOLD_CM_S = 2.0;
    public static final double BAR_TILT_DELTA_CM = 35.0;
    public static final long BAR_TILT_DWELL_MS = 250L;
    public static final long DISENGAGE_CONFIRM_TIMEOUT_MS = 1500L;
    public static final int DISENGAGE_SETTLE_SAMPLES = 3;
    public static final long BUTTON_DEBOUNCE_MS = 400L;
    public static final long HANDLE_PRESS_CORRELATION_MS = 600L;
    public static final long ENABLE_ENGAGE_CORRELATION_MS = 1500L;
    public static final long UNCOMMANDED_LATCH_GRACE_MS = 500L;
    public static final long FAULT_RETRY_INTERVAL_MS = 2000L;
    public static final long MAINTENANCE_LOCK_KEEP_MS = 15L * 60L * 1000L;
    public static final long WAKE_DEBOUNCE_MS = 1500L;
    public static final double SLEEP_WAKE_CABLE_DELTA_CM = 5.0;
    public static final double SLEEP_WAKE_CABLE_VEL_CM_S = 15.0;

    public static final String CODE_ENGAGED = "ENGAGED";
    public static final String CODE_LINK_LOST = "LINK_LOST";

    public static final Set<String> VALID_ACCESSORIES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("HANDLES", "BAR", "ROPE", "ANKLE_STRAPS", "BODYWEIGHT"))
    );

    public static final Set<String> VALID_PROFILES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "standard",
                    "eccentric",
                    "chains",
                    "spotter",
                    "burnout",
                    "smart_flex",
                    "eccentric+spotter",
                    "eccentric+burnout",
                    "chains+spotter",
                    "chains+burnout",
                    "smart_flex+spotter",
                    "smart_flex+burnout"
            ))
    );

    public static final Set<String> VERIFIED_TONAL2_FIRMWARES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("2.2.0.0", "2.3.2.0"))
    );

    public static final class CommandResult {
        public static final CommandResult OK = new CommandResult(null, null);

        public final String code;
        public final String message;

        private CommandResult(String code, String message) {
            this.code = code;
            this.message = message;
        }

        public boolean isOk() {
            return message == null;
        }

        public static CommandResult refused(String code, String message) {
            return new CommandResult(code, message);
        }

        public static CommandResult error(String message) {
            return new CommandResult(null, message);
        }
    }

    public interface Transport {
        boolean isBound();
        boolean sendJson(String jsonPayload) throws Exception;
    }

    public interface Clock {
        /** Monotonic clock in milliseconds (immune to NTP wall-clock jumps). */
        long elapsedRealtimeMs();

        /** Wall-clock epoch milliseconds for outbound event timestamps. */
        long epochMillis();

        void sleepMs(long ms) throws InterruptedException;
    }

    public interface Events {
        void onTelemetryUpdated(boolean force);
        void onHandleEvent(String action, JSONObject body);
        void onSafetyEvent(String reason, String source, String message);
        int activeClientCount();
        void scheduleAsyncSafetyDisengage(String reason, String message);
    }

    public interface SleepController {
        boolean isNativeSleepAvailable();
        boolean sleepNow();

        default boolean isScreenInteractive() {
            return true;
        }

        default boolean wakeScreen(String reason) {
            return false;
        }

        SleepController UNSUPPORTED = new SleepController() {
            @Override
            public boolean isNativeSleepAvailable() {
                return false;
            }

            @Override
            public boolean sleepNow() {
                return false;
            }
        };
    }

    public static final class MaintenanceLockRecord {
        public final String bootId;
        public final long untilElapsedMs;

        public MaintenanceLockRecord(String bootId, long untilElapsedMs) {
            this.bootId = bootId;
            this.untilElapsedMs = untilElapsedMs;
        }
    }

    public interface MaintenanceLockStore {
        /** Returns null when no kept lock file exists; throws if the file exists but is unreadable. */
        MaintenanceLockRecord load() throws Exception;

        /** Atomically persists the lock record; returns true on success. */
        boolean save(MaintenanceLockRecord record);

        /** Deletes any kept lock file; returns true on success or if already absent. */
        boolean clear();

        /** Current Linux boot_id, or null if unavailable. */
        String currentBootId();
    }

    public static final class MaintenanceLockResult {
        public final boolean ok;
        public final boolean maintenanceLocked;
        public final boolean persisted;
        public final String detail;

        public MaintenanceLockResult(boolean ok, boolean maintenanceLocked, boolean persisted, String detail) {
            this.ok = ok;
            this.maintenanceLocked = maintenanceLocked;
            this.persisted = persisted;
            this.detail = detail;
        }
    }

    private final Transport transport;
    private final Clock clock;
    private final BridgeLogger log;
    private volatile Events events;
    private volatile SleepController sleepController = SleepController.UNSUPPORTED;
    private volatile MaintenanceLockStore maintenanceLockStore = null;

    private final Object cmdLock = new Object();
    private final Object telemetryStateLock = new Object();
    private final Object lockPersistLock = new Object();
    private final AtomicInteger mcbState = new AtomicInteger(-1);
    private final AtomicInteger lastStatus = new AtomicInteger(-1);
    private final AtomicLong totalMessages = new AtomicLong(0);
    private final AtomicLong telemetrySeq = new AtomicLong(0);
    private final AtomicLong weightOffEpoch = new AtomicLong(0);
    private final AtomicLong lastTelemetryElapsedMs = new AtomicLong(-1L);
    private final AtomicLong lastHeartbeatElapsedMs = new AtomicLong(-1L);
    private volatile String lastBindError = "";

    private final ConcurrentHashMap<String, Long> msgTypeCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> latestByType = new ConcurrentHashMap<>();

    // Live hardware state
    public volatile String motorState = "IDLE_WEIGHT_OFF";
    public volatile boolean weightEnabled = false;
    public volatile boolean lastIsRacked = true;
    public volatile double targetWeightLb = 5.0;
    public volatile String profileMode = "standard";
    public volatile int modifierPct = 0;
    public volatile String activeAccessory = "HANDLES";
    public volatile String expectedAccessory = null;
    public volatile boolean stepLoadHold = false;
    public volatile boolean offTonalStepHeld = false;

    public volatile double appliedWeightLb = 0.0;
    public volatile double motorBaseWeightLb = 0.0;
    public volatile double spottedWeightLb = 0.0;
    public volatile double leftPosCm = 0.0;
    public volatile double leftVelCmS = 0.0;
    public volatile double rightPosCm = 0.0;
    public volatile double rightVelCmS = 0.0;
    public volatile int heightLeft = 4;
    public volatile int heightRight = 4;
    public volatile int rotLeft = 2;
    public volatile int rotRight = 2;
    public volatile boolean rotLeftUnlocked = false;
    public volatile boolean rotRightUnlocked = false;
    public volatile int angleLeft = 1;
    public volatile int angleRight = 1;
    public volatile int repCount = 0;

    // Board & firmware verification (populated strictly from 0x1022 announcement)
    public volatile String mcbBoardPart = null;
    public volatile String mcbBoardRev = null;
    public volatile String mcbFirmwareVersion = null;
    public volatile String firmwareVerifiedBy = "none";
    public volatile String firmwareProblem = "Waiting for motor board announcement (0x1022)";
    public volatile String machineModelSource = "bridge";
    public volatile double echoedBaseWeightLb = -1.0;
    public volatile int echoedControlMode = -1;
    public volatile String profileEchoState = "unknown";
    public volatile boolean profileSyncedToBoard = false;

    // Maintenance lock state (15-minute keep period, boot-scoped when store is configured)
    private volatile boolean maintenanceLocked = false;
    private volatile long maintenanceLockUntilElapsedMs = -1L;
    private final AtomicLong maintenanceLockReleases = new AtomicLong(0L);

    // Safety timers, engagement provenance & disengage confirmation state
    private volatile long barTiltStartElapsedMs = -1L;
    private volatile long lastButtonPressElapsedMs = -BUTTON_DEBOUNCE_MS;
    private volatile long lastAllowedHandlePressElapsedMs = -HANDLE_PRESS_CORRELATION_MS - 1L;
    private volatile long lastEnableCommandElapsedMs = -ENABLE_ENGAGE_CORRELATION_MS - 1L;
    private volatile long uncommandedEngageSinceElapsedMs = -1L;
    private volatile long lastFaultRetryElapsedMs = -FAULT_RETRY_INTERVAL_MS - 1L;
    private volatile boolean hasActivityBaseline = false;
    private volatile double lastActivityLeftCm = 0.0;
    private volatile double lastActivityRightCm = 0.0;
    private volatile long lastCableActivityElapsedMs = -1L;
    private volatile long lastWakeElapsedMs = -WAKE_DEBOUNCE_MS - 1L;
    private boolean hasSleepCableBaseline = false;
    private double sleepCableBaselineLeftCm = 0.0;
    private double sleepCableBaselineRightCm = 0.0;
    private boolean hasCartPositionBaseline = false;
    private boolean hasColRotationBaseline = false;
    private boolean hasArmAngleLeftBaseline = false;
    private boolean hasArmAngleRightBaseline = false;

    private final AtomicBoolean watchdogDisengageInFlight = new AtomicBoolean(false);
    private final AtomicBoolean disengageInFlight = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private volatile boolean pendingEngage = false;
    private volatile long pendingEngageSinceElapsedMs = -1L;
    private volatile boolean commandedEngaged = false;
    private final AtomicLong disengageMinSeq = new AtomicLong(0L);
    private final AtomicInteger consecutiveRackedAfterSend = new AtomicInteger(0);

    public McbBridgeCore(Transport transport, Clock clock, Events events, BridgeLogger log) {
        this.transport = transport;
        this.clock = clock;
        this.events = events;
        this.log = log != null ? log : BridgeLogger.NOOP;
    }

    public void setEvents(Events events) {
        this.events = events;
    }

    public void setSleepController(SleepController sleepController) {
        this.sleepController = sleepController != null ? sleepController : SleepController.UNSUPPORTED;
    }

    public void setMaintenanceLockStore(MaintenanceLockStore store) {
        this.maintenanceLockStore = store;
    }

    /**
     * Restores any kept maintenance lock from before a bridge restart (same boot, within 15 min).
     * An unreadable file fails safe into locked state for {@link #MAINTENANCE_LOCK_KEEP_MS}.
     */
    public void restoreMaintenanceLock() {
        MaintenanceLockStore store = maintenanceLockStore;
        if (store == null) return;
        long now = clock.elapsedRealtimeMs();
        synchronized (cmdLock) {
            try {
                MaintenanceLockRecord rec = store.load();
                if (rec == null) {
                    maintenanceLocked = false;
                    maintenanceLockUntilElapsedMs = -1L;
                    return;
                }
                String curBoot = store.currentBootId();
                boolean differentBoot = (rec.bootId != null && !rec.bootId.isEmpty()
                        && curBoot != null && !curBoot.isEmpty()
                        && !rec.bootId.equals(curBoot));
                if (differentBoot || rec.untilElapsedMs <= now) {
                    store.clear();
                    maintenanceLocked = false;
                    maintenanceLockUntilElapsedMs = -1L;
                    return;
                }
                long cappedUntil = Math.min(rec.untilElapsedMs, now + MAINTENANCE_LOCK_KEEP_MS);
                maintenanceLocked = true;
                maintenanceLockUntilElapsedMs = cappedUntil;
                log.warn("Restored kept maintenance lock from before restart (remaining "
                        + ((cappedUntil - now) / 1000L) + " s)");
            } catch (Throwable t) {
                maintenanceLocked = true;
                maintenanceLockUntilElapsedMs = now + MAINTENANCE_LOCK_KEEP_MS;
                log.warn("Unreadable maintenance lock file (" + t.getMessage()
                        + "); failing safe into locked state for 15 min");
            }
        }
    }

    /**
     * Returns whether the maintenance lock currently blocks engages, automatically lapsing if
     * the 15-minute keep period has elapsed.
     */
    public boolean isMaintenanceLocked() {
        if (!maintenanceLocked) return false;
        long until = maintenanceLockUntilElapsedMs;
        if (until < 0 || clock.elapsedRealtimeMs() < until) {
            return true;
        }
        synchronized (telemetryStateLock) {
            if (!maintenanceLocked) return false;
            if (maintenanceLockUntilElapsedMs >= 0 && clock.elapsedRealtimeMs() >= maintenanceLockUntilElapsedMs) {
                maintenanceLocked = false;
                maintenanceLockUntilElapsedMs = -1L;
                maintenanceLockReleases.incrementAndGet();
                log.warn("Maintenance lock lapsed after 15 min without explicit release");
                MaintenanceLockStore store = maintenanceLockStore;
                if (store != null) {
                    try { store.clear(); } catch (Throwable ignored) {}
                }
                return false;
            }
        }
        return maintenanceLocked;
    }

    /**
     * Acquires or releases the motor maintenance lock (used by Swonal Kiosk before self-update,
     * Restart, and Shut Down).
     *
     * <p>When {@code locked == true}:
     * <ol>
     *   <li>Sets the lock immediately so all engage paths are blocked before WEIGHT OFF runs.</li>
     *   <li>Confirms WEIGHT OFF via board telemetry; returns {@code ok=false} if unconfirmed.</li>
     *   <li>Persists the lock (when a {@link MaintenanceLockStore} is configured); returns
     *       {@code ok=false} if persistence fails or a concurrent release superseded the lock.</li>
     * </ol>
     */
    public MaintenanceLockResult setMaintenanceLock(boolean locked) {
        MaintenanceLockStore store = maintenanceLockStore;
        if (locked) {
            long releasesBefore;
            long until;
            synchronized (telemetryStateLock) {
                releasesBefore = maintenanceLockReleases.get();
                until = clock.elapsedRealtimeMs() + MAINTENANCE_LOCK_KEEP_MS;
                maintenanceLocked = true;
                maintenanceLockUntilElapsedMs = until;
            }

            boolean offConfirmed = disableWeightConfirmed("MAINTENANCE_LOCK");

            boolean persisted = false;
            boolean stillLocked;
            synchronized (lockPersistLock) {
                stillLocked = isMaintenanceLocked() && maintenanceLockReleases.get() == releasesBefore;
                if (stillLocked && store != null) {
                    String bootId = null;
                    try { bootId = store.currentBootId(); } catch (Throwable ignored) {}
                    persisted = store.save(new MaintenanceLockRecord(bootId, until));
                }
            }

            if (!stillLocked) {
                return new MaintenanceLockResult(
                        false,
                        isMaintenanceLocked(),
                        persisted,
                        "Maintenance lock was released before acquisition completed"
                );
            }
            if (!offConfirmed) {
                return new MaintenanceLockResult(
                        false,
                        true,
                        persisted,
                        "Maintenance lock set, but WEIGHT OFF was not confirmed by board telemetry"
                );
            }
            if (store != null && !persisted) {
                return new MaintenanceLockResult(
                        false,
                        true,
                        false,
                        "Maintenance lock set, but failed to persist lock file for restart survival"
                );
            }
            return new MaintenanceLockResult(true, true, persisted, null);
        } else {
            synchronized (cmdLock) {
                synchronized (telemetryStateLock) {
                    maintenanceLocked = false;
                    maintenanceLockUntilElapsedMs = -1L;
                    maintenanceLockReleases.incrementAndGet();
                }
                boolean cleared = true;
                synchronized (lockPersistLock) {
                    if (store != null && !maintenanceLocked) {
                        cleared = store.clear();
                    }
                }
                notifyTelemetry(true);
                return new MaintenanceLockResult(true, false, cleared, null);
            }
        }
    }

    public boolean isNativeSleepAvailable() {
        return sleepController.isNativeSleepAvailable();
    }

    public boolean isFirmwareVerified() {
        return "announcement".equals(firmwareVerifiedBy) && firmwareProblem == null;
    }

    /**
     * Puts the Tonal 2 display into real Android {@code SCREEN_OFF} so {@code MCBServiceElite}
     * spins down the fans, ONLY after confirming via fresh board telemetry that weight is OFF.
     *
     * @return {@code null} on success, or a human-readable refusal/error message.
     */
    public String requestNativeSleep() {
        SleepController sc = sleepController;
        if (!sc.isNativeSleepAvailable()) {
            return "Native sleep unavailable (SleepAdminReceiver device admin not active)";
        }
        if (!disableWeightConfirmed("HTTP_POWER_SLEEP")) {
            return "Cannot sleep: WEIGHT OFF not confirmed by board telemetry";
        }
        synchronized (telemetryStateLock) {
            hasSleepCableBaseline = false;
        }
        lastWakeElapsedMs = clock.elapsedRealtimeMs();
        try {
            if (!sc.sleepNow()) {
                return "Failed to enter native sleep";
            }
            log.info("Entered native SCREEN_OFF sleep after telemetry-confirmed WEIGHT OFF");
            return null;
        } catch (Throwable t) {
            log.error("Native sleep threw: " + t, t);
            return "Native sleep error: " + t.getMessage();
        }
    }

    public boolean isScreenInteractive() {
        SleepController sc = sleepController;
        return sc == null || sc.isScreenInteractive();
    }

    /**
     * Wakes the display from {@code SCREEN_OFF} without engaging weight.
     *
     * @return {@code null} on success (or if already awake), or a human-readable error message.
     */
    public String requestNativeWake(String reason) {
        SleepController sc = sleepController;
        if (sc == null || sc.isScreenInteractive()) {
            return null;
        }
        try {
            if (!sc.wakeScreen(reason)) {
                return "Failed to wake display";
            }
            lastWakeElapsedMs = clock.elapsedRealtimeMs();
            log.info("Woke display from SCREEN_OFF (" + reason + ")");
            return null;
        } catch (Throwable t) {
            log.error("Native wake threw: " + t, t);
            return "Native wake error: " + t.getMessage();
        }
    }

    private boolean maybeWakeFromSleep(long now, String reason) {
        SleepController sc = sleepController;
        if (sc == null || sc.isScreenInteractive()) {
            return false;
        }
        if (now - lastWakeElapsedMs < WAKE_DEBOUNCE_MS) {
            return false;
        }
        lastWakeElapsedMs = now;
        try {
            boolean woke = sc.wakeScreen(reason);
            if (woke) {
                log.info("Woke display from SCREEN_OFF (" + reason + ")");
            }
            return woke;
        } catch (Throwable t) {
            log.warn("wakeScreen(" + reason + ") failed: " + t.getMessage());
            return false;
        }
    }

    public void setMcbState(int state) {
        mcbState.set(state);
    }

    public void setLastStatus(int status) {
        lastStatus.set(status);
    }

    public void setLastBindError(String error) {
        lastBindError = error == null ? "" : error;
    }

    /**
     * Called whenever the Binder connection and listener registration come up (initial connect or
     * reconnect after a drop). Sends a deliberate fail-safe WEIGHT OFF so resistance can never
     * silently remain engaged across a service restart or link interruption.
     */
    public void onTransportConnected() {
        synchronized (telemetryStateLock) {
            commandedEngaged = false;
            pendingEngage = false;
            pendingEngageSinceElapsedMs = -1L;
            profileSyncedToBoard = false;
            lastEnableCommandElapsedMs = -ENABLE_ENGAGE_CORRELATION_MS - 1L;
            lastAllowedHandlePressElapsedMs = -HANDLE_PRESS_CORRELATION_MS - 1L;
            uncommandedEngageSinceElapsedMs = -1L;
            resetInactivityTracking();
        }
        log.info("RiptMcbService connected — scheduling deliberate bring-up WEIGHT OFF");
        triggerAsyncSafetyDisengage(
                "RECONNECT_DISENGAGE",
                "Deliberate WEIGHT OFF on MCB service connect/reconnect"
        );
    }

    public void onTransportDisconnected() {
        synchronized (telemetryStateLock) {
            boolean possiblyEngaged = isWeightPossiblyOn();
            commandedEngaged = false;
            pendingEngage = false;
            pendingEngageSinceElapsedMs = -1L;
            profileSyncedToBoard = false;
            lastEnableCommandElapsedMs = -ENABLE_ENGAGE_CORRELATION_MS - 1L;
            lastAllowedHandlePressElapsedMs = -HANDLE_PRESS_CORRELATION_MS - 1L;
            uncommandedEngageSinceElapsedMs = -1L;
            resetInactivityTracking();
            motorState = "FAULT";
            if (possiblyEngaged) {
                weightEnabled = true;
            }
        }
        log.warn("Disconnected from RiptMcbService -> FAULT (weightEnabled=" + weightEnabled + ")");
        Events ev = events;
        if (ev != null) {
            ev.onTelemetryUpdated(true);
            ev.onSafetyEvent(
                    "MCB_SERVICE_DISCONNECTED",
                    "bridge",
                    "Lost Binder connection to RiptMcbService; entered FAULT state"
            );
        }
    }

    public void updateHeartbeat() {
        lastHeartbeatElapsedMs.set(clock.elapsedRealtimeMs());
    }

    public boolean isTelemetryFresh() {
        long ts = lastTelemetryElapsedMs.get();
        if (ts < 0) return false;
        long age = clock.elapsedRealtimeMs() - ts;
        return age >= 0 && age <= TELEMETRY_STALE_MS;
    }

    /**
     * Enters shutdown atomically under {@code cmdLock}, making teardown mutually exclusive with
     * {@link #enableWeight()}, {@link #setTargetWeight}, and {@link #setAccessory}.
     *
     * @return {@code true} if weight may currently be engaged and requires a final WEIGHT OFF.
     */
    public boolean beginShutdown() {
        synchronized (cmdLock) {
            shuttingDown.set(true);
            lastEnableCommandElapsedMs = -ENABLE_ENGAGE_CORRELATION_MS - 1L;
            lastAllowedHandlePressElapsedMs = -HANDLE_PRESS_CORRELATION_MS - 1L;
            return isWeightPossiblyOn();
        }
    }

    public boolean isEngaged() {
        return weightEnabled || !lastIsRacked || pendingEngage;
    }

    public boolean isWeightPossiblyOn() {
        if (isEngaged()) return true;
        if (!transport.isBound() || !isTelemetryFresh()) return true;
        return false;
    }

    public boolean isAccessoryPending() {
        return expectedAccessory != null && !expectedAccessory.equals(activeAccessory);
    }

    public boolean isButtonEngageHeld() {
        return offTonalStepHeld || stepLoadHold || isAccessoryPending();
    }

    private void resetInactivityTracking() {
        hasActivityBaseline = false;
        lastCableActivityElapsedMs = -1L;
    }

    public void runSafetyWatchdogTick() {
        try {
            long now = clock.elapsedRealtimeMs();
            boolean engaged = isEngaged();
            Events ev = events;

            // 0. FAULT retry: while in FAULT and weight may still be on, retry WEIGHT OFF at a
            // bounded 2 s cadence whenever bound (fresh telemetry is needed to confirm off, not
            // to attempt a disengage command), leaving FAULT intact until explicitly cleared.
            if ("FAULT".equals(motorState)) {
                barTiltStartElapsedMs = -1L;
                resetInactivityTracking();
                if (isWeightPossiblyOn() && transport.isBound()) {
                    if ((now - lastFaultRetryElapsedMs) >= FAULT_RETRY_INTERVAL_MS) {
                        lastFaultRetryElapsedMs = now;
                        triggerAsyncSafetyDisengage(
                                "FAULT_RETRY",
                                "Motor board still reports resistance possibly engaged in FAULT; retrying WEIGHT OFF"
                        );
                    }
                }
                return;
            }

            // 1a. Bounded fail-safe disengage if board never reports engaged after enableWeight()
            if (pendingEngage && !disengageInFlight.get()) {
                long since = pendingEngageSinceElapsedMs;
                if (since >= 0 && (now - since) >= ENABLE_ENGAGE_CORRELATION_MS) {
                    triggerAsyncSafetyDisengage(
                            "ENGAGE_TIMEOUT",
                            "Motor board did not report engaged within 1.5 s after WEIGHT ON"
                    );
                    return;
                }
            }

            // 1b. Uncommanded hardware engage guard (after grace window for Smart Handle correlation)
            if (!lastIsRacked && !commandedEngaged && !pendingEngage && !disengageInFlight.get()) {
                if (uncommandedEngageSinceElapsedMs >= 0
                        && (now - uncommandedEngageSinceElapsedMs) >= UNCOMMANDED_LATCH_GRACE_MS) {
                    uncommandedEngageSinceElapsedMs = -1L;
                    triggerAsyncSafetyDisengage(
                            "UNCOMMANDED_HARDWARE_ENGAGE",
                            "Motor board reported engaged without an authorized command or handle press"
                    );
                    return;
                }
            }

            // 2. Stale board telemetry, heartbeat timeout, or WS client loss while weight is engaged
            if (engaged) {
                if (!isTelemetryFresh()) {
                    triggerAsyncSafetyDisengage(
                            "TELEMETRY_STALE",
                            "Watchdog disengage: board telemetry stale while weight engaged"
                    );
                    return;
                }
                long hb = lastHeartbeatElapsedMs.get();
                boolean noClients = (ev == null || ev.activeClientCount() == 0);
                boolean hbExpired = (hb >= 0 && (now - hb) > HEARTBEAT_TIMEOUT_MS);
                if (noClients || hbExpired) {
                    String reason = noClients ? "WS_CLIENT_LOST" : "HEARTBEAT_TIMEOUT";
                    triggerAsyncSafetyDisengage(reason, "Watchdog disengage: " + reason);
                    return;
                }

                // 3. 45 s stationary-cable inactivity cutoff
                if (hasActivityBaseline
                        && lastCableActivityElapsedMs >= 0
                        && (now - lastCableActivityElapsedMs) >= INACTIVITY_CUTOFF_MS) {
                    resetInactivityTracking();
                    triggerAsyncSafetyDisengage(
                            "INACTIVITY_CUTOFF",
                            "Inactivity cutoff: cables stationary for 45 s while weight engaged"
                    );
                    return;
                }
            } else {
                resetInactivityTracking();
            }

            // 4. BAR tilt cutout (only when accessory == BAR and engaged)
            if (engaged && "BAR".equals(activeAccessory)) {
                double deltaCm = Math.abs(leftPosCm - rightPosCm);
                if (deltaCm >= BAR_TILT_DELTA_CM) {
                    if (barTiltStartElapsedMs < 0) {
                        barTiltStartElapsedMs = now;
                    } else if ((now - barTiltStartElapsedMs) >= BAR_TILT_DWELL_MS) {
                        barTiltStartElapsedMs = -1L;
                        triggerAsyncSafetyDisengage(
                                "BAR_TILT_CUTOUT",
                                String.format(
                                        Locale.US,
                                        "Bar tilt cutout triggered (delta %.1f cm >= %.1f cm)",
                                        deltaCm,
                                        BAR_TILT_DELTA_CM
                                )
                        );
                    }
                } else {
                    barTiltStartElapsedMs = -1L;
                }
            } else {
                barTiltStartElapsedMs = -1L;
            }
        } catch (Throwable t) {
            log.error("Watchdog tick error: " + t, t);
        }
    }

    public void triggerAsyncSafetyDisengage(String reason, String message) {
        if (!watchdogDisengageInFlight.compareAndSet(false, true)) return;
        log.warn("Safety disengage triggered [" + reason + "]: " + message);
        Events ev = events;
        if (ev != null) {
            ev.scheduleAsyncSafetyDisengage(reason, message);
        } else {
            watchdogDisengageInFlight.set(false);
        }
    }

    /** Executes the scheduled async safety disengage body and clears the in-flight guard. */
    public void executeAsyncSafetyDisengage(String reason, String message) {
        try {
            boolean confirmed = disableWeightConfirmed(reason);
            if (confirmed && "RECONNECT_DISENGAGE".equals(reason)) {
                syncCurrentProfileIfSafe();
            }
            Events ev = events;
            if (ev != null) {
                ev.onSafetyEvent(
                        confirmed ? reason : "DISENGAGE_NOT_CONFIRMED",
                        "watchdog",
                        confirmed ? message : (message + " (board did not confirm racked)")
                );
            }
        } finally {
            watchdogDisengageInFlight.set(false);
        }
    }

    /**
     * Writes the bridge's current safe target profile (e.g., 5 lb standard on fresh startup) to
     * the board once disengaged and firmware-verified, so a subsequent Smart Handle press never
     * engages an older profile left on the motor board from a previous session.
     */
    private void syncCurrentProfileIfSafe() {
        synchronized (cmdLock) {
            if (shuttingDown.get()
                    || isEngaged()
                    || "FAULT".equals(motorState)
                    || !transport.isBound()
                    || !isTelemetryFresh()
                    || !isFirmwareVerified()) {
                return;
            }
            String err = sendCurrentProfileLocked();
            if (err != null) {
                log.warn("Bring-up profile sync skipped/failed: " + err);
            }
        }
    }

    // ---- Motor Commands (Synchronized under cmdLock) ----

    public boolean sendRackCommand(boolean rackOff) throws Exception {
        JSONObject body = new JSONObject();
        body.put("location", 0);
        body.put("rack_en", rackOff ? 1 : 0);
        JSONObject msg = new JSONObject();
        msg.put("msgtype", MSG_RACK);
        msg.put("body", body);
        String payload = msg.toString();
        log.info("TX RACK (" + (rackOff ? "WEIGHT OFF" : "WEIGHT ON") + "): " + payload);
        return transport.sendJson(payload);
    }

    /**
     * Unconditional WEIGHT OFF: sends RACK(rack_en=1) and waits for {@link #DISENGAGE_SETTLE_SAMPLES}
     * consecutive fresh {@code 0x1024} frames arriving after the command was sent confirming
     * {@code is_racked == true}.
     *
     * <p>If transmission fails, times out, or is interrupted, the bridge remains in {@code FAULT}
     * with {@code weightEnabled = true} — never reporting {@code IDLE_WEIGHT_OFF} without fresh
     * board confirmation.
     */
    public boolean disableWeightConfirmed(String reason) {
        synchronized (cmdLock) {
            weightOffEpoch.incrementAndGet();
            final long seqBefore;
            synchronized (telemetryStateLock) {
                commandedEngaged = false;
                lastEnableCommandElapsedMs = -ENABLE_ENGAGE_CORRELATION_MS - 1L;
                lastAllowedHandlePressElapsedMs = -HANDLE_PRESS_CORRELATION_MS - 1L;
                uncommandedEngageSinceElapsedMs = -1L;
                resetInactivityTracking();
                seqBefore = telemetrySeq.get();
                disengageMinSeq.set(seqBefore);
                consecutiveRackedAfterSend.set(0);
                disengageInFlight.set(true);
            }
            try {
                boolean sent = false;
                try {
                    sent = sendRackCommand(true);
                } catch (Throwable t) {
                    log.error("WEIGHT OFF send failed (" + reason + "): " + t, t);
                }
                if (!sent) {
                    synchronized (telemetryStateLock) {
                        motorState = "FAULT";
                        weightEnabled = true;
                    }
                    notifyTelemetry(true);
                    return false;
                }

                long deadline = clock.elapsedRealtimeMs() + DISENGAGE_CONFIRM_TIMEOUT_MS;
                boolean interrupted = false;
                while (clock.elapsedRealtimeMs() < deadline) {
                    boolean confirmed = false;
                    synchronized (telemetryStateLock) {
                        if (telemetrySeq.get() > seqBefore
                                && lastIsRacked
                                && consecutiveRackedAfterSend.get() >= DISENGAGE_SETTLE_SAMPLES) {
                            pendingEngage = false;
                            pendingEngageSinceElapsedMs = -1L;
                            weightEnabled = false;
                            appliedWeightLb = 0.0;
                            motorBaseWeightLb = 0.0;
                            spottedWeightLb = 0.0;
                            if (!"FAULT".equals(motorState)
                                    || "CLEAR_FAULT".equals(reason)
                                    || "CUSTOM_MODE".equals(reason)) {
                                motorState = "IDLE_WEIGHT_OFF";
                            }
                            confirmed = true;
                        }
                    }
                    if (confirmed) {
                        log.info("WEIGHT OFF confirmed by board telemetry (" + reason + ")");
                        notifyTelemetry(true);
                        return true;
                    }
                    try {
                        clock.sleepMs(20L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        interrupted = true;
                        break;
                    }
                }

                log.error(
                        "WEIGHT OFF NOT confirmed (" + reason
                                + (interrupted ? ", interrupted" : ", timed out")
                                + ") -> FAULT",
                        null
                );
                synchronized (telemetryStateLock) {
                    motorState = "FAULT";
                    weightEnabled = true;
                }
                notifyTelemetry(true);
                return false;
            } finally {
                disengageInFlight.set(false);
                weightOffEpoch.incrementAndGet();
            }
        }
    }

    public String enableWeight() {
        final long offEpochBeforeLock = weightOffEpoch.get();
        synchronized (cmdLock) {
            if (weightOffEpoch.get() != offEpochBeforeLock) {
                return "WEIGHT ON refused: WEIGHT OFF ran while command was waiting";
            }
            if (shuttingDown.get()) {
                return "Bridge is shutting down";
            }
            if (isMaintenanceLocked()) {
                return "Motor is locked for maintenance";
            }
            if (!transport.isBound() || !isTelemetryFresh()) {
                return "Motor board link unavailable or telemetry stale";
            }
            if (!isFirmwareVerified()) {
                return firmwareProblem != null ? firmwareProblem : "Motor firmware not verified";
            }
            if ("FAULT".equals(motorState)) {
                return "Motor is in FAULT state — clear fault before engaging";
            }
            if (offTonalStepHeld) {
                return "Refused: off-Tonal step active";
            }
            if (!isScreenInteractive()) {
                return "Refused: display is off (wake screen before engaging weight)";
            }
            try {
                String profErr = sendCurrentProfileLocked();
                if (profErr != null) return profErr;
                boolean ok = sendRackCommand(false);
                if (!ok) return "MCBService rejected WEIGHT ON";
                // Conservatively treat weight as engaged until a fresh 0x1024 reports engaged,
                // a confirmed WEIGHT OFF ends it, or ENABLE_ENGAGE_CORRELATION_MS times out.
                long now = clock.elapsedRealtimeMs();
                synchronized (telemetryStateLock) {
                    lastEnableCommandElapsedMs = now;
                    pendingEngageSinceElapsedMs = now;
                    pendingEngage = true;
                    commandedEngaged = true;
                    uncommandedEngageSinceElapsedMs = -1L;
                    weightEnabled = true;
                    motorState = "ENGAGED";
                }
                updateHeartbeat();
                notifyTelemetry(true);
                return null;
            } catch (Throwable t) {
                log.error("enableWeight failed: " + t, t);
                return "enableWeight error: " + t.getMessage();
            }
        }
    }

    public String toggleWeight() {
        if (isEngaged()) {
            boolean confirmed = disableWeightConfirmed("TOGGLE_OFF");
            return confirmed ? null : "WEIGHT OFF sent but not confirmed by board";
        }
        return enableWeight();
    }

    public CommandResult setTargetWeight(double weightLb, String profile, int modPct, boolean requireDisengaged) {
        if (Double.isNaN(weightLb) || Double.isInfinite(weightLb)) {
            return CommandResult.error("Weight must be finite");
        }
        double rounded = round1(weightLb);
        if (rounded < MIN_WEIGHT_LB || rounded > MAX_WEIGHT_LB) {
            return CommandResult.error(String.format(
                    Locale.US,
                    "Weight %.1f lb outside Tonal 2 range (%.1f-%.1f lb)",
                    rounded,
                    MIN_WEIGHT_LB,
                    MAX_WEIGHT_LB
            ));
        }
        String normProfile = (profile == null || profile.trim().isEmpty())
                ? "standard"
                : profile.trim().toLowerCase(Locale.US);
        if (!VALID_PROFILES.contains(normProfile)) {
            return CommandResult.error("Unsupported profile mode: " + profile);
        }
        int clampedPct = Math.max(0, Math.min(100, modPct));

        synchronized (cmdLock) {
            if (shuttingDown.get()) {
                return CommandResult.error("Bridge is shutting down");
            }
            if (!transport.isBound() || !isTelemetryFresh()) {
                return CommandResult.refused(CODE_LINK_LOST, "Motor board link unavailable or telemetry stale");
            }
            if (!isFirmwareVerified()) {
                return CommandResult.error(
                        firmwareProblem != null ? firmwareProblem : "Motor firmware not verified"
                );
            }
            if (isEngaged()) {
                return CommandResult.refused(CODE_ENGAGED, "Cannot change weight while weight is engaged");
            }
            if ("FAULT".equals(motorState)) {
                return CommandResult.error("Cannot change weight while motor is in FAULT state");
            }

            double prevWeight = targetWeightLb;
            String prevProfile = profileMode;
            int prevPct = modifierPct;

            targetWeightLb = rounded;
            profileMode = normProfile;
            modifierPct = clampedPct;
            profileEchoState = "unknown";

            String err = sendCurrentProfileLocked();
            if (err != null) {
                targetWeightLb = prevWeight;
                profileMode = prevProfile;
                modifierPct = prevPct;
                return CommandResult.error(err);
            }
            notifyTelemetry(true);
            return CommandResult.OK;
        }
    }

    public CommandResult setAccessory(String acc, boolean requireDisengaged) {
        if (acc == null || acc.trim().isEmpty()) {
            return CommandResult.error("Invalid accessory");
        }
        String norm = acc.trim().toUpperCase(Locale.US);
        if (!VALID_ACCESSORIES.contains(norm)) {
            return CommandResult.error("Unsupported accessory: " + acc);
        }
        synchronized (cmdLock) {
            if (shuttingDown.get()) {
                return CommandResult.error("Bridge is shutting down");
            }
            if (!transport.isBound() || !isTelemetryFresh()) {
                return CommandResult.refused(CODE_LINK_LOST, "Motor board link unavailable or telemetry stale");
            }
            if (isEngaged()) {
                return CommandResult.refused(CODE_ENGAGED, "Cannot change accessory while weight is engaged");
            }
            if ("FAULT".equals(motorState)) {
                return CommandResult.error("Cannot change accessory while motor is in FAULT state");
            }
            activeAccessory = norm;
            notifyTelemetry(true);
            return CommandResult.OK;
        }
    }

    public CommandResult setExpectedAccessory(String rawAccessory) {
        if (rawAccessory == null) {
            expectedAccessory = null;
            return CommandResult.OK;
        }
        String norm = rawAccessory.trim().toUpperCase(Locale.US);
        if (!VALID_ACCESSORIES.contains(norm)) {
            return CommandResult.error("Unsupported expected accessory: " + rawAccessory);
        }
        expectedAccessory = norm;
        return CommandResult.OK;
    }

    public boolean clearFault() {
        return disableWeightConfirmed("CLEAR_FAULT");
    }

    public boolean ensureCustomMode() {
        return disableWeightConfirmed("CUSTOM_MODE");
    }

    private String sendCurrentProfileLocked() {
        try {
            String[] parts = profileMode.split("\\+");
            String baseMode = parts[0];
            String assistMode = parts.length > 1 ? parts[1] : null;
            if ("spotter".equals(baseMode) || "burnout".equals(baseMode)) {
                assistMode = baseMode;
                baseMode = "standard";
            }

            int romWeightMode = 0; // 0 = Chains / Standard
            double romWeightLbs = 0.0;
            int eccWeightLbs = 0;
            int spotterMode = 0;

            if ("spotter".equals(assistMode)) {
                spotterMode = 2; // SingleRep / SPOTTER
            } else if ("burnout".equals(assistMode)) {
                spotterMode = 1; // BURNOUT
            }

            double extraLb = round1(targetWeightLb * modifierPct / 100.0);
            if (targetWeightLb + extraLb > MAX_WEIGHT_LB) {
                extraLb = Math.max(0.0, Math.floor((MAX_WEIGHT_LB - targetWeightLb) * 10.0) / 10.0);
            }

            if ("chains".equals(baseMode)) {
                romWeightMode = 0;
                romWeightLbs = extraLb;
            } else if ("smart_flex".equals(baseMode)) {
                romWeightMode = 4; // FlatWithEcc
                romWeightLbs = extraLb;
            } else if ("eccentric".equals(baseMode)) {
                romWeightMode = 0;
                eccWeightLbs = (int) Math.round(extraLb);
                if (targetWeightLb + eccWeightLbs > MAX_WEIGHT_LB) {
                    eccWeightLbs = (int) Math.floor(MAX_WEIGHT_LB - targetWeightLb);
                }
            }

            JSONObject body = new JSONObject();
            body.put("location", 0);
            body.put("base_weight_lbs", targetWeightLb);
            body.put("max_weight_lbs", 0.0);
            body.put("rom_weight_lbs", romWeightLbs);
            body.put("frequency_hz", 2.0);
            body.put("inward_speed_ips", 0.0);
            body.put("outward_speed_ips", 0.0);
            body.put("number_reps", 0);
            body.put("spotter_mode", spotterMode);
            body.put("control_mode", 10); // ControlMode.Weight = 10
            body.put("rom_weight_mode", romWeightMode);
            body.put("ecc_weight_lbs", eccWeightLbs);

            JSONObject msg = new JSONObject();
            msg.put("msgtype", MSG_MASS_PROFILE_SET);
            msg.put("body", body);
            String payload = msg.toString();
            log.info("TX MASS_PROFILE_SET: " + payload);
            boolean ok = transport.sendJson(payload);
            if (ok) {
                profileSyncedToBoard = true;
            }
            return ok ? null : "MCBService rejected MASS_PROFILE_SET";
        } catch (Throwable t) {
            log.error("sendCurrentProfileLocked failed: " + t, t);
            return "Profile send failed: " + t.getMessage();
        }
    }

    // ---- Incoming MCB Telemetry ----

    public void handleMcbMessage(String jsonStr) {
        if (jsonStr == null || jsonStr.isEmpty()) return;
        totalMessages.incrementAndGet();

        try {
            JSONObject obj = new JSONObject(jsonStr);
            int msgCode = obj.optInt("msgtype", -1);
            String msgType = (msgCode >= 0) ? String.valueOf(msgCode) : obj.optString("msgtype", "UNKNOWN");
            Long prev = msgTypeCounts.get(msgType);
            long cnt = (prev == null ? 0L : prev) + 1L;
            msgTypeCounts.put(msgType, cnt);
            latestByType.put(msgType, jsonStr);

            if (cnt == 1 || msgCode == MSG_CART_POSITION || msgCode == MSG_COL_ROTATION
                    || msgCode == MSG_ARM_POSITION || msgCode == MSG_PROFILE_ECHO
                    || msgCode == MSG_BLE_BUTTON_V2 || msgCode == MSG_BLE_CONN_V2) {
                log.info("MCB[" + msgType + " (0x" + Integer.toHexString(msgCode) + ") #" + cnt + "]: " + jsonStr);
            }

            JSONObject body = obj.optJSONObject("body");
            if (body == null) body = obj;

            if (msgCode == MSG_MOTOR_SAMPLE) {
                Object rawRacked = body.opt("is_racked");
                if (!(rawRacked instanceof Boolean)) {
                    log.warn("Ignoring 0x1024 motor sample with missing or non-boolean is_racked");
                    return;
                }
                boolean isRacked = (Boolean) rawRacked;
                long now = clock.elapsedRealtimeMs();

                double applied = body.optDouble(
                        "total_weight_applied_lbs",
                        body.optDouble("base_weight_applied_lbs", 0.0)
                );
                double baseApplied = body.optDouble("base_weight_applied_lbs", 0.0);
                double spotted = body.optDouble("spotted_weight_applied_lbs", 0.0);
                double posLIn = body.optDouble("position_cable_left_in", Double.NaN);
                double posRIn = body.optDouble("position_cable_right_in", Double.NaN);
                double velLIps = body.optDouble("speed_cable_left_ips", Double.NaN);
                double velRIps = body.optDouble("speed_cable_right_ips", Double.NaN);
                int rc = body.optInt("rep_count", -1);

                boolean shouldCheckUncommanded = false;
                String cableWakeReason = null;
                synchronized (telemetryStateLock) {
                    lastTelemetryElapsedMs.set(now);
                    long seq = telemetrySeq.incrementAndGet();

                    lastIsRacked = isRacked;
                    if (isRacked) {
                        if (seq > disengageMinSeq.get() && consecutiveRackedAfterSend.get() < 100) {
                            consecutiveRackedAfterSend.incrementAndGet();
                        }
                    } else {
                        consecutiveRackedAfterSend.set(0);
                    }

                    boolean engaged = !isRacked;
                    boolean inFaultOrDisengage = disengageInFlight.get() || "FAULT".equals(motorState);
                    if (engaged) {
                        // Board confirmed engaged -> resolve pendingEngage and fail-safe report weightEnabled=true
                        pendingEngage = false;
                        pendingEngageSinceElapsedMs = -1L;
                        weightEnabled = true;
                        if (!inFaultOrDisengage) {
                            motorState = "ENGAGED";
                            if (commandedEngaged) {
                                // Consume one-shot enable correlation once board confirms engaged
                                lastEnableCommandElapsedMs = -ENABLE_ENGAGE_CORRELATION_MS - 1L;
                            } else {
                                shouldCheckUncommanded = true;
                            }
                        }
                    } else {
                        uncommandedEngageSinceElapsedMs = -1L;
                        if (!inFaultOrDisengage) {
                            if (pendingEngage) {
                                // In-flight racked frame before motor reacts to enableWeight():
                                // keep engaged state until board engages, WEIGHT OFF confirms, or timeout fires.
                                weightEnabled = true;
                                motorState = "ENGAGED";
                            } else {
                                commandedEngaged = false;
                                weightEnabled = false;
                                motorState = "IDLE_WEIGHT_OFF";
                            }
                        }
                    }

                    appliedWeightLb = engaged && !Double.isNaN(applied) ? applied : 0.0;
                    motorBaseWeightLb = engaged && !Double.isNaN(baseApplied) ? baseApplied : 0.0;
                    spottedWeightLb = engaged && !Double.isNaN(spotted) ? spotted : 0.0;

                    if (!Double.isNaN(posLIn)) leftPosCm = posLIn * 2.54;
                    if (!Double.isNaN(posRIn)) rightPosCm = posRIn * 2.54;
                    if (!Double.isNaN(velLIps)) leftVelCmS = velLIps * 2.54;
                    if (!Double.isNaN(velRIps)) rightVelCmS = velRIps * 2.54;

                    updateInactivityTracking(now, engaged && !inFaultOrDisengage);

                    if (isScreenInteractive()) {
                        hasSleepCableBaseline = false;
                    } else if (!engaged) {
                        if (!hasSleepCableBaseline) {
                            sleepCableBaselineLeftCm = leftPosCm;
                            sleepCableBaselineRightCm = rightPosCm;
                            hasSleepCableBaseline = true;
                        } else if (Math.abs(leftPosCm - sleepCableBaselineLeftCm) >= SLEEP_WAKE_CABLE_DELTA_CM
                                || Math.abs(rightPosCm - sleepCableBaselineRightCm) >= SLEEP_WAKE_CABLE_DELTA_CM
                                || Math.abs(leftVelCmS) >= SLEEP_WAKE_CABLE_VEL_CM_S
                                || Math.abs(rightVelCmS) >= SLEEP_WAKE_CABLE_VEL_CM_S) {
                            sleepCableBaselineLeftCm = leftPosCm;
                            sleepCableBaselineRightCm = rightPosCm;
                            cableWakeReason = "CABLE_MOVED";
                        }
                    }

                    if (rc >= 0) repCount = rc;
                }

                if (cableWakeReason != null) {
                    maybeWakeFromSleep(now, cableWakeReason);
                }
                if (shouldCheckUncommanded) {
                    handleUncommandedBoardEngage(now);
                }

                notifyTelemetry(false);

            } else if (msgCode == MSG_PROFILE_ECHO) {
                double echoBase = body.optDouble("base_weight_lbs", -1.0);
                int echoMode = body.optInt("control_mode", -1);
                if (!Double.isNaN(echoBase) && echoBase >= 0) {
                    echoedBaseWeightLb = echoBase;
                    echoedControlMode = echoMode;
                    profileEchoState = (Math.abs(echoBase - targetWeightLb) < 0.15) ? "confirmed" : "mismatch";
                }
                notifyTelemetry(true);

            } else if (msgCode == MSG_DEVICE_INFO) {
                String pn = body.optString("part_number", "").trim();
                if (pn.startsWith("500-01")) {
                    String rev = body.optString("hardware_revision", "").trim();
                    String fw = body.optString("firmware_version", "").trim();
                    mcbBoardPart = pn;
                    mcbBoardRev = rev.isEmpty() ? null : rev;
                    mcbFirmwareVersion = fw.isEmpty() ? null : fw;
                    machineModelSource = "announcement";
                    if (mcbFirmwareVersion != null && VERIFIED_TONAL2_FIRMWARES.contains(mcbFirmwareVersion)) {
                        firmwareVerifiedBy = "announcement";
                        firmwareProblem = null;
                    } else {
                        firmwareVerifiedBy = "none";
                        firmwareProblem = "Unverified Tonal 2 motor firmware: "
                                + (mcbFirmwareVersion != null ? mcbFirmwareVersion : "unknown");
                        log.warn(firmwareProblem);
                    }
                }

            } else if (msgCode == MSG_CART_POSITION) {
                int prevL = heightLeft;
                int prevR = heightRight;
                if (body.has("left_cart_position")) heightLeft = clampInt(body.optInt("left_cart_position", 4), 1, 14);
                if (body.has("right_cart_position")) heightRight = clampInt(body.optInt("right_cart_position", 4), 1, 14);
                boolean changed = hasCartPositionBaseline && (heightLeft != prevL || heightRight != prevR);
                hasCartPositionBaseline = true;
                if (changed && !isScreenInteractive()) {
                    maybeWakeFromSleep(clock.elapsedRealtimeMs(), "ARM_HEIGHT_MOVED");
                }
                notifyTelemetry(true);

            } else if (msgCode == MSG_COL_ROTATION) {
                // Live Tonal 2 capture confirmed left_position/right_position are already discrete notches (1..5)
                int prevL = rotLeft;
                int prevR = rotRight;
                boolean prevLU = rotLeftUnlocked;
                boolean prevRU = rotRightUnlocked;
                if (body.has("left_position")) rotLeft = clampInt(body.optInt("left_position", 2), 1, 5);
                if (body.has("right_position")) rotRight = clampInt(body.optInt("right_position", 2), 1, 5);
                if (body.has("left_unlocked")) rotLeftUnlocked = body.optBoolean("left_unlocked", false);
                if (body.has("right_unlocked")) rotRightUnlocked = body.optBoolean("right_unlocked", false);
                boolean changed = hasColRotationBaseline
                        && (rotLeft != prevL || rotRight != prevR
                        || rotLeftUnlocked != prevLU || rotRightUnlocked != prevRU);
                hasColRotationBaseline = true;
                if (changed && !isScreenInteractive()) {
                    maybeWakeFromSleep(clock.elapsedRealtimeMs(), "ARM_ROTATION_MOVED");
                }
                notifyTelemetry(true);

            } else if (msgCode == MSG_ARM_POSITION) {
                // Live Tonal 2 capture confirmed {"position": 1/2, "side": 0/1}
                int side = body.optInt("side", -1);
                int pos = body.optInt("position", -1);
                boolean changed = false;
                if (pos >= 0) {
                    if (side == 0) {
                        changed = hasArmAngleLeftBaseline && angleLeft != pos;
                        angleLeft = pos;
                        hasArmAngleLeftBaseline = true;
                    } else if (side == 1) {
                        changed = hasArmAngleRightBaseline && angleRight != pos;
                        angleRight = pos;
                        hasArmAngleRightBaseline = true;
                    }
                }
                if (changed && !isScreenInteractive()) {
                    maybeWakeFromSleep(clock.elapsedRealtimeMs(), "ARM_ANGLE_MOVED");
                }
                notifyTelemetry(true);

            } else if (msgCode == MSG_BLE_BUTTON_V2) {
                int evCode = body.optInt("button_event", 0);
                if (evCode == 1) { // button press down
                    long now = clock.elapsedRealtimeMs();
                    if (now - lastButtonPressElapsedMs >= BUTTON_DEBOUNCE_MS) {
                        lastButtonPressElapsedMs = now;
                        handleBleButtonDown(now, body);
                    }
                }
            }
        } catch (Throwable t) {
            log.warn("Failed parsing MCB JSON: " + t.getMessage());
        }
    }

    private void handleUncommandedBoardEngage(long now) {
        Events ev = events;
        // Immediate disengage when engages are prohibited (active hold, unverified firmware,
        // shutting down, or no connected WS client) — handles the case where 0x1024 arrives
        // before 0x2003 on a held Smart Handle / Bar press.
        if (shuttingDown.get()) {
            triggerAsyncSafetyDisengage("SHUTDOWN_DISENGAGE", "Board engaged during shutdown");
            return;
        }
        if (isMaintenanceLocked()) {
            triggerAsyncSafetyDisengage("MAINTENANCE_LOCK", "Board engaged while maintenance lock active");
            return;
        }
        if (!isFirmwareVerified()) {
            triggerAsyncSafetyDisengage(
                    "UNVERIFIED_FIRMWARE",
                    firmwareProblem != null ? firmwareProblem : "Board engaged on unverified firmware"
            );
            return;
        }
        if (offTonalStepHeld) {
            triggerAsyncSafetyDisengage("OFF_TONAL_STEP", "Board engaged during off-Tonal step");
            return;
        }
        if (!isScreenInteractive()) {
            maybeWakeFromSleep(now, "ENGAGED_WHILE_ASLEEP");
            triggerAsyncSafetyDisengage("SCREEN_OFF", "Board engaged while display is off");
            return;
        }
        if (ev == null || ev.activeClientCount() == 0) {
            triggerAsyncSafetyDisengage("WS_CLIENT_LOST", "Board engaged with no WebSocket clients connected");
            return;
        }
        // Correlate with an authorized on-screen enableWeight() command BEFORE checking
        // step_load_hold / expected_accessory (those two only hold Smart Handle/Bar buttons).
        if (lastEnableCommandElapsedMs >= 0
                && (now - lastEnableCommandElapsedMs) <= ENABLE_ENGAGE_CORRELATION_MS) {
            commandedEngaged = true;
            lastEnableCommandElapsedMs = -ENABLE_ENGAGE_CORRELATION_MS - 1L;
            uncommandedEngageSinceElapsedMs = -1L;
            updateHeartbeat();
            return;
        }
        if (!profileSyncedToBoard) {
            triggerAsyncSafetyDisengage(
                    "PROFILE_NOT_SYNCED",
                    "Board engaged before bridge synced its target resistance profile"
            );
            return;
        }
        if (isButtonEngageHeld()) {
            String reason = activeHoldReason();
            triggerAsyncSafetyDisengage(reason, "Engaged while button hold active (" + reason + ")");
            return;
        }
        if (lastAllowedHandlePressElapsedMs >= 0
                && (now - lastAllowedHandlePressElapsedMs) <= HANDLE_PRESS_CORRELATION_MS) {
            commandedEngaged = true;
            lastAllowedHandlePressElapsedMs = -HANDLE_PRESS_CORRELATION_MS - 1L;
            uncommandedEngageSinceElapsedMs = -1L;
            updateHeartbeat();
            return;
        }
        // Otherwise wait UNCOMMANDED_LATCH_GRACE_MS for a trailing 0x2003 before disengaging.
        if (uncommandedEngageSinceElapsedMs < 0) {
            uncommandedEngageSinceElapsedMs = now;
        }
    }

    private void handleBleButtonDown(long now, JSONObject body) {
        Events ev = events;
        // Weight was already legitimately engaged -> this press turns WEIGHT OFF; never held.
        if (commandedEngaged && isEngaged()) {
            if (!isScreenInteractive()) {
                maybeWakeFromSleep(now, "HANDLE_WEIGHT_OFF");
            }
            if (ev != null) ev.onHandleEvent("toggle_weight", body);
            return;
        }

        // Pressing a Smart Handle / Bar button while the display is off wakes the screen
        // and explicitly disengages weight so Tahoe T3.0 firmware can never engage blindly.
        if (!isScreenInteractive()) {
            maybeWakeFromSleep(now, "HANDLE_BUTTON");
            triggerAsyncSafetyDisengage("SCREEN_OFF_WAKE", "Woke display from SCREEN_OFF; weight kept OFF");
            return;
        }

        boolean noClients = (ev == null || ev.activeClientCount() == 0);
        // Otherwise this press is attempting to engage (or arrived right after firmware engaged).
        if (shuttingDown.get()
                || isMaintenanceLocked()
                || "FAULT".equals(motorState)
                || !isFirmwareVerified()
                || !profileSyncedToBoard
                || isButtonEngageHeld()
                || noClients) {
            String reason;
            if (shuttingDown.get()) reason = "SHUTDOWN_DISENGAGE";
            else if (isMaintenanceLocked()) reason = "MAINTENANCE_LOCK";
            else if ("FAULT".equals(motorState)) reason = "FAULT_ENGAGE_REFUSED";
            else if (!isFirmwareVerified()) reason = "UNVERIFIED_FIRMWARE";
            else if (!profileSyncedToBoard) reason = "PROFILE_NOT_SYNCED";
            else if (isButtonEngageHeld()) reason = activeHoldReason();
            else reason = "WS_CLIENT_LOST";
            triggerAsyncSafetyDisengage(reason, "Smart Handle/Bar press refused (" + reason + ")");
            return;
        }

        // If firmware already flipped is_racked=false just before this 0x2003 arrived, adopt it now.
        if (!lastIsRacked
                && !commandedEngaged
                && uncommandedEngageSinceElapsedMs >= 0
                && (now - uncommandedEngageSinceElapsedMs) <= HANDLE_PRESS_CORRELATION_MS) {
            commandedEngaged = true;
            lastAllowedHandlePressElapsedMs = -HANDLE_PRESS_CORRELATION_MS - 1L;
            uncommandedEngageSinceElapsedMs = -1L;
            updateHeartbeat();
        } else {
            lastAllowedHandlePressElapsedMs = now;
        }
        if (ev != null) {
            ev.onHandleEvent("toggle_weight", body);
        }
    }

    private String activeHoldReason() {
        if (offTonalStepHeld) return "OFF_TONAL_STEP";
        if (stepLoadHold) return "STEP_LOAD_PENDING";
        return "ACCESSORY_PENDING";
    }

    private void updateInactivityTracking(long now, boolean activeEngaged) {
        if (!activeEngaged) {
            resetInactivityTracking();
            return;
        }
        if (!hasActivityBaseline) {
            lastActivityLeftCm = leftPosCm;
            lastActivityRightCm = rightPosCm;
            hasActivityBaseline = true;
            lastCableActivityElapsedMs = now;
            return;
        }
        boolean moved = Math.abs(leftPosCm - lastActivityLeftCm) >= INACTIVITY_MOVE_THRESHOLD_CM
                || Math.abs(rightPosCm - lastActivityRightCm) >= INACTIVITY_MOVE_THRESHOLD_CM
                || Math.abs(leftVelCmS) >= INACTIVITY_VEL_THRESHOLD_CM_S
                || Math.abs(rightVelCmS) >= INACTIVITY_VEL_THRESHOLD_CM_S;
        if (moved) {
            lastActivityLeftCm = leftPosCm;
            lastActivityRightCm = rightPosCm;
            lastCableActivityElapsedMs = now;
        }
    }

    private void notifyTelemetry(boolean force) {
        Events ev = events;
        if (ev != null) {
            ev.onTelemetryUpdated(force);
        }
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    public String buildHealthJson() {
        try {
            JSONObject h = new JSONObject();
            h.put("status", "ok");
            h.put("state", motorState);
            h.put("mode", "CUSTOM");
            h.put("weight_enabled", weightEnabled);
            h.put("target_weight_lb", targetWeightLb);
            h.put("profile_mode", profileMode);
            h.put("modifier_pct", modifierPct);
            h.put("accessory", activeAccessory);
            h.put("expected_accessory", expectedAccessory == null ? JSONObject.NULL : expectedAccessory);
            h.put("step_load_hold", stepLoadHold);
            h.put("off_tonal_step", offTonalStepHeld);
            h.put("rep_count", repCount);
            h.put("mock_mode", false);
            h.put("allow_motor_commands", true);
            h.put("minimum_resistance_lb", MIN_WEIGHT_LB);
            h.put("maximum_resistance_lb", MAX_WEIGHT_LB);
            h.put("weight_is_per_cable", true);
            h.put("machine_model", "tonal2");
            h.put("machine_model_source", machineModelSource);
            h.put("model_max_per_cable_lb", MAX_WEIGHT_LB);
            h.put("experimental_modes_enabled", false);
            h.put("firmware_verified_by", firmwareVerifiedBy);
            h.put("firmware_problem", firmwareProblem == null ? JSONObject.NULL : firmwareProblem);
            h.put("firmware_version", mcbFirmwareVersion == null ? JSONObject.NULL : mcbFirmwareVersion);
            String boardLabel = (mcbBoardPart != null && mcbBoardRev != null)
                    ? (mcbBoardPart + "_rev" + mcbBoardRev)
                    : mcbBoardPart;
            h.put("board", boardLabel == null ? JSONObject.NULL : boardLabel);
            h.put("profile_echo", new JSONObject()
                    .put("state", profileEchoState)
                    .put("echoed_base_weight_lb", echoedBaseWeightLb)
                    .put("echoed_control_mode", echoedControlMode));
            h.put("composite_modes", true);
            h.put("load_acks", true);
            h.put("maintenance_locked", isMaintenanceLocked());
            h.put("profile_synced", profileSyncedToBoard);
            h.put("supports_native_sleep", isNativeSleepAvailable());
            h.put("screen_interactive", isScreenInteractive());
            h.put("mcb_bound", transport.isBound());
            h.put("mcb_messages", totalMessages.get());
            return h.toString();
        } catch (Throwable t) {
            return "{\"status\":\"ok\",\"mock_mode\":false}";
        }
    }

    public String buildTelemetryJson() {
        try {
            JSONObject t = new JSONObject();
            t.put("type", "telemetry");
            t.put("mode", "CUSTOM");
            t.put("weight_enabled", weightEnabled);
            t.put("target_weight_lb", targetWeightLb);
            t.put("applied_resistance_lb", round1(appliedWeightLb));
            t.put("profile_mode", profileMode);
            t.put("modifier_pct", modifierPct);
            t.put("rep_count", repCount);
            t.put("accessory", activeAccessory);

            JSONObject lc = new JSONObject();
            lc.put("position", round1(leftPosCm));
            lc.put("velocity", round1(leftVelCmS));
            lc.put("load_lb", weightEnabled ? round1(appliedWeightLb) : 0.0);
            t.put("left_cable", lc);

            JSONObject rc = new JSONObject();
            rc.put("position", round1(rightPosCm));
            rc.put("velocity", round1(rightVelCmS));
            rc.put("load_lb", weightEnabled ? round1(appliedWeightLb) : 0.0);
            t.put("right_cable", rc);

            JSONObject arms = new JSONObject();
            JSONObject h = new JSONObject();
            h.put("left", heightLeft);
            h.put("right", heightRight);
            arms.put("height", h);

            JSONObject rot = new JSONObject();
            rot.put("left", rotLeft);
            rot.put("right", rotRight);
            rot.put("left_unlocked", rotLeftUnlocked);
            rot.put("right_unlocked", rotRightUnlocked);
            arms.put("rotation", rot);

            JSONObject ang = new JSONObject();
            ang.put("left", angleLeft);
            ang.put("right", angleRight);
            arms.put("angle", ang);

            t.put("arm_positions", arms);
            t.put("link_lost", !transport.isBound() || !isTelemetryFresh());
            t.put("motor_state", motorState);
            t.put("held_press_confirming", false);
            t.put("motor_base_weight_lb", weightEnabled ? round1(motorBaseWeightLb) : JSONObject.NULL);
            t.put("spotted_weight_lb", weightEnabled ? round1(spottedWeightLb) : JSONObject.NULL);
            t.put("start_point_moved", false);
            return t.toString();
        } catch (Throwable e) {
            return "{\"type\":\"telemetry\"}";
        }
    }

    public String buildDebugMcbJson() {
        try {
            JSONObject d = new JSONObject();
            d.put("mcb_bound", transport.isBound());
            d.put("mcb_state", mcbState.get());
            d.put("motor_state", motorState);
            d.put("weight_enabled", weightEnabled);
            d.put("last_is_racked", lastIsRacked);
            d.put("commanded_engaged", commandedEngaged);
            d.put("maintenance_locked", isMaintenanceLocked());
            d.put("profile_synced", profileSyncedToBoard);
            d.put("firmware_verified_by", firmwareVerifiedBy);
            d.put("firmware_version", mcbFirmwareVersion == null ? JSONObject.NULL : mcbFirmwareVersion);
            d.put("target_weight_lb", targetWeightLb);
            d.put("echoed_base_weight_lb", echoedBaseWeightLb);
            d.put("profile_echo_state", profileEchoState);
            d.put("last_status", lastStatus.get());
            d.put("last_bind_error", lastBindError);
            d.put("total_messages", totalMessages.get());
            long lastMs = lastTelemetryElapsedMs.get();
            d.put("last_telemetry_age_ms", lastMs >= 0 ? (clock.elapsedRealtimeMs() - lastMs) : -1);

            JSONObject counts = new JSONObject();
            for (Map.Entry<String, Long> e : msgTypeCounts.entrySet()) {
                counts.put(e.getKey(), e.getValue());
            }
            d.put("counts_by_type", counts);
            return d.toString(2);
        } catch (Throwable e) {
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    public long currentEpochMillis() {
        return clock.epochMillis();
    }

    public static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
