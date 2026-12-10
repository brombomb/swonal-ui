import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  isStepLoadRefusal,
  STEP_LOAD_OWED_WEIGHT_ON,
  STEP_LOAD_REFUSED_WEIGHT_ON,
} from '../src/client/src/utils/motorCommands';

// No React test harness: this pins how the hook wires OwedStepLoad (tests/owedStepLoad.test.ts covers its rules)
// from its source. On server-app a step's part refused because the weight is on is owed for the step shown, sent
// once on a live weight-off frame with the links up, and dropped on a link loss, a finish or the lifter's own pick.
const hook = fs
  .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
  .replace(/\r\n/g, '\n');

/** The source of the hook's top-level `const [name] = useCallback(...)`, up to the next top-level const. */
function callback(name: string): string {
  const start = hook.indexOf(`\n  const ${name} = useCallback(`);
  expect(start, `no ${name}`).toBeGreaterThanOrEqual(0);
  const end = hook.indexOf('\n  const ', start + 1);
  return hook.slice(start, end < 0 ? undefined : end);
}

/** The WebSocket handler's branch for [type], up to the branch that follows it ([next]). */
function between(type: string, next: string): string {
  const start = hook.indexOf(`if (msg.type === '${type}')`);
  expect(start, `no ${type} branch`).toBeGreaterThanOrEqual(0);
  const end = hook.indexOf(`msg.type === '${next}'`, start);
  expect(end, `no ${next} branch after ${type}`).toBeGreaterThan(start);
  return hook.slice(start, end);
}

describe('the web client owes a step load refused while the weight is on (server-app)', () => {
  it('records each flagged step load for the step shown, and sends it through the shared flagged sender', () => {
    const send = callback('sendStepIntent');
    const flagged = send.indexOf('// server-app or an older kiosk');
    expect(flagged).toBeGreaterThanOrEqual(0);
    const body = send.slice(flagged);
    const recorded = body.indexOf('owedStepLoad.sent(accessory, load, workoutStartSeqRef.current);');
    expect(recorded).toBeGreaterThanOrEqual(0);
    expect(body.indexOf('sendFlaggedStepLoad(ws, { accessory, load });')).toBeGreaterThan(recorded);
    // A kiosk's step_load never reaches the owed slot: the kiosk owes it itself.
    expect(send.slice(0, flagged)).not.toContain('owedStepLoad');
  });

  it('sends a delivery flagged require_disengaged, attachment (with its declaration) before weight', () => {
    const sender = callback('sendFlaggedStepLoad');
    const declared = sender.indexOf('accessoryDeclaration.stepAttachmentSent(accessory, liveAccessoryRef.current)');
    const attachment = sender.indexOf('setAccessoryMessage(accessory, true)');
    const weight = sender.indexOf('setWeightMessage(load.weightLb, load.mode, load.modifierPct, true)');
    expect(declared).toBeGreaterThanOrEqual(0);
    expect(attachment).toBeGreaterThan(declared);
    expect(weight).toBeGreaterThan(attachment);
    expect(sender).toContain('lastLoadWasAppRef.current.set_accessory = true;');
    expect(sender).toContain('lastLoadWasAppRef.current.set_weight = true;');
  });

  it('owes only a weight-on refusal, for the step shown, and says it loads once the weight is off', () => {
    const error = between('error', 'session_state');
    const owe = error.indexOf('notice === STEP_LOAD_REFUSED_WEIGHT_ON &&');
    expect(owe).toBeGreaterThanOrEqual(0);
    expect(error.slice(owe)).toContain(
      'owedStepLoad.refused(msg.command, msg.code, workoutStartSeqRef.current, performance.now())'
    );
    expect(error.slice(owe)).toContain('notice = STEP_LOAD_OWED_WEIGHT_ON;');
    // Kept until the step changes or it goes out, and the refused attachment is still declared meanwhile.
    expect(isStepLoadRefusal(STEP_LOAD_OWED_WEIGHT_ON)).toBe(true);
    expect(error.indexOf('showMotorNotice(notice, null, isStepLoadRefusal(notice));')).toBeGreaterThan(owe);
    expect(error).toContain('accessoryDeclaration.stepAttachmentRefused(liveAccessoryRef.current)');
  });

  it('drops what is owed on any link-lost refusal', () => {
    const error = between('error', 'session_state');
    const linkLost = error.indexOf(
      "if (msg.code === 'LINK_LOST' && (msg.command === 'set_weight' || msg.command === 'set_accessory')) {"
    );
    expect(linkLost).toBeGreaterThanOrEqual(0);
    const body = error.slice(linkLost, error.indexOf('}', linkLost));
    expect(body).toContain('owedLoadDropped(owedStepLoad.clear(), true);');
  });

  it('delivers only from a live frame, for the step shown, with this socket and the daemon link up', () => {
    const telemetry = between('telemetry', 'daemon_status');
    const live = telemetry.indexOf('if (!frame.snapshot) {');
    const frame = telemetry.indexOf('owedStepLoad.frame(');
    expect(live).toBeGreaterThanOrEqual(0);
    expect(frame).toBeGreaterThan(live);
    const call = telemetry.slice(frame, telemetry.indexOf(');', frame));
    expect(call).toContain('workoutStartSeqRef.current');
    expect(call).toContain('declarationLinkUpRef.current && ws.readyState === WebSocket.OPEN');
    const delivered = telemetry.indexOf("if (owed && 'deliver' in owed) {");
    expect(delivered).toBeGreaterThan(frame);
    expect(telemetry.slice(delivered)).toContain('sendFlaggedStepLoad(ws, owed.deliver);');
    // It went out: the "loads once the weight is off" notice is cleared; a drop says it won't load.
    expect(telemetry.slice(delivered)).toContain('if (motorNoticeStickyRef.current === STEP_LOAD_OWED_WEIGHT_ON) {');
    expect(telemetry.slice(delivered)).toContain("owedLoadDropped(true, owed.dropped === 'link');");
  });

  it("drops it when the server's daemon link is down or dropped unseen, and when this socket closes", () => {
    const status = between('daemon_status', 'accessory_expectation');
    const down = status.indexOf('} else {');
    const missed = status.indexOf('if (missedDaemonLinkDrop(daemonLinkIdRef.current, msg.daemonLinkId)) {');
    expect(missed).toBeGreaterThanOrEqual(0);
    expect(status.slice(missed, down)).toContain('owedLoadDropped(owedStepLoad.clear(), true);');
    expect(status.slice(down)).toContain('owedLoadDropped(owedStepLoad.clear(), true);');
    const close = hook.indexOf('ws.onclose = () => {');
    expect(hook.slice(close, hook.indexOf('};', close))).toContain('owedLoadDropped(owedStepLoad.clear(), true);');
  });

  it("cancels the part the lifter picks themselves, before their pick goes out", () => {
    const weight = callback('setWeight');
    expect(weight.indexOf("owedLoadDropped(owedStepLoad.lifterPicked('set_weight'), false);")).toBeLessThan(
      weight.indexOf('sendWs(setWeightMessage(')
    );
    expect(weight.indexOf("owedStepLoad.lifterPicked('set_weight')")).toBeGreaterThanOrEqual(0);
    const accessory = callback('setAccessory');
    const picked = accessory.indexOf("owedLoadDropped(owedStepLoad.lifterPicked('set_accessory'), false);");
    expect(picked).toBeGreaterThanOrEqual(0);
    expect(picked).toBeLessThan(accessory.indexOf('sendWs(setAccessoryMessage(accessory, true));'));
  });

  it('clears it when a finish leaves the workout, before the exercise attachment is asked for', () => {
    const finish = callback('completeWorkout');
    const cleared = finish.indexOf('owedStepLoad.clear();');
    expect(cleared).toBeGreaterThan(finish.indexOf('if (seq !== workoutStartSeqRef.current) return true;'));
    expect(cleared).toBeLessThan(finish.indexOf('sendStepIntent(activeExercise.accessory, null, lifterId)'));
  });

  it("drops the owed weight when another lifter becomes active", () => {
    expect(hook).toContain('owedLoadDropped(owedStepLoad.lifterChanged(), false);');
    expect(hook).toContain('}, [activeUserIdForOwed, owedStepLoad, owedLoadDropped]);');
  });

  it('bumps workoutStartSeqRef before every step change sends its load, and not on a lifter switch', () => {
    expect(callback('switchUser')).not.toMatch(/workoutStartSeqRef\.current\s*(\+=|=[^=])|\+\+workoutStartSeqRef/);
    const stepChanges = [
      'stepRoutine',
      'selectFreeExercise',
      'startWorkoutTemplate',
      'logCompletedSet',
      'completeWorkout',
    ];
    for (const name of stepChanges) {
      const body = callback(name);
      const bumps = [...body.matchAll(/workoutStartSeqRef\.current \+= 1;|\+\+workoutStartSeqRef\.current/g)].map(
        (m) => m.index ?? -1
      );
      const sends = [...body.matchAll(/sendStepIntent\(/g)].map((m) => m.index ?? -1);
      expect(sends.length, name).toBeGreaterThan(0);
      for (const send of sends) expect(bumps.some((bump) => bump < send), name).toBe(true);
    }
  });

  it("replaces only the owed notice when what was owed is dropped, keeping a passing notice's timer", () => {
    const dropped = callback('owedLoadDropped');
    expect(dropped).toContain('if (!dropped || motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;');
    expect(dropped).toContain('linkLost ? STEP_LOAD_REFUSED_LINK_LOST : STEP_LOAD_REFUSED_WEIGHT_ON');
    expect(dropped).toContain('if (!motorNoticeTimerRef.current) setMotorNotice(notice);');
    expect(STEP_LOAD_OWED_WEIGHT_ON).not.toBe(STEP_LOAD_REFUSED_WEIGHT_ON);
  });
});
