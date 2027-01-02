# Exercise catalog

`exercises.json` holds swonal's built-in exercises. It is the one source for both engines:

- **server-app**: `src/server/services/exerciseCatalog.ts` applies it at every start (and in
  `prisma/seed.ts`); the build inlines it into `dist/`. The Docker image gets it as the build context `catalog`.
- **android-kiosk**: Gradle copies it into the APK assets (`assets/catalog/`, task `syncCatalogAssets`),
  and `db/ExerciseCatalogReconciler.kt` applies it at every start.

`legacy-seed.json` lists the values the 50 original moves had in swonal's seeds before this catalog
existed (every version of server-app's `prisma/seed.ts` and the kiosk's `seed_catalog.json` on `main`),
and the fixed id older kiosks gave each move. Only add values an older seed really wrote.

## How installs follow the catalog

Both engines run the same reconcile at every start. It is idempotent (a second run writes nothing),
runs in one transaction, and a catalog that fails validation writes nothing.

1. **Find the row** for each entry: catalog `id`, then the old kiosk id, then `catalogKey`, then the
   name (an old seed's, then the current one), then a renamed row whose other values equal an old seed's.
   The name and value steps skip a row that belongs to another entry (its key or id).
   Only the original 50 adopt a row by name or by its values; for a newer move a row with its name
   is the user's own exercise, and the move is skipped (unless another entry renames that row away in
   the same run). A differently named row holding a newer move's values is left alone too, and the
   move is added.
2. **Missing**: inserted under its catalog id.
3. **Deleted by the user**: stays deleted and unchanged, and is not added back.
4. **Untouched** (its values equal what the catalog last wrote, `catalogHash`; or, for a row the
   catalog never wrote, an old seed's values): moved to the entry's current values. Existing rows keep
   their id. A row with no value yet for `muscleGroups`, `place`, `sides` and `tracking` (written by
   an older version) also counts as untouched when its `catalogHash` is the previous version's hash
   of its values, or the current hash once the entry's values fill the missing fields (an older
   peer synced the catalog's content but dropped those fields). A dropped field (empty on a row the
   current hash vouches for) stays empty when the row is updated, unless the entry changes it: the
   value the row was judged with is a guess, and a synced guess could overwrite an owner's value that
   another engine still holds.
5. **Edited or renamed by the user**: content left alone; only `catalogKey` is filled in.
6. **Newer rev already applied** (`catalogRev` greater than the file's): left alone, never downgraded.

An insert or rename whose name another row holds waits until the other entries ran: if one of them
renamed that row away, it goes through in the same run. A name the user's own exercise holds is skipped.

A demo URL (`mediaUrl`) is not a user edit: a row with no media or a built-in `/media/` path follows
the catalog's; a custom URL is kept.

Rows carry `catalogKey`, `catalogRev` and `catalogHash` (SHA-256 of the compact JSON of name,
muscleGroups, muscleGroup, accessory, the three recommended positions, the three allowed sets sorted,
unilateral, sides, place, tracking and notes; both engines' tests check the same vectors). Writes keep
last-writer-wins stamps (inserts epoch + 1 ms, updates the row's old stamp + 1 ms), so any real edit
still wins sync; the server marks them with `catalogAppliedAt` so paired kiosks get them in their
next delta pull.

Existing installs get the exercise columns at startup, before the reconcile (`ALTER TABLE ... ADD
COLUMN` when missing; the server no longer needs `prisma db push` for them). `muscleGroups`, `place`,
`sides` and `tracking` are stored empty (`NULL`) until a writer that knows them sets them; reads and
the API then use `[muscleGroup]`, `tonal`, `one-side`/`together` (from `unilateral`) and `reps`. Sync
sends the stored value, and an absent or empty one never overwrites the other side's.

## Fields

Each entry has the same fields as an exercise row, plus `key` and `rev`:

| field | notes |
| --- | --- |
| `id` | `uuidv5(SWONAL_CATALOG_NAMESPACE, key)`, see below |
| `key` | stable slug, lowercase words joined by `-` (e.g. `bench-press`) |
| `rev` | content revision, an integer from 1. Bump it when changing fields reconciled into stored exercise rows |
| `name` | unique, shown in the UI |
| `muscleGroup` | the main group, e.g. `Chest`, `Back`, `Legs / Posterior`; must be `muscleGroups[0]` |
| `muscleGroups` | exercise category tags, main one first. Entries are unique and nonblank |
| `muscleProfile` | readiness metadata with `primary` and `secondary` muscle lists. Both engines read it directly from the catalog |
| `accessory` | `HANDLES`, `BAR`, `ROPE`, `ANKLE_STRAPS`, `PILATES_LOOPS` or `BODYWEIGHT` |
| `recommendedHeight` / `recommendedRotation` / `recommendedAngle` | arm positions (height 1-12, rotation 1-6, angle 1-5) |
| `allowedHeights` / `allowedRotations` / `allowedAngles` | acceptable positions; `[]` = only the recommended value. A non-empty set must contain the recommended value |
| `unilateral` | `true` for one arm or leg at a time; must be `sides != "together"` |
| `sides` | `together` (both sides at once), `alternating` (one side, then the other, rep by rep) or `one-side` (all reps on one side, then the other) |
| `place` | `tonal`, or `off-tonal` for a move done away from the machine (e.g. Push-Up) |
| `tracking` | `reps` or `time` |
| `notes` | short description, in our own words |
| `mediaUrl` | `/media/<file>.svg`, a file in both `server-app/data/media` and the kiosk's `assets/media` |

### Sides in routines

A routine runs each set of a `one-side` move as two steps, Side 1 then Side 2, with the same target
reps (per side), weight and mode, and a short "Switch sides" pause between them instead of the block's
rest. A routine item can opt out with `perSide: false` (one step per set) or opt any move in with
`perSide: true`; without it the item follows the exercise's effective `sides`. The exception is an item a
program prescribes (`sourceSet`, `programLoadPct`, `setTargets` or `targetSeconds` set): it splits only
with `perSide: true`, as programs write left and right as their own sets. A note alone doesn't count as
one. With per-set targets both sides get that set's reps, seconds, load and note. Each side is logged as
its own row with `side` 1 or 2, and the two rows count as one set wherever sets are counted. An `alternating` move stays one step per set, and its target counts
both sides. The kiosk, the web client and the server's workout history expand routines the same way;
`fixtures/per-side-steps.json` holds the cases all three are tested against.

## Ids

Built-in ids are deterministic UUIDv5 values:

```
SWONAL_CATALOG_NAMESPACE = c0a421c4-d8b1-4b97-865f-0030209e4b18
id = uuidv5(SWONAL_CATALOG_NAMESPACE, key)
```

Every install gets the same id for the same move, and a built-in id can never equal a user's exercise
id: user exercises get random UUIDv4 ids (version digit `4`), catalog ids have version digit `5`.

Compute an id:

```bash
python3 -c "import uuid,sys; print(uuid.uuid5(uuid.UUID('c0a421c4-d8b1-4b97-865f-0030209e4b18'), sys.argv[1]))" bench-press
```

**Never change or reuse a `key` or `id`.** Routines, set logs, personal records and shared routines
refer to exercises by id. Renaming a move changes `name`, never `key`.

## Changing a move

Edit the entry and bump its `rev` by one. Installs move untouched rows to the new values at their next
start and leave rows their owner edited alone. Never delete an entry or reuse its key (retiring moves
is not supported yet).

## Adding a move

1. Pick a new `key` that was never used before (check `git log -S '"key": "<key>"'`).
2. Compute its `id` with the command above.
3. Add the entry with every field, `rev: 1` (use `[]` for allowed sets you don't need).
4. Run the tests in both packages: `npm test` in `packages/server-app` and
   `./gradlew :app:testDebugUnitTest` in `packages/android-kiosk`. They check the fields, unique
   keys/names/ids, the id formula, enum values, position ranges and allowed sets.

Write names and notes yourself; don't copy text or media from other fitness apps.

## History-based muscle readiness

Open the **History** tab in Companion (`/companion?tab=history`) and select a
lifter to see the front and back muscle maps. Use the **Inspect a muscle** picker,
the map, or a recent-load row to see the last trained date. The colors represent
recent training load. The view shows a baseline message for a profile without
qualifying sets and keeps custom muscle names in the list. The embedded kiosk and optional local server serve
the same view and use their local set history.

![Front and back muscle maps with a scrollable recent-load table](../../docs/screenshots/server_muscle_recovery.png)

The screenshot uses sample workouts. The map and table show load from the
last 72 hours. The view refreshes when it returns to the foreground and every
minute while visible. Select a muscle on the map to see its last logged set
within seven days.

Model version 3 reads the `muscleProfile` field on each built-in exercise in
`exercises.json`. Each profile has a nonempty list of primary muscles and an
explicit list of secondary muscles, which can be empty for isolation exercises. Each primary
contributes 1 weighted set and each secondary contributes 0.5. These are
exercise-based estimates. Custom or unmatched exercises use their saved
muscle tags, with the first tag treated as primary.

The readiness response includes seven-day volume, weighted sets
(`weightedSets`), last trained time, and inferred ownership count. It also
reports 72-hour weighted sets (`recentWeightedSets`) and recent exposure per
muscle. Exposure fades linearly over 72 hours. Both engines derive the view from live sets.
Set ownership takes precedence over legacy session ownership, so edits,
deletions and undo affect the next view.

The kiosk accepts one authenticated readiness request at a time. An overlapping
authenticated request gets HTTP 503 with a one-second `Retry-After` header.
Requests rejected by the kiosk's access policy receive HTTP 401. The dashboard
keeps the last successful result visible if a refresh fails.

## Program movements

The shared library defines 331 exercises. The trainer and server install 146 core exercises at startup. The remaining keys in `program-import.json` are installed only when referenced by a catalog program. The importer uses the shared exercise definitions for hardware settings and keeps existing rows intact. The same JSON file defines the accepted version 3 SQLite schema and the merge queries used by both engines. The program additions include 123 timed bodyweight movements, 15 timed cable movements and 47 rep-tracked cable movements. The bodyweight lateral lunge has its own key because the existing lateral lunge uses resistance. For these additions the SVGs illustrate exercise categories. They are not movement-specific form demos. Imported day prescriptions retain their own timing and rep counts.

The V1 library requires Classic-compatible schedules and movements mapped to supported exercises. Pilates loops and Aero movements are excluded.

### Including new exercises in a version 3 program

Both importers read only movements referenced by scheduled workouts. A known
`movement_matches.catalog_key` uses the installed definition. For a new exercise,
supply a unique lowercase slug and name. If the match or key is absent, the
importer generates `imported-` followed by the lowercase hexadecimal bytes of
the movement ID. Reuse that source ID across packages. Keep the same key and
definition across workouts. A rest row is named `Rest` and has no exercise.

- Supply `movements.name` (1–100 characters) and optional plain-text
  `instructions` (up to 2,000 characters). Set `count_reps` to 1 for reps or
  0 for time. Set both `two_sided` and `alternating` to 0 for simultaneous
  reps, or set exactly one to 1 for separate sides or alternating reps.
- For an unloaded exercise set `on_machine=0` and leave `accessory` empty or
  use `BODYWEIGHT`. The default muscle group is Other.
- For resistance set `on_machine=1`, provide a V1 accessory (Handles,
  StraightBar, Rope or AnkleStraps) and set `movement_matches.method` to
  `custom:<built-in-key>`. Pick a built-in with the same attachment, arm
  positions and muscle groups. For example, a neutral curl can use
  `custom:bicep-curl` with Handles. Unloaded exercises may also specify a
  matching bodyweight setup. Missing cable setups and mismatches reject the
  package before publication.
- A variant receives its own exercise ID and weight history. The importer
  takes no load, external media URL or arm coordinates from the movement.
  Existing edits, deletions and name conflicts still take precedence.

See [the import fixture](program-custom-test.sql) for example rows.
