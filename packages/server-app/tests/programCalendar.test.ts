import { expect, it } from 'vitest';
import { calendarDays, localDay } from '../src/client/src/utils/programCalendar';
import { programWeight } from '../src/programModes';
import { stepLoadMessage, routineStepLoad } from '../src/client/src/utils/motorCommands';
import { effectiveModifierPct } from '../src/server/utils/units';

it('anchors enrollment to today and shifts missed days with the original rest gaps', () => {
  const createdAtMs = new Date(2026, 2, 7, 23).getTime();
  const start = localDay(createdAtMs);
  const plan = {
    createdAtMs,
    weeks: [
      ['a', 'b', 'c'],
      ['a', 'b', 'c'],
    ],
    cadence: [0, 1, 4],
  };
  const dates = (today: number, history: { completedAtMs: number; exercises: string[] }[] = []) =>
    calendarDays({ ...plan, history }, start + today).map((d) => d - start);
  expect(dates(0)).toEqual([0, 1, 4, 7, 8, 11]);
  expect(dates(2)).toEqual([2, 3, 6, 9, 10, 13]);
  const first = { completedAtMs: createdAtMs, exercises: ['Press'] };
  expect(dates(3, [first])).toEqual([0, 3, 6, 9, 10, 13]);
  expect(dates(5, [first, { ...first, completedAtMs: new Date(2026, 2, 10, 11).getTime() }])).toEqual([
    0, 3, 6, 9, 10, 13,
  ]);
});

it('sizes composite loads for V1 and passes the original working percentage separately', () => {
  const load = routineStepLoad({
    exerciseId: 'x',
    mode: 'eccentric+spotter',
    targetReps: 10,
    modifierPct: 25,
    autoWeight: true,
    targetWeightLb: 200,
    programLoadPct: 84,
  });
  expect(stepLoadMessage('id', 'u', 'BAR', load)).toMatchObject({
    auto: true,
    profile: 'eccentric+spotter',
    modifier_pct: 25,
    weight_lb: 100, // V1 per-cable ceiling. AUTO sends the requested modifier for the trainer to size.
    programLoadPct: 84,
  });
  expect(effectiveModifierPct('eccentric+spotter', 95)).toBe(60);
  expect(programWeight(100, 8, 100, 115)).toBe(80);
  expect(programWeight(60, 8, 100, 115)).toBe(48);
  expect(programWeight(60, 8)).toBe(5);
});

it('keeps chosen weekdays across missed days, allowing one date exception', () => {
  const createdAtMs = new Date(2026, 2, 9, 12).getTime();
  const start = localDay(createdAtMs);
  const plan = {
    createdAtMs,
    weeks: [['a', 'b', 'c']],
    run: { weekdays: [1, 3, 5], moves: { 1: start + 5 } },
  };
  expect(calendarDays(plan, start + 1)).toEqual([start + 2, start + 5, start + 7]);
});


it('does not compress authored weeks when more preferred weekdays are selected than workouts', () => {
  const createdAtMs = new Date(2026, 11, 21, 12).getTime();
  const start = localDay(createdAtMs);
  const plan = { createdAtMs, weeks: [['a'], ['b'], ['c']], run: { weekdays: [1, 3, 5] } };
  expect(calendarDays(plan, start)).toEqual([start, start + 7, start + 14]);
  expect(calendarDays(plan, start + 14)).toEqual([start + 14, start + 21, start + 28]);
  expect(calendarDays(plan, start + 2)).toEqual([start + 2, start + 9, start + 16]);
});
