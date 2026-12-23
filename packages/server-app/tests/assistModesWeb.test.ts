import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { CoachSuggestedAction, CoachVoiceMode, DynamicMode } from '../src/client/src/types';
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
import { ASSISTS, COMPOSITE_MODES, WEIGHT_MODES } from '../src/client/src/utils/modeCombos';
import { clampAssistedReps, MAX_SET_REPS } from '../src/server/setVolume';
import { dynamicModeDefaultPct, safeBaseWeightLb } from '../src/client/src/utils/units';
import {
  savesCombinedModes,
  stepModeForAssistPick,
  stepModeForModePick,
  stepTakesAssist,
  stepWeightModeShown,
} from '../src/client/src/utils/routineModes';
import { MAX_LOGGED_REPS, totalRepsOf } from '../src/client/src/utils/setReps';
import {
  executeCoachSuggestedAction,
  matchClientVoiceCommand,
  offeredVoiceAction,
  VOICE_NOT_SENT_REPLY,
  voiceActionFitsDial,
  type VoiceActionHandlers,
} from '../src/client/src/utils/voiceCommands';

// Spotter or Burnout with a weight mode on the web kiosk and the Companion (design D5): weight pills replace the
// weight part and keep the assist; Spotter/Burnout pills toggle; experimental modes take no assist. Where
// combining isn't available, every pick sends the picked mode alone, as main's buttons did; a combined mode asked
// for directly goes as asked.

describe('weight mode pills (pickWeightMode)', () => {
  it('replaces the weight part and keeps Spotter or Burnout, at the picked mode default %', () => {
    expect(pickWeightMode('chains+burnout', 'eccentric', true)).toEqual({ mode: 'eccentric+burnout', modifierPct: 25 });
    expect(pickWeightMode('burnout', 'smart_flex', true)).toEqual({ mode: 'smart_flex+burnout', modifierPct: 25 });
    expect(pickWeightMode('eccentric+spotter', 'chains', true)).toEqual({ mode: 'chains+spotter', modifierPct: 25 });
    // Standard with an assist is the assist alone.
    expect(pickWeightMode('chains+burnout', 'standard', true)).toEqual({ mode: 'burnout', modifierPct: 0 });
    expect(pickWeightMode('spotter', 'standard', true)).toEqual({ mode: 'spotter', modifierPct: 0 });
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
    expect(pillModePick('burnout', 0, 'burnout', true)).toEqual({ mode: 'standard', modifierPct: 0 });
  });

  it('works with Standard as before, even when the daemon takes no combined mode', () => {
    expect(pillModePick('standard', 0, 'spotter', false)).toEqual({ mode: 'spotter', modifierPct: 0 });
    expect(pillModePick('spotter', 0, 'burnout', false)).toEqual({ mode: 'burnout', modifierPct: 0 });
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
  const picks = [...MODE_PILLS, 'bell_eccentric', ...COMPOSITE_MODES, 'CHAINS', 'SPOTTER', 'CHAINS+SPOTTER'];

  it("sends every pick alone at its default %, as main's buttons did; a combined mode asked for goes as asked", () => {
    // Combining unavailable, or an experimental or unknown mode shown even where it is available.
    const cases = [
      ...currents.map((current) => [current, false] as const),
      ...['bell_eccentric', 'BELL_ECCENTRIC', 'turbo'].map((current) => [current, true] as const),
    ];
    for (const [current, canCombine] of cases) {
      for (const pick of picks) {
        for (const pickFor of [pillModePick, coachModePick]) {
          const asked = pick.toLowerCase();
          expect(pickFor(current, 40, pick, canCombine), `${current} -> ${pick}`).toEqual({
            mode: asked,
            modifierPct: dynamicModeDefaultPct(asked),
          });
        }
      }
    }
  });

  it('Standard turns Spotter or Burnout off, and the lit assist stays on, as on main', () => {
    expect(pickWeightMode('spotter', 'standard', false)).toEqual({ mode: 'standard', modifierPct: 0 });
    expect(pillModePick('burnout', 0, 'burnout', false)).toEqual({ mode: 'burnout', modifierPct: 0 });
    expect(coachModePick('burnout', 0, 'CHAINS', false)).toEqual({ mode: 'chains', modifierPct: 25 });
  });
});

describe('a combined mode asked for directly', () => {
  it('goes as asked where combining is available, whatever is shown', () => {
    expect(coachModePick('spotter', 0, 'chains+burnout', true)).toEqual({ mode: 'chains+burnout', modifierPct: 25 });
    expect(pickWeightMode('eccentric+spotter', 'SMART_FLEX+BURNOUT', true)).toEqual({
      mode: 'smart_flex+burnout',
      modifierPct: 25,
    });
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

  function handlers(setWeightMode: (mode: DynamicMode) => ModePick | false): VoiceActionHandlers {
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
    expect(say('chains', 'BURNOUT')).toBe('Now in Chains + Burnout.');
    expect(say('chains+burnout', 'STANDARD')).toBe('Now in Burnout; tap the Burnout button to turn Burnout off.');
    expect(say('chains+burnout', 'ECCENTRIC')).toBe('Now in Eccentric + Burnout; tap the Burnout button to turn Burnout off.');
    expect(say('spotter', 'STANDARD')).toBe('Now in Spotter; tap the Spotter button to turn Spotter off.');
    expect(say('chains+spotter', 'SPOTTER')).toBe('Now in Chains + Spotter.');
    expect(say('standard', 'CHAINS')).toBe('Now in Chains.');
    // A pick that went nowhere (the connection is down) says so, whatever was asked.
    expect(executeCoachSuggestedAction({ type: 'set_mode', mode: 'BURNOUT', label: '' }, handlers(() => false))).toBe(
      VOICE_NOT_SENT_REPLY
    );
  });

  it('replies with the mode main sent where combining is unavailable', () => {
    const noCombine = (shown: string) => handlers((mode) => coachModePick(shown, 40, mode, false));
    const say = (shown: string, mode: CoachVoiceMode) =>
      executeCoachSuggestedAction({ type: 'set_mode', mode, label: '' }, noCombine(shown));
    expect(say('spotter', 'STANDARD')).toBe('Now in Standard.');
    expect(say('burnout', 'SPOTTER')).toBe('Now in Spotter.');
    expect(say('burnout', 'ECCENTRIC')).toBe('Now in Eccentric.');
    expect(say('chains', 'SPOTTER')).toBe('Now in Spotter.');
  });

  it('applies the combined mode when a heard mode command is tapped (Companion Voice tap-to-apply)', () => {
    // The Companion offers what it hears as a button (offeredVoiceAction) holding the single mode heard, and sends
    // it on a tap; the tap's handler makes the pick from the mode shown then, as the hook does.
    const tap = (heard: string, shown: string, pct: number) => {
      const offered = offeredVoiceAction(matchClientVoiceCommand(heard, 'LB') as CoachSuggestedAction, 'LB', shown, pct, 100);
      const sent: ModePick[] = [];
      const reply = executeCoachSuggestedAction(
        offered,
        handlers((mode) => {
          const pick = coachModePick(shown, pct, mode, true);
          sent.push(pick);
          return pick;
        })
      );
      return { offeredLb: offered.offeredLb, fits: voiceActionFitsDial(offered, 100, shown, pct), sent, reply };
    };
    expect(tap('spotter mode', 'chains+burnout', 40)).toEqual({
      offeredLb: undefined,
      fits: true,
      sent: [{ mode: 'chains+spotter', modifierPct: 40 }],
      reply: 'Now in Chains + Spotter.',
    });
    expect(tap('standard mode', 'chains+burnout', 40)).toEqual({
      offeredLb: undefined,
      fits: true,
      sent: [{ mode: 'burnout', modifierPct: 0 }],
      reply: 'Now in Burnout; tap the Burnout button to turn Burnout off.',
    });
    expect(tap('eccentric mode', 'spotter', 0).sent).toEqual([{ mode: 'eccentric+spotter', modifierPct: 25 }]);
  });

  it('offers the weight the tapped pick sends, in every shown mode', () => {
    const shownModes = [['standard', 0], ['eccentric', 60], ['chains', 100], ['chains+burnout', 40], ['smart_flex+spotter', 25], ['spotter', 0], ['burnout', 0], ['bell_eccentric', 60]] as const;
    for (const [shown, pct] of shownModes) {
      for (const heard of ['standard mode', 'eccentric mode', 'chains mode', 'spotter mode', 'burnout mode']) {
        for (const canCombine of [true, false]) {
          for (const raw of [5, 50, 150, 200]) {
            // The weight the daemon reports: one the shown mode sends as it is.
            const current = safeBaseWeightLb(raw, shown, pct);
            const offered = offeredVoiceAction(matchClientVoiceCommand(heard, 'LB') as CoachSuggestedAction, 'LB', shown, pct, current);
            const pick = coachModePick(shown, pct, String(offered.mode).toLowerCase(), canCombine);
            const where = `${heard} in ${shown}@${pct}, ${current} lb, combine ${canCombine}`;
            expect(safeBaseWeightLb(current, pick.mode, pick.modifierPct), where).toBe(offered.offeredLb ?? current);
            expect(voiceActionFitsDial(offered, current, shown, pct), where).toBe(true);
          }
        }
      }
    }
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
    // A weight mode in any case keeps the assist.
    expect(stepModeForModePick('burnout', 'CHAINS', true)).toBe('chains+burnout');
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
    const pill = String.raw`const active = isPillLit\(telemetry\.profile_mode, id\);[\s\S]{0,400}?onClick=\{\(\) => tapModePill\(id\)\}`;
    expect(kiosk).toMatch(new RegExp(String.raw`\{MODE_PILLS\.map\(\(id\) => \{\s*` + pill));
    // The Companion shows the same pills in two groups: one weight mode, then the assists.
    expect(companion).toMatch(new RegExp(String.raw`const modePill = \(id: \(typeof MODE_PILLS\)\[number\]\) => \{\s*` + pill));
    expect(companion).toMatch(/MODE · pick one[\s\S]{0,120}?\{WEIGHT_MODES\.map\(modePill\)\}/);
    expect(companion).toMatch(/ASSIST · optional, adds to mode[\s\S]{0,120}?\{ASSISTS\.map\(modePill\)\}/);
    for (const view of [kiosk, companion]) {
      // Voice and coach go through setWeightMode (never turns an assist off), not the pill toggle; the Companion
      // sends its pick as a coach load (refused under load).
      expect(view).toMatch(
        /executeCoachSuggestedAction\(action, \{[\s\S]{0,400}?\n\s*setWeightMode(?:: \(mode\) => setWeightMode\(mode, setCoachWeight\))?,\n/
      );
      // Experimental pills still send their own mode (the assist is dropped).
      expect(view).toMatch(/EXPERIMENTAL_DYNAMIC_MODES\.map\([\s\S]{0,400}?setWeight\(telemetry\.target_weight_lb, m\.id, m\.defaultPct\)/);
      // Each /health reply goes to the hook, where only the reply's own true turns combined modes on.
      expect(view).toMatch(/\.then\(\(r\) => \(r\.ok \? r\.json\(\) : null\)\)[\s\S]{0,400}?applyDaemonHealth\((\w+)\);/);
    }
    expect(hook).toMatch(
      /const applyDaemonHealth = useCallback\(\(health: unknown\) => \{[\s\S]{0,300}?setDaemonCompositeModes\(h\?\.composite_modes === true\);/
    );
    expect(kiosk).toMatch(/onClick=\{\(\) => setWeightMode\('spotter'\)\}/);
    // A tapped voice offer runs through that same handler.
    expect(companion).toContain('const confirmText = await executeCompanionVoiceActionRef.current(action);');
  });

  it('sends a pick from the mode the daemon reports', () => {
    expect(hook).toMatch(/const canCombine = canCombineModes\(daemonCompositeModes, telemetry\.profile_mode\);/);
    expect(hook).toMatch(/const pick = pickFor\(telemetry\.profile_mode, telemetry\.modifier_pct, canCombine\)/);
    // The coach never turns Spotter or Burnout off; a pill tap toggles it (where combining is available).
    expect(hook).toMatch(/setWeightMode = useCallback\([\s\S]{0,200}?=> coachModePick\(current, pct, mode, canCombine\), send\)/);
    expect(hook).toMatch(/tapModePill = useCallback\([\s\S]{0,120}?=> pillModePick\(current, pct, pill, canCombine\)/);
    expect(hook).toMatch(/ModePick, send = setWeight\): ModePick \| false =>/);
    expect(hook).toMatch(
      /const pick = pickFor\([^)]*\);\s*return send\(telemetry\.target_weight_lb, pick\.mode, pick\.modifierPct\) === false \? false : pick;/
    );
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
