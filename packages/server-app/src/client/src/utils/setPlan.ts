import type { RoutineStep } from '../types';

/** The routine's plan saved with a logged set (SetLog.targetReps etc.; null = no plan). */
export interface SetPlanFields {
  targetReps: number | null;
  targetWeightLb: number | null;
  blockIndex: number | null;
  stepIndex: number | null;
}

export const NO_SET_PLAN: SetPlanFields = {
  targetReps: null,
  targetWeightLb: null,
  blockIndex: null,
  stepIndex: null,
};

/**
 * What the routine planned for the set being logged: the current step's target reps and weight
 * and where it sits in the routine (0-based block and flattened step). A free lift, or a set of
 * another exercise than the step's, has no plan. An AUTO step (`autoWeight`) has no fixed planned
 * weight (null, as get_workout_history reports it): what it loads depends on the lifter, and the
 * set's own weightLb says what was lifted. Mirrors the kiosk's `SetPlan.forStep`.
 */
export function setPlanForStep(step: RoutineStep | null | undefined, exerciseId: string): SetPlanFields {
  if (!step || step.exerciseId !== exerciseId) return NO_SET_PLAN;
  return {
    targetReps: step.targetReps,
    targetWeightLb: step.autoWeight ? null : step.targetWeightLb,
    blockIndex: step.blockIndex,
    stepIndex: step.stepIndex,
  };
}
