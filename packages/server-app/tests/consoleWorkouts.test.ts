import { expect, it } from 'vitest';
import { matchesDuration, previewTarget, workoutCard } from '../src/client/src/components/ConsoleWorkouts';

it('keeps the original program searchable under a body focus and compact workout title', () => {
  const card = workoutCard({id:'a', title:'SL: Strength - Part 1/Weeks1-4 - WO2 (W1D2)',
    area:'UPPER BODY', programs:'Original plan', level:'ALL', seconds:1800});
  expect(card).toMatchObject({name:'Workout 2', sub:'Strength · WO2 (W1D2)', area:'Upper body', source:'Strength', level:'All levels'});
  expect(card.search).toContain('original plan');
  expect(matchesDuration(card.minutes,'Under 30 min')).toBe(false);
  expect(matchesDuration(card.minutes,'30–45 min')).toBe(true);
  expect(matchesDuration(45,'30–45 min')).toBe(false);
  expect(matchesDuration(45,'45+ min')).toBe(true);
  expect(matchesDuration(0,'Under 30 min')).toBe(false);
  expect(matchesDuration(0,'')).toBe(true);
});

it('distinguishes matching workout numbers from different programs', () => {
  const card = (programs: string) => workoutCard({id:programs, programs, title:'WO2 (W1D2)'});
  expect(card('Power').sub).toBe('Power · WO2 (W1D2)');
  expect(card('Strength').sub).toBe('Strength · WO2 (W1D2)');
  expect(card('').sub).toBe('WO2 (W1D2)');
});

it('hides only the timed placeholder and preserves real reps and mixed targets', () => {
  expect(previewTarget({targetSeconds:30, targetReps:1})).toBe('30 sec');
  expect(previewTarget({targetReps:1})).toBe('1 rep');
  expect(previewTarget({targetReps:10})).toBe('10 reps');
  expect(previewTarget({targetSeconds:30, targetReps:8})).toBe('8 reps · 30 sec');
});
