import { z } from 'zod';
import { prisma } from '../db';
import { effectiveSides, isBarMove } from '../utils/exerciseFields';
import { PER_ARM_READ_NOTE } from '../mcp/resistanceModes';
import {
  loggedSetCount,
  setOfRows,
} from '../setPlan';
export { setOfRows };
import { clampAssistedReps } from '../setVolume';
import { estimateOneRepMaxLb, formatWeight, WeightUnit } from '../utils/units';
import { parseSetTiming } from '../setTiming';
import { lagsOf, parseSetReps, REP_CSV_HEADER, repCsvLines, summarizeReps } from '../setReps';
import { parseSetTrace } from '../setTrace';
import { parseCheckIn } from '../checkIn';
import { exercisesWithChangedSets, LIVE_SESSION, LIVE_SET } from './historyEdits';
import {
  computeOverloadSuggestion,
  OVERLOAD_RECENT_SET_COUNT,
  OVERLOAD_RULE_TEXT,
} from './overloadSuggestion';

/**
 * Recent workouts for AI coaching agents (MCP tool get_workout_history): what was lifted, which
 * personal records each workout set, the app's next-weight hint, and how hard it looks from the data.
 *
 * Nothing here asks the lifter. Effort is inferred from logged reps and weights against the routine's
 * plan. Where the plan comes from, in order of trust:
 *  1. The set's own plan fields (SetLog.targetReps / targetWeightLb / stepIndex). They don't exist on
 *     main yet (feat/setlog-plan-fields adds them); they are read by name when present, so that branch
 *     slots in without changes here.
 *  2. The session's routine (WorkoutSession.templateId), flattened like the kiosk and web do
 *     (supersets and circuits interleave by round) and matched to the sets by exercise and set number.
 *     The routine may have been edited or deleted since; the output says so.
 *  3. Nothing (Free Lift): no targets, only what was lifted.
 *
 * Extension points, both null/absent today:
 *  - SetLog.userId (the lifter on each set, a proposed upstream change): when present, sets logged by
 *    a partner in this lifter's session are left out.
 *  - estimateRepsInReserve(): a per-set reps-in-reserve estimate (e.g. from rep speed, if the V1
 *    measures it). When it returns a number, the set gets `rir` and the last-set signal uses it.
 */

export const WORKOUT_HISTORY_DEFAULT_LIMIT = 5;
export const WORKOUT_HISTORY_MAX_LIMIT = 20;

const SINCE_DATE_FORMS =
  'sinceDate must be a calendar date like 2026-12-01 (read as UTC) or a date-time with Z or an offset, ' +
  'like 2026-12-01T06:00:00Z or 2026-12-01T06:00:00-05:00';

const SINCE_DATE_RE =
  /^(\d{4})-(\d{2})-(\d{2})(?:T(\d{2}):(\d{2})(?::(\d{2})(?:\.(\d{1,9}))?)?(Z|([+-])(\d{2}):(\d{2})))?$/i;

/**
 * `sinceDate` as an instant, or null if it isn't one of the accepted forms: a real calendar date
 * (YYYY-MM-DD, read as UTC midnight), or a date-time that ends in Z or an explicit offset. Date.parse
 * alone would roll 2026-02-30 over to March 2 and read an offset-less time in the server's own zone.
 */
export function parseSinceDate(value: string): Date | null {
  const m = SINCE_DATE_RE.exec(value.trim());
  if (!m) return null;
  const [, y, mo, d, h, mi, sec, frac, zone, sign, oh, om] = m;
  const year = Number(y);
  const month = Number(mo);
  const day = Number(d);
  const calendar = new Date(Date.UTC(year, month - 1, day));
  if (calendar.getUTCFullYear() !== year || calendar.getUTCMonth() !== month - 1 || calendar.getUTCDate() !== day) {
    return null;
  }
  if (h === undefined) return calendar;
  if (!zone) return null;
  const hour = Number(h);
  const minute = Number(mi);
  const second = sec === undefined ? 0 : Number(sec);
  if (hour > 23 || minute > 59 || second > 59) return null;
  let offsetMin = 0;
  if (sign) {
    const offH = Number(oh);
    const offM = Number(om);
    if (offH > 23 || offM > 59) return null;
    offsetMin = (sign === '-' ? -1 : 1) * (offH * 60 + offM);
  }
  const ms = frac ? Number(frac.slice(0, 3).padEnd(3, '0')) : 0;
  return new Date(Date.UTC(year, month - 1, day, hour, minute, second, ms) - offsetMin * 60_000);
}

export const WorkoutHistoryArgsSchema = z.object({
  userId: z.string().uuid(),
  limit: z.number().int().min(1).max(WORKOUT_HISTORY_MAX_LIMIT).default(WORKOUT_HISTORY_DEFAULT_LIMIT),
  unit: z.enum(['LB', 'KG']).optional(),
  sinceDate: z
    .string()
    .refine((s) => parseSinceDate(s) !== null, SINCE_DATE_FORMS)
    .optional(),
  repData: z
    .enum(['latest', 'all', 'none'])
    .default('latest')
    .describe('Which workouts carry repCsv, the rep-by-rep table (about 1 KB a set): the newest one, all or none.'),
});

export const WORKOUT_HISTORY_TOOL_DESCRIPTION =
  "A lifter's recent workouts, newest first (default 5, max 20), for planning the next one. Each has the " +
  'routine name, start/finish, duration, volume, every set (weight, reps, lighter reps as assistedReps, mode, ' +
  'target reps/weight from the routine), new personal records set in that workout (old vs new), the app\'s ' +
  'simple next-weight rule per exercise, extra reps on the last set (the lifter does extra reps when a weight ' +
  'is too easy), and a plain-English effortSummary. When measured or told, sets also carry lift (speed, range and ' +
  'left/right balance over the set) and rpe (how hard it felt), and a workout checkIn (sleep, soreness, back) and ' +
  'repCsv, a CSV with one line per rep: use it to tell a bad rep in mid-set from fatigue at the end. Only workouts with at least one logged set are listed. Weights are in `unit` (the lifter\'s by default). ' +
  PER_ARM_READ_NOTE;

const NOTES = {
  effort:
    'effortSummary is inferred from reps and weights vs the routine plan. rpe is the lifter\'s own rating, asked once ' +
    'after the last set of an exercise: 6 easy, 7 moderate, 8 hard, 9 very hard, 10 all out. No rpe = not asked or skipped.',
  checkIn:
    'checkIn is what the lifter tapped before a routine: sleep (bad, ok, good), soreness (none, some, very), back ' +
    '(loose, a bit tight, tight). Missing = not asked or skipped.',
  lift:
    'lift on a set is measured from the cables, unsmoothed. Speeds are the average of a rep\'s way up in cm/s, ranges ' +
    'cable travel in cm (of the arm that lifted, or both averaged); compare them within an exercise, not between ' +
    'exercises. speedLossPct = the last rep against the fastest. balance, only when both arms lift together: how much ' +
    'less the shorter side moved, on average and at worst. lag, for the same lifts: how far one arm was ahead of the other ' +
    'at the same moment (gap, cm) and how much later it set off, reached the top and came down (delays, seconds, good to ' +
    'about 0.1; in repCsv + = the right arm later). Arms can travel equally far and still lag. No lag = not recorded, ' +
    'as in sets from an older kiosk app. repCsv holds every rep measured: side 1 or 2 as in sides (empty = no side), start_s is from the start ' +
    'of the set, lower_s the way down (before the lift in a move that starts at the top, else after it), empty = not ' +
    'seen. Speed or range falling rep by rep to the end = fatigue; a dip that recovers = that rep went wrong. A rep ' +
    'added by hand has no line.',
  extraReps:
    'A routine set logs the counted reps, including reps past the target. Extra reps on the last set of an ' +
    'exercise are the lifter\'s "this was too easy" signal; short reps mean it was too hard (or the set was cut).',
  records:
    'A new record = a set (1+ reps) that beat every earlier set of that exercise by estimated 1RM ' +
    '(Epley: weight x (1 + reps/30)) and/or by weight; ties don\'t count. "before" includes a stored record ' +
    'older than the workout (e.g. seeded) unless the lifter deleted or edited a set of that exercise. firstTime = first logged ' +
    'sets of that exercise, not compared with anything. Workouts and sets deleted in History are left out everywhere.',
  nextWeight: `appRule is the app's simple rule (same as the kiosk "+5 lb ready" hint and GET /api/overload), as of right after that workout: ${OVERLOAD_RULE_TEXT} It is a hint, not a coaching verdict. current=false means the exercise was done again later, so the hint has moved on.`,
  targets:
    'targetReps/targetWeight come from the routine. planSource says how sure that is: set (stored with the set), ' +
    'routine (unchanged since), routine-edited-later or routine-deleted (its last version, may differ), ' +
    'routine-unreadable (the stored routine is not valid or too large to expand), none (Free Lift).',
  timing:
    'medianSecondsBetweenSetLogs is the time from one logged set to the next, so it includes the set itself ' +
    'and any setup, not just rest. plannedRestSeconds is the routine\'s rest. ' +
    'timing on a set is what the machine measured, in seconds: workSec (weight on to off, without pausedSec, the weight ' +
    'off mid-set), repsSec (first counted rep to last), breakSec (weight off after the set before to weight on), ' +
    'plannedBreakSec and breakKind (setup = equipment change before a new group, else rest). ' +
    'No timing = not measured.',
  repsInReserve:
    'rir (reps in reserve) is reserved for a future per-set estimate (e.g. from rep speed); absent until one exists.',
  sides:
    'sides appears on alternating and one-side exercises (absent = together). Alternating reps are the total for ' +
    'both sides, in one set. A routine runs each set of a one-side move as two steps, Side 1 then Side 2: side ' +
    '(1 or 2) marks them, each side is its own entry in sets with the same set number, and targetReps is per side. Counts of sets (setsDone, setsPlanned, repsVsTarget) count the two as one set, which hits its target only if both sides did. ' +
    'A one-side set without side was logged one step per set (perSide: false, Free Lift without the side tag, ' +
    'or before sides were recorded), so it is one side; a move programmed as two items (one per side, the old ' +
    'way) shows as one exercise with each set number twice. Such a set logged with about twice its target (1.8x ' +
    'or more) likely covers both sides in one step: it carries likelyBothSides: true, its lastSetSignal.reading ' +
    'says so, and it is left out of the too-easy signals (extraReps, repsVsTarget.over and the effortSummary\'s ' +
    'extra-rep notes). Don\'t read it as too easy. A set with side is one side by definition and is never flagged.',
  weights: PER_ARM_READ_NOTE,
  lighterReps:
    'reps are full-weight reps. assistedReps (only when above 0; counted within the set\'s 500-rep cap, as volume ' +
    'counts them) are more reps in that set that Spotter or Burnout lightened; records, extra reps and reps vs ' +
    'target count full-weight reps only, and zeroRepSets does not count a set with only lighter reps.',
};

type PlanSource = 'set' | 'routine' | 'routine-edited-later' | 'routine-deleted' | 'routine-unreadable' | 'none';

export interface PlanStep {
  stepIndex: number;
  blockIndex: number;
  blockType: string;
  exerciseId: string;
  setNumber: number;
  totalSetsInItem: number;
  /** 1 or 2 for the two steps of a one-side move's set (see [flattenPlanSteps]); null otherwise. */
  side: 1 | 2 | null;
  targetReps: number | null;
  /** null for a step whose weight is chosen automatically (an `autoWeight` item). */
  targetWeightLb: number | null;
  restSeconds: number | null;
}

interface RawItem {
  exerciseId?: unknown;
  sets?: unknown;
  setTargets?: unknown;
  targetReps?: unknown;
  targetWeightLb?: unknown;
  autoWeight?: unknown;
  perSide?: unknown;
  targetSeconds?: unknown;
  sourceSet?: unknown;
  programLoadPct?: unknown;
}
interface RawBlock {
  blockType?: unknown;
  restSeconds?: unknown;
  setupSeconds?: unknown;
  items?: unknown;
}

const num = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);

/**
 * Most steps a routine may expand to here. Routines the apps build stay far below it (the MCP tools
 * allow 20 sets per item); a stored routine whose set counts add up to more is reported as
 * unreadable instead of being expanded, so one bad `sets` value can't stall the server.
 */
export const MAX_PLAN_STEPS = 1000;

const setsOf = (item: RawItem) => Math.max(0, Math.floor(num(item.sets) ?? 0));

/**
 * The rest after the first side of a one-side move's set: a short switch, never longer than the
 * block's own rest (0 = no timer). Same value in the kiosk (Units.SWITCH_SIDES_REST_SECONDS) and the
 * web (useSwonalState); packages/catalog/fixtures/per-side-steps.json checks all three.
 */
export const SWITCH_SIDES_REST_SECONDS = 10;

/** Whether an exercise is done one side at a time (effective `sides` == one-side). */
export type IsOneSide = (exerciseId: string) => boolean;

interface PrescriptionFields {
  sourceSet?: unknown;
  programLoadPct?: unknown;
  setTargets?: unknown;
  targetSeconds?: unknown;
}

/**
 * Whether an item is a program's prescription (its source set, load %, per-set targets or seconds say so; only
 * a program writes those). A program writes each side of a one-side move as its own set
 * (docs/PROGRAM_UPLOAD.md), so its sets run as written and never split by themselves.
 */
export function isProgramPrescription(item: PrescriptionFields): boolean {
  return [item.sourceSet, item.programLoadPct, item.setTargets, item.targetSeconds].some((v) => v != null);
}

/**
 * Whether an item's sets run as two steps, one per side: the item's own `perSide` when it is a
 * boolean, else whether its exercise is a one-side move (and the item not a program's: [isProgramPrescription]).
 */
export function itemIsPerSide(
  item: { exerciseId?: unknown; perSide?: unknown } & PrescriptionFields,
  isOneSide: IsOneSide
): boolean {
  if (typeof item.perSide === 'boolean') return item.perSide;
  return typeof item.exerciseId === 'string' && isOneSide(item.exerciseId) && !isProgramPrescription(item);
}

/** An [IsOneSide] lookup over exercise rows (stored `sides`, else `unilateral`). */
export function oneSideLookup(
  rows: ReadonlyArray<{ id: string; sides: string | null; unilateral: boolean }>
): IsOneSide {
  const ids = new Set(rows.filter((r) => effectiveSides(r) === 'one-side').map((r) => r.id));
  return (exerciseId) => ids.has(exerciseId);
}
const itemsOf = (rawBlock: RawBlock): RawItem[] =>
  Array.isArray(rawBlock?.items) ? (rawBlock.items as RawItem[]) : [];

/**
 * A routine's steps in the order the kiosk and web run them (Units.flattenTemplateBlocks /
 * useSwonalState.flattenTemplateBlocks): straight sets item by item, supersets and circuits by round.
 * Each set of a per-side item ([itemIsPerSide]) is two steps back to back, side 1 then side 2, with
 * the same target; side 1's rest is the switch ([SWITCH_SIDES_REST_SECONDS]), side 2's the block's.
 * Throws a RangeError, before expanding anything, if the plan has more than [MAX_PLAN_STEPS] steps.
 */
export function flattenPlanSteps(blocks: unknown, isOneSide: IsOneSide = () => false): PlanStep[] {
  if (!Array.isArray(blocks)) return [];
  let total = 0;
  for (const rawBlock of blocks as RawBlock[]) {
    for (const item of itemsOf(rawBlock)) {
      total += setsOf(item) * (itemIsPerSide(item, isOneSide) ? 2 : 1);
      if (total > MAX_PLAN_STEPS) throw new RangeError(`Routine has more than ${MAX_PLAN_STEPS} sets`);
    }
  }
  const steps: PlanStep[] = [];
  blocks.forEach((rawBlock: RawBlock, blockIndex) => {
    const items = itemsOf(rawBlock);
    if (items.length === 0) return;
    // A block's setup time takes the place of the rest after the block before
    const setup = Math.min(600, Math.max(0, num(rawBlock.setupSeconds) ?? 0));
    const start = steps.length;
    const blockType = typeof rawBlock.blockType === 'string' ? rawBlock.blockType : 'STRAIGHT_SET';
    const blockRest = num(rawBlock.restSeconds);
    const step = (item: RawItem, sets: number, setNumber: number, side: 1 | 2 | null): PlanStep => {
      // A program's own target for this set, when it has one for each set (as the kiosk runs it).
      const target = Array.isArray(item.setTargets) && item.setTargets.length === sets
        ? item.setTargets[setNumber - 1] : undefined;
      const restSeconds = num(target?.restSeconds) ?? blockRest;
      return {
        stepIndex: steps.length,
        blockIndex,
        blockType,
        exerciseId: String(item.exerciseId),
        setNumber,
        totalSetsInItem: sets,
        side,
        // A set by time alone counts as one rep, as the kiosk logs it.
        targetReps: num(target?.reps) ?? (num(target?.seconds) ? 1 : num(item.targetReps)),
        targetWeightLb: item.autoWeight === true ? null : num(item.targetWeightLb),
        restSeconds: side === 1 && restSeconds !== null ? Math.min(restSeconds, SWITCH_SIDES_REST_SECONDS) : restSeconds,
      };
    };
    // Items with no sets add no steps; leaving them out keeps the work within the set count
    // (rounds x items stays small even if a stored block lists thousands of empty items).
    const counted = items
      .map((item) => ({ item, sets: setsOf(item), perSide: itemIsPerSide(item, isOneSide) }))
      .filter((c) => c.sets > 0);
    const pushSet = (c: (typeof counted)[number], setNumber: number) => {
      if (c.perSide) {
        steps.push(step(c.item, c.sets, setNumber, 1));
        steps.push(step(c.item, c.sets, setNumber, 2));
      } else {
        steps.push(step(c.item, c.sets, setNumber, null));
      }
    };
    if (blockType === 'SUPERSET' || blockType === 'CIRCUIT') {
      const rounds = counted.reduce((most, c) => Math.max(most, c.sets), 0);
      for (let round = 1; round <= rounds; round += 1) {
        for (const c of counted) if (round <= c.sets) pushSet(c, round);
      }
    } else {
      for (const c of counted) for (let s = 1; s <= c.sets; s += 1) pushSet(c, s);
    }
    if (setup > 0 && start > 0 && steps.length > start) steps[start - 1].restSeconds = setup;
  });
  return steps;
}

export interface MatchableSet {
  id: string;
  exerciseId: string;
  setNumber: number;
  /** From SetLog.stepIndex when that column exists. */
  stepIndex?: number | null;
  /** From SetLog.side: 1 or 2 for a side of a one-side move's set. */
  side?: number | null;
}

/** A set's side and a step's side agree: equal, or either one has none. */
const sidesAgree = (setSide: number | null | undefined, stepSide: number | null) =>
  setSide == null || stepSide === null || setSide === stepSide;

/**
 * Pair each logged set (in the order lifted) with the routine step it was most likely logged for.
 * A set's own stepIndex wins when it fits (same exercise, and side when both have one). Otherwise:
 * an unused step with the same exercise and set number (never the other side's, the set's own side first),
 * preferring the first one after the previous match (so a move that appears in two blocks pairs in
 * order). Sets with no such step (extra sets, a swapped exercise) stay unpaired.
 */
export function matchSetsToPlan(sets: readonly MatchableSet[], steps: readonly PlanStep[]): Map<string, PlanStep> {
  const used = new Set<number>();
  const result = new Map<string, PlanStep>();
  let cursor = -1;
  for (const set of sets) {
    let chosen: PlanStep | undefined;
    const own = set.stepIndex;
    if (
      typeof own === 'number' &&
      steps[own] &&
      !used.has(own) &&
      steps[own].exerciseId === set.exerciseId &&
      sidesAgree(set.side, steps[own].side)
    ) {
      chosen = steps[own];
    } else {
      const sameSet = steps.filter(
        (s) =>
          !used.has(s.stepIndex) &&
          s.exerciseId === set.exerciseId &&
          s.setNumber === set.setNumber &&
          sidesAgree(set.side, s.side)
      );
      const sameSide = set.side == null ? [] : sameSet.filter((s) => s.side === set.side);
      const candidates = sameSide.length > 0 ? sameSide : sameSet;
      chosen = candidates.find((s) => s.stepIndex > cursor) ?? candidates[0];
    }
    if (chosen) {
      used.add(chosen.stepIndex);
      result.set(set.id, chosen);
      cursor = chosen.stepIndex;
    }
  }
  return result;
}

/**
 * Extension point for a per-set reps-in-reserve estimate (e.g. from how rep speed drops across the
 * set). Nothing measures it yet, so it returns null and no set carries `rir`.
 */
export function estimateRepsInReserve(_set: { id: string; repsCompleted: number; weightLb: number }): number | null {
  return null;
}

/**
 * A set's targets: the set's own plan fields when it has them (SetLog.targetReps / targetWeightLb,
 * from feat/setlog-plan-fields; read by name so this works with or without those columns), else the
 * matched routine step's.
 */
export function targetsForSet(
  row: object,
  step: PlanStep | undefined
): { targetReps: number | null; targetWeightLb: number | null; fromSet: boolean } {
  const ownReps = optionalNumber(row, 'targetReps');
  const ownWeight = optionalNumber(row, 'targetWeightLb');
  if (ownReps !== null || ownWeight !== null) {
    return { targetReps: ownReps, targetWeightLb: ownWeight, fromSet: true };
  }
  return { targetReps: step?.targetReps ?? null, targetWeightLb: step?.targetWeightLb ?? null, fromSet: false };
}

type SetRow = {
  id: string;
  sessionId: string;
  exerciseId: string;
  setNumber: number;
  mode: string;
  modifierPct: number;
  weightLb: number;
  repsCompleted: number;
  rpe: number | null;
  timestamp: Date;
};

/** A nullable number column that may not exist in this schema yet (read by name). */
function optionalNumber(row: object, key: string): number | null {
  return num((row as Record<string, unknown>)[key]);
}

/** False for a set that SetLog.userId (when that column exists) gives to another lifter. */
function isLifters(row: object, userId: string): boolean {
  const owner = (row as Record<string, unknown>).userId;
  return typeof owner !== 'string' || owner === userId;
}

const byTime = (a: SetRow, b: SetRow) =>
  a.timestamp.getTime() - b.timestamp.getTime() || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);

const round1 = (n: number) => Math.round(n * 10) / 10;
const median = (xs: number[]): number | null => {
  if (xs.length === 0) return null;
  const s = [...xs].sort((a, b) => a - b);
  const m = Math.floor(s.length / 2);
  return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2;
};
const plural = (n: number, word: string) => `${n} ${word}${n === 1 ? '' : 's'}`;

function weightText(lb: number, unit: WeightUnit): string {
  return `${formatWeight(lb, unit)} ${unit.toLowerCase()}`;
}

function bumpText(lb: number, unit: WeightUnit): string {
  if (lb === 0) return 'none';
  return unit === 'KG' ? `+${formatWeight(lb, 'KG')} kg (${lb} lb)` : `+${lb} lb`;
}

/** At or above this share of a one-side target, a set likely covers both sides in one step. */
const BOTH_SIDES_RATIO = 1.8;

/**
 * A one-side set logged without a side (one step per set: perSide: false, Free Lift without the side tag,
 * or an older client) is ONE side, so a set logged at about twice its target most likely covers both
 * sides in one step (the count reaches the target halfway). Such a set is not a "too easy" signal.
 * A set with a [side] (1 or 2) is one side of a per-side step by definition: never flagged.
 */
export function likelyBothSides(
  sides: string | undefined,
  reps: number,
  targetReps: number | null,
  side: number | null = null
): boolean {
  if (side === 1 || side === 2) return false;
  return sides === 'one-side' && targetReps !== null && targetReps >= 1 && reps >= targetReps * BOTH_SIDES_RATIO;
}

const BOTH_SIDES_READING = 'likely both sides in one step (about twice the one-side target), not too easy';

function extraRepsReading(extra: number): string {
  if (extra >= 2) return 'likely too easy';
  if (extra === 1) return 'a bit easy';
  if (extra === 0) return 'on target';
  return extra === -1 ? 'just short, about right or a bit hard' : 'too hard (or the set was cut short)';
}

interface Best {
  maxWeightLb: number;
  e1rmLb: number;
}

function bestOf(sets: readonly SetRow[]): Best | null {
  let maxWeightLb = 0;
  let e1rmLb = 0;
  let counted = 0;
  for (const s of sets) {
    if (s.repsCompleted < 1) continue;
    counted += 1;
    maxWeightLb = Math.max(maxWeightLb, s.weightLb);
    e1rmLb = Math.max(e1rmLb, estimateOneRepMaxLb(s.weightLb, s.repsCompleted));
  }
  return counted ? { maxWeightLb, e1rmLb } : null;
}

/** The exercise ids a stored routine's items name (none if it isn't readable). */
function referencedExerciseIds(blocksJson: string): string[] {
  try {
    const blocks: unknown = JSON.parse(blocksJson);
    if (!Array.isArray(blocks)) return [];
    return (blocks as RawBlock[]).flatMap((b) =>
      itemsOf(b)
        .map((i) => i?.exerciseId)
        .filter((id): id is string => typeof id === 'string')
    );
  } catch {
    return [];
  }
}

/**
 * The plan a session's sets were logged against. Per-side steps (one step per side of a one-side
 * move's set) exist since sets record a `side`; a session from before that, or logged by an older
 * kiosk or web client, numbered its steps without them. So: any set with a side -> the per-side
 * plan. Otherwise the plan whose steps the sets' stored stepIndex fit better: same exercise and set
 * number, and a step without a side (these sets have none; a current client records the side of
 * every per-side step). The per-side plan on a tie (also when no set has a stepIndex). Throws like
 * [flattenPlanSteps].
 */
export function planStepsForSession(
  blocks: unknown,
  isOneSide: IsOneSide,
  sets: ReadonlyArray<object & { exerciseId: string; setNumber: number }>
): PlanStep[] {
  const perSide = flattenPlanSteps(blocks, isOneSide);
  if (sets.some((s) => optionalNumber(s, 'side') !== null)) return perSide;
  const legacy = flattenPlanSteps(blocks);
  if (legacy.length === perSide.length) return perSide;
  const fits = (steps: PlanStep[]) =>
    sets.filter((s) => {
      const idx = optionalNumber(s, 'stepIndex');
      const step = idx === null ? undefined : steps[idx];
      return (
        step !== undefined && step.exerciseId === s.exerciseId && step.setNumber === s.setNumber && step.side === null
      );
    }).length;
  return fits(legacy) > fits(perSide) ? legacy : perSide;
}

export async function getWorkoutHistory(params: {
  userId: string;
  limit?: number;
  unit?: WeightUnit;
  sinceDate?: string;
  repData?: 'latest' | 'all' | 'none';
}) {
  const user = await prisma.user.findFirst({ where: { id: params.userId, deletedAt: null } });
  if (!user) throw new Error(`User not found: ${params.userId}`);
  const unit: WeightUnit = params.unit ?? (user.weightUnit === 'KG' ? 'KG' : 'LB');
  const limit = Math.min(WORKOUT_HISTORY_MAX_LIMIT, Math.max(1, params.limit ?? WORKOUT_HISTORY_DEFAULT_LIMIT));
  // Only an absent sinceDate means "no filter": an empty or blank string is invalid, as in the schema.
  const since = params.sinceDate !== undefined ? parseSinceDate(params.sinceDate) : null;
  if (params.sinceDate !== undefined && !since) throw new Error(`Invalid sinceDate "${params.sinceDate}": ${SINCE_DATE_FORMS}`);

  // Workouts and sets deleted in a kiosk's History stay stored for sync; they never count here. A
  // workout is listed only with a live set of this lifter's (a set without a lifter is the owner's,
  // as in isLifters): a partner's sets alone would leave it with none to show.
  const sessions = await prisma.workoutSession.findMany({
    where: {
      userId: user.id,
      ...LIVE_SESSION,
      setLogs: { some: { deletedAtMs: null, OR: [{ userId: user.id }, { userId: null }] } },
      ...(since ? { startedAt: { gte: since } } : {}),
    },
    orderBy: { startedAt: 'desc' },
    take: limit,
    include: {
      template: true,
      setLogs: {
        where: { deletedAtMs: null },
        include: { exercise: { select: { name: true, accessory: true, sides: true, unilateral: true, place: true } } },
      },
    },
  });

  const exerciseIds = Array.from(new Set(sessions.flatMap((s) => s.setLogs.map((l) => l.exerciseId))));
  // Which routine exercises are one-side moves, for the per-side steps of the routines' plans.
  const planExerciseIds = new Set<string>();
  for (const s of sessions) {
    if (!s.template) continue;
    for (const id of referencedExerciseIds(s.template.blocksJson)) planExerciseIds.add(id);
  }
  const isOneSide = oneSideLookup(
    planExerciseIds.size
      ? await prisma.exercise.findMany({
          where: { id: { in: Array.from(planExerciseIds) } },
          select: { id: true, sides: true, unilateral: true },
        })
      : []
  );
  // Every earlier live set of these exercises: records need "best before", the next-weight rule the latest sets.
  const history = exerciseIds.length
    ? (
        await prisma.setLog.findMany({
          where: { exerciseId: { in: exerciseIds }, ...LIVE_SET, session: { userId: user.id, ...LIVE_SESSION } },
        })
      ).filter((r) => isLifters(r, user.id))
    : [];
  const traces = new Map(
    (await prisma.setTrace.findMany({ where: { setLog: { sessionId: { in: sessions.map((s) => s.id) } } } })).map((t) => [t.setLogId, t.json])
  );
  const historyByExercise = new Map<string, SetRow[]>();
  for (const row of history.sort(byTime)) {
    const list = historyByExercise.get(row.exerciseId) ?? [];
    list.push(row);
    historyByExercise.set(row.exerciseId, list);
  }
  // The stored record only goes up (sync keeps the higher of two), so one a deleted or edited set
  // may have raised can't stand for "best before": it is left out for an exercise with such a set.
  const changed = await exercisesWithChangedSets(prisma, user.id, exerciseIds);
  const storedRecords = new Map(
    (
      await prisma.personalRecord.findMany({
        where: { userId: user.id, exerciseId: { in: exerciseIds.filter((id) => !changed.has(id)) } },
      })
    ).map((pr) => [pr.exerciseId, pr])
  );

  const w = (lb: number) => formatWeight(lb, unit);
  const e = (lb: number) => formatWeight(lb, unit, true);

  const out = sessions.map((session, newest) => {
    const sets = session.setLogs.filter((l) => isLifters(l, user.id)).sort(byTime);
    const setIds = new Set(sets.map((s) => s.id));
    // The owner's own, never a partner's
    const checkIn = parseCheckIn(session.checkInJson);
    const nameOf = new Map(session.setLogs.map((l) => [l.exerciseId, l.exercise.name]));
    const sidesOf = new Map(session.setLogs.map((l) => [l.exerciseId, effectiveSides(l.exercise)]));
    const barMoves = new Set(session.setLogs.filter((l) => isBarMove(l.exercise)).map((l) => l.exerciseId));

    // ---- Plan ----
    let routinePlanSource: PlanSource = 'none';
    let steps: PlanStep[] = [];
    const template = session.template;
    if (session.templateId && template) {
      try {
        steps = planStepsForSession(JSON.parse(template.blocksJson), isOneSide, sets);
        routinePlanSource = template.deletedAt
          ? 'routine-deleted'
          : template.updatedAt.getTime() > session.startedAt.getTime()
            ? 'routine-edited-later'
            : 'routine';
      } catch {
        routinePlanSource = 'routine-unreadable';
      }
    }
    const matches = matchSetsToPlan(
      sets.map((s) => ({ ...s, stepIndex: optionalNumber(s, 'stepIndex'), side: optionalNumber(s, 'side') })),
      steps
    );
    const planSources = new Set<PlanSource>();
    const setOf = setOfRows(
      sets.map((s) => ({ ...s, side: optionalNumber(s, 'side'), blockIndex: optionalNumber(s, 'blockIndex') }))
    );
    /** How many sets have one of [entries]: a set with both of its sides among them is one. */
    const setsIn = (entries: ReadonlyArray<{ row: { id: string } }>): number =>
      new Set(entries.map((p) => setOf.get(p.row.id))).size;

    // ---- Per set ----
    type SetOut = {
      set: number;
      side?: number;
      weight: number;
      reps: number;
      assistedReps?: number;
      mode: string;
      modifierPct?: number;
      targetReps?: number;
      targetWeight?: number;
      planned?: false;
      rpe?: number;
      rir?: number;
      likelyBothSides?: true;
      timing?: Record<string, unknown>;
      lift?: Record<string, unknown>;
    };
    const csv: string[] = [];
    const withCsv = params.repData === 'all' || (params.repData !== 'none' && newest === 0);
    const perSet = sets.map((s) => {
      const step = matches.get(s.id);
      const { targetReps, targetWeightLb, fromSet } = targetsForSet(s, step);
      if (fromSet) planSources.add('set');
      else if (step) planSources.add(routinePlanSource);
      const rir = estimateRepsInReserve(s);
      const o: SetOut = { set: s.setNumber, weight: w(s.weightLb), reps: s.repsCompleted, mode: s.mode };
      // The lighter reps the 500-rep cap leaves after the full reps, as volume and exports count them.
      const assistedReps = clampAssistedReps(s.assistedReps, s.repsCompleted);
      if (assistedReps) o.assistedReps = assistedReps;
      const side = optionalNumber(s, 'side');
      if (side === 1 || side === 2) o.side = side;
      if (s.modifierPct) o.modifierPct = s.modifierPct;
      if (targetReps !== null) o.targetReps = targetReps;
      if (targetWeightLb !== null) o.targetWeight = w(targetWeightLb);
      if (!fromSet && !step && steps.length > 0) o.planned = false;
      if (s.rpe !== null) o.rpe = s.rpe;
      if (rir !== null) o.rir = rir;
      const bothSides = likelyBothSides(sidesOf.get(s.exerciseId), s.repsCompleted, targetReps, side);
      if (bothSides) o.likelyBothSides = true;
      const timing = parseSetTiming(s.timingJson);
      if (timing) o.timing = Object.fromEntries(Object.entries(timing).filter(([, v]) => v != null));
      const reps = parseSetReps(s.repsJson);
      if (reps) {
        const together = barMoves.has(s.exerciseId) || (sidesOf.get(s.exerciseId) ?? 'together') === 'together';
        const lags = lagsOf(reps, together ? parseSetTrace(traces.get(s.id)) : null);
        o.lift = summarizeReps(reps, together, lags);
        if (withCsv) csv.push(...repCsvLines(s.exercise.name, s.setNumber, s.side === 1 || s.side === 2 ? s.side : null, reps, w, lags));
      }
      return { row: s, step, targetReps, targetWeightLb, bothSides, out: o };
    });
    const planSource: PlanSource | 'mixed' =
      planSources.size === 0
        ? steps.length > 0 || routinePlanSource === 'routine-unreadable'
          ? routinePlanSource
          : 'none'
        : planSources.size === 1
          ? Array.from(planSources)[0]
          : 'mixed';

    // ---- Per exercise ----
    const exerciseOrder: string[] = [];
    for (const s of sets) if (!exerciseOrder.includes(s.exerciseId)) exerciseOrder.push(s.exerciseId);

    const newRecords: string[] = [];
    const lastSetNotes: string[] = [];
    const weightDrops: string[] = [];

    const exercises = exerciseOrder.map((exerciseId) => {
      const mine = perSet.filter((p) => p.row.exerciseId === exerciseId);
      const rows = mine.map((p) => p.row);
      const name = nameOf.get(exerciseId) ?? exerciseId;
      const all = historyByExercise.get(exerciseId) ?? [];
      const firstTs = rows[0].timestamp.getTime();
      const last = rows[rows.length - 1];

      // Records: best of this workout vs every earlier set (and a stored record older than it).
      const earlier = all.filter((r) => !setIds.has(r.id) && r.timestamp.getTime() < firstTs);
      let before = bestOf(earlier);
      const stored = storedRecords.get(exerciseId);
      if (stored && stored.updatedAt.getTime() < firstTs) {
        before = {
          maxWeightLb: Math.max(before?.maxWeightLb ?? 0, stored.maxWeightLb),
          e1rmLb: Math.max(before?.e1rmLb ?? 0, stored.oneRepMaxEst),
        };
      }
      const now = bestOf(rows);
      let record: Record<string, unknown> | undefined;
      if (now) {
        if (!before) {
          record = { newPr: false, firstTime: true, e1rm: { now: e(now.e1rmLb) }, maxWeight: { now: w(now.maxWeightLb) } };
        } else {
          const beat: string[] = [];
          if (now.e1rmLb > before.e1rmLb) beat.push('e1rm');
          if (now.maxWeightLb > before.maxWeightLb) beat.push('maxWeight');
          record = {
            newPr: beat.length > 0,
            ...(beat.length ? { beat } : {}),
            e1rm: { before: e(before.e1rmLb), now: e(now.e1rmLb) },
            maxWeight: { before: w(before.maxWeightLb), now: w(now.maxWeightLb) },
          };
          if (beat.includes('e1rm')) {
            newRecords.push(`${name}: est. 1RM ${weightText(before.e1rmLb, unit)} → ${weightText(now.e1rmLb, unit)}`);
          } else if (beat.includes('maxWeight')) {
            newRecords.push(`${name}: top weight ${weightText(before.maxWeightLb, unit)} → ${weightText(now.maxWeightLb, unit)}`);
          }
        }
      }

      // The app's next-weight rule, as of right after this workout (parity with GET /api/overload).
      const lastIdx = all.findIndex((r) => r.id === last.id);
      const upTo = lastIdx >= 0 ? all.slice(0, lastIdx + 1) : rows;
      const recent = upTo.slice(-OVERLOAD_RECENT_SET_COUNT).reverse();
      const rule = computeOverloadSuggestion(recent, stored ?? null);

      // Extra reps on the last set: the lifter's own "too easy" signal.
      const lastPlan = mine[mine.length - 1];
      let lastSetSignal: Record<string, unknown> | null = null;
      if (lastPlan.targetReps !== null) {
        const extra = last.repsCompleted - lastPlan.targetReps;
        const reading = lastPlan.bothSides ? BOTH_SIDES_READING : extraRepsReading(extra);
        lastSetSignal = {
          reps: last.repsCompleted,
          targetReps: lastPlan.targetReps,
          extraReps: extra,
          reading,
          ...(lastPlan.bothSides ? { likelyBothSides: true } : {}),
          ...(lastPlan.out.rir !== undefined ? { rir: lastPlan.out.rir } : {}),
        };
        if (extra > 0 && !lastPlan.bothSides) {
          lastSetNotes.push(
            `${name} last set ${last.repsCompleted}/${lastPlan.targetReps}: ${plural(extra, 'extra rep')}, ${reading}`
          );
        }
      }
      const over = mine.filter((p) => !p.bothSides && p.targetReps !== null && p.row.repsCompleted > p.targetReps);

      for (let i = 1; i < rows.length; i += 1) {
        if (rows[i].weightLb < rows[i - 1].weightLb - 0.25 && rows[i].repsCompleted > 0) {
          weightDrops.push(`${name} ${weightText(rows[i - 1].weightLb, unit)} → ${weightText(rows[i].weightLb, unit)}`);
          break;
        }
      }

      const plannedForExercise = loggedSetCount(steps.filter((s) => s.exerciseId === exerciseId));
      const sides = sidesOf.get(exerciseId);
      return {
        name,
        exerciseId,
        ...(sides && sides !== 'together' ? { sides } : {}),
        // Per-arm weights, shown by the apps as twice them (the bar total): PER_ARM_READ_NOTE.
        ...(barMoves.has(exerciseId) ? { barMove: true } : {}),
        setsDone: loggedSetCount(rows),
        ...(plannedForExercise ? { setsPlanned: plannedForExercise } : {}),
        sets: mine.map((p) => p.out),
        ...(over.length
          ? { extraReps: { sets: setsIn(over), total: over.reduce((a, p) => a + p.row.repsCompleted - (p.targetReps ?? 0), 0) } }
          : {}),
        lastSetSignal,
        record,
        nextWeight: {
          appRule: {
            ready: rule.ready,
            weight: w(rule.recommendedWeightLb),
            change: bumpText(rule.recommendedBumpLb, unit),
            basedOn: rule.lastWeightLb !== null ? `${weightText(rule.lastWeightLb, unit)} x ${rule.lastReps}` : null,
          },
          current: lastIdx < 0 || lastIdx === all.length - 1,
        },
      };
    });

    // ---- Effort ----
    const compared = perSet.filter((p) => p.targetReps !== null);
    const short = compared.filter((p) => p.row.repsCompleted < (p.targetReps as number));
    // A one-side set hits its target only if both of its sides did.
    const hitSets = setsIn(compared) - setsIn(short);
    const bothSidesSets = compared.filter((p) => p.bothSides);
    const overSets = compared.filter((p) => !p.bothSides && p.row.repsCompleted > (p.targetReps as number));
    const weighed = perSet.filter((p) => p.targetWeightLb !== null);
    const lighter = weighed.filter((p) => p.row.weightLb < (p.targetWeightLb as number) - 0.25);
    const heavier = weighed.filter((p) => p.row.weightLb > (p.targetWeightLb as number) + 0.25);
    const unplanned = setsIn(perSet.filter((p) => p.out.planned === false));
    const zeroRep = sets.filter((s) => s.repsCompleted + (clampAssistedReps(s.assistedReps, s.repsCompleted) ?? 0) < 1).length;
    const rpes = sets.map((s) => s.rpe).filter((r): r is number => r !== null);

    const lastSetTs = sets[sets.length - 1].timestamp.getTime();
    const endMs = session.completedAt ? session.completedAt.getTime() : lastSetTs;
    const durationMin = Math.max(0, Math.round((endMs - session.startedAt.getTime()) / 60000));
    const gaps: number[] = [];
    for (let i = 1; i < sets.length; i += 1) {
      gaps.push((sets[i].timestamp.getTime() - sets[i - 1].timestamp.getTime()) / 1000);
    }
    const gapMedian = median(gaps);
    const plannedRest = median(
      perSet.map((p) => p.step?.restSeconds).filter((r): r is number => typeof r === 'number')
    );

    const shortText = short
      .slice(0, 3)
      .map((p) => `${nameOf.get(p.row.exerciseId)} set ${p.row.setNumber}: ${p.row.repsCompleted}/${p.targetReps}`);

    const parts: string[] = [];
    if (compared.length > 0) {
      parts.push(`hit target reps on ${hitSets}/${setsIn(compared)} sets`);
      if (short.length) {
        const missed = short.reduce((a, p) => a + (p.targetReps as number) - p.row.repsCompleted, 0);
        parts.push(
          `${plural(setsIn(short), 'set')} fell short by ${plural(missed, 'rep')} in total (${shortText.join('; ')}${short.length > 3 ? '; …' : ''})`
        );
      }
      if (overSets.length) {
        const extra = overSets.reduce((a, p) => a + p.row.repsCompleted - (p.targetReps as number), 0);
        parts.push(`${plural(setsIn(overSets), 'set')} went past target (+${plural(extra, 'rep')})`);
      }
      if (bothSidesSets.length) {
        const which = bothSidesSets
          .slice(0, 3)
          .map((p) => `${nameOf.get(p.row.exerciseId)} set ${p.row.setNumber}: ${p.row.repsCompleted}/${p.targetReps}`);
        parts.push(
          `${plural(bothSidesSets.length, 'one-side set')} logged at about twice target, likely both sides in one step, not too easy (${which.join('; ')}${bothSidesSets.length > 3 ? '; …' : ''})`
        );
      }
      if (lastSetNotes.length) parts.push(lastSetNotes.join('; '));
    } else {
      parts.push(planSource === 'none' ? 'no routine targets (Free Lift)' : 'no targets matched these sets');
    }
    if (steps.length > 0 && planSource !== 'set') {
      const done = setsIn(perSet.filter((p) => p.out.planned !== false));
      parts.push(`${done}/${loggedSetCount(steps)} planned sets done${unplanned ? `, ${unplanned} unplanned` : ''}`);
    }
    if (weighed.length > 0) {
      parts.push(
        lighter.length || heavier.length
          ? [
              lighter.length ? `${plural(setsIn(lighter), 'set')} lighter than planned` : '',
              heavier.length ? `${plural(setsIn(heavier), 'set')} heavier than planned` : '',
            ]
              .filter(Boolean)
              .join(', ')
          : 'weights as planned'
      );
    }
    if (weightDrops.length) parts.push(`weight lowered mid-exercise: ${weightDrops.join('; ')}`);
    if (zeroRep) parts.push(`${plural(zeroRep, 'set')} logged with 0 reps`);
    if (planSource === 'routine-edited-later' || planSource === 'routine-deleted' || planSource === 'mixed') {
      parts.push('targets are uncertain (routine changed or deleted after this workout)');
    }
    parts.push(`${durationMin} min`);
    parts.push(
      rpes.length
        ? `RPE ${round1(rpes.reduce((a, b) => a + b, 0) / rpes.length)} average on ${plural(rpes.length, 'set')}`
        : 'no RPE recorded'
    );
    const summary = parts.join('; ');

    return {
      id: session.id,
      routine: template ? { id: template.id, name: template.name, ...(template.deletedAt ? { deleted: true } : {}) } : null,
      startedAt: session.startedAt.toISOString(),
      finishedAt: session.completedAt?.toISOString() ?? null,
      durationMin,
      durationBasis: session.completedAt ? 'start to finish' : 'start to last set (not marked finished)',
      totalVolume: formatWeight(session.totalVolume, unit, true),
      effortSummary: summary.charAt(0).toUpperCase() + summary.slice(1) + '.',
      newRecords,
      effort: {
        planSource,
        // As its exercises count them: a lone side of one move and one of another are two sets
        setsDone: setsIn(perSet),
        setsPlanned: loggedSetCount(steps) || null,
        unplannedSets: unplanned,
        repsVsTarget: compared.length
          ? {
              compared: setsIn(compared),
              hit: hitSets,
              short: setsIn(short),
              over: setsIn(overSets),
              ...(bothSidesSets.length ? { likelyBothSides: bothSidesSets.length } : {}),
            }
          : null,
        weightVsPlan: weighed.length
          ? { compared: setsIn(weighed), lighter: setsIn(lighter), heavier: setsIn(heavier) }
          : null,
        zeroRepSets: zeroRep,
        medianSecondsBetweenSetLogs: gapMedian === null ? null : Math.round(gapMedian),
        plannedRestSeconds: plannedRest,
        rpe: rpes.length ? { sets: rpes.length, average: round1(rpes.reduce((a, b) => a + b, 0) / rpes.length) } : null,
        lifterRating: null,
      },
      ...(checkIn ? { checkIn } : {}),
      exercises,
      ...(csv.length ? { repCsv: [REP_CSV_HEADER, ...csv].join('\n') } : {}),
    };
  });

  return {
    user: { id: user.id, name: user.name },
    unit,
    sessions: out,
    notes: NOTES,
  };
}
