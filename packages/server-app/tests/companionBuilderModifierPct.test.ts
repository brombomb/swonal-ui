import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import * as units from '../src/client/src/utils/units';
import { EXPERIMENTAL_DYNAMIC_MODES } from '../src/client/src/types';

// The Companion routine builder's modifier %: the step's saved % is what it shows and steps from, a mode change
// falls back to the mode's default only when the step had no %, and the choices follow the kiosk's per-mode range
// (5-60, Chains on to 100). Helpers are looked up by name so a missing one fails its test rather than the file.
type PctHelper = (mode: string, pct: number) => number | null;
function helper(name: string): PctHelper {
  const fn = (units as unknown as Record<string, unknown>)[name];
  expect(typeof fn, `units.${name}`).toBe('function');
  return fn as PctHelper;
}

const EXPERIMENTAL_IDS = EXPERIMENTAL_DYNAMIC_MODES.map((m) => m.id);
const SIXTY_CAP_MODES = ['eccentric', 'smart_flex', ...EXPERIMENTAL_IDS];
const NO_MODIFIER_MODES = ['standard', 'spotter', 'burnout'];

describe('Companion builder: modifier % choices', () => {
  it('offers 5 to 60 by 5 for Eccentric, Smart Flex and the experimental modes', () => {
    const steps = helper('routineModifierPctSteps') as unknown as (mode: string) => number[];
    for (const mode of SIXTY_CAP_MODES) {
      expect(steps(mode), mode).toEqual([5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60]);
    }
  });

  it('offers Chains on past 60 in steps of 10 up to 100, never 65/75/85/95', () => {
    const steps = helper('routineModifierPctSteps') as unknown as (mode: string) => number[];
    expect(steps('chains')).toEqual([5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 70, 80, 90, 100]);
    const raise = helper('raiseRoutineModifierPct');
    const reached: number[] = [];
    let pct: number | null = 0;
    while ((pct = raise('chains', pct)) !== null) reached.push(pct);
    expect(reached).toEqual(steps('chains'));
  });

  it('offers no % for modes without a modifier', () => {
    const steps = helper('routineModifierPctSteps') as unknown as (mode: string) => number[];
    for (const mode of NO_MODIFIER_MODES) {
      expect(steps(mode), mode).toEqual([]);
      expect(helper('raiseRoutineModifierPct')(mode, 25), mode).toBeNull();
      expect(helper('lowerRoutineModifierPct')(mode, 25), mode).toBeNull();
    }
  });
});

describe('Companion builder: + and - step from the saved %', () => {
  it('raises a saved 0% to 5%, not 30%', () => {
    expect(helper('raiseRoutineModifierPct')('eccentric', 0)).toBe(5);
    expect(helper('raiseRoutineModifierPct')('bell_eccentric', 0)).toBe(5);
  });

  it('has nothing below a saved 0% or 5%', () => {
    expect(helper('lowerRoutineModifierPct')('eccentric', 0)).toBeNull();
    expect(helper('lowerRoutineModifierPct')('chains', 5)).toBeNull();
  });

  it('steps by 5 up to 60 and stops at the mode cap', () => {
    const raise = helper('raiseRoutineModifierPct');
    const lower = helper('lowerRoutineModifierPct');
    expect(raise('smart_flex', 25)).toBe(30);
    expect(lower('smart_flex', 25)).toBe(20);
    expect(raise('smart_flex', 60)).toBeNull();
    expect(raise('chains', 60)).toBe(70);
    expect(lower('chains', 70)).toBe(60);
    expect(raise('chains', 100)).toBeNull();
    expect(lower('chains', 100)).toBe(90);
  });

  it('moves a value off the grid to the nearest choice in that direction', () => {
    const raise = helper('raiseRoutineModifierPct');
    const lower = helper('lowerRoutineModifierPct');
    expect(raise('chains', 65)).toBe(70);
    expect(lower('chains', 65)).toBe(60);
    expect(raise('eccentric', 12)).toBe(15);
    expect(lower('eccentric', 12)).toBe(10);
    // Saved above the mode's cap by another client (the motor gets 60): - comes back into range, + has nothing.
    expect(lower('eccentric', 80)).toBe(60);
    expect(raise('eccentric', 80)).toBeNull();
  });
});

describe('Companion builder: % on a mode change', () => {
  it('keeps the step\'s own % in the new mode', () => {
    const change = helper('routineModifierPctForModeChange');
    expect(change('smart_flex', 40)).toBe(40);
    expect(change('chains', 10)).toBe(10);
    expect(change('perturbation', 35)).toBe(35);
  });

  it('brings it within the new mode\'s range', () => {
    const change = helper('routineModifierPctForModeChange');
    expect(change('eccentric', 80)).toBe(60);
    expect(change('chains', 3)).toBe(5);
  });

  it('uses the mode default only when the step had no %', () => {
    const change = helper('routineModifierPctForModeChange');
    expect(change('eccentric', 0)).toBe(25);
    expect(change('reverse_chains', 0)).toBe(25);
  });

  it('clears the % for modes without a modifier', () => {
    const change = helper('routineModifierPctForModeChange');
    for (const mode of NO_MODIFIER_MODES) expect(change(mode, 40), mode).toBe(0);
  });
});

describe('Companion builder wiring', () => {
  // No React test harness: pin the builder's use of the helpers from its source.
  const view = fs
    .readFileSync(path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'), 'utf8')
    .replace(/\r\n/g, '\n');

  it('never shows or steps from a made-up 25% in place of the saved one', () => {
    expect(view).not.toMatch(/modifierPct \|\| 25/);
    expect(view).toContain('+{Number.isFinite(modifierPct) ? modifierPct : 0}%');
    expect(view).toContain('lowerRoutineModifierPct(mode, modifierPct)');
    expect(view).toContain('raiseRoutineModifierPct(mode, modifierPct)');
    expect(view).toMatch(/<RoutineModifierPctRow\s+mode=\{item\.mode\}\s+modifierPct=\{item\.modifierPct\}/);
  });

  it('keeps the step\'s % on a mode change', () => {
    expect(view).not.toMatch(/modifierPct: modeSupportsModifier\(m\) \? 25 : 0/);
    expect(view).toContain('modifierPct: routineModifierPctForModeChange(m, item.modifierPct)');
  });
});
