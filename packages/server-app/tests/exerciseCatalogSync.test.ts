import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import {
  CATALOG_EXERCISES,
  LEGACY_SEED,
} from '../src/server/services/exerciseCatalog';
import { serializePositionSet } from '../src/server/utils/armPositions';

type PulledExercise = {
  id: string;
  name: string;
  notes: string | null;
  recommendedRotation: number;
  catalogKey: string | null;
  catalogRev: number | null;
  catalogHash: string | null;
  updatedAtMs: number;
};

// Catalog bookkeeping over sync (kiosk <-> server) and the startup reconcile.
describe('Catalog fields over sync and the startup reconcile', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const stamp = Date.now();
  const ids: string[] = [];
  const names: string[] = [];
  const facePull = CATALOG_EXERCISES.find((e) => e.key === 'face-pull')!;
  const facePullOldMs = Date.now() - 60 * 60_000;
  let beforeStartupMs = 0;

  const id = (label: string) => {
    const v = `catalog-sync-${label}-${stamp}`;
    ids.push(v);
    return v;
  };
  const name = (label: string) => {
    const v = `CatalogSync ${label} ${stamp}`;
    names.push(v);
    return v;
  };
  const push = async (exercises: Record<string, unknown>[]) => {
    const res = await fetch(`${baseUrl}/api/sync/push`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId: 'catalog-sync-test', pushedAtMs: Date.now(), exercises }),
    });
    expect(res.status).toBe(200);
    return (await res.json()) as { acceptedCounts: { exercises: number }; exerciseIdRemap: Record<string, string> };
  };
  const pullAll = async (since = 0) => {
    const res = await fetch(`${baseUrl}/api/sync/pull?since=${since}`);
    expect(res.status).toBe(200);
    return ((await res.json()) as { exercises: PulledExercise[] }).exercises;
  };
  const pull = async (exerciseId: string) => (await pullAll()).find((e) => e.id === exerciseId);
  const later = (minutes: number) => Date.now() + minutes * 60_000;

  beforeAll(async () => {
    // Put Face Pull back to its pre-#25 seed values, so the startup reconcile has to update it.
    const old = LEGACY_SEED.find((l) => l.key === 'face-pull')!.values.find((v) => v.allowedRotations.length === 0)!;
    await prisma.exercise.update({
      where: { id: facePull.id },
      data: {
        recommendedHeight: old.recommendedHeight,
        recommendedRotation: old.recommendedRotation,
        recommendedAngle: old.recommendedAngle,
        allowedHeights: serializePositionSet(old.allowedHeights),
        allowedRotations: serializePositionSet(old.allowedRotations),
        allowedAngles: serializePositionSet(old.allowedAngles),
        catalogHash: null,
        catalogRev: null,
        updatedAt: new Date(facePullOldMs),
      },
    });
    beforeStartupMs = Date.now();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.exercise.deleteMany({ where: { OR: [{ id: { in: ids } }, { name: { in: names } }] } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('startup reconcile: its writes reach a delta pull while updatedAt stays old + 1 ms', async () => {
    const delta = await pullAll(beforeStartupMs);
    const row = delta.find((e) => e.id === facePull.id);
    expect(row).toMatchObject({
      catalogKey: 'face-pull',
      catalogRev: facePull.rev,
      recommendedRotation: facePull.recommendedRotation,
      updatedAtMs: facePullOldMs + 1,
    });
    expect(row).not.toHaveProperty('catalogAppliedAt');
    // A built-in the reconcile did not touch stays out of the delta.
    expect(delta.some((e) => e.id === CATALOG_EXERCISES[0].id)).toBe(false);
  });

  it('a kiosk edit made while the server was down still wins over the restart reconcile', async () => {
    const pulled = await pull(facePull.id);
    const editedAtMs = facePullOldMs + 30 * 60_000; // after the old row, before this restart
    const res = await push([{ ...pulled, notes: 'Edited on the kiosk while the server was off', updatedAtMs: editedAtMs }]);
    expect(res.acceptedCounts.exercises).toBe(1);
    expect(await pull(facePull.id)).toMatchObject({ notes: 'Edited on the kiosk while the server was off' });
    await prisma.exercise.update({ where: { id: facePull.id }, data: { notes: facePull.notes } });
  });

  it('carries catalogKey, catalogRev and catalogHash; absent fields keep the stored value', async () => {
    const exId = id('fields');
    const exName = name('fields');
    const h1 = 'a'.repeat(64);
    const h2 = 'b'.repeat(64);
    const key = `test-key-${stamp}`;
    await push([{ id: exId, name: exName, muscleGroup: 'Legs', catalogKey: key, catalogRev: 3, catalogHash: h1, updatedAtMs: 10_000 }]);
    expect(await pull(exId)).toMatchObject({ catalogKey: key, catalogRev: 3, catalogHash: h1 });

    // An older peer sends none of them: all kept.
    await push([{ id: exId, name: exName, muscleGroup: 'Legs', notes: 'old peer', updatedAtMs: later(1) }]);
    expect(await pull(exId)).toMatchObject({ notes: 'old peer', catalogKey: key, catalogRev: 3, catalogHash: h1 });

    // catalogRev and catalogHash travel with a winning write.
    await push([{ id: exId, name: exName, muscleGroup: 'Legs', catalogKey: key, catalogRev: 4, catalogHash: h2, updatedAtMs: later(2) }]);
    expect(await pull(exId)).toMatchObject({ catalogRev: 4, catalogHash: h2 });

    // A winning write without a rev or hash (e.g. a kiosk row the catalog never wrote) keeps both.
    await push([
      { id: exId, name: exName, muscleGroup: 'Legs', notes: 'no hash', catalogKey: key, catalogRev: null, catalogHash: null, updatedAtMs: later(2.5) },
    ]);
    expect(await pull(exId)).toMatchObject({ notes: 'no hash', catalogRev: 4, catalogHash: h2 });

    // catalogKey is never replaced; a different key's rev/hash are ignored too.
    await push([
      { id: exId, name: exName, muscleGroup: 'Legs', catalogKey: 'someone-else', catalogRev: 9, catalogHash: h1, updatedAtMs: later(3) },
    ]);
    expect(await pull(exId)).toMatchObject({ catalogKey: key, catalogRev: 4, catalogHash: h2 });
  });

  it('ignores malformed catalog fields instead of failing the push', async () => {
    const exId = id('bad');
    await push([
      { id: exId, name: name('bad'), muscleGroup: 'Back', catalogKey: '', catalogRev: 0, catalogHash: 'nope', updatedAtMs: 10_000 },
    ]);
    expect(await pull(exId)).toMatchObject({ catalogKey: null, catalogRev: null, catalogHash: null });
  });

  it('does not copy catalog fields onto a row matched by name', async () => {
    const mineName = name('mine');
    const mine = await prisma.exercise.create({ data: { name: mineName, muscleGroup: 'Legs' } });
    ids.push(mine.id);
    const kioskId = id('kiosk-copy');
    const res = await push([
      {
        id: kioskId,
        name: mineName,
        muscleGroup: 'Legs',
        notes: 'kiosk content',
        catalogKey: `new-move-${stamp}`,
        catalogRev: 1,
        catalogHash: 'c'.repeat(64),
        updatedAtMs: later(1),
      },
    ]);
    expect(res.exerciseIdRemap[kioskId]).toBe(mine.id);
    expect(await prisma.exercise.findUniqueOrThrow({ where: { id: mine.id } })).toMatchObject({
      notes: 'kiosk content',
      catalogKey: null,
      catalogRev: null,
      catalogHash: null,
    });
  });

  it('merges a pushed built-in into the row holding its catalog key under another id', async () => {
    // E.g. the server's Bench Press has a generated id (or was renamed); the kiosk's has another id.
    const key = `dup-key-${stamp}`;
    const serverRow = await prisma.exercise.create({
      data: { name: name('renamed built-in'), muscleGroup: 'Chest', catalogKey: key, catalogRev: 1 },
    });
    ids.push(serverRow.id);
    const kioskId = id('kiosk-builtin');
    const res = await push([
      { id: kioskId, name: name('kiosk original name'), muscleGroup: 'Chest', catalogKey: key, catalogRev: 1, updatedAtMs: 1 },
    ]);
    expect(res.exerciseIdRemap[kioskId]).toBe(serverRow.id);
    expect(await prisma.exercise.findUnique({ where: { id: kioskId } })).toBeNull();
    expect(await prisma.exercise.count({ where: { catalogKey: key } })).toBe(1);
    // Older content (epoch + 1 ms) does not overwrite the owner's rename.
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: serverRow.id } })).name).toBe(serverRow.name);
  });

  it('a winning push into the row already holding its key brings its rev and hash with the content', async () => {
    // First pairing: this server is on rev 2 of a move, the kiosk (another id) still on rev 1, and the
    // kiosk's write wins. The row then holds rev-1 content, so it must say rev 1 and carry the rev-1
    // hash; otherwise the next start reads it as a user edit and never applies rev 2 again.
    const h1 = 'd'.repeat(64);
    const h2 = 'e'.repeat(64);
    for (const via of ['name', 'key'] as const) {
      const key = `paired-${via}-${stamp}`;
      const serverRow = await prisma.exercise.create({
        data: { name: name(`paired ${via}`), muscleGroup: 'Chest', notes: 'rev 2', catalogKey: key, catalogRev: 2, catalogHash: h2 },
      });
      ids.push(serverRow.id);
      const kioskId = id(`paired-${via}`);
      const res = await push([
        {
          id: kioskId,
          name: via === 'name' ? serverRow.name : name(`paired ${via} kiosk`),
          muscleGroup: 'Chest',
          notes: 'rev 1',
          catalogKey: key,
          catalogRev: 1,
          catalogHash: h1,
          updatedAtMs: later(1),
        },
      ]);
      expect(res.exerciseIdRemap[kioskId], via).toBe(serverRow.id);
      expect(await prisma.exercise.findUniqueOrThrow({ where: { id: serverRow.id } }), via).toMatchObject({
        notes: 'rev 1',
        catalogKey: key,
        catalogRev: 1,
        catalogHash: h1,
      });
    }
  });

});
