package com.swonal.kiosk.util

import android.content.Context
import android.content.pm.PackageManager
import com.swonal.kiosk.receiver.BootPlanner

/**
 * Instant root-backed control to disable or re-enable the stock Tonal UI and motor service
 * packages on a rooted Tonal V1 (`pm disable` persists across reboots).
 */
object StockTonalControl {
    const val STOCK_LAUNCHER_PACKAGE = "com.tonal.tonallauncher"

    val DISABLE_NOW_CMD: String =
        "${BootPlanner.EXIT_TONAL_KIOSK} 2>/dev/null || true; " +
            "${BootPlanner.DISABLE_STOCK_APPS}; " +
            "pm disable $STOCK_LAUNCHER_PACKAGE 2>/dev/null || true; " +
            "am force-stop $STOCK_LAUNCHER_PACKAGE 2>/dev/null || true; " +
            "pm disable ${BootPlanner.MCB_SERVICE_PACKAGE} 2>/dev/null || true; " +
            "am force-stop ${BootPlanner.MCB_SERVICE_PACKAGE} 2>/dev/null || true"

    val ENABLE_NOW_CMD: String =
        "${BootPlanner.ENABLE_STOCK_APPS}; " +
            "pm enable $STOCK_LAUNCHER_PACKAGE 2>/dev/null || true; " +
            "pm enable ${BootPlanner.MCB_SERVICE_PACKAGE} 2>/dev/null || true"

    fun commandFor(disabled: Boolean): String = if (disabled) DISABLE_NOW_CMD else ENABLE_NOW_CMD

    /**
     * Checks Android's package state for the stock Tonal UI app, falling back to [fallbackPref]
     * if the package is not installed on this device (e.g., emulator/dev tablet).
     */
    fun isStockTonalDisabled(context: Context, fallbackPref: Boolean): Boolean {
        return try {
            val state = context.packageManager.getApplicationEnabledSetting(BootPlanner.STOCK_APP_PACKAGE)
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        } catch (_: IllegalArgumentException) {
            // Package not installed on this device
            fallbackPref
        } catch (_: Throwable) {
            fallbackPref
        }
    }

    /**
     * Runs `pm disable` / `pm enable` as root on [kotlinx.coroutines.Dispatchers.IO].
     * Returns `true` if root executed cleanly (exitCode == 0).
     */
    suspend fun applyDisabled(disabled: Boolean): RootShell.CommandResult =
        RootShell.run(commandFor(disabled))
}
