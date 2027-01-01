import { describe, expect, it } from 'vitest';
import { flattenTemplateBlocks } from '../src/client/src/hooks/useSwonalState';
import type { WorkoutBlock } from '../src/client/src/types';
import { plannedBreakForLog, restFieldForStep } from '../src/client/src/utils/setPlan';
import { WorkoutBlockSchema } from '../src/server/mcp/mcpServer';
import { mixedWeightSet, parseSetTiming, storedSetTiming } from '../src/server/setTiming';
import { flattenPlanSteps } from '../src/server/services/workoutHistory';

const item = (exerciseId: string, sets: number) => ({ exerciseId, sets, targetReps: 10, targetWeightLb: 30, mode: 'standard' as const, modifierPct: 0 });
const A = 'cdaf42b0-2893-4bb0-8a0b-18db673a34cb';
const B = 'f35bcddc-2893-4bb0-8a0b-18db673a34cb';

describe('setup time in routine blocks', () => {
  it('keeps the setup time a plan sends', () => {
    const block = {
      blockType: 'STRAIGHT_SET',
      restSeconds: 45,
      setupSeconds: 60,
      items: [item(A, 2)],
    };
    expect(WorkoutBlockSchema.parse(block)).toMatchObject(block);
    expect(WorkoutBlockSchema.safeParse({ ...block, setupSeconds: -1 }).success).toBe(false);
  });

  it('setup time replaces the rest after the block before, as on the kiosk', () => {
    const blocks = [
      { blockType: 'STRAIGHT_SET', restSeconds: 45, setupSeconds: 60, items: [item(A, 2)] },
      { blockType: 'SUPERSET', restSeconds: 30, setupSeconds: 90, items: [item(A, 1), item(B, 1)] },
      { blockType: 'STRAIGHT_SET', restSeconds: 20, items: [item(B, 1)] },
    ];
    const web = flattenTemplateBlocks(blocks as WorkoutBlock[]);
    expect(web.map((s) => s.restSeconds)).toEqual([45, 90, 30, 30, 20]);
    expect(web.map((s) => s.setupSeconds ?? 0)).toEqual([60, 0, 90, 0, 0]);
    expect(flattenPlanSteps(blocks).map((s) => s.restSeconds)).toEqual([45, 90, 30, 30, 20]);
  });

  it('keeps a stored setup time within 600, and 0 or less is no setup time, as on the kiosk', () => {
    for (const [setupSeconds, used] of [[900, 600], [-60, 45], [0, 45]]) {
      const blocks = [
        { blockType: 'STRAIGHT_SET', restSeconds: 45, items: [item(A, 1)] },
        { blockType: 'STRAIGHT_SET', restSeconds: 45, setupSeconds, items: [item(B, 1)] },
      ];
      expect(flattenTemplateBlocks(blocks as WorkoutBlock[]).map((s) => s.restSeconds)).toEqual([used, 45]);
      expect(flattenPlanSteps(blocks).map((s) => s.restSeconds)).toEqual([used, 45]);
    }
  });

  it('a block without sets leaves the rest before it alone', () => {
    const blocks = [
      { blockType: 'STRAIGHT_SET', restSeconds: 45, items: [item(A, 1)] },
      { blockType: 'STRAIGHT_SET', restSeconds: 45, setupSeconds: 90, items: [item(B, 0)] },
    ];
    expect(flattenTemplateBlocks(blocks as WorkoutBlock[]).map((s) => s.restSeconds)).toEqual([45]);
    expect(flattenPlanSteps(blocks).map((s) => s.restSeconds)).toEqual([45]);
  });
});

it('names the break the routine gave before a set', () => {
  const steps = flattenTemplateBlocks([
    { blockType: 'STRAIGHT_SET', restSeconds: 45, setupSeconds: 60, items: [item(A, 2)] },
    { blockType: 'STRAIGHT_SET', restSeconds: 30, items: [item(B, 1)] },
  ] as WorkoutBlock[]);
  expect(steps.map((s, i) => plannedBreakForLog(s, steps[i - 1]))).toEqual([
    { plannedBreakSec: 60, breakKind: 'setup' },
    { plannedBreakSec: 45, breakKind: 'rest' },
    { plannedBreakSec: 45, breakKind: 'rest' },
  ]);
  expect(plannedBreakForLog(null, null)).toEqual({});
  // The rest a logged set starts, when it is the next block's setup
  const [first, setup] = flattenTemplateBlocks([
    { blockType: 'STRAIGHT_SET', restSeconds: 45, items: [item(A, 1)] },
    { blockType: 'STRAIGHT_SET', restSeconds: 30, setupSeconds: 90, items: [item(B, 1)] },
  ] as WorkoutBlock[]);
  expect(restFieldForStep(first, setup)).toEqual({ restSeconds: 90, restIsSetup: true });
  expect(restFieldForStep(setup, undefined)).toEqual({ restSeconds: 30 });
});

describe('set timing', () => {
  it('nothing measured is stored as none, but a 0 is a measurement', () => {
    for (const json of ['{}', '{"other":1}', '{"workSec":null,"breakKind":null}']) expect(storedSetTiming(json)).toBeNull();
    expect(parseSetTiming('{"breakSec":0}')).toMatchObject({ breakSec: 0 });
  });

  it('works out a set whose weight changed partway as the kiosk does', () => {
    const parts = [{ weightLb: 30, reps: 4 }, { weightLb: 35, reps: 8 }];
    expect(mixedWeightSet(parts, 12)).toMatchObject({ weightLb: 30, volumeLb: 400 });
    expect(mixedWeightSet(parts, 11)?.volumeLb).toBe(365);
    expect(mixedWeightSet(parts, 13)?.volumeLb).toBe(435);
    // Corrected back to the 4 before the change: 4 at 30, never 4 at 35
    expect(mixedWeightSet(parts, 4)).toEqual({ weightLb: 30, volumeLb: 120, parts: null });
    for (const [p, reps] of [[parts, 0], [null, 12], [[parts[0]], 4]] as const) {
      expect(mixedWeightSet(p, reps)).toBeNull();
    }
    expect(parseSetTiming(storedSetTiming(JSON.stringify({ parts })))).toMatchObject({ parts });
  });

  it('stores what reads as timing, else nothing', () => {
    const json = '{"workSec":32,"pausedSec":null,"breakSec":48.5,"breakKind":"rest"}';
    expect(parseSetTiming(json)).toMatchObject({ workSec: 32, breakSec: 48.5 });
    expect(parseSetTiming('{"workSec":32,"breakSec":90000}')).toMatchObject({ workSec: 32, breakSec: 90000 });
    expect(parseSetTiming(storedSetTiming(json))).toEqual(parseSetTiming(json));
    for (const bad of [null, undefined, '', 'nope', '[]', '{"workSec":-1}', '{"breakKind":"nap"}', `{"a":"${'x'.repeat(5000)}"}`]) {
      expect(storedSetTiming(bad)).toBeNull();
    }
  });
});
