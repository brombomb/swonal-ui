import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  isStepLoadRefusal,
  STEP_LOAD_NOT_LOADED,
  STEP_LOAD_OWED_WEIGHT_ON,
  STEP_LOAD_REFUSED_WEIGHT_ON,
  STEP_LOAD_UNCONFIRMED,
  STEP_LOAD_UNCONFIRMED_REFUSED,
  isUnconfirmedLoadNotice,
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

/** The WebSocket effect's owedLoadReading: what a live reading of the command daemon does to the owed load. */
function reading(): string {
  const start = hook.indexOf('const owedLoadReading = (reading: OwedLoadFrame, messageSeq: number) => {');
  expect(start, 'no owedLoadReading').toBeGreaterThanOrEqual(0);
  return hook.slice(start, hook.indexOf('\n      };\n', start));
}

/** The WebSocket effect's owedLoadEnded: what a reading's or a load_applied's result does to the lifter's notice. */
function ended(): string {
  const start = hook.indexOf('const owedLoadEnded = (owed: OwedFrameResult, confirmed = false) => {');
  expect(start, 'no owedLoadEnded').toBeGreaterThanOrEqual(0);
  return hook.slice(start, hook.indexOf('\n      };\n', start));
}

describe('the web client owes a step load refused while the weight is on (server-app)', () => {
  it('records each flagged step load for the step shown, and sends it through the shared flagged sender', () => {
    const send = callback('sendStepIntent');
    const flagged = send.indexOf('// server-app or an older kiosk');
    expect(flagged).toBeGreaterThanOrEqual(0);
    const body = send.slice(flagged);
    const recorded = body.indexOf(
      'owedLoadEmptied(owedStepLoad.sent(accessory, sentLoad, workoutStartSeqRef.current, performance.now()));'
    );
    expect(recorded).toBeGreaterThanOrEqual(0);
    expect(body.indexOf('sendFlaggedStepLoad(ws, { accessory, load: sentLoad });')).toBeGreaterThan(recorded);
    // A kiosk's step_load never reaches the owed slot: the kiosk owes it itself.
    expect(send.slice(0, flagged)).not.toContain('owedStepLoad');
  });

  it('sends a delivery as the flagged attachment and weight only, never an enable', () => {
    const sender = callback('sendFlaggedStepLoad');
    const declared = sender.indexOf('accessoryDeclaration.stepAttachmentSent(accessory)');
    const loads = sender.indexOf(
      'for (const message of flaggedStepLoadMessages({ accessory, load }, requests)) ws.send(JSON.stringify(message));'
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
    const owedReading = reading();
    const delivered = owedReading.slice(owedReading.indexOf("if (owed && 'deliver' in owed) {"));
    const body = delivered.slice(0, delivered.indexOf('return;'));
    // Each part names its request, which the daemon's load_applied echoes.
    expect(body).toContain('sendFlaggedStepLoad(ws, owed.deliver, owed.requests);');
    expect(body).not.toMatch(/ws\.send\(|sendWs\(|enable_weight|toggle_weight/);
  });

  it('owes only a weight-on refusal, for the step shown, and says it loads once the weight is off', () => {
    const error = between('error', 'session_state');
    // Only with a daemon link id: an older kiosk serving the page sends none, and none of its readings count
    // (isCommandDaemonReading), so the refusal keeps its set-it-yourself notice and nothing is owed. And only with a
    // daemon that answers loads (load_acks), which honours require_disengaged: a delivery is never sent to one that
    // may ignore the flag.
    const condition =
      'if ( notice === STEP_LOAD_REFUSED_WEIGHT_ON && daemonLinkIdRef.current !== null && owedStepLoad.answersLoads ) {';
    const flat = error.replace(/\s+/g, ' ');
    expect(flat).toContain(condition);
    const owe = error.indexOf('owedStepLoad.answersLoads');
    expect(owe).toBeGreaterThanOrEqual(0);
    expect(error.indexOf('owedStepLoad.refused(')).toBeGreaterThan(owe);
    expect(error.match(/owedStepLoad\.refused\(/g)).toHaveLength(1);
    const call = error.slice(owe, error.indexOf(');', owe)).replace(/\s+/g, ' ');
    expect(call).toContain(
      'owedStepLoad.refused( msg.command, msg.code, workoutStartSeqRef.current, performance.now(), messageSeq'
    );
    expect(error.slice(owe)).toContain("if (owed === 'owed') notice = STEP_LOAD_OWED_WEIGHT_ON;");
    // Only a frame shows it on the motor (a step that keeps the weight, refused anyway, or someone else's write):
    // nothing to load, but the lifter is told to check the weight, kept as a delivery's unconfirmed notice is.
    expect(error.indexOf("else if (owed === 'unconfirmed') notice = STEP_LOAD_UNCONFIRMED_REFUSED;")).toBeGreaterThan(
      owe
    );
    expect(isUnconfirmedLoadNotice(STEP_LOAD_UNCONFIRMED_REFUSED)).toBe(true);
    expect(isStepLoadRefusal(STEP_LOAD_UNCONFIRMED_REFUSED)).toBe(false);
    // Its own load_applied answered it, or its wait ends with the delivery's: nothing more to tell now.
    expect(error.slice(owe)).toContain("else if (owed === 'applied') {");
    // Kept until the step changes or it goes out, and the refused attachment is still declared meanwhile.
    expect(isStepLoadRefusal(STEP_LOAD_OWED_WEIGHT_ON)).toBe(true);
    expect(
      error.indexOf(
        'showMotorNotice(notice, null, isStepLoadRefusal(notice) || isUnconfirmedLoadNotice(notice));'
      )
    ).toBeGreaterThan(owe);
    expect(error).toContain('accessoryDeclaration.stepAttachmentRefused()');
  });

  it("tells the lifter to set a delivery the motor didn't take for another reason than the weight being on", () => {
    const error = between('error', 'session_state');
    // Another code than ENGAGED or LINK_LOST, unmarked (not someone else's command), on a load command or on none
    // (the daemon's error for a weight outside its bounds names no command): the delivery awaiting it failed.
    const other = error.indexOf("const otherError = msg.code !== 'ENGAGED' && msg.code !== 'LINK_LOST';");
    expect(other).toBeGreaterThanOrEqual(0);
    const body = error.slice(other, error.indexOf('let notice = refusalNotice(', other)).replace(/\s+/g, ' ');
    expect(body).toContain('if (otherError && msg.origin === undefined) {');
    expect(body).toContain(
      "const part = msg.command === 'set_weight' || msg.command === 'set_accessory' ? msg.command : null;"
    );
    expect(body).toContain(
      '(part !== null || msg.command === undefined) && owedStepLoad.deliveryFailed(part, workoutStartSeqRef.current, performance.now())'
    );
    expect(body).toContain('owedLoadFailed();');
    expect(hook.match(/owedStepLoad\.deliveryFailed\(/g)).toHaveLength(1);
    // It replaces only the owed notice, with one that says it didn't load and to set it, kept until the step changes.
    const failed = callback('owedLoadFailed');
    expect(failed).toContain('if (motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;');
    expect(failed).toContain('motorNoticeStickyRef.current = STEP_LOAD_NOT_LOADED;');
    expect(failed).toContain('if (!motorNoticeTimerRef.current) setMotorNotice(STEP_LOAD_NOT_LOADED);');
    expect(isStepLoadRefusal(STEP_LOAD_NOT_LOADED)).toBe(true);
    expect(STEP_LOAD_NOT_LOADED).toMatch(/Set them yourself/);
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
    // Only the command daemon's own live frame, or its daemon_decision while a paired kiosk's frames are shown.
    const branch = between('telemetry', 'daemon_decision');
    const live = branch.indexOf('if (!frame.snapshot) {');
    const gated = branch.indexOf(
      'if (isCommandDaemonReading(frame, daemonLinkIdRef.current)) owedLoadReading(frame, messageSeq);'
    );
    expect(live).toBeGreaterThanOrEqual(0);
    expect(gated).toBeGreaterThan(live);
    expect(branch.match(/owedLoadReading\(|owedStepLoad\.frame\(/g)).toHaveLength(1);
    const decision = between('daemon_decision', 'daemon_status');
    expect(decision).toContain(
      'if (isCommandDaemonReading(msg, daemonLinkIdRef.current)) owedLoadReading(msg, messageSeq);'
    );
    expect(hook.match(/owedStepLoad\.frame\(/g)).toHaveLength(1);
    const telemetry = reading();
    const frame = telemetry.indexOf('owedStepLoad.frame(');
    expect(frame).toBeGreaterThanOrEqual(0);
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
    const deliverEnd = telemetry.indexOf('return;', delivered);
    expect(deliverEnd).toBeGreaterThan(delivered);
    const deliverBody = telemetry.slice(delivered, deliverEnd);
    expect(deliverBody).toContain('sendFlaggedStepLoad(ws, owed.deliver, owed.requests);');
    // Part of it was dropped since (a lifter change, someone set it): the lifter is told not all of it loads.
    expect(deliverBody).toContain('if (owed.partial) owedLoadDropped(true, false);');
    // Sent, not loaded yet: the "loads once the weight is off" notice stays until it loaded (the daemon may still
    // refuse it), and only then goes.
    expect(deliverBody).not.toContain('clearOwedNotice();');
    expect(telemetry.slice(deliverEnd)).toContain('owedLoadEnded(owed);');
    const end = ended();
    const shown = end.indexOf("if (owed && 'delivered' in owed) {");
    expect(shown).toBeGreaterThanOrEqual(0);
    // Loaded: its notice goes. Only a load_applied's (confirmed) also clears an earlier unconfirmed one.
    const deliveredBody = end.slice(shown, end.indexOf('} else if (owed', shown + 1));
    expect(deliveredBody).toContain('if (confirmed) owedLoadConfirmed();');
    expect(deliveredBody).toContain('else clearOwedNotice();');
    // A drop says it won't load.
    expect(end).toContain("} else if (owed && 'dropped' in owed) {");
    expect(end).toContain("owedLoadDropped(true, owed.dropped === 'link');");
  });

  it("says at once how an 'applied' refusal ended a delivery's wait", () => {
    const error = between('error', 'session_state');
    const applied = error.indexOf("else if (owed === 'applied') {");
    expect(applied).toBeGreaterThanOrEqual(0);
    const body = error.slice(applied, error.indexOf('}', applied));
    expect(body).toContain('notice = null;');
    expect(body).toContain('owedLoadEnded(owedStepLoad.takeRefusalEnd());');
    expect(hook.match(/owedStepLoad\.takeRefusalEnd\(/g)).toHaveLength(1);
  });

  it("takes the daemon's load_applied as a delivery's part loading, and nothing else does", () => {
    const applied = between('load_applied', 'daemon_decision');
    expect(applied).toContain('owedLoadEnded(owedStepLoad.applied(msg.command, msg.request), true);');
    // Nothing else confirms a delivery: every other end of a wait is reported unconfirmed (no second argument).
    expect(hook.match(/owedLoadEnded\([^;]*, true\);/g)).toHaveLength(1);
    expect(hook.match(/owedStepLoad\.applied\(/g)).toHaveLength(1);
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
    // Before the lifter's own weight goes out (an off-Tonal move's lowest weight, sent before it, cancels nothing:
    // a step weight owed there is that lowest weight too).
    expect(pickedWeight).toBeLessThan(weight.indexOf('sendWs(setWeightMessage(weightLb, profile, modifierPct));'));
    const accessory = callback('setAccessory');
    const picked = accessory.indexOf("owedLoadEmptied(owedStepLoad.lifterPicked('set_accessory'));");
    expect(picked).toBeGreaterThanOrEqual(0);
    expect(picked).toBeLessThan(accessory.indexOf('sendWs(setAccessoryMessage(accessory, true));'));
  });

  it('clears it when a finish leaves the workout, before the exercise attachment is asked for', () => {
    const finish = callback('completeWorkout');
    const cleared = finish.indexOf('owedStepLoad.clear();');
    expect(cleared).toBeGreaterThan(finish.indexOf('if (seq !== workoutStartSeqRef.current) return true;'));
    expect(cleared).toBeLessThan(finish.indexOf('sendStepIntent(activeExercise.accessory, null, lifterId, undefined, null)'));
  });

  it('drops the owed weight when the server names another lifter, as the message comes in', () => {
    // Compared with the lifter the server last named, not the one shown (that falls back to the first lifter).
    const session = between('session_state', 'workout_queued');
    expect(session).toContain('sessionLifterSeen((msg.state as SharedSessionState | undefined)?.activeUserId);');
    // Before the state is committed (setSessionState), so no frame handled ahead of the render can send it.
    expect(session.indexOf('sessionLifterSeen(')).toBeLessThan(session.indexOf('setSessionState(msg.state);'));
    expect(session).not.toContain('activeUserIdRef');
    const seen = callback('sessionLifterSeen');
    expect(seen).toContain("if (typeof next !== 'string') return;");
    const changed = seen.indexOf('if (next === sessionLifterRef.current) return;');
    expect(changed).toBeGreaterThanOrEqual(0);
    const body = seen.slice(changed);
    expect(body.indexOf('sessionLifterRef.current = next;')).toBeGreaterThan(0);
    expect(body.indexOf('owedLoadEmptied(owedStepLoad.lifterChanged());')).toBeGreaterThan(0);
    // The bootstrap's snapshot too, under the same guard as the state it commits, and before it.
    const bootstrap = callback('refreshBootstrap');
    const guard = bootstrap.indexOf('if (sessionStateWsSeqRef.current === sessionStateSeqAtStart) {');
    const named = bootstrap.indexOf('sessionLifterSeen(data.sessionState?.activeUserId);');
    expect(named).toBeGreaterThan(guard);
    expect(named).toBeLessThan(bootstrap.indexOf('setSessionState(data.sessionState);'));
    expect(hook).toContain('}, [applySharedSessionId, applyHeartRate, sessionSeenForOwedLoad, sessionLifterSeen]);');
    // Any other change of the named lifter (a bootstrap, say), once.
    const effect = hook.indexOf('if (sessionLifterRef.current === sessionLifter) return;');
    expect(effect).toBeGreaterThanOrEqual(0);
    const effectBody = hook.slice(effect, hook.indexOf('}, [', effect));
    expect(effectBody).toContain('sessionLifterRef.current = sessionLifter;');
    expect(effectBody).toContain('owedLoadEmptied(owedStepLoad.lifterChanged());');
    expect(hook).toContain('}, [sessionLifter, owedStepLoad, owedLoadEmptied, lifterChosen]);');
    expect(hook).toContain('const sessionLifter = sessionState.activeUserId;');
  });

  it("never owes a set log's next-step weight for a lifter chosen while the log was out", () => {
    // Every lifter change counts: one the server names (as it comes in, or in the effect) and this client's own
    // switch, chosen before the server reports it.
    const seen = callback('sessionLifterSeen');
    // Chosen again even when the server names the lifter it last named (a switch here that never reached it).
    expect(seen.indexOf('lifterChosen(next);')).toBeGreaterThan(0);
    expect(seen.indexOf('lifterChosen(next);')).toBeLessThan(seen.indexOf('if (next === sessionLifterRef.current) return;'));
    const effect = hook.slice(hook.indexOf('if (sessionLifterRef.current === sessionLifter) return;'));
    expect(effect.slice(0, effect.indexOf('}, ['))).toContain("if (typeof sessionLifter === 'string') lifterChosen(sessionLifter);");
    const chosen = callback('lifterChosen');
    expect(chosen).toContain("if (next === '' || chosenLifterRef.current === next) return;");
    expect(chosen).toContain('lifterChangeSeqRef.current += 1;');
    // Another lifter chosen drops the owed weight in the same call, so a reading already on its way can't send the
    // previous lifter's weight for them: before anything is awaited or rendered, here or by the server.
    expect(chosen.indexOf('owedLoadEmptied(owedStepLoad.lifterChanged());')).toBeGreaterThan(
      chosen.indexOf('lifterChangeSeqRef.current += 1;')
    );
    expect(chosen).not.toMatch(/await |setTimeout|requestAnimationFrame/);
    // Every weight sent or owed here names its lifter, so server-app refuses it if it made another lifter active
    // first (a switch committed there while the weight, or an owed one's delivery, was on its way).
    const intent = callback('sendStepIntent');
    expect(intent).toContain('const lifter = userId || chosenLifterRef.current;');
    expect(intent).toContain('const forSessionId = sessionId !== undefined ? sessionId : sharedSessionIdRef.current;');
    expect(intent).toContain('const sentLoad = forLifter && lifter ? { ...forLifter, forUserId: lifter, forSessionId } : forLifter;');
    // A workout start's reply makes its workout the one a step's load names at once (the server made it current
    // before replying; its session_state may come later), unless a session_state since named another; taken before
    // the first step's load goes, and noted before the start went out.
    const startCb = callback('startWorkoutTemplate');
    const adopt = 'applySharedSessionId(session.id);';
    expect(startCb).toMatch(/if \(session\?\.id && sharedSessionChangesRef.current === sessionChangesAtStart\) \{[^}]*sessionStateWsSeqRef.current \+= 1;[^}]*applySharedSessionId\(session.id\);/);
    expect(startCb).toContain(adopt);
    expect(startCb.indexOf('const sessionChangesAtStart = sharedSessionChangesRef.current;')).toBeGreaterThan(-1);
    expect(startCb.indexOf('const sessionChangesAtStart = sharedSessionChangesRef.current;')).toBeLessThan(startCb.indexOf("fetch('/api/sessions'"));
    expect(startCb.indexOf(adopt)).toBeGreaterThan(startCb.indexOf("fetch('/api/sessions'"));
    expect(startCb.indexOf(adopt)).toBeLessThan(startCb.indexOf('sendStepIntent('));
    // Also when the lifter moved on while the start was out: the server started it all the same.
    expect(startCb.indexOf(adopt)).toBeLessThan(startCb.indexOf("if (seq !== workoutStartSeqRef.current || !ownerMatches) return 'superseded';"));
    expect(startCb).toMatch(/\[\s*activeUser\?\.id,[^\]]*applySharedSessionId,\s*\]\s*\);/);
    // A workout start names the workout its reply started (its session_state may come later); a set log, its own.
    expect(callback('startWorkoutTemplate').replace(/\s+/g, ' ')).toContain('targetUserId, lifterSeq, // The workout this reply started: its session_state may not be here yet. session?.id ?? null );');
    expect(callback('logCompletedSet').replace(/\s+/g, ' ')).toContain('lifterId, lifterSeq, sessionId );');
    expect(intent.indexOf('owedStepLoad.sent(accessory, sentLoad,')).toBeGreaterThan(intent.indexOf('const sentLoad ='));
    // Nothing but comments between the count and the drop: no return or guard can skip it.
    const afterCount = chosen.slice(chosen.indexOf('lifterChangeSeqRef.current += 1;') + 'lifterChangeSeqRef.current += 1;'.length);
    const between = afterCount.slice(0, afterCount.indexOf('owedLoadEmptied(owedStepLoad.lifterChanged());'));
    expect(between.replace(/\/\/[^\n]*/g, '').trim()).toBe('');
    expect(hook).toContain('    [owedStepLoad, owedLoadEmptied]\n  );\n  const sessionLifter = sessionState.activeUserId;'.replace(/\n/g, hook.includes('\r\n') ? '\r\n' : '\n'));
    // The only place the client changes the lifter itself: chosen first, before the server is told or anything awaited.
    expect(hook.match(/type: 'set_active_user'/g)).toHaveLength(1);
    expect(hook.match(/chosenLifterRef\.current = /g)).toHaveLength(1);
    const switchUser = callback('switchUser');
    expect(switchUser.indexOf('lifterChosen(userId);')).toBeGreaterThan(0);
    expect(switchUser.indexOf('lifterChosen(userId);')).toBeLessThan(switchUser.indexOf("sendWs({ type: 'set_active_user', userId });"));
    expect(switchUser.indexOf('lifterChosen(userId);')).toBeLessThan(switchUser.indexOf('await '));
    // The set log takes the count before its first await (already moved on if another lifter is chosen than the one
    // it logs for), and only its next-step load carries it.
    const log = callback('logCompletedSet');
    const taken = log.indexOf(
      'const lifterSeq = chosen === null || chosen === lifterId ? lifterChangeSeqRef.current : -1;'
    );
    expect(taken).toBeGreaterThan(0);
    expect(taken).toBeLessThan(log.indexOf('await '));
    expect(log.replace(/\s+/g, ' ')).toContain('loadForExercise(ex, routineStepLoad(nextStep, routineSteps.length)), lifterId, lifterSeq, sessionId );');
    // So do a workout start's first step (count taken before its request) and a switch's suggested weight (taken
    // right after its own lifterChosen, so only a later change drops it); nothing else does.
    expect(hook.match(/sendStepIntent\([^;]*lifterSeq/g)).toHaveLength(3);
    const takenPlain = 'const lifterSeq = lifterChangeSeqRef.current;';
    const start = callback('startWorkoutTemplate');
    expect(start.indexOf(takenPlain)).toBeGreaterThan(start.indexOf('const seq = ++workoutStartSeqRef.current;'));
    expect(start.indexOf(takenPlain)).toBeLessThan(start.indexOf('await '));
    expect(start.replace(/\s+/g, ' ')).toContain('loadForExercise(ex, routineStepLoad(firstStep, steps.length)), targetUserId, lifterSeq, // The workout this reply started: its session_state may not be here yet. session?.id ?? null );');
    expect(switchUser.indexOf(takenPlain)).toBeGreaterThan(switchUser.indexOf('lifterChosen(userId);'));
    expect(switchUser.indexOf(takenPlain)).toBeLessThan(switchUser.indexOf('await '));
    expect(switchUser).toContain('const records = await refreshUserHistory(userId)');
    expect(callback('sendStepIntent')).toContain('records.find(r => r.userId === lifter && r.exerciseId === exerciseId)');
    expect(switchUser.replace(/\s+/g, ' ')).toContain('const asked = sendStepIntent(null, load, userId, lifterSeq, undefined, records);');
    // On server-app the weight is left out of both the record and the send (weightForChosenLifter).
    const send = callback('sendStepIntent');
    const flagged = send.slice(send.indexOf('// server-app or an older kiosk'));
    const gate = flagged
      .replace(/\s+/g, ' ')
      .indexOf(
        'const forLifter = weightForChosenLifter(load, userId, lifterSeq, lifterChangeSeqRef.current, chosenLifterRef.current);'
      );
    expect(gate).toBeGreaterThan(0);
    expect(
      flagged.replace(/\s+/g, ' ').indexOf('owedStepLoad.sent(accessory, sentLoad, workoutStartSeqRef.current, performance.now())')
    ).toBeGreaterThan(gate);
    expect(flagged).toContain('sendFlaggedStepLoad(ws, { accessory, load: sentLoad });');
    expect(flagged).not.toMatch(/owedStepLoad\.sent\(accessory, load,|sendFlaggedStepLoad\(ws, \{ accessory, load \}\)/);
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

  it("never lets a bootstrap reply older than a session_state undo its session or lifter, or drop that lifter's load", () => {
    // Lifter A in the reply, B in a session_state that came while it was out: applying the reply would show A again,
    // and the shown lifter's effect would then drop B's owed weight (lifterChanged). All three updates share the guard.
    const bootstrap = callback('refreshBootstrap');
    const guard = bootstrap.indexOf('if (sessionStateWsSeqRef.current === sessionStateSeqAtStart) {');
    expect(guard).toBeGreaterThanOrEqual(0);
    const guarded = bootstrap.slice(guard, bootstrap.indexOf('\n      }\n', guard));
    for (const update of [
      'sessionLifterSeen(data.sessionState?.activeUserId);',
      'sessionSeenForOwedLoad(data.sessionState?.activeSessionId ?? null);',
      'applySharedSessionId(data.sessionState?.activeSessionId);',
      'setSessionState(data.sessionState);',
    ]) {
      expect(guarded).toContain(update);
      expect(bootstrap.split(update)).toHaveLength(2);
    }
    expect(bootstrap.match(/setSessionState\(/g)).toHaveLength(1);
    expect(bootstrap.match(/applySharedSessionId\(/g)).toHaveLength(1);
  });

  it('drops what is owed when another client finishes or replaces the workout, not on its own session changes', () => {
    // One check, against the session last seen for the owed load, from whichever brings a change first: the live
    // session_state, or a bootstrap reply that no session_state came after (an older one can't undo a newer one).
    const seen = callback('sessionSeenForOwedLoad');
    expect(seen).toContain('if (owedLoadSession.seen(next, ownSessionChangesRef.current)) {');
    expect(seen).toContain('owedLoadDropped(owedStepLoad.clear(), false);');
    const state = between('session_state', 'workout_queued');
    const counted = state.indexOf('sessionStateWsSeqRef.current += 1;');
    const checked = state.indexOf('sessionSeenForOwedLoad(nextSessionId);');
    expect(counted).toBeGreaterThanOrEqual(0);
    expect(callback('applySharedSessionId')).toContain('if ((nextSessionId ?? null) !== sharedSessionIdRef.current) sharedSessionChangesRef.current += 1;');
    expect(checked).toBeGreaterThan(counted);
    expect(state.indexOf('applySharedSessionId(nextSessionId);')).toBeGreaterThan(checked);
    const bootstrap = callback('refreshBootstrap');
    const asked = bootstrap.indexOf('const sessionStateSeqAtStart = sessionStateWsSeqRef.current;');
    const guard = bootstrap.indexOf('if (sessionStateWsSeqRef.current === sessionStateSeqAtStart) {');
    expect(asked).toBeGreaterThanOrEqual(0);
    expect(asked).toBeLessThan(bootstrap.indexOf("await fetch('/api/state'"));
    expect(guard).toBeGreaterThan(asked);
    expect(bootstrap.slice(guard, bootstrap.indexOf('}', guard))).toContain(
      'sessionSeenForOwedLoad(data.sessionState?.activeSessionId ?? null);'
    );
    expect(callback('applySharedSessionId')).not.toContain('owedStepLoad');
    // Its own Start and Finish, noted from their reply (nothing awaited before the Start's first load goes out); no
    // blanket pass while a request is out: a change before the reply drops only the step it already left.
    const start = callback('startWorkoutTemplate');
    const startNote = start.indexOf(
      "if (session?.id) noteOwnSession(ownSessionChangesRef.current, 'started', session.id);"
    );
    expect(startNote).toBeGreaterThan(start.indexOf('const session = body as WorkoutSession | null;'));
    expect(startNote).toBeLessThan(start.indexOf('sendStepIntent('));
    expect(start.indexOf('++workoutStartSeqRef.current')).toBeLessThan(start.indexOf("await fetch('/api/sessions'"));
    const finish = callback('completeWorkout');
    expect(finish.indexOf("noteOwnSession(ownSessionChangesRef.current, 'finished', sessionId);")).toBeGreaterThan(
      finish.indexOf('completed = body as WorkoutSession | null;')
    );
    expect(finish.indexOf('++workoutStartSeqRef.current')).toBeLessThan(finish.indexOf('await fetch('));
    expect(hook).not.toContain('inFlight');
  });

  it("never feeds the attachment declaration from the daemon's readings or the owed load", () => {
    // AccessoryDeclaration takes no motor attachment: neither a frame, a daemon_decision nor a delivery's outcome
    // clears it. Only an attachment sent (a step's, or an owed one through the same sender, which is the attachment
    // already declared), the lifter's pick, a refusal or the workout ending moves it.
    expect(reading()).not.toMatch(/accessoryDeclaration|sendDeclaration/);
    expect(between('daemon_decision', 'daemon_status')).not.toMatch(/accessoryDeclaration|sendDeclaration/);
  });

  it("never clears the notice on an older daemon's frame: it says the load couldn't be confirmed", () => {
    expect(STEP_LOAD_UNCONFIRMED).toBe(
      "Couldn't confirm the load was applied (motor software too old to confirm). Check the weight before lifting."
    );
    expect(STEP_LOAD_UNCONFIRMED_REFUSED).toBe(
      "Couldn't confirm the load was applied (the motor refused it while the weight was on, though the same value shows). Check the weight before lifting."
    );
    for (const notice of [STEP_LOAD_UNCONFIRMED, STEP_LOAD_UNCONFIRMED_REFUSED]) {
      expect(isStepLoadRefusal(notice)).toBe(false);
      expect(isUnconfirmedLoadNotice(notice)).toBe(true);
    }
    for (const notice of [STEP_LOAD_OWED_WEIGHT_ON, STEP_LOAD_NOT_LOADED, STEP_LOAD_REFUSED_WEIGHT_ON, null]) {
      expect(isUnconfirmedLoadNotice(notice)).toBe(false);
    }
    // A wait ended by frames alone replaces the owed notice with the unconfirmed one, never clears it.
    const end = ended();
    const unconfirmed = end.indexOf("} else if (owed && 'unconfirmed' in owed) {");
    expect(unconfirmed).toBeGreaterThanOrEqual(0);
    const body = end.slice(unconfirmed, end.indexOf('} else if (owed', unconfirmed + 1));
    expect(body).toContain('owedLoadUnconfirmed();');
    expect(body).not.toMatch(/clearOwedNotice|owedLoadConfirmed/);
    const set = callback('owedLoadUnconfirmed');
    expect(set).toContain('if (motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;');
    // From a daemon that answers loads only a refusal leaves it unconfirmed, so that is what it says.
    expect(set).toContain(
      'const notice = owedStepLoad.answersLoads ? STEP_LOAD_UNCONFIRMED_REFUSED : STEP_LOAD_UNCONFIRMED;'
    );
    expect(set).toContain('motorNoticeStickyRef.current = notice;');
    expect(set).toContain('if (!motorNoticeTimerRef.current) setMotorNotice(notice);');
    // So does one a pick, another lifter or a newer load ends.
    const emptied = callback('owedLoadEmptied');
    expect(emptied).toContain("else if (how === 'unconfirmed') owedLoadUnconfirmed();");
  });

  it('keeps the unconfirmed notice across a step change, until the dismissal or a confirmed delivery', () => {
    // clearOwedNotice (a frame or a refusal that ends a wait, someone else setting it) clears only the owed notice.
    expect(callback('clearOwedNotice')).toContain(
      'if (motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;'
    );
    // A step change leaves it.
    const stepChange = hook.indexOf('stepChangeClearsStepLoadRefusal(motorNoticeStickySeqRef.current');
    expect(stepChange).toBeGreaterThanOrEqual(0);
    const condition = hook.slice(hook.lastIndexOf('if (', stepChange), stepChange);
    expect(condition).toContain('!isUnconfirmedLoadNotice(motorNoticeStickyRef.current) &&');
    // The lifter's dismissal clears it, and only it.
    const dismiss = callback('dismissUnconfirmedLoad');
    expect(dismiss).toContain('if (!isUnconfirmedLoadNotice(motorNoticeStickyRef.current)) return;');
    expect(dismiss).toContain('motorNoticeStickyRef.current = null;');
    expect(hook).toContain('motorNoticeDismissable: isUnconfirmedLoadNotice(motorNotice),');
    // A load_applied's delivery clears it, as it does the owed notice.
    const confirmed = callback('owedLoadConfirmed');
    expect(confirmed).toContain(
      'if (sticky !== STEP_LOAD_OWED_WEIGHT_ON && !isUnconfirmedLoadNotice(sticky)) return;'
    );
    expect(confirmed).toContain('motorNoticeStickyRef.current = null;');
    // Both views show the dismissal with the notice.
    for (const view of ['KioskView', 'CompanionView']) {
      const source = fs.readFileSync(path.resolve(__dirname, `../src/client/src/components/${view}.tsx`), 'utf8');
      const button = source.indexOf('{swonal.motorNoticeDismissable && (');
      expect(button, view).toBeGreaterThanOrEqual(0);
      expect(source.slice(button, source.indexOf('</button>', button))).toContain(
        'onClick={swonal.dismissUnconfirmedLoad}'
      );
    }
  });

  it('clears only the owed notice when someone else set the owed attachment (satisfied): nothing wrong', () => {
    // Only an attachment a frame shows settles it satisfied; a weight a frame shows is only ever unconfirmed.
    const end = ended();
    const satisfied = end.indexOf("} else if (owed && 'satisfied' in owed) {");
    expect(satisfied).toBeGreaterThanOrEqual(0);
    expect(end.slice(satisfied, end.indexOf("} else if (owed && 'dropped' in owed) {", satisfied))).toContain(
      'clearOwedNotice();'
    );
  });

  it("replaces only the owed notice when what was owed is dropped, keeping a passing notice's timer", () => {
    const dropped = callback('owedLoadDropped');
    expect(dropped).toContain('if (!dropped || motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;');
    expect(dropped).toContain('linkLost ? STEP_LOAD_REFUSED_LINK_LOST : STEP_LOAD_REFUSED_WEIGHT_ON');
    expect(dropped).toContain('if (!motorNoticeTimerRef.current) setMotorNotice(notice);');
    expect(STEP_LOAD_OWED_WEIGHT_ON).not.toBe(STEP_LOAD_REFUSED_WEIGHT_ON);
  });
});
