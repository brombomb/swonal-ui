import { describe, expect, it } from 'vitest';
import { WorkoutBlockSchema, WorkoutItemSchema } from '../src/server/mcp/mcpServer';

const item = {
  exerciseId: '11111111-1111-4111-8111-111111111111',
  sets: 3,
  targetReps: 10,
  targetWeightLb: 45,
};

describe('Kiosk AUTO starting weight on routine items', () => {
  it('keeps autoWeight so web edits do not turn AUTO steps into fixed weights', () => {
    expect(WorkoutItemSchema.parse({ ...item, autoWeight: true }).autoWeight).toBe(true);
    expect(WorkoutItemSchema.parse({ ...item, autoWeight: false }).autoWeight).toBe(false);
    const block = WorkoutBlockSchema.parse({ blockType: 'STRAIGHT_SET', restSeconds: 60, items: [{ ...item, autoWeight: true }] });
    expect(block.items[0].autoWeight).toBe(true);
  });

  it('preserves imported warm-up percentages and source labels on a routine edit', () => {
    const warmup = { ...item, autoWeight: true, programLoadPct: 60, sourceSet: 'Round 1', targetSeconds: 30 };
    const block = WorkoutBlockSchema.parse({ blockType: 'WARMUP', items: [warmup] });
    expect(block.items[0]).toMatchObject(warmup);
    expect(WorkoutItemSchema.safeParse({ ...warmup, programLoadPct: 101 }).success).toBe(false);
  });

  it('treats a missing or invalid autoWeight as a fixed weight', () => {
    expect(WorkoutItemSchema.parse(item).autoWeight).toBeUndefined();
    expect(WorkoutItemSchema.parse({ ...item, autoWeight: 'yes' }).autoWeight).toBeUndefined();
  });
});

it('round trips long imported sets and refuses fixed-weight percentages', () => {
  const targets = Array.from({ length: 100 }, () => ({ reps: 500, programLoadPct: 75 }));
  const grouped = { ...item, sets: 100, targetReps: 500, setTargets: targets };
  expect(WorkoutItemSchema.parse({ ...grouped, autoWeight: true })).toMatchObject(grouped);
  expect(WorkoutItemSchema.safeParse(grouped).success).toBe(false);
  expect(WorkoutItemSchema.safeParse({ ...item, autoWeight: false, programLoadPct: 80 }).success).toBe(false);
});
