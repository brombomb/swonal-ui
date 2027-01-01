# Swonal Tonal 2 MCB Bridge (`com.swonal.mcbbridge`)

Loopback-only (`127.0.0.1:8765`) Android foreground service that bridges Tonal 2's preinstalled `com.riptlabs.mcb.service/com.riptlabs.common.mcb.RiptMcbService` (`IRiptMcbService` Binder JSON IPC) to the `swonal-kiosk` WebSocket/REST daemon protocol.

## Why This Exists on Tonal 2

Unlike Tonal 1 (MediaTek MT8173 + `/dev/ttyACM0` USB CDC serial), Tonal 2 (Qualcomm QCS605, Android 10) connects to its Tahoe T3.0 Motor Control Board (`500-0131`) via `/dev/spidev1.0` + `/dev/gpiochip0` (`m2t_data_ready`) and to its on-board Nordic `nRF52833` Smart Handle BLE central (`500-1206`) via `/dev/ttyHS1` + `nrf52_reset`.

Binding directly to Tonal's running `RiptMcbService` provides:
- 50 Hz dual-cable telemetry (`0x1024`), arm height/rotation/angle sensors (`0x1020`/`0x1021`/`0x1025`), profile echo confirmation (`0x1023`), and Smart Handle/Bar BLE button events (`0x2003`) over plain JSON.
- 100% offline operation with zero Termux/Python dependencies and no custom SPI/GPIO driver.
- Non-destructive coexistence with Stock Tonal (no `MCBServiceElite` teardown needed; the untouched Stock A/B fallback slot stays completely intact).

## Hardware Safety Invariants

- **Loopback-only binding:** listens exclusively on `127.0.0.1:8765`.
- **Tonal 2 per-cable limits:** enforces `5.0–125.0 lb` per cable (including mode extra load) and refuses weight/mode/accessory mutations while weight is engaged, in `FAULT`, or while telemetry is stale (`> 1500 ms`).
- **Telemetry-confirmed `WEIGHT OFF`:** sends `RACK` (`msgtype: 4136`, `location: 0`, `rack_en: 1`) and requires 3 consecutive fresh `0x1024` frames arriving *after* the command confirming `is_racked == true` before reporting weight off or leaving `FAULT`.
- **Monotonic-clock watchdogs:** disengages automatically if WebSocket heartbeats lapse (`> 5 s`) or all WebSocket clients disconnect while engaged, immune to wall-clock/NTP jumps.
- **`BAR` tilt cutout:** disengages automatically if `|left - right| >= 35 cm` continuously for `>= 250 ms` while `accessory == "BAR"` and engaged.
- **Smart Handle hold enforcement:** active holds (`off_tonal_step`, `step_load_hold`, `expected_accessory` mismatch) block engaging from OFF but never block turning weight OFF.

## Native Tonal 2 Sleep & Fan Standby (Zero Runtime Root)

`SleepAdminReceiver` is a least-privilege (`force-lock` only) `DeviceAdminReceiver` that enables the loopback `POST /api/power/sleep` endpoint to confirm `WEIGHT OFF` via fresh board telemetry and then put the display into real Android `SCREEN_OFF`. Unlike Tonal 1 (where `SCREEN_OFF` cuts 5V USB power to `/dev/ttyACM0`), Tonal 2's internal SPI link stays active and `MCBServiceElite` catches `ACTION_SCREEN_OFF` to spin down the fans.

Activate once after install (does not alter Stock Tonal's Device Owner):
```sh
adb shell "su -c 'dpm set-active-admin com.swonal.mcbbridge/.SleepAdminReceiver'"
```

Wake-from-sleep: while the display is in `SCREEN_OFF`, `McbBridgeService` wakes the screen automatically on Smart Handle/Bar button press (`0x2003`), arm height/rotation/angle changes (`0x1020`/`0x1021`/`0x1025`, ignoring unchanged 30s heartbeats), cable pulls (`>= 5 cm` or `>= 15 cm/s`), or loopback `POST /api/power/wake`. Weight engagement is refused while the display is off; pressing a Smart Handle button to wake keeps weight OFF (sending a safety disengage if firmware engaged).

## Slot-Aware Standalone Boot

`BootReceiver` listens for `BOOT_COMPLETED` and starts `McbBridgeService` + `com.swonal.kiosk` **only** when `ro.boot.slot_suffix` matches the configured Swonal slot (default `_a`). Booting into the untouched Stock fallback slot leaves Stock Tonal completely untouched.

If your rooted Swonal slot is `_b` instead of `_a`, configure the target slot once after install:
```sh
adb shell am start-foreground-service -n com.swonal.mcbbridge/.McbBridgeService --es configure_swonal_slot _b
```

## Build & Test

```sh
cd packages/tonal2-mcb-bridge
./gradlew :app:testDebugUnitTest :app:assembleRelease --console=plain
```
