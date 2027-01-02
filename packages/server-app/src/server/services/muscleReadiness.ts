import type { PrismaClient } from '@prisma/client';
import { CATALOG_EXERCISES } from './exerciseCatalog.js';
import { cleanMuscleGroups, effectiveMuscleGroups, effectiveTracking } from '../utils/exerciseFields.js';
import { clampAssistedReps } from '../setVolume.js';

const MODEL_VERSION = 3;
const WEEK_MS = 7 * 24 * 60 * 60 * 1000;
const DECAY_MS = 72 * 60 * 60 * 1000;

export interface MuscleProfile { primary: string[]; secondary: string[] }
const profiles = new Map(CATALOG_EXERCISES.map(exercise => [exercise.key, exercise.muscleProfile]));

export function catalogMuscleProfile(catalogKey: string | null | undefined): MuscleProfile | null {
  if (!catalogKey) return null;
  return profiles.get(catalogKey) ?? null;
}

export function readinessMuscleProfile(catalogKey: string | null, groups: string[]): MuscleProfile {
  return (catalogKey ? profiles.get(catalogKey) : undefined)
    ?? { primary: groups.slice(0, 1), secondary: groups.slice(1) };
}

interface TrainingSet {
  timestampMs: number;
  muscleGroups: string[];
  primaryCount?: number;
  inferredLifter: boolean;
}

interface Muscle {
  group: string;
  weightedSets: number;
  recentWeightedSets: number;
  recentExposure: number;
  lastTrainedMs: number;
  inferredSets: number;
}

export function estimateMuscleReadiness(sets: TrainingSet[], nowMs: number) {
  const muscles = new Map<string, Muscle>();
  for (const set of [...sets].sort((a, b) => a.timestampMs - b.timestampMs)) {
    const age = nowMs - set.timestampMs;
    if (age < 0 || age >= WEEK_MS) continue;
    const remaining = Math.max(0, 1 - age / DECAY_MS);
    cleanMuscleGroups(set.muscleGroups).forEach((group, index) => {
      const weight = index < (set.primaryCount ?? 1) ? 1 : 0.5;
      const previous = muscles.get(group);
      muscles.set(group, {
        group,
        weightedSets: (previous?.weightedSets ?? 0) + weight,
        recentWeightedSets: (previous?.recentWeightedSets ?? 0) + (age < DECAY_MS ? weight : 0),
        recentExposure: (previous?.recentExposure ?? 0) + weight * remaining,
        lastTrainedMs: set.timestampMs,
        inferredSets: (previous?.inferredSets ?? 0) + Number(set.inferredLifter),
      });
    });
  }
  return {
    modelVersion: MODEL_VERSION,
    muscles: [...muscles.values()].sort((a, b) => a.group < b.group ? -1 : Number(a.group > b.group)),
  };
}

export async function loadMuscleReadiness(prisma: PrismaClient, userId: string, nowMs: number) {
  const sets = await prisma.setLog.findMany({
    where: {
      timestamp: { gt: new Date(nowMs - WEEK_MS), lte: new Date(nowMs) },
      deletedAtMs: null,
      session: { deletedAtMs: null },
      OR: [{ userId }, { userId: null, session: { userId } }],
    },
    select: {
      timestamp: true,
      userId: true,
      repsCompleted: true,
      assistedReps: true,
      volumeLb: true,
      exercise: { select: { muscleGroup: true, muscleGroups: true, tracking: true, catalogKey: true } },
    },
  });
  // A set counts with a full-weight or lighter (Spotter, Burnout) rep, or as a timed set.
  const reps = (set: (typeof sets)[number]) => set.repsCompleted + (clampAssistedReps(set.assistedReps, set.repsCompleted) ?? 0);
  const completed = sets.filter(set => reps(set) > 0 || effectiveTracking(set.exercise) === 'time');
  const estimate = estimateMuscleReadiness(completed.map(set => {
    const profile = readinessMuscleProfile(set.exercise.catalogKey, effectiveMuscleGroups(set.exercise));
    return {
      timestampMs: set.timestamp.getTime(),
      muscleGroups: [...profile.primary, ...profile.secondary],
      primaryCount: profile.primary.length,
      inferredLifter: set.userId === null,
    };
  }), nowMs);
  return { ...estimate, volumeLb: completed.reduce((sum, set) => sum + set.volumeLb, 0) };
}
