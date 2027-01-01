package com.swonal.mcbbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Slot-aware boot receiver: automatically starts {@link McbBridgeService} and launches Swonal Kiosk
 * ONLY on the configured Swonal A/B slot (default {@code _a}). Remains a complete no-op when booted
 * into the untouched Stock Tonal fallback slot.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "SwonalMcbBridge";
    private static final String PREFS_NAME = "swonal_mcb_bridge";
    private static final String KEY_SWONAL_SLOT = "swonal_slot";
    public static final String DEFAULT_SWONAL_SLOT = "_a";

    @Override
    public void onReceive(final Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)) return;

        String currentSlot = readSlotSuffix();
        String targetSlot = readConfiguredSlot(context);
        Log.i(TAG, "BOOT_COMPLETED received on slot_suffix=" + currentSlot + " (target=" + targetSlot + ")");
        if (!shouldStartForSlot(currentSlot, targetSlot)) {
            Log.i(TAG, "Slot " + currentSlot + " does not match configured Swonal slot " + targetSlot
                    + " — leaving Stock Tonal untouched.");
            return;
        }

        try {
            Intent svc = new Intent(context, McbBridgeService.class);
            svc.putExtra(McbBridgeService.EXTRA_LAUNCH_KIOSK, true);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
            Log.i(TAG, "Started McbBridgeService on boot (launch_kiosk=true)");
        } catch (Throwable t) {
            Log.e(TAG, "Failed starting McbBridgeService on boot: " + t, t);
        }
    }

    /** Pure decision helper for JVM unit tests: only exact valid A/B slot matches start Swonal. */
    static boolean shouldStartForSlot(String currentSlot, String configuredSlot) {
        if (!isValidSlotSuffix(currentSlot) || !isValidSlotSuffix(configuredSlot)) {
            return false;
        }
        return configuredSlot.equals(currentSlot);
    }

    static boolean isValidSlotSuffix(String slot) {
        return "_a".equals(slot) || "_b".equals(slot);
    }

    static String readConfiguredSlot(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String saved = prefs.getString(KEY_SWONAL_SLOT, DEFAULT_SWONAL_SLOT);
            return isValidSlotSuffix(saved) ? saved : DEFAULT_SWONAL_SLOT;
        } catch (Throwable t) {
            return DEFAULT_SWONAL_SLOT;
        }
    }

    static boolean saveConfiguredSlot(Context context, String slot) {
        if (!isValidSlotSuffix(slot)) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.edit().putString(KEY_SWONAL_SLOT, slot).commit();
    }

    private static String readSlotSuffix() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", "ro.boot.slot_suffix"});
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = br.readLine();
                return line == null ? "" : line.trim();
            }
        } catch (Throwable t) {
            return "";
        }
    }
}
