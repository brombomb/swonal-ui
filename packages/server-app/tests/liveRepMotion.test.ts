import { expect, it } from 'vitest';
import { JOINTS, jointAngle, RepMotionTracker } from '../src/client/src/utils/liveRepMotion';

function sampleRep(tracker: RepMotionTracker, start: number, joint: number, end: number, visibleFrames = 8) {
  for (let frame = 0; frame < 8; frame += 1) {
    const angles = JOINTS.map((_, index) => index === joint && frame < visibleFrames
      ? 155 - (155 - end) * Math.sin(frame * Math.PI / 7) : null);
    tracker.sample(angles, start + frame * 100);
  }
  return tracker.finish(start + 800);
}

it('measures movement at any visible joint rather than a fixed joint', () => {
  const tracker = new RepMotionTracker(true);
  expect(sampleRep(tracker, 0, 6, 80)).toEqual({});
  expect(sampleRep(tracker, 800, 6, 115)).toEqual({
    seconds: 0.8,
    comparison: { joint: 'Knee movement', change: 'Less than previous rep' },
  });
  expect(sampleRep(tracker, 1600, 0, 70)).toEqual({ seconds: 0.8 });
  expect(sampleRep(tracker, 2400, 0, 74).comparison).toEqual({
    joint: 'Shoulder movement', change: 'Similar to previous rep',
  });
});

it('withholds motion comparisons if the view changes or the trainer skips rep events', () => {
  const tracker = new RepMotionTracker(true);
  sampleRep(tracker, 0, 7, 65);
  expect(sampleRep(tracker, 800, 7, 90, 5)).toEqual({ seconds: 0.8 });
  expect(sampleRep(tracker, 1600, 6, 90)).toEqual({ seconds: 0.8 });
  expect(tracker.finish(4000, true)).toEqual({});
  expect(sampleRep(tracker, 4000, 6, 115)).toEqual({ seconds: 0.8 });
});

it('withholds motion comparisons when video stalls mid-rep', () => {
  const tracker = new RepMotionTracker(true);
  sampleRep(tracker, 0, 0, 70);
  for (const time of [900, 1000, 1100, 1700, 1800, 1900]) {
    tracker.sample([time === 1700 ? 70 : 160], time);
  }
  expect(tracker.finish(2000)).toEqual({ seconds: 1.2 });
});

it('does not compare the moving side with the resting side of an alternating exercise', () => {
  const tracker = new RepMotionTracker(true);
  for (const activeSide of [0, 1]) {
    for (let frame = 0; frame < 8; frame += 1) {
      const angle = 150 - 65 * Math.sin(frame * Math.PI / 7);
      tracker.sample(activeSide === 0 ? [angle, 150] : [150, angle], activeSide * 800 + frame * 100);
    }
    expect(tracker.finish((activeSide + 1) * 800).comparison).toBeUndefined();
  }
});

it('uses a mid-rep join for interval timing but excludes it from the movement baseline', () => {
  const tracker = new RepMotionTracker();
  expect(sampleRep(tracker, 0, 6, 120)).toEqual({});
  expect(sampleRep(tracker, 800, 6, 75)).toEqual({ seconds: 0.8 });
  expect(sampleRep(tracker, 1600, 6, 77).comparison?.change).toBe('Similar to previous rep');
});

it('preserves a camera stall that crosses a trainer rep event', () => {
  const tracker = new RepMotionTracker(true);
  sampleRep(tracker, 0, 6, 75);
  // Last camera observation was at 700 ms; the trainer completion at 800 ms is not a frame.
  expect(sampleRep(tracker, 1060, 6, 77)).toEqual({ seconds: 1.06 });
  expect(sampleRep(tracker, 1860, 6, 78)).toEqual({ seconds: 0.8 });
  expect(sampleRep(tracker, 2660, 6, 77).comparison?.change).toBe('Similar to previous rep');
});

it('calculates a joint angle in three dimensions', () => {
  expect(jointAngle({ x: 0, y: 0, z: 1 }, { x: 0, y: 0, z: 0 }, { x: 1, y: 0, z: 0 })).toBe(90);
});
