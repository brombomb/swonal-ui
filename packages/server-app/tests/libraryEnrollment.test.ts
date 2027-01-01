import { expect, it } from 'vitest';
import { programMode } from '../src/programModes';
import { libraryBlocks } from '../src/server/services/libraryEnrollment';
import { WorkoutItemSchema } from '../src/server/mcp/mcpServer';

it('keeps source order, time and rest, refuses missing exercises and preserves program modes', () => {
  const lift = {
    position: 1,
    block: 1,
    movement: 'Press',
    exerciseId: 'p',
    matchMethod: 'name',
    reps: 8,
    seconds: null,
    warmUp: 0,
    weightPercentage: 95,
    modes: 'chains',
  };
  const gear = new Map([['p', 'BAR']]);
  const rows = [
    lift,
    { ...lift, position: 2, matchMethod: 'rest', reps: null, seconds: 30 },
    { ...lift, position: 3, reps: null, seconds: 45 },
  ];
  const grouped = libraryBlocks([
    lift, { ...lift, position: 2 }, { ...rows[1], position: 3 }, { ...rows[2], position: 4 },
  ], gear);
  expect(grouped[0]).toMatchObject({
    restSeconds: 30,
    items: [{ sets: 2, setTargets: [{ reps: 8, restSeconds: 0 }, { reps: 8 }] }],
  });
  expect(grouped[1].restSeconds).toBe(0);
  expect(libraryBlocks([lift, { ...rows[1], seconds: 360 }, { ...rows[1], position: 3, seconds: 360 }], gear)[0].restSeconds).toBe(720);
  const blocks = libraryBlocks(rows, gear);
  expect(blocks.map((b) => b.restSeconds)).toEqual([30, 0]);
  expect(blocks[0].items[0]).toMatchObject({
    mode: 'chains',
    modifierPct: 25,
    autoWeight: true,
    programLoadPct: 95,
    targetWeightLb: 5,
    targetReps: 8,
    accessory: 'BAR',
  });
  expect(blocks[1].items[0]).toMatchObject({ targetSeconds: 45, targetReps: 1 });
  expect(() => libraryBlocks(rows, new Map())).toThrow('Missing exercise');
});

it('maps the V1 curve and assist independently and resets on a standard set', () => {
  const rows = [
    'spotter, eccentric',
    'dropSet, flex',
    'chains, burnout',
    'chains,eccentric,spotter',
    null,
  ].map((modes, i) => ({
    position: i + 1,
    block: 1,
    movement: 'Row',
    exerciseId: 'x',
    matchMethod: 'name',
    reps: 10,
    seconds: null,
    warmUp: 0,
    modes,
  }));
  const items = libraryBlocks(rows, new Map([['x', 'HANDLES']]))[0].items[0].setTargets!;
  expect(items.map((i) => i.mode)).toEqual([
    'eccentric+spotter',
    'smart_flex+burnout',
    'chains+burnout',
    'spotter',
    'standard',
  ]);
  expect(items.map((i) => i.modifierPct)).toEqual([25, 25, 25, 0, 0]);
  expect(libraryBlocks(rows, new Map([['x', 'BODYWEIGHT']]))[0].items[0]).toMatchObject({
    mode: 'standard',
    autoWeight: false,
    modifierPct: 0,
  });
  expect(programMode('progressive').mode).toBe('standard');
  expect(programMode('spotter, burnout').mode).toBe('spotter');
  expect(() => libraryBlocks([{ ...rows[0], weightPercentage: 101 }], new Map([['x', 'BAR']]))).toThrow();
});

it('keeps circuit position and drop-set provenance without expanding rounds twice', () => {
  const steps = libraryBlocks(
    [
      {
        position: 1,
        block: 2,
        sourceRound: 3,
        repetition: 2,
        repetitionTotal: 2,
        exerciseId: 'x',
        movement: 'Curl',
        matchMethod: 'name',
        reps: 6,
        seconds: null,
        warmUp: 0,
        modes: 'dropSet',
      },
    ],
    new Map([['x', 'BAR']]),
  );
  expect(steps[0].items).toHaveLength(1);
  expect(steps[0].items[0].sourceSet).toBe('Block 2 · Round 3 · Set 2/2 · Drop Set (V1 Burnout)');
});

it('keeps the side of a left or right row on its item without adding steps', () => {
  const row = {
    position: 1, block: 1, movement: 'Row', exerciseId: 'x', matchMethod: 'name',
    reps: 10, seconds: null, warmUp: 0,
  };
  const rows = [
    { ...row, side: 'Left' },
    { ...row, position: 2, side: 'right' },
    { ...row, position: 3, side: 'Both' },
    { ...row, position: 4 },
  ];
  const items = libraryBlocks(rows, new Map([['x', 'HANDLES']])).flatMap((b) => b.items);
  expect(items.map((i) => [i.sets, i.programSide])).toEqual([
    [1, 'left'], [1, 'right'], [1, undefined], [1, undefined],
  ]);
  expect(WorkoutItemSchema.parse({ ...items[0], exerciseId: '00000000-0000-4000-8000-000000000001', targetSeconds: undefined }).programSide).toBe('left');
});
