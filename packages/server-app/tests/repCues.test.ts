import { describe, expect, it } from 'vitest';
import {
  CLOSING_IN_REPS,
  endOfSetCueDelayMs,
  type RepCue,
  type LoggedSetMark,
  repCueFor,
  repCueTarget,
  WEIGHT_OFF_CUE_GAP_MS,
} from '../src/client/src/utils/repCues';
import { SetRepTracker } from '../src/client/src/utils/setReps';

/** The cue each rep plays when a set is counted one rep per frame, from 1 to `reps`. */
function cuesOneByOne(reps: number, target: number | null): RepCue[] {
  return Array.from({ length: reps }, (_, i) => repCueFor(i, i + 1, target));
}

describe('repCueFor (mirrors the kiosk RepCuePolicy)', () => {
  it('routine set of 10: plain beeps, the 2 reps before the target close in, the target is distinct', () => {
    expect(CLOSING_IN_REPS).toBe(2);
    expect(cuesOneByOne(10, 10)).toEqual([
      ...Array<RepCue>(7).fill('rep'),
      'closing_in',
      'closing_in',
      'target_reached',
    ]);
  });

  it('reps past the target keep counting with the plain beep, and the target cue plays once', () => {
    const cues = cuesOneByOne(13, 10);
    expect(cues[9]).toBe('target_reached');
    expect(cues.slice(10)).toEqual(['rep', 'rep', 'rep']);
    expect(cues.filter((c) => c === 'target_reached')).toHaveLength(1);
  });

  it('free lift (no target): every rep is the plain beep', () => {
    expect(cuesOneByOne(15, null)).toEqual(Array<RepCue>(15).fill('rep'));
    expect(repCueFor(0, 1, undefined)).toBe('rep');
  });

  it('short sets: every rep before the last closes in', () => {
    expect(cuesOneByOne(3, 3)).toEqual(['closing_in', 'closing_in', 'target_reached']);
    expect(cuesOneByOne(2, 2)).toEqual(['closing_in', 'target_reached']);
    expect(cuesOneByOne(1, 1)).toEqual(['target_reached']);
    expect(cuesOneByOne(4, 4)).toEqual(['rep', 'closing_in', 'closing_in', 'target_reached']);
  });

  it('a target below 1, or no counted rep, plays the plain beep', () => {
    expect(repCueFor(0, 1, 0)).toBe('rep');
    expect(repCueFor(2, 3, -5)).toBe('rep');
    expect(repCueFor(0, 0, 2)).toBe('rep');
  });

  it('a jump of two reps is cued for where the count lands', () => {
    expect(repCueFor(0, 2, 10)).toBe('rep'); // the V1 reports its first rep late: 0 then 2
    expect(repCueFor(6, 8, 10)).toBe('closing_in');
    expect(repCueFor(8, 10, 10)).toBe('target_reached');
    expect(repCueFor(9, 11, 10)).toBe('target_reached');
    expect(repCueFor(0, 2, 2)).toBe('target_reached');
    expect(repCueFor(10, 12, 10)).toBe('rep');
  });
});

describe('endOfSetCueDelayMs', () => {
  it('waits for a weight-off cue that just played, not for one long over', () => {
    expect(endOfSetCueDelayMs(10_000, 10_000)).toBe(WEIGHT_OFF_CUE_GAP_MS);
    expect(endOfSetCueDelayMs(10_040, 10_000)).toBe(WEIGHT_OFF_CUE_GAP_MS - 40);
    expect(endOfSetCueDelayMs(10_000 + WEIGHT_OFF_CUE_GAP_MS, 10_000)).toBe(0);
    expect(endOfSetCueDelayMs(60_000, 10_000)).toBe(0);
  });

  it('no weight-off cue yet: no wait; a clock reading before it: at most the full gap', () => {
    expect(endOfSetCueDelayMs(10_000, null)).toBe(0);
    expect(endOfSetCueDelayMs(9_000, 10_000)).toBe(WEIGHT_OFF_CUE_GAP_MS);
  });
});

describe('repCueTarget: a logged step has no target until the routine advances', () => {
  /** Feed board counts as the hook does, returning the cue each counted rep plays. */
  function cues(tracker: SetRepTracker, counts: number[], setKey: string, stepTarget: number, mark: () => LoggedSetMark | null) {
    return counts.map((count) => {
      const before = tracker.setReps;
      const generation = tracker.generation;
      const reps = tracker.onFrame(count, setKey);
      const previous = tracker.generation === generation ? before : 0;
      return repCueFor(previous, reps, repCueTarget(stepTarget, mark(), setKey, tracker.generation));
    });
  }

  it('reps after the log on the same step play the plain beep; the next step counts toward its own target', () => {
    const tracker = new SetRepTracker();
    let mark: LoggedSetMark | null = null;
    expect(cues(tracker, [2, 3], 'u:0:ex', 3, () => mark)).toEqual(['closing_in', 'target_reached']);
    // Logged with the weight still on (the step has not advanced yet).
    tracker.reset();
    mark = { setKey: 'u:0:ex', generation: tracker.generation };
    expect(cues(tracker, [4, 5, 6], 'u:0:ex', 3, () => mark)).toEqual(['rep', 'rep', 'rep']);
    // Without the mark the logged step's target would still apply.
    const unmarked = new SetRepTracker();
    cues(unmarked, [2, 3], 'u:0:ex', 3, () => null);
    unmarked.reset();
    expect(cues(unmarked, [4, 5, 6], 'u:0:ex', 3, () => null)).toEqual(['closing_in', 'closing_in', 'target_reached']);
    // The routine advanced (step 1): a new set, counted toward its own target again.
    expect(cues(tracker, [7, 8, 9], 'u:1:ex', 3, () => mark)).toEqual(['closing_in', 'closing_in', 'target_reached']);
  });

  it('keeps the target for another set: other key or generation, and never adds one in Free Lift', () => {
    const mark = { setKey: 'u:0:ex', generation: 4 };
    expect(repCueTarget(5, mark, 'u:0:ex', 4)).toBeNull();
    expect(repCueTarget(5, mark, 'u:0:ex', 5)).toBe(5);
    expect(repCueTarget(5, mark, 'partner:0:ex', 5)).toBe(5);
    expect(repCueTarget(5, null, 'u:0:ex', 4)).toBe(5);
    expect(repCueTarget(null, null, 'u:0:ex', 4)).toBeNull();
  });
});
