import type { AccessoryType } from '../types';
import { isAccessoryType } from './accessories';
import { accessoryLabel } from './accessoryLabels';

// The attachment this client declares to the daemon on server-app (the home-server setup), where a step's refused
// attachment loads only once the weight is off (OwedStepLoad), and not at all once that is dropped. While a
// declaration differs from the motor's active attachment, the daemon holds a Smart Handle / Bar press that would
// engage (`expect_accessory`, DECISIONS section 8), so the lifter can't start the step on the old attachment by
// button (on a HANDLES -> BAR step, with the bar-tilt cutout disarmed). A kiosk that serves the page holds step loads
// and declares them itself, so this is used only where step loads go out as flagged `set_accessory` / `set_weight`.

/** The safety_event reason for a Smart Handle / Bar engage the daemon held for a declared attachment. */
export const ACCESSORY_PENDING = 'ACCESSORY_PENDING';
/** The safety_event reason for a Smart Handle / Bar engage the daemon held while a kiosk's step load waits. */
export const STEP_LOAD_PENDING = 'STEP_LOAD_PENDING';

/**
 * Whether a `daemon_status` reading connected with daemon link id [next] shows that the server's daemon link dropped
 * since this client last saw it up with id [previous] (null: not seen up since this client's start or the last drop it
 * saw), while this client's own socket was down: a daemon restart it missed, say, or a `server-app` restart (each link
 * gets a new id). A server that sends no id (a kiosk serving the page) shows none.
 */
export function missedDaemonLinkDrop(previous: string | null, next: unknown): boolean {
  return typeof next === 'string' && previous !== null && next !== previous;
}

/**
 * Whether a change of the shared session clears this client's declaration ([AccessoryDeclaration.workoutEnded]): the
 * workout [previous] ended with none after it ([next]), finished on another device. Not one replaced by another
 * workout (that can be this client's own start, whose first refused step may be declared already), and not one this
 * client's own finish ended ([finishedHere], noted before that finish goes out): that finish clears the declaration
 * itself, and may then ask for the exercise's own attachment, or the lifter moved on meanwhile (an exercise picked
 * while it was out, whose refused attachment is declared). Either way what is declared then is owed by what is shown,
 * however late that session update comes.
 */
export function sessionEndClearsDeclaration(
  previous: string | null | undefined,
  next: string | null | undefined,
  finishedHere: string | null
): boolean {
  return Boolean(previous) && !next && previous !== finishedHere;
}

/**
 * The `expect_accessory` message declaring [accessory] (null clears the declaration), naming [owner]: the owner id of
 * the declaration it makes or clears ('' names none). The daemon clears only a declaration made under that owner, so
 * a clear left over from an older one can't remove a newer one (section 7).
 * [request]: a clear's own id ('' none), which a `NOT_OWNER` refusal of it echoes.
 */
export function expectAccessoryMessage(
  accessory: AccessoryType | null,
  owner = '',
  request = ''
): Record<string, unknown> {
  const message: Record<string, unknown> = { type: 'expect_accessory', accessory };
  if (owner) message.owner = owner;
  if (request) message.request = request;
  return message;
}

/**
 * What [AccessoryDeclaration] tells its storage: a declaration it made, null once nothing is owed, or
 * [UNSAVED_CLEAR] once only a clear whose removal from the daemon's file isn't known is owed (answered
 * `NOT_PERSISTED`, or followed or refused by a declaration that wasn't saved), so a reload still sends it again after
 * the next daemon link drop. With each, the owner such an unsaved clear names (null when none is owed): kept apart
 * from the declaration, so a newer declaration doesn't drop it.
 */
export const UNSAVED_CLEAR = 'unsaved-clear';
export type PersistedDeclaration = AccessoryType | typeof UNSAVED_CLEAR | null;

/**
 * What this client has declared, and when it clears it. Each method returns the `expect_accessory` message to send,
 * or null when nothing changes. The client only ever clears a declaration it made itself (or one an earlier mount of
 * this tab left behind); the daemon keeps one declaration for every app (the kiosk's direct link included), so the
 * last one sent wins. A clear names this client's owner id, and the daemon refuses it (NOT_OWNER, [clearRefused]) when
 * another app declared since, the kiosk included (a daemon older than that still clears whatever is held).
 */
export class AccessoryDeclaration {
  /** This client's declaration, or null when it holds none. */
  private declared: AccessoryType | null = null;
  /** The attachment of the step's load this client sent last (step-load refusals name no request: one answers the last). */
  private lastStepAttachment: AccessoryType | null = null;
  /** Whether the current declaration or clear may not have reached the daemon: sent again on [reconnected]. */
  private unsent = false;
  /** Whether a declaration or clear went out that no relayed reply has confirmed yet (see [linkDropped]). */
  private unconfirmed = false;
  /**
   * Whether a clear of the declaration [clearOwner] made is owed (sent or not) that no reply settled yet: this
   * client's own after the workout ended, or one an earlier mount left behind ([leftBehind]).
   */
  private clearOwed = false;
  /**
   * Whether the daemon's file may still name a declaration a clear removed, which a daemon restart would bring back:
   * that clear was answered `persisted: false` (`NOT_PERSISTED`), or superseded or refused (`NOT_OWNER`) by a
   * declaration that wasn't saved. Sent again, naming [unsavedClearOwner], after the server's daemon link drops
   * ([linkDropped]), which is how a daemon restart shows here, until a reply shows a declaration or clear saved after
   * it ([replied]) or the daemon refuses it with the declaration it holds saved ([clearRefused]).
   */
  private unsavedClear = false;
  /**
   * The owner of the declaration an unsaved clear removed, which its retry names: kept apart from [clearOwner], so a
   * newer declaration of this client's (another owner's, after taking over an earlier mount's unsaved clear) doesn't
   * replace it. Further unsaved clears keep it: a declaration made after it that was seen saved retires it first.
   */
  private unsavedClearOwner = '';
  /** The owner id a clear names: this mount's, or an earlier mount's whose declaration it took over ([leftBehind]). */
  private clearOwner: string;
  /** The owner and request id of the last clear sent ([clearMessage]): only that clear's own reply settles it. */
  private sentClearOwner = '';
  private clearRequest = '';
  private clearSeq = 0;

  /**
   * [persist] is told each declaration this client makes, [UNSAVED_CLEAR] once only an unsaved clear is owed, and
   * null once nothing is, with the owner an unsaved clear names (null: none owed), so a page reloaded (or remounted)
   * while holding one, or while its clear isn't settled yet, still owes that clear the next time it mounts
   * ([leftBehind]). [ownerId]: this mount's owner id, named in every message it sends ([expectAccessoryMessage]).
   */
  constructor(
    private readonly persist: (declared: PersistedDeclaration, unsavedClearOwner: string | null) => void = () => {},
    private readonly ownerId = ''
  ) {
    this.clearOwner = ownerId;
  }

  /** The attachment this client declares, or null. */
  get current(): AccessoryType | null {
    return this.declared;
  }

  /**
   * An earlier mount, owner [owner], held a declaration when it went away (a reload, or a remount such as Lock Now),
   * or had cleared it with no reply settling that yet ([held]): the step that owed it isn't shown any more, so it is
   * cleared, naming [owner], once the server's daemon link reads connected ([reconnected]). [unsavedClearOwner]: that
   * mount also owed an unsaved clear (answered `NOT_PERSISTED`, or followed or refused by a declaration answered
   * `persisted: false`) naming that owner, which is sent again only after a daemon link drop ([linkDropped]), as
   * before. With no [owner] kept (a page from before owner ids, whose declaration named none), the clear names this
   * mount's own, as `server-app` forwards no clear naming none: the daemon then refuses it (`NOT_OWNER`) and that
   * declaration stays held until an app declares again, which fails safe.
   */
  leftBehind(owner = '', unsavedClearOwner: string | null = null, held = unsavedClearOwner === null): void {
    if (this.declared !== null) return;
    if (held) {
      this.clearOwner = owner || this.ownerId;
      this.clearOwed = true;
      this.unsent = true;
    }
    if (unsavedClearOwner !== null) {
      this.unsavedClear = true;
      this.unsavedClearOwner = unsavedClearOwner || owner || this.ownerId;
    }
  }

  /**
   * A step's attachment is going out ([accessory], flagged). A declaration this client holds moves to it at once, so
   * the hold stays on until that one is on the motor: the daemon holds a press only while the declared attachment
   * isn't its own active one, so declaring one already on holds nothing. With no declaration held, only a refusal of
   * this load declares it ([stepAttachmentRefused]). Telemetry never clears a declaration: the motor attachment the
   * browser sees can be another device's (a paired kiosk's frames), not the daemon's.
   */
  stepAttachmentSent(accessory: AccessoryType): Record<string, unknown> | null {
    this.lastStepAttachment = accessory;
    return this.declared === null ? null : this.declare(accessory);
  }

  /**
   * The step's attachment this client sent last was refused (the weight on, or the motor link down): it isn't on the
   * motor until the weight is off (when an owed one goes out, OwedStepLoad) or someone sets it, so it is declared,
   * and held until the step changes, the lifter picks an attachment or the workout ends; once it is on the motor the
   * daemon holds nothing for it.
   */
  stepAttachmentRefused(): Record<string, unknown> | null {
    const owed = this.lastStepAttachment;
    return owed === null ? null : this.declare(owed);
  }

  /**
   * The lifter picked [accessory] themselves: a declaration this client holds moves to the pick, so the hold is for
   * the attachment the lifter is setting up (and holds nothing once it is on the motor). None held: nothing is sent.
   */
  lifterPicked(accessory: AccessoryType): Record<string, unknown> | null {
    return this.declared === null ? null : this.declare(accessory);
  }

  /**
   * The workout ended: what it owed is no longer shown, so the declaration is cleared, and a refusal arriving after
   * this no longer declares its last step's attachment ([stepAttachmentRefused]; step-load refusals name no request, so one is
   * taken for a load sent after this, such as the exercise's own attachment on leaving a routine).
   */
  workoutEnded(): Record<string, unknown> | null {
    this.lastStepAttachment = null;
    return this.declared === null ? null : this.clear();
  }

  /**
   * The last message this gave didn't reach the daemon: this client's socket was closed, or the server had no daemon
   * link to forward it on. It goes out again on [reconnected], a clear included.
   */
  notSent(): void {
    this.unsent = true;
  }

  /**
   * The daemon relayed a reply to a declaration ([expected]: the declaration it now holds; [persisted]: false when
   * saving it failed; [superseded]: another declaration landed after the one answered; [request]: the request id of
   * the clear it answers, null for a message naming none, undefined from a daemon that names none).
   *
   * While this client holds a declaration, a reply showing it confirms it; one showing it saved (not superseded, so
   * the file names it now) also retires an unsaved clear still owed, as nothing a daemon restart restores needs it.
   *
   * With none held, a clear of this client's in flight is settled only by that clear's own reply (its [request]):
   * another one's (an earlier clear of this client's, another app's) shows a state before or after it, so it settles
   * nothing. From a daemon that names no request, any reply showing a state after the clear settles it: a null one, or
   * a superseded one showing another declaration (another app declared after this clear, so that one is theirs to
   * clear). Settled, the stored declaration goes ([persist] null). A null reply with `persisted: false`
   * (`NOT_PERSISTED`) means the daemon's file may still name what the clear removed: a reload or a drop of this
   * client's own socket can't change that, so it is sent again only after the server's daemon link drops
   * ([linkDropped]); so is one settled by a superseded reply showing a declaration that wasn't saved (whether the clear
   * saved is unknown). Either is owed until a reply shows a declaration or clear saved after it (replies arrive in the
   * daemon's order; `persisted` not false): the file then names that one. One that wasn't saved may have left the file
   * naming what the clear removed, so the resend stays owed (the daemon refuses it while that newer one is held). It is
   * kept stored ([persist] [UNSAVED_CLEAR]), so a reload still owes it ([leftBehind]).
   */
  replied(expected: unknown, persisted?: unknown, superseded?: unknown, request?: unknown): void {
    if (this.declared !== null) {
      if (expected !== this.declared) return;
      this.unconfirmed = false;
      if (this.unsavedClear && superseded !== true && persisted !== false) {
        this.unsavedClear = false;
        this.save(this.declared);
      }
      return;
    }
    // No clear of this client's in flight and no unsaved clear owed (none sent, or only a plain clear an earlier
    // mount left behind, not sent yet; or a mount whose check for one hasn't finished): a reply can't be answering it
    // and settles nothing, so the stored declaration (maybe that earlier mount's, with the daemon link its clear
    // failed on) stays as it is.
    if (!this.unconfirmed && !this.unsavedClear) return;
    // A clear in flight is settled only by its own reply, from a daemon that names the request each reply answers.
    if (this.unconfirmed && request !== undefined && request !== this.clearRequest) return;
    const unsavedClear = this.unsavedClear;
    let next: boolean;
    if (expected === null) {
      next = persisted === false;
    } else if (isAccessoryType(expected)) {
      // A declaration held after a clear the daemon couldn't save retires that unsaved clear only once it was saved
      // itself (or no file is kept): one that wasn't saved either may have left the file naming what the clear
      // removed, which a daemon restart would restore, so the retry stays (the daemon's owner check keeps it off
      // that newer declaration). So does a superseded reply to a clear of this client's in flight (with none in flight,
      // one gets here only owing an unsaved clear) showing a later declaration that wasn't saved: a clear landed first,
      // but whether it saved is unknown, so it is owed as one that didn't. A reply not superseded answers another app's
      // declaration, made before this client's clear landed: that clear's own reply settles it.
      next = (unsavedClear || superseded === true) && persisted === false;
      if (superseded !== true) {
        this.unsavedClear = next;
        // With none of this client's in flight or owed, the stored unsaved clear goes too, so a reload doesn't send
        // it again.
        if (unsavedClear && !next && !this.unconfirmed && !this.clearOwed) this.save(null);
        return;
      }
    } else {
      return;
    }
    // The first unsaved clear names the owner of the clear answered; a later one keeps the earlier one's (the
    // declaration between them wasn't seen saved, or it would have retired it, so the file may still name that one).
    if (next && !unsavedClear) this.unsavedClearOwner = this.sentClearOwner;
    this.unsavedClear = next;
    if (this.unconfirmed || !this.clearOwed) {
      this.unconfirmed = false;
      this.clearOwed = false;
    }
    if (!this.clearOwed) this.save(this.unsavedClear ? UNSAVED_CLEAR : null);
  }

  /**
   * The daemon refused a clear (`NOT_OWNER`): another app declared after the declaration it clears (any app's, the
   * kiosk's included), so that newer one is its owner's to clear. Nothing is owed any more, the stored declaration
   * included: the clear is dropped, never sent again. Unless [persisted] is false: that newer declaration wasn't
   * saved, so the daemon's file may still name the one this clear removes, which a daemon restart would restore; the
   * clear is then owed as an unsaved one (sent again after a daemon link drop, and kept stored), until a declaration
   * is seen saved or the daemon refuses it with the newer one saved. [owner]: the refused clear's owner, from the
   * daemon's reply (relayed to every client); another one's refusal is ignored. [request]: the refused clear's request
   * id: one naming an older clear (refused after this client declared and cleared again) is ignored, so the newer
   * clear is still owed. A refusal naming none (from a daemon that names no request) is taken as this one's.
   * Returns the message to send now, or null: when the refused clear was of a declaration left behind ([leftBehind]
   * held) while an unsaved clear naming another owner is owed too, that one stays owed and goes out at once. The daemon
   * may hold exactly what it removes (restored from its file by the restart that came before), and a refusal of
   * another owner's clear says nothing about that: only its own reply or refusal settles it.
   */
  clearRefused(owner?: unknown, request?: unknown, persisted?: unknown): Record<string, unknown> | null {
    if (owner !== undefined && owner !== this.sentClearOwner) return null;
    if (request !== undefined && request !== this.clearRequest) return null;
    if (this.declared !== null) return null;
    if (this.clearOwed && this.unsavedClear && this.unsavedClearOwner !== this.sentClearOwner) {
      this.clearOwed = false;
      this.unsent = false;
      this.unconfirmed = true;
      this.save(UNSAVED_CLEAR);
      return this.clearMessage(this.unsavedClearOwner);
    }
    // Owed again only if it still was (in flight or unsaved): one a reply settled already stays settled.
    const owed = this.unconfirmed || this.unsavedClear;
    const next = owed && persisted === false;
    if (next && !this.unsavedClear) this.unsavedClearOwner = this.sentClearOwner;
    this.unsent = false;
    this.unconfirmed = false;
    this.clearOwed = false;
    this.unsavedClear = next;
    this.save(this.unsavedClear ? UNSAVED_CLEAR : null);
    return null;
  }

  /**
   * This client's socket closed, or ([daemonLink]) the server's daemon link went down: a declaration or clear that
   * went out and was never confirmed ([replied]) may have been lost on the way, so it goes out again on
   * [reconnected]. After a daemon link drop (the daemon may have restarted and reloaded its file), so does a clear the
   * daemon couldn't save, until a later declaration is seen saved ([replied]) or the daemon refuses it with the
   * declaration it holds saved ([clearRefused]).
   */
  linkDropped(daemonLink = false): void {
    if (this.unconfirmed || (daemonLink && this.unsavedClear)) this.unsent = true;
  }

  /**
   * The server's link to the daemon is up (the server says so on this client's every connect, and again when its
   * daemon link comes back): a declaration still held goes out again, as the server forwards none while its daemon
   * link is down, and so does a clear that didn't reach the daemon or that it couldn't save ([linkDropped]): an owed
   * clear first, naming its declaration's owner, else the unsaved one, naming the owner of what it removed.
   */
  reconnected(): Record<string, unknown> | null {
    const unsent = this.unsent;
    this.unsent = false;
    if (this.declared !== null) {
      this.unconfirmed = true;
      return expectAccessoryMessage(this.declared, this.ownerId);
    }
    if (!unsent) return null;
    this.unconfirmed = true;
    return this.clearMessage(this.clearOwed || !this.unsavedClear ? this.clearOwner : this.unsavedClearOwner);
  }

  private declare(accessory: AccessoryType): Record<string, unknown> | null {
    if (this.declared === accessory) return null;
    this.declared = accessory;
    this.unconfirmed = true;
    this.clearOwed = false;
    this.clearOwner = this.ownerId;
    this.save(accessory);
    return expectAccessoryMessage(accessory, this.ownerId);
  }

  /** The stored declaration stays until a reply settles this clear ([replied]), so a reload before then resends it. */
  private clear(): Record<string, unknown> {
    this.declared = null;
    this.unconfirmed = true;
    this.clearOwed = true;
    return this.clearMessage(this.clearOwner);
  }

  /** Tells [persist] [declared], with the owner of an unsaved clear still owed. */
  private save(declared: PersistedDeclaration): void {
    this.persist(declared, this.unsavedClear ? this.unsavedClearOwner : null);
  }

  /**
   * A clear naming [owner], with a request id of its own: this mount's owner id (so another mount's, under an owner
   * taken over from it, never matches) and a count.
   */
  private clearMessage(owner: string): Record<string, unknown> {
    this.clearSeq += 1;
    this.clearRequest = `${this.ownerId || 'mount'}.${this.clearSeq}`;
    this.sentClearOwner = owner;
    return expectAccessoryMessage(null, owner, this.clearRequest);
  }
}

/**
 * What to tell the lifter when the daemon held a Smart Handle / Bar engage (`safety_event` ACCESSORY_PENDING,
 * [expected]: the declared attachment). Not a cutout: the weight was off and stays off, and nothing was cut.
 * [ownStep]: this client declared it, so it is the attachment of the step shown here; otherwise another app's (the
 * kiosk's, another browser's) and named as the attachment the motor waits for.
 */
export function accessoryPendingNotice(expected: unknown, ownStep: boolean): string {
  const name = isAccessoryType(expected) ? accessoryLabel(expected).toLowerCase() : null;
  if (ownStep && name) {
    return `The button didn't turn the weight on: this step's attachment (${name}) isn't set yet. Set it first.`;
  }
  return name
    ? `The button didn't turn the weight on: the ${name} attachment isn't set yet. Set it first.`
    : "The button didn't turn the weight on: the step's attachment isn't set yet. Set it first.";
}

/** Said for a STEP_LOAD_PENDING hold that carries no message of its own. */
export const STEP_LOAD_PENDING_FALLBACK =
  "The button didn't turn the weight on: the next step's weight loads once this set is logged.";

/**
 * What to tell the lifter about a `safety_event` that is a Smart Handle / Bar engage the daemon held rather than a
 * cutout (the weight was off and stays off, nothing was cut), or null for any other reason (a real cutout).
 * ACCESSORY_PENDING: [accessoryPendingNotice], [ownDeclaration] being the attachment this client declares.
 * STEP_LOAD_PENDING: the daemon's own message.
 */
export function heldButtonEngageNotice(
  msg: { reason?: unknown; expected_accessory?: unknown; message?: unknown },
  ownDeclaration: AccessoryType | null
): string | null {
  if (msg.reason === ACCESSORY_PENDING) {
    const ownStep = ownDeclaration !== null && msg.expected_accessory === ownDeclaration;
    return accessoryPendingNotice(msg.expected_accessory, ownStep);
  }
  if (msg.reason === STEP_LOAD_PENDING) {
    return typeof msg.message === 'string' && msg.message.trim() ? msg.message : STEP_LOAD_PENDING_FALLBACK;
  }
  return null;
}
