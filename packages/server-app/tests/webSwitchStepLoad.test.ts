import fs from 'node:fs';
import path from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createLifterHistory, emptyHistory } from '../src/client/src/utils/lifterHistory';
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

/** switchUser's read of the lifter's records, which the switch's weight follows. */
const READ = 'await refreshUserHistory(userId).catch(() => undefined);';

/** The body of the hook's `const name = useCallback(` callback, up to its dependency list. */
function callback(name: string): string {
  const start = hook.indexOf(`const ${name} = useCallback(`);
  expect(start).toBeGreaterThanOrEqual(0);
  return hook.slice(start, hook.indexOf('\n    [', start));
}

/** The `{ ... }` block of the statement starting at `at` in `text`, braces included. */
function block(text: string, at: number): string {
  const open = text.indexOf('{', at);
  let depth = 0;
  for (let i = open; i < text.length; i += 1) {
    if (text[i] === '{') depth += 1;
    else if (text[i] === '}' && --depth === 0) return text.slice(open, i + 1);
  }
  throw new Error('unclosed block');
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
    expect(body).toMatch(/sendStepIntent\(null, load, userId, lifterSeq, undefined, records\)/);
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
    const effect = hook.slice(effectStart, hook.indexOf('}, [stepKey, installedSteps]);', effectStart));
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

  it('sends no weight once the lifter picked is reported again after another lifter (B, C, then B)', () => {
    // Bea (the switch's own report), Sam (another client), then Bea again: only the first is the switch's.
    expect(switchWeightStillDue('u-bea', atSwitch, { userId: 'u-bea', changes: 3 })).toBe(false);
    // Sam reported first, then Bea: the switch may have been taken over and given back; the weight stays unsent.
    expect(switchWeightStillDue('u-bea', atSwitch, { userId: 'u-bea', changes: 2 })).toBe(false);
    // Bea already active as the switch went out, then Sam and Bea again.
    expect(switchWeightStillDue('u-bea', { userId: 'u-bea', changes: 3 }, { userId: 'u-bea', changes: 5 })).toBe(false);
  });

  it("gives way to the lifter's own weight sent while the switch reads the records", () => {
    const body = callback('switchUser');
    const captured = body.indexOf('const manualWeightSeq = manualWeightSeqRef.current;');
    expect(captured).toBeGreaterThan(-1);
    expect(captured).toBeLessThan(body.indexOf(READ));
    const sendIf = body.indexOf('if (\n          load &&');
    const condition = body.slice(sendIf, body.indexOf('const sameStepLoads', sendIf));
    expect(condition).toContain('manualWeightSeq === manualWeightSeqRef.current &&');
    // Counted where the lifter's own weight goes out: setWeight (twice: an off-Tonal move's lowest weight, then any
    // other), and setCoachWeight (a coach weight the lifter tapped), send it through sendWs, and nothing else sends a
    // set_weight there (the app's own loads go out through sendStepIntent).
    const sendWsAt = hook.indexOf('const sendWs = useCallback(');
    const sendWs = hook.slice(sendWsAt, hook.indexOf('}, []);', sendWsAt));
    expect(sendWs).toContain("if (payload.type === 'set_weight') manualWeightSeqRef.current += 1;");
    expect(callback('setWeight')).toContain('sendWs(setWeightMessage(weightLb, profile, modifierPct));');
    expect(callback('setCoachWeight')).toContain('sendWs(setWeightMessage(weightLb, profile, modifierPct, true));');
    expect(callback('setWeight')).toContain("sendWs(setWeightMessage(OFF_TONAL_WEIGHT_LB, 'standard', 0, true));");
    expect(hook.match(/sendWs\(setWeightMessage\(/g)).toHaveLength(3);
    expect(callback('sendStepIntent')).not.toContain('sendWs(');
  });

  it('gives way to a workout another client starts or ends during the records read, also one changed back', () => {
    const body = callback('switchUser');
    const captured = body.indexOf('const sessionChangesAtSwitch = sharedSessionChangesRef.current;');
    expect(captured).toBeGreaterThan(-1);
    expect(captured).toBeLessThan(body.indexOf(READ));
    const sendIf = body.indexOf('if (\n          load &&');
    const condition = body.slice(sendIf, body.indexOf('const sameStepLoads', sendIf));
    expect(condition).toContain('sessionChangesAtSwitch === sharedSessionChangesRef.current &&');
    // Each change of the shared session is counted where it is applied (a session_state as it comes in, or
    // /api/state), so a workout started and ended, or a session changed and back, still counts.
    const apply = callback('applySharedSessionId');
    expect(apply).toContain(
      'if ((nextSessionId ?? null) !== sharedSessionIdRef.current) sharedSessionChangesRef.current += 1;'
    );
    expect(apply.indexOf('sharedSessionChangesRef.current += 1')).toBeLessThan(
      apply.indexOf('sharedSessionIdRef.current = nextSessionId ?? null;')
    );
    const handler = hook.slice(
      hook.indexOf("} else if (msg.type === 'session_state') {"),
      hook.indexOf("} else if (msg.type === 'workout_queued') {")
    );
    expect(handler).toContain('applySharedSessionId(');
    expect(hook.match(/sharedSessionChangesRef\.current \+= 1/g)).toHaveLength(1);
  });

  it("sends the switch's weight even if the lifter's records fail to load", () => {
    // A routine step's load needs none of the records; the read only orders it after the switch on a kiosk.
    const body = callback('switchUser');
    expect(body).toContain(READ);
    expect(body).not.toContain('await refreshUserHistory(userId);');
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
    expect(sendIf).toBeGreaterThan(body.indexOf(READ));
    const condition = body.slice(sendIf, body.indexOf('const sameStepLoads', sendIf));
    expect(condition).toContain('switchWeightStillDue(userId, activeAtSwitch, reportedLifterRef.current)');
    expect(body.indexOf('if (!asked) showMotorNotice(LOAD_NOT_SENT);')).toBeGreaterThan(
      body.indexOf('const asked = sendStepIntent(null, load, userId, lifterSeq, undefined, records);')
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
    // So is /api/state's, unless a session_state reported a change while it loaded (that one is newer), and nothing
    // else sets it (not the lifter shown, which falls back to the first).
    const bootstrap = callback('refreshBootstrap');
    expect(bootstrap.indexOf('const reportedLifterAtStart = reportedLifterRef.current;')).toBeLessThan(
      bootstrap.indexOf("await fetch('/api/state'")
    );
    expect(bootstrap).toMatch(
      /if \(reportedLifterRef\.current === reportedLifterAtStart\) \{\s*reportedLifterRef\.current = nextActiveLifterReport\(reportedLifterRef\.current, data\.sessionState\?\.activeUserId\);\s*\}/
    );
    expect(hook.match(/reportedLifterRef\.current = /g)).toHaveLength(2);
  });

  it('keeps a snapshot older than a session_state that came while it loaded from moving the lifter reported, also one repeating the lifter noted', () => {
    // A session_state that repeats the lifter already noted (another field changed) leaves the report as it was, so
    // the report alone can't tell that a newer state came: the server moved from Blair to Alex while /api/state
    // loaded, Alex was already noted, and the snapshot still says Blair.
    const alex = nextActiveLifterReport({ userId: null, changes: 0 }, 'u-alex');
    expect(nextActiveLifterReport(alex, 'u-alex')).toBe(alex);
    // So /api/state's lifter is noted only with its session, which applies only if no session_state came since
    // (each one counts itself before it notes its lifter).
    const handler = hook.slice(
      hook.indexOf("} else if (msg.type === 'session_state') {"),
      hook.indexOf("} else if (msg.type === 'workout_queued') {")
    );
    expect(handler.indexOf('sessionStateWsSeqRef.current += 1;')).toBeGreaterThan(-1);
    expect(handler.indexOf('sessionStateWsSeqRef.current += 1;')).toBeLessThan(handler.indexOf('reportedLifterRef.current ='));
    const bootstrap = callback('refreshBootstrap');
    expect(bootstrap.indexOf('const sessionStateSeqAtStart = sessionStateWsSeqRef.current;')).toBeLessThan(
      bootstrap.indexOf("await fetch('/api/state'")
    );
    const guardAt = bootstrap.indexOf('if (sessionStateWsSeqRef.current === sessionStateSeqAtStart) {');
    expect(guardAt).toBeGreaterThan(-1);
    const guarded = block(bootstrap, guardAt);
    expect(guarded).toContain('setSessionState(data.sessionState);');
    expect(guarded).toMatch(
      /if \(reportedLifterRef\.current === reportedLifterAtStart\) \{\s*reportedLifterRef\.current = nextActiveLifterReport\(reportedLifterRef\.current, data\.sessionState\?\.activeUserId\);\s*\}/
    );
  });
});

describe('profile selection before choosing a Free Lift exercise', () => {
  afterEach(() => { vi.unstubAllGlobals(); });

  const record = (userId: string, maxWeightLb: number) => ({ userId, maxWeightLb, exerciseId: 'bench' });
  function setup() {
    let visible = emptyHistory;
    const reader = createLifterHistory(value => { visible = value; });
    const fetchRows = vi.fn(async (url: string) => Response.json(
      url.includes('/prs/') ? [record('alex', 100)] : [{ userId: 'alex', id: 'first' }]
    ));
    vi.stubGlobal('fetch', fetchRows);
    reader.choose('alex');
    return { reader, visible: () => visible, fetchRows };
  }

  it('keeps only failed fields for the current lifter and accepts successful empty reads', async () => {
    const { reader, visible, fetchRows } = setup();
    await reader.refresh('alex');
    const loaded = visible();
    fetchRows.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(new Response(null, { status: 503 }));
    expect(await reader.refresh('alex')).toBeUndefined();
    expect(visible()).toEqual(loaded);
    fetchRows.mockResolvedValueOnce(Response.json([])).mockRejectedValueOnce(new Error('offline'));
    await reader.refresh('alex');
    expect(visible()).toEqual({ ...loaded, records: [] });
    fetchRows.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(Response.json([]));
    await reader.refresh('alex');
    expect(visible()).toEqual({ userId: 'alex', records: [], sessions: [] });
  });

  it('clears immediately, ignores late reads, and accepts only the new lifter’s rows on retry', async () => {
    const { reader, visible, fetchRows } = setup();
    await reader.refresh('alex');
    expect(visible().records[0].maxWeightLb).toBe(100);
    let finish!: (response: Response) => void;
    fetchRows.mockImplementationOnce(() => new Promise<Response>(resolve => { finish = resolve; }));
    const pending = reader.refresh('alex');
    reader.choose('bea');
    expect(visible()).toEqual(emptyHistory);
    fetchRows.mockRejectedValueOnce(new Error('offline'));
    await reader.refresh('bea');
    expect(visible().records).toEqual([]);
    expect(visible().sessions).toEqual([]);
    fetchRows.mockResolvedValueOnce(Response.json([record('alex', 100), record('bea', 20)]));
    await reader.refresh('bea');
    finish(Response.json([record('alex', 100)]));
    expect(await pending).toBeUndefined();
    expect(visible().records).toEqual([record('bea', 20)]);
    expect(await reader.refresh('alex')).toBeUndefined();
    expect(visible().userId).toBe('bea');
  });

  it('refreshes the returning profile even if both server changes arrive before a render', async () => {
    expect(callback('sessionLifterSeen')).toMatch(
      /const changed = next !== chosenLifterRef.current;\s+lifterChosen\(next\);[^;]+if \(changed && next\) void refreshUserHistory\(next\);/
    );
    const { reader, visible, fetchRows } = setup();
    await reader.refresh('alex');
    let finish!: (response: Response) => void;
    fetchRows.mockImplementationOnce(() => new Promise<Response>(resolve => { finish = resolve; }));
    reader.choose('bea');
    const pending = reader.refresh('bea');
    reader.choose('alex');
    await reader.refresh('alex');
    finish(Response.json([record('bea', 20)]));
    await pending;
    expect(visible().records).toEqual([record('alex', 100)]);
    expect(visible().sessions[0].id).toBe('first');
  });

  it('rejects an earlier selection after a round trip and orders same-profile refreshes', async () => {
    const { reader, visible, fetchRows } = setup();
    const original = reader.refresh('alex');
    reader.choose('bea');
    reader.choose('alex');
    let finish!: (response: Response) => void;
    fetchRows.mockImplementationOnce(() => new Promise<Response>(resolve => { finish = resolve; }));
    const first = reader.refresh('alex');
    fetchRows.mockResolvedValueOnce(Response.json([record('alex', 40)]));
    await reader.refresh('alex');
    expect(await original).toBeUndefined();
    expect(visible().records).toEqual([record('alex', 40)]);
    finish(Response.json([record('alex', 100)]));
    expect(await first).toEqual([record('alex', 100)]);
    expect(visible().records).toEqual([record('alex', 40)]);
    expect(visible().sessions[0].id).toBe('first');
  });
});
