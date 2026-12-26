import { expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { randomUUID } from 'node:crypto';
import { stableId } from '../src/server/services/programIds';
import { newRun, resolveRunWindows } from '../src/server/services/programRun';
import { changeProgram, createProgram, insertProgram, listPrograms, programClock } from '../src/server/services/programs';

it('ignores empty windows without losing real pauses or interrupting the active program', () => {
  const a = randomUUID();
  const b = randomUUID();
  const [active, paused] = resolveRunWindows([
    { id: a, createdAtMs: 30, run: newRun(a, 30) },
    { id: b, createdAtMs: 10, run: { ...newRun(b, 40), status: 'paused', windows: [[10, 20], [40, 40]] } },
  ]);
  expect(active.status).toBe('active');
  expect(paused.windows).toEqual([[10, 20]]);
});

it('credits the next routine early while unrelated sessions and calendar extras stay separate', async () => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Lifter' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  async function routine(name: string) {
    const template = await prisma.workoutTemplate.create({ data: { userId, name, blocksJson: '[]' } });
    return template.id;
  }
  const next = await routine('Upper');
  const second = await routine('Lower');
  const later = await routine('Core');
  const unrelated = await routine('Upper');
  const plan = await createProgram({ userId, name: 'Build', weeks: [[next, second, later]] });
  const now = new Date();
  const today = Date.UTC(now.getFullYear(), now.getMonth(), now.getDate()) / 86_400_000;
  await changeProgram({ userId, programId: plan.id, action: 'move', index: 0, day: today + 7 });
  const scheduled = await changeProgram({
    userId, programId: plan.id, action: 'extra', templateId: next, day: today,
  });
  expect(scheduled.run.moves[0]).toBe(today + 7);

  async function finish(templateId: string | null) {
    await prisma.workoutSession.create({
      data: {
        userId, templateId, programClocks: await programClock(prisma), startedAt: new Date(), completedAt: new Date(),
        setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
      },
    });
    return (await listPrograms(userId))[0];
  }
  for (const id of [null, unrelated, later, scheduled.run.extraTemplates[0]]) {
    expect(await finish(id)).toMatchObject({ completed: 0, run: { status: 'active' } });
  }
  const beforeCompletion = (await listPrograms(userId))[0];
  expect(await finish(next)).toMatchObject({ completed: 1, history: [{ exercises: [expect.any(String)] }] });
  // A session changes progress without changing the run revision. A stale explicit slot
  // from the calendar must not be skipped or replaced after the completion commits.
  await expect(changeProgram({ userId, programId: plan.id, action: 'skip', index: 0,
    revision: beforeCompletion.run.revision })).rejects.toThrow('Choose an upcoming workout');
  const after = (await listPrograms(userId))[0];
  expect(after.completed).toBe(1);
  expect(after.run.skips).toEqual({});
  expect(await prisma.workoutSession.count({ where: { userId } })).toBe(5);
});

it('credits immediate completions for creation, resume, repeat and library enrollment after a future sync', async () => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Clock skew' } });
  const { id: templateId } = await prisma.workoutTemplate.create({ data: { userId, name: 'Slot', blocksJson: '[]' } });
  const input = { userId, name: 'Run', weeks: [[templateId, templateId]] };
  const first = randomUUID();
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const start = Date.now();
  const future = start + 3_600_000;
  await prisma.$transaction(tx => insertProgram(tx, {
    ...input, id: first, createdAtMs: future,
    run: { ...newRun(first, future), windows: [[future - 2000, future - 1000]] },
  }, true));

  await prisma.workoutSession.create({
    data: {
      userId, templateId, startedAt: new Date(future + 1000), completedAt: new Date(future + 2000),
      setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
    },
  });
  expect((await listPrograms(userId))[0].completed).toBe(1);

  async function check(previous: string, current: string, at: number) {
    const plans = await listPrograms(userId);
    expect(plans.filter(p => p.run.status === 'active').map(p => p.id)).toEqual([current]);
    const active = plans.find(p => p.id === current)!;
    expect(active.run.revision).toBeGreaterThanOrEqual(at);
    expect(JSON.parse(await programClock(prisma))[current]).toBe(active.run.revision);
    expect(plans.find(p => p.id === previous)?.run.status).toBe('paused');
    await prisma.workoutSession.create({
      data: {
        userId, templateId, programClocks: await programClock(prisma), startedAt: new Date(), completedAt: new Date(),
        setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
      },
    });
    const updated = await listPrograms(userId);
    expect(updated.find(p => p.id === current)?.completed).toBe(current === first ? 2 : 1);
    expect(updated.find(p => p.id === first)?.history.some(h => h.completedAtMs === future + 2000)).toBe(true);
  }
  const created = await createProgram(input);
  await check(first, created.id, future + 1);
  await changeProgram({ userId, programId: first, action: 'resume' });
  await check(created.id, first, future + 2);
  const repeated = await changeProgram({ userId, programId: created.id, action: 'repeat' });
  await check(first, repeated.id, future + 3);

  const library = randomUUID();
  const original = Date.now();
  await prisma.$transaction(tx => insertProgram(tx, {
    ...input, id: library, createdAtMs: original, run: { ...newRun(library, original, [2]), libraryId: 'catalog' },
  }));
  await check(repeated.id, library, future + 4);
  expect((await listPrograms(userId)).find(p => p.id === library)).toMatchObject({
    id: library, run: { libraryId: 'catalog', weekdays: [2] },
  });
});

it('rejects an exhausted activation clock without pausing the existing run or affecting another lifter', async () => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Clock limit' } });
  const { id: templateId } = await prisma.workoutTemplate.create({ data: { userId, name: 'Slot', blocksJson: '[]' } });
  const input = { userId, name: 'Run', weeks: [[templateId]] };
  const id = randomUUID();
  const limit = 8640000000000000 - 1;
  await prisma.$transaction(tx => insertProgram(tx, { ...input, id, createdAtMs: Date.now(), run: newRun(id, limit) }, true));
  await expect(createProgram(input)).rejects.toThrow('revision limit');
  expect(await listPrograms(userId)).toMatchObject([{ id, run: { status: 'active', revision: limit } }]);
  const other = await prisma.user.create({ data: { name: 'Independent clock' } });
  const slot = await prisma.workoutTemplate.create({ data: { userId: other.id, name: 'Slot', blocksJson: '[]' } });
  expect((await createProgram({ ...input, userId: other.id, weeks: [[slot.id]] })).run.status).toBe('active');
});

it.each(['pause', 'leave', 'repeat'] as const)('retains a partner’s fast-clock workout across %s', async action => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Participant' } });
  const { id: owner } = await prisma.user.create({ data: { name: 'Partner' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const { id: own } = await prisma.workoutTemplate.create({ data: { userId, name: 'Own', blocksJson: '[]' } });
  const libraryId = 'work-in';
  const root = stableId('swonal:program:' + owner + ':' + libraryId);
  const original = stableId(root + ':1');
  const templateId = stableId(root + ':1:1');
  await prisma.workoutTemplate.create({ data: { id: original, userId: owner, name: 'Deleted partner slot', blocksJson: '[]', deletedAt: new Date() } });
  await prisma.workoutTemplate.create({ data: { id: templateId, userId: owner, name: 'Partner', blocksJson: '[]' } });
  const id = randomUUID();
  const future = Date.now() + 3_600_000;
  const since = action === 'repeat' ? Date.now() - 60_000 : future;
  await prisma.$transaction(tx => insertProgram(tx, {
    userId, id, name: 'Partner plan', weeks: [[own, own]], createdAtMs: since,
    run: { ...newRun(id, since), revision: future, libraryId },
  }, true));
  await prisma.workoutSession.create({
    data: {
      userId: owner, templateId, startedAt: new Date(future + 1000), completedAt: new Date(future + 2000),
      setLogs: { create: [{ userId, exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
    },
  });
  expect((await listPrograms(userId))[0].completed).toBe(1);
  await changeProgram({ userId, programId: id, action });
  const plans = await listPrograms(userId);
  expect(plans.find(p => p.id === id)?.completed).toBe(1);
  expect(plans.find(p => p.id !== id)?.completed ?? 0).toBe(0);
});

it.each(['pause', 'leave'] as const)('closes local credit at %s while keeping a future peer completion', async action => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Switch' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const { id: templateId } = await prisma.workoutTemplate.create({ data: { userId, name: 'Slot', blocksJson: '[]' } });
  const input = { userId, name: 'Plan', weeks: [[templateId, templateId]] };
  const id = randomUUID();
  const future = Date.now() + 3_600_000;
  const since = action === 'pause' ? Date.now() - 60_000 : future;
  await prisma.$transaction(tx => insertProgram(tx, {
    ...input, id, createdAtMs: since, run: { ...newRun(id, since), revision: future },
  }, true));
  async function finish(start: number) {
    await prisma.workoutSession.create({
      data: {
        userId, templateId, programClocks: await programClock(prisma), startedAt: new Date(start), completedAt: new Date(start + 100),
        setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
      },
    });
  }
  await finish(future + 1000);
  const local = await createProgram(input);
  expect(local.completed).toBe(0);
  await finish(Date.now());
  expect((await listPrograms(userId)).find(p => p.id === local.id)?.completed).toBe(1);
  await changeProgram({ userId, programId: local.id, action });
  await finish(Date.now() + 60_000);
  const plans = await listPrograms(userId);
  expect(plans.find(p => p.id === local.id)?.completed).toBe(1);
  expect(plans.find(p => p.id === id)?.completed).toBe(1);
  const resumed = await changeProgram({ userId, programId: id, action: 'resume' });
  expect(resumed.completed).toBe(1);
  const repeated = await changeProgram({ userId, programId: id, action: 'repeat' });
  expect(repeated.completed).toBe(0);
});

it('rolls back a failed switch and resumes a lone future-dated program on local time', async () => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Rollback' } });
  const { id: templateId } = await prisma.workoutTemplate.create({ data: { userId, name: 'Slot', blocksJson: '[]' } });
  const id = randomUUID();
  const future = Date.now() + 3_600_000;
  await prisma.$transaction(tx => insertProgram(tx, {
    userId, id, name: 'Restored', weeks: [[templateId]], createdAtMs: future, run: newRun(id, future),
  }, true));
  await expect(createProgram({ userId, name: 'Missing', weeks: [[randomUUID()]] })).rejects.toThrow('Choose saved workouts');
  expect((await listPrograms(userId))[0].run).toEqual(newRun(id, future));
  const paused = await changeProgram({ userId, programId: id, action: 'pause' });
  const resumed = await changeProgram({ userId, programId: id, action: 'resume', revision: paused.run.revision });
  await expect(changeProgram({ userId, programId: id, action: 'pause', revision: paused.run.revision }))
    .rejects.toThrow('Program changed');
  expect(resumed.run.since).toBe(paused.run.revision + 1);
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  await prisma.workoutSession.create({
    data: {
      userId, templateId, programClocks: await programClock(prisma), startedAt: new Date(), completedAt: new Date(),
      setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
    },
  });
  expect((await listPrograms(userId))[0].completed).toBe(1);
});

it.each(['pause', 'leave'] as const)('keeps the older peer superseded after %s of the future winner', async action => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Two peers' } });
  const { id: slot } = await prisma.workoutTemplate.create({ data: { userId, name: 'Slot', blocksJson: '[]' } });
  const ids = [randomUUID(), randomUUID()];
  for (const [i, id] of ids.entries()) {
    const at = Date.now() + (i ? 60_000 : -60_000);
    await prisma.$transaction(tx => insertProgram(tx, {
      userId, id, name: 'Peer', weeks: [[slot]], createdAtMs: at, run: newRun(id, at),
    }, true));
  }
  await changeProgram({ userId, programId: ids[1], action });
  expect((await listPrograms(userId)).filter(p => p.run.status === 'active')).toEqual([]);
});

it('retains an existing completion when resume falls inside a saved interval', async () => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Resume' } });
  const { id: templateId } = await prisma.workoutTemplate.create({ data: { userId, name: 'Slot', blocksJson: '[]' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const id = randomUUID();
  const at = Date.now();
  await prisma.$transaction(tx => insertProgram(tx, {
    userId, id, name: 'Peer', weeks: [[templateId, templateId]], createdAtMs: at - 1000,
    run: { ...newRun(id, at - 1000), status: 'paused', revision: at + 50000, windows: [[at - 1000, at + 50000]] },
  }, true));
  await prisma.workoutSession.create({ data: {
    userId, templateId, startedAt: new Date(at + 10000), completedAt: new Date(at + 20000),
    setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
  } });
  expect((await listPrograms(userId))[0].completed).toBe(1);
  for (const action of ['resume', 'pause', 'resume']) {
    expect((await changeProgram({ userId, programId: id, action })).completed).toBe(1);
  }
});

it('credits a captured start before the only synced program’s creation time', async () => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Fast peer' } });
  const { id: templateId } = await prisma.workoutTemplate.create({ data: { userId, name: 'Slot', blocksJson: '[]' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  const id = randomUUID(), future = Date.now() + 60000;
  await prisma.$transaction(tx => insertProgram(tx, { userId, id, name: 'Peer', weeks: [[templateId]],
    createdAtMs: future, run: newRun(id, future) }, true));
  const session = await prisma.workoutSession.create({ data: {
    userId, templateId, programClocks: await programClock(prisma), startedAt: new Date(),
    setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
  } });
  expect((await listPrograms(userId))[0].completed).toBe(0);
  await prisma.workoutSession.update({ where: { id: session.id }, data: { completedAt: new Date() } });
  expect((await listPrograms(userId))[0].completed).toBe(1);
});
