import fs from 'fs';
import path from 'path';
import { describe, expect, it } from 'vitest';
import catalog from '../../catalog/exercises.json';
import type { CoachSuggestedAction, Exercise } from '../src/client/src/types';
import {
  barRangeLabel,
  factor,
  isBarExerciseId,
  isBarMove,
  onGrid,
  perArmFromShown,
  routineStepBarPerArmFromEntry,
  shownLb,
  shownLimits,
  shownWeight,
  stepPerArm,
  storedBarInputRange,
  storedBarPerArmLimits,
  totalSuffix,
  unitLabel,
  MAX_BAR_TOTAL_LB,
} from '../src/client/src/utils/barWeight';
import { isBarMove as isServerBarMove } from '../src/server/utils/exerciseFields';
import { KG_TO_LB, setMachineMaxFromHealth, stepDisplayWeight, type WeightUnit } from '../src/client/src/utils/units';
import {
  executeCoachSuggestedAction,
  isDisengageVoiceCommand,
  matchClientVoiceCommand,
  offeredVoiceAction,
  VOICE_BAR_CHANGED_REPLY,
  voiceActionBarChanged,
  voiceActionFitsDial,
  voiceActionLabel,
  voiceActionRangeReply,
  voiceDialRangeReply,
  voiceReplySentNothing,
  type VoiceActionHandlers,
} from '../src/client/src/utils/voiceCommands';

const bar = { accessory: 'BAR', unilateral: false } as const;

/** Values from [from] to [to] in steps of [by], without float drift. */
function sweep(from: number, to: number, by: number): number[] {
  const out: number[] = [];
  for (let i = 0; from + i * by <= to + 1e-9; i++) out.push(Math.round((from + i * by) * 1000) / 1000);
  return out;
}

/** The keypad's conversion before bar moves: a kg value to lb, lb as typed (the send path rounds and clamps). */
const oldKeypad = (value: number, unit: WeightUnit) => (unit === 'KG' ? value * KG_TO_LB : value);

describe('Smart Bar weight helpers (web)', () => {
  it('a bar move is accessory BAR with both sides together; anything else or unknown is not', () => {
    expect(isBarMove(bar)).toBe(true);
    expect(isBarMove({ ...bar, sides: 'together' })).toBe(true);
    expect(isBarMove({ accessory: 'bar' as Exercise['accessory'], unilateral: false })).toBe(true);
    expect(isBarMove({ ...bar, sides: 'one-side' })).toBe(false);
    expect(isBarMove({ ...bar, sides: 'alternating' })).toBe(false);
    expect(isBarMove({ accessory: 'BAR', unilateral: true })).toBe(false);
    expect(isBarMove({ accessory: 'HANDLES', unilateral: false })).toBe(false);
    expect(isBarMove({ accessory: 'ROPE', unilateral: false, sides: 'together' })).toBe(false);
    expect(isBarMove({ accessory: null as unknown as Exercise['accessory'], unilateral: false })).toBe(false);
    expect(isBarMove(null)).toBe(false);
    expect(isBarMove(undefined)).toBe(false);
    // Off the Tonal: a barbell's weight as picked up and logged, never doubled.
    expect(isBarMove({ ...bar, place: 'off-tonal' })).toBe(false);
    expect(isBarMove({ ...bar, place: 'tonal' })).toBe(true);
    const row = { accessory: 'BAR', sides: null, unilateral: false };
    expect(isServerBarMove({ ...row, place: 'off-tonal' })).toBe(false);
    expect(isServerBarMove({ ...row, place: null })).toBe(true);
  });

  it('looks a move up by id; an id not in the library is not a bar move', () => {
    const library = [
      { id: 'a', ...bar },
      { id: 'b', accessory: 'HANDLES' as const, unilateral: false },
    ];
    expect(isBarExerciseId(library, 'a')).toBe(true);
    expect(isBarExerciseId(library, 'b')).toBe(false);
    expect(isBarExerciseId(library, 'deleted')).toBe(false);
    expect(isBarExerciseId(library, null)).toBe(false);
    expect(isBarExerciseId([], 'a')).toBe(false);
  });

  it("classifies from the catalog first, else from the move a historical record kept (CodeRabbit #380)", () => {
    const library = [
      { id: 'a', ...bar },
      { id: 'b', accessory: 'HANDLES' as const, unilateral: false },
    ];
    // Another client changed the move since the record was read: the catalog's answer wins, both ways.
    expect(isBarExerciseId(library, 'b', bar)).toBe(false);
    expect(isBarExerciseId(library, 'a', { accessory: 'HANDLES', unilateral: false })).toBe(true);
    // A PR-only move the catalog no longer lists: the move the record carries.
    expect(isBarExerciseId(library, 'deleted', bar)).toBe(true);
    expect(isBarExerciseId(library, 'deleted', { accessory: 'HANDLES', unilateral: false })).toBe(false);
    expect(isBarExerciseId(library, 'deleted', null)).toBe(false);
  });

  it('finds the 28 catalog bar moves (BAR + together; the BAR one-side moves are not)', () => {
    const rows = (Array.isArray(catalog) ? catalog : (catalog as { exercises: unknown[] }).exercises) as Exercise[];
    expect(rows.filter((e) => isBarMove(e))).toHaveLength(28);
    expect(rows.filter((e) => e.accessory === 'BAR' && !isBarMove(e)).length).toBeGreaterThan(0);
  });

  it('shows per arm x 2 labelled total on a bar move, unchanged otherwise', () => {
    expect(factor(true)).toBe(2);
    expect(factor(false)).toBe(1);
    expect(shownLb(20, true)).toBe(40);
    expect(shownLb(20, false)).toBe(20);
    expect(shownWeight(20, 'LB', true)).toBe(40);
    expect(shownWeight(22, 'KG', true)).toBe(20);
    expect(shownWeight(20, 'KG', false)).toBe(9);
    expect(unitLabel('LB', true)).toBe('LB TOTAL');
    expect(unitLabel('KG', true)).toBe('KG TOTAL');
    expect(unitLabel('LB', false)).toBe('LB');
    expect(totalSuffix(true)).toBe(' total');
    expect(totalSuffix(false)).toBe('');
    // Twice the per-cable range, never over 250 lb total (MAX_BAR_TOTAL_LB: the most any Tonal takes per cable, x 2),
    // however high the range given goes (the stored 200 per arm).
    expect(shownLimits({ minLb: 5, maxLb: 200 }, true)).toEqual({ minLb: 10, maxLb: 250 });
    expect(shownLimits({ minLb: 5, maxLb: 125 }, true)).toEqual({ minLb: 10, maxLb: 250 });
    expect(shownLimits({ minLb: 5, maxLb: 100 }, true)).toEqual({ minLb: 10, maxLb: 200 });
    expect(MAX_BAR_TOTAL_LB).toBe(250);
    expect(shownLimits({ minLb: 5, maxLb: 60 }, true)).toEqual({ minLb: 10, maxLb: 120 });
    expect(barRangeLabel('LB')).toBe('10–200 LB TOTAL');
    expect(barRangeLabel('KG')).toBe('4.5–90.5 KG TOTAL');
    expect(shownLimits({ minLb: 5, maxLb: 100 }, false)).toEqual({ minLb: 5, maxLb: 100 });
  });

  it('halves a typed total, rounding down to the 0.5 lb grid', () => {
    expect(perArmFromShown(80, 'LB', true)).toBe(40);
    expect(perArmFromShown(81, 'LB', true)).toBe(40.5);
    expect(perArmFromShown(81.9, 'LB', true)).toBe(40.5);
    // 20 kg = 44.09 lb: 44 lb total, 22 per arm.
    expect(perArmFromShown(20, 'KG', true)).toBe(22);
    expect(perArmFromShown(9, 'LB', true)).toBe(5);
    expect(perArmFromShown(500, 'LB', true)).toBe(100);
    expect(perArmFromShown(300, 'LB', true)).toBe(100);
    expect(perArmFromShown(150, 'LB', true, { minLb: 5, maxLb: 60 })).toBe(60);
    expect(perArmFromShown(Number.NaN, 'LB', true)).toBeNaN();
  });

  it('SAFETY: a typed bar total never gives more than half of it per arm, nor over 100 per arm (lb 1-400, kg 0.5-180)', () => {
    const check = (value: number, unit: WeightUnit) => {
      const totalLb = unit === 'KG' ? value * KG_TO_LB : value;
      const perArm = perArmFromShown(value, unit, true);
      const where = `${value} ${unit}`;
      // On the 0.5 lb grid and inside the per-arm range.
      expect(Number.isInteger(perArm * 2), where).toBe(true);
      expect(perArm, where).toBeGreaterThanOrEqual(5);
      expect(perArm, where).toBeLessThanOrEqual(100);
      if (totalLb < 10) {
        // Below twice the minimum: up to the minimum, as any typed weight.
        expect(perArm, where).toBe(5);
      } else {
        // Never more than shown; at most 1 lb total less (whole-lb totals).
        expect(perArm * 2, where).toBeLessThanOrEqual(totalLb + 1e-9);
        // (the machine's range by default: a Tonal 1's 100 per cable, 200 total)
        expect(perArm * 2, where).toBeGreaterThan(Math.min(totalLb, 200) - 1);
        // Shown back, the dial never reads more than was typed.
        expect(shownWeight(perArm, unit, true, unit === 'KG'), where).toBeLessThanOrEqual(value + 0.05);
      }
    };
    for (const lb of sweep(1, 400, 0.5)) check(lb, 'LB');
    for (const kg of sweep(0.5, 180, 0.5)) check(kg, 'KG');
  });

  it('SAFETY: a non-bar move converts exactly as before (keypad and steppers)', () => {
    for (const unit of ['LB', 'KG'] as const) {
      for (const value of sweep(0.5, 450, 0.5)) {
        expect(perArmFromShown(value, unit, false), `${value} ${unit}`).toBe(oldKeypad(value, unit));
      }
      const deltas = unit === 'KG' ? [-2.5, -0.5, 0.5, 2.5] : [-5, -1, 1, 5];
      for (const current of [...sweep(0, 210, 0.5), 22.3, 47.7, 99.9]) {
        for (const delta of deltas) {
          expect(stepPerArm(current, delta, unit, false), `${current} ${delta} ${unit}`).toBe(
            stepDisplayWeight(current, delta, unit)
          );
        }
      }
    }
  });

  it('SAFETY: bar steps always move the way pressed (never stuck), in lb and kg, within 5-100 per arm', () => {
    for (const unit of ['LB', 'KG'] as const) {
      const deltas = unit === 'KG' ? [-2.5, -0.5, 0.5, 2.5] : [-5, -1, 1, 5];
      for (const current of [...sweep(5, 100, 0.5), 22.3, 47.7, 99.9]) {
        for (const delta of deltas) {
          const next = stepPerArm(current, delta, unit, true);
          const where = `${current} ${delta} ${unit}`;
          expect(Number.isInteger(next * 2), where).toBe(true);
          expect(next, where).toBeGreaterThanOrEqual(5);
          expect(next, where).toBeLessThanOrEqual(100);
          if (delta > 0) expect(next > current || next === 100, where).toBe(true);
          else expect(next < current || next === 5, where).toBe(true);
        }
      }
    }
  });

  it('bar steps in lb move the total by the button (per arm by half)', () => {
    expect(stepPerArm(20, 1, 'LB', true)).toBe(20.5);
    expect(stepPerArm(20, -1, 'LB', true)).toBe(19.5);
    expect(stepPerArm(20, 5, 'LB', true)).toBe(22.5);
    expect(stepPerArm(20, -5, 'LB', true)).toBe(17.5);
    expect(stepPerArm(100, 1, 'LB', true)).toBe(100);
    // Above the bar's top (a per-arm weight from before the cap): any press brings it down to the top, never up.
    expect(stepPerArm(150, 1, 'LB', true)).toBe(100);
    expect(stepPerArm(150, -5, 'LB', true)).toBe(100);
    expect(stepPerArm(5, -1, 'LB', true)).toBe(5);
    // A stepped total is never more than the shown total plus the step.
    for (const current of sweep(5, 99.5, 0.5)) {
      for (const delta of [1, 5]) {
        expect(stepPerArm(current, delta, 'LB', true) * 2).toBeLessThanOrEqual(current * 2 + delta);
      }
    }
  });
});

describe('Smart Bar voice and coach (web)', () => {
  const handlers = (sent: number[], barNow: boolean): VoiceActionHandlers => ({
    currentWeightLb: 20,
    activeUnit: 'LB',
    bar: barNow,
    exercises: [],
    setTargetWeight: (lb) => {
      sent.push(lb);
    },
    setWeightEnabled: () => {},
    toggleWeight: () => {},
    setWeightMode: (mode) => ({ mode, modifierPct: 0 }),
    stepRoutine: () => {},
    selectExercise: () => {},
    skipRest: () => {},
    completeSet: () => 'logged',
  });

  it('reads a spoken number as the bar total: step halved (rounded down), labelled in totals', () => {
    expect(matchClientVoiceCommand('add 10 pounds', 'LB', true)).toEqual({
      type: 'set_weight_delta',
      deltaLb: 5,
      label: 'Add +10 lb total',
      bar: true,
    });
    expect(matchClientVoiceCommand('drop 5', 'LB', true)).toMatchObject({ deltaLb: -2.5, label: 'Drop -5 lb total' });
    expect(matchClientVoiceCommand('add 3', 'LB', true)).toMatchObject({ deltaLb: 1.5, label: 'Add +3 lb total' });
    expect(matchClientVoiceCommand('add 5.5', 'LB', true)).toMatchObject({ deltaLb: 2.5, label: 'Add +5 lb total' });
    // The 20 lb cap is on the spoken total, before halving.
    expect(matchClientVoiceCommand('add 50 pounds', 'LB', true)).toMatchObject({ deltaLb: 10, label: 'Add +20 lb total' });
    expect(matchClientVoiceCommand('add 10 kg', 'KG', true)).toMatchObject({ deltaLb: 10, label: 'Add +9.1 kg total' });
    expect(matchClientVoiceCommand('set weight to 80', 'LB', true)).toMatchObject({
      targetLb: 40,
      label: 'Set Weight to 80 lb total',
      bar: true,
    });
    expect(matchClientVoiceCommand('set weight to 41', 'LB', true)).toMatchObject({ targetLb: 20.5 });
    expect(matchClientVoiceCommand('set weight to 20 kg', 'KG', true)).toMatchObject({ targetLb: 22 });
    // Held to the bar's top: twice the machine's per-cable top, 200 lb total on a Tonal 1.
    expect(matchClientVoiceCommand('set weight to 900', 'LB', true)).toMatchObject({ targetLb: 100 });
  });

  it('SAFETY: a spoken bar weight never sends more per arm than half of what was said', () => {
    for (const n of sweep(1, 400, 0.5)) {
      const step = matchClientVoiceCommand(`add ${n}`, 'LB', true) as CoachSuggestedAction;
      expect(step.deltaLb! * 2, `add ${n}`).toBeLessThanOrEqual(Math.max(Math.min(n, 20), 1));
      const target = matchClientVoiceCommand(`set weight to ${n}`, 'LB', true) as CoachSuggestedAction;
      expect(target.targetLb! * 2, `set ${n}`).toBeLessThanOrEqual(Math.max(n, 10));
    }
  });

  it('is unchanged without the bar flag (the default)', () => {
    for (const prompt of ['add 10 pounds', 'drop 5', 'set weight to 80', 'add 10 kg', 'eccentric mode']) {
      for (const unit of ['LB', 'KG'] as const) {
        expect(matchClientVoiceCommand(prompt, unit, false)).toEqual(matchClientVoiceCommand(prompt, unit));
      }
    }
    expect(matchClientVoiceCommand('add 10 pounds', 'LB')).toEqual({
      type: 'set_weight_delta',
      deltaLb: 10,
      label: 'Add +10 lb',
    });
  });

  it('labels, offers and range replies in totals on a bar move', () => {
    expect(voiceActionLabel({ type: 'set_weight_delta', deltaLb: 5, label: '' }, 'LB', true)).toBe('Add +10 lb total');
    expect(voiceActionLabel({ type: 'set_weight_target', targetLb: 40, label: '' }, 'LB', true)).toBe(
      'Set Weight to 80 lb total'
    );
    // A Tonal 1 (the default, 100 lb per cable): the bar is held to 200 total (100 per arm).
    const onTonal1 = matchClientVoiceCommand('set weight to 360', 'LB', true) as CoachSuggestedAction;
    expect(offeredVoiceAction(onTonal1, 'LB', 'standard', 0, 45, true)).toMatchObject({
      targetLb: 100,
      label: 'Set Weight to 200 lb total',
      bar: true,
    });
    expect(voiceDialRangeReply('LB', 'eccentric', 25, undefined, true)).toBe(
      'The dial allows 10–200 lb total now. Ask the Coach again.'
    );
    // A Tonal 2 (125 lb per cable): twice it on the bar, 250 total (125 per arm); handle moves go to 125.
    setMachineMaxFromHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: 125 });
    try {
      const target = matchClientVoiceCommand('set weight to 360', 'LB', true) as CoachSuggestedAction;
      // 360 total is held to the bar's 250 (125 per arm); Eccentric 25% keeps that base (#388: the mode's extra is
      // trimmed instead, as stock does): offered as 250 lb total, still marked as a bar offer.
      expect(offeredVoiceAction(target, 'LB', 'eccentric', 25, 45, true)).toMatchObject({
        targetLb: 125,
        label: 'Set Weight to 250 lb total',
        bar: true,
      });
      // SAFETY: a target from elsewhere (the server's coach) above the bar's top is offered at the top, never above.
      const fromServer: CoachSuggestedAction = { type: 'set_weight_target', targetLb: 180, label: '', bar: true };
      expect(offeredVoiceAction(fromServer, 'LB', 'standard', 0, 45, true)).toMatchObject({
        targetLb: 125,
        label: 'Set Weight to 250 lb total',
      });
      expect(voiceActionLabel(fromServer, 'LB', true)).toBe('Set Weight to 250 lb total');
      const eccentric = matchClientVoiceCommand('eccentric mode', 'LB', true) as CoachSuggestedAction;
      // A mode change keeps the base (#388); one that a weight over the bar's top (130 per arm) brings down to 125 per
      // arm names it as the bar total.
      expect(offeredVoiceAction(eccentric, 'LB', 'standard', 0, 90, true)).toMatchObject({ offeredLb: undefined });
      expect(offeredVoiceAction(eccentric, 'LB', 'standard', 0, 130, true)).toMatchObject({
        offeredLb: 125,
        label: 'Switch to Eccentric Mode, 250 lb total',
        bar: true,
      });
      expect(voiceDialRangeReply('LB', 'eccentric', 25, undefined, true)).toBe(
        'The dial allows 10–250 lb total now. Ask the Coach again.'
      );
      expect(voiceActionRangeReply(target, 'LB', 'standard', 0, 45, true)).toBe(
        'The dial allows 10–250 lb total now. Ask the Coach again.'
      );
      expect(voiceDialRangeReply('LB', 'eccentric', 25)).toBe('The dial allows 5–125 lb now. Ask the Coach again.');
      // SAFETY: a step or weight that would take the bar over 250 lb total is not sent as offered.
      const add = matchClientVoiceCommand('add 10 pounds', 'LB', true) as CoachSuggestedAction;
      expect(voiceActionFitsDial(add, 120, 'standard', 0, true)).toBe(true);
      expect(voiceActionFitsDial(add, 123, 'standard', 0, true)).toBe(false);
      // On handles the step is per arm, up to the machine's 125.
      const handleAdd = matchClientVoiceCommand('add 10 pounds', 'LB') as CoachSuggestedAction;
      expect(voiceActionFitsDial(handleAdd, 115, 'standard', 0, false)).toBe(true);
      expect(voiceActionFitsDial(handleAdd, 116, 'standard', 0, false)).toBe(false);
    } finally {
      setMachineMaxFromHealth({});
    }
  });

  it('speaks confirmations in totals and sends per arm', async () => {
    const sent: number[] = [];
    const step = matchClientVoiceCommand('add 10 pounds', 'LB', true) as CoachSuggestedAction;
    expect(await executeCoachSuggestedAction(step, handlers(sent, true))).toBe(
      'Adding 10 pounds total. Target is now 50 pounds total.'
    );
    const set = matchClientVoiceCommand('set weight to 80', 'LB', true) as CoachSuggestedAction;
    expect(await executeCoachSuggestedAction(set, handlers(sent, true))).toBe('Target set to 80 pounds total.');
    expect(sent).toEqual([25, 40]);
  });

  it('SAFETY: a spoken step or a server target run on a bar move never goes past twice the per-cable top', async () => {
    const sent: number[] = [];
    // A Tonal 1 (100 lb per cable): 196 total + 10 (a web kiosk runs it at once, without voiceActionFitsDial): 100
    // per arm, 200 total.
    const step = matchClientVoiceCommand('add 10 pounds', 'LB', true) as CoachSuggestedAction;
    expect(await executeCoachSuggestedAction(step, { ...handlers(sent, true), currentWeightLb: 98 })).toBe(
      'Adding 10 pounds total. Target is now 200 pounds total.'
    );
    // A server coach target of 180 per arm (360 total) on a bar move: 100 per arm.
    const target: CoachSuggestedAction = { type: 'set_weight_target', targetLb: 180, label: '', bar: true };
    expect(await executeCoachSuggestedAction(target, handlers(sent, true))).toBe('Target set to 200 pounds total.');
    expect(sent).toEqual([100, 100]);
    // A Tonal 2 (125 lb per cable): 250 total, 125 per arm.
    setMachineMaxFromHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: 125 });
    try {
      expect(await executeCoachSuggestedAction(step, { ...handlers(sent, true), currentWeightLb: 123 })).toBe(
        'Adding 10 pounds total. Target is now 250 pounds total.'
      );
      expect(await executeCoachSuggestedAction(target, handlers(sent, true))).toBe('Target set to 250 pounds total.');
      expect(sent).toEqual([100, 100, 125, 125]);
      // Handle moves go to the machine's per-cable top (#388: 125 on a Tonal 2).
      const perArm: CoachSuggestedAction = { type: 'set_weight_target', targetLb: 180, label: '' };
      await executeCoachSuggestedAction(perArm, handlers(sent, false));
      expect(sent).toEqual([100, 100, 125, 125, 125]);
    } finally {
      setMachineMaxFromHealth({});
    }
  });

  it('SAFETY: a weight offered for a bar move is not sent once the move is not one, nor the other way', async () => {
    const sent: number[] = [];
    // Heard as totals on a bar move, run after switching to a handle move: "80" must not go out as 80 per arm,
    // nor as 40.
    for (const prompt of ['set weight to 80', 'add 10 pounds', 'drop 10 pounds']) {
      const onBar = matchClientVoiceCommand(prompt, 'LB', true) as CoachSuggestedAction;
      expect(voiceActionBarChanged(onBar, false)).toBe(true);
      expect(await executeCoachSuggestedAction(onBar, handlers(sent, false)), prompt).toBe(VOICE_BAR_CHANGED_REPLY);
      // Heard per arm on a handle move, run on a bar move: would double what the lifter asked for.
      const perArm = matchClientVoiceCommand(prompt, 'LB', false) as CoachSuggestedAction;
      expect(voiceActionBarChanged(perArm, true)).toBe(true);
      expect(await executeCoachSuggestedAction(perArm, handlers(sent, true)), prompt).toBe(VOICE_BAR_CHANGED_REPLY);
    }
    // A mode change naming a weight counts too.
    const eccentric = matchClientVoiceCommand('eccentric mode', 'LB', true) as CoachSuggestedAction;
    const named = offeredVoiceAction(eccentric, 'LB', 'standard', 0, 180, true);
    expect(await executeCoachSuggestedAction(named, handlers(sent, false))).toBe(VOICE_BAR_CHANGED_REPLY);
    expect(sent).toEqual([]);
    // Unchanged move: sent. Commands without a weight ignore it.
    expect(voiceActionBarChanged(matchClientVoiceCommand('skip rest', 'LB', true) as CoachSuggestedAction, false)).toBe(
      false
    );
    expect(voiceActionBarChanged(eccentric, false)).toBe(false);
    // The reply is "nothing sent" (no chime), and not itself a command when heard back.
    expect(voiceReplySentNothing(VOICE_BAR_CHANGED_REPLY)).toBe(true);
    expect(matchClientVoiceCommand(VOICE_BAR_CHANGED_REPLY, 'LB', true)).toBeNull();
    expect(isDisengageVoiceCommand(VOICE_BAR_CHANGED_REPLY)).toBe(false);
  });

  it('confirms bar commands in words a microphone does not read as a command', async () => {
    for (const prompt of ['add 10 pounds', 'drop 4 pounds', 'set weight to 80']) {
      const action = matchClientVoiceCommand(prompt, 'LB', true) as CoachSuggestedAction;
      const reply = await executeCoachSuggestedAction(action, handlers([], true));
      expect(matchClientVoiceCommand(reply, 'LB', true), `${prompt} -> ${reply}`).toBeNull();
    }
  });
});

// No React test harness: pin the views' wiring from source.
describe('Smart Bar wiring in the web views', () => {
  const source = (file: string) =>
    fs.readFileSync(path.resolve(__dirname, '../src/client/src', file), 'utf8').replace(/\r\n/g, '\n');
  const kiosk = source('components/KioskView.tsx');
  const companion = source('components/CompanionView.tsx');

  it('decides bar moves from the active exercise row, not the attachment', () => {
    for (const view of [kiosk, companion]) {
      expect(view).toContain('const activeBar = isBarMove(activeExercise);');
      expect(view).not.toMatch(/isBarMove\([^)]*ccessory/);
      expect(view).not.toContain('stepDisplayWeight');
      expect(view.match(/setWeight\(stepPerArm\(telemetry\.target_weight_lb, -?step(Small|Large), activeUnit, activeBar\)\)/g)).toHaveLength(4);
    }
  });

  it('the kiosk keypad reads a value as the move it was opened on, and sends nothing if that changed', () => {
    // Every open records the move's bar status.
    const opens = kiosk.split('weightDialogRef.current?.showModal()').length - 1;
    // Found at all: a renamed open would make the count 0 and the check below pass on nothing.
    expect(opens).toBeGreaterThan(0);
    expect(kiosk.split('setWeightKeypadBar(activeBar);\n').length - 1).toBeGreaterThanOrEqual(opens);
    // Set Weight and the presets check it first, then convert with the status the keypad opened with.
    const setWeight = kiosk.indexOf('const val = Number(weightInputDraft);');
    // Found at all: -1 would make the window check below pass on nothing.
    expect(setWeight).toBeGreaterThanOrEqual(0);
    expect(kiosk.lastIndexOf('if (!keypadMoveUnchanged()) return;', setWeight)).toBeGreaterThan(setWeight - 120);
    expect(kiosk).toContain('setWeight(perArmFromShown(val, activeUnit, weightKeypadBar));');
    expect(kiosk).toContain('setWeight(perArmFromShown(preset, activeUnit, weightKeypadBar));');
    expect(kiosk.split('if (!keypadMoveUnchanged()) return;').length - 1).toBe(2);
    expect(kiosk).toMatch(/const keypadMoveUnchanged = \(\): boolean => \{\s*if \(activeBar === weightKeypadBar\) return true;/);
    expect(kiosk).not.toContain('KG_TO_LB');
  });

  it('tells the coach a bar move is active and drops server weights it did not read as totals', () => {
    for (const view of [kiosk, companion]) {
      expect(view).toContain('matchClientVoiceCommand(trimmed, activeUnit, askedBar)');
      expect(view).toContain('...(askedBar ? { barTotal: true } : {}),');
      expect(view).toMatch(/askedBar &&\s*data\.barTotal !== true &&/);
      expect(view).toContain('serverAction && !serverWeightUnconfirmed ? { ...serverAction, bar: askedBar } : null;');
      expect(view).toMatch(/executeCoachSuggestedAction\(action, \{\s*currentWeightLb: telemetry\.target_weight_lb,\s*activeUnit,\s*bar: activeBar,/);
    }
  });

  it('the Companion refuses a voice offer or a builder weight typed for the other kind of move', () => {
    expect(companion).toContain('if (voiceActionBarChanged(action, bar)) {');
    expect(companion).toContain('if (voiceActionBarChanged(action, activeBar)) {');
    expect(companion).toContain('if ((draft.bar ?? false) !== bar) {');
    expect(companion).toContain('const bar = isBarExerciseId(exercises, blocks[blockIdx]?.items[itemIdx]?.exerciseId);');
    // Stored weights: a bar step within the machine's bar total (Kevin 12-20), a handle step within 5-200 per arm.
    expect(companion).toContain(
      '? routineStepBarPerArmFromEntry(val, draft.unit, item && !item.autoWeight ? item.targetWeightLb : null)'
    );
    expect(companion).toContain(': routineStepWeightLb(val, draft.unit);');
  });

  it("the routine builder's bar input range is the machine's bar total (CodeRabbit #380)", () => {
    // Model unknown and a Tonal 1: 10-200 lb total, 4.5-90.5 kg as the dial rounds them.
    expect(storedBarInputRange('LB', 100)).toEqual({ min: 10, max: 200 });
    expect(storedBarInputRange('KG', 100)).toEqual({ min: 4.5, max: 90.5 });
    // A Tonal 2: 250 lb total (113.5 kg as the dial shows it).
    expect(storedBarInputRange('LB', 125)).toEqual({ min: 10, max: 250 });
    expect(storedBarInputRange('KG', 125)).toEqual({ min: 4.5, max: 113.5 });
  });

  it('speech keeps the move as its first words were heard (CodeRabbit #380)', () => {
    // Companion: captured with the first result, used for the ask and its actions.
    expect(companion).toContain('const { workoutAt, restAt, lifterId, bar } = voiceLatestRef.current;');
    expect(companion).toContain('const askedBar = heardAt.bar ?? activeBar;');
    // Kiosk view: captured when an utterance starts, passed through the pause.
    expect(kiosk).toContain('if (!voicePendingRef.current) voicePendingBarRef.current = activeBarRef.current;');
    expect(kiosk).toContain('void askCoachRef.current(query, heardBar);');
    expect(kiosk).toContain('const askedBar = heardBar ?? activeBar;');
  });

  it('typed coach text keeps the move it was typed on, through Send and Enter (CodeRabbit #380)', () => {
    // Captured with the first character typed (cleared with the text or by a send), passed by both Send and Enter.
    expect(kiosk).toContain('if (!text.trim()) coachTypedBarRef.current = null;');
    expect(kiosk).toContain(
      'else if (coachTypedBarRef.current === null || !coachPrompt.trim()) coachTypedBarRef.current = activeBar;'
    );
    expect(kiosk).toContain('const typedBar = coachTypedBarRef.current ?? undefined;');
    expect(kiosk).toContain('coachTypedBarRef.current = null;\n    void askCoach(coachPrompt, typedBar);');
    expect(kiosk).toContain("if (e.key === 'Enter') sendTypedCoachPrompt();");
    expect(kiosk).toContain('onClick={sendTypedCoachPrompt}');
    expect(kiosk).not.toMatch(/askCoach\(coachPrompt\)/);
  });

  it('SAFETY a typed bar total sent after the move became a handle move is refused, weight off is not', async () => {
    // Typed "set weight to 80 pounds" on a bar move: the action is a bar total (40 per arm, marked bar).
    const typed = matchClientVoiceCommand('set weight to 80 pounds', 'LB', true);
    expect(typed?.bar).toBe(true);
    const sent: number[] = [];
    const handlers = {
      activeUnit: 'LB' as WeightUnit,
      currentWeightLb: 20,
      bar: false,
      setTargetWeight: (lb: number) => {
        sent.push(lb);
        return true;
      },
    } as unknown as VoiceActionHandlers;
    // Now on a handle move: refused, nothing sent.
    expect(await executeCoachSuggestedAction(typed!, handlers)).toBe(VOICE_BAR_CHANGED_REPLY);
    expect(sent).toEqual([]);
    expect(voiceActionBarChanged({ type: 'weight_off', bar: true } as unknown as CoachSuggestedAction, false)).toBe(
      false
    );
  });

  it('the Companion keeps a routine step weight whose shown number is typed again (CodeRabbit #380)', () => {
    // 20 lb per arm shows as 18 KG TOTAL: 18 again keeps 20 (not 19.5).
    expect(routineStepBarPerArmFromEntry(18, 'KG', 20, 100)).toBe(20);
    // A changed number converts as before, within the stored bar range.
    expect(routineStepBarPerArmFromEntry(17, 'KG', 20, 100)).toBe(perArmFromShown(17, 'KG', true, storedBarPerArmLimits(100)));
    expect(routineStepBarPerArmFromEntry(40, 'LB', 20, 100)).toBe(20);
    expect(routineStepBarPerArmFromEntry(50, 'LB', 20, 100)).toBe(25);
    // No weight yet (AUTO): converted.
    expect(routineStepBarPerArmFromEntry(18, 'KG', null, 100)).toBe(perArmFromShown(18, 'KG', true, storedBarPerArmLimits(100)));
    expect(companion).toContain(
      'routineStepBarPerArmFromEntry(val, draft.unit, item && !item.autoWeight ? item.targetWeightLb : null)'
    );
  });

  it('PR cards classify from the catalog first, else from the move the record kept (CodeRabbit #380)', () => {
    expect(companion).toContain('const bar = isBarExerciseId(exercises, pr.exerciseId, pr.exercise);');
    expect(companion).not.toContain('const bar = isBarMove(pr.exercise);');
  });

  it('SAFETY bar entries and steps stay on the 0.5 lb grid under an off-grid machine top (CodeRabbit #380)', () => {
    const top = { minLb: 5, maxLb: 60.3 };
    expect(onGrid(top)).toEqual({ minLb: 5, maxLb: 60 });
    expect(onGrid({ minLb: 5, maxLb: 100 })).toEqual({ minLb: 5, maxLb: 100 });
    expect(perArmFromShown(200, 'LB', true, top)).toBe(60);
    for (const total of sweep(1, 200, 0.5)) {
      const perArm = perArmFromShown(total, 'LB', true, top);
      expect(perArm * 2).toBe(Math.round(perArm * 2));
      expect(perArm).toBeLessThanOrEqual(60.3);
    }
    for (const kg of sweep(0.5, 90, 0.5)) {
      const perArm = perArmFromShown(kg, 'KG', true, top);
      expect(perArm * 2).toBe(Math.round(perArm * 2));
    }
    // Steps: at the grid's top an up press stays; above it (an older 60.3) any press comes down onto the grid.
    expect(stepPerArm(60, 1, 'LB', true, top)).toBe(60);
    expect(stepPerArm(60.3, 1, 'LB', true, top)).toBe(60);
    const down = stepPerArm(60.3, -1, 'LB', true, top);
    expect(down).toBeLessThan(60.3);
    expect(down * 2).toBe(Math.round(down * 2));
    for (const start of sweep(5, 60, 0.5)) {
      for (const d of [1, 5, -1, -5]) {
        const next = stepPerArm(start, d, 'LB', true, top);
        expect(next * 2).toBe(Math.round(next * 2));
        expect(next).toBeLessThanOrEqual(60);
        if (d > 0) expect(next).toBeGreaterThanOrEqual(start);
        else expect(next).toBeLessThanOrEqual(start);
      }
    }
    // The step keeps an untouched weight as it was (the unchanged-weight exception).
    expect(routineStepBarPerArmFromEntry(120.6, 'LB', 60.3, 60.3)).toBe(60.3);
  });

  it("SAFETY a stored bar weight (a routine step) is held to the machine's bar total", () => {
    // No /health reply (model unknown): a Tonal 1's 100 lb per cable, 200 total.
    setMachineMaxFromHealth({});
    expect(storedBarPerArmLimits()).toEqual({ minLb: 5, maxLb: 100 });
    expect(perArmFromShown(240, 'LB', true, storedBarPerArmLimits())).toBe(100);
    expect(perArmFromShown(180, 'LB', true, storedBarPerArmLimits())).toBe(90);
    // A Tonal 1 that reports its model: the same.
    setMachineMaxFromHealth({ maximum_resistance_lb: 100, model_max_per_cable_lb: 100 });
    try {
      expect(storedBarPerArmLimits()).toEqual({ minLb: 5, maxLb: 100 });
      // A Tonal 2: 125 per arm, 250 total, never past it.
      setMachineMaxFromHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: 125 });
      expect(storedBarPerArmLimits()).toEqual({ minLb: 5, maxLb: 125 });
      expect(perArmFromShown(240, 'LB', true, storedBarPerArmLimits())).toBe(120);
      expect(perArmFromShown(300, 'LB', true, storedBarPerArmLimits())).toBe(125);
      // An owner's lower top (60 lb per cable): 120 total.
      setMachineMaxFromHealth({ maximum_resistance_lb: 60, model_max_per_cable_lb: 125 });
      expect(storedBarPerArmLimits()).toEqual({ minLb: 5, maxLb: 60 });
    } finally {
      setMachineMaxFromHealth({});
    }
    // Any machine top given directly: never past the stored range's 200 or the 125 lb ceiling.
    expect(storedBarPerArmLimits(200)).toEqual({ minLb: 5, maxLb: 125 });
  });
});
