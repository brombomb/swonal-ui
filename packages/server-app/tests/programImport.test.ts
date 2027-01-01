import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { unzipSync, zipSync } from 'fflate';
import { DatabaseSync } from 'node:sqlite';
import type { Prisma } from '@prisma/client';
import { existsSync, mkdirSync, renameSync, writeFileSync, mkdtempSync, readFileSync, rmSync, truncateSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, it, vi } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer } from '../src/server/index';
import rules from '../../catalog/program-import.json';
import { matchesDemoUpgrade, mergeCatalog, recoverCatalogPublication } from '../src/server/services/programImport';
import { readProgramLibrary } from '../src/server/services/programLibrary';
import { programCatalogFingerprint, programIds } from '../src/server/services/catalogSync';
import { snapshotProgramLibrary } from '../src/server/services/backupService';
import { stableId } from '../src/server/services/programIds';
import { CATALOG_EXERCISES, reconcileExerciseCatalog } from '../src/server/services/exerciseCatalog';

it('returns separate memberships for a shared workout with commas in a program name', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'program-memberships-'));
  const path = join(dir, 'catalog.db');
  vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', path);
  try {
    const db = new DatabaseSync(path);
    try {
      db.exec('PRAGMA user_version=3');
      for (const sql of rules.schema) db.exec(sql);
      db.exec(readFileSync('../catalog/program-import-test.sql', 'utf8'));
      db.exec("INSERT INTO programs VALUES ('q','Power, Plus','','Beginner',1,1,'test',NULL)");
      db.exec("INSERT INTO program_workouts VALUES ('q',1,1,1,'other','w','Press day',120)");
    } finally { db.close(); }
    const server = await createSwonalServer({ port: 0, connectDaemonWs: false });
    try {
      const response = await fetch('http://127.0.0.1:' + server.port + '/api/program-library/workouts');
      expect(await response.json()).toMatchObject([{title:'Press day', programs:expect.any(String),
        programNames:expect.arrayContaining(['Test plan', 'Power, Plus'])}]);
    } finally { await server.close(); }
  } finally {
    vi.unstubAllEnvs();
    rmSync(dir, {recursive:true, force:true});
  }
});

it('imports only program workouts and their missing movements, without overwriting or enrolling', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'program-test-'));
  const target = join(dir, 'catalog.db');
  vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', target);
  const src = join(dir, 'source.db');
  const fixture = new DatabaseSync(src);
  fixture.exec('PRAGMA user_version=3');
  for (const sql of rules.schema) fixture.exec(sql);
  fixture.exec(readFileSync('../catalog/program-import-test.sql', 'utf8'));
  const key = 'resisted-star-reach';
  const unused = 'rotational-chop';
  fixture.prepare("UPDATE movement_matches SET catalog_key=? WHERE movement_id='m'").run(key);
  fixture.prepare("UPDATE movement_matches SET catalog_key=? WHERE movement_id='other'").run(unused);
  fixture.close();
  const server = await createSwonalServer({ port: 0, connectDaemonWs: false });
  const url = 'http://127.0.0.1:' + server.port + '/api/program-library';
  const upload = (body = readFileSync(src)) => fetch(url + '/import', { method: 'POST',
    headers: { 'Content-Type': 'application/octet-stream' }, body });
  try {
    await prisma.exercise.deleteMany({ where: { catalogKey: { in: [key, unused] } } });
    let checks = 0;
    await expect(mergeCatalog(src, join(dir, 'expired.db'), () => ++checks === 1)).rejects.toThrow('Authentication expired');
    expect(await prisma.exercise.count({ where: { catalogKey: key } })).toBe(0);
    expect(await (await fetch(url)).json()).toEqual([]);
    const backupUrl = url.replace('/program-library', '/admin/backup/program-library');
    expect((await fetch(backupUrl)).status).toBe(404);
    const invalidId = new DatabaseSync(src);
    invalidId.exec(`
      PRAGMA foreign_keys=OFF;
      UPDATE programs SET id='p'||char(0)||'x';
      UPDATE program_workouts SET program_id='p'||char(0)||'x';
      UPDATE program_cadence SET program_id='p'||char(0)||'x';
    `);
    invalidId.close();
    expect((await upload()).status).toBe(400);
    expect(existsSync(target)).toBe(false);
    const invalidPosition = new DatabaseSync(src);
    invalidPosition.exec(`
      PRAGMA foreign_keys=OFF;
      UPDATE programs SET id='p';
      UPDATE program_workouts SET program_id='p';
      UPDATE program_cadence SET program_id='p';
    `);
    invalidPosition.exec("UPDATE workout_sets SET position=2 WHERE workout_id='w'");
    invalidPosition.close();
    expect((await upload()).status).toBe(400);
    const fixedPosition = new DatabaseSync(src);
    fixedPosition.exec("UPDATE workout_sets SET position=1 WHERE workout_id='w'");
    fixedPosition.close();
    // A deleted movement must remain deleted and cannot be published as an executable program.
    const movement = CATALOG_EXERCISES.find(e => e.key === key)!;
    await prisma.exercise.create({ data: {
      id: movement.id, catalogKey: key, name: movement.name, muscleGroup: movement.muscleGroup,
      accessory: movement.accessory, recommendedHeight: movement.recommendedHeight,
      recommendedRotation: movement.recommendedRotation, recommendedAngle: movement.recommendedAngle,
      deletedAt: new Date(),
    } });
    expect((await upload()).status).toBe(400);
    expect(await (await fetch(url)).json()).toEqual([]);
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: movement.id } })).deletedAt).not.toBeNull();
    await prisma.exercise.delete({ where: { id: movement.id } });
    const data = readFileSync(src);
    const zipped = (entries: Record<string, Uint8Array>) => Buffer.from(zipSync(entries));
    expect((await upload(zipped({ '../unsafe.db': data }))).status).toBe(400);
    expect((await upload(zipped({ 'one.db': data, 'two.db': data }))).status).toBe(400);
    const corrupt = zipped({ 'catalog.db': data });
    corrupt[corrupt.lastIndexOf(Buffer.from('PK\x01\x02')) + 16] ^= 1;
    expect((await upload(corrupt)).status).toBe(400);
    expect(await prisma.exercise.count({ where: { catalogKey: key } })).toBe(0);
    const stdout = vi.spyOn(console, 'log');
    const stderr = vi.spyOn(console, 'error');
    const imported = await upload(zipped({ 'program-library.db': data })).finally(() => {
      const catalogMessages = expect.stringContaining('[catalog]');
      try {
        expect(stdout).not.toHaveBeenCalledWith(catalogMessages);
        expect(stderr).toHaveBeenCalledWith(catalogMessages);
      } finally {
        stdout.mockRestore();
        stderr.mockRestore();
      }
    });
    expect(await (await fetch(url + '/movements')).json()).toEqual({ p: 'Bench Press' });
    expect(await imported.json()).toEqual({ programs: 1, workouts: 1, movementsAdded: 1 });
    const backup = await fetch(backupUrl);
    expect(backup.status).toBe(200);
    const backupFile = join(dir, 'backup.db');
    writeFileSync(backupFile, Buffer.from(await backup.arrayBuffer()));
    const saved = new DatabaseSync(backupFile, { readOnly: true });
    try { expect(saved.prepare('SELECT id FROM programs').all()).toEqual([{ id: 'p' }]); }
    finally { saved.close(); }
    expect(await prisma.exercise.count({ where: { catalogKey: unused } })).toBe(0);
    const previousCatalog = readFileSync(target);
    const second = new DatabaseSync(src);
    second.exec("INSERT INTO programs SELECT 'q','Second plan',description,level,weeks,workouts_per_week,source,training_type FROM programs WHERE id='p'");
    second.exec("INSERT INTO program_workouts VALUES ('q',1,1,1,'other-slot','unused','Other day',120)");
    second.close();
    const transact = prisma.$transaction.bind(prisma);
    const failCommit = vi.spyOn(prisma, '$transaction').mockImplementationOnce((async (run: (tx: Prisma.TransactionClient) => Promise<unknown>) => {
      return transact(async tx => {
        await run(tx);
        await expect(readProgramLibrary()).rejects.toThrow('Catalog publication');
        expect(() => programIds()).toThrow('Catalog publication');
        expect(programCatalogFingerprint()).toBeUndefined();
        expect(() => snapshotProgramLibrary(join(dir, 'uncommitted.db'))).toThrow('Catalog publication');
        throw new Error('Transaction rolled back after publication');
      });
    }) as typeof prisma.$transaction);
    try {
      await expect(mergeCatalog(src, join(dir, 'rollback.db'), () => true)).rejects.toThrow('Transaction rolled back');
    } finally { failCommit.mockRestore(); }
    expect(readFileSync(target)).toEqual(previousCatalog);
    expect(await prisma.exercise.count({ where: { catalogKey: unused } })).toBe(0);
    // Recreate an interrupted publication before and after its primary DB commit.
    const journal = target + '.publication.json';
    const previous = target + '.publication.previous';
    writeFileSync(previous, previousCatalog);
    writeFileSync(target, 'uncommitted replacement');
    writeFileSync(journal, JSON.stringify({ id: 'not-committed', previous: true, files: [] }));
    await recoverCatalogPublication();
    expect(readFileSync(target)).toEqual(previousCatalog);
    await recoverCatalogPublication();
    const marker = await prisma.appSetting.findUniqueOrThrow({ where: { key: 'programCatalogPublication' } });
    writeFileSync(previous, 'older catalog');
    writeFileSync(journal, JSON.stringify({ id: marker.value, previous: true, files: [] }));
    await recoverCatalogPublication();
    expect(readFileSync(target)).toEqual(previousCatalog);
    expect(existsSync(journal)).toBe(false);
    const restoreSource = new DatabaseSync(src);
    restoreSource.exec("DELETE FROM program_workouts WHERE program_id='q'; DELETE FROM programs WHERE id='q'");
    restoreSource.close();
    const id = CATALOG_EXERCISES.find(e => e.key === key)!.id;
    await prisma.exercise.update({ where: { id }, data: { name: 'Edited' } });
    const changed = new DatabaseSync(src);
    changed.exec("UPDATE workouts SET title='Changed'");
    changed.close();
    expect(await (await upload()).json()).toEqual({ programs: 0, workouts: 0, movementsAdded: 0 });
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id } })).name).toBe('Edited');
    expect(await (await fetch(url + '/workouts')).json()).toMatchObject([{ title: 'Press day' }]);
    const { id: userId } = await prisma.user.create({ data: { name: 'Test' } });
    const prepare = () => fetch(url + '/workouts', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, workoutId: 'w' }) }).then(r => r.json());
    const deleted = await prisma.user.create({ data: { name: 'Deleted', deletedAt: new Date() } });
    for (const invalid of ['missing', deleted.id]) {
      const response = await fetch(url + '/workouts', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: invalid, workoutId: 'w' }) });
      expect(response.status).toBe(400);
      expect(await prisma.workoutTemplate.count({ where: { userId: invalid } })).toBe(0);
    }
    const template = await prepare();
    expect(template.blocks[0].items[0].exerciseId).toBe(id);
    expect((await prepare()).id).toBe(template.id);
    await prisma.workoutTemplate.update({ where: { id: template.id }, data: { deletedAt: new Date() } });
    const preparedAgain = await prepare();
    expect(preparedAgain.id).not.toBe(template.id);
    expect((await prepare()).id).toBe(preparedAgain.id);
    expect((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: template.id } })).deletedAt).not.toBeNull();

    expect(await prisma.trainingProgram.count({ where: { userId } })).toBe(0);
    const plan = await fetch(url.replace('/program-library', '/programs'), {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, libraryId: 'p' }),
    }).then(r => r.json());
    expect(plan.weeks[0][0]).not.toBe(template.id);
    expect((await prepare()).id).toBe(plan.weeks[0][0]);
    const deletion = { id: plan.id, userId, deletedAtMs: Date.now() };
    const removed = await fetch(url.replace('/program-library', '/sync/push'), {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ programDeletions: [deletion] }),
    });
    expect(await removed.json()).toMatchObject({ acceptedCounts: { programDeletions: 1 } });
    const enroll = () => fetch(url.replace('/program-library', '/programs'), {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, libraryId: 'p' }),
    }).then(r => r.json());
    const repeated = await enroll();
    expect(repeated.id).not.toBe(plan.id);
    expect(repeated.weeks).toEqual(plan.weeks);
    expect((await enroll()).id).toBe(repeated.id);
    await fetch(url.replace('/program-library', '/sync/push'), {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ programDeletions: [{ ...deletion, id: repeated.id }] }),
    });
    await prisma.workoutTemplate.update({ where: { id: plan.weeks[0][0] }, data: { deletedAt: new Date() } });
    const replacement = await enroll();
    expect(replacement.id).not.toBe(repeated.id);
    expect(replacement.weeks[0][0]).toBe(stableId(`${plan.id}:1:1`));

    const invalid = new DatabaseSync(src);
    invalid.exec('DROP VIEW set_details');
    invalid.close();
    expect((await upload()).status).toBe(400);
    expect(await (await fetch(url)).json()).toMatchObject([{ name: 'Test plan' }]);
  } finally {
    await server.close();
    vi.unstubAllEnvs();
    rmSync(dir, { recursive: true, force: true });
  }
});

it('syncs only missing program IDs and checks compressed transfers before merging', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'catalog-sync-'));
  const target = join(dir, 'catalog.db');
  vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', target);
  const server = await createSwonalServer({ port: 0, connectDaemonWs: false });
  const sync = 'http://127.0.0.1:' + server.port + '/api/sync';
  const url = sync + '/program-catalog';
  const digest = (data: Buffer | string) => createHash('sha256').update(data).digest('hex');
  const pull = () => fetch(sync + '/pull?since=1').then(r => r.json());
  const download = (ids: string[]) => fetch(url + '/export', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(ids),
  });
  const upload = (body: Buffer, sha: string) => fetch(url, {
    method: 'POST', headers: { 'Content-Type': 'application/octet-stream', 'X-Catalog-SHA256': sha }, body,
  });
  try {
    expect((await pull()).programCatalogSha256).toBe(digest(''));
    const fixture = new DatabaseSync(target);
    fixture.exec('PRAGMA user_version=3');
    for (const sql of rules.schema) fixture.exec(sql);
    fixture.exec(readFileSync('../catalog/program-import-test.sql', 'utf8'));
    fixture.exec("INSERT INTO programs SELECT 'q','Other plan',description,level,weeks,workouts_per_week,source,training_type FROM programs");
    fixture.exec("INSERT INTO program_workouts VALUES ('q',1,1,1,'other-slot','unused','Other day',120)");
    fixture.close();
    expect((await pull()).programCatalogSha256).toBe(digest('p\0q'));
    expect(await (await fetch(url)).json()).toEqual(['p', 'q']);
    expect((await download(['unknown'])).status).toBe(400);
    const exported = await download(['p']);
    expect(exported.status).toBe(200);
    const data = Buffer.from(await exported.arrayBuffer());
    expect(exported.headers.get('X-Catalog-SHA256')).toBe(digest(data));
    vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', join(dir, 'peer.db'));
    expect((await upload(data, digest('wrong'))).status).toBe(400);
    expect(await (await fetch(url)).json()).toEqual([]);
    expect(await (await upload(data, digest(data))).json()).toMatchObject({ programs: 1, workouts: 1 });
    expect(await (await fetch(url)).json()).toEqual(['p']);
    expect(await (await upload(data, digest(data))).json()).toMatchObject({ programs: 0, workouts: 0 });
    expect((await pull()).programCatalogSha256).toBe(digest('p'));
    vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', target);
    const media = join(dir, 'media');
    vi.stubEnv('MEDIA_DIR', media);
    mkdirSync(media);
    const expanded = new DatabaseSync(target);
    try {
      for (let i = 0; i < 33; i++) {
        const key = `fixture-clip-${i}`;
        expanded.prepare('INSERT INTO movements (id,name) VALUES (?,?)').run(key, key);
        expanded.prepare('INSERT INTO movement_matches VALUES (?,?,?,?)').run(key, key, key, 'name');
        expanded.prepare("INSERT INTO workout_sets (workout_id,position,movement_id,reps,prescription_json) VALUES ('w',?,?,8,'{}')").run(i + 2, key);
        const file = join(media, `program-${key}.mp4`);
        writeFileSync(file, Buffer.from([0, 0, 0, 32, 102, 116, 121, 112]));
        truncateSync(file, 4 * 1024 * 1024);
      }
    } finally { expanded.close(); }
    expect((await download(['p','q'])).status).toBe(400);
    const bounded = await download(['p']);
    expect(bounded.status).toBe(200);
    const boundedBytes = Buffer.from(await bounded.arrayBuffer());
    expect(bounded.headers.get('X-Catalog-SHA256')).toBe(digest(boundedBytes));
    const entries = unzipSync(boundedBytes, { filter: entry => entry.name === 'program-library.db' });
    expect(entries['program-library.db']).toBeDefined();
  } finally {
    await server.close();
    vi.unstubAllEnvs();
    rmSync(dir, { recursive: true, force: true });
  }
}, 30_000); // Allow slower CI runners to transfer and verify the 132 MiB catalog.

it('creates new movements once and rejects a mismatched V1 setup before publication', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'custom-moves-'));
  const target = join(dir, 'catalog.db');
  vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', target);
  const src = join(dir, 'source.db');
  let attempt = 0;
  vi.stubEnv('MEDIA_DIR', join(dir, 'media'));
  const server = await createSwonalServer({ port: 0, connectDaemonWs: false });
  const upload = (key: string, tag: number) => fetch('http://127.0.0.1:' + server.port + '/api/program-library/import', {
    method: 'POST', headers: { 'Content-Type': 'application/octet-stream' },
    body: Buffer.from(zipSync({
      'program-library.db': readFileSync(src),
      [`animations/${key}.mp4`]: Buffer.concat([Buffer.from([0, 0, 0, 32]), Buffer.from('ftypisom'), Buffer.alloc(32, tag)]),
    })),
  });
  const install = () => mergeCatalog(src, join(dir, 'stage-' + attempt++ + '.db'), () => true);
  const keys = ['neutral-curl', 'imported-77616c6c'];
  const where = { catalogKey: { in: keys } };
  try {
    const fixture = new DatabaseSync(src);
    fixture.exec('PRAGMA user_version=3');
    for (const sql of rules.schema) fixture.exec(sql);
    for (const file of ['program-import-test', 'program-custom-test']) {
      fixture.exec(readFileSync(`../catalog/${file}.sql`, 'utf8'));
    }
    fixture.exec("UPDATE movements SET accessory='Rope' WHERE id='curl'");
    fixture.close();
    await expect(install()).rejects.toThrow('incompatible V1 setup');
    expect(await prisma.exercise.count({ where })).toBe(0);
    const repair = new DatabaseSync(src);
    repair.exec("UPDATE movements SET accessory='Handles' WHERE id='curl'");
    repair.close();
    expect((await upload('unused', 1)).status).toBe(400);
    const clipUrl = 'http://127.0.0.1:' + server.port + '/media/program-neutral-curl.mp4';
    const transact = prisma.$transaction.bind(prisma);
    let observed = 0;
    const rollback = vi.spyOn(prisma, '$transaction').mockImplementationOnce((async (run: (tx: Prisma.TransactionClient) => Promise<unknown>) => {
      return transact(async tx => {
        await run(tx);
        observed = (await fetch(clipUrl)).status;
        throw new Error('Forced rollback');
      });
    }) as typeof prisma.$transaction);
    try {
      expect((await upload('neutral-curl', 9)).status).toBe(400);
      expect(observed).toBe(404);
      expect((await fetch(clipUrl)).status).toBe(404);
    } finally { rollback.mockRestore(); }
    // Lose access to staged media immediately after the primary commit.
    const media = join(dir, 'media');
    const offline = join(dir, 'offline');
    const afterCommit = vi.spyOn(prisma, '$transaction').mockImplementationOnce((async (run: (tx: Prisma.TransactionClient) => Promise<unknown>) => {
      const result = await transact(run);
      renameSync(media, offline);
      return result;
    }) as typeof prisma.$transaction);
    const pending = await upload('neutral-curl', 1).finally(() => afterCommit.mockRestore());
    expect(pending.status).toBe(503);
    expect(await pending.json()).toMatchObject({ committed: true, publicationPending: true });
    expect(await prisma.exercise.count({ where })).toBe(2);
    expect(existsSync(target + '.publication.json')).toBe(true);
    const pull = async () => {
      const response = await fetch('http://127.0.0.1:' + server.port + '/api/sync/pull?since=0');
      expect(response.ok).toBe(true);
      return response.json();
    };
    expect((await pull()).programCatalogSha256).toBeUndefined();
    expect(existsSync(target + '.publication.json')).toBe(true);
    renameSync(offline, media);
    const expected = createHash('sha256').update('p').digest('hex');
    expect((await pull()).programCatalogSha256).toBe(expected);
    expect((await pull()).programCatalogSha256).toBe(expected);
    expect(existsSync(target + '.publication.json')).toBe(false);
    const clip = await fetch(clipUrl);
    expect(clip.status).toBe(200);
    expect(clip.headers.get('cache-control')).toContain('no-store');
    expect((await fetch(clipUrl + '%ZZ')).status).toBe(400);
    for (const url of [clipUrl, clipUrl.replace('program-', '%70rogram-'), clipUrl + '%2Funused%2F..']) {
      expect((await fetch(url, { headers: { 'X-Forwarded-For': '192.0.2.1', Range: 'bytes=0-8' } })).status).toBe(401);
    }
    expect((await (await upload('neutral-curl', 2)).json()).movementsAdded).toBe(0);
    expect(readFileSync(join(dir, 'media/program-neutral-curl.mp4')).at(-1)).toBe(1);
    // A receiver can have the canonical URL from exercise sync before the clip arrives.
    rmSync(join(dir, 'media/program-neutral-curl.mp4'));
    expect((await upload('neutral-curl', 3)).status).toBe(200);
    const notify = vi.fn(() => { throw new Error('observer unavailable'); });
    const retry = () => mergeCatalog(src, join(dir, 'notify-' + attempt++ + '.db'), () => true, new Map(), notify);
    await expect(retry()).resolves.toMatchObject({ programs: 0, workouts: 0, movementsAdded: 0 });
    expect(notify).toHaveBeenCalledTimes(1);
    expect(readFileSync(join(dir, 'media/program-neutral-curl.mp4')).at(-1)).toBe(3);
    const bench = await prisma.exercise.findFirstOrThrow({ where: { catalogKey: 'bench-press' } });
    try {
      expect((await upload('bench-press', 1)).status).toBe(200);
      expect((await prisma.exercise.findUniqueOrThrow({ where: { id: bench.id } })).mediaUrl)
        .toBe('/media/program-bench-press.mp4');
    } finally {
      await prisma.exercise.update({ where: { id: bench.id }, data: { mediaUrl: bench.mediaUrl, updatedAt: bench.updatedAt } });
    }
    const subset = await fetch('http://127.0.0.1:' + server.port + '/api/sync/program-catalog/export', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(['p']),
    });
    expect(Object.keys(unzipSync(new Uint8Array(await subset.arrayBuffer()))).sort()).toEqual([
      'animations/bench-press.mp4', 'animations/neutral-curl.mp4', 'program-library.db',
    ]);
    await prisma.exercise.updateMany({ where: { catalogKey: keys[1] }, data: { mediaUrl: '/media/own.svg' } });
    expect((await upload(keys[1], 1)).status).toBe(200);
    expect(existsSync(join(dir, 'media/program-imported-77616c6c.mp4'))).toBe(false);
    expect(await prisma.exercise.findMany({ where, orderBy: { name: 'asc' } })).toMatchObject([
      { name: 'Neutral Curl', mediaUrl: '/media/program-neutral-curl.mp4', accessory: 'HANDLES', notes: 'Keep wrists straight' },
      { name: 'Wall Reach', mediaUrl: '/media/own.svg', accessory: 'BODYWEIGHT', sides: 'alternating' },
    ]);
    await prisma.exercise.updateMany({ where: { catalogKey: keys[1] }, data: { mediaUrl: null } });
    expect((await (await upload(keys[1], 1)).json()).movementsAdded).toBe(0);
    expect((await prisma.exercise.findFirstOrThrow({ where: { catalogKey: keys[1] } })).mediaUrl)
      .toBe('/media/program-imported-77616c6c.mp4');
  } finally {
    await server.close();
    await prisma.exercise.deleteMany({ where });
    vi.unstubAllEnvs();
    rmSync(dir, { recursive: true, force: true });
  }
});

it('repairs a stripped long movement key only for a matching live deterministic identity', async () => {
  const key = 'imported-' + '61'.repeat(56);
  const id = stableId('swonal:movement:' + key);
  const entry = { ...CATALOG_EXERCISES[0], key, id, name: 'Long-key movement' };
  const where = { id };
  const reconcile = () => reconcileExerciseCatalog(prisma, { insertOnly: true, entries: [entry], legacy: [] });
  try {
    await reconcile();
    await prisma.exercise.update({ where, data: { catalogKey: null, name: 'Independent exercise' } });
    expect((await reconcile()).linked).toBe(0);
    await prisma.exercise.update({ where, data: { name: entry.name, deletedAt: new Date() } });
    expect((await reconcile()).linked).toBe(0);
    await prisma.exercise.update({ where, data: { deletedAt: null } });
    expect((await reconcile()).linked).toBe(1);
    expect((await prisma.exercise.findUniqueOrThrow({ where })).catalogKey).toBe(key);
    expect((await reconcile()).linked).toBe(0);
  } finally {
    await prisma.exercise.deleteMany({ where });
  }
});

it('only upgrades a verified legacy demo with its approved replacement', () => {
  const dir = mkdtempSync(join(tmpdir(), 'demo-upgrade-'));
  try {
    mkdirSync(join(dir, 'swonal-form-20261213'));
    const old = join(dir, 'swonal-form-20261213/bench-press.mp4');
    const clip = join(dir, 'candidate.mp4');
    const dest = join(dir, 'program-bench-press.mp4');
    writeFileSync(old, Buffer.alloc(64, 1));
    writeFileSync(clip, Buffer.alloc(64, 2));
    const digest = (file: string) => createHash('sha256').update(readFileSync(file)).digest('hex');
    const pair = { legacy: digest(old), approved: digest(clip) };
    const url = '/media/swonal-form-20261213/bench-press.mp4';
    const matches = () => matchesDemoUpgrade('bench-press', url, dir, clip, pair);
    expect(matches()).toBe(true);
    expect(matchesDemoUpgrade('bench-press', '/media/custom.mp4', dir, clip, pair)).toBe(false);
    expect(matchesDemoUpgrade('bench-press', url, dir, old, pair)).toBe(false);
    expect(matchesDemoUpgrade('bench-press', url, dir, clip, rules.demoUpgrades['bench-press'])).toBe(false);
    writeFileSync(dest, readFileSync(old));
    expect(matches()).toBe(false);
    writeFileSync(dest, readFileSync(clip));
    expect(matches()).toBe(true);
    writeFileSync(old, readFileSync(clip));
    expect(matches()).toBe(false);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

it('recovers actual process exits immediately before and after catalog commit', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'program-crash-'));
  const target = join(dir, 'catalog.db');
  const source = join(dir, 'source.db');
  vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', target);
  vi.stubEnv('MEDIA_DIR', join(dir, 'media'));
  const fixture = new DatabaseSync(source);
  fixture.exec('PRAGMA user_version=3');
  for (const sql of rules.schema) fixture.exec(sql);
  fixture.exec(readFileSync('../catalog/program-import-test.sql', 'utf8'));
  fixture.close();
  const clip = join(dir, 'clip.mp4');
  const destination = join(dir, 'media/program-bench-press.mp4');
  writeFileSync(clip, Buffer.alloc(64, 7));
  const script = `
    const { prisma } = require('./src/server/db.ts');
    const { mergeCatalog } = require('./src/server/services/programImport.ts');
    const original = prisma.$transaction.bind(prisma);
    prisma.$transaction = async (run, options) => {
      const result = await original(async tx => {
        const value = await run(tx);
        if (process.env.CRASH_POINT === 'before') process.exit(73);
        return value;
      }, options);
      process.exit(73);
      return result;
    };
    mergeCatalog(process.env.CRASH_SOURCE, process.env.CRASH_STAGED, () => true,
      new Map([['bench-press', process.env.CRASH_CLIP]]))
      .catch(error => { console.error(error); process.exit(1); });
  `;
  try {
    for (const point of ['before', 'after']) {
      const child = spawnSync(process.execPath, ['--import', 'tsx', '-e', script], {
        env: { ...process.env, CRASH_POINT: point, CRASH_CLIP: clip, CRASH_SOURCE: source, CRASH_STAGED: join(dir, point + '.db') },
        timeout: 20_000, encoding: 'utf8',
      });
      expect(child.status, child.stderr).toBe(73);
      expect(existsSync(target + '.publication.json')).toBe(true);
      expect(existsSync(destination)).toBe(false);
      await recoverCatalogPublication();
      await recoverCatalogPublication();
      expect(existsSync(target)).toBe(point === 'after');
      expect(existsSync(destination)).toBe(point === 'after');
      expect(existsSync(target + '.publication.json')).toBe(false);
    }
  } finally {
    vi.unstubAllEnvs();
    rmSync(dir, { recursive: true, force: true });
  }
}, 30_000);
