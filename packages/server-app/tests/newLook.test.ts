import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  engages, type LookPlace, lowestLoad, movePlace, movementOf, offOnTouch, pickExercises, RestOver, RingDrag, SetTrace, showsBalance, shownScreen, smoothLine,
} from '../src/client/src/utils/newLook';

const at = (p: Partial<LookPlace>): LookPlace => ({ chosen: 'home', weightOn: false, workoutOpen: false, ...p });
const cable = (position: number, velocity = 0) => ({ position, velocity });

describe('balance on the dial', () => {
  it('shows for every bar lift and both arms together, not for one arm or alternating', () => {
    expect(showsBalance(undefined)).toBe(true);
    expect(showsBalance({ accessory: 'BAR', unilateral: false, sides: 'together' })).toBe(true);
    expect(showsBalance({ accessory: 'BAR', unilateral: true, sides: 'alternating' })).toBe(true);
    expect(showsBalance({ accessory: 'HANDLES', unilateral: false, sides: 'together' })).toBe(true);
    expect(showsBalance({ accessory: 'HANDLES', unilateral: true, sides: 'alternating' })).toBe(false);
  });
});

describe('what a free lift starts at', () => {
  const hook = fs.readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8').replace(/\r\n/g, '\n');

  it('SAFETY: the lowest weight, with no mode carried over', () => {
    expect(lowestLoad(5)).toEqual({ weightLb: 5, mode: 'standard', modifierPct: 0 });
  });

  it('SAFETY: an exercise picked, another lifter and Just Lift all start there, but a routine step keeps its own weight', () => {
    expect(hook).toMatch(/newLookOn\(\)\s*\? lowestLoad\(MIN_WEIGHT_LB\)\s*: loadForExercise\(exercise, suggested/);
    expect(hook).toMatch(/load = routineStepLoad\(currentStep\);\s*\} else if \(startsLow \|\| !activeExercise\) \{\s*load = lowestLoad\(MIN_WEIGHT_LB\);/);
    expect(hook).toContain('if (newLookOn() && !sendStepIntent(null, lowestLoad(MIN_WEIGHT_LB), activeUser?.id)) showMotorNotice(LOAD_NOT_SENT);');
  });
});

describe('which screen the new look shows', () => {
  it('SAFETY: the weight on brings up the dial from any screen, and nothing leaves it', () => {
    for (const chosen of ['who', 'home', 'free', 'share'] as const) {
      const on = movePlace(at({ chosen }), { type: 'weight', on: true });
      expect(shownScreen(on)).toBe('lift');
      expect(shownScreen(movePlace(on, { type: 'go', screen: 'home' }))).toBe('lift');
      expect(shownScreen(movePlace(on, { type: 'logOut' }))).toBe('lift');
      expect(shownScreen(movePlace(on, { type: 'weight', on: false }))).toBe(chosen === 'who' ? 'who' : 'lift');
    }
  });

  it('goes to the dial as a workout opens and home as it ends, but not past who is lifting', () => {
    const lifting = movePlace(at({}), { type: 'workout', open: true });
    expect(lifting.chosen).toBe('lift');
    expect(movePlace(lifting, { type: 'workout', open: false }).chosen).toBe('home');
    const locked = movePlace(at({ chosen: 'who' }), { type: 'workout', open: true });
    expect(locked.chosen).toBe('who');
    expect(movePlace(locked, { type: 'logIn' }).chosen).toBe('lift');
  });
});

describe('the dial', () => {
  it('SAFETY: a press turns the weight off anywhere on it, and one press never does both', () => {
    expect(offOnTouch(0, true)).toBe(true);
    expect(offOnTouch(125, true)).toBe(true);
    expect(offOnTouch(135, true)).toBe(false);
    expect(offOnTouch(0, false)).toBe(false);
    expect(engages(true, 10, 700)).toBe(false);
    expect(engages(true, 10, 701)).toBe(true);
    expect(engages(false, 10, 5000)).toBe(false);
    expect(engages(true, 100, 5000)).toBe(false);
  });

  it('turns from the weight it had, whichever way it is touched, within its limits', () => {
    const d = new RingDrag(50, 5, 200, 1, 170);
    expect(d.value).toBe(50);
    expect(d.moveTo(171)).toBe(false);
    d.moveTo(-172); // 18 degrees on, across the end of the circle
    expect(d.value).toBe(60);
    for (let a = -172; a > -900; a -= 20) d.moveTo(a);
    expect(d.value).toBe(5);
  });
});

describe('the graphs', () => {
  it('counts from the lowest point and shows speed only on the pull', () => {
    const t = new SetTrace();
    t.add(cable(10), cable(12));
    t.add(cable(40, 50), cable(32, 40));
    t.add(cable(20, 60), cable(15, 60));
    expect(t.peakRange).toBe(30);
    expect(t.peakSpeed).toBe(50);
    expect(t.points[2].vl).toBe(0);
    expect(t.paths(false, 100, 40)[0]).toMatch(/^M0\.00 /);
    expect(t.peakRange).toBe(30); // the picture is smoothed, the numbers are not
    expect(t.peakSpeed).toBe(50);
  });

  it('gives a slow pull a speed, and its way back none', () => {
    const t = new SetTrace();
    for (let i = 0; i <= 60; i++) t.add(cable(i * 0.07, 2), cable(0));
    expect(t.peakSpeed).toBe(2);
    for (let i = 59; i >= 0; i--) t.add(cable(i * 0.07, 5), cable(0));
    expect(t.points.at(-1)?.vl).toBe(0);
    expect(t.peakSpeed).toBe(2);
  });

  it('keeps a long set to a fixed size with its peaks', () => {
    const t = new SetTrace();
    for (let i = 0; i < 5000; i++) t.add(cable(i === 100 ? 90 : i % 30), cable(0));
    expect(t.points.length).toBeLessThanOrEqual(SetTrace.CAP);
    expect(Math.max(...t.points.map((p) => p.l))).toBe(90);
    // The newest sample survives the thinning
    const last = new SetTrace();
    for (let i = 0; i <= SetTrace.CAP; i++) last.add(cable(i === SetTrace.CAP ? 90 : 0), cable(0));
    expect(last.points.at(-1)?.l).toBe(90);
    // From then on two frames make a point, with the faster of the two: the newest reps aren't stretched
    const n = last.points.length;
    last.add(cable(91, 70), cable(0));
    expect(last.points.length).toBe(n);
    last.add(cable(92, 40), cable(0));
    expect(last.points.length).toBe(n + 1);
    expect(last.points.at(-1)).toMatchObject({ l: 92, vl: 70 });
  });
});

describe('the drawn line', () => {
  const turns = (v: number[]) => v.filter((x, i) => i > 0 && i < v.length - 1 && x - v[i - 1] > 0.01 && v[i + 1] - x < -0.01).length;

  it('is one smooth hump for each pull, still down to zero between them', () => {
    // Pulls with the gaps and lone blips small cable steps leave in the speed
    const rough = Array.from({ length: 200 }, (_, i) => {
      const k = i % 50;
      if (k === 40) return 6;
      return k >= 25 || k % 6 === 3 ? 0 : 30 * Math.sin((Math.PI * k) / 25);
    });
    const before = [...rough];
    expect(turns(rough)).toBeGreaterThan(12);
    const line = smoothLine(rough, 1, true);
    expect(turns(line)).toBe(4);
    expect(Math.abs(Math.max(...line) - 30)).toBeLessThan(4);
    for (const rest of [40, 90, 140]) expect(line[rest]).toBeLessThan(0.3);
    expect(rough).toEqual(before);
  });

  it('is empty until something moves', () => {
    const t = new SetTrace();
    expect(t.paths(true, 100, 40)).toEqual(['', '']);
    t.add(cable(0), cable(0));
    t.add(cable(0), cable(0));
    expect(t.paths(true, 100, 40)).toEqual(['', '']);
  });
});

describe('the rest clock', () => {
  it('counts up once a rest runs out, but not after a skip', () => {
    const rest = new RestOver();
    expect(rest.see(1, 0)).toBe(-1);
    expect(rest.see(0, 1000)).toBe(0);
    expect(rest.see(0, 76_400)).toBe(75);
    rest.end();
    expect(rest.see(0, 80_000)).toBe(-1);
    rest.see(40, 81_000);
    expect(rest.see(0, 82_000)).toBe(-1);
  });
});

describe('Free Lift', () => {
  const list = [
    { name: 'Bench Press', muscleGroup: 'Chest', muscleGroups: ['Chest', 'Arms'] },
    { name: 'Biceps Curl', muscleGroup: 'Arms' },
    { name: 'Face Pull', muscleGroup: 'Shoulders' },
  ];
  it('finds by movement, body part and words', () => {
    expect(list.map(movementOf)).toEqual(['Push', 'Pull', 'Pull']);
    expect(pickExercises(list, 'Pull', null, '').map((e) => e.name)).toEqual(['Biceps Curl', 'Face Pull']);
    expect(pickExercises(list, null, 'Arms', '').map((e) => e.name)).toEqual(['Bench Press', 'Biceps Curl']);
    expect(pickExercises(list, null, null, 'press ben').map((e) => e.name)).toEqual(['Bench Press']);
  });
});

describe('the screen itself', () => {
  const look = fs.readFileSync(path.resolve(__dirname, '../src/client/src/components/KioskLook.tsx'), 'utf8');
  it('SAFETY: turns the weight off by WEIGHT OFF, never a toggle', () => {
    expect(look).not.toContain('toggleWeight');
    expect(look).toContain('setWeightEnabled(false)');
    expect(look.match(/setWeightEnabled\(true\)/g)).toHaveLength(1);
  });
});
