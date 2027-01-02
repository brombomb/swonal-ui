import type { DatabaseSync } from 'node:sqlite';
import { z } from 'zod';
import { prisma } from '../db';
import { ASSISTS, COMPOSITE_MODES, WEIGHT_MODES } from '../modeCombos';
import { CATALOG_EXERCISES } from './exerciseCatalog';
import { libraryBlocks } from './libraryEnrollment';
import { readProgramLibrary } from './programLibrary';
import { appendLibraryProgram } from './programImport';
import { stableId } from './programIds';
import { programInput } from './programs';

const key = z
  .string()
  .trim()
  .min(1)
  .max(128)
  .regex(/^[^\0]+$/);
const setTarget = z.strictObject({
  reps: z.number().int().min(1).max(500).optional(),
  seconds: z.number().int().min(1).max(3600).optional(),
  programLoadPct: z.number().min(1).max(100).optional(),
  mode: z.enum([...WEIGHT_MODES, ...ASSISTS, ...COMPOSITE_MODES]).optional(),
  restSeconds: z.number().int().min(0).max(600).optional(),
  note: z.string().trim().max(500).optional(),
});
const step = z.strictObject({
  setTargets: z
    .array(setTarget)
    .min(1)
    .max(100)
    .optional()
    .describe(
      'One target per set. Use reps or seconds and optional programLoadPct, mode, restSeconds and note.',
    ),
  exerciseId: key.optional().describe('ID from list_exercises. Use this or catalogKey.'),
  catalogKey: z.string().min(1).max(265).optional().describe('Portable V1 movement key, e.g. bench-press.'),
  sets: z.number().int().min(1).max(100).default(1),
  reps: z.number().int().min(1).max(500).optional(),
  seconds: z.number().int().min(1).max(3600).optional(),
  restSeconds: z.number().int().min(0).max(600).default(0).describe('Rest after each set, after both sides.'),
  warmUp: z.boolean().default(false),
  mode: z.enum([...WEIGHT_MODES, ...ASSISTS, ...COMPOSITE_MODES]).default('standard'),
  weightPercentage: z
    .number()
    .min(1)
    .max(100)
    .optional()
    .describe('Percent of each lifter’s personalized load.'),
});
const workout = z.strictObject({
  key,
  title: z.string().trim().min(1).max(256),
  durationSeconds: z.number().int().positive().max(86400).optional(),
  area: z.enum(['FULL BODY', 'UPPER BODY', 'LOWER BODY', 'CORE']).optional(),
  steps: z.array(step).min(1).max(1000),
});

export const libraryProgramInput = programInput.pick({ name: true, description: true, level: true }).extend({
  goals: z
    .array(z.enum(['Build Muscle', 'Improve Fitness', 'Get Lean']))
    .max(3)
    .default([]),
  trainingType: key.optional(),
  equipment: z
    .array(z.enum(['Bench', 'Roller']))
    .max(2)
    .default([])
    .describe('Additional equipment. Cable attachments are inferred.'),
  weekdays: z
    .array(z.number().int().min(0).max(6))
    .min(1)
    .max(7)
    .optional()
    .describe('Optional distinct weekdays, Sunday 0 through Saturday 6. One per weekly slot.'),
  workouts: z
    .array(workout)
    .max(364)
    .default([])
    .describe('New workout definitions. Each key must appear in weeks.'),
  weeks: z
    .array(z.array(key).min(1).max(7))
    .min(1)
    .max(52)
    .describe(
      'Equal-length weeks in training order. Each slot is a new workout key or existing library workoutId. Repeats allowed.',
    ),
});

type Workout = z.infer<typeof workout>;
const equipment = new Map([
  ['HANDLES', 'Handles'],
  ['BAR', 'StraightBar'],
  ['ANKLE_STRAPS', 'AnkleStraps'],
  ['PILATES_LOOPS', 'PilatesLoops'],
  ['ROPE', 'Rope'],
]);
const builtins = new Map(CATALOG_EXERCISES.map((e) => [e.key, e]));

async function exerciseIndex() {
  const rows = await prisma.exercise.findMany({
    select: { id: true, name: true, catalogKey: true, deletedAt: true, accessory: true },
  });
  const byId = new Map(rows.map((e) => [e.id, e]));
  const byKey = new Map<string, typeof rows>();
  for (const e of rows) if (e.catalogKey) byKey.set(e.catalogKey, [...(byKey.get(e.catalogKey) ?? []), e]);
  return { byId, byKey, names: new Set(rows.map((e) => e.name.toLowerCase())) };
}
type Index = Awaited<ReturnType<typeof exerciseIndex>>;

function resolveMovement(db: DatabaseSync, index: Index, item: Workout['steps'][number]) {
  if (!!item.exerciseId === !!item.catalogKey) throw Error('Specify exactly one exerciseId or catalogKey.');
  const local = item.exerciseId ? index.byId.get(item.exerciseId) : undefined;
  const key = item.catalogKey ?? local?.catalogKey;
  if (!key || local?.deletedAt) throw Error('Choose a live V1 catalog exercise from list_exercises.');
  const matches = index.byKey.get(key) ?? [];
  const active = matches.filter((e) => !e.deletedAt);
  if (active.length > 1 || (matches.length && !active.length))
    throw Error('Ambiguous or deleted movement: ' + key);
  const builtin = builtins.get(key);
  if (!builtin) {
    // Reuse the original setup and movement identity of an imported V1 variant.
    const existing = db
      .prepare(
        `SELECT m.id,m.two_sided FROM movements m JOIN movement_matches x ON x.movement_id=m.id
      WHERE x.catalog_key=? AND x.method <> 'rest' ORDER BY m.id LIMIT 1`,
      )
      .get(key);
    if (!existing || !active.length)
      throw Error('Unknown V1 movement. Import the movement and its demo first: ' + key);
    return { id: String(existing.id), single: existing.two_sided === 1, accessory: active[0].accessory };
  }
  if (active.length && active[0].accessory !== builtin.accessory)
    throw Error('Incompatible attachment: ' + key);
  if (!active.length && (index.byId.has(builtin.id) || index.names.has(builtin.name.toLowerCase())))
    throw Error('Existing exercise conflicts with ' + key);
  const id = stableId('swonal:library:movement:' + key);
  const single = builtin.sides === 'one-side';
  db.prepare('INSERT OR IGNORE INTO movements VALUES(?,?,?,?,?,?,?,?,?)').run(
    id,
    builtin.name,
    Number(builtin.accessory !== 'BODYWEIGHT'),
    builtin.accessory,
    Number(single),
    Number(builtin.sides === 'alternating'),
    Number(builtin.tracking === 'reps'),
    builtin.notes,
    null,
  );
  db.prepare('INSERT OR IGNORE INTO movement_matches VALUES(?,?,?,?)').run(id, key, builtin.name, 'catalog');
  if (!db.prepare('SELECT 1 FROM movement_matches WHERE movement_id=? AND catalog_key=?').get(id, key))
    throw Error('Movement ID conflict.');
  return { id, single, accessory: builtin.accessory };
}

function writeWorkout(db: DatabaseSync, index: Index, w: Workout, id: string, level: string) {
  db.prepare('INSERT INTO workouts VALUES(?,?,?,?,NULL,?)').run(
    id,
    w.title,
    w.durationSeconds ?? null,
    level,
    w.area ?? null,
  );
  const insert =
    db.prepare(`INSERT INTO workout_sets(workout_id,position,movement_id,block_number,repetition,repetition_total,
    side,reps,seconds,weight_percentage,warm_up,prescription_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)`);
  const flag = db.prepare('INSERT INTO set_modes VALUES(?,?,?)');
  const rest = stableId('swonal:library:rest');
  let position = 0;
  for (const [block, item] of w.steps.entries()) {
    if (item.setTargets && item.setTargets.length !== item.sets) throw Error('Provide one target per set.');
    if (item.reps != null && item.seconds != null) throw Error('Choose reps or seconds.');
    const move = resolveMovement(db, index, item);
    for (let n = 1; n <= item.sets; n++) {
      const override = item.setTargets?.[n - 1];
      const reps = override?.reps ?? (override?.seconds == null ? item.reps : undefined);
      const seconds = override?.seconds ?? (override?.reps == null ? item.seconds : undefined);
      if ((reps == null) === (seconds == null)) throw Error('Give each set either reps or seconds.');
      const mode = override?.mode ?? item.mode;
      const weightPercentage = override?.programLoadPct ?? item.weightPercentage;
      const restSeconds = override?.restSeconds ?? item.restSeconds;
      if (move.accessory === 'BODYWEIGHT' && (mode !== 'standard' || weightPercentage != null))
        throw Error('Bodyweight movements cannot use resistance modes or load percentages.');
      const sides = move.single ? ['left', 'right'] : [null];
      if (position + sides.length + Number(restSeconds > 0) > 1000)
        throw Error('Too many steps in ' + w.title);
      if (restSeconds) {
        db.prepare("INSERT OR IGNORE INTO movements(id,name) VALUES(?,'Rest')").run(rest);
        db.prepare("INSERT OR IGNORE INTO movement_matches VALUES(?,NULL,'Rest','rest')").run(rest);
      }
      for (const side of sides) {
        insert.run(
          id,
          ++position,
          move.id,
          block + 1,
          n,
          item.sets,
          side,
          reps ?? null,
          seconds ?? null,
          weightPercentage ?? null,
          Number(item.warmUp),
          JSON.stringify({ note: override?.note }),
        );
        if (mode !== 'standard')
          for (const part of mode.split('+')) flag.run(id, position, part === 'smart_flex' ? 'flex' : part);
      }
      if (restSeconds)
        insert.run(id, ++position, rest, block + 1, null, null, null, null, restSeconds, null, 0, '{}');
    }
  }
}

export async function createLibraryProgram(input: z.infer<typeof libraryProgramInput>) {
  const { weeks, workouts, weekdays, name, description, goals, trainingType } = input;
  const level = input.level ?? 'All levels';
  const frequency = weeks[0].length;
  if (weeks.some((w) => w.length !== frequency)) throw Error('Use the same number of workouts each week.');
  if (weekdays && (weekdays.length !== frequency || new Set(weekdays).size !== frequency))
    throw Error('Choose one distinct weekday per slot.');
  const scheduled = new Set(weeks.flat());
  const ids = new Map<string, string>();
  const libraryId = stableId('swonal:library:program:' + JSON.stringify(input));
  const index = await exerciseIndex();
  // Existing library workouts must still be executable, including after an exercise deletion.
  const defined = new Set(workouts.map((w) => w.key));
  const accessories = new Map(
    [...index.byId.values()].filter((e) => !e.deletedAt).map((e) => [e.id, e.accessory]),
  );
  for (const workoutId of scheduled) {
    if (!defined.has(workoutId)) {
      const rows = await readProgramLibrary(undefined, workoutId);
      if (!rows.length) throw Error('Unknown library workoutId or workout key: ' + workoutId);
      libraryBlocks(rows, accessories);
    }
  }
  let created = false;
  const movementsAdded = await appendLibraryProgram((db) => {
    if (db.prepare('SELECT 1 FROM programs WHERE id=?').get(libraryId)) return false;
    const find = db.prepare('SELECT title,duration_seconds FROM workouts WHERE id=?');
    for (const w of workouts) {
      if (ids.has(w.key) || find.get(w.key) || !scheduled.has(w.key))
        throw Error('Duplicate, ambiguous or unused workout key: ' + w.key);
      const id = stableId(libraryId + ':workout:' + w.key);
      writeWorkout(db, index, w, id, level);
      ids.set(w.key, id);
    }
    db.prepare('INSERT INTO programs VALUES(?,?,?,?,?,?,?,?)').run(
      libraryId,
      name,
      description ?? '',
      level,
      weeks.length,
      frequency,
      'mcp',
      trainingType ?? null,
    );
    for (const goal of new Set(goals))
      db.prepare('INSERT INTO program_goals VALUES(?,?,?)').run(libraryId, goal, goal);
    for (const day of weekdays ?? [])
      db.prepare('INSERT INTO program_cadence VALUES(?,?)').run(libraryId, day + 1);
    const slot = db.prepare('INSERT INTO program_workouts VALUES(?,?,?,?,?,?,?,?)');
    let n = 0;
    for (const [week, days] of weeks.entries())
      for (const [day, key] of days.entries()) {
        const id = ids.get(key) ?? key;
        const row = find.get(id);
        if (!row) throw Error('Unknown library workoutId or workout key: ' + key);
        slot.run(libraryId, ++n, week + 1, day + 1, libraryId + ':' + n, id, row.title, row.duration_seconds);
      }
    const gear = db
      .prepare(
        `SELECT DISTINCT m.accessory FROM program_workouts d JOIN workout_sets s ON s.workout_id=d.workout_id
      JOIN movements m ON m.id=s.movement_id WHERE d.program_id=?`,
      )
      .all(libraryId);
    const addGear = db.prepare('INSERT OR IGNORE INTO program_accessories VALUES(?,?)');
    for (const value of input.equipment) addGear.run(libraryId, value);
    for (const row of gear) {
      const raw = String(row.accessory);
      const value = equipment.get(raw.toUpperCase()) ?? raw;
      if (['Handles', 'StraightBar', 'Rope', 'Bench', 'Roller', 'AnkleStraps', 'PilatesLoops'].includes(value))
        addGear.run(libraryId, value);
    }
    created = true;
    return true;
  });
  return {
    libraryId,
    created,
    name,
    weeks: weeks.length,
    workoutsPerWeek: frequency,
    workouts: weeks.flat().length,
    movementsAdded,
  };
}
