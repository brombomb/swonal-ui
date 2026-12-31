import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  SetRepTracker,
  canOpenRepAdjuster,
  repAdjustPresets,
} from '../src/client/src/utils/setReps';
import {
  DEFAULT_WORKOUT_SCREEN,
  modeOfCard,
  withCardMode,
} from '../src/client/src/utils/workoutScreen';
import {
  armDiagramHeaderText,
  shouldShowArmNumericLabels,
} from '../src/client/src/utils/armSetupDiagram';

describe('tap-to-adjust reps (web kiosk & companion)', () => {
  it('opens the rep adjuster only while weight is off', () => {
    expect(canOpenRepAdjuster(false)).toBe(true);
    expect(canOpenRepAdjuster(true)).toBe(false);
  });

  it('SetRepTracker.adjust applies +1/-1 and direct-tap deltas cleanly within bounds', () => {
    const tracker = new SetRepTracker();
    expect(tracker.setReps).toBe(0);
    expect(tracker.adjust(-1)).toBe(false);
    expect(tracker.adjust(1)).toBe(true);
    expect(tracker.setReps).toBe(1);
    expect(tracker.adjust(9)).toBe(true);
    expect(tracker.setReps).toBe(10);
    expect(tracker.adjust(-2)).toBe(true);
    expect(tracker.setReps).toBe(8);
    expect(tracker.adjust(500)).toBe(false);
    tracker.reset();
    expect(tracker.setReps).toBe(0);
    expect(tracker.adjustment).toBe(0);
  });

  it('builds compact direct-tap presets including routine target reps', () => {
    expect(repAdjustPresets(null)).toEqual([5, 8, 10, 12, 15]);
    expect(repAdjustPresets(10)).toEqual([5, 8, 10, 12, 15]);
    expect(repAdjustPresets(20)).toEqual([5, 8, 10, 12, 20]);
    expect(repAdjustPresets(6)).toEqual([6, 8, 10, 12, 15]);
  });

  it('wires centered Complete & Log Set and tap-to-adjust reps in KioskView and CompanionView', () => {
    const kiosk = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'),
      'utf8'
    );
    const companion = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'),
      'utf8'
    );
    expect(kiosk).toContain('grid-cols-[1fr_auto_1fr]');
    expect(kiosk).toContain('aria-label="Adjust completed reps"');
    expect(kiosk).toContain('<RepAdjustDialog');
    expect(kiosk).toContain('setRepAdjustOpen(false)');

    expect(companion).toContain('aria-label="Adjust completed reps"');
    expect(companion).toContain('<RepAdjustDialog');
    expect(companion).toContain('if (frame.weight_enabled) setRepAdjustOpen(false)');
  });
});

describe('clean weight dial (cable travel bars hidden by default)', () => {
  it('defaults cableBars to hidden and allows opting in via Workout Screen settings', () => {
    expect(modeOfCard(DEFAULT_WORKOUT_SCREEN, 'cableBars')).toBe('hidden');
    const shown = withCardMode(DEFAULT_WORKOUT_SCREEN, 'cableBars', 'shown');
    expect(modeOfCard(shown, 'cableBars')).toBe('shown');
    expect(withCardMode(shown, 'cableBars', 'hidden')).toEqual(DEFAULT_WORKOUT_SCREEN);
  });

  it('gates cable bars behind showCableBars in both KioskView and CompanionView', () => {
    const kiosk = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'),
      'utf8'
    );
    const companion = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'),
      'utf8'
    );
    expect(kiosk).toContain("const showCableBars = modeOfCard(activeScreenPrefs, 'cableBars') === 'shown'");
    expect(kiosk).toContain('{showCableBars && (');
    expect(companion).toContain("const showCableBars = modeOfCard(activeScreenPrefs, 'cableBars') === 'shown'");
    expect(companion).toContain('{showCableBars && (');
  });
});

describe('arm setup diagram hides redundant H/R/A numeric labels', () => {
  it('hides H/R/A labels when the diagram is shown and falls back to text only when hidden', () => {
    expect(shouldShowArmNumericLabels(true)).toBe(false);
    expect(shouldShowArmNumericLabels(false)).toBe(true);
    expect(armDiagramHeaderText(true, 'H3–6 R4–5 A2', true)).toBe('ARMS SET');
    expect(armDiagramHeaderText(false, 'H3–6 R4–5 A2', true)).toBe('ADJUST ARMS');
    expect(armDiagramHeaderText(true, 'H3–6 R4–5 A2', false)).toBe('ARMS SET  H3–6 R4–5 A2');
    expect(armDiagramHeaderText(false, 'H3–6 R4–5 A2', false)).toBe('TARGET  H3–6 R4–5 A2');
    expect(armDiagramHeaderText(false, null, true)).toBe('NO MOVEMENT SELECTED');
  });
});
