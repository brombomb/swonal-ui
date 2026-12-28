import { describe, expect, it } from 'vitest';
import { acceptedRotations, rotationTarget, armsMatchExercise, armsSet, formatArmTarget } from '../src/client/src/utils/armPositions';
import type { Exercise } from '../src/client/src/types';

const base = {
  id: 'x',
  name: 'Test',
  muscleGroup: 'Back',
  accessory: 'HANDLES',
  recommendedHeight: 9,
  recommendedRotation: 4,
  recommendedAngle: 4,
  allowedHeights: [],
  allowedRotations: [4, 5],
  allowedAngles: [],
  unilateral: false,
} as unknown as Exercise;

const arms = (l: [number, number, number], r: [number, number, number]) => ({
  height: { left: l[0], right: r[0] },
  rotation: { left: l[1], right: r[1] },
  angle: { left: l[2], right: r[2] },
});

describe('web arm alignment (sets + one-arm moves)', () => {
  it('two-arm moves need both arms inside the accepted sets', () => {
    expect(armsMatchExercise(base, arms([9, 4, 4], [9, 5, 4]))).toBe(true);
    expect(armsMatchExercise(base, arms([9, 4, 4], [9, 1, 0]))).toBe(false);
  });

  it('one-arm moves pass on either working arm', () => {
    const single = { ...base, unilateral: true } as Exercise;
    expect(armsMatchExercise(single, arms([9, 1, 0], [9, 5, 4]))).toBe(true);
    expect(armsMatchExercise(single, arms([9, 4, 4], [1, 1, 0]))).toBe(true);
    expect(armsMatchExercise(single, arms([1, 1, 0], [1, 1, 0]))).toBe(false);
  });

  it('an arm that has to move is set only once it is locked', () => {
    const both = arms([9, 4, 4], [9, 5, 4]);
    const loose = { ...both, rotation: { ...both.rotation, left_unlocked: true } };
    expect(armsSet(base, both)).toBe(true);
    expect(armsSet(base, loose)).toBe(false);
    // A one-arm move is done with the other arm
    expect(armsSet({ ...base, unilateral: true } as Exercise, loose)).toBe(true);
  });

  it('alternating moves need both arms', () => {
    const alternating = { ...base, unilateral: true, sides: 'alternating' } as Exercise;
    expect(armsMatchExercise(alternating, arms([9, 4, 4], [1, 1, 0]))).toBe(false);
    expect(armsMatchExercise(alternating, arms([9, 4, 4], [9, 5, 4]))).toBe(true);
  });

  it('a folded arm (A0) never matches pointing down (A1)', () => {
    const low = { ...base, recommendedHeight: 1, recommendedAngle: 1 } as Exercise;
    expect(armsMatchExercise(low, arms([1, 4, 1], [1, 4, 1]))).toBe(true);
    expect(armsMatchExercise(low, arms([1, 4, 0], [1, 4, 1]))).toBe(false);
  });

  it('SAFETY a stored arm (R1) never matches, even if the exercise asks for it', () => {
    const stored = { ...base, recommendedRotation: 1, allowedRotations: [] } as Exercise;
    expect(acceptedRotations(stored)).toEqual([2]);
    expect(formatArmTarget(stored)).toBe('H9 R2 A4');
    expect(armsMatchExercise(stored, arms([9, 1, 4], [9, 1, 4]))).toBe(false);
    expect(armsMatchExercise(stored, arms([9, 2, 4], [9, 2, 4]))).toBe(true);
    expect(acceptedRotations({ ...base, allowedRotations: [1, 4, 5] } as Exercise)).toEqual([4, 5]);
    // Simulated arms go to a rotation that matches
    expect(rotationTarget(stored)).toBe(2);
    expect(rotationTarget({ ...base, recommendedRotation: 1, allowedRotations: [1, 4, 5] } as Exercise)).toBe(4);
  });

  it('formats sets compactly', () => {
    expect(formatArmTarget(base)).toBe('H9 R4–5 A4');
  });
});
