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
| `rev` | content revision, an integer from 1; bump it whenever you change the entry |
| `name` | unique, shown in the UI |
| `muscleGroup` | the main group, e.g. `Chest`, `Back`, `Legs / Posterior`; must be `muscleGroups[0]` |
| `muscleGroups` | every group the move works, main one first; no blanks or duplicates |
| `accessory` | `HANDLES`, `BAR`, `ROPE`, `ANKLE_STRAPS` or `BODYWEIGHT` |
| `recommendedHeight` / `recommendedRotation` / `recommendedAngle` | arm positions (height 1-12, rotation 1-6, angle 1-5) |
| `allowedHeights` / `allowedRotations` / `allowedAngles` | acceptable positions; `[]` = only the recommended value. A non-empty set must contain the recommended value |
| `unilateral` | `true` for one arm or leg at a time; must be `sides != "together"` |
| `sides` | `together` (both sides at once), `alternating` (one side, then the other, rep by rep) or `one-side` (all reps on one side, then the other) |
| `place` | `tonal`, or `off-tonal` for a move done away from the machine (e.g. Push-Up) |
| `tracking` | `reps` or `time` |
| `notes` | short description, in our own words |
| `mediaUrl` | `/media/<file>.svg`, a file in both `server-app/data/media` and the kiosk's `assets/media` |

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
