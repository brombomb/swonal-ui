import { beforeEach, expect, it, vi } from 'vitest';
import { libraryBlocks, upgradeLibrarySlots } from '../src/server/services/libraryEnrollment';
import { stableId } from '../src/server/services/programIds';

const state = vi.hoisted(() => ({
  saved: new Map<string, string>(), written: new Map<string, string>(), unreadable: new Set<string>(),
}));

// Two sets a side, so each side is compacted into one item with set targets.
const rows = (exerciseId: string) => ['left', 'left', 'right', 'right'].map((side, i) => ({
  position: i + 1, block: 1, movement: 'Row', exerciseId, matchMethod: 'name',
  reps: 10, seconds: null, warmUp: 0, side,
}));
// Program p: a workout whose exercise was deleted, one that can't be read, then a good one. Program q: a good one.
const schedules: Record<string, string[]> = { p: ['deleted', 'unreadable', 'good'], q: ['good'] };
const planId = (program: string) => stableId('swonal:program:u:' + program);
const slot = (program: string, number: number) => stableId(planId(program) + ':' + number);

vi.mock('../src/server/services/programLibrary', () => ({
  readProgramLibrary: async (id?: string, workoutId?: string) => {
    if (workoutId) {
      if (state.unreadable.has(workoutId)) throw new Error('disk');
      return rows(workoutId === 'deleted' ? 'gone' : 'x');
    }
    if (id) {
      if (state.unreadable.has(id)) throw new Error('disk');
      return schedules[id].map((w, i) => ({ number: i + 1, week: 1, day: i + 1, title: 'Back', workoutId: w }));
    }
    return ['p', 'q'].map((p) => (
      { id: p, name: p, description: '', level: 'Beginner', weeks: 1, workouts: 1, workoutsPerWeek: 1 }));
  },
}));

vi.mock('../src/server/db', () => ({
  prisma: {
    trainingProgram: {
      findMany: async () => ['p', 'q'].map((p) => (
        { id: planId(p), userId: 'u', days: schedules[p].map((_, i) => ({ templateId: slot(p, i + 1) })) })),
    },
    exercise: { findMany: async () => [{ id: 'x', accessory: 'HANDLES' }] },
    workoutTemplate: {
      findMany: async ({ where }: { where: { id: { in: string[] } } }) =>
        where.id.in.map((id) => ({ id, blocksJson: state.saved.get(id)! })),
      updateMany: async ({ where, data }: { where: { id: string }; data: { blocksJson: string } }) => {
        state.written.set(where.id, data.blocksJson);
      },
    },
  },
}));

const enrolled = JSON.stringify(
  libraryBlocks(rows('x'), new Map([['x', 'HANDLES']])),
  (key, value) => (key === 'programSide' ? undefined : value),
);

beforeEach(() => {
  state.written.clear();
  state.unreadable.clear();
  state.saved.clear();
  for (const p of ['p', 'q']) schedules[p].forEach((_, i) => state.saved.set(slot(p, i + 1), enrolled));
});

it('skips only the workout it cannot convert or read, and says so in one line', async () => {
  expect(enrolled).toContain('setTargets');
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  state.unreadable.add('unreadable');
  await upgradeLibrarySlots();
  expect([...state.written.keys()]).toEqual([slot('p', 3), slot('q', 1)]);
  expect(warn.mock.calls).toEqual([['[programs] Could not refresh 2 library workout(s). Keeping saved templates.']]);
  warn.mockRestore();
});

it('goes on to the next program when one program or slot cannot be read', async () => {
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  state.unreadable.add('p');
  await upgradeLibrarySlots();
  expect([...state.written.keys()]).toEqual([slot('q', 1)]);
  state.written.clear();
  state.unreadable.clear();
  state.saved.set(slot('p', 3), 'not json');
  await upgradeLibrarySlots();
  expect([...state.written.keys()]).toEqual([slot('p', 2), slot('q', 1)]);
  warn.mockRestore();
});
