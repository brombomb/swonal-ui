import { expect, it } from 'vitest';
import { goalRows, searchPrograms } from '../src/client/src/utils/companionLibrary';
const plan = {
  id: '1',
  name: '12 Weeks',
  weeks: 12,
  workoutsPerWeek: 4,
  workouts: 48,
  goals: 'Get Lean, Build Muscle,Get Lean',
  maxSeconds: 1800,
  equipment: 'Bench,Rope',
  regions: 'UPPER BODY',
};
const extra = { ...plan, id: '2', name: 'March', goals: '' };
it('groups multiple goals once and keeps uncategorized programs accessible', () => {
  expect(goalRows([plan, extra])).toEqual([
    ['Build Muscle', [plan]],
    ['Get Lean', [plan]],
    ['Other programs', [extra]],
  ]);
});
it('combines movement terms, initial and filters and prioritizes title hits', () => {
  const index = { '1': 'Farmer’s March' };
  expect(searchPrograms([plan, extra], {}, 'march', '', index)).toEqual([extra, plan]);
  expect(
    searchPrograms(
      [plan, extra],
      { 'Days/week': '4', 'Max time': '30', Goal: 'Build Muscle', 'Body area': 'UPPER BODY' },
      'March farmer',
      '#',
      index,
    ),
  ).toEqual([plan]);
  expect(searchPrograms([plan], { 'Exclude gear': 'Bench' }, '', '', {})).toEqual([]);
  expect(searchPrograms([plan], { 'Max time': '20' }, '', '', {})).toEqual([]);
});
