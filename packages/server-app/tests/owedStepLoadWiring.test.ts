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
    const recorded = body.indexOf(
      'owedLoadEmptied(owedStepLoad.sent(accessory, load, workoutStartSeqRef.current, performance.now()));'
    );
    expect(recorded).toBeGreaterThanOrEqual(0);
    expect(body.indexOf('sendFlaggedStepLoad(ws, { accessory, load });')).toBeGreaterThan(recorded);
    // A kiosk's step_load never reaches the owed slot: the kiosk owes it itself.
    expect(send.slice(0, flagged)).not.toContain('owedStepLoad');
  });

  it('sends a delivery as the flagged attachment and weight only, never an enable', () => {
    const sender = callback('sendFlaggedStepLoad');
    const declared = sender.indexOf('accessoryDeclaration.stepAttachmentSent(accessory, liveAccessoryRef.current)');
    const loads = sender.indexOf(
      'for (const message of flaggedStepLoadMessages({ accessory, load })) ws.send(JSON.stringify(message));'
    );
    expect(declared).toBeGreaterThanOrEqual(0);
    expect(loads).toBeGreaterThan(declared);
    // Its only other sends are the declaration (expect_accessory): no weight on/off of any kind.
    expect(sender.split('ws.send(').length - 1).toBe(2);
    expect(sender).toContain('if (declaration) ws.send(JSON.stringify(declaration));');
    for (const command of ['enable_weight', 'toggle_weight', 'disable_weight', 'sendWs(']) {
      expect(sender).not.toContain(command);
    }
    expect(sender).toContain('lastLoadWasAppRef.current.set_accessory = true;');
    expect(sender).toContain('lastLoadWasAppRef.current.set_weight = true;');
    // The delivery goes out through it and nothing else.
    const telemetry = between('telemetry', 'daemon_status');
    const delivered = telemetry.slice(telemetry.indexOf("if (owed && 'deliver' in owed) {"));
    const body = delivered.slice(0, delivered.indexOf('} else if (owed'));
    expect(body).toContain('sendFlaggedStepLoad(ws, owed.deliver);');
    expect(body).not.toMatch(/ws\.send\(|sendWs\(|enable_weight|toggle_weight/);
  });

  it('owes only a weight-on refusal, for the step shown, and says it loads once the weight is off', () => {
    const error = between('error', 'session_state');
    const owe = error.indexOf('if (notice === STEP_LOAD_REFUSED_WEIGHT_ON) {');
    expect(owe).toBeGreaterThanOrEqual(0);
    const call = error.slice(owe, error.indexOf(');', owe)).replace(/\s+/g, ' ');
    expect(call).toContain(
      'owedStepLoad.refused( msg.command, msg.code, workoutStartSeqRef.current, performance.now(), messageSeq'
    );
    expect(error.slice(owe)).toContain("if (owed === 'owed') notice = STEP_LOAD_OWED_WEIGHT_ON;");
    // Already on the motor (a step that keeps the weight, refused anyway): nothing to load, nothing to tell.
    expect(error.slice(owe)).toContain("else if (owed === 'applied') notice = null;");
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
    // Counted per message received, so a frame only delivers what was refused before it came.
    expect(call).toContain('messageSeq');
    const onMessage = hook.indexOf('ws.onmessage = (event) => {');
    expect(hook.slice(onMessage, hook.indexOf('try {', onMessage))).toContain(
      'const messageSeq = ++wsMessageSeqRef.current;'
    );
    const delivered = telemetry.indexOf("if (owed && 'deliver' in owed) {");
    expect(delivered).toBeGreaterThan(frame);
    expect(telemetry.slice(delivered)).toContain('sendFlaggedStepLoad(ws, owed.deliver);');
    // It went out: the "loads once the weight is off" notice is cleared; a drop says it won't load.
    expect(telemetry.slice(delivered)).toContain('clearOwedNotice();');
    expect(telemetry.slice(delivered)).toContain("owedLoadDropped(true, owed.dropped === 'link');");
    // Part of it was dropped since (a lifter change, someone set it): the lifter is told not all of it loads.
    const partial = telemetry.indexOf('if (owed.partial) {', delivered);
    expect(partial).toBeGreaterThan(delivered);
    const partialBody = telemetry.slice(partial, telemetry.indexOf('} else {', partial));
    expect(partialBody).toContain('owedLoadDropped(true, false);');
  });

  it("drops it when the server's daemon link is down or dropped unseen, and when this socket closes", () => {
    const status = between('daemon_status', 'accessory_expectation');
    const down = status.indexOf('} else {');
    const missed = status.indexOf('if (missedDaemonLinkDrop(daemonLinkIdRef.current, msg.daemonLinkId)) {');
    expect(missed).toBeGreaterThanOrEqual(0);
    expect(status.slice(missed, down)).toContain('owedLoadDropped(owedStepLoad.clear(), true);');
    expect(status.slice(down)).toContain('owedLoadDropped(owedStepLoad.clear(), true);');
    const close = hook.indexOf('ws.onclose = () => {');
    expect(hook.slice(close, hook.indexOf('};', close))).toContain('owedLoadDropped(owedStepLoad.clear(), false);');
  });

  it("clears the owed notice once nothing is owed and nothing went wrong, keeping a passing notice's timer", () => {
    // Emptied: cleanly (its notice goes) or after a part was dropped (the lifter is told not all of it loaded).
    const emptied = callback('owedLoadEmptied');
    expect(emptied).toContain("if (how === 'partial') owedLoadDropped(true, false);");
    expect(emptied).toContain("else if (how === 'clean') clearOwedNotice();");
    const clear = callback('clearOwedNotice');
    expect(clear).toContain('if (motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;');
    expect(clear).toContain('motorNoticeStickyRef.current = null;');
    expect(clear).toContain('if (!motorNoticeTimerRef.current) setMotorNotice(null);');
  });

  it('cancels the part the lifter picks themselves before it goes out, and its notice once nothing is owed', () => {
    const weight = callback('setWeight');
    const pickedWeight = weight.indexOf("owedLoadEmptied(owedStepLoad.lifterPicked('set_weight'));");
    expect(pickedWeight).toBeGreaterThanOrEqual(0);
    expect(pickedWeight).toBeLessThan(weight.indexOf('sendWs(setWeightMessage('));
    const accessory = callback('setAccessory');
    const picked = accessory.indexOf("owedLoadEmptied(owedStepLoad.lifterPicked('set_accessory'));");
    expect(picked).toBeGreaterThanOrEqual(0);
    expect(picked).toBeLessThan(accessory.indexOf('sendWs(setAccessoryMessage(accessory, true));'));
  });

  it('clears it when a finish leaves the workout, before the exercise attachment is asked for', () => {
    const finish = callback('completeWorkout');
    const cleared = finish.indexOf('owedStepLoad.clear();');
    expect(cleared).toBeGreaterThan(finish.indexOf('if (seq !== workoutStartSeqRef.current) return true;'));
    expect(cleared).toBeLessThan(finish.indexOf('sendStepIntent(activeExercise.accessory, null, lifterId)'));
  });

  it('drops the owed weight when the server names another lifter, as the message comes in', () => {
    // Compared with the lifter the server last named, not the one shown (that falls back to the first lifter).
    const session = between('session_state', 'workout_queued');
    const changed = session.indexOf("if (typeof nextLifter === 'string' && nextLifter !== sessionLifterRef.current) {");
    expect(changed).toBeGreaterThanOrEqual(0);
    const body = session.slice(changed, session.indexOf('}', changed));
    expect(body).toContain('sessionLifterRef.current = nextLifter;');
    expect(body).toContain('owedLoadEmptied(owedStepLoad.lifterChanged());');
    expect(session).not.toContain('activeUserIdRef');
    // Any other change of the named lifter (a bootstrap, say), once.
    const effect = hook.indexOf('if (sessionLifterRef.current === sessionLifter) return;');
    expect(effect).toBeGreaterThanOrEqual(0);
    const effectBody = hook.slice(effect, hook.indexOf('}, [', effect));
    expect(effectBody).toContain('sessionLifterRef.current = sessionLifter;');
    expect(effectBody).toContain('owedLoadEmptied(owedStepLoad.lifterChanged());');
    expect(hook).toContain('}, [sessionLifter, owedStepLoad, owedLoadEmptied]);');
    expect(hook).toContain('const sessionLifter = sessionState.activeUserId;');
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

  it('drops what is owed when another client finishes or replaces the workout, not on its own session changes', () => {
    // From the live session_state, in order, before the new session is taken as the one shown; not from a bootstrap
    // reply, which can be older.
    const state = between('session_state', 'workout_queued');
    const drop = state.indexOf(
      'sessionChangeDropsOwedLoad(sharedSessionIdRef.current, nextSessionId, ownSessionChangesRef.current)'
    );
    expect(drop).toBeGreaterThanOrEqual(0);
    expect(state.indexOf('owedLoadDropped(owedStepLoad.clear(), false);', drop)).toBeGreaterThan(drop);
    expect(state.indexOf('applySharedSessionId(nextSessionId);')).toBeGreaterThan(drop);
    expect(callback('applySharedSessionId')).not.toContain('sessionChangeDropsOwedLoad');
    // Its own Start, Finish and Free Lift set's session: counted while out, and noted from the reply before the
    // counter drops (nothing is awaited between them for a Start or Finish, the note is inside the try for the set).
    const start = callback('startWorkoutTemplate');
    expect(start).toContain('ownSessionChangesRef.current.inFlight += 1;');
    expect(start).toContain('ownSessionChangesRef.current.inFlight -= 1;');
    const startNote = start.indexOf(
      "if (session?.id) noteOwnSession(ownSessionChangesRef.current, 'started', session.id);"
    );
    expect(startNote).toBeGreaterThan(start.indexOf('const session = body as WorkoutSession | null;'));
    expect(startNote).toBeLessThan(start.indexOf('sendStepIntent('));
    const finish = callback('completeWorkout');
    expect(finish).toContain('ownSessionChangesRef.current.inFlight += 1;');
    expect(finish).toContain('ownSessionChangesRef.current.inFlight -= 1;');
    expect(finish.indexOf("noteOwnSession(ownSessionChangesRef.current, 'finished', sessionId);")).toBeGreaterThan(
      finish.indexOf('completed = body as WorkoutSession | null;')
    );
    const log = callback('logCompletedSet');
    const counted = log.indexOf('ownSessionChangesRef.current.inFlight += 1;');
    const noted = log.indexOf("noteOwnSession(ownSessionChangesRef.current, 'started', sess.id);");
    const uncounted = log.indexOf('ownSessionChangesRef.current.inFlight -= 1;');
    expect(counted).toBeGreaterThanOrEqual(0);
    expect(noted).toBeGreaterThan(counted);
    expect(uncounted).toBeGreaterThan(noted);
    expect(log.slice(counted, uncounted)).toContain('} finally {');
  });

  it('clears the owed notice when someone else set all of what was owed', () => {
    const frame = between('telemetry', 'session_state');
    const satisfied = frame.indexOf("} else if (owed && 'satisfied' in owed) {");
    expect(satisfied).toBeGreaterThanOrEqual(0);
    expect(frame.slice(satisfied, frame.indexOf('} else if (owed) {', satisfied))).toContain('clearOwedNotice();');
  });

  it("replaces only the owed notice when what was owed is dropped, keeping a passing notice's timer", () => {
    const dropped = callback('owedLoadDropped');
    expect(dropped).toContain('if (!dropped || motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;');
    expect(dropped).toContain('linkLost ? STEP_LOAD_REFUSED_LINK_LOST : STEP_LOAD_REFUSED_WEIGHT_ON');
    expect(dropped).toContain('if (!motorNoticeTimerRef.current) setMotorNotice(notice);');
    expect(STEP_LOAD_OWED_WEIGHT_ON).not.toBe(STEP_LOAD_REFUSED_WEIGHT_ON);
  });
});
