import { expect, it } from 'vitest';
import {
  calendarDays,
  civilDayOfMonth,
  dayMs,
  localDay,
  programDayTabAriaLabel,
  programSlotDateLabel,
  programUpcomingOptionLabel,
  programWeekCount,
  programWeekDays,
  programWeekdayDateLabel,
  programWeekPageForDay,
  weekdayIndex,
  weekdayShortName,
} from '../src/client/src/utils/programCalendar';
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

it('maps real weekday names and calendar dates anchored to today across month and year rollover', () => {
  // Wednesday, Dec 30, 2026 -> rolls into Jan 2027
  const wedDec30 = Date.UTC(2026, 11, 30) / dayMs;
  expect(weekdayIndex(wedDec30)).toBe(3); // Wed
  expect(weekdayIndex(0)).toBe(4); // Thu (1970-01-01)
  expect(weekdayIndex(-1)).toBe(3); // Wed (1969-12-31)
  expect(weekdayShortName(wedDec30)).toBe('Wed');
  expect(civilDayOfMonth(wedDec30)).toBe(30);
  expect(civilDayOfMonth(wedDec30 + 2)).toBe(1);

  const week0 = programWeekDays(wedDec30, 0);
  expect(week0.map(programWeekdayDateLabel)).toEqual([
    'Wed 30',
    'Thu 31',
    'Fri 1',
    'Sat 2',
    'Sun 3',
    'Mon 4',
    'Tue 5',
  ]);
  expect(programSlotDateLabel(wedDec30, wedDec30, 'en-US')).toBe('Today · Wed, Dec 30');
  expect(programSlotDateLabel(wedDec30 + 1, wedDec30, 'en-US')).toBe('Tomorrow · Thu, Dec 31');
  expect(programSlotDateLabel(wedDec30 + 2, wedDec30, 'en-US')).toBe('Fri, Jan 1');

  const week1 = programWeekDays(wedDec30, 1);
  expect(week1[0]).toBe(week0[6] + 1);
  expect(week1.map(programWeekdayDateLabel)[0]).toBe('Wed 6');
});

it('computes week counts and clamps page lookup for today and shifted dates', () => {
  const start = Date.UTC(2026, 11, 30) / dayMs;
  const totalPages = programWeekCount(start, [start, start + 10], [start + 30], 2);
  expect(totalPages).toBe(5);
  expect(programWeekPageForDay(start, start, totalPages)).toBe(0);
  expect(programWeekPageForDay(start, start + 7, totalPages)).toBe(1);
  expect(programWeekPageForDay(start, start - 5, totalPages)).toBe(0);
  expect(programWeekPageForDay(start, start + 99, totalPages)).toBe(4);
});

it('includes month and workout number in upcoming workout option labels so repeated routines on different dates stay distinct', () => {
  const feb1 = Date.UTC(2027, 1, 1) / dayMs; // Mon, Feb 1, 2027
  const mar1 = Date.UTC(2027, 2, 1) / dayMs; // Mon, Mar 1, 2027
  const optA = programUpcomingOptionLabel(0, feb1, 'Upper Push', 'en-US');
  const optB = programUpcomingOptionLabel(12, mar1, 'Upper Push', 'en-US');
  expect(optA).toBe('Workout 1 · Mon, Feb 1 · Upper Push');
  expect(optB).toBe('Workout 13 · Mon, Mar 1 · Upper Push');
  expect(optA).not.toBe(optB);
  expect(programUpcomingOptionLabel(3, undefined, 'Legs', 'en-US')).toBe('Workout 4 · Legs');
});

it('exposes completed, scheduled, and rest status in calendar day tab accessible labels', () => {
  const day = Date.UTC(2026, 11, 30) / dayMs; // Wed, Dec 30, 2026
  expect(programDayTabAriaLabel(day, { isToday: false, hasWorkout: true, allDone: true }, 'en-US')).toBe(
    'Wed, Dec 30, workout completed',
  );
  expect(programDayTabAriaLabel(day, { isToday: true, hasWorkout: true, allDone: true }, 'en-US')).toBe(
    'Today, Wed, Dec 30, workout completed',
  );
  expect(programDayTabAriaLabel(day, { isToday: false, hasWorkout: true, allDone: false }, 'en-US')).toBe(
    'Wed, Dec 30, workout scheduled',
  );
  expect(programDayTabAriaLabel(day, { isToday: false, hasWorkout: false, allDone: false }, 'en-US')).toBe(
    'Wed, Dec 30, rest',
  );
});
