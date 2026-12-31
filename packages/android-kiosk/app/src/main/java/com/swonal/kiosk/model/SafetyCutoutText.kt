package com.swonal.kiosk.model

import java.util.Locale

/** What the safety cutout banner says for the daemon's safety_event. Same rules as the web app's `utils/safetyCutoutText.ts`. */
data class SafetyCutoutText(val title: String, val body: String) {
    companion object {
        fun of(event: SafetyEvent): SafetyCutoutText {
            // The motor board let go by itself: said in plain words, not as the reason code
            if (event.reason == "MOTOR_BOARD_WEIGHT_OFF") {
                return SafetyCutoutText(
                    "The motor turned the weight off",
                    if (event.profileMode?.contains("burnout", ignoreCase = true) == true) {
                        "In Burnout, this happens when the handles nearly stop near the bottom of a rep. Let the cable in, then turn the weight on again."
                    } else {
                        "It let go by itself. Let the cable in, then turn the weight on again."
                    }
                )
            }
            val delta = event.delta?.let { String.format(Locale.US, " (Bar Δ %.1f)", it) } ?: ""
            return SafetyCutoutText(
                "SAFETY CUTOUT: ${event.reason}",
                "Resistance safely disabled$delta. Level cables before re-engaging."
            )
        }
    }
}
