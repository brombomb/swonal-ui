import { describe, expect, it } from 'vitest';
import { programSideTag, sidesOf, sidesRepsSuffix, sidesTag, upNextLabel } from '../src/client/src/utils/sidesLabel';
import { routineSetLine, upNextSideSuffix } from '../src/client/src/utils/perSide';
import { flattenTemplateBlocks } from '../src/client/src/hooks/useSwonalState';

describe('sides label (web views)', () => {
  it('tags alternating and one-side moves, not together moves', () => {
    expect(sidesTag('alternating')).toBe('Alternating');
    expect(sidesTag('one-side')).toBe('One side at a time');
    expect(sidesTag('together')).toBeNull();
    expect(sidesTag(null)).toBeNull();
  });

  it('shows the per-side half of an even alternating target, "total" for an odd one', () => {
    expect(sidesRepsSuffix(12, 'alternating')).toBe(' (6 per side)');
    expect(sidesRepsSuffix(16, 'alternating')).toBe(' (8 per side)');
    expect(sidesRepsSuffix(13, 'alternating')).toBe(' total');
  });

  it('says a one-side step is one side (not "per side": one step = one side)', () => {
    expect(sidesRepsSuffix(10, 'one-side')).toBe(' · one side');
    expect(sidesRepsSuffix(9, 'one-side')).toBe(' · one side');
  });

  it('adds nothing for together moves, no exercise or a zero target', () => {
    expect(sidesRepsSuffix(12, 'together')).toBe('');
    expect(sidesRepsSuffix(12, null)).toBe('');
    expect(sidesRepsSuffix(0, 'alternating')).toBe('');
    expect(sidesRepsSuffix(0, 'one-side')).toBe('');
  });

  it('puts the sides word in the Up Next heading, so a cut-off meta line cannot hide it', () => {
    expect(upNextLabel('one-side')).toBe('Up Next · One side');
    expect(upNextLabel('alternating')).toBe('Up Next · Alternating');
    expect(upNextLabel('together')).toBe('Up Next');
    expect(upNextLabel(null)).toBe('Up Next');
  });

  it('reads a missing or unknown sides value from unilateral, like the server', () => {
    expect(sidesOf({ unilateral: true })).toBe('one-side');
    expect(sidesOf({ unilateral: false })).toBe('together');
    expect(sidesOf({ unilateral: true, sides: 'alternating' })).toBe('alternating');
    expect(sidesOf({ unilateral: true, sides: 'sideways' as never })).toBe('one-side');
    expect(sidesOf(null)).toBeNull();
    expect(sidesOf(undefined)).toBeNull();
  });
});

describe('a program step from a left or right row (web views)', () => {
  const step = { setNumber: 1, totalSetsInItem: 2, targetReps: 10, side: null, programSide: 'left' as const };

  it('names the side in the tag, set line and Up Next', () => {
    expect(programSideTag(step)).toBe('Left side');
    expect(programSideTag({ side: null })).toBeNull();
    expect(routineSetLine(step, 'one-side')).toBe('Set 1 of 2 • Left side • Target 10 reps');
    expect(upNextSideSuffix({ side: null, programSide: 'right' })).toBe(' • Right side');
  });

  it('keeps one step per row', () => {
    const item = { exerciseId: 'x', sets: 1, targetReps: 10, mode: 'standard' as const, modifierPct: 0,
      targetWeightLb: 5, perSide: false, sourceSet: 'Block 1' };
    const steps = flattenTemplateBlocks([{ blockType: 'STRAIGHT_SET', restSeconds: 0,
      items: [{ ...item, programSide: 'left' }, { ...item, programSide: 'right' }] }], () => true);
    expect(steps.map((s) => [s.side, s.programSide])).toEqual([[null, 'left'], [null, 'right']]);
  });
});
