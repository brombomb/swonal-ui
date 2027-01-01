import { beforeEach, expect, it, vi } from 'vitest';
import { libraryBlocks, upgradeLibrarySlots } from '../src/server/services/libraryEnrollment';
import { stableId } from '../src/server/services/programIds';

const state = vi.hoisted(() => ({
  saved: '', written: [] as string[], plan: '', slot: '', rows: [] as Record<string, unknown>[],
}));

vi.mock('../src/server/services/programLibrary', () => ({
  readProgramLibrary: async (id?: string, workoutId?: string) =>
    workoutId
      ? state.rows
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

type Item = Record<string, unknown> & { setTargets?: Record<string, unknown>[] | null };
type Block = { items: Item[] };

// Two sets a side (compacted into one item with set targets), then one more left set on its own.
const sidedRows = ['Left', 'Left', 'Right', 'Right'].map((side, i) => ({
  position: i + 1, block: 1, movement: 'Row', exerciseId: 'x', matchMethod: 'name',
  reps: 10, seconds: null, warmUp: 0, side,
}));

const change = (blocks: Block[], item: (i: Item) => Item) => blocks.map((b) => ({ ...b, items: b.items.map(item) }));
const generated = (): Block[] => JSON.parse(JSON.stringify(libraryBlocks(state.rows, new Map([['x', 'HANDLES']]))));
const unsided = (blocks: Block[]) => change(blocks, ({ programSide: _, ...i }) => i);

// The kiosk writes every field, null or not, and perSide; it comes back from the server unchanged.
const asKiosk = (blocks: Block[], perSide: boolean | null) =>
  change(unsided(blocks), (i) => ({
    targetSeconds: null, sourceSet: null, programLoadPct: null, note: null, ...i,
    setTargets: i.setTargets?.map((t) => ({
      seconds: null, programLoadPct: null, restSeconds: null, sourceSet: null, note: null, ...t,
    })) ?? null,
    perSide,
    programSide: null,
  }));

/** [stored] with the generated sides: what the one write must be. */
const sided = (stored: Block[]) => {
  const sides = generated().map((b) => b.items.map((i) => i.programSide));
  return stored.map((b, bi) => ({ ...b, items: b.items.map((i, ii) => ({ ...i, programSide: sides[bi][ii] })) }));
};

beforeEach(() => {
  state.plan = stableId('swonal:program:u:p');
  state.slot = stableId(state.plan + ':1');
  state.written = [];
  state.rows = sidedRows;
});

it('adds only the row sides, once, to every shape a started program is stored in', async () => {
  expect(JSON.stringify(generated())).toContain('setTargets');
  for (const stored of [
    unsided(generated()), // enrolled here
    asKiosk(generated(), false), // enrolled on the kiosk, a one-side move, synced
    asKiosk(generated(), null), // enrolled here or before perSide, round-tripped through the kiosk
  ]) {
    state.written = [];
    state.saved = JSON.stringify(stored);
    await upgradeLibrarySlots();
    expect(state.written.map((w) => JSON.parse(w))).toEqual([sided(stored)]);
    state.saved = state.written[0];
    await upgradeLibrarySlots();
    expect(state.written).toHaveLength(1);
  }
});

it('leaves an edited slot alone', async () => {
  const kiosk = asKiosk(generated(), false);
  for (const edited of [
    change(kiosk, (i) => ({ ...i, setTargets: i.setTargets?.map((t) => ({ ...t, reps: 15 })) })),
    change(kiosk, (i) => ({ ...i, perSide: true })),
    change(unsided(generated()), (i) => ({ ...i, accessory: null })),
  ]) {
    state.saved = JSON.stringify(edited);
    await upgradeLibrarySlots();
  }
  expect(state.written).toEqual([]);
});

it('never writes a program whose rows have no side', async () => {
  state.rows = sidedRows.map(({ side: _, ...row }) => row);
  for (const stored of [generated(), asKiosk(generated(), false), asKiosk(generated(), null)]) {
    state.saved = JSON.stringify(stored);
    await upgradeLibrarySlots();
  }
  expect(state.written).toEqual([]);
});
