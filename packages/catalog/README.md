# Exercise catalog

`exercises.json` holds swonal's built-in exercises. It is the one source for both engines:

- **server-app**: `prisma/seed.ts` seeds from it (via `src/server/services/exerciseCatalog.ts`; the
  build inlines it into `dist/`). The Docker image gets it as the build context `catalog`.
- **android-kiosk**: Gradle copies it into the APK assets (`assets/catalog/exercises.json`, task
  `syncCatalogAssets`), and a fresh kiosk seeds from it.

Today the catalog only affects fresh installs (an empty exercise table). Existing installs keep their rows.

## Fields

Each entry has the same fields as an exercise row, plus `key`:

| field | notes |
| --- | --- |
| `id` | `uuidv5(SWONAL_CATALOG_NAMESPACE, key)`, see below |
| `key` | stable slug, lowercase words joined by `-` (e.g. `bench-press`) |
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

## Adding a move

1. Pick a new `key` that was never used before (check `git log -S '"key": "<key>"'`).
2. Compute its `id` with the command above.
3. Add the entry with every field (use `[]` for allowed sets you don't need).
4. Run the tests in both packages: `npm test` in `packages/server-app` and
   `./gradlew :app:testDebugUnitTest` in `packages/android-kiosk`. They check the fields, unique
   keys/names/ids, the id formula, enum values, position ranges and allowed sets.

Write names and notes yourself; don't copy text or media from other fitness apps.
