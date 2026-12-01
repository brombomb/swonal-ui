# Tonal V1 live camera and rep replay

The workout now offers **Enable Smart View** in a solo session. Turn it on before the set. After weight off, **Replay last rep** plays frames between consecutive rep boundaries. An incomplete clip or frame delivery gap over 400 ms produces an unavailable message. Frames remain in memory and clear on exit or profile change. Check clips against observed movement before relying on rep timing.

This draft stages a standalone Android API 23 camera diagnostic. It displays delivered frame rate and the longest frame gap. The replay grants five seconds for positioning and samples eight seconds of movement into a bounded grayscale buffer in memory. The camera is released and the buffer cleared when the app closes. The diagnostic is separate from the kiosk workout lifecycle and never reads motor data.

## On-device validation

- [ ] With the trainer idle and weight off, grant camera access and observe the live preview for 30 seconds. Record resolution, delivered fps, longest gap, rotation, and mirroring.
- [ ] Run one unloaded standing motion and one bench-position test. Confirm the joints needed for form review remain in-frame throughout the movement and that replay is readable.
- [ ] Exit and reopen the diagnostic. Confirm the camera is released on exit. Exercise denied permission and contention with another camera app.

An observed Tonal V1 exposes a legacy camera and advertises 640Ã—480 preview. Advertised frame rates and a standing preview provide a starting point for the diagnostic. Bench framing and delivered timing still require an on-device run.

## Kiosk increment

Use opt-in live preview and a local last-rep replay on the rest screen. Timestamp frames and rep events against the same monotonic clock and associate clips with set and side. Validate the first, middle, and final reps through a deliberate pause and set transition. Use set-level replay if the rep event consistently arrives too late to select the full movement. Verify that logging and controls remain responsive with the camera enabled. Evaluate individual form cues only after replay alignment is reliable.

The standalone manifest and source are under [camera-probe](../tools/camera-probe). Build and sign a local test APK with Android platform tools before installing it on a test device. No images or video are shipped with this draft.

[Android Camera API](https://developer.android.com/reference/android/hardware/Camera)
