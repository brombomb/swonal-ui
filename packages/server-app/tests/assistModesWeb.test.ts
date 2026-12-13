import { describe, expect, it } from 'vitest';
import type { DynamicMode } from '../src/client/src/types';
import {
  ASSIST_IN_EXPERIMENTAL_NOTICE,
  canCombineModes,
  coachModePick,
  COMBINE_UNSUPPORTED_NOTICE,
  isPillLit,
  MODE_PILLS,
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
    expect(pillModePick('bell_eccentric', 25, 'spotter', true)).toEqual({ notice: ASSIST_IN_EXPERIMENTAL_NOTICE });
    expect(pillModePick('chains', 25, 'burnout', false)).toEqual({ notice: COMBINE_UNSUPPORTED_NOTICE });
  });

  it('"Enable Spotter" and the coach (coachModePick) never turn Spotter off', () => {
    expect(coachModePick('chains+spotter', 50, 'spotter', true)).toEqual({ mode: 'chains+spotter', modifierPct: 50 });
    expect(coachModePick('eccentric', 25, 'spotter', true)).toEqual({ mode: 'eccentric+spotter', modifierPct: 25 });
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

  function handlers(setWeightMode: (mode: DynamicMode) => string | null): VoiceActionHandlers {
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

  it('hands the mode to setWeightMode and says what changed', () => {
    const calls: DynamicMode[] = [];
    const h = handlers((mode) => {
      calls.push(mode);
      return null;
    });
    expect(executeCoachSuggestedAction({ type: 'set_mode', mode: 'BURNOUT', label: 'Switch to Burnout Mode' }, h)).toBe(
      'Burnout on.'
    );
    expect(executeCoachSuggestedAction({ type: 'set_mode', mode: 'SMART_FLEX', label: '' }, h)).toBe(
      'Switched to Smart Flex mode.'
    );
    expect(calls).toEqual(['burnout', 'smart_flex']);
  });

  it('says the notice when nothing was sent', () => {
    const h = handlers(() => COMBINE_UNSUPPORTED_NOTICE);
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
