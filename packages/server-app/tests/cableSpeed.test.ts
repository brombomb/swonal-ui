import { describe, expect, it } from 'vitest';
import { cableSpeedInS, formatSpeed, liftSpeedInS, speedText } from '../src/client/src/utils/cableSpeed';

const cable = (speed: number | null | undefined, velocity = 0) => ({ position: 0, load_lb: 0, velocity, speed_in_s: speed });
const lift = (left: number, right: number) => liftSpeedInS({ left_cable: cable(left), right_cable: cable(right) });

describe('cable speed', () => {
  it("shows the daemon's speed, not its velocity", () => {
    expect(cableSpeedInS(cable(30, 150))).toBe(30);
    expect(cableSpeedInS(cable(0, 150))).toBe(0);
  });

  it('estimates it for an older daemon, which sends only the velocity', () => {
    expect(cableSpeedInS({ velocity: -150 })).toBe(30);
    expect(cableSpeedInS(cable(null, 150))).toBe(30);
    expect(cableSpeedInS({})).toBe(0);
  });

  it('estimates it too when the reported speed is no usable number', () => {
    for (const bad of ['30', NaN, Infinity, -5, {}]) expect(cableSpeedInS(cable(bad as number, 150))).toBe(30);
    expect(cableSpeedInS({ velocity: 'fast' as unknown as number })).toBe(0);
  });

  it('is the average of two moving cables, and the one that moves with one arm', () => {
    expect(lift(30, 20)).toBe(25);
    expect(lift(30, 0)).toBe(30);
    expect(lift(0.3, 30)).toBe(30);
    expect(lift(0, 0)).toBe(0);
  });

  it('is in/s with pounds and cm/s with kilograms', () => {
    expect(formatSpeed(10, 'LB')).toEqual({ value: '10.0', unitLabel: 'in/s' });
    expect(formatSpeed(10, 'KG')).toEqual({ value: '25.4', unitLabel: 'cm/s' });
    expect(speedText(10, 'KG')).toBe('25.4 cm/s');
  });
});
