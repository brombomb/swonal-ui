# Training programs on the sync server

Public health checks report availability and protocol capabilities without session data. A locked browser on the trainer can still request emergency WEIGHT OFF over loopback. Remote callers require authentication. Confirm disengagement on the trainer. When the server cannot read the next partner’s history for a percentage prescription, Work-In keeps the next exercise and requests 5 lb with the disengagement guard.

Home Server access is household-wide. An authenticated caller can select any lifter and manage their plans and preferences. A profile ID selects records, it is not a credential. Use separate servers for separate trust boundaries. See [network credentials and safe rollback](SERVER_DOCKER_SETUP.md#updating-the-container) before upgrading. Standalone trainers need no server.

## Create a shared library program

Call `create_library_program` on the Swonal MCP server. The program is available to every profile and syncs through the existing V1 catalog exchange with paired trainers. It does not enroll anyone, change active plans, queue a session or set a load. Keep names and descriptions suitable for everyone using the library.

```json
{
  "name": "Two weeks of upper body strength",
  "level": "Intermediate",
  "goals": ["Build Muscle"],
  "trainingType": "Strength",
  "equipment": ["Bench"],
  "weekdays": [1, 4],
  "workouts": [
    {
      "key": "press",
      "title": "Press and push",
      "area": "UPPER BODY",
      "durationSeconds": 900,
      "steps": [
        {"catalogKey": "bench-press", "reps": 8, "warmUp": true, "restSeconds": 30},
        {"catalogKey": "bench-press", "sets": 3, "restSeconds": 60,
          "setTargets": [
            {"reps": 12, "programLoadPct": 60, "note": "Pause at the bottom"},
            {"reps": 10, "programLoadPct": 80, "mode": "eccentric"},
            {"reps": 8, "programLoadPct": 100, "mode": "eccentric+spotter"}
          ]},
        {"catalogKey": "push-up", "seconds": 30}
      ]
    }
  ],
  "weeks": [["press", "press"], ["press", "press"]]
}
```

- Supply 1–52 equal-length weeks of 1–7 slots. Use each new workout key at least once. Slots can also use library `workoutId` values from `browse_program_library` with a program ID. Personal template IDs belong to `create_training_program`.
- Each step uses one `exerciseId` from `list_exercises` with a portable mapping, or a V1 `catalogKey`. Missing built-ins are installed through the catalog importer. For a brand-new movement, [import its compatible setup and demo](PROGRAM_UPLOAD.md) first.
- Optional `setTargets` must contain exactly one entry per set. Each entry may override reps or seconds, `programLoadPct` (the step default is `weightPercentage`), mode and rest, and include a `note` of up to 500 characters. Without this array, the step repeats as before.
- Choose reps or seconds. One-side steps expand to both sides. Rest follows each complete set. Cable loads use the lifter’s own settings and weight history. Optional `weightPercentage` ranges from 1 to 100. Use standard, eccentric, chains, smart_flex, spotter, burnout or a supported curve and assist combination.
- Optional weekdays (Sunday 0 through Saturday 6) set the recommended spacing. Enrollment remains a separate action. Use the returned `libraryId` with `enroll_library_program` only when requested. Repeating an identical request returns the existing ID and `created: false`.

## Create a personal program through MCP

On the optional server, use `list_workout_templates` for the lifter or create missing routines with `create_custom_workout`. Pass the resulting IDs to `create_training_program`. For example, replace the illustrative IDs in this two-week plan with real IDs.

```json
{
  "userId": "lifter-id",
  "name": "Two-week rotation",
  "level": "Intermediate",
  "description": "Alternate the two saved routines.",
  "weeks": [
    ["routine-a", "routine-b", "routine-a"],
    ["routine-b", "routine-a", "routine-b"]
  ]
}
```

For an imported program, call `browse_program_library` and pass the selected id as `libraryId` with `userId` to `enroll_library_program`. The MCP enrollment tool prepares the schedule without initiating a session. Search accepts `level`, `weeks`, `daysPerWeek`, `goal`, `trainingType`, `maxMinutes`, `bodyArea` and `excludeEquipment`.

Use `list_training_programs` with `userId` to check each run. The backward-compatible `completed` cursor includes skipped slots. To find the next template ID, flatten the weeks in order and use `completed` as the zero-based index. If the index is past the last slot, there is no next workout. To count workouts actually done, count history entries without `skipped`. To queue it, call `queue_workout_for_session` separately with `userId` and `templateId`.

The optional `weekdays` array uses Sunday 0 through Saturday 6 for creation and enrollment. Use `manage_training_program` with `userId`, `programId`, the current `run.revision` as `revision`, and one action.

| Action | Additional fields |
| --- | --- |
| pause, resume, leave, repeat | None. Repeat also restarts unfinished programs. |
| schedule | `weekdays`, or an empty array to restore cadence |
| move | Zero-based `index`, `day` as a civil day number, for example Date.UTC(year, monthIndex, date) / 86400000 |
| skip | Next unprocessed index only |
| extra | `day` and the lifter's `templateId` |
| replace | `exerciseId`, `replacementId`, optional `index`, `remaining` for subsequent slots |
| favorite, remind | Toggle the corresponding run flag |

## REST and sync

For library enrollment, send `{ "userId": "lifter-id", "libraryId": "program-id" }` to `POST /api/programs`. The returned plan includes the ordered weeks, progress and matching session history. For custom creation the embedded kiosk and server accept the same body at `POST /api/programs`. The name is required (up to 100 characters), description is optional (up to 2,000 characters) and level can be `All levels`, `Beginner`, `Intermediate` or `Advanced`. The response adds `id`, `createdAtMs` and `completed`. Use `GET /api/programs?userId=...` to list by lifter, newest first.

POST the same action object to `/api/programs` on either engine. `DELETE /api/programs/{programId}?userId=...` deletes a program on either engine, see [Deleting a program over the API](TRAINING_PROGRAMS.md#deleting-a-program-over-the-api). Run state is carried in the optional `run` object. It includes the root ID, active windows, status, scheduling preferences and private template references. Newer revisions replace older state for that run. If a trainer submits an older revision or different changes at the same revision, the server lists the program in `rejectedPrograms` and `conflictingPrograms`. Automatic pull preserves the pending trainer edit. A deliberate restore can replace it with a newer server revision. When switching plans, the trainer waits for the replacement to be accepted before uploading the previous closure. If a routine is missing or too large, repair it and sync again. Review the two schedules and save the intended changes at a newer revision. Identical retries are acknowledged. If two devices activate different programs offline, the latest activation ends the earlier run’s active window. Earlier workouts keep their credit. For simultaneous activations, the newer creation date wins, then the lowest program ID. Pausing the winner leaves the other run paused until you resume it.

The offline SQLite library works without a server. Sync and restore carry an optional `programs` array, with progress computed locally from session history. Update both peers to sync programs. An older server that ignores the field leaves new programs pending on the trainer. Owner-scoped `programDeletions` marks travel with the same sync and backup bundles, retain deleted IDs, and are acknowledged only after the Home Server stores them. Older servers leave deletion marks pending on the trainer. Workouts and routines remain available after deleting a program.

When clocks differ, a program revision orders edits independently of the time a workout starts. Sessions with a routine carry an optional `programClocks` map of active program IDs to their revisions. This includes potential Work In participants because set ownership is recorded later. The original map stays with the session during sync and restore. A recorded program ID determines which run owns a matching session, including after a restart. An empty map means that no program was active. Older peers can omit the map. When a server first acknowledges `programClocksSync` after an upgrade or rollback, the kiosk resends stored snapshots to repair missing attribution. A server restart also triggers one replay so restoring an older database at the same URL repairs missing snapshots. Replays include unchanged session owners so the server can recreate missing profiles without overwriting existing ones. Replays preserve any existing snapshot, including an empty map.

A pause preserves the outgoing interval in ordinary windows for older kiosks. Resuming another program clips that interval at the new start. When a clock moves backward, a run can retain earlier eligibility in `prior` as triples of start time, exclusive end time and closing revision. Sessions recorded before that close can still count when history arrives late. For older uploads without a map, the active program at the workout start takes precedence. Only gaps in the timeline use the earliest applicable close from `prior`. Update both peers for unambiguous attribution.

The trainer splits large uploads into requests of at most 2 MiB using the encoded JSON size. It sends profiles and exercises before routines. A workout that cannot fit by itself stays on the trainer pending an edit. The server reports missing exercise references in `rejectedTemplates` and invalid programs in `rejectedPrograms`. Accepted history can still sync. Retry after restoring the missing dependencies.

## Optional Tonal library

The trainer and server read a separate, private SQLite catalog offline. On the trainer, open **Calendar → Choose a Program** to search by name, view the schedule and inspect a day's sets. The workout engine preserves exercise order, warm-ups, rep targets, duration targets and explicit rest breaks. Round and repetition labels come from the source set. Each row executes once in source order. Imported cable steps use the active lifter’s saved weight for that exercise and rep target, then Free Lift memory, then a starting estimate from personal records. Without history they start at 5 lb. The standalone web server uses personal records because saved exercise preferences live on the trainer. Check the displayed load before lifting.

**Auto-Adjust Weights** in the trainer’s profile settings controls progression. When enabled, full-weight rep sets can update the saved weight under Swonal’s existing rules, including **First Set Only**. Warm-ups, discounted and timed intervals do not adjust the working weight. With progression off, the trainer still recalls personal weights. The imported percentage scales the working weight once. V1 limits apply to the total including dynamic resistance.

Each set selects Standard, Eccentric, Chains or Smart Flex with at most one assist. Drop Set uses V1 Burnout. The source supplies curve flags without modifier amounts, so Swonal uses its 25% default. Conflicting curves fall back to Standard with the available assist, and Spotter wins conflicting assists. Unsupported flags never enable experimental profiles. Bodyweight movements stay unweighted. On startup the original local catalog is needed to upgrade untouched older archived program workouts in place. Edited templates and completion history are preserved.

Administrators can also provision a catalog manually. If you set `SWONAL_PROGRAM_LIBRARY_DB`, copy the catalog to that absolute path for the server and stdio MCP. Otherwise, use `/data/program-library.db` whenever `DATABASE_URL` starts with `file:/data/`, including Docker’s default `DATABASE_URL=file:/data/swonal.db`. In Docker, put the file in the mounted data volume. For other database URLs, the default is `packages/server-app/data/program-library.db`. On Android the file belongs in the app's private `databases/` directory. Catalog transfers are separate from personal plan sync.

Each program has ordered week/day entries in `program_workouts`. Repeated workouts share one record in `workouts`. Its ordered `workout_sets` reference movements and can have several `set_modes`. The `movement_matches` table stores the Swonal catalog key and matching method. A match requires a unique normalized name or reviewed alias, compatible equipment and matching side behavior. The local engine resolves the key to a single active exercise. Unmatched movements retain their source names. Each rest applies only after the immediately preceding exercise. With the original catalog present, startup also corrects repeated rest breaks in unchanged archived library workouts.

Use MCP `browse_program_library` with `search` for programs, `id` for days, or `workoutId` for sets. Increase `offset` by 25 for additional results. The same queries are available at `GET /api/program-library` with `id` or `workoutId` and return the full list. Use resolved `exerciseId` values when composing a workout, and review any missing matches before saving. Use local workout template IDs in `create_training_program`.

See the [program upload specification](PROGRAM_UPLOAD.md) for animation fallback rules and examples. The companion sends the file as a fixed-length `application/octet-stream` body to `POST /api/program-library/import`. The response includes `programs`, `workouts` and `movementsAdded` counts for new entries. Both engines validate the schema in `packages/catalog/program-import.json` and merge into a temporary database. Allow space for the upload, any extracted database and the merged catalog. The server process needs write access to the catalog directory. Both peers must support [package-defined exercises](../packages/catalog/README.md#including-new-exercises-in-a-version-3-program) to sync programs with new movements.

`GET /api/program-library/workouts` lists distinct scheduled workouts. `POST` to the same endpoint with `userId` and `workoutId` prepares a standalone routine for the existing start or queue flow. Neither endpoint engages resistance.

## Catalog sync

When server sync is enabled and both peers support catalog transfers, install a catalog once on either side. The trainer compares the server’s SHA-256 of the sorted program IDs with its own after a successful pull. Matching libraries need no additional requests. If the checksums differ, the trainer requests the list of IDs and exchanges temporary ZIPs containing only the missing programs and their dependencies.

The catalog validator requires consecutive integer set positions, bounded rests after a movement, and exactly one live exercise for every required catalog key. A failure before the database commit restores the previous catalog and leaves existing movements intact. If the database commits but file publication is interrupted, the server returns HTTP 503 with `committed: true` and `publicationPending: true`. The next sync pull or server restart retries finalization. Ordinary workout sync remains available while the catalog is pending. Each side verifies the archive checksum before importing. Existing IDs keep their local versions, including any edits. This is an additive sync. It does not propagate removals or replace an existing program with a different version under the same ID. Transfer files are discarded after use. Large transfers can be split into smaller groups. If a single program still exceeds the archive limit, the trainer retries its upload without any optional videos, even clips that would fit. Once both sides have the program ID, later catalog syncs won’t request the omitted clips. The trainer checks again after reconnecting or on the next sync if a transfer failed. Older peers still sync workout records independently.

## Companion exercise search

`GET /api/program-library/movements` returns a JSON object keyed by program ID with comma-separated movement names. The index uses matched Swonal names when available and excludes rest periods. An empty catalog returns `{}`. The companion can search all programs with one request.

## Shared program library preferences

`GET /api/program-library/shelf?userId=…` returns the profile's starred program IDs, 20 most recent distinct program IDs, saved filters and revision time. POST to the same endpoint with `action` set to `favorite` (id and enabled), `view` (id), `filter` (changed filters only), `reset` (all filters) or `merge` (legacy browser preferences). Clearing one filter uses an empty string. An enrolled run's favorite flag stays separate.

Home Server sync and restore bundles carry optional `programShelves` records. Newer profile preferences win by `updatedAtMs` when offline edits conflict. Older peers can omit this field.

### Backing up and restoring the program library

Scheduled SQLite backups include a sibling `swonal-backup-<timestamp>.program-library.db` when a catalog is installed. A file ending in `-primary-only.db` means the catalog was unavailable during backup. It still contains profiles and workout history. Keep the matching primary database and catalog snapshot together. The existing authenticated `GET /api/admin/backup/db` download retains its primary SQLite format; use `GET /api/admin/backup/program-library` to download the optional catalog as well (404 when none is installed).

To restore on a replacement server, stop the server, restore the primary database using the existing database restore procedure, and copy its matching catalog snapshot to the path specified by `SWONAL_PROGRAM_LIBRARY_DB`. If unset, use `/data/program-library.db` when `DATABASE_URL` starts with `file:/data/` (including Docker’s default `DATABASE_URL=file:/data/swonal.db`). Otherwise, use `packages/server-app/data/program-library.db`. Restore the media directory from its filesystem backup as well if your catalog included animations. Start the server and verify the library and enrolled workouts.

### Compatibility during upgrades

A trainer that sends `X-Swonal-Program-Targets: 1` on sync requests and its sync WebSocket receives the full per-set prescriptions and may write them back. Older trainers receive tombstones for these templates and cannot overwrite their prescriptions. Their ordinary routines continue to sync. Backup downloads retain the full data. A companion that supports per-set execution sends the same header when starting a session. Generic routine edits can round-trip an unchanged prescription; use MCP `update_workout_template` with `programTargets: true` only when intentionally replacing the complete prescription.
