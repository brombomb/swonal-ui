import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  isOffTonal,
  loadForExercise,
  loggedWeightLb,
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
    expect(hook).toContain("loadForExercise(exercise, suggested !== null ? { weightLb: suggested, mode, modifierPct: 0 } : null)");
    expect(hook).toContain('sendStepIntent(nextEx.accessory, loadForExercise(nextEx, null), activeUser?.id);');
  });
});

describe('the weight a set off the Tonal is logged at from the web client', () => {
  it("is the step's own weight, not the motor's lowest", () => {
    expect(loggedWeightLb({ place: 'off-tonal' }, { targetWeightLb: 35 }, 5)).toBe(35);
  });

  it("stays the motor's on a Tonal move", () => {
    expect(loggedWeightLb({ place: 'tonal' }, { targetWeightLb: 35 }, 60)).toBe(60);
  });

  it('is the lowest weight off the Tonal with no step weight (a Free Lift, or a step with none), never the motor target', () => {
    expect(loggedWeightLb({ place: 'off-tonal' }, null, 5)).toBe(OFF_TONAL_WEIGHT_LB);
    expect(loggedWeightLb({ place: 'off-tonal' }, { targetWeightLb: 0 }, 5)).toBe(OFF_TONAL_WEIGHT_LB);
    // Just after an off-Tonal Free Lift pick while 60 lb was on: the lowest weight is still owed, the target reads 60.
    expect(loggedWeightLb({ place: 'off-tonal' }, null, 60)).toBe(OFF_TONAL_WEIGHT_LB);
    expect(loggedWeightLb({ place: 'off-tonal' }, { targetWeightLb: 0 }, 60)).toBe(OFF_TONAL_WEIGHT_LB);
  });
});

describe("the web client's own weight controls off the Tonal", () => {
  const hook = fs
    .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
    .replace(/\r\n/g, '\n');
  const body = (name: string) => {
    const start = hook.indexOf(`const ${name} = useCallback(`);
    expect(start).toBeGreaterThanOrEqual(0);
    return hook.slice(start, hook.indexOf('\n  );', start));
  };

  it('sends only the lowest weight for a dial or mode change, and refuses a coach load', () => {
    expect(body('setWeight')).toMatch(
      /if \(isOffTonal\(activeExercise\)\) \{\s*showMotorNotice\(OFF_TONAL_MOTOR_LOWEST\);\s*return sendWs\(setWeightMessage\(OFF_TONAL_WEIGHT_LB, 'standard', 0, true\)\);\s*\}/
    );
    // Before the lifter's pick cancels a step weight owed since the weight was on: that one is the lowest weight too,
    // and stays owed, so a send refused under load never leaves the previous step's weight on the motor.
    expect(body('setWeight').indexOf('isOffTonal(activeExercise)')).toBeGreaterThanOrEqual(0);
    expect(body('setWeight').indexOf('isOffTonal(activeExercise)')).toBeLessThan(body('setWeight').indexOf("lifterPicked('set_weight')"));
    expect(body('setCoachWeight')).toMatch(/if \(isOffTonal\(activeExercise\)\) \{\s*showMotorNotice\(OFF_TONAL_MOTOR_LOWEST\);\s*return false;/);
  });

  it("keeps a pending step load counted as the app's when a tap or coach load meets an off-Tonal move", () => {
    // CodeRabbit (#339 round 3): an off-Tonal tap sends the lowest weight again and a coach load sends nothing, so neither
    // may mark the last load as the lifter's: a step load (the lowest weight) refused under load must still be owed.
    for (const name of ['setWeight', 'setCoachWeight']) {
      const fn = body(name);
      const guard = fn.indexOf('if (isOffTonal(activeExercise)) {');
      const reset = fn.indexOf('lastLoadWasAppRef.current.set_weight = false;');
      expect(guard).toBeGreaterThanOrEqual(0);
      expect(reset).toBeGreaterThan(fn.indexOf('}', guard));
      expect(fn.split('lastLoadWasAppRef.current.set_weight = false;')).toHaveLength(2);
    }
  });

  it('refuses Weight On but never WEIGHT OFF', () => {
    // Its toggle never goes out as a toggle (stale telemetry reading off could make it an engage): a WEIGHT OFF does.
    const toggle = body('toggleWeight');
    expect(toggle).toMatch(
      /if \(isOffTonal\(activeExercise\)\) \{\s*const off = sendWs\(\{ type: 'disable_weight' \}\);[\s\S]*?else if \(!telemetry\.weight_enabled\) showMotorNotice\(OFF_TONAL_WEIGHT_ON_REFUSED\);[\s\S]*?return off;\s*\}\s*const sent = sendWs\(\{ type: 'toggle_weight' \}\);/
    );
    expect(body('setWeightEnabled')).toMatch(/if \(enabled && isOffTonal\(activeExercise\)\) \{\s*showMotorNotice\(OFF_TONAL_WEIGHT_ON_REFUSED\);\s*return false;/);
  });

  it("logs a set at the step's own weight, in standard", () => {
    expect(hook).toContain('const loggedWeight = loggedWeightLb(activeExercise, currentStep, telemetry.target_weight_lb);');
    expect(hook).toContain('weightLb: loggedWeight,');
    expect(hook).toContain("mode: isOffTonal(activeExercise) ? 'standard' : telemetry.profile_mode,");
  });

  it("works out the workout summary's PR from the weight logged, not the motor's", () => {
    const start = hook.indexOf('if (result.newPr) {');
    expect(start).toBeGreaterThanOrEqual(0);
    const pr = hook.slice(start, hook.indexOf('sessionPrsRef.current = recordSessionPr(', start));
    expect(pr).not.toContain('telemetry.target_weight_lb');
    expect(pr).toContain('maxWeightLb: loggedWeight,');
  });

  it('never auto-logs a set off the Tonal on a weight-off frame (cable reps say nothing about it)', () => {
    const start = hook.indexOf('autoLogCallbackRef.current = (setReps: number) => {');
    expect(start).toBeGreaterThanOrEqual(0);
    const effect = hook.slice(start, hook.indexOf('\n  }, [', start) + 120);
    expect(effect).toMatch(/if \(!activeTemplateName \|\| !currentStep \|\| isTimedOnly\(currentStep\) \|\| isOffTonal\(activeExercise\)\) return;/);
    expect(effect).toMatch(/\}, \[[^\]]*\bactiveExercise\b[^\]]*\]\);/);
  });
});
