import { prisma } from '../db';
import { existsSync, statSync } from 'node:fs';
import { basename, resolve } from 'node:path';

// Earlier Node 22 builds can still run core HTTP, MCP and primary database backups.
// Resolve the optional SQLite binding only when opening a catalog.
export function openCatalog(path: string, options?: import('node:sqlite').DatabaseSyncOptions) {
  const { DatabaseSync } = require('node:sqlite') as typeof import('node:sqlite');
  return new DatabaseSync(path, options ?? {});
}

// Optional read-only catalog. No account information or sign-in on either workout engine.
export function programLibraryPath() {
  // HTTP bundles live in dist/server, while stdio and the source module are one level deeper.
  const root = basename(__dirname) === 'server' ? '../..' : '../../..';
  return process.env.SWONAL_PROGRAM_LIBRARY_DB ||
    (process.env.DATABASE_URL?.startsWith('file:/data/') ? '/data/program-library.db' :
      resolve(__dirname, root, 'data/program-library.db'));
}

export function catalogVersion(path: string) {
  const stat = statSync(path, { throwIfNoEntry: false, bigint: true });
  return stat && [stat.dev, stat.ino, stat.mtimeNs, stat.size].join(':');
}

// Both publication and rollback atomically replace the catalog. Check its identity across
// the entire read as well as the journal, which can appear and disappear during a read.
export function guardCatalogRead(path = programLibraryPath()) {
  const version = catalogVersion(path);
  const check = () => {
    if (statSync(path + '.publication.json', { throwIfNoEntry: false }) || catalogVersion(path) !== version) {
      throw new Error('Catalog publication pending or changed. Retry the operation.');
    }
  };
  check();
  return check;
}

export async function readProgramLibrary(id?: string, workoutId?: string, movements = false) {
  const path = programLibraryPath();
  const check = guardCatalogRead(path);
  if (!existsSync(path)) return [];
  const db = openCatalog(path, { readOnly: true });
  try {
    db.exec('PRAGMA trusted_schema=OFF');
    if (db.prepare('PRAGMA user_version').get()?.user_version !== 3) return [];
    if (movements) {
      const rows = db.prepare(`
        SELECT d.program_id, group_concat(DISTINCT coalesce(x.swonal_name, m.name)) AS names
        FROM program_workouts d JOIN workout_sets s ON s.workout_id = d.workout_id
        JOIN movements m ON m.id = s.movement_id JOIN movement_matches x ON x.movement_id = m.id
        WHERE x.method <> 'rest' GROUP BY d.program_id
      `).all();
      return rows;
    }
    if (workoutId) {
      const rows = db
        .prepare(
          `
        SELECT d.*,w.round AS sourceRound,w.repetition,w.repetition_total AS repetitionTotal,w.practice,
          CASE WHEN json_valid(w.prescription_json) THEN CASE WHEN json_type(w.prescription_json,'$.note')='text'
            THEN substr(json_extract(w.prescription_json,'$.note'),1,500) END END AS note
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
    check();
  }
}
