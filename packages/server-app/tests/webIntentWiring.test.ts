import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

// No React test harness: this pins the hook's wiring from its source. The web client only asks: every load the app
// makes is one step intent (a kiosk sends it while the weight is off and owes it while it is on; server-app gets it
// as two flagged loads and refuses them while the weight is on), no app path
// turns the weight off, and a workout start or finish changes this client only once the server said yes.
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

const APP_PATHS = [
  'logCompletedSet',
  'completeWorkout',
  'finishActiveWorkout',
  'startWorkoutTemplate',
  'stepRoutine',
  'selectFreeExercise',
  'switchUser',
];

describe('the web client asks for step loads and never turns the weight off to make one', () => {
  it.each(APP_PATHS)('%s sends no disable_weight and no load of its own', (name) => {
    const body = callback(name);
    expect(body).not.toContain('disable_weight');
    expect(body).not.toContain("type: 'set_accessory'");
    expect(body).not.toContain("type: 'set_weight'");
    expect(body).not.toMatch(/\bsetWeight\(/);
    expect(body).not.toMatch(/\bsetAccessory\(/);
    expect(body).not.toContain('setAccessoryMessage(');
    expect(body).not.toContain('setWeightMessage(');
  });

  it.each(['logCompletedSet', 'completeWorkout', 'startWorkoutTemplate', 'stepRoutine', 'selectFreeExercise', 'switchUser'])(
    '%s asks for its load through sendStepIntent',
    (name) => {
      expect(callback(name)).toContain('sendStepIntent(');
    }
  );

  it("flags the lifter's own attachment pick, so it is refused under load instead of turning the weight off", () => {
    expect(callback('setAccessory')).toContain('sendWs(setAccessoryMessage(accessory, true));');
  });

  it("turns the weight off only for the lifter's own Weight Off", () => {
    const uses = hook.split('disable_weight').length - 1;
    // setWeightEnabled's, and the dial toggle's on a move done off the Tonal (a tap there never engages).
    expect(uses).toBe(2);
    expect(callback('setWeightEnabled')).toContain("sendWs({ type: enabled ? 'enable_weight' : 'disable_weight' });");
    expect(callback('toggleWeight')).toMatch(/if \(isOffTonal\(activeExercise\)\) \{\s*const off = sendWs\(\{ type: 'disable_weight' \}\);/);
  });

  it('sends a step_load where the server holds step loads (a kiosk), else the two loads flagged', () => {
    const body = callback('sendStepIntent');
    const supported = body.indexOf('if (stepLoadsSupportedRef.current) {');
    expect(supported).toBeGreaterThanOrEqual(0);
    expect(body.indexOf('stepLoadMessage(', supported)).toBeGreaterThan(supported);
    // The flagged pair goes out through sendFlaggedStepLoad (an owed step load's delivery uses it too).
    expect(body.indexOf('sendFlaggedStepLoad(ws, { accessory, load: sentLoad });')).toBeGreaterThan(supported);
    // Both flagged (flaggedStepLoadMessages, tests/owedStepLoad.test.ts).
    const flagged = callback('sendFlaggedStepLoad');
    expect(flagged).toContain('flaggedStepLoadMessages({ accessory, load }, requests)');
    expect(hook).toContain('stepLoadsSupportedRef.current = msg.stepLoads === true;');
    // A refusal of the flagged loads says the step's load was not loaded; the lifter's own pick resets that.
    // Per command: the lifter's own tap of one kind doesn't take the refusal of the step's other load.
    expect(flagged).toContain('if (accessory) lastLoadWasAppRef.current.set_accessory = true;');
    expect(flagged).toContain('if (load) lastLoadWasAppRef.current.set_weight = true;');
    expect(callback('setWeight')).toContain('lastLoadWasAppRef.current.set_weight = false;');
    expect(callback('setWeight')).not.toContain('set_accessory = false');
    expect(callback('setAccessory')).toContain('lastLoadWasAppRef.current.set_accessory = false;');
    expect(callback('setAccessory')).not.toContain('set_weight = false');
    expect(hook).toContain('refusalNotice(msg, lastLoadWasAppRef.current)');
  });

  it('names the lifter of every step load made for a lifter, so the kiosk drops it after a switch', () => {
    // Its count of lifter changes too, so server-app never owes its weight for a lifter chosen meanwhile.
    expect(callback('logCompletedSet')).toMatch(/const lifterId = activeUser\.id;[\s\S]*await [\s\S]*sendStepIntent\([\s\S]*?,\s*lifterId,\s*lifterSeq,\s*sessionId\s*\)/);
    expect(callback('startWorkoutTemplate')).toMatch(/sendStepIntent\([\s\S]*?,\s*targetUserId,\s*lifterSeq,[\s\S]*?session\?\.id \?\? null\s*\)/);
    const step = callback('stepRoutine');
    expect(step.match(/sendStepIntent\(/g)).toHaveLength(2);
    expect(step.match(/activeUser\?\.id\s*\)/g)).toHaveLength(2);
    expect(callback('switchUser')).toMatch(/sendStepIntent\([\s\S]*?,\s*userId,\s*lifterSeq,\s*undefined,\s*records\s*\)/);
    expect(callback('selectFreeExercise')).toMatch(/sendStepIntent\([\s\S]*?,\s*activeUser\?\.id\s*\)/);
    expect(callback('completeWorkout')).toMatch(/const lifterId = activeUser\?\.id;[\s\S]*sendStepIntent\([^)]*,\s*lifterId, undefined, null\)/);
  });

  it("drops a lifter switch's suggested weight if the step or exercise changed while the records loaded", () => {
    const body = callback('switchUser');
    const seq = body.indexOf('const seq = workoutStartSeqRef.current;');
    expect(seq).toBeGreaterThanOrEqual(0);
    expect(body.indexOf('await ')).toBeGreaterThan(seq);
    const check = body.indexOf('seq === workoutStartSeqRef.current');
    expect(check).toBeGreaterThan(body.lastIndexOf('await '));
    expect(body.indexOf('sendStepIntent(')).toBeGreaterThan(check);
  });

  it("drops a lifter switch's suggested weight if a newer switch started while the records loaded", () => {
    const body = callback('switchUser');
    const seq = body.indexOf('const switchSeq = ++switchUserSeqRef.current;');
    expect(seq).toBeGreaterThan(body.indexOf("sendWs({ type: 'set_active_user', userId });"));
    expect(body.indexOf('await ')).toBeGreaterThan(seq);
    const check = body.indexOf('switchSeq === switchUserSeqRef.current');
    expect(check).toBeGreaterThan(body.lastIndexOf('await '));
    expect(body.indexOf('sendStepIntent(')).toBeGreaterThan(check);
  });

  it("logs the rep prompt's count through the set's single-flight slot, so an auto-log in flight isn't doubled", () => {
    expect(callback('confirmRepCount')).toContain('return logSetOnce(() => logCompletedSet(reps, request.rpe, request));');
  });

  it("keeps a refused step load's notice until the step changes", () => {
    expect(hook).toContain(
      'showMotorNotice(notice, null, isStepLoadRefusal(notice) || isUnconfirmedLoadNotice(notice));'
    );
    const show = callback('showMotorNotice');
    expect(show).toContain('motorNoticeStickyRef.current = notice;');
    expect(show.indexOf('if (untilStepChanges) {')).toBeLessThan(show.indexOf('setTimeout('));
    expect(show).toContain('motorNoticeStickySeqRef.current = stickySeq ?? appLoadSeqRef.current;');
    // A passing notice doesn't drop it: it is shown again once that notice's few seconds are up.
    expect(show).not.toMatch(/motorNoticeStickyRef\.current = (false|null|untilStepChanges)/);
    expect(show.slice(show.indexOf('setTimeout('))).toContain('setMotorNotice(motorNoticeStickyRef.current);');
    // A step change clears it, unless it is about the loads this step change sent. A lifter switch doesn't: the
    // step, and its refused load, stay the same.
    expect(hook).toContain("const stepKey = `${installedIndex}:${installedSteps[installedIndex]?.exerciseId ?? activeExercise?.id ?? 'none'}`;");
    const effect = hook.indexOf('if (\n      motorNoticeStickyRef.current &&');
    expect(effect).toBeGreaterThanOrEqual(0);
    const end = hook.indexOf('}, [', effect);
    // A workout started or ended is a step change too, even on the same step index and exercise.
    expect(hook.slice(end, hook.indexOf(';', end))).toBe('}, [stepKey, installedSteps])');
    const body = hook.slice(effect, end);
    expect(body).toContain(
      'stepChangeClearsStepLoadRefusal(motorNoticeStickySeqRef.current, appLoadSeqAtStepChangeRef.current)'
    );
    // A passing notice shown over it isn't cut short.
    expect(body).toContain('if (!motorNoticeTimerRef.current) setMotorNotice(null);');
    expect(body.indexOf('appLoadSeqAtStepChangeRef.current = appLoadSeqRef.current;')).toBeGreaterThan(
      body.indexOf('setMotorNotice(null);')
    );
    // Each flagged app load is counted before it goes out, so its refusal is tagged with it.
    // A delivery of an owed load (tests/owedStepLoadWiring.test.ts) is not counted: its refusal is the step's again.
    const send = callback('sendStepIntent');
    const flagged = send.indexOf('sendFlaggedStepLoad(ws, { accessory, load: sentLoad });');
    expect(flagged).toBeGreaterThanOrEqual(0);
    const bump = send.lastIndexOf('appLoadSeqRef.current += 1;', flagged);
    expect(bump).toBeGreaterThan(send.indexOf('// server-app or an older kiosk'));
    expect(callback('sendFlaggedStepLoad')).not.toContain('appLoadSeqRef');
  });

  it('never resends a step load on reconnect', () => {
    const open = hook.indexOf('ws.onopen = () => {');
    const body = hook.slice(open, hook.indexOf('ws.onmessage', open));
    expect(body).not.toContain('sendStepIntent');
    expect(body).not.toContain('step_load');
  });

  it("shows only the answer to its own newest step load (and a same-step load's AUTO_UNKNOWN refusal)", () => {
    const at = hook.indexOf("msg.type === 'step_load_status'");
    expect(at).toBeGreaterThanOrEqual(0);
    // stepLoadAnswerEffect (motorCommands.test.ts) ignores any answer but the newest step load's (and an AUTO_UNKNOWN
    // refusal of one sent for the step shown: autoStepLoad.test.ts).
    expect(hook.slice(at, at + 600).replace(/\s+/g, ' ')).toContain(
      'stepLoadAnswerEffect( status, lastStepLoadIdRef.current, motorNoticeStepLoadIdRef.current, stepLoadsForStepRef.current )'
    );
  });

  it('keeps the step when the socket is closed', () => {
    for (const name of ['stepRoutine', 'selectFreeExercise']) {
      const body = callback(name);
      const notice = body.indexOf('showMotorNotice(NOT_CONNECTED);');
      expect(notice, name).toBeGreaterThanOrEqual(0);
      expect(body.indexOf('workoutStartSeqRef.current += 1;'), name).toBeGreaterThan(notice);
    }
  });

  it('starts no workout and switches no lifter with the socket closed', () => {
    const start = callback('startWorkoutTemplate');
    const notice = start.indexOf('showMotorNotice(NOT_CONNECTED);');
    expect(notice).toBeGreaterThanOrEqual(0);
    expect(start.indexOf("fetch('/api/sessions'")).toBeGreaterThan(notice);
    const sw = callback('switchUser');
    const swNotice = sw.indexOf('showMotorNotice(NOT_CONNECTED);');
    expect(swNotice).toBeGreaterThanOrEqual(0);
    expect(sw.indexOf("sendWs({ type: 'set_active_user'")).toBeGreaterThan(swNotice);
  });

  it.each(['logCompletedSet', 'completeWorkout', 'startWorkoutTemplate', 'switchUser'])(
    '%s says so when its step load could not be sent',
    (name) => {
      const body = callback(name);
      // No bare call: every result is read.
      expect(body).not.toMatch(/^\s*sendStepIntent\(/m);
      expect(body).toMatch(/showMotorNotice\((LOAD_NOT_SENT|NEXT_LOAD_NOT_SENT)\)/);
    }
  );
});

describe('a workout start or finish changes this client only once the server said yes', () => {
  it('start: nothing changes before a 2xx', () => {
    const body = callback('startWorkoutTemplate');
    const post = body.indexOf("fetch('/api/sessions'");
    const notOk = body.indexOf('if (!resp.ok) {');
    expect(post).toBeGreaterThanOrEqual(0);
    expect(notOk).toBeGreaterThan(post);
    expect(body.slice(notOk, body.indexOf('}', notOk))).toContain("startFailedNotice(resp.status, body)");
    for (const change of [
      "type: 'clear_queued_workout'",
      'setActiveTemplateName(template.name);',
      'setRoutineSteps(steps);',
      'setCurrentStepIdx(0);',
      'sendStepIntent(',
      "sendWs({ type: 'reset_reps' });",
    ]) {
      expect(body.indexOf(change), change).toBeGreaterThan(notOk);
    }
    expect(body).toContain('showMotorNotice(START_UNREACHABLE);');
  });

  it('start: clears only the queued workout shown when it was tapped, by its queuedAt', () => {
    const body = callback('startWorkoutTemplate');
    const read = body.indexOf('const queuedWhenTapped = sessionState.queuedWorkout;');
    expect(read, 'the queued workout is read before the start awaits anything').toBeGreaterThanOrEqual(0);
    expect(read).toBeLessThan(body.indexOf('await '));
    const clear = body.indexOf("{ type: 'clear_queued_workout', queuedAt: queuedWhenTapped.queuedAt }");
    expect(clear).toBeGreaterThan(body.indexOf('if (queuedWhenTapped && !replaceQueueOnHub) {'));
    expect(body.indexOf('if (queuedWhenTapped && !replaceQueueOnHub) {')).toBeGreaterThan(body.indexOf('if (!resp.ok) {'));
    // No clear that would dismiss whatever is queued by the time it arrives.
    expect(body).not.toContain("sendWs({ type: 'clear_queued_workout' });");
  });

  it('start: a pick made while the start is out is newer, and the start leaves it alone', () => {
    const body = callback('startWorkoutTemplate');
    const moved = body.indexOf('const seq = ++workoutStartSeqRef.current;');
    expect(moved, 'the start moves the workout sequence on before it awaits anything').toBeGreaterThanOrEqual(0);
    expect(moved).toBeLessThan(body.indexOf('await '));
    const notOk = body.indexOf('if (!resp.ok) {');
    const sameSeq = body.indexOf("if (seq !== workoutStartSeqRef.current || !ownerMatches) return 'superseded';");
    expect(sameSeq).toBeGreaterThan(notOk);
    for (const change of ['setActiveTemplateName(template.name);', 'setRoutineSteps(steps);', 'setSelectedExerciseId(', 'sendStepIntent(']) {
      expect(body.indexOf(change), change).toBeGreaterThan(sameSeq);
    }
  });

  it('finish: the workout is left only after a 2xx, and only if nothing moved on meanwhile', () => {
    const body = callback('completeWorkout');
    const post = body.indexOf('/complete`');
    // A set log already waiting on its reply must not advance the routine over this finish.
    const moved = body.indexOf('const seq = ++workoutStartSeqRef.current;');
    expect(moved, 'the finish moves the workout sequence on before it awaits anything').toBeGreaterThanOrEqual(0);
    expect(moved).toBeLessThan(body.indexOf('await '));
    const notOk = body.indexOf('if (!resp.ok) {');
    expect(notOk).toBeGreaterThan(post);
    expect(body.slice(notOk, body.indexOf('}', notOk))).toContain('finishFailedNotice(resp.status, body)');
    const sameSeq = body.indexOf('if (seq !== workoutStartSeqRef.current) return true;');
    expect(sameSeq).toBeGreaterThan(notOk);
    for (const change of ['setActiveTemplateName(null);', 'setRoutineSteps([]);', 'sendStepIntent(', 'setLastCompletedWorkoutSummary(']) {
      expect(body.indexOf(change), change).toBeGreaterThan(sameSeq);
    }
    expect(body).toContain('showMotorNotice(FINISH_UNREACHABLE);');
  });

  it("a finished workout's PRs and last-done date are settled even if this client moved on meanwhile", () => {
    const body = callback('completeWorkout');
    const notOk = body.indexOf('if (!resp.ok) {');
    const sameSeq = body.indexOf('if (seq !== workoutStartSeqRef.current) return true;');
    // Taken on every finish the server took, so a later workout's summary never lists these PRs; only this
    // session's, so a PR logged into another session (or after a failed finish of this one) stays for its own.
    const taken = body.indexOf('takeSessionPrs(sessionPrsRef.current, sessionId)');
    expect(taken).toBeGreaterThan(notOk);
    expect(taken).toBeLessThan(sameSeq);
    expect(body).not.toContain('prsAtFinish');
    const log = callback('logCompletedSet');
    expect(log).toContain('recordSessionPr(sessionPrsRef.current, sessionId, prHit)');
    expect(log).not.toContain('sessionPrsRef.current.push(');
    // The routine list's last-done date (applyCompletedSession) follows every completed session.
    const applied = body.indexOf('applyCompletedSession(prev, completed)');
    expect(applied).toBeGreaterThan(notOk);
    expect(applied).toBeLessThan(sameSeq);
  });

  it('a set logged or a step taken while a finish is out does not move the routine on', () => {
    const finish = callback('completeWorkout');
    const inFlight = finish.indexOf('finishesInFlightRef.current += 1;');
    expect(inFlight).toBeGreaterThanOrEqual(0);
    expect(inFlight).toBeLessThan(finish.indexOf('/complete`'));
    expect(finish.slice(finish.indexOf('} finally {'))).toContain('finishesInFlightRef.current -= 1;');
    const log = callback('logCompletedSet');
    const gate = log.indexOf('finishesInFlightRef.current === 0 &&');
    expect(gate).toBeGreaterThanOrEqual(0);
    expect(gate).toBeLessThan(log.indexOf('setCurrentStepIdx(nextIdx);'));
    const step = callback('stepRoutine');
    const stepGate = step.indexOf('if (finishesInFlightRef.current > 0');
    expect(stepGate).toBeGreaterThanOrEqual(0);
    expect(stepGate).toBeLessThan(step.indexOf('sendStepIntent('));
  });

  it('logs no set while a finish is out, so none is stored in the finished workout after its summary', () => {
    const log = callback('logCompletedSet');
    const gate = log.indexOf("if (finishesInFlightRef.current > 0) return 'not_logged';");
    expect(gate).toBeGreaterThanOrEqual(0);
    expect(gate).toBeLessThan(log.indexOf('fetch('));
    expect(gate).toBeLessThan(log.indexOf('await '));
  });

  it('a set logged or a step taken while a start is out does not move the old routine on', () => {
    const start = callback('startWorkoutTemplate');
    const inFlight = start.indexOf('startsInFlightRef.current += 1;');
    expect(inFlight).toBeGreaterThanOrEqual(0);
    expect(inFlight).toBeLessThan(start.indexOf("fetch('/api/sessions'"));
    expect(start.slice(start.indexOf('} finally {'))).toContain('startsInFlightRef.current -= 1;');
    expect(start.indexOf('startsInFlightRef.current -= 1;')).toBeGreaterThan(start.indexOf('body = await resp.json()'));
    const log = callback('logCompletedSet');
    const gate = log.indexOf('startsInFlightRef.current === 0 &&');
    expect(gate).toBeGreaterThanOrEqual(0);
    expect(gate).toBeLessThan(log.indexOf('setCurrentStepIdx(nextIdx);'));
    const step = callback('stepRoutine');
    const stepGate = step.indexOf("if (finishesInFlightRef.current > 0 || startsInFlightRef.current > 0) return 'unchanged';");
    expect(stepGate).toBeGreaterThanOrEqual(0);
    expect(stepGate).toBeLessThan(step.indexOf('sendStepIntent('));
  });

  it('a start moves the routine seq on as it installs the new routine, so an old-routine set log does not advance it', () => {
    const start = callback('startWorkoutTemplate');
    const check = start.indexOf("if (seq !== workoutStartSeqRef.current || !ownerMatches) return 'superseded';");
    expect(check).toBeGreaterThanOrEqual(0);
    const bump = start.indexOf('workoutStartSeqRef.current += 1;', check);
    expect(bump).toBeGreaterThan(check);
    expect(bump).toBeLessThan(start.indexOf('setRoutineSteps(steps);'));
    expect(bump).toBeLessThan(start.indexOf('sendStepIntent('));
    // Nothing after the install compares against the start's own seq.
    expect(start.slice(bump)).not.toMatch(/\bseq\b/);
  });

  it('a start or finish keeps its buttons and guards up until its reply body is read', () => {
    for (const name of ['startWorkoutTemplate', 'completeWorkout']) {
      const body = callback(name);
      const read = body.indexOf('body = await resp.json()');
      expect(read, name).toBeGreaterThanOrEqual(0);
      expect(body.indexOf('} finally {'), name).toBeGreaterThan(read);
      // No await after the guards drop, up to the routine change.
      const after = body.slice(body.indexOf('} finally {'));
      expect(after.slice(0, after.indexOf('sendStepIntent(')), name).not.toContain('await ');
    }
    expect(callback('completeWorkout').indexOf('finishesInFlightRef.current -= 1;')).toBeGreaterThan(
      callback('completeWorkout').indexOf('body = await resp.json()')
    );
  });

  it('a finish that names a session leaves the rest timer to the server, so a refused or stale one keeps it', () => {
    const body = callback('completeWorkout');
    // The skip carries no session: sent for a finish the server refuses, or for an older session, it would clear
    // the rest timer of the workout still active. The server clears it only for the active session it finished.
    const skips = [...body.matchAll(/sendWs\(\{ type: 'skip_rest_timer' \}\)/g)];
    expect(skips.length).toBeLessThanOrEqual(1);
    for (const skip of skips) {
      expect(body.slice(0, skip.index)).toMatch(/if \(!sessionId\) $/);
    }
  });

  it("a finish asks for no attachment once another client's newer workout is the shared one", () => {
    const body = callback('completeWorkout');
    const replaced = body.indexOf(
      'sessionId !== null && sharedSessionIdRef.current !== null && sharedSessionIdRef.current !== sessionId;'
    );
    expect(replaced).toBeGreaterThan(body.indexOf('if (seq !== workoutStartSeqRef.current) return true;'));
    const ask = body.indexOf('sendStepIntent(activeExercise.accessory, null, lifterId, undefined, null)');
    expect(body.slice(replaced, ask)).toContain('!replacedElsewhere &&');
  });

  it('Finish Workout and a logged last set run the same finish', () => {
    expect(callback('finishActiveWorkout')).toContain('completeWorkout(sessionState.activeSessionId, true)');
    expect(callback('logCompletedSet')).toContain('await completeWorkout(sessionId, !result.partnerRotation);');
  });

  it('a logged set advances and asks for the next load, except on a partner rotation or a side switch', () => {
    const body = callback('logCompletedSet');
    // Side 1 -> side 2 of the same set sends nothing, and keeps what is owed for side 1.
    const sideSwitch = body.indexOf('if (isSideSwitch(currentStep, nextStep)) {');
    expect(sideSwitch).toBeGreaterThanOrEqual(0);
    const rotation = body.indexOf('} else if (!result.partnerRotation) {', sideSwitch);
    expect(rotation).toBeGreaterThan(sideSwitch);
    expect(body.slice(sideSwitch, rotation)).toContain('owedStepLoad.stepKept(');
    expect(body.slice(sideSwitch, rotation)).not.toContain('sendStepIntent(');
    expect(body.indexOf('sendStepIntent(', rotation)).toBeGreaterThan(rotation);
    const step = callback('stepRoutine');
    const kept = step.indexOf('if (isSideSwitch(routineSteps[currentStepIdx], step)) {');
    expect(kept).toBeGreaterThanOrEqual(0);
    const keptEnd = step.indexOf("return 'moved';", kept);
    expect(keptEnd).toBeGreaterThan(kept);
    expect(step.slice(kept, keptEnd)).toContain('owedStepLoad.stepKept(');
    expect(step.slice(0, keptEnd)).not.toContain('sendStepIntent(');
  });
});

describe('the Companion has a Finish Workout button, as the kiosk has', () => {
  const companion = fs
    .readFileSync(path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'), 'utf8')
    .replace(/\r\n/g, '\n');

  /** The source of the `<button ...>` element whose handler is `onClick`, from its opening tag to its close. */
  function button(onClick: string): string {
    const at = companion.indexOf(`onClick={() => ${onClick}}`);
    expect(at, `no button for ${onClick}`).toBeGreaterThanOrEqual(0);
    return companion.slice(companion.lastIndexOf('<button', at), companion.indexOf('</button>', at));
  }

  it('shows it while a session is active and opens the finish interstitial wired to save/pause/discard', () => {
    const at = companion.indexOf('setShowFinishModal(true)');
    expect(at, 'no Finish Workout interstitial trigger on the Companion').toBeGreaterThanOrEqual(0);
    const shown = companion.lastIndexOf('{sessionState.activeSessionId && (', at);
    expect(shown, 'shown while a session is active').toBeGreaterThanOrEqual(0);
    expect(companion.slice(shown, at)).not.toContain('</button>');
    const finishBtn = companion.slice(companion.lastIndexOf('<button', at), companion.indexOf('</button>', at));
    expect(finishBtn).toContain('Finish Workout');
    expect(companion).toContain('<FinishWorkoutModal');
    expect(companion).toContain('await finishActiveWorkout()');
    expect(companion).toContain('await pauseActiveWorkout()');
    expect(companion).toContain('await discardActiveWorkout()');
    const destructured = companion.slice(0, companion.indexOf('} = swonal;'));
    expect(destructured).toMatch(/^\s+finishActiveWorkout,\s*$/m);
    expect(destructured).toMatch(/^\s+pauseActiveWorkout,\s*$/m);
    expect(destructured).toMatch(/^\s+discardActiveWorkout,\s*$/m);
  });

  it('greys it and the step buttons while a start or finish is out', () => {
    const at = companion.indexOf('setShowFinishModal(true)');
    const finishBtn = companion.slice(companion.lastIndexOf('<button', at), companion.indexOf('</button>', at));
    expect(finishBtn).toContain('swonal.busy !== null');
    for (const onClick of ['stepRoutine(-1)', 'stepRoutine(1)']) {
      expect(button(onClick), onClick).toContain('disabled={swonal.busy !== null}');
    }
  });
});

describe("on server-app the web client declares a refused step's attachment to the daemon", () => {
  /** The body of the hook's `ws.onmessage` branch for [type], up to the next branch. */
  function branch(type: string): string {
    const start = hook.indexOf(`msg.type === '${type}'`);
    expect(start, `no ${type} branch`).toBeGreaterThanOrEqual(0);
    const end = hook.indexOf('} else if (', start);
    return hook.slice(start, end);
  }

  it("declares the step's attachment when its flagged set_accessory is refused", () => {
    const error = branch('error');
    const refused = error.indexOf("if (notice && isStepLoadRefusal(notice) && msg.command === 'set_accessory') {");
    expect(refused).toBeGreaterThanOrEqual(0);
    expect(error.slice(refused)).toContain('accessoryDeclaration.stepAttachmentRefused()');
  });

  it('notes a declaration the server had no daemon link for, and shows no notice for it', () => {
    const error = branch('error');
    const own = error.indexOf("if (msg.command === 'expect_accessory') {");
    expect(own).toBeGreaterThanOrEqual(0);
    expect(own).toBeLessThan(error.indexOf('refusalNotice('));
    expect(error.slice(own, error.indexOf('refusalNotice('))).toContain(
      "if (msg.code === 'LINK_LOST') accessoryDeclaration.notSent();"
    );
    // server-app refuses no clear for its owner: that is the daemon's NOT_OWNER, an accessory_expectation.
    expect(error.slice(own, error.indexOf('refusalNotice('))).not.toContain('clearRefused');
  });

  it("moves a held declaration with each step's attachment, before that attachment goes out", () => {
    const send = callback('sendFlaggedStepLoad');
    const moved = send.indexOf('accessoryDeclaration.stepAttachmentSent(accessory)');
    expect(moved).toBeGreaterThanOrEqual(0);
    expect(moved).toBeLessThan(send.indexOf('flaggedStepLoadMessages('));
    // Only on the flagged path: a kiosk that holds step loads declares them itself.
    const intent = callback('sendStepIntent');
    expect(intent.indexOf('sendFlaggedStepLoad(')).toBeGreaterThan(
      intent.indexOf('if (stepLoadsSupportedRef.current) {')
    );
  });

  it("never clears it from telemetry, live or cached: a frame matching the attachment may be a paired kiosk's", () => {
    // With a kiosk streaming, server-app merges its frames over the cached daemon frame, so a frame showing the
    // declared attachment doesn't show the daemon has it. The daemon checks its own attachment before holding a press.
    expect(branch('telemetry')).not.toContain('accessoryDeclaration');
    expect(hook).not.toContain('liveFrame');
    expect(hook).not.toContain('liveAccessoryRef');
  });

  it('declares it again whenever the server reports its daemon link up, and notes a daemon link drop when down', () => {
    const status = branch('daemon_status');
    const up = status.indexOf('if (msg.connected && msg.stepLoads !== true) {');
    const down = status.indexOf('} else {', up);
    expect(up).toBeGreaterThanOrEqual(0);
    expect(down).toBeGreaterThan(up);
    expect(status.slice(up, down)).toContain('accessoryDeclaration.reconnected()');
    expect(status.slice(down)).toContain('accessoryDeclaration.linkDropped(true);');
  });

  it("notes a drop of its own socket, and the daemon's replies, so an unconfirmed clear goes out again", () => {
    const close = hook.indexOf('ws.onclose = () => {');
    expect(hook.slice(close, hook.indexOf('};', close))).toContain('accessoryDeclaration.linkDropped();');
    expect(branch('accessory_expectation')).toContain(
      'const retry = accessoryDeclaration.clearRefused(msg.owner, msg.request, msg.persisted);'
    );
    // An earlier owner's unsaved clear a refusal leaves owed goes out at once.
    expect(branch('accessory_expectation')).toContain('if (retry) ws.send(JSON.stringify(retry));');
    expect(branch('accessory_expectation')).toContain(
      // With the request id each reply names: only a clear's own reply settles it.
      'else accessoryDeclaration.replied(msg.expected_accessory, msg.persisted, msg.superseded, msg.request);'
    );
  });

  it('keeps its declaration per tab, with the id of the mount that stored it', () => {
    const create = hook.indexOf(
      'function createAccessoryDeclaration(daemonLinkId: () => string | null): DeclarationTracker {'
    );
    expect(create).toBeGreaterThanOrEqual(0);
    const body = hook.slice(create, hook.indexOf('\n}\n', create));
    // Its own id, made with it: a remount of the hook (Lock Now) is a new owner, so it takes over what the earlier
    // mount left instead of taking that for its own. Named in every message it sends, and stored with what it
    // declares, with the daemon link a clear it couldn't save failed on (see storeDeclaration).
    expect(body).toContain('const ownerId = Math.random().toString(36).slice(2, 10);');
    // With the owner an unsaved clear names, kept apart from a newer declaration.
    expect(body).toContain('new AccessoryDeclaration((declared, unsavedClearOwners) => {');
    expect(body).toContain(
      'storeDeclaration(window.sessionStorage, declared, ownerId, daemonLinkId(), unsavedClearOwners);'
    );
    expect(body).toContain('}, ownerId);');
    expect(hook).toContain('createAccessoryDeclaration(() => daemonLinkIdRef.current)');
    expect(hook.indexOf('const daemonLinkIdRef = useRef<string | null>(null);')).toBeLessThan(
      hook.indexOf('createAccessoryDeclaration(() => daemonLinkIdRef.current)')
    );
    expect(hook).not.toContain('PAGE_ID');
    // Not taken as left behind when made: that waits for the owner check below.
    expect(body).not.toContain('leftBehind');
  });

  it("clears on mount what a gone owner left behind, and never an open (or silent) tab's copy (a duplicated tab)", () => {
    const start = hook.indexOf('if (channel) answerOwnerProbes(channel, declarationOwnerId);');
    expect(start).toBeGreaterThanOrEqual(0);
    const effect = hook.slice(
      hook.lastIndexOf('useEffect(() => {', start),
      hook.indexOf('}, [accessoryDeclaration, declarationOwnerId, sendDeclaration]);', start)
    );
    // The decision (see declarationOwner.test.ts), then the clear: at once if the daemon link is up, else on connect.
    const decide = effect.indexOf(
      'void takeOverIfLeftBehind(storage, channel, declarationOwnerId, () => cancelled).then((leftBehind) => {'
    );
    expect(decide).toBeGreaterThanOrEqual(0);
    const after = effect.slice(decide);
    expect(after).toContain('if (!leftBehind || cancelled) return;');
    // Cleared naming the owner that declared it; a clear the daemon couldn't save only once another daemon link than
    // the one it failed on is seen (now, or by the next daemon_status: the id it is compared with is seeded).
    // One whose resend was out with no reply yet (pending) goes out again on any link, the same one included.
    const read = after.indexOf(
      'const { owner, held, unsavedClearLink, unsavedClearOwners, unsavedClearPending } =\n          leftBehindDeclaration(storage);'
    );
    expect(read).toBeGreaterThanOrEqual(0);
    const left = after.indexOf(
      'accessoryDeclaration.leftBehind(owner, unsavedClearOwners, held, unsavedClearPending);'
    );
    expect(left).toBeGreaterThan(read);
    const seed = after.indexOf('if (daemonLinkIdRef.current === null) daemonLinkIdRef.current = unsavedClearLink;');
    expect(seed).toBeGreaterThan(left);
    const missed = after.indexOf('else if (missedDaemonLinkDrop(unsavedClearLink, daemonLinkIdRef.current)) {');
    expect(missed).toBeGreaterThan(seed);
    const dropped = after.indexOf('accessoryDeclaration.linkDropped(true);', missed);
    const send = after.indexOf(
      'if (declarationLinkUpRef.current) sendDeclaration(accessoryDeclaration.reconnected());'
    );
    expect(dropped).toBeGreaterThan(missed);
    expect(send).toBeGreaterThan(dropped);
    expect(effect).toContain('cancelled = true;');
    expect(effect).toContain('channel?.close();');
    // Its proof it is gone, for the next mount in this tab: noted as it goes (unmount, and a page unload that won't
    // come back), and dropped as it starts (StrictMode's repeated setup ran the cleanup in between).
    expect(effect.indexOf('noteOwnerOpen(storage, declarationOwnerId);')).toBeLessThan(decide);
    expect(effect).toContain("if (storage && !event.persisted) noteOwnerClosed(storage, declarationOwnerId);");
    expect(effect).toContain("window.addEventListener('pagehide', onPageHide);");
    const cleanup = effect.slice(effect.indexOf('return () => {'));
    expect(cleanup).toContain("window.removeEventListener('pagehide', onPageHide);");
    expect(cleanup).toContain('if (storage) noteOwnerClosed(storage, declarationOwnerId);');
  });

  it('notes a daemon link drop it missed while its own socket was down (another daemon link id on reconnect)', () => {
    const status = branch('daemon_status');
    const up = status.indexOf('if (msg.connected && msg.stepLoads !== true) {');
    const down = status.indexOf('} else {', up);
    const upBranch = status.slice(up, down);
    // Checked against the id last seen before that one is replaced, and noted before the re-send, so a clear the
    // daemon couldn't save goes out now (the decision: missedDaemonLinkDrop in accessoryDeclaration.test.ts).
    const missed = upBranch.indexOf('if (missedDaemonLinkDrop(daemonLinkIdRef.current, msg.daemonLinkId)) {');
    expect(missed).toBeGreaterThanOrEqual(0);
    const dropped = upBranch.indexOf('accessoryDeclaration.linkDropped(true);', missed);
    expect(dropped).toBeGreaterThan(missed);
    const stored = upBranch.indexOf(
      "daemonLinkIdRef.current = typeof msg.daemonLinkId === 'string' ? msg.daemonLinkId : null;"
    );
    expect(stored).toBeGreaterThan(dropped);
    expect(upBranch.indexOf('accessoryDeclaration.reconnected()')).toBeGreaterThan(stored);
    expect(status.slice(down)).toContain('daemonLinkIdRef.current = null;');
  });

  it('tracks whether a declaration sent now reaches the daemon', () => {
    const status = branch('daemon_status');
    const down = status.indexOf('} else {');
    expect(status.slice(0, down)).toContain('declarationLinkUpRef.current = true;');
    expect(status.slice(down)).toContain('declarationLinkUpRef.current = false;');
    const close = hook.indexOf('ws.onclose = () => {');
    expect(hook.slice(close, hook.indexOf('};', close))).toContain('declarationLinkUpRef.current = false;');
  });

  it("moves it to the lifter's own pick at once, before the pick goes out", () => {
    const pick = callback('setAccessory');
    const moved = pick.indexOf('sendDeclaration(accessoryDeclaration.lifterPicked(accessory));');
    expect(moved).toBeGreaterThanOrEqual(0);
    expect(moved).toBeLessThan(pick.indexOf('sendWs(setAccessoryMessage(accessory, true));'));
    expect(pick).toContain('[sendWs, sendDeclaration, accessoryDeclaration, owedStepLoad, owedLoadEmptied]');
  });

  it("clears a session end skipped while this client's finish was out, once that finish fails", () => {
    const apply = callback('applySharedSessionId');
    const skipped = apply.indexOf('} else if (!nextSessionId && finishesInFlightRef.current > 0) {');
    expect(skipped).toBeGreaterThan(apply.indexOf('if (sessionEndClearsDeclaration('));
    expect(apply.slice(skipped + 1)).toMatch(/^[^}]*skippedEndRef\.current = sharedSessionIdRef\.current;/);
    const finish = callback('completeWorkout');
    const failed = finish.indexOf('if ((!resp || !resp.ok) && finishedHereRef.current === sessionId) {');
    const applied = finish.indexOf('if (skippedEndRef.current === sessionId && seq === workoutStartSeqRef.current) {');
    expect(applied).toBeGreaterThan(failed);
    expect(finish.slice(applied)).toMatch(/^[^}]*sendDeclaration\(accessoryDeclaration\.workoutEnded\(\)\);/);
    expect(applied).toBeLessThan(finish.indexOf('if (!resp) {'));
    // Forgotten once this finish is answered, either way.
    const forgot = finish.indexOf('if (skippedEndRef.current === sessionId) skippedEndRef.current = null;');
    expect(forgot).toBeGreaterThan(applied);
    expect(forgot).toBeLessThan(finish.indexOf('if (!resp) {'));
  });

  it("applies a bootstrap reply's session only if no session_state came while it was out", () => {
    const boot = callback('refreshBootstrap');
    const start = boot.indexOf('const sessionStateSeqAtStart = sessionStateWsSeqRef.current;');
    expect(start).toBeGreaterThanOrEqual(0);
    expect(start).toBeLessThan(boot.indexOf("await fetch('/api/state'"));
    const guard = boot.indexOf('if (sessionStateWsSeqRef.current === sessionStateSeqAtStart) {');
    expect(guard).toBeGreaterThan(start);
    const guarded = boot.slice(guard, boot.indexOf('}', guard));
    expect(guarded).toContain('applySharedSessionId(data.sessionState?.activeSessionId);');
    expect(guarded).toContain('setSessionState(data.sessionState);');
    expect(boot.slice(0, guard)).not.toContain('applySharedSessionId(');
    const ws = branch('session_state');
    expect(ws.indexOf('sessionStateWsSeqRef.current += 1;')).toBeGreaterThanOrEqual(0);
    expect(ws.indexOf('sessionStateWsSeqRef.current += 1;')).toBeLessThan(ws.indexOf('applySharedSessionId('));
  });

  it('clears it when the shared workout ends with none after it (on another device), not when replaced', () => {
    const apply = callback('applySharedSessionId');
    const ended = apply.indexOf('if (isWorkoutEnded(sharedSessionIdRef.current, nextSessionId)) {');
    expect(ended).toBeGreaterThanOrEqual(0);
    const cleared = apply.indexOf(
      'if (sessionEndClearsDeclaration(sharedSessionIdRef.current, nextSessionId, finishedHereRef.current)) {'
    );
    expect(cleared).toBeGreaterThan(ended);
    expect(apply.slice(cleared)).toMatch(/^[^}]*sendDeclaration\(accessoryDeclaration\.workoutEnded\(\)\);/);
    expect(cleared).toBeLessThan(apply.indexOf('sharedSessionIdRef.current = nextSessionId ?? null;'));
    expect(apply).toContain('[resetSetReps, sendDeclaration, accessoryDeclaration]');
    // Defined before it, as its callback uses it.
    expect(hook.indexOf('const sendDeclaration = useCallback(')).toBeLessThan(
      hook.indexOf('const applySharedSessionId = useCallback(')
    );
  });

  it('clears it when a finish leaves the workout, before the exercise attachment is asked for', () => {
    const finish = callback('completeWorkout');
    const sameSeq = finish.indexOf('if (seq !== workoutStartSeqRef.current) return true;');
    const cleared = finish.indexOf('sendDeclaration(accessoryDeclaration.workoutEnded());', sameSeq);
    expect(cleared).toBeGreaterThan(sameSeq);
    expect(cleared).toBeLessThan(finish.indexOf('sendStepIntent(activeExercise.accessory, null, lifterId, undefined, null)'));
  });

  it("notes its own finish before it goes out, so that finish's session update clears nothing, and restores it on failure", () => {
    const finish = callback('completeWorkout');
    const noted = finish.indexOf('finishedHereRef.current = sessionId;');
    expect(noted).toBeGreaterThanOrEqual(0);
    // Before the request (a session update can come before its reply) and before the moved-on check.
    expect(noted).toBeLessThan(finish.indexOf("resp = await fetch(`/api/sessions/"));
    expect(finish.indexOf('const finishedBefore = finishedHereRef.current;')).toBeLessThan(noted);
    const failed = finish.indexOf('if ((!resp || !resp.ok) && finishedHereRef.current === sessionId) {');
    expect(failed).toBeGreaterThan(noted);
    const restored = finish.indexOf('finishedHereRef.current = finishedBefore;');
    expect(restored).toBeGreaterThan(failed);
    expect(restored).toBeLessThan(finish.indexOf('if (!resp) {'));
    expect(finish.indexOf('if (!resp) {')).toBeGreaterThan(failed);
  });

  it('shows a held button engage as a notice, not as a safety cutout', () => {
    const safety = branch('safety_event');
    const held = safety.indexOf('const held = heldButtonEngageNotice(msg, accessoryDeclaration.current);');
    expect(held).toBeGreaterThanOrEqual(0);
    const heldBody = safety.slice(held, safety.indexOf('setSafetyEvent('));
    expect(heldBody).toContain('if (held) {');
    expect(heldBody).toContain('showMotorNotice(held);');
    expect(heldBody).toContain('return;');
    expect(heldBody).not.toContain('playSafetyCutout');
  });
});

describe('the Free Lift side tag', () => {
  it('moves on only for the move and lifter whose set was logged', () => {
    const log = callback('logCompletedSet');
    expect(log).toContain('freeLiftExerciseRef.current === activeExercise.id');
    expect(log).toContain('(loggedFreeLiftSide === 2 || lifterSeq === lifterChangeSeqRef.current)');
  });

  it('starts at Side 1 for another move and for another lifter', () => {
    expect(hook).toContain('setFreeLiftSide(1);\n  }, [freeLiftExerciseId, activeUser?.id]);');
  });
});

describe('a switch from Side 1 to Side 2', () => {
  it('keeps the notice and the records of the load both sides share', () => {
    for (const path of ['logCompletedSet', 'stepRoutine']) {
      const body = callback(path);
      const at = body.indexOf('sideSwitchToRef.current = nextIdx;');
      expect(at, path).toBeGreaterThan(body.indexOf('if (isSideSwitch('));
      expect(at, path).toBeLessThan(body.indexOf('owedStepLoad.stepKept('));
    }
    const kept = hook.indexOf('if (sideOnly) return;');
    expect(kept).toBeGreaterThan(0);
    expect(kept).toBeLessThan(hook.indexOf('stepChangeClearsStepLoadRefusal(motorNoticeStickySeqRef.current'));
  });
});
