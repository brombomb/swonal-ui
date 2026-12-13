import { describe, expect, it } from 'vitest';
import type { DynamicMode } from '../src/client/src/types';
import { dynamicModeDefaultPct, effectiveModifierPct, safeBaseWeightLb, setWeightCommand } from '../src/client/src/utils/units';
import { coachModePick } from '../src/client/src/utils/modePicks';
import { executeCoachSuggestedAction, type VoiceActionHandlers } from '../src/client/src/utils/voiceCommands';

describe('safeBaseWeightLb (companion setWeight)', () => {
  it('lowers the base weight so smart_flex stays within 200 lb, like eccentric and chains', () => {
    // 180 lb + 25% = 225 lb: the daemon refuses that, so the base drops to 160 (160 x 1.25 = 200).
    expect(safeBaseWeightLb(180, 'smart_flex', 25)).toBe(160);
    expect(safeBaseWeightLb(180, 'eccentric', 25)).toBe(160);
    expect(safeBaseWeightLb(180, 'chains', 25)).toBe(160);
    // 199 lb + 60% rounds down to the half pound: 200 / 1.6 = 125.
    expect(safeBaseWeightLb(199, 'smart_flex', 60)).toBe(125);
  });

  it('leaves loads that already fit, and modes without an added percentage, alone', () => {
    expect(safeBaseWeightLb(100, 'smart_flex', 25)).toBe(100);
    expect(safeBaseWeightLb(180, 'standard', 25)).toBe(180);
    expect(safeBaseWeightLb(180, 'spotter', 25)).toBe(180);
    expect(safeBaseWeightLb(180, 'burnout', 25)).toBe(180);
  });

  it('keeps the base within 5-200 lb on half-pound steps', () => {
    expect(safeBaseWeightLb(2, 'standard', 0)).toBe(5);
    expect(safeBaseWeightLb(250, 'standard', 0)).toBe(200);
    expect(safeBaseWeightLb(50.3, 'smart_flex', 25)).toBe(50.5);
  });
});

describe('setWeightCommand (what the companion sends)', () => {
  it('sizes the base with the effective modifier and sends that modifier, like the kiosk', () => {
    // Smart Flex and Eccentric use at most 60%: 150 lb at 80% is 150 x 1.6 = 240, so the base is 125 (125 x 1.6 = 200).
    // Sizing it with 80% gave 111 lb, which the kiosk then kept at 60%: 14 lb less than it gives.
    expect(setWeightCommand(150, 'smart_flex', 80)).toEqual({ weight_lb: 125, modifier_pct: 60 });
    expect(setWeightCommand(150, 'eccentric', 80)).toEqual({ weight_lb: 125, modifier_pct: 60 });
    // Chains goes to 100%.
    expect(setWeightCommand(150, 'chains', 80)).toEqual({ weight_lb: 111, modifier_pct: 80 });
    expect(setWeightCommand(180, 'smart_flex', 25)).toEqual({ weight_lb: 160, modifier_pct: 25 });
  });

  it('sends 0% for modes without an added percentage, and keeps the total within 200 lb', () => {
    expect(setWeightCommand(180, 'standard', 25)).toEqual({ weight_lb: 180, modifier_pct: 0 });
    expect(setWeightCommand(180, 'burnout', 40)).toEqual({ weight_lb: 180, modifier_pct: 0 });
    expect(setWeightCommand(180, 'spotter', 40)).toEqual({ weight_lb: 180, modifier_pct: 0 });
    for (const mode of ['eccentric', 'chains', 'smart_flex']) {
      for (const pct of [0, 25, 60, 80, 100, 150, -10]) {
        const c = setWeightCommand(200, mode, pct);
        expect(c.weight_lb * (1 + c.modifier_pct / 100)).toBeLessThanOrEqual(200);
        expect(c.modifier_pct).toBe(effectiveModifierPct(mode, pct));
      }
    }
  });

  it('clamps the modifier per mode like the kiosk Units.effectiveModifierPct', () => {
    expect(effectiveModifierPct('smart_flex', 80)).toBe(60);
    expect(effectiveModifierPct('eccentric', 61)).toBe(60);
    expect(effectiveModifierPct('chains', 120)).toBe(100);
    expect(effectiveModifierPct('chains', -5)).toBe(0);
    expect(effectiveModifierPct('spotter', 25)).toBe(0);
    expect(effectiveModifierPct('smart_flex', Number.NaN)).toBe(0);
  });
});

describe('dynamicModeDefaultPct', () => {
  it('starts smart_flex at 25% like eccentric and chains', () => {
    expect(dynamicModeDefaultPct('smart_flex')).toBe(25);
    expect(dynamicModeDefaultPct('eccentric')).toBe(25);
    expect(dynamicModeDefaultPct('chains')).toBe(25);
    expect(dynamicModeDefaultPct('standard')).toBe(0);
    expect(dynamicModeDefaultPct('spotter')).toBe(0);
  });

  it('is what the voice coach uses when it switches to Smart Flex', () => {
    const calls: DynamicMode[] = [];
    const h: VoiceActionHandlers = {
      currentWeightLb: 45,
      activeUnit: 'LB',
      exercises: [],
      setTargetWeight: () => {},
      setWeightEnabled: () => {},
      toggleWeight: () => {},
      setWeightMode: (mode) => {
        calls.push(mode);
        return null;
      },
      stepRoutine: () => {},
      selectExercise: () => {},
      skipRest: () => {},
      completeSet: () => 'logged',
    };
    executeCoachSuggestedAction({ type: 'set_mode', mode: 'SMART_FLEX', label: 'Switch to Smart Flex Mode' }, h);
    expect(calls).toEqual(['smart_flex']);
    // setWeightMode sends the mode's default % (utils/modePicks).
    expect(coachModePick('standard', 0, 'smart_flex', true)).toEqual({ mode: 'smart_flex', modifierPct: 25 });
  });
});
