import { describe, expect, it } from 'vitest';
import {
  iconKeyForPart,
  reduceModeFanoutState,
  resolveCollapsedModeIcons,
} from '../src/client/src/utils/modeIcons';
import {
  DEFAULT_WORKOUT_SCREEN,
  isCompactModeIcons,
  withCardMode,
  withCompactModeIcons,
} from '../src/client/src/utils/workoutScreen';
import { parseScreenPrefs } from '../src/server/utils/screenPrefs';

describe('Monotone lift mode icon resolution', () => {
  it('maps single weight modes to their single monotone icon', () => {
    expect(resolveCollapsedModeIcons('standard', 0)).toEqual({
      icons: ['standard'],
      modifierBadge: null,
      label: 'Standard',
      ariaLabel: 'Lift mode: Standard. Tap to change',
    });
    expect(resolveCollapsedModeIcons('eccentric', 20)).toEqual({
      icons: ['eccentric'],
      modifierBadge: '+20%',
      label: 'Eccentric',
      ariaLabel: 'Lift mode: Eccentric (+20%). Tap to change',
    });
    expect(resolveCollapsedModeIcons('chains', 15)).toEqual({
      icons: ['chains'],
      modifierBadge: '+15%',
      label: 'Chains',
      ariaLabel: 'Lift mode: Chains (+15%). Tap to change',
    });
    expect(resolveCollapsedModeIcons('smart_flex', 0)).toEqual({
      icons: ['smart_flex'],
      modifierBadge: null,
      label: 'Smart Flex',
      ariaLabel: 'Lift mode: Smart Flex. Tap to change',
    });
  });

  it('shows only the assist icon for Standard + Spotter or Standard + Burnout', () => {
    expect(resolveCollapsedModeIcons('spotter', 0)).toEqual({
      icons: ['spotter'],
      modifierBadge: null,
      label: 'Spotter',
      ariaLabel: 'Lift mode: Spotter. Tap to change',
    });
    expect(resolveCollapsedModeIcons('burnout', 0)).toEqual({
      icons: ['burnout'],
      modifierBadge: null,
      label: 'Burnout',
      ariaLabel: 'Lift mode: Burnout. Tap to change',
    });
  });

  it('shows [weightIcon, assistIcon] for combined weight+assist modes', () => {
    expect(resolveCollapsedModeIcons('chains+burnout', 25)).toEqual({
      icons: ['chains', 'burnout'],
      modifierBadge: '+25%',
      label: 'Chains + Burnout',
      ariaLabel: 'Lift mode: Chains + Burnout (+25%). Tap to change',
    });
    expect(resolveCollapsedModeIcons('ECCENTRIC+SPOTTER', 20)).toEqual({
      icons: ['eccentric', 'spotter'],
      modifierBadge: '+20%',
      label: 'Eccentric + Spotter',
      ariaLabel: 'Lift mode: Eccentric + Spotter (+20%). Tap to change',
    });
    expect(resolveCollapsedModeIcons('smart_flex+spotter', 0)).toEqual({
      icons: ['smart_flex', 'spotter'],
      modifierBadge: null,
      label: 'Smart Flex + Spotter',
      ariaLabel: 'Lift mode: Smart Flex + Spotter. Tap to change',
    });
  });

  it('maps experimental and unknown modes to the experimental monotone icon', () => {
    expect(resolveCollapsedModeIcons('bell_eccentric', 15).icons).toEqual(['experimental']);
    expect(resolveCollapsedModeIcons('bell_eccentric', 15).modifierBadge).toBe('+15%');
    expect(resolveCollapsedModeIcons('eccentric_reduction', 20).modifierBadge).toBe('-20%');
    expect(iconKeyForPart('unknown_mode')).toBe('experimental');
  });
});

describe('Mode fan-out state transitions & hardware safety', () => {
  it('toggles cleanly when weight is off and collapses on selection, outside click, or dismiss', () => {
    expect(reduceModeFanoutState(false, 'toggle', false)).toBe(true);
    expect(reduceModeFanoutState(true, 'toggle', false)).toBe(false);
    expect(reduceModeFanoutState(true, 'select_mode', false)).toBe(false);
    expect(reduceModeFanoutState(true, 'outside_click', false)).toBe(false);
    expect(reduceModeFanoutState(true, 'dismiss', false)).toBe(false);
  });

  it('always collapses and refuses to expand when weight is engaged', () => {
    expect(reduceModeFanoutState(false, 'toggle', true)).toBe(false);
    expect(reduceModeFanoutState(true, 'toggle', true)).toBe(false);
    expect(reduceModeFanoutState(true, 'weight_engaged', true)).toBe(false);
    expect(reduceModeFanoutState(true, 'weight_engaged', false)).toBe(false);
  });
});

describe('WorkoutScreenPrefs compactModeIcons option', () => {
  it('defaults to false, serializes cleanly through ScreenPrefsSchema, and survives card edits', () => {
    expect(isCompactModeIcons(null)).toBe(false);
    expect(isCompactModeIcons(DEFAULT_WORKOUT_SCREEN)).toBe(false);

    const enabled = withCompactModeIcons(DEFAULT_WORKOUT_SCREEN, true);
    expect(isCompactModeIcons(enabled)).toBe(true);
    expect(enabled).toEqual({ v: 1, cards: {}, compactModeIcons: true });
    expect(parseScreenPrefs(enabled)).toEqual(enabled);

    const withCard = withCardMode(enabled, 'upNext', 'hidden');
    expect(isCompactModeIcons(withCard)).toBe(true);
    expect(withCard).toEqual({ v: 1, cards: { upNext: { mode: 'hidden' } }, compactModeIcons: true });

    const disabled = withCompactModeIcons(withCard, false);
    expect(isCompactModeIcons(disabled)).toBe(false);
    expect(disabled).toEqual({ v: 1, cards: { upNext: { mode: 'hidden' } } });
    expect('compactModeIcons' in disabled).toBe(false);
  });
});
