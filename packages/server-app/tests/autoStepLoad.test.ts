import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { flattenTemplateBlocks } from '../src/client/src/hooks/useSwonalState';
import {
  AUTO_UNKNOWN_ONE_STEP,
  routineStepLoad,
  setWeightMessage,
  stepChangeClearsStepLoadRefusal,
  stepLoadAnswerEffect,
  stepLoadMessage,
  stepLoadsWithSwitchLoad,
} from '../src/client/src/utils/motorCommands';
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
    // Each with its routine's step count, so a one-step routine's AUTO_UNKNOWN notice is chosen as it was sent.
    expect(hook).toContain('routineStepLoad(firstStep, steps.length)');
    expect(hook).toContain('routineStepLoad(nextStep, routineSteps.length)');
    expect(hook).toContain('routineStepLoad(step, routineSteps.length)');
    // No routine step's weight goes out as its stored targetWeightLb on its own.
    expect(hook).not.toMatch(/weightLb:\s*\w+\.targetWeightLb/);
  });

  it("keeps the kiosk's refusal of an AUTO step load it can't work out yet until the step changes", () => {
    const message =
      "The kiosk was still loading this lifter's AUTO weight, so this step's attachment and weight were not loaded. Go to the step again in a moment, or set them yourself before lifting.";
    const status = { id: 'id-3', state: 'refused' as const, reason: 'AUTO_UNKNOWN' as const, message };
    expect(stepLoadAnswerEffect(status, 'id-3', null, [{ id: 'id-3', seq: 4 }])).toEqual({
      show: message,
      untilStepChanges: true,
      sentAtSeq: 4,
    });
    // Any other refusal passes, as before.
    const noMotor = { id: 'id-4', state: 'refused' as const, reason: 'NO_MOTOR' as const, message: 'Motor not connected' };
    expect(stepLoadAnswerEffect(noMotor, 'id-4', null, [{ id: 'id-4', seq: 5 }])).toEqual({ show: 'Motor not connected' });
    // An older step load's refusal, for a step no longer shown, still shows nothing.
    expect(stepLoadAnswerEffect(status, 'id-5', null, [{ id: 'id-5', seq: 6 }])).toBeNull();
  });

  it("shows an AUTO_UNKNOWN refusal of an older load for the step shown, after a lifter switch's newer weight", () => {
    const refused = { id: 'id-1', state: 'refused' as const, reason: 'AUTO_UNKNOWN' as const, message: 'not loaded' };
    const sent = { id: 'id-2', state: 'sent' as const, message: '' };
    // Next sent id-1 (app load 2, and the step change was handled at 2); a lifter switch then sent id-2 (3) for the
    // same step, before id-1's refusal came back.
    // The switch's id-2 is counted at the step's count (2), as stepLoadsWithSwitchLoad records it.
    const stepLoads = stepLoadsWithSwitchLoad([{ id: 'id-2', seq: 3 }], [{ id: 'id-1', seq: 2 }], 2);
    expect(stepLoads).toEqual([
      { id: 'id-2', seq: 2 },
      { id: 'id-1', seq: 2 },
    ]);
    // id-2 answered first: nothing was shown, so there is nothing to clear; then the refusal is shown and kept.
    expect(stepLoadAnswerEffect(sent, 'id-2', null, stepLoads)).toBeNull();
    const shown = stepLoadAnswerEffect(refused, 'id-2', null, stepLoads);
    expect(shown).toEqual({ show: 'not loaded', untilStepChanges: true, sentAtSeq: 2 });
    // Kept from the step's count: the next step change (the last one handled at 2) clears it, as the switch's own
    // count (3) would not; so a refusal of the switch's own load (an AUTO step's) clears with it too.
    expect(stepChangeClearsStepLoadRefusal((shown as { sentAtSeq: number }).sentAtSeq, 2)).toBe(true);
    expect(stepChangeClearsStepLoadRefusal(3, 2)).toBe(false);
    expect(stepLoadAnswerEffect({ ...refused, id: 'id-2' }, 'id-2', null, stepLoads)).toEqual({
      show: 'not loaded',
      untilStepChanges: true,
      sentAtSeq: 2,
    });
    // The refusal answered first: id-2's 'sent' then gives 'clear', which the hook answers by showing the kept notice.
    expect(stepLoadAnswerEffect(sent, 'id-2', 'id-1', stepLoads)).toBe('clear');
    // A step the lifter has left: its loads are no longer the step shown's, the newest one either when the step
    // change sent none (a partner rotation: the list is emptied, id-1 stays the newest).
    expect(stepLoadAnswerEffect(refused, 'id-3', null, [{ id: 'id-3', seq: 4 }])).toBeNull();
    expect(stepLoadAnswerEffect(refused, 'id-1', null, [])).toBeNull();
    // Only AUTO_UNKNOWN: an older load's other answers stay out of date.
    const owed = { id: 'id-1', state: 'owed' as const, reason: 'ENGAGED' as const, message: 'owed' };
    expect(stepLoadAnswerEffect(owed, 'id-2', null, stepLoads)).toBeNull();
    const noMotor = { id: 'id-1', state: 'refused' as const, reason: 'NO_MOTOR' as const, message: 'no motor' };
    expect(stepLoadAnswerEffect(noMotor, 'id-2', null, stepLoads)).toBeNull();
  });

  it('wires the kept AUTO_UNKNOWN notice to the step it is about', () => {
    const hook = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    // Kept from the count its own load was sent at.
    expect(hook).toContain(
      'showMotorNotice(effect.show, status.id, effect.untilStepChanges === true, effect.sentAtSeq)'
    );
    // A step load counts as an app load (appLoadSeqRef), so a refusal that comes back before its step change is
    // handled is kept past it (stepChangeClearsStepLoadRefusal); each starts the step shown's list again.
    const branchStart = hook.indexOf('if (stepLoadsSupportedRef.current) {');
    expect(branchStart).toBeGreaterThan(-1);
    const stepLoadBranch = hook.slice(branchStart, hook.indexOf('return true;', branchStart));
    const counted = stepLoadBranch.indexOf('appLoadSeqRef.current += 1;');
    expect(counted).toBeGreaterThan(-1);
    expect(stepLoadBranch.indexOf('stepLoadsForStepRef.current = [\n          { id, seq: appLoadSeqRef.current,')).toBeGreaterThan(
      counted
    );
    // A lifter switch's weight adds the loads it followed, only when a step load went out, counted at the step's count.
    const switchUser = hook.slice(hook.indexOf('const switchUser = useCallback('), hook.indexOf('const updateUserPreferences'));
    const before = switchUser.indexOf('const sameStepLoads = stepLoadsForStepRef.current;');
    expect(before).toBeGreaterThan(-1);
    expect(before).toBeLessThan(switchUser.indexOf('const asked = sendStepIntent('));
    expect(switchUser).toContain('if (asked && stepLoadsForStepRef.current !== sameStepLoads) {');
    expect(switchUser).toMatch(
      /stepLoadsForStepRef\.current = stepLoadsWithSwitchLoad\(\s*stepLoadsForStepRef\.current,\s*sameStepLoads,\s*appLoadSeqAtStepChangeRef\.current\s*\);/
    );
    // A step change drops the loads sent before the one before it, a step change that sends none included.
    const effect = hook.indexOf('if (\n      motorNoticeStickyRef.current &&');
    const effectEnd = hook.indexOf('}, [stepKey, installedSteps]);', effect);
    expect(effect).toBeGreaterThan(-1);
    const stepChange = hook.slice(effect, effectEnd);
    const pruned = stepChange.indexOf('(load) => load.seq > appLoadSeqAtStepChangeRef.current');
    expect(pruned).toBeGreaterThan(-1);
    expect(pruned).toBeLessThan(stepChange.indexOf('appLoadSeqAtStepChangeRef.current = appLoadSeqRef.current;'));
    // A newer step load for the same step going out (a lifter switch's weight) leaves the kept notice shown.
    const answer = hook.slice(hook.indexOf("msg.type === 'step_load_status'"), hook.indexOf("msg.type === 'error'"));
    const clear = answer.slice(answer.indexOf("if (effect === 'clear') {"), answer.indexOf('} else if (effect) {'));
    expect(clear).toContain('setMotorNotice(motorNoticeStickyRef.current);');
    expect(clear).not.toContain('motorNoticeStickyRef.current = null');
  });
  it("tells the lifter to set the step themselves in a one-step routine, where going to the step again can't be done", () => {
    const step = {
      targetWeightLb: 45,
      mode: 'standard' as const,
      modifierPct: 0,
      autoWeight: true,
      exerciseId: 'ex-bench',
      targetReps: 8,
    };
    // Marked as the routine's only step when sent, and never sent to the kiosk
    const oneStep = routineStepLoad(step, 1);
    expect(oneStep.auto).toEqual({ exerciseId: 'ex-bench', targetReps: 8, oneStepRoutine: true });
    expect(stepLoadMessage('id-1', 'u-alex', null, oneStep)).not.toHaveProperty('oneStepRoutine');
    expect(routineStepLoad(step, 3).auto).toEqual({ exerciseId: 'ex-bench', targetReps: 8 });
    const message =
      "The kiosk was still loading this lifter's AUTO weight, so this step's attachment and weight were not loaded. Go to the step again in a moment, or set them yourself before lifting.";
    const status = { id: 'id-1', state: 'refused' as const, reason: 'AUTO_UNKNOWN' as const, message };
    expect(stepLoadAnswerEffect(status, 'id-1', null, [{ id: 'id-1', seq: 1, oneStepRoutine: true }])).toEqual({
      show: AUTO_UNKNOWN_ONE_STEP,
      untilStepChanges: true,
      sentAtSeq: 1,
    });
    expect(AUTO_UNKNOWN_ONE_STEP).not.toMatch(/again/);
    // A load sent for a routine with another step keeps the kiosk's message
    expect(stepLoadAnswerEffect(status, 'id-1', null, [{ id: 'id-1', seq: 1 }])).toEqual({
      show: message,
      untilStepChanges: true,
      sentAtSeq: 1,
    });
    // The hook notes it on the load as sent, not from the routine shown when the answer comes back
    const hook = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    expect(hook).toContain('...(load?.auto?.oneStepRoutine ? { oneStepRoutine: true as const } : {})');
  });

  it('handles a step change in the commit that shows it, so a Next pressed right after keeps its own load', () => {
    // Next to B sends B's load (app load 1) and B is shown; Next to C is pressed before a passive effect for B would
    // have run, sending C's load (2). Handled in B's commit, B's step change counts up to 1, so C's step change keeps
    // C's load (2 > 1) and its AUTO_UNKNOWN refusal is shown. Handled after C's load went out, it would count up to 2,
    // and C's own load would be dropped as sent before C's step change.
    const hook = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    const effect = hook.indexOf('if (\n      motorNoticeStickyRef.current &&');
    expect(effect).toBeGreaterThan(-1);
    const opener = hook.lastIndexOf('Effect(() => {', effect);
    expect(hook.slice(opener - 'useLayout'.length, opener)).toBe('useLayout');
    expect(hook.indexOf('}, [stepKey, installedSteps]);', effect)).toBeGreaterThan(effect);
  });
});
