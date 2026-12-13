import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { CoachVoiceMode, DynamicMode } from '../src/client/src/types';
import {
  canCombineModes,
  coachModePick,
  freeLiftMode,
  isPillLit,
  liveModeLabel,
  MODE_PILLS,
  type ModePick,
  pickWeightMode,
  pillModePick,
} from '../src/client/src/utils/modePicks';
import { assistPart, ASSISTS, COMPOSITE_MODES, isComposite, WEIGHT_MODES, weightPart } from '../src/client/src/utils/modeCombos';
import { clampAssistedReps, MAX_SET_REPS } from '../src/server/setVolume';
import { dynamicModeDefaultPct } from '../src/client/src/utils/units';
import {
  savesCombinedModes,
  stepModeForAssistPick,
  stepModeForModePick,
  stepTakesAssist,
  stepWeightModeShown,
} from '../src/client/src/utils/routineModes';
import { MAX_LOGGED_REPS, totalRepsOf } from '../src/client/src/utils/setReps';
import { executeCoachSuggestedAction, type VoiceActionHandlers } from '../src/client/src/utils/voiceCommands';

// Spotter or Burnout with a weight mode on the web kiosk and the Companion (design D5): weight pills replace the
// weight part and keep the assist; Spotter/Burnout pills toggle; experimental modes take no assist. Where a
// combined mode can't be sent, a pick that would make one sends a single mode: the weight mode or assist picked
// alone, as main did, or for a combined mode asked for directly, its Spotter or Burnout alone.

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

  it("sends the weight mode alone, as main did, where the daemon hasn't said it takes combined modes", () => {
    expect(pickWeightMode('burnout', 'chains', false)).toEqual({ mode: 'chains', modifierPct: 25 });
    expect(pickWeightMode('SPOTTER', 'smart_flex', false)).toEqual({ mode: 'smart_flex', modifierPct: 25 });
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

  it('sends the assist alone at 0%, as main did, in an experimental mode or where combining is unavailable', () => {
    expect(pillModePick('bell_eccentric', 25, 'spotter', true)).toEqual({ mode: 'spotter', modifierPct: 0 });
    expect(pillModePick('chains', 25, 'burnout', false)).toEqual({ mode: 'burnout', modifierPct: 0 });
    // A combined mode the daemon already reports shows it takes them.
    const canCombine = canCombineModes(false, 'chains+spotter');
    expect(pillModePick('chains+spotter', 25, 'burnout', canCombine)).toEqual({ mode: 'chains+burnout', modifierPct: 25 });
  });

  it('"Enable Spotter" and the coach (coachModePick) never turn Spotter off', () => {
    expect(coachModePick('chains+spotter', 50, 'spotter', true)).toEqual({ mode: 'chains+spotter', modifierPct: 50 });
    expect(coachModePick('eccentric', 25, 'spotter', true)).toEqual({ mode: 'eccentric+spotter', modifierPct: 25 });
  });

  it('reads an upper-case mode the daemon reports', () => {
    expect(pillModePick('CHAINS+BURNOUT', 40, 'burnout', true)).toEqual({ mode: 'chains', modifierPct: 40 });
    expect(pillModePick('CHAINS', 40, 'spotter', false)).toEqual({ mode: 'spotter', modifierPct: 0 });
  });

  it('"Enable Spotter" and the coach switch to Spotter alone, as main did, where they can\'t combine', () => {
    expect(coachModePick('bell_eccentric', 25, 'spotter', true)).toEqual({ mode: 'spotter', modifierPct: 0 });
    expect(coachModePick('eccentric', 25, 'spotter', false)).toEqual({ mode: 'spotter', modifierPct: 0 });
    expect(pillModePick('turbo', 0, 'burnout', true)).toEqual({ mode: 'burnout', modifierPct: 0 });
  });

  it('sends Spotter, Burnout or Standard at 0% when the shown mode carries a stray %', () => {
    expect(pillModePick('standard', 30, 'spotter', true)).toEqual({ mode: 'spotter', modifierPct: 0 });
    expect(pillModePick('spotter', 30, 'spotter', true)).toEqual({ mode: 'standard', modifierPct: 0 });
    expect(pillModePick('standard', 30, 'burnout', true)).toEqual({ mode: 'burnout', modifierPct: 0 });
  });

  it('a weight pill tap is a weight mode pick', () => {
    expect(pillModePick('chains+burnout', 40, 'eccentric', true)).toEqual({ mode: 'eccentric+burnout', modifierPct: 25 });
  });
});

describe('where combining is unavailable', () => {
  // No combined mode among the shown modes: for one, canCombineModes is always true.
  const currents = [...WEIGHT_MODES, ...ASSISTS, 'CHAINS', 'SPOTTER', 'bell_eccentric', 'turbo'];
  const picks = [...MODE_PILLS, 'bell_eccentric', ...COMPOSITE_MODES];
  const loadModes = ['eccentric', 'chains', 'smart_flex'];

  it('never sends a combined mode, and a pick that would make one sends a single mode', () => {
    let checked = 0;
    for (const current of currents) {
      const shownAssist = assistPart(current);
      const shownLoadMode = loadModes.includes(weightPart(current));
      for (const pick of picks) {
        for (const pickFor of [pillModePick, coachModePick]) {
          const sent = pickFor(current, 25, pick, false);
          expect(isComposite(sent.mode), `${current} -> ${pick}`).toBe(false);
          // Worked out from the mode names, not by calling the pick functions: a weight or assist pick sends what
          // main sent; a combined mode asked for directly sends its assist.
          let expected: string | null = null;
          if (isComposite(pick)) expected = assistPart(pick); // asked for directly: the lighter part alone
          else if (loadModes.includes(pick) && shownAssist) expected = pick; // a weight mode: the assist drops
          else if ((ASSISTS as readonly string[]).includes(pick) && shownLoadMode) expected = pick; // the assist alone
          if (expected === null) continue;
          checked += 1;
          expect(sent, `${current} -> ${pick}`).toEqual({ mode: expected, modifierPct: dynamicModeDefaultPct(expected) });
        }
      }
    }
    expect(checked).toBe(154);
    expect(coachModePick('chains', 25, 'CHAINS+SPOTTER', false)).toEqual({ mode: 'spotter', modifierPct: 0 });
  });

  it('a coach weight mode pick drops the assist', () => {
    expect(coachModePick('burnout', 0, 'CHAINS', false)).toEqual({ mode: 'chains', modifierPct: 25 });
  });
});

describe('Free Lift exercise change (freeLiftMode)', () => {
  it('keeps Spotter or Burnout and resets the weight mode (design D4)', () => {
    expect(freeLiftMode('CHAINS+BURNOUT')).toBe('burnout');
    expect(freeLiftMode('spotter')).toBe('spotter');
    expect(freeLiftMode('chains')).toBe('standard');
    expect(freeLiftMode('bell_eccentric')).toBe('standard');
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

  it('replies with the mode main sent where combining is unavailable', () => {
    const noCombine = (shown: string) => handlers((mode) => coachModePick(shown, 40, mode, false));
    const say = (shown: string, mode: CoachVoiceMode) =>
      executeCoachSuggestedAction({ type: 'set_mode', mode, label: '' }, noCombine(shown));
    expect(say('spotter', 'STANDARD')).toBe('Now in Spotter mode; tap the Spotter button to turn Spotter off.');
    expect(say('burnout', 'SPOTTER')).toBe('Switched to Spotter mode.');
    expect(say('burnout', 'ECCENTRIC')).toBe('Switched to Eccentric mode.');
    expect(say('chains', 'SPOTTER')).toBe('Switched to Spotter mode.');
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

  it('counts only the lighter reps the 500-rep cap leaves after the full reps, as the server does', () => {
    expect(totalRepsOf([{ repsCompleted: 495, assistedReps: 12 }])).toBe(500);
    expect(totalRepsOf([{ repsCompleted: 500, assistedReps: 3 }, { repsCompleted: 4, assistedReps: -2 }])).toBe(504);
    expect(totalRepsOf([{ repsCompleted: 4, assistedReps: 2.7 }])).toBe(6);
  });

  it('matches the server clampAssistedReps for missing, non-finite, negative, fractional and over-cap values', () => {
    expect(MAX_LOGGED_REPS).toBe(MAX_SET_REPS);
    for (const a of [null, undefined, NaN, Infinity, -3, 0, 2.7, 12]) {
      for (const r of [0, 4, 495, 500, 600]) {
        expect(totalRepsOf([{ repsCompleted: r, assistedReps: a }]), `${r} + ${a}`).toBe(r + (clampAssistedReps(a, r) ?? 0));
      }
    }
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

  it('sends a pick from the mode the daemon reports', () => {
    expect(hook).toMatch(/const canCombine = canCombineModes\(daemonCompositeModes, telemetry\.profile_mode\);/);
    expect(hook).toMatch(/const pick = pickFor\(telemetry\.profile_mode, telemetry\.modifier_pct, canCombine\)/);
    // The coach never turns Spotter or Burnout off; a pill tap toggles it.
    expect(hook).toMatch(/setWeightMode = useCallback\([\s\S]{0,120}?=> coachModePick\(current, pct, mode, canCombine\)/);
    expect(hook).toMatch(/tapModePill = useCallback\([\s\S]{0,120}?=> pillModePick\(current, pct, pill, canCombine\)/);
    expect(hook).toMatch(/const pick = pickFor\([^)]*\);\s*setWeight\(telemetry\.target_weight_lb, pick\.mode, pick\.modifierPct\);/);
    // Free Lift: Spotter or Burnout carries over to the next exercise (design D4), as on the kiosk.
    expect(hook).toMatch(/const mode = freeLiftMode\(telemetry\.profile_mode\);[\s\S]{0,400}?\{ weightLb: suggested, mode, modifierPct: 0 \}/);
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
