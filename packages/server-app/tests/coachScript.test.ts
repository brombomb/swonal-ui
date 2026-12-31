import { describe, expect, it } from 'vitest';
import { WorkoutBlockSchema } from '../src/server/mcp/mcpServer';

const item = (exerciseId: string, sets: number) => ({ exerciseId, sets, targetReps: 10, targetWeightLb: 30, mode: 'standard' as const, modifierPct: 0 });
const A = 'cdaf42b0-2893-4bb0-8a0b-18db673a34cb';

describe('coach script in routine blocks', () => {
  it('keeps the script a plan sends', () => {
    const block = {
      blockType: 'STRAIGHT_SET',
      restSeconds: 45,
      setupSeconds: 60,
      coachDays: [{ date: '2026-12-28', intro: ['Welcome.', 'Gear.'], fact: 'Fact.', spareFact: 'Spare.', finish: ['Done.'] }],
      items: [{ ...item(A, 2), coach: [{ setup: 'S', go: 'G', feel: 'F', next: 'Two more.' }, { go: 'Go' }] }],
    };
    expect(WorkoutBlockSchema.parse(block)).toMatchObject(block);
    expect(WorkoutBlockSchema.safeParse({ ...block, coachDays: [{ date: 'Monday' }] }).success).toBe(false);
    expect(WorkoutBlockSchema.safeParse({ ...block, setupSeconds: -1 }).success).toBe(false);
  });
});
