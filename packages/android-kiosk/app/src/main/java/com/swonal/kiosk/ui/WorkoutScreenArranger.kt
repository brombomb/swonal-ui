package com.swonal.kiosk.ui

import android.util.Log
import android.view.View
import com.swonal.kiosk.databinding.ActivityKioskBinding
import com.swonal.kiosk.layout.LayoutParseResult
import com.swonal.kiosk.layout.ScreenArrangement
import com.swonal.kiosk.layout.ScreenLayoutCodec
import com.swonal.kiosk.layout.ScreenPart

/**
 * Puts the workout screen in the order a layout file gives. It moves the views the activity already has,
 * so everything bound to them keeps working. A file it can't use changes nothing: `activity_kiosk.xml` is
 * a whole workout screen by itself.
 */
object WorkoutScreenArranger {
    const val STANDARD_ASSET = "layouts/standard.json"
    private const val TAG = "WorkoutScreenArranger"

    /** Only while the screen is being built: rows move, so never with a lifter in front of a shown screen. */
    fun arrange(binding: ActivityKioskBinding, readFile: () -> String) {
        val problem = try {
            when (val parsed = ScreenLayoutCodec.parse(readFile())) {
                is LayoutParseResult.Rejected -> (parsed.problems + parsed.warnings).joinToString(" ")
                is LayoutParseResult.Ok -> when (val drawn = ScreenArrangement.of(parsed.layout).also { parsed.warnings.forEach { Log.i(TAG, it) } }) {
                    is ScreenArrangement.Result.NotYet -> drawn.reason
                    is ScreenArrangement.Result.Parts -> {
                        binding.mainColumn.arrange(drawn.order.map { binding.view(it) })
                        null
                    }
                }
            }
        } catch (e: java.io.IOException) {
            e.toString()
        }
        if (problem != null) Log.w(TAG, "Layout not used: $problem")
    }

    private fun ActivityKioskBinding.view(part: ScreenPart): View = when (part) {
        ScreenPart.PROGRAM -> programStrip
        ScreenPart.EXERCISE_AND_SETUP -> exerciseSetupStage
        ScreenPart.PROGRESS -> routineProgressStrip
        ScreenPart.SET_DECK -> setControlDeck
        ScreenPart.TELEMETRY -> telemetrySlot
        ScreenPart.LOAD_STAGE -> centerLoadStage
        ScreenPart.FOOTER -> footerRow
        ScreenPart.DOCK -> musicDock
    }
}
