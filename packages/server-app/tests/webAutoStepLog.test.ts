import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { autoStepFieldForLog } from '../src/client/src/utils/setPlan';
import type { RoutineStep } from '../src/client/src/types';

// A set the web client logs on an AUTO routine step (kiosk Auto-Adjust Weights) names that step, so a kiosk
// remembers the lift at its rep goal, as after its own AUTO sets, and the lifter's next AUTO set there loads the
// adjusted weight. server-app has no Auto-Adjust and ignores it.

const hook = fs
  .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
  .replace(/\r\n/g, '\n');

/** The body of the hook's `const name = useCallback(` callback, up to its dependency list. */
function callback(name: string): string {
  const start = hook.indexOf(`const ${name} = useCallback(`);
  expect(start).toBeGreaterThanOrEqual(0);
  return hook.slice(start, hook.indexOf('\n    [', start));
}

const step = (over: Partial<RoutineStep>): RoutineStep => ({
  stepIndex: 0,
  blockIndex: 0,
  blockType: 'STRAIGHT_SET',
  restSeconds: 60,
  setNumber: 1,
  totalSetsInItem: 3,
  targetReps: 10,
  targetWeightLb: 45,
  mode: 'chains',
  modifierPct: 25,
  exerciseId: 'ex-row',
  autoWeight: true,
  ...over,
});

describe('a set logged on an AUTO routine step names that step', () => {
  it("sends the AUTO step's rep goal, mode and %", () => {
    expect(autoStepFieldForLog(step({}), 'ex-row')).toEqual({
      autoStep: { targetReps: 10, mode: 'chains', modifierPct: 25 },
    });
  });

  it('names the reps from before a pause, if any', () => {
    expect(autoStepFieldForLog(step({}), 'ex-row', 5).autoStep?.pausedReps).toBe(5);
    expect(autoStepFieldForLog(step({}), 'ex-row', 0).autoStep).not.toHaveProperty('pausedReps');
  });

  it('leaves it out for a fixed step, a set of another exercise, and a free lift', () => {
    expect(autoStepFieldForLog(step({ autoWeight: undefined }), 'ex-row')).toEqual({});
    expect(autoStepFieldForLog(step({ autoWeight: false }), 'ex-row')).toEqual({});
    expect(autoStepFieldForLog(step({}), 'ex-bench')).toEqual({});
    expect(autoStepFieldForLog(null, 'ex-row')).toEqual({});
    expect(autoStepFieldForLog(undefined, 'ex-row')).toEqual({});
  });

  it('adds it to the set log, from the step shown and the exercise logged', () => {
    expect(callback('logCompletedSet')).toContain('...autoStepFieldForLog(currentStep, activeExercise.id, pausedReps),');
  });
});
