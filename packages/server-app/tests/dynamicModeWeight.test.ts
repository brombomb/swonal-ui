import { describe, expect, it } from 'vitest';
import type { DynamicMode } from '../src/client/src/types';
import { dynamicModeDefaultPct, safeBaseWeightLb } from '../src/client/src/utils/units';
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

describe('dynamicModeDefaultPct', () => {
  it('starts smart_flex at 25% like eccentric and chains', () => {
    expect(dynamicModeDefaultPct('smart_flex')).toBe(25);
    expect(dynamicModeDefaultPct('eccentric')).toBe(25);
    expect(dynamicModeDefaultPct('chains')).toBe(25);
    expect(dynamicModeDefaultPct('standard')).toBe(0);
    expect(dynamicModeDefaultPct('spotter')).toBe(0);
  });

  it('is what the voice coach uses when it switches to Smart Flex', () => {
    const calls: Array<[DynamicMode, number | undefined]> = [];
    const h: VoiceActionHandlers = {
      currentWeightLb: 45,
      activeUnit: 'LB',
      exercises: [],
      setTargetWeight: () => {},
      setWeightEnabled: () => {},
      toggleWeight: () => {},
      setWeightMode: (mode, pct) => {
        calls.push([mode, pct]);
      },
      stepRoutine: () => {},
      selectExercise: () => {},
      skipRest: () => {},
      completeSet: () => 'logged',
    };
    executeCoachSuggestedAction({ type: 'set_mode', mode: 'SMART_FLEX', label: 'Switch to Smart Flex Mode' }, h);
    expect(calls).toEqual([['smart_flex', 25]]);
  });
});
