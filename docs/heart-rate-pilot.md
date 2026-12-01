# Bluetooth heart-rate pilot

The first increment is a standalone kiosk sensor with live BPM and configurable zones on the set and rest screens, plus a local workout summary. It follows [upstream issue #106](https://github.com/brombomb/swonal-ui/issues/106). The standalone kiosk now includes pairing, a live reading, and a local completed-workout summary. In-progress totals survive process recreation. Reconnection starts a fresh interval so time offline is excluded.

## Implementation

- Discover BLE Heart Rate Service peripherals and subscribe to Heart Rate Measurement notifications. On API 23, handle the location permission and disabled Bluetooth or location explicitly. Treat discovery, connection, and streaming as separate states so recovery instructions match the failure.
- Use a monotonic receive time. Clear a live value after eight seconds without a valid reading and omit gaps from duration and zone totals. Keep data associated with the active profile and workout. Snapshot zone boundaries when the workout starts recording.
- Persist average and peak BPM, measured duration, and configured zone durations with workout completion. Start with local storage. Test profile switching, disconnects, and retries of workout completion.

## Acceptance

- [ ] Pair a Polar strap on Tonal V1 and record discovery time and time to first BPM.
- [ ] Observe changing BPM on both set and rest screens. Verify stale clearing and recovery with the strap removed or disconnected.
- [ ] Complete a workout and reopen the summary. Confirm that an extended signal gap is excluded and the summary belongs to the correct profile.
- [ ] Repeat discovery and live updates with an Apple Watch broadcaster. Advertise compatibility only after this check.

A fresh reading can later provide optional rest context to a voice coach. Resistance control stays with the workout controls.

[Bluetooth Heart Rate Service](https://www.bluetooth.com/specifications/specs/heart-rate-service-1-0/) · [Android Bluetooth permissions](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)
