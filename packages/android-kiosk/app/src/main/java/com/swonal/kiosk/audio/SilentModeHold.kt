package com.swonal.kiosk.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.ContextCompat
import com.swonal.kiosk.net.KioskUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps Silent Mode's hold on the Tonal's DEVICE volume in step with the kiosk state: on while
 * [KioskUiState.silentModeActive] (the active lifter, or a Work-In partner, has Silent Mode on), off otherwise.
 *
 * Run in a process-lifetime scope on `Dispatchers.Main.immediate`, not under an activity's lifecycle: the hold is
 * a side effect on the Tonal's volume, not UI, so a Companion lifter switch applies or releases it whatever screen
 * (another kiosk activity, or the stock Tonal UI) is in front. Immediate, like the kiosk screen's cue collector: a
 * state change made on the main thread reaches the hold before a cue sent through the repository's effects
 * ([com.swonal.kiosk.net.KioskEffect.PlayCue]) after it is played. A direct `SwonalSoundEngine.play()` call isn't
 * ordered by this; none of them changes [KioskUiState.silentModeActive] today.
 */
internal fun CoroutineScope.followSilentMode(states: Flow<KioskUiState>, setHold: (Boolean) -> Unit): Job =
    launch {
        states
            .map { it.silentModeActive }
            .distinctUntilChanged()
            .collect { setHold(it) }
    }

/**
 * The broadcast Android's audio service sends after a stream's volume changes, and its extras. Hidden (`@hide`
 * in [AudioManager]) and undocumented, so named here; the Tonal's Android 6 sends it. If a build never does,
 * the kiosk falls back to what it does without it: the kiosk screen and Swonal dialogs still consume the
 * keys, and every return to the kiosk screen ([DeviceVolumeController.restore]) puts the hold's 0 back.
 */
internal const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
internal const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
internal const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"

/** An extra the broadcast didn't carry. */
internal const val NO_EXTRA = -1

/**
 * Whether a volume change must be undone: Silent Mode holds the Tonal silent ([held]) and `STREAM_MUSIC`,
 * `STREAM_SYSTEM` (the hold puts both at 0) or a stream the broadcast didn't name changed to something other
 * than 0. Silent Mode's own writes are 0s, so they ask for nothing more.
 *
 * On Android 6 the system stream can share its volume with the ring and notification streams (a stream alias),
 * so while held they stay at 0 too: the hold already wrote that 0 when it began, and a raise of it is now undone.
 * Android may switch the ringer mode to silent while held, and back when the hold's release puts the level back.
 */
internal fun raisesHeldVolume(held: Boolean, streamType: Int, index: Int): Boolean =
    held && (
        streamType == AudioManager.STREAM_MUSIC || streamType == AudioManager.STREAM_SYSTEM || streamType == NO_EXTRA
    ) && index != 0

/**
 * One volume-changed broadcast: while Silent Mode holds, a raise is undone ([DeviceVolumeController.reapplySilentHold]
 * puts 0 back, writing a stream only where it differs). Otherwise nothing: no level is adopted or saved, so the
 * kiosk never fights other apps over the volume when Silent Mode is off.
 */
internal fun DeviceVolumeController.undoHeldVolumeChange(streamType: Int, index: Int) {
    if (raisesHeldVolume(state.value.silentHold, streamType, index)) reapplySilentHold()
}

/**
 * Puts Silent Mode's 0 back whenever something raises the Tonal's volume while it holds: a volume key in a
 * window the kiosk doesn't intercept (a popup, a plain alert dialog, the stock Tonal UI) or
 * another app. The kiosk screen and Swonal dialogs consume the keys first; this covers everything else.
 *
 * Exported on purpose: the sender is the system's audio service, and a forged broadcast can only make
 * [DeviceVolumeController.reapplySilentHold] re-apply the hold, which reads the real stream.
 * Registered once, from [com.swonal.kiosk.SwonalApp.onCreate] in the main process, for the app's lifetime (so
 * never unregistered); it runs on the main thread (no handler given), as the controller requires.
 */
internal fun Context.undoVolumeRaisesWhileHeld(controller: DeviceVolumeController) {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            controller.undoHeldVolumeChange(
                streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, NO_EXTRA),
                index = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, NO_EXTRA)
            )
        }
    }
    ContextCompat.registerReceiver(
        this,
        receiver,
        IntentFilter(VOLUME_CHANGED_ACTION),
        ContextCompat.RECEIVER_EXPORTED
    )
}
