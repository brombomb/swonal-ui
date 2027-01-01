import { describe, expect, it } from 'vitest';
import {
  ACCESSORY_REFUSED_WEIGHT_ON,
  FINISH_UNREACHABLE,
  finishFailedNotice,
  LOAD_REFUSED_LINK_LOST,
  LOAD_REFUSED_LOCKED,
  STEP_LOAD_REFUSED_NOT_CURRENT,
  refusalNotice,
  STEP_LOAD_REFUSED_WEIGHT_ON,
  STEP_LOAD_REFUSED_LINK_LOST,
  isStepLoadRefusal,
  stepChangeClearsStepLoadRefusal,
  setAccessoryMessage,
  setWeightMessage,
  startFailedNotice,
  stepLoadMessage,
  stepLoadAnswerEffect,
  stepLoadStatusNotice,
  WEIGHT_REFUSED_WEIGHT_ON,
} from '../src/client/src/utils/motorCommands';
import { MOTOR_SLEEPING_NOTICE, MOTOR_WAKING_NOTICE } from '../src/client/src/utils/accessoryDeclaration';

describe('setWeightMessage', () => {

  // At the web client's default top, a Tonal 1's 100 lb per cable.
  it("keeps a Smart Flex base and trims its % so base plus its added weight stays within 100 lb per cable", () => {
    // 95 lb + 25 % would be 118.75 lb: the base stays 95 and the % goes down to 5 (95 x 1.05 = 99.75).
    expect(setWeightMessage(95, 'smart_flex', 25)).toMatchObject({ weight_lb: 95, modifier_pct: 5 });
    // The modifier is capped at 60 % first, then trimmed: 75 x 1.33 = 99.75.
    expect(setWeightMessage(75, 'smart_flex', 80)).toMatchObject({ weight_lb: 75, modifier_pct: 33 });
    expect(setWeightMessage(95, 'eccentric', 25)).toMatchObject({ weight_lb: 95, modifier_pct: 5 });
    expect(setWeightMessage(95, 'standard', 25)).toMatchObject({ weight_lb: 95, modifier_pct: 0 });
  });

  it('keeps the weight within 5-100 lb, in half pounds', () => {
    expect(setWeightMessage(2, 'standard', 0)).toMatchObject({ weight_lb: 5 });
    expect(setWeightMessage(250, 'standard', 0)).toMatchObject({ weight_lb: 100 });
    expect(setWeightMessage(42.3, 'standard', 0)).toMatchObject({ weight_lb: 42.5 });
  });

  it('flags a load only when asked (an app-made load sent to a server without step_load)', () => {
    expect(setWeightMessage(50, 'standard', 0)).toEqual({ type: 'set_weight', weight_lb: 50, profile: 'standard', modifier_pct: 0 });
    expect(setWeightMessage(50, 'standard', 0, true)).toMatchObject({ require_disengaged: true });
    expect(setAccessoryMessage('ROPE')).toEqual({ type: 'set_accessory', accessory: 'ROPE' });
    expect(setAccessoryMessage('ROPE', true)).toEqual({ type: 'set_accessory', accessory: 'ROPE', require_disengaged: true });
  });
});

describe('stepLoadMessage', () => {
  it('asks for the attachment and the clamped weight (the % trimmed to the top) in one message', () => {
    expect(stepLoadMessage('a-1', 'user-1', 'BAR', { weightLb: 95, mode: 'chains', modifierPct: 25 })).toEqual({
      type: 'step_load',
      id: 'a-1',
      userId: 'user-1',
      accessory: 'BAR',
      weight_lb: 95,
      profile: 'chains',
      modifier_pct: 5,
    });
  });

  it('leaves out what it does not ask for', () => {
    expect(stepLoadMessage('a-2', undefined, 'ROPE', null)).toEqual({ type: 'step_load', id: 'a-2', accessory: 'ROPE' });
    expect(stepLoadMessage('a-3', null, null, { weightLb: 40, mode: 'standard', modifierPct: 10 })).toEqual({
      type: 'step_load',
      id: 'a-3',
      weight_lb: 40,
      profile: 'standard',
      modifier_pct: 0,
    });
  });
});

describe('stepLoadStatusNotice', () => {
  it("says nothing once the load went out, and the server's words otherwise", () => {
    expect(stepLoadStatusNotice({ state: 'sent', message: 'Step load sent' })).toBeNull();
    const owed = 'Next weight loads when you turn the weight off';
    expect(stepLoadStatusNotice({ state: 'owed', message: owed })).toBe(owed);
    expect(stepLoadStatusNotice({ state: 'superseded', message: 'A newer load replaced this step load' })).toBe(
      'A newer load replaced this step load'
    );
    expect(stepLoadStatusNotice({ state: 'refused', message: 'Motor not connected: the step load was not sent' })).toBe(
      'Motor not connected: the step load was not sent'
    );
    expect(stepLoadStatusNotice({ state: 'dropped', message: '' })).toBeNull();
  });
});

describe('stepChangeClearsStepLoadRefusal', () => {
  it("keeps a refusal of the step change's own loads that came back before the change was handled", () => {
    // Step N handled with 5 app loads sent; step N+1 sends load 6, refused before its step change is handled.
    expect(stepChangeClearsStepLoadRefusal(6, 5)).toBe(false);
  });

  it('clears a refusal of an earlier step, once that step change was handled', () => {
    // Refused after step N's change was handled (5 loads sent then): step N+1 clears it.
    expect(stepChangeClearsStepLoadRefusal(5, 5)).toBe(true);
    expect(stepChangeClearsStepLoadRefusal(4, 5)).toBe(true);
  });
});

describe('refusalNotice', () => {
  it("tells the lifter about this client's own load refused under load, with the link down, or locked", () => {
    expect(refusalNotice({ type: 'error', command: 'set_accessory', code: 'ENGAGED' })).toBe(ACCESSORY_REFUSED_WEIGHT_ON);
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'ENGAGED' })).toBe(WEIGHT_REFUSED_WEIGHT_ON);
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'LINK_LOST' })).toBe(LOAD_REFUSED_LINK_LOST);
    expect(refusalNotice({ type: 'error', command: 'set_accessory', code: 'LOCKED' })).toBe(LOAD_REFUSED_LOCKED);
    // server-app refused a step's weight meant for a lifter no longer active: not loaded, and the lifter is told.
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'NOT_CURRENT' }, true)).toBe(
      STEP_LOAD_REFUSED_NOT_CURRENT
    );
  });

  it('says Tonal is asleep when Weight On is refused for it, and nothing for other commands', () => {
    for (const command of ['enable_weight', 'toggle_weight']) {
      const refused = { type: 'error', command, code: 'SLEEPING', message: 'Refused: Tonal is asleep; tap its screen' };
      expect(refusalNotice(refused, false, true)).toBe(MOTOR_SLEEPING_NOTICE);
      // The daemon's words while it wakes: the screen is on already, so tapping it is no help.
      const waking = { ...refused, message: 'Refused: the motor is waking up; try again in a moment' };
      expect(refusalNotice(waking, false, true)).toBe(MOTOR_WAKING_NOTICE);
      // Relayed to every client as it came: one that didn't ask for weight says nothing.
      expect(refusalNotice(refused)).toBeNull();
      expect(refusalNotice(waking)).toBeNull();
      expect(refusalNotice({ ...refused, origin: 'other-client' }, false, true)).toBeNull();
      expect(refusalNotice({ type: 'error', command, code: 'MODE_SWITCH_IN_PROGRESS' })).toBeNull();
    }
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'SLEEPING' }, false, true)).toBeNull();
    expect(refusalNotice({ type: 'error', command: 'disable_weight', code: 'SLEEPING' }, false, true)).toBeNull();
  });

  it("says a step's app-made load was not loaded when the weight was on", () => {
    expect(refusalNotice({ type: 'error', command: 'set_accessory', code: 'ENGAGED' }, true)).toBe(
      STEP_LOAD_REFUSED_WEIGHT_ON
    );
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'ENGAGED' }, true)).toBe(
      STEP_LOAD_REFUSED_WEIGHT_ON
    );
    expect(STEP_LOAD_REFUSED_WEIGHT_ON).toMatch(/not loaded/);
    // Nothing on screen asks for the step's load again, so the notice offers no retry that doesn't exist.
    expect(STEP_LOAD_REFUSED_WEIGHT_ON).not.toMatch(/tap the step/i);
    expect(STEP_LOAD_REFUSED_WEIGHT_ON).toMatch(/set them yourself/);
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'LINK_LOST' }, true)).toBe(
      STEP_LOAD_REFUSED_LINK_LOST
    );
    expect(refusalNotice({ type: 'error', command: 'set_accessory', code: 'LINK_LOST' }, true)).toBe(
      STEP_LOAD_REFUSED_LINK_LOST
    );
    // No retry exists for a step's load, so neither notice offers one, and both stay until the step changes.
    expect(STEP_LOAD_REFUSED_LINK_LOST).not.toMatch(/try again/i);
    expect(STEP_LOAD_REFUSED_LINK_LOST).toMatch(/set them yourself/);
    // The attachment and weight go out as two commands, so one may have loaded: neither notice says both didn't.
    // Either way the lifter sets them by hand, and both notices say to do it with the weight off.
    for (const notice of [STEP_LOAD_REFUSED_WEIGHT_ON, STEP_LOAD_REFUSED_LINK_LOST]) {
      expect(notice).not.toMatch(/attachment and weight were not loaded/);
      expect(notice).toMatch(/attachment, weight or both were not loaded/);
      expect(notice).toMatch(/weight off/i);
    }
    expect(isStepLoadRefusal(STEP_LOAD_REFUSED_WEIGHT_ON)).toBe(true);
    expect(isStepLoadRefusal(STEP_LOAD_REFUSED_LINK_LOST)).toBe(true);
    // Kept until the step changes: the lifter now lifting still has to set that weight.
    expect(isStepLoadRefusal(STEP_LOAD_REFUSED_NOT_CURRENT)).toBe(true);
    expect(isStepLoadRefusal(LOAD_REFUSED_LINK_LOST)).toBe(false);
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'ENGAGED', origin: 'other-client' }, true)).toBeNull();
  });

  it("matches a refusal to the last load of its own command, so the lifter's tap of the other kind doesn't take it", () => {
    // The step's attachment and weight went out flagged; the lifter then tapped +5 before their refusals came back.
    const last = { set_weight: false, set_accessory: true };
    expect(refusalNotice({ type: 'error', command: 'set_accessory', code: 'ENGAGED' }, last)).toBe(
      STEP_LOAD_REFUSED_WEIGHT_ON
    );
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'ENGAGED' }, last)).toBe(WEIGHT_REFUSED_WEIGHT_ON);
    expect(refusalNotice({ type: 'error', command: 'set_accessory', code: 'LINK_LOST' }, last)).toBe(
      STEP_LOAD_REFUSED_LINK_LOST
    );
  });

  it("is silent for a refusal the server marks as someone else's, another command, or another code", () => {
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'ENGAGED', origin: 'server' })).toBeNull();
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'ENGAGED', origin: 'other-client' })).toBeNull();
    expect(refusalNotice({ type: 'error', command: 'toggle_weight', code: 'ENGAGED' })).toBeNull();
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'INVALID' })).toBeNull();
    expect(refusalNotice({ type: 'telemetry', command: 'set_weight', code: 'ENGAGED' })).toBeNull();
  });

  it("shows a kiosk's or server's set_weight refusal with no code, and command-less daemon refusals, as a passing notice", () => {
    // The kiosk's refusal of a weight in an experimental mode turned off there: not the motor's, so no code.
    const reason =
      'Experimental resistance modes are off on the kiosk: pick another mode, or turn them on under Settings > Admin & System';
    const msg = { type: 'error', command: 'set_weight', message: reason };
    expect(refusalNotice(msg)).toBe(reason);
    expect(refusalNotice(msg, true)).toBe(reason);
    expect(refusalNotice(msg, { set_weight: true, set_accessory: false })).toBe(reason);
    // An older daemon refusing a combined or disabled mode sends an error without command or code.
    const daemonReason = 'Unsupported resistance profile: chains+burnout';
    expect(refusalNotice({ type: 'error', message: daemonReason })).toBe(daemonReason);
    expect(refusalNotice({ type: 'error', message: daemonReason }, true)).toBe(daemonReason);
    // Passing: it never becomes the notice kept until the step changes, so it can't clear or replace one.
    expect(isStepLoadRefusal(reason)).toBe(false);
    expect(isStepLoadRefusal(daemonReason)).toBe(false);
    // Still silent: marked as someone else's, with no reason, or for another command without a motor code.
    expect(refusalNotice({ ...msg, origin: 'other-client' })).toBeNull();
    expect(refusalNotice({ type: 'error', origin: 'other-client', message: daemonReason })).toBeNull();
    expect(refusalNotice({ type: 'error', command: 'set_weight' })).toBeNull();
    expect(refusalNotice({ type: 'error', command: 'set_weight', message: '' })).toBeNull();
    expect(refusalNotice({ type: 'error', message: '' })).toBeNull();
    expect(refusalNotice({ type: 'error', command: 'set_accessory', message: reason })).toBeNull();
    expect(refusalNotice({ type: 'error', command: 'toggle_weight', message: reason })).toBeNull();
  });

  it('answers a refusal with a code by its code, whatever its message', () => {
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'ENGAGED', message: 'Refused: weight is engaged' })).toBe(
      WEIGHT_REFUSED_WEIGHT_ON
    );
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'LINK_LOST', message: 'Refused' }, true)).toBe(
      STEP_LOAD_REFUSED_LINK_LOST
    );
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'LOCKED', message: 'Kiosk is locked' })).toBe(
      LOAD_REFUSED_LOCKED
    );
    expect(refusalNotice({ type: 'error', command: 'set_weight', code: 'INVALID', message: 'Invalid' })).toBeNull();
  });
});

describe('startFailedNotice and finishFailedNotice', () => {
  it("tell the server's reason, else a generic one", () => {
    const startRefused = 'The weight is on. Turn it off on the kiosk, then start the workout.';
    expect(startFailedNotice(409, { error: startRefused })).toBe(startRefused);
    expect(startFailedNotice(500, null)).toBe("The workout didn't start (500). Try again.");
    expect(startFailedNotice(500, { error: 42 })).toBe("The workout didn't start (500). Try again.");
    const finishRefused = 'The weight is on. Turn it off on the kiosk, then finish the workout.';
    expect(finishFailedNotice(409, { error: finishRefused })).toBe(finishRefused);
    expect(finishFailedNotice(404, {})).toBe("The workout didn't finish (404). Try again.");
  });

  it('a finish with no answer is not told it failed: the server may have taken it', () => {
    expect(FINISH_UNREACHABLE).not.toMatch(/wasn't finished/);
    expect(FINISH_UNREACHABLE).toMatch(/may have finished/);
  });
});

describe('stepLoadAnswerEffect', () => {
  const owed = { id: 'web-2', state: 'owed' as const, message: 'Next weight loads when you turn the weight off' };
  const sent = { id: 'web-2', state: 'sent' as const, message: 'Step load sent' };

  it("shows the newest step load's owed answer, and ignores an older one's", () => {
    expect(stepLoadAnswerEffect(owed, 'web-2', null, [])).toEqual({ show: owed.message });
    expect(stepLoadAnswerEffect(owed, 'web-3', null, [])).toBeNull();
  });

  it("clears an older step load's owed notice once the newest one is sent", () => {
    expect(stepLoadAnswerEffect(sent, 'web-2', 'web-1', [])).toBe('clear');
    expect(stepLoadAnswerEffect(sent, 'web-2', 'web-2', [])).toBe('clear');
  });

  it('leaves a notice about something else, and changes nothing for an older answer', () => {
    expect(stepLoadAnswerEffect(sent, 'web-2', null, [])).toBeNull();
    expect(stepLoadAnswerEffect(sent, 'web-3', 'web-1', [])).toBeNull();
  });
});
