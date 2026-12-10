import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { CoachSuggestedAction, Exercise } from '../src/client/src/types';
import {
  executeCoachSuggestedAction,
  isDisengageVoiceCommand,
  matchClientVoiceCommand,
  offeredVoiceAction,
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
  voiceWorkoutPosition,
  VOICE_WORKOUT_CHANGED_REPLY,
} from '../src/client/src/utils/voiceCommands';

const handlers = (): VoiceActionHandlers => ({
  currentWeightLb: 45,
  activeUnit: 'LB',
  exercises: [{ id: 'ex-bench', name: 'Bench Press' } as Exercise],
  setTargetWeight: () => {},
  setWeightEnabled: () => {},
  toggleWeight: () => {},
  setWeightMode: () => {},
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
    expect(matchClientVoiceCommand('set weight to 300', 'LB')).toMatchObject({ targetLb: 200, label: 'Set Weight to 200 lb' });
    // A weight reads as the dial rounds it, not 49.9 kg.
    expect(matchClientVoiceCommand('set weight to 50 kg', 'KG')).toMatchObject({ targetLb: 110, label: 'Set Weight to 50 kg' });
    // A coach answer's own label ("Add +50 lb") is replaced by what a tap sends.
    expect(voiceActionLabel({ type: 'set_weight_delta', deltaLb: 50, label: 'Add +50 lb' }, 'LB')).toBe('Add +20 lb');
    expect(voiceActionLabel({ type: 'set_weight_target', targetLb: 500, label: 'Set Weight to 500 lb' }, 'LB')).toBe(
      'Set Weight to 200 lb'
    );
    expect(voiceActionLabel({ type: 'skip_rest', label: 'Skip Rest Timer' }, 'LB')).toBe('Skip Rest Timer');
  });

  it('offers a weight as the dial sends it in the current mode', () => {
    const target = matchClientVoiceCommand('set weight to 180', 'LB') as CoachSuggestedAction;
    // Eccentric at +25%: 160 lb is the most the dial sends (200 lb with the added load).
    expect(offeredVoiceAction(target, 'LB', 'eccentric', 25)).toMatchObject({ targetLb: 160, label: 'Set Weight to 160 lb' });
    expect(offeredVoiceAction(target, 'LB', 'standard', 0)).toMatchObject({ targetLb: 180, label: 'Set Weight to 180 lb' });
    expect(offeredVoiceAction(target, 'KG', 'eccentric', 25)).toMatchObject({ targetLb: 160, label: 'Set Weight to 72.5 kg' });
  });

  it('sends nothing for a load the dial no longer sends as shown', () => {
    const heard = (prompt: string, unit: 'LB' | 'KG' = 'LB') => matchClientVoiceCommand(prompt, unit) as CoachSuggestedAction;
    // Offered in Standard, tapped after a switch to Eccentric at +25%.
    expect(voiceActionFitsDial(heard('set weight to 180'), 45, 'eccentric', 25)).toBe(false);
    expect(voiceActionFitsDial(heard('set weight to 160'), 45, 'eccentric', 25)).toBe(true);
    // A step past the top or bottom of the range.
    expect(voiceActionFitsDial(heard('add 20 pounds'), 190, 'standard', 0)).toBe(false);
    expect(voiceActionFitsDial(heard('drop 5 pounds'), 5, 'standard', 0)).toBe(false);
    expect(voiceActionFitsDial(heard('add 5 pounds'), 190, 'standard', 0)).toBe(true);
    // A kg step lands on the dial's half pounds as it is.
    expect(voiceActionFitsDial(heard('add 1 kg', 'KG'), 50, 'standard', 0)).toBe(true);
    expect(voiceActionFitsDial(heard('skip rest'), 190, 'eccentric', 25)).toBe(true);
    expect(voiceDialRangeReply('LB', 'eccentric', 25)).toBe('The dial allows 5–160 lb now. Ask the Coach again.');
    expect(voiceDialRangeReply('KG', 'standard', 0)).toBe('The dial allows 2.5–90.5 kg now. Ask the Coach again.');
    expect(matchClientVoiceCommand(voiceDialRangeReply('LB', 'standard', 0), 'LB')).toBeNull();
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
    const weightOff = ask.indexOf('if (isDisengageVoiceCommand(trimmed)) {');
    expect(weightOff).toBeGreaterThanOrEqual(0);
    expect(ask.indexOf('await runVoiceAction(VOICE_WEIGHT_OFF_ACTION, ask);')).toBeGreaterThan(weightOff);
    expect(ask.indexOf('if (!activeUser) return;')).toBeGreaterThan(weightOff);
    expect(ask).not.toContain('executeCompanionVoiceAction');
    expect(ask.split('runVoiceAction(').length - 1).toBe(1);
    expect(ask).toContain('await takeHeardVoiceAction(fastAction, ask, workoutAt);');
    expect(ask).toContain('await takeHeardVoiceAction(safeServerAction, ask, workoutAt);');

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
    const offer = take.indexOf('setPendingVoiceAction(offeredVoiceAction(action, unit, profileMode, modifierPct));');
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
    const applied = apply.indexOf('await runVoiceAction(action);');
    expect(applied).toBeGreaterThan(apply.indexOf('return;', engaged));
    expect(apply.indexOf('setPendingVoiceAction((current)')).toBeGreaterThan(apply.indexOf('return;', engaged));
    // A load the dial no longer sends as shown sends nothing.
    const fits = apply.indexOf(
      'if (!voiceActionFitsDial(action, telemetry.target_weight_lb, telemetry.profile_mode, telemetry.modifier_pct)) {'
    );
    expect(fits).toBeGreaterThan(apply.indexOf('return;', engaged));
    expect(applied).toBeGreaterThan(apply.indexOf('return;', fits));
    // The motor also refuses it under load, whatever this phone's telemetry says.
    expect(view).toContain('setTargetWeight: setCoachWeight,');
    expect(view).toContain('setCoachWeight(telemetry.target_weight_lb, mode,');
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
    expect(stopBody).toContain('setPendingVoiceAction(null);');
    const lifter = view.indexOf('}, [activeUser?.id]);');
    const effect = view.slice(view.lastIndexOf('useEffect(', lifter), lifter);
    expect(effect).toContain('voiceAskSeqRef.current++;');
    expect(effect).toContain('setPendingVoiceAction(null);');
  });

  it("shows a heard command's reply only while it is still the latest, and a tap's always", () => {
    const run = body('runVoiceAction');
    expect(run).toContain('const runVoiceAction = async (action: CoachSuggestedAction, ask?: number) => {');
    const done = run.indexOf('await executeCompanionVoiceActionRef.current(action);');
    expect(done).toBeGreaterThanOrEqual(0);
    const stale = run.indexOf('if (ask !== undefined && ask !== voiceAskSeqRef.current) return;');
    expect(stale).toBeGreaterThan(done);
    for (const shown of ['setVoiceCoachReply(', 'showToast(', 'speakCoachAudio(']) {
      expect(run.indexOf(shown), shown).toBeGreaterThan(stale);
    }
    // A tap passes no ask: "Could not log the set." still shows after Voice stops or another utterance.
    const apply = body('applyPendingVoiceAction');
    expect(apply).toContain('await runVoiceAction(action);');
    expect(apply).not.toContain('runVoiceAction(action, ');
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
    const moved = view.indexOf('}, [voiceWorkoutAt]);', position);
    expect(view.slice(position, moved)).toContain(
      'setPendingVoiceAction((current) => (current && voiceActionFollowsWorkout(current) ? null : current));'
    );
    expect(body('askCompanionCoach')).toContain('const workoutAt = voiceLatestRef.current.workoutAt;');
    const take = body('takeHeardVoiceAction');
    const changed = take.indexOf('if (voiceActionFollowsWorkout(action) && workoutAt !== workoutNow) {');
    expect(changed).toBeGreaterThanOrEqual(0);
    expect(take.slice(changed, take.indexOf('return;', changed))).toContain(
      'setVoiceCoachReply(VOICE_WORKOUT_CHANGED_REPLY);'
    );
    expect(take.indexOf('setPendingVoiceAction(offeredVoiceAction(')).toBeGreaterThan(take.indexOf('return;', changed));
  });

  it('speaks every Voice reply through spokenVoiceText', () => {
    const calls = view.match(/speakCoachAudio\([^;]*;/g) ?? [];
    expect(calls.length).toBeGreaterThan(0);
    for (const call of calls) expect(call).toContain('speakCoachAudio(spokenVoiceText(');
  });
});
