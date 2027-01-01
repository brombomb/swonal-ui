package com.swonal.mcbbridge;

import android.app.admin.DeviceAdminReceiver;

/**
 * Minimal least-privilege ({@code force-lock} only) DeviceAdminReceiver enabling
 * {@link McbBridgeService} to put Tonal 2's display into real Android {@code SCREEN_OFF}
 * via {@code DevicePolicyManager.lockNow()} without requiring root at runtime.
 *
 * <p>Real {@code SCREEN_OFF} delivers {@code android.intent.action.SCREEN_OFF} to
 * {@code com.riptlabs.mcb.service} ({@code MCBServiceElite}), spinning down the Tahoe T3.0
 * motor-board fans while keeping the internal SPI link and loopback bridge alive.
 */
public class SleepAdminReceiver extends DeviceAdminReceiver {
}
