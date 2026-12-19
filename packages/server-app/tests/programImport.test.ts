import { createHash } from 'node:crypto';
import { zipSync } from 'fflate';
import { DatabaseSync } from 'node:sqlite';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, it, vi } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer } from '../src/server/index';
import rules from '../../catalog/program-import.json';
import { mergeCatalog } from '../src/server/services/programImport';
import { CATALOG_EXERCISES } from '../src/server/services/exerciseCatalog';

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
    const data = readFileSync(src);
    const zipped = (entries: Record<string, Uint8Array>) => Buffer.from(zipSync(entries));
    expect((await upload(zipped({ '../unsafe.db': data }))).status).toBe(400);
    expect((await upload(zipped({ 'one.db': data, 'two.db': data }))).status).toBe(400);
    const corrupt = zipped({ 'catalog.db': data });
    corrupt[corrupt.lastIndexOf(Buffer.from('PK\x01\x02')) + 16] ^= 1;
    expect((await upload(corrupt)).status).toBe(400);
    expect(await prisma.exercise.count({ where: { catalogKey: key } })).toBe(0);
    const imported = await upload(zipped({ 'program-library.db': data }));
    expect(await imported.json()).toEqual({ programs: 1, workouts: 1, movementsAdded: 1 });
    expect(await prisma.exercise.count({ where: { catalogKey: unused } })).toBe(0);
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
    const template = await prepare();
    expect(template.blocks[0].items[0].exerciseId).toBe(id);
    expect((await prepare()).id).toBe(template.id);
    expect(await prisma.trainingProgram.count({ where: { userId } })).toBe(0);
    const plan = await fetch(url.replace('/program-library', '/programs'), {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId, libraryId: 'p' }),
    }).then(r => r.json());
    expect(plan.weeks[0][0]).not.toBe(template.id);
    expect((await prepare()).id).toBe(plan.weeks[0][0]);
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
  } finally {
    await server.close();
    vi.unstubAllEnvs();
    rmSync(dir, { recursive: true, force: true });
  }
});
