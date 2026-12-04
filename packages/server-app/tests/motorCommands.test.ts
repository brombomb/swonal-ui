import { afterEach, describe, expect, it, vi } from 'vitest';
import type { TelemetryFrame } from '../src/client/src/types';
import {
  backoffAfterRefusal,
  effectiveModifierPct,
  ENGAGE_PENDING_MS,
  finishFailedNotice,
  frameIsLive,
  holdsStepChange,
  LOAD_REFUSED_LINK_LOST,
  LIVE_FRAME_FRESH_MS,
  loggedOnHeldStep,
  LOAD_REFUSED_WEIGHT_ON,
  NO_RESEND_BACKOFF,
  owedNoticeIsNew,
  REFUSAL_MATCH_MS,
  refusalNotice,
  refusedStepLoad,
  requestTransition,
  REP_PROMPT_CHECK_MS,
  resendBackoffPassed,
  setAccessoryMessage,
  setWeightMessage,
  startFailedNotice,
  STEP_HELD_LINK_LOST,
  STEP_HELD_NOT_LIVE,
  STEP_HELD_WEIGHT_ON,
  stepHeldNotice,
  STEP_LOAD_OWED_LINK_LOST,
  STEP_LOAD_OWED_NOT_LIVE,
  STEP_LOAD_OWED_WEIGHT_ON,
  stepLoadIsForLifter,
  stepLoadOwedNotice,
  STEP_LOAD_RESEND_BACKOFF_MAX_MS,
  withoutOtherLiftersLoads,
  STEP_LOAD_RESEND_BACKOFF_MS,
  stepLoadShownApplied,
  stepLoadsToResend,
  withoutAppliedStepLoads,
  supersededAfterFrame,
  supersededAfterManualSend,
  supersededLoadToRestore,
  withManualWeightSent,
  weightMayBeOn,
  TRANSITION_PENDING_FINISH,
  TRANSITION_PENDING_START,
  TRANSITION_REQUEST_TIMEOUT_MS,
  transitionPendingNotice,
  withLoggedOnHeldStep,
  logAfterTransition,
  completedSessionOf,
  newStartToken,
  startTokenMatches,
  reconcileUnansweredTransition,
  sessionIsStartOf,
  transitionAcceptedOnServer,
} from '../src/client/src/utils/motorCommands';

describe('setWeightMessage', () => {
  it('uses the modifier each mode actually adds, as the kiosk does', () => {
    expect(effectiveModifierPct('smart_flex', 70)).toBe(60);
    expect(effectiveModifierPct('eccentric', 70)).toBe(60);
    expect(effectiveModifierPct('chains', 120)).toBe(100);
    expect(effectiveModifierPct('chains', -5)).toBe(0);
    expect(effectiveModifierPct('standard', 25)).toBe(0);
    expect(effectiveModifierPct('spotter', 25)).toBe(0);
  });

  it('lowers a Smart Flex base so base plus its added weight stays within 200 lb', () => {
    // 190 lb + 25 % would be 237.5 lb: the base goes down to 160 lb (160 x 1.25 = 200).
    expect(setWeightMessage(190, 'smart_flex', 25)).toMatchObject({ weight_lb: 160, modifier_pct: 25 });
    // The modifier is capped at 60 % first: 150 x 1.6 = 240, so 125 lb.
    expect(setWeightMessage(150, 'smart_flex', 80)).toMatchObject({ weight_lb: 125, modifier_pct: 60 });
    // Eccentric and chains as before, standard modes untouched.
    expect(setWeightMessage(190, 'eccentric', 25)).toMatchObject({ weight_lb: 160 });
    expect(setWeightMessage(190, 'standard', 25)).toMatchObject({ weight_lb: 190, modifier_pct: 0 });
  });

  it('keeps the weight within 5-200 lb', () => {
    expect(setWeightMessage(2, 'standard', 0)).toMatchObject({ weight_lb: 5 });
    expect(setWeightMessage(250, 'standard', 0)).toMatchObject({ weight_lb: 200 });
  });

  it('flags only a load this client makes by itself', () => {
    expect(setWeightMessage(50, 'standard', 0)).not.toHaveProperty('require_disengaged');
    expect(setWeightMessage(50, 'standard', 0, true)).toMatchObject({ require_disengaged: true });
    expect(setAccessoryMessage('ROPE')).toEqual({ type: 'set_accessory', accessory: 'ROPE' });
    expect(setAccessoryMessage('ROPE', true)).toEqual({ type: 'set_accessory', accessory: 'ROPE', require_disengaged: true });
  });
});

describe('holdsStepChange', () => {
  it('holds while the last frame shows the weight on or the motor link lost', () => {
    expect(holdsStepChange({ weight_enabled: true })).toBe(true);
    expect(holdsStepChange({ weight_enabled: false, link_lost: true })).toBe(true);
    expect(holdsStepChange({ weight_enabled: false, link_lost: false })).toBe(false);
    expect(holdsStepChange({ weight_enabled: false })).toBe(false);
    expect(holdsStepChange(null)).toBe(false);
    expect(stepHeldNotice({ weight_enabled: true, link_lost: true })).toBe(STEP_HELD_WEIGHT_ON);
    expect(stepHeldNotice({ weight_enabled: false, link_lost: true })).toBe(STEP_HELD_LINK_LOST);
  });
});

describe('weightMayBeOn', () => {
  const now = 100_000;

  it('is on for a frame reading it on, the link lost, or a cached replay', () => {
    expect(weightMayBeOn({ weight_enabled: true }, null, now)).toBe(true);
    expect(weightMayBeOn({ weight_enabled: false, link_lost: true }, null, now)).toBe(true);
    expect(weightMayBeOn({ weight_enabled: false, snapshot: true }, null, now)).toBe(true);
  });

  it('is on just after this client asked for the weight on, until that has had time to land', () => {
    const off = { weight_enabled: false, link_lost: false, snapshot: false };
    expect(weightMayBeOn(off, now - 100, now)).toBe(true);
    expect(weightMayBeOn(off, now - ENGAGE_PENDING_MS, now)).toBe(false);
    expect(weightMayBeOn(off, null, now)).toBe(false);
  });

  it('is off for a live frame reading it off, or no motor at all', () => {
    expect(weightMayBeOn({ weight_enabled: false }, null, now)).toBe(false);
    expect(weightMayBeOn(null, null, now)).toBe(false);
  });
});

describe('startFailedNotice', () => {
  it("tells the server's reason for a workout that didn't start, else a generic one", () => {
    expect(startFailedNotice(409, { error: 'The weight is on. Turn it off on the kiosk, then start the workout.' })).toBe(
      'The weight is on. Turn it off on the kiosk, then start the workout.'
    );
    expect(startFailedNotice(500, null)).toBe("The workout didn't start (500). Try again.");
  });
});

describe('finishFailedNotice', () => {
  it("tells the server's reason for an unfinished workout, else a generic one", () => {
    expect(finishFailedNotice(409, { error: 'The weight is on. Turn it off on the kiosk, then finish the workout.' })).toBe(
      'The weight is on. Turn it off on the kiosk, then finish the workout.'
    );
    expect(finishFailedNotice(500, null)).toBe("The workout didn't finish (500). Try again.");
    expect(finishFailedNotice(502, { error: '' })).toBe("The workout didn't finish (502). Try again.");
  });
});

describe('refusalNotice', () => {
  const now = 100_000;

  it("reports a refusal of a command this client just sent, by the daemon's code", () => {
    const sent = { set_weight: now - 200, set_accessory: now - 100 };
    expect(refusalNotice({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'x' }, sent, now)).toBe(
      LOAD_REFUSED_WEIGHT_ON
    );
    expect(refusalNotice({ type: 'error', code: 'LINK_LOST', command: 'set_accessory', message: 'x' }, sent, now)).toBe(
      LOAD_REFUSED_LINK_LOST
    );
    expect(refusalNotice({ type: 'error', code: 'LOCKED', command: 'set_weight', message: 'Kiosk is locked' }, sent, now)).toBe(
      'Kiosk is locked'
    );
  });

  it("ignores another client's refusal: a command this client didn't send, or not lately", () => {
    const msg = { type: 'error', code: 'ENGAGED', command: 'set_accessory', message: 'Refused: weight is engaged' };
    expect(refusalNotice(msg, { set_weight: now - 100 }, now)).toBeNull();
    expect(refusalNotice(msg, { set_accessory: now - REFUSAL_MATCH_MS - 1 }, now)).toBeNull();
    expect(refusalNotice({ type: 'error', message: 'Invalid weight_lb' }, { set_weight: now }, now)).toBeNull();
    expect(refusalNotice({ type: 'telemetry', command: 'set_weight' }, { set_weight: now }, now)).toBeNull();
  });
});

describe('weightMayBeOn for a step change', () => {
  const now = 100_000;

  it('takes a cached replay as maybe on only while a daemon is connected', () => {
    const replayOff = { weight_enabled: false, link_lost: false, snapshot: true };
    expect(weightMayBeOn(replayOff, null, now, true)).toBe(true);
    // No daemon: the replay is all a client gets, and nothing can be on.
    expect(weightMayBeOn(replayOff, null, now, false)).toBe(false);
    // Still on for a frame reading it on, the link lost, or an engage just asked for.
    expect(weightMayBeOn({ ...replayOff, weight_enabled: true }, null, now, false)).toBe(true);
    expect(weightMayBeOn({ ...replayOff, link_lost: true }, null, now, false)).toBe(true);
    expect(weightMayBeOn(replayOff, now - 100, now, false)).toBe(true);
  });

  it('says why: the weight on (or just asked for), the link lost, or no live frame yet', () => {
    expect(stepHeldNotice({ weight_enabled: false, link_lost: false, snapshot: true })).toBe(STEP_HELD_NOT_LIVE);
    expect(stepHeldNotice({ weight_enabled: true, snapshot: true })).toBe(STEP_HELD_WEIGHT_ON);
    expect(stepHeldNotice({ weight_enabled: false, link_lost: false })).toBe(STEP_HELD_WEIGHT_ON);
  });
});

describe('step loads refused or owed', () => {
  const now = 100_000;
  const accessory = { seq: 3, sentAtMs: now - 100, msg: setAccessoryMessage('BAR', true) };
  const weight = { seq: 3, sentAtMs: now - 100, msg: setWeightMessage(80, 'standard', 0, true) };
  const sent = { set_accessory: now - 100, set_weight: now - 100 };

  it("takes an ENGAGED or LINK_LOST refusal of this client's last step load as that load's", () => {
    const loads = { set_accessory: accessory, set_weight: weight };
    expect(refusedStepLoad({ type: 'error', code: 'ENGAGED', command: 'set_accessory' }, loads, sent, now)).toBe(accessory);
    expect(refusedStepLoad({ type: 'error', code: 'LINK_LOST', command: 'set_weight' }, loads, sent, now)).toBe(weight);
  });

  it('ignores any other error, a newer send of the command, or a late one', () => {
    const loads = { set_accessory: accessory, set_weight: weight };
    expect(refusedStepLoad({ type: 'error', code: 'LOCKED', command: 'set_weight' }, loads, sent, now)).toBeNull();
    expect(refusedStepLoad({ type: 'error', message: 'Invalid weight_lb' }, loads, sent, now)).toBeNull();
    // The lifter's own +/- went out after the step weight: the refusal is that one's.
    expect(refusedStepLoad({ type: 'error', code: 'ENGAGED', command: 'set_weight' }, loads, { set_weight: now - 50 }, now)).toBeNull();
    expect(refusedStepLoad({ type: 'error', code: 'ENGAGED', command: 'set_weight' }, {}, sent, now)).toBeNull();
    expect(
      refusedStepLoad({ type: 'error', code: 'ENGAGED', command: 'set_weight' }, loads, sent, now - 100 + REFUSAL_MATCH_MS + 1)
    ).toBeNull();
  });

  it('resends the shown change\'s owed loads, attachment first, on the first live weight-off frame', () => {
    const owed = { set_weight: weight, set_accessory: accessory };
    const liveOff = { weight_enabled: false, link_lost: false, snapshot: false };
    expect(stepLoadsToResend(owed, 3, liveOff, null, now)).toEqual([accessory, weight]);
    // Not on the weight on, the link lost, a cached replay, an engage pending, or no frame.
    expect(stepLoadsToResend(owed, 3, { ...liveOff, weight_enabled: true }, null, now)).toEqual([]);
    expect(stepLoadsToResend(owed, 3, { ...liveOff, link_lost: true }, null, now)).toEqual([]);
    expect(stepLoadsToResend(owed, 3, { ...liveOff, snapshot: true }, null, now)).toEqual([]);
    expect(stepLoadsToResend(owed, 3, liveOff, now - 100, now)).toEqual([]);
    expect(stepLoadsToResend(owed, 3, null, null, now)).toEqual([]);
    // A newer change sends its own.
    expect(stepLoadsToResend(owed, 4, liveOff, null, now)).toEqual([]);
    expect(stepLoadsToResend({ set_weight: weight }, 3, liveOff, null, now)).toEqual([weight]);
  });

  it("sends a lifter's suggested weight only for that lifter, and drops it once another lifter is active", () => {
    const liveOff = { weight_enabled: false, link_lost: false, snapshot: false };
    const beaWeight = { ...weight, userId: 'bea' };
    const owed = { set_accessory: accessory, set_weight: beaWeight };
    expect(stepLoadsToResend(owed, 3, liveOff, null, now, NO_RESEND_BACKOFF, 'bea')).toEqual([accessory, beaWeight]);
    // Another lifter is active (a switch to a lifter with no PR, the kiosk, a Companion or a Work-In rotation):
    // the change's own attachment still goes out, Bea's weight never does.
    expect(stepLoadsToResend(owed, 3, liveOff, null, now, NO_RESEND_BACKOFF, 'carl')).toEqual([accessory]);
    expect(stepLoadsToResend(owed, 3, liveOff, null, now, NO_RESEND_BACKOFF, undefined)).toEqual([accessory]);
    expect(stepLoadIsForLifter(beaWeight, 'bea')).toBe(true);
    expect(stepLoadIsForLifter(beaWeight, 'carl')).toBe(false);
    expect(stepLoadIsForLifter(weight, 'carl')).toBe(true);
    expect(withoutOtherLiftersLoads(owed, 'carl')).toEqual({ set_accessory: accessory });
    expect(withoutOtherLiftersLoads(owed, 'bea')).toEqual(owed);
    expect(withoutOtherLiftersLoads({}, 'bea')).toEqual({});
  });

  it('says the step loads once the weight is off, the motor is back, or its state is live', () => {
    expect(stepLoadOwedNotice('ENGAGED', { weight_enabled: false, link_lost: true })).toBe(STEP_LOAD_OWED_WEIGHT_ON);
    expect(stepLoadOwedNotice('LINK_LOST', { weight_enabled: false })).toBe(STEP_LOAD_OWED_LINK_LOST);
    expect(stepLoadOwedNotice(undefined, { weight_enabled: true, link_lost: true })).toBe(STEP_LOAD_OWED_WEIGHT_ON);
    expect(stepLoadOwedNotice(undefined, { weight_enabled: false, link_lost: true })).toBe(STEP_LOAD_OWED_LINK_LOST);
    expect(stepLoadOwedNotice(undefined, { weight_enabled: false, snapshot: true })).toBe(STEP_LOAD_OWED_NOT_LIVE);
    expect(stepLoadOwedNotice(undefined, { weight_enabled: false })).toBe(STEP_LOAD_OWED_WEIGHT_ON);
  });
});

describe('weightMayBeOn while the frame is not current', () => {
  const now = 100_000;
  const liveOff = { weight_enabled: false, link_lost: false, snapshot: false };
  const fresh = { socketOpen: true, lastLiveFrameAtMs: now - 100 };

  it('trusts a live weight-off frame only while the socket is open and frames keep coming', () => {
    expect(weightMayBeOn(liveOff, null, now, true, fresh)).toBe(false);
    expect(weightMayBeOn(liveOff, null, now, true, { socketOpen: true, lastLiveFrameAtMs: now - LIVE_FRAME_FRESH_MS })).toBe(
      false
    );
    // The socket dropped: a handle press may have engaged the weight since the last frame.
    expect(weightMayBeOn(liveOff, null, now, true, { ...fresh, socketOpen: false })).toBe(true);
    // Reconnected, but no live frame on the new socket yet.
    expect(weightMayBeOn(liveOff, null, now, true, { socketOpen: true, lastLiveFrameAtMs: null })).toBe(true);
    // A telemetry gap: the last live frame is too old.
    expect(
      weightMayBeOn(liveOff, null, now, true, { socketOpen: true, lastLiveFrameAtMs: now - LIVE_FRAME_FRESH_MS - 1 })
    ).toBe(true);
    // The clock stepped back.
    expect(weightMayBeOn(liveOff, null, now, true, { socketOpen: true, lastLiveFrameAtMs: now + 10 })).toBe(true);
  });

  it('with no daemon needs only the socket: no live frame ever comes and nothing can be on', () => {
    const replayOff = { ...liveOff, snapshot: true };
    expect(weightMayBeOn(replayOff, null, now, false, { socketOpen: true, lastLiveFrameAtMs: null })).toBe(false);
    expect(weightMayBeOn(null, null, now, false, { socketOpen: true, lastLiveFrameAtMs: null })).toBe(false);
    expect(weightMayBeOn(replayOff, null, now, false, { socketOpen: false, lastLiveFrameAtMs: null })).toBe(true);
  });

  it("keeps the bound close to the kiosk's 1000 ms freshness, plus the network hop", () => {
    expect(LIVE_FRAME_FRESH_MS).toBeGreaterThanOrEqual(1000);
    expect(LIVE_FRAME_FRESH_MS).toBeLessThanOrEqual(2000);
    expect(frameIsLive({ socketOpen: true, lastLiveFrameAtMs: now }, now, true)).toBe(true);
    expect(frameIsLive({ socketOpen: false, lastLiveFrameAtMs: now }, now, false)).toBe(false);
  });

  it("says it waits for the motor's state when the frame is not current", () => {
    expect(stepHeldNotice(liveOff, true)).toBe(STEP_HELD_NOT_LIVE);
    expect(stepHeldNotice({ weight_enabled: true }, true)).toBe(STEP_HELD_NOT_LIVE);
    expect(stepLoadOwedNotice(undefined, liveOff, true)).toBe(STEP_LOAD_OWED_NOT_LIVE);
    expect(stepLoadOwedNotice(undefined, null, true)).toBe(STEP_LOAD_OWED_NOT_LIVE);
    // A refusal's code still says why.
    expect(stepLoadOwedNotice('ENGAGED', liveOff, true)).toBe(STEP_LOAD_OWED_WEIGHT_ON);
  });
});

describe("a refusal the server claims as its own", () => {
  const now = 100_000;
  const weight = { seq: 3, sentAtMs: now - 100, msg: { type: 'set_weight', weight_lb: 60, require_disengaged: true } };
  const refusal = { type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' };

  it("is never this client's step load or refusal, even when this client sent that command just before", () => {
    const sent = { set_weight: now - 100 };
    expect(refusedStepLoad(refusal, { set_weight: weight }, sent, now)).toBe(weight);
    expect(refusedStepLoad({ ...refusal, origin: 'server' }, { set_weight: weight }, sent, now)).toBeNull();
    expect(refusalNotice(refusal, sent, now)).toBe(LOAD_REFUSED_WEIGHT_ON);
    expect(refusalNotice({ ...refusal, origin: 'server' }, sent, now)).toBeNull();
  });
});

describe("a refusal the server marks as another client's", () => {
  const now = 100_000;
  const weight = { seq: 3, sentAtMs: now - 100, msg: { type: 'set_weight', weight_lb: 60, require_disengaged: true } };
  const refusal = { type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' };

  it("is never this client's step load or refusal, even when this client sent that command just before", () => {
    const sent = { set_weight: now - 100 };
    expect(refusedStepLoad({ ...refusal, origin: 'other-client' }, { set_weight: weight }, sent, now)).toBeNull();
    expect(refusalNotice({ ...refusal, origin: 'other-client' }, sent, now)).toBeNull();
  });
});

describe('an owed step load refused again and again', () => {
  const now = 100_000;
  const weight = { seq: 3, sentAtMs: now - 100, msg: setWeightMessage(80, 'standard', 0, true) };
  const liveOff = { weight_enabled: false, link_lost: false, snapshot: false };

  it('is resent once per backoff, not on every live weight-off frame', () => {
    const backoff = backoffAfterRefusal(NO_RESEND_BACKOFF, now);
    expect(backoff).toEqual({ streak: 1, retryAtMs: now + STEP_LOAD_RESEND_BACKOFF_MS });
    expect(stepLoadsToResend({ set_weight: weight }, 3, liveOff, null, now + 33, backoff)).toEqual([]);
    expect(stepLoadsToResend({ set_weight: weight }, 3, liveOff, null, now + STEP_LOAD_RESEND_BACKOFF_MS - 1, backoff)).toEqual(
      []
    );
    expect(stepLoadsToResend({ set_weight: weight }, 3, liveOff, null, now + STEP_LOAD_RESEND_BACKOFF_MS, backoff)).toEqual([
      weight,
    ]);
  });

  it("waits 1 s, doubling with each refusal in a row, up to the kiosk's 30 s", () => {
    let backoff = NO_RESEND_BACKOFF;
    const delays: number[] = [];
    for (let i = 0; i < 8; i++) {
      backoff = backoffAfterRefusal(backoff, now);
      delays.push(backoff.retryAtMs - now);
    }
    expect(delays).toEqual([1000, 2000, 4000, 8000, 16_000, STEP_LOAD_RESEND_BACKOFF_MAX_MS, 30_000, 30_000]);
  });

  it('lets a resend go once the clock stepped back past the longest wait', () => {
    const backoff = { streak: 1, retryAtMs: now + 1000 };
    expect(resendBackoffPassed(backoff, now)).toBe(false);
    expect(resendBackoffPassed(backoff, now - STEP_LOAD_RESEND_BACKOFF_MAX_MS)).toBe(true);
    expect(resendBackoffPassed(NO_RESEND_BACKOFF, now)).toBe(true);
  });

  it('tells the lifter once per change and notice', () => {
    expect(owedNoticeIsNew(null, 3, STEP_LOAD_OWED_WEIGHT_ON)).toBe(true);
    const shown = { seq: 3, notice: STEP_LOAD_OWED_WEIGHT_ON };
    expect(owedNoticeIsNew(shown, 3, STEP_LOAD_OWED_WEIGHT_ON)).toBe(false);
    expect(owedNoticeIsNew(shown, 3, STEP_LOAD_OWED_LINK_LOST)).toBe(true);
    expect(owedNoticeIsNew(shown, 4, STEP_LOAD_OWED_WEIGHT_ON)).toBe(true);
  });
});

describe("the daemon refusing this client's own manual weight (server-app flags every remote set_weight)", () => {
  const now = 100_000;
  const stepWeight = { seq: 4, sentAtMs: now - 3000, msg: setWeightMessage(80, 'standard', 0, true) };

  it('is a notice only, never an owed step load, after a step load went out before it', () => {
    // The lifter's own +/- went out unflagged after the step's weight; server-app flagged it, and the daemon
    // (the weight came on just before it ran) refused it.
    const sent = { set_weight: now - 40 };
    const refusal = { type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' };
    expect(refusedStepLoad(refusal, { set_weight: stepWeight }, sent, now)).toBeNull();
    expect(refusalNotice(refusal, sent, now)).toBe(LOAD_REFUSED_WEIGHT_ON);
  });

  it('is a notice only with no step load at all, and LINK_LOST says the motor is reconnecting', () => {
    const sent = { set_weight: now - 40 };
    const refusal = { type: 'error', code: 'LINK_LOST', command: 'set_weight', message: 'Refused: link lost' };
    expect(refusedStepLoad(refusal, {}, sent, now)).toBeNull();
    expect(refusalNotice(refusal, sent, now)).toBe(LOAD_REFUSED_LINK_LOST);
  });
});

describe('frames relayed from a paired kiosk with no daemon reported', () => {
  const now = 100_000;
  const liveOff = { weight_enabled: false, link_lost: false, snapshot: false };

  it('must stay fresh once one has come on this socket, as a daemon\'s do', () => {
    // Fresh relayed frames: the weight state is current.
    expect(frameIsLive({ socketOpen: true, lastLiveFrameAtMs: now - 100 }, now, false)).toBe(true);
    expect(weightMayBeOn(liveOff, null, now, false, { socketOpen: true, lastLiveFrameAtMs: now - 100 })).toBe(false);
    // The relayed stream stalled: its last "off" can't speak for the motor any more.
    expect(frameIsLive({ socketOpen: true, lastLiveFrameAtMs: now - LIVE_FRAME_FRESH_MS - 1 }, now, false)).toBe(false);
    expect(
      weightMayBeOn(liveOff, null, now, false, { socketOpen: true, lastLiveFrameAtMs: now - LIVE_FRAME_FRESH_MS - 1 })
    ).toBe(true);
    // The clock stepped back.
    expect(weightMayBeOn(liveOff, null, now, false, { socketOpen: true, lastLiveFrameAtMs: now + 10 })).toBe(true);
  });

  it('still needs only the socket while nothing streams', () => {
    expect(frameIsLive({ socketOpen: true, lastLiveFrameAtMs: null }, now, false)).toBe(true);
    expect(frameIsLive({ socketOpen: false, lastLiveFrameAtMs: null }, now, false)).toBe(false);
  });

  it('re-checks an open "No reps counted" prompt often enough to close it within the freshness bound', () => {
    expect(REP_PROMPT_CHECK_MS).toBeGreaterThan(0);
    expect(REP_PROMPT_CHECK_MS).toBeLessThanOrEqual(LIVE_FRAME_FRESH_MS / 2);
  });
});

describe("a paired kiosk's relay the server reports (relayed), with no daemon of its own", () => {
  const now = 100_000;
  const off = { weight_enabled: false, link_lost: false };
  const open = { socketOpen: true, lastLiveFrameAtMs: null };

  it("takes no live frame yet after a reconnect, and the cached 'off' replay, as the weight maybe on", () => {
    // The kiosk's relay stalled: a reconnecting browser gets only the server's cached snapshot reading off.
    expect(frameIsLive(open, now, false, true)).toBe(false);
    expect(weightMayBeOn({ ...off, snapshot: true }, null, now, false, open, true)).toBe(true);
    // Without liveness, a cached replay alone still counts while a relay is reported.
    expect(weightMayBeOn({ ...off, snapshot: true }, null, now, false, undefined, true)).toBe(true);
  });

  it('trusts fresh relayed frames as before, and goes stale like a daemon', () => {
    const fresh = { socketOpen: true, lastLiveFrameAtMs: now - 100 };
    expect(weightMayBeOn({ ...off, snapshot: false }, null, now, false, fresh, true)).toBe(false);
    const stale = { socketOpen: true, lastLiveFrameAtMs: now - LIVE_FRAME_FRESH_MS - 1 };
    expect(weightMayBeOn({ ...off, snapshot: false }, null, now, false, stale, true)).toBe(true);
  });

  it('with no relay reported keeps needing only the socket while nothing streams', () => {
    expect(frameIsLive(open, now, false, false)).toBe(true);
    expect(weightMayBeOn({ ...off, snapshot: true }, null, now, false, open, false)).toBe(false);
    expect(weightMayBeOn({ ...off, snapshot: true }, null, now, false, open)).toBe(false);
  });
});

describe('a held, logged routine step', () => {
  it('refuses a second log only for a lifter who logged it: A, then B, then A', () => {
    // A logs on the held step (seq 7).
    let held = withLoggedOnHeldStep(null, 7, 'A');
    // A Work-In rotation moves to B: B's first set there is their own.
    expect(loggedOnHeldStep(held, 7, 'B')).toBe(false);
    held = withLoggedOnHeldStep(held, 7, 'B');
    // Back to A: A's set there is already logged, B's log didn't replace it.
    expect(loggedOnHeldStep(held, 7, 'A')).toBe(true);
    expect(loggedOnHeldStep(held, 7, 'B')).toBe(true);
    expect(loggedOnHeldStep(held, 7, 'C')).toBe(false);
    expect(held.userIds).toEqual(['A', 'B']);
    expect(withLoggedOnHeldStep(held, 7, 'A')).toBe(held);
  });

  it('starts over once the routine moves on', () => {
    const held = withLoggedOnHeldStep(withLoggedOnHeldStep(null, 7, 'A'), 7, 'B');
    expect(loggedOnHeldStep(held, 8, 'A')).toBe(false);
    expect(withLoggedOnHeldStep(held, 8, 'B')).toEqual({ seq: 8, userIds: ['B'] });
    expect(loggedOnHeldStep(null, 7, 'A')).toBe(false);
  });
});

describe('weightMayBeOn after this client asked for the weight on', () => {
  const now = 100_000;
  const liveOff = { weight_enabled: false, link_lost: false, snapshot: false };

  it('stays on past the engage window until a live frame received after the request reads it off', () => {
    // The last live frame (weight off) came 10 ms before Weight On, then frames paused: still fresh at 760 ms, but
    // it can't say how the engage landed.
    const stale = { socketOpen: true, lastLiveFrameAtMs: now - 760 };
    expect(weightMayBeOn(liveOff, now - 750, now, true, stale)).toBe(true);
    // Frames relayed from a paired kiosk (no daemon reported) are held the same way.
    expect(weightMayBeOn(liveOff, now - 750, now, false, stale)).toBe(true);
    // A frame received at the very moment of the request is no newer than it.
    expect(weightMayBeOn(liveOff, now - 750, now, true, { socketOpen: true, lastLiveFrameAtMs: now - 750 })).toBe(true);
    // A live frame received after the request, reading the weight off, ends the hold once the window is over.
    expect(weightMayBeOn(liveOff, now - 750, now, true, { socketOpen: true, lastLiveFrameAtMs: now - 740 })).toBe(false);
    // Within the window it is pending either way.
    expect(weightMayBeOn(liveOff, now - 100, now, true, { socketOpen: true, lastLiveFrameAtMs: now - 50 })).toBe(true);
    // No live frame on this socket and no daemon reported: only the window counts, as before.
    expect(weightMayBeOn(liveOff, now - 750, now, false, { socketOpen: true, lastLiveFrameAtMs: null })).toBe(false);
  });
});

describe('finishFailedNotice for a request that got no answer', () => {
  it('gives no status code', () => {
    expect(finishFailedNotice(0, null)).toBe("The workout didn't finish. Try again.");
  });
});

describe('startFailedNotice for a request that got no answer', () => {
  it('gives no status code', () => {
    expect(startFailedNotice(0, null)).toBe("The workout didn't start. Try again.");
  });
});

describe('a workout start or finish whose request is out', () => {
  it('tells the lifter to wait for it', () => {
    expect(transitionPendingNotice('start')).toBe(TRANSITION_PENDING_START);
    expect(transitionPendingNotice('finish')).toBe(TRANSITION_PENDING_FINISH);
  });

  // The hook bumps the seq only once the server accepts the start or finish (webStepChangeHold.test.ts), so the
  // step shown keeps its seq while the request is out and after a refusal, and so its loads and logs stay its own.
  it("leaves the shown step's refused load owed and resent, and its logged lifter refused, under its own seq", () => {
    const now = 100_000;
    const liveOff = { weight_enabled: false, link_lost: false, snapshot: false };
    const weight = { seq: 5, sentAtMs: now - 100, msg: setWeightMessage(80, 'standard', 0, true) };
    // A step load in flight when Start is tapped; the daemon refuses it while the start is out.
    const refused = refusedStepLoad(
      { type: 'error', code: 'ENGAGED', command: 'set_weight' },
      { set_weight: weight },
      { set_weight: now - 100 },
      now
    );
    expect(refused).toBe(weight);
    // The start is refused: seq 5 is still the step shown, so the load is owed and goes out on a live off frame.
    expect(stepLoadsToResend({ set_weight: refused! }, 5, liveOff, null, now + 2000)).toEqual([weight]);
    // A held, logged last step under Finish (refused or no answer): its lifter's second log is still refused.
    expect(loggedOnHeldStep(withLoggedOnHeldStep(null, 5, 'A'), 5, 'A')).toBe(true);
  });
});

describe('a refused manual weight that superseded an owed step weight', () => {
  const now = 100_000;
  const owedWeight = { seq: 4, sentAtMs: now - 3000, msg: setWeightMessage(80, 'standard', 0, true) };
  const superseded = { load: owedWeight, sentAtMs: now - 40 };
  const sent = { set_weight: now - 40 };
  const refusal = { type: 'error', code: 'ENGAGED', command: 'set_weight' };

  it('owes the step weight again, as it was owed, while its change is shown and nothing newer is owed', () => {
    expect(supersededLoadToRestore(refusal, superseded, sent, now, 4, {})).toBe(owedWeight);
    expect(supersededLoadToRestore({ ...refusal, code: 'LINK_LOST' }, superseded, sent, now, 4, {})).toBe(owedWeight);
  });

  it('leaves it dropped for no superseded load, another refusal, a newer send, change or owed load, or a late one', () => {
    expect(supersededLoadToRestore(refusal, null, sent, now, 4, {})).toBeNull();
    expect(supersededLoadToRestore({ ...refusal, code: 'LOCKED' }, superseded, sent, now, 4, {})).toBeNull();
    expect(supersededLoadToRestore({ ...refusal, command: 'set_accessory' }, superseded, sent, now, 4, {})).toBeNull();
    expect(supersededLoadToRestore({ ...refusal, origin: 'other-client' }, superseded, sent, now, 4, {})).toBeNull();
    // Another set_weight went out after the manual one: the refusal is that one's.
    expect(supersededLoadToRestore(refusal, superseded, { set_weight: now - 10 }, now, 4, {})).toBeNull();
    // The routine moved on.
    expect(supersededLoadToRestore(refusal, superseded, sent, now, 5, {})).toBeNull();
    // A newer weight is owed since.
    const newer = { seq: 4, sentAtMs: now - 20, msg: setWeightMessage(90, 'standard', 0, true) };
    expect(supersededLoadToRestore(refusal, superseded, sent, now, 4, { set_weight: newer })).toBeNull();
    expect(supersededLoadToRestore(refusal, superseded, sent, now - 40 + REFUSAL_MATCH_MS + 1, 4, {})).toBeNull();
  });

  it("owes a lifter's suggested weight again only while that lifter is active", () => {
    const own = { load: { ...owedWeight, userId: 'u1' }, sentAtMs: now - 40 };
    expect(supersededLoadToRestore(refusal, own, sent, now, 4, {}, 'u1')).toBe(own.load);
    expect(supersededLoadToRestore(refusal, own, sent, now, 4, {}, 'u2')).toBeNull();
  });
});

describe('requestTransition', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  const NO_ANSWER = { ok: false, status: 0, body: null };

  /** A fetch that never answers and ignores its abort signal (a half-open socket), recording the signal. */
  function hungFetch(signals: AbortSignal[]): typeof fetch {
    return ((_url: unknown, init?: RequestInit) => {
      if (init?.signal) signals.push(init.signal);
      return new Promise<Response>(() => {});
    }) as typeof fetch;
  }

  it('gives up on a request that never answers once the deadline passes, aborting it, as a failed transition', async () => {
    vi.useFakeTimers();
    const signals: AbortSignal[] = [];
    let settled: unknown = 'pending';
    void requestTransition('/api/sessions', { method: 'POST' }, TRANSITION_REQUEST_TIMEOUT_MS, hungFetch(signals)).then(
      (r) => (settled = r)
    );
    await vi.advanceTimersByTimeAsync(TRANSITION_REQUEST_TIMEOUT_MS - 1);
    expect(settled).toBe('pending');
    expect(signals[0].aborted).toBe(false);
    await vi.advanceTimersByTimeAsync(1);
    expect(settled).toEqual(NO_ANSWER);
    expect(signals[0].aborted).toBe(true);
  });

  it('bounds a body that stalls after its headers said ok: no answer, not a start that went ahead', async () => {
    vi.useFakeTimers();
    const stalled = { ok: true, status: 200, json: () => new Promise(() => {}) } as unknown as Response;
    let settled: unknown = 'pending';
    void requestTransition('/x', { method: 'POST' }, 1000, (async () => stalled) as typeof fetch).then((r) => (settled = r));
    await vi.advanceTimersByTimeAsync(1000);
    expect(settled).toEqual(NO_ANSWER);
  });

  it('gives up well before a browser would by default', () => {
    expect(TRANSITION_REQUEST_TIMEOUT_MS).toBeGreaterThan(0);
    expect(TRANSITION_REQUEST_TIMEOUT_MS).toBeLessThanOrEqual(30_000);
  });

  it('passes on an answer in time, a refusal included, and takes a failed request as unanswered', async () => {
    const reply = (status: number, body: unknown) =>
      (async () => new Response(JSON.stringify(body), { status })) as typeof fetch;
    expect(await requestTransition('/x', {}, 1000, reply(200, { id: 's1' }))).toEqual({ ok: true, status: 200, body: { id: 's1' } });
    expect(await requestTransition('/x', {}, 1000, reply(409, { error: 'held' }))).toEqual({
      ok: false,
      status: 409,
      body: { error: 'held' },
    });
    const notJson = (async () => new Response('nope', { status: 200 })) as typeof fetch;
    expect(await requestTransition('/x', {}, 1000, notJson)).toEqual({ ok: true, status: 200, body: null });
    const failing = (async () => {
      throw new TypeError('network');
    }) as typeof fetch;
    expect(await requestTransition('/x', {}, 1000, failing)).toEqual(NO_ANSWER);
  });
});

describe('a log made while a workout start or finish was out', () => {
  it('logs once the start or finish failed (the step shown is still current)', () => {
    expect(logAfterTransition(4, 4)).toBe('log');
  });

  it('is not logged against the new workout once it went ahead', () => {
    expect(logAfterTransition(4, 5)).toBe('workout_changed');
  });
});

describe('a workout start or finish that got no answer, reconciled from the server', () => {
  it('takes a start as accepted only once another session is active for the lifter it started for', () => {
    expect(transitionAcceptedOnServer('start', 's-old', { activeSessionId: 's-new', activeUserId: 'u-a' }, 'u-a')).toBe(true);
    expect(transitionAcceptedOnServer('start', null, { activeSessionId: 's-new', activeUserId: 'u-a' }, 'u-a')).toBe(true);
    expect(transitionAcceptedOnServer('start', 's-old', { activeSessionId: 's-old', activeUserId: 'u-a' }, 'u-a')).toBe(false);
    expect(transitionAcceptedOnServer('start', 's-old', { activeSessionId: null, activeUserId: 'u-a' }, 'u-a')).toBe(false);
    expect(transitionAcceptedOnServer('start', 's-old', { activeSessionId: 's-new', activeUserId: 'u-b' }, 'u-a')).toBe(false);
    expect(transitionAcceptedOnServer('start', 's-old', null, 'u-a')).toBe(false);
  });

  it('takes a finish as accepted once its session is no longer active', () => {
    expect(transitionAcceptedOnServer('finish', 's-old', { activeSessionId: null })).toBe(true);
    expect(transitionAcceptedOnServer('finish', 's-old', { activeSessionId: 's-old' })).toBe(false);
    expect(transitionAcceptedOnServer('finish', 's-old', null)).toBe(false);
  });

  function stateFetch(
    sessionState: unknown,
    seen: string[] = [],
    sessions: unknown = [],
    activeStartToken: unknown = 'tok-1'
  ): typeof fetch {
    return (async (url: unknown) => {
      seen.push(String(url));
      const body = String(url).startsWith('/api/sessions') ? sessions : { sessionState, activeStartToken };
      return new Response(JSON.stringify(body), { status: 200 });
    }) as typeof fetch;
  }

  const START = { userId: 'u-a', templateId: 't-1', startToken: 'tok-1' };

  it("adopts no session another client started for the same lifter and workout: only its own request's token", async () => {
    const NO_ANSWER = { ok: false, status: 0, body: null };
    const active = { activeSessionId: 's-new', activeUserId: 'u-a' };
    const sessions = [{ id: 's-new', userId: 'u-a', templateId: 't-1', completedAt: null }];
    expect(await reconcileUnansweredTransition('start', 's-old', START, 1_000, stateFetch(active, [], sessions, 'tok-other'))).toEqual(
      NO_ANSWER
    );
    // A session made with no token (the kiosk's); a server that reports none at all: startTokenMatches below.
    expect(await reconcileUnansweredTransition('start', 's-old', START, 1_000, stateFetch(active, [], sessions, null))).toEqual(
      NO_ANSWER
    );
    expect(await reconcileUnansweredTransition('start', 's-old', START, 1_000, stateFetch(active, [], sessions, 'tok-1'))).toEqual({
      ok: true,
      status: 200,
      body: { id: 's-new' },
    });
  });

  it("adopts by the session checks alone on a server that keeps no start tokens (the kiosk's embedded one)", async () => {
    const sessions = [{ id: 's-new', userId: 'u-a', templateId: 't-1', completedAt: null }];
    const active = { activeSessionId: 's-new', activeUserId: 'u-a' };
    const noTokenField = (async (url: unknown) => {
      const body = String(url).startsWith('/api/sessions') ? sessions : { sessionState: active };
      return new Response(JSON.stringify(body), { status: 200 });
    }) as typeof fetch;
    expect(await reconcileUnansweredTransition('start', 's-old', START, 1_000, noTokenField)).toEqual({
      ok: true,
      status: 200,
      body: { id: 's-new' },
    });
  });

  it('matches a start token only when the server reports that same one', () => {
    expect(startTokenMatches({ activeStartToken: 'tok-1' }, 'tok-1')).toBe(true);
    expect(startTokenMatches({ activeStartToken: 'tok-2' }, 'tok-1')).toBe(false);
    expect(startTokenMatches({ activeStartToken: null }, 'tok-1')).toBe(false);
    // No field at all: a server that keeps no tokens (the kiosk's embedded one) leaves it to sessionIsStartOf.
    expect(startTokenMatches({}, 'tok-1')).toBe(true);
    expect(startTokenMatches({}, null)).toBe(true);
    expect(startTokenMatches({ activeStartToken: null }, null)).toBe(false);
    expect(startTokenMatches({ activeStartToken: '' }, '')).toBe(false);
    expect(startTokenMatches(null, 'tok-1')).toBe(false);
  });

  it('makes a new random start token each time, from getRandomValues', () => {
    const a = newStartToken();
    const b = newStartToken();
    expect(a).toMatch(/^[0-9a-f]{32}$/);
    expect(a).not.toBe(b);
    const fixed = { getRandomValues: <T extends ArrayBufferView | null>(arr: T) => { new Uint8Array(arr!.buffer).fill(171); return arr; } };
    expect(newStartToken(fixed as Pick<Crypto, 'getRandomValues'>)).toBe('ab'.repeat(16));
  });

  it("applies a start the server accepted after all, naming its session, once that session is the start's", async () => {
    const seen: string[] = [];
    const reply = await reconcileUnansweredTransition(
      'start',
      's-old',
      START,
      1_000,
      stateFetch({ activeSessionId: 's-new', activeUserId: 'u-a' }, seen, [
        { id: 's-new', userId: 'u-a', templateId: 't-1', completedAt: null },
        { id: 's-old', userId: 'u-a', templateId: null, completedAt: '2026-01-01T00:00:00Z' },
      ])
    );
    expect(seen).toEqual(['/api/state', '/api/sessions?userId=u-a']);
    expect(reply).toEqual({ ok: true, status: 200, body: { id: 's-new' } });
  });

  it("counts a start as failed when the session active for its lifter isn't the one it made", async () => {
    const NO_ANSWER = { ok: false, status: 0, body: null };
    const active = { activeSessionId: 's-k', activeUserId: 'u-a' };
    // The kiosk made a Free Lift session for the lifter's first set while the start was out.
    expect(
      await reconcileUnansweredTransition('start', null, START, 1_000, stateFetch(active, [], [
        { id: 's-k', userId: 'u-a', templateId: null, completedAt: null },
      ]))
    ).toEqual(NO_ANSWER);
    // Another routine started on the kiosk meanwhile.
    expect(
      await reconcileUnansweredTransition('start', null, START, 1_000, stateFetch(active, [], [
        { id: 's-k', userId: 'u-a', templateId: 't-2', completedAt: null },
      ]))
    ).toEqual(NO_ANSWER);
    // Its session, but already finished; or not listed for the lifter at all; or the sessions can't be read.
    expect(
      await reconcileUnansweredTransition('start', null, START, 1_000, stateFetch(active, [], [
        { id: 's-k', userId: 'u-a', templateId: 't-1', completedAt: '2026-01-01T00:00:00Z' },
      ]))
    ).toEqual(NO_ANSWER);
    expect(await reconcileUnansweredTransition('start', null, START, 1_000, stateFetch(active, [], []))).toEqual(NO_ANSWER);
    expect(await reconcileUnansweredTransition('start', null, START, 1_000, stateFetch(active, [], null))).toEqual(NO_ANSWER);
  });

  it('matches the active session to the lifter, workout and an unfinished session', () => {
    const mine = { id: 's-1', userId: 'u-a', templateId: 't-1', completedAt: null };
    expect(sessionIsStartOf([mine], 's-1', START)).toBe(true);
    expect(sessionIsStartOf([{ ...mine, templateId: null }], 's-1', START)).toBe(false);
    expect(sessionIsStartOf([{ ...mine, templateId: 't-2' }], 's-1', START)).toBe(false);
    expect(sessionIsStartOf([{ ...mine, userId: 'u-b' }], 's-1', START)).toBe(false);
    expect(sessionIsStartOf([{ ...mine, completedAt: '2026-01-01T00:00:00Z' }], 's-1', START)).toBe(false);
    expect(sessionIsStartOf([mine], 's-2', START)).toBe(false);
    expect(sessionIsStartOf([mine], null, START)).toBe(false);
    expect(sessionIsStartOf({ error: 'x' }, 's-1', START)).toBe(false);
  });

  it('applies a finish the server accepted after all, with its completed session as the body', async () => {
    const seen: string[] = [];
    const done = { id: 's-old', userId: 'u-a', completedAt: '2026-01-01T00:00:00Z', setLogs: [] };
    expect(
      await reconcileUnansweredTransition('finish', 's-old', null, 1_000, stateFetch({ activeSessionId: null }, seen, [done]))
    ).toEqual({ ok: true, status: 200, body: done });
    expect(seen).toEqual(['/api/state', '/api/sessions']);
  });

  it("counts a finish as unanswered when the active session moved but the shown one wasn't completed", async () => {
    const NO_ANSWER = { ok: false, status: 0, body: null };
    const open = { id: 's-old', userId: 'u-a', completedAt: null };
    // Another client started a session; or a server restart left none active.
    for (const sessionState of [{ activeSessionId: 's-other' }, { activeSessionId: null }]) {
      expect(await reconcileUnansweredTransition('finish', 's-old', null, 1_000, stateFetch(sessionState, [], [open]))).toEqual(
        NO_ANSWER
      );
    }
    // Not listed at all, or the sessions can't be read.
    expect(await reconcileUnansweredTransition('finish', 's-old', null, 1_000, stateFetch({ activeSessionId: null }, [], []))).toEqual(
      NO_ANSWER
    );
    expect(
      await reconcileUnansweredTransition('finish', 's-old', null, 1_000, stateFetch({ activeSessionId: null }, [], null))
    ).toEqual(NO_ANSWER);
  });

  it('finds the completed session by id, only with a completedAt', () => {
    const done = { id: 's-1', completedAt: '2026-01-01T00:00:00Z' };
    expect(completedSessionOf([done], 's-1')).toBe(done);
    expect(completedSessionOf([{ ...done, completedAt: null }], 's-1')).toBeNull();
    expect(completedSessionOf([{ id: 's-1' }], 's-1')).toBeNull();
    expect(completedSessionOf([done], 's-2')).toBeNull();
    expect(completedSessionOf([done], null)).toBeNull();
    expect(completedSessionOf({ error: 'x' }, 's-1')).toBeNull();
  });

  it('still counts one the server shows no sign of, or with no state to read, as unanswered', async () => {
    const NO_ANSWER = { ok: false, status: 0, body: null };
    expect(
      await reconcileUnansweredTransition('start', 's-old', START, 1_000, stateFetch({ activeSessionId: 's-old', activeUserId: 'u-a' }))
    ).toEqual(NO_ANSWER);
    expect(await reconcileUnansweredTransition('finish', 's-old', null, 1_000, stateFetch({ activeSessionId: 's-old' }))).toEqual(
      NO_ANSWER
    );
    const failing = (async () => {
      throw new Error('offline');
    }) as typeof fetch;
    expect(await reconcileUnansweredTransition('start', 's-old', START, 1_000, failing)).toEqual(NO_ANSWER);
  });
});

describe('two manual weights sent over one owed step weight, both refused', () => {
  const now = 100_000;
  const owedWeight = { seq: 4, sentAtMs: now - 3000, msg: setWeightMessage(80, 'standard', 0, true), userId: 'u1' };
  const refusal = { type: 'error', code: 'ENGAGED', command: 'set_weight' };

  it("carries the step weight the first dropped to the second, owed again on the second's refusal", () => {
    const first = supersededAfterManualSend(owedWeight, null, now - 60);
    // The second send finds nothing owed (the first dropped it): it still carries the step weight.
    const second = supersededAfterManualSend(undefined, first, now - 40);
    expect(second).toEqual({ load: owedWeight, sentAtMs: now - 40 });
    // The first's refusal no longer matches (the second is the last send); the second's restores the step weight.
    const sent = { set_weight: now - 40 };
    expect(supersededLoadToRestore(refusal, second, sent, now, 4, {}, 'u1')).toBe(owedWeight);
  });

  it('restores it only for its own change and lifter, and prefers a weight owed at the later send', () => {
    const second = supersededAfterManualSend(undefined, { load: owedWeight, sentAtMs: now - 60 }, now - 40);
    const sent = { set_weight: now - 40 };
    expect(supersededLoadToRestore(refusal, second, sent, now, 5, {}, 'u1')).toBeNull();
    expect(supersededLoadToRestore(refusal, second, sent, now, 4, {}, 'u2')).toBeNull();
    const newer = { seq: 4, sentAtMs: now - 50, msg: setWeightMessage(90, 'standard', 0, true) };
    expect(supersededAfterManualSend(newer, { load: owedWeight, sentAtMs: now - 60 }, now - 40)).toEqual({
      load: newer,
      sentAtMs: now - 40,
    });
    expect(supersededAfterManualSend(undefined, null, now - 40)).toBeNull();
  });
});

describe('a manual weight accepted over an owed step weight, then a later manual weight refused', () => {
  const t1 = 100_000;
  const owedWeight = { seq: 4, sentAtMs: t1 - 3000, msg: setWeightMessage(50, 'standard', 0, true), userId: 'u1' };
  const refusal = { type: 'error', code: 'ENGAGED', command: 'set_weight' };
  const frame = (lb: number, extra: Partial<TelemetryFrame> = {}) =>
    ({ target_weight_lb: lb, profile_mode: 'standard', modifier_pct: 0, snapshot: false, link_lost: false, ...extra }) as TelemetryFrame;
  const sw = (lb: number, mode: Parameters<typeof setWeightMessage>[1] = 'standard', pct = 0) => setWeightMessage(lb, mode, pct);

  it('owes no step weight once a live frame showed the accepted weight', () => {
    // 55 goes out with the weight off (the motor shows the old 40), dropping the owed 50: accepted, a frame shows 55.
    let superseded = withManualWeightSent(supersededAfterManualSend(owedWeight, null, t1), sw(55), frame(40));
    expect(supersededAfterFrame(superseded, frame(55, { snapshot: true }))).toBe(superseded);
    expect(supersededAfterFrame(superseded, frame(55, { link_lost: true }))).toBe(superseded);
    expect(supersededAfterFrame(superseded, frame(40))).toBe(superseded);
    superseded = supersededAfterFrame(superseded, frame(55));
    expect(superseded).toBeNull();
    // Under load, + sends 56 (within the refusal window of 55): refused ENGAGED, nothing owed again.
    const t2 = t1 + 1000;
    superseded = withManualWeightSent(supersededAfterManualSend(undefined, superseded, t2), sw(56), frame(55));
    expect(supersededLoadToRestore(refusal, superseded, { set_weight: t2 }, t2 + 50, 4, {}, 'u1')).toBeNull();
  });

  it('owes no step weight when the earlier send is past the refusal window with no refusal', () => {
    const first = supersededAfterManualSend(owedWeight, null, t1);
    const t2 = t1 + REFUSAL_MATCH_MS + 1;
    const second = supersededAfterManualSend(undefined, first, t2);
    expect(second).toBeNull();
    expect(supersededLoadToRestore(refusal, second, { set_weight: t2 }, t2 + 50, 4, {}, 'u1')).toBeNull();
  });

  it('still owes it when both are refused before any frame showed either weight', () => {
    const first = withManualWeightSent(supersededAfterManualSend(owedWeight, null, t1), sw(55), frame(40));
    const t2 = t1 + 40;
    let second = withManualWeightSent(supersededAfterManualSend(undefined, first, t2), sw(56), frame(40));
    second = supersededAfterFrame(second, frame(40));
    expect(second?.unshownLoads).toEqual([
      { weight_lb: 55, profile: 'standard', modifier_pct: 0 },
      { weight_lb: 56, profile: 'standard', modifier_pct: 0 },
    ]);
    expect(supersededLoadToRestore(refusal, second, { set_weight: t2 }, t2 + 50, 4, {}, 'u1')).toBe(owedWeight);
  });

  it('takes no frame already showing the weight at the send as that send accepted', () => {
    // The motor already reads 55 (the old step's weight) when the lifter sends 55: that frame proves nothing.
    const superseded = withManualWeightSent(supersededAfterManualSend(owedWeight, null, t1), sw(55), frame(55));
    expect(supersededAfterFrame(superseded, frame(55))).toBe(superseded);
    expect(supersededLoadToRestore(refusal, superseded, { set_weight: t1 }, t1 + 50, 4, {}, 'u1')).toBe(owedWeight);
  });

  it('takes a mode-only change a frame showed as accepted: a later refused + press does not put the step weight back', () => {
    // The owed step weight is 50; the motor reads 40 standard. The lifter changes the mode only (40 eccentric 25):
    // same base weight as the frame, so its weight alone would never show it accepted.
    let superseded = withManualWeightSent(supersededAfterManualSend(owedWeight, null, t1), sw(40, 'eccentric', 25), frame(40));
    expect(superseded?.unshownLoads).toEqual([{ weight_lb: 40, profile: 'eccentric', modifier_pct: 25 }]);
    // A frame still at standard proves nothing; one showing the new mode and modifier is that send accepted.
    expect(supersededAfterFrame(superseded, frame(40))).toBe(superseded);
    expect(supersededAfterFrame(superseded, frame(40, { profile_mode: 'eccentric', modifier_pct: 30 }))).toBe(superseded);
    superseded = supersededAfterFrame(superseded, frame(40, { profile_mode: 'eccentric', modifier_pct: 25 }));
    expect(superseded).toBeNull();
    // Under load, + sends 41 eccentric 25 within the refusal window: refused ENGAGED, and the step weight stays dropped.
    const t2 = t1 + 1000;
    superseded = withManualWeightSent(
      supersededAfterManualSend(undefined, superseded, t2),
      sw(41, 'eccentric', 25),
      frame(40, { profile_mode: 'eccentric', modifier_pct: 25 })
    );
    expect(supersededLoadToRestore(refusal, superseded, { set_weight: t2 }, t2 + 50, 4, {}, 'u1')).toBeNull();
  });

  it('takes a modifier-only change a frame showed as accepted the same way', () => {
    const atStart = frame(40, { profile_mode: 'chains', modifier_pct: 25 });
    let superseded = withManualWeightSent(supersededAfterManualSend(owedWeight, null, t1), sw(40, 'chains', 50), atStart);
    superseded = supersededAfterFrame(superseded, frame(40, { profile_mode: 'chains', modifier_pct: 50 }));
    expect(superseded).toBeNull();
  });

  it('notes no send whose whole load the last frame already showed', () => {
    const superseded = supersededAfterManualSend(owedWeight, null, t1);
    const atSend = frame(40, { profile_mode: 'eccentric', modifier_pct: 25 });
    expect(withManualWeightSent(superseded, sw(40, 'eccentric', 25), atSend)).toBe(superseded);
  });
});


describe('an owed step load a live frame already shows applied', () => {
  const now = 100_000;
  const weight = { seq: 4, sentAtMs: now - 100, msg: setWeightMessage(80, 'eccentric', 25, true) };
  const accessory = { seq: 4, sentAtMs: now - 100, msg: setAccessoryMessage('BAR', true) };
  const frame = (extra: Partial<TelemetryFrame> = {}) =>
    ({
      weight_enabled: false,
      target_weight_lb: 80,
      profile_mode: 'eccentric',
      modifier_pct: 25,
      accessory: 'BAR',
      snapshot: false,
      link_lost: false,
      ...extra,
    }) as TelemetryFrame;

  it('is never resent over a later change once a frame showed it: a refusal credited to it by timing was another send', () => {
    // Two set_weight sends in flight; the step load (80 eccentric 25) went out last. The first send's refusal comes
    // back and, naming no request, is credited to the step load, which is owed.
    const refused = refusedStepLoad(
      { type: 'error', code: 'ENGAGED', command: 'set_weight' },
      { set_weight: weight },
      { set_weight: now - 100 },
      now
    );
    expect(refused).toBe(weight);
    let owed: Record<string, typeof weight> = { set_weight: refused! };
    // The motor accepted the step load: the next live frame shows it, so it is owed no more.
    owed = withoutAppliedStepLoads(owed, frame());
    expect(owed).toEqual({});
    // Nothing goes out on a later weight-off frame (the lifter's newer weight stands).
    expect(stepLoadsToResend(owed, 4, frame({ target_weight_lb: 95 }), null, now + 5_000)).toEqual([]);
  });

  it("matches a weight only by weight, mode and modifier all, and an attachment by the frame's", () => {
    expect(stepLoadShownApplied(weight, frame())).toBe(true);
    expect(stepLoadShownApplied(weight, frame({ target_weight_lb: 80.5 }))).toBe(false);
    expect(stepLoadShownApplied(weight, frame({ profile_mode: 'standard' }))).toBe(false);
    expect(stepLoadShownApplied(weight, frame({ modifier_pct: 30 }))).toBe(false);
    expect(stepLoadShownApplied(accessory, frame())).toBe(true);
    expect(stepLoadShownApplied(accessory, frame({ accessory: 'HANDLES' }))).toBe(false);
  });

  it('keeps it owed on a cached or link-lost frame, and keeps what the frame does not show', () => {
    const owed = { set_weight: weight, set_accessory: accessory };
    expect(withoutAppliedStepLoads(owed, frame({ snapshot: true }))).toBe(owed);
    expect(withoutAppliedStepLoads(owed, frame({ link_lost: true }))).toBe(owed);
    expect(withoutAppliedStepLoads(owed, frame({ target_weight_lb: 70, accessory: 'HANDLES' }))).toBe(owed);
    expect(withoutAppliedStepLoads(owed, frame({ target_weight_lb: 70 }))).toEqual({ set_weight: weight });
    // Not changed in place.
    expect(owed).toEqual({ set_weight: weight, set_accessory: accessory });
  });
});
