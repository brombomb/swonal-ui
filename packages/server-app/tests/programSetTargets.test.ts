import { autoStepFieldForLog, isTimedOnly } from '../src/client/src/utils/setPlan';
import { it, expect } from 'vitest';
import { requiresProgramTargets } from '../src/routineCompatibility';
import type { WorkoutBlock } from '../src/client/src/types';
import { flattenTemplateBlocks, hasCompleteProgramTargets } from '../src/client/src/hooks/useSwonalState';

it('uses each target once in a superset alongside a legacy item', () => {
  const item = {
    exerciseId: 'row',
    sets: 2,
    targetReps: 8,
    mode: 'standard' as const,
    modifierPct: 0,
    targetWeightLb: 5,
  };
  const steps = flattenTemplateBlocks([
    {
      blockType: 'SUPERSET',
      restSeconds: 30,
      items: [
        {
          ...item,
          autoWeight: true,
          setTargets: [
            { reps: 12, programLoadPct: 60, restSeconds: 0 },
            { reps: 6, programLoadPct: 100, note: 'Pause', mode: 'eccentric' },
          ],
        },
        { ...item, exerciseId: 'press' },
      ],
    },
  ]);
  expect(steps.map((s) => [s.exerciseId, s.setNumber, s.targetReps, s.restSeconds])).toEqual([
    ['row', 1, 12, 0],
    ['press', 1, 8, 30],
    ['row', 2, 6, 30],
    ['press', 2, 8, 30],
  ]);
  expect(steps[2]).toMatchObject({
    totalSetsInItem: 2,
    note: 'Pause',
    mode: 'eccentric',
    modifierPct: 25,
    programLoadPct: 100,
  });
});

it('recognizes native prescriptions while allowing complete and legacy templates to execute', () => {
  const item = { exerciseId: 'row', sets: 2, targetReps: 10, targetSeconds: 30,
    mode: 'standard' as const, modifierPct: 0, targetWeightLb: 5, programLoadPct: 70, note: 'Hold' };
  const blocks: WorkoutBlock[] = [{ blockType: 'STRAIGHT_SET', restSeconds: 60, items: [
    { ...item, setTargets: [{ seconds: 20, restSeconds: 0 }, { reps: 8, mode: 'eccentric' }] },
  ] }];
  expect(requiresProgramTargets(blocks)).toBe(true);
  expect(hasCompleteProgramTargets(blocks)).toBe(true);
  expect(flattenTemplateBlocks(blocks)).toMatchObject([
    { targetSeconds: 20, targetReps: 1, restSeconds: 0, programLoadPct: 70, note: 'Hold' },
    { targetSeconds: null, targetReps: 8, restSeconds: 60, programLoadPct: 70, mode: 'eccentric', modifierPct: 25 },
  ]);
  const incomplete = [{ ...blocks[0], items: [{ ...item, setTargets: [{ reps: 8 }] }] }];
  expect(requiresProgramTargets(incomplete)).toBe(true);
  expect(hasCompleteProgramTargets(incomplete)).toBe(false);
  const legacy = [{ ...blocks[0], items: [{ ...item, targetSeconds: undefined, programLoadPct: undefined, note: undefined }] }];
  expect(requiresProgramTargets(legacy)).toBe(false);
  expect(hasCompleteProgramTargets(legacy)).toBe(true);
});

it('never learns an AUTO rep weight from a timed set without a percentage', () => {
  const [step] = flattenTemplateBlocks([{ blockType: 'STRAIGHT_SET', restSeconds: 30, items: [{
    exerciseId: 'row', sets: 1, targetReps: 1, targetSeconds: 30, autoWeight: true,
    mode: 'standard', modifierPct: 0, targetWeightLb: 5,
  }] }]);
  expect(autoStepFieldForLog(step, 'row')).toEqual({});
});

it('hides the rep counter only for timed placeholders', () => {
  expect(isTimedOnly({ targetSeconds: 30, targetReps: 1 })).toBe(true);
  expect(isTimedOnly({ targetSeconds: 30, targetReps: 8 })).toBe(false);
  expect(isTimedOnly({ targetSeconds: null, targetReps: 1 })).toBe(false);
  expect(isTimedOnly(null)).toBe(false);
});
