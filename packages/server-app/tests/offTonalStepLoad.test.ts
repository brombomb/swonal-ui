import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  isOffTonal,
  loadForExercise,
  OFF_TONAL_WEIGHT_LB,
  routineStepLoad,
  stepLoadMessage,
} from '../src/client/src/utils/motorCommands';

// A move done off the Tonal (place off-tonal: dumbbells, bodyweight) never asks for resistance on the cables: every
// step load the web client asks for on one is the motor's lowest weight, in standard, never the step's own weight
// (the dumbbell's) nor a kiosk's AUTO weight.
describe('step loads for a move done off the Tonal', () => {
  const step = {
    exerciseId: 'ex-curl',
    targetWeightLb: 40,
    mode: 'eccentric' as const,
    modifierPct: 30,
    autoWeight: true,
    targetReps: 10,
  };

  it('tells off-Tonal moves apart; an unknown one counts as on the Tonal', () => {
    expect(isOffTonal({ place: 'off-tonal' })).toBe(true);
    expect(isOffTonal({ place: 'tonal' })).toBe(false);
    expect(isOffTonal({})).toBe(false);
    expect(isOffTonal(null)).toBe(false);
    expect(isOffTonal(undefined)).toBe(false);
  });

  it("asks for the motor's lowest weight, in standard at 0%, with no AUTO weight", () => {
    const load = loadForExercise({ place: 'off-tonal' }, routineStepLoad(step, 3));
    expect(load).toEqual({ weightLb: OFF_TONAL_WEIGHT_LB, mode: 'standard', modifierPct: 0 });
    expect(stepLoadMessage('s-1', 'u-alex', 'HANDLES', load)).toEqual({
      type: 'step_load',
      id: 's-1',
      userId: 'u-alex',
      accessory: 'HANDLES',
      weight_lb: 5,
      profile: 'standard',
      modifier_pct: 0,
    });
  });

  it('asks for it also where nothing would load (a Free Lift pick with no records), so the dial weight goes', () => {
    expect(loadForExercise({ place: 'off-tonal' }, null)).toEqual({ weightLb: 5, mode: 'standard', modifierPct: 0 });
  });

  it("leaves a Tonal move's load as it is", () => {
    const load = routineStepLoad(step, 3);
    expect(loadForExercise({ place: 'tonal' }, load)).toBe(load);
    expect(loadForExercise(undefined, load)).toBe(load);
    expect(loadForExercise({ place: 'tonal' }, null)).toBeNull();
  });
});

// Every step load the hook asks for goes through loadForExercise: a workout start, Next / Prev, a set log's next step, a
// Free Lift pick or step, and a lifter switch.
describe('the web client wiring', () => {
  const hook = fs
    .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
    .replace(/\r\n/g, '\n');

  it('wraps every routine step load in loadForExercise', () => {
    const plain = hook.split('\n').filter((line) => line.includes('routineStepLoad(') && !line.includes('loadForExercise('));
    // The lifter switch's own, wrapped on the line after it (with the Free Lift suggestion).
    expect(plain.map((l) => l.trim())).toEqual(['load = routineStepLoad(currentStep);']);
    expect(hook).toContain('load = loadForExercise(activeExercise, load);');
  });

  it('asks for a load on a Free Lift pick or step even with nothing to suggest', () => {
    expect(hook).toContain("loadForExercise(exercise, suggested !== null ? { weightLb: suggested, mode: 'standard', modifierPct: 0 } : null)");
    expect(hook).toContain('sendStepIntent(nextEx.accessory, loadForExercise(nextEx, null), activeUser?.id);');
  });
});
