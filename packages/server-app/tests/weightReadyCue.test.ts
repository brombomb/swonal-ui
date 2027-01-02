import { describe, expect, it } from 'vitest';
import {
  WEIGHT_READY_SETTLE_MS,
  WEIGHT_READY_TOLERANCE_LB,
  WeightReadyCueTracker,
} from '../src/client/src/utils/weightReadyCue';
import { soundEngine } from '../src/client/src/utils/soundEngine';

describe('WeightReadyCueTracker (mirrors kiosk WeightReadyCuePolicy)', () => {
  it('does not play on cold connect without a pending load', () => {
    const tracker = new WeightReadyCueTracker();
    expect(tracker.hasPending).toBe(false);
    expect(tracker.onFrame(45, false, false, 1_000)).toBe(false);
    expect(tracker.onFrame(45, false, false, 5_000)).toBe(false);
    expect(tracker.onFrame(50, false, false, 10_000)).toBe(false);
  });

  it('plays once when commanded target weight confirms while disengaged', () => {
    const tracker = new WeightReadyCueTracker();
    tracker.onWeightCommanded(55, 1_000);
    expect(tracker.hasPending).toBe(true);

    // Old weight still reported by motor board.
    expect(tracker.onFrame(45, false, false, 1_033)).toBe(false);
    // Target reached, but still within settle window.
    expect(tracker.onFrame(55, false, false, 1_000 + WEIGHT_READY_SETTLE_MS - 1)).toBe(false);
    // Settle window elapsed and target confirmed -> fires once.
    expect(tracker.onFrame(55, false, false, 1_000 + WEIGHT_READY_SETTLE_MS)).toBe(true);
    expect(tracker.hasPending).toBe(false);
  });

  it('respects 0.25 lb confirmation tolerance', () => {
    const tracker = new WeightReadyCueTracker();
    tracker.onWeightCommanded(50, 1_000);

    expect(tracker.onFrame(50 + WEIGHT_READY_TOLERANCE_LB + 0.01, false, false, 1_500)).toBe(false);
    expect(tracker.onFrame(50 - WEIGHT_READY_TOLERANCE_LB - 0.01, false, false, 1_533)).toBe(false);
    expect(tracker.hasPending).toBe(true);

    expect(tracker.onFrame(50 + WEIGHT_READY_TOLERANCE_LB, false, false, 1_566)).toBe(true);
    expect(tracker.hasPending).toBe(false);
  });

  it('does not replay on subsequent identical 30 Hz frames', () => {
    const tracker = new WeightReadyCueTracker();
    tracker.onWeightCommanded(60, 1_000);

    expect(tracker.onFrame(60, false, false, 1_300)).toBe(true);
    for (let i = 1; i <= 10; i++) {
      expect(tracker.onFrame(60, false, false, 1_300 + i * 33)).toBe(false);
    }
  });

  it('does not play while weight is engaged and does not fire stale chime on later disengage', () => {
    const tracker = new WeightReadyCueTracker();
    tracker.onWeightCommanded(65, 1_000);

    expect(tracker.onFrame(65, true, false, 1_300)).toBe(false);
    expect(tracker.hasPending).toBe(false);

    // Later disengage must not replay a stale chime.
    expect(tracker.onFrame(65, false, false, 15_000)).toBe(false);
  });

  it('waits while held for switch load and plays once switch hold clears', () => {
    const tracker = new WeightReadyCueTracker();
    tracker.onWeightCommanded(70, 1_000);

    expect(tracker.onFrame(70, false, true, 1_300)).toBe(false);
    expect(tracker.hasPending).toBe(true);
    expect(tracker.onFrame(70, false, false, 1_333)).toBe(true);
    expect(tracker.hasPending).toBe(false);
  });

  it('handles rapid successive weight changes without double-firing', () => {
    const tracker = new WeightReadyCueTracker();
    let firedCount = 0;

    tracker.onWeightCommanded(45, 1_000);
    if (tracker.onFrame(45, false, false, 1_033)) firedCount++;
    if (tracker.onFrame(45, false, false, 1_066)) firedCount++;

    tracker.onWeightCommanded(50, 1_100);
    if (tracker.onFrame(50, false, false, 1_133)) firedCount++;
    if (tracker.onFrame(50, false, false, 1_166)) firedCount++;

    tracker.onWeightCommanded(55, 1_200);
    if (tracker.onFrame(55, false, false, 1_233)) firedCount++;
    if (tracker.onFrame(55, false, false, 1_400)) firedCount++;
    expect(firedCount).toBe(0);

    if (tracker.onFrame(55, false, false, 1_450)) firedCount++;
    if (tracker.onFrame(55, false, false, 1_483)) firedCount++;
    expect(firedCount).toBe(1);
  });

  it('slow motor load fires on first confirming frame after settle window', () => {
    const tracker = new WeightReadyCueTracker();
    tracker.onWeightCommanded(80, 1_000);

    expect(tracker.onFrame(45, false, false, 1_300)).toBe(false);
    expect(tracker.onFrame(45, false, false, 1_450)).toBe(false);
    expect(tracker.onFrame(80, false, false, 1_500)).toBe(true);
  });

  it('clear cancels pending confirmation', () => {
    const tracker = new WeightReadyCueTracker();
    tracker.onWeightCommanded(50, 1_000);
    tracker.clear();
    expect(tracker.hasPending).toBe(false);
    expect(tracker.onFrame(50, false, false, 1_500)).toBe(false);
  });

  it('soundEngine exposes playWeightReady and respects muted state', () => {
    expect(typeof soundEngine.playWeightReady).toBe('function');
    const prevMuted = soundEngine.isMuted();
    try {
      soundEngine.setMuted(true);
      expect(() => soundEngine.playWeightReady()).not.toThrow();
    } finally {
      soundEngine.setMuted(prevMuted);
    }
  });
});
