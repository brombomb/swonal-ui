import { describe, expect, it } from 'vitest';
import type { WeightLoad } from '../src/client/src/utils/motorCommands';
import { AccessoryDeclaration, expectAccessoryMessage } from '../src/client/src/utils/accessoryDeclaration';
import {
  flaggedStepLoadMessages,
  isCommandDaemonReading,
  noteOwnSession,
  OwedLoadSession,
  OWED_LOAD_FRESH_MS,
  OWED_LOAD_MAX_FRAME_GAP_MS,
  OWED_LOAD_MAX_REFUSED_DELIVERIES,
  OWED_LOAD_REFUSAL_MATCH_MS,
  OWED_LOAD_SETTLE_MS,
  OwedStepLoad,
  owedLoadBackoffMs,
  sessionChangeDropsOwedLoad,
  weightForChosenLifter,
  type OwedFrameResult,
  type OwedLoadFrame,
  type StepLoadParts,
  type StepLoadRequests,
} from '../src/client/src/utils/owedStepLoad';

const STEP = 7;
const SETTLE = OWED_LOAD_SETTLE_MS;
const LOAD: WeightLoad = { weightLb: 60, mode: 'standard', modifierPct: 0 };
const OTHER_LOAD: WeightLoad = { weightLb: 30, mode: 'standard', modifierPct: 0 };
/** The hook's count of messages received on its socket: each refusal and frame is the next one. */
let messages = 0;
const next = () => ++messages;

/** A live frame (not the server's snapshot) with the board link up, the weight on and the motor on HANDLES at 45 lb. */
function frame(overrides: Partial<OwedLoadFrame> = {}): OwedLoadFrame {
  return {
    mode: 'CUSTOM',
    weight_enabled: true,
    link_lost: false,
    accessory: 'HANDLES',
    target_weight_lb: 45,
    profile_mode: 'standard',
    modifier_pct: 0,
    ...overrides,
  };
}
const off = (overrides: Partial<OwedLoadFrame> = {}) => frame({ weight_enabled: false, ...overrides });

/** Weight-off frames at [startMs] and again [SETTLE] later; returns what the second did. */
function settle(owed: OwedStepLoad, startMs = 0, overrides: Partial<OwedLoadFrame> = {}): OwedFrameResult {
  expect(owed.frame(off(overrides), STEP, true, startMs, next())).toBeNull();
  return owed.frame(off(overrides), STEP, true, startMs + SETTLE, next());
}

/** A step load for BAR + 60 lb sent for [STEP] at 0, both parts refused because the weight is on. */
function owedBoth(): OwedStepLoad {
  const owed = new OwedStepLoad();
  owed.sent('BAR', LOAD, STEP, 0);
  expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
  expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
  return owed;
}

/** A delivery's request ids: none, as these frames don't say the daemon answers loads (load_acks). */
const NO_REQUESTS = { accessory: null, load: null };
const BOTH = { deliver: { accessory: 'BAR', load: LOAD }, partial: false, requests: NO_REQUESTS };
const WEIGHT_ONLY = { deliver: { accessory: null, load: LOAD }, partial: false, requests: NO_REQUESTS };

describe('OwedStepLoad: a refused step load becomes owed', () => {
  it('owes each part refused because the weight is on', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.current).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.current).toEqual({ accessory: 'BAR', load: LOAD });
  });

  it('owes nothing for a part not sent, a second refusal of the same part, or another code', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe(false);
    expect(owed.refused('set_weight', 'LOCKED', STEP, 0, next())).toBe(false);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
    expect(owed.current).toEqual({ accessory: null, load: LOAD });
    expect(settle(owed, 1)).toEqual(WEIGHT_ONLY);
    // The one refusal the delivery can take, then nothing more.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 1 + SETTLE, next())).toBe('owed');
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 1 + SETTLE, next())).toBe(false);
  });

  it('owes nothing before any step load went out', () => {
    expect(new OwedStepLoad().refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
  });

  it('never owes a load refused because the link is down, and drops what was owed', () => {
    const owed = owedBoth();
    expect(owed.refused('set_weight', 'LINK_LOST', STEP, 0, next())).toBe(false);
    expect(owed.current).toBeNull();
    // The link loss also forgets the load sent: a refusal coming back later is no reason to owe it.
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe(false);
  });

  it('owes nothing when the step changed between the send and the refusal', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.refused('set_weight', 'ENGAGED', STEP + 1, 0, next())).toBe(false);
    expect(owed.current).toBeNull();
  });

  it(`owes nothing for a refusal more than ${OWED_LOAD_REFUSAL_MATCH_MS} ms after the load (someone else's)`, () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 1000);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 1000 + OWED_LOAD_REFUSAL_MATCH_MS + 1, next())).toBe(false);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 1000 + OWED_LOAD_REFUSAL_MATCH_MS, next())).toBe('owed');
  });

  it('owes nothing for a part a live frame already showed on the motor: the attachment is set, the weight unconfirmed', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    owed.frame(off({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, 0, next());
    // The attachment a frame shows is on the motor (the daemon only records it): nothing to tell.
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('applied');
    // The weight's own write never ran: what the motor held, or someone else's write perhaps still in flight. Frames
    // don't tell them apart, so the lifter is told to check the weight.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('unconfirmed');
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
    expect(owed.current).toBeNull();
    // Only a part sent: one the lifter picked since isn't the step load's.
    const picked = new OwedStepLoad();
    picked.sent('BAR', null, STEP, 0);
    picked.lifterPicked('set_accessory');
    expect(picked.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe(false);
  });

  it('a step that keeps the weight: the attachment is owed, the unchanged weight left to its end, no frame between', () => {
    const owed = new OwedStepLoad();
    // The last frame before the load: refused, the load changed nothing, so it still shows what is on the motor.
    owed.frame(frame({ target_weight_lb: 60 }), STEP, true, 0, next());
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 20, next())).toBe('owed');
    // Only that frame shows the weight: unconfirmed, said when the owed attachment ends (its notice stays meanwhile).
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 20, next())).toBe('applied');
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    // Someone sets BAR: the attachment settles, and that end says the weight wasn't confirmed either.
    expect(owed.frame(off({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, 100, next())).toEqual({
      unconfirmed: true,
    });
  });

  it('a load seen land on the motor since it was sent is applied, even if someone changed it after', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    // The motor still held 45 lb, then 60 lb landed.
    owed.frame(off(), STEP, true, 0, next());
    owed.frame(off({ target_weight_lb: 60 }), STEP, true, 30, next());
    // Someone else sets 70 and engages; a refusal relayed unmarked to this client is theirs, not this load's.
    owed.frame(frame({ target_weight_lb: 70 }), STEP, true, 100, next());
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 200, next())).toBe('applied');
    expect(owed.current).toBeNull();
  });

  it('takes nothing as applied from the snapshot, a link_lost frame, or a frame before a link loss', () => {
    const owed = new OwedStepLoad();
    owed.frame(frame({ accessory: 'BAR', target_weight_lb: 60, snapshot: true }), STEP, true, 0, next());
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    const lost = new OwedStepLoad();
    lost.frame(frame({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, 0, next());
    lost.frame(frame({ link_lost: true }), STEP, true, 0, next());
    lost.sent('BAR', LOAD, STEP, 0);
    expect(lost.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    const cleared = new OwedStepLoad();
    cleared.frame(frame({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, 0, next());
    cleared.clear();
    cleared.sent('BAR', LOAD, STEP, 0);
    expect(cleared.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
  });

  it("still owes a part the frames don't show: not the snapshot, not another mode", () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    owed.frame(off({ accessory: 'BAR', snapshot: true }), STEP, true, 0, next());
    owed.frame(off({ target_weight_lb: 60, profile_mode: 'eccentric' }), STEP, true, 0, next());
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
  });
});

describe('OwedStepLoad: delivered only on fresh, confirmed weight-off frames', () => {
  it('sends the owed load once live frames have read the weight off for the settle time, with the link up', () => {
    const owed = owedBoth();
    expect(owed.frame(frame(), STEP, true, 0, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 1000, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 1000 + SETTLE - 1, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 1000 + SETTLE, next())).toEqual(BOTH);
    expect(owed.current).toBeNull();
  });

  it('starts the settle time again after any frame that is not a confirmed weight-off one', () => {
    const owed = owedBoth();
    let t = 0;
    for (const interruption of [frame(), off({ mode: 'STOCK' }), frame({ weight_enabled: undefined })]) {
      expect(owed.frame(interruption, STEP, true, t, next())).toBeNull();
      expect(owed.frame(off(), STEP, true, t + 1, next())).toBeNull();
      expect(owed.frame(interruption, STEP, true, t + SETTLE / 2, next())).toBeNull();
      expect(owed.frame(off(), STEP, true, t + SETTLE, next())).toBeNull();
      expect(owed.frame(off(), STEP, true, t + SETTLE + SETTLE / 2, next())).toBeNull();
      t += SETTLE * 4;
    }
    // And after a frame handled while the daemon link or this socket was down.
    expect(owed.frame(frame(), STEP, true, t, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, t + 1, next())).toBeNull();
    expect(owed.frame(off(), STEP, false, t + SETTLE / 2, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, t + SETTLE, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, t + SETTLE * 2, next())).toEqual(BOTH);
  });

  it("never sends on the server's cached snapshot, even ones reading the weight off", () => {
    const owed = owedBoth();
    expect(owed.frame(off({ snapshot: true }), STEP, true, 0, next())).toBeNull();
    expect(owed.frame(off({ snapshot: true }), STEP, true, SETTLE * 10, next())).toBeNull();
    expect(owed.current).not.toBeNull();
  });

  it('never sends while the weight is on, or when the frame does not say it is off', () => {
    const owed = owedBoth();
    for (const weight_enabled of [true, undefined, null, 'false', 0]) {
      for (const at of [0, SETTLE, SETTLE * 2]) {
        expect(owed.frame(frame({ weight_enabled }), STEP, true, at, next())).toBeNull();
      }
    }
    expect(owed.current).toEqual({ accessory: 'BAR', load: LOAD });
  });

  it('never sends while the server has no daemon link or this socket is closed', () => {
    const owed = owedBoth();
    expect(owed.frame(off(), STEP, false, 0, next())).toBeNull();
    expect(owed.frame(off(), STEP, false, SETTLE * 2, next())).toBeNull();
    expect(owed.current).not.toBeNull();
    expect(settle(owed, SETTLE * 3)).toEqual(BOTH);
  });

  it('never sends in Stock mode', () => {
    const owed = owedBoth();
    expect(owed.frame(off({ mode: 'STOCK' }), STEP, true, 0, next())).toBeNull();
    expect(owed.frame(off({ mode: 'STOCK' }), STEP, true, SETTLE * 2, next())).toBeNull();
    expect(owed.current).not.toBeNull();
  });

  it("drops it on a frame sent while the board link is down (the daemon's weight-off there is no reading)", () => {
    const owed = owedBoth();
    expect(owed.frame(off({ link_lost: true }), STEP, true, 0, next())).toEqual({ dropped: 'link' });
    expect(owed.current).toBeNull();
    expect(settle(owed, SETTLE)).toBeNull();
  });

  it('forgets the load sent on a link_lost frame, even with nothing owed yet', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.frame(off({ link_lost: true }), STEP, true, 0, next())).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe(false);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
  });

  it('drops it on a link_lost frame received before the refusal, too', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    const buffered = next();
    owed.refused('set_weight', 'ENGAGED', STEP, 0, next());
    expect(owed.frame(off({ link_lost: true }), STEP, true, 0, buffered)).toEqual({ dropped: 'link' });
    expect(owed.current).toBeNull();
  });

  it('after a link loss, a load owed again needs live frames after that refusal', () => {
    const owed = owedBoth();
    expect(owed.clear()).toBe(true);
    expect(settle(owed)).toBeNull();
    owed.sent('BAR', LOAD, STEP, 0);
    owed.refused('set_weight', 'ENGAGED', STEP, 0, next());
    expect(owed.frame(off({ snapshot: true }), STEP, true, 0, next())).toBeNull();
    expect(settle(owed, 1)).toEqual(WEIGHT_ONLY);
  });

  it('sends each owed load exactly once, however many weight-off frames follow', () => {
    const owed = owedBoth();
    const results = Array.from({ length: 60 }, (_, i) => owed.frame(off(), STEP, true, i * 33, next()));
    expect(results.filter((r) => r !== null && 'deliver' in r)).toEqual([BOTH]);
  });
});

describe('OwedStepLoad: only a frame received after the refusal counts', () => {
  it('ignores a frame received before the refusal, even one processed after it, and delivers on newer ones', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    const buffered = next();
    const refusal = next();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, refusal)).toBe('owed');
    // Weight-off frames that came in before the refusal: no delivery, no settle time, no baseline taken from them.
    expect(owed.frame(off({ target_weight_lb: 10 }), STEP, true, 0, buffered)).toBeNull();
    expect(owed.frame(off(), STEP, true, SETTLE, refusal)).toBeNull();
    expect(owed.current).toEqual({ accessory: null, load: LOAD });
    expect(owed.frame(off(), STEP, true, SETTLE * 2, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, SETTLE * 3, next())).toEqual(WEIGHT_ONLY);
  });

  it('waits for frames after the newest refusal when the other part is refused later', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    owed.refused('set_accessory', 'ENGAGED', STEP, 0, next());
    const between = next();
    owed.refused('set_weight', 'ENGAGED', STEP, 0, next());
    expect(owed.frame(off(), STEP, true, 0, between)).toBeNull();
    expect(owed.frame(off(), STEP, true, SETTLE * 2, between)).toBeNull();
    expect(settle(owed, SETTLE * 3)).toEqual(BOTH);
  });

  it('starts the settle time again when the other part is refused during it', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    owed.refused('set_accessory', 'ENGAGED', STEP, 0, next());
    expect(owed.frame(off(), STEP, true, 0, next())).toBeNull();
    owed.refused('set_weight', 'ENGAGED', STEP, SETTLE / 2, next());
    expect(owed.frame(off(), STEP, true, SETTLE, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, SETTLE * 2, next())).toEqual(BOTH);
  });
});

describe('OwedStepLoad: a refused delivery is owed again, backing off, and given up', () => {
  it('waits 1 s, then 2 s, ... up to 30 s between deliveries refused in a row', () => {
    expect([0, 1, 2, 3, 5, 6, 10].map(owedLoadBackoffMs)).toEqual([0, 1000, 2000, 4000, 16_000, 30_000, 30_000]);
    const owed = owedBoth();
    expect(settle(owed, 0)).toEqual(BOTH);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 600, next())).toBe('owed');
    expect(owed.frame(off(), STEP, true, 600, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 1599, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 1600, next())).toEqual(WEIGHT_ONLY);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 2000, next())).toBe('owed');
    expect(owed.frame(off(), STEP, true, 2000, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 3000, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 3999, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 4000, next())).toEqual(WEIGHT_ONLY);
  });

  it(`gives up after ${OWED_LOAD_MAX_REFUSED_DELIVERIES} refused deliveries in a row and owes nothing more`, () => {
    const owed = owedBoth();
    let now = 0;
    let deliveries = 0;
    for (let round = 1; round <= OWED_LOAD_MAX_REFUSED_DELIVERIES; round += 1) {
      now += 60_000;
      expect(settle(owed, now)).toEqual(BOTH);
      now += SETTLE;
      deliveries += 1;
      const last = round === OWED_LOAD_MAX_REFUSED_DELIVERIES;
      expect(owed.refused('set_accessory', 'ENGAGED', STEP, now, next()), `round ${round}`).toBe(last ? false : 'owed');
      expect(owed.refused('set_weight', 'ENGAGED', STEP, now, next()), `round ${round}`).toBe(last ? false : 'owed');
    }
    expect(deliveries).toBe(OWED_LOAD_MAX_REFUSED_DELIVERIES);
    expect(owed.current).toBeNull();
    expect(settle(owed, now + 600_000)).toBeNull();
  });

  it('counts again from a new step load', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    owed.refused('set_weight', 'ENGAGED', STEP, 0, next());
    let now = 0;
    for (let round = 1; round < OWED_LOAD_MAX_REFUSED_DELIVERIES; round += 1) {
      now += 60_000;
      expect(settle(owed, now)).toEqual(WEIGHT_ONLY);
      expect(owed.refused('set_weight', 'ENGAGED', STEP, now + SETTLE, next())).toBe('owed');
    }
    now += 60_000;
    owed.sent(null, OTHER_LOAD, STEP, now);
    owed.refused('set_weight', 'ENGAGED', STEP, now, next());
    expect(settle(owed, now)).toEqual({
      deliver: { accessory: null, load: OTHER_LOAD },
      partial: false,
      requests: NO_REQUESTS,
    });
    expect(owed.refused('set_weight', 'ENGAGED', STEP, now + SETTLE, next())).toBe('owed');
  });
});

describe('OwedStepLoad: superseded and cancelled', () => {
  it('a newer step drops everything the previous one owed, even parts the new one does not send', () => {
    const owed = owedBoth();
    expect(owed.sent(null, null, STEP + 1, 0)).toBe('clean');
    expect(new OwedStepLoad().sent('BAR', null, STEP, 0)).toBe(false);
    expect(owed.current).toBeNull();
    expect(owed.frame(off(), STEP + 1, true, 0, next())).toBeNull();
  });

  it('a step change with no load of its own (a partner rotation, a tapped Start or Finish) drops it', () => {
    const owed = owedBoth();
    expect(owed.frame(off(), STEP + 1, true, 0, next())).toEqual({ dropped: 'step' });
    expect(owed.current).toBeNull();
  });

  it('Side 1 to Side 2 keeps what is owed for the next step count, and delivers it there once', () => {
    const owed = owedBoth();
    owed.stepKept(STEP, STEP + 1);
    expect(owed.current).toEqual({ accessory: 'BAR', load: LOAD });
    expect(owed.frame(off(), STEP + 1, true, 0, next())).toBeNull();
    expect(owed.frame(off(), STEP + 1, true, SETTLE, next())).toMatchObject({
      deliver: { accessory: 'BAR', load: LOAD },
    });
  });

  it('a refusal that arrives after the side switch is still owed', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    owed.stepKept(STEP, STEP + 1);
    expect(owed.refused('set_weight', 'ENGAGED', STEP + 1, 0, next())).toBe('owed');
  });

  it('the side switch keeps nothing that was for another step', () => {
    const owed = owedBoth();
    owed.stepKept(STEP + 4, STEP + 5);
    expect(owed.frame(off(), STEP + 5, true, 0, next())).toEqual({ dropped: 'step' });
  });

  it("a newer load for the same step (a lifter switch's weight) replaces only the part it carries", () => {
    const owed = owedBoth();
    expect(owed.sent(null, OTHER_LOAD, STEP, 0)).toBe(false);
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    // Replacing the last part owed leaves nothing owed (its notice goes).
    const weightOnly = new OwedStepLoad();
    weightOnly.sent(null, LOAD, STEP, 0);
    weightOnly.refused('set_weight', 'ENGAGED', STEP, 0, next());
    expect(weightOnly.sent(null, OTHER_LOAD, STEP, 0)).toBe('clean');
    owed.refused('set_weight', 'ENGAGED', STEP, 0, next());
    expect(settle(owed, 1)).toEqual({
      deliver: { accessory: 'BAR', load: OTHER_LOAD },
      partial: false,
      requests: NO_REQUESTS,
    });
  });

  it("the lifter's own pick cancels that part, and their refused pick is not taken as the step's", () => {
    const owed = owedBoth();
    expect(owed.lifterPicked('set_weight')).toBe(false);
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(owed.lifterPicked('set_accessory')).toBe('clean');
    expect(owed.current).toBeNull();
    const fresh = new OwedStepLoad();
    fresh.sent('BAR', LOAD, STEP, 0);
    fresh.lifterPicked('set_weight');
    expect(fresh.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
    expect(fresh.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    // A pick isn't a part lost to someone else: what's left goes out as a whole.
    expect(settle(fresh, 1)).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: false,
      requests: NO_REQUESTS,
    });
  });

  it("a pick that empties it says so when a part was dropped first (the step's weight didn't load)", () => {
    const owed = owedBoth();
    owed.lifterChanged();
    expect(owed.lifterPicked('set_accessory')).toBe('partial');
    // The lifter set the dropped part themselves: nothing is missing.
    const set = owedBoth();
    set.lifterChanged();
    expect(set.lifterPicked('set_weight')).toBe(false);
    expect(set.lifterPicked('set_accessory')).toBe('clean');
  });

  it("a set log's next step after another lifter was chosen: its weight is neither sent nor owed, its attachment is", () => {
    // Lifter A's set log took count 3 before it was posted; B was chosen while it was out (count 4).
    const sentLoad = weightForChosenLifter(LOAD, 'A', 3, 4, 'B');
    expect(sentLoad).toBeNull();
    expect(flaggedStepLoadMessages({ accessory: 'BAR', load: sentLoad }).map((m) => m.type)).toEqual(['set_accessory']);
    const owed = new OwedStepLoad();
    owed.sent('BAR', sentLoad, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    // A weight refusal now is nothing of this client's: nothing of A's goes out for B.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(settle(owed, 1)).toEqual({ deliver: { accessory: 'BAR', load: null }, partial: false, requests: NO_REQUESTS });
    // Another lifter already chosen when the log began (-1): left out too.
    expect(weightForChosenLifter(LOAD, 'A', -1, 0, 'B')).toBeNull();
    // A chosen again by the time it goes out (A, B, then A): A's own next step, kept; also when B was already chosen
    // as the log began (-1) and A is chosen again since.
    expect(weightForChosenLifter(LOAD, 'A', 3, 5, 'A')).toBe(LOAD);
    expect(weightForChosenLifter(LOAD, 'A', -1, 5, 'A')).toBe(LOAD);
  });

  it('keeps the weight of a set log with no lifter chosen meanwhile, and of a send that takes no count', () => {
    expect(weightForChosenLifter(LOAD, 'A', 4, 4, 'B')).toBe(LOAD);
    // A step change: no count, sent and owed as usual.
    expect(weightForChosenLifter(LOAD, 'A', undefined, 9, 'B')).toBe(LOAD);
    expect(weightForChosenLifter(null, 'A', 4, 4, 'A')).toBeNull();
    // A count that moved, for no lifter named: left out.
    expect(weightForChosenLifter(LOAD, undefined, 3, 4, 'B')).toBeNull();
    expect(weightForChosenLifter(LOAD, '', 3, 4, '')).toBeNull();
  });

  it("a workout start's first-step weight: kept for the lifter it starts for, left out for one chosen meanwhile", () => {
    // A starts a workout for X (count 3 taken before the request). The server makes X active: count 4, X chosen.
    expect(weightForChosenLifter(LOAD, 'X', 3, 4, 'X')).toBe(LOAD);
    // Nothing reported yet when the reply comes: kept.
    expect(weightForChosenLifter(LOAD, 'X', 3, 3, 'A')).toBe(LOAD);
    // Another client switches to B while the start is out (before or after the server's switch to X): left out.
    expect(weightForChosenLifter(LOAD, 'X', 3, 4, 'B')).toBeNull();
    expect(weightForChosenLifter(LOAD, 'X', 3, 5, 'B')).toBeNull();
  });

  it("a lifter switch's suggested weight: kept for the lifter it picks, left out if another is chosen meanwhile", () => {
    // Switching to B bumps the count to 5 first; the count is taken after that.
    expect(weightForChosenLifter(LOAD, 'B', 5, 5, 'B')).toBe(LOAD);
    // Another client switches to C while B's records load: left out.
    expect(weightForChosenLifter(LOAD, 'B', 5, 6, 'C')).toBeNull();
    // A stale report of A lands before the server confirms B, and the records come back then: left out (fail-safe,
    // the lifter sets it). Once B is confirmed again it would be kept.
    expect(weightForChosenLifter(LOAD, 'B', 5, 6, 'A')).toBeNull();
    expect(weightForChosenLifter(LOAD, 'B', 5, 7, 'B')).toBe(LOAD);
  });

  it("a lifter picked here between a weight-off reading and the one that ends the settle time: A's weight never goes", () => {
    // A owes 60 lb; the motor holds 45. The weight comes off: the settle time starts.
    const weightOnly = new OwedStepLoad();
    weightOnly.sent(null, LOAD, STEP, 0);
    expect(weightOnly.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(weightOnly.frame(off(), STEP, true, 0, next())).toBeNull();
    // The lifter picks B (the hook's lifterChosen drops the owed weight in the same call), then a reading already in
    // transit ends the settle time: nothing of A's goes out for B.
    expect(weightOnly.lifterChanged()).toBe('partial');
    expect(weightOnly.current).toBeNull();
    expect(weightOnly.frame(off(), STEP, true, SETTLE, next())).toBeNull();
    expect(weightOnly.frame(off(), STEP, true, SETTLE * 3, next())).toBeNull();
    // With the attachment owed too, only the attachment goes.
    const both = owedBoth();
    expect(both.frame(off(), STEP, true, 0, next())).toBeNull();
    expect(both.lifterChanged()).toBe(false);
    expect(both.frame(off(), STEP, true, SETTLE, next())).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: true,
      requests: NO_REQUESTS,
    });
  });

  it("another lifter drops the owed weight (the previous lifter's), not the attachment, and says it's partial", () => {
    const owed = owedBoth();
    expect(owed.lifterChanged()).toBe(false);
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(settle(owed, 1)).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: true,
      requests: NO_REQUESTS,
    });
  });

  it("a same-step load carrying only the weight leaves the earlier send's attachment to answer its refusal", () => {
    // A lifter switch sends the new lifter's weight before the step's BAR refusal comes back.
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    owed.sent(null, OTHER_LOAD, STEP, 100);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 200, next())).toBe('owed');
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 200, next())).toBe('owed');
    expect(owed.current).toEqual({ accessory: 'BAR', load: OTHER_LOAD });
    // Each part's refusal window counts from its own send.
    const late = new OwedStepLoad();
    late.sent('BAR', LOAD, STEP, 0);
    late.sent(null, OTHER_LOAD, STEP, 9_000);
    expect(late.refused('set_accessory', 'ENGAGED', STEP, OWED_LOAD_REFUSAL_MATCH_MS + 1, next())).toBe(false);
    expect(late.refused('set_weight', 'ENGAGED', STEP, OWED_LOAD_REFUSAL_MATCH_MS + 1, next())).toBe('owed');
    // The same for a load carrying only the attachment: the earlier weight answers its refusal.
    const attachment = new OwedStepLoad();
    attachment.sent('BAR', LOAD, STEP, 0);
    attachment.sent('ROPE', null, STEP, 100);
    expect(attachment.refused('set_weight', 'ENGAGED', STEP, 200, next())).toBe('owed');
    expect(attachment.current).toEqual({ accessory: null, load: LOAD });
    // A kept part a live frame showed on the motor stays applied, even after someone changed it.
    const seen = new OwedStepLoad();
    seen.sent('BAR', LOAD, STEP, 0);
    seen.frame(off(), STEP, true, 0, next());
    seen.frame(off({ accessory: 'BAR' }), STEP, true, 30, next());
    seen.frame(frame({ accessory: 'HANDLES' }), STEP, true, 50, next());
    seen.sent(null, OTHER_LOAD, STEP, 100);
    expect(seen.refused('set_accessory', 'ENGAGED', STEP, 200, next())).toBe('applied');
    expect(seen.current).toBeNull();
    // The same when the other value shows before the weight-only load and BAR lands after it.
    const kept = new OwedStepLoad();
    kept.sent('BAR', LOAD, STEP, 0);
    kept.frame(off(), STEP, true, 0, next());
    kept.sent(null, OTHER_LOAD, STEP, 30);
    kept.frame(off({ accessory: 'BAR' }), STEP, true, 60, next());
    kept.frame(frame({ accessory: 'HANDLES' }), STEP, true, 90, next());
    expect(kept.refused('set_accessory', 'ENGAGED', STEP, 120, next())).toBe('applied');
    // Another step's load keeps nothing of the step before.
    const moved = new OwedStepLoad();
    moved.sent('BAR', LOAD, STEP, 0);
    moved.sent(null, LOAD, STEP + 1, 100);
    expect(moved.refused('set_accessory', 'ENGAGED', STEP + 1, 200, next())).toBe(false);
  });

  it('a same-step weight send keeps a partial delivery\'s dropped attachment dropped', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    owed.refused('set_accessory', 'ENGAGED', STEP, 0, next());
    owed.refused('set_weight', 'ENGAGED', STEP, 0, next());
    // Someone sets another attachment: only the weight goes out.
    expect(owed.frame(frame(), STEP, true, 1, next())).toBeNull();
    expect(owed.frame(frame({ accessory: 'ROPE' }), STEP, true, 2, next())).toBeNull();
    expect(settle(owed, 3)).toEqual({ deliver: { accessory: null, load: LOAD }, partial: true, requests: NO_REQUESTS });
    // A lifter switch's weight replaces it, refused in turn: still only part of the step's load.
    owed.sent(null, OTHER_LOAD, STEP, 600);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 700, next())).toBe('owed');
    expect(settle(owed, 10_000)).toEqual({
      deliver: { accessory: null, load: OTHER_LOAD },
      partial: true,
      requests: NO_REQUESTS,
    });
  });

  it('a part someone else set to what it asks for is done, not dropped', () => {
    const owed = owedBoth();
    expect(owed.frame(frame(), STEP, true, 1, next())).toBeNull();
    // The kiosk puts BAR on: nothing left to send for it, and the weight still goes out whole.
    expect(owed.frame(frame({ accessory: 'BAR' }), STEP, true, 2, next())).toBeNull();
    expect(owed.current).toEqual({ accessory: null, load: LOAD });
    expect(settle(owed, 3, { accessory: 'BAR' })).toEqual(WEIGHT_ONLY);
    // Both set to what they ask for: nothing to send, and nothing went wrong.
    const both = owedBoth();
    expect(both.frame(frame(), STEP, true, 1, next())).toBeNull();
    expect(both.frame(frame({ accessory: 'BAR' }), STEP, true, 2, next())).toBeNull();
    // Shown by an older daemon's frame only (no load_acks): not confirmed, so its notice says to check the weight.
    expect(both.frame(frame({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, 3, next())).toEqual({
      unconfirmed: true,
    });
    expect(both.current).toBeNull();
    // Set to another weight: dropped, so what goes out is only part of it.
    const other = owedBoth();
    expect(other.frame(frame(), STEP, true, 1, next())).toBeNull();
    expect(other.frame(frame({ target_weight_lb: 50 }), STEP, true, 2, next())).toBeNull();
    expect(settle(other, 3, { target_weight_lb: 50 })).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: true,
      requests: NO_REQUESTS,
    });
  });

  it('starts the settle time again after a gap in the frames', () => {
    const owed = owedBoth();
    expect(owed.frame(off(), STEP, true, 0, next())).toBeNull();
    // Five seconds with no frame: not five seconds read off.
    expect(owed.frame(off(), STEP, true, 5_000, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 5_000 + SETTLE - 1, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, 5_000 + SETTLE, next())).toEqual(BOTH);
    // A paired kiosk's frames, every 500 ms, or a gap of up to [OWED_LOAD_MAX_FRAME_GAP_MS], still count.
    const slow = owedBoth();
    expect(slow.frame(off(), STEP, true, 0, next())).toBeNull();
    expect(slow.frame(off(), STEP, true, OWED_LOAD_MAX_FRAME_GAP_MS, next())).toEqual(BOTH);
    const stalled = owedBoth();
    expect(stalled.frame(off(), STEP, true, 0, next())).toBeNull();
    expect(stalled.frame(off(), STEP, true, OWED_LOAD_MAX_FRAME_GAP_MS + 1, next())).toBeNull();
  });

  it('a partial delivery refused and owed again is still partial', () => {
    const owed = owedBoth();
    owed.lifterChanged();
    expect(settle(owed, 1)).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: true,
      requests: NO_REQUESTS,
    });
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 1 + SETTLE, next())).toBe('owed');
    expect(settle(owed, 10_000)).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: true,
      requests: NO_REQUESTS,
    });
    // A whole delivery refused and owed again stays whole.
    const whole = owedBoth();
    expect(settle(whole, 1)).toEqual(BOTH);
    whole.refused('set_accessory', 'ENGAGED', STEP, 1 + SETTLE, next());
    whole.refused('set_weight', 'ENGAGED', STEP, 1 + SETTLE, next());
    expect(settle(whole, 10_000)).toEqual(BOTH);
  });

  it("the new lifter's weight, owed in turn, makes the delivery whole again", () => {
    const owed = owedBoth();
    owed.lifterChanged();
    expect(owed.sent(null, OTHER_LOAD, STEP, 0)).toBe(false);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(settle(owed, 1)).toEqual({
      deliver: { accessory: 'BAR', load: OTHER_LOAD },
      partial: false,
      requests: NO_REQUESTS,
    });
    // Or loaded straight away: what's left goes out whole too.
    const loaded = owedBoth();
    loaded.lifterChanged();
    loaded.sent(null, OTHER_LOAD, STEP, 0);
    expect(settle(loaded, 1)).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: false,
      requests: NO_REQUESTS,
    });
    // A newer load that empties it after a part was dropped says so.
    const replaced = owedBoth();
    replaced.frame(frame(), STEP, true, 0, next());
    replaced.frame(frame({ accessory: 'ROPE' }), STEP, true, 0, next());
    expect(replaced.sent(null, OTHER_LOAD, STEP, 0)).toBe('partial');
  });

  it('another lifter drops an owed weight alone, and a later refusal of that weight is not owed', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    owed.refused('set_weight', 'ENGAGED', STEP, 0, next());
    expect(owed.lifterChanged()).toBe('partial');
    expect(owed.current).toBeNull();
    const fresh = new OwedStepLoad();
    fresh.sent('BAR', LOAD, STEP, 0);
    expect(fresh.lifterChanged()).toBe(false);
    expect(fresh.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
  });

  it('a weight someone else set since it was owed (the kiosk dial) cancels the owed weight', () => {
    const owed = owedBoth();
    owed.frame(frame(), STEP, true, 0, next());
    expect(owed.frame(frame({ target_weight_lb: 50 }), STEP, true, 0, next())).toBeNull();
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(settle(owed, 1, { target_weight_lb: 50 })).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: true,
      requests: NO_REQUESTS,
    });
  });

  it('an attachment someone set as the weight came off (a kiosk pick) cancels it during the settle time', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', null, STEP, 0);
    owed.refused('set_accessory', 'ENGAGED', STEP, 0, next());
    owed.frame(frame(), STEP, true, 0, next());
    expect(owed.frame(off(), STEP, true, 100, next())).toBeNull();
    expect(owed.frame(off({ accessory: 'ROPE' }), STEP, true, 200, next())).toEqual({ dropped: 'changed' });
    expect(owed.current).toBeNull();
    expect(owed.frame(off({ accessory: 'ROPE' }), STEP, true, 200 + SETTLE, next())).toBeNull();
  });

  it('takes the baseline from a live frame, not the snapshot', () => {
    const owed = owedBoth();
    owed.frame(frame({ snapshot: true, target_weight_lb: 10 }), STEP, true, 0, next());
    expect(settle(owed, 1)).toEqual(BOTH);
  });
});

describe('OwedStepLoad: cleared on finish and link loss', () => {
  it('clears what is owed and forgets the load sent', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    owed.refused('set_accessory', 'ENGAGED', STEP, 0, next());
    expect(owed.clear()).toBe(true);
    expect(owed.current).toBeNull();
    expect(owed.clear()).toBe(false);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
    expect(settle(owed, 1)).toBeNull();
  });
});

describe('OwedStepLoad: only a fresh reading shows a refused part applied', () => {
  const SIXTY = { target_weight_lb: 60 };

  it(`takes a part as applied only from a reading at most ${OWED_LOAD_FRESH_MS} ms old`, () => {
    for (const [age, expected] of [
      [OWED_LOAD_FRESH_MS, 'unconfirmed'],
      [OWED_LOAD_FRESH_MS + 1, 'owed'],
    ] as const) {
      const owed = new OwedStepLoad();
      owed.sent(null, LOAD, STEP, 0);
      expect(owed.frame(frame(SIXTY), STEP, true, 0, next())).toBeNull();
      expect(owed.refused('set_weight', 'ENGAGED', STEP, age, next())).toBe(expected);
    }
  });

  it('times freshness from the last reading, however late it came, and never from one timed after the refusal', () => {
    // Reporting stalled and resumed: the reading just before the refusal is fresh.
    const resumed = new OwedStepLoad();
    resumed.sent(null, LOAD, STEP, 4000);
    expect(resumed.frame(frame(), STEP, true, 0, next())).toBeNull();
    expect(resumed.frame(frame(SIXTY), STEP, true, 5000, next())).toBeNull();
    expect(resumed.refused('set_weight', 'ENGAGED', STEP, 5000 + OWED_LOAD_FRESH_MS, next())).toBe('unconfirmed');
    // A reading timed after the refusal (a clock that stepped) proves nothing about it.
    const ahead = new OwedStepLoad();
    ahead.sent(null, LOAD, STEP, 0);
    expect(ahead.frame(frame(SIXTY), STEP, true, 1000, next())).toBeNull();
    expect(ahead.refused('set_weight', 'ENGAGED', STEP, 900, next())).toBe('owed');
  });

  it("doesn't take a frame showing the part before any other value as it landing: a fresh reading of another owes it", () => {
    // 60 lb was on the motor already when the load went out; a frame shows it before the daemon takes the load.
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    expect(owed.frame(frame(SIXTY), STEP, true, 10, next())).toBeNull();
    // Someone set 45 lb; the daemon then refuses this load because the weight is on: it is this load's refusal.
    expect(owed.frame(frame(), STEP, true, 40, next())).toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 50, next())).toBe('owed');
    expect(owed.current).toEqual({ accessory: null, load: LOAD });
    // The same for the attachment.
    const bar = new OwedStepLoad();
    bar.sent('BAR', null, STEP, 0);
    expect(bar.frame(frame({ accessory: 'BAR' }), STEP, true, 10, next())).toBeNull();
    expect(bar.frame(frame(), STEP, true, 40, next())).toBeNull();
    expect(bar.refused('set_accessory', 'ENGAGED', STEP, 50, next())).toBe('owed');
    // Seen land after another value, it is applied, whatever the motor shows now.
    const landed = new OwedStepLoad();
    landed.sent(null, LOAD, STEP, 0);
    expect(landed.frame(frame(), STEP, true, 10, next())).toBeNull();
    expect(landed.frame(frame(SIXTY), STEP, true, 40, next())).toBeNull();
    expect(landed.frame(frame({ target_weight_lb: 70 }), STEP, true, 70, next())).toBeNull();
    expect(landed.refused('set_weight', 'ENGAGED', STEP, 80, next())).toBe('applied');
  });

  it('a fresh reading at the send showing another value counts: the first frame after it showing the part shows it land', () => {
    const owed = new OwedStepLoad();
    expect(owed.frame(frame(), STEP, true, 0, next())).toBeNull();
    owed.sent(null, LOAD, STEP, 10);
    expect(owed.frame(frame(SIXTY), STEP, true, 30, next())).toBeNull();
    // Someone sets 70 lb; a refusal relayed unmarked is theirs.
    expect(owed.frame(frame({ target_weight_lb: 70 }), STEP, true, 60, next())).toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 70, next())).toBe('applied');
    // A reading exactly OWED_LOAD_FRESH_MS old at the send still counts.
    const edge = new OwedStepLoad();
    expect(edge.frame(frame(), STEP, true, 0, next())).toBeNull();
    edge.sent(null, LOAD, STEP, OWED_LOAD_FRESH_MS);
    expect(edge.frame(frame(SIXTY), STEP, true, OWED_LOAD_FRESH_MS + 20, next())).toBeNull();
    expect(edge.frame(frame({ target_weight_lb: 70 }), STEP, true, OWED_LOAD_FRESH_MS + 50, next())).toBeNull();
    expect(edge.refused('set_weight', 'ENGAGED', STEP, OWED_LOAD_FRESH_MS + 60, next())).toBe('applied');
    // A stale reading at the send shows nothing about what the motor held then.
    const stale = new OwedStepLoad();
    expect(stale.frame(frame(), STEP, true, 0, next())).toBeNull();
    stale.sent(null, LOAD, STEP, OWED_LOAD_FRESH_MS + 1);
    expect(stale.frame(frame(SIXTY), STEP, true, OWED_LOAD_FRESH_MS + 20, next())).toBeNull();
    expect(stale.frame(frame({ target_weight_lb: 70 }), STEP, true, OWED_LOAD_FRESH_MS + 50, next())).toBeNull();
    expect(stale.refused('set_weight', 'ENGAGED', STEP, OWED_LOAD_FRESH_MS + 60, next())).toBe('owed');
    // Nor does one timed after the send.
    const ahead = new OwedStepLoad();
    expect(ahead.frame(frame(), STEP, true, 100, next())).toBeNull();
    ahead.sent(null, LOAD, STEP, 50);
    expect(ahead.frame(frame(SIXTY), STEP, true, 130, next())).toBeNull();
    expect(ahead.frame(frame({ target_weight_lb: 70 }), STEP, true, 160, next())).toBeNull();
    expect(ahead.refused('set_weight', 'ENGAGED', STEP, 170, next())).toBe('owed');
    // Nor does a reading of an unknown weight, before the send or after it.
    const unknown = new OwedStepLoad();
    expect(unknown.frame(frame({ profile_mode: undefined }), STEP, true, 0, next())).toBeNull();
    unknown.sent(null, LOAD, STEP, 10);
    expect(unknown.frame(frame({ profile_mode: undefined }), STEP, true, 20, next())).toBeNull();
    expect(unknown.frame(frame(SIXTY), STEP, true, 30, next())).toBeNull();
    expect(unknown.frame(frame({ target_weight_lb: 70 }), STEP, true, 60, next())).toBeNull();
    expect(unknown.refused('set_weight', 'ENGAGED', STEP, 70, next())).toBe('owed');
  });

  it('owes a part seen land on the motor since it was sent when the last reading is stale', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    expect(owed.frame(frame(), STEP, true, 5, next())).toBeNull();
    expect(owed.frame(frame(SIXTY), STEP, true, 10, next())).toBeNull();
    // Then the daemon went quiet, and server-app refused for not knowing its state.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 10 + OWED_LOAD_FRESH_MS + 1, next())).toBe('owed');
    expect(owed.current).toEqual({ accessory: null, load: LOAD });
  });

  it('a stale reading of the load owes it; a new reading showing it settles it, and one showing another sends it', () => {
    // The last reading showed 60 lb, then reporting stalled; the step's 60 lb is refused for not knowing the state.
    const shown = new OwedStepLoad();
    shown.sent(null, LOAD, STEP, 0);
    expect(shown.frame(frame(SIXTY), STEP, true, 0, next())).toBeNull();
    expect(shown.refused('set_weight', 'ENGAGED', STEP, 1200, next())).toBe('owed');
    // Reporting resumes and still shows 60 lb: nothing to send (unconfirmed, as these frames don't answer loads).
    expect(shown.frame(off(SIXTY), STEP, true, 1300, next())).toEqual({ unconfirmed: true });
    expect(shown.current).toBeNull();
    // The target changed during the stall: the new reading shows 45 lb, so the 60 lb goes out once the weight is off.
    const changed = new OwedStepLoad();
    changed.sent(null, LOAD, STEP, 0);
    expect(changed.frame(frame(SIXTY), STEP, true, 0, next())).toBeNull();
    expect(changed.refused('set_weight', 'ENGAGED', STEP, 1200, next())).toBe('owed');
    expect(settle(changed, 1300)).toEqual(WEIGHT_ONLY);
  });
});

describe('OwedStepLoad: a frame showing what is owed settles it, the first one included', () => {
  it('settles an owed attachment the first live frame after the refusal shows', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', null, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    // Someone set BAR before the first live frame after the refusal: nothing left to send, never a second send. An
    // attachment a frame shows is on the motor (the daemon only records it): satisfied, nothing wrong.
    expect(owed.frame(frame({ accessory: 'BAR', load_acks: true }), STEP, true, 10, next())).toEqual({
      satisfied: true,
    });
    expect(owed.current).toBeNull();
    expect(settle(owed, 20, { accessory: 'BAR' })).toBeNull();
  });

  it('settles an owed weight the first live frame shows (target, mode and modifier)', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.frame(off({ target_weight_lb: 60, load_acks: true }), STEP, true, 10, next())).toEqual({
      unconfirmed: true,
    });
    expect(settle(owed, 20, { target_weight_lb: 60 })).toBeNull();
  });

  it('a first frame showing another value still starts the baseline: a later change drops the part', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', null, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.frame(frame({ accessory: 'HANDLES' }), STEP, true, 10, next())).toBeNull();
    expect(owed.frame(frame({ accessory: 'ROPE' }), STEP, true, 20, next())).toEqual({ dropped: 'changed' });
  });
});

describe('OwedStepLoad: a delivery stays awaited until the motor shows it', () => {
  /** BAR + 60 lb owed and delivered at [SETTLE]: the delivery awaits both on the motor. */
  function delivered(): OwedStepLoad {
    const owed = owedBoth();
    expect(settle(owed, 0)).toEqual(BOTH);
    return owed;
  }
  const BOTH_ON = { accessory: 'BAR', target_weight_lb: 60 };

  it('says only an older daemon showed it, never that it loaded, once a live frame shows all of it, once', () => {
    const owed = delivered();
    expect(owed.frame(off(), STEP, true, SETTLE + 10, next())).toBeNull();
    // Only part of it shown yet.
    expect(owed.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 20, next())).toBeNull();
    // These frames don't answer loads (no load_acks): a frame may show a target whose write still fails.
    expect(owed.frame(off(BOTH_ON), STEP, true, SETTLE + 30, next())).toEqual({ unconfirmed: true });
    expect(owed.frame(off(BOTH_ON), STEP, true, SETTLE + 40, next())).toBeNull();
  });

  it("takes an error that isn't an ENGAGED refusal as the delivery's failure, within 10 s, for the step shown", () => {
    // An error naming no command (a weight outside the daemon's bounds) fails every part still awaited.
    const none = delivered();
    expect(none.deliveryFailed(null, STEP, SETTLE + 10)).toBe(true);
    expect(none.deliveryFailed(null, STEP, SETTLE + 20)).toBe(false);
    // Not loaded: no later frame says it was, and nothing is owed or sent again.
    expect(none.frame(off(BOTH_ON), STEP, true, SETTLE + 30, next())).toBeNull();
    expect(none.current).toBeNull();
    // One naming a part fails only that part; the other is still awaited.
    const part = delivered();
    expect(part.deliveryFailed('set_weight', STEP, SETTLE + 10)).toBe(true);
    expect(part.deliveryFailed('set_weight', STEP, SETTLE + 20)).toBe(false);
    // The attachment showing ends the wait, but not as loaded: the weight didn't, and the lifter was told so.
    expect(part.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 30, next())).toBeNull();
    expect(part.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 40, next())).toBeNull();
    // Another step shown, or too late: not this delivery's.
    expect(delivered().deliveryFailed(null, STEP + 1, SETTLE + 10)).toBe(false);
    expect(delivered().deliveryFailed(null, STEP, SETTLE + OWED_LOAD_REFUSAL_MATCH_MS)).toBe(true);
    expect(delivered().deliveryFailed(null, STEP, SETTLE + OWED_LOAD_REFUSAL_MATCH_MS + 1)).toBe(false);
  });

  it('ends a wait with a part someone else changed, or one that failed, as not all loaded, however it ends', () => {
    // ROPE lands instead of BAR; then another lifter becomes active while the 60 lb is still awaited.
    const lifter = delivered();
    expect(lifter.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(lifter.lifterChanged()).toBe('partial');
    // The same when a newer load for the step (a lifter switch's weight) takes the weight's place.
    const newer = delivered();
    expect(newer.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(newer.sent(null, OTHER_LOAD, STEP, SETTLE + 20)).toBe('partial');
    // Or when the lifter picks the weight themselves.
    const picked = delivered();
    expect(picked.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(picked.lifterPicked('set_weight')).toBe('partial');
    // The weight showing next ends it the same way.
    const shown = delivered();
    expect(shown.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(shown.frame(off({ accessory: 'ROPE', target_weight_lb: 60 }), STEP, true, SETTLE + 20, next())).toEqual({
      dropped: 'changed',
    });
    // The lifter picking the attachment that didn't load sets it: only a frame showed the rest, so it ends
    // unconfirmed.
    const repicked = delivered();
    expect(repicked.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    repicked.lifterPicked('set_accessory');
    expect(repicked.frame(off({ accessory: 'ROPE', target_weight_lb: 60 }), STEP, true, SETTLE + 20, next())).toEqual({
      unconfirmed: true,
    });
    // A failed part: no end of the wait says it loaded or clears the lifter's notice.
    const failed = delivered();
    expect(failed.deliveryFailed('set_accessory', STEP, SETTLE + 10)).toBe(true);
    expect(failed.lifterChanged()).toBe(false);
    const failedNewer = delivered();
    expect(failedNewer.deliveryFailed('set_accessory', STEP, SETTLE + 10)).toBe(true);
    expect(failedNewer.sent(null, OTHER_LOAD, STEP, SETTLE + 20)).toBe(false);
    // A failed attachment stands through the weight's own redelivery: that showing doesn't say all of it loaded.
    const redelivered = delivered();
    expect(redelivered.deliveryFailed('set_accessory', STEP, SETTLE + 10)).toBe(true);
    expect(redelivered.refused('set_weight', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
    expect(redelivered.frame(off(), STEP, true, SETTLE + 30, next())).toBeNull();
    expect(redelivered.frame(off(), STEP, true, SETTLE + 30 + 1000, next())).toEqual(WEIGHT_ONLY);
    expect(redelivered.frame(off({ target_weight_lb: 60 }), STEP, true, SETTLE + 1100, next())).toBeNull();
    const weightFailed = delivered();
    expect(weightFailed.deliveryFailed('set_weight', STEP, SETTLE + 10)).toBe(true);
    expect(weightFailed.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
    expect(weightFailed.frame(off(), STEP, true, SETTLE + 30, next())).toBeNull();
    expect(weightFailed.frame(off(), STEP, true, SETTLE + 30 + 1000, next())).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: false,
      requests: NO_REQUESTS,
    });
    expect(weightFailed.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 1100, next())).toBeNull();
    // A part someone else changed stays changed when a later frame shows it set back to what was sent.
    const changedBack = delivered();
    expect(changedBack.frame(off({ target_weight_lb: 50 }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(changedBack.frame(off(BOTH_ON), STEP, true, SETTLE + 20, next())).toEqual({ dropped: 'changed' });
    const failedPicked = delivered();
    expect(failedPicked.deliveryFailed('set_weight', STEP, SETTLE + 10)).toBe(true);
    expect(failedPicked.lifterPicked('set_accessory')).toBe(false);
  });

  it('fails nothing once the motor showed it, after an ENGAGED refusal of it, or for a plain step load', () => {
    const shown = delivered();
    expect(shown.frame(off(BOTH_ON), STEP, true, SETTLE + 10, next())).toEqual({ unconfirmed: true });
    expect(shown.deliveryFailed(null, STEP, SETTLE + 20)).toBe(false);
    // Refused because the weight came on again: owed again with the backoff, not failed.
    const refused = delivered();
    expect(refused.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 10, next())).toBe('owed');
    expect(refused.refused('set_weight', 'ENGAGED', STEP, SETTLE + 10, next())).toBe('owed');
    expect(refused.deliveryFailed(null, STEP, SETTLE + 20)).toBe(false);
    expect(refused.current).toEqual({ accessory: 'BAR', load: LOAD });
    const plain = new OwedStepLoad();
    plain.sent('BAR', LOAD, STEP, 0);
    expect(plain.deliveryFailed(null, STEP, 10)).toBe(false);
  });

  it('a delivery shown landing is applied to a late refusal: the motor held something else when it went out', () => {
    const owed = delivered();
    // The delivery went out while the motor showed HANDLES at 45 lb; BAR lands, then someone sets ROPE.
    expect(owed.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(owed.frame(frame({ accessory: 'ROPE' }), STEP, true, SETTLE + 20, next())).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 30, next())).toBe('applied');
  });

  it("ends the wait when someone else's value lands for a part first: not all of it loaded", () => {
    const owed = delivered();
    // Frames in flight still show what the motor held when it went out (HANDLES, 45 lb): still awaited.
    expect(owed.frame(off(), STEP, true, SETTLE + 10, next())).toBeNull();
    // Another client's ROPE lands before BAR shows; then the 60 lb shows.
    expect(owed.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE + 20, next())).toBeNull();
    expect(owed.frame(off({ accessory: 'ROPE', target_weight_lb: 60 }), STEP, true, SETTLE + 30, next())).toEqual({
      dropped: 'changed',
    });
    expect(owed.deliveryFailed(null, STEP, SETTLE + 40)).toBe(false);
    // Someone else's weight lands instead of the 60 lb: the same.
    const weight = delivered();
    expect(weight.frame(off({ accessory: 'BAR', target_weight_lb: 70 }), STEP, true, SETTLE + 10, next())).toEqual({
      dropped: 'changed',
    });
  });

  it('a late refusal of a part the delivery only kept leaves its backoff alone', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.sent('BAR', null, STEP, 100)).toBe(false);
    expect(settle(owed, 200)).toEqual(WEIGHT_ONLY);
    // BAR's refusal (the earlier send's) comes late, and the delivered 60 lb loads: BAR is owed with no backoff,
    // so it goes out after the plain settle time, not a refused delivery's 1 s.
    const at = 200 + SETTLE + 100;
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, at, next())).toBe('owed');
    expect(owed.frame(off({ target_weight_lb: 60 }), STEP, true, at + 10, next())).toBeNull();
    expect(owed.frame(off({ target_weight_lb: 60 }), STEP, true, at + 10 + SETTLE, next())).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: false,
      requests: NO_REQUESTS,
    });
  });

  it('a link loss or a finish while it is awaited says something was pending', () => {
    expect(delivered().clear()).toBe(true);
    const shown = delivered();
    expect(shown.frame(off(BOTH_ON), STEP, true, SETTLE + 10, next())).toEqual({ unconfirmed: true });
    expect(shown.clear()).toBe(false);
  });

  it("the lifter's own pick, another lifter or a newer load ends the wait: its notice goes", () => {
    const picked = delivered();
    expect(picked.lifterPicked('set_accessory')).toBe(false);
    expect(picked.lifterPicked('set_weight')).toBe('clean');
    expect(picked.deliveryFailed(null, STEP, SETTLE + 10)).toBe(false);
    const weightOnly = new OwedStepLoad();
    weightOnly.sent(null, LOAD, STEP, 0);
    expect(weightOnly.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(settle(weightOnly, 0)).toEqual(WEIGHT_ONLY);
    expect(weightOnly.lifterChanged()).toBe('clean');
    const replaced = delivered();
    expect(replaced.sent(null, OTHER_LOAD, STEP, SETTLE + 10)).toBe(false);
    expect(replaced.sent('ROPE', null, STEP, SETTLE + 20)).toBe('clean');
  });

  it("ends the wait unconfirmed when only an older daemon's frame showed the weight, however it ends", () => {
    // The weight shows on the motor (no load_acks: not confirmed), then the lifter sets the attachment themselves.
    const picked = delivered();
    expect(picked.frame(off({ target_weight_lb: 60 }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(picked.lifterPicked('set_accessory')).toBe('unconfirmed');
    // A newer load replacing the attachment, the same way.
    const replaced = delivered();
    expect(replaced.frame(off({ target_weight_lb: 60 }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(replaced.sent('ROPE', null, STEP, SETTLE + 20)).toBe('unconfirmed');
    // An attachment a frame shows is on the motor (the daemon only records it): the weight picked, another lifter,
    // or a newer load replacing the weight then ends it clean.
    const pickedWeight = delivered();
    expect(pickedWeight.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(pickedWeight.lifterPicked('set_weight')).toBe('clean');
    const switched = delivered();
    expect(switched.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(switched.lifterChanged()).toBe('clean');
    const replacedWeight = delivered();
    expect(replacedWeight.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(replacedWeight.sent(null, OTHER_LOAD, STEP, SETTLE + 20)).toBe('clean');
    // Someone else's value landing for the other part still says not all of it loaded.
    const changed = delivered();
    expect(changed.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(changed.frame(off({ accessory: 'BAR', target_weight_lb: 45 }), STEP, true, SETTLE + 20, next())).toBeNull();
    expect(changed.frame(off({ accessory: 'BAR', target_weight_lb: 50 }), STEP, true, SETTLE + 30, next())).toEqual({
      dropped: 'changed',
    });
  });

  it('a part only a frame showed, or someone else changed, stands when the rest is owed again and then set', () => {
    // BAR shows (set: an attachment a frame shows is on the motor), then the weight is refused again and owed.
    const reowed = (): OwedStepLoad => {
      const owed = delivered();
      expect(owed.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 10, next())).toBeNull();
      expect(owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
      return owed;
    };
    expect(reowed().lifterPicked('set_weight')).toBe('clean');
    expect(reowed().sent(null, OTHER_LOAD, STEP, SETTLE + 30)).toBe('clean');
    // The weight then shown set by someone else is only a frame's: unconfirmed.
    const shownSet = reowed();
    expect(shownSet.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 30, next())).toBeNull();
    expect(shownSet.frame(off(BOTH_ON), STEP, true, SETTLE + 40, next())).toEqual({ unconfirmed: true });
    // The attachment refused again and owed, then a frame shows BAR while the weight is awaited: nothing said yet, and
    // a pick of the weight then ends it clean (an attachment a frame shows is on the motor).
    const shownOwed = delivered();
    expect(shownOwed.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 10, next())).toBe('owed');
    expect(shownOwed.frame(off({ accessory: 'BAR' }), STEP, true, SETTLE + 20, next())).toBeNull();
    expect(shownOwed.current).toBeNull();
    expect(shownOwed.lifterPicked('set_weight')).toBe('clean');
    // The same for the weight, with the attachment awaited and then picked by the lifter.
    const weightShown = delivered();
    expect(weightShown.refused('set_weight', 'ENGAGED', STEP, SETTLE + 10, next())).toBe('owed');
    expect(weightShown.frame(off({ target_weight_lb: 60 }), STEP, true, SETTLE + 20, next())).toBeNull();
    expect(weightShown.lifterPicked('set_accessory')).toBe('unconfirmed');
    // A weight someone else changed, owed again and then shown set: still not all of it loaded.
    const changedShown = delivered();
    expect(changedShown.frame(off({ accessory: 'BAR', target_weight_lb: 50 }), STEP, true, SETTLE + 10, next())).toEqual({
      dropped: 'changed',
    });
    expect(changedShown.refused('set_weight', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
    expect(changedShown.frame(off(BOTH_ON), STEP, true, SETTLE + 30, next())).toEqual({ dropped: 'changed' });
    // Someone else's attachment landed instead: not all of it loaded, however the owed weight is then set.
    const changed = delivered();
    expect(changed.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(changed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
    expect(changed.lifterPicked('set_weight')).toBe('partial');
    // A failed attachment says so too (the lifter was told, then the weight's refusal said it is owed again).
    const failed = delivered();
    expect(failed.deliveryFailed('set_accessory', STEP, SETTLE + 10)).toBe(true);
    expect(failed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
    expect(failed.lifterPicked('set_weight')).toBe('partial');
    // A newer load in place of a weight someone else changed: that weight is the newer load's now, and the attachment
    // a frame showed is set (the daemon only records it): clean.
    const replaced = delivered();
    expect(replaced.frame(off({ target_weight_lb: 50 }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(replaced.refused('set_weight', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
    expect(replaced.frame(frame({ accessory: 'BAR', target_weight_lb: 50 }), STEP, true, SETTLE + 30, next())).toBeNull();
    expect(replaced.sent(null, OTHER_LOAD, STEP, SETTLE + 40)).toBe('clean');
    // The same with the roles swapped: a weight only a frame showed, and a newer attachment in place of the one owed.
    const replacedAttachment = delivered();
    expect(replacedAttachment.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(replacedAttachment.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
    expect(
      replacedAttachment.frame(frame({ accessory: 'ROPE', target_weight_lb: 60 }), STEP, true, SETTLE + 30, next())
    ).toBeNull();
    expect(replacedAttachment.sent('HANDLES', null, STEP, SETTLE + 40)).toBe('unconfirmed');
  });

  it("a delivery of the attachment alone keeps the unanswered weight send: the weight's refusal is still owed", () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', null, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    // A lifter switch's weight for the same step goes out while BAR is owed, and isn't answered yet.
    expect(owed.sent(null, LOAD, STEP, 100)).toBe(false);
    expect(settle(owed, 200)).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: false,
      requests: NO_REQUESTS,
    });
    // Its refusal comes after the delivery: it still answers that weight send.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 300, next())).toBe('owed');
    expect(owed.current).toEqual({ accessory: null, load: LOAD });
  });

  it('a delivery of the weight alone keeps the unanswered attachment send the same way', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.sent('BAR', null, STEP, 100)).toBe(false);
    expect(settle(owed, 200)).toEqual(WEIGHT_ONLY);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 300, next())).toBe('owed');
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
  });
});

describe("OwedStepLoad: with a daemon that answers loads, a delivery loads only on its load_applied", () => {
  /** A weight-off frame from a daemon that answers a flagged load with load_applied (load_acks). */
  const ackOff = (overrides: Partial<OwedLoadFrame> = {}) => off({ load_acks: true, ...overrides });
  const BOTH_ON = { accessory: 'BAR', target_weight_lb: 60 };

  /** Owed BAR + 60 lb, delivered on frames from such a daemon; returns it and its request ids. */
  function deliveredWithAcks(): { owed: OwedStepLoad; requests: { accessory: string | null; load: string | null } } {
    const owed = owedBoth();
    expect(owed.frame(ackOff(), STEP, true, 0, next())).toBeNull();
    const result = owed.frame(ackOff(), STEP, true, SETTLE, next());
    expect(result).toMatchObject({ deliver: { accessory: 'BAR', load: LOAD }, partial: false });
    const requests = (result as { requests: { accessory: string | null; load: string | null } }).requests;
    expect(typeof requests.accessory).toBe('string');
    expect(typeof requests.load).toBe('string');
    expect(requests.accessory).not.toBe(requests.load);
    return { owed, requests };
  }

  it('names a request for each part, sent with its flagged message', () => {
    const { requests } = deliveredWithAcks();
    const messages = flaggedStepLoadMessages({ accessory: 'BAR', load: LOAD }, requests);
    expect(messages.map((m) => m.request)).toEqual([requests.accessory, requests.load]);
    expect(messages.every((m) => m.require_disengaged === true)).toBe(true);
    // No requests: messages as before.
    expect(flaggedStepLoadMessages({ accessory: 'BAR', load: LOAD }).some((m) => 'request' in m)).toBe(false);
    // Fresh ids for the next delivery.
    expect(deliveredWithAcks().requests.load).not.toBe(requests.load);
  });

  it("doesn't take a frame showing it for loaded: only each part's load_applied", () => {
    const { owed, requests } = deliveredWithAcks();
    // The daemon shows the target while its write is in flight: not loaded yet.
    expect(owed.frame(ackOff(BOTH_ON), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(owed.frame(ackOff(BOTH_ON), STEP, true, SETTLE + 20, next())).toBeNull();
    expect(owed.applied('set_accessory', requests.accessory)).toBeNull();
    expect(owed.applied('set_weight', requests.load)).toEqual({ delivered: true });
    // Answered once.
    expect(owed.applied('set_weight', requests.load)).toBeNull();
  });

  it('never owes a part again once its own load_applied answered it, even when a refusal comes during a stall', () => {
    const { owed, requests } = deliveredWithAcks();
    expect(owed.frame(ackOff(BOTH_ON), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(owed.applied('set_accessory', requests.accessory)).toBeNull();
    expect(owed.applied('set_weight', requests.load)).toEqual({ delivered: true });
    // Frames stall (the last is over 0.5 s old), and someone else's ENGAGED refusal comes unmarked: not this load's.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 1000, next())).toBe('applied');
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 1000, next())).toBe('applied');
    expect(owed.current).toBeNull();
    // Retired from matching: a further refusal names nothing of this client's, as for any part already answered.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 1100, next())).toBe(false);
    // Another lifter's 50 lb on ROPE lands: never replaced by this load.
    const theirs = { accessory: 'ROPE', target_weight_lb: 50 };
    expect(owed.frame(ackOff(theirs), STEP, true, SETTLE + 2000, next())).toBeNull();
    expect(owed.frame(ackOff(theirs), STEP, true, SETTLE + 2000 + SETTLE, next())).toBeNull();
    expect(owed.frame(ackOff(theirs), STEP, true, SETTLE + 3000, next())).toBeNull();
  });

  it('still owes a delivery its load_applied never answered when it is refused during a stall', () => {
    const { owed, requests } = deliveredWithAcks();
    expect(owed.applied('set_accessory', requests.accessory)).toBeNull();
    // The weight is unanswered: a refusal during a stall is its answer, and it is owed again.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 1000, next())).toBe('owed');
    expect(owed.current).toEqual({ accessory: null, load: LOAD });
  });

  it("still ends a part someone else changed as not loaded, as with an older daemon's frames", () => {
    const { owed, requests } = deliveredWithAcks();
    expect(owed.frame(ackOff({ accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    // Its own answer coming later doesn't undo that.
    expect(owed.applied('set_accessory', requests.accessory)).toBeNull();
    expect(owed.applied('set_weight', requests.load)).toEqual({ dropped: 'changed' });
  });

  it('a write that failed after a frame showed its target is still not loaded', () => {
    // An error naming no command (refused before the write): the delivery's failure, as nothing showed it loaded.
    const refused = deliveredWithAcks().owed;
    expect(refused.frame(ackOff(BOTH_ON), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(refused.deliveryFailed(null, STEP, SETTLE + 20)).toBe(true);
    // A short write ends the daemon link: something was still awaited, so the lifter is told (owedLoadDropped).
    const shortWrite = deliveredWithAcks().owed;
    expect(shortWrite.frame(ackOff(BOTH_ON), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(shortWrite.clear()).toBe(true);
    // A refusal of it under load (the weight came on before the daemon took it) is still this delivery's: owed
    // again. (The daemon refuses before it sets any target, so a fresh frame showing it would be the motor's own.)
    const engaged = deliveredWithAcks().owed;
    expect(engaged.frame(frame({ load_acks: true }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(engaged.refused('set_weight', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('owed');
  });

  /** 60 lb owed and delivered with acks while the motor holds 45 (and BAR, if [accessory]); returns its request. */
  function deliveredOver45(owed: OwedStepLoad, accessory = false): string {
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
    owed.sent(accessory ? 'BAR' : null, LOAD, STEP, 0);
    if (accessory) expect(owed.refused('set_accessory', 'ENGAGED', STEP, 10, next())).toBe('owed');
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 10, next())).toBe('owed');
    const held = { target_weight_lb: 45, accessory: 'HANDLES', load_acks: true };
    expect(owed.frame(off(held), STEP, true, 20, next())).toBeNull();
    const delivered = owed.frame(off(held), STEP, true, 20 + SETTLE, next());
    expect(delivered).toMatchObject({ deliver: { accessory: accessory ? 'BAR' : null, load: LOAD } });
    const request = (delivered as { requests: { load: string | null } }).requests.load;
    expect(typeof request).toBe('string');
    return request as string;
  }

  it('a refusal of it while a fresh frame shows the value ends the wait unconfirmed, at once, never as loaded', () => {
    // Another client writes 60 while the weight is on: the daemon shows that target (its write may still be in
    // flight), then refuses this delivery ENGAGED. Nothing is left to send, but this request's own write never ran, so
    // only that frame says 60 is on the motor: unconfirmed, said with the refusal, not left to a later frame.
    const owed = new OwedStepLoad();
    const request = deliveredOver45(owed);
    expect(owed.takeRefusalEnd()).toBeNull();
    const provisional = frame({ target_weight_lb: 60, accessory: 'HANDLES', weight_enabled: true, load_acks: true });
    expect(owed.frame(provisional, STEP, true, SETTLE + 30, next())).toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 40, next())).toBe('applied');
    expect(owed.takeRefusalEnd()).toEqual({ unconfirmed: true });
    // Read once. The other write then fails and the daemon puts 45 back: nothing ends again, so nothing clears the
    // notice, and a load_applied naming the refused request changes nothing either.
    expect(owed.takeRefusalEnd()).toBeNull();
    const failedBack = frame({ target_weight_lb: 45, accessory: 'HANDLES', weight_enabled: true, load_acks: true });
    expect(owed.frame(failedBack, STEP, true, SETTLE + 50, next())).toBeNull();
    expect(owed.frame(provisional, STEP, true, SETTLE + 60, next())).toBeNull();
    expect(owed.applied('set_weight', request)).toBeNull();
    expect(owed.current).toBeNull();
    // Nothing is awaited any more: a link loss now tells the lifter nothing new.
    expect(owed.clear()).toBe(false);
    // Whether the next link's daemon answers loads isn't known until its first live frame says so: nothing is owed
    // meanwhile (the hook checks answersLoads before it owes anything).
    expect(owed.answersLoads).toBe(false);
    expect(owed.frame(off({ load_acks: true }), STEP, true, SETTLE + 70, next())).toBeNull();
    expect(owed.answersLoads).toBe(true);
  });

  it("doesn't say how the wait ended while another part is owed, or on any other refusal", () => {
    const owed = new OwedStepLoad();
    deliveredOver45(owed, true);
    // The attachment is refused again (owed); the weight's refusal, with 60 shown, answers it 'applied'.
    const shown = frame({ target_weight_lb: 60, accessory: 'HANDLES', weight_enabled: true, load_acks: true });
    expect(owed.frame(shown, STEP, true, SETTLE + 30, next())).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 35, next())).toBe('owed');
    expect(owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 40, next())).toBe('applied');
    expect(owed.takeRefusalEnd()).toBeNull();
    // With the attachment still waiting for its own load_applied, the weight's 'applied' ends nothing yet; that
    // answer does, unconfirmed: the weight was only shown by a frame, its own write refused.
    const awaited = new OwedStepLoad();
    expect(awaited.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe(false);
    awaited.sent('BAR', LOAD, STEP, 0);
    expect(awaited.refused('set_accessory', 'ENGAGED', STEP, 10, next())).toBe('owed');
    expect(awaited.refused('set_weight', 'ENGAGED', STEP, 10, next())).toBe('owed');
    const held = { target_weight_lb: 45, accessory: 'HANDLES', load_acks: true };
    expect(awaited.frame(off(held), STEP, true, 20, next())).toBeNull();
    const both = awaited.frame(off(held), STEP, true, 20 + SETTLE, next());
    const requests = (both as { requests: { accessory: string | null } }).requests;
    expect(awaited.frame(shown, STEP, true, SETTLE + 30, next())).toBeNull();
    expect(awaited.refused('set_weight', 'ENGAGED', STEP, SETTLE + 40, next())).toBe('applied');
    expect(awaited.takeRefusalEnd()).toBeNull();
    expect(awaited.applied('set_accessory', requests.accessory)).toEqual({ unconfirmed: true });
    // A later refusal clears what an earlier one left unread.
    const other = new OwedStepLoad();
    deliveredOver45(other);
    expect(other.frame(shown, STEP, true, SETTLE + 30, next())).toBeNull();
    expect(other.refused('set_weight', 'ENGAGED', STEP, SETTLE + 40, next())).toBe('applied');
    expect(other.refused('set_weight', 'LOCKED', STEP, SETTLE + 45, next())).toBe(false);
    expect(other.takeRefusalEnd()).toBeNull();
  });

  it("takes only its own part's answer, and a refusal after it as someone else's", () => {
    const { owed, requests } = deliveredWithAcks();
    expect(owed.applied('set_weight', requests.accessory)).toBeNull();
    expect(owed.applied('set_accessory', 'someone-else')).toBeNull();
    expect(owed.applied('set_weight', null)).toBeNull();
    expect(owed.applied('enable_weight', requests.load)).toBeNull();
    expect(owed.applied('set_accessory', requests.accessory)).toBeNull();
    // Loaded: a refusal of the attachment coming now isn't this delivery's, even after someone else set another.
    expect(owed.frame(ackOff({ ...BOTH_ON, accessory: 'ROPE' }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('applied');
  });

  it('keeps a part a newer load for the step leaves out, with its request', () => {
    const { owed, requests } = deliveredWithAcks();
    expect(owed.applied('set_weight', requests.load)).toBeNull();
    // A lifter switch's weight replaces the 60 lb; the attachment is still awaited, and answered as before.
    expect(owed.sent(null, OTHER_LOAD, STEP, SETTLE + 10)).toBe(false);
    expect(owed.applied('set_accessory', requests.accessory)).toEqual({ delivered: true });
  });

  it('a frame showing all that is owed set by someone else settles it unconfirmed, whatever the daemon', () => {
    // A load_applied answers only its own sender: someone else's value is only ever shown by frames.
    const acked = owedBoth();
    expect(acked.frame(ackOff({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, 10, next())).toEqual({
      unconfirmed: true,
    });
    const older = owedBoth();
    expect(older.frame(off({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, 10, next())).toEqual({
      unconfirmed: true,
    });
  });

  it('leaves the end to a part still awaited when what is owed again is set, then says it with its answer', () => {
    // The weight is refused again (owed) while the attachment still waits for its load_applied.
    const picked = deliveredWithAcks();
    expect(picked.owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 10, next())).toBe('owed');
    expect(picked.owed.lifterPicked('set_weight')).toBe(false);
    expect(picked.owed.applied('set_accessory', picked.requests.accessory)).toEqual({ delivered: true });
    // Someone sets the owed weight: nothing owed, but nothing said until the attachment's answer, which then ends it
    // unconfirmed (the weight only a frame showed, someone else's).
    const shown = deliveredWithAcks();
    expect(shown.owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 10, next())).toBe('owed');
    expect(shown.owed.frame(ackOff(), STEP, true, SETTLE + 20, next())).toBeNull();
    // Shown once the weight has been off long enough to send it: nothing is sent either.
    expect(shown.owed.frame(ackOff({ target_weight_lb: 60 }), STEP, true, SETTLE + 1020, next())).toBeNull();
    expect(shown.owed.current).toBeNull();
    expect(shown.owed.applied('set_accessory', shown.requests.accessory)).toEqual({ unconfirmed: true });
    // Its failure instead is still the lifter's to hear (the notice wasn't cleared).
    const failed = deliveredWithAcks();
    expect(failed.owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 10, next())).toBe('owed');
    expect(failed.owed.lifterPicked('set_weight')).toBe(false);
    expect(failed.owed.deliveryFailed('set_accessory', STEP, SETTLE + 20)).toBe(true);
  });

  it('with an older daemon (no load_acks), names no request and a frame showing it ends the wait unconfirmed', () => {
    const owed = owedBoth();
    expect(owed.frame(off(), STEP, true, 0, next())).toBeNull();
    expect(owed.frame(off(), STEP, true, SETTLE, next())).toEqual({ ...BOTH, requests: NO_REQUESTS });
    expect(owed.applied('set_weight', 'owed-x-1')).toBeNull();
    // Fail-closed: the frame may show a target whose write is still in flight (and can fail), so it never says loaded.
    expect(owed.frame(off(BOTH_ON), STEP, true, SETTLE + 10, next())).toEqual({ unconfirmed: true });
    // Taken from the frame the delivery went out on: one from a daemon that stopped answering names none.
    const switched = owedBoth();
    expect(switched.frame(ackOff(), STEP, true, 0, next())).toBeNull();
    expect(switched.frame(off(), STEP, true, SETTLE, next())).toEqual({ ...BOTH, requests: NO_REQUESTS });
  });
});

describe("OwedStepLoad with S1's attachment declaration", () => {
  it('keeps the declaration through the delivery, whatever frames show, until the workout ends', () => {
    const owed = new OwedStepLoad();
    const declaration = new AccessoryDeclaration();
    // The step's BAR goes out flagged while the motor has HANDLES and the weight is on: refused, declared and owed.
    expect(declaration.stepAttachmentSent('BAR')).toBeNull();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(declaration.stepAttachmentRefused()).toEqual(expectAccessoryMessage('BAR'));
    expect(owed.frame(frame(), STEP, true, 0, next())).toBeNull();
    // Weight off: the owed BAR goes out through the same sender, which keeps the declaration on BAR (nothing new to
    // send). No frame clears it, even one showing BAR on: the daemon holds nothing once BAR is its own attachment.
    expect(settle(owed, 1)).toEqual({
      deliver: { accessory: 'BAR', load: null },
      partial: false,
      requests: NO_REQUESTS,
    });
    expect(declaration.stepAttachmentSent('BAR')).toBeNull();
    // An attachment a frame shows is on the motor: loaded, even from a daemon that doesn't answer loads.
    expect(owed.frame(off({ accessory: 'BAR' }), STEP, true, 1000, next())).toEqual({ delivered: true });
    expect(declaration.current).toBe('BAR');
    // The clear carries its own request id (#242), which a NOT_OWNER refusal of it echoes.
    expect(declaration.workoutEnded()).toEqual({ ...expectAccessoryMessage(null), request: expect.any(String) });
    expect(declaration.current).toBeNull();
  });
});

describe('flaggedStepLoadMessages: what a step load or a delivery sends', () => {
  it('sends only the attachment and the weight, both flagged require_disengaged, attachment first', () => {
    const sent = flaggedStepLoadMessages({ accessory: 'BAR', load: LOAD });
    expect(sent.map((m) => m.type)).toEqual(['set_accessory', 'set_weight']);
    for (const message of sent) expect(message.require_disengaged).toBe(true);
    expect(sent[0]).toEqual({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true });
    expect(sent[1]).toMatchObject({ type: 'set_weight', weight_lb: 60, profile: 'standard' });
  });

  it('names the lifter a weight is for, on the weight only, also when an owed one is delivered', () => {
    const forA: WeightLoad = { ...LOAD, forUserId: 'lifter-a', forSessionId: 'workout-1' };
    const sent = flaggedStepLoadMessages({ accessory: 'BAR', load: forA });
    expect(sent[0]).toEqual({ type: 'set_accessory', accessory: 'BAR', require_disengaged: true });
    expect(sent[1]).toMatchObject({
      type: 'set_weight',
      weight_lb: 60,
      require_disengaged: true,
      forUserId: 'lifter-a',
      forSessionId: 'workout-1',
    });
    expect(flaggedStepLoadMessages({ accessory: null, load: LOAD })[0]).not.toHaveProperty('forUserId');
    expect(flaggedStepLoadMessages({ accessory: null, load: LOAD })[0]).not.toHaveProperty('forSessionId');
    // Free Lift: no workout, named as such.
    expect(flaggedStepLoadMessages({ accessory: null, load: { ...forA, forSessionId: null } })[0]).toMatchObject({
      forSessionId: null,
    });
    // Owed while the weight was on, then delivered: still named for its lifter and workout, so server-app can refuse
    // it if either isn't the current one there when it arrives.
    const owed = new OwedStepLoad();
    owed.sent(null, forA, STEP, 0);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0, next())).toBe('owed');
    expect(owed.frame(off(), STEP, true, 0, next())).toBeNull();
    const delivery = owed.frame(off(), STEP, true, SETTLE, next());
    expect(delivery && 'deliver' in delivery ? flaggedStepLoadMessages(delivery.deliver)[0] : null).toMatchObject({
      type: 'set_weight',
      forUserId: 'lifter-a',
      forSessionId: 'workout-1',
    });
  });

  it('sends nothing for a part not owed, and never an enable, toggle or disable', () => {
    expect(flaggedStepLoadMessages({ accessory: null, load: null })).toEqual([]);
    expect(flaggedStepLoadMessages({ accessory: null, load: LOAD }).map((m) => m.type)).toEqual(['set_weight']);
    expect(flaggedStepLoadMessages({ accessory: 'ROPE', load: null }).map((m) => m.type)).toEqual(['set_accessory']);
    const all = JSON.stringify(flaggedStepLoadMessages({ accessory: 'BAR', load: LOAD }));
    expect(all).not.toMatch(/enable_weight|toggle_weight|disable_weight/);
  });

  it('is what a delivery of an owed load sends', () => {
    const result = settle(owedBoth(), 1);
    expect(result && 'deliver' in result ? flaggedStepLoadMessages(result.deliver).map((m) => m.type) : null).toEqual([
      'set_accessory',
      'set_weight',
    ]);
  });
});

describe('sessionChangeDropsOwedLoad: another client finishing or replacing the workout', () => {
  const none = { started: [] as string[], finished: [] as string[] };
  it('drops when another client finished the workout shown or started another in its place', () => {
    expect(sessionChangeDropsOwedLoad('a', 'b', none)).toBe(true);
    expect(sessionChangeDropsOwedLoad('a', null, none)).toBe(true);
    // A workout this client started, finished on another client (the kiosk's Finish).
    expect(sessionChangeDropsOwedLoad('a', null, { ...none, started: ['a'] })).toBe(true);
    // This client finished 'a' itself, but another client's next session isn't its own.
    expect(sessionChangeDropsOwedLoad('a', 'b', { ...none, finished: ['a'] })).toBe(true);
    // Another client's change while this client's own Start is out (its reply, with its own id, not back yet).
    expect(sessionChangeDropsOwedLoad('a', 'c', { ...none, started: ['b'] })).toBe(true);
  });

  it('not on no change, a session appearing where none was, or a change this client made', () => {
    expect(sessionChangeDropsOwedLoad('a', 'a', none)).toBe(false);
    expect(sessionChangeDropsOwedLoad(null, null, none)).toBe(false);
    // A Free Lift set's session on another client: the same workout going on (isWorkoutEnded).
    expect(sessionChangeDropsOwedLoad(null, 'b', none)).toBe(false);
    // Its own Start's session, or its own Finish.
    expect(sessionChangeDropsOwedLoad('a', 'b', { ...none, started: ['b'] })).toBe(false);
    expect(sessionChangeDropsOwedLoad('a', null, { ...none, finished: ['a'] })).toBe(false);
  });

  it('keeps the newest of its own sessions, once each, per list', () => {
    const own = { started: [] as readonly string[], finished: [] as readonly string[] };
    for (let i = 0; i < 20; i += 1) noteOwnSession(own, 'started', `s${i}`);
    noteOwnSession(own, 'started', 's10');
    expect(own.started).toHaveLength(16);
    expect(own.started[own.started.length - 1]).toBe('s10');
    expect(own.started).not.toContain('s3');
    expect(own.started).toContain('s4');
    expect(own.started.filter((id) => id === 's10')).toHaveLength(1);
    expect(own.finished).toEqual([]);
    noteOwnSession(own, 'finished', 's10');
    expect(own.finished).toEqual(['s10']);
  });
});

describe('OwedLoadSession: a session change is checked once, whichever message brings it first', () => {
  const none = { started: [] as string[], finished: [] as string[] };
  /** A client on 'a' (from its first bootstrap). */
  function onA(): OwedLoadSession {
    const session = new OwedLoadSession();
    expect(session.seen('a', none)).toBe(false);
    return session;
  }

  it("drops on another client's change brought by a bootstrap reply, then by its session_state", () => {
    const session = onA();
    expect(session.seen('b', none)).toBe(true);
    expect(session.seen('b', none)).toBe(false);
  });

  it("drops on another client's change brought by its session_state, then by a bootstrap reply", () => {
    const session = onA();
    expect(session.seen('b', none)).toBe(true);
    expect(session.seen('b', none)).toBe(false);
    // And a finish after it, either way.
    expect(session.seen(null, none)).toBe(true);
    expect(session.seen(null, none)).toBe(false);
  });

  it("doesn't drop on this client's own Start or Finish, whichever brings it", () => {
    const session = onA();
    expect(session.seen('b', { ...none, started: ['b'] })).toBe(false);
    expect(session.seen(null, { started: ['b'], finished: ['b'] })).toBe(false);
  });
});

describe("isCommandDaemonReading: only the command daemon's own readings count", () => {
  const LINK = 'link-1';
  it("takes the daemon's relayed frame and its daemon_decision, on the link this client knows", () => {
    expect(isCommandDaemonReading({ type: 'telemetry', source: 'daemon', daemonLinkId: LINK }, LINK)).toBe(true);
    expect(isCommandDaemonReading({ type: 'daemon_decision', daemonLinkId: LINK }, LINK)).toBe(true);
  });

  it("not a kiosk's frame, an untagged one, one from another link, or any while no link is known", () => {
    expect(isCommandDaemonReading({ type: 'telemetry', source: 'kiosk', daemonLinkId: LINK }, LINK)).toBe(false);
    expect(isCommandDaemonReading({ type: 'telemetry', daemonLinkId: LINK }, LINK)).toBe(false);
    expect(isCommandDaemonReading({ type: 'telemetry', source: 'daemon' }, LINK)).toBe(false);
    expect(isCommandDaemonReading({ type: 'telemetry', source: 'daemon', daemonLinkId: 'old' }, LINK)).toBe(false);
    expect(isCommandDaemonReading({ type: 'daemon_decision', daemonLinkId: 'old' }, LINK)).toBe(false);
    expect(isCommandDaemonReading({ type: 'daemon_decision', daemonLinkId: null }, null)).toBe(false);
    expect(isCommandDaemonReading({ type: 'error', source: 'daemon', daemonLinkId: LINK }, LINK)).toBe(false);
  });

  /** Routes [message] as the hook does: to the owed load only when it is the command daemon's reading. */
  function route(owed: OwedStepLoad, message: OwedLoadFrame & Record<string, unknown>, atMs: number) {
    return isCommandDaemonReading(message, LINK) ? owed.frame(message, STEP, true, atMs, next()) : null;
  }
  const decision = (overrides: Partial<OwedLoadFrame> = {}) => ({
    type: 'daemon_decision',
    daemonLinkId: LINK,
    ...off(overrides),
  });
  const kiosk = (overrides: Partial<OwedLoadFrame> = {}) => ({ type: 'telemetry', source: 'kiosk', ...off(overrides) });

  it("with a paired kiosk streaming, delivers on the daemon's readings, whatever the kiosk's frames show", () => {
    const owed = owedBoth();
    // The kiosk's frames read the weight on and another attachment: they neither hold it back nor drop a part.
    expect(route(owed, kiosk({ weight_enabled: true, accessory: 'ROPE' }), 0)).toBeNull();
    expect(route(owed, decision(), 100)).toBeNull();
    expect(route(owed, kiosk({ weight_enabled: true, accessory: 'ROPE' }), 200)).toBeNull();
    expect(route(owed, decision(), 350)).toBeNull();
    expect(route(owed, kiosk({ accessory: 'ROPE', target_weight_lb: 60 }), 500)).toBeNull();
    expect(route(owed, decision(), 600)).toEqual(BOTH);
  });

  it("never delivers, settles, finds it set or drops it on a kiosk's frames alone, or a stale link's", () => {
    const owed = owedBoth();
    for (let t = 0; t <= 5000; t += 500) expect(route(owed, kiosk(), t)).toBeNull();
    expect(route(owed, kiosk({ accessory: 'BAR', target_weight_lb: 60 }), 5100)).toBeNull();
    expect(route(owed, kiosk({ link_lost: true }), 5200)).toBeNull();
    for (let t = 5300; t <= 8000; t += 250) {
      expect(route(owed, { ...decision(), daemonLinkId: 'old' }, t)).toBeNull();
    }
    expect(owed.current).toEqual({ accessory: 'BAR', load: LOAD });
    // Still owed, it goes out on the daemon's own readings.
    expect(route(owed, decision(), 9000)).toBeNull();
    expect(route(owed, decision(), 9000 + SETTLE)).toEqual(BOTH);
  });

  it("takes a part as shown on the motor from the daemon's readings only", () => {
    // A kiosk frame showing the load on the motor doesn't make a refusal of it someone else's.
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    route(owed, kiosk({ accessory: 'BAR', target_weight_lb: 60 }), 10);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 20, next())).toBe('owed');
    const seen = new OwedStepLoad();
    seen.sent('BAR', LOAD, STEP, 0);
    route(seen, decision({ accessory: 'BAR', target_weight_lb: 60 }), 10);
    expect(seen.refused('set_weight', 'ENGAGED', STEP, 20, next())).toBe('unconfirmed');
  });
});

describe('OwedStepLoad: only its own load_applied confirms a load', () => {
  const acked = (overrides: Partial<OwedLoadFrame> = {}) => frame({ load_acks: true, ...overrides });
  const ackedOff = (overrides: Partial<OwedLoadFrame> = {}) => off({ load_acks: true, ...overrides });

  it('a step load refused while a frame shows its value (another write, perhaps in flight) is unconfirmed', () => {
    // Another client's write of 60 lb shows at once, with the weight on; this client's own 60 lb is refused.
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP, 0);
    expect(owed.frame(acked({ target_weight_lb: 60 }), STEP, true, 10, next())).toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 20, next())).toBe('unconfirmed');
    // Nothing is owed or sent again, and a second refusal names nothing of this client's.
    expect(owed.current).toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 30, next())).toBe(false);
    // That write failing and the motor going back changes nothing either.
    expect(owed.frame(acked(), STEP, true, 40, next())).toBeNull();
  });

  it('a part its own load_applied answered stays applied to a later refusal of it', () => {
    const owed = owedBoth();
    expect(owed.frame(ackedOff(), STEP, true, 0, next())).toBeNull();
    const result = owed.frame(ackedOff(), STEP, true, SETTLE, next());
    const requests = (result as { requests: StepLoadRequests }).requests;
    expect(owed.applied('set_accessory', requests.accessory)).toBeNull();
    expect(owed.applied('set_weight', requests.load)).toEqual({ delivered: true });
    // Nothing owed or awaited: the refusal is said as it comes, and this one (the weight, which a frame alone wouldn't
    // confirm) is nothing to tell.
    expect(owed.frame(acked({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('applied');
  });

  it("a delivery's attachment refused while a frame shows it is set: the wait ends loaded, the weight answered", () => {
    const owed = owedBoth();
    expect(owed.frame(ackedOff(), STEP, true, 0, next())).toBeNull();
    const result = owed.frame(ackedOff(), STEP, true, SETTLE, next());
    const requests = (result as { requests: StepLoadRequests }).requests;
    expect(owed.applied('set_weight', requests.load)).toBeNull();
    // Someone else set BAR, which the frame shows for sure; this client's own BAR is refused.
    expect(owed.frame(acked({ accessory: 'BAR', target_weight_lb: 60 }), STEP, true, SETTLE + 10, next())).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, SETTLE + 20, next())).toBe('applied');
    expect(owed.takeRefusalEnd()).toEqual({ delivered: true });
  });

  it("a delivery missing a part dropped before it went out never ends as loaded, though the rest is answered", () => {
    // BAR is owed; someone sets ROPE (HANDLES before), so only the weight goes out.
    const owed = owedBoth();
    expect(owed.frame(ackedOff(), STEP, true, 0, next())).toBeNull();
    expect(owed.frame(ackedOff({ accessory: 'ROPE' }), STEP, true, 10, next())).toBeNull();
    const result = owed.frame(ackedOff({ accessory: 'ROPE' }), STEP, true, SETTLE, next());
    expect(result).toMatchObject({ deliver: { accessory: null, load: LOAD }, partial: true });
    const requests = (result as { requests: StepLoadRequests }).requests;
    expect(owed.applied('set_weight', requests.load)).toEqual({ dropped: 'changed' });
  });

  it('the lifter picking the dropped part themselves lets the rest end as loaded', () => {
    const owed = owedBoth();
    expect(owed.frame(ackedOff(), STEP, true, 0, next())).toBeNull();
    expect(owed.frame(ackedOff({ accessory: 'ROPE' }), STEP, true, 10, next())).toBeNull();
    const result = owed.frame(ackedOff({ accessory: 'ROPE' }), STEP, true, SETTLE, next());
    const requests = (result as { requests: StepLoadRequests }).requests;
    expect(owed.lifterPicked('set_accessory')).toBe(false);
    expect(owed.applied('set_weight', requests.load)).toEqual({ delivered: true });
  });

  it('with an older daemon, a frame landing the rest of a partial delivery says not all of it loaded', () => {
    const owed = owedBoth();
    expect(owed.frame(off(), STEP, true, 0, next())).toBeNull();
    expect(owed.frame(off({ accessory: 'ROPE' }), STEP, true, 10, next())).toBeNull();
    expect(owed.frame(off({ accessory: 'ROPE' }), STEP, true, SETTLE, next())).toMatchObject({ partial: true });
    expect(owed.frame(off({ accessory: 'ROPE', target_weight_lb: 60 }), STEP, true, SETTLE + 10, next())).toEqual({
      dropped: 'changed',
    });
  });
});

describe("OwedStepLoad: one part's unconfirmed refusal never replaces the other part's owed notice", () => {
  const acked = (overrides: Partial<OwedLoadFrame> = {}) => frame({ load_acks: true, ...overrides });
  const ackedOff = (overrides: Partial<OwedLoadFrame> = {}) => off({ load_acks: true, ...overrides });

  /** Weight-off frames for [SETTLE]: what was owed goes out; returns its request ids. */
  function deliver(owed: OwedStepLoad, expected: StepLoadParts): StepLoadRequests {
    expect(owed.frame(ackedOff(), STEP, true, 100, next())).toBeNull();
    const result = owed.frame(ackedOff(), STEP, true, 100 + SETTLE, next());
    expect(result).toMatchObject({ deliver: expected, partial: false });
    return (result as { requests: StepLoadRequests }).requests;
  }

  it('the attachment owed, then the weight refused while a frame shows it: said when the attachment ends', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.frame(acked({ target_weight_lb: 60 }), STEP, true, 10, next())).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 20, next())).toBe('owed');
    // Nothing to tell now: the owed notice stays.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 20, next())).toBe('applied');
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    const requests = deliver(owed, { accessory: 'BAR', load: null });
    // The attachment's own load_applied doesn't make the weight confirmed.
    expect(owed.applied('set_accessory', requests.accessory)).toEqual({ unconfirmed: true });
  });

  it("the weight refused while a frame shows it, with a delivery's attachment still awaited: said when that ends", () => {
    // The attachment was owed and goes out on its own; the step load's weight is still unanswered.
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 10, next())).toBe('owed');
    const requests = deliver(owed, { accessory: 'BAR', load: null });
    // Its refusal comes back while a frame shows 60 lb (someone else's): nothing to tell until the attachment's answer.
    expect(owed.frame(acked({ target_weight_lb: 60 }), STEP, true, 100 + SETTLE + 10, next())).toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 100 + SETTLE + 20, next())).toBe('applied');
    expect(owed.applied('set_accessory', requests.accessory)).toEqual({ unconfirmed: true });
  });

  it("the attachment refused while a frame shows it, with the weight's delivery awaited: set, so it ends loaded", () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 10, next())).toBe('owed');
    const requests = deliver(owed, { accessory: null, load: LOAD });
    expect(owed.frame(acked({ accessory: 'BAR' }), STEP, true, 100 + SETTLE + 10, next())).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 100 + SETTLE + 20, next())).toBe('applied');
    expect(owed.applied('set_weight', requests.load)).toEqual({ delivered: true });
  });

  it('the weight refused while a frame shows it, then the attachment owed: said when the attachment ends', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.frame(acked({ target_weight_lb: 60 }), STEP, true, 10, next())).toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 20, next())).toBe('unconfirmed');
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 20, next())).toBe('owed');
    const requests = deliver(owed, { accessory: 'BAR', load: null });
    expect(owed.applied('set_accessory', requests.accessory)).toEqual({ unconfirmed: true });
  });

  it('the attachment refused while a frame shows it, then the weight owed: the weight ends loaded on its answer', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP, 0);
    expect(owed.frame(acked({ accessory: 'BAR' }), STEP, true, 10, next())).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 20, next())).toBe('applied');
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 20, next())).toBe('owed');
    const requests = deliver(owed, { accessory: null, load: LOAD });
    expect(owed.applied('set_weight', requests.load)).toEqual({ delivered: true });
  });
});
