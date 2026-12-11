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
 * Run in a process-lifetime scope on the main thread, not under an activity's lifecycle: the hold is a side
 * effect on the Tonal's volume, not UI, so a Companion lifter switch applies or releases it whatever screen
 * (another kiosk activity, or the stock Tonal UI) is in front.
 */
internal fun CoroutineScope.followSilentMode(states: Flow<KioskUiState>, setHold: (Boolean) -> Unit): Job =
    launch {
        states
            .map { it.silentModeActive }
            .distinctUntilChanged()
            .collect { setHold(it) }
    }

/** Android's broadcast after a stream's volume changes (hidden in [AudioManager], unchanged since API 9). */
internal const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
internal const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
internal const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"

/**
 * Whether a volume change must be undone: Silent Mode holds the Tonal silent ([held]) and the music or system
 * stream went above 0. Silent Mode's own write sets 0, which needs nothing, so undoing never loops.
 */
internal fun raisesHeldVolume(held: Boolean, streamType: Int, index: Int): Boolean =
    held && index > 0 && (streamType == AudioManager.STREAM_MUSIC || streamType == AudioManager.STREAM_SYSTEM)

/**
 * Puts Silent Mode's 0 back whenever something raises the Tonal's volume while it holds: a volume key in a
 * window the kiosk doesn't intercept (a popup, a plain alert dialog, the web view, the stock Tonal UI) or
 * another app. The kiosk screen and Swonal dialogs consume the keys first; this covers everything else.
 *
 * Exported on purpose: the sender is the system's audio service, and a forged broadcast can only make
 * [DeviceVolumeController.adoptCurrentLevel] re-apply the hold, which reads the real stream.
 * The receiver runs on the main thread (no handler given), as the controller requires.
 */
internal fun Context.undoVolumeRaisesWhileHeld(controller: DeviceVolumeController): BroadcastReceiver {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            val index = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, 0)
            if (raisesHeldVolume(controller.state.value.silentHold, stream, index)) {
                // While held this only puts 0 back on the streams; nothing is saved.
                controller.adoptCurrentLevel()
            }
        }
    }
    ContextCompat.registerReceiver(
        this,
        receiver,
        IntentFilter(VOLUME_CHANGED_ACTION),
        ContextCompat.RECEIVER_EXPORTED
    )
    return receiver
}
