# Swonal Camera Probe

This standalone API 23 test exposes frame delivery and a short in-memory replay. For test steps and the kiosk follow-up, see the [camera replay pilot](../../docs/camera-replay-pilot.md).

Build from this directory with JDK 17, Android SDK Platform 35, and Android Build Tools 35.0.0. Set `ANDROID_HOME` and supply an Android development keystore that you control.

```bash
tools="$ANDROID_HOME/build-tools/35.0.0"
platform="$ANDROID_HOME/platforms/android-35/android.jar"
build="$(mktemp -d)"
mkdir "$build/classes" "$build/dex"
javac --release 8 -classpath "$platform" -d "$build/classes" FrameProbe.java
"$tools/d8" --lib "$platform" --min-api 23 --output "$build/dex" \
  "$build"/classes/com/swonal/diagnostics/camera/*.class
"$tools/aapt" package -f -M AndroidManifest.xml -I "$platform" -F "$build/raw.apk"
jar uf "$build/raw.apk" -C "$build/dex" classes.dex
"$tools/zipalign" -f 4 "$build/raw.apk" "$build/aligned.apk"
"$tools/apksigner" sign --ks /path/to/development.keystore \
  --out "$build/swonal-camera-probe.apk" "$build/aligned.apk"
"$tools/apksigner" verify --min-sdk-version 23 "$build/swonal-camera-probe.apk"
```

Use an explicitly selected ADB device to install and launch the probe with weight off.

```bash
adb -s DEVICE install -r "$build/swonal-camera-probe.apk"
adb -s DEVICE shell am start -W -n com.swonal.diagnostics.camera/.FrameProbe
```
