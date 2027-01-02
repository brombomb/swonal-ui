import { describe, expect, it } from 'vitest';
import {
  AccessoryDeclaration,
  accessoryPendingNotice,
  expectAccessoryMessage,
  heldButtonEngageNotice,
  missedDaemonLinkDrop,
  OFF_TONAL_STEP_NOTICE,
  MODE_SWITCH_IN_PROGRESS_NOTICE,
  sessionEndClearsDeclaration,
  STEP_LOAD_PENDING_FALLBACK,
  UNSAVED_CLEAR,
  UNSAVED_CLEAR_PENDING,
} from '../src/client/src/utils/accessoryDeclaration';
import { declarationOwnerOf, declarationRequestOf, expectedAccessoryOf } from '../src/server/accessories';

// On server-app a step's refused attachment is loaded by nothing later, so the web client declares it to the daemon
// (expect_accessory): a Smart Handle / Bar press then can't engage on the old attachment until it is on the motor.

// A clear also names its own request id (checked where it matters: the NOT_OWNER tests).
const declare = (accessory: string | null) =>
  accessory === null
    ? { type: 'expect_accessory', accessory, request: expect.any(String) }
    : { type: 'expect_accessory', accessory };

describe('AccessoryDeclaration', () => {
  it("declares a step's attachment refused under load, and holds it until the workout ends", () => {
    const d = new AccessoryDeclaration();
    expect(d.stepAttachmentSent('BAR')).toBeNull();
    expect(d.stepAttachmentRefused()).toEqual(declare('BAR'));
    expect(d.current).toBe('BAR');
    // A second refusal of the same load declares nothing new.
    expect(d.stepAttachmentRefused()).toBeNull();
    expect(d.workoutEnded()).toEqual(declare(null));
    expect(d.current).toBeNull();
  });

  it('declares nothing for a step whose attachment is sent and not refused', () => {
    const d = new AccessoryDeclaration();
    expect(d.stepAttachmentSent('BAR')).toBeNull();
    expect(d.current).toBeNull();
  });

  it("never clears from telemetry: it has no frame input, as the frames a browser sees can be a paired kiosk's", () => {
    // With a kiosk streaming, server-app merges its frames over the cached daemon frame, so an attachment seen here
    // can differ from the daemon's own. The daemon holds a press only while the declared attachment isn't its own
    // active one, so the declaration is left to the step change, the lifter's pick and the workout's end.
    // Its whole interface: no input carries a motor attachment the browser saw.
    expect(Object.getOwnPropertyNames(AccessoryDeclaration.prototype).sort()).toEqual(
      [
        'addUnsaved',
        'answered',
        'clear',
        'clearMessage',
        'clearRefused',
        'constructor',
        'current',
        'declare',
        'leftBehind',
        'lifterPicked',
        'linkDropped',
        'notSent',
        'reconnected',
        'replied',
        'requestSeq',
        'save',
        'saveState',
        'stepAttachmentRefused',
        'stepAttachmentSent',
        'unsavedClear',
        'unsavedRetry',
        'workoutEnded',
      ].sort()
    );
  });

  it('declares nothing for a refusal before any step attachment was sent', () => {
    expect(new AccessoryDeclaration().stepAttachmentRefused()).toBeNull();
  });

  it("moves a held declaration to the next step's attachment, also when that one looks already on", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    // The next step owes the rope: the hold stays on, now for the rope, before its set_accessory goes out.
    expect(d.stepAttachmentSent('ROPE')).toEqual(declare('ROPE'));
    expect(d.current).toBe('ROPE');
    // Declared even if it is on the motor: the daemon then holds nothing for it.
    expect(d.stepAttachmentSent('HANDLES')).toEqual(declare('HANDLES'));
    expect(d.current).toBe('HANDLES');
  });

  it("keeps a held declaration when the next step owes the same attachment", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    expect(d.stepAttachmentSent('BAR')).toBeNull();
    expect(d.current).toBe('BAR');
  });

  it("moves a held declaration to the lifter's own pick at once, and sends nothing for a pick with none held", () => {
    const d = new AccessoryDeclaration();
    expect(d.lifterPicked('ROPE')).toBeNull();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    expect(d.lifterPicked('ROPE')).toEqual(declare('ROPE'));
    expect(d.current).toBe('ROPE');
    expect(d.lifterPicked('ROPE')).toBeNull();
  });

  it("declares a refused step's attachment after an earlier pick of the lifter's", () => {
    const d = new AccessoryDeclaration();
    d.lifterPicked('HANDLES');
    d.stepAttachmentSent('BAR');
    expect(d.stepAttachmentRefused()).toEqual(declare('BAR'));
    expect(d.current).toBe('BAR');
  });

  it('clears a held declaration when the workout ends, and sends nothing when none is held', () => {
    const d = new AccessoryDeclaration();
    expect(d.workoutEnded()).toBeNull();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    expect(d.workoutEnded()).toEqual(declare(null));
    expect(d.current).toBeNull();
  });

  it('declares a held declaration again when the daemon link is back', () => {
    const d = new AccessoryDeclaration();
    expect(d.reconnected()).toBeNull();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    expect(d.reconnected()).toEqual(declare('BAR'));
    expect(d.reconnected()).toEqual(declare('BAR'));
  });

  it('declares a held declaration again after one that could not be sent', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.notSent();
    expect(d.reconnected()).toEqual(declare('BAR'));
  });

  it('sends an unconfirmed clear again after the link drops, and not once a reply confirmed it', () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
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
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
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
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    expect(kept).toEqual(['BAR']);
    d.workoutEnded();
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
    first.stepAttachmentSent('BAR');
    first.stepAttachmentRefused();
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
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    // NOT_PERSISTED: the hold is gone now, but the daemon's file still names the bar, which a restart brings back.
    d.replied(null, false);
    // Kept stored as an unsaved clear, so a reload still owes it (after a daemon link drop, as here).
    expect(kept).toEqual(['BAR', UNSAVED_CLEAR]);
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
    expect(kept.at(-1)).toBeNull();
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it('names its owner id in every message, and an earlier mount\'s in the clear of a declaration taken over', () => {
    const d = new AccessoryDeclaration(() => {}, 'mount-1');
    d.stepAttachmentSent('BAR');
    expect(d.stepAttachmentRefused()).toEqual({ ...declare('BAR'), owner: 'mount-1' });
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare('BAR'), owner: 'mount-1' });
    expect(d.workoutEnded()).toEqual({ ...declare(null), owner: 'mount-1' });
    // A reload: the new mount clears what mount-1 declared, naming mount-1 (the daemon clears only a declaration made
    // under the owner a clear names).
    const reloaded = new AccessoryDeclaration(() => {}, 'mount-2');
    reloaded.leftBehind('mount-1');
    expect(reloaded.reconnected()).toEqual({ ...declare(null), owner: 'mount-1' });
    // Its own declaration, and the clear of it, name its own id.
    reloaded.stepAttachmentSent('BAR');
    expect(reloaded.stepAttachmentRefused()).toEqual({ ...declare('BAR'), owner: 'mount-2' });
    expect(reloaded.workoutEnded()).toEqual({ ...declare(null), owner: 'mount-2' });
    // A declaration held is never replaced by one left behind.
    const holding = new AccessoryDeclaration(() => {}, 'mount-3');
    holding.stepAttachmentSent('BAR');
    holding.stepAttachmentRefused();
    holding.leftBehind('mount-1');
    expect(holding.workoutEnded()).toEqual({ ...declare(null), owner: 'mount-3' });
  });

  it('drops the stored unsaved clear once a reply shows a declaration held after it, so a reload owes nothing', () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.replied(null, false);
    expect(kept.at(-1)).toBe(UNSAVED_CLEAR);
    // The kiosk declared the rope after it (a reply relayed from another web client's, or this one's reconnect).
    d.replied('ROPE', true);
    expect(kept.at(-1)).toBeNull();
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it('keeps the unsaved clear stored as pending while its resend is in flight, past a reply to an earlier declaration', () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.replied(null, false);
    d.linkDropped(true);
    const resend = d.reconnected()!;
    expect(resend).toEqual({ ...declare(null), owner: 'mount-1' });
    // Stored pending while it is out: a reload before its reply sends it again.
    expect(kept.at(-1)).toBe(UNSAVED_CLEAR_PENDING);
    d.replied('ROPE', true);
    expect(kept.at(-1)).toBe(UNSAVED_CLEAR_PENDING);
    // The resend's own reply settles it: nothing is stored or sent any more.
    d.replied(null, true, false, resend.request);
    expect(kept.at(-1)).toBeNull();
    // A reload after a saved write ruled its owner out, before the link came up: nothing owed, nothing sent.
    const e = new AccessoryDeclaration(() => {}, 'mount-2');
    e.leftBehind('', ['mount-1'], false, true);
    e.replied('BAR', true, false, null);
    expect(e.reconnected()).toBeNull();
  });

  it("owes an unsaved clear left behind by a reload only after a daemon link drop, naming its owner", () => {
    const d = new AccessoryDeclaration(() => {}, 'mount-2');
    d.leftBehind('mount-1', ['mount-1']);
    // The same daemon link: the daemon's file is as that clear left it, so nothing is sent.
    expect(d.reconnected()).toBeNull();
    d.linkDropped();
    expect(d.reconnected()).toBeNull();
    // The daemon link dropped (a restart may have reloaded the declaration): the clear goes out.
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1' });
  });

  it("keeps a finish's fallback attachment declarable when the finish's reply beats its session update", () => {
    // As the hook applies a session update: clear only when sessionEndClearsDeclaration says so.
    const run = (finishedHere: string | null) => {
      const d = new AccessoryDeclaration();
      d.stepAttachmentSent('BAR');
      expect(d.stepAttachmentRefused()).toEqual(declare('BAR'));
      // The finish's reply first: the declaration is cleared, then the exercise's own attachment is asked for.
      expect(d.workoutEnded()).toEqual(declare(null));
      expect(d.stepAttachmentSent('HANDLES')).toBeNull();
      // Its session update (session-1 -> none) comes after.
      if (sessionEndClearsDeclaration('session-1', null, finishedHere)) d.workoutEnded();
      // The fallback is refused (the weight on).
      return d.stepAttachmentRefused();
    };
    // This client's own finish: the refused fallback is declared, as it is still owed.
    expect(run('session-1')).toEqual(declare('HANDLES'));
    // Taken for another device's finish, the update would forget it and declare nothing.
    expect(run(null)).toBeNull();
  });

  it("keeps an exercise picked while this client's finish was out declared when its session update comes", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('HANDLES');
    // Finish tapped (noted as this client's), then a free exercise picked meanwhile: its BAR is refused, declared.
    expect(d.stepAttachmentSent('BAR')).toBeNull();
    expect(d.stepAttachmentRefused()).toEqual(declare('BAR'));
    // The finish's session update: this client's finish, so BAR stays declared (the finish itself moved on).
    expect(sessionEndClearsDeclaration('session-1', null, 'session-1')).toBe(false);
    expect(d.current).toBe('BAR');
  });

  it('clears on a session ending with none after it, unless replaced or finished by this client', () => {
    expect(sessionEndClearsDeclaration('session-1', null, null)).toBe(true);
    expect(sessionEndClearsDeclaration('session-1', undefined, 'session-0')).toBe(true);
    expect(sessionEndClearsDeclaration('session-1', null, 'session-1')).toBe(false);
    expect(sessionEndClearsDeclaration('session-1', 'session-2', null)).toBe(false);
    expect(sessionEndClearsDeclaration(null, null, null)).toBe(false);
    expect(sessionEndClearsDeclaration(undefined, null, null)).toBe(false);
  });

  it("leaves the stored declaration alone on a reply while nothing of this mount's is in flight", () => {
    // Mount A cleared and reloaded before the reply. Mount B gets that reply while still checking whether A is open.
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-b');
    d.replied(null, false);
    d.replied('BAR', true, true);
    d.replied('BAR', true);
    expect(kept).toEqual([]);
    // The check then finds A gone: B owes A's unsaved clear, sent after a daemon link drop.
    d.leftBehind('mount-a', ['mount-a']);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-a' });
  });

  it('keeps a left-behind clear stored until its own clear is answered, not on a reply before it is sent', () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-b');
    d.leftBehind('mount-a');
    d.replied(null, true); // another client's, before this one's clear went out
    expect(kept).toEqual([]);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-a' });
    d.replied(null, true);
    expect(kept).toEqual([null]);
  });

  it("drops only the clear a NOT_OWNER refusal names, not a newer one an older clear's refusal arrives after", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    const first = d.workoutEnded();
    expect(first).toEqual({ ...declare(null), owner: 'mount-1', request: 'mount-1.1' });
    // Before that clear's refusal comes back, this client declares and clears another attachment.
    d.stepAttachmentSent('ROPE');
    d.stepAttachmentRefused();
    const second = d.workoutEnded();
    expect(second).toEqual({ ...declare(null), owner: 'mount-1', request: 'mount-1.2' });
    // The first clear's refusal (the daemon's, or server-app's) settles nothing: the newer clear is still owed.
    d.clearRefused('mount-1', 'mount-1.1');
    d.clearRefused(undefined, 'mount-1.1');
    expect(kept).toEqual(['BAR', 'ROPE']);
    d.linkDropped();
    // Lost on the way: sent again, with a request id of its own.
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1', request: 'mount-1.3' });
    // The refusal of the last clear sent drops it.
    d.clearRefused('mount-1', 'mount-1.3');
    expect(kept).toEqual(['BAR', 'ROPE', null]);
    d.linkDropped();
    expect(d.reconnected()).toBeNull();
  });

  it('takes a NOT_OWNER naming no request as its own clear', () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.clearRefused('mount-1');
    expect(kept).toEqual(['BAR', null]);
  });

  it("names its own mount in a clear's request id, also under an owner taken over from an earlier mount", () => {
    const d = new AccessoryDeclaration(() => {}, 'mount-2');
    d.leftBehind('mount-1');
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1', request: 'mount-2.1' });
    // The earlier mount's own clear's refusal (it sent mount-1.1 before the reload) isn't this one's.
    d.clearRefused('mount-1', 'mount-1.1');
    d.linkDropped();
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1', request: 'mount-2.2' });
  });

  it('names its own owner when clearing a left-behind declaration that kept none', () => {
    const d = new AccessoryDeclaration(() => {}, 'mount-2');
    d.leftBehind('');
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-2' });
    d.clearRefused('mount-2');
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it("drops a refused clear (NOT_OWNER) only when the daemon's reply names its owner", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    // Another client's refused clear (the daemon's reply goes to every client): this one's clear is still owed.
    d.clearRefused('mount-9');
    expect(kept).toEqual(['BAR']);
    d.linkDropped();
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1' });
    // Its own: dropped, never sent again.
    d.clearRefused('mount-1');
    expect(kept).toEqual(['BAR', null]);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it("keeps a first clear owed when its superseded reply shows a later declaration that wasn't saved", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    // The clear landed, then another app declared the rope, whose save failed: the clear's own save is unknown, so
    // the file may still name the bar, which a daemon restart would restore.
    d.replied('ROPE', false, true);
    expect(kept).toEqual(['BAR', UNSAVED_CLEAR]);
    d.linkDropped();
    expect(d.reconnected()).toBeNull();
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1' });
    // With the rope saved (or no file kept), the file no longer names the bar: settled.
    for (const persisted of [true, null]) {
      const e = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-2');
      e.stepAttachmentSent('BAR');
      e.stepAttachmentRefused();
      e.workoutEnded();
      e.replied('ROPE', persisted, true);
      expect(kept.at(-1)).toBeNull();
      e.linkDropped(true);
      expect(e.reconnected()).toBeNull();
    }
  });

  it("owes nothing for another app's unsaved declaration made before this client's clear landed", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    // Not superseded: the rope was declared before this clear landed, so nothing is stored for it.
    d.replied('ROPE', false);
    expect(kept).toEqual(['BAR']);
    // The clear's own saved reply settles it: nothing owed after a daemon link drop.
    d.replied(null, true);
    expect(kept).toEqual(['BAR', null]);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it("keeps a refused clear owed while the declaration it was refused for wasn't saved", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    // Refused for the rope, whose save failed: the file may still name the bar, so the clear is owed after a daemon
    // link drop (a restart that brings the bar back), stored for a reload too.
    d.clearRefused('mount-1', 'mount-1.1', false);
    expect(kept).toEqual(['BAR', UNSAVED_CLEAR]);
    d.linkDropped();
    expect(d.reconnected()).toBeNull();
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1', request: 'mount-1.2' });
    // Refused again with the rope saved now: dropped, its stored copy too.
    d.clearRefused('mount-1', 'mount-1.2', true);
    expect(kept.at(-1)).toBeNull();
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
    // No file kept (persisted null): nothing for a restart to restore, so dropped.
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.clearRefused('mount-1', undefined, null);
    expect(kept.at(-1)).toBeNull();
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
    // A clear another reply already settled stays settled, refused or not.
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.replied(null, true);
    const settled = kept.length;
    d.clearRefused('mount-1', undefined, false);
    expect(kept.slice(settled)).not.toContain(UNSAVED_CLEAR);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
    // Or, kept owed, settled by a relayed reply showing a later declaration saved.
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.clearRefused('mount-1', 'mount-1.5', false);
    d.replied('ROPE', true);
    expect(kept.at(-1)).toBeNull();
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it('drops a refused clear (NOT_OWNER: another app declared since), and its stored copy', () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.replied(null, false);
    d.clearRefused();
    expect(kept).toEqual(['BAR', UNSAVED_CLEAR, null]);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
    // A refusal arriving once this client declared again leaves that declaration as it is.
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.clearRefused();
    expect(kept.at(-1)).toBe('BAR');
    expect(d.current).toBe('BAR');
  });

  it("drops the retry of an unsaved clear once a reply shows a declaration made after it", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.replied(null, false);
    // Another web client declared the rope since (its reply, relayed): the daemon's file now names the rope, so
    // sending the clear again after a restart would remove that one.
    d.replied('ROPE', true);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
  });

  it('drops that retry for a later declaration only once that one was saved, and not for a malformed reply', () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.replied(null, false);
    // No attachment named: not a declaration, so the retry stays.
    d.replied(undefined, true);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1' });
    d.replied(null, false);
    // A later declaration that wasn't saved either: the file may still name the bar, which a daemon restart would
    // restore, so the retry stays, stored (the daemon's owner check keeps it off the rope).
    const before = kept.length;
    d.replied('ROPE', false);
    expect(kept.slice(before)).not.toContain(null);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1' });
    d.replied(null, false);
    // One that was saved replaced the bar in the file: the retry is retired, its stored copy too.
    d.replied('ROPE', true);
    expect(kept.at(-1)).toBeNull();
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
    // As when no file is kept (persisted null), or a reply names no persisted at all.
    for (const persisted of [null, undefined]) {
      d.stepAttachmentSent('BAR');
      d.stepAttachmentRefused();
      d.workoutEnded();
      d.replied(null, false);
      d.replied('ROPE', persisted);
      d.linkDropped(true);
      expect(d.reconnected()).toBeNull();
    }
  });

  it("keeps an unsaved clear past a superseded reply showing a later declaration that wasn't saved", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.replied(null, false);
    d.linkDropped(true);
    d.reconnected();
    // The resend's reply: another app declared after it, and that wasn't saved.
    d.replied('ROPE', false, true);
    expect(kept.at(-1)).toBe(UNSAVED_CLEAR);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1' });
    d.replied('ROPE', true, true);
    expect(kept.at(-1)).toBeNull();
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
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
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
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.replied('BAR', true);
    expect(kept).toEqual(['BAR']);
    d.linkDropped();
    expect(d.reconnected()).toEqual(declare(null));
  });

  it("declares nothing for a refusal of the last step's load that arrives after the workout ended", () => {
    const d = new AccessoryDeclaration();
    expect(d.stepAttachmentSent('BAR')).toBeNull();
    expect(d.workoutEnded()).toBeNull();
    expect(d.stepAttachmentRefused()).toBeNull();
    expect(d.current).toBeNull();
  });

  it('clears a declaration an earlier load of the page left behind, once the daemon link is up', () => {
    const d = new AccessoryDeclaration();
    d.leftBehind();
    expect(d.reconnected()).toEqual(declare(null));
    expect(d.reconnected()).toBeNull();
  });

  it("sends a clear that didn't reach the daemon again when the daemon link is back, once", () => {
    const d = new AccessoryDeclaration();
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    d.workoutEnded();
    d.notSent();
    expect(d.reconnected()).toEqual(declare(null));
    expect(d.reconnected()).toBeNull();
  });

  it("settles a clear only on its own reply (its request id): an earlier clear's success doesn't hide its failed save", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('ROPE');
    d.stepAttachmentRefused();
    const first = d.workoutEnded()!;
    // Before any reply: the bar declared, then cleared again.
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    const second = d.workoutEnded()!;
    expect(second.request).not.toBe(first.request);
    // Replies in the daemon's order. The first clear's success, then the bar's (it names no request): neither
    // settles the second clear.
    d.replied(null, true, false, first.request);
    d.replied('BAR', true, false, null);
    expect(kept.at(-1)).toBe('BAR');
    // The second clear's own reply: its save failed, so the retry is owed, stored, and sent after a daemon link drop.
    d.replied(null, false, false, second.request);
    expect(kept.at(-1)).toBe(UNSAVED_CLEAR);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-1' });
  });

  it("settles a clear on its own saved reply, and on any reply showing a state after it from a daemon naming no request", () => {
    const kept: Array<string | null> = [];
    const d = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-1');
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    const clear = d.workoutEnded()!;
    // Another client's clear (another request id) settles nothing here.
    d.replied(null, true, false, 'mount-9.1');
    expect(kept).toEqual(['BAR']);
    d.replied(null, true, false, clear.request);
    expect(kept).toEqual(['BAR', null]);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
    // A daemon from before request ids names none (undefined): a null reply settles the clear, as before.
    const older = new AccessoryDeclaration((declared) => kept.push(declared), 'mount-2');
    older.stepAttachmentSent('BAR');
    older.stepAttachmentRefused();
    older.workoutEnded();
    older.replied(null, false);
    expect(kept.at(-1)).toBe(UNSAVED_CLEAR);
  });

  it("keeps an earlier mount's unsaved clear apart from a newer declaration, until one is seen saved after it", () => {
    const kept: Array<[string | null, string[] | null]> = [];
    const mount = () => new AccessoryDeclaration((declared, owner) => kept.push([declared, owner]), 'mount-b');
    // Mount B inherited mount A's failed bar clear, then declared the rope.
    const d = mount();
    d.leftBehind('', ['mount-a'], false);
    d.stepAttachmentSent('ROPE');
    expect(d.stepAttachmentRefused()).toEqual({ ...declare('ROPE'), owner: 'mount-b' });
    // Stored with A's unsaved clear kept apart, so a reload still owes it.
    expect(kept.at(-1)).toEqual(['ROPE', ['mount-a']]);
    // The rope's reply, not saved: the daemon's file may still name A's bar, so it stays.
    d.replied('ROPE', false);
    expect(kept.at(-1)).toEqual(['ROPE', ['mount-a']]);
    // The rope cleared: B's clear names B; its save failed, so the file may name A's bar (the rope never saved) or
    // B's rope: both owners are owed, A's retried first.
    const clear = d.workoutEnded()!;
    expect(clear).toEqual({ ...declare(null), owner: 'mount-b' });
    d.replied(null, false, false, clear.request);
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR, ['mount-a', 'mount-b']]);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-a' });

    // The rope seen saved: the file names it now, so A's unsaved clear is retired, its stored copy too.
    kept.length = 0;
    const saved = mount();
    saved.leftBehind('', ['mount-a'], false);
    saved.stepAttachmentSent('ROPE');
    saved.stepAttachmentRefused();
    saved.replied('ROPE', true);
    expect(kept.at(-1)).toEqual(['ROPE', null]);
    const savedClear = saved.workoutEnded()!;
    saved.replied(null, true, false, savedClear.request);
    expect(kept.at(-1)).toEqual([null, null]);
    saved.linkDropped(true);
    expect(saved.reconnected()).toBeNull();
  });

  it("sends an earlier owner's unsaved clear at once when the left-behind declaration's clear is refused", () => {
    // A's bar clear failed to save; B inherited it, declared the rope (not saved) and reloaded. The daemon restarted
    // and restored A's bar from its file (saved, as far as the daemon knows).
    const kept: Array<[string | null, string[] | null]> = [];
    const d = new AccessoryDeclaration((declared, owner) => kept.push([declared, owner]), 'mount-c');
    d.leftBehind('mount-b', ['mount-a'], true);
    d.linkDropped(true);
    const ropeClear = d.reconnected()!;
    expect(ropeClear).toEqual({ ...declare(null), owner: 'mount-b' });
    // Refused for A's bar, held saved: B's clear is dropped, but A's goes out now, naming A.
    const retry = d.clearRefused('mount-b', ropeClear.request, true);
    expect(retry).toEqual({ ...declare(null), owner: 'mount-a' });
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR_PENDING, ['mount-a']]);
    // Its own saved reply settles it.
    d.replied(null, true, false, retry!.request);
    expect(kept.at(-1)).toEqual([null, null]);
    d.linkDropped(true);
    expect(d.reconnected()).toBeNull();
    // A refusal of that resend itself, with the held declaration saved, drops it as before.
    const e = new AccessoryDeclaration(() => {}, 'mount-c');
    e.leftBehind('mount-b', ['mount-a'], true);
    const first = e.reconnected()!;
    const again = e.clearRefused('mount-b', first.request, true)!;
    expect(e.clearRefused('mount-a', again.request, true)).toBeNull();
    e.linkDropped(true);
    expect(e.reconnected()).toBeNull();
  });

  it("takes a saved declaration's reply as what the file names, even with this client's clear of it in flight", () => {
    const kept: Array<[string | null, string[] | null]> = [];
    const mount = () => new AccessoryDeclaration((declared, owners) => kept.push([declared, owners]), 'mount-b');
    // B inherited A's failed bar clear, declared the rope, and cleared it before the rope's reply came.
    const d = mount();
    d.leftBehind('', ['mount-a'], false);
    d.stepAttachmentSent('ROPE');
    d.stepAttachmentRefused();
    const clear = d.workoutEnded()!;
    // The rope's reply (it names no request): saved, so the file names the rope now, not A's bar.
    d.replied('ROPE', true, false, null);
    // B's clear, not saved: the file still names B's rope, so B's clear is owed, and A's isn't.
    d.replied(null, false, false, clear.request);
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR, ['mount-b']]);
    d.linkDropped(true);
    const retry = d.reconnected()!;
    expect(retry).toEqual({ ...declare(null), owner: 'mount-b' });
    // The restart restored B's rope: B's clear removes it, saved.
    d.replied(null, true, false, retry.request);
    expect(kept.at(-1)).toEqual([null, null]);

    // The rope's reply lost: the file may name A's bar or B's rope, so both are owed, sent in turn. A refusal with the
    // declaration held saved rules that owner out and sends the next.
    const e = mount();
    e.leftBehind('', ['mount-a'], false);
    e.stepAttachmentSent('ROPE');
    e.stepAttachmentRefused();
    const lostClear = e.workoutEnded()!;
    e.replied(null, false, false, lostClear.request);
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR, ['mount-a', 'mount-b']]);
    e.linkDropped(true);
    const first = e.reconnected()!;
    expect(first).toEqual({ ...declare(null), owner: 'mount-a' });
    const second = e.clearRefused('mount-a', first.request, true)!;
    expect(second).toEqual({ ...declare(null), owner: 'mount-b' });
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR_PENDING, ['mount-b']]);
    e.replied(null, true, false, second.request);
    expect(kept.at(-1)).toEqual([null, null]);
    // Refused with the declaration held unsaved: kept, and nothing more is sent until the next daemon link drop.
    const f = mount();
    f.leftBehind('', ['mount-a', 'mount-b'], false);
    f.linkDropped(true);
    const tried = f.reconnected()!;
    expect(f.clearRefused('mount-a', tried.request, false)).toBeNull();
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR, ['mount-a', 'mount-b']]);
  });

  it("keeps a taken-over declaration's clear owed when this client declares before that clear went out", () => {
    const kept: Array<[string | null, string[] | null]> = [];
    const mount = () => new AccessoryDeclaration((declared, owners) => kept.push([declared, owners]), 'mount-b');
    // B took over A's declaration while the daemon link was down: A's clear is queued, not sent.
    const d = mount();
    d.leftBehind('mount-a');
    d.stepAttachmentSent('BAR');
    expect(d.stepAttachmentRefused()).toEqual({ ...declare('BAR'), owner: 'mount-b' });
    // The bar replaces A's declaration on the daemon, but only once saved does the file stop naming A's.
    expect(kept.at(-1)).toEqual(['BAR', ['mount-a']]);
    d.replied('BAR', false);
    const clear = d.workoutEnded()!;
    expect(clear).toEqual({ ...declare(null), owner: 'mount-b' });
    d.replied(null, false, false, clear.request);
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR, ['mount-a', 'mount-b']]);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-a' });
    // The bar seen saved: A's is off the file.
    const e = mount();
    e.leftBehind('mount-a');
    e.stepAttachmentSent('BAR');
    e.stepAttachmentRefused();
    e.replied('BAR', true);
    expect(kept.at(-1)).toEqual(['BAR', null]);
  });

  it("doesn't rule out a clear still in flight on a reply to a write made before it landed", () => {
    const kept: Array<[string | null, string[] | null]> = [];
    const d = new AccessoryDeclaration((declared, owners) => kept.push([declared, owners]), 'mount-1');
    d.stepAttachmentSent('ROPE');
    d.stepAttachmentRefused();
    const first = d.workoutEnded()!;
    // Declared again before that clear's reply: its owner is owed until the file is seen past it.
    d.stepAttachmentSent('BAR');
    d.stepAttachmentRefused();
    expect(kept.at(-1)).toEqual(['BAR', ['mount-1']]);
    // Another app's write, saved, landed before that clear: it says nothing about what the clear left.
    d.replied('HANDLES', true, false, null);
    expect(kept.at(-1)).toEqual(['BAR', ['mount-1']]);
    // Nor does another mount's clear, saved, with a later count: only this mount's own clears are in its order.
    d.replied(null, true, false, 'mount-9.5');
    expect(kept.at(-1)).toEqual(['BAR', ['mount-1']]);
    // That clear's own reply, not saved: still owed. Then the bar saved: the file names the bar.
    d.replied(null, false, true, first.request);
    expect(kept.at(-1)).toEqual(['BAR', ['mount-1']]);
    d.replied('BAR', true);
    expect(kept.at(-1)).toEqual(['BAR', null]);
    // A clear that never reached the daemon (LINK_LOST) stops being awaited once a later clear of this mount's is
    // answered: replies come in order, so its own never comes.
    const lost = new AccessoryDeclaration((declared, owners) => kept.push([declared, owners]), 'mount-3');
    lost.stepAttachmentSent('ROPE');
    lost.stepAttachmentRefused();
    lost.replied('ROPE', true);
    lost.workoutEnded();
    lost.notSent();
    lost.stepAttachmentSent('BAR');
    lost.stepAttachmentRefused();
    expect(kept.at(-1)).toEqual(['BAR', ['mount-3']]);
    lost.replied('BAR', true);
    expect(kept.at(-1)).toEqual(['BAR', ['mount-3']]);
    const later = lost.workoutEnded()!;
    lost.replied(null, true, false, later.request);
    expect(kept.at(-1)).toEqual([null, null]);
    // Its refusal with the declaration held saved rules it out too.
    const e = new AccessoryDeclaration((declared, owners) => kept.push([declared, owners]), 'mount-2');
    e.stepAttachmentSent('ROPE');
    e.stepAttachmentRefused();
    const refused = e.workoutEnded()!;
    e.stepAttachmentSent('BAR');
    e.stepAttachmentRefused();
    expect(e.clearRefused('mount-2', refused.request, true)).toBeNull();
    expect(kept.at(-1)).toEqual(['BAR', null]);
  });

  it('stores a resend going out as pending, which a reload sends again on the same daemon link', () => {
    const kept: Array<[string | null, string[] | null]> = [];
    const mount = (id: string) => new AccessoryDeclaration((declared, owners) => kept.push([declared, owners]), id);
    // The daemon restored B's rope and refused A's clear, with the rope saved: B's clear is stored pending before it
    // goes out.
    const d = mount('mount-c');
    d.leftBehind('', ['mount-a', 'mount-b'], false);
    d.linkDropped(true);
    const first = d.reconnected()!;
    expect(first).toEqual({ ...declare(null), owner: 'mount-a' });
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR_PENDING, ['mount-a', 'mount-b']]);
    const second = d.clearRefused('mount-a', first.request, true)!;
    expect(second).toEqual({ ...declare(null), owner: 'mount-b' });
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR_PENDING, ['mount-b']]);
    // A reload before its reply: the next mount sends it once the link is up, with no link drop seen.
    const reloaded = mount('mount-d');
    reloaded.leftBehind('', ['mount-b'], false, true);
    const resent = reloaded.reconnected()!;
    expect(resent).toEqual({ ...declare(null), owner: 'mount-b' });
    // Not pending: it waits for a daemon link drop, as before.
    const waiting = mount('mount-e');
    waiting.leftBehind('', ['mount-b'], false, false);
    expect(waiting.reconnected()).toBeNull();
    // Its reply that it couldn't be saved: stored as an unsaved clear again, which a reload sends only on another link.
    reloaded.replied(null, false, false, resent.request);
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR, ['mount-b']]);
    // So is a refusal with the declaration held unsaved; with it saved and none left, nothing is owed.
    const f = mount('mount-f');
    f.leftBehind('', ['mount-b'], false, true);
    const tried = f.reconnected()!;
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR_PENDING, ['mount-b']]);
    expect(f.clearRefused('mount-b', tried.request, false)).toBeNull();
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR, ['mount-b']]);
    const g = mount('mount-g');
    g.leftBehind('', ['mount-b'], false, true);
    const last = g.reconnected()!;
    expect(g.clearRefused('mount-b', last.request, true)).toBeNull();
    expect(kept.at(-1)).toEqual([null, null]);
    // Pending with nothing owed (no owners kept) sends nothing.
    const h = mount('mount-h');
    h.leftBehind('', null, false, true);
    expect(h.reconnected()).toBeNull();
  });

  it('with a declaration and an unsaved clear both left behind, clears the declaration first, naming its owner', () => {
    const kept: Array<[string | null, string[] | null]> = [];
    const d = new AccessoryDeclaration((declared, owner) => kept.push([declared, owner]), 'mount-c');
    d.leftBehind('mount-b', ['mount-a'], true);
    const clear = d.reconnected()!;
    expect(clear).toEqual({ ...declare(null), owner: 'mount-b' });
    // Not saved: the file may name A's or B's declaration, so both are owed, A's sent first after a daemon link drop.
    d.replied(null, false, false, clear.request);
    expect(kept.at(-1)).toEqual([UNSAVED_CLEAR, ['mount-a', 'mount-b']]);
    d.linkDropped(true);
    expect(d.reconnected()).toEqual({ ...declare(null), owner: 'mount-a' });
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
    expect(expectAccessoryMessage(null, 'mount-1', 'mount-1.4')).toEqual({
      type: 'expect_accessory',
      accessory: null,
      owner: 'mount-1',
      request: 'mount-1.4',
    });
    expect(expectAccessoryMessage('BAR', 'mount-1')).toEqual({
      type: 'expect_accessory',
      accessory: 'BAR',
      owner: 'mount-1',
    });
  });
});

describe('accessoryPendingNotice', () => {
  it("names the attachment of this client's step, not a cutout", () => {
    expect(accessoryPendingNotice('ANKLE_STRAPS', true)).toBe(
      "The button didn't turn the weight on: this step's attachment (ankle straps) isn't set yet. Set it first."
    );
    expect(accessoryPendingNotice('PILATES_LOOPS', true)).toBe(
      "The button didn't turn the weight on: this step's attachment (pilates loops) isn't set yet. Set it first."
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

  it('shows a held OFF_TONAL_STEP press as a notice: the kiosk shows a move done off the Tonal', () => {
    expect(heldButtonEngageNotice({ reason: 'OFF_TONAL_STEP', message: 'Refused' }, null)).toBe(OFF_TONAL_STEP_NOTICE);
    expect(heldButtonEngageNotice({ reason: 'OFF_TONAL_STEP' }, 'HANDLES')).toBe(OFF_TONAL_STEP_NOTICE);
  });

  it("leaves a held press whose disengage the daemon couldn't confirm to the cutout banner (the weight may be on)", () => {
    for (const held of ['OFF_TONAL_STEP', 'STEP_LOAD_PENDING', 'ACCESSORY_PENDING']) {
      expect(
        heldButtonEngageNotice({ reason: 'HELD_PRESS_NOT_CONFIRMED_OFF', held_reason: held, message: 'may still be on' } as never, 'HANDLES')
      ).toBeNull();
    }
  });

  it('shows a held MODE_SWITCH_IN_PROGRESS press as a notice of its own, not the daemon\'s log message', () => {
    expect(
      heldButtonEngageNotice(
        { reason: 'MODE_SWITCH_IN_PROGRESS', message: 'Refused: mode switch to Custom in progress; …' },
        'BAR'
      )
    ).toBe(MODE_SWITCH_IN_PROGRESS_NOTICE);
    expect(heldButtonEngageNotice({ reason: 'MODE_SWITCH_IN_PROGRESS' }, null)).toBe(MODE_SWITCH_IN_PROGRESS_NOTICE);
  });

  it('leaves real cutouts to the cutout banner', () => {
    for (const reason of ['BAR_TILT_CUTOUT', 'SAFETY_CUTOUT', 'INACTIVITY_CUTOUT', 'UNCOMMANDED_HARDWARE_ENGAGE', undefined]) {
      expect(heldButtonEngageNotice({ reason, message: 'cut' }, 'BAR')).toBeNull();
    }
  });
});

describe('declarationRequestOf', () => {
  it("reads a short string request id, and '' for none or anything else", () => {
    expect(declarationRequestOf({ request: 'mount-1.2' })).toBe('mount-1.2');
    expect(declarationRequestOf({ request: 'x'.repeat(64) })).toBe('x'.repeat(64));
    expect(declarationRequestOf({ request: 'x'.repeat(65) })).toBe('');
    expect(declarationRequestOf({ request: 7 })).toBe('');
    expect(declarationRequestOf({})).toBe('');
  });
});

describe('declarationOwnerOf', () => {
  it('takes a short string owner, and reads anything else as naming none', () => {
    expect(declarationOwnerOf({ owner: 'mount-1' })).toBe('mount-1');
    expect(declarationOwnerOf({ owner: 'x'.repeat(64) })).toBe('x'.repeat(64));
    expect(declarationOwnerOf({ owner: 'x'.repeat(65) })).toBe('');
    expect(declarationOwnerOf({ owner: 7 })).toBe('');
    expect(declarationOwnerOf({})).toBe('');
  });
});

describe('expectedAccessoryOf', () => {
  it('normalizes a known attachment as the daemon does, and takes null as a clear', () => {
    expect(expectedAccessoryOf({ accessory: 'BAR' })).toBe('BAR');
    expect(expectedAccessoryOf({ accessory: ' ankle_straps ' })).toBe('ANKLE_STRAPS');
    expect(expectedAccessoryOf({ accessory: ' pilates_loops ' })).toBe('PILATES_LOOPS');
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
