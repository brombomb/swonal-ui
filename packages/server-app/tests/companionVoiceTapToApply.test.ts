import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { CoachSuggestedAction, Exercise } from '../src/client/src/types';
import { coachModePick } from '../src/client/src/utils/modePicks';
import {
  executeCoachSuggestedAction,
  companionSpeechMayBeHeard,
  heardOverOwnSpeech,
  ownSpeechLimitMs,
  speakCoachAudio,
  stopCoachAudio,
  isWeightOffVoiceReply,
  VOICE_WEIGHT_OFF_REPLY,
  isDisengageVoiceCommand,
  matchClientVoiceCommand,
  offeredVoiceAction,
  OWN_SPEECH_TAIL_MS,
  spokenVoiceText,
  VOICE_ENGAGE_REPLY,
  VOICE_SUGGESTION_REPLY,
  voiceActionFitsDial,
  voiceActionLabel,
  type VoiceActionHandlers,
  voiceActionNeedsEngageControl,
  voiceActionRunsAtOnce,
  voiceActionWaitsForWeightOff,
  voiceActionFollowsWorkout,
  voiceDialRangeReply,
  voiceOfferMovedOn,
  voiceWorkoutPosition,
  VOICE_WORKOUT_CHANGED_REPLY,
  voiceActionRangeReply,
  VOICE_OVER_OWN_SPEECH_REPLY,
  VOICE_WEIGHT_CHANGED_REPLY,
  VOICE_NOT_SENT_REPLY,
  VOICE_NOT_SENT_TAP_AGAIN_REPLY,
  VOICE_UNCONFIRMED_REPLY,
  voiceQueryOnRecognizerEnd,
  voiceReplySentNothing,
  VOICE_STEP_UNCHANGED_REPLY,
  VOICE_WEIGHT_OFF_NOT_SENT_REPLY,
} from '../src/client/src/utils/voiceCommands';

const handlers = (): VoiceActionHandlers => ({
  currentWeightLb: 45,
  activeUnit: 'LB',
  exercises: [{ id: 'ex-bench', name: 'Bench Press' } as Exercise],
  setTargetWeight: () => {},
  setWeightEnabled: () => {},
  toggleWeight: () => {},
  setWeightMode: (mode) => ({ mode, modifierPct: 0 }),
  stepRoutine: () => {},
  selectExercise: () => {},
  skipRest: () => {},
  completeSet: () => 'logged',
});

// A phone near the Tonal can hear the kiosk's own speech ("add 5 pounds"), so Companion Voice offers what it
// hears as a button and changes nothing until it is tapped, like the kiosk. Only a weight off runs at once.
describe('Companion Voice: tap to apply', () => {
  it('runs only a weight off as soon as it is heard', () => {
    const heard = (prompt: string) => matchClientVoiceCommand(prompt, 'LB') as CoachSuggestedAction;
    expect(voiceActionRunsAtOnce(heard('weight off'))).toBe(true);
    expect(voiceActionRunsAtOnce(heard('rack it'))).toBe(true);
    for (const prompt of [
      'add 5 pounds',
      'drop 5 pounds',
      'set weight to 50',
      'eccentric mode',
      'next exercise',
      'previous exercise',
      'switch to bench press',
      'skip rest',
      'complete set',
      'toggle weight',
      'weight on',
    ]) {
      expect(voiceActionRunsAtOnce(heard(prompt)), prompt).toBe(false);
    }
  });

  it('finds a weight off anywhere, also next to a command the parser picks first', () => {
    for (const prompt of ['next set, rack it', 'add 5 pounds and kill weight', 'toggle weight off', 'Emergency stop!']) {
      expect(isDisengageVoiceCommand(prompt), prompt).toBe(true);
      expect(voiceActionRunsAtOnce(matchClientVoiceCommand(prompt, 'LB') as CoachSuggestedAction), prompt).toBe(
        prompt === 'Emergency stop!'
      );
    }
    for (const prompt of ['weight on', 'bodyweight offset', 'next set']) {
      expect(isDisengageVoiceCommand(prompt), prompt).toBe(false);
    }
  });

  it("labels the button with what a tap sends, in the lifter's unit", () => {
    expect(matchClientVoiceCommand('add 50 pounds', 'LB')).toMatchObject({ deltaLb: 20, label: 'Add +20 lb' });
    expect(matchClientVoiceCommand('drop 5', 'KG')).toMatchObject({ deltaLb: -11, label: 'Drop -5 kg' });
    expect(matchClientVoiceCommand('add 10 pounds', 'KG')).toMatchObject({ deltaLb: 10, label: 'Add +4.5 kg' });
    // At most the machine's top per cable: 100 lb on a Tonal 1, until /health says otherwise.
    expect(matchClientVoiceCommand('set weight to 300', 'LB')).toMatchObject({ targetLb: 100, label: 'Set Weight to 100 lb' });
    // A weight reads as the dial rounds it, not 39.9 kg.
    expect(matchClientVoiceCommand('set weight to 40 kg', 'KG')).toMatchObject({ targetLb: 88, label: 'Set Weight to 40 kg' });
    // A coach answer's own label ("Add +50 lb") is replaced by what a tap sends.
    expect(voiceActionLabel({ type: 'set_weight_delta', deltaLb: 50, label: 'Add +50 lb' }, 'LB')).toBe('Add +20 lb');
    expect(voiceActionLabel({ type: 'set_weight_target', targetLb: 500, label: 'Set Weight to 500 lb' }, 'LB')).toBe(
      'Set Weight to 100 lb'
    );
    expect(voiceActionLabel({ type: 'skip_rest', label: 'Skip Rest Timer' }, 'LB')).toBe('Skip Rest Timer');
  });

  it('offers a weight as the dial sends it in the current mode', () => {
    const target = matchClientVoiceCommand('set weight to 90', 'LB') as CoachSuggestedAction;
    // Eccentric at +25%: the dial keeps 90 lb and trims the mode's % (setWeightCommand), so the button says 90.
    expect(offeredVoiceAction(target, 'LB', 'eccentric', 25, 45)).toMatchObject({ targetLb: 90, label: 'Set Weight to 90 lb' });
    expect(offeredVoiceAction(target, 'LB', 'standard', 0, 45)).toMatchObject({ targetLb: 90, label: 'Set Weight to 90 lb' });
    expect(offeredVoiceAction(target, 'KG', 'eccentric', 25, 45)).toMatchObject({ targetLb: 90, label: 'Set Weight to 41 kg' });
    // Past the machine's top in any mode: the top.
    const over = { type: 'set_weight_target', targetLb: 150, label: '' } as CoachSuggestedAction;
    expect(offeredVoiceAction(over, 'LB', 'eccentric', 60, 45)).toMatchObject({ targetLb: 100, label: 'Set Weight to 100 lb' });
  });

  it('sends nothing for a load the dial no longer sends as shown', () => {
    const heard = (prompt: string, unit: 'LB' | 'KG' = 'LB') => matchClientVoiceCommand(prompt, unit) as CoachSuggestedAction;
    // Offered in Standard, tapped after a switch to Eccentric at +25%: the base is kept (the % is trimmed), so it fits.
    expect(voiceActionFitsDial(heard('set weight to 90'), 45, 'eccentric', 25)).toBe(true);
    expect(voiceActionFitsDial(heard('set weight to 80'), 45, 'eccentric', 25)).toBe(true);
    // A step past the top or bottom of the range, in any mode.
    expect(voiceActionFitsDial(heard('add 20 pounds'), 90, 'standard', 0)).toBe(false);
    expect(voiceActionFitsDial(heard('add 20 pounds'), 90, 'eccentric', 25)).toBe(false);
    expect(voiceActionFitsDial(heard('drop 5 pounds'), 5, 'standard', 0)).toBe(false);
    expect(voiceActionFitsDial(heard('add 5 pounds'), 90, 'standard', 0)).toBe(true);
    // A kg step lands on the dial's half pounds as it is.
    expect(voiceActionFitsDial(heard('add 1 kg', 'KG'), 50, 'standard', 0)).toBe(true);
    expect(voiceActionFitsDial(heard('skip rest'), 90, 'eccentric', 25)).toBe(true);
    // The dial's range is the machine's in every mode: a mode's extra trims its %, not the weight.
    expect(voiceDialRangeReply('LB', 'eccentric', 25)).toBe('The dial allows 5–100 lb now. Ask the Coach again.');
    expect(voiceDialRangeReply('KG', 'standard', 0)).toBe('The dial allows 2.5–45.5 kg now. Ask the Coach again.');
    expect(matchClientVoiceCommand(voiceDialRangeReply('LB', 'standard', 0), 'LB')).toBeNull();
  });

  it('names the weight a mode change sends only when it moves it into the range, and sends nothing once that changed', () => {
    const eccentric = matchClientVoiceCommand('eccentric mode', 'LB') as CoachSuggestedAction;
    // At 90 lb, Eccentric at its default +25% keeps 90 lb (its % is trimmed to fit): the button names no weight.
    const kept = offeredVoiceAction(eccentric, 'LB', 'standard', 0, 90);
    expect(kept.label).toBe('Switch to Eccentric Mode');
    expect(kept.offeredLb).toBeUndefined();
    expect(offeredVoiceAction(eccentric, 'KG', 'standard', 0, 90).label).toBe('Switch to Eccentric Mode');
    // A weight under the dial's 5 lb floor is sent as 5 lb, and the button says so.
    const lowered = offeredVoiceAction(eccentric, 'LB', 'standard', 0, 2);
    expect(lowered).toMatchObject({ type: 'set_mode', offeredLb: 5, label: 'Switch to Eccentric Mode, 5 lb' });
    const spotter = offeredVoiceAction(matchClientVoiceCommand('spotter mode', 'LB') as CoachSuggestedAction, 'LB', 'standard', 0, 90);
    expect(spotter.label).toBe('Switch to Spotter Mode');
    expect(spotter.offeredLb).toBeUndefined();
    // A tap sends it only while the new mode still sends the weight its button named.
    expect(voiceActionFitsDial(lowered, 2, 'standard', 0)).toBe(true);
    expect(voiceActionFitsDial(lowered, 4, 'standard', 0)).toBe(true);
    expect(voiceActionFitsDial(lowered, 75, 'standard', 0)).toBe(false);
    // A button that named no weight sends the current one, which the new mode keeps, unless it is off the dial.
    expect(voiceActionFitsDial(kept, 90, 'standard', 0)).toBe(true);
    expect(voiceActionFitsDial(kept, 60, 'standard', 0)).toBe(true);
    expect(voiceActionFitsDial(kept, 2, 'standard', 0)).toBe(false);
    // The reply: when the new mode keeps the weight and only the weight its button named changed, it says so; when
    // it would move the weight into the range, it gives the new mode's range; a weight's reply stays the current
    // mode's range.
    expect(voiceActionRangeReply(lowered, 'LB', 'standard', 0, 75)).toBe(VOICE_WEIGHT_CHANGED_REPLY);
    const reply = voiceActionRangeReply(kept, 'LB', 'standard', 0, 2);
    expect(reply).toBe('In Eccentric the dial allows 5–100 lb now. Ask the Coach again.');
    expect(
      voiceActionRangeReply(matchClientVoiceCommand('add 5 pounds', 'LB') as CoachSuggestedAction, 'LB', 'eccentric', 25, 95)
    ).toBe(voiceDialRangeReply('LB', 'eccentric', 25));
    for (const said of [reply, VOICE_WEIGHT_CHANGED_REPLY]) {
      expect(matchClientVoiceCommand(said, 'LB')).toBeNull();
      expect(isDisengageVoiceCommand(said)).toBe(false);
    }
    // An offeredLb a coach answer might carry never survives on a button that names no weight.
    expect(offeredVoiceAction({ ...eccentric, offeredLb: 70 }, 'LB', 'standard', 0, 50).offeredLb).toBeUndefined();
    // A tap still sends the mode with its default modifier: it asks for the mode, and the mode pick (where modes
    // can't combine, the mode alone) gives it its default modifier.
    const sent: unknown[] = [];
    executeCoachSuggestedAction(lowered, {
      ...handlers(),
      setWeightMode: (mode) => {
        const pick = coachModePick('standard', 0, mode, false);
        sent.push(pick);
        return pick;
      },
    });
    expect(sent).toEqual([{ mode: 'eccentric', modifierPct: 25 }]);
  });

  it('checks a mode change against the dial when tapped and says the new mode\'s range', () => {
    const apply = body('applyPendingVoiceAction');
    const fits = apply.indexOf(
      'if (!voiceActionFitsDial(action, telemetry.target_weight_lb, telemetry.profile_mode, telemetry.modifier_pct, activeBar)) {'
    );
    expect(fits).toBeGreaterThanOrEqual(0);
    const refused = apply.slice(fits, apply.indexOf('return;', fits)).replace(/\s+/g, ' ');
    // The range in bar totals on a Smart Bar move.
    expect(refused).toContain(
      'const reply = voiceActionRangeReply( action, activeUnit, telemetry.profile_mode, telemetry.modifier_pct, telemetry.target_weight_lb, activeBar );'
    );
    const take = body('takeHeardVoiceAction');
    expect(take).toContain('targetWeightLb,');
    expect(view).toContain('targetWeightLb: telemetry.target_weight_lb,');
  });

  it('offers no engage: one tap must not engage the motor', () => {
    const heard = (prompt: string) => matchClientVoiceCommand(prompt, 'LB') as CoachSuggestedAction;
    expect(voiceActionNeedsEngageControl(heard('weight on'))).toBe(true);
    expect(voiceActionNeedsEngageControl(heard('engage weight'))).toBe(true);
    expect(voiceActionNeedsEngageControl(heard('toggle weight'))).toBe(true);
    for (const prompt of ['add 5 pounds', 'eccentric mode', 'next exercise', 'skip rest', 'complete set', 'weight off']) {
      expect(voiceActionNeedsEngageControl(heard(prompt)), prompt).toBe(false);
    }
    expect(matchClientVoiceCommand(VOICE_ENGAGE_REPLY, 'LB')).toBeNull();
    expect(isDisengageVoiceCommand(VOICE_ENGAGE_REPLY)).toBe(false);
    expect(matchClientVoiceCommand(VOICE_SUGGESTION_REPLY, 'LB')).toBeNull();
  });

  it('holds a tapped load or mode change while the weight is on', () => {
    const heard = (prompt: string) => matchClientVoiceCommand(prompt, 'LB') as CoachSuggestedAction;
    for (const prompt of ['add 5 pounds', 'drop 5 pounds', 'set weight to 50', 'eccentric mode']) {
      expect(voiceActionWaitsForWeightOff(heard(prompt)), prompt).toBe(true);
    }
    for (const prompt of ['next exercise', 'skip rest', 'complete set']) {
      expect(voiceActionWaitsForWeightOff(heard(prompt)), prompt).toBe(false);
    }
  });

  it('speaks a weight-off phrase as "motor off", so its own microphone sends no weight off', () => {
    const spoken = spokenVoiceText('Great set. Rack it and recover, then weight off for good.');
    expect(spoken).toBe('Great set. motor off and recover, then motor off for good.');
    expect(isDisengageVoiceCommand(spoken)).toBe(false);
    // As the kiosk's spokenCoachText: any separator, hidden characters, and never inside a longer word.
    expect(spokenVoiceText('Weight-off now, then rest.')).toBe('motor off now, then rest.');
    expect(spokenVoiceText('Rack. It!')).toBe('motor off!');
    expect(spokenVoiceText('r\u00ADack it')).toBe('motor off');
    expect(spokenVoiceText('Your bodyweight offset is fine.')).toBe('Your bodyweight offset is fine.');
    expect(spokenVoiceText('Rack it, rack it!')).toBe('motor off, motor off!');
    expect(spokenVoiceText('Déjà vu: rack it.')).toBe('Déjà vu: motor off.');
    expect(spokenVoiceText('Unrack it carefully.')).toBe('Unrack it carefully.');
    // × and ÷ aren't letters: a phrase next to one is still a phrase.
    expect(spokenVoiceText('2×rack it')).toBe('2×motor off');
  });

  it('builds its patterns only from regex features every supported browser has (ES2018 build target)', () => {
    // A RegExp made at runtime isn't transpiled: one older browsers can't parse throws as the module loads.
    const source = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/utils/voiceCommands.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    expect(source).not.toContain('(?<');
    expect(source).not.toContain('\\p{');
  });

  it('confirms a kg step as the button showed it', async () => {
    const reply = await executeCoachSuggestedAction(
      { type: 'set_weight_delta', deltaLb: 5, label: 'Add +2.3 kg' },
      { ...handlers(), activeUnit: 'KG' }
    );
    expect(reply).toContain('Adding 2.3 kilograms.');
  });

  it("confirms each command in words that the microphone hearing them doesn't read as a command", async () => {
    for (const prompt of [
      'add 5 pounds',
      'drop 5 pounds',
      'set weight to 50',
      'eccentric mode',
      'chains mode',
      'next exercise',
      'previous exercise',
      'switch to bench press',
      'skip rest',
      'complete set',
      'toggle weight',
      'weight on',
      'weight off',
    ]) {
      const action = matchClientVoiceCommand(prompt, 'LB') as CoachSuggestedAction;
      const reply = await executeCoachSuggestedAction(action, handlers());
      expect(matchClientVoiceCommand(reply, 'LB'), `${prompt} -> ${reply}`).toBeNull();
      expect(isDisengageVoiceCommand(reply), `${prompt} -> ${reply}`).toBe(false);
    }
    expect(executeCoachSuggestedAction({ type: 'set_weight_enabled', enabled: false, label: 'Turn Weight Off' }, handlers())).toBe(
      'Weight release requested.'
    );
  });

  // No React test harness: pins the wiring from source.
  const view = fs
    .readFileSync(path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'), 'utf8')
    .replace(/\r\n/g, '\n');
  const body = (name: string) => {
    const start = view.indexOf(`\n  const ${name} = async (`);
    expect(start, name).toBeGreaterThanOrEqual(0);
    return view.slice(start, view.indexOf('\n  };\n', start));
  };

  it('runs a heard weight off first, even with no lifter active, and nothing else without a tap', () => {
    const ask = body('askCompanionCoach');
    expect(ask).toContain('const weightOff = isDisengageVoiceCommand(trimmed);');
    const weightOff = ask.indexOf('if (weightOff) {');
    expect(weightOff).toBeGreaterThanOrEqual(0);
    expect(ask.indexOf('await runVoiceAction(VOICE_WEIGHT_OFF_ACTION, ask);')).toBeGreaterThan(weightOff);
    expect(ask.indexOf('if (!activeUser) return;')).toBeGreaterThan(weightOff);
    expect(ask).not.toContain('executeCompanionVoiceAction');
    expect(ask.split('runVoiceAction(').length - 1).toBe(1);
    expect(ask).toContain('await takeHeardVoiceAction(fastAction, ask, workoutAt, restAt);');
    expect(ask).toContain('await takeHeardVoiceAction(safeServerAction, ask, workoutAt, restAt);');

    const take = body('takeHeardVoiceAction');
    // A stale ask does nothing at all, not even a weight off the coach suggested.
    const stale = take.indexOf('if (ask !== voiceAskSeqRef.current) return;');
    expect(stale).toBeGreaterThanOrEqual(0);
    const runsAtOnce = take.indexOf('if (voiceActionRunsAtOnce(action)) {');
    expect(runsAtOnce).toBeGreaterThan(stale);
    const run = take.indexOf('await runVoiceAction(action, ask);');
    expect(run).toBeGreaterThan(runsAtOnce);
    expect(run).toBeLessThan(take.indexOf('return;', runsAtOnce));
    expect(take.split('runVoiceAction(').length - 1).toBe(1);
    const engage = take.indexOf('if (voiceActionNeedsEngageControl(action)) {');
    expect(engage).toBeGreaterThan(run);
    expect(take.slice(engage, take.indexOf('return;', engage))).toContain('setVoiceCoachReply(VOICE_ENGAGE_REPLY);');
    const offer = take.indexOf(
      'setPendingVoiceAction(offeredVoiceAction(action, unit, profileMode, modifierPct, targetWeightLb, bar));'
    );
    expect(offer).toBeGreaterThan(take.indexOf('return;', engage));
    // Offered, not spoken: the phone's own microphone would hear it.
    expect(take).not.toContain('speakCoachAudio');
    // A coach answer's plain reply is shown and spoken only for the current ask.
    const reply = ask.indexOf('setVoiceCoachReply(data.reply);');
    expect(ask.lastIndexOf('ask === voiceAskSeqRef.current', reply)).toBeGreaterThan(ask.indexOf('if (res.ok) {'));
  });

  it('applies the offered command on a tap, but no weight change while the weight is on', () => {
    const apply = body('applyPendingVoiceAction');
    const engaged = apply.indexOf('if (telemetry.weight_enabled && voiceActionWaitsForWeightOff(action)) {');
    expect(engaged).toBeGreaterThanOrEqual(0);
    const applied = apply.indexOf('await runVoiceAction(action, undefined, true)');
    expect(applied).toBeGreaterThan(apply.indexOf('return;', engaged));
    expect(apply.indexOf('setPendingVoiceAction((current)')).toBeGreaterThan(apply.indexOf('return;', engaged));
    // A load the dial no longer sends as shown sends nothing.
    const fits = apply.indexOf(
      'if (!voiceActionFitsDial(action, telemetry.target_weight_lb, telemetry.profile_mode, telemetry.modifier_pct, activeBar)) {'
    );
    expect(fits).toBeGreaterThan(apply.indexOf('return;', engaged));
    expect(applied).toBeGreaterThan(apply.indexOf('return;', fits));
    // The motor also refuses it under load, whatever this phone's telemetry says.
    expect(view).toContain('setTargetWeight: setCoachWeight,');
    expect(view).toContain('setWeightMode: (mode) => setWeightMode(mode, setCoachWeight),');
    const hook = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    const coachWeight = hook.indexOf('const setCoachWeight = useCallback(');
    expect(coachWeight).toBeGreaterThanOrEqual(0);
    expect(hook.slice(coachWeight, hook.indexOf('\n  );\n', coachWeight))).toContain(
      'sendWs(setWeightMessage(weightLb, profile, modifierPct, true));'
    );
    const button = view.indexOf('onClick={() => void applyPendingVoiceAction()}');
    expect(button).toBeGreaterThanOrEqual(0);
    expect(view.slice(button, view.indexOf('</button>', button))).toContain('Apply: {pendingVoiceAction.label}');
  });

  it('drops an offer when Voice stops or the lifter changes, and a slower answer brings none back', () => {
    const stop = view.indexOf('\n  const stopCompanionVoice = () => {');
    const stopBody = view.slice(stop, view.indexOf('\n  };\n', stop));
    expect(stopBody).toContain('voiceAskSeqRef.current++;');
    expect(stopBody).toContain('voiceHeardSeqRef.current++;');
    expect(stopBody).toContain('setPendingVoiceAction(null);');
    const lifter = view.indexOf('}, [activeUser?.id]);');
    const effect = view.slice(view.lastIndexOf('useEffect(', lifter), lifter);
    expect(effect).toContain('voiceAskSeqRef.current++;');
    expect(effect).toContain('setPendingVoiceAction(null);');
    // A lifter change isn't speech: a tap whose own set log rotates the Work-In lifter keeps its reply.
    expect(effect).not.toContain('voiceHeardSeqRef');
    const ask = body('askCompanionCoach');
    expect(ask.indexOf('voiceHeardSeqRef.current++;')).toBeGreaterThan(ask.indexOf('const ask = ++voiceAskSeqRef.current;'));
    expect(view.split('voiceHeardSeqRef.current++;').length - 1).toBe(2);
  });

  it("shows and speaks a command's reply only while it is still the latest; a stale tap's result is a toast", () => {
    const run = body('runVoiceAction');
    expect(run).toContain(
      'const runVoiceAction = async (action: CoachSuggestedAction, ask?: number, tapped = false) => {'
    );
    const started = run.indexOf('const tappedAt = voiceHeardSeqRef.current;');
    expect(started).toBeGreaterThanOrEqual(0);
    const done = run.indexOf('await executeCompanionVoiceActionRef.current(action);');
    expect(done).toBeGreaterThan(started);
    // A heard command is stale on any newer ask (speech, Voice stopping, a lifter change); a tap only on speech.
    expect(run.indexOf(
      'const stale = ask !== undefined ? ask !== voiceAskSeqRef.current : tappedAt !== voiceHeardSeqRef.current;'
    )).toBeGreaterThan(done);
    const stale = run.indexOf('if (stale) {');
    expect(stale).toBeGreaterThan(done);
    const staleBody = run.slice(stale, run.indexOf('return confirmText;', stale));
    // A stale command is never spoken and never replaces the newer reply line; a tap's result is still a toast.
    expect(staleBody).toContain('if (ask === undefined) showToast(`${action.label}: ${said}`);');
    expect(staleBody).not.toContain('speakCoachAudio');
    expect(staleBody).not.toContain('setVoiceCoachReply');
    const fresh = run.indexOf('return confirmText;', stale);
    for (const shown of ['setVoiceCoachReply(', 'showToast(`${action.label}: ${said}`);', 'speakCoachAudio(']) {
      expect(run.indexOf(shown, fresh), shown).toBeGreaterThan(fresh);
    }
    // A tap passes no ask: "Could not log the set." still shows after Voice stops or another utterance.
    const apply = body('applyPendingVoiceAction');
    // A tap passes no ask: its reply is stale only on Voice stopping or a newer utterance.
    expect(apply).toContain('await runVoiceAction(action, undefined, true)');
    expect(apply).not.toContain('runVoiceAction(action, ask');
  });

  it('offers a set, a step or a rest skip only for the workout it was heard in', () => {
    const offered = (prompt: string) => matchClientVoiceCommand(prompt, 'LB') as CoachSuggestedAction;
    for (const prompt of ['complete set', 'next exercise', 'skip rest']) {
      expect(voiceActionFollowsWorkout(offered(prompt)), prompt).toBe(true);
    }
    for (const prompt of ['add 5 pounds', 'set weight to 45 pounds']) {
      expect(voiceActionFollowsWorkout(offered(prompt)), prompt).toBe(false);
    }
    const step = (stepIndex: number, setNumber: number) => ({ stepIndex, setNumber });
    const at = voiceWorkoutPosition('s1', 'ex-bench', step(0, 1), 3);
    expect(voiceWorkoutPosition('s1', 'ex-bench', step(0, 2), 3)).not.toBe(at);
    expect(voiceWorkoutPosition('s1', 'ex-bench', step(1, 1), 3)).not.toBe(at);
    expect(voiceWorkoutPosition('s1', 'ex-squat', step(0, 1), 3)).not.toBe(at);
    expect(voiceWorkoutPosition('s2', 'ex-bench', step(0, 1), 3)).not.toBe(at);
    expect(voiceWorkoutPosition('s1', 'ex-bench', step(0, 1), 3)).toBe(at);
    // In Free Lift no step changes: a set logged here or by another client is a new set boundary.
    expect(voiceWorkoutPosition('s1', 'ex-bench', null, 4)).not.toBe(voiceWorkoutPosition('s1', 'ex-bench', null, 3));
    // A Skip Rest is also bound to its rest timer: a new rest or time added elsewhere is a different one.
    const skip = offered('skip rest');
    expect(voiceOfferMovedOn(skip, at, 1000, at, 1000)).toBe(false);
    expect(voiceOfferMovedOn(skip, at, 1000, at, 16000)).toBe(true);
    expect(voiceOfferMovedOn(skip, at, 1000, at, null)).toBe(true);
    expect(voiceOfferMovedOn(offered('complete set'), at, 1000, at, 16000)).toBe(false);
    expect(voiceOfferMovedOn(offered('complete set'), at, 1000, voiceWorkoutPosition('s1', 'ex-bench', step(0, 2), 3), 1000)).toBe(true);
    expect(voiceOfferMovedOn(offered('add 5 pounds'), at, 1000, 'elsewhere', null)).toBe(false);
    // Its reply is shown, never read back as a command.
    expect(matchClientVoiceCommand(VOICE_WORKOUT_CHANGED_REPLY, 'LB')).toBeNull();
    expect(isDisengageVoiceCommand(VOICE_WORKOUT_CHANGED_REPLY)).toBe(false);

    // Another control moving the workout on drops such an offer, and one heard before it moved isn't made.
    const position = view.indexOf('const voiceWorkoutAt = voiceWorkoutPosition(');
    expect(position).toBeGreaterThanOrEqual(0);
    expect(view.slice(position, view.indexOf(');', position))).toContain('setGeneration');
    // The hook publishes the generation at every reset of the set's reps (a log here, a matching set_logged).
    const hook = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    const reset = hook.indexOf('const resetSetReps = useCallback(() => {');
    expect(reset).toBeGreaterThanOrEqual(0);
    expect(hook.slice(reset, hook.indexOf('}, [publishSetReps]);', reset))).toContain(
      'setSetGeneration(setRepTrackerRef.current.generation);'
    );
    // The workout position or the rest timer changing drops the offer only if it no longer matches where the
    // offer was heard: one made from the new position before the effect runs stays.
    const rest = view.indexOf('const voiceRestAt = sessionState.restTimerEndsAt ?? null;');
    expect(rest).toBeGreaterThan(position);
    const drop = view.slice(rest, view.indexOf('}, [voiceWorkoutAt, voiceRestAt]);', rest));
    expect(drop).toContain('const heard = pendingVoiceHeardAtRef.current;');
    expect(drop).toContain('voiceOfferMovedOn(current, heard.workoutAt, heard.restAt, voiceWorkoutAt, voiceRestAt)');
    const ask = body('askCompanionCoach');
    expect(ask).toContain('const { workoutAt, restAt } = heardAt;');
    expect(ask).toContain('await takeHeardVoiceAction(fastAction, ask, workoutAt, restAt);');
    const take = body('takeHeardVoiceAction');
    const changed = take.indexOf('if (voiceOfferMovedOn(action, workoutAt, restAt, workoutNow, restNow)) {');
    expect(changed).toBeGreaterThanOrEqual(0);
    expect(take.slice(changed, take.indexOf('return;', changed))).toContain(
      'setVoiceCoachReply(VOICE_WORKOUT_CHANGED_REPLY);'
    );
    // The offer records where it was heard as it is made.
    const recorded = take.indexOf('pendingVoiceHeardAtRef.current = { workoutAt, restAt };');
    expect(recorded).toBeGreaterThan(take.indexOf('return;', changed));
    expect(take.indexOf('setPendingVoiceAction(offeredVoiceAction(')).toBeGreaterThan(recorded);
    // A tap checks it again before anything is sent: the render it came from may not have dropped it yet.
    const apply = body('applyPendingVoiceAction');
    const recheck = apply.indexOf('if (voiceOfferMovedOn(action, heard.workoutAt, heard.restAt, workoutNow, restNow)) {');
    expect(recheck).toBeGreaterThanOrEqual(0);
    const recheckBody = apply.slice(recheck, apply.indexOf('return;', recheck));
    expect(recheckBody).toContain('setVoiceCoachReply(VOICE_WORKOUT_CHANGED_REPLY);');
    expect(recheckBody).not.toContain('runVoiceAction');
    expect(apply.indexOf('await runVoiceAction(action, undefined, true)')).toBeGreaterThan(
      apply.indexOf('return;', recheck)
    );
  });

  // The recognizer's result handler, from its assignment to the end of its pause timer.
  const onResult = () => {
    const start = view.indexOf('recognition.onresult = (event) => {');
    expect(start).toBeGreaterThanOrEqual(0);
    return view.slice(start, view.indexOf('}, 1200);', start));
  };

  it('checks a workout offer against where the words were first heard, not where it is after the pause', () => {
    const result = onResult();
    // The first words of an utterance record where the workout stood...
    expect(result).toContain('const pendingHeardAt = voicePendingHeardAtRef.current;');
    const capture = result.indexOf('if (!voicePendingRef.current || !pendingHeardAt) {');
    expect(capture).toBeGreaterThanOrEqual(0);
    const captureBody = result.slice(capture, result.indexOf('} else if', capture));
    expect(captureBody).toContain('const { workoutAt, restAt, lifterId, bar } = voiceLatestRef.current;');
    expect(captureBody.replace(/\s+/g, ' ')).toContain(
      'voicePendingHeardAtRef.current = { workoutAt, restAt, lifterId, overOwnSpeech: companionSpeechMayBeHeard(), bar, };'
    );
    expect(capture).toBeLessThan(result.indexOf('voicePendingRef.current = trimmed;'));
    // ...and the pause hands it on with the words.
    const timer = result.slice(result.indexOf('voicePauseTimerRef.current = setTimeout(() => {'));
    expect(timer).toContain('const heardAt = voicePendingHeardAtRef.current;');
    expect(timer).toContain('void askCompanionCoachRef.current(query, heardAt);');
    const ask = body('askCompanionCoach');
    expect(ask).toContain('const askCompanionCoach = async (promptText: string, heardAt: VoiceHeardAt) => {');
    expect(ask).not.toContain('restAt } = voiceLatestRef.current');
    expect(ask).not.toContain('voiceLatestRef.current.workoutAt');
  });

  it('ignores what a recognizer delivers once Voice stopped or it was replaced', () => {
    const result = onResult();
    const guard = result.indexOf('if (!voiceMicActiveRef.current || voiceRecognitionRef.current !== recognition) {');
    expect(guard).toBeGreaterThanOrEqual(0);
    // Before anything is recorded, shown or timed: only a weight off in it is still sent.
    expect(guard).toBeLessThan(result.indexOf('if (trimmed) {'));
    const guardBody = result.slice(guard, result.indexOf('return;', guard));
    expect(guardBody.replace(/\s+/g, ' ')).toContain(
      'if (isDisengageVoiceCommand(trimmed)) { showHeardVoice(trimmed); void runVoiceAction(VOICE_WEIGHT_OFF_ACTION); }'
    );
    for (const acts of ['askCompanionCoachRef', 'setTimeout', 'setLastVoiceHeard', 'voicePendingRef']) {
      expect(guardBody).not.toContain(acts);
    }
    const stop = view.indexOf('\n  const stopCompanionVoice = () => {');
    const stopBody = view.slice(stop, view.indexOf('\n  };\n', stop));
    // A weight off said just before Voice went off is still sent; the rest is dropped.
    const weightOff = stopBody.indexOf(
      'if (isDisengageVoiceCommand(voicePendingRef.current)) {'
    );
    expect(weightOff).toBeGreaterThanOrEqual(0);
    expect(weightOff).toBeLessThan(stopBody.indexOf("voicePendingRef.current = '';"));
    expect(stopBody).toContain("voicePendingRef.current = '';");
    expect(stopBody).toContain('voicePendingHeardAtRef.current = null;');
    expect(stopBody.indexOf('voiceRecognitionRef.current = null;')).toBeGreaterThan(
      stopBody.indexOf('voiceRecognitionRef.current?.stop();')
    );
  });

  it('acts on what a recognizer heard when it ends and Voice restarts it, as the restart drops it', () => {
    const start = view.indexOf('recognition.onend = () => {');
    expect(start).toBeGreaterThanOrEqual(0);
    const relaunch = view.indexOf('voiceRelaunchTimerRef.current = setTimeout(launchRecognition, 150);', start);
    expect(relaunch).toBeGreaterThan(start);
    const end = view.slice(start, relaunch);
    // Voice off: nothing restarts; a recognizer already replaced: neither does it.
    const off = end.indexOf('if (!voiceMicActiveRef.current) {');
    expect(off).toBeGreaterThanOrEqual(0);
    expect(end.slice(off, end.indexOf('return;', off))).toContain('setIsVoiceListening(false);');
    const replaced = end.indexOf('if (voiceRecognitionRef.current !== recognition) return;');
    expect(replaced).toBeGreaterThan(off);
    const submit = end.indexOf('if (query && heardAt) void askCompanionCoachRef.current(query, heardAt);');
    expect(submit).toBeGreaterThan(replaced);
    expect(end.indexOf('clearTimeout(voicePauseTimerRef.current);')).toBeGreaterThan(replaced);
    // Voice stopping or starting again clears a restart still waiting, so only one recognizer runs.
    const stop = view.indexOf('\n  const stopCompanionVoice = () => {');
    expect(view.slice(stop, view.indexOf('\n  };\n', stop))).toContain('clearTimeout(voiceRelaunchTimerRef.current);');
    const launchStart = view.indexOf('const launchRecognition = () => {');
    expect(view.slice(launchStart, view.indexOf('recognition.onresult', launchStart))).toContain(
      'clearTimeout(voiceRelaunchTimerRef.current);'
    );
    // Each recognizer counts the results it handed over itself: an older one's late result never rereads a
    // sentence already acted on.
    expect(view).not.toContain('voiceLastSubmittedIdxRef');
    expect(view.slice(launchStart, view.indexOf('recognition.onresult', launchStart))).toContain('let submittedIdx = 0;');
    expect(onResult()).toContain('for (let i = submittedIdx; i < event.results.length; i += 1) {');
    expect(onResult()).toContain('submittedIdx = event.results.length;');
    // Leaving the view still sends a weight off heard just before.
    const unmount = view.indexOf('// A weight off heard just before leaving the view is still sent.');
    expect(unmount).toBeGreaterThanOrEqual(0);
    expect(view.slice(unmount, view.indexOf('}, []);', unmount))).toContain(
      'void executeCompanionVoiceActionRef.current(VOICE_WEIGHT_OFF_ACTION);'
    );
    // The relaunch clears what is pending, so it must be taken first.
    const launch = view.indexOf('const launchRecognition = () => {');
    expect(view.slice(launch, view.indexOf('recognition.onresult', launch))).toContain("voicePendingRef.current = '';");
  });

  it('runs only a weight off heard while its own speech may be playing', () => {
    // The local coach's velocity reply, as the Companion speaks it, holds a command: heard back, it would be offered.
    const spoken = spokenVoiceText(
      'Velocity dropped 30% on Bench Press—rack the weight or switch to Spotter mode to protect form.'
    );
    expect(isDisengageVoiceCommand(spoken)).toBe(false);
    expect(matchClientVoiceCommand(spoken, 'LB')?.type).toBe('set_mode');
    // While it speaks, and for a moment after, what the microphone hears may be its own speech.
    const own = (speaking: boolean, startedAtMs: number | null, endedAtMs: number | null) => ({
      speaking,
      startedAtMs,
      limitMs: ownSpeechLimitMs('Velocity dropped 30% on Bench Press.'),
      endedAtMs,
    });
    expect(heardOverOwnSpeech(own(true, 9_000, null), 10_000)).toBe(true);
    expect(heardOverOwnSpeech(own(false, 5_000, 10_000 - OWN_SPEECH_TAIL_MS + 1), 10_000)).toBe(true);
    expect(heardOverOwnSpeech(own(false, 5_000, 10_000 - OWN_SPEECH_TAIL_MS), 10_000)).toBe(false);
    expect(heardOverOwnSpeech(own(false, null, null), 10_000)).toBe(false);
    // A speaking flag a browser left set (speech cut off with no end event) stops counting once the speech it
    // could be has had time to finish, and counts not at all with no speech of its own.
    const limit = ownSpeechLimitMs('Velocity dropped 30% on Bench Press.');
    expect(heardOverOwnSpeech(own(true, 10_000 - limit + 1, null), 10_000)).toBe(true);
    expect(heardOverOwnSpeech(own(true, 10_000 - limit, null), 10_000)).toBe(false);
    expect(heardOverOwnSpeech(own(true, null, null), 10_000)).toBe(false);
    expect(ownSpeechLimitMs('a'.repeat(300))).toBeGreaterThan(ownSpeechLimitMs('a'.repeat(30)));
    // Such an utterance changes nothing, unless it holds a weight off, which the Companion never says.
    const ask = body('askCompanionCoach');
    const gate = ask.indexOf('if ((heardAt.overOwnSpeech || otherLifter || !activeUser) && !weightOff) {');
    expect(gate).toBeGreaterThan(ask.indexOf('const weightOff = isDisengageVoiceCommand(trimmed);'));
    expect(gate).toBeLessThan(ask.indexOf('showHeardVoice(trimmed);'));
    expect(gate).toBeLessThan(ask.indexOf('const ask = ++voiceAskSeqRef.current;'));
    expect(gate).toBeLessThan(ask.indexOf('setPendingVoiceAction(null);'));
    // A command in it is noted in a toast (not spoken), so the reply it came from stays on screen.
    const gateBody = ask.slice(gate, ask.indexOf('\n    }\n', gate));
    // Only with a lifter active, as only then would saying it again do anything.
    expect(gateBody.replace(/\s+/g, ' ')).toContain(
      'if (heardAt.overOwnSpeech && !otherLifter && activeUser && matchClientVoiceCommand(trimmed, activeUnit)) { showToast(VOICE_OVER_OWN_SPEECH_REPLY); }'
    );
    expect(gateBody).toContain('return;');
    for (const acts of ['runVoiceAction', 'setPendingVoiceAction', 'setVoiceCoachReply', 'speakCoachAudio', 'fetch(']) {
      expect(gateBody).not.toContain(acts);
    }
    expect(matchClientVoiceCommand(VOICE_OVER_OWN_SPEECH_REPLY, 'LB')).toBeNull();
    expect(isDisengageVoiceCommand(VOICE_OVER_OWN_SPEECH_REPLY)).toBe(false);
    // Speech that starts during an utterance marks it too.
    expect(onResult()).toContain('} else if (!pendingHeardAt.overOwnSpeech && companionSpeechMayBeHeard()) {');
    expect(onResult()).toContain('voicePendingHeardAtRef.current = { ...pendingHeardAt, overOwnSpeech: true };');
    // Speaking, or queued to speak, after the Companion spoke is its own speech; with none, nothing is.
    const g = globalThis as { window?: unknown; SpeechSynthesisUtterance?: unknown };
    const hadWindow = 'window' in g;
    const previous = g.window;
    const previousUtterance = g.SpeechSynthesisUtterance;
    const synth = { speaking: true, pending: false, cancel: () => {}, speak: () => {} };
    try {
      g.window = { speechSynthesis: synth };
      g.SpeechSynthesisUtterance = class {
        rate = 1;
        pitch = 1;
        onend: (() => void) | null = null;
        onerror: (() => void) | null = null;
        constructor(public text: string) {}
      };
      // Another page's (or a stuck) speaking flag before the Companion ever spoke isn't its speech.
      expect(companionSpeechMayBeHeard()).toBe(false);
      speakCoachAudio('Velocity dropped 30% on Bench Press.');
      expect(companionSpeechMayBeHeard()).toBe(true);
      Object.assign(synth, { speaking: false, pending: true });
      expect(companionSpeechMayBeHeard()).toBe(true);
      Object.assign(synth, { speaking: false, pending: false });
      expect(companionSpeechMayBeHeard()).toBe(false);
    } finally {
      if (hadWindow) g.window = previous;
      else delete g.window;
      if (previousUtterance === undefined) delete g.SpeechSynthesisUtterance;
      else g.SpeechSynthesisUtterance = previousUtterance;
    }
    // The time its speech ended is kept for the moment after.
    const voice = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/utils/voiceCommands.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    const speak = voice.slice(voice.indexOf('export function speakCoachAudio('));
    expect(speak.slice(0, speak.indexOf('window.speechSynthesis.speak(utter);'))).toContain(
      'utter.onend = utter.onerror = () => {\n      ownSpeechEndedAtMs = monotonicNowMs();'
    );
  });

  it('says nothing was sent when the connection to the Tonal is down, and Next or Prev when nothing moved', async () => {
    const down = (): VoiceActionHandlers => ({
      ...handlers(),
      setTargetWeight: () => false,
      setWeightEnabled: () => false,
      toggleWeight: () => false,
      setWeightMode: () => false,
      stepRoutine: () => 'not_connected',
      selectExercise: () => false,
      skipRest: () => false,
    });
    const run = (action: Partial<CoachSuggestedAction>, h: VoiceActionHandlers) =>
      Promise.resolve(executeCoachSuggestedAction({ label: 'x', ...action } as CoachSuggestedAction, h));
    // A weight off that went nowhere says so, and names only the power switch: a handle or Tonal button toggles
    // the weight, and the state is unknown. A toggle only says nothing was sent.
    expect(await run({ type: 'set_weight_enabled', enabled: false }, down())).toBe(VOICE_WEIGHT_OFF_NOT_SENT_REPLY);
    expect(await run({ type: 'toggle_weight' }, down())).toBe(VOICE_NOT_SENT_REPLY);
    // No not-sent reply tells the lifter to press a control on the machine: any of them may toggle the weight on.
    for (const reply of [VOICE_NOT_SENT_REPLY, VOICE_NOT_SENT_TAP_AGAIN_REPLY, VOICE_WEIGHT_OFF_NOT_SENT_REPLY]) {
      expect(reply, reply).not.toMatch(/\b(?:controls?|handle|press|release|weight)\b/i);
    }
    expect(VOICE_WEIGHT_OFF_NOT_SENT_REPLY).toContain('the power switch on the back of the Tonal');
    for (const action of [
      { type: 'set_weight_delta', deltaLb: 5 },
      { type: 'set_weight_target', targetLb: 50 },
      { type: 'set_mode', mode: 'eccentric' },
      { type: 'next_exercise' },
      { type: 'prev_exercise' },
      { type: 'select_exercise', exerciseQuery: 'bench' },
      { type: 'skip_rest' },
      { type: 'set_weight_enabled', enabled: true },
    ] as Partial<CoachSuggestedAction>[]) {
      expect(await run(action, down()), action.type).toBe(VOICE_NOT_SENT_REPLY);
    }
    // Next or Prev with nothing to move to says nothing changed.
    const stuck = { ...handlers(), stepRoutine: () => 'unchanged' as const };
    expect(await run({ type: 'next_exercise' }, stuck)).toBe(VOICE_STEP_UNCHANGED_REPLY);
    expect(await run({ type: 'prev_exercise' }, stuck)).toBe(VOICE_STEP_UNCHANGED_REPLY);
    // Sent (or a handler that can't tell): the usual replies.
    expect(await run({ type: 'set_weight_enabled', enabled: false }, handlers())).toBe('Weight release requested.');
    // A sent engage (the web kiosk view runs a heard "weight on") says only that it was requested, not that the
    // weight is on.
    expect(await run({ type: 'set_weight_enabled', enabled: true }, handlers())).toBe('Engage requested.');
    expect(await run({ type: 'next_exercise' }, { ...handlers(), stepRoutine: () => 'moved' })).toBe('Moving on.');
    // None of them reads as a command or a weight off to a microphone hearing it, as written too: the web kiosk
    // view speaks these replies without spokenVoiceText.
    for (const reply of [
      VOICE_NOT_SENT_REPLY,
      VOICE_NOT_SENT_TAP_AGAIN_REPLY,
      VOICE_WEIGHT_OFF_NOT_SENT_REPLY,
      VOICE_STEP_UNCHANGED_REPLY,
      VOICE_UNCONFIRMED_REPLY,
      'Engage requested.',
    ]) {
      for (const heard of [reply, spokenVoiceText(reply)]) {
        expect(matchClientVoiceCommand(heard, 'LB'), heard).toBeNull();
        expect(isDisengageVoiceCommand(heard), heard).toBe(false);
      }
    }
    // The hook says whether a frame went out: the socket send, and the senders a voice command uses.
    const hook = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8')
      .replace(/\r\n/g, '\n');
    const sendWs = hook.slice(hook.indexOf('const sendWs = useCallback('), hook.indexOf('}, []);', hook.indexOf('const sendWs = useCallback(')));
    expect(sendWs).toContain('return true;');
    expect(sendWs).toContain('return false;');
    // Each returns whether it went out (and, once it did, says if the weight was lowered: noteWeightClamp).
    for (const flagged of [', true', '']) {
      expect(hook).toContain(
        `const sent = sendWs(setWeightMessage(weightLb, profile, modifierPct${flagged}));\n      if (sent) noteWeightClamp(weightLb, profile, modifierPct);\n      return sent;`
      );
    }
    expect(hook).toContain('return send(telemetry.target_weight_lb, pick.mode, pick.modifierPct) === false ? false : pick;');
    expect(hook).toContain("const sent = sendWs({ type: enabled ? 'enable_weight' : 'disable_weight' });");
    expect(hook).toContain("const sent = sendWs({ type: 'toggle_weight' });");
    // A safety notice is cleared only once its request went out; one that couldn't go says the connection is down.
    expect(hook).toMatch(/if \(sent\) setSafetyEvent\(null\);\s*else showMotorNotice\(NOT_CONNECTED\);\s*return sent;/);
    const explicitWeight = hook.split('const setWeightEnabled = useCallback(')[1].split('return sent;')[0];
    expect(explicitWeight).toContain("notice: 'clear' | 'preserve' = 'clear'");
    expect(explicitWeight).toMatch(/if \(!sent\) showMotorNotice\(NOT_CONNECTED\);\s*else if \(notice === 'clear'\) setSafetyEvent\(null\);/);
    expect(explicitWeight.match(/setSafetyEvent\(/g)).toHaveLength(1);
    // No "done" chime for a command that sent nothing, in either view.
    expect(voiceReplySentNothing(VOICE_NOT_SENT_REPLY)).toBe(true);
    expect(voiceReplySentNothing(VOICE_WEIGHT_OFF_NOT_SENT_REPLY)).toBe(true);
    expect(voiceReplySentNothing('Weight release requested.')).toBe(false);
    const chime =
      "if (typeof reply !== 'string' || !voiceReplySentNothing(reply)) soundEngine.playVoiceCommandExecuted();";
    const kioskSource = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'), 'utf8')
      .replace(/\r\n/g, '\n');
    for (const source of [view, kioskSource]) {
      expect(source).toContain(chime);
      expect(source.match(/soundEngine\.playVoiceCommandExecuted\(\)/g)?.length).toBe(1);
    }
    expect(hook).not.toMatch(/setSafetyEvent\(null\);\n\s*(?:return )?sendWs\(/);
    expect(hook).toContain("skipRest: () => { rememberRest(0); return sendWs({ type: 'skip_rest_timer' }); },");
    const step = hook.slice(hook.indexOf('const stepRoutine = useCallback('), hook.indexOf('const toggleSoundMuted'));
    expect(step.match(/return 'not_connected';/g)?.length).toBe(2);
    // A step's load, a side switch (nothing to send) and a free exercise
    expect(step.match(/return 'moved';/g)?.length).toBe(3);
    expect(step.match(/return 'unchanged';/g)?.length).toBe(4);
    const guard = step.indexOf('if (installedSession.current || routineSteps.length > 0)');
    expect(guard).toBeGreaterThan(-1);
    expect(step.slice(guard, step.indexOf('const nextIdx'))).toMatch(
      /if \(!routineSteps.length \|\| !sessionMatchesStart[^}]*return 'unchanged';/
    );
    expect(step).not.toContain('installedSession.current = null');
    const select = hook.slice(hook.indexOf('const selectFreeExercise = useCallback('));
    const selectBody = select.slice(0, select.indexOf('[activeUser?.id, personalRecords'));
    expect(selectBody).toContain('return false;');
    expect(selectBody).toContain('return true;');
    // A tap that sent nothing keeps its offer, to tap again once the connection is back.
    const apply = body('applyPendingVoiceAction');
    expect(apply).toContain('if ((await runVoiceAction(action, undefined, true)) === VOICE_NOT_SENT_REPLY) {');
    expect(apply).toContain('setPendingVoiceAction((current) => current ?? action);');
    // Shown, spoken and toasted alike: a tap that sent nothing says to tap again.
    expect(body('runVoiceAction')).toContain(
      'const said = tapped && confirmText === VOICE_NOT_SENT_REPLY ? VOICE_NOT_SENT_TAP_AGAIN_REPLY : confirmText;'
    );
    for (const shown of ['setVoiceCoachReply(said);', 'showToast(`${action.label}: ${said}`);', 'speakCoachAudio(spokenVoiceText(said),']) {
      expect(body('runVoiceAction'), shown).toContain(shown);
    }
    expect(body('runVoiceAction').match(/return confirmText;/g)?.length).toBe(2);
    // The Companion's and the web kiosk's handlers hand each sender's result straight back (no wrapper that
    // drops it).
    expect(view.replace(/\s+/g, ' ')).toContain(
      'setTargetWeight: setCoachWeight, setWeightEnabled, toggleWeight, setWeightMode: (mode) => setWeightMode(mode, setCoachWeight), stepRoutine, selectExercise, skipRest, completeSet, });'
    );
    const kiosk = fs
      .readFileSync(path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'), 'utf8')
      .replace(/\s+/g, ' ');
    expect(kiosk).toContain(
      'setTargetWeight, setWeightEnabled, toggleWeight, setWeightMode, stepRoutine, selectExercise, skipRest, completeSet, });'
    );
  });

  it('judges pending words for the lifter they were heard for: another lifter gets only a weight off', () => {
    // The lifter is taken with the first words, as the workout position is.
    expect(onResult()).toContain('const { workoutAt, restAt, lifterId, bar } = voiceLatestRef.current;');
    // Both copies of the latest state (the first render's and every later one's) carry it.
    expect(view.match(/lifterId: activeUser\?\.id \?\? null,/g)?.length).toBe(2);
    const ask = body('askCompanionCoach');
    const other = ask.indexOf('const otherLifter = heardAt.lifterId !== (activeUser?.id ?? null);');
    expect(other).toBeGreaterThan(ask.indexOf('const weightOff = isDisengageVoiceCommand(trimmed);'));
    const gate = ask.indexOf('if ((heardAt.overOwnSpeech || otherLifter || !activeUser) && !weightOff) {');
    expect(gate).toBeGreaterThan(other);
    // Before anything is shown, asked or offered; a weight off passes the gate and runs.
    for (const later of ['showHeardVoice(trimmed);', 'const ask = ++voiceAskSeqRef.current;', 'await runVoiceAction(VOICE_WEIGHT_OFF_ACTION, ask);', "fetch('/api/coach/ask'"]) {
      expect(ask.indexOf(later), later).toBeGreaterThan(gate);
    }
  });

  it('acts on unconfirmed words when a recognizer ends only for a weight off', () => {
    // The browser's confirmed (final) words are kept apart from its interim guess.
    const result = onResult();
    expect(result).toContain('if (event.results[i]?.isFinal) confirmed += words;');
    expect(result).toContain('voicePendingConfirmedRef.current = confirmed.trim();');
    const start = view.indexOf('recognition.onend = () => {');
    const end = view.slice(start, view.indexOf('voiceRelaunchTimerRef.current = setTimeout(launchRecognition, 150);', start));
    const query = end.indexOf('const query = voiceQueryOnRecognizerEnd(pending, confirmed);');
    expect(query).toBeGreaterThanOrEqual(0);
    // A weight off goes, confirmed or not; anything else only if the browser confirmed all of it.
    expect(voiceQueryOnRecognizerEnd(' next set, rack it ', '')).toBe('next set, rack it');
    expect(voiceQueryOnRecognizerEnd('weight off', 'weight off')).toBe('weight off');
    expect(voiceQueryOnRecognizerEnd('complete set', '')).toBe('');
    expect(voiceQueryOnRecognizerEnd('set weight to one eighty', 'set weight to')).toBe('');
    expect(voiceQueryOnRecognizerEnd('complete set ', 'complete set')).toBe('complete set');
    expect(voiceQueryOnRecognizerEnd('', '')).toBe('');
    expect(end.indexOf('if (query && heardAt) void askCompanionCoachRef.current(query, heardAt);')).toBeGreaterThan(query);
    // Words dropped unconfirmed don't stay on the heard line, and with a lifter active a notice asks for them again.
    const dropped = end.slice(end.indexOf('else if (pending) {'));
    expect(dropped).toContain('setLastVoiceHeard(voiceShownHeardRef.current);');
    expect(dropped).toContain(
      'if (voiceLatestRef.current.lifterId && !heardAt?.overOwnSpeech) showToast(VOICE_UNCONFIRMED_REPLY);'
    );
    // Every place that takes or drops the pending words takes or drops the confirmed ones with them.
    expect(view.match(/voicePendingConfirmedRef\.current = '';/g)?.length).toBe(4);
  });

  it("doesn't show what may be its own speech as heard, and puts the heard line back when it drops words", () => {
    // Shown live only while the utterance isn't marked as heard over its own speech.
    expect(onResult()).toContain('if (!voicePendingHeardAtRef.current?.overOwnSpeech) setLastVoiceHeard(trimmed);');
    expect(onResult()).not.toMatch(/\n\s*setLastVoiceHeard\(trimmed\);/);
    // Dropped words (its own speech, another lifter's) put back the heard line its reply answered.
    const ask = body('askCompanionCoach');
    const gate = ask.indexOf('if ((heardAt.overOwnSpeech || otherLifter || !activeUser) && !weightOff) {');
    expect(ask.slice(gate, ask.indexOf('\n    }\n', gate))).toContain('setLastVoiceHeard(voiceShownHeardRef.current);');
    // Shown words become the ones put back later; a coach that can't be reached puts back the earlier ones.
    expect(view).toContain('const showHeardVoice = (words: string | null) => {');
    const shown = ask.indexOf('showHeardVoice(trimmed);');
    expect(shown).toBeGreaterThan(ask.indexOf('const shownBefore = voiceShownHeardRef.current;'));
    expect(ask).not.toContain('setLastVoiceHeard(trimmed);');
    expect(ask.match(/showHeardVoice\(shownBefore\);/g)?.length).toBe(2);
    // With no lifter active, words that aren't a weight off are dropped at the gate, never shown.
    expect(ask.indexOf('if (!activeUser) return;')).toBeGreaterThan(shown);
    // As do words Voice stopping drops; a weight off Voice stopping still sends is shown as heard.
    const stop = view.indexOf('\n  const stopCompanionVoice = () => {');
    const stopBody = view.slice(stop, view.indexOf('\n  };\n', stop)).replace(/\s+/g, ' ');
    expect(stopBody).toContain(
      'showHeardVoice(voicePendingRef.current.trim()); void runVoiceAction(VOICE_WEIGHT_OFF_ACTION); } else if (voicePendingRef.current) { setLastVoiceHeard(voiceShownHeardRef.current); }'
    );
    expect(onResult().replace(/\s+/g, ' ')).toContain(
      'if (isDisengageVoiceCommand(trimmed)) { showHeardVoice(trimmed); void runVoiceAction(VOICE_WEIGHT_OFF_ACTION); }'
    );
  });

  it('leaves the next lifter nothing the previous one was told, on screen or still being read', () => {
    // The lifter-change effect: the offer, an answer on its way, the reply line, the heard words and speech in
    // progress were all the previous lifter's, and the reply can be an instruction to engage.
    const start = view.indexOf('    voiceAskSeqRef.current++;\n    setPendingVoiceAction(null);\n');
    expect(start).toBeGreaterThan(0);
    const end = view.indexOf('\n  }, [activeUser?.id]);', start);
    expect(end).toBeGreaterThan(start);
    const effect = view.slice(start, end);
    // Only on an actual change (mounting stops no one's speech, such as the web kiosk view's this view replaces),
    // in this order: speech stops, then the reply line and heard words reset, unless they answer a weight off.
    const steps = [
      'if (voiceLifterIdRef.current === lifterId) return;',
      'voiceLifterIdRef.current = lifterId;',
      'stopCoachAudio();',
      'if (isWeightOffVoiceReply(voiceLatestRef.current.reply)) return;',
      'setVoiceCoachReply(VOICE_IDLE_REPLY);',
      'setLastVoiceHeard(null);',
      'voiceShownHeardRef.current = null;',
    ];
    let at = -1;
    for (const step of steps) {
      const next = effect.indexOf(step);
      expect(next, step).toBeGreaterThan(at);
      at = next;
    }
    expect(view).toContain('const voiceLifterIdRef = useRef(activeUser?.id ?? null);');
    expect(view.match(/reply: voiceCoachReply,/g)?.length).toBe(2);
    expect(view).toContain('useState<string>(VOICE_IDLE_REPLY)');
    // A weight off's reply, sent or not, is about the machine; nothing else is.
    expect(isWeightOffVoiceReply(VOICE_WEIGHT_OFF_REPLY)).toBe(true);
    expect(isWeightOffVoiceReply(VOICE_WEIGHT_OFF_NOT_SENT_REPLY)).toBe(true);
    for (const other of [VOICE_ENGAGE_REPLY, VOICE_NOT_SENT_REPLY, VOICE_SUGGESTION_REPLY]) {
      expect(isWeightOffVoiceReply(other), other).toBe(false);
    }
    // Spoken as shown, so the utterance's text is what is checked.
    for (const reply of [VOICE_WEIGHT_OFF_REPLY, VOICE_WEIGHT_OFF_NOT_SENT_REPLY]) {
      expect(spokenVoiceText(reply)).toBe(reply);
    }
    // stopCoachAudio cuts off what is being said (the previous lifter's "Hold or double-tap the weight button to
    // engage."), and does nothing without speech synthesis.
    const g = globalThis as { window?: unknown; SpeechSynthesisUtterance?: unknown };
    const hadWindow = 'window' in g;
    const previous = g.window;
    const previousUtterance = g.SpeechSynthesisUtterance;
    let cancels = 0;
    const synth = {
      speaking: false,
      pending: false,
      cancel: () => {
        cancels++;
        synth.speaking = false;
      },
      speak: () => {
        synth.speaking = true;
      },
    };
    try {
      delete g.window;
      expect(() => stopCoachAudio()).not.toThrow();
      g.window = { speechSynthesis: synth };
      g.SpeechSynthesisUtterance = class {
        rate = 1;
        pitch = 1;
        onend: (() => void) | null = null;
        onerror: (() => void) | null = null;
        constructor(public text: string) {}
      };
      speakCoachAudio(VOICE_ENGAGE_REPLY);
      expect(synth.speaking).toBe(true);
      const before = cancels;
      stopCoachAudio();
      expect(cancels).toBe(before + 1);
      expect(synth.speaking).toBe(false);
      // Cut off counts as ended now: the echo just after it is still the Companion's own.
      expect(companionSpeechMayBeHeard()).toBe(true);
      // A weight off's reply is read to the end.
      for (const reply of [VOICE_WEIGHT_OFF_NOT_SENT_REPLY, VOICE_WEIGHT_OFF_REPLY]) {
        speakCoachAudio(reply);
        const playing = cancels;
        stopCoachAudio();
        expect(cancels, reply).toBe(playing);
        expect(synth.speaking, reply).toBe(true);
      }
    } finally {
      if (hadWindow) g.window = previous;
      else delete g.window;
      if (previousUtterance === undefined) delete g.SpeechSynthesisUtterance;
      else g.SpeechSynthesisUtterance = previousUtterance;
    }
  });

  it('speaks every Voice reply through spokenVoiceText', () => {
    const calls = view.match(/speakCoachAudio\([^;]*;/g) ?? [];
    expect(calls.length).toBeGreaterThan(0);
    for (const call of calls) expect(call).toContain('speakCoachAudio(spokenVoiceText(');
  });
});
