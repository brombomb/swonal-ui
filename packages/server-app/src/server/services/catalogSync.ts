import { createHash } from 'node:crypto';
import { createReadStream, createWriteStream, existsSync } from 'node:fs';
import { mkdtemp, rm, stat } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { pipeline } from 'node:stream/promises';
import type { Request, Response } from 'express';
import { ZipFile } from 'yazl';
import { z } from 'zod';
import rules from '../../../../catalog/program-import.json';
import { isRequestAuthenticated } from './authService';
import { programLibraryPath } from './programLibrary';
import { MAX_BYTES, importCatalog } from './programImport';

const idsSchema = z.array(z.string().min(1).max(128).refine((id) => !id.includes('\0'))).max(5000);

export function programIds(): string[] {
  const path = programLibraryPath();
  if (!existsSync(path)) return [];
  const db = new DatabaseSync(path, { readOnly: true });
  try {
    db.exec('PRAGMA trusted_schema=OFF');
    if (db.prepare('PRAGMA user_version').get()?.user_version !== 3) throw new Error('Incompatible catalog');
    return idsSchema.parse(db.prepare('SELECT id FROM programs ORDER BY id COLLATE BINARY LIMIT 5001')
      .all().map((row) => row.id));
  } finally {
    db.close();
  }
}

export function programCatalogFingerprint() {
  try {
    return createHash('sha256').update(programIds().join('\0')).digest('hex');
  } catch {
    // An unavailable optional library must never prevent an ordinary workout pull.
    return undefined;
  }
}

export async function receiveCatalog(req: Request, res: Response) {
  const sha = req.get('X-Catalog-SHA256');
  if (!sha || !/^[a-f0-9]{64}$/.test(sha)) {
    res.status(400).json({ error: 'Expected catalog checksum.' });
    return;
  }
  await importCatalog(req, res, sha);
}

// Create a fresh database so only requested programs and their referenced rows leave the server.
function buildSubset(path: string, ids: string[]) {
  const db = new DatabaseSync(path);
  try {
    db.exec('PRAGMA trusted_schema=OFF');
    for (const sql of rules.schema) db.exec(sql);
    db.exec('PRAGMA user_version=3');
    db.prepare('ATTACH DATABASE ? AS incoming').run(programLibraryPath());
    db.exec('BEGIN');
    db.exec('CREATE TEMP TABLE new_programs (id TEXT PRIMARY KEY)');
    const insert = db.prepare('INSERT INTO new_programs VALUES (?)');
    for (const id of ids) insert.run(id);
    for (const sql of rules.merge.slice(1)) db.exec(sql);
    db.exec('COMMIT');
  } finally {
    db.close();
  }
}

let exporting = false;
export async function exportCatalog(req: Request, res: Response) {
  const ids = idsSchema.min(1).safeParse(req.body);
  if (!ids.success) {
    res.status(400).json({ error: 'Expected program IDs.' });
    return;
  }
  if (exporting) {
    res.status(409).json({ error: 'Another catalog is being exported.' });
    return;
  }
  exporting = true;
  let dir: string | undefined;
  try {
    const available = new Set(programIds());
    if (ids.data.some((id) => !available.has(id))) throw new Error('Unknown program');
    dir = await mkdtemp(join(tmpdir(), 'swonal-programs-'));
    const path = join(dir, 'program-library.db');
    const archive = join(dir, 'programs.zip');
    buildSubset(path, ids.data);
    if ((await stat(path)).size > MAX_BYTES) throw new Error('Catalog too large');
    const zip = new ZipFile();
    const hash = createHash('sha256');
    const output = createWriteStream(archive, { flags: 'wx', mode: 0o600 });
    zip.on('error', (err) => output.destroy(err));
    const written = pipeline(zip.outputStream, output);
    zip.outputStream.on('data', (chunk) => hash.update(chunk));
    zip.addFile(path, 'program-library.db');
    zip.end();
    await written;
    const size = (await stat(archive)).size;
    if (size > MAX_BYTES || !isRequestAuthenticated(req)) throw new Error('Cannot transfer');
    res.set('X-Catalog-SHA256', hash.digest('hex'));
    res.set('Content-Length', String(size));
    res.type('application/zip');
    await pipeline(createReadStream(archive), res);
  } catch {
    if (!res.headersSent && !res.destroyed) res.status(400).json({ error: 'Catalog export unavailable.' });
  } finally {
    exporting = false;
    if (dir) await rm(dir, { recursive: true, force: true }).catch(() => {});
  }
}
