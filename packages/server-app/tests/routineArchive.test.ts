import fs from 'fs';
import os from 'os';
import path from 'path';
import { randomUUID } from 'node:crypto';
import { PrismaClient } from '@prisma/client';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { ensureTemplateColumns } from '../src/server/services/schemaUpgrade';
import {
  countPlannedSets,
  parseArchivedFilter,
  parseRoutineSort,
  sortRoutines as serverSortRoutines,
} from '../src/server/services/routineList';
import {
  applyCompletedSession,
  archiveRoutine,
  loadRoutineSort,
  ROUTINE_SORT_STORAGE_KEY,
  saveRoutineSort,
  sortRoutines as clientSortRoutines,
  visibleRoutines,
} from '../src/client/src/utils/routineList';
import { runPrisma } from './setup/prismaCli';

// A user of its own, so the seeded demo routines don't show up in these lists.
const USER_ID = randomUUID();

type ApiTemplate = {
  id: string;
  name: string;
  archivedAt: string | null;
  lastCompletedAt: string | null;
  createdAt: string;
};

function block(exerciseId: string) {
  return {
    blockType: 'STRAIGHT_SET' as const,
    restSeconds: 60,
    items: [{ exerciseId, sets: 3, targetReps: 10, mode: 'standard' as const, modifierPct: 0, targetWeightLb: 30 }],
  };
}

const textOf = (res: unknown) => JSON.parse((res as { content: Array<{ text: string }> }).content[0].text);

describe('Routine sort orders (server and web share them)', () => {
  const rows = [
    { name: 'bravo', createdAt: '2026-12-01T00:00:00.000Z', lastCompletedAt: null },
    { name: 'Alpha', createdAt: '2026-12-03T00:00:00.000Z', lastCompletedAt: '2026-12-02T10:00:00.000Z' },
    { name: 'charlie 10', createdAt: '2026-12-02T00:00:00.000Z', lastCompletedAt: '2026-12-04T10:00:00.000Z' },
    { name: 'charlie 9', createdAt: '2026-12-04T00:00:00.000Z', lastCompletedAt: null },
  ];
  const names = (list: Array<{ name: string }>) => list.map((r) => r.name);

  for (const [label, sortRoutines] of [
    ['server', serverSortRoutines],
    ['web', clientSortRoutines],
  ] as const) {
    it(`${label}: newest, recently done (never-done last, newest first), name A-Z`, () => {
      expect(names(sortRoutines(rows, 'newest'))).toEqual(['charlie 9', 'Alpha', 'charlie 10', 'bravo']);
      expect(names(sortRoutines(rows, 'recent'))).toEqual(['charlie 10', 'Alpha', 'charlie 9', 'bravo']);
      expect(names(sortRoutines(rows, 'name'))).toEqual(['Alpha', 'bravo', 'charlie 9', 'charlie 10']);
      // A copy: the input order is untouched.
      expect(names(rows)).toEqual(['bravo', 'Alpha', 'charlie 10', 'charlie 9']);
    });
  }

  it('the server reads the query values (and rejects unknown ones)', () => {
    expect(parseRoutineSort(undefined)).toBe('newest');
    expect(parseRoutineSort('Recent')).toBe('recent');
    expect(parseRoutineSort('oldest')).toBeNull();
    expect(parseArchivedFilter(undefined, 'include')).toBe('include');
    expect(parseArchivedFilter('false', 'include')).toBe('exclude');
    expect(parseArchivedFilter('true', 'include')).toBe('only');
    expect(parseArchivedFilter('all', 'exclude')).toBe('include');
    expect(parseArchivedFilter('maybe', 'include')).toBeNull();
  });

  it('the web remembers the sort per device and splits main list from Archived', () => {
    const store = new Map<string, string>();
    const storage = { getItem: (k: string) => store.get(k) ?? null, setItem: (k: string, v: string) => void store.set(k, v) };
    expect(loadRoutineSort(storage)).toBe('newest');
    saveRoutineSort('name', storage);
    expect(store.get(ROUTINE_SORT_STORAGE_KEY)).toBe('name');
    expect(loadRoutineSort(storage)).toBe('name');
    store.set(ROUTINE_SORT_STORAGE_KEY, 'junk');
    expect(loadRoutineSort(storage)).toBe('newest');

    const list = [
      { ...rows[0], archivedAt: '2026-12-05T00:00:00.000Z' },
      { ...rows[1], archivedAt: null },
      { ...rows[2] },
    ];
    expect(names(visibleRoutines(list, { archivedView: false, sort: 'name' }))).toEqual(['Alpha', 'charlie 10']);
    expect(names(visibleRoutines(list, { archivedView: true, sort: 'name' }))).toEqual(['bravo']);
  });

  it('a completed session moves its routine\'s lastCompletedAt forward right away', () => {
    const list = [
      { id: 'a', lastCompletedAt: '2026-12-01T10:00:00.000Z' },
      { id: 'b', lastCompletedAt: null },
    ];
    const done = applyCompletedSession(list, { templateId: 'b', completedAt: '2026-12-05T10:00:00.000Z' });
    expect(done.map((t) => t.lastCompletedAt)).toEqual(['2026-12-01T10:00:00.000Z', '2026-12-05T10:00:00.000Z']);
    // So "Recently done" puts it first.
    const named = done.map((t) => ({ ...t, name: t.id, createdAt: '2026-11-01T00:00:00.000Z' }));
    expect(names(clientSortRoutines(named, 'recent'))).toEqual(['b', 'a']);
    // An older completion, a free lift (no routine) or no completion time changes nothing.
    expect(applyCompletedSession(list, { templateId: 'a', completedAt: '2026-11-01T10:00:00.000Z' })).toBe(list);
    expect(applyCompletedSession(list, { templateId: null, completedAt: '2026-12-05T10:00:00.000Z' })).toBe(list);
    expect(applyCompletedSession(list, { templateId: 'b', completedAt: null })).toBe(list);
    expect(applyCompletedSession(list, null)).toBe(list);
  });

  describe('archiveRoutine (web Archive / Unarchive buttons)', () => {
    afterEach(() => vi.unstubAllGlobals());

    it('refreshes on success and reports nothing', async () => {
      const fetchMock = vi.fn(async () => new Response('{}', { status: 200 }));
      vi.stubGlobal('fetch', fetchMock);
      const refresh = vi.fn(async () => {});
      expect(await archiveRoutine('t1', true, refresh)).toBeNull();
      expect(fetchMock).toHaveBeenCalledWith('/api/templates/t1/archive', { method: 'POST' });
      expect(refresh).toHaveBeenCalledTimes(1);
    });

    it('returns a message when the request fails or is refused, without refreshing', async () => {
      const refresh = vi.fn(async () => {});
      vi.stubGlobal('fetch', vi.fn(async () => new Response('{}', { status: 500 })));
      expect(await archiveRoutine('t1', true, refresh)).toMatch(/Could not archive/);
      vi.stubGlobal('fetch', vi.fn(async () => { throw new Error('offline'); }));
      expect(await archiveRoutine('t1', false, refresh)).toMatch(/Could not restore/);
      expect(refresh).not.toHaveBeenCalled();
    });
  });
});

describe('Routine archive: REST, sync and MCP', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let exerciseId: string;
  const ids: Record<'older' | 'newer' | 'zulu', string> = { older: '', newer: '', zulu: '' };

  const post = (url: string, body?: unknown) =>
    fetch(`${baseUrl}${url}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  const list = async (query = '') => {
    const res = await fetch(`${baseUrl}/api/templates?userId=${USER_ID}${query}`);
    expect(res.status).toBe(200);
    return (await res.json()) as ApiTemplate[];
  };

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    exerciseId = (await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } })).id;
    await prisma.user.create({ data: { id: USER_ID, name: 'Archive Tester' } });
    // Three routines, created a day apart: "Older" (done yesterday), "Newer" (never done), "Zulu" (done 2 days ago).
    const day = 86_400_000;
    const now = Date.now();
    for (const [key, name, ageDays] of [
      ['older', 'older routine', 3],
      ['zulu', 'Zulu routine', 2],
      ['newer', 'Newer routine', 1],
    ] as const) {
      const t = await prisma.workoutTemplate.create({
        data: {
          userId: USER_ID,
          name,
          blocksJson: JSON.stringify([block(exerciseId)]),
          createdAt: new Date(now - ageDays * day),
        },
      });
      ids[key] = t.id;
    }
    for (const [key, doneDaysAgo] of [
      ['older', 1],
      ['zulu', 2],
    ] as const) {
      await prisma.workoutSession.create({
        data: {
          userId: USER_ID,
          templateId: ids[key],
          startedAt: new Date(now - doneDaysAgo * day - 3_600_000),
          completedAt: new Date(now - doneDaysAgo * day),
        },
      });
    }
    // A session that was never finished doesn't count as "done".
    await prisma.workoutSession.create({ data: { userId: USER_ID, templateId: ids.newer, startedAt: new Date() } });
  });

  afterAll(async () => {
    await prisma.appSetting.deleteMany({ where: { key: 'pending_queued_workout' } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('keeps the imported warm-up prescription after a companion edit and reload', async () => {
    const warmup = {
      ...block(exerciseId).items[0], autoWeight: true, programLoadPct: 60, sourceSet: 'Round 1',
      targetSeconds: 30, targetWeightLb: 5,
    };
    const blocks = [{ blockType: 'WARMUP', restSeconds: 0, items: [warmup] }];
    const tpl = await prisma.workoutTemplate.create({
      data: { userId: USER_ID, name: 'Imported', archivedAt: new Date(), blocksJson: JSON.stringify(blocks) },
    });
    try {
      const response = await fetch(`${baseUrl}/api/templates/${tpl.id}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name: 'Renamed', unit: 'LB', blocks }),
      });
      expect(response.ok).toBe(true);
      expect(await list()).toEqual(expect.arrayContaining([
        expect.objectContaining({ id: tpl.id, name: 'Renamed', blocks: [expect.objectContaining({
          items: [expect.objectContaining(warmup)],
        })] }),
      ]));
    } finally {
      await prisma.workoutTemplate.delete({ where: { id: tpl.id } });
    }
  });

  it('refuses a companion edit that changes whether a program workout runs per side', async () => {
    const item = {
      ...block(exerciseId).items[0], sets: 2, autoWeight: true, targetWeightLb: 5,
      setTargets: [{ reps: 10 }, { reps: 8 }],
    };
    const blocks = (perSide?: boolean) =>
      [{ blockType: 'STRAIGHT_SET', restSeconds: 60, items: [perSide === undefined ? item : { ...item, perSide }] }];
    const tpl = await prisma.workoutTemplate.create({
      data: { userId: USER_ID, name: 'Program day', archivedAt: new Date(), blocksJson: JSON.stringify(blocks()) },
    });
    const put = (body: unknown) => fetch(`${baseUrl}/api/templates/${tpl.id}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: 'Renamed', unit: 'LB', blocks: body }),
    });
    try {
      expect((await put(blocks(true))).status).toBe(409);
      expect((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: tpl.id } })).name).toBe('Program day');
      expect((await put(blocks())).ok).toBe(true);
    } finally {
      await prisma.workoutTemplate.delete({ where: { id: tpl.id } });
    }
  });

  it('lists every live routine by default with archivedAt and lastCompletedAt, newest first', async () => {
    const all = await list();
    expect(all.map((t) => t.id)).toEqual([ids.newer, ids.zulu, ids.older]);
    expect(all.every((t) => t.archivedAt === null)).toBe(true);
    expect(all.find((t) => t.id === ids.newer)?.lastCompletedAt).toBeNull();
    expect(all.find((t) => t.id === ids.older)?.lastCompletedAt).not.toBeNull();
  });

  it('sorts by recently done and by name', async () => {
    expect((await list('&sort=recent')).map((t) => t.id)).toEqual([ids.older, ids.zulu, ids.newer]);
    expect((await list('&sort=name')).map((t) => t.name)).toEqual(['Newer routine', 'older routine', 'Zulu routine']);
    const bad = await fetch(`${baseUrl}/api/templates?sort=sideways`);
    expect(bad.status).toBe(400);
    const badArchived = await fetch(`${baseUrl}/api/templates?archived=perhaps`);
    expect(badArchived.status).toBe(400);
  });

  it('archives without deleting: hidden from archived=exclude, listed in archived=only, history kept', async () => {
    const before = await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: ids.older } });
    const res = await post(`/api/templates/${ids.older}/archive`);
    expect(res.status).toBe(200);
    const body = (await res.json()) as ApiTemplate & { blocks: unknown[] };
    expect(body.archivedAt).not.toBeNull();
    expect(body.blocks).toHaveLength(1);
    // With its last-done time, like the list (and the kiosk's embedded API).
    expect(body.lastCompletedAt).toEqual(expect.any(String));

    const stored = await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: ids.older } });
    expect(stored.deletedAt).toBeNull();
    // The change bumps updatedAt, so a kiosk's delta pull picks it up.
    expect(stored.updatedAt.getTime()).toBeGreaterThanOrEqual(before.updatedAt.getTime());
    expect(await prisma.workoutSession.count({ where: { templateId: ids.older } })).toBe(1);

    expect((await list('&archived=exclude')).map((t) => t.id)).toEqual([ids.newer, ids.zulu]);
    expect((await list('&archived=only')).map((t) => t.id)).toEqual([ids.older]);
    // Default (older clients): still listed, flagged.
    expect((await list()).find((t) => t.id === ids.older)?.archivedAt).not.toBeNull();

    // /api/state (what the web UI loads) carries the flag and the last-done time too.
    const state = (await (await fetch(`${baseUrl}/api/state`)).json()) as { templates: ApiTemplate[] };
    const inState = state.templates.find((t) => t.id === ids.older);
    expect(inState?.archivedAt).not.toBeNull();
    expect(inState?.lastCompletedAt).not.toBeNull();

    // Archiving again keeps the first archivedAt.
    const again = (await (await post(`/api/templates/${ids.older}/archive`)).json()) as ApiTemplate;
    expect(again.archivedAt).toBe(body.archivedAt);
  });

  it('an archived routine can still be queued, and stays archived', async () => {
    const res = await post(`/api/templates/${ids.older}/queue`, { userId: USER_ID });
    expect(res.status).toBe(200);
    expect((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: ids.older } })).archivedAt).not.toBeNull();
  });

  it('unarchives; 404 for unknown or deleted routines', async () => {
    const res = await post(`/api/templates/${ids.older}/unarchive`);
    expect(res.status).toBe(200);
    expect(((await res.json()) as ApiTemplate).archivedAt).toBeNull();
    expect((await list('&archived=only')).length).toBe(0);

    expect((await post(`/api/templates/${randomUUID()}/archive`)).status).toBe(404);
    const gone = await prisma.workoutTemplate.create({
      data: { userId: USER_ID, name: 'Gone', blocksJson: '[]', deletedAt: new Date() },
    });
    expect((await post(`/api/templates/${gone.id}/archive`)).status).toBe(404);
  });

  describe('sync', () => {
    const pushTemplate = async (id: string, extra: Record<string, unknown>) => {
      const res = await post('/api/sync/push', {
        deviceId: 'routine-archive-test',
        pushedAtMs: Date.now(),
        templates: [
          {
            id,
            userId: USER_ID,
            name: 'Synced routine',
            blocksJson: JSON.stringify([block(exerciseId)]),
            updatedAtMs: Date.now() + 1000,
            ...extra,
          },
        ],
      });
      expect(res.status).toBe(200);
    };
    const syncedId = randomUUID();

    it('a push carries archivedAtMs (new and existing rows)', async () => {
      const archivedMs = Date.parse('2026-12-04T12:00:00.000Z');
      await pushTemplate(syncedId, { archivedAtMs: archivedMs });
      expect((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: syncedId } })).archivedAt?.getTime()).toBe(
        archivedMs
      );
    });

    it('a push from a peer that predates archiving (no archivedAtMs) keeps the stored value', async () => {
      await pushTemplate(syncedId, { name: 'Renamed on an old kiosk' });
      const row = await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: syncedId } });
      expect(row.name).toBe('Renamed on an old kiosk');
      expect(row.archivedAt).not.toBeNull();
      // The kiosk's "unknown" marker (-1) is treated the same way.
      await pushTemplate(syncedId, { name: 'Renamed again', archivedAtMs: -1 });
      expect((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: syncedId } })).archivedAt?.getTime()).toBe(
        Date.parse('2026-12-04T12:00:00.000Z')
      );
    });

    it('archivedAtMs: 0 is a time (archived), not "not archived"', async () => {
      const zeroId = randomUUID();
      await pushTemplate(zeroId, { archivedAtMs: 0 });
      expect((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: zeroId } })).archivedAt?.getTime()).toBe(0);
      await prisma.workoutTemplate.delete({ where: { id: zeroId } }); // out of the later archived lists
    });

    it('archivedAtMs: null unarchives, and pulls carry the field', async () => {
      const pulled = async () => {
        const res = await fetch(`${baseUrl}/api/sync/pull`);
        const body = (await res.json()) as { templates: Array<{ id: string; archivedAtMs: number | null }> };
        return body.templates.find((t) => t.id === syncedId);
      };
      expect((await pulled())?.archivedAtMs).toBe(Date.parse('2026-12-04T12:00:00.000Z'));
      await pushTemplate(syncedId, { archivedAtMs: null });
      expect((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: syncedId } })).archivedAt).toBeNull();
      expect((await pulled())?.archivedAtMs).toBeNull();
    });
  });

  describe('MCP', () => {
    let client: Client;

    beforeAll(async () => {
      client = new Client({ name: 'routine-archive-test', version: '1.0.0' });
      await client.connect(new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`)));
    });

    afterAll(async () => {
      await client.close();
    });

    it('keeps history when a program needs a missing routine and acknowledges the repaired retry', async () => {
      const id = randomUUID();
      const session = { id: randomUUID(), userId: USER_ID, startedAt: new Date().toISOString(), totalVolume: 0, updatedAtMs: Date.now() };
      const push = async (templateId: string, userId = USER_ID) => (await post('/api/sync/push', {
        deviceId: 'program-test', sessions: [session],
        programs: [{ id, userId, name: 'Retry', createdAtMs: Date.now(), weeks: [[templateId]] }],
      })).json();
      try {
        const partial = await push(randomUUID());
        expect(partial.rejectedPrograms).toEqual([id]);
        expect(partial.acceptedCounts).not.toHaveProperty('programs');
        expect(await prisma.workoutSession.findUnique({ where: { id: session.id } })).toBeTruthy();
        expect((await push(ids.older)).acceptedCounts.programs).toBe(1);
        expect((await push(ids.older, randomUUID())).rejectedPrograms).toEqual([id]);
        expect((await push(ids.older)).acceptedCounts.programs).toBe(1);
      } finally {
        await prisma.trainingProgram.deleteMany({ where: { id } });
        await prisma.workoutSession.deleteMany({ where: { id: session.id } });
      }
    });

    it('creates an ordered program via MCP, syncs it and counts each finished workout once', async () => {
      const input = { userId: USER_ID, name: 'Two weeks', weeks: [[ids.older], [ids.older, ids.newer]] };
      const plan = textOf(await client.callTool({ name: 'create_training_program', arguments: input }));
      expect(plan).toMatchObject({ ...input, completed: 0 });
      const pull = await (await fetch(`${baseUrl}/api/sync/pull`)).json();
      expect(pull.programs).toContainEqual(expect.objectContaining({ ...input, id: plan.id }));
      const copy = { ...plan, id: randomUUID() };
      for (let i = 0; i < 2; i++) {
        const pushed = await post('/api/sync/push', { deviceId: 'program-test', pushedAtMs: Date.now(), programs: [copy] });
        expect(pushed.status).toBe(200);
      }
      const listed = textOf(await client.callTool({ name: 'list_training_programs', arguments: { userId: USER_ID } }));
      expect(listed).toHaveLength(2);
      const session = await prisma.workoutSession.create({ data: {
        userId: USER_ID, templateId: ids.older, startedAt: new Date(), completedAt: new Date(),
        setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 25, repsCompleted: 8, volumeLb: 200 }] },
      } });
      const read = async () => (await fetch(`${baseUrl}/api/programs?userId=${USER_ID}`)).json();
      // Both offline runs started at the same instant. Only the deterministic winner gets credit.
      expect(await read()).toMatchObject([
        { completed: 1, run: { status: 'active' } },
        { completed: 0, run: { status: 'paused' } },
      ]);
      await prisma.workoutSession.update({ where: { id: session.id }, data: { deletedAtMs: Date.now() } });
      expect((await read())[0].completed).toBe(0);
      expect((await post('/api/programs', { ...input, weeks: [[]] })).ok).toBe(false);
      const bad = await client.callTool({ name: 'create_training_program', arguments: { ...input, userId: randomUUID() } });
      expect(bad.isError).toBe(true);
    });

    it('manages a run by MCP, rejects stale writes and keeps its repeat independent', async () => {
      const plan=textOf(await client.callTool({ name:'create_training_program',arguments:{
        userId:USER_ID,name:'Rotation',weeks:[[ids.older,ids.newer]] } }));
      const change=async (action:string, fields={})=>textOf(await client.callTool({name:'manage_training_program',
        arguments:{userId:USER_ID,programId:plan.id,action,...fields}}));
      const paused=await change('pause');
      expect(paused.run.status).toBe('paused');
      expect((await post('/api/programs',{userId:USER_ID,programId:plan.id,action:'resume',revision:plan.run.revision})).ok).toBe(false);
      await change('resume');
      expect((await change('schedule',{weekdays:[1,3,5]})).run.weekdays).toEqual([1,3,5]);
      expect((await change('move',{day:25000,index:1})).run.moves[1]).toBe(25000);
      const extra=(await change('extra',{day:25001,templateId:ids.newer})).run.extraTemplates[0];
      expect(extra).not.toBe(ids.newer);
      expect((await prisma.workoutTemplate.findUniqueOrThrow({where:{id:extra}})).archivedAt).not.toBeNull();
      expect((await change('skip')).history[0].skipped).toBe(true);
      const fresh=await change('repeat');
      expect(fresh.id).not.toBe(plan.id);
      expect(fresh.run.root).toBe(plan.id);
      expect(fresh.completed).toBe(0);
      // This fixture shares a lifter with the archive count tests.
      await prisma.trainingProgram.deleteMany({where:{id:{in:[fresh.id,plan.id]}}});
      await prisma.workoutTemplate.delete({where:{id:extra}});
    });

    it('archive_workout hides a routine from list_workout_templates and the workouts resource', async () => {
      const archived = textOf(await client.callTool({ name: 'archive_workout', arguments: { templateId: ids.zulu } }));
      expect(archived).toMatchObject({ status: 'archived', templateId: ids.zulu });
      expect(archived.archivedAt).not.toBeNull();

      const listed = textOf(await client.callTool({ name: 'list_workout_templates', arguments: { userId: USER_ID } }));
      expect(listed.templates.map((t: { templateId: string }) => t.templateId)).not.toContain(ids.zulu);
      expect(listed.templates[0]).not.toHaveProperty('blocks');

      const only = textOf(
        await client.callTool({
          name: 'list_workout_templates',
          arguments: { userId: USER_ID, archived: 'only', includeBlocks: true },
        })
      );
      expect(only.templates).toEqual([
        expect.objectContaining({ templateId: ids.zulu, blockCount: 1, setCount: 3, blocks: expect.any(Array) }),
      ]);
      expect(only.templates[0].lastCompletedAt).not.toBeNull();

      const resource = await client.readResource({ uri: `swonal://users/${USER_ID}/workouts` });
      const workouts = JSON.parse((resource.contents[0] as { text: string }).text);
      expect(workouts.templates.map((t: { id: string }) => t.id)).not.toContain(ids.zulu);
      expect(workouts.archivedTemplateCount).toBeGreaterThanOrEqual(1);
    });

    it('list_workout_templates sorts by recently done', async () => {
      const listed = textOf(
        await client.callTool({
          name: 'list_workout_templates',
          arguments: { userId: USER_ID, archived: 'include', sort: 'recent' },
        })
      );
      const order = listed.templates.map((t: { templateId: string }) => t.templateId);
      expect(order.indexOf(ids.older)).toBeLessThan(order.indexOf(ids.zulu));
      expect(order.indexOf(ids.zulu)).toBeLessThan(order.indexOf(ids.newer));
    });

    it('queueing an archived routine works and says it is archived', async () => {
      const queued = textOf(
        await client.callTool({ name: 'queue_workout_for_session', arguments: { userId: USER_ID, templateId: ids.zulu } })
      );
      expect(queued).toMatchObject({ status: 'queued', templateId: ids.zulu, templateArchived: true });
    });

    it('list_workout_templates lists a routine with malformed synced blocks, counting 0 sets for them', async () => {
      const otherUser = randomUUID();
      await prisma.user.create({ data: { id: otherUser, name: 'Malformed blocks' } });
      for (const [name, blocksJson] of [
        ['null block', '[null]'],
        ['items object', '[{"items":{}}]'],
        ['null item', JSON.stringify([{ items: [null, { sets: 2 }] }])],
      ] as const) {
        await prisma.workoutTemplate.create({ data: { userId: otherUser, name, blocksJson } });
      }
      const res = await client.callTool({ name: 'list_workout_templates', arguments: { userId: otherUser, sort: 'name' } });
      expect(res.isError).toBeFalsy();
      const listed = textOf(res) as { count: number; templates: Array<{ name: string; setCount: number }> };
      expect(listed.templates.map((t) => [t.name, t.setCount])).toEqual([
        ['items object', 0],
        ['null block', 0],
        ['null item', 2],
      ]);
      expect(countPlannedSets([{ items: [{ sets: 3 }, { sets: '2' }] }, { items: [{}] }])).toBe(5);
    });

    it('unarchive_workout restores it; unknown ids are an error', async () => {
      const restored = textOf(await client.callTool({ name: 'unarchive_workout', arguments: { templateId: ids.zulu } }));
      expect(restored).toMatchObject({ status: 'unarchived', archivedAt: null });
      const res = await client.callTool({ name: 'archive_workout', arguments: { templateId: randomUUID() } });
      expect(res.isError).toBe(true);
    });

    it('create_custom_workout tells agents about archiving', async () => {
      const tools = await client.listTools();
      const create = tools.tools.find((t) => t.name === 'create_custom_workout');
      expect(create?.description).toMatch(/archive_workout/);
      expect(tools.tools.map((t) => t.name)).toEqual(
        expect.arrayContaining(['list_workout_templates', 'archive_workout', 'unarchive_workout'])
      );
    });
  });
});

// An install made before archiving, updated without `prisma db push`.
describe('WorkoutTemplate.archivedAt added at startup (no prisma db push)', () => {
  let tmpDir: string;
  let url: string;
  let db: PrismaClient;

  beforeAll(async () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-archive-schema-'));
    url = `file:${path.join(tmpDir, 'old.db')}`;
    runPrisma(['db', 'push', '--skip-generate'], { ...process.env, DATABASE_URL: url });
    db = new PrismaClient({ datasources: { db: { url } } });
    await db.$executeRawUnsafe('ALTER TABLE "WorkoutTemplate" DROP COLUMN "archivedAt"');
    await db.$executeRawUnsafe('DROP INDEX "WorkoutSession_templateId_completedAt_idx"');
    await db.$executeRawUnsafe(`INSERT INTO "User" ("id", "name", "createdAt", "updatedAt") VALUES ('u1', 'Old', 1000, 1000)`);
    await db.$executeRawUnsafe(
      `INSERT INTO "WorkoutTemplate" ("id", "userId", "name", "blocksJson", "createdAt", "updatedAt") VALUES ('t1', 'u1', 'Old routine', '[]', 1000, 1000)`
    );
  }, 60_000);

  afterAll(async () => {
    await db.$disconnect();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('adds the column as nullable, keeps the rows (not archived), and runs once', async () => {
    expect(await ensureTemplateColumns(db, () => {})).toEqual(['archivedAt']);
    expect(await db.workoutTemplate.findUniqueOrThrow({ where: { id: 't1' } })).toMatchObject({
      name: 'Old routine',
      archivedAt: null,
    });
    expect(await ensureTemplateColumns(db, () => {})).toEqual([]);
    const index = await db.$queryRawUnsafe<Array<{ name: string }>>(
      `SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'WorkoutSession_templateId_completedAt_idx'`
    );
    expect(index).toHaveLength(1);
  });

  it('leaves nothing for `prisma db push` to change', () => {
    expect(() =>
      runPrisma(['migrate', 'diff', '--from-url', url, '--to-schema-datamodel', 'prisma/schema.prisma', '--exit-code'])
    ).not.toThrow();
  });
});
