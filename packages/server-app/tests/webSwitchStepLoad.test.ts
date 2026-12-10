import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { routineStepLoad, stepLoadAnswerEffect, stepLoadMessage } from '../src/client/src/utils/motorCommands';
import type { RoutineStep } from '../src/client/src/types';

// A lifter switch the web client makes during a routine loads the step's own load for the lifter picked, as Next and
// Prev do (its weight, mode and %; on a kiosk their AUTO weight for an AUTO step), not 85% of their best on the
// exercise in whatever mode is shown. In a free lift it still suggests 85% of their best.

const hook = fs
  .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
  .replace(/\r\n/g, '\n');

/** The body of the hook's `const name = useCallback(` callback, up to its dependency list. */
function callback(name: string): string {
  const start = hook.indexOf(`const ${name} = useCallback(`);
  expect(start).toBeGreaterThanOrEqual(0);
  return hook.slice(start, hook.indexOf('\n    [', start));
}

const autoBench: RoutineStep = {
  stepIndex: 0,
  blockIndex: 0,
  blockType: 'STRAIGHT_SET',
  restSeconds: 60,
  setNumber: 1,
  totalSetsInItem: 3,
  targetReps: 8,
  targetWeightLb: 45,
  mode: 'chains',
  modifierPct: 25,
  exerciseId: 'ex-bench',
  autoWeight: true,
};

describe('a lifter switch during a routine', () => {
  it("loads the step's own load for the lifter picked, with no records read for it", () => {
    const body = callback('switchUser');
    expect(body).toMatch(/if \(currentStep\) \{\s*load = routineStepLoad\(currentStep\);\s*\} else \{/);
    // The best is read only in a free lift (the else branch).
    expect(body.indexOf('/api/prs/')).toBeGreaterThan(body.indexOf('load = routineStepLoad(currentStep);'));
    expect(body).toMatch(/sendStepIntent\(null, load, userId\)/);
    // The switch's step load still joins the step's earlier loads, as #261 made it.
    expect(body).toContain('stepLoadsForStepRef.current = [...stepLoadsForStepRef.current, ...sameStepLoads];');
  });

  it("asks a kiosk for an AUTO step's weight for the lifter picked, in the step's mode and %", () => {
    expect(stepLoadMessage('switch-1', 'u-bea', null, routineStepLoad(autoBench))).toEqual({
      type: 'step_load',
      id: 'switch-1',
      userId: 'u-bea',
      weight_lb: 45,
      profile: 'chains',
      modifier_pct: 25,
      auto: true,
      exerciseId: 'ex-bench',
      targetReps: 8,
    });
  });

  it("keeps a kiosk's AUTO_UNKNOWN refusal of the switch's load on screen until the step changes", () => {
    // The switch's load joins the loads sent for the step shown, ahead of the step's own.
    const stepLoads = [
      { id: 'switch-1', seq: 4 },
      { id: 'step-1', seq: 3 },
    ];
    const effect = stepLoadAnswerEffect(
      { id: 'switch-1', state: 'refused', reason: 'AUTO_UNKNOWN', message: "Bea's AUTO weight isn't known yet" },
      'switch-1',
      null,
      stepLoads
    );
    expect(effect).toEqual({ show: "Bea's AUTO weight isn't known yet", untilStepChanges: true, sentAtSeq: 4 });
  });
});
