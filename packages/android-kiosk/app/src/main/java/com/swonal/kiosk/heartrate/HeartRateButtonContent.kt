package com.swonal.kiosk.heartrate

/**
 * What the top-bar heart rate button says: one line of at most [MAX_CHARS] characters, or [MAX_CHARS_COMPACT] in the
 * compact form (more than one lifter: their chips need the room), so it always fits its fixed width. The text from
 * [smallFrom] on is drawn smaller than the BPM before it.
 */
data class HeartRateButtonContent(
    val text: String, val description: String, val alert: Boolean = false, val smallFrom: Int = 0
) {
    companion object {
        const val MAX_CHARS = 14
        const val MAX_CHARS_COMPACT = 8

        fun of(live: HeartRateLiveSnapshot?, ble: HeartRateStatus, compact: Boolean = false): HeartRateButtonContent {
            if (live != null) {
                val bpm = "♥ ${live.bpm}"
                return HeartRateButtonContent(
                    if (compact) "$bpm Z${live.zone}" else "$bpm BPM · Z${live.zone}",
                    "Heart rate ${live.bpm} BPM, zone ${live.zone} ${live.zoneName}",
                    smallFrom = bpm.length
                )
            }
            val sensor = ble.sensorName ?: "wearable"
            fun words(full: String, short: String) = "♥ " + if (compact) short else full
            return when (ble.connection) {
                HeartRateConnection.SCANNING -> HeartRateButtonContent(words("Scanning…", "Scan"), "Heart rate: scanning for a wearable")
                HeartRateConnection.CONNECTING -> HeartRateButtonContent(words("Connecting…", "…"), "Heart rate: connecting to $sensor")
                HeartRateConnection.BONDING -> HeartRateButtonContent(words("Pairing…", "Pair"), "Heart rate: confirm pairing on $sensor")
                HeartRateConnection.STREAMING -> HeartRateButtonContent(words("Waiting…", "Wait"), "Heart rate: waiting for a reading from $sensor")
                HeartRateConnection.IDLE -> if (ble.failed) {
                    HeartRateButtonContent(words("Tap to retry", "Retry"), "Heart rate: ${ble.message}", alert = true)
                } else {
                    HeartRateButtonContent(words("Connect", "--"), "Heart rate: no wearable connected")
                }
            }
        }
    }
}
