import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { nextStepFieldForLog } from '../src/client/src/utils/setPlan';
import type { RoutineStep } from '../src/client/src/types';

// The web client's Work-In weights in a routine: a logged set names the step it is followed by, so the partner the
// log rotates to gets a load for the exercise they lift next.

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
  stepIndex: 1,
  blockIndex: 0,
  blockType: 'SUPERSET',
  restSeconds: 60,
  setNumber: 1,
  totalSetsInItem: 3,
  targetReps: 10,
  targetWeightLb: 70,
  mode: 'standard',
  modifierPct: 0,
  exerciseId: 'ex-row',
  ...over,
});

describe("a logged set names the routine step it is followed by", () => {
  it("sends the next step's exercise, mode, %, weight and rep goal", () => {
    expect(nextStepFieldForLog(step({ mode: 'chains', modifierPct: 30 }))).toEqual({
      nextStep: { exerciseId: 'ex-row', mode: 'chains', modifierPct: 30, targetWeightLb: 70, targetReps: 10 },
    });
  });

  it('says an AUTO step is AUTO, so a kiosk works out the partner\'s own weight for it', () => {
    expect(nextStepFieldForLog(step({ autoWeight: true }))).toEqual({
      nextStep: { exerciseId: 'ex-row', mode: 'standard', modifierPct: 0, targetWeightLb: 70, targetReps: 10, autoWeight: true },
    });
  });

  it('leaves it out on the last step and in a free lift', () => {
    expect(nextStepFieldForLog(undefined)).toEqual({});
    expect(nextStepFieldForLog(null)).toEqual({});
  });

  it('adds it to the set log, from the step after the one shown', () => {
    expect(callback('logCompletedSet')).toContain(
      '...nextStepFieldForLog(currentStep ? routineSteps[currentStepIdx + 1] : null),'
    );
  });
});
