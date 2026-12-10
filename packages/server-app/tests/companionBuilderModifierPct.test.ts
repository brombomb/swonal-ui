import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  lowerRoutineModifierPct as lower,
  raiseRoutineModifierPct as raise,
  routineModifierPctForModeChange as change,
  routineModifierPctShown as shown,
  routineModifierPctSteps as steps,
} from '../src/client/src/utils/units';
import { EXPERIMENTAL_DYNAMIC_MODES } from '../src/client/src/types';

// The Companion routine builder's modifier %: the step's saved % is what it shows and steps from, a mode change
// falls back to the mode's default only when the step had no %, and the choices follow the kiosk's per-mode range
// (5-60, Chains on to 100).
const EXPERIMENTAL_IDS = EXPERIMENTAL_DYNAMIC_MODES.map((m) => m.id);
const SIXTY_CAP_MODES = ['eccentric', 'smart_flex', ...EXPERIMENTAL_IDS];
const NO_MODIFIER_MODES = ['standard', 'spotter', 'burnout'];

describe('Companion builder: modifier % choices', () => {
  it('offers 5 to 60 by 5 for Eccentric, Smart Flex and the experimental modes', () => {
    for (const mode of SIXTY_CAP_MODES) {
      expect(steps(mode), mode).toEqual([5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60]);
    }
  });

  it('offers Chains on past 60 in steps of 10 up to 100, never 65/75/85/95', () => {
    expect(steps('chains')).toEqual([5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 70, 80, 90, 100]);
    const reached: number[] = [];
    let pct: number | null = 0;
    while ((pct = raise('chains', pct)) !== null) reached.push(pct);
    expect(reached).toEqual(steps('chains'));
  });

  it('offers no % for modes without a modifier', () => {
    for (const mode of NO_MODIFIER_MODES) {
      expect(steps(mode), mode).toEqual([]);
      expect(raise(mode, 25), mode).toBeNull();
      expect(lower(mode, 25), mode).toBeNull();
    }
  });
});

describe('Companion builder: + and - step from the saved %', () => {
  it('raises a saved 0% to 5%, not 30%', () => {
    expect(raise('eccentric', 0)).toBe(5);
    expect(raise('bell_eccentric', 0)).toBe(5);
  });

  it('has nothing below a saved 0% or 5%', () => {
    expect(lower('eccentric', 0)).toBeNull();
    expect(lower('chains', 5)).toBeNull();
  });

  it('steps by 5 up to 60 and stops at the mode cap', () => {
    expect(raise('smart_flex', 25)).toBe(30);
    expect(lower('smart_flex', 25)).toBe(20);
    expect(raise('smart_flex', 60)).toBeNull();
    expect(raise('chains', 60)).toBe(70);
    expect(lower('chains', 70)).toBe(60);
    expect(raise('chains', 100)).toBeNull();
    expect(lower('chains', 100)).toBe(90);
  });

  it('moves a value off the grid to the nearest choice in that direction', () => {
    expect(raise('chains', 65)).toBe(70);
    expect(lower('chains', 65)).toBe(60);
    expect(raise('eccentric', 12)).toBe(15);
    expect(lower('eccentric', 12)).toBe(10);
    // Saved above the mode's cap by another client (the motor gets 60): - comes back into range, + has nothing.
    expect(lower('eccentric', 80)).toBe(60);
    expect(raise('eccentric', 80)).toBeNull();
  });
});

describe('Companion builder: stored % that is not a whole number from 0 up', () => {
  it('shows it as a whole number, 0 or more', () => {
    expect(shown(35)).toBe(35);
    expect(shown(0)).toBe(0);
    expect(shown(12.4)).toBe(12);
    expect(shown(-5)).toBe(0);
    expect(shown(Number.NaN)).toBe(0);
  });

  it('steps from that shown value', () => {
    expect(raise('eccentric', Number.NaN)).toBe(5);
    expect(lower('chains', -5)).toBeNull();
    expect(raise('chains', 62.4)).toBe(70);
    expect(lower('chains', 62.4)).toBe(60);
  });

  it('treats it the same on a mode change', () => {
    expect(change('eccentric', Number.NaN)).toBe(25);
    expect(change('smart_flex', -10)).toBe(25);
    expect(change('perturbation', 80)).toBe(60);
    expect(change('chains', 37.6)).toBe(38);
  });
});

describe('Companion builder: % on a mode change', () => {
  it('keeps the step\'s own % in the new mode', () => {
    expect(change('smart_flex', 40)).toBe(40);
    expect(change('chains', 10)).toBe(10);
    expect(change('perturbation', 35)).toBe(35);
  });

  it('brings it within the new mode\'s range', () => {
    expect(change('eccentric', 80)).toBe(60);
    expect(change('chains', 3)).toBe(5);
  });

  it('uses the mode default only when the step had no %', () => {
    expect(change('eccentric', 0)).toBe(25);
    expect(change('reverse_chains', 0)).toBe(25);
  });

  it('clears the % for modes without a modifier', () => {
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
    expect(view).toContain('+{routineModifierPctShown(modifierPct)}%');
    expect(view).toContain('lowerRoutineModifierPct(mode, modifierPct)');
    expect(view).toContain('raiseRoutineModifierPct(mode, modifierPct)');
    expect(view).toMatch(/<RoutineModifierPctRow\s+mode=\{item\.mode\}\s+modifierPct=\{item\.modifierPct\}/);
  });

  it('keeps the step\'s % on a mode change', () => {
    expect(view).not.toMatch(/modifierPct: modeSupportsModifier\(m\) \? 25 : 0/);
    expect(view).toContain('modifierPct: routineModifierPctForModeChange(m, item.modifierPct)');
  });
});
