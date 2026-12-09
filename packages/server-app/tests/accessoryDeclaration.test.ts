import { describe, expect, it } from 'vitest';
import {
  AccessoryDeclaration,
  accessoryPendingNotice,
  expectAccessoryMessage,
  heldButtonEngageNotice,
  missedDaemonLinkDrop,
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

  it('keeps each declaration, and forgets it only once the daemon confirms its clear', () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared));
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    expect(kept).toEqual(['BAR']);
    d.liveFrame('BAR');
    // The clear went out, unconfirmed: a reload now still clears it.
    expect(kept).toEqual(['BAR']);
    d.replied(null, true);
    expect(kept).toEqual(['BAR', null]);
  });

  it("forgets a left-behind declaration once its clear is confirmed, so a later reload sends no clear", () => {
    // sessionStorage stand-in: a later load sees what this one kept.
    let stored: string | null = 'BAR';
    const load = () => {
      const d = new AccessoryDeclaration((declared) => {
        stored = declared;
      });
      if (stored) d.leftBehind();
      return d;
    };
    const first = load();
    expect(first.reconnected()).toEqual(declare(null));
    first.replied(null, true);
    expect(stored).toBeNull();
    // Reloaded again with nothing declared since: no clear, so a kiosk's newer declaration stays.
    expect(load().reconnected()).toBeNull();
  });

  it('keeps a clear owed across a reload until the daemon confirms it', () => {
    let stored: string | null = null;
    const load = () => {
      const d = new AccessoryDeclaration((declared) => {
        stored = declared;
      });
      if (stored) d.leftBehind();
      return d;
    };
    const first = load();
    first.stepAttachmentSent('BAR', 'HANDLES');
    first.stepAttachmentRefused('HANDLES');
    // The workout ends with this tab's socket closed: the clear can't go out.
    expect(first.workoutEnded()).toEqual(declare(null));
    first.notSent();
    expect(stored).toBe('BAR');
    // Reloaded before the socket came back: the new load still sends the clear.
    const second = load();
    expect(second.reconnected()).toEqual(declare(null));
    second.replied(null, null);
    expect(stored).toBeNull();
  });

  it("sends a clear the daemon couldn't save again only after the daemon link drops (a restart reloads its file)", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared));
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.workoutEnded();
    // NOT_PERSISTED: the hold is gone now, but the daemon's file still names the bar, which a restart brings back.
    d.replied(null, false);
    // A reload can't change the daemon's file: the stored copy goes, so a reload sends no clear.
    expect(kept).toEqual(['BAR', null]);
    // Nor can a drop of this client's own socket.
    d.linkDropped();
    expect(d.reconnected()).toBeNull();
    // The server's daemon link dropped (the daemon may have restarted with the bar again): the clear goes out again.
    d.linkDropped(true);
    expect(d.reconnected()).toEqual(declare(null));
    // Still not saved: it stays owed for the next restart.
    d.replied(null, false);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual(declare(null));
    // Saved this time: nothing more is owed.
    d.replied(null, true);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it("drops the retry of an unsaved clear once a reply shows a declaration made after it", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.workoutEnded();
    d.replied(null, false);
    // Another web client declared the rope since (its reply, relayed): the daemon's file now names the rope, so
    // sending the clear again after a restart would remove that one.
    d.replied('ROPE', true);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it("drops that retry also for a later declaration the daemon couldn't save, but not for a malformed reply", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.workoutEnded();
    d.replied(null, false);
    // No attachment named: not a declaration, so the retry stays.
    d.replied(undefined, true);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual(declare(null));
    d.replied(null, false);
    // Its file may still name the bar, but a resend would now remove the rope, which its owner declares again.
    d.replied('ROPE', false);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it("owes no clear for another client's unsaved clear", () => {
    const d = new AccessoryDeclaration();
    d.replied(null, false);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it("settles a clear that another app's later declaration superseded, so a reload doesn't clear that one", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared));
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.workoutEnded();
    // The kiosk declared the rope after this clear landed: the clear's reply shows the rope, superseded.
    d.replied('ROPE', true, true);
    expect(kept).toEqual(['BAR', null]);
    d.linkDropped();
    expect(d.reconnected()).toBeNull();
  });

  it("doesn't settle a clear on a reply showing another declaration that isn't marked superseded (it may predate the clear)", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared));
    d.stepAttachmentSent('BAR', 'HANDLES');
    d.stepAttachmentRefused('HANDLES');
    d.workoutEnded();
    d.replied('BAR', true);
    expect(kept).toEqual(['BAR']);
    d.linkDropped();
    expect(d.reconnected()).toEqual(declare(null));
  });

  it("declares nothing for a refusal of the last step's load that arrives after the workout ended", () => {
    const d = new AccessoryDeclaration();
    expect(d.stepAttachmentSent('BAR', 'HANDLES')).toBeNull();
    expect(d.workoutEnded()).toBeNull();
    expect(d.stepAttachmentRefused('HANDLES')).toBeNull();
    expect(d.current).toBeNull();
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

describe('missedDaemonLinkDrop', () => {
  it('is true only for another daemon link than the one last seen up', () => {
    // First seen after this client started (or after a drop it saw): nothing missed.
    expect(missedDaemonLinkDrop(null, 'link-a')).toBe(false);
    // The same link: only this client's own socket dropped.
    expect(missedDaemonLinkDrop('link-a', 'link-a')).toBe(false);
    // Another link: the daemon link dropped while this client's socket was down.
    expect(missedDaemonLinkDrop('link-a', 'link-b')).toBe(true);
    // A server that names no link (a kiosk serving the page): nothing to tell.
    expect(missedDaemonLinkDrop('link-a', undefined)).toBe(false);
    expect(missedDaemonLinkDrop('link-a', null)).toBe(false);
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
