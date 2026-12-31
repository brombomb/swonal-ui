# Swonal program upload specification

**Tonal V1 · SQLite catalog version 3 · optional animation files**

An upload adds programs to the shared library. It creates missing exercises and makes scheduled workouts available for standalone use. It does not enroll a profile, start a session, engage resistance or change personal settings.

## Build a package

Use a trusted source. Start with an empty SQLite database, set `PRAGMA user_version=3` and enable foreign keys. Run each string in the `schema` array of [program-import.json](../packages/catalog/program-import.json) verbatim. The two importers check the SQL definitions, including indexes and views. Extra schema objects, renamed columns and equivalent definitions with different formatting can fail validation.

Populate it in a transaction. Commit, checkpoint any WAL, close the database and run the preflight checks below. A plain database works without media. To include animations, create a ZIP with this layout.

```text
program-library.db
animations/neutral-curl.mp4
animations/imported-77616c6c.mp4
```

Use a single root database with a `.db`, `.sqlite` or `.sqlite3` extension. Include only file entries. Omit directory entries, sidecars, thumbnails, encryption, hidden files and platform metadata. The database itself maps each animation filename to a movement. Keep any separate human-readable manifest outside the ZIP.

| Limit | Value |
| --- | --- |
| Upload and total uncompressed content | 128 MiB each |
| Database | At least 512 bytes |
| Animation files | Up to 256 per package, 32 bytes to 4 MiB each |
| Programs and distinct workouts | 1–5,000 programs and 1–50,000 workouts |
| Scheduled workout | 1–1,000 rows including rests |

## Define a schedule

Use stable, globally unique source IDs of 1–128 characters. Reuse an ID only for the same object. UUIDs are a good choice. A changed workout or program needs a new ID, since existing IDs retain their installed content.

| Table | Producer requirements |
| --- | --- |
| `programs` | Name 1–100 characters, description up to 2,000, level `Beginner`, `Intermediate`, `Advanced` or `All levels`, 1–52 weeks, 1–7 workouts per week. Supply source and optional training type. |
| `workouts` | Title 1–256 characters, optional duration in seconds, level and target area. Region filters recognize `UPPER BODY`, `LOWER BODY`, `FULL BODY` and `CORE`. |
| `program_workouts` | Exactly one row for every week and slot. Week and day start at 1. Use `number = (week - 1) * workouts_per_week + day`. Each slot needs its own mapping ID. Slots may share a workout ID. |
| `program_cadence` | Optional preferred training days numbered 1–7. For example, use days 1, 2, 4 and 5 with slots 1, 2, 3 and 4. |
| `program_goals`, `program_accessories` | Supply labels for discovery. Coach links are optional. |

Only workouts referenced by scheduled programs and their dependencies are merged. Exclude personal records, credentials and enrollment data.

## Define movements and animation fallbacks

1. Look up the exact movement in [exercises.json](../packages/catalog/exercises.json). Match the attachment, load, sides and tracking. A similar name alone is insufficient.
2. Create a `movements` row and link its ID through `movement_matches`. Use an existing catalog key for an exact match. For a new movement, provide a new unique slug and name, coaching instructions, flags and a compatible setup as described in the [movement field rules](../packages/catalog/README.md#including-new-exercises-in-a-version-3-program). If necessary, the importer derives a missing key as `imported-` plus the lowercase hex of the UTF-8 source ID.
3. Include one looping animation for each new movement and any existing movement that lacks a demonstration. Name it `animations/<catalog_key>.mp4`. Use 1–128 lowercase ASCII letters or digits separated by single hyphens. A clip must reference a scheduled movement in the uploaded database. Never include a rest clip.
4. For V1, produce silent H.264 Baseline, YUV 4:2:0, 480 × 360 landscape or 360 × 640 portrait at 24 fps, with fast start. Show the correct setup, a full repetition and return, and both sides when applicable. Check actual playback. Importers check file limits, ZIP integrity and the MP4 `ftyp` marker. They do not certify the codec or movement technique.

**Precedence.** Custom media, including custom SVGs, stays in place. A V1 demo can replace an older form video only when its catalog key, legacy path and both SHA-256 hashes match the bundled `demoUpgrades` table. The old file stays on disk. A conflicting destination file blocks the upgrade. A blank slot or the exact stock category SVG for that exercise receives the package fallback at `/media/program-<catalog_key>.mp4`. A file already at that destination is reused without replacement. A missing file behind an existing link needs separate repair. An import never downloads a remote URL. Re-uploading can fill blank media or replace stock category diagrams on a previously imported exercise. Existing edits and deletions take precedence.

For an executable data example, apply [the schedule fixture](../packages/catalog/program-import-test.sql) and [the movement fixture](../packages/catalog/program-custom-test.sql) in sequence. They deliberately include an unused workout. The new curl uses the built-in bicep curl's V1 setup and an independent weight history. The unmapped wall movement gets key `imported-77616c6c`.

## Encode workout steps

Use consecutive `workout_sets.position` values starting at 1. Each work row represents a single executable step. Supply the source movement ID, block number, repetition index and total, and `prescription_json` (use `{}` if empty). Do not rely on the total to generate additional sets.

Version 3 packages stay compatible. To supply a cue for a set, store e.g. `{"note":"Pause briefly"}` in that row’s `prescription_json` (up to 500 characters). Keep rest rows in order. Enrollment groups consecutive sets of one exercise within a block, side, round and warm-up or working phase. A rest between two such sets belongs to the preceding target. The trainer and server preserve the original execution order and leave edited routines alone.

- Provide reps (1–500) or a timed interval (1–3,600 seconds). For separate sides, write left and right steps with per-side reps, then rest. These steps are never split again into Side 1 and Side 2, also for a `one-side` move. For alternating reps, use a single step with the combined count.
- For rest, create a movement named `Rest` with a null key and method `rest`. Place its interval (1–600 seconds) after the work it follows.
- Omit `set_modes` rows for standard resistance. V1 supports one curve (`eccentric`, `chains` or `flex`) and one assist (`spotter` or `burnout`). The importer maps `dropSet` to Burnout. Do not request conflicting modes or V2 hardware.
- Cable loads use the lifter's recalled weight and settings. Optional `weight_percentage` is 1–100. The default is 100, or 60 for a warm-up. Bodyweight steps are unloaded. Leave manual progression instructions in the description.

## Preflight and upload

Check that `PRAGMA quick_check` returns `ok`, `PRAGMA foreign_key_check` returns no rows and the shared `validate` query returns expected program and workout counts. Review `program_summary` and `set_details` in schedule order. Check lengths, setup keys, clip names and archive limits before transferring.

An authenticated client can POST the raw bytes to `/api/program-library/import` with `Content-Type: application/octet-stream` and a fixed `Content-Length`. Use the configured authentication header and an unlocked trainer. Avoid multipart, chunked transfer and content encoding. Use the same endpoint for SQLite and ZIP.

A successful first upload of the example plan into a library that already has Bench Press would return the following counts.

```json
{"programs":1,"workouts":1,"movementsAdded":2}
```

Counts cover new rows only. A repeat upload should report zero for all three. HTTP 400 indicates a rejected package or storage problem, 409 a concurrent import, and 413 an oversized request. Check authorization and kiosk lock state for 401 or 403.

Verify the result with `GET /api/program-library`, then query that endpoint with `?id=<program-id>` and `?workoutId=<workout-id>`. Each work step needs a resolved exercise ID. Compare `GET /api/exercises` media links before and after and check local playback. Sync transfers fallback clips with missing programs between compatible peers. Peers with matching program IDs do not request media-only changes. Re-upload on such a peer to fill missing demonstrations.
