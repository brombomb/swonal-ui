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
   name (current or an old seed's), then a renamed row whose other values equal an old seed's.
   Only the original 50 adopt a row by name; for a newer move a row with its name is the user's own
   exercise, and the move is skipped.
2. **Missing**: inserted under its catalog id (never for a `retired` entry).
3. **Deleted by the user**: stays deleted and unchanged, and is not added back.
4. **Untouched** (its values equal what the catalog last wrote, `catalogHash`, or an old seed's
   values): moved to the entry's current values. Existing rows keep their id.
5. **Edited or renamed by the user**: content left alone; only `catalogKey` is filled in.
6. **`retired: true`**: the row is hidden from pickers, the library and lists (`retiredAt`), never
   deleted, and still loads by id for routines and history. A row the user edited stays visible.
   An entry that is merely missing from the file retires nothing.
7. **Newer rev already applied** (`catalogRev` greater than the file's): left alone, never downgraded.

A demo URL (`mediaUrl`) is not a user edit: a row with no media or a built-in `/media/` path follows
the catalog's; a custom URL is kept.

Rows carry `catalogKey`, `catalogRev` and `catalogHash` (SHA-256 of the compact JSON of name,
muscleGroup, accessory, the three recommended positions, the three allowed sets sorted, unilateral and
notes; both engines' tests check the same vectors). Writes keep last-writer-wins stamps (inserts
epoch + 1 ms, updates the row's old stamp + 1 ms), so any real edit still wins sync; the server marks
them with `catalogAppliedAt` so paired kiosks get them in their next delta pull.

## Fields

Each entry has the same fields as an exercise row, plus `key` and `rev`:

| field | notes |
| --- | --- |
| `id` | `uuidv5(SWONAL_CATALOG_NAMESPACE, key)`, see below |
| `key` | stable slug, lowercase words joined by `-` (e.g. `bench-press`) |
| `rev` | content revision, an integer from 1; bump it whenever you change the entry |
| `retired` | optional, `true` to retire the move (see above); never delete an entry |
| `name` | unique, shown in the UI |
| `muscleGroup` | e.g. `Chest`, `Back`, `Legs / Posterior` |
| `accessory` | `HANDLES`, `BAR`, `ROPE` or `BODYWEIGHT` |
| `recommendedHeight` / `recommendedRotation` / `recommendedAngle` | arm positions (height 1-12, rotation 1-6, angle 1-5) |
| `allowedHeights` / `allowedRotations` / `allowedAngles` | acceptable positions; `[]` = only the recommended value. A non-empty set must contain the recommended value |
| `unilateral` | `true` for one arm or leg at a time |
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

## Changing or retiring a move

Edit the entry and bump its `rev` by one. Installs move untouched rows to the new values at their next
start and leave rows their owner edited alone. To remove a move, set `"retired": true` (and bump
`rev`); never delete the entry or reuse its key.

## Adding a move

1. Pick a new `key` that was never used before (check `git log -S '"key": "<key>"'`).
2. Compute its `id` with the command above.
3. Add the entry with every field, `rev: 1` (use `[]` for allowed sets you don't need).
4. Run the tests in both packages: `npm test` in `packages/server-app` and
   `./gradlew :app:testDebugUnitTest` in `packages/android-kiosk`. They check the fields, unique
   keys/names/ids, the id formula, enum values, position ranges and allowed sets.

Write names and notes yourself; don't copy text or media from other fitness apps.
