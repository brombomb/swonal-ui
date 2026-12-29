import { describe, expect, it } from 'vitest';
import { ARM_MOVE_HOLD_MS as HOLD, ArmMotion } from '../src/client/src/utils/armPositions';

const arms = (height = 4, unlocked = false, rotation = 4) => ({
  height: { left: height, right: 4 },
  rotation: { left: rotation, right: 4, left_unlocked: unlocked, right_unlocked: false },
  angle: { left: 2, right: 2 },
});

describe('ArmMotion', () => {
  it('counts an arm as moving for a while after each change', () => {
    const m = new ArmMotion();
    expect(m.see(arms(), true, 0)).toBe(0);
    expect(m.see(arms(5), true, 100)).toBe(HOLD);
    expect(m.see(arms(5), true, 100 + HOLD - 1)).toBe(1);
    expect(m.see(arms(5), true, 100 + HOLD)).toBe(0);
  });

  it('keeps an unlocked arm moving until it locks, but not a stored one', () => {
    const m = new ArmMotion();
    m.see(arms(), true, 0);
    expect(m.see(arms(4, true), true, 10)).toBe(Infinity);
    expect(m.see(arms(4, true), true, 10 * HOLD)).toBe(Infinity);
    expect(m.see(arms(), true, 10 * HOLD)).toBe(HOLD);
    expect(new ArmMotion().see(arms(4, true, 1), true, 0)).toBe(0);
  });

  it('SAFETY never counts a move under load, also not once the weight is off', () => {
    const m = new ArmMotion();
    m.see(arms(), true, 0);
    expect(m.see(arms(5, true), false, 10)).toBe(0);
    expect(m.see(arms(6), true, 20)).toBe(0);
  });
});
