import { createHash, randomUUID } from 'node:crypto';
import type { DatabaseSync } from 'node:sqlite';
import { constants, writeFileSync, readFileSync, statSync, mkdirSync, rmSync, copyFileSync, createWriteStream, existsSync, renameSync } from 'node:fs';
import { mkdir, mkdtemp, open, rm } from 'node:fs/promises';
import { crc32 } from 'node:zlib';
import { openPromise } from 'yauzl';
import { pipeline } from 'node:stream/promises';
import { basename, dirname, join } from 'node:path';
import type { Request, Response } from 'express';
import rules from '../../../../catalog/program-import.json';
import { prisma } from '../db';
import type { Prisma } from '@prisma/client';
import { isRequestAuthenticated } from './authService';
import { readCatalogIds, stableId } from './programIds';
import { type CatalogExercise, CATALOG_EXERCISES, reconcileExerciseCatalog } from './exerciseCatalog';
import { catalogVersion, guardCatalogRead, openCatalog, programLibraryPath } from './programLibrary';

export const MAX_ANIMATIONS = 256;
export const MAX_CLIP = 4 * 1024 * 1024;
export const animationKey = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;
type DemoUpgrade = { legacy: string; approved: string };
const upgrades = new Map<string, DemoUpgrade>(Object.entries(rules.demoUpgrades));

export function matchesDemoUpgrade(key: string, url: string, dir: string, clip: string, pair: DemoUpgrade) {
  if (url !== `/media/swonal-form-20261213/${key}.mp4`) return false;
  const old = join(dir, 'swonal-form-20261213', key + '.mp4');
  const destination = join(dir, `program-${key}.mp4`);
  function matchesFile(file: string, expected: string) {
    const stat = statSync(file, { throwIfNoEntry: false });
    return stat?.isFile() && stat.size >= 32 && stat.size <= MAX_CLIP &&
      createHash('sha256').update(readFileSync(file)).digest('hex') === expected;
  }
  return matchesFile(old, pair.legacy) && matchesFile(clip, pair.approved) &&
    (!existsSync(destination) || matchesFile(destination, pair.approved));
}

export function mediaDirectory() {
  const root = basename(__dirname) === 'server' ? '../..' : '../../..';
  return process.env.MEDIA_DIR || (process.env.DATABASE_URL?.startsWith('file:/data/') || existsSync('/data/media') ? '/data/media' : join(__dirname, root, 'data/media'));
}

export const MAX_BYTES = 128 * 1024 * 1024;

function query(path: string, sql: string) {
  const db = openCatalog(path, { readOnly: true });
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
  const check = guardCatalogRead(path);
  const rows = existsSync(path) ? query(path, rules.workouts) : [];
  check();
  return rows.map(({ id, title, seconds, level, area, programs, programNames }) => ({
    id, title, seconds, level, area, programs, programNames: JSON.parse(String(programNames)) as string[],
  }));
}

async function addMovements(path: string, beforeCommit?: () => void, animation?: (key: string, protectedUrl?: string) => string | undefined,
    beforeWrite?: (tx: Prisma.TransactionClient) => Promise<void>, markCommitted?: (tx: Prisma.TransactionClient) => Promise<void>) {
  const known = new Map(CATALOG_EXERCISES.map(e => [e.key, e]));
  const byKey = new Map<string, CatalogExercise>();
  for (const row of query(path, rules.keys)) {
    const { catalog_key: key, name, notes, attachment, sides, tracking, setup } = row;
    if (typeof key !== 'string') throw new Error('Missing movement key');
    const builtin = known.get(key);
    if (builtin) {
      byKey.set(key, builtin);
      continue;
    }
    if (!key.length || key.length > 265 || typeof name !== 'string' || !name.length || name.length > 100 ||
        typeof notes !== 'string' || notes.length > 2000 || typeof attachment !== 'string' ||
        (sides !== 'together' && sides !== 'alternating' && sides !== 'one-side') ||
        (tracking !== 'time' && tracking !== 'reps')) throw new Error('Invalid movement definition');
    // Only inherit a trusted setup. Keep the variant's identity and weight history separate.
    const base = setup === '' && attachment === 'BODYWEIGHT' ? {
      muscleGroup: 'Other', muscleGroups: ['Other'], accessory: attachment, place: 'off-tonal' as const,
      recommendedHeight: 1, recommendedRotation: 4, recommendedAngle: 2,
      allowedHeights: [], allowedRotations: [], allowedAngles: [],
    } : known.get(String(setup));
    if (!base || base.accessory !== attachment) throw new Error('Missing or incompatible V1 setup');
    const entry: CatalogExercise = {
      ...base, key, name, notes, id: stableId(`swonal:movement:${key}`), rev: 1, mediaUrl: '',
      sides, unilateral: sides !== 'together', tracking, muscleProfile: undefined,
    };
    if (byKey.has(key) && JSON.stringify(byKey.get(key)) !== JSON.stringify(entry)) {
      throw new Error('Conflicting movement definitions');
    }
    byKey.set(key, entry);
  }
  const entries = [...byKey.values()];
  const validateAndPublish = beforeCommit && (async (tx: Prisma.TransactionClient) => {
    const matched = await tx.exercise.findMany({
      where: { catalogKey: { in: entries.map(entry => entry.key) }, deletedAt: null },
      select: { catalogKey: true },
    });
    const counts = new Map<string, number>();
    for (const row of matched) if (row.catalogKey) counts.set(row.catalogKey, (counts.get(row.catalogKey) ?? 0) + 1);
    const unresolved = entries.find(entry => counts.get(entry.key) !== 1);
    if (unresolved) throw new Error(`Unresolved movement: ${unresolved.name}`);
    beforeCommit();
    await markCommitted?.(tx);
  });
  const result = await reconcileExerciseCatalog(prisma, {
    // This same path is used by stdio MCP, whose stdout is reserved for protocol frames.
    log: { log: console.error, warn: console.warn },
    entries, legacy: [], insertOnly: true, beforeCommit: validateAndPublish, animation, beforeWrite,
  });
  if (result.errors.length) throw new Error('Invalid movements');
  return result.inserted;
}

export async function addInstalledProgramMovements() {
  await recoverCatalogPublication();
  const path = programLibraryPath();
  const check = guardCatalogRead(path);
  if (existsSync(path)) await addMovements(path, undefined, undefined, async tx => {
    await lockPublication(tx);
    check();
  });
}

export function validateProgramCatalog(db: DatabaseSync) {
  db.exec('PRAGMA trusted_schema=OFF');
  const objects = db.prepare('SELECT sql FROM sqlite_master WHERE sql IS NOT NULL LIMIT 18').all();
  if (db.prepare('PRAGMA user_version').get()?.user_version !== 3 ||
      JSON.stringify(objects.map((r) => r.sql).sort()) !== JSON.stringify([...rules.schema].sort()) ||
      db.prepare('PRAGMA quick_check(1)').get()?.quick_check !== 'ok' ||
      db.prepare('PRAGMA foreign_key_check').get()) throw new Error('Invalid schema');
  readCatalogIds(db);
  const counts = db.prepare(rules.validate).get();
  if (!counts) throw new Error('Invalid schedule');
  const [programs, workouts] = Object.values(counts).map(Number);
  if (!(programs > 0 && programs <= 5000 && workouts > 0 && workouts <= 50000)) throw new Error('Invalid size');
}

export async function mergeCatalog(upload: string, staged: string, authorized: () => boolean, clips = new Map<string, string>(),
    onExercisesChanged?: () => void) {
  const source = openCatalog(upload, { readOnly: true });
  try {
    validateProgramCatalog(source);
    if (clips.size) {
      const keys = new Set(source.prepare(rules.animationKeys).all().map(row => Object.values(row)[0]));
      for (const key of clips.keys()) if (!keys.has(key)) throw new Error('Unreferenced clip');
    }
  } finally { source.close(); }
  await recoverCatalogPublication(onExercisesChanged);
  const path = programLibraryPath();
  const version = catalogVersion(path);
  const existing = !!version;
  if (existing) copyFileSync(path, staged);
  const db = openCatalog(staged);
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
    validateProgramCatalog(db);
    programs = Number(db.prepare('SELECT count(*) AS n FROM new_programs').get()?.n);
    workouts = Number(db.prepare('SELECT count(*) AS n FROM new_workouts').get()?.n);
  } finally {
    db.close();
  }
  const movementsAdded = await publishCatalog(staged, path, version, authorized, clips);
  notifyExercisesChanged(onExercisesChanged);
  return { programs, workouts, movementsAdded };
}

// Serialize recovery and publication with a write lock on the primary SQLite database.
const publicationKey = 'programCatalogPublication';
type Publication = { id: string; previous: boolean; files: string[]; stagedMedia?: boolean };
const journalPath = (path: string) => path + '.publication.json';
const previousPath = (path: string) => path + '.publication.previous';

async function lockPublication(tx: Prisma.TransactionClient) {
  return tx.appSetting.upsert({
    where: { key: publicationKey },
    create: { key: publicationKey, value: '' },
    update: { key: publicationKey },
  });
}

function writePublication(path: string, publication: Publication) {
  const journal = journalPath(path);
  writeFileSync(journal + '.tmp', JSON.stringify(publication), { flush: true });
  renameSync(journal + '.tmp', journal);
}

// Express static ignores dotfiles. Keep clips private through the primary commit,
// then finish publication from the durable journal, including after a process exit.
const pendingClip = (key: string, id: string) => join(mediaDirectory(), `.program-${key}.${id}.tmp`);

function recoverPublicationLocked(path: string, committedId: string) {
  const journal = journalPath(path);
  if (!existsSync(journal)) return;
  const publication = JSON.parse(readFileSync(journal, 'utf8')) as Publication;
  if (publication.id !== committedId) {
    if (publication.previous) {
      // Copy rather than consume the previous file so recovery can itself be interrupted.
      copyFileSync(previousPath(path), path + '.rollback');
      renameSync(path + '.rollback', path);
    } else {
      rmSync(path, { force: true });
    }
    for (const key of publication.files) {
      if (animationKey.test(key) && key.length <= 128) {
        const file = join(mediaDirectory(), `program-${key}.mp4`);
        if (publication.stagedMedia) rmSync(pendingClip(key, publication.id), { force: true });
        else {
          // Previous publishers renamed the clip before committing.
          rmSync(file, { force: true });
          rmSync(file + '.' + publication.id + '.tmp', { force: true });
        }
      }
    }
  } else if (publication.stagedMedia) {
    for (const key of publication.files) {
      if (!animationKey.test(key) || key.length > 128) throw new Error('Invalid clip journal');
      const file = join(mediaDirectory(), `program-${key}.mp4`);
      const pending = pendingClip(key, publication.id);
      if (existsSync(file)) rmSync(pending, { force: true });
      else renameSync(pending, file);
    }
  }
  rmSync(journal);
  try { rmSync(previousPath(path), { force: true }); }
  catch { console.warn('[programs] Could not remove the previous catalog copy.'); }
  return publication.id === committedId;
}

function notifyExercisesChanged(notify?: () => void) {
  try { notify?.(); }
  catch { console.warn('[programs] Catalog published but the exercise notification failed.'); }
}

export async function recoverCatalogPublication(onExercisesChanged?: () => void) {
  const path = programLibraryPath();
  if (!existsSync(journalPath(path))) return;
  const published = await prisma.$transaction(async tx => {
    const marker = await lockPublication(tx);
    return recoverPublicationLocked(path, marker.value);
  });
  if (published) notifyExercisesChanged(onExercisesChanged);
}

class CatalogPublicationPending extends Error {
  constructor() {
    super('Catalog saved. Finalization is pending. Retry sync or restart the server.');
  }
}

// The HTTP server and stdio MCP can run in separate processes. Keep the recovery
// record until the primary database confirms whether movement changes committed.
async function publishCatalog(staged: string, path: string, version: string | undefined,
    authorized: () => boolean, clips: Map<string, string>) {
  if (!authorized()) throw new Error('Authentication expired');
  const publication: Publication = { id: randomUUID(), previous: !!version, files: [], stagedMedia: true };
  let movementsAdded: number;
  try {
    movementsAdded = await addMovements(staged, () => {
      if (!authorized()) throw new Error('Authentication expired');
      renameSync(staged, path);
    }, (key, protectedUrl) => {
      const clip = clips.get(key);
      if (!clip || !animationKey.test(key) || key.length > 128) return;
      const dir = mediaDirectory();
      if (protectedUrl && protectedUrl !== `/media/program-${key}.mp4`) {
        const pair = upgrades.get(key);
        if (!pair || !matchesDemoUpgrade(key, protectedUrl, dir, clip, pair)) return;
      }
      mkdirSync(dir, { recursive: true });
      const file = join(dir, `program-${key}.mp4`);
      if (!existsSync(file)) {
        publication.files.push(key);
        writePublication(path, publication);
        copyFileSync(clip, pendingClip(key, publication.id), constants.COPYFILE_EXCL);
      }
      return `/media/program-${key}.mp4`;
    }, async tx => {
      const marker = await lockPublication(tx);
      recoverPublicationLocked(path, marker.value);
      if (catalogVersion(path) !== version) throw new Error('Catalog changed. Retry the operation.');
      if (version) copyFileSync(path, previousPath(path));
      writePublication(path, publication);
    }, async tx => {
      await tx.appSetting.update({ where: { key: publicationKey }, data: { value: publication.id } });
      if (!authorized()) throw new Error('Authentication expired');
    });
  } catch (error) {
    await recoverCatalogPublication();
    throw error;
  }
  // The primary transaction has committed. Keep its journal on any finalization
  // failure so the next pull can finish without uploading the archive again.
  try {
    await recoverCatalogPublication();
  } catch {
    if (existsSync(journalPath(path))) throw new CatalogPublicationPending();
  }
  return movementsAdded;
}

// Sniff the uploaded bytes. Neither the filename nor the archive controls the output path.
async function catalogSource(upload: string, directory: string, clips: Map<string, string>) {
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
    if (zip.entryCount < 1 || zip.entryCount > MAX_ANIMATIONS + 1) throw new Error('Invalid archive');
    let database: string | undefined;
    let total = 0;
    for await (const entry of zip.eachEntry()) {
      total += entry.uncompressedSize;
      if (total > MAX_BYTES || entry.isEncrypted()) throw new Error('Invalid entry');
      const key = /^animations\x2f([a-z0-9-]{1,128})\.mp4$/.exec(entry.fileName)?.[1];
      let dest: string;
      if (key && animationKey.test(key)) {
        if (clips.has(key) || entry.uncompressedSize < 32 || entry.uncompressedSize > MAX_CLIP) throw new Error('Invalid clip');
        dest = join(directory, 'clip-' + clips.size);
        clips.set(key, dest);
      } else {
        if (database || !/^[^/\\]+\.(db|sqlite3?)$/i.test(entry.fileName) || entry.uncompressedSize < 512)
          throw new Error('Invalid database');
        database = dest = join(directory, 'catalog.db');
      }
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
      if (key) {
        const clip = await open(dest, 'r');
        try {
          const header = Buffer.alloc(8);
          await clip.read(header, 0, 8, 0);
          if (header.readUInt32BE(4) !== 0x66747970) throw new Error('Expected MP4');
        } finally { await clip.close(); }
      }
    }
    if (!database) throw new Error('Missing database');
    return database;
  } finally {
    zip.close();
  }
}

let importing = false;
export async function appendLibraryProgram(write: (db: DatabaseSync) => boolean) {
  if (importing) throw new Error('Catalog is busy. Try again.');
  importing = true;
  let temp: string | undefined;
  try {
    await recoverCatalogPublication();
    const path = programLibraryPath();
    const version = catalogVersion(path);
    await mkdir(dirname(path), { recursive: true });
    temp = await mkdtemp(join(dirname(path), '.catalog-'));
    const staged = join(temp, 'created.db');
    const check = guardCatalogRead(path);
    if (version) copyFileSync(path, staged);
    check();
    const db = openCatalog(staged);
    try {
      db.exec('PRAGMA trusted_schema=OFF');
      if (version) validateProgramCatalog(db);
      else {
        for (const sql of rules.schema) db.exec(sql);
        db.exec('PRAGMA user_version=3');
      }
      db.exec('BEGIN');
      if (!write(db)) return 0;
      db.exec('COMMIT');
      validateProgramCatalog(db);
    } finally {
      db.close();
    }
    if (statSync(staged).size > MAX_BYTES) throw new Error('Program library exceeds the V1 transfer limit.');
    return await publishCatalog(staged, path, version, () => true, new Map());
  } finally {
    importing = false;
    if (temp) await rm(temp, { recursive: true, force: true }).catch(() => {});
  }
}

export async function importCatalog(req: Request, res: Response, expectedSha?: string,
    onExercisesChanged?: () => void) {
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
    const clips = new Map<string, string>();
    const source = await catalogSource(upload, temp, clips);
    res.json(await mergeCatalog(source, join(temp, 'merged.db'), () => isRequestAuthenticated(req), clips, onExercisesChanged));
  } catch (error) {
    if (error instanceof CatalogPublicationPending) {
      res.status(503).json({ committed: true, publicationPending: true, error: error.message });
      return;
    }
    res.status(400).json({ error: 'Could not import. Check the version 3 catalog and available storage.' });
  } finally {
    importing = false;
    if (temp) await rm(temp, { recursive: true, force: true }).catch(() => {});
  }
}
