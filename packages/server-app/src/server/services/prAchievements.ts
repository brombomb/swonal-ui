import { estimateOneRepMaxLb } from '../utils/units';

export type PrAchievementType = 'one_rep_max' | 'max_weight' | 'max_reps' | 'set_volume';

export interface PrAchievement {
  type: PrAchievementType;
  /** Canonical value in lb (for 1RM, max weight, set volume) or reps (for max_reps). */
  value: number;
  /** Prior best in canonical units, or null when this is the first recorded set for the exercise. */
  previousBest: number | null;
  /** Positive improvement over previousBest, or null for a first-time record. */
  delta: number | null;
  unit: 'lb' | 'reps';
  firstTime: boolean;
}

export interface PriorSetSample {
  weightLb: number;
  repsCompleted: number;
  volumeLb?: number | null;
}

export interface StoredRecordFallback {
  maxWeightLb: number;
  oneRepMaxEst: number;
}

export interface EvaluatePrInput {
  weightLb: number;
  repsCompleted: number;
  volumeLb?: number;
  bodyweight?: boolean;
  priorSets: readonly PriorSetSample[];
  storedFallback?: StoredRecordFallback | null;
}

const EPS = 0.05;

function round1(value: number): number {
  return Math.round(value * 10) / 10;
}

/**
 * Evaluates a logged set against prior live sets (plus optional stored PR fallback when sets were
 * seeded/synced without history) and returns every PR category beaten in priority order:
 * 1RM -> Max Weight -> Rep PR -> Set Volume.
 */
export function evaluatePrAchievements(input: EvaluatePrInput): PrAchievement[] {
  const { weightLb, repsCompleted, priorSets, storedFallback } = input;
  if (!Number.isFinite(repsCompleted) || repsCompleted < 1) return [];

  const safeWeight = Number.isFinite(weightLb) && weightLb > 0 ? weightLb : 0;
  const isBodyweight = input.bodyweight === true || safeWeight <= 0;

  if (isBodyweight) {
    let bestReps = 0;
    let hasPrior = false;
    for (const s of priorSets) {
      if (s.repsCompleted >= 1) {
        hasPrior = true;
        if (s.repsCompleted > bestReps) bestReps = s.repsCompleted;
      }
    }
    if (!hasPrior) {
      return [
        {
          type: 'max_reps',
          value: repsCompleted,
          previousBest: null,
          delta: null,
          unit: 'reps',
          firstTime: true,
        },
      ];
    }
    if (repsCompleted > bestReps) {
      return [
        {
          type: 'max_reps',
          value: repsCompleted,
          previousBest: bestReps,
          delta: repsCompleted - bestReps,
          unit: 'reps',
          firstTime: false,
        },
      ];
    }
    return [];
  }

  const oneRepMaxEst = estimateOneRepMaxLb(safeWeight, repsCompleted);
  const setVolume =
    input.volumeLb != null && Number.isFinite(input.volumeLb) && input.volumeLb > 0
      ? round1(input.volumeLb)
      : round1(safeWeight * repsCompleted);

  let hasPriorSets = false;
  let best1Rm = 0;
  let bestWeight = 0;
  let bestReps = 0;
  let bestRepsWeightLb = 0;
  let bestVolume = 0;

  for (const s of priorSets) {
    if (s.repsCompleted < 1 || s.weightLb <= 0) continue;
    hasPriorSets = true;
    const s1Rm = estimateOneRepMaxLb(s.weightLb, s.repsCompleted);
    const sVol =
      s.volumeLb != null && Number.isFinite(s.volumeLb) && s.volumeLb > 0
        ? s.volumeLb
        : s.weightLb * s.repsCompleted;
    if (s1Rm > best1Rm) best1Rm = s1Rm;
    if (s.weightLb > bestWeight) bestWeight = s.weightLb;
    if (
      s.repsCompleted > bestReps ||
      (s.repsCompleted === bestReps && s.weightLb > bestRepsWeightLb)
    ) {
      bestReps = s.repsCompleted;
      bestRepsWeightLb = s.weightLb;
    }
    if (sVol > bestVolume) bestVolume = sVol;
  }

  // Fallback to stored PersonalRecord only when there are no prior counted sets (e.g. seeded or
  // synced PR without full set history), matching liveRecords() in historyEdits.ts.
  const hasStoredFallback =
    !hasPriorSets &&
    storedFallback != null &&
    (storedFallback.maxWeightLb > 0 || storedFallback.oneRepMaxEst > 0);

  if (!hasPriorSets && !hasStoredFallback) {
    return [
      {
        type: repsCompleted > 1 ? 'one_rep_max' : 'max_weight',
        value: round1(repsCompleted > 1 ? oneRepMaxEst : safeWeight),
        previousBest: null,
        delta: null,
        unit: 'lb',
        firstTime: true,
      },
    ];
  }

  if (hasStoredFallback && storedFallback) {
    best1Rm = Math.max(best1Rm, storedFallback.oneRepMaxEst);
    bestWeight = Math.max(bestWeight, storedFallback.maxWeightLb);
  }

  const out: PrAchievement[] = [];

  if (oneRepMaxEst > best1Rm + EPS) {
    out.push({
      type: 'one_rep_max',
      value: round1(oneRepMaxEst),
      previousBest: round1(best1Rm),
      delta: round1(oneRepMaxEst - best1Rm),
      unit: 'lb',
      firstTime: false,
    });
  }

  if (safeWeight > bestWeight + EPS) {
    out.push({
      type: 'max_weight',
      value: round1(safeWeight),
      previousBest: round1(bestWeight),
      delta: round1(safeWeight - bestWeight),
      unit: 'lb',
      firstTime: false,
    });
  }

  if (hasPriorSets && repsCompleted > bestReps && safeWeight >= bestRepsWeightLb - EPS) {
    out.push({
      type: 'max_reps',
      value: repsCompleted,
      previousBest: bestReps,
      delta: repsCompleted - bestReps,
      unit: 'reps',
      firstTime: false,
    });
  }

  if (hasPriorSets && setVolume > bestVolume + EPS) {
    out.push({
      type: 'set_volume',
      value: round1(setVolume),
      previousBest: round1(bestVolume),
      delta: round1(setVolume - bestVolume),
      unit: 'lb',
      firstTime: false,
    });
  }

  return out;
}
