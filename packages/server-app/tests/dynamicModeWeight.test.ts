import { describe, expect, it } from 'vitest';
import { dynamicModeDefaultPct, effectiveModifierPct, safeBaseWeightLb, setWeightCommand } from '../src/client/src/utils/units';
import { coachModePick, type ModePick } from '../src/client/src/utils/modePicks';
import { executeCoachSuggestedAction, type VoiceActionHandlers } from '../src/client/src/utils/voiceCommands';

// At the web client's default top, a Tonal 1's 100 lb per cable (machineWeightLimits.test.ts covers the others).
describe('safeBaseWeightLb (companion setWeight)', () => {
  it("keeps the lifter's base whatever the mode adds: the mode's % is trimmed instead (cappedModifierPct)", () => {
    // 90 lb + 25% = 112.5 lb is over a Tonal 1's top, but the base stays 90 (stock's q() rule).
    expect(safeBaseWeightLb(90, 'smart_flex', 25)).toBe(90);
    expect(safeBaseWeightLb(90, 'eccentric', 25)).toBe(90);
    expect(safeBaseWeightLb(90, 'chains', 25)).toBe(90);
    expect(safeBaseWeightLb(99, 'smart_flex', 60)).toBe(99);
  });

  it('leaves loads that already fit, and modes without an added percentage, alone', () => {
    expect(safeBaseWeightLb(80, 'smart_flex', 25)).toBe(80);
    expect(safeBaseWeightLb(90, 'standard', 25)).toBe(90);
    expect(safeBaseWeightLb(90, 'spotter', 25)).toBe(90);
    expect(safeBaseWeightLb(90, 'burnout', 25)).toBe(90);
  });

  it('keeps the base within 5-100 lb on half-pound steps', () => {
    expect(safeBaseWeightLb(2, 'standard', 0)).toBe(5);
    expect(safeBaseWeightLb(250, 'standard', 0)).toBe(100);
    expect(safeBaseWeightLb(250, 'eccentric', 60)).toBe(100);
    expect(safeBaseWeightLb(50.3, 'smart_flex', 25)).toBe(50.5);
  });
});

describe('setWeightCommand (what the companion sends)', () => {
  it('keeps the base and trims the effective modifier so the peak stays within the top, like the kiosk', () => {
    // Smart Flex and Eccentric use at most 60%; 75 lb x 1.6 = 120 is over 100, so the % is trimmed to 33
    // (75 x 1.33 = 99.75), the base stays 75.
    expect(setWeightCommand(75, 'smart_flex', 80)).toEqual({ weight_lb: 75, modifier_pct: 33 });
    expect(setWeightCommand(75, 'eccentric', 80)).toEqual({ weight_lb: 75, modifier_pct: 33 });
    // Chains goes to 100%, trimmed the same way.
    expect(setWeightCommand(75, 'chains', 80)).toEqual({ weight_lb: 75, modifier_pct: 33 });
    expect(setWeightCommand(90, 'smart_flex', 25)).toEqual({ weight_lb: 90, modifier_pct: 11 });
    // A load that fits goes out as asked, at the effective %.
    expect(setWeightCommand(62.5, 'eccentric', 60)).toEqual({ weight_lb: 62.5, modifier_pct: 60 });
    expect(setWeightCommand(50, 'smart_flex', 80)).toEqual({ weight_lb: 50, modifier_pct: 60 });
  });

  it('sends 0% for modes without an added percentage, and keeps the total within 100 lb per cable', () => {
    expect(setWeightCommand(90, 'standard', 25)).toEqual({ weight_lb: 90, modifier_pct: 0 });
    expect(setWeightCommand(90, 'burnout', 40)).toEqual({ weight_lb: 90, modifier_pct: 0 });
    expect(setWeightCommand(90, 'spotter', 40)).toEqual({ weight_lb: 90, modifier_pct: 0 });
    for (const mode of ['eccentric', 'chains', 'smart_flex']) {
      for (const pct of [0, 25, 60, 80, 100, 150, -10]) {
        for (const asked of [5, 40, 62.5, 75, 99.5, 200]) {
          const c = setWeightCommand(asked, mode, pct);
          expect(c.weight_lb).toBe(Math.min(100, Math.max(5, asked)));
          expect(c.weight_lb * (1 + c.modifier_pct / 100)).toBeLessThanOrEqual(100);
          expect(c.modifier_pct).toBeLessThanOrEqual(effectiveModifierPct(mode, pct));
          // The largest whole % that fits: one more would go over (or it is the full effective %).
          if (c.modifier_pct < effectiveModifierPct(mode, pct)) {
            expect(c.weight_lb * (1 + (c.modifier_pct + 1) / 100)).toBeGreaterThan(100);
          }
        }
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

  it('is what the voice coach sends when it switches to Smart Flex', () => {
    const sent: ModePick[] = [];
    const h: VoiceActionHandlers = {
      currentWeightLb: 45,
      activeUnit: 'LB',
      exercises: [],
      setTargetWeight: () => {},
      setWeightEnabled: () => {},
      toggleWeight: () => {},
      // As the hook does: the pick is made from the mode shown (Standard here).
      setWeightMode: (mode) => {
        const pick = coachModePick('standard', 0, mode, true);
        sent.push(pick);
        return pick;
      },
      stepRoutine: () => {},
      selectExercise: () => {},
      skipRest: () => {},
      completeSet: () => 'logged',
    };
    executeCoachSuggestedAction({ type: 'set_mode', mode: 'SMART_FLEX', label: 'Switch to Smart Flex Mode' }, h);
    expect(sent).toEqual([{ mode: 'smart_flex', modifierPct: 25 }]);
  });
});
