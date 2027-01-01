import type { RoutineStep } from '../types';

// Timed-only steps carry one placeholder rep. Mixed targets still count reps.
export function isTimedOnly(step: Pick<RoutineStep, 'targetSeconds' | 'targetReps'> | null | undefined) {
  return !!step?.targetSeconds && step.targetReps === 1;
}

/** The routine's plan saved with a logged set (SetLog.targetReps etc.; null = no plan). */
export interface SetPlanFields {
  targetReps: number | null;
  targetWeightLb: number | null;
  blockIndex: number | null;
  stepIndex: number | null;
  /** Which side of a one-side move's set (1 or 2); null = not a per-side set. */
  side: 1 | 2 | null;
}

export const NO_SET_PLAN: SetPlanFields = {
  targetReps: null,
  targetWeightLb: null,
  blockIndex: null,
  stepIndex: null,
  side: null,
};

/**
 * What the routine planned for the set being logged: the current step's target reps and weight,
 * where it sits in the routine (0-based block and flattened step) and its side on a per-side step.
 * A set of another exercise than the step's has no plan. A free lift (no step) has no plan either,
 * except its side: [freeLiftSide] is the Free Lift side tag on a one-side move (null otherwise). An
 * AUTO step (`autoWeight`) has no fixed planned weight (null, as get_workout_history reports it):
 * what it loads depends on the lifter, and the set's own weightLb says what was lifted. Mirrors the
 * kiosk's `SetPlan.forStep`.
 */
export function setPlanForStep(
  step: RoutineStep | null | undefined,
  exerciseId: string,
  freeLiftSide: 1 | 2 | null = null
): SetPlanFields {
  if (!step) return { ...NO_SET_PLAN, side: freeLiftSide };
  if (step.exerciseId !== exerciseId) return NO_SET_PLAN;
  return {
    targetReps: step.targetReps,
    targetWeightLb: step.autoWeight ? null : step.targetWeightLb,
    blockIndex: step.blockIndex,
    stepIndex: step.stepIndex,
    side: step.side ?? null,
  };
}

/**
 * The rest field of a logged set: the current routine step's rest. None in a free lift, so the
 * field is left out and the receiver picks the rest: the kiosk uses the lifter's Default Rest (or
 * none while their rest timer is Off), and server-app's set route its 60 s default. Before a [next] step
 * with setup time that rest is the setup: a kiosk, which has no step of a Companion's routine, shows it as such.
 */
export function restFieldForStep(
  step: RoutineStep | null | undefined,
  next?: RoutineStep | null
): { restSeconds?: number; restIsSetup?: true } {
  return step ? { restSeconds: step.restSeconds, ...(next?.setupSeconds ? { restIsSetup: true } : {}) } : {};
}

/**
 * The break the routine gave before [step]: its group's setup time, else the rest after the step before ([before]).
 * None in a free lift or before a first set without setup. Mirrors the kiosk's own log; server-app ignores it.
 */
export function plannedBreakForLog(
  step: RoutineStep | null | undefined,
  before: RoutineStep | null | undefined
): { plannedBreakSec?: number; breakKind?: 'setup' | 'rest' } {
  if (!step) return {};
  if (step.setupSeconds) return { plannedBreakSec: step.setupSeconds, breakKind: 'setup' };
  return before ? { plannedBreakSec: before.restSeconds, breakKind: 'rest' } : {};
}

/** The AUTO routine step a logged set was lifted on, sent with the log for the lifter's AUTO weight memory. */
export interface AutoStepField {
  autoStep?: {
    targetReps: number;
    mode: RoutineStep['mode'];
    modifierPct: number;
    /** The set's reps from before a pause; left out with none. */
    pausedReps?: number;
  };
}

/**
 * The AUTO step (kiosk Auto-Adjust Weights) a set of [exerciseId] is logged on: its rep goal, mode and %. A kiosk
 * remembers the lift there, as after its own AUTO sets, so the lifter's next AUTO set at that rep goal loads the
 * adjusted weight. server-app has no Auto-Adjust and ignores it. Left out for a fixed step, a set of another
 * exercise than the step's, and a free lift. [pausedReps] of the set came before a pause: they help meet the rep
 * goal, but never raise the weight.
 */
export function autoStepFieldForLog(
  step: RoutineStep | null | undefined,
  exerciseId: string,
  pausedReps = 0
): AutoStepField {
  if (!step || step.exerciseId !== exerciseId || step.autoWeight !== true) return {};
  if (step.targetSeconds != null || (step.programLoadPct != null && (step.programLoadPct !== 100 || step.blockType === 'WARMUP'))) return {};
  return {
    autoStep: {
      targetReps: step.targetReps,
      mode: step.mode,
      modifierPct: step.modifierPct,
      ...(pausedReps > 0 ? { pausedReps } : {}),
    },
  };
}

/** The routine step a logged set is followed by, sent with the log for a Work-In partner's weight. */
export interface NextStepField {
  nextStep?: {
    exerciseId: string;
    mode: RoutineStep['mode'];
    modifierPct: number;
    targetWeightLb: number;
    targetReps: number;
    autoWeight?: true;
    programLoadPct?: number;
  };
}

/**
 * The next routine step, sent with a logged set: if the log rotates Work-In, the partner gets a load for the step
 * they lift next (its exercise, mode and %; an AUTO step's weight is worked out for them where the server can).
 * Left out on the last step and in a free lift: the partner then gets one for the logged set, as before.
 */
export function nextStepFieldForLog(next: RoutineStep | null | undefined): NextStepField {
  if (!next) return {};
  return {
    nextStep: {
      exerciseId: next.exerciseId,
      mode: next.mode,
      modifierPct: next.modifierPct,
      targetWeightLb: next.targetWeightLb,
      targetReps: next.targetReps,
      ...(next.programLoadPct != null ? { programLoadPct: next.programLoadPct } : {}),
      ...(next.autoWeight === true ? { autoWeight: true as const } : {}),
    },
  };
}
