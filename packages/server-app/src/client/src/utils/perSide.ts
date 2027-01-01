import type { Exercise, RoutineStep } from '../types';
import { isTimedOnly } from './setPlan';
import { programSideTag, sidesRepsSuffix, type Sides } from './sidesLabel';

/**
 * Per-side steps: each set of a one-side move runs as two steps, Side 1 then Side 2, with the same
 * target. Same rules as the kiosk (Units.flattenTemplateBlocks) and the server
 * (workoutHistory.flattenPlanSteps); packages/catalog/fixtures/per-side-steps.json checks all three.
 */

/** The rest after side 1: a short switch, never longer than the block's rest (0 = none). */
export const SWITCH_SIDES_REST_SECONDS = 10;

export type IsOneSide = (exerciseId: string) => boolean;

type SidesFields = Pick<Exercise, 'sides' | 'unilateral'>;

/** The exercise's sides: the stored value, else one-side if unilateral, else together. */
export function effectiveSides(ex: SidesFields): 'together' | 'alternating' | 'one-side' {
  return ex.sides === 'together' || ex.sides === 'alternating' || ex.sides === 'one-side'
    ? ex.sides
    : ex.unilateral
      ? 'one-side'
      : 'together';
}

export function isOneSideMove(ex: SidesFields | null | undefined): boolean {
  return !!ex && effectiveSides(ex) === 'one-side';
}

/** An [IsOneSide] lookup over the exercise library; an exercise not in it is not one-side. */
export function oneSideLookup(exercises: ReadonlyArray<Exercise>): IsOneSide {
  const ids = new Set(exercises.filter(isOneSideMove).map((e) => e.id));
  return (exerciseId) => ids.has(exerciseId);
}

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
 * Whether an item's sets run per side: its own perSide when set, else whether the move is one-side (and not a
 * program's: [isProgramPrescription]).
 */
export function itemIsPerSide(
  item: { exerciseId: string; perSide?: boolean | null } & PrescriptionFields,
  isOneSide: IsOneSide
): boolean {
  return typeof item.perSide === 'boolean' ? item.perSide : isOneSide(item.exerciseId) && !isProgramPrescription(item);
}

/**
 * Whether the routine builder offers the per-side pick for an item: on one-side moves, and on any item already set
 * to per side (so it can be turned off again). Same as the kiosk's PerSide.offersPick.
 */
export function offersSidesPick(item: { perSide?: boolean | null }, ex: SidesFields | null | undefined): boolean {
  return isOneSideMove(ex) || item.perSide === true;
}

/**
 * The perSide value to store when the builder's toggle is set to [bothSides]: null when that is what [item] does
 * anyway (so it keeps following the exercise; a program's prescription runs one side), else the explicit choice.
 */
export function perSideToStore(
  bothSides: boolean,
  ex: SidesFields | null | undefined,
  item: PrescriptionFields = {}
): boolean | null {
  const byDefault = isOneSideMove(ex) && !isProgramPrescription(item);
  return bothSides === byDefault ? null : bothSides;
}

/**
 * The routine set line: "Set 1 of 2 • Side 1 of 2 • Target 10 reps" on a per-side step (its target is
 * per side already). Any other step gets the sides wording of [sides] (utils/sidesLabel): "Target 12
 * reps (6 per side)" for an alternating move, "Target 10 reps · one side" for a one-side move run one
 * step per set (`perSide: false`). Same as the kiosk's SidesLabel.setLine.
 */
export function routineSetLine(
  step: Pick<RoutineStep, 'setNumber' | 'totalSetsInItem' | 'targetReps' | 'side' | 'targetSeconds' | 'programSide'>,
  sides: Sides | null = null,
): string {
  const rowSide = programSideTag(step);
  // A side's target is per side already, so it gets no sides wording. A set by time alone shows no reps.
  const reps = isTimedOnly(step)
    ? null
    : `${step.targetReps} reps${step.side || rowSide ? '' : sidesRepsSuffix(step.targetReps, sides)}`;
  const target = [reps, step.targetSeconds ? `${step.targetSeconds} sec` : null].filter(Boolean).join(' ');
  return `Set ${step.setNumber} of ${step.totalSetsInItem}${step.side ? ` • Side ${step.side} of 2` : ''}${rowSide ? ` • ${rowSide}` : ''} • Target ${target}`;
}

/** " • Side 2" (or a program row's " • Left side") for an Up next line, '' for a step without a side. */
export function upNextSideSuffix(step: Pick<RoutineStep, 'side' | 'programSide'> | null | undefined): string {
  const rowSide = programSideTag(step);
  return step?.side ? ` • Side ${step.side}` : rowSide ? ` • ${rowSide}` : '';
}

/**
 * Moving from [from] to [to] only switches sides of the same set: same exercise, same everything,
 * side 1 -> side 2. Such an advance sends nothing to the motor (nothing changes but the lifter's side).
 */
export function isSideSwitch(from: RoutineStep | null | undefined, to: RoutineStep | null | undefined): boolean {
  return (
    !!from &&
    !!to &&
    from.side === 1 &&
    to.side === 2 &&
    from.exerciseId === to.exerciseId &&
    from.blockIndex === to.blockIndex &&
    from.setNumber === to.setNumber &&
    to.stepIndex === from.stepIndex + 1
  );
}

/** The Free Lift side tag's value for a set of [ex]: [side] on a one-side move, else null (no tag). */
export function freeLiftSetSide(ex: SidesFields | null | undefined, side: 1 | 2): 1 | 2 | null {
  return isOneSideMove(ex) ? side : null;
}

/**
 * How many sets logged rows are: side 1 and side 2 of a set are two rows but one set, a side logged alone is a
 * set. Same as the kiosk's PerSide.setCount.
 */
export function loggedSetCount(
  rows: ReadonlyArray<{ side?: number | null; sessionId?: string; userId?: string | null; exerciseId?: string }>
): number {
  // A lone side never pairs with one of another workout, lifter or exercise.
  const groups = new Map<string, Array<number | null | undefined>>();
  for (const r of rows) {
    const key = `${r.sessionId ?? ''}|${r.userId ?? ''}|${r.exerciseId ?? ''}`;
    const sides = groups.get(key);
    if (sides) sides.push(r.side);
    else groups.set(key, [r.side]);
  }
  let count = 0;
  for (const sides of groups.values()) {
    count += sides.length - Math.min(sides.filter((s) => s === 1).length, sides.filter((s) => s === 2).length);
  }
  return count;
}

/** The other side. */
export function otherSide(side: 1 | 2): 1 | 2 {
  return side === 1 ? 2 : 1;
}

/**
 * The prompt while the switch after side 1 runs (the step shown is side 2 and its rest timer is
 * counting): "Switch sides", or, with the weight still on, to turn it off first. Null otherwise.
 */
export function switchSidesHint(
  step: Pick<RoutineStep, 'side'> | null | undefined,
  restSecondsRemaining: number,
  weightEnabled: boolean
): string | null {
  if (step?.side !== 2 || restSecondsRemaining <= 0) return null;
  return weightEnabled ? 'Turn the weight off, then switch sides' : 'Switch sides';
}
