package com.swonal.kiosk.achievements

import com.swonal.kiosk.net.SwonalPreferences

/**
 * Whether awards show: wherever the new History is the History. For now that follows History's own
 * switch, the "Try new History" preview ([SwonalPreferences.tryNewHistory], default off); once the new
 * History is the only History, this returns true. Every awards surface asks here, at the moment it
 * would show or compute something, so turning the preview off hides awards at once and callers never
 * change when the switch goes away.
 */
object AwardsGate {
    fun enabled(prefs: SwonalPreferences): Boolean = prefs.tryNewHistory
}
