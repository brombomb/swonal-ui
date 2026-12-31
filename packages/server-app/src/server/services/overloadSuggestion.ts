import { setOfRows } from '../setPlan';
import { MAX_WEIGHT_LB, MIN_WEIGHT_LB } from '../utils/units';

/**
 * The app's simple "+5 lb" progressive-overload hint, shared by GET /api/overload/:userId/:exerciseId
 * and the MCP workout history. It looks only at the lifter's most recent sets of one exercise.
 */

/**
 * How many recent rows GET /api/overload reads (newest first). The rule itself uses the first two sets; pairing a
 * set's two sides needs the latest workout's rows from its start.
 */
export const OVERLOAD_RECENT_SET_COUNT = 64;
export const OVERLOAD_BUMP_LB = 5;

export const OVERLOAD_RULE_TEXT =
  '+5 lb when the last 2 sets of the exercise were 8+ reps each at the same or a higher weight, ' +
  'or the last set was 10+ reps (never above 200 lb). Otherwise stay at the last weight. The two sides of a ' +
  'one-side set count as one set, at its weaker side.';

export interface OverloadSetInput {
  weightLb: number;
  repsCompleted: number;
  /** 1 or 2 for one side of a one-side move's set. */
  side?: number | null;
  setNumber?: number;
  /** The routine's block the set was a step of; null in Free Lift. */
  blockIndex?: number | null;
  sessionId?: string;
}

/**
 * The sets with the two sides of each one-side set as one, where its later side was: the fewer reps and the lower
 * weight of the two (a set is only as strong as its weaker side). `finished`: the latest set has no side, or both
 * of its sides. Either side may be lifted first. Same as the kiosk's PerSide.mergeSides / latestSetFinished.
 */
function mergeSides(newestFirst: readonly OverloadSetInput[]): { sets: OverloadSetInput[]; finished: boolean } {
  // setOfRows pairs rows of one exercise: here all are, so the workout stands in for it
  const rows = newestFirst.map((s, i) => ({
    id: String(i),
    exerciseId: String(s.sessionId),
    setNumber: s.setNumber ?? 0,
    side: s.side,
    blockIndex: s.blockIndex,
  }));
  const setOf = setOfRows(rows.reverse());
  const sets = new Map<string, OverloadSetInput>();
  const rowsOf = new Map<string, number>();
  newestFirst.forEach((set, i) => {
    const key = setOf.get(String(i))!;
    const later = sets.get(key);
    rowsOf.set(key, (rowsOf.get(key) ?? 0) + 1);
    sets.set(
      key,
      later
        ? {
            weightLb: Math.min(later.weightLb, set.weightLb),
            repsCompleted: Math.min(later.repsCompleted, set.repsCompleted),
          }
        : set
    );
  });
  const latest = newestFirst[0];
  const finished = (latest?.side !== 1 && latest?.side !== 2) || rowsOf.get(setOf.get('0')!) === 2;
  return { sets: [...sets.values()], finished };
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
  // A side whose other side is still to come gives the last weight, but no bump yet.
  const { sets: recentSets, finished } = mergeSides(recentSetsNewestFirst);
  const latest = recentSets[0];
  const twoStrongSets =
    recentSets.length >= 2 &&
    recentSets[0].repsCompleted >= 8 &&
    recentSets[1].repsCompleted >= 8 &&
    recentSets[0].weightLb >= recentSets[1].weightLb;
  const highRepLatest = Boolean(latest && latest.repsCompleted >= 10);
  const ready = Boolean(latest && finished && (twoStrongSets || highRepLatest) && latest.weightLb < MAX_WEIGHT_LB);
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
