package com.swonal.kiosk.heartrate

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Brings Android's own Bluetooth pairing confirmation to the front over the kiosk.
 *
 * On Android 6.0 the system sends `PAIRING_REQUEST` to the Settings app's `BluetoothPairingRequest`
 * receiver, which shows its `BluetoothPairingDialog` only if Bluetooth settings were on screen (or
 * discovering) in the last minute; otherwise it posts a status-bar notification, which the kiosk
 * hides. Nobody confirms, and the pairing fails after 30 s.
 *
 * The dialog itself is an exported activity (it has a `PAIRING_REQUEST` intent filter and no
 * permission; checked in the Tonal's Settings build), it reads only the device, the pairing
 * variant and the key from its intent, and it confirms the pairing from the Settings app (which
 * holds `BLUETOOTH_PRIVILEGED`). So the kiosk can start it directly with the extras of the
 * request it received. The dialog closes itself when the bond completes or fails, and opens in a
 * task of its own (Settings uses an empty task affinity), so the kiosk is underneath again
 * afterwards. No root, no extra permission.
 */
object SettingsPairingPrompt {
    private const val TAG = "HrPairingPrompt"
    const val SETTINGS_PACKAGE = "com.android.settings"
    const val DIALOG_CLASS = "com.android.settings.bluetooth.BluetoothPairingDialog"

    /**
     * Starts the Settings pairing dialog for [device]. Returns false (and starts nothing) when the
     * variant/key wouldn't show anything, the dialog isn't there or isn't exported, or the start
     * fails.
     */
    fun launch(context: Context, device: BluetoothDevice, variant: Int, key: Int?): Boolean {
        if (!HrPairingPromptSpec.canShow(variant, key)) {
            Log.w(TAG, "pairing variant $variant (key ${key != null}) can't be shown; not launching")
            return false
        }
        val intent = Intent(BluetoothDevice.ACTION_PAIRING_REQUEST).apply {
            component = ComponentName(SETTINGS_PACKAGE, DIALOG_CLASS)
            putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            putExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, variant)
            if (key != null && HrPairingPromptSpec.needsKey(variant)) {
                putExtra(BluetoothDevice.EXTRA_PAIRING_KEY, key)
            }
            // CLEAR_TASK: the dialog reads its extras only in onCreate, so an earlier one still open
            // would otherwise come forward with the old request.
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        }
        val info = runCatching {
            context.packageManager.getActivityInfo(intent.component!!, 0)
        }.getOrNull()
        if (info == null || !info.exported || !info.enabled) {
            Log.w(TAG, "Settings pairing dialog not available (found=${info != null})")
            return false
        }
        return runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "couldn't start the pairing dialog", it) }
            .isSuccess
    }

    /**
     * Stops a pairing in progress (hidden `BluetoothDevice.cancelBondProcess()`, which needs only
     * `BLUETOOTH_ADMIN` on Android 6; no hidden-API limits before Android 9). The Settings dialog
     * then closes itself (it listens for the bond going back to "none").
     */
    @SuppressLint("DiscouragedPrivateApi")
    fun cancelPairing(device: BluetoothDevice): Boolean = runCatching {
        BluetoothDevice::class.java.getMethod("cancelBondProcess").invoke(device) as? Boolean ?: false
    }.onFailure { Log.w(TAG, "cancelBondProcess failed", it) }.getOrDefault(false)
}
