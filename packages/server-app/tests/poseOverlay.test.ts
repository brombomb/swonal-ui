import { expect, it } from 'vitest';
import { PoseOverlay, tracksLegs, visibleLeg, type ImageLandmark } from '../src/client/src/utils/poseOverlay';

const point = (x: number, visibility = 0.9) => ({ x, y: 0.4, visibility });

it('softens small fluctuations and follows larger movements immediately', () => {
  const overlay = new PoseOverlay();
  expect(overlay.update([point(0.5)], 0)[0]?.x).toBe(0.5);
  const jitter = overlay.update([point(0.504)], 33)[0]?.x ?? 0;
  expect(jitter).toBeGreaterThan(0.5);
  expect(jitter).toBeLessThan(0.503);
  expect(overlay.update([point(0.6)], 66)[0]?.x).toBe(0.6);
});

it('drops occluded and off-frame points and reacquires them without a stale position', () => {
  const overlay = new PoseOverlay();
  overlay.update([point(0.5), point(0.5)], 0);
  expect(overlay.update([point(0.51, 0.68), point(1.01)], 32)[0]).not.toBeNull();
  expect(overlay.update([point(0.51, 0.64), point(1.01)], 64)).toEqual([null, null]);
  expect(overlay.update([point(0.51, 0.68), point(0.59)], 96)).toEqual([null, point(0.59)]);
  expect(overlay.update([point(0.51)], 128)[0]).toEqual(point(0.51));
});

it('starts fresh after missing frames or an empty detection', () => {
  const overlay = new PoseOverlay();
  overlay.update([point(0.5)], 0);
  expect(overlay.update([point(0.502)], 200)[0]).toEqual(point(0.502));
  expect(overlay.update([], 232)).toEqual([]);
  expect(overlay.update([point(0.504)], 264)[0]).toEqual(point(0.504));
});

it('chooses a visible side for squats and deadlifts without joining landmarks across legs', () => {
  expect(tracksLegs({ name: 'Barbell Front Squat', muscleGroup: 'Legs' })).toBe(true);
  expect(tracksLegs({ name: 'Suitcase Dead Lift', muscleGroup: 'Back' })).toBe(true);
  expect(tracksLegs({ name: 'Standing Overhead Press', muscleGroup: 'Shoulders' })).toBe(false);

  const points = Array<ImageLandmark | null>(33).fill(null);
  [11, 12, 23, 25, 28].forEach(index => { points[index] = point(0.5); });
  expect(visibleLeg(points, null)).toBeNull();
  points[27] = point(0.5);
  const left = visibleLeg(points, null);
  expect(left).toMatchObject({ hip: 23, knee: 25, ankle: 27 });
  [24, 26, 28].forEach(index => { points[index] = point(0.5, 0.99); });
  expect(visibleLeg(points, left)).toEqual(left);
  points[27] = null;
  expect(visibleLeg(points, left)).toMatchObject({ hip: 24, knee: 26, ankle: 28 });
});
