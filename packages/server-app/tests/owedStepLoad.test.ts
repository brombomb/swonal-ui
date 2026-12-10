import { describe, expect, it } from 'vitest';
import type { WeightLoad } from '../src/client/src/utils/motorCommands';
import { AccessoryDeclaration, expectAccessoryMessage } from '../src/client/src/utils/accessoryDeclaration';
import { OwedStepLoad, owedLoadBackoffMs, type OwedLoadFrame } from '../src/client/src/utils/owedStepLoad';

const STEP = 7;
const LOAD: WeightLoad = { weightLb: 60, mode: 'standard', modifierPct: 0 };
const OTHER_LOAD: WeightLoad = { weightLb: 30, mode: 'standard', modifierPct: 0 };

/** A live frame (not the server's snapshot) with the board link up, the weight on and the motor on HANDLES. */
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

/** A step load for BAR + 60 lb sent for [STEP], both parts refused because the weight is on. */
function owedBoth(): OwedStepLoad {
  const owed = new OwedStepLoad();
  owed.sent('BAR', LOAD, STEP);
  expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0)).toBe(true);
  expect(owed.refused('set_weight', 'ENGAGED', STEP, 0)).toBe(true);
  return owed;
}

describe('OwedStepLoad: a refused step load becomes owed', () => {
  it('owes each part refused because the weight is on', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP);
    expect(owed.current).toBeNull();
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0)).toBe(true);
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0)).toBe(true);
    expect(owed.current).toEqual({ accessory: 'BAR', load: LOAD });
  });

  it('owes nothing for a part that was not sent, a second refusal of the same part, or another code', () => {
    const owed = new OwedStepLoad();
    owed.sent(null, LOAD, STEP);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0)).toBe(false);
    expect(owed.refused('set_weight', 'LOCKED', STEP, 0)).toBe(false);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0)).toBe(true);
    owed.frame(off(), STEP, true, 0);
    expect(owed.current).toBeNull();
    // The one refusal the delivery can take was taken; another refusal of the weight names nothing of this client's.
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0)).toBe(true);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0)).toBe(false);
  });

  it('owes nothing before any step load went out', () => {
    expect(new OwedStepLoad().refused('set_weight', 'ENGAGED', STEP, 0)).toBe(false);
  });

  it('never owes a load refused because the link is down, and drops what was owed', () => {
    const owed = owedBoth();
    expect(owed.refused('set_weight', 'LINK_LOST', STEP, 0)).toBe(false);
    expect(owed.current).toBeNull();
    // The link loss also forgets the load sent: a refusal coming back later is no reason to owe it.
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0)).toBe(false);
  });

  it('owes nothing when the step changed between the send and the refusal', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP);
    expect(owed.refused('set_weight', 'ENGAGED', STEP + 1, 0)).toBe(false);
    expect(owed.current).toBeNull();
  });
});

describe('OwedStepLoad: delivered only on a fresh, confirmed weight-off frame', () => {
  it('sends the owed load on the first live frame reading the weight off, with the link up', () => {
    const owed = owedBoth();
    expect(owed.frame(frame(), STEP, true, 0)).toBeNull();
    expect(owed.frame(off(), STEP, true, 0)).toEqual({ deliver: { accessory: 'BAR', load: LOAD } });
    expect(owed.current).toBeNull();
  });

  it("never sends on the server's cached snapshot, even one reading the weight off", () => {
    const owed = owedBoth();
    expect(owed.frame(off({ snapshot: true }), STEP, true, 0)).toBeNull();
    expect(owed.current).not.toBeNull();
  });

  it('never sends while the weight is on, or when the frame does not say it is off', () => {
    const owed = owedBoth();
    for (const weight_enabled of [true, undefined, null, 'false', 0]) {
      expect(owed.frame(frame({ weight_enabled }), STEP, true, 0)).toBeNull();
    }
    expect(owed.current).toEqual({ accessory: 'BAR', load: LOAD });
  });

  it('never sends while the server has no daemon link or this socket is closed', () => {
    const owed = owedBoth();
    expect(owed.frame(off(), STEP, false, 0)).toBeNull();
    expect(owed.current).not.toBeNull();
    expect(owed.frame(off(), STEP, true, 0)).toEqual({ deliver: { accessory: 'BAR', load: LOAD } });
  });

  it('never sends in Stock mode', () => {
    const owed = owedBoth();
    expect(owed.frame(off({ mode: 'STOCK' }), STEP, true, 0)).toBeNull();
    expect(owed.current).not.toBeNull();
  });

  it("drops it on a frame sent while the board link is down (the daemon's weight-off there is no reading)", () => {
    const owed = owedBoth();
    expect(owed.frame(off({ link_lost: true }), STEP, true, 0)).toEqual({ dropped: 'link' });
    expect(owed.current).toBeNull();
    expect(owed.frame(off(), STEP, true, 0)).toBeNull();
  });

  it('after a link loss, a load owed again needs a live frame after that refusal', () => {
    const owed = owedBoth();
    expect(owed.clear()).toBe(true);
    expect(owed.frame(off(), STEP, true, 0)).toBeNull();
    owed.sent('BAR', LOAD, STEP);
    owed.refused('set_weight', 'ENGAGED', STEP, 0);
    expect(owed.frame(off({ snapshot: true }), STEP, true, 0)).toBeNull();
    expect(owed.frame(off(), STEP, true, 0)).toEqual({ deliver: { accessory: null, load: LOAD } });
  });

  it('sends each owed load exactly once, however many weight-off frames follow', () => {
    const owed = owedBoth();
    const results = Array.from({ length: 30 }, () => owed.frame(off(), STEP, true, 0));
    expect(results.filter((r) => r !== null && 'deliver' in r)).toHaveLength(1);
    expect(results[0]).toEqual({ deliver: { accessory: 'BAR', load: LOAD } });
  });
});

describe('OwedStepLoad: a refused delivery is owed again, backing off', () => {
  it('waits 1 s, then 2 s, ... up to 30 s between deliveries refused in a row', () => {
    expect([0, 1, 2, 3, 5, 6, 10].map(owedLoadBackoffMs)).toEqual([0, 1000, 2000, 4000, 16_000, 30_000, 30_000]);
    const owed = owedBoth();
    expect(owed.frame(off(), STEP, true, 0)).not.toBeNull();
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 100)).toBe(true);
    expect(owed.frame(off(), STEP, true, 1099)).toBeNull();
    expect(owed.frame(off(), STEP, true, 1100)).toEqual({ deliver: { accessory: null, load: LOAD } });
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 2000)).toBe(true);
    expect(owed.frame(off(), STEP, true, 3999)).toBeNull();
    expect(owed.frame(off(), STEP, true, 4000)).not.toBeNull();
  });

  it('starts the backoff again for a new step load', () => {
    const owed = owedBoth();
    owed.frame(off(), STEP, true, 0);
    owed.refused('set_weight', 'ENGAGED', STEP, 0);
    owed.sent(null, OTHER_LOAD, STEP);
    owed.refused('set_weight', 'ENGAGED', STEP, 0);
    expect(owed.frame(off(), STEP, true, 0)).toEqual({ deliver: { accessory: null, load: OTHER_LOAD } });
  });
});

describe('OwedStepLoad: superseded and cancelled', () => {
  it('a newer step drops everything the previous one owed, even parts the new one does not send', () => {
    const owed = owedBoth();
    owed.sent(null, null, STEP + 1);
    expect(owed.current).toBeNull();
    expect(owed.frame(off(), STEP + 1, true, 0)).toBeNull();
  });

  it('a step change with no load of its own (a partner rotation) drops it on the next frame', () => {
    const owed = owedBoth();
    expect(owed.frame(off(), STEP + 1, true, 0)).toEqual({ dropped: 'step' });
    expect(owed.current).toBeNull();
  });

  it("a newer load for the same step (a lifter switch's weight) replaces only the part it carries", () => {
    const owed = owedBoth();
    owed.sent(null, OTHER_LOAD, STEP);
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    owed.refused('set_weight', 'ENGAGED', STEP, 0);
    expect(owed.frame(off(), STEP, true, 0)).toEqual({ deliver: { accessory: 'BAR', load: OTHER_LOAD } });
  });

  it("the lifter's own pick cancels that part, and their refused pick is not taken as the step's", () => {
    const owed = owedBoth();
    expect(owed.lifterPicked('set_weight')).toBe(false);
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(owed.lifterPicked('set_accessory')).toBe(true);
    expect(owed.current).toBeNull();
    const fresh = new OwedStepLoad();
    fresh.sent('BAR', LOAD, STEP);
    fresh.lifterPicked('set_weight');
    expect(fresh.refused('set_weight', 'ENGAGED', STEP, 0)).toBe(false);
  });

  it("another lifter becoming active drops the owed weight (it was the previous lifter's), not the attachment", () => {
    const owed = owedBoth();
    expect(owed.lifterChanged()).toBe(false);
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(owed.lifterChanged()).toBe(false);
  });

  it('a weight someone else set since it was owed (the kiosk dial) cancels the owed weight', () => {
    const owed = owedBoth();
    owed.frame(frame(), STEP, true, 0);
    expect(owed.frame(frame({ target_weight_lb: 50 }), STEP, true, 0)).toBeNull();
    expect(owed.current).toEqual({ accessory: 'BAR', load: null });
    expect(owed.frame(off({ target_weight_lb: 50 }), STEP, true, 0)).toEqual({
      deliver: { accessory: 'BAR', load: null },
    });
  });

  it('an attachment someone else set since it was owed cancels the owed attachment, and empty means dropped', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', null, STEP);
    owed.refused('set_accessory', 'ENGAGED', STEP, 0);
    owed.frame(frame(), STEP, true, 0);
    expect(owed.frame(off({ accessory: 'ROPE' }), STEP, true, 0)).toEqual({ dropped: 'changed' });
    expect(owed.current).toBeNull();
  });

  it('takes the baseline from a live frame, not the snapshot', () => {
    const owed = owedBoth();
    owed.frame(frame({ snapshot: true, target_weight_lb: 10 }), STEP, true, 0);
    expect(owed.frame(off(), STEP, true, 0)).toEqual({ deliver: { accessory: 'BAR', load: LOAD } });
  });
});

describe('OwedStepLoad: cleared on finish and link loss', () => {
  it('clears what is owed and forgets the load sent', () => {
    const owed = new OwedStepLoad();
    owed.sent('BAR', LOAD, STEP);
    owed.refused('set_accessory', 'ENGAGED', STEP, 0);
    expect(owed.clear()).toBe(true);
    expect(owed.current).toBeNull();
    expect(owed.clear()).toBe(false);
    expect(owed.refused('set_weight', 'ENGAGED', STEP, 0)).toBe(false);
    expect(owed.frame(off(), STEP, true, 0)).toBeNull();
  });
});

describe("OwedStepLoad with S1's attachment declaration", () => {
  it('keeps the declaration through the delivery and clears it once a live frame shows the attachment on', () => {
    const owed = new OwedStepLoad();
    const declaration = new AccessoryDeclaration();
    // The step's BAR goes out flagged while the motor has HANDLES and the weight is on: refused, declared and owed.
    expect(declaration.stepAttachmentSent('BAR', 'HANDLES')).toBeNull();
    owed.sent('BAR', LOAD, STEP);
    expect(owed.refused('set_accessory', 'ENGAGED', STEP, 0)).toBe(true);
    expect(declaration.stepAttachmentRefused('HANDLES')).toEqual(expectAccessoryMessage('BAR'));
    expect(declaration.liveFrame('HANDLES')).toBeNull();
    expect(owed.frame(frame(), STEP, true, 0)).toBeNull();
    // Weight off: the owed BAR goes out; the declaration stays until the motor shows it.
    const result = owed.frame(off(), STEP, true, 0);
    expect(result).toEqual({ deliver: { accessory: 'BAR', load: null } });
    expect(declaration.stepAttachmentSent('BAR', 'HANDLES')).toBeNull();
    expect(declaration.current).toBe('BAR');
    expect(declaration.liveFrame('HANDLES')).toBeNull();
    expect(declaration.liveFrame('BAR')).toEqual(expectAccessoryMessage(null));
    expect(declaration.current).toBeNull();
  });
});
