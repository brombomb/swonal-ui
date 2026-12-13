import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { CoachVoiceMode, DynamicMode } from '../src/client/src/types';
import {
  ASSIST_NOT_COMBINABLE_NOTICE,
  canCombineModes,
  coachModePick,
  COMBINE_UNSUPPORTED_NOTICE,
  isPillLit,
  liveModeLabel,
  MODE_PILLS,
  type ModePick,
  pickWeightMode,
  pillModePick,
} from '../src/client/src/utils/modePicks';
import { COMPOSITE_MODES, WEIGHT_MODES } from '../src/client/src/utils/modeCombos';
import {
  savesCombinedModes,
  stepModeForAssistPick,
  stepModeForModePick,
  stepTakesAssist,
  stepWeightModeShown,
} from '../src/client/src/utils/routineModes';
import { totalRepsOf } from '../src/client/src/utils/setReps';
import { executeCoachSuggestedAction, type VoiceActionHandlers } from '../src/client/src/utils/voiceCommands';

// Spotter or Burnout with a weight mode on the web kiosk and the Companion (design D5): weight pills replace the
// weight part and keep the assist; Spotter/Burnout pills toggle; experimental modes take no assist.

describe('weight mode pills (pickWeightMode)', () => {
  it('replaces the weight part and keeps Spotter or Burnout, at the picked mode default %', () => {
    expect(pickWeightMode('chains+burnout', 'eccentric', true)).toEqual({ mode: 'eccentric+burnout', modifierPct: 25 });
    expect(pickWeightMode('burnout', 'smart_flex', true)).toEqual({ mode: 'smart_flex+burnout', modifierPct: 25 });
    expect(pickWeightMode('eccentric+spotter', 'chains', true)).toEqual({ mode: 'chains+spotter', modifierPct: 25 });
    // Standard with an assist is the assist alone.
    expect(pickWeightMode('chains+burnout', 'standard', true)).toEqual({ mode: 'burnout', modifierPct: 0 });
    expect(pickWeightMode('spotter', 'standard', false)).toEqual({ mode: 'spotter', modifierPct: 0 });
  });

  it('sends what it sent before for every weight mode when no assist is on', () => {
    for (const current of [...WEIGHT_MODES, 'bell_eccentric']) {
      for (const picked of WEIGHT_MODES) {
        expect(pickWeightMode(current, picked, false)).toEqual({
          mode: picked,
          modifierPct: picked === 'standard' ? 0 : 25,
        });
      }
    }
  });

  it("shows a notice instead of sending a combined mode the daemon hasn't said it takes", () => {
    expect(pickWeightMode('burnout', 'chains', false)).toEqual({ notice: COMBINE_UNSUPPORTED_NOTICE });
  });
});

describe('Spotter and Burnout pills (pillModePick)', () => {
  it('turns the assist on beside the weight mode, keeping its %', () => {
    expect(pillModePick('chains', 40, 'burnout', true)).toEqual({ mode: 'chains+burnout', modifierPct: 40 });
    expect(pillModePick('smart_flex', 30, 'spotter', true)).toEqual({ mode: 'smart_flex+spotter', modifierPct: 30 });
  });

  it('turns the lit one off and replaces the other one', () => {
    expect(pillModePick('chains+burnout', 40, 'burnout', true)).toEqual({ mode: 'chains', modifierPct: 40 });
    expect(pillModePick('chains+burnout', 40, 'spotter', true)).toEqual({ mode: 'chains+spotter', modifierPct: 40 });
  });

  it('works with Standard as before, even when the daemon takes no combined mode', () => {
    expect(pillModePick('standard', 0, 'spotter', false)).toEqual({ mode: 'spotter', modifierPct: 0 });
    expect(pillModePick('spotter', 0, 'burnout', false)).toEqual({ mode: 'burnout', modifierPct: 0 });
    expect(pillModePick('burnout', 0, 'burnout', false)).toEqual({ mode: 'standard', modifierPct: 0 });
  });

  it('shows a notice in an experimental mode, or for a combined mode the daemon may refuse', () => {
    expect(pillModePick('bell_eccentric', 25, 'spotter', true)).toEqual({ notice: ASSIST_NOT_COMBINABLE_NOTICE });
    expect(pillModePick('chains', 25, 'burnout', false)).toEqual({ notice: COMBINE_UNSUPPORTED_NOTICE });
  });

  it('"Enable Spotter" and the coach (coachModePick) never turn Spotter off', () => {
    expect(coachModePick('chains+spotter', 50, 'spotter', true)).toEqual({ mode: 'chains+spotter', modifierPct: 50 });
    expect(coachModePick('eccentric', 25, 'spotter', true)).toEqual({ mode: 'eccentric+spotter', modifierPct: 25 });
  });

  it('reads an upper-case mode the daemon reports', () => {
    expect(pillModePick('CHAINS+BURNOUT', 40, 'burnout', true)).toEqual({ mode: 'chains', modifierPct: 40 });
    expect(pillModePick('CHAINS', 40, 'spotter', false)).toEqual({ notice: COMBINE_UNSUPPORTED_NOTICE });
  });

  it('shows a notice for Spotter or Burnout in a mode that takes none', () => {
    expect(coachModePick('bell_eccentric', 25, 'spotter', true)).toEqual({ notice: ASSIST_NOT_COMBINABLE_NOTICE });
    expect(pillModePick('turbo', 0, 'burnout', true)).toEqual({ notice: ASSIST_NOT_COMBINABLE_NOTICE });
  });

  it('a weight pill tap is a weight mode pick', () => {
    expect(pillModePick('chains+burnout', 40, 'eccentric', true)).toEqual({ mode: 'eccentric+burnout', modifierPct: 25 });
  });
});

describe('mode pills lit (isPillLit)', () => {
  const lit = (shown: string) => MODE_PILLS.filter((pill) => isPillLit(shown, pill));

  it('lights the weight part and the assist of the mode the daemon reports', () => {
    expect(MODE_PILLS).toEqual(['standard', 'eccentric', 'chains', 'smart_flex', 'spotter', 'burnout']);
    expect(lit('chains+burnout')).toEqual(['chains', 'burnout']);
    expect(lit('spotter')).toEqual(['standard', 'spotter']);
    expect(lit('smart_flex')).toEqual(['smart_flex']);
    expect(lit('bell_eccentric')).toEqual([]);
    expect(lit('SMART_FLEX+SPOTTER')).toEqual(['smart_flex', 'spotter']);
  });
});

describe('liveModeLabel', () => {
  it('names experimental modes by their label and the others by modeCombos', () => {
    expect(liveModeLabel('bell_eccentric')).toBe('Bell + Ecc');
    expect(liveModeLabel('chains+burnout')).toBe('Chains + Burnout');
    expect(liveModeLabel('smart_flex')).toBe('Smart Flex');
  });
});

describe('canCombineModes', () => {
  it('trusts /health composite_modes, or a combined mode the daemon already reports', () => {
    expect(canCombineModes(true, 'standard')).toBe(true);
    expect(canCombineModes(false, 'chains+burnout')).toBe(true);
    expect(canCombineModes(false, 'burnout')).toBe(false);
    expect(canCombineModes(false, 'chains')).toBe(false);
  });
});

describe('coach and voice set_mode', () => {
  it('turns Spotter or Burnout on beside the weight mode, and a weight mode keeps the assist', () => {
    expect(coachModePick('chains', 40, 'SPOTTER', true)).toEqual({ mode: 'chains+spotter', modifierPct: 40 });
    expect(coachModePick('chains+spotter', 40, 'spotter', true)).toEqual({ mode: 'chains+spotter', modifierPct: 40 });
    expect(coachModePick('chains+burnout', 40, 'STANDARD', true)).toEqual({ mode: 'burnout', modifierPct: 0 });
    expect(coachModePick('burnout', 0, 'CHAINS', true)).toEqual({ mode: 'chains+burnout', modifierPct: 25 });
    // An experimental mode drops the assist, at its default % as before.
    expect(coachModePick('chains+burnout', 40, 'bell_eccentric', true)).toEqual({
      mode: 'bell_eccentric',
      modifierPct: 25,
    });
  });

  function handlers(setWeightMode: (mode: DynamicMode) => ModePick): VoiceActionHandlers {
    return {
      currentWeightLb: 45,
      activeUnit: 'LB',
      exercises: [],
      setTargetWeight: () => {},
      setWeightEnabled: () => {},
      toggleWeight: () => {},
      setWeightMode,
      stepRoutine: () => {},
      selectExercise: () => {},
      skipRest: () => {},
      completeSet: () => 'logged',
    };
  }

  // As the hook does: the pick is made from the mode the daemon reports.
  const from = (shown: string, pct: number) => handlers((mode) => coachModePick(shown, pct, mode, true));

  it('says the mode it sent, not only the one asked for', () => {
    const say = (shown: string, mode: CoachVoiceMode) =>
      executeCoachSuggestedAction({ type: 'set_mode', mode, label: '' }, from(shown, 40));
    expect(say('chains', 'BURNOUT')).toBe('Switched to Chains + Burnout mode.');
    expect(say('chains+burnout', 'STANDARD')).toBe('Now in Burnout mode; tap the Burnout button to turn Burnout off.');
    expect(say('chains+burnout', 'ECCENTRIC')).toBe('Now in Eccentric + Burnout mode; tap the Burnout button to turn Burnout off.');
    expect(say('spotter', 'STANDARD')).toBe('Now in Spotter mode; tap the Spotter button to turn Spotter off.');
    expect(say('chains+spotter', 'SPOTTER')).toBe('Switched to Chains + Spotter mode.');
    expect(say('standard', 'CHAINS')).toBe('Switched to Chains mode.');
  });

  it('replies the same where combining is unavailable, or gives the notice', () => {
    const noCombine = (shown: string) => handlers((mode) => coachModePick(shown, 40, mode, false));
    const say = (shown: string, mode: CoachVoiceMode) =>
      executeCoachSuggestedAction({ type: 'set_mode', mode, label: '' }, noCombine(shown));
    expect(say('spotter', 'STANDARD')).toBe('Now in Spotter mode; tap the Spotter button to turn Spotter off.');
    expect(say('burnout', 'SPOTTER')).toBe('Switched to Spotter mode.');
    expect(say('burnout', 'ECCENTRIC')).toBe(`${COMBINE_UNSUPPORTED_NOTICE}.`);
  });

  it('hands the lower-case mode to setWeightMode', () => {
    const calls: DynamicMode[] = [];
    const h = handlers((mode) => {
      calls.push(mode);
      return { mode, modifierPct: 0 };
    });
    executeCoachSuggestedAction({ type: 'set_mode', mode: 'BURNOUT', label: '' }, h);
    expect(calls).toEqual(['burnout']);
  });

  it('says the notice when nothing was sent', () => {
    const h = handlers(() => ({ notice: COMBINE_UNSUPPORTED_NOTICE }));
    expect(executeCoachSuggestedAction({ type: 'set_mode', mode: 'SPOTTER', label: '' }, h)).toBe(
      `${COMBINE_UNSUPPORTED_NOTICE}.`
    );
  });
});

describe('Companion routine builder Mode and Assist selects', () => {
  const KIOSK_MODES = ['standard', 'eccentric', 'chains', 'spotter', 'burnout', 'smart_flex', ...COMPOSITE_MODES];

  it('offers the Assist select only when /api/state routineModes lists combined modes', () => {
    expect(savesCombinedModes(KIOSK_MODES)).toBe(true);
    expect(savesCombinedModes(['standard', 'eccentric', 'chains', 'spotter', 'burnout', 'smart_flex'])).toBe(false);
    expect(savesCombinedModes([])).toBe(false);
  });

  it('splits a step mode into the Mode select value and its assist', () => {
    expect(stepWeightModeShown('chains+burnout', true)).toBe('chains');
    expect(stepWeightModeShown('spotter', true)).toBe('standard');
    expect(stepWeightModeShown('bell_eccentric', true)).toBe('bell_eccentric');
    // Without the Assist select the step's own mode shows, combined ones included.
    expect(stepWeightModeShown('chains+burnout', false)).toBe('chains+burnout');
    expect(stepWeightModeShown('spotter', false)).toBe('spotter');
  });

  it('composes the step mode from the two selects', () => {
    expect(stepModeForModePick('chains+burnout', 'eccentric', true)).toBe('eccentric+burnout');
    expect(stepModeForModePick('spotter', 'smart_flex', true)).toBe('smart_flex+spotter');
    expect(stepModeForModePick('chains+burnout', 'standard', true)).toBe('burnout');
    expect(stepModeForModePick('chains+burnout', 'bell_eccentric', true)).toBe('bell_eccentric');
    expect(stepModeForModePick('spotter', 'chains', false)).toBe('chains');
    expect(stepModeForAssistPick('chains', 'burnout')).toBe('chains+burnout');
    expect(stepModeForAssistPick('chains+burnout', 'spotter')).toBe('chains+spotter');
    expect(stepModeForAssistPick('chains+burnout', '')).toBe('chains');
    expect(stepModeForAssistPick('standard', 'spotter')).toBe('spotter');
    expect(stepModeForAssistPick('burnout', '')).toBe('standard');
  });

  it('takes no assist on an experimental step', () => {
    expect(stepTakesAssist('bell_eccentric')).toBe(false);
    expect(stepTakesAssist('chains+spotter')).toBe(true);
    expect(stepModeForAssistPick('bell_eccentric', 'spotter')).toBe('bell_eccentric');
  });
});

describe('workout rep totals (totalRepsOf)', () => {
  it('adds the reps Spotter or Burnout lightened to full-weight reps', () => {
    expect(totalRepsOf([{ repsCompleted: 8, assistedReps: 12 }, { repsCompleted: 0, assistedReps: 5 }])).toBe(25);
  });

  it('counts full-weight reps alone on sets without lighter reps', () => {
    expect(totalRepsOf([{ repsCompleted: 8 }, { repsCompleted: 10, assistedReps: null }])).toBe(18);
    expect(totalRepsOf([])).toBe(0);
  });
});

describe('web kiosk and Companion wiring', () => {
  // No React test harness: pin the views' and the hook's use of the helpers from their source.
  const source = (file: string) =>
    fs.readFileSync(path.resolve(__dirname, '../src/client/src', file), 'utf8').replace(/\r\n/g, '\n');
  const kiosk = source('components/KioskView.tsx');
  const companion = source('components/CompanionView.tsx');
  const hook = source('hooks/useSwonalState.ts');

  it('lights and taps the live pills through the mode picks', () => {
    for (const view of [kiosk, companion]) {
      expect(view).toMatch(
        /\{MODE_PILLS\.map\(\(id\) => \{\s*const active = isPillLit\(telemetry\.profile_mode, id\);[\s\S]{0,400}?onClick=\{\(\) => tapModePill\(id\)\}/
      );
      // Voice and coach go through setWeightMode (never turns an assist off), not the pill toggle.
      expect(view).toMatch(/executeCoachSuggestedAction\(action, \{[\s\S]{0,300}?\n\s*setWeightMode,\n/);
      // Experimental pills still send their own mode (the assist is dropped).
      expect(view).toMatch(/EXPERIMENTAL_DYNAMIC_MODES\.map\([\s\S]{0,400}?setWeight\(telemetry\.target_weight_lb, m\.id, m\.defaultPct\)/);
      // Only the /health reply's own true turns combined modes on.
      expect(view).toMatch(/setDaemonCompositeModes\(\w+\?\.composite_modes === true\)/);
    }
    expect(kiosk).toMatch(/onClick=\{\(\) => setWeightMode\('spotter'\)\}/);
  });

  it('sends a pick from the mode the daemon reports, or shows its notice', () => {
    expect(hook).toMatch(/const canCombine = canCombineModes\(daemonCompositeModes, telemetry\.profile_mode\);/);
    expect(hook).toMatch(/const pick = pickFor\(telemetry\.profile_mode, telemetry\.modifier_pct, canCombine\)/);
    // The coach never turns Spotter or Burnout off; a pill tap toggles it.
    expect(hook).toMatch(/setWeightMode = useCallback\([\s\S]{0,120}?=> coachModePick\(current, pct, mode, canCombine\)/);
    expect(hook).toMatch(/tapModePill = useCallback\([\s\S]{0,120}?=> pillModePick\(current, pct, pill, canCombine\)/);
    expect(hook).toMatch(/if \('notice' in pick\)\s*showMotorNotice\(pick\.notice\)/);
    expect(hook).toMatch(/setWeight\(telemetry\.target_weight_lb, pick\.mode, pick\.modifierPct\)/);
    expect(hook).toMatch(/const totalReps = totalRepsOf\(logs\)/);
  });

  it('composes a builder step from its Mode and Assist selects', () => {
    expect(companion).toMatch(/value=\{stepWeightModeShown\(item\.mode, combinedModes\)\}/);
    expect(companion).toMatch(/stepModeForModePick\(item\.mode, e\.target\.value, combinedModes\)/);
    expect(companion).toMatch(/const combinedModes = savesCombinedModes\(routineModes\);/);
    expect(companion).toMatch(/\{!combinedModes && isComposite\(item\.mode\) && \(/);
    // The Assist select only where the server saves combined modes, off for an experimental step.
    expect(companion).toMatch(
      /\{combinedModes && \([\s\S]{0,400}?value=\{assistPart\(item\.mode\) \?\? ''\}\s*disabled=\{!stepTakesAssist\(item\.mode\)\}[\s\S]{0,200}?mode: stepModeForAssistPick\(item\.mode, e\.target\.value\) as DynamicMode/
    );
  });
});
