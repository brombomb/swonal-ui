import { createHash } from 'node:crypto';
import { DatabaseSync } from 'node:sqlite';
import { copyFileSync, createWriteStream, existsSync, renameSync } from 'node:fs';
import { mkdir, mkdtemp, open, rm } from 'node:fs/promises';
import { crc32 } from 'node:zlib';
import { openPromise } from 'yauzl';
import { pipeline } from 'node:stream/promises';
import { dirname, join } from 'node:path';
import type { Request, Response } from 'express';
import rules from '../../../../catalog/program-import.json';
import { prisma } from '../db';
import { isRequestAuthenticated } from './authService';
import { CATALOG_EXERCISES, reconcileExerciseCatalog } from './exerciseCatalog';
import { programLibraryPath } from './programLibrary';

export const MAX_BYTES = 128 * 1024 * 1024;

function query(path: string, sql: string) {
  const db = new DatabaseSync(path, { readOnly: true });
  try {
    db.exec('PRAGMA trusted_schema=OFF');
    if (db.prepare('PRAGMA user_version').get()?.user_version !== 3) return [];
    return db.prepare(sql).all();
  } finally {
    db.close();
  }
}

export function programWorkouts() {
  const path = programLibraryPath();
  return existsSync(path) ? query(path, rules.workouts) : [];
}

async function addMovements(path: string, beforeCommit?: () => void) {
  const keys = new Set(query(path, rules.keys).map((row) => row.catalog_key));
  const entries = CATALOG_EXERCISES.filter((e) => keys.has(e.key));
  if (entries.length !== keys.size) throw new Error('Unknown movement');
  const result = await reconcileExerciseCatalog(prisma, { entries, legacy: [], insertOnly: true, beforeCommit });
  if (result.errors.length) throw new Error('Invalid movements');
  return result.inserted;
}

export async function addInstalledProgramMovements() {
  const path = programLibraryPath();
  if (existsSync(path)) await addMovements(path);
}

function validate(db: DatabaseSync) {
  db.exec('PRAGMA trusted_schema=OFF');
  const objects = db.prepare('SELECT sql FROM sqlite_master WHERE sql IS NOT NULL LIMIT 18').all();
  if (db.prepare('PRAGMA user_version').get()?.user_version !== 3 ||
      JSON.stringify(objects.map((r) => r.sql).sort()) !== JSON.stringify([...rules.schema].sort()) ||
      db.prepare('PRAGMA quick_check(1)').get()?.quick_check !== 'ok' ||
      db.prepare('PRAGMA foreign_key_check').get()) throw new Error('Invalid schema');
  const counts = db.prepare(rules.validate).get();
  if (!counts) throw new Error('Invalid schedule');
  const [programs, workouts] = Object.values(counts).map(Number);
  if (!(programs > 0 && programs <= 5000 && workouts > 0 && workouts <= 50000)) throw new Error('Invalid size');
}

// Merge into a private sibling file. Readers keep using the previous catalog until publication.
export async function mergeCatalog(upload: string, staged: string, authorized: () => boolean) {
  const source = new DatabaseSync(upload, { readOnly: true });
  try { validate(source); } finally { source.close(); }
  const path = programLibraryPath();
  const existing = existsSync(path);
  if (existing) copyFileSync(path, staged);
  const db = new DatabaseSync(staged);
  let programs: number, workouts: number;
  try {
    db.exec('PRAGMA trusted_schema=OFF');
    if (!existing) {
      for (const sql of rules.schema) db.exec(sql);
      db.exec('PRAGMA user_version=3');
    }
    db.prepare('ATTACH DATABASE ? AS incoming').run(upload);
    db.exec('BEGIN');
    for (const sql of rules.merge) db.exec(sql);
    db.exec('COMMIT');
    db.exec('DETACH DATABASE incoming');
    validate(db);
    programs = Number(db.prepare('SELECT count(*) AS n FROM new_programs').get()?.n);
    workouts = Number(db.prepare('SELECT count(*) AS n FROM new_workouts').get()?.n);
  } finally {
    db.close();
  }
  if (!authorized()) throw new Error('Authentication expired');
  const movementsAdded = await addMovements(staged, () => {
    if (!authorized()) throw new Error('Authentication expired');
    renameSync(staged, path);
  });
  return { programs, workouts, movementsAdded };
}

// Sniff the uploaded bytes. Neither the filename nor the archive controls the output path.
async function catalogSource(upload: string, directory: string) {
  const handle = await open(upload, 'r');
  try {
    const signature = Buffer.alloc(2);
    await handle.read(signature);
    if (signature.toString('hex') !== '504b') return upload;
  } finally {
    await handle.close();
  }

  const zip = await openPromise(upload, { autoClose: false, strictFileNames: true });
  try {
    if (zip.entryCount !== 1) throw new Error('Expected one catalog');
    for await (const entry of zip.eachEntry()) {
      if (!/^[^/\\]+\.(db|sqlite3?)$/i.test(entry.fileName) || entry.isEncrypted() ||
          entry.uncompressedSize < 512 || entry.uncompressedSize > MAX_BYTES) throw new Error('Invalid entry');
      const dest = join(directory, 'catalog.db');
      let checksum = 0;
      let bytes = 0;
      await pipeline(
        await zip.openReadStreamPromise(entry),
        async function* (chunks) {
          for await (const chunk of chunks) {
            bytes += chunk.length;
            if (bytes > entry.uncompressedSize) throw new Error('Invalid size');
            checksum = crc32(chunk, checksum);
            yield chunk;
          }
        },
        createWriteStream(dest, { flags: 'wx', mode: 0o600 }),
      );
      if (bytes !== entry.uncompressedSize || checksum !== entry.crc32) throw new Error('Corrupt catalog');
      return dest;
    }
    throw new Error('Empty archive');
  } finally {
    zip.close();
  }
}

let importing = false;
export async function importCatalog(req: Request, res: Response, expectedSha?: string) {
  const size = Number(req.headers['content-length']);
  if (!req.is('application/octet-stream') || req.headers['content-encoding'] ||
      req.headers['transfer-encoding'] || !Number.isSafeInteger(size) || size < 512 || size > MAX_BYTES) {
    res.status(size > MAX_BYTES ? 413 : 400).json({ error: 'Choose a version 3 catalog of at most 128 MiB.' });
    return;
  }
  if (importing) {
    res.status(409).json({ error: 'Another catalog is importing.' });
    return;
  }
  importing = true;
  let temp: string | undefined;
  try {
    const parent = dirname(programLibraryPath());
    await mkdir(parent, { recursive: true });
    temp = await mkdtemp(join(parent, '.catalog-'));
    const upload = join(temp, 'upload.db');
    const digest = expectedSha ? createHash('sha256') : undefined;
    if (digest) req.on('data', (chunk) => digest.update(chunk));
    await pipeline(req, createWriteStream(upload, { flags: 'wx', mode: 0o600 }));
    if (digest && digest.digest('hex') !== expectedSha) throw new Error('Catalog checksum mismatch');
    const source = await catalogSource(upload, temp);
    res.json(await mergeCatalog(source, join(temp, 'merged.db'), () => isRequestAuthenticated(req)));
  } catch {
    res.status(400).json({ error: 'Could not import. Check the version 3 catalog and available storage.' });
  } finally {
    importing = false;
    if (temp) await rm(temp, { recursive: true, force: true }).catch(() => {});
  }
}
