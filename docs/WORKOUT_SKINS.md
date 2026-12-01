# Swonal workout skins

Open **Settings → Appearance** on the kiosk. Pick Classic or Minimalist to start, then choose **Create skin** to edit a template on the trainer or **Export starter template** to edit it on a computer. Set your own ID and display name. Choose **Import skin file** to add a shared JSON file to the device, then tap its name to use it for the active profile. **Export skin** shares a complete copy, including any embedded artwork.

[Studio Console](studio-console.swonal.json) is a working example drawn from the Studio workout screen. It enlarges reps to 125% on the right of the dial, sizes Up next to 85%, and puts the personal record above a collapsed telemetry tile. The native cable indicators stay on their physical sides.

## Format 1

| Field | Meaning |
| --- | --- |
| `schemaVersion` | Must be `1`. |
| `id`, `name` | A stable lowercase ID (letters, digits and hyphens, starting with a letter) and a display name. Each has a 48-character limit. Classic and Minimalist are reserved. |
| `version` | Positive integer. Keep the ID and increase the version to distribute an update. |
| `layout` | `"classic"` or `"minimalist"` uses base Swonal’s native workout controls. |
| `accent`, `colorMode` | Optional `"#RRGGBB"` accent and `"light"`, `"dark"`, or `"system"` palette. Omit either to use the profile setting. |
| `armGuide` | `"compact"` or `"diagram"`. Omit to inherit the layout default. |
| `deckOpacityPercent` | Integer from 40 to 100 for the workout controls’ background. |
| `repsSide` | In Minimalist, choose `"left"` or `"right"`. Up next takes the opposite side of the dial. |
| `menuStartsOpen` | In Minimalist, use `true` to expand the secondary controls initially. |
| `minimizedTiles` | In Minimalist, start any of `"reps"`, `"next"`, `"record"`, `"telemetry"`, or `"arms"` as icons. A lifter’s later swipe or tap takes precedence for that skin and profile. |
| `tileOrder` | In Minimalist, list tiles to move into a scrollable column immediately above the workout controls, in top-to-bottom order. Omitted tiles stay in their usual positions. The supported IDs are `reps`, `next`, `record`, `telemetry`, and `arms`. |
| `tileScalePercent` | In Minimalist, set the expanded scale for any of those IDs, for example `{"reps": 125, "next": 85}`. Values from 75 to 150 resize both the content and its measured footprint within the space available. A collapsed tile keeps its 48 dp restore button. |
| `backdropImage` | Optional base64 contents of a PNG or JPEG, up to 1280 pixels per side. The kiosk center-crops it behind the controls at one-third opacity. Include the encoded bytes directly in the JSON string. |

The file must be UTF-8 and fit within 256 KiB including artwork. The library holds up to 24 custom skins. Files are local to the kiosk. Reimporting a newer version updates every profile using that ID. Reimporting the identical version is safe. A conflicting version or incompatible file leaves the installed skin intact. Removing a skin returns its users to Classic.

Skins describe presentation. The kiosk owns the load dial, workout actions, hardware state, and alerts. Format 1 themes the native workout screen and shares its palette with native dialogs. Camera, voice, and resistance behavior belong to their respective features.
