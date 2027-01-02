import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  computeActiveWorkoutSync,
  INITIAL_REMOTE_WORKOUT_SYNC,
} from '../src/client/src/utils/activeWorkoutSync';
import { flattenTemplateBlocks } from '../src/client/src/hooks/useSwonalState';
import { oneSideLookup } from '../src/client/src/utils/perSide';
import type { Exercise, SharedSessionState, WorkoutTemplate } from '../src/client/src/types';
import { sessionCoordinator } from '../src/server/services/sessionState';

const EXERCISES: Exercise[] = [
  {
    id: 'ex-bench',
    name: 'Bench Press',
    muscleGroup: 'Chest',
    accessory: 'BAR',
    recommendedHeight: 2,
    recommendedRotation: 2,
    recommendedAngle: 1,
    unilateral: false,
  },
  {
    id: 'ex-rdl',
    name: 'Romanian Deadlift',
    muscleGroup: 'Hamstrings',
    accessory: 'BAR',
    recommendedHeight: 1,
    recommendedRotation: 2,
    recommendedAngle: 1,
    unilateral: false,
  },
  {
    id: 'ex-plank',
    name: 'Pallof Press',
    muscleGroup: 'Core',
    accessory: 'HANDLES',
    recommendedHeight: 5,
    recommendedRotation: 2,
    recommendedAngle: 1,
    unilateral: true,
  },
];

const TEMPLATE: WorkoutTemplate = {
  id: 'tpl-w2d2',
  userId: 'u1',
  name: 'Build W2D2 - Lower + Hamstrings & Core',
  description: null,
  blocks: [
    {
      blockType: 'STRAIGHT_SET',
      restSeconds: 60,
      items: [
        {
          exerciseId: 'ex-rdl',
          sets: 2,
          targetReps: 8,
          targetWeightLb: 110,
          mode: 'standard',
          modifierPct: 0,
        },
        {
          exerciseId: 'ex-plank',
          sets: 2,
          targetReps: 12,
          targetWeightLb: 25,
          mode: 'standard',
          modifierPct: 0,
        },
      ],
    },
  ],
};

function makeState(overrides: Partial<SharedSessionState> = {}): SharedSessionState {
  return {
    activeUserId: 'u1',
    partnerModeEnabled: false,
    partnerUserIds: ['u1'],
    activePartnerIndex: 0,
    activeSessionId: null,
    activeExerciseId: null,
    activeTemplateId: null,
    activeTemplateName: null,
    activeStepIndex: null,
    queuedWorkout: null,
    restTimerEndsAt: null,
    ...overrides,
  };
}

describe('computeActiveWorkoutSync', () => {
  it('hydrates a kiosk-started routine mid-workout from /api/state', () => {
    const action = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: 'tpl-w2d2',
        activeTemplateName: 'Build W2D2 - Lower + Hamstrings & Core',
        activeStepIndex: 2,
        activeExerciseId: 'ex-plank',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });

    expect(action.type).toBe('install_routine');
    if (action.type !== 'install_routine') return;
    expect(action.sessionId).toBe('sess-1');
    expect(action.templateName).toBe('Build W2D2 - Lower + Hamstrings & Core');
    expect(action.steps).toHaveLength(4);
    expect(action.stepIndex).toBe(2);
    expect(action.exerciseId).toBe('ex-plank');
    expect(action.next.routineHydrated).toBe(true);
  });

  it('hydrates once templates arrive after an early WebSocket session_state message', () => {
    const state = makeState({
      activeSessionId: 'sess-1',
      activeTemplateId: 'tpl-w2d2',
      activeTemplateName: 'Build W2D2 - Lower + Hamstrings & Core',
      activeStepIndex: 1,
      activeExerciseId: 'ex-rdl',
    });

    const early = computeActiveWorkoutSync({
      sessionState: state,
      templates: [],
      exercises: [],
      flatten: flattenTemplateBlocks,
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(early.type).toBe('noop');
    expect(early.next.routineHydrated).toBe(false);

    const hydrated = computeActiveWorkoutSync({
      sessionState: state,
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: early.next,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(hydrated.type).toBe('install_routine');
    if (hydrated.type !== 'install_routine') return;
    expect(hydrated.stepIndex).toBe(1);
    expect(hydrated.exerciseId).toBe('ex-rdl');
  });

  it('follows live kiosk step advances without reverting local Companion step navigation', () => {
    const steps = flattenTemplateBlocks(TEMPLATE.blocks);
    const initial = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: 'tpl-w2d2',
        activeTemplateName: TEMPLATE.name,
        activeStepIndex: 0,
        activeExerciseId: 'ex-rdl',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(initial.type).toBe('install_routine');

    // Re-running with the same sessionState (e.g. after Companion taps Next locally) is a no-op.
    const sameState = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: 'tpl-w2d2',
        activeTemplateName: TEMPLATE.name,
        activeStepIndex: 0,
        activeExerciseId: 'ex-rdl',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: initial.next,
      currentRoutineSessionId: 'sess-1',
      currentRoutineSteps: steps,
    });
    expect(sameState.type).toBe('noop');

    // When the kiosk advances to step 2, Companion follows.
    const advanced = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: 'tpl-w2d2',
        activeTemplateName: TEMPLATE.name,
        activeStepIndex: 2,
        activeExerciseId: 'ex-plank',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: sameState.next,
      currentRoutineSessionId: 'sess-1',
      currentRoutineSteps: steps,
    });
    expect(advanced.type).toBe('set_step');
    if (advanced.type !== 'set_step') return;
    expect(advanced.stepIndex).toBe(2);
    expect(advanced.exerciseId).toBe('ex-plank');
  });

  it('switches to Free Lift and clears the mirrored routine when kiosk selects a free exercise or finishes', () => {
    const steps = flattenTemplateBlocks(TEMPLATE.blocks);
    const installed = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: 'tpl-w2d2',
        activeTemplateName: TEMPLATE.name,
        activeStepIndex: 0,
        activeExerciseId: 'ex-rdl',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(installed.type).toBe('install_routine');

    const freeLift = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: null,
        activeTemplateName: null,
        activeStepIndex: null,
        activeExerciseId: 'ex-bench',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: installed.next,
      currentRoutineSessionId: 'sess-1',
      currentRoutineSteps: steps,
    });
    expect(freeLift.type).toBe('select_free_exercise');
    if (freeLift.type !== 'select_free_exercise') return;
    expect(freeLift.exerciseId).toBe('ex-bench');
    expect(freeLift.clearRoutine).toBe(true);

    const finished = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: null,
        activeTemplateId: null,
        activeTemplateName: null,
        activeStepIndex: null,
        activeExerciseId: null,
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: installed.next,
      currentRoutineSessionId: 'sess-1',
      currentRoutineSteps: steps,
    });
    expect(finished.type).toBe('clear_routine');
  });

  it('preserves a browser-started routine when connected to a legacy server omitting activeTemplateId', () => {
    const steps = flattenTemplateBlocks(TEMPLATE.blocks);
    const legacyState: SharedSessionState = {
      activeUserId: 'u1',
      partnerModeEnabled: false,
      partnerUserIds: ['u1'],
      activePartnerIndex: 0,
      activeSessionId: 'sess-1',
      activeExerciseId: 'ex-rdl',
      queuedWorkout: null,
      restTimerEndsAt: null,
    };

    const action = computeActiveWorkoutSync({
      sessionState: legacyState,
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: 'sess-1',
      currentRoutineSteps: steps,
    });
    expect(action.type).toBe('noop');
  });

  it('preserves an intentional local Free Lift selection until a genuine remote workout/step change occurs', () => {
    const routineState = makeState({
      activeSessionId: 'sess-1',
      activeTemplateId: 'tpl-w2d2',
      activeTemplateName: TEMPLATE.name,
      activeStepIndex: 0,
      activeExerciseId: 'ex-rdl',
    });

    const installed = computeActiveWorkoutSync({
      sessionState: routineState,
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(installed.type).toBe('install_routine');

    // User locally selects Free Lift: installedSteps clears and localFreeLiftOverride is set.
    const afterLocalFreeLift = {
      ...installed.next,
      routineHydrated: false,
      localFreeLiftOverride: true,
    };

    const unchanged = computeActiveWorkoutSync({
      sessionState: routineState,
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: afterLocalFreeLift,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(unchanged.type).toBe('noop');
    expect(unchanged.next.localFreeLiftOverride).toBe(true);

    // A genuine remote step change reconciles back to the routine at the new step.
    const remoteStepped = computeActiveWorkoutSync({
      sessionState: { ...routineState, activeStepIndex: 2, activeExerciseId: 'ex-plank' },
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: unchanged.next,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(remoteStepped.type).toBe('install_routine');
    if (remoteStepped.type !== 'install_routine') return;
    expect(remoteStepped.stepIndex).toBe(2);
    expect(remoteStepped.exerciseId).toBe('ex-plank');
    expect(remoteStepped.next.localFreeLiftOverride).toBe(false);
  });

  it('applies the remote Free Lift exercise even when it matches last.exerciseId, while keeping repeated broadcasts no-op', () => {
    const steps = flattenTemplateBlocks(TEMPLATE.blocks);
    const installed = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: 'tpl-w2d2',
        activeTemplateName: TEMPLATE.name,
        activeStepIndex: 0,
        activeExerciseId: 'ex-rdl',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(installed.type).toBe('install_routine');

    // Companion stepped locally to ex-plank, then Kiosk switches to Free Lift on ex-rdl (same as last.exerciseId).
    const freeLiftState = makeState({
      activeSessionId: 'sess-1',
      activeTemplateId: null,
      activeTemplateName: null,
      activeStepIndex: null,
      activeExerciseId: 'ex-rdl',
    });
    const switched = computeActiveWorkoutSync({
      sessionState: freeLiftState,
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: installed.next,
      currentRoutineSessionId: 'sess-1',
      currentRoutineSteps: steps,
    });
    expect(switched.type).toBe('select_free_exercise');
    if (switched.type !== 'select_free_exercise') return;
    expect(switched.exerciseId).toBe('ex-rdl');
    expect(switched.clearRoutine).toBe(true);

    // Repeating the same Free Lift broadcast is a no-op so local Free Lift navigation is preserved.
    const repeated = computeActiveWorkoutSync({
      sessionState: freeLiftState,
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: flattenTemplateBlocks,
      last: switched.next,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(repeated.type).toBe('noop');
  });

  it('expands unilateral steps with oneSideLookup so activeStepIndex resolves to the right move and arm config', () => {
    const oneSideTemplate: WorkoutTemplate = {
      id: 'tpl-unilateral',
      userId: 'u1',
      name: 'Unilateral Mix',
      description: null,
      blocks: [
        {
          blockType: 'STRAIGHT_SET',
          restSeconds: 60,
          items: [
            { exerciseId: 'ex-plank', sets: 2, targetReps: 10, targetWeightLb: 25, mode: 'standard', modifierPct: 0 },
            { exerciseId: 'ex-bench', sets: 1, targetReps: 8, targetWeightLb: 100, mode: 'standard', modifierPct: 0 },
          ],
        },
      ],
    };
    const flattenWithSides = (blocks: WorkoutTemplate['blocks']) =>
      flattenTemplateBlocks(blocks, oneSideLookup(EXERCISES));

    // With oneSideLookup, ex-plank (2 sets, unilateral) expands to 4 steps (0..3), and ex-bench is at step 4.
    const action = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-uni',
        activeTemplateId: 'tpl-unilateral',
        activeTemplateName: 'Unilateral Mix',
        activeStepIndex: 4,
        activeExerciseId: 'ex-bench',
      }),
      templates: [oneSideTemplate],
      exercises: EXERCISES,
      flatten: flattenWithSides,
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });

    expect(action.type).toBe('install_routine');
    if (action.type !== 'install_routine') return;
    expect(action.steps).toHaveLength(5);
    expect(action.stepIndex).toBe(4);
    expect(action.exerciseId).toBe('ex-bench');
    const resolvedEx = EXERCISES.find((e) => e.id === action.exerciseId);
    expect(resolvedEx?.recommendedHeight).toBe(2);
    expect(resolvedEx?.recommendedRotation).toBe(2);
    expect(resolvedEx?.recommendedAngle).toBe(1);
  });

  it('waits until exercises are loaded before hydrating a routine so oneSideLookup is complete', () => {
    const waiting = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: TEMPLATE.id,
        activeTemplateName: TEMPLATE.name,
        activeStepIndex: 2,
        activeExerciseId: 'ex-plank',
      }),
      templates: [TEMPLATE],
      exercises: [],
      flatten: (blocks) => flattenTemplateBlocks(blocks, oneSideLookup([])),
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(waiting.type).toBe('noop');
    expect(waiting.next.routineHydrated).toBe(false);

    const hydrated = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-1',
        activeTemplateId: TEMPLATE.id,
        activeTemplateName: TEMPLATE.name,
        activeStepIndex: 2,
        activeExerciseId: 'ex-plank',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: (blocks) => flattenTemplateBlocks(blocks, oneSideLookup(EXERCISES)),
      last: waiting.next,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(hydrated.type).toBe('install_routine');
    if (hydrated.type !== 'install_routine') return;
    expect(hydrated.exerciseId).toBe('ex-plank');
  });

  it('clears a stale prior routine and hydrates move + arm config via activeExerciseId for unlisted program workouts', () => {
    const oldSteps = flattenTemplateBlocks(TEMPLATE.blocks, oneSideLookup(EXERCISES));
    const installed = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-old',
        activeTemplateId: TEMPLATE.id,
        activeTemplateName: TEMPLATE.name,
        activeStepIndex: 0,
        activeExerciseId: 'ex-rdl',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: (blocks) => flattenTemplateBlocks(blocks, oneSideLookup(EXERCISES)),
      last: INITIAL_REMOTE_WORKOUT_SYNC,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(installed.type).toBe('install_routine');

    // Kiosk starts a program workout whose templateId is not in the saved templates list.
    const programStart = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-prog',
        activeTemplateId: 'prog-tpl-unlisted',
        activeTemplateName: 'Program Day 1',
        activeStepIndex: 0,
        activeExerciseId: 'ex-plank',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: (blocks) => flattenTemplateBlocks(blocks, oneSideLookup(EXERCISES)),
      last: installed.next,
      currentRoutineSessionId: 'sess-old',
      currentRoutineSteps: oldSteps,
    });
    expect(programStart.type).toBe('select_free_exercise');
    if (programStart.type !== 'select_free_exercise') return;
    expect(programStart.clearRoutine).toBe(true);
    expect(programStart.exerciseId).toBe('ex-plank');
    expect(EXERCISES.find((e) => e.id === programStart.exerciseId)?.recommendedHeight).toBe(5);

    // Kiosk advances to step 1 in the program workout -> Companion follows move + arm config.
    const programStep1 = computeActiveWorkoutSync({
      sessionState: makeState({
        activeSessionId: 'sess-prog',
        activeTemplateId: 'prog-tpl-unlisted',
        activeTemplateName: 'Program Day 1',
        activeStepIndex: 1,
        activeExerciseId: 'ex-bench',
      }),
      templates: [TEMPLATE],
      exercises: EXERCISES,
      flatten: (blocks) => flattenTemplateBlocks(blocks, oneSideLookup(EXERCISES)),
      last: programStart.next,
      currentRoutineSessionId: null,
      currentRoutineSteps: [],
    });
    expect(programStep1.type).toBe('select_free_exercise');
    if (programStep1.type !== 'select_free_exercise') return;
    expect(programStep1.clearRoutine).toBe(false);
    expect(programStep1.exerciseId).toBe('ex-bench');
    expect(EXERCISES.find((e) => e.id === programStep1.exerciseId)?.recommendedHeight).toBe(2);
  });
});

describe('useSwonalState active workout sync wiring', () => {
  const hookSource = fs.readFileSync(
    path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'),
    'utf8'
  );

  it('keeps weight-off auto-logging disabled for hydrated native kiosk routines while recovering it on Node server reload', () => {
    expect(hookSource).toContain('if (!routineOwnedLocallyRef.current && stepLoadsSupportedRef.current) return;');
    expect(hookSource).toMatch(/if \(action\.type === 'install_routine'\) \{\s*routineOwnedLocallyRef\.current = false;/);
    expect(hookSource).toMatch(/const steps = flattenTemplateBlocks\(template\.blocks, oneSideLookup\(exercises\)\);\s*routineOwnedLocallyRef\.current = true;/);
  });

  it('flattens hydrated routines with oneSideLookup(exercises) so step indices match the Kiosk', () => {
    expect(hookSource).toMatch(
      /const oneSide = oneSideLookup\(exercises\);\s*const action = computeActiveWorkoutSync\(\{[\s\S]*?flatten: \(blocks\) => flattenTemplateBlocks\(blocks, oneSide\),/
    );
  });

  it('retires pending step/lifter loads via workoutStartSeqRef on remote transitions without superseding own start/finish echoes', () => {
    expect(hookSource).toMatch(
      /const isOwnStartEcho =[\s\S]*?const isOwnFinishEcho =[\s\S]*?if \(!isOwnStartEcho && !isOwnFinishEcho\) \{[\s\S]*?workoutStartSeqRef\.current \+= 1;/
    );
  });

  it('updates sessionState atomically with routine metadata in startWorkoutTemplate', () => {
    expect(hookSource).toMatch(
      /setSessionState\(\(prev\) => \(\{\s*\.\.\.prev,\s*activeSessionId: session\.id,\s*activeTemplateId: template\.id,\s*activeTemplateName: template\.name,\s*activeStepIndex: 0,/
    );
  });
});

describe('sessionCoordinator active routine metadata', () => {
  it('stores and clears activeTemplateId, activeTemplateName, activeStepIndex, and activeExerciseId', () => {
    sessionCoordinator.setActiveSession('sess-routine', 'ex-rdl', {
      templateId: 'tpl-w2d2',
      templateName: 'Build W2D2 - Lower + Hamstrings & Core',
      stepIndex: 0,
    });
    const active = sessionCoordinator.getState();
    expect(active.activeSessionId).toBe('sess-routine');
    expect(active.activeExerciseId).toBe('ex-rdl');
    expect(active.activeTemplateId).toBe('tpl-w2d2');
    expect(active.activeTemplateName).toBe('Build W2D2 - Lower + Hamstrings & Core');
    expect(active.activeStepIndex).toBe(0);

    expect(sessionCoordinator.clearActiveSessionIf('sess-routine')).toBe(true);
    const cleared = sessionCoordinator.getState();
    expect(cleared.activeSessionId).toBeNull();
    expect(cleared.activeExerciseId).toBeNull();
    expect(cleared.activeTemplateId).toBeNull();
    expect(cleared.activeTemplateName).toBeNull();
    expect(cleared.activeStepIndex).toBeNull();
  });
});
