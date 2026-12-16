# Optional offline form demos

The [v1 prerelease](https://github.com/Lightning51B/swonal-ui/releases/tag/form-demos-v1) has 91 silent H.264 clips with muscle highlights. The pack owner approved these clips for inclusion. The videos are AI-generated and have not been independently validated as exercise instruction. The [55 held clips](../../../docs/form-demo-corrections.md) are excluded. The [manifest](manifest.csv) records the decision for each exercise. A reversed return plays the first half of the movement backward.

## Install once

1. Install a kiosk build with optional pack support and open it once. Connect the trainer or emulator with ADB.
2. Download [swonal-form-demos-v1.zip](https://github.com/Lightning51B/swonal-ui/releases/download/form-demos-v1/swonal-form-demos-v1.zip) and leave it zipped. Its SHA-256 is `08a0ea59f46b0b7b1117c49ee4397e276c359b53f0a98e3aaa79f1da25a34877`.
3. From the download directory, run the command below with the target serial from `adb devices`. Switch exercises or reopen the app to pick up the pack.

```sh
adb -s SERIAL push swonal-form-demos-v1.zip /sdcard/Android/data/com.swonal.kiosk/files/swonal-form-demos-v1.zip
```

The ZIP stays in app-specific storage across normal APK updates. Removing the ZIP or uninstalling the app removes access to the pack. No network, root permission or database edit is needed for playback.

## Playback and updates

The kiosk verifies only the selected clip against its [built-in SHA-256 allowlist](../../android-kiosk/app/src/main/assets/form-demos.sha256) before playing a private cached copy. Missing or invalid clips fall back to the existing media. This also replaces the old manual review URLs under `/media/swonal-form-20261213/` at playback. Other custom media and the preference to hide demos are preserved.

A new catalog exercise does not require a video. For a replacement, verify the movement on the trainer, update the manifest and APK allowlist, and publish the revised pack separately. An existing APK rejects changed clips until its allowlist is updated. Keep video binaries out of Git.
