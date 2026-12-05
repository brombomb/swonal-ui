# Wearable Heart Rate Monitoring & Syncing

Swonal supports real-time heart rate monitoring (live BPM, color-coded 5-zone model, post-workout summaries, and Kiosk ↔ Server-App sync) using a **generic-first** design built on the standard **Bluetooth SIG Heart Rate Service (`0x180D` / `0x2A37`)** plus an optional HTTP/WebSocket ingest endpoint for phone/watch companion bridges.

## Supported Wearables & Sensors

### Google Pixel Watch (Wear OS — Pixel Watch 2 / 3 / 4 / 5)
Pixel Watch natively broadcasts standard BLE Heart Rate (`0x180D`):
1. On your Pixel Watch, open **Connected Fitness** (quick settings or Fitbit Exercise settings) and turn on **Heart rate sharing**.
2. On the Tonal Kiosk (with weight **OFF**), tap the **♥ Heart Rate** pill → **Scan Wearables**.
3. Tap your Pixel Watch in the list. If prompted on the watch to confirm Bluetooth pairing, accept it — Swonal automatically retries subscribing to `0x2A37` once bonded and remembers your watch for one-tap **Reconnect**.

> **Android 6.0 (Tonal V1) Note:** BLE scanning on API 23 requires Android Location to be turned on and the Location permission granted. Swonal uses `BluetoothDevice.TRANSPORT_LE` when connecting so dual-mode watches like Pixel Watch connect reliably without GATT 133 errors.

### Apple Watch (watchOS)
watchOS does not natively broadcast BLE `0x180D`, so use either:
- **BLE Broadcaster app** (recommended): Run an app such as **HeartCast**, **ECHO**, or **BlueHeart** on Apple Watch + iPhone, then tap **Scan Wearables** on the Kiosk.
- **HTTP Push API** (optional bridge): Push live BPM samples directly to `POST /api/heart-rate` on the Kiosk or Server-App.

### Chest Straps & Fitness Watches
Standard BLE `0x180D` sensors (Polar H10/Verity Sense, Garmin HRM-Pro / Watch Broadcast Mode, Wahoo TICKR, Whoop) work out of the box.

## Training Zones & Workout Summaries

- **Default 5-Zone Model:** Automatically calculated from each lifter's **Max HR** (default `190 BPM`, editable per profile in the Heart Rate dialog):
  - **Zone 1 (Warm-Up):** `< 60%` Max HR (Slate)
  - **Zone 2 (Fat Burn):** `60–69%` Max HR (Blue)
  - **Zone 3 (Aerobic):** `70–79%` Max HR (Green)
  - **Zone 4 (Threshold):** `80–89%` Max HR (Amber)
  - **Zone 5 (Peak):** `>= 90%` Max HR (Red)
- **Stale & Gap Handling:** Readings older than **8 seconds** are cleared automatically, and offline gaps are excluded from monitored duration and zone totals.
- **Persistence & Sync:** Completing a solo workout saves `heartRateSummary` (`averageBpm`, `peakBpm`, `sampleCount`, `monitoredMs`, `zoneMs`, `zones`) to `workout_sessions.heart_rate_summary_json` on the Kiosk and syncs it to `WorkoutSession.heartRateSummaryJson` on `server-app` (backward-compatible with older peers).

## HTTP / WebSocket Heart Rate API

Both the Kiosk embedded server and `packages/server-app` expose:
- `GET /api/heart-rate` — Returns the current fresh live reading (`heartRate` or `null`) and active `zones`.
- `POST /api/heart-rate` — Ingests a live reading:
  ```json
  { "bpm": 142, "source": "api", "sensorName": "Apple Watch Bridge" }
  ```
  Validates `bpm` in `25..250`, computes the active zone, records into an active solo workout on the Kiosk, and broadcasts `{ "type": "heart_rate", "heartRate": { ... } }` to connected Web Companion clients.
- `DELETE /api/heart-rate` — Clears the current live reading.

## Hardware Safety
- Opening **Heart Rate & Wearables** is blocked while resistance is engaged.
- If weight engages while the dialog is open (observed across both `telemetryFlow` and `localDaemon.localTelemetry`), the dialog auto-dismisses immediately so **`WEIGHT OFF`** is never obstructed.
