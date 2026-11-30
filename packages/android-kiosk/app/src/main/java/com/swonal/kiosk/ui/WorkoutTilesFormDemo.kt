package com.swonal.kiosk.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import androidx.appcompat.widget.AppCompatTextView
import com.swonal.kiosk.databinding.ActivityKioskBinding

/** Keeps the existing restore button's click and press feedback during ordinary taps. */
class WorkoutTilesRestoreText(context: Context, attrs: AttributeSet?) : AppCompatTextView(context, attrs) {
    private var swipe: WorkoutTilesSwipe? = null

    internal fun enableRestoreSwipe(profile: () -> String) {
        swipe = WorkoutTilesSwipe(this, restore = true, profile = profile) { { performClick(); Unit } }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        swipe?.dispatch(event) { super.dispatchTouchEvent(it) } ?: super.dispatchTouchEvent(event)
}

fun ActivityKioskBinding.bindFormDemoTile(profile: () -> String, setShown: (Boolean) -> Unit) {
    btnCloseFormDemo.setOnClickListener { setShown(false) }
    btnRestoreFormDemo.setOnClickListener { setShown(true) }
    formDemoCard.onTileSwipe(profile) { { setShown(false) } }
    btnRestoreFormDemo.enableRestoreSwipe(profile)
}
