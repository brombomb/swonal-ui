# Training programs on the sync server

## Create through MCP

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

Use `list_training_programs` with `userId` to check each run. The backward-compatible `completed` cursor includes skipped slots. Count history entries without `skipped` for the workouts actually done. The next template ID is at that zero-based index in the flattened weeks, if any. To queue it, call `queue_workout_for_session` separately with `userId` and `templateId`.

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

POST the same action object to `/api/programs` on either engine. Run state is carried in the optional `run` object. It includes the root ID, active windows, status, scheduling preferences and private template references. Newer revisions replace older state for that run. Independently edited offline copies do not merge field by field. If two devices activate different programs offline, the latest activation ends the earlier run’s active window. Earlier workouts keep their credit. For simultaneous activations, the newer creation date wins, then the lowest program ID. Pausing the winner leaves the other run paused until you resume it.

The offline SQLite library works without a server. Sync and restore carry an optional `programs` array, with progress computed locally from session history. Update both peers to sync programs. An older server that ignores the field leaves new programs pending on the trainer.

## Optional Tonal library

The trainer and server read a separate, private SQLite catalog offline. On the trainer, open **Calendar → Choose a Program** to search by name, view the schedule and inspect a day's sets. The workout engine preserves exercise order, warm-ups, rep targets, duration targets and explicit rest breaks. Round and repetition labels come from the source set. Each row executes once in source order. Imported cable steps use the active lifter’s saved weight for that exercise and rep target, then Free Lift memory, then a starting estimate from personal records. Without history they start at 5 lb. The standalone web server uses personal records because saved exercise preferences live on the trainer. Check the displayed load before lifting.

**Auto-Adjust Weights** in the trainer’s profile settings controls progression. When enabled, full-weight rep sets can update the saved weight under Swonal’s existing rules, including **First Set Only**. Warm-ups, discounted and timed intervals do not adjust the working weight. With progression off, the trainer still recalls personal weights. The imported percentage scales the working weight once. V1 limits apply to the total including dynamic resistance.

Each set selects Standard, Eccentric, Chains or Smart Flex with at most one assist. Drop Set uses V1 Burnout. The source supplies curve flags without modifier amounts, so Swonal uses its 25% default. Conflicting curves fall back to Standard with the available assist, and Spotter wins conflicting assists. Unsupported flags never enable experimental profiles. Bodyweight movements stay unweighted. On startup the original local catalog is needed to upgrade untouched older archived program workouts in place. Edited templates and completion history are preserved.

Administrators can also provision a catalog manually. Copy `program-library.db` to `packages/server-app/data/` or set `SWONAL_PROGRAM_LIBRARY_DB` to its absolute path for the server and stdio MCP. On Android the file belongs in the app's private `databases/` directory. Catalog transfers are separate from personal plan sync.

Each program has ordered week/day entries in `program_workouts`. Repeated workouts share one record in `workouts`. Its ordered `workout_sets` reference movements and can have several `set_modes`. The `movement_matches` table stores the Swonal catalog key and matching method. A match requires a unique normalized name or reviewed alias, compatible equipment and matching side behavior. The local engine resolves the key to a single active exercise. Unmatched movements retain their source names. Each rest applies only after the immediately preceding exercise. With the original catalog present, startup also corrects repeated rest breaks in unchanged archived library workouts.

Use MCP `browse_program_library` with `search` for programs, `id` for days, or `workoutId` for sets. Increase `offset` by 25 for additional results. The same queries are available at `GET /api/program-library` with `id` or `workoutId` and return the full list. Use resolved `exerciseId` values when composing a workout, and review any missing matches before saving. Use local workout template IDs in `create_training_program`.

The companion sends the file as a fixed-length `application/octet-stream` body to `POST /api/program-library/import`. The response includes `programs`, `workouts` and `movementsAdded` counts for new entries. Both engines validate the schema in `packages/catalog/program-import.json` and merge into a temporary database. Allow space for the upload, any extracted database and the merged catalog. The server process needs write access to the catalog directory.

`GET /api/program-library/workouts` lists distinct scheduled workouts. `POST` to the same endpoint with `userId` and `workoutId` prepares a standalone routine for the existing start or queue flow. Neither endpoint engages resistance.

## Catalog sync

When server sync is enabled and both peers support catalog transfers, install a catalog once on either side. The trainer compares the server’s SHA-256 of the sorted program IDs with its own after a successful pull. Matching libraries need no additional requests. If the checksums differ, the trainer requests the list of IDs and exchanges temporary ZIPs containing only the missing programs and their dependencies.

Each side verifies the archive checksum before importing. Existing IDs keep their local versions, including any edits. This is an additive sync. It does not propagate removals or replace an existing program with a different version under the same ID. Transfer files are discarded after use. The trainer checks again after reconnecting or on the next sync if a transfer failed. Older peers still sync workout records independently.
