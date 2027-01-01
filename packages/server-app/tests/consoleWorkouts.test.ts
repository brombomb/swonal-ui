import { expect, it } from 'vitest';
import { matchesDuration, previewSets, previewTarget, workoutCard } from '../src/client/src/components/ConsoleWorkouts';

it('keeps the original program searchable under a body focus and compact workout title', () => {
  const card = workoutCard({id:'a', title:'SL: Strength - Part 1/Weeks1-4 - WO2 (W1D2)',
    area:'UPPER BODY', programs:'Original plan', level:'ALL', seconds:1800});
  expect(card).toMatchObject({name:'Workout 2', sub:'WO2 (W1D2)', area:'Upper body', source:'Strength', level:'All levels'});
  expect(card.search).toContain('original plan');
  expect(matchesDuration(card.minutes,'Under 30 min')).toBe(false);
  expect(matchesDuration(card.minutes,'30–45 min')).toBe(true);
  expect(matchesDuration(45,'30–45 min')).toBe(false);
  expect(matchesDuration(45,'45+ min')).toBe(true);
  expect(matchesDuration(0,'Under 30 min')).toBe(false);
  expect(matchesDuration(0,'')).toBe(true);
});

it.each([1799, 1800, 2641, 2699, 2700])('filters %i seconds before rounding the label', seconds => {
  const { minutes } = workoutCard({id:'w', title:'Workout', programs:'Plan', seconds});
  expect(matchesDuration(minutes, 'Under 30 min')).toBe(seconds < 1800);
  expect(matchesDuration(minutes, '30–45 min')).toBe(seconds >= 1800 && seconds < 2700);
  expect(matchesDuration(minutes, '45+ min')).toBe(seconds >= 2700);
});

it('keeps memberships independent of compact titles and commas in names', () => {
  const workout = {id:'w', title:'SL: Strength - WO2 (W1D2)', programs:'Power, Plus,Strength'};
  expect(workoutCard({...workout, programNames:['Power, Plus','Strength']}).programNames)
    .toEqual(['Power, Plus','Strength']);
  expect(workoutCard({...workout, programs:'Power, Plus'}).programNames).toEqual(['Power, Plus']);
});

it('hides the placeholder rep only for timed sets', () => {
  expect(previewTarget({ targetReps: 1, targetSeconds: 30 })).toBe('30 sec');
  expect(previewTarget({ targetReps: 8, targetSeconds: 30 })).toBe('8 reps · 30 sec');
  expect(previewTarget({ targetReps: 1 })).toBe('1 rep');
});

it('counts each paired set once and respects catalog defaults, overrides and program prescriptions', () => {
  const exercise = { id: 'curl', name: 'Curl', muscleGroup: 'Arms', accessory: 'HANDLES' as const,
    recommendedHeight: 1, recommendedRotation: 2, recommendedAngle: 1, unilateral: true };
  const item = { exerciseId: exercise.id, sets: 3, targetReps: 8, mode: 'standard' as const,
    modifierPct: 0, targetWeightLb: 10 };
  const sets = previewSets([{ blockType: 'STRAIGHT_SET', restSeconds: 30, items: [
    item,
    { ...item, sets: 1, perSide: true, targetSeconds: 20, targetReps: 1 },
    { ...item, sets: 1, perSide: false },
    { ...item, sets: 1, sourceSet: 'A1' },
  ] }], [exercise]);
  expect(sets.map(previewTarget)).toEqual([
    '8 reps per side', '8 reps per side', '8 reps per side', '20 sec per side', '8 reps', '8 reps',
  ]);
});
