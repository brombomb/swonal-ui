import { execSync } from 'child_process';
import fs from 'fs';
import os from 'os';
import path from 'path';
import { PrismaClient } from '@prisma/client';
import WebSocket from 'ws';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { ensureHouseholdThemeTable } from '../src/server/services/schemaUpgrade';
import { decidePut } from '../src/server/themes/themeLibrary';

// The shared contract (packages/theme-packs/contract/library-cases.json) also runs against the
// kiosk's embedded server (ThemeLibraryContractTest), so both answer the same requests the same way.
const CONTRACT = JSON.parse(
  fs.readFileSync(path.resolve(__dirname, '../../theme-packs/contract/library-cases.json'), 'utf8')
) as {
  packs: Record<string, Record<string, unknown>>;
  cases: Array<{ name: string; steps: Step[] }>;
};

type Step = {
  op: 'put' | 'get' | 'delete' | 'list' | 'validate' | 'fill';
  id?: string;
  pack?: string;
  set?: Record<string, unknown>;
  style?: 'pretty' | 'compact' | 'reordered';
  raw?: string;
  body?: unknown;
  rawBody?: string;
  contentType?: string;
  padBytes?: number;
  count?: number;
  prefix?: string;
  expect?: Record<string, unknown>;
};

/** The pack text a step sends (see packages/theme-packs/README.md). */
function packText(step: Step): string {
  if (step.raw !== undefined) return step.raw;
  const obj: Record<string, unknown> = { ...CONTRACT.packs[step.pack!], ...(step.set ?? {}) };
  if (step.padBytes) obj.zz = 'x'.repeat(step.padBytes);
  if (step.style === 'pretty') return JSON.stringify(obj, null, 2);
  if (step.style === 'reordered') return JSON.stringify(Object.fromEntries(Object.entries(obj).reverse()));
  return JSON.stringify(obj);
}

describe('theme library API', () => {
  let srv: SwonalServerHandle;
  let base: string;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    base = `http://127.0.0.1:${srv.port}/api/themes`;
  });

  afterAll(async () => {
    await prisma.householdTheme.deleteMany({});
    await srv.close();
    await prisma.$disconnect();
  });

  beforeEach(async () => {
    await prisma.householdTheme.deleteMany({});
  });

  async function call(method: string, url: string, body?: unknown, rawBody?: string, contentType = 'application/json') {
    const text = rawBody ?? (body === undefined ? undefined : JSON.stringify(body));
    const res = await fetch(url, {
      method,
      headers: text === undefined ? undefined : { 'Content-Type': contentType },
      body: text,
    });
    return { status: res.status, body: (await res.json()) as Record<string, any>, headers: res.headers };
  }

  async function run(step: Step) {
    switch (step.op) {
      case 'list':
        return call('GET', base);
      case 'get':
        return call('GET', `${base}/${step.id}`);
      case 'delete':
        return call('DELETE', `${base}/${step.id}`);
      case 'put':
        return call('PUT', `${base}/${step.id}`, step.body !== undefined ? step.body : { json: packText(step) }, step.rawBody, step.contentType);
      case 'validate':
        return call('POST', `${base}/validate`, step.body !== undefined ? step.body : { json: packText(step) }, step.rawBody, step.contentType);
      default:
        throw new Error(`unknown op ${step.op}`);
    }
  }

  function check(step: Step, r: { status: number; body: Record<string, any> }) {
    const e = step.expect ?? {};
    const where = `${step.op} ${step.id ?? ''}: ${JSON.stringify(r.body).slice(0, 300)}`;
    const theme = r.body.theme ?? {};
    for (const [key, want] of Object.entries(e)) {
      switch (key) {
        case 'status':
          expect(r.status, where).toBe(want);
          break;
        case 'code':
        case 'error':
        case 'reasons':
        case 'changed':
        case 'warnings':
        case 'ok':
        case 'revision':
          if (key === 'revision' && step.op !== 'list') expect(theme.revision, where).toBe(want);
          else expect(r.body[key], where).toEqual(want);
          break;
        case 'errorStartsWith':
          expect(String(r.body.error).startsWith(want as string), where).toBe(true);
          break;
        case 'minReasons':
          expect((r.body.reasons as string[]).length, where).toBeGreaterThanOrEqual(want as number);
          break;
        case 'version':
        case 'deleted':
        case 'name':
        case 'author':
          expect(theme[key], where).toEqual(want);
          break;
        case 'hasJson':
          expect(typeof theme.json === 'string', where).toBe(want);
          break;
        case 'themeId':
          expect(theme.id, where).toBe(want);
          break;
        case 'ids':
          expect(r.body.themes.map((t: { id: string }) => t.id), where).toEqual(want);
          break;
        case 'liveIds':
          expect(r.body.themes.filter((t: { deleted: boolean }) => !t.deleted).map((t: { id: string }) => t.id), where).toEqual(want);
          break;
        case 'liveCount':
          expect(r.body.themes.filter((t: { deleted: boolean }) => !t.deleted).length, where).toBe(want);
          break;
        default:
          throw new Error(`unknown expectation ${key}`);
      }
    }
  }

  describe('shared contract cases', () => {
    for (const c of CONTRACT.cases) {
      it(c.name, async () => {
        for (const step of c.steps) {
          if (step.op === 'fill') {
            for (let n = 1; n <= step.count!; n++) {
              const id = `${step.prefix}-${n}`;
              const r = await call('PUT', `${base}/${id}`, {
                json: JSON.stringify({ ...CONTRACT.packs.dusk, id, name: `Fill ${n}` }),
              });
              expect(r.status, JSON.stringify(r.body)).toBe(201);
            }
            continue;
          }
          check(step, await run(step));
        }
      });
    }
  });

  it('a record carries the uploaded text as is, its name, author and an ISO time', async () => {
    const text = JSON.stringify(CONTRACT.packs.sunrise, null, 3);
    const put = await call('PUT', `${base}/sunrise`, { json: text });
    expect(put.status).toBe(201);
    expect(put.body.theme).toMatchObject({ id: 'sunrise', version: 1, name: 'Sunrise', author: 'Alex', deleted: false, json: text });
    expect(new Date(put.body.theme.updatedAt).toISOString()).toBe(put.body.theme.updatedAt);
    const list = await call('GET', base);
    expect(list.body.maxThemes).toBe(24);
    expect(list.body.themes[0].json).toBe(text);
  });

  it('GET /api/themes has an ETag of the revision and answers 304 until it changes', async () => {
    const first = await fetch(base);
    expect(first.headers.get('etag')).toBe('"themes-0"');
    const same = await fetch(base, { headers: { 'If-None-Match': '"themes-0"' } });
    expect(same.status).toBe(304);
    await call('PUT', `${base}/dusk`, { json: JSON.stringify(CONTRACT.packs.dusk) });
    const changed = await fetch(base, { headers: { 'If-None-Match': '"themes-0"' } });
    expect(changed.status).toBe(200);
    expect(changed.headers.get('etag')).toBe('"themes-1"');
  });

  it('every change is broadcast as themes_updated to browsers and kiosks; a no-op is not', async () => {
    const wsBase = `ws://127.0.0.1:${srv.port}`;
    const open = (p: string) =>
      new Promise<{ ws: WebSocket; got: Array<Record<string, unknown>> }>((resolve, reject) => {
        const ws = new WebSocket(`${wsBase}${p}`);
        const got: Array<Record<string, unknown>> = [];
        ws.on('message', (d) => got.push(JSON.parse(d.toString())));
        ws.on('open', () => resolve({ ws, got }));
        ws.on('error', reject);
      });
    const browser = await open('/ws');
    const kiosk = await open('/ws/sync');
    const themeEvents = (got: Array<Record<string, unknown>>) => got.filter((m) => m.type === 'themes_updated');
    try {
      const json = JSON.stringify(CONTRACT.packs.dusk);
      await call('PUT', `${base}/dusk`, { json });
      await call('PUT', `${base}/dusk`, { json }); // unchanged
      await call('DELETE', `${base}/dusk`);
      await call('DELETE', `${base}/dusk`); // already deleted
      await call('POST', `${base}/validate`, { json });
      await new Promise((r) => setTimeout(r, 150));
      expect(themeEvents(browser.got)).toEqual([
        { type: 'themes_updated', revision: 1 },
        { type: 'themes_updated', revision: 2 },
      ]);
      expect(themeEvents(kiosk.got)).toEqual(themeEvents(browser.got));
    } finally {
      browser.ws.close();
      kiosk.ws.close();
    }
  });

  it('two uploads of a new id at once store one and conflict or match on the other', async () => {
    const a = JSON.stringify(CONTRACT.packs.dusk);
    const b = JSON.stringify({ ...CONTRACT.packs.dusk, name: 'Other dusk' });
    const [ra, rb] = await Promise.all([call('PUT', `${base}/dusk`, { json: a }), call('PUT', `${base}/dusk`, { json: b })]);
    expect([ra.status, rb.status].sort()).toEqual([201, 409]);
    expect(await prisma.householdTheme.count()).toBe(1);
  });

  it('a lone surrogate is refused by the codec (400), never reaching the database', async () => {
    const json = JSON.stringify({ ...CONTRACT.packs.dusk, name: 'Dusk \ud800' });
    const r = await call('PUT', `${base}/dusk`, { json });
    expect(r.status).toBe(400);
    expect(r.body.code).toBe('invalid');
    expect(r.body.error).toMatch(/^text must not contain a lone surrogate/);
    expect(await prisma.householdTheme.count()).toBe(0);
  });

  it('two new ids at once with one place left: one is stored, the other is library_full', async () => {
    for (let n = 1; n <= 23; n++) {
      const id = `fill-${n}`;
      expect((await call('PUT', `${base}/${id}`, { json: JSON.stringify({ ...CONTRACT.packs.dusk, id }) })).status).toBe(201);
    }
    const put = (id: string) => call('PUT', `${base}/${id}`, { json: JSON.stringify({ ...CONTRACT.packs.dusk, id }) });
    const [a, b] = await Promise.all([put('last-a'), put('last-b')]);
    expect([a.status, b.status].sort()).toEqual([201, 409]);
    expect([a.body.code, b.body.code]).toContain('library_full');
    expect(await prisma.householdTheme.count({ where: { deleted: false } })).toBe(24);
  });

  it('the list revision is the highest revision among the themes it returns, even during writes', async () => {
    // Lists read while writes land: every answer's revision and ETag match the themes it carries.
    const writes = (async () => {
      for (let v = 1; v <= 12; v++) {
        await call('PUT', `${base}/dusk`, { json: JSON.stringify({ ...CONTRACT.packs.dusk, version: v }) });
        if (v % 3 === 0) await call('DELETE', `${base}/dusk`);
      }
    })();
    const reads = Array.from({ length: 30 }, async (_, i) => {
      await new Promise((r) => setTimeout(r, i * 5));
      const list = await fetch(base);
      const body = (await list.json()) as { revision: number; themes: Array<{ revision: number }> };
      expect(body.revision).toBe(body.themes.reduce((m, t) => Math.max(m, t.revision), 0));
      expect(list.headers.get('etag')).toBe(`"themes-${body.revision}"`);
    });
    await Promise.all([writes, ...reads]);
  });

  it('unknown paths and methods under /api/themes are JSON 404s', async () => {
    for (const [method, url] of [
      ['GET', `${base}/a/b`],
      ['POST', base],
      ['PATCH', `${base}/dusk`],
    ] as const) {
      const r = await call(method, url);
      expect(r.status, `${method} ${url}`).toBe(404);
      expect(r.body.error).toMatch(/^Unknown API route: \/api\/themes/);
    }
  });

  it('forgets the oldest tombstones beyond 100', async () => {
    const now = new Date();
    await prisma.householdTheme.createMany({
      data: Array.from({ length: 100 }, (_, i) => ({
        id: `gone-${i}`,
        version: 1,
        name: `Gone ${i}`,
        json: null,
        deleted: true,
        revision: i + 1,
        updatedAt: now,
      })),
    });
    await call('PUT', `${base}/dusk`, { json: JSON.stringify(CONTRACT.packs.dusk) });
    const del = await call('DELETE', `${base}/dusk`);
    expect(del.body.theme.revision).toBe(102);
    const ids = (await prisma.householdTheme.findMany({ select: { id: true } })).map((r) => r.id);
    expect(ids).toHaveLength(100);
    expect(ids).toContain('dusk');
    expect(ids).not.toContain('gone-0');
  });
});

describe('decidePut', () => {
  const live = { id: 'a', version: 2, deleted: false, json: '{"b":1, "a":2}' };
  it('follows the library rules', () => {
    expect(decidePut(null, 1, '{}', 0)).toEqual({ kind: 'create' });
    expect(decidePut(null, 1, '{}', 24)).toEqual({ kind: 'full' });
    expect(decidePut(live, 3, '{}', 24)).toEqual({ kind: 'replace' });
    expect(decidePut(live, 2, '{"a":2,"b":1}', 24)).toEqual({ kind: 'unchanged' });
    expect(decidePut(live, 2, '{"a":2,"b":2}', 1).kind).toBe('conflict');
    expect(decidePut(live, 1, '{"a":2,"b":1}', 1).kind).toBe('conflict');
    const tomb = { ...live, deleted: true, json: null };
    expect(decidePut(tomb, 2, '{}', 0).kind).toBe('conflict');
    expect(decidePut(tomb, 3, '{}', 0)).toEqual({ kind: 'replace' });
    expect(decidePut(tomb, 3, '{}', 24)).toEqual({ kind: 'full' });
  });
});

// An install from before the theme library, updated without `prisma db push`.
describe('HouseholdTheme table added at startup (no prisma db push)', () => {
  let tmpDir: string;
  let db: PrismaClient;

  beforeAll(async () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-theme-schema-'));
    const url = `file:${path.join(tmpDir, 'old.db')}`;
    execSync('npx prisma db push --skip-generate', {
      cwd: path.resolve(__dirname, '..'),
      env: { ...process.env, DATABASE_URL: url },
      stdio: 'ignore',
    });
    db = new PrismaClient({ datasources: { db: { url } } });
    await db.$executeRawUnsafe('DROP TABLE "HouseholdTheme"');
  }, 60_000);

  afterAll(async () => {
    await db.$disconnect();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('creates the table exactly as db push does, once, and it works', async () => {
    expect(await ensureHouseholdThemeTable(db, () => {})).toBe(true);
    expect(await ensureHouseholdThemeTable(db, () => {})).toBe(false);
    const sql = await db.$queryRawUnsafe<Array<{ sql: string }>>(
      `SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'HouseholdTheme'`
    );
    expect(sql[0].sql).toContain('"revision" INTEGER NOT NULL');
    await db.householdTheme.create({ data: { id: 'x', version: 1, name: 'X', json: '{}', revision: 1 } });
    expect(await db.householdTheme.count()).toBe(1);
    // `db push` afterwards has nothing to do.
    const diff = execSync(
      `npx prisma migrate diff --from-url "file:${path.join(tmpDir, 'old.db')}" --to-schema-datamodel prisma/schema.prisma --exit-code`,
      { cwd: path.resolve(__dirname, '..'), stdio: 'pipe' }
    );
    expect(diff.toString()).toContain('No difference detected');
  }, 60_000);

  it('leaves a database without a User table alone', async () => {
    const emptyUrl = `file:${path.join(tmpDir, 'empty.db')}`;
    const empty = new PrismaClient({ datasources: { db: { url: emptyUrl } } });
    try {
      expect(await ensureHouseholdThemeTable(empty, () => {})).toBe(false);
    } finally {
      await empty.$disconnect();
    }
  });
});
