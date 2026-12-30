package com.swonal.kiosk.heartrate

/** What the top-bar heart rate button says: two short lines, so its width never changes. */
data class HeartRateButtonContent(val text: String, val description: String, val alert: Boolean = false) {
    companion object {
        fun of(live: HeartRateLiveSnapshot?, ble: HeartRateStatus): HeartRateButtonContent {
            if (live != null) {
                return HeartRateButtonContent(
                    "♥ ${live.bpm}\nZ${live.zone}",
                    "Heart rate ${live.bpm} BPM, zone ${live.zone} ${live.zoneName}"
                )
            }
            val sensor = ble.sensorName ?: "wearable"
            return when (ble.connection) {
                HeartRateConnection.SCANNING -> HeartRateButtonContent("♥\nScan", "Heart rate: scanning for a wearable")
                HeartRateConnection.CONNECTING -> HeartRateButtonContent("♥\n…", "Heart rate: connecting to $sensor")
                HeartRateConnection.BONDING -> HeartRateButtonContent("♥\nPair", "Heart rate: confirm pairing on $sensor")
                HeartRateConnection.STREAMING -> HeartRateButtonContent("♥\nWait", "Heart rate: waiting for a reading from $sensor")
                HeartRateConnection.IDLE -> if (ble.failed) {
                    HeartRateButtonContent("♥\n!", "Heart rate: ${ble.message}", alert = true)
                } else {
                    HeartRateButtonContent("♥\n--", "Heart rate: no wearable connected")
                }
            }
        }
    }
}
