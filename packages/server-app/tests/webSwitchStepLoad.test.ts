import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  routineStepLoad,
  stepChangeClearsStepLoadRefusal,
  stepLoadAnswerEffect,
  stepLoadMessage,
  stepLoadsWithSwitchLoad,
  switchWeightStillDue,
  nextActiveLifterReport,
} from '../src/client/src/utils/motorCommands';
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
  it("loads the step's own load for the lifter picked, without reading their best again", () => {
    const body = callback('switchUser');
    expect(body).toMatch(/if \(currentStep\) \{\s*load = routineStepLoad\(currentStep\);\s*\} else \{/);
    // The best is read only in a free lift (the else branch).
    expect(body.indexOf('/api/prs/')).toBeGreaterThan(body.indexOf('load = routineStepLoad(currentStep);'));
    expect(body).toMatch(/sendStepIntent\(null, load, userId\)/);
    // The switch's step load joins the step's earlier loads, counted at the step's own count.
    expect(body).toMatch(
      /stepLoadsForStepRef\.current = stepLoadsWithSwitchLoad\(\s*stepLoadsForStepRef\.current,\s*sameStepLoads,\s*appLoadSeqAtStepChangeRef\.current\s*\);/
    );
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

  // Next sent step-1 (app load 3; that step change was handled at 3); a lifter switch then sent switch-1 (load 4).
  const stepSeq = 3;
  const stepLoads = stepLoadsWithSwitchLoad([{ id: 'switch-1', seq: 4 }], [{ id: 'step-1', seq: 3 }], stepSeq);
  const refused = { id: 'switch-1', state: 'refused' as const, reason: 'AUTO_UNKNOWN' as const, message: 'not known yet' };

  it("keeps a kiosk's AUTO_UNKNOWN refusal of the switch's load on screen until the next step change, and no longer", () => {
    // The switch's own load counts as the step's loads do.
    expect(stepLoads).toEqual([
      { id: 'switch-1', seq: 3 },
      { id: 'step-1', seq: 3 },
    ]);
    const effect = stepLoadAnswerEffect(refused, 'switch-1', null, stepLoads);
    expect(effect).toEqual({ show: 'not known yet', untilStepChanges: true, sentAtSeq: stepSeq });
    // The next step change (the one before it handled at 3) clears it; at the switch's own count (4) it would stay.
    expect(stepChangeClearsStepLoadRefusal(stepSeq, stepSeq)).toBe(true);
    expect(stepChangeClearsStepLoadRefusal(4, stepSeq)).toBe(false);
  });

  it("drops the switch's load with the step's on a step change that sends none (a partner rotation)", () => {
    // The step-change effect keeps only the loads sent since the step change before it.
    const afterRotation = stepLoads.filter((load) => load.seq > stepSeq);
    expect(afterRotation).toEqual([]);
    // A refusal of it coming back afterwards is about a step no longer shown: not shown.
    expect(stepLoadAnswerEffect(refused, 'switch-1', null, afterRotation)).toBeNull();
    const effectStart = hook.indexOf('if (\n      motorNoticeStickyRef.current &&');
    expect(effectStart).toBeGreaterThan(-1);
    const effect = hook.slice(effectStart, hook.indexOf('}, [stepKey, routineSteps]);', effectStart));
    expect(effect).toContain('(load) => load.seq > appLoadSeqAtStepChangeRef.current');
    expect(effect.indexOf('(load) => load.seq > appLoadSeqAtStepChangeRef.current')).toBeLessThan(
      effect.indexOf('appLoadSeqAtStepChangeRef.current = appLoadSeqRef.current;')
    );
  });

  // Alex was active (no change seen yet) when the switch picked Bea.
  const atSwitch = { userId: 'u-alex', changes: 0 };

  it('sends its weight while the server reports the lifter picked, or the switch not reported yet', () => {
    expect(switchWeightStillDue('u-bea', atSwitch, { userId: 'u-alex', changes: 0 })).toBe(true);
    expect(switchWeightStillDue('u-bea', atSwitch, { userId: 'u-bea', changes: 1 })).toBe(true);
    // Switching to the lifter already active.
    expect(switchWeightStillDue('u-bea', { userId: 'u-bea', changes: 3 }, { userId: 'u-bea', changes: 3 })).toBe(true);
  });

  it('sends no weight once the server reports a lifter another client picked since, also one changed back', () => {
    // On server-app the weight is a set_weight with no lifter: nothing else would turn it away.
    expect(switchWeightStillDue('u-bea', atSwitch, { userId: 'u-sam', changes: 1 })).toBe(false);
    expect(switchWeightStillDue('u-bea', atSwitch, { userId: null, changes: 1 })).toBe(false);
    // Another client picked Sam and then Alex again during the records read: Alex's weight isn't this switch's.
    expect(switchWeightStillDue('u-bea', atSwitch, { userId: 'u-alex', changes: 2 })).toBe(false);
  });

  it('counts each change of the lifter the server reports, keeping an id this client does not know yet', () => {
    const start = { userId: null, changes: 0 };
    const alex = nextActiveLifterReport(start, 'u-alex');
    expect(alex).toEqual({ userId: 'u-alex', changes: 1 });
    // The same lifter again (another field of the state changed): no change.
    expect(nextActiveLifterReport(alex, 'u-alex')).toBe(alex);
    // A lifter made on another client and not in this one's list yet: kept as reported, not the first lifter shown.
    const unknown = nextActiveLifterReport(alex, 'u-new');
    expect(unknown).toEqual({ userId: 'u-new', changes: 2 });
    expect(switchWeightStillDue('u-alex', alex, unknown)).toBe(false);
    expect(nextActiveLifterReport(unknown, undefined)).toEqual({ userId: null, changes: 3 });
  });

  it('checks the lifter the server reports as the switch goes out and again before its weight, a skip saying nothing', () => {
    const body = callback('switchUser');
    const captured = body.indexOf('const activeAtSwitch = reportedLifterRef.current;');
    expect(captured).toBeGreaterThan(-1);
    expect(captured).toBeLessThan(body.indexOf("sendWs({ type: 'set_active_user', userId });"));
    // In the send's own condition, after the records read: a skipped weight never reaches LOAD_NOT_SENT.
    const sendIf = body.indexOf('if (\n          load &&');
    expect(sendIf).toBeGreaterThan(body.indexOf('await refreshUserHistory(userId);'));
    const condition = body.slice(sendIf, body.indexOf('const sameStepLoads', sendIf));
    expect(condition).toContain('switchWeightStillDue(userId, activeAtSwitch, reportedLifterRef.current)');
    expect(body.indexOf('if (!asked) showMotorNotice(LOAD_NOT_SENT);')).toBeGreaterThan(
      body.indexOf('const asked = sendStepIntent(null, load, userId);')
    );
  });

  it('notes the lifter the server reports as each report comes in, not as it renders', () => {
    // A session_state is noted in its own handler, so a records read ending before the render still sees it.
    const handler = hook.slice(
      hook.indexOf("} else if (msg.type === 'session_state') {"),
      hook.indexOf("} else if (msg.type === 'workout_queued') {")
    );
    expect(handler).toMatch(
      /reportedLifterRef\.current = nextActiveLifterReport\(\s*reportedLifterRef\.current,\s*\(msg\.state as SharedSessionState \| undefined\)\?\.activeUserId\s*\);/
    );
    // So is /api/state's, and nothing else sets it (not the lifter shown, which falls back to the first).
    expect(hook).toContain(
      'reportedLifterRef.current = nextActiveLifterReport(reportedLifterRef.current, data.sessionState?.activeUserId);'
    );
    expect(hook.match(/reportedLifterRef\.current = /g)).toHaveLength(2);
  });
});
