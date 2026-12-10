import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { CoachSuggestedAction, Exercise } from '../src/client/src/types';
import {
  executeCoachSuggestedAction,
  isDisengageVoiceCommand,
  matchClientVoiceCommand,
  type VoiceActionHandlers,
  voiceActionRunsAtOnce,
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
    expect(ask.indexOf('await runVoiceAction(VOICE_WEIGHT_OFF_ACTION);')).toBeGreaterThan(weightOff);
    expect(ask.indexOf('if (!activeUser) return;')).toBeGreaterThan(weightOff);
    expect(ask).not.toContain('executeCompanionVoiceAction');
    expect(ask.split('runVoiceAction(').length - 1).toBe(1);
    expect(ask).toContain('await takeHeardVoiceAction(fastAction, ask, VOICE_SUGGESTION_REPLY);');
    expect(ask).toContain('await takeHeardVoiceAction(safeServerAction, ask,');

    const take = body('takeHeardVoiceAction');
    const runsAtOnce = take.indexOf('if (voiceActionRunsAtOnce(action)) {');
    expect(runsAtOnce).toBeGreaterThanOrEqual(0);
    const run = take.indexOf('await runVoiceAction(action);');
    expect(run).toBeGreaterThan(runsAtOnce);
    expect(run).toBeLessThan(take.indexOf('return;', runsAtOnce));
    expect(take.split('runVoiceAction(').length - 1).toBe(1);
    expect(take).toContain('setPendingVoiceAction(action);');
    // Offered, not spoken: the phone's own microphone would hear it.
    expect(take).not.toContain('speakCoachAudio');
  });

  it('applies the offered command on a tap, but no weight change while the weight is on', () => {
    const apply = body('applyPendingVoiceAction');
    const engaged = apply.indexOf('telemetry.weight_enabled &&');
    expect(engaged).toBeGreaterThanOrEqual(0);
    expect(apply.slice(engaged, apply.indexOf('return;', engaged))).toContain(
      "(action.type === 'set_weight_delta' || action.type === 'set_weight_target')"
    );
    expect(apply.indexOf('await runVoiceAction(action);')).toBeGreaterThan(apply.indexOf('return;', engaged));
    const button = view.indexOf('onClick={() => void applyPendingVoiceAction()}');
    expect(button).toBeGreaterThanOrEqual(0);
    expect(view.slice(button, view.indexOf('</button>', button))).toContain('Apply: {pendingVoiceAction.label}');
  });

  it('drops an offer when Voice stops or the lifter changes', () => {
    const stop = view.indexOf('\n  const stopCompanionVoice = () => {');
    expect(view.slice(stop, view.indexOf('\n  };\n', stop))).toContain('setPendingVoiceAction(null);');
    expect(view).toMatch(/useEffect\(\(\) => \{\n {4}setPendingVoiceAction\(null\);\n {2}\}, \[activeUser\?\.id\]\);/);
  });
});
