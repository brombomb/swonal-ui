import type { Exercise, RoutineStep, SharedSessionState, WorkoutBlock, WorkoutTemplate } from '../types';

export interface RemoteWorkoutSyncTracker {
  sessionId: string | null;
  templateId: string | null | undefined;
  stepIndex: number | null | undefined;
  exerciseId: string | null;
  routineHydrated: boolean;
}

export const INITIAL_REMOTE_WORKOUT_SYNC: RemoteWorkoutSyncTracker = {
  sessionId: null,
  templateId: undefined,
  stepIndex: undefined,
  exerciseId: null,
  routineHydrated: false,
};

export type ActiveWorkoutSyncAction =
  | { type: 'noop'; next: RemoteWorkoutSyncTracker }
  | {
      type: 'install_routine';
      sessionId: string;
      templateName: string;
      steps: RoutineStep[];
      stepIndex: number;
      exerciseId: string;
      next: RemoteWorkoutSyncTracker;
    }
  | {
      type: 'set_step';
      stepIndex: number;
      exerciseId: string;
      next: RemoteWorkoutSyncTracker;
    }
  | {
      type: 'select_free_exercise';
      exerciseId: string;
      clearRoutine: boolean;
      next: RemoteWorkoutSyncTracker;
    }
  | {
      type: 'clear_routine';
      next: RemoteWorkoutSyncTracker;
    };

/**
 * Reconciles the Companion's local routine/exercise view with shared `sessionState` updates
 * from `/api/state` or WebSocket `session_state` broadcasts (e.g. a workout started or stepped
 * directly on the Android Kiosk).
 *
 * Designed to avoid clobbering local Companion Next/Prev navigation when `sessionState` has not
 * changed, and to remain backwards-compatible with older servers that omit `activeTemplateId`.
 */
export function computeActiveWorkoutSync(params: {
  sessionState: SharedSessionState;
  templates: readonly WorkoutTemplate[];
  exercises: readonly Exercise[];
  flatten: (blocks: WorkoutBlock[]) => RoutineStep[];
  last: RemoteWorkoutSyncTracker;
  currentRoutineSessionId: string | null;
  currentRoutineSteps: readonly RoutineStep[];
}): ActiveWorkoutSyncAction {
  const {
    sessionState,
    templates,
    exercises,
    flatten,
    last,
    currentRoutineSessionId,
    currentRoutineSteps,
  } = params;

  const sessionId = sessionState.activeSessionId ?? null;
  const templateId = sessionState.activeTemplateId;
  const templateName = sessionState.activeTemplateName ?? null;
  const stepIndex =
    typeof sessionState.activeStepIndex === 'number'
      ? sessionState.activeStepIndex
      : sessionState.activeStepIndex === null
        ? null
        : undefined;
  const exerciseId = sessionState.activeExerciseId ?? null;
  const exerciseKnown = exerciseId !== null && exercises.some((e) => e.id === exerciseId);

  // Active routine advertised by the server/kiosk.
  if (sessionId !== null && typeof templateId === 'string' && templateId.length > 0) {
    const sameRoutine = sessionId === last.sessionId && templateId === last.templateId;
    if (
      sameRoutine &&
      last.routineHydrated &&
      currentRoutineSessionId === sessionId &&
      currentRoutineSteps.length > 0
    ) {
      if (typeof stepIndex === 'number' && stepIndex !== last.stepIndex) {
        const clamped = Math.max(0, Math.min(currentRoutineSteps.length - 1, stepIndex));
        return {
          type: 'set_step',
          stepIndex: clamped,
          exerciseId: currentRoutineSteps[clamped].exerciseId,
          next: {
            sessionId,
            templateId,
            stepIndex,
            exerciseId: exerciseKnown ? exerciseId : last.exerciseId,
            routineHydrated: true,
          },
        };
      }
      return {
        type: 'noop',
        next: {
          sessionId,
          templateId,
          stepIndex,
          exerciseId: exerciseKnown ? exerciseId : last.exerciseId,
          routineHydrated: true,
        },
      };
    }

    const template = templates.find((t) => t.id === templateId);
    if (!template) {
      // Templates may still be loading; adopt activeExerciseId in the meantime if known,
      // and keep routineHydrated=false so we hydrate as soon as templates arrive.
      if (exerciseKnown && exerciseId !== last.exerciseId) {
        return {
          type: 'select_free_exercise',
          exerciseId,
          clearRoutine: false,
          next: {
            sessionId,
            templateId,
            stepIndex,
            exerciseId,
            routineHydrated: false,
          },
        };
      }
      return {
        type: 'noop',
        next: {
          sessionId,
          templateId,
          stepIndex,
          exerciseId: exerciseKnown ? exerciseId : last.exerciseId,
          routineHydrated: false,
        },
      };
    }

    const steps = flatten(template.blocks);
    if (steps.length === 0) {
      return {
        type: 'noop',
        next: {
          sessionId,
          templateId,
          stepIndex,
          exerciseId: exerciseKnown ? exerciseId : last.exerciseId,
          routineHydrated: false,
        },
      };
    }

    let resolvedIdx = 0;
    if (typeof stepIndex === 'number') {
      resolvedIdx = Math.max(0, Math.min(steps.length - 1, stepIndex));
    } else if (exerciseId) {
      const found = steps.findIndex((s) => s.exerciseId === exerciseId);
      resolvedIdx = found >= 0 ? found : 0;
    }

    return {
      type: 'install_routine',
      sessionId,
      templateName: templateName || template.name,
      steps,
      stepIndex: resolvedIdx,
      exerciseId: steps[resolvedIdx].exerciseId,
      next: {
        sessionId,
        templateId,
        stepIndex,
        exerciseId: exerciseKnown ? exerciseId : steps[resolvedIdx].exerciseId,
        routineHydrated: true,
      },
    };
  }

  // Not an active routine (Free Lift, ended workout, or legacy server omitting activeTemplateId).
  const explicitFreeLift = templateId === null;
  if (exerciseKnown && exerciseId !== last.exerciseId) {
    const legacyRoutineActive =
      !explicitFreeLift &&
      sessionId !== null &&
      currentRoutineSessionId !== null &&
      currentRoutineSessionId === sessionId;
    if (!legacyRoutineActive) {
      return {
        type: 'select_free_exercise',
        exerciseId,
        clearRoutine: explicitFreeLift || sessionId === null,
        next: {
          sessionId,
          templateId,
          stepIndex,
          exerciseId,
          routineHydrated: false,
        },
      };
    }
  }

  if (
    (explicitFreeLift || sessionId === null) &&
    currentRoutineSessionId !== null &&
    (last.routineHydrated || sessionId === null)
  ) {
    return {
      type: 'clear_routine',
      next: {
        sessionId,
        templateId,
        stepIndex,
        exerciseId: exerciseKnown ? exerciseId : null,
        routineHydrated: false,
      },
    };
  }

  return {
    type: 'noop',
    next: {
      sessionId,
      templateId,
      stepIndex,
      exerciseId: exerciseKnown ? exerciseId : exerciseId === null ? null : last.exerciseId,
      routineHydrated: false,
    },
  };
}
