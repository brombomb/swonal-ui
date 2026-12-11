package com.swonal.kiosk.ui

import android.content.Context
import android.view.KeyEvent
import android.widget.Toast
import androidx.annotation.MainThread
import com.swonal.kiosk.model.SilentMode

/**
 * What the kiosk's volume controls do while Silent Mode holds the Tonal silent: they are locked, and a tap
 * or a volume key shows [SilentMode.LOCKED_MESSAGE]. One toast at a time, so repeated taps replace it
 * instead of queueing several.
 */
internal object SilentModeNotice {

    /** Dimming of a volume bar Silent Mode locks (the music transport's disconnected look). */
    const val LOCKED_CONTROL_ALPHA = 0.40f

    private var toast: Toast? = null

    fun isVolumeKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    /** Shows the locked message once per key press (not on key-up or auto-repeat). */
    @MainThread
    fun showForKey(context: Context, event: KeyEvent) {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) show(context)
    }

    @MainThread
    fun show(context: Context) {
        toast?.cancel()
        toast = Toast.makeText(context.applicationContext, SilentMode.LOCKED_MESSAGE, Toast.LENGTH_SHORT)
            .also { it.show() }
    }
}
