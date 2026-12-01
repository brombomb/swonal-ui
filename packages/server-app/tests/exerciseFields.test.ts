import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { CATALOG_EXERCISES } from '../src/server/services/exerciseCatalog';

type ApiExercise = {
  id: string;
  name: string;
  muscleGroup: string;
  muscleGroups: string[];
  unilateral: boolean;
  place: string;
  sides: string;
  tracking: string;
};

type PulledExercise = {
  id: string;
  muscleGroup: string;
  muscleGroups: string[] | null;
  unilateral: boolean;
  place: string | null;
  sides: string | null;
  tracking: string | null;
};

// muscleGroups, place, sides and tracking over REST and sync.
describe('Exercise fields muscleGroups, place, sides, tracking', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const stamp = Date.now();
  const ids: string[] = [];
  const names: string[] = [];
  const name = (label: string) => {
    const v = `Fields ${label} ${stamp}`;
    names.push(v);
    return v;
  };
  const id = (label: string) => {
    const v = `fields-${label}-${stamp}`;
    ids.push(v);
    return v;
  };

  const send = async (method: 'POST' | 'PATCH', path: string, body: unknown) =>
    fetch(`${baseUrl}${path}`, { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
  const create = async (body: Record<string, unknown>) => {
    const res = await send('POST', '/api/exercises', { muscleGroup: 'Legs', ...body });
    expect(res.status).toBe(201);
    return (await res.json()) as ApiExercise;
  };
  const patch = async (exId: string, body: Record<string, unknown>) => {
    const res = await send('PATCH', `/api/exercises/${exId}`, body);
    expect(res.status).toBe(200);
    return (await res.json()) as ApiExercise;
  };
  const stored = (exId: string) =>
    prisma.exercise.findUniqueOrThrow({
      where: { id: exId },
      select: { muscleGroup: true, muscleGroups: true, unilateral: true, place: true, sides: true, tracking: true },
    });
  const push = async (exercises: Record<string, unknown>[]) => {
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId: 'fields-test', pushedAtMs: Date.now(), exercises }),
    });
    expect(res.status).toBe(200);
  };
  const pull = async (exId: string) => {
    const res = await fetch(`${baseUrl}/api/sync/pull?since=0`);
    return ((await res.json()) as { exercises: PulledExercise[] }).exercises.find((e) => e.id === exId);
  };
  const later = (minutes: number) => Date.now() + minutes * 60_000;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.exercise.deleteMany({ where: { OR: [{ id: { in: ids } }, { name: { in: names } }] } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('REST create stores all four (defaults when left out) and returns them', async () => {
    const plain = await create({ name: name('plain'), unilateral: true });
    ids.push(plain.id);
    expect(plain).toMatchObject({ muscleGroups: ['Legs'], place: 'tonal', sides: 'one-side', tracking: 'reps' });
    expect(await stored(plain.id)).toEqual({
      muscleGroup: 'Legs',
      muscleGroups: '["Legs"]',
      unilateral: true,
      place: 'tonal',
      sides: 'one-side',
      tracking: 'reps',
    });

    const full = await create({
      name: name('full'),
      muscleGroups: [' Core ', 'Shoulders', 'Core', ''],
      place: 'off-tonal',
      sides: 'alternating',
      tracking: 'time',
    });
    ids.push(full.id);
    // muscleGroups sets muscleGroup (its first entry), sides sets unilateral.
    expect(full).toMatchObject({
      muscleGroup: 'Core',
      muscleGroups: ['Core', 'Shoulders'],
      unilateral: true,
      place: 'off-tonal',
      sides: 'alternating',
      tracking: 'time',
    });
  });

  it('REST create takes muscleGroup from muscleGroups when it is left out', async () => {
    const res = await send('POST', '/api/exercises', { name: name('groups only'), muscleGroups: ['Back', 'Arms'] });
    expect(res.status).toBe(201);
    const ex = (await res.json()) as ApiExercise;
    ids.push(ex.id);
    expect(ex).toMatchObject({ muscleGroup: 'Back', muscleGroups: ['Back', 'Arms'] });
    expect((await send('POST', '/api/exercises', { name: name('no group') })).status).toBe(400);
  });

  it('REST create for a name that exists keeps the newer fields an older client leaves out', async () => {
    const exName = name('repost');
    const first = await create({
      name: exName,
      muscleGroups: ['Back', 'Arms'],
      place: 'off-tonal',
      sides: 'alternating',
      tracking: 'time',
    });
    ids.push(first.id);
    // An older client repeating its POST: only the old fields.
    const again = await send('POST', '/api/exercises', { name: exName, muscleGroup: 'Back', unilateral: true, notes: 'cue' });
    expect(again.status).toBe(201);
    expect(await again.json()).toMatchObject({ id: first.id, notes: 'cue' });
    expect(await stored(first.id)).toEqual({
      muscleGroup: 'Back',
      muscleGroups: '["Back","Arms"]',
      unilateral: true,
      place: 'off-tonal',
      sides: 'alternating',
      tracking: 'time',
    });
    // The old fields it does send still apply, with the same rules as a PATCH.
    await send('POST', '/api/exercises', { name: exName, muscleGroup: 'Arms', unilateral: false });
    expect(await stored(first.id)).toMatchObject({
      muscleGroup: 'Arms',
      muscleGroups: '["Arms","Back"]',
      unilateral: false,
      sides: 'together',
      place: 'off-tonal',
      tracking: 'time',
    });
  });

  it('REST create for an existing name keeps unilateral and sides when it sends neither', async () => {
    const ex = await create({ name: name('repost sides'), sides: 'alternating' });
    ids.push(ex.id);
    expect((await send('POST', '/api/exercises', { name: ex.name, muscleGroup: 'Legs', notes: 'cue' })).status).toBe(201);
    expect(await stored(ex.id)).toMatchObject({ unilateral: true, sides: 'alternating' });
  });

  it('REST create racing a rename of that name never renames the row back', async () => {
    const ex = await create({ name: name('race') });
    ids.push(ex.id);
    // POSTs for the old name overlapping a PATCH that renames the row: each either updated the row
    // before the rename or, after it, creates a new row under the old name.
    const renamed = name('race renamed');
    const posts = Array.from({ length: 20 }, () => send('POST', '/api/exercises', { name: ex.name, muscleGroup: 'Legs' }));
    const rename = send('PATCH', `/api/exercises/${ex.id}`, { name: renamed });
    const results = await Promise.all([...posts.slice(0, 10), rename, ...posts.slice(10)]);
    expect(results.map((r) => r.status).sort()).toEqual([...Array(20).fill(201), 200].sort());
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: ex.id } })).name).toBe(renamed);
    const again = await prisma.exercise.findUnique({ where: { name: ex.name } });
    if (again) ids.push(again.id);
  });

  it('REST rejects unknown values', async () => {
    for (const bad of [{ place: 'gym' }, { sides: 'both' }, { tracking: 'sets' }]) {
      const res = await send('POST', '/api/exercises', { name: name(`bad-${Object.keys(bad)[0]}`), muscleGroup: 'Legs', ...bad });
      expect(res.status).toBe(400);
    }
  });

  it('REST update keeps sides and unilateral, muscleGroup and muscleGroups consistent', async () => {
    const ex = await create({ name: name('update'), muscleGroups: ['Back', 'Arms'], sides: 'alternating' });
    ids.push(ex.id);
    // unilateral alone keeps a one-sided value; false makes it together.
    expect(await patch(ex.id, { unilateral: true })).toMatchObject({ sides: 'alternating', unilateral: true });
    expect(await patch(ex.id, { unilateral: false })).toMatchObject({ sides: 'together', unilateral: false });
    expect(await patch(ex.id, { unilateral: true })).toMatchObject({ sides: 'one-side', unilateral: true });
    // muscleGroup alone moves to the front of the list.
    expect(await patch(ex.id, { muscleGroup: 'Arms' })).toMatchObject({ muscleGroup: 'Arms', muscleGroups: ['Arms', 'Back'] });
    expect(await patch(ex.id, { place: 'off-tonal', tracking: 'time' })).toMatchObject({ place: 'off-tonal', tracking: 'time' });
  });

  it('a new main group on a full list drops the last group, so the list still passes sync', async () => {
    const twelve = Array.from({ length: 12 }, (_, i) => `Group ${i + 1}`);
    const ex = await create({ name: name('full list'), muscleGroups: twelve });
    ids.push(ex.id);
    expect(await patch(ex.id, { muscleGroup: 'New Main' })).toMatchObject({
      muscleGroup: 'New Main',
      muscleGroups: ['New Main', ...twelve.slice(0, 11)],
    });
    // The same from an older peer over sync (muscleGroup alone).
    await push([{ id: ex.id, name: ex.name, muscleGroup: 'Older Main', updatedAtMs: later(30) }]);
    const pulled = await pull(ex.id);
    expect(pulled?.muscleGroups).toEqual(['Older Main', 'New Main', ...twelve.slice(0, 10)]);
    // What pull returns is accepted by push: a list change rides along with it.
    await push([{ ...pulled, muscleGroups: [...pulled!.muscleGroups!].reverse(), updatedAtMs: later(31) }]);
    expect((await stored(ex.id)).muscleGroup).toBe('Group 10');
  });

  it('REST update: a PATCH leaving a field out never reverts a concurrent PATCH of it', async () => {
    const ex = await create({ name: name('concurrent') });
    ids.push(ex.id);
    const stampOf = async () => (await prisma.exercise.findUniqueOrThrow({ where: { id: ex.id } })).updatedAt.getTime();
    const createdAt = await stampOf();
    // Notes-only PATCHes overlapping one that sets place: each stores place from the row it read.
    const notes = Array.from({ length: 20 }, (_, i) => send('PATCH', `/api/exercises/${ex.id}`, { notes: `cue ${i}` }));
    const placed = send('PATCH', `/api/exercises/${ex.id}`, { place: 'off-tonal' });
    const results = await Promise.all([...notes.slice(0, 10), placed, ...notes.slice(10)]);
    expect(results.map((r) => r.status)).toEqual(Array(21).fill(200));
    expect(await stored(ex.id)).toMatchObject({ place: 'off-tonal' });
    // Still a stamped write (sync picks it up).
    expect(await stampOf()).toBeGreaterThanOrEqual(createdAt);
    await new Promise((r) => setTimeout(r, 5));
    const before = await stampOf();
    await patch(ex.id, { notes: 'last cue' });
    expect(await stampOf()).toBeGreaterThan(before);
  });

  it('REST update of a row without the fields stores only what it changes', async () => {
    // An unset field may have been dropped by an older peer while another engine still holds it: the
    // default must not be stored and sent there with this edit's newer stamp.
    const row = await prisma.exercise.create({ data: { name: name('old row'), muscleGroup: 'Chest', unilateral: true } });
    ids.push(row.id);
    const res = await patch(row.id, { notes: 'cue' });
    expect(res).toMatchObject({ muscleGroups: ['Chest'], place: 'tonal', sides: 'one-side', tracking: 'reps' });
    expect(await stored(row.id)).toMatchObject({ muscleGroups: null, place: null, sides: null, tracking: null });
    expect(await pull(row.id)).toMatchObject({ notes: 'cue', muscleGroups: null, place: null, sides: null, tracking: null });
    // Only-old-field writes keep an unset list and sides unset; the given ones are stored.
    expect(await patch(row.id, { muscleGroup: 'Back', unilateral: false, tracking: 'time' })).toMatchObject({
      muscleGroups: ['Back'],
      sides: 'together',
      tracking: 'time',
    });
    expect(await stored(row.id)).toMatchObject({
      muscleGroup: 'Back',
      muscleGroups: null,
      unilateral: false,
      place: null,
      sides: null,
      tracking: 'time',
    });
  });

  it('GET /api/exercises and /api/state return effective values for rows without them', async () => {
    const row = await prisma.exercise.create({ data: { name: name('read'), muscleGroup: 'Core' } });
    ids.push(row.id);
    const list = (await (await fetch(`${baseUrl}/api/exercises`)).json()) as ApiExercise[];
    expect(list.find((e) => e.id === row.id)).toMatchObject({
      muscleGroups: ['Core'],
      place: 'tonal',
      sides: 'together',
      tracking: 'reps',
    });
    const pushUp = list.find((e) => e.id === CATALOG_EXERCISES.find((c) => c.key === 'push-up')!.id);
    expect(pushUp).toMatchObject({ place: 'off-tonal' });
  });

  it('sync: a create from an older peer leaves the fields unset; pulls send the stored values', async () => {
    const exId = id('old-peer');
    await push([{ id: exId, name: name('old peer'), muscleGroup: 'Back', unilateral: true, updatedAtMs: 10_000 }]);
    expect(await stored(exId)).toMatchObject({ muscleGroups: null, place: null, sides: null, tracking: null, unilateral: true });
    expect(await pull(exId)).toMatchObject({ muscleGroups: null, place: null, sides: null, tracking: null, unilateral: true });
  });

  it('sync: fields travel with a winning write; absent, null or invalid ones keep the stored value', async () => {
    const exId = id('carry');
    const exName = name('carry');
    await push([
      {
        id: exId,
        name: exName,
        muscleGroup: 'Back',
        muscleGroups: ['Back', 'Arms'],
        unilateral: true,
        place: 'off-tonal',
        sides: 'alternating',
        tracking: 'time',
        updatedAtMs: 10_000,
      },
    ]);
    expect(await pull(exId)).toMatchObject({
      muscleGroups: ['Back', 'Arms'],
      place: 'off-tonal',
      sides: 'alternating',
      tracking: 'time',
    });

    // An older peer: none of the fields. Kept; muscleGroup moves to the front, unilateral keeps alternating.
    await push([{ id: exId, name: exName, muscleGroup: 'Arms', unilateral: true, updatedAtMs: later(1) }]);
    expect(await stored(exId)).toMatchObject({
      muscleGroup: 'Arms',
      muscleGroups: '["Arms","Back"]',
      place: 'off-tonal',
      sides: 'alternating',
      tracking: 'time',
    });

    // An older peer turning unilateral off makes it together.
    await push([{ id: exId, name: exName, muscleGroup: 'Arms', unilateral: false, updatedAtMs: later(2) }]);
    expect(await stored(exId)).toMatchObject({ sides: 'together', unilateral: false });

    // Null and invalid values count as absent; the kiosk's JSON text form of muscleGroups is accepted.
    await push([
      {
        id: exId,
        name: exName,
        muscleGroup: 'Arms',
        muscleGroups: '["Core","Arms"]',
        unilateral: false,
        place: null,
        sides: 'both',
        tracking: 7,
        updatedAtMs: later(3),
      },
    ]);
    expect(await stored(exId)).toMatchObject({
      muscleGroup: 'Core',
      muscleGroups: '["Core","Arms"]',
      place: 'off-tonal',
      sides: 'together',
      tracking: 'time',
    });

    // sides sets unilateral.
    await push([{ id: exId, name: exName, muscleGroup: 'Core', unilateral: false, sides: 'one-side', updatedAtMs: later(4) }]);
    expect(await stored(exId)).toMatchObject({ sides: 'one-side', unilateral: true });
  });

  it('sync: a list whose entries are longer than muscleGroup allows is ignored', async () => {
    const exId = id('long');
    const exName = name('long');
    // 61 characters would become muscleGroup, which a push only takes up to 60.
    await push([
      { id: exId, name: exName, muscleGroup: 'Back', muscleGroups: ['x'.repeat(61), 'Back'], updatedAtMs: 10_000 },
    ]);
    expect(await stored(exId)).toMatchObject({ muscleGroup: 'Back', muscleGroups: null });
    const pulled = await pull(exId);
    expect(pulled).toMatchObject({ muscleGroup: 'Back', muscleGroups: null });
    // What a pull returns can be pushed back as is.
    await push([{ ...pulled, updatedAtMs: later(1) }]);
    await push([
      { id: exId, name: exName, muscleGroup: 'Back', muscleGroups: ['y'.repeat(60), 'Back'], updatedAtMs: later(2) },
    ]);
    expect(await stored(exId)).toMatchObject({ muscleGroup: 'y'.repeat(60) });
  });

  it('sync: a losing write changes none of the fields', async () => {
    const exId = id('lose');
    const exName = name('lose');
    await push([{ id: exId, name: exName, muscleGroup: 'Back', place: 'off-tonal', updatedAtMs: later(10) }]);
    await push([{ id: exId, name: exName, muscleGroup: 'Back', place: 'tonal', tracking: 'time', updatedAtMs: 10_000 }]);
    expect(await stored(exId)).toMatchObject({ place: 'off-tonal', tracking: null });
  });
});
