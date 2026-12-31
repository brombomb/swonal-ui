import { changeProgram, listPrograms } from '../src/server/services/programs';
import { queueWorkoutForSession, getPendingQueuedWorkout } from '../src/server/mcp/mcpServer';
import express from 'express';
import { randomUUID } from 'node:crypto';
import { rmSync } from 'node:fs';
import type { Server } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import type { AddressInfo } from 'node:net';
import { afterAll, beforeAll, expect, it, vi } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { invalidateRuntimeSettingsCache } from '../src/server/services/runtimeSettings';
import { createSyncRouter } from '../src/server/routes/syncRoutes';

let server: Server;
const poke = vi.fn();
const userId = DEFAULT_USERS.USER_ONE_ID;
beforeAll(async () => {
  const app = express();
  app.use(express.json(), createSyncRouter({
    broadcastToClients: vi.fn(), disableResistance: async () => true, notifyTonalSyncPoke: poke,
  }));
  server = await new Promise<Server>((resolve, reject) => {
    const listener = app.listen(0, '127.0.0.1', () => resolve(listener)).once('error', reject);
  });
});
afterAll(() => new Promise<void>((resolve) => server.close(() => resolve())));

async function push(body: unknown, epoch?: string) {
  const { port } = server.address() as AddressInfo;
  const result = await fetch(`http://127.0.0.1:${port}/push`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Swonal-Program-Targets': '1',
      ...(epoch ? { 'X-Swonal-Program-Epoch': epoch } : {}) },
    body: JSON.stringify(body),
  });
  expect(result.status).toBe(200);
  return result.json();
}

it('reports rejected parents and retries a program after a full-length catalog key arrives', async () => {
  const exerciseId = randomUUID();
  const catalogKey = 'imported-' + 'ab'.repeat(128);
  const template = { id: randomUUID(), userId, name: 'Pending',
    blocksJson: JSON.stringify([{ items: [{ exerciseId }] }]) };
  const program = { id: randomUUID(), userId, name: 'Library', weeks: [[template.id]], createdAtMs: Date.now() };
  const body = { templates: [template], programs: [program] };
  const rejected = await push(body);
  expect(rejected.rejectedTemplates).toEqual([{ id: template.id, name: template.name, unknownExerciseIds: [exerciseId] }]);
  expect(rejected.rejectedPrograms).toEqual([program.id]);
  const retry = await push({ ...body, exercises: [{ id: exerciseId, catalogKey, name: exerciseId, muscleGroup: 'Chest' }] });
  expect(retry.acceptedCounts).toMatchObject({ templates: 1, programs: 1 });
  expect((await prisma.exercise.findUniqueOrThrow({ where: { id: exerciseId } })).catalogKey).toBe(catalogKey);
});

it('isolates malformed runs, protects all routine owners and does not poke on mixed replays', async () => {
  const templates = ['Base', 'Override', 'Extra'].map(name => ({ userId, name, id: randomUUID() }));
  const [base, override, extra] = templates;
  const id = randomUUID();
  const run = { root: id, since: 1, revision: 1, overrides: { 0: override.id },
    extras: { 363: 99 }, extraTemplates: { 363: extra.id } };
  const program = { id, userId, name: 'One slot', weeks: [[base.id]], createdAtMs: 1, run };
  const invalid = [{ since: 2 }, { revision: 8640000000000000 }, { windows: [[2, 1]] }, { moves: { 1: 3 } }, { skips: { 1: 2 } },
    { overrides: { 1: override.id } }, { extras: { 364: 1 }, extraTemplates: { 364: extra.id } }]
    .map(changes => ({ ...program, id: randomUUID(), run: { ...run, ...changes } }));
  const programs = [program, ...invalid];
  poke.mockClear();
  expect((await push({ templates, programs })).rejectedPrograms).toEqual(invalid.map(row => row.id));
  expect(poke).toHaveBeenCalledTimes(1);
  expect((await push({ programs })).acceptedCounts).not.toHaveProperty('programs');
  expect((await push({ programs: [program] })).acceptedCounts.programs).toBe(1);
  expect(poke).toHaveBeenCalledTimes(1);
  const changed = { ...program, weeks: [[base.id, base.id]], run: { ...run, revision: 2, moves: { 1: 99 } } };
  expect((await push({ programs: [changed] })).rejectedPrograms).toEqual([id]);
  const transferred = templates.map(row => ({ ...row, userId: DEFAULT_USERS.USER_TWO_ID, updatedAtMs: Date.now() + 1000 }));
  expect((await push({ templates: transferred })).rejectedTemplates).toHaveLength(3);
  expect(await prisma.workoutTemplate.count({ where: { userId, id: { in: templates.map(t => t.id) } } })).toBe(3);
  expect(poke).toHaveBeenCalledTimes(1);
});

it('preserves sparse extra workouts on the next addition and can pause the result', async () => {
  const id = randomUUID();
  const templateId = randomUUID();
  const now = Date.now() + 3_600_000;
  const run = { root: id, since: now, revision: now, extras: { 1: 22 }, extraTemplates: { 1: templateId } };
  expect((await push({
    templates: [{ userId, name: 'Slot', id: templateId }],
    programs: [{ userId, id, name: 'Sparse', weeks: [[templateId, templateId]], createdAtMs: now, run }],
  })).acceptedCounts.programs).toBe(1);
  const updated = await changeProgram({ userId, programId: id, action: 'extra', templateId, day: 33 });
  expect(updated.run.extras).toEqual({ 0: 33, 1: 22 });
  expect(updated.run.extraTemplates[1]).toBe(templateId);
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  await prisma.workoutSession.create({
    data: {
      userId, templateId, startedAt: new Date(now + 1000), completedAt: new Date(now + 2000),
      setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
    },
  });
  expect((await listPrograms(userId)).find(p => p.id === id)?.completed).toBe(1);
  const paused = await changeProgram({ userId, programId: id, action: 'pause' });
  expect(paused.completed).toBe(1);
  expect(paused.run.revision).toBe(now + 2);
  expect(paused.run.windows).toEqual([[now + 1000, now + 1001]]);
});

it('rejects fixed-weight percentages from sync before queueing or replaying them', async () => {
  const exercise = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const templateId = randomUUID();
  const key = 'pending_queued_workout';
  for (const target of [{ programLoadPct: 50 }, { setTargets: [{ programLoadPct: 50 }] }]) {
    const blocks = [{ items: [{ exerciseId: exercise.id, sets: 1, targetWeightLb: 100, autoWeight: false, ...target }] }];
    await push({ templates: [{ userId, id: templateId, name: 'Fixed', blocksJson: JSON.stringify(blocks),
      updatedAtMs: Date.now() + 5000 }] });
    await expect(queueWorkoutForSession({ userId, templateId })).rejects.toThrow('AUTO');
    expect(await prisma.appSetting.findUnique({ where: { key } })).toBeNull();
    await prisma.appSetting.create({ data: { key, value: JSON.stringify({ userId, templateId, blocks }) } });
    expect(await getPendingQueuedWorkout()).toBeNull();
    await prisma.appSetting.delete({ where: { key } });
  }
});

it('holds the outgoing closure until the replacement routine is available', async () => {
  const id = randomUUID();
  const next = randomUUID();
  const template = { id: randomUUID(), name: 'Before', userId };
  const missing = { ...template, id: randomUUID(), name: 'After' };
  const active = { id, userId, name: 'First', createdAtMs: 1, weeks: [[template.id]],
    run: { root: id, revision: 1, since: 1 } };
  await push({ templates: [template], programs: [active] });
  const closing = { ...active, run: { ...active.run, revision: 2, status: 'paused', windows: [[1, 2]] } };
  const opening = { ...active, id: next, weeks: [[missing.id]], run: { root: next, revision: 2, since: 2 } };
  for (const programs of [[closing, opening], [opening, closing]]) {
    expect((await push({ programs })).rejectedPrograms.sort()).toEqual([id, next].sort());
    const row = await prisma.trainingProgram.findUniqueOrThrow({ where: { id } });
    expect(JSON.parse(row.runJson!).status).toBe('active');
  }
  const stale = await push({ programs: [closing] }, 'before-restore');
  expect(stale.rejectedPrograms).toEqual([id]);
  expect(JSON.parse((await prisma.trainingProgram.findUniqueOrThrow({ where: { id } })).runJson!).status).toBe('active');
  const programs = [closing, opening];
  expect((await push({ templates: [missing], programs }, stale.programClocksEpoch)).acceptedCounts.programs).toBe(2);
  expect((await push({ programs })).acceptedCounts.programs).toBe(2);
  const row = await prisma.trainingProgram.findUniqueOrThrow({ where: { id } });
  expect(JSON.parse(row.runJson!).status).toBe('paused');
});

it('acknowledges identical run retries but retains conflicting equal revisions until a newer edit', async () => {
  const id = randomUUID();
  const template = { id: randomUUID(), name: 'Tie', userId };
  const run = { root: id, revision: 2, since: 1, moves: { 0: 22 } };
  const program = { id, userId, name: 'Tie', createdAtMs: 1, weeks: [[template.id]], run };
  expect((await push({ templates: [template], programs: [program] })).acceptedCounts.programs).toBe(1);
  poke.mockClear();
  const retry = { ...program, run: { ...run, libraryId: null, status: 'active', skips: {} } };
  expect((await push({ programs: [retry] })).acceptedCounts.programs).toBe(1);
  const edit = { ...run, moves: { 0: 33 } };
  for (let attempt = 0; attempt < 2; attempt++) {
    const conflict = await push({ programs: [{ ...program, run: edit }] });
    expect(conflict.rejectedPrograms).toEqual([id]);
    expect(conflict.acceptedCounts).not.toHaveProperty('programs');
  }
  const stored = async () => JSON.parse((await prisma.trainingProgram.findUniqueOrThrow({ where: { id } })).runJson!);
  expect(await stored()).toMatchObject(run);
  expect(poke).not.toHaveBeenCalled();
  const newer = { ...program, run: { ...edit, revision: 3 } };
  expect((await push({ programs: [newer] })).acceptedCounts.programs).toBe(1);
  for (let retry = 0; retry < 2; retry++) {
    const stale = await push({ programs: [program] });
    expect(stale.rejectedPrograms).toEqual([id]);
    expect(stale.conflictingPrograms).toEqual([id]);
    expect(stale.acceptedCounts).not.toHaveProperty('programs');
  }
  expect(await stored()).toMatchObject(newer.run);
  expect(poke).toHaveBeenCalledTimes(1);
});

it.each(['pause', 'repeat'] as const)('credits late history after %s only on the originating run', async action => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Slow clock' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const templateId = randomUUID();
  const id = randomUUID();
  const time = Date.now();
  const revision = time + 60000;
  const plan = { id, userId, name: 'Fast peer', weeks: [[templateId, templateId]], createdAtMs: time - 1000,
    run: { root: id, since: time - 1000, revision } };
  await push({ templates: [{ id: templateId, userId, name: 'Slot' }], programs: [plan] });
  const local = await changeProgram({ userId, programId: id, action });
  async function upload(start: number, programClocks?: Record<string, number>) {
    const sessionId = randomUUID();
    const startedAt = new Date(start).toISOString();
    const session = { id: sessionId, userId, templateId, startedAt, completedAt: new Date(start + 100).toISOString(), programClocks };
    const setLog = { id: randomUUID(), sessionId, exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 5, timestamp: startedAt };
    await push({ sessions: [session] });
    await push({ sessions: [session], setLogs: [setLog] });
  }
  await upload(time + 15000, action === 'repeat' ? { [id]: revision } : undefined);
  await upload(time + 25000, action === 'repeat' ? { [local.id]: local.run.revision } : {});
  if (action === 'pause') {
    const { prior, ...legacy } = local.run;
    expect(prior.length).toBeGreaterThan(0);
    const edit = { ...plan, run: { ...legacy, favorite: true, revision: legacy.revision + 1 } };
    for (let attempt = 0; attempt < 2; attempt++) {
      expect((await push({ programs: [edit] })).acceptedCounts.programs).toBe(1);
    }
    const stored = (await listPrograms(userId))[0].run;
    expect(stored.favorite).toBe(true);
    expect(stored.prior).toEqual(prior);
  }
  const plans = await listPrograms(userId);
  expect(plans.find(p => p.id === id)?.history.map(h => h.completedAtMs)).toEqual([time + 15100]);
  if (action === 'repeat') expect(plans.find(p => p.id === local.id)?.completed).toBe(1);
});

it('uses the recorded run for delayed sessions and keeps explicit standalone sessions unassigned', async () => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Clock switch' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const first = randomUUID(), second = randomUUID(), a = randomUUID(), b = randomUUID();
  const time = Date.now();
  const earlier = time - 60000;
  const newer = time + 60000;
  const plans = [
    { id: first, userId, name: 'Previous', weeks: [[a, a]], createdAtMs: earlier,
      run: { root: first, since: earlier, revision: earlier } },
    { id: second, userId, name: 'Next', weeks: [[b, b]], createdAtMs: earlier - 5000,
      run: { root: second, since: earlier - 5000, revision: newer, status: 'paused', windows: [[earlier - 5000, earlier - 1]] } },
  ];
  await push({ templates: [a, b].map(id => ({ id, userId, name: id })), programs: plans });
  await changeProgram({ userId, programId: second, action: 'resume' });
  for (const [templateId, programClocks] of [[a, { [first]: earlier }], [b, {}], [b, { [first]: earlier }]] as const) {
    const sessionId = randomUUID();
    const timestamp = new Date(time + 30000).toISOString();
    await push({ sessions: [{ id: sessionId, userId, templateId, programClocks, startedAt: timestamp, completedAt: timestamp }],
      setLogs: [{ id: randomUUID(), sessionId, exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 5, timestamp }] });
  }
  const current = await listPrograms(userId);
  expect(current.find(p => p.id === first)?.completed).toBe(1);
  expect(current.find(p => p.id === second)?.completed).toBe(0);
});

it.each([
  { offset: null, pause: false },
  { offset: -1000, pause: false },
  { offset: 120000, pause: false },
  { offset: 120000, pause: true },
])('honors the legacy resume boundary (offset $offset, separate pause $pause)', async ({ offset, pause }) => {
  const previous = offset !== null;
  const { id: userId } = await prisma.user.create({ data: { name: 'Legacy' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const a = randomUUID(), b = randomUUID(), first = randomUUID(), second = randomUUID();
  const time = Date.now();
  const revision = time + 60000;
  const old = { id: first, userId, name: 'Old', weeks: [[a]], createdAtMs: time - 1000,
    run: { root: first, since: time - 1000, revision: time + (offset ?? -1000) } };
  const next = { id: second, userId, name: 'New', weeks: [[b]], createdAtMs: time - 3000,
    run: { root: second, since: time - 3000, revision, status: 'paused', windows: [[time - 3000, time - 2000]] } };
  await push({ templates: [a, b].map(id => ({ id, userId, name: id })), programs: previous ? [old, next] : [next] });
  if (pause) await changeProgram({ userId, programId: first, action: 'pause' });
  await changeProgram({ userId, programId: second, action: 'resume' });
  const sessionId = randomUUID();
  const timestamp = new Date(time + 30000).toISOString();
  const accepted = await push({ sessions: [{ id: sessionId, userId, templateId: previous ? a : b, startedAt: timestamp, completedAt: timestamp }],
    setLogs: [{ id: randomUUID(), sessionId, exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 5, timestamp }] });
  expect(accepted.acceptedCounts).toMatchObject({ sessions: 1, setLogs: 1 });
  const plans = await listPrograms(userId);
  if (previous) expect(plans.find(p => p.id === first)?.completed).toBe(1);
  expect(plans.find(p => p.id === second)?.completed).toBe(0);

  const id = randomUUID();
  const startedAt = new Date(revision + 1).toISOString();
  const delayed = {
    sessions: [{ id, userId, templateId: b, startedAt, completedAt: startedAt }],
    setLogs: [{ id: randomUUID(), sessionId: id, exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 5, timestamp: startedAt }],
  };
  await push(delayed);
  await push(delayed);
  const resumed = (await listPrograms(userId)).find(p => p.id === second)!;
  expect(resumed.history.map(h => h.completedAtMs)).toEqual([revision + 1]);
  if (previous) {
    // The old kiosk ignores prior and reads the ordinary windows on both paths.
    const { port } = server.address() as AddressInfo;
    for (const path of ['pull', 'restore-bundle']) {
      const result = await fetch(`http://127.0.0.1:${port}/${path}`);
      expect(result.status).toBe(200);
      const { programs } = await result.json();
      const outgoing = programs.find((p: { id: string }) => p.id === first).run;
      expect(outgoing.windows).toEqual([[time - 1000, revision + 1]]);
      expect(programs.find((p: { id: string }) => p.id === second).run.since).toBe(revision + 1);
    }
  }
});

it('backfills missing program clocks once on replay and retains them on pull and restore', async () => {
  const other = await prisma.user.create({ data: { name: 'Other lifter' } });
  const startedAt = new Date().toISOString();
  const active = { [randomUUID()]: Date.now() };
  const sessions = [randomUUID(), randomUUID()].map(id => ({ id, userId, startedAt }));
  const first = await push({ sessions });
  expect(first.programClocksSync).toBe(true);
  expect(first.programClocksEpoch).toEqual(expect.any(String));
  await prisma.workoutSession.update({ where: { id: sessions[0].id }, data: { programClocks: null } });
  const second = await push({ sessions: sessions.map(row => ({ ...row, userId: other.id, programClocks: active })) });
  expect(second.programClocksEpoch).toBe(first.programClocksEpoch);
  const updates = sessions.map((row, i) => ({ ...row, programClocks: i === 0 ? {} : active }));
  await push({ sessions: updates });
  await push({ sessions: updates });
  await push({ sessions: sessions.map(row => ({ ...row, programClocks: { [randomUUID()]: 1 } })) });
  const { port } = server.address() as AddressInfo;
  for (const path of ['pull', 'restore-bundle']) {
    const result = await fetch(`http://127.0.0.1:${port}/${path}`);
    expect(result.status).toBe(200);
    const body = await result.json();
    for (const row of updates) {
      expect(body.sessions.find((s: { id: string }) => s.id === row.id)?.programClocks).toEqual(row.programClocks);
    }
  }
});

it('restores the missing owner before replaying a session without dirty sets or templates', async ({ onTestFinished }) => {
  // Creating a missing profile also persists its demo-PiP setting.
  const settingsFile = join(tmpdir(), `swonal-program-sync-${randomUUID()}.json`);
  vi.stubEnv('SWONAL_SETTINGS_FILE', settingsFile);
  invalidateRuntimeSettingsCache();
  onTestFinished(() => {
    vi.unstubAllEnvs();
    invalidateRuntimeSettingsCache();
    rmSync(settingsFile, { force: true });
  });

  const id = randomUUID(), owner = randomUUID();
  const startedAt = new Date().toISOString();
  const sessions = [{ id, userId: owner, templateId: randomUUID(), startedAt, completedAt: startedAt, programClocks: {} }];
  for (const name of ['Original', 'Stale retry']) {
    const replay = await push({ lifterProfiles: [{ id: owner, name, updatedAtMs: Date.now() }], sessions });
    expect(replay.acceptedCounts.sessions).toBe(1);
  }
  expect(await prisma.user.findUniqueOrThrow({ where: { id: owner } })).toMatchObject({ name: 'Original' });
  expect(await prisma.workoutSession.findUniqueOrThrow({ where: { id } })).toMatchObject({
    userId: owner, templateId: null, programClocks: '{}',
  });
});


it('durably acknowledges owner-scoped program deletions, preserves history and defeats stale replays', async () => {
  const user = await prisma.user.create({ data: { name: 'Deletion owner' } });
  const other = await prisma.user.create({ data: { name: 'Other owner' } });
  const routine = await prisma.workoutTemplate.create({ data: { userId: user.id, name: 'Retained routine', blocksJson: '[]' } });
  const at = Date.now() - 10_000;
  const make = (since: number) => {
    const id = randomUUID();
    return { id, userId: user.id, name: 'Run', weeks: [[routine.id]], createdAtMs: since,
      run: { root: id, since, revision: since } };
  };
  const older = make(at);
  const newer = make(at + 1000);
  const unseen = make(at + 2000);
  const deletion = { id: newer.id, userId: user.id, deletedAtMs: Date.now() };
  const beforeArrival = { ...deletion, id: unseen.id };
  const wrongOwner = { ...deletion, userId: other.id };
  const pull = async (since = 0) => (await fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}/pull?since=${since}`)).json();
  await push({ programs: [older, newer] });
  const retained = await prisma.workoutSession.create({ data: { userId: user.id, templateId: routine.id, completedAt: new Date() } });
  const before = await listPrograms(user.id);
  expect(before.find(p => p.id === older.id)?.run.status).toBe('paused');
  expect((await push({ programDeletions: [wrongOwner] })).acceptedCounts.programDeletions).toBe(1);
  expect(await prisma.trainingProgram.findUnique({ where: { id: newer.id } })).not.toBeNull();
  const cursor = (await pull()).serverTimeMs;
  const response = await push({ programDeletions: [deletion, beforeArrival], programs: [newer, unseen] });
  expect(response.acceptedCounts.programDeletions).toBe(2);
  expect(response.rejectedPrograms).toEqual([newer.id, unseen.id]);
  expect(await prisma.trainingProgram.count({ where: { id: { in: [newer.id, unseen.id] } } })).toBe(0);
  const after = await listPrograms(user.id);
  expect(after.map(p => p.id)).toEqual([older.id]);
  expect(after[0].run).toMatchObject({ status: 'paused', windows: before.find(p => p.id === older.id)!.run.windows });
  expect(await prisma.workoutTemplate.findUnique({ where: { id: routine.id } })).not.toBeNull();
  expect(await prisma.workoutSession.findUnique({ where: { id: retained.id } })).not.toBeNull();
  expect((await pull(cursor)).programDeletions).toEqual(expect.arrayContaining([deletion, beforeArrival]));
  expect((await pull()).programDeletions).toEqual(expect.arrayContaining([wrongOwner, deletion, beforeArrival]));
  const mark = await prisma.programDeletion.findUniqueOrThrow({ where: { id_userId: { id: newer.id, userId: user.id } } });
  expect(mark.deletedAtMs).toBe(deletion.deletedAtMs);
  poke.mockClear();
  expect((await push({ programDeletions: [deletion] })).acceptedCounts.programDeletions).toBe(1);
  expect(poke).not.toHaveBeenCalled();
  expect((await prisma.programDeletion.findUniqueOrThrow({ where: { id_userId: { id: newer.id, userId: user.id } } })).receivedAt).toEqual(mark.receivedAt);
  const staleCursor = (await pull()).serverTimeMs;
  expect((await push({ programs: [{ ...newer, run: { ...newer.run, revision: Date.now() + 1000 } }] })).rejectedPrograms).toEqual([newer.id]);
  expect((await pull(staleCursor)).programDeletions).toContainEqual(deletion);
  expect(await prisma.trainingProgram.findUnique({ where: { id: newer.id } })).toBeNull();
});


it('keeps the previous run active when a discarded activation and its dependent closure arrive separately', async () => {
  const user = await prisma.user.create({ data: { name: 'Uninstalled switch' } });
  const routine = await prisma.workoutTemplate.create({ data: { userId: user.id, name: 'Slot', blocksJson: '[]' } });
  const make = (since: number) => { const id = randomUUID(); return { id, userId: user.id, name: 'Plan', weeks: [[routine.id]], createdAtMs: since, run: { root: id, since, revision: since } }; };
  const previous = make(100);
  const replacement = make(200);
  await push({ programs: [previous], programDeletions: [{ id: replacement.id, userId: user.id, deletedAtMs: 300 }] });
  expect((await push({ programs: [replacement] })).rejectedPrograms).toEqual([replacement.id]);
  const closure = { ...previous, run: { ...previous.run, revision: 200, status: 'paused', windows: [[100, 200]], activationDependency: { id: replacement.id, revision: 200 } } };
  expect((await push({ programs: [closure] })).rejectedPrograms).toEqual([previous.id]);
  expect((await listPrograms(user.id))[0].run.status).toBe('active');
  const valid = make(400);
  await push({ programs: [valid] });
  expect((await push({ programs: [{ ...closure, run: { ...closure.run, revision: 400, activationDependency: { id: valid.id, revision: 400 } } }] })).rejectedPrograms).toEqual([]);
  expect((await listPrograms(user.id)).find(p => p.id === previous.id)?.run.status).toBe('paused');
  await push({ programDeletions: [{ id: valid.id, userId: user.id, deletedAtMs: 500 }] });
  const survivor = (await listPrograms(user.id)).find(p => p.id === previous.id)!;
  expect(survivor.run).toMatchObject({ status: 'paused', activationDependency: null, revision: 500 });
});

it('preserves legacy session ownership from a deleted active run across later history and stale run edits', async () => {
  const user = await prisma.user.create({ data: { name: 'Legacy owner' } });
  const routine = await prisma.workoutTemplate.create({ data: { userId: user.id, name: 'Slot', blocksJson: '[]' } });
  const exercise = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const a = randomUUID(), b = randomUUID();
  const plan = { userId: user.id, name: 'Plan', weeks: [[routine.id, routine.id]], createdAtMs: 100 };
  const survivor = { ...plan, id: b, run: { root: b, since: 100, revision: 301, status: 'paused', windows: [[100, 200]], prior: [[200,301,301]] } };
  await push({ programs: [{ ...plan, id: a, run: { root: a, since: 220, revision: 220 } }, survivor] });
  const finish = async (at: number) => prisma.workoutSession.create({data:{ userId: user.id,templateId:routine.id,startedAt:new Date(at),completedAt:new Date(at+1),setLogs:{create:{exerciseId:exercise.id,setNumber:1,weightLb:10,repsCompleted:5,volumeLb:50}} }});
  await finish(210);
  await finish(250);
  expect((await listPrograms(user.id)).find(p=>p.id===b)?.completed).toBe(1);
  await push({programDeletions:[{id:a,userId:user.id,deletedAtMs:400}]});
  await finish(260);
  expect((await listPrograms(user.id)).find(p=>p.id===b)?.completed).toBe(1);
  await push({programs:[{...survivor,run:{...survivor.run,revision:500,favorite:true}}]});
  expect((await listPrograms(user.id)).find(p=>p.id===b)?.completed).toBe(1);
});

it('tells connected kiosks of a stored set that gets its times, once', async () => {
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const sessionId = randomUUID();
  const timestamp = new Date().toISOString();
  const set = { id: randomUUID(), sessionId, exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 5, timestamp };
  await push({ sessions: [{ id: sessionId, userId, startedAt: timestamp }], setLogs: [set] });
  poke.mockClear();
  const timed = { ...set, timingJson: JSON.stringify({ workSec: 30 }) };
  expect((await push({ setLogs: [timed] })).acceptedCounts.setLogs).toBe(1);
  expect(poke).toHaveBeenCalledTimes(1);
  expect((await push({ setLogs: [timed] })).acceptedCounts.setLogs).toBe(0);
  expect(poke).toHaveBeenCalledTimes(1);
  const other = { ...set, id: randomUUID(), revisionMs: 1 };
  await push({ setLogs: [other] });
  expect((await push({ setLogs: [{ ...other, repsCompleted: 6, revisionMs: Date.now() + 1000, timingJson: timed.timingJson }] }))
    .acceptedCounts.setLogs).toBe(1);
});
