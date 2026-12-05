import { MAX_WEIGHT_LB, MIN_WEIGHT_LB } from '../utils/units';

/**
 * The app's simple "+5 lb" progressive-overload hint, shared by GET /api/overload/:userId/:exerciseId
 * and the MCP workout history. It looks only at the lifter's most recent sets of one exercise.
 */

/** How many recent sets GET /api/overload reads (newest first). The rule itself uses the first two. */
export const OVERLOAD_RECENT_SET_COUNT = 4;
export const OVERLOAD_BUMP_LB = 5;

export const OVERLOAD_RULE_TEXT =
  '+5 lb when the last 2 sets of the exercise were 8+ reps each at the same or a higher weight, ' +
  'or the last set was 10+ reps (never above 200 lb). Otherwise stay at the last weight.';

export interface OverloadSetInput {
  weightLb: number;
  repsCompleted: number;
}

export interface OverloadSuggestion {
  ready: boolean;
  recommendedBumpLb: number;
  recommendedWeightLb: number;
  lastWeightLb: number | null;
  lastReps: number | null;
  reason: string;
}

/**
 * @param recentSetsNewestFirst the lifter's latest sets of the exercise, newest first.
 * @param pr the stored personal record, used only when there are no sets.
 */
export function computeOverloadSuggestion(
  recentSetsNewestFirst: readonly OverloadSetInput[],
  pr: { maxWeightLb: number } | null
): OverloadSuggestion {
  const recentSets = recentSetsNewestFirst;
  const latest = recentSets[0];
  const twoStrongSets =
    recentSets.length >= 2 &&
    recentSets[0].repsCompleted >= 8 &&
    recentSets[1].repsCompleted >= 8 &&
    recentSets[0].weightLb >= recentSets[1].weightLb;
  const highRepLatest = Boolean(latest && latest.repsCompleted >= 10);
  const ready = Boolean(latest && (twoStrongSets || highRepLatest) && latest.weightLb < MAX_WEIGHT_LB);
  const recommendedWeightLb = latest
    ? Math.min(MAX_WEIGHT_LB, latest.weightLb + (ready ? OVERLOAD_BUMP_LB : 0))
    : pr
      ? Math.min(MAX_WEIGHT_LB, Math.max(MIN_WEIGHT_LB, Math.round((pr.maxWeightLb * 0.85) / 5) * 5))
      : 45;

  return {
    ready,
    recommendedBumpLb: ready ? OVERLOAD_BUMP_LB : 0,
    recommendedWeightLb,
    lastWeightLb: latest?.weightLb ?? null,
    lastReps: latest?.repsCompleted ?? null,
    reason: ready
      ? 'Strong rep consistency detected — ready for +5 lb progressive overload'
      : 'Log 8+ reps across 2 sets (or 10+ reps) to unlock +5 lb overload suggestion',
  };
}
