import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

// The repo has no React test harness, so this pins the hook's wiring from its source: every switch of
// exercise, step or workout the web client makes returns at stepChangeHeld() (the weight may be on:
// weightMayBeOn) before it changes anything, and sends its loads through sendStepLoads(), which owes them
// when the weight may have come on since. The decisions themselves are tested in motorCommands.test.ts
// (weightMayBeOn, refusedStepLoad, stepLoadsToResend).
const HOOK = fs.readFileSync(
  path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'),
  'utf8'
);

function callbackBody(name: string): string {
  const start = HOOK.indexOf(`const ${name} = useCallback(`);
  expect(start, `${name} not found`).toBeGreaterThanOrEqual(0);
  const next = HOOK.indexOf('= useCallback(', start + name.length + 20);
  return HOOK.slice(start, next < 0 ? undefined : next);
}

function expectHeldBefore(body: string, markers: string[], early = 'if (stepChangeHeld()) return;') {
  const held = body.indexOf(early);
  expect(held, 'no stepChangeHeld() early return').toBeGreaterThanOrEqual(0);
  for (const marker of markers) {
    const at = body.indexOf(marker);
    expect(at, `${marker} not found`).toBeGreaterThanOrEqual(0);
    expect(held, `stepChangeHeld() must come before ${marker}`).toBeLessThan(at);
  }
}

describe('web client holds switches under load', () => {
  it('starts no workout while the weight may be on', () => {
    expectHeldBefore(
      callbackBody('startWorkoutTemplate'),
      ['++workoutStartSeqRef.current', "'clear_queued_workout'", "requestTransition('/api/sessions'", 'setRoutineSteps(', "'reset_reps'"],
      "if (stepChangeHeld()) return 'held';"
    );
  });

  it('picks no free-lift exercise while the weight may be on', () => {
    expectHeldBefore(callbackBody('selectFreeExercise'), [
      'workoutStartSeqRef.current += 1',
      'setSelectedExerciseId(',
    ]);
  });

  it('finishes no workout while the weight may be on, and never turns it off to finish', () => {
    const body = callbackBody('finishActiveWorkout');
    expectHeldBefore(body, ['++workoutStartSeqRef.current', '/complete', 'setRoutineSteps(']);
    expect(body).not.toContain("'disable_weight'");
  });

  it('keeps the workout when finishing fails, and says why', () => {
    const body = callbackBody('finishActiveWorkout');
    const failed = body.indexOf('if (!resp.ok) {');
    expect(failed, 'no failed /complete branch').toBeGreaterThanOrEqual(0);
    const branch = body.slice(failed, body.indexOf('}', failed));
    expect(branch).toContain('showMotorNotice(finishFailedNotice(');
    expect(branch).toContain('return;');
    expect(failed).toBeLessThan(body.indexOf('setRoutineSteps('));
  });

  it('changes nothing and sends no loads when the kiosk refuses a workout start or it gets no answer', () => {
    const body = callbackBody('startWorkoutTemplate');
    const fetchAt = body.indexOf("await requestTransition('/api/sessions'");
    const refused = body.indexOf('if (!resp.ok) {', fetchAt);
    expect(refused, 'no refused /api/sessions branch').toBeGreaterThanOrEqual(0);
    // A thrown or hung request is an unanswered reply (requestTransition), so it takes the refused branch too.
    expect(fetchAt, 'start not sent through requestTransition').toBeGreaterThanOrEqual(0);
    const branch = body.slice(refused, body.indexOf('}', refused));
    expect(branch).toContain('showMotorNotice(startFailedNotice(');
    expect(branch).toContain("return 'failed';");
    // Nothing is shown, sent or bumped before the start is accepted.
    for (const marker of ['++workoutStartSeqRef.current', 'setActiveTemplateName(', 'setRoutineSteps(', 'setCurrentStepIdx(', 'sendStepLoads(', "'reset_reps'", "'clear_queued_workout'", 'activeSessionId:']) {
      expect(refused, marker).toBeLessThan(body.indexOf(marker));
    }
  });

  it('clears a phone-queued workout only for a start that went ahead', () => {
    const body = callbackBody('startWorkoutTemplate');
    expect(body.split("'clear_queued_workout'").length - 1).toBe(1);
    expect(body.indexOf('if (!resp.ok) {')).toBeLessThan(body.indexOf("sendWs({ type: 'clear_queued_workout' });"));
  });

  it("holds a logged set's finish like its advance, and never turns the weight off to finish", () => {
    const body = callbackBody('logCompletedSet');
    // From the log on (the "No reps counted" prompt comes before it).
    const afterLog = body.slice(body.indexOf('const repsCompleted'));
    const held = afterLog.indexOf('if (transition || weightMayBeOnNow()) {');
    expect(held, 'no unconditional hold before the advance or finish').toBeGreaterThanOrEqual(0);
    expect(held).toBeLessThan(afterLog.indexOf('/complete'));
    expect(held).toBeLessThan(afterLog.indexOf('setCurrentStepIdx('));
    expect(afterLog).not.toContain("'disable_weight'");
    const failed = afterLog.indexOf('if (!completeResp.ok) {');
    expect(failed, 'no failed /complete branch').toBeGreaterThanOrEqual(0);
    expect(failed).toBeLessThan(afterLog.indexOf('setRoutineSteps('));
  });

  it('never logs a held, already-logged routine step again for the same lifter', () => {
    const body = callbackBody('logCompletedSet');
    // Per lifter, as the kiosk's isShownFor: a Work-In partner rotated to (or switched to) on the held step
    // logs their own set there.
    const guard = body.indexOf(
      'if (routineSteps.length > 0 && loggedOnHeldStep(heldLoggedRef.current, routineSeq, activeUser.id)) {'
    );
    expect(guard, 'no already-logged guard').toBeGreaterThanOrEqual(0);
    const branch = body.slice(guard, body.indexOf('}', guard));
    expect(branch).toContain("return 'not_logged'");
    expect(branch).toContain('SET_LOGGED_STEP_HELD');
    // Before the reps prompt and any request, the auto-log and the prompt's confirm included (both log here).
    expect(guard).toBeLessThan(body.indexOf('decideRepsToLog('));
    expect(guard).toBeLessThan(body.indexOf('setRepConfirm('));
    expect(guard).toBeLessThan(body.indexOf('fetch('));
    // The held branch marks its step logged before it returns.
    const afterLog = body.slice(body.indexOf('const repsCompleted'));
    const held = afterLog.indexOf('if (transition || weightMayBeOnNow()) {');
    const heldBranch = afterLog.slice(held, afterLog.indexOf("return 'logged'", held));
    // Added to every lifter who logged it there, never replacing an earlier one (A, B, then A is refused).
    expect(heldBranch).toContain('heldLoggedRef.current = withLoggedOnHeldStep(heldLoggedRef.current, routineSeq, activeUser.id);');
  });

  it('never turns the weight off for a log: no prompt while the weight may be on', () => {
    // Only the lifter's own WEIGHT OFF (setWeightEnabled) sends a disable.
    expect(HOOK.split("'disable_weight'").length - 1).toBe(1);
    expect(callbackBody('setWeightEnabled')).toContain("'disable_weight'");
    const body = callbackBody('logCompletedSet');
    const refused = body.indexOf('if (weightMayBeOnNow()) {');
    expect(refused, 'no weight check before the prompt').toBeGreaterThanOrEqual(0);
    const branch = body.slice(refused, body.indexOf('}', refused));
    expect(branch).toContain('showMotorNotice(NO_REPS_WEIGHT_ON)');
    expect(branch).toContain("return 'not_logged'");
    expect(refused).toBeLessThan(body.indexOf('setRepConfirm('));
    expect(body).not.toContain("'disable_weight'");
  });

  it('moves no routine step while the weight may be on', () => {
    expectHeldBefore(callbackBody('stepRoutine'), [
      'workoutStartSeqRef.current += 1',
      'setCurrentStepIdx(',
    ]);
  });

  it('holds a change on the same "weight may be on" check as the prompt, a Smart Handle press included', () => {
    expect(callbackBody('stepChangeHeld')).toContain('if (!weightMayBeOnNow()) return false;');
    expect(callbackBody('weightMayBeOnNow')).toMatch(
      /weightMayBeOn\(\s*lastFrameRef\.current,\s*engageSentAtRef\.current,\s*Date\.now\(\),\s*daemonConnectedRef\.current,\s*frameLiveness\(\),\s*relayedRef\.current\s*\)/
    );
    const handle = HOOK.indexOf("msg.type === 'handle_event'");
    expect(handle, 'no handle_event branch').toBeGreaterThanOrEqual(0);
    const branch = HOOK.slice(handle, HOOK.indexOf('} else if', handle));
    expect(branch).toContain("msg.action === 'toggle_weight' && !lastFrameRef.current?.weight_enabled");
    expect(branch).toContain('engageSentAtRef.current = Date.now()');
  });

  it("sends every change's loads through sendStepLoads, after the last await of a start or finish", () => {
    for (const name of ['selectFreeExercise', 'stepRoutine', 'startWorkoutTemplate', 'logCompletedSet', 'finishActiveWorkout']) {
      const body = callbackBody(name);
      expect(body, name).toContain('sendStepLoads(');
      expect(body, name).not.toContain('sendWs(setAccessoryMessage(');
      expect(body, name).not.toMatch(/setWeight\([^)]*true\)/);
    }
    const start = callbackBody('startWorkoutTemplate');
    expect(start.indexOf("await requestTransition('/api/sessions'")).toBeLessThan(start.indexOf('sendStepLoads('));
    // The board's rep counter is reset only for loads that went out, as the kiosk resets only for a start it applied.
    expect(start).toContain("if (sendStepLoads(startSeq, startLoads)) sendWs({ type: 'reset_reps' });");
    const finish = callbackBody('finishActiveWorkout');
    expect(finish.indexOf('/complete')).toBeLessThan(finish.indexOf('sendStepLoads('));
  });

  it('owes a refused change load and resends it on the first live weight-off frame', () => {
    const send = callbackBody('sendStepLoads');
    expect(send).toContain('const mayBeOn = weightMayBeOnNow();');
    expect(send).toContain('owedStepLoadsRef.current[cmd] =');
    const refused = HOOK.indexOf('const refused = refusedStepLoad(msg, lastStepLoadsRef.current, lastSentAtRef.current, Date.now());');
    expect(refused, 'no refusal match').toBeGreaterThanOrEqual(0);
    expect(HOOK.slice(refused, refused + 800)).toContain(
      'if (refused.seq === workoutStartSeqRef.current && stepLoadIsForLifter(refused, activeUserIdRef.current)) {'
    );
    const resend = HOOK.indexOf('const resend = stepLoadsToResend(');
    expect(resend, 'no resend on telemetry').toBeGreaterThanOrEqual(0);
    expect(resend).toBeLessThan(HOOK.indexOf("} else if (msg.type === 'error') {"));
  });
});

describe("the web client owes a lifter switch's suggested weight", () => {
  it('sends it through sendOwnLoad for the change shown, never as a bare set_weight', () => {
    const body = callbackBody('switchUser');
    expect(body).not.toMatch(/setWeight\(/);
    expect(body).toContain('const seq = workoutStartSeqRef.current;');
    expect(body.indexOf('const seq = workoutStartSeqRef.current;')).toBeLessThan(body.indexOf('await '));
    expect(body).toContain('sendOwnLoad(seq, userId, setWeightMessage(suggested, telemetry.profile_mode, telemetry.modifier_pct, true));');
  });

  it('sends it only while the lifter switched to is still the active one and no newer switch started', () => {
    const body = callbackBody('switchUser');
    const switchSeq = body.indexOf('const switchSeq = ++userSwitchSeqRef.current;');
    expect(switchSeq, 'no switch counter').toBeGreaterThanOrEqual(0);
    expect(switchSeq).toBeLessThan(body.indexOf('await '));
    // The switched-from lifter's owed suggested weight is dropped as the switch starts.
    const drop = body.indexOf('owedStepLoadsRef.current = withoutOtherLiftersLoads(owedStepLoadsRef.current, userId);');
    expect(drop, "no drop of the old lifter's owed weight").toBeGreaterThanOrEqual(0);
    expect(drop).toBeLessThan(body.indexOf('await '));
    // Re-checked after the awaits: the routine, this client's switch and the active lifter are all still the same.
    const guard = body.search(
      /workoutStartSeqRef\.current === seq &&\s*userSwitchSeqRef\.current === switchSeq &&\s*activeUserIdRef\.current === userId/
    );
    expect(guard, 'no post-await guard').toBeGreaterThanOrEqual(0);
    expect(body.lastIndexOf('await ')).toBeLessThan(guard);
    expect(guard).toBeLessThan(body.indexOf('sendOwnLoad('));
  });

  it('ties it to its lifter, and drops it once another lifter is active, however the lifter changed', () => {
    const own = callbackBody('sendOwnLoad');
    expect(own).toContain('if (activeUserIdRef.current !== userId) return;');
    expect(own.indexOf('if (activeUserIdRef.current !== userId) return;')).toBeLessThan(own.indexOf('sendWs('));
    // A session_state (the kiosk, a Companion, a Work-In rotation or this client) moves the lifter at once,
    // ahead of the render.
    const state = HOOK.slice(HOOK.indexOf("msg.type === 'session_state'"), HOOK.indexOf("msg.type === 'workout_queued'"));
    expect(state).toContain('activeUserIdRef.current = msg.state.activeUserId;');
    expect(state).toContain(
      'owedStepLoadsRef.current = withoutOtherLiftersLoads(owedStepLoadsRef.current, msg.state.activeUserId);'
    );
    // The resend path drops it and never sends it for another lifter.
    const telemetry = HOOK.slice(HOOK.indexOf("if (msg.type === 'telemetry')"), HOOK.indexOf('if (resend.length > 0)'));
    expect(telemetry).toContain(
      'owedStepLoadsRef.current = withoutOtherLiftersLoads(owedStepLoadsRef.current, activeUserIdRef.current);'
    );
    expect(telemetry).toMatch(/resendBackoffRef\.current,\s*activeUserIdRef\.current\s*\)/);
    // A refusal owes it again only for its lifter.
    expect(HOOK).toContain(
      'if (refused.seq === workoutStartSeqRef.current && stepLoadIsForLifter(refused, activeUserIdRef.current)) {'
    );
  });

  it('records it for a refusal match, owes it while the weight may be on, and keeps the other owed load', () => {
    const own = callbackBody('sendOwnLoad');
    expect(own).toContain('const mayBeOn = weightMayBeOnNow();');
    expect(own).toContain('lastStepLoadsRef.current[cmd] = { seq, sentAtMs: lastSentAtRef.current[cmd], msg, userId };');
    expect(own).toContain('owedStepLoadsRef.current[cmd] = { seq, sentAtMs: Date.now(), msg, userId };');
    expect(own).not.toContain('owedStepLoadsRef.current = {}');
    expect(own).not.toContain('resendBackoffRef.current =');
  });
});

describe('the web client trusts only a current frame', () => {
  it('checks the socket and the last live frame on every "weight may be on" check', () => {
    const body = callbackBody('weightMayBeOnNow');
    expect(body).toContain('frameLiveness()');
    const liveness = callbackBody('frameLiveness');
    expect(liveness).toContain('readyState === WebSocket.OPEN');
    expect(liveness).toContain('lastLiveFrameAtRef.current');
  });

  it('stamps only live frames, and forgets them when the socket opens or closes', () => {
    expect(HOOK).toContain('if (!frame.snapshot) lastLiveFrameAtRef.current = Date.now();');
    const open = HOOK.slice(HOOK.indexOf('ws.onopen = () => {'), HOOK.indexOf('ws.onmessage ='));
    expect(open).toContain('lastLiveFrameAtRef.current = null;');
    const close = HOOK.slice(HOOK.indexOf('ws.onclose = () => {'), HOOK.indexOf('connect();'));
    expect(close).toContain('lastLiveFrameAtRef.current = null;');
  });
});

describe('the web client resends a refused step load after a backoff', () => {
  it('backs off on a refusal of the shown change, passes it to every resend, and starts over for a new change', () => {
    const error = HOOK.slice(HOOK.indexOf("msg.type === 'error'"), HOOK.indexOf("msg.type === 'handle_event'"));
    expect(error).toContain('resendBackoffRef.current = backoffAfterRefusal(resendBackoffRef.current, now)');
    expect(error).toContain('if (owedNoticeIsNew(owedNoticeShownRef.current, refused.seq, notice))');
    const resend = HOOK.slice(HOOK.indexOf('const resend = stepLoadsToResend('), HOOK.indexOf('if (resend.length > 0)'));
    expect(resend).toContain('resendBackoffRef.current');
    expect(callbackBody('sendStepLoads')).toContain('resendBackoffRef.current = NO_RESEND_BACKOFF;');
  });
});

describe('the web client closes an open "No reps counted" prompt once the weight may be on', () => {
  it('closes it on the same "weight may be on" check, and says why', () => {
    const body = callbackBody('dismissRepPromptIfWeightMayBeOn');
    expect(body).toContain('if (!repConfirmOpenRef.current || !weightMayBeOnNow()) return;');
    expect(body).toContain('setRepConfirm(null);');
    expect(body).toContain('showMotorNotice(NO_REPS_WEIGHT_ON);');
  });

  it('checks on every frame (after its liveness stamp), on a socket close, and on a timer while open', () => {
    const telemetry = HOOK.slice(HOOK.indexOf("if (msg.type === 'telemetry')"), HOOK.indexOf("} else if (msg.type === 'error') {"));
    const stamp = telemetry.indexOf('if (!frame.snapshot) lastLiveFrameAtRef.current = Date.now();');
    const check = telemetry.indexOf('dismissRepPromptIfWeightMayBeOn();');
    expect(check, 'no check on a frame').toBeGreaterThanOrEqual(0);
    expect(stamp).toBeLessThan(check);
    const close = HOOK.slice(HOOK.indexOf('ws.onclose = () => {'), HOOK.indexOf('connect();'));
    expect(close).toContain('dismissRepPromptIfWeightMayBeOn();');
    expect(HOOK).toMatch(
      /if \(!repConfirm\) return;\s*dismissRepPromptIfWeightMayBeOn\(\);\s*const timer = setInterval\(dismissRepPromptIfWeightMayBeOn, REP_PROMPT_CHECK_MS\);\s*return \(\) => clearInterval\(timer\);/
    );
    // The handler sees the prompt open as soon as it is asked for, ahead of the render.
    const log = callbackBody('logCompletedSet');
    expect(log.indexOf('repConfirmOpenRef.current = true;')).toBeLessThan(log.indexOf('setRepConfirm({'));
  });

  it('logs no count entered in it once the weight may be on', () => {
    const body = callbackBody('confirmRepCount');
    const check = body.indexOf('if (weightMayBeOnNow()) {');
    expect(check, 'no weight check before the log').toBeGreaterThanOrEqual(0);
    const branch = body.slice(check, body.indexOf('}', check));
    expect(branch).toContain("return 'not_logged'");
    expect(check).toBeLessThan(body.indexOf('logCompletedSet('));
  });
});

describe('a start or finish bumps the seq only once the server accepts it', () => {
  // While its request is out, and after it fails, the step shown keeps its seq: its held logs stay refused, its
  // owed loads still go out, and a refusal of its load in flight is owed (motorCommands.test.ts).
  function expectBumpAfterRefusal(body: string, refusedBranch: string, bump: string) {
    const refused = body.indexOf(refusedBranch);
    expect(refused, `no ${refusedBranch}`).toBeGreaterThanOrEqual(0);
    const at = body.indexOf(bump);
    expect(at, `no ${bump}`).toBeGreaterThan(refused);
  }

  it('for a workout start', () => {
    const body = callbackBody('startWorkoutTemplate');
    expectBumpAfterRefusal(body, 'if (!resp.ok) {', 'const startSeq = ++workoutStartSeqRef.current;');
    expect(body.indexOf('++workoutStartSeqRef.current')).toBeGreaterThan(body.indexOf('if (!resp.ok) {'));
  });

  it('for Finish Workout, a failed or unanswered /complete included', () => {
    const body = callbackBody('finishActiveWorkout');
    expectBumpAfterRefusal(body, 'if (!resp.ok) {', 'const finishSeq = ++workoutStartSeqRef.current;');
    expect(body.indexOf('++workoutStartSeqRef.current')).toBeGreaterThan(body.indexOf('if (!resp.ok) {'));
    const request = body.indexOf('resp = await requestTransition(');
    expect(request, 'no bounded /complete request').toBeGreaterThanOrEqual(0);
    expect(body.slice(request, body.indexOf('if (!resp.ok) {'))).toContain('/complete');
  });

  it("for a logged last set's finish, the set it saved logged for its lifter if /complete fails", () => {
    const body = callbackBody('logCompletedSet');
    expectBumpAfterRefusal(body, 'if (!completeResp.ok) {', 'const finishSeq = ++workoutStartSeqRef.current;');
    const failed = body.indexOf('if (!completeResp.ok) {');
    const branch = body.slice(failed, body.indexOf('} else {', failed));
    expect(branch).toContain('heldLoggedRef.current = withLoggedOnHeldStep(heldLoggedRef.current, routineSeq, activeUser.id);');
    expect(branch).toContain('showMotorNotice(finishFailedNotice(');
  });

  it('applies a Finish only to the routine it finished, the held rep count included', () => {
    const body = callbackBody('finishActiveWorkout');
    const guard = body.indexOf('if (shownSeq === workoutStartSeqRef.current) {');
    expect(guard, 'no guard').toBeGreaterThanOrEqual(0);
    const block = body.slice(guard, body.indexOf('\n    }\n', guard));
    for (const marker of ['setRoutineSteps([]);', 'resetSetReps();', 'sendStepLoads(']) expect(block, marker).toContain(marker);
    expect(body.split('resetSetReps();').length - 1).toBe(1);
  });
});

describe('a refused step load never replaces a newer owed load', () => {
  it('owes the refused load again only while nothing of its kind is owed since', () => {
    // Every send drops the owed load of its kind (sendWs), so one owed when a matched refusal comes was made after
    // the refused send: e.g. a lifter switch's suggested weight owed while the routine's weight was being refused.
    expect(callbackBody('sendWs')).toContain('delete owedStepLoadsRef.current[payload.type];');
    const error = HOOK.slice(HOOK.indexOf("} else if (msg.type === 'error') {"), HOOK.indexOf("msg.type === 'handle_event'"));
    const reowe = error.indexOf(
      'if (refused.seq === workoutStartSeqRef.current && stepLoadIsForLifter(refused, activeUserIdRef.current)) {'
    );
    expect(reowe, 'no re-owe of a refused load').toBeGreaterThanOrEqual(0);
    const branch = error.slice(reowe, error.indexOf('// Resent after a backoff', reowe));
    expect(branch).toContain('if (!owedStepLoadsRef.current[cmd]) owedStepLoadsRef.current[cmd] = refused;');
    expect(branch.split('owedStepLoadsRef.current[cmd] =').length - 1).toBe(1);
  });
});

describe("a logged last set's finish that gets no answer", () => {
  it('is a failed finish: the set just saved stays logged there, so a second tap retries only the finish', () => {
    const body = callbackBody('logCompletedSet');
    const complete = body.indexOf('/complete`');
    expect(complete, 'no /complete request').toBeGreaterThanOrEqual(0);
    const failed = body.indexOf('if (!completeResp.ok) {', complete);
    // A thrown or hung request is an unanswered reply (requestTransition), so it takes the failed branch (held
    // log, owed loads, notice).
    const request = body.lastIndexOf('completeResp = await requestTransition(', complete);
    expect(request, 'no bounded /complete request').toBeGreaterThanOrEqual(0);
    expect(body.slice(request, failed)).toContain('/complete');
    const branch = body.slice(failed, body.indexOf('} else {', failed));
    expect(branch).toContain('heldLoggedRef.current = withLoggedOnHeldStep(heldLoggedRef.current, routineSeq, activeUser.id);');
  });
});

describe('a "No reps counted" prompt answered after it closed logs nothing', () => {
  it('logs only for the prompt still open and still the one shown, checked before anything is cleared', () => {
    expect(HOOK).toContain('repConfirmShownRef.current = repConfirm;');
    const body = callbackBody('confirmRepCount');
    const check = body.indexOf(
      'const stillOpen = repConfirmOpenRef.current && request !== null && repConfirmShownRef.current === request;'
    );
    expect(check, 'no open-prompt check').toBeGreaterThanOrEqual(0);
    expect(check).toBeLessThan(body.indexOf('repConfirmOpenRef.current = false;'));
    const refuse = body.indexOf("if (!request || !stillOpen) return 'not_logged';");
    expect(refuse, 'no refusal of a closed prompt').toBeGreaterThanOrEqual(0);
    expect(refuse).toBeLessThan(body.indexOf('logCompletedSet('));
  });
});

describe("a refused manual weight puts back the owed step weight it superseded", () => {
  it('keeps the owed weight a manual send dropped, and owes it again on a matched refusal of that send', () => {
    const set = callbackBody('setWeight');
    // The whole message sent (weight, mode and modifier), not its weight alone.
    expect(set).toContain('const msg = setWeightMessage(weightLb, profile, modifierPct, requireDisengaged);');
    expect(set).toContain('if (sendWs(msg)) {');
    const owed = set.indexOf('const owed = owedStepLoadsRef.current.set_weight;');
    expect(owed, 'no owed weight read before the send').toBeGreaterThanOrEqual(0);
    expect(owed).toBeLessThan(set.indexOf('if (sendWs(msg)) {'));
    expect(set).toMatch(
      /supersededOwedWeightRef\.current = supersededAfterManualSend\(\s*owed,\s*supersededOwedWeightRef\.current,\s*lastSentAtRef\.current\.set_weight\s*\);/
    );
    const error = HOOK.slice(HOOK.indexOf("} else if (msg.type === 'error') {"), HOOK.indexOf("msg.type === 'handle_event'"));
    const other = error.indexOf('} else {');
    const restore = error.indexOf('const restored = supersededLoadToRestore(', other);
    expect(restore, 'no restore in the refusal of a non-step load').toBeGreaterThan(other);
    expect(error.slice(restore)).toMatch(
      /supersededOwedWeightRef\.current,\s*lastSentAtRef\.current,\s*Date\.now\(\),\s*workoutStartSeqRef\.current,\s*owedStepLoadsRef\.current,\s*activeUserIdRef\.current\s*\);\s*if \(restored\) \{\s*supersededOwedWeightRef\.current = null;\s*owedStepLoadsRef\.current\.set_weight = restored;/
    );
  });
});

describe('a set is logged once, even on a double tap or a tap racing the release auto-log', () => {
  it('logs nothing while a log of the same set (seq, lifter, step) is in flight, and clears it however the log ends', () => {
    const body = callbackBody('logCompletedSet');
    const key = body.indexOf('const logKey = `${routineSeq}:${activeUser.id}:${currentStepIdx}`;');
    expect(key, 'no in-flight key').toBeGreaterThanOrEqual(0);
    // One mark per set, not one for the last set: A's log stays in flight while B's set is logged (A, B, then A).
    expect(HOOK).toContain('const logsInFlightRef = useRef(new Set<string>());');
    expect(HOOK).not.toContain('logsInFlightRef.current =');
    const guard = body.indexOf("if (logsInFlightRef.current.has(logKey)) return 'not_logged';");
    expect(guard).toBeGreaterThan(key);
    const mark = body.indexOf('logsInFlightRef.current.add(logKey);');
    const tryAt = body.indexOf('try {', mark);
    expect(mark).toBeGreaterThan(guard);
    // Before any POST (the session's or the set's) or the prompt.
    for (const marker of ["fetch('/api/sessions'", '/sets`', 'setRepConfirm({']) {
      expect(tryAt, marker).toBeLessThan(body.indexOf(marker));
    }
    const fin = body.lastIndexOf('} finally {');
    expect(fin).toBeGreaterThan(body.lastIndexOf("return 'logged';"));
    expect(body.slice(fin)).toContain('logsInFlightRef.current.delete(logKey);');
  });

  it("frees the set once its outcome is applied, before the history refresh (Free Lift's next set has the same key)", () => {
    const body = callbackBody('logCompletedSet');
    const refresh = 'await refreshUserHistory(activeUser.id)';
    let at = body.indexOf(refresh);
    let seen = 0;
    while (at >= 0) {
      seen += 1;
      const freed = body.lastIndexOf('logsInFlightRef.current.delete(logKey);', at);
      expect(freed, 'set not freed before the history refresh').toBeGreaterThan(body.indexOf('logsInFlightRef.current.add(logKey);'));
      // Nothing else awaited (and no early return) between freeing the set and the refresh.
      const between = body.slice(freed, at);
      expect(between).not.toMatch(/await|return/);
      at = body.indexOf(refresh, at + refresh.length);
    }
    expect(seen, 'both the held and the advance/finish paths refresh the history').toBe(2);
    // Freed only after the outcome is applied: after the advance's seq bump and the finish's settle.
    const firstFree = body.indexOf('logsInFlightRef.current.delete(logKey);');
    for (const marker of ['heldLoggedRef.current = withLoggedOnHeldStep(', 'resetRepsIfSameSet(isSameCount, resetSetReps);', 'await resp.json()']) {
      expect(body.indexOf(marker), marker).toBeLessThan(firstFree);
    }
    const lastFree = body.lastIndexOf('logsInFlightRef.current.delete(logKey);', body.lastIndexOf('} finally {'));
    for (const marker of ['const stepSeq = ++workoutStartSeqRef.current;', 'await requestTransition(', 'setLastCompletedWorkoutSummary(']) {
      expect(body.indexOf(marker), marker).toBeLessThan(lastFree);
    }
  });
});

describe("a stored log's reps reset", () => {
  it('resets the count only through the set guard, never over the next set the broadcast already started', () => {
    const body = callbackBody('logCompletedSet');
    const stored = body.indexOf("if (!resp.ok) return 'not_logged';");
    expect(stored).toBeGreaterThanOrEqual(0);
    expect(body.slice(stored)).toContain('resetRepsIfSameSet(isSameCount, resetSetReps);');
    expect(body).not.toContain('resetSetReps();');
  });
});

describe('one workout start or finish at a time', () => {
  function expectTransitionHeldBefore(body: string, markers: string[], early = 'if (transitionHeld()) return;') {
    const held = body.indexOf(early);
    expect(held, 'no transitionHeld() early return').toBeGreaterThanOrEqual(0);
    for (const marker of markers) {
      const at = body.indexOf(marker);
      expect(at, `${marker} not found`).toBeGreaterThanOrEqual(0);
      expect(held, `transitionHeld() must come before ${marker}`).toBeLessThan(at);
    }
  }

  it('refuses a start, finish, step move, exercise pick or log while one is out, and says why', () => {
    expect(callbackBody('transitionHeld')).toContain('showMotorNotice(transitionPendingNotice(transition));');
    expectTransitionHeldBefore(
      callbackBody('startWorkoutTemplate'),
      ["setTransition('start');", "requestTransition('/api/sessions'"],
      "if (transitionHeld()) return 'in_flight';"
    );
    expectTransitionHeldBefore(callbackBody('finishActiveWorkout'), ["setTransition('finish');", '/complete', 'setRoutineSteps(']);
    expectTransitionHeldBefore(callbackBody('selectFreeExercise'), ['workoutStartSeqRef.current += 1', 'setSelectedExerciseId(']);
    const step = callbackBody('stepRoutine');
    expect(step.split('if (transitionHeld()) return;').length - 1, 'both branches').toBe(2);
    expectTransitionHeldBefore(step, ['workoutStartSeqRef.current += 1', 'setCurrentStepIdx(']);
    expectTransitionHeldBefore(
      callbackBody('logCompletedSet'),
      ['logsInFlightRef.current.add(', 'setRepConfirm({', 'fetch('],
      'await transitionSettled();'
    );
  });

  it('asks the server about a start or finish that got no answer before counting it as failed', () => {
    for (const [name, request, reconcile] of [
      ['startWorkoutTemplate', "requestTransition('/api/sessions'", "reconcileUnansweredTransition('start', sessionState.activeSessionId ?? null, {"],
      ['finishActiveWorkout', '/complete', "reconcileUnansweredTransition('finish', sessionId)"],
      ['logCompletedSet', '/complete', "reconcileUnansweredTransition('finish', sessionId)"],
    ] as const) {
      const body = callbackBody(name);
      const at = body.indexOf(request, body.indexOf('setTransition('));
      const fin = body.indexOf('} finally {', at);
      const rec = body.indexOf(reconcile, at);
      expect(rec, name).toBeGreaterThan(at);
      // Still in flight while it asks: inside the try, before the transition is cleared.
      expect(rec, name).toBeLessThan(fin);
      expect(body.slice(at, rec), name).toContain('.status === 0)');
    }
  });

  it("has an unanswered start's reconcile check the active session is of the lifter and template it started", () => {
    const body = callbackBody('startWorkoutTemplate');
    const rec = body.indexOf("reconcileUnansweredTransition('start',");
    const end = body.indexOf('});', rec);
    expect(rec).toBeGreaterThanOrEqual(0);
    expect(body.slice(rec, end)).toContain('userId: targetUserId');
    expect(body.slice(rec, end)).toContain('templateId: template.id');
    // Tied to this request: the token its POST carried.
    expect(body.slice(rec, end)).toContain('startToken,');
    const post = body.indexOf("requestTransition('/api/sessions'");
    expect(body.slice(post, rec)).toContain('JSON.stringify({ userId: targetUserId, templateId: template.id, startToken })');
    expect(body.indexOf('const startToken = newStartToken();')).toBeLessThan(post);
  });

  it('has a log made while one is out wait for it, then log only if the step shown is still current', () => {
    const body = callbackBody('logCompletedSet');
    const gate = body.indexOf('if (transitionInFlightRef.current) {');
    const wait = body.indexOf('await transitionSettled();');
    const decide = body.indexOf("if (logAfterTransition(seqBefore, workoutStartSeqRef.current) === 'workout_changed') {");
    expect(gate).toBeGreaterThanOrEqual(0);
    expect(body.indexOf('const seqBefore = workoutStartSeqRef.current;', gate)).toBeLessThan(wait);
    expect(wait).toBeGreaterThan(gate);
    expect(decide).toBeGreaterThan(wait);
    expect(body.slice(decide, decide + 200)).toContain('showMotorNotice(SET_NOT_LOGGED_WORKOUT_CHANGED);');
    // A double tap racing its own set's log still logs nothing, without waiting.
    expect(body.slice(gate, wait)).toContain("return 'not_logged';");
    // Nothing resets the counted reps or reads them before the decision.
    expect(body.slice(0, decide)).not.toContain('resetSetReps(');
    expect(body.indexOf('setRepTrackerRef.current.setReps')).toBeGreaterThan(decide);
    // The wait ends when the transition is cleared, which each start and finish does right before applying its
    // outcome; the auto-log goes through the same log.
    const settle = callbackBody('setTransition');
    expect(settle).toContain('transitionSettledRef.current?.resolve();');
    expect(HOOK).toContain('if (reps != null) void logSetOnce(() => logCompletedSet(reps));');
  });

  it('marks each start and finish in flight from before its request until it ends, however it ends', () => {
    for (const [name, kind, request] of [
      ['startWorkoutTemplate', 'start', "requestTransition('/api/sessions'"],
      ['finishActiveWorkout', 'finish', '/complete'],
      ['logCompletedSet', 'finish', '/complete'],
    ] as const) {
      const body = callbackBody(name);
      const begin = body.indexOf(`setTransition('${kind}');`);
      const at = body.indexOf(request, begin);
      const fin = body.indexOf('} finally {', at);
      expect(begin, name).toBeGreaterThanOrEqual(0);
      expect(begin, name).toBeLessThan(at);
      expect(body.slice(begin, at), name).toContain('try {');
      expect(body.slice(fin, fin + 60), name).toContain('setTransition(null);');
    }
  });

  it("holds a set logged while one is out on its step, logged for its lifter", () => {
    const body = callbackBody('logCompletedSet');
    const afterLog = body.slice(body.indexOf('const repsCompleted'));
    expect(afterLog).toContain('const transition = transitionInFlightRef.current;');
    const held = afterLog.indexOf('if (transition || weightMayBeOnNow()) {');
    expect(held).toBeLessThan(afterLog.indexOf('++workoutStartSeqRef.current'));
    expect(afterLog).toContain('if (transition) showMotorNotice(transitionPendingNotice(transition));');
  });

  it('gives the Companion a Finish Workout for a held last set, as the kiosk has', () => {
    // A last set logged while the weight may be on holds the step and tells the lifter to tap Finish Workout.
    const companion = fs.readFileSync(path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'), 'utf8');
    const at = companion.indexOf('onClick={() => void finishActiveWorkout()}');
    expect(at, 'no Finish Workout on the Companion').toBeGreaterThanOrEqual(0);
    const shown = companion.lastIndexOf('{sessionState.activeSessionId && (', at);
    expect(shown, 'shown while a session is active').toBeGreaterThanOrEqual(0);
    expect(companion.slice(at, companion.indexOf('</button>', at))).toContain('Finish Workout');
    const destructured = companion.slice(0, companion.indexOf('} = swonal;'));
    expect(destructured).toMatch(/^\s+finishActiveWorkout,\s*$/m);
  });

  it('disables the buttons it refuses while one is out', () => {
    const views = path.resolve(__dirname, '../src/client/src/components');
    const kiosk = fs.readFileSync(path.join(views, 'KioskView.tsx'), 'utf8');
    const companion = fs.readFileSync(path.join(views, 'CompanionView.tsx'), 'utf8');
    function expectDisabled(src: string, onClick: string) {
      let at = src.indexOf(onClick);
      expect(at, `${onClick} not found`).toBeGreaterThanOrEqual(0);
      while (at >= 0) {
        const tag = src.slice(src.lastIndexOf('<button', at), src.indexOf('>', src.indexOf('className=', at)));
        expect(tag, onClick).toMatch(/disabled=\{[^}]*swonal\.transitionPending\}/);
        at = src.indexOf(onClick, at + 1);
      }
    }
    for (const onClick of ['startWorkoutTemplate(', 'stepRoutine(-1)', 'stepRoutine(1)', 'completeSet()', 'finishActiveWorkout()', 'selectFreeExercise(ex)']) {
      expectDisabled(kiosk, onClick);
    }
    for (const onClick of ['startWorkoutTemplate(tpl)', 'stepRoutine(-1)', 'stepRoutine(1)', 'completeSet(selectedRpe)', 'finishActiveWorkout()']) {
      expectDisabled(companion, onClick);
    }
  });
});

describe('the web client trusts no cached or missing frame while a paired kiosk relays the motor', () => {
  it("takes the server's relayed flag from each daemon_status and passes it to every liveness check", () => {
    const status = HOOK.slice(HOOK.indexOf("msg.type === 'daemon_status'"), HOOK.indexOf("msg.type === 'session_state'"));
    expect(status).toContain('relayedRef.current = msg.relayed === true;');
    expect(callbackBody('frameNotLiveNow')).toContain(
      'frameIsLive(frameLiveness(), Date.now(), daemonConnectedRef.current, relayedRef.current)'
    );
    expect(callbackBody('weightMayBeOnNow')).toContain('relayedRef.current');
  });

  it('is told by server-app on connect and whenever a paired kiosk starts or stops relaying', () => {
    // The relay itself (a kiosk's frames within a bounded window, none once it leaves) is tested against a
    // running server in relayedDaemonStatus.test.ts.
    const server = fs.readFileSync(path.resolve(__dirname, '../src/server/index.ts'), 'utf8');
    expect(server).toContain('relayed: syncRelaying(),');
    expect(server).not.toContain("type: 'daemon_status', connected:");
    const sync = server.slice(server.indexOf("syncWss.on('connection'"), server.indexOf('// REST Routes'));
    const telemetry = sync.slice(sync.indexOf("type === 'telemetry'"));
    expect(telemetry.indexOf('broadcastRelayChange();')).toBeLessThan(telemetry.indexOf('broadcastToClients(latestTelemetry);'));
    const close = sync.slice(sync.indexOf("client.on('close'"));
    expect(close.indexOf('tonalSyncClients.delete(client);')).toBeLessThan(close.indexOf('broadcastRelayChange();'));
    expect(server).toContain('client.send(JSON.stringify(daemonStatusMessage()));');
  });
});

describe('an owed step load a live frame shows applied', () => {
  it('is dropped on each frame before the owed loads are resent', () => {
    const telemetry = HOOK.slice(HOOK.indexOf("if (msg.type === 'telemetry') {"), HOOK.indexOf("} else if (msg.type === 'error') {"));
    const drop = telemetry.indexOf('owedStepLoadsRef.current = withoutAppliedStepLoads(owedStepLoadsRef.current, frame);');
    expect(drop, 'no drop of an applied owed load').toBeGreaterThanOrEqual(0);
    expect(drop).toBeLessThan(telemetry.indexOf('const resend = stepLoadsToResend('));
  });
});

describe('a manual weight a frame showed accepted leaves the step weight it dropped dropped', () => {
  it('notes each manual send over a dropped step weight, and clears it on a frame showing one', () => {
    const set = callbackBody('setWeight');
    const after = set.indexOf('supersededOwedWeightRef.current = supersededAfterManualSend(');
    const noted = set.indexOf('supersededOwedWeightRef.current = withManualWeightSent(');
    expect(noted, 'no note of the manual weight sent').toBeGreaterThan(after);
    expect(set.slice(noted)).toMatch(
      /withManualWeightSent\(\s*supersededOwedWeightRef\.current,\s*msg,\s*lastFrameRef\.current\s*\);/
    );
    const telemetry = HOOK.slice(HOOK.indexOf("if (msg.type === 'telemetry') {"), HOOK.indexOf("} else if (msg.type === 'error') {"));
    const clear = telemetry.indexOf('supersededOwedWeightRef.current = supersededAfterFrame(supersededOwedWeightRef.current, frame);');
    expect(clear, 'no clear on a frame showing the weight').toBeGreaterThanOrEqual(0);
    // Against the frame before this one, as the send was.
    expect(clear).toBeLessThan(telemetry.indexOf('lastFrameRef.current = frame;'));
  });
});
