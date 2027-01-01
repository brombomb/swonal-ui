package com.swonal.mcbbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android Foreground Service that binds to Tonal 2's preinstalled
 * {@code com.riptlabs.mcb.service/com.riptlabs.common.mcb.RiptMcbService} over Binder IPC and
 * exposes the loopback-only ({@code 127.0.0.1:8765}) Swonal daemon protocol via
 * {@link McbBridgeCore} and {@link LocalWsServer}.
 */
public class McbBridgeService extends Service {
    private static final String TAG = "SwonalMcbBridge";
    private static final String CHANNEL_ID = "swonal_mcb_bridge";
    public static final String EXTRA_LAUNCH_KIOSK = "launch_kiosk";
    public static final String EXTRA_CONFIGURE_SWONAL_SLOT = "configure_swonal_slot";

    private static final String MCB_PKG = "com.riptlabs.mcb.service";
    private static final String MCB_CLS = "com.riptlabs.common.mcb.RiptMcbService";
    private static final String DESC_SERVICE = "com.riptlabs.common.mcb.IRiptMcbService";
    private static final String DESC_LISTENER = "com.riptlabs.common.mcb.IRiptMcbServiceListener";

    // Verified from MCBServiceElite classes.dex Stub static fields:
    private static final int TX_GET_STATE = 2;
    private static final int TX_MESSAGE_SEND = 3;
    private static final int TX_ADD_LISTENER = 4;
    private static final int TX_REMOVE_LISTENER = 5;
    private static final int TX_ADD_LISTENER_WITH_NAME = 7;

    private static final int CB_ON_STATUS_CHANGED = 1;
    private static final int CB_ON_MESSAGE_RECV = 2;

    private static final long REBIND_RETRY_MS = 3000L;

    private volatile IBinder mcbBinder = null;
    private final AtomicBoolean bindingRegistered = new AtomicBoolean(false);
    private final AtomicBoolean serviceBound = new AtomicBoolean(false);
    private final AtomicBoolean listenerRegistered = new AtomicBoolean(false);
    private volatile boolean destroyed = false;

    private final ExecutorService cmdExecutor = Executors.newSingleThreadExecutor();
    private ScheduledExecutorService watchdogTimer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private McbBridgeCore core;
    private LocalWsServer wsServer;

    private final BridgeLogger logger = new BridgeLogger() {
        @Override
        public void info(String message) {
            Log.i(TAG, message);
        }

        @Override
        public void warn(String message) {
            Log.w(TAG, message);
        }

        @Override
        public void error(String message, Throwable error) {
            if (error != null) Log.e(TAG, message, error);
            else Log.e(TAG, message);
        }
    };

    private final Binder listenerBinder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESC_LISTENER);
                return true;
            }
            if (code == CB_ON_STATUS_CHANGED) {
                data.enforceInterface(DESC_LISTENER);
                int status = data.readInt();
                if (core != null) core.setLastStatus(status);
                Log.i(TAG, "MCB onStatusChanged: " + status);
                reply.writeNoException();
                return true;
            }
            if (code == CB_ON_MESSAGE_RECV) {
                data.enforceInterface(DESC_LISTENER);
                String jsonStr = data.readString();
                reply.writeNoException();
                if (core != null) core.handleMcbMessage(jsonStr);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            mcbBinder = service;
            serviceBound.set(true);
            listenerRegistered.set(false);
            Log.i(TAG, "Bound to RiptMcbService");
            initializeBoundService(service);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            serviceBound.set(false);
            listenerRegistered.set(false);
            mcbBinder = null;
            if (core != null) core.onTransportDisconnected();
            scheduleRebind();
        }
    };

    private final Runnable rebindRunnable = () -> {
        if (destroyed) return;
        if (!serviceBound.get() || mcbBinder == null) {
            bindMcbService();
        } else if (!listenerRegistered.get()) {
            initializeBoundService(mcbBinder);
        }
    };

    private void initializeBoundService(IBinder service) {
        if (destroyed || service == null) return;
        try {
            int st = callGetState(service);
            if (core != null) core.setMcbState(st);
            Log.i(TAG, "RiptMcbService.getState() = " + st);
            callAddListener(service);
            listenerRegistered.set(true);
            if (core != null) {
                core.setLastBindError("");
                core.onTransportConnected();
            }
            Log.i(TAG, "Registered IRiptMcbServiceListener");
        } catch (Throwable t) {
            listenerRegistered.set(false);
            if (core != null) core.setLastBindError(t.toString());
            Log.e(TAG, "Error registering listener (will retry): " + t, t);
            scheduleRebind();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startAsForeground();

        McbBridgeCore.Transport transport = new McbBridgeCore.Transport() {
            @Override
            public boolean isBound() {
                return serviceBound.get() && listenerRegistered.get() && mcbBinder != null;
            }

            @Override
            public boolean sendJson(String jsonPayload) throws Exception {
                return callMessageSend(jsonPayload);
            }
        };

        McbBridgeCore.Clock clock = new McbBridgeCore.Clock() {
            @Override
            public long elapsedRealtimeMs() {
                return SystemClock.elapsedRealtime();
            }

            @Override
            public long epochMillis() {
                return System.currentTimeMillis();
            }

            @Override
            public void sleepMs(long ms) throws InterruptedException {
                Thread.sleep(ms);
            }
        };

        core = new McbBridgeCore(transport, clock, null, logger);
        core.setMaintenanceLockStore(createMaintenanceLockStore());
        core.restoreMaintenanceLock();
        final ComponentName sleepAdminComponent = new ComponentName(this, SleepAdminReceiver.class);
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() {
                DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
                return dpm != null && dpm.isAdminActive(sleepAdminComponent);
            }

            @Override
            public boolean sleepNow() {
                DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
                if (dpm == null || !dpm.isAdminActive(sleepAdminComponent)) {
                    return false;
                }
                try {
                    dpm.lockNow();
                    return true;
                } catch (SecurityException se) {
                    Log.w(TAG, "DevicePolicyManager.lockNow() denied: " + se.getMessage());
                    return false;
                }
            }

            @Override
            public boolean isScreenInteractive() {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                return pm == null || pm.isInteractive();
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean wakeScreen(String reason) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm == null) {
                    return false;
                }
                try {
                    PowerManager.WakeLock wl = pm.newWakeLock(
                            PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                    | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                    | PowerManager.ON_AFTER_RELEASE,
                            "SwonalMcbBridge:WakeScreen"
                    );
                    wl.setReferenceCounted(false);
                    wl.acquire(1500L);
                    return true;
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to wake screen (" + reason + "): " + t.getMessage());
                    return false;
                }
            }
        });
        wsServer = new LocalWsServer(core, LocalWsServer.DEFAULT_PORT, logger);
        core.setEvents(new McbBridgeCore.Events() {
            @Override
            public void onTelemetryUpdated(boolean force) {
                if (wsServer != null) wsServer.broadcastTelemetry(force);
            }

            @Override
            public void onHandleEvent(String action, JSONObject body) {
                if (wsServer != null) wsServer.broadcastHandleEvent(action, body);
            }

            @Override
            public void onSafetyEvent(String reason, String source, String message) {
                if (wsServer != null) wsServer.broadcastSafetyEvent(reason, source, message);
            }

            @Override
            public int activeClientCount() {
                return wsServer == null ? 0 : wsServer.clientCount();
            }

            @Override
            public void scheduleAsyncSafetyDisengage(String reason, String message) {
                cmdExecutor.submit(() -> core.executeAsyncSafetyDisengage(reason, message));
            }
        });

        wsServer.start();
        bindMcbService();
        startWatchdog();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.hasExtra(EXTRA_CONFIGURE_SWONAL_SLOT)) {
            String slot = intent.getStringExtra(EXTRA_CONFIGURE_SWONAL_SLOT);
            if (BootReceiver.saveConfiguredSlot(this, slot)) {
                Log.i(TAG, "Saved configured Swonal boot slot: " + slot);
            } else {
                Log.w(TAG, "Ignored invalid configure_swonal_slot extra: " + slot);
            }
        }
        if (!serviceBound.get() || mcbBinder == null) {
            bindMcbService();
        } else if (!listenerRegistered.get()) {
            initializeBoundService(mcbBinder);
        }
        if (intent != null && intent.getBooleanExtra(EXTRA_LAUNCH_KIOSK, false)) {
            mainHandler.postDelayed(() -> {
                try {
                    Intent kiosk = new Intent();
                    kiosk.setComponent(new ComponentName("com.swonal.kiosk", "com.swonal.kiosk.ui.MainActivity"));
                    kiosk.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    startActivity(kiosk);
                    Log.i(TAG, "Launched com.swonal.kiosk/.ui.MainActivity from McbBridgeService");
                } catch (Throwable t) {
                    Log.e(TAG, "Failed launching Swonal Kiosk: " + t, t);
                }
            }, 2000L);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        // Stop accepting WebSocket commands first, then enter shutdown under cmdLock so no
        // in-flight enable_weight can race past the teardown WEIGHT OFF decision.
        if (wsServer != null) wsServer.stop();
        if (watchdogTimer != null) watchdogTimer.shutdownNow();

        final boolean needsDisengage = (core != null) && core.beginShutdown();
        final IBinder binderSnapshot = mcbBinder;
        if (needsDisengage && binderSnapshot != null) {
            // Keep listener and Binder transport active on a background thread until fresh board
            // telemetry confirms WEIGHT OFF (or bounded timeout expires), never blocking main.
            cmdExecutor.submit(() -> {
                try {
                    boolean confirmed = core.disableWeightConfirmed("SERVICE_DESTROY");
                    if (!confirmed) {
                        Log.e(TAG, "Teardown WEIGHT OFF not confirmed on first attempt; retrying once");
                        core.disableWeightConfirmed("SERVICE_DESTROY_RETRY");
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Teardown WEIGHT OFF failed: " + t, t);
                } finally {
                    finishBinderTeardown(binderSnapshot);
                    cmdExecutor.shutdown();
                }
            });
        } else {
            finishBinderTeardown(binderSnapshot);
            cmdExecutor.shutdownNow();
        }
        super.onDestroy();
    }

    private void finishBinderTeardown(IBinder binderSnapshot) {
        try {
            if (binderSnapshot != null && listenerRegistered.getAndSet(false)) {
                callRemoveListener(binderSnapshot);
            }
        } catch (Throwable ignored) {}
        serviceBound.set(false);
        try {
            if (bindingRegistered.getAndSet(false)) {
                getApplicationContext().unbindService(serviceConn);
            }
        } catch (Throwable ignored) {}
        mcbBinder = null;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startAsForeground() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Swonal MCB Bridge", NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
            Notification n = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("Swonal MCB Bridge (Tonal 2)")
                    .setContentText("Loopback 127.0.0.1:8765 — safety watchdogs active")
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .build();
            startForeground(101, n);
        }
    }

    private void startWatchdog() {
        watchdogTimer = Executors.newSingleThreadScheduledExecutor();
        watchdogTimer.scheduleAtFixedRate(() -> {
            if (core != null) core.runSafetyWatchdogTick();
        }, 200, 100, TimeUnit.MILLISECONDS);
    }

    private void scheduleRebind() {
        if (destroyed) return;
        mainHandler.removeCallbacks(rebindRunnable);
        mainHandler.postDelayed(rebindRunnable, REBIND_RETRY_MS);
    }

    private void bindMcbService() {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(MCB_PKG, MCB_CLS));
            boolean ok = getApplicationContext().bindService(intent, serviceConn, Context.BIND_AUTO_CREATE);
            if (ok) {
                bindingRegistered.set(true);
            }
            Log.i(TAG, "bindService(RiptMcbService) returned " + ok);
            if (!ok) {
                if (core != null) core.setLastBindError("bindService returned false");
                scheduleRebind();
            }
        } catch (Throwable t) {
            if (core != null) core.setLastBindError(t.toString());
            Log.e(TAG, "bindService threw: " + t, t);
            scheduleRebind();
        }
    }

    private int callGetState(IBinder service) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            service.transact(TX_GET_STATE, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private boolean callMessageSend(String jsonStr) throws RemoteException {
        IBinder svc = mcbBinder;
        if (svc == null || !serviceBound.get()) {
            throw new RemoteException("RiptMcbService not bound");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            data.writeString(jsonStr);
            svc.transact(TX_MESSAGE_SEND, data, reply, 0);
            reply.readException();
            return reply.readInt() != 0;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void callAddListener(IBinder service) throws RemoteException {
        try {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SERVICE);
                data.writeStrongBinder(listenerBinder);
                data.writeString("SwonalMcbBridge");
                service.transact(TX_ADD_LISTENER_WITH_NAME, data, reply, 0);
                reply.readException();
                return;
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (Throwable t) {
            Log.w(TAG, "addServiceListenerWithName failed, falling back: " + t);
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            data.writeStrongBinder(listenerBinder);
            service.transact(TX_ADD_LISTENER, data, reply, 0);
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private McbBridgeCore.MaintenanceLockStore createMaintenanceLockStore() {
        final File lockFile = new File(getFilesDir(), "swonal-maintenance-lock.json");
        final File tmpFile = new File(getFilesDir(), "swonal-maintenance-lock.json.tmp");
        return new McbBridgeCore.MaintenanceLockStore() {
            @Override
            public McbBridgeCore.MaintenanceLockRecord load() throws Exception {
                if (!lockFile.exists()) return null;
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(new FileInputStream(lockFile), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONObject obj = new JSONObject(sb.toString());
                String bootId = obj.isNull("boot_id") ? null : obj.optString("boot_id", null);
                long untilMs = obj.getLong("until_elapsed_ms");
                return new McbBridgeCore.MaintenanceLockRecord(bootId, untilMs);
            }

            @Override
            public boolean save(McbBridgeCore.MaintenanceLockRecord record) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("boot_id", record.bootId == null ? JSONObject.NULL : record.bootId);
                    obj.put("until_elapsed_ms", record.untilElapsedMs);
                    byte[] bytes = obj.toString().getBytes(StandardCharsets.UTF_8);
                    try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                        fos.write(bytes);
                        fos.flush();
                        fos.getFD().sync();
                    }
                    if (!tmpFile.renameTo(lockFile)) {
                        if (lockFile.exists()) lockFile.delete();
                        return tmpFile.renameTo(lockFile);
                    }
                    return true;
                } catch (Throwable t) {
                    Log.w(TAG, "Failed persisting maintenance lock: " + t.getMessage());
                    return false;
                }
            }

            @Override
            public boolean clear() {
                try {
                    boolean ok = true;
                    if (tmpFile.exists()) tmpFile.delete();
                    if (lockFile.exists()) ok = lockFile.delete();
                    return ok;
                } catch (Throwable t) {
                    Log.w(TAG, "Failed clearing maintenance lock: " + t.getMessage());
                    return false;
                }
            }

            @Override
            public String currentBootId() {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(
                                new FileInputStream("/proc/sys/kernel/random/boot_id"),
                                StandardCharsets.US_ASCII))) {
                    String line = br.readLine();
                    return (line != null && !line.trim().isEmpty()) ? line.trim() : null;
                } catch (Throwable ignored) {
                    return null;
                }
            }
        };
    }

    private void callRemoveListener(IBinder service) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_SERVICE);
            data.writeStrongBinder(listenerBinder);
            service.transact(TX_REMOVE_LISTENER, data, reply, 0);
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
