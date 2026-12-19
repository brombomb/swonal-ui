import { prisma } from '../db';
import { existsSync } from 'node:fs';
import { basename, resolve } from 'node:path';

// Optional read-only catalog. No account information or sign-in on either workout engine.
export function programLibraryPath() {
  // HTTP bundles live in dist/server, while stdio and the source module are one level deeper.
  const root = basename(__dirname) === 'server' ? '../..' : '../../..';
  return process.env.SWONAL_PROGRAM_LIBRARY_DB || resolve(__dirname, root, 'data/program-library.db');
}

export async function readProgramLibrary(id?: string, workoutId?: string) {
  const path = programLibraryPath();
  if (!existsSync(path)) return [];
  const { DatabaseSync } = await import('node:sqlite');
  const db = new DatabaseSync(path, { readOnly: true });
  try {
    db.exec('PRAGMA trusted_schema=OFF');
    if (db.prepare('PRAGMA user_version').get()?.user_version !== 3) return [];
    if (workoutId) {
      const rows = db
        .prepare(
          `
        SELECT d.*,w.round AS sourceRound,w.repetition,w.repetition_total AS repetitionTotal,w.practice
        FROM set_details d JOIN workout_sets w ON w.workout_id=d.workoutId AND w.position=d.position
        WHERE d.workoutId=? ORDER BY d.position
      `,
        )
        .all(workoutId);
      const keys = rows.flatMap((row) => (typeof row.catalogKey === 'string' ? [row.catalogKey] : []));
      const exercises = await prisma.exercise.findMany({
        where: { deletedAt: null, catalogKey: { in: [...new Set(keys)] } },
        select: { id: true, name: true, catalogKey: true },
      });
      return rows.map((row) => {
        const matches = exercises.filter((e) => e.catalogKey === row.catalogKey);
        const local = matches.length === 1 ? matches[0] : undefined;
        return { ...row, exerciseId: local?.id ?? null, swonalName: local?.name ?? null };
      });
    }
    if (id)
      return db
        .prepare(
          `
      SELECT number, week, day, workout_id AS workoutId, title, duration_seconds AS seconds,
        (SELECT group_concat(weekday) FROM program_cadence c WHERE c.program_id=program_workouts.program_id) AS cadence
      FROM program_workouts WHERE program_id=? ORDER BY number
    `,
        )
        .all(id);
    return db.prepare('SELECT * FROM program_summary ORDER BY name COLLATE NOCASE').all();
  } finally {
    db.close();
  }
}
