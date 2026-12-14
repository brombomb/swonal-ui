import catalog from '../../catalog/exercises.json';
import { PrismaClient } from '@prisma/client';
import { expect, it } from 'vitest';
import { estimateMuscleReadiness, loadMuscleReadiness, readinessMuscleProfile } from '../src/server/services/muscleReadiness';

it('weights secondary groups, decays by set time, and preserves inferred ownership', () => {
  const hour = 3_600_000;
  const now = 240 * hour;
  const sets = [0, 36, 72, 144, 168, -1].map(age => ({
    timestampMs: now - age * hour,
    muscleGroups: ['Chest', 'Triceps', 'Triceps'],
    inferredLifter: age === 36,
  }));
  expect(estimateMuscleReadiness(sets, now)).toEqual({
    modelVersion: 3,
    muscles: [
      { group: 'Chest', weightedSets: 4, recentWeightedSets: 2, recentExposure: 1.5, lastTrainedMs: now, inferredSets: 1 },
      { group: 'Triceps', weightedSets: 2, recentWeightedSets: 1, recentExposure: 0.75, lastTrainedMs: now, inferredSets: 1 },
    ],
  });
  expect(estimateMuscleReadiness([], now).muscles).toEqual([]);
});

it('loads partner and legacy sets and reflects edits and tombstones', async () => {
  const prisma = new PrismaClient();
  try {
    const owner = await prisma.user.create({ data: { name: 'Readiness owner' } });
    const partner = await prisma.user.create({ data: { name: 'Readiness partner' } });
    const exercise = await prisma.exercise.create({ data: { name: 'Readiness press', muscleGroup: 'Chest' } });
    const now = Date.UTC(2026, 11, 7);
    const session = await prisma.workoutSession.create({
      data: { userId: owner.id, startedAt: new Date(now - 8 * 24 * 3_600_000) },
    });
    const set = {
      sessionId: session.id, exerciseId: exercise.id, weightLb: 50,
      volumeLb: 500, repsCompleted: 10, timestamp: new Date(now),
    };
    const legacy = await prisma.setLog.create({ data: { ...set, setNumber: 1 } });
    await prisma.setLog.create({ data: { ...set, setNumber: 2, userId: partner.id } });
    await prisma.setLog.create({
      data: { ...set, setNumber: 3, userId: owner.id, timestamp: new Date(now - 10 * 24 * 3_600_000) },
    });
    const snapshot = await loadMuscleReadiness(prisma, owner.id, now);
    expect(snapshot.volumeLb).toBe(500);
    expect(snapshot.muscles[0]).toMatchObject({ weightedSets: 1, recentWeightedSets: 1, recentExposure: 1 });
    const read = (id: string) => loadMuscleReadiness(prisma, id, now);
    expect((await read(owner.id)).muscles[0].inferredSets).toBe(1);
    expect((await read(partner.id)).muscles[0].inferredSets).toBe(0);
    await prisma.setLog.update({ where: { id: legacy.id }, data: { repsCompleted: 0 } });
    expect((await read(owner.id)).muscles).toEqual([]);
    await prisma.setLog.update({ where: { id: legacy.id }, data: { repsCompleted: 10 } });
    expect((await read(owner.id)).muscles[0].recentExposure).toBe(1);
    await prisma.workoutSession.update({ where: { id: session.id }, data: { deletedAtMs: now } });
    expect((await read(partner.id)).muscles).toEqual([]);
  } finally {
    await prisma.$disconnect();
  }
});

it('defines nonoverlapping primary and secondary muscles for every catalog exercise', () => {
  expect(catalog.exercises.length).toBeGreaterThan(0);
  for (const { muscleProfile: profile } of catalog.exercises) {
    expect(profile.primary.length).toBeGreaterThan(0);
    const muscles = [...profile.primary, ...profile.secondary];
    expect(new Set(muscles).size).toBe(muscles.length);
  }
  expect(readinessMuscleProfile('bench-press', [])).toEqual({ primary: ['Pecs'], secondary: ['Triceps', 'Front delts'] });
  expect(readinessMuscleProfile('standing-single-leg-hamstring-curl', [])).toEqual({ primary: ['Hamstrings'], secondary: [] });
  expect(readinessMuscleProfile('standing-calf-raise', [])).toEqual({ primary: ['Calves'], secondary: [] });
  expect(readinessMuscleProfile('barbell-hip-thrust', [])).toEqual({ primary: ['Glutes'], secondary: ['Hamstrings'] });
  expect(readinessMuscleProfile(null, ['Chest', 'Arms'])).toEqual({ primary: ['Chest'], secondary: ['Arms'] });
});
