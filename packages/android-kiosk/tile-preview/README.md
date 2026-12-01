# Swonal Tile Test

This launcher app runs the kiosk's workout layout and tile editor against a sample set. It uses its own Android package and private layout preferences. The production kiosk on this branch opens the same editor from its workout settings gear.

From `packages/android-kiosk`, build the preview with the Gradle wrapper (or `gradlew.bat` on Windows).

```
./gradlew -PincludeTilePreview=true :tile-preview:assembleDebug
```

Install `tile-preview/build/outputs/apk/debug/tile-preview-debug.apk` on the test device and open **Swonal Tile Test**.

- Swipe left on a workout tile to hide it. Hidden tiles stay pinned as tabs on the left edge. Tap a tab or swipe it right onto the workout to restore it. Scroll the tabs vertically if they extend past the screen. Form Demo also has its own **Show Form Demo** control. Use the grip at the upper left of the weight dial to swipe the dial away. Volume sliders still control volume.
- Open **Edit tiles** to show or hide any of the 17 tiles. **Arrange tiles** lets you drag the grip beside a tile name or tap its up and down arrows. A custom order displays the workout tiles in a scrollable column. The trainer saves the order and visibility for each profile.
- **Show all** restores hidden tiles. **Reset order** restores the original grouped display. An **Edit tiles** button stays accessible if you hide the status bar.

On a kiosk without an app launcher, the paired Android development host can open the installed preview with `adb shell am start -n com.swonal.tilepreview/.TilePreviewActivity`. Android Back returns to the previous screen.

With the preview open, run `python verify_layout.py <adb-serial>` from this directory to check that tile order and visibility survive a relaunch. The check restores the starting layout.
