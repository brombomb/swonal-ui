import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import * as serverCombos from '../src/server/modeCombos';
import * as clientCombos from '../src/client/src/utils/modeCombos';
import { EXPERIMENTAL_DYNAMIC_MODES, isExperimentalMode, modeSupportsModifier } from '../src/client/src/types';
import {
  cappedModifierPct,
  dynamicModeDefaultPct,
  effectiveModifierPct,
  liveModifierPctStep,
  maxModifierPctForMode,
  routineModifierPctForModeChange,
  routineModifierPctSteps,
  safeBaseWeightLb,
  setWeightCommand,
} from '../src/client/src/utils/units';
import * as serverUnits from '../src/server/utils/units';

const EXPERIMENTAL_IDS = EXPERIMENTAL_DYNAMIC_MODES.map((m) => m.id);
const SINGLE_MODES = ['standard', 'eccentric', 'chains', 'spotter', 'burnout', 'smart_flex'];

// The server's and the client's copies must give the same answers (the kiosk's ModeCombos follows the same rules).
describe.each([
  ['server', serverCombos],
  ['client', clientCombos],
])('modeCombos (%s)', (_name, combos) => {
  it('lists exactly the six canonical combined modes', () => {
    expect([...combos.COMPOSITE_MODES]).toEqual([
      'eccentric+spotter',
      'eccentric+burnout',
      'chains+spotter',
      'chains+burnout',
      'smart_flex+spotter',
      'smart_flex+burnout',
    ]);
    expect([...combos.WEIGHT_MODES]).toEqual(['standard', 'eccentric', 'chains', 'smart_flex']);
    expect([...combos.ASSISTS]).toEqual(['spotter', 'burnout']);
  });

  it('splits a combined mode into its weight and assistive parts, in any case', () => {
    expect(combos.weightPart('chains+burnout')).toBe('chains');
    expect(combos.assistPart('chains+burnout')).toBe('burnout');
    expect(combos.weightPart('SMART_FLEX+Spotter')).toBe('smart_flex');
    expect(combos.assistPart('SMART_FLEX+Spotter')).toBe('spotter');
    expect(combos.isComposite('Eccentric+Burnout')).toBe(true);
  });

  it('reads legacy spotter and burnout as Standard with that assist', () => {
    expect(combos.weightPart('spotter')).toBe('standard');
    expect(combos.assistPart('spotter')).toBe('spotter');
    expect(combos.weightPart('BURNOUT')).toBe('standard');
    expect(combos.assistPart('BURNOUT')).toBe('burnout');
    expect(combos.isComposite('spotter')).toBe(false);
  });

  it('leaves single weight, experimental and unknown modes as they are', () => {
    for (const mode of ['standard', 'eccentric', 'chains', 'smart_flex', ...EXPERIMENTAL_IDS, 'not_a_mode']) {
      expect(combos.weightPart(mode), mode).toBe(mode);
      expect(combos.assistPart(mode), mode).toBeNull();
      expect(combos.isComposite(mode), mode).toBe(false);
    }
    expect(combos.weightPart('Chains_Eccentric')).toBe('chains_eccentric');
  });

  it('treats near misses as unknown modes, not as combined ones', () => {
    for (const mode of [
      'standard+spotter',
      'burnout+chains',
      'spotter+burnout',
      'chains+eccentric',
      'bell_eccentric+spotter',
      'chains+burnout+spotter',
      'chains + burnout',
      'chains+',
    ]) {
      expect(combos.isComposite(mode), mode).toBe(false);
      expect(combos.assistPart(mode), mode).toBeNull();
      expect(combos.weightPart(mode), mode).toBe(mode);
    }
  });

  it('composes canonical strings, writing Standard with an assist as the assist alone', () => {
    expect(combos.compose('chains', 'burnout')).toBe('chains+burnout');
    expect(combos.compose('SMART_FLEX', 'Spotter')).toBe('smart_flex+spotter');
    expect(combos.compose('standard', 'spotter')).toBe('spotter');
    expect(combos.compose('standard', 'burnout')).toBe('burnout');
    expect(combos.compose('eccentric', null)).toBe('eccentric');
    expect(combos.compose('Bell_Eccentric')).toBe('bell_eccentric');
  });

  it('round-trips every single and combined mode through its parts', () => {
    for (const mode of [...SINGLE_MODES, ...combos.COMPOSITE_MODES]) {
      expect(combos.compose(combos.weightPart(mode), combos.assistPart(mode)), mode).toBe(mode);
    }
  });

  it('refuses to combine an experimental mode, two assists, or unknown parts', () => {
    for (const weight of EXPERIMENTAL_IDS) {
      expect(() => combos.compose(weight, 'spotter'), weight).toThrow(/Cannot combine/);
    }
    expect(() => combos.compose('spotter', 'burnout')).toThrow(/Cannot combine/);
    expect(() => combos.compose('chains', 'eccentric')).toThrow(/Cannot combine/);
    expect(() => combos.compose('not_a_mode', 'burnout')).toThrow(/Cannot combine/);
  });

  it('labels combined and single modes', () => {
    expect(combos.label('chains+burnout')).toBe('Chains + Burnout');
    expect(combos.label('smart_flex+spotter')).toBe('Smart Flex + Spotter');
    expect(combos.label('eccentric+burnout')).toBe('Eccentric + Burnout');
    expect(combos.label('spotter')).toBe('Spotter');
    expect(combos.label('smart_flex')).toBe('Smart Flex');
    expect(combos.label('standard')).toBe('Standard');
    expect(combos.label('bell_eccentric')).toBe('bell_eccentric');
  });

  it('reads a value that is not a string as no mode instead of throwing', () => {
    const missing = undefined as unknown as string;
    expect(combos.weightPart(missing)).toBe('');
    expect(combos.assistPart(missing)).toBeNull();
    expect(combos.isComposite(missing)).toBe(false);
    expect(combos.label(missing)).toBe('');
  });
});

describe('client mode helpers read a combined mode by its weight part', () => {
  it('a combined mode takes a modifier only when its weight mode does', () => {
    expect(modeSupportsModifier('chains+burnout')).toBe(true);
    expect(modeSupportsModifier('eccentric+spotter')).toBe(true);
    expect(modeSupportsModifier('smart_flex+burnout')).toBe(true);
    expect(isExperimentalMode('chains+burnout')).toBe(false);
  });

  it('uses the weight mode modifier range, default and base sizing', () => {
    expect(maxModifierPctForMode('chains+burnout')).toBe(100);
    expect(maxModifierPctForMode('eccentric+spotter')).toBe(60);
    expect(maxModifierPctForMode('smart_flex+burnout')).toBe(60);
    expect(dynamicModeDefaultPct('chains+spotter')).toBe(25);
    expect(effectiveModifierPct('chains+burnout', 80)).toBe(80);
    expect(effectiveModifierPct('eccentric+burnout', 80)).toBe(60);
    // 150 lb at +60% would peak at 240 lb per cable: as for Eccentric alone, the base is capped at the default
    // 100 lb and the extra trimmed (to 0 there); 70 lb keeps 42%.
    expect(safeBaseWeightLb(150, 'eccentric+spotter', 60)).toBe(safeBaseWeightLb(150, 'eccentric', 60));
    expect(safeBaseWeightLb(150, 'eccentric+spotter', 60)).toBe(100);
    expect(setWeightCommand(150, 'eccentric+spotter', 60)).toEqual({ weight_lb: 100, modifier_pct: 0 });
    expect(setWeightCommand(70, 'eccentric+spotter', 60)).toEqual(setWeightCommand(70, 'eccentric', 60));
    expect(setWeightCommand(70, 'eccentric+spotter', 60)).toEqual({ weight_lb: 70, modifier_pct: 42 });
    expect(setWeightCommand(150, 'chains+burnout', 50)).toEqual(setWeightCommand(150, 'chains', 50));
    expect(setWeightCommand(60, 'chains+burnout', 100)).toEqual({ weight_lb: 60, modifier_pct: 66 });
    expect(routineModifierPctSteps('chains+burnout')).toEqual(routineModifierPctSteps('chains'));
    expect(routineModifierPctForModeChange('eccentric+burnout', 80)).toBe(60);
    expect(routineModifierPctForModeChange('smart_flex+spotter', 0)).toBe(25);
  });

  it('gives every existing mode the same answers as before', () => {
    const before: Record<string, { supports: boolean; max: number; def: number }> = {
      standard: { supports: false, max: 0, def: 0 },
      eccentric: { supports: true, max: 60, def: 25 },
      chains: { supports: true, max: 100, def: 25 },
      spotter: { supports: false, max: 0, def: 0 },
      burnout: { supports: false, max: 0, def: 0 },
      smart_flex: { supports: true, max: 60, def: 25 },
      ...Object.fromEntries(EXPERIMENTAL_IDS.map((id) => [id, { supports: true, max: 60, def: 25 }])),
    };
    for (const [mode, expected] of Object.entries(before)) {
      expect(modeSupportsModifier(mode), mode).toBe(expected.supports);
      expect(maxModifierPctForMode(mode), mode).toBe(expected.max);
      expect(dynamicModeDefaultPct(mode), mode).toBe(expected.def);
      expect(isExperimentalMode(mode), mode).toBe(EXPERIMENTAL_IDS.includes(mode as (typeof EXPERIMENTAL_IDS)[number]));
    }
  });

  it('reads modes in any case, as the kiosk does, and a missing mode (an older payload) as none', () => {
    expect(maxModifierPctForMode('CHAINS+BURNOUT')).toBe(100);
    expect(modeSupportsModifier('Eccentric')).toBe(true);
    const missing = undefined as unknown as string;
    expect(modeSupportsModifier(missing)).toBe(false);
    expect(maxModifierPctForMode(missing)).toBe(0);
  });
});

describe("server units (Work-In partner load) read a combined mode by its weight part", () => {
  it('sizes a combined mode as its weight mode', () => {
    expect(serverUnits.effectiveModifierPct('chains+burnout', 80)).toBe(80);
    expect(serverUnits.effectiveModifierPct('eccentric+spotter', 80)).toBe(60);
    expect(serverUnits.effectiveModifierPct('smart_flex+burnout', 80)).toBe(60);
    expect(serverUnits.safeBaseWeightLb(180, 'chains+burnout', 50)).toBe(serverUnits.safeBaseWeightLb(180, 'chains', 50));
    expect(serverUnits.cappedModifierPct(60, 'chains+burnout', 100)).toBe(serverUnits.cappedModifierPct(60, 'chains', 100));
    expect(serverUnits.cappedModifierPct(60, 'chains+burnout', 100)).toBe(66);
    expect(serverUnits.isExperimentalSetMode('chains+burnout')).toBe(false);
  });

  it('gives every existing mode the same % as before, and the same answers as the client', () => {
    // main's rule before combined modes: Chains 0-100, the other load-adding modes 0-60, the rest 0.
    const before = (mode: string, pct: number) =>
      mode === 'chains'
        ? Math.min(100, Math.max(0, pct))
        : ['eccentric', 'smart_flex', ...EXPERIMENTAL_IDS].includes(mode)
          ? Math.min(60, Math.max(0, pct))
          : 0;
    for (const mode of [...SINGLE_MODES, ...EXPERIMENTAL_IDS]) {
      for (const pct of [-5, 0, 25, 60, 80, 120]) {
        expect(serverUnits.effectiveModifierPct(mode, pct), `${mode} ${pct}`).toBe(before(mode, pct));
      }
    }
    for (const mode of [...SINGLE_MODES, ...EXPERIMENTAL_IDS, ...serverCombos.COMPOSITE_MODES]) {
      expect(serverUnits.effectiveModifierPct(mode, 80), mode).toBe(effectiveModifierPct(mode, 80));
      // The same rule at the same top: both follow the machine (a Tonal 1's 100 lb until /health says otherwise).
      expect(serverUnits.safeBaseWeightLb(190, mode, 80), mode).toBe(safeBaseWeightLb(190, mode, 80));
      expect(serverUnits.safeBaseWeightLb(190, mode, 80, 125), mode).toBe(safeBaseWeightLb(190, mode, 80, 125));
      for (const base of [5, 60, 62.5, 70, 80, 99.5, 100, 125]) {
        for (const top of [100, 125]) {
          if (base > top) continue;
          expect(serverUnits.cappedModifierPct(base, mode, 80, top), `${mode} ${base} ${top}`).toBe(
            cappedModifierPct(base, mode, 80, top)
          );
        }
      }
    }
  });
});

describe('Companion live Extra Load -5% / +5%', () => {
  it('steps a combined Chains mode within the Chains range', () => {
    expect(liveModifierPctStep('chains+burnout', 80, 5)).toBe(85);
    expect(liveModifierPctStep('chains+burnout', 80, -5)).toBe(75);
    expect(liveModifierPctStep('chains+spotter', 100, 5)).toBeNull();
    expect(liveModifierPctStep('eccentric+burnout', 60, 5)).toBeNull();
    expect(liveModifierPctStep('smart_flex+spotter', 5, -5)).toBeNull();
  });

  it('never steps a mode without a modifier, or a % that is not a number', () => {
    for (const mode of ['standard', 'spotter', 'burnout', 'not_a_mode']) {
      expect(liveModifierPctStep(mode, 0, 5), mode).toBeNull();
    }
    expect(liveModifierPctStep('chains', Number.NaN, 5)).toBeNull();
    expect(liveModifierPctStep('chains+burnout', Number.NaN, -5)).toBeNull();
  });

  it('gives every existing mode with a modifier the same steps as before', () => {
    // The Companion's buttons before combined modes, as written there (null = the early return).
    const before = (mode: string, cur: number, delta: number): number | null => {
      const maxPct = mode === 'chains' ? 100 : 60;
      const nextPct = Math.max(5, Math.min(maxPct, cur + delta));
      if (delta < 0 && nextPct >= cur) return null;
      if (delta > 0 && nextPct <= cur) return null;
      return nextPct;
    };
    const modes = ['eccentric', 'chains', 'smart_flex', ...EXPERIMENTAL_IDS];
    const currents = [0, 3, 5, 10, 55, 58, 60, 62, 65, 95, 100, 105];
    for (const mode of modes) {
      for (const cur of currents) {
        for (const delta of [-5, 5]) {
          expect(liveModifierPctStep(mode, cur, delta), `${mode} ${cur} ${delta}`).toBe(before(mode, cur, delta));
        }
      }
    }
  });

  it('is what both CompanionView buttons use', () => {
    const view = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'), 'utf8')
      .replace(/\r\n/g, '\n');
    expect(view).toContain('liveModifierPctStep(telemetry.profile_mode, telemetry.modifier_pct, -5)');
    expect(view).toContain('liveModifierPctStep(telemetry.profile_mode, telemetry.modifier_pct, 5)');
    expect(view).not.toContain("telemetry.profile_mode === 'chains' ? 100 : 60");
  });
});
