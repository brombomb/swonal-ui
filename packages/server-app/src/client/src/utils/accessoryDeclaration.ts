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

/** The `expect_accessory` message declaring [accessory] (null clears the declaration). */
export function expectAccessoryMessage(accessory: AccessoryType | null): Record<string, unknown> {
  return { type: 'expect_accessory', accessory };
}

/**
 * What this client has declared, and when it clears it. Each method returns the `expect_accessory` message to send,
 * or null when nothing changes. The client only ever clears a declaration it made itself and still holds; the daemon
 * keeps one declaration for every app (the kiosk's direct link included), so the last one sent wins, and a clear from
 * this client also clears a declaration another app made since.
 */
export class AccessoryDeclaration {
  /** This client's declaration, or null when it holds none. */
  private declared: AccessoryType | null = null;
  /** The attachment on the motor when [declared] was made (or by the first live frame after it), else null. */
  private activeAtDeclare: AccessoryType | null = null;
  /** The attachment of the step's load this client sent last (refusals name no request: one answers the last). */
  private lastStepAttachment: AccessoryType | null = null;
  /** The lifter's own attachment pick, until telemetry shows it on the motor or a step's load replaces it. */
  private lifterPick: AccessoryType | null = null;
  /** Whether the current declaration or clear may not have reached the daemon: sent again on [reconnected]. */
  private unsent = false;
  /** Whether a declaration or clear went out that no relayed reply has confirmed yet (see [linkDropped]). */
  private unconfirmed = false;
  /**
   * Whether this client's last clear was answered `persisted: false` (`NOT_PERSISTED`): the daemon holds nothing now,
   * but its file still names the declaration that clear removed, and a daemon restart would bring it back. Sent again
   * after the server's daemon link drops ([linkDropped]), which is how a daemon restart shows here, until a reply
   * shows a declaration held after it ([replied]).
   */
  private unsavedClear = false;

  /**
   * [persist] is told each declaration this client makes, and null once a reply settles a clear of it ([replied]), so
   * a page reloaded (or remounted) while holding one, or while its clear isn't settled yet, clears it the next time it
   * mounts ([leftBehind]).
   */
  constructor(private readonly persist: (declared: AccessoryType | null) => void = () => {}) {}

  /** The attachment this client declares, or null. */
  get current(): AccessoryType | null {
    return this.declared;
  }

  /**
   * An earlier mount held a declaration when it went away (a reload, or a remount such as Lock Now), or had cleared
   * it with no reply settling that yet. The step that owed it isn't shown any more, so it is cleared once the server's
   * daemon link reads connected ([reconnected]).
   */
  leftBehind(): void {
    if (this.declared === null) this.unsent = true;
  }

  /**
   * A step's attachment is going out ([accessory], flagged). [active]: the attachment on the motor by the last live
   * frame, or null when unknown. It replaces the lifter's pick. A declaration this client holds is for an attachment
   * the motor doesn't have yet: with the step's attachment already active it is cleared, and a step owing another
   * attachment is declared at once, so the hold stays on until that one lands. With no declaration held, only a
   * refusal of this load declares it ([stepAttachmentRefused]).
   */
  stepAttachmentSent(accessory: AccessoryType, active: AccessoryType | null): Record<string, unknown> | null {
    this.lastStepAttachment = accessory;
    this.lifterPick = null;
    if (this.declared === null) return null;
    if (accessory === active) return this.clear();
    return this.declare(accessory, active);
  }

  /**
   * The step's attachment this client sent last was refused (the weight on, or the motor link down): it isn't on the
   * motor until the weight is off (when an owed one goes out, OwedStepLoad) or someone sets it, so it is declared
   * until it is on the motor. Not when the last live frame already shows it there (then
   * a declaration still held for it is cleared).
   */
  stepAttachmentRefused(active: AccessoryType | null): Record<string, unknown> | null {
    const owed = this.lastStepAttachment;
    if (owed === null) return null;
    if (owed === active) return this.declared === null ? null : this.clear();
    return this.declare(owed, active);
  }

  /** The lifter picked [accessory] themselves: once a live frame shows it on the motor, the declaration is cleared. */
  lifterPicked(accessory: AccessoryType): void {
    this.lifterPick = accessory;
  }

  /**
   * A live telemetry frame (not the server's cached snapshot) shows [active] on the motor. The declaration is
   * cleared once it shows the declared attachment, this client's own pick, or any attachment other than the one the
   * motor had when it was declared (someone set one by hand: the kiosk touchscreen, another client). After a link
   * drop that one is taken again from the first live frame ([linkDropped]): a restarted daemon only guesses HANDLES.
   */
  liveFrame(active: AccessoryType): Record<string, unknown> | null {
    const pickLanded = this.lifterPick !== null && active === this.lifterPick;
    if (pickLanded) this.lifterPick = null;
    if (this.declared === null) return null;
    if (active === this.declared || pickLanded) return this.clear();
    if (this.activeAtDeclare === null) {
      this.activeAtDeclare = active;
      return null;
    }
    return active !== this.activeAtDeclare ? this.clear() : null;
  }

  /**
   * The workout ended: what it owed is no longer shown, so the declaration is cleared, and a refusal arriving after
   * this no longer declares its last step's attachment ([stepAttachmentRefused]; refusals name no request, so one is
   * taken for a load sent after this, such as the exercise's own attachment on leaving a routine).
   */
  workoutEnded(): Record<string, unknown> | null {
    this.lifterPick = null;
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
   * saving it failed; [superseded]: another declaration landed after the one answered). Once it shows this client's
   * own state, nothing this client sent is taken as still in flight. With none held, a clear of this client's is
   * settled, and the stored declaration dropped ([persist] null), by a null reply, or by a superseded one showing
   * another declaration (another app declared after this clear, so that one is theirs to clear). A null reply with
   * `persisted: false` (`NOT_PERSISTED`) means the daemon's file still names what the clear removed: a reload or a
   * drop of this client's own socket can't change that, so it is sent again only after the server's daemon link
   * drops ([linkDropped]), until a reply shows any declaration held after it (replies arrive in the daemon's order):
   * a resend would now remove that newer one, which its owner declares again on its own reconnect. Replies name no
   * sender, so another client's reply showing the same state counts too, and a clear of this client's lost in flight
   * then isn't sent again.
   */
  replied(expected: unknown, persisted?: unknown, superseded?: unknown): void {
    if (this.declared !== null) {
      if (expected === this.declared) this.unconfirmed = false;
      return;
    }
    if (expected === null) {
      this.unsavedClear = persisted === false && (this.unconfirmed || this.unsavedClear);
    } else if (isAccessoryType(expected)) {
      this.unsavedClear = false;
      if (superseded !== true) return;
    } else {
      return;
    }
    this.unconfirmed = false;
    this.persist(null);
  }

  /**
   * This client's socket closed, or ([daemonLink]) the server's daemon link went down: a declaration or clear that
   * went out and was never confirmed ([replied]) may have been lost on the way, so it goes out again on
   * [reconnected]. After a daemon link drop (the daemon may have restarted and reloaded its file), so does a clear the
   * daemon couldn't save, until a later declaration is seen ([replied]). The motor's attachment at declaration is
   * taken again from the next live frame ([liveFrame]).
   */
  linkDropped(daemonLink = false): void {
    if (this.unconfirmed || (daemonLink && this.unsavedClear)) this.unsent = true;
    this.activeAtDeclare = null;
  }

  /**
   * The server's link to the daemon is up (the server says so on this client's every connect, and again when its
   * daemon link comes back): a declaration still held goes out again, as the server forwards none while its daemon
   * link is down, and so does a clear that didn't reach the daemon or that it couldn't save ([linkDropped]).
   */
  reconnected(): Record<string, unknown> | null {
    const unsent = this.unsent;
    this.unsent = false;
    if (this.declared !== null) {
      this.unconfirmed = true;
      return expectAccessoryMessage(this.declared);
    }
    if (!unsent) return null;
    this.unconfirmed = true;
    return expectAccessoryMessage(null);
  }

  private declare(accessory: AccessoryType, active: AccessoryType | null): Record<string, unknown> | null {
    if (this.declared === accessory) return null;
    this.declared = accessory;
    this.activeAtDeclare = active;
    this.unconfirmed = true;
    this.persist(accessory);
    return expectAccessoryMessage(accessory);
  }

  /** The stored declaration stays until a reply settles this clear ([replied]), so a reload before then resends it. */
  private clear(): Record<string, unknown> {
    this.declared = null;
    this.activeAtDeclare = null;
    this.unconfirmed = true;
    return expectAccessoryMessage(null);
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
