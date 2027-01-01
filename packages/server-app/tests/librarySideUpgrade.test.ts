import { beforeEach, expect, it, vi } from 'vitest';
import { libraryBlocks, upgradeLibrarySlots } from '../src/server/services/libraryEnrollment';
import { stableId } from '../src/server/services/programIds';

const state = vi.hoisted(() => ({ saved: '', written: [] as string[], plan: '', slot: '' }));

const rows = ['Left', 'Right'].map((side, i) => ({
  position: i + 1, block: 1, movement: 'Row', exerciseId: 'x', matchMethod: 'name',
  reps: 10, seconds: null, warmUp: 0, side,
}));

vi.mock('../src/server/services/programLibrary', () => ({
  readProgramLibrary: async (id?: string, workoutId?: string) =>
    workoutId
      ? rows.map((r) => ({ ...r, side: r.side }))
      : id
        ? [{ number: 1, week: 1, day: 1, title: 'Back', workoutId: 'w' }]
        : [{ id: 'p', name: 'P', description: '', level: 'Beginner', weeks: 1, workouts: 1, workoutsPerWeek: 1 }],
}));

vi.mock('../src/server/db', () => ({
  prisma: {
    trainingProgram: { findMany: async () => [{ id: state.plan, userId: 'u', days: [{ templateId: state.slot }] }] },
    exercise: { findMany: async () => [{ id: 'x', accessory: 'HANDLES' }] },
    workoutTemplate: {
      findMany: async () => [{ id: state.slot, blocksJson: state.saved }],
      updateMany: async ({ data }: { data: { blocksJson: string } }) => {
        state.written.push(data.blocksJson);
      },
    },
  },
}));

const blocks = () => libraryBlocks(rows, new Map([['x', 'HANDLES']]));
const withoutSide = (json: string) => JSON.stringify(JSON.parse(json, (k, v) => (k === 'programSide' ? undefined : v)));

beforeEach(() => {
  state.plan = stableId('swonal:program:u:p');
  state.slot = stableId(state.plan + ':1');
  state.written = [];
});

it('fills in the row side on a slot enrolled without it, once', async () => {
  state.saved = withoutSide(JSON.stringify(blocks()));
  await upgradeLibrarySlots();
  expect(state.written).toHaveLength(1);
  expect(JSON.parse(state.written[0]).flatMap((b: { items: { programSide?: string }[] }) => b.items.map((i) => i.programSide)))
    .toEqual(['left', 'right']);
  state.saved = state.written[0];
  await upgradeLibrarySlots();
  expect(state.written).toHaveLength(1);
});

it('fills it in on a compacted slot and one synced back from the kiosk with nulls', async () => {
  const twice = libraryBlocks(
    [rows[0], { ...rows[0], position: 2 }, { ...rows[1], position: 3 }],
    new Map([['x', 'HANDLES']]),
  );
  rows.splice(0, rows.length, rows[0], { ...rows[0], position: 2 }, { ...rows[1], position: 3 });
  expect(JSON.stringify(twice)).toContain('setTargets');
  state.saved = JSON.stringify(
    JSON.parse(withoutSide(JSON.stringify(twice))).map((b: { items: object[] }) => ({
      ...b,
      items: b.items.map((i) => ({ setTargets: null, note: null, programSide: null, ...i })),
    })),
  );
  await upgradeLibrarySlots();
  expect(state.written).toEqual([JSON.stringify(twice)]);
  rows.splice(0, rows.length, rows[0], { ...rows[2], position: 2 });
});

it('leaves an edited slot alone', async () => {
  state.saved = withoutSide(JSON.stringify(blocks())).replace('"targetReps":10', '"targetReps":15');
  await upgradeLibrarySlots();
  expect(state.written).toEqual([]);
});
