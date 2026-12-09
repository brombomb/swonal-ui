import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { flattenTemplateBlocks } from '../src/client/src/hooks/useSwonalState';
import { routineStepLoad, setWeightMessage, stepLoadAnswerEffect, stepLoadMessage } from '../src/client/src/utils/motorCommands';
import type { WorkoutBlock } from '../src/client/src/types';

// An AUTO routine step (kiosk Auto-Adjust Weights) has no fixed weight: its stored targetWeightLb is only what a
// lifter with Auto-Adjust off gets. A kiosk works out the lifter's own AUTO weight, so the web client's step load
// says the step is AUTO and names its exercise and rep goal, and keeps weight_lb as the step's own weight.

const blocks: WorkoutBlock[] = [
  {
    blockType: 'STRAIGHT_SET',
    restSeconds: 60,
    items: [
      { exerciseId: 'ex-bench', sets: 1, targetReps: 8, targetWeightLb: 45, mode: 'chains', modifierPct: 50, autoWeight: true },
      { exerciseId: 'ex-row', sets: 1, targetReps: 10, targetWeightLb: 60, mode: 'standard', modifierPct: 0 },
    ],
  },
];
const [autoStep, fixedStep] = flattenTemplateBlocks(blocks);

describe('an AUTO routine step asks a kiosk for the lifter\'s AUTO weight', () => {
  it("marks an AUTO step's step_load with its exercise and rep goal, weight_lb staying the step's own weight", () => {
    const msg = stepLoadMessage('id-1', 'u-alex', 'HANDLES', routineStepLoad(autoStep));
    expect(msg).toEqual({
      type: 'step_load',
      id: 'id-1',
      userId: 'u-alex',
      accessory: 'HANDLES',
      weight_lb: 45,
      profile: 'chains',
      modifier_pct: 50,
      auto: true,
      exerciseId: 'ex-bench',
      targetReps: 8,
    });
  });

  it('adds nothing for a fixed step', () => {
    const msg = stepLoadMessage('id-2', 'u-alex', null, routineStepLoad(fixedStep));
    expect(msg).toEqual({ type: 'step_load', id: 'id-2', userId: 'u-alex', weight_lb: 60, profile: 'standard', modifier_pct: 0 });
  });

  it("sends the step's own weight to server-app, which has no Auto-Adjust", () => {
    const load = routineStepLoad(autoStep);
    expect(setWeightMessage(load.weightLb, load.mode, load.modifierPct, true)).toEqual({
      type: 'set_weight',
      weight_lb: 45,
      profile: 'chains',
      modifier_pct: 50,
      require_disengaged: true,
    });
  });

  it("asks for every routine step's load with routineStepLoad (start, logged-set advance, Next/Prev)", () => {
    const hook = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    expect(hook).toContain('routineStepLoad(firstStep)');
    expect(hook).toContain('routineStepLoad(nextStep)');
    expect(hook).toContain('routineStepLoad(step)');
    // No routine step's weight goes out as its stored targetWeightLb on its own.
    expect(hook).not.toMatch(/weightLb:\s*\w+\.targetWeightLb/);
  });

  it("keeps the kiosk's refusal of an AUTO step load it can't work out yet until the step changes", () => {
    const message =
      "The kiosk was still loading this lifter's AUTO weight, so this step's attachment and weight were not loaded. Go to the step again in a moment, or set them yourself before lifting.";
    const status = { id: 'id-3', state: 'refused' as const, reason: 'AUTO_UNKNOWN' as const, message };
    expect(stepLoadAnswerEffect(status, 'id-3', null)).toEqual({ show: message, untilStepChanges: true });
    // Any other refusal passes, as before.
    const noMotor = { id: 'id-4', state: 'refused' as const, reason: 'NO_MOTOR' as const, message: 'Motor not connected' };
    expect(stepLoadAnswerEffect(noMotor, 'id-4', null)).toEqual({ show: 'Motor not connected' });
    // An older step load's refusal still shows nothing.
    expect(stepLoadAnswerEffect(status, 'id-5', null)).toBeNull();
  });

  it('wires the kept AUTO_UNKNOWN notice so the step change that sent it does not clear it', () => {
    const hook = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    expect(hook).toContain('showMotorNotice(effect.show, status.id, effect.untilStepChanges === true)');
    // A step load counts as an app load (appLoadSeqRef), so a refusal that comes back before its step change is
    // handled is kept past it (stepChangeClearsStepLoadRefusal).
    const branchStart = hook.indexOf('if (stepLoadsSupportedRef.current) {');
    expect(branchStart).toBeGreaterThan(-1);
    const stepLoadBranch = hook.slice(branchStart, hook.indexOf('return true;', branchStart));
    expect(stepLoadBranch).toContain('appLoadSeqRef.current += 1;');
    // A newer step load for the same step going out (a lifter switch's weight) leaves the kept notice shown.
    const answer = hook.slice(hook.indexOf("msg.type === 'step_load_status'"), hook.indexOf("msg.type === 'error'"));
    const clear = answer.slice(answer.indexOf("if (effect === 'clear') {"), answer.indexOf('} else if (effect) {'));
    expect(clear).toContain('setMotorNotice(motorNoticeStickyRef.current);');
    expect(clear).not.toContain('motorNoticeStickyRef.current = null');
  });
});
