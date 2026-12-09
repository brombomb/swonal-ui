import { describe, expect, it } from 'vitest';
import {
  AccessoryDeclaration,
  accessoryPendingNotice,
  expectAccessoryMessage,
  heldButtonEngageNotice,
  STEP_LOAD_PENDING_FALLBACK,
} from '../src/client/src/utils/accessoryDeclaration';
import { expectedAccessoryOf } from '../src/server/accessories';

// On server-app a step's refused attachment is loaded by nothing later, so the web client declares it to the daemon
// (expect_accessory): a Smart Handle / Bar press then can't engage on the old attachment until it is on the motor.

const declare = (accessory: string | null) => ({ type: 'expect_accessory', accessory });

describe('AccessoryDeclaration', () => {
  it("declares a step's attachment refused under load, and clears it once a live frame shows it on the motor", () => {
    const d = new AccessoryDeclaration();
    expect(d.stepAttachmentSent('BAR', 'HANDLES')).toBeNull();
    expect(d.stepAttachmentRefused('HANDLES')).toEqual(declare('BAR'));
    expect(d.current).toBe('BAR');
    // A second refusal of the same load declares nothing new.
    expect(d.stepAttachmentRefused('HANDLES')).toBeNull();
    expect(d.liveFrame('HANDLES')).toBeNull();
    expect(d.current).toBe('BAR');
    expect(d.liveFrame('BAR')).toEqual(declare(null));
    expect(d.current).toBeNull();
    expect(d.liveFrame('BAR')).toBeNull();
  });

  it('declares nothing for a step whose attachment is sent and not refused', () => {
    const d = new AccessoryDeclaration();
    expect(d.stepAttachmentSent('BAR', 'HANDLES')).toBeNull();
    expect(d.liveFrame('BAR')).toBeNull();
    expect(d.current).toBeNull();
  });

  it('clears a held declaration when a refused attachment turns out to be on the motor already', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.stepAttachmentSent('BAR', 'HANDLES');
    expect(d.stepAttachmentRefused('BAR')).toEqual(declare(null));
    expect(d.current).toBeNull();
  });

  it('declares nothing for a refused attachment the motor already has', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'BAR');
    expect(d.stepAttachmentRefused('BAR')).toBeNull();
    expect(d.current).toBeNull();
  });

  it('declares nothing for a refusal before any step attachment was sent', () => {
    expect(new AccessoryDeclaration().stepAttachmentRefused('HANDLES')).toBeNull();
  });

  it("moves a held declaration to the next step's attachment, or clears it when that one is already on", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    // The next step owes the rope: the hold stays on, now for the rope, before its set_accessory goes out.
    expect(d.stepAttachmentSent('ROPE', 'HANDLES')).toEqual(declare('ROPE'));
    expect(d.current).toBe('ROPE');
    // A step whose attachment is already on the motor owes nothing.
    expect(d.stepAttachmentSent('HANDLES', 'HANDLES')).toEqual(declare(null));
    expect(d.current).toBeNull();
  });

  it("keeps a held declaration when the next step owes the same attachment", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    expect(d.stepAttachmentSent('BAR', null)).toBeNull();
    expect(d.current).toBe('BAR');
  });

  it("clears the declaration once the lifter's own pick is on the motor, not before", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.lifterPicked('ROPE');
    expect(d.liveFrame('HANDLES')).toBeNull();
    expect(d.current).toBe('BAR');
    expect(d.liveFrame('ROPE')).toEqual(declare(null));
    expect(d.current).toBeNull();
  });

  it('clears the declaration once a live frame shows someone set another attachment by hand', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    expect(d.liveFrame('HANDLES')).toBeNull();
    // The kiosk touchscreen (or another client) set the rope: the bar is no longer what the lifter is setting up.
    expect(d.liveFrame('ROPE')).toEqual(declare(null));
    expect(d.current).toBeNull();
  });

  it('takes the first live frame as the motor attachment when none was known at declaration', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', null);
    expect(d.stepAttachmentRefused(null)).toEqual(declare('BAR'));
    expect(d.liveFrame('HANDLES')).toBeNull();
    expect(d.current).toBe('BAR');
    expect(d.liveFrame('ROPE')).toEqual(declare(null));
  });

  it("a step's load replaces the lifter's earlier pick", () => {
    const d = new AccessoryDeclaration();
    // A pick of the attachment already on, then a step owing the bar: that pick no longer clears the bar's hold.
    d.lifterPicked('HANDLES');
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    expect(d.liveFrame('HANDLES')).toBeNull();
    expect(d.current).toBe('BAR');
  });

  it('clears a held declaration when the workout ends, and sends nothing when none is held', () => {
    const d = new AccessoryDeclaration();
    expect(d.workoutEnded()).toBeNull();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    expect(d.workoutEnded()).toEqual(declare(null));
    expect(d.current).toBeNull();
  });

  it('declares a held declaration again when the daemon link is back', () => {
    const d = new AccessoryDeclaration();
    expect(d.reconnected()).toBeNull();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    expect(d.reconnected()).toEqual(declare('BAR'));
    expect(d.reconnected()).toEqual(declare('BAR'));
  });

  it('declares a held declaration again after one that could not be sent', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.notSent();
    expect(d.reconnected()).toEqual(declare('BAR'));
  });

  it('sends an unconfirmed clear again after the link drops, and not once a reply confirmed it', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.workoutEnded();
    d.linkDropped();
    expect(d.reconnected()).toEqual(declare(null));
    // Confirmed this time: a later drop sends nothing.
    d.replied(null);
    d.linkDropped();
    expect(d.reconnected()).toBeNull();
  });

  it('takes only a reply showing its own state as confirmation', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.workoutEnded();
    d.replied('BAR');
    d.linkDropped();
    expect(d.reconnected()).toEqual(declare(null));
  });

  it('sends nothing on a link drop when nothing was sent', () => {
    const d = new AccessoryDeclaration();
    d.linkDropped();
    expect(d.reconnected()).toBeNull();
  });

  it('keeps each declaration, and forgets it as it is cleared', () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared));
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    expect(kept).toEqual(['BAR']);
    d.liveFrame('BAR');
    expect(kept).toEqual(['BAR', null]);
  });

  it('takes the motor attachment again from the first live frame after a link drop (a restarted daemon guesses)', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'ROPE');
    d.stepAttachmentRefused('ROPE');
    d.linkDropped();
    expect(d.reconnected()).toEqual(declare('BAR'));
    // The restarted daemon reports its HANDLES guess: not a hand-set attachment, so the bar stays declared.
    expect(d.liveFrame('HANDLES')).toBeNull();
    expect(d.current).toBe('BAR');
    expect(d.liveFrame('ROPE')).toEqual(declare(null));
  });

  it('clears a declaration an earlier load of the page left behind, once the daemon link is up', () => {
    const d = new AccessoryDeclaration();
    d.leftBehind();
    expect(d.reconnected()).toEqual(declare(null));
    expect(d.reconnected()).toBeNull();
  });

  it("sends a clear that didn't reach the daemon again when the daemon link is back, once", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.workoutEnded();
    d.notSent();
    expect(d.reconnected()).toEqual(declare(null));
    expect(d.reconnected()).toBeNull();
  });
});

describe('expectAccessoryMessage', () => {
  it('declares an attachment, or clears with null', () => {
    expect(expectAccessoryMessage('BAR')).toEqual({ type: 'expect_accessory', accessory: 'BAR' });
    expect(expectAccessoryMessage(null)).toEqual({ type: 'expect_accessory', accessory: null });
  });
});

describe('accessoryPendingNotice', () => {
  it("names the attachment of this client's step, not a cutout", () => {
    expect(accessoryPendingNotice('ANKLE_STRAPS', true)).toBe(
      "The button didn't turn the weight on: this step's attachment (ankle straps) isn't set yet. Set it first."
    );
  });

  it("names another app's declared attachment without calling it this step's", () => {
    expect(accessoryPendingNotice('BAR', false)).toBe(
      "The button didn't turn the weight on: the bar attachment isn't set yet. Set it first."
    );
  });

  it('names no attachment the daemon reports as unknown', () => {
    const generic = "The button didn't turn the weight on: the step's attachment isn't set yet. Set it first.";
    expect(accessoryPendingNotice('UNKNOWN', false)).toBe(generic);
    expect(accessoryPendingNotice(undefined, true)).toBe(generic);
  });
});

describe('heldButtonEngageNotice', () => {
  it("shows a held ACCESSORY_PENDING press as a notice, naming this client's own declared attachment as its step's", () => {
    expect(heldButtonEngageNotice({ reason: 'ACCESSORY_PENDING', expected_accessory: 'BAR' }, 'BAR')).toBe(
      accessoryPendingNotice('BAR', true)
    );
    expect(heldButtonEngageNotice({ reason: 'ACCESSORY_PENDING', expected_accessory: 'BAR' }, null)).toBe(
      accessoryPendingNotice('BAR', false)
    );
    expect(heldButtonEngageNotice({ reason: 'ACCESSORY_PENDING', expected_accessory: 'BAR' }, 'ROPE')).toBe(
      accessoryPendingNotice('BAR', false)
    );
  });

  it("shows a held STEP_LOAD_PENDING press with the daemon's message, or a fallback without one", () => {
    expect(heldButtonEngageNotice({ reason: 'STEP_LOAD_PENDING', message: 'Log the set first.' }, null)).toBe(
      'Log the set first.'
    );
    expect(heldButtonEngageNotice({ reason: 'STEP_LOAD_PENDING', message: '  ' }, null)).toBe(STEP_LOAD_PENDING_FALLBACK);
    expect(heldButtonEngageNotice({ reason: 'STEP_LOAD_PENDING' }, null)).toBe(STEP_LOAD_PENDING_FALLBACK);
  });

  it('leaves real cutouts to the cutout banner', () => {
    for (const reason of ['BAR_TILT_CUTOUT', 'SAFETY_CUTOUT', 'INACTIVITY_CUTOUT', undefined]) {
      expect(heldButtonEngageNotice({ reason, message: 'cut' }, 'BAR')).toBeNull();
    }
  });
});

describe('expectedAccessoryOf', () => {
  it('normalizes a known attachment as the daemon does, and takes null as a clear', () => {
    expect(expectedAccessoryOf({ accessory: 'BAR' })).toBe('BAR');
    expect(expectedAccessoryOf({ accessory: ' ankle_straps ' })).toBe('ANKLE_STRAPS');
    expect(expectedAccessoryOf({ accessory: null })).toBeNull();
  });

  it('refuses a missing field, an unknown attachment and a non-string', () => {
    expect(expectedAccessoryOf({})).toBeUndefined();
    expect(expectedAccessoryOf({ accessory: undefined })).toBeUndefined();
    expect(expectedAccessoryOf({ accessory: 'KETTLEBELL' })).toBeUndefined();
    expect(expectedAccessoryOf({ accessory: '' })).toBeUndefined();
    expect(expectedAccessoryOf({ accessory: 3 })).toBeUndefined();
    expect(expectedAccessoryOf({ accessory: ['BAR'] })).toBeUndefined();
  });
});
