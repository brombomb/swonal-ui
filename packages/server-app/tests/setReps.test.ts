import { describe, expect, it } from 'vitest';
import {
  autoLogReps,
  continueBelowOf,
  decideRepsToLog,
  isLoggedForCurrentSet,
  isRepConfirmForSet,
  isRoutineStillCurrent,
  isWorkoutEnded,
  loggedSetOutcome,
  type LogSetResult,
  parseEnteredReps,
  recordSessionPr,
  takeSessionPrs,
  repCountGuard,
  resetRepsIfSameSet,
  SetRepTracker,
  setKeyOf,
  setLogGuard,
  type InFlightSlot,
  setLogKey,
  singleFlight,
  suggestedReps,
  trackSetReps,
} from '../src/client/src/utils/setReps';
import { setPlanForStep } from '../src/client/src/utils/setPlan';
import type { RoutineStep } from '../src/client/src/types';
import {
  COMPLETE_SET_UNCONFIRMED_REPLY,
  executeCoachSuggestedAction,
  type VoiceActionHandlers,
} from '../src/client/src/utils/voiceCommands';

function deferred<T>() {
  let resolve: (v: T) => void = () => {};
  let reject: (e: unknown) => void = () => {};
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

describe('decideRepsToLog (issue #16)', () => {
  it('logs an uncounted timed set without inventing its placeholder rep', () => {
    expect(decideRepsToLog(undefined, 0, 1, true)).toEqual({ kind: 'log', reps: 0 });
    expect(decideRepsToLog(undefined, 3, 1, true)).toEqual({ kind: 'log', reps: 3 });
    expect(decideRepsToLog(undefined, 0, 1, false)).toEqual({ kind: 'confirm', suggestedReps: 1 });
  });

  it('logs counted reps as-is', () => {
    expect(decideRepsToLog(undefined, 7, 10)).toEqual({ kind: 'log', reps: 7 });
    expect(decideRepsToLog(undefined, 3, undefined)).toEqual({ kind: 'log', reps: 3 });
  });

  it('always uses an explicit rep count, even with the counter at 0', () => {
    expect(decideRepsToLog(12, 0, 10)).toEqual({ kind: 'log', reps: 12 });
    expect(decideRepsToLog(8, 5, 10)).toEqual({ kind: 'log', reps: 8 });
  });

  it('asks when nothing was counted, prefilled with the step target', () => {
    expect(decideRepsToLog(undefined, 0, 8)).toEqual({ kind: 'confirm', suggestedReps: 8 });
  });

  it('asks in Free Lift, prefilled with 10', () => {
    expect(decideRepsToLog(undefined, 0, undefined)).toEqual({ kind: 'confirm', suggestedReps: 10 });
    expect(decideRepsToLog(null, -1, null)).toEqual({ kind: 'confirm', suggestedReps: 10 });
  });

  it('keeps the suggestion within 1 to 500', () => {
    expect(suggestedReps(0)).toBe(10);
    expect(suggestedReps(-3)).toBe(10);
    expect(suggestedReps(900)).toBe(500);
    expect(suggestedReps(1)).toBe(1);
  });
});

describe('parseEnteredReps', () => {
  it('accepts 1 to 500', () => {
    expect(parseEnteredReps('12')).toBe(12);
    expect(parseEnteredReps(' 5 ')).toBe(5);
    expect(parseEnteredReps('500')).toBe(500);
  });

  it('rejects blank, 0, out of range and non-integers', () => {
    for (const bad of ['', '0', '501', '-4', '2.5', 'abc', '1e2']) {
      expect(parseEnteredReps(bad)).toBeNull();
    }
  });
});

describe('voice "complete set"', () => {
  /** `result` is what the hook's logCompletedSet did with the live held count. */
  function handlers(result: LogSetResult | Error) {
    let calls = 0;
    const h: VoiceActionHandlers = {
      currentWeightLb: 45,
      activeUnit: 'LB',
      exercises: [],
      setTargetWeight: () => {},
      setWeightEnabled: () => {},
      toggleWeight: () => {},
      setWeightMode: () => ({ mode: 'standard', modifierPct: 0 }),
      stepRoutine: () => {},
      selectExercise: () => {},
      skipRest: () => {},
      completeSet: () => {
        calls += 1;
        return result instanceof Error ? Promise.reject(result) : Promise.resolve(result);
      },
    };
    return { h, calls: () => calls };
  }
  const say = (h: VoiceActionHandlers) =>
    executeCoachSuggestedAction({ type: 'complete_set', label: 'Complete & Log Set' }, h);

  it('confirms only once the set was logged', async () => {
    const { h, calls } = handlers('logged');
    const reply = say(h);
    expect(calls()).toBe(1); // logged at once, not after a microtask
    expect(await reply).toMatch(/set logged/i);
  });

  it('does not claim a set was logged when the log opened the rep prompt', async () => {
    const { h } = handlers('needs_reps');
    const reply = await say(h);
    expect(reply).not.toMatch(/set logged/i);
    expect(reply).toMatch(/no reps counted/i);
  });

  it('says what the log did, not what a count read earlier suggested', async () => {
    // The held count changed between the render that started the coach request and the log:
    // the reply follows the log in both directions.
    expect(await say(handlers('logged').h)).toMatch(/set logged/i);
    expect(await say(handlers('needs_reps').h)).toMatch(/no reps counted/i);
  });

  it('does not claim a set was logged when nothing was logged', async () => {
    for (const r of ['not_logged', 'set_changed', new Error('offline')] as const) {
      expect(await say(handlers(r).h)).not.toMatch(/set logged/i);
    }
  });

  it('a request that failed without an answer says the set may be stored, not that it failed', async () => {
    // The write may have committed before the connection dropped: a retry could log it twice.
    expect(await say(handlers(new Error('Failed to fetch')).h)).toBe(COMPLETE_SET_UNCONFIRMED_REPLY);
    // A definite refusal (HTTP error) still says it was not logged.
    expect(await say(handlers('not_logged').h)).toMatch(/could not log the set/i);
  });

  it('a second "complete set" while the first is logging posts nothing and says what the first log did', async () => {
    // What the hook hands the voice actions: the set log behind singleFlight.
    let logs = 0;
    let finishLog: (r: LogSetResult) => void = () => {};
    const slot: InFlightSlot<LogSetResult> = { current: null };
    const h: VoiceActionHandlers = {
      ...handlers('logged').h,
      completeSet: () =>
        singleFlight(slot, 'u-alex:0:ex-bench#0', () => {
          logs += 1;
          return new Promise<LogSetResult>((resolve) => {
            finishLog = resolve;
          });
        }),
    };
    const first = say(h); // e.g. Send
    const second = say(h); // Enter (or voice) before the set POST returns
    expect(logs).toBe(1);
    finishLog('logged');
    expect(await first).toMatch(/set logged/i);
    expect(await second).toMatch(/set logged/i);
    expect(logs).toBe(1);
  });

  it('a "complete set" for the next set logs it, even while the previous log is still finishing', async () => {
    // As in the hook: the slot is keyed by the set and the tracker generation when asked. The log
    // resets the held count once its POST returns, then still reads the body, may complete the
    // workout and refreshes history; the next set's reps can be counted meanwhile (Free Lift: same set key).
    const key = setKeyOf({ userId: 'u-alex', stepIdx: 0, exerciseId: 'ex-bench' });
    const tracker = new SetRepTracker();
    const slot: InFlightSlot<LogSetResult> = { current: null };
    const posted: number[] = [];
    const firstPost = deferred<void>();
    const firstTail = deferred<void>();
    const log = async (): Promise<LogSetResult> => {
      const first = posted.length === 0;
      posted.push(tracker.setReps);
      if (first) await firstPost.promise;
      tracker.reset(); // the POST returned: the next set starts at 0
      if (first) await firstTail.promise;
      return 'logged';
    };
    const h: VoiceActionHandlers = {
      ...handlers('logged').h,
      completeSet: () => singleFlight(slot, setLogKey(key, tracker.generation, 0), log),
    };
    for (const reps of [0, 3, 5, 0]) tracker.onFrame(reps, key); // 5 reps, then weight off (the V1 reads 0)
    const first = say(h);
    const repeat = say(h); // the same set again while its POST runs: shared
    firstPost.resolve();
    await new Promise((r) => setTimeout(r, 0));
    // The first log's tail is still pending; the next set is lifted and completed.
    for (const reps of [1, 2, 3, 0]) tracker.onFrame(reps, key);
    expect(tracker.setReps).toBe(3);
    const next = say(h);
    expect(posted).toEqual([5, 3]);
    expect(await next).toMatch(/set logged/i);
    firstTail.resolve();
    expect(await first).toMatch(/set logged/i);
    expect(await repeat).toMatch(/set logged/i);
    expect(posted).toEqual([5, 3]);
  });
});

describe('a stored set whose response body is unreadable', () => {
  it('reads a normal response', () => {
    expect(loggedSetOutcome({ newPr: true, partnerRotation: null })).toEqual({ newPr: true, partnerRotation: false });
    expect(
      loggedSetOutcome({ newPr: false, partnerRotation: { rotatedToUserId: 'u-sam', targetWeightLb: 40 } })
    ).toEqual({ newPr: false, partnerRotation: true });
  });

  it('takes a rotation whose weight was overtaken during its lookup as a rotation (nothing sent for the next step)', () => {
    expect(loggedSetOutcome({ newPr: false, partnerRotation: null, partnerRotationSuperseded: true })).toEqual({
      newPr: false,
      partnerRotation: true,
    });
    expect(loggedSetOutcome({ newPr: false, partnerRotation: null, partnerRotationSuperseded: false })).toEqual({
      newPr: false,
      partnerRotation: false,
    });
  });

  it("takes a Work-In set that made no rotation as a rotation (nothing sent over the partner's turn)", () => {
    expect(
      loggedSetOutcome({ newPr: false, partnerRotation: null, partnerRotationSuperseded: false, partnerTurnHeld: true })
    ).toEqual({ newPr: false, partnerRotation: true });
    expect(
      loggedSetOutcome({ newPr: false, partnerRotation: null, partnerRotationSuperseded: false, partnerTurnHeld: false })
    ).toEqual({ newPr: false, partnerRotation: false });
  });

  it('counts as logged with no PR, and as a possible partner rotation (nothing sent for the next step)', () => {
    // logCompletedSet passes `await resp.json().catch(() => null)`.
    expect(loggedSetOutcome(null)).toEqual({ newPr: false, partnerRotation: true });
    expect(loggedSetOutcome('not json')).toEqual({ newPr: false, partnerRotation: true });
  });
});

describe('singleFlight', () => {
  it('returns the pending call to a second caller with the same key and runs once', async () => {
    const slot: InFlightSlot<string> = { current: null };
    const d = deferred<string>();
    let runs = 0;
    const run = () => {
      runs += 1;
      return d.promise;
    };
    const a = singleFlight(slot, 'set#1', run);
    const b = singleFlight(slot, 'set#1', run);
    expect(b).toBe(a);
    expect(runs).toBe(1);
    d.resolve('logged');
    expect(await a).toBe('logged');
    expect(await b).toBe('logged');
  });

  it('runs a call for another key on its own, and the older call does not free the newer slot', async () => {
    const slot: InFlightSlot<string> = { current: null };
    const older = deferred<string>();
    const newer = deferred<string>();
    let runs = 0;
    const a = singleFlight(slot, 'set#1', () => {
      runs += 1;
      return older.promise;
    });
    const b = singleFlight(slot, 'set#2', () => {
      runs += 1;
      return newer.promise;
    });
    expect(b).not.toBe(a);
    expect(runs).toBe(2);
    older.resolve('first');
    expect(await a).toBe('first');
    // Still the newer call's slot: a repeat for set#2 shares it.
    expect(singleFlight(slot, 'set#2', () => Promise.resolve('again'))).toBe(b);
    newer.resolve('second');
    expect(await b).toBe('second');
    expect(slot.current).toBeNull();
  });

  it('runs again once the call has settled, also after a failure', async () => {
    const slot: InFlightSlot<string> = { current: null };
    let runs = 0;
    await expect(
      singleFlight(slot, 'set#1', () => {
        runs += 1;
        return Promise.reject(new Error('offline'));
      })
    ).rejects.toThrow('offline');
    expect(slot.current).toBeNull();
    await expect(
      singleFlight(slot, 'set#1', () => {
        runs += 1;
        throw new Error('sync');
      })
    ).rejects.toThrow('sync');
    expect(slot.current).toBeNull();
    expect(
      await singleFlight(slot, 'set#1', () => {
        runs += 1;
        return 'logged';
      })
    ).toBe('logged');
    expect(runs).toBe(3);
  });

  it('a tap on Log Set while the auto-log posts the same set shares that log', async () => {
    // Both go through the hook's slot with the key of the set current when they are asked.
    const key = setKeyOf({ userId: 'u-alex', stepIdx: 2, exerciseId: 'ex-bench' });
    const tracker = new SetRepTracker();
    tracker.onFrame(8, key);
    const slot: InFlightSlot<LogSetResult> = { current: null };
    const post = deferred<void>();
    const posted: number[] = [];
    const log = (reps: number) => async (): Promise<LogSetResult> => {
      posted.push(reps);
      await post.promise;
      tracker.reset();
      return 'logged';
    };
    const autoLog = singleFlight(slot, setLogKey(key, tracker.generation, 4), log(8));
    const tap = singleFlight(slot, setLogKey(key, tracker.generation, 4), log(tracker.setReps));
    post.resolve();
    expect(await autoLog).toBe('logged');
    expect(await tap).toBe('logged');
    expect(posted).toEqual([8]);
  });

  it('keys a set by its set key, generation and workout sequence', () => {
    expect(setLogKey('u-alex:0:ex-bench', 2, 0)).toBe(setLogKey('u-alex:0:ex-bench', 2, 0));
    expect(setLogKey('u-alex:0:ex-bench', 2, 0)).not.toBe(setLogKey('u-alex:0:ex-bench', 3, 0));
    expect(setLogKey('u-alex:0:ex-bench', 2, 0)).not.toBe(setLogKey('u-alex:1:ex-row', 2, 0));
    // A routine start or step moves the sequence before the tracker resets.
    expect(setLogKey('u-alex:0:ex-bench', 2, 0)).not.toBe(setLogKey('u-alex:0:ex-bench', 2, 1));
  });
});

describe('SetRepTracker (V1 board zeroes reps when the weight turns off)', () => {
  type Frame = [reps: number, enabled: boolean];
  const KEY = setKeyOf({ userId: 'u-alex', stepIdx: 0, exerciseId: 'ex-bench' });
  /** Recorded on a real Tonal V1 (daemon WebSocket, printed on change). */
  const v1FourReps: Frame[] = [
    [0, true], // weight on
    [2, true], // the board reports the first rep late
    [3, true],
    [4, true],
    [0, false], // weight off: reps reset in the same frame
  ];
  const replay = (t: SetRepTracker, frames: Frame[], key = KEY) =>
    frames.reduce((_, [reps]) => t.onFrame(reps, key), 0);

  it('Complete & Log Set after weight off logs 4, no prompt', () => {
    const t = new SetRepTracker();
    expect(replay(t, v1FourReps)).toBe(4);
    expect(decideRepsToLog(undefined, t.setReps, undefined)).toEqual({ kind: 'log', reps: 4 });
  });

  it('routine auto-log on disengage with target 4 logs 4', () => {
    const t = new SetRepTracker();
    let wasEnabled = false;
    let autoLogged: number | null = null;
    for (const [reps, enabled] of v1FourReps) {
      const setReps = t.onFrame(reps, KEY);
      if (wasEnabled && !enabled) autoLogged = autoLogReps(setReps, 4);
      wasEnabled = enabled;
    }
    expect(autoLogged).toBe(4);
    expect(autoLogReps(0, 4)).toBeNull(); // the raw disengage frame alone
    expect(autoLogReps(3, 4)).toBeNull();
    expect(autoLogReps(0, 0)).toBeNull();
  });

  it('shows the count while lifting and keeps it after weight off', () => {
    const t = new SetRepTracker();
    expect(v1FourReps.map(([reps]) => t.onFrame(reps, KEY))).toEqual([0, 2, 3, 4, 4]);
  });

  it('starts the next set from 0 after logging', () => {
    const t = new SetRepTracker();
    replay(t, v1FourReps);
    t.reset();
    expect(t.onFrame(0, KEY)).toBe(0);
    expect(decideRepsToLog(undefined, t.setReps, undefined)).toEqual({ kind: 'confirm', suggestedReps: 10 });
    expect(replay(t, [[1, true], [6, true], [0, false]])).toBe(6);
  });

  it('does not count the board leftover again when logged with the weight still on', () => {
    const t = new SetRepTracker();
    replay(t, [[0, true], [4, true]]);
    t.reset();
    expect(t.onFrame(4, KEY)).toBe(0);
    expect(t.onFrame(0, KEY)).toBe(0);
    replay(t, [[0, true], [4, true]]);
    t.reset();
    expect(replay(t, [[4, true], [5, true], [6, true], [0, false]])).toBe(2);
  });

  it('resets on an exercise or step change', () => {
    const t = new SetRepTracker();
    const ROW = setKeyOf({ userId: 'u-alex', stepIdx: 1, exerciseId: 'ex-row' });
    replay(t, v1FourReps);
    expect(t.onFrame(0, ROW)).toBe(0);
    replay(t, [[0, true], [5, true]], KEY);
    expect(t.onFrame(5, ROW)).toBe(0);
    expect(t.onFrame(6, ROW)).toBe(1);
  });

  it('resets when the user switches: one lifter\'s reps are never logged for another', () => {
    const t = new SetRepTracker();
    replay(t, v1FourReps);
    expect(t.onFrame(0, setKeyOf({ userId: 'u-taylor', stepIdx: 0, exerciseId: 'ex-bench' }))).toBe(0);
  });

  it('keys the set by user, step and exercise, not by session', () => {
    // Free Lift creates its session while logging the first set; that must not reset the count.
    const key = setKeyOf({ userId: 'u-alex', stepIdx: 0, exerciseId: 'ex-bench' });
    expect(key).toBe(KEY);
    expect(key).not.toBe(setKeyOf({ userId: 'u-taylor', stepIdx: 0, exerciseId: 'ex-bench' }));
    expect(key).not.toBe(setKeyOf({ userId: 'u-alex', stepIdx: 1, exerciseId: 'ex-bench' }));
    expect(key).not.toBe(setKeyOf({ userId: 'u-alex', stepIdx: 0, exerciseId: 'ex-row' }));
    expect(key).not.toBe(setKeyOf({ userId: null, stepIdx: 0, exerciseId: 'ex-bench' }));
  });

  it('re-grip within a set: the latest engagement wins (not the max, not the sum)', () => {
    const t = new SetRepTracker();
    replay(t, v1FourReps);
    expect(replay(t, [[0, true], [0, false]])).toBe(4); // re-engaged without reps: keep 4
    expect(replay(t, [[0, true], [2, true], [3, true], [0, false]])).toBe(3);
    const t2 = new SetRepTracker();
    replay(t2, [[0, true], [8, true], [0, false]]);
    expect(replay(t2, [[0, true], [5, true], [0, false]])).toBe(5);
  });

  describe('a routine set paused before its target', () => {
    const LOAD = { target_weight_lb: 40, profile_mode: 'standard', modifier_pct: 0 };
    /** Weight on, `reps` counted one by one, weight off (the V1 board reads 0 in that frame). */
    const engagement = (t: SetRepTracker, reps: number, target: number | null, load = LOAD, key = KEY) => {
      for (let r = 0; r <= reps; r++) t.onFrame(r, key, true, target, load);
      return t.onFrame(0, key, false, target, load);
    };

    it('goes on from its held count, also twice, and reaches the auto-log', () => {
      const t = new SetRepTracker();
      expect(engagement(t, 3, 8)).toBe(3);
      expect(t.pausedReps).toBe(0);
      expect(engagement(t, 2, 8)).toBe(5);
      expect(t.pausedReps).toBe(3);
      expect(engagement(t, 0, 8)).toBe(5);
      expect(engagement(t, 3, 8)).toBe(8);
      expect(autoLogReps(t.setReps, 8)).toBe(8);
      t.reset();
      expect(engagement(t, 2, 8)).toBe(2);
    });

    it('is replaced once at its target, or with no target', () => {
      for (const target of [5, 4, null]) {
        const t = new SetRepTracker();
        engagement(t, 5, target);
        expect(engagement(t, 2, target)).toBe(2);
      }
    });

    it('goes on in Free Lift until it is logged, one pause or two, at the same load', () => {
      const t = new SetRepTracker();
      expect(engagement(t, 12, Infinity)).toBe(12);
      expect(engagement(t, 3, Infinity)).toBe(15);
      expect(engagement(t, 2, Infinity)).toBe(17);
      expect(engagement(t, 2, Infinity, { ...LOAD, target_weight_lb: 45 })).toBe(2);
      expect(engagement(t, 1, Infinity, { ...LOAD, target_weight_lb: 45, profile_mode: 'chains' })).toBe(1);
      t.reset();
      expect(engagement(t, 2, Infinity, { ...LOAD, target_weight_lb: 45, profile_mode: 'chains' })).toBe(2);
      t.reset();
      expect(engagement(t, 2, Infinity)).toBe(2);
      expect(engagement(t, 2, Infinity, LOAD, setKeyOf({ userId: 'u-alex', stepIdx: 0, exerciseId: 'ex-row' }))).toBe(2);
    });

    it('goes on at a changed weight on a routine step, and says which reps were done at which', () => {
      const t = new SetRepTracker();
      const lift = (reps: number, lb: number, mode = 'standard') => {
        const load = { ...LOAD, target_weight_lb: lb, profile_mode: mode };
        for (let r = 0; r <= reps; r++) t.onFrame(r, KEY, true, 12, load, true);
        return t.onFrame(0, KEY, false, 12, load, true);
      };
      expect(lift(4, 30)).toBe(4);
      expect(t.weightParts(4)).toBeNull();
      expect(lift(2, 35)).toBe(6);
      expect(t.pausedReps).toBe(4);
      expect(lift(6, 35)).toBe(12);
      expect(t.weightParts(12)).toEqual([{ weightLb: 30, reps: 4 }, { weightLb: 35, reps: 8 }]);
      expect(t.weightParts(11)).toEqual([{ weightLb: 30, reps: 4 }, { weightLb: 35, reps: 7 }]);
      // Corrected back to the reps before the change: at their weight, not the one the set ended at
      expect(t.weightParts(4)).toEqual([{ weightLb: 30, reps: 4 }]);
      t.reset();
      expect(lift(3, 35)).toBe(3);
      expect(t.weightParts(3)).toBeNull();
      expect(lift(1, 35, 'chains')).toBe(1);
      expect(t.weightParts(1)).toBeNull();
    });

    it('goes on by the exercise: not off the Tonal, not on a one-side move in Free Lift', () => {
      const ex = (over: object) => ({ unilateral: false, ...over });
      expect(continueBelowOf(ex({ sides: 'together' }), false, null)).toBe(Infinity);
      expect(continueBelowOf(ex({ sides: 'alternating', unilateral: true }), false, null)).toBe(Infinity);
      expect(continueBelowOf(ex({ sides: 'one-side', unilateral: true }), false, null)).toBeNull();
      expect(continueBelowOf(ex({ unilateral: true }), false, null)).toBeNull();
      expect(continueBelowOf(null, false, null)).toBe(Infinity);
      expect(continueBelowOf(ex({ sides: 'one-side', unilateral: true }), true, 8)).toBe(8);
      expect(continueBelowOf(ex({}), true, null)).toBeNull();
      expect(continueBelowOf(ex({ place: 'off-tonal' }), false, null)).toBeNull();
      expect(continueBelowOf(ex({ place: 'off-tonal' }), true, 8)).toBeNull();
    });

    it('is replaced at another weight, mode or modifier', () => {
      const ecc = { target_weight_lb: 40, profile_mode: 'eccentric', modifier_pct: 20 };
      for (const change of [{ target_weight_lb: 45 }, { profile_mode: 'chains' }, { modifier_pct: 25 }]) {
        const t = new SetRepTracker();
        engagement(t, 3, 8, ecc);
        expect(engagement(t, 2, 8, { ...ecc, ...change })).toBe(2);
      }
    });

    it('is replaced when the board restarts its count with the weight on', () => {
      const t = new SetRepTracker();
      for (const r of [0, 1, 2, 3, 0, 1]) t.onFrame(r, KEY, true, 8, LOAD);
      expect(t.setReps).toBe(1);
    });

    it('sees a new engagement on a board that keeps its count at weight off and shows no 0 between', () => {
      const t = new SetRepTracker();
      const heavier = { ...LOAD, target_weight_lb: 50 };
      t.onFrame(3, KEY, true, 8, LOAD);
      t.onFrame(3, KEY, false, 8, LOAD);
      expect(t.onFrame(1, KEY, true, 8, LOAD)).toBe(4);
      t.onFrame(1, KEY, false, 8, LOAD);
      t.onFrame(0, KEY, true, 8, LOAD);
      t.onFrame(3, KEY, true, 8, LOAD);
      t.onFrame(3, KEY, false, 8, LOAD);
      expect(t.onFrame(1, KEY, true, 8, heavier)).toBe(1);
    });

    it('never adds the reps of a late frame that reads the weight off', () => {
      const t = new SetRepTracker();
      engagement(t, 5, 8);
      for (let i = 0; i < 3; i++) {
        expect(t.onFrame(5, KEY, false, 8, LOAD)).toBe(5);
        expect(t.onFrame(0, KEY, false, 8, LOAD)).toBe(5);
      }
      expect(engagement(t, 2, 8)).toBe(7);
      // Nor does it drop the reps from before the pause.
      expect(t.onFrame(2, KEY, false, 8, LOAD)).toBe(7);
      expect(engagement(t, 1, 8)).toBe(8);
    });

    it('never goes on for another set', () => {
      const t = new SetRepTracker();
      engagement(t, 3, 8);
      expect(engagement(t, 2, 8, LOAD, setKeyOf({ userId: 'u-alex', stepIdx: 1, exerciseId: 'ex-bench' }))).toBe(2);
    });

    it('stays on its side of a one-side move, and Side 2 starts at 0', () => {
      // A per-side set is two steps of one exercise and set number: the step index keeps them apart.
      const sideStep = (side: 1 | 2): RoutineStep => ({
        exerciseId: 'ex-pallof', blockIndex: 0, stepIndex: side - 1, setNumber: 1, side,
        targetReps: 8, targetWeightLb: 40, mode: 'standard', modifierPct: 0,
      }) as RoutineStep;
      const keyOf = (stepIdx: number) => setKeyOf({ userId: 'u-alex', stepIdx, exerciseId: 'ex-pallof' });
      const t = new SetRepTracker();
      engagement(t, 3, 8, LOAD, keyOf(0));
      expect(engagement(t, 2, 8, LOAD, keyOf(0))).toBe(5);
      expect(setPlanForStep(sideStep(1), 'ex-pallof').side).toBe(1);
      expect(engagement(t, 2, 8, LOAD, keyOf(1))).toBe(2);
      expect(t.pausedReps).toBe(0);
      expect(setPlanForStep(sideStep(2), 'ex-pallof').side).toBe(2);
    });

    it('goes on through trackSetReps, which reads the weight and load from the frame', () => {
      const t = new SetRepTracker();
      const frame = (rep_count: number, weight_enabled: boolean, target_weight_lb = 40) => ({
        ...LOAD, rep_count, weight_enabled, target_weight_lb,
      });
      const feed = (f: ReturnType<typeof frame>) => trackSetReps(t, f, KEY, 8);
      [frame(0, true), frame(3, true), frame(0, false), frame(0, true)].forEach(feed);
      expect(feed(frame(1, true))).toBe(4);
      feed(frame(0, false));
      feed(frame(0, true, 45));
      expect(feed(frame(1, true, 45))).toBe(1);
    });
  });

  it('works the same with a board that keeps the count at weight off', () => {
    const t = new SetRepTracker();
    expect(replay(t, [[0, true], [4, true], [4, false]])).toBe(4);
    expect(new SetRepTracker().onFrame(-1, KEY)).toBe(0);
  });
});

describe('a cached telemetry replay (snapshot) never counts reps', () => {
  it('keeps the held count when the server replays an old frame on connect', () => {
    const tracker = new SetRepTracker();
    const key = 'u1:0:ex-bench';
    // The server's cache holds rep_count 6 from an earlier set; it replays it when this client connects.
    expect(trackSetReps(tracker, { rep_count: 6, snapshot: true }, key)).toBe(0);
    // Live frames: weight off, the board at 0. Nothing was counted for the current set.
    expect(trackSetReps(tracker, { rep_count: 0 }, key)).toBe(0);
    // Live counting still works as before.
    expect(trackSetReps(tracker, { rep_count: 3 }, key)).toBe(3);
    expect(trackSetReps(tracker, { rep_count: 9, snapshot: true }, key)).toBe(3);
    expect(trackSetReps(tracker, { rep_count: 0 }, key)).toBe(3);
  });
});

describe('"No reps counted" prompt is bound to the set that opened it', () => {
  const bench = setKeyOf({ userId: 'u-alex', stepIdx: 0, exerciseId: 'ex-bench' });
  const request = { suggestedReps: 10, rpe: 8, setKey: bench, sessionId: 'session-1', generation: 3, workoutSeq: 1 };

  it('applies while the same set is current', () => {
    expect(isRepConfirmForSet(request, bench, 'session-1', 3)).toBe(true);
  });

  it('does not apply after the user or exercise changed (e.g. from another client)', () => {
    const taylor = setKeyOf({ userId: 'u-taylor', stepIdx: 0, exerciseId: 'ex-bench' });
    expect(isRepConfirmForSet(request, taylor, 'session-1', 3)).toBe(false);
    expect(isRepConfirmForSet(request, setKeyOf({ userId: 'u-alex', stepIdx: 0, exerciseId: 'ex-row' }), 'session-1', 3)).toBe(false);
    expect(isRepConfirmForSet(null, bench, 'session-1', 3)).toBe(false);
  });

  it('does not apply after its workout ended or another one started (e.g. finished from another client)', () => {
    expect(isRepConfirmForSet(request, bench, null, 3)).toBe(false);
    expect(isRepConfirmForSet(request, bench, 'session-2', 3)).toBe(false);
  });

  it('opened before a Free Lift session existed, applies to the session that logging creates', () => {
    const freeLift = { ...request, sessionId: null };
    expect(isRepConfirmForSet(freeLift, bench, null, 3)).toBe(true);
    expect(isRepConfirmForSet(freeLift, bench, 'session-1', 3)).toBe(true);
  });

  it('a matching set_logged before the confirm logs nothing, even before React re-renders', () => {
    // The prompt opens; another client logs this set; its broadcast resets the tracker. The confirm
    // handler still sees the old `repConfirm` (setRepConfirm(null) has not been rendered yet) and the
    // same set key and session, but reads the generation from the tracker.
    const t = new SetRepTracker();
    t.onFrame(0, bench);
    const open = { ...request, generation: t.generation };
    expect(isRepConfirmForSet(open, bench, 'session-1', t.generation)).toBe(true);
    t.reset(); // set_logged for the current set
    expect(isRepConfirmForSet(open, bench, 'session-1', t.generation)).toBe(false);
  });
});

describe('set generation', () => {
  const bench = setKeyOf({ userId: 'u-alex', stepIdx: 0, exerciseId: 'ex-bench' });
  const row = setKeyOf({ userId: 'u-alex', stepIdx: 1, exerciseId: 'ex-row' });

  it('stays the same within a set and changes when it ends', () => {
    const t = new SetRepTracker();
    t.onFrame(0, bench);
    const start = t.generation;
    [[0, true], [2, true], [4, true], [0, false], [0, true], [3, true], [0, false]].forEach(([reps]) =>
      t.onFrame(reps as number, bench)
    );
    expect(t.generation).toBe(start); // lifting, weight off and a re-grip: the same set
    t.reset();
    const afterReset = t.generation;
    expect(afterReset).not.toBe(start); // logged, reset, workout ended
    t.onFrame(0, row);
    expect(t.generation).not.toBe(afterReset); // step or exercise changed
  });
});

describe('a log applies its results only while its set is current', () => {
  it('a log without an expected set (tap, voice, auto-log) is for the set current when it starts', () => {
    const tracker = new SetRepTracker();
    const workoutSeq = { current: 0 };
    tracker.onFrame(5, 'u-alex:0:ex-bench');
    const isSameSet = setLogGuard(tracker, workoutSeq);
    expect(isSameSet()).toBe(true);
    tracker.onFrame(6, 'u-alex:0:ex-bench'); // more reps in the same set
    expect(isSameSet()).toBe(true);
    // While its POST /sessions runs, another client logs this set: set_logged resets the tracker.
    tracker.reset();
    expect(isSameSet()).toBe(false); // so this client doesn't post the same set again
  });

  it('a routine started while a Free Lift log waits for its session stops that log, before the routine resets the tracker', () => {
    const tracker = new SetRepTracker();
    const workoutSeq = { current: 0 };
    tracker.onFrame(5, 'u-alex:0:ex-bench');
    const isSameSet = setLogGuard(tracker, workoutSeq);
    // startWorkoutTemplate moves the sequence at once; it resets the tracker only after its own
    // POST /sessions returns, which can be after the Free Lift session response.
    workoutSeq.current += 1;
    expect(isSameSet()).toBe(false);
  });

  it('a prompt confirmation is for the set that opened the prompt', () => {
    const tracker = new SetRepTracker();
    const workoutSeq = { current: 2 };
    const opened = { generation: tracker.generation, workoutSeq: workoutSeq.current };
    expect(setLogGuard(tracker, workoutSeq, opened)()).toBe(true);
    // Checked against the prompt's set, not the one current when the confirmation starts.
    workoutSeq.current += 1; // e.g. a routine started (its session request still running)
    expect(setLogGuard(tracker, workoutSeq, opened)()).toBe(false);
    workoutSeq.current = 2;
    tracker.reset(); // or the set was logged elsewhere
    expect(setLogGuard(tracker, workoutSeq, opened)()).toBe(false);
  });

  it('a prompt confirmation whose set ended meanwhile applies nothing (not even its Free Lift session)', () => {
    // E.g. a routine started while the confirmation's POST /sessions ran.
    const tracker = new SetRepTracker();
    const workoutSeq = { current: 0 };
    const isSameSet = setLogGuard(tracker, workoutSeq, { generation: tracker.generation, workoutSeq: 0 });
    workoutSeq.current += 1;
    expect(isSameSet()).toBe(false);
  });
});

describe('a stored log resets the count only while its set is current', () => {
  it("keeps the next set's reps when the server's set_logged broadcast reset the count before the HTTP answer", () => {
    const tracker = new SetRepTracker();
    tracker.onFrame(8, 'u-alex:0:ex-bench');
    const isSameCount = repCountGuard(tracker);
    // The POST /sets is out. Its own set_logged broadcast comes first and resets the count...
    tracker.reset();
    // ...then the lifter does 3 reps of the next set (the board counts on from 8).
    tracker.onFrame(11, 'u-alex:0:ex-bench');
    expect(tracker.setReps).toBe(3);
    // The 201 comes in late: no reset over the next set's reps.
    expect(resetRepsIfSameSet(isSameCount, () => tracker.reset())).toBe(false);
    expect(tracker.setReps).toBe(3);
  });

  it('leaves the count alone once the step, exercise or lifter moved on while the write was out', () => {
    const tracker = new SetRepTracker();
    tracker.onFrame(6, 'u-alex:2:ex-bench');
    const isSameCount = repCountGuard(tracker);
    // A new set key resets the tracker (the setKey effect, or the tracker's own key check).
    tracker.onFrame(0, 'u-alex:3:ex-row');
    let resets = 0;
    expect(resetRepsIfSameSet(isSameCount, () => (resets += 1))).toBe(false);
    expect(resets).toBe(0);
  });

  it('still clears the logged reps when only the workout seq moved (the same exercise re-picked), so they are not logged twice', () => {
    const tracker = new SetRepTracker();
    const workoutSeq = { current: 4 };
    tracker.onFrame(8, 'u-alex:0:ex-bench');
    const isSameSet = setLogGuard(tracker, workoutSeq);
    const isSameCount = repCountGuard(tracker);
    // Bench re-picked from the library while the POST was out: seq+1, same set key, tracker untouched.
    workoutSeq.current += 1;
    expect(isSameSet()).toBe(false);
    expect(resetRepsIfSameSet(isSameCount, () => tracker.reset())).toBe(true);
    expect(tracker.setReps).toBe(0);
  });

  it("takes the prompt's generation as the logged count's", () => {
    const tracker = new SetRepTracker();
    tracker.onFrame(0, 'u-alex:0:ex-bench');
    const opened = tracker.generation;
    tracker.reset();
    expect(repCountGuard(tracker, { generation: opened })()).toBe(false);
    expect(repCountGuard(tracker, { generation: tracker.generation })()).toBe(true);
  });

  it('starts the next set at 0 when the logged set is still current', () => {
    const tracker = new SetRepTracker();
    const workoutSeq = { current: 0 };
    tracker.onFrame(8, 'u-alex:0:ex-bench');
    expect(setLogGuard(tracker, workoutSeq)()).toBe(true);
    expect(resetRepsIfSameSet(repCountGuard(tracker), () => tracker.reset())).toBe(true);
    expect(tracker.setReps).toBe(0);
  });
});

describe('a logged set advances or finishes only the routine it was logged in', () => {
  it('continues while the routine and its shared session are current', () => {
    expect(isRoutineStillCurrent(4, 4, 'session-1', 'session-1')).toBe(true);
    // Shared session not reported yet, or the workout was completed elsewhere.
    expect(isRoutineStillCurrent(4, 4, 'session-1', null)).toBe(true);
    expect(isRoutineStillCurrent(4, 4, 'session-1', undefined)).toBe(true);
  });

  it('stops when another workout started on this client', () => {
    expect(isRoutineStillCurrent(4, 5, 'session-1', 'session-1')).toBe(false);
  });

  it('stops when the shared session was replaced (e.g. by another client) while the set was logged', () => {
    // Otherwise a final set would send weight off and skip rest, and complete session-1, which
    // clears session-2 as the active workout on the server.
    expect(isRoutineStillCurrent(4, 4, 'session-1', 'session-2')).toBe(false);
  });
});

describe('a workout completed or replaced elsewhere ends the held set', () => {
  it('ends on completion or replacement', () => {
    expect(isWorkoutEnded('session-1', null)).toBe(true);
    expect(isWorkoutEnded('session-1', undefined)).toBe(true);
    expect(isWorkoutEnded('session-1', 'session-2')).toBe(true);
  });

  it('keeps the count while the session stays, or when a first Free Lift session appears', () => {
    expect(isWorkoutEnded('session-1', 'session-1')).toBe(false);
    expect(isWorkoutEnded(null, 'session-1')).toBe(false); // logging the first Free Lift set creates it
    expect(isWorkoutEnded(null, null)).toBe(false);
  });
});

describe('a set logged by another client clears the matching held count', () => {
  const benchSet = { sessionId: 'session-1', exerciseId: 'ex-bench' };

  it('matches the current session and exercise', () => {
    expect(isLoggedForCurrentSet(benchSet, 'session-1', 'ex-bench')).toBe(true);
  });

  it('matches when this client has no session yet (the other client created it)', () => {
    expect(isLoggedForCurrentSet(benchSet, null, 'ex-bench')).toBe(true);
  });

  it('leaves an unrelated set alone', () => {
    expect(isLoggedForCurrentSet(benchSet, 'session-1', 'ex-row')).toBe(false);
    expect(isLoggedForCurrentSet(benchSet, 'session-2', 'ex-bench')).toBe(false);
    expect(isLoggedForCurrentSet(undefined, 'session-1', 'ex-bench')).toBe(false);
    expect(isLoggedForCurrentSet({ sessionId: 'session-1' }, 'session-1', 'ex-bench')).toBe(false);
  });
});

describe('session PRs (recordSessionPr / takeSessionPrs)', () => {
  const hit = (exerciseId: string, maxWeightLb: number) => ({
    exerciseId,
    exerciseName: exerciseId,
    oneRepMaxEstLb: maxWeightLb,
    maxWeightLb,
  });

  it("a failed finish of A followed by workout B keeps A's PR out of B's summary, and for A's retry", () => {
    let list = recordSessionPr([], 'A', hit('squat', 100));
    // A's finish fails: nothing is taken. B logs a PR on the same exercise.
    list = recordSessionPr(list, 'B', hit('squat', 110));
    expect(list).toHaveLength(2);
    const b = takeSessionPrs(list, 'B');
    expect(b.prs).toEqual([hit('squat', 110)]);
    expect(b.rest).toEqual([{ sessionId: 'A', hit: hit('squat', 100) }]);
    // A's finish retried: its own PR, unchanged.
    const a = takeSessionPrs(b.rest, 'A');
    expect(a.prs).toEqual([hit('squat', 100)]);
    expect(a.rest).toEqual([]);
  });

  it("replaces a session's earlier PR on the same exercise in place", () => {
    let list = recordSessionPr([], 'A', hit('squat', 100));
    list = recordSessionPr(list, 'A', hit('bench', 80));
    list = recordSessionPr(list, 'A', hit('squat', 105));
    expect(takeSessionPrs(list, 'A').prs).toEqual([hit('squat', 105), hit('bench', 80)]);
  });

  it('takes nothing for no session', () => {
    const list = recordSessionPr([], 'A', hit('squat', 100));
    expect(takeSessionPrs(list, null)).toEqual({ prs: [], rest: list });
  });
});
