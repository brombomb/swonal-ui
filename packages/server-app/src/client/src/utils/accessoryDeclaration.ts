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
/** The safety_event reason for a Smart Handle / Bar engage the daemon held while a kiosk shows a move done off the Tonal. */
export const OFF_TONAL_STEP = 'OFF_TONAL_STEP';
/** The safety_event reason for a Smart Handle / Bar engage the daemon held while a mode switch (Custom / Stock) runs. */
export const MODE_SWITCH_IN_PROGRESS = 'MODE_SWITCH_IN_PROGRESS';
/** `safety_event` reason for a button engage held because the motor is in deep sleep or waking from it. */
export const MOTOR_SLEEPING = 'SLEEPING';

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
 * `NOT_PERSISTED`, followed or refused by a declaration that wasn't saved, or still owed when this client declared
 * again), so a reload still sends it again after the next daemon link drop ([UNSAVED_CLEAR_PENDING]: at once, while
 * its resend was out). With each, the owners such unsaved clears name (null when none is owed): kept apart
 * from the declaration, so a newer declaration doesn't drop them.
 */
export const UNSAVED_CLEAR = 'unsaved-clear';
/**
 * As [UNSAVED_CLEAR], told before a clear of the first of those owners goes out with no reply to it yet (a refusal of
 * another owner's sent it, or a daemon link came back): a reload then sends it again on the same daemon link, as it
 * may never have reached the daemon. It waits for another link again only once a reply shows it couldn't be saved
 * ([UNSAVED_CLEAR]), or once this client declares again, which replaces what the daemon holds (the unsaved clears are
 * then kept with that declaration, as before).
 */
export const UNSAVED_CLEAR_PENDING = 'unsaved-clear-pending';
export type PersistedDeclaration = AccessoryType | typeof UNSAVED_CLEAR | typeof UNSAVED_CLEAR_PENDING | null;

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
   * The owners whose declaration the daemon's file may still name, though this client cleared it (or a declaration
   * replaced it): a clear answered `persisted: false` (`NOT_PERSISTED`), superseded or refused (`NOT_OWNER`) by a
   * declaration that wasn't saved, or a clear still owed when this client declared again (the newer declaration may
   * not be saved either). A daemon restart would bring that declaration back, so after the server's daemon link drops
   * ([linkDropped]) a clear naming each goes out, one at a time ([reconnected], [clearRefused]). The file names only
   * what the daemon last saved, so a reply showing any write saved after them ([replied]) rules them all out; a
   * refusal of one's clear with the declaration held saved rules out that one ([clearRefused]).
   */
  private unsavedClearOwners: string[] = [];
  /**
   * Clears this client sent that were still unanswered when it declared again ([declare]): until a clear's own reply
   * or refusal (its request id) comes, a reply showing a write saved may be for one made before that clear landed, so
   * it doesn't rule that clear's owner out. Kept by count ([clearSeq]): replies come in the daemon's order, so one to a
   * later clear of this mount's means an earlier one's never comes (it was lost, or answered while this client's
   * socket was down), and that earlier one stops being awaited.
   */
  private awaitedClears: Array<{ owner: string; seq: number }> = [];
  /** The owner id a clear names: this mount's, or an earlier mount's whose declaration it took over ([leftBehind]). */
  private clearOwner: string;
  /** The owner and request id of the last clear sent ([clearMessage]): only that clear's own reply settles it. */
  private sentClearOwner = '';
  private clearRequest = '';
  private clearSeq = 0;

  /**
   * [persist] is told each declaration this client makes, [UNSAVED_CLEAR] once only unsaved clears are owed
   * ([UNSAVED_CLEAR_PENDING] while a resend of one is out), and null once nothing is, with the owners those unsaved clears name (null: none owed), so a page reloaded (or
   * remounted) while holding one, or while its clear isn't settled yet, still owes that clear the next time it mounts
   * ([leftBehind]). [ownerId]: this mount's owner id, named in every message it sends ([expectAccessoryMessage]).
   */
  constructor(
    private readonly persist: (declared: PersistedDeclaration, unsavedClearOwners: string[] | null) => void = () => {},
    private readonly ownerId = ''
  ) {
    this.clearOwner = ownerId;
  }

  /** The attachment this client declares, or null. */
  get current(): AccessoryType | null {
    return this.declared;
  }

  /** Whether an unsaved clear is owed ([unsavedClearOwners]). */
  private get unsavedClear(): boolean {
    return this.unsavedClearOwners.length > 0;
  }

  /**
   * An earlier mount, owner [owner], held a declaration when it went away (a reload, or a remount such as Lock Now),
   * or had cleared it with no reply settling that yet ([held]): the step that owed it isn't shown any more, so it is
   * cleared, naming [owner], once the server's daemon link reads connected ([reconnected]). [unsavedClearOwners]: that
   * mount also owed unsaved clears naming those owners ([unsavedClearOwners]), which are sent again only after a daemon
   * link drop ([linkDropped]), as before. With no [owner] kept (a page from before owner ids, whose declaration named
   * none), the clear names this mount's own, as `server-app` forwards no clear naming none: the daemon then refuses
   * it (`NOT_OWNER`) and that declaration stays held until an app declares again, which fails safe. [retryPending]:
   * that mount had sent the first of those unsaved clears with no reply to it yet ([UNSAVED_CLEAR_PENDING]), so it goes
   * out again on [reconnected] whatever the daemon link.
   */
  leftBehind(
    owner = '',
    unsavedClearOwners: string[] | null = null,
    held = unsavedClearOwners === null,
    retryPending = false
  ): void {
    if (this.declared !== null) return;
    if (held) {
      this.clearOwner = owner || this.ownerId;
      this.clearOwed = true;
      this.unsent = true;
    }
    for (const unsavedOwner of unsavedClearOwners ?? []) this.addUnsaved(unsavedOwner || owner || this.ownerId);
    // Sent again on [reconnected], which sends nothing if a reply settled it by then.
    if (retryPending) this.unsent = true;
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
   * The daemon relayed a reply to a declaration or clear ([expected]: the declaration it now holds; [persisted]: false
   * when saving it failed; [superseded]: another declaration landed after the one answered; [request]: the request id
   * of the clear it answers, null for a message naming none, undefined from a daemon that names none).
   *
   * Every such reply answers a write (a refusal comes to [clearRefused] instead), and replies arrive in the daemon's
   * order: one with `persisted` not false shows the file now naming what it shows, written after every unsaved clear
   * owed here (but one still awaited, [awaitedClears]), so whatever it answers it rules them out
   * ([unsavedClearOwners]), the stored copy too once nothing else is owed.
   *
   * While this client holds a declaration, a reply showing it confirms it.
   *
   * With none held, a clear of this client's in flight is settled only by that clear's own reply (its [request]):
   * another one's (an earlier clear of this client's, another app's) shows a state before or after it, so it settles
   * nothing. From a daemon that names no request, any reply showing a state after the clear settles it: a null one, or
   * a superseded one showing another declaration (another app declared after this clear, so that one is theirs to
   * clear). Settled, the stored declaration goes ([persist] null). A settling reply with `persisted: false` (a null
   * one, `NOT_PERSISTED`, or a superseded one showing a declaration that wasn't saved, so whether the clear saved is
   * unknown) means the daemon's file may still name what the clear removed: a reload or a drop of this client's own
   * socket can't change that, so it is owed as an unsaved clear naming its owner, sent again only after the server's
   * daemon link drops ([linkDropped]), and kept stored ([persist] [UNSAVED_CLEAR]), so a reload still owes it
   * ([leftBehind]).
   */
  replied(expected: unknown, persisted?: unknown, superseded?: unknown, request?: unknown): void {
    if (expected !== null && !isAccessoryType(expected)) return;
    this.answered(request);
    let ruledOut = false;
    if (this.unsavedClear && persisted !== false) {
      const awaited = this.awaitedClears.map((c) => c.owner);
      const left = this.unsavedClearOwners.filter((unsavedOwner) => awaited.includes(unsavedOwner));
      ruledOut = left.length < this.unsavedClearOwners.length;
      this.unsavedClearOwners = left;
    }
    if (this.declared !== null) {
      if (expected === this.declared) this.unconfirmed = false;
      if (ruledOut) this.saveState();
      return;
    }
    // Whether this answers the clear of this client's in flight: its own reply, or from a daemon naming no request,
    // one showing a state after it.
    const answers =
      this.unconfirmed &&
      (request === undefined ? expected === null || superseded === true : request === this.clearRequest);
    if (!answers) {
      // Nothing of this client's in flight or owed (a plain clear an earlier mount left behind, not sent yet, is
      // owed): the stored copy of the ruled-out unsaved clears goes. Otherwise it stays until that settles.
      if (ruledOut) this.saveState();
      return;
    }
    if (persisted === false) this.addUnsaved(this.sentClearOwner);
    this.unconfirmed = false;
    this.clearOwed = false;
    this.save(this.unsavedClear ? UNSAVED_CLEAR : null);
  }

  /**
   * The daemon refused a clear (`NOT_OWNER`): it holds a declaration that owner didn't make (another app declared
   * after the one it clears, the kiosk included; or, after a restart, one its file kept). Nothing changed on the
   * daemon. [owner]: the refused clear's owner, from the daemon's reply (relayed to every client); another one's
   * refusal is ignored. [request]: the refused clear's request id: one naming an older clear (refused after this
   * client declared and cleared again) is ignored, so the newer clear is still owed. A refusal naming none (from a
   * daemon that names no request) is taken as this one's.
   *
   * The clear is dropped, never sent again, unless [persisted] is false: the declaration held wasn't saved, so the
   * daemon's file may still name the one the clear removes, which a daemon restart would restore; it is then owed as
   * an unsaved clear ([unsavedClearOwners]). With the declaration held saved, the file names that one, not this
   * owner's, so this owner is ruled out; but another owner the file may name (another unsaved clear owed here) isn't:
   * the declaration held may be exactly theirs, restored by a restart. Returns the clear to send now, or null: with
   * the declaration held saved, the next unsaved clear owed, naming its owner, until one is answered or none is left.
   */
  clearRefused(owner?: unknown, request?: unknown, persisted?: unknown): Record<string, unknown> | null {
    // An awaited clear's refusal: with the declaration held saved, the file names that one, not this owner's.
    const seq = this.requestSeq(request);
    const awaited = this.awaitedClears.find((c) => c.seq === seq);
    this.answered(request);
    if (awaited) {
      if (persisted !== false) {
        this.unsavedClearOwners = this.unsavedClearOwners.filter((unsavedOwner) => unsavedOwner !== awaited.owner);
        this.saveState();
      }
      return null;
    }
    if (owner !== undefined && owner !== this.sentClearOwner) return null;
    if (request !== undefined && request !== this.clearRequest) return null;
    if (this.declared !== null) return null;
    // Owed only if it still was (in flight, or unsaved): one a reply settled already stays settled.
    const owed = this.unconfirmed || this.clearOwed || this.unsavedClearOwners.includes(this.sentClearOwner);
    this.unsent = false;
    this.unconfirmed = false;
    this.clearOwed = false;
    if (persisted === false) {
      if (owed) this.addUnsaved(this.sentClearOwner);
      this.save(this.unsavedClear ? UNSAVED_CLEAR : null);
      return null;
    }
    this.unsavedClearOwners = this.unsavedClearOwners.filter((unsavedOwner) => unsavedOwner !== this.sentClearOwner);
    if (!this.unsavedClear) {
      this.save(null);
      return null;
    }
    return this.unsavedRetry();
  }

  /**
   * This client's socket closed, or ([daemonLink]) the server's daemon link went down: a declaration or clear that
   * went out and was never confirmed ([replied]) may have been lost on the way, so it goes out again on
   * [reconnected]. After a daemon link drop (the daemon may have restarted and reloaded its file), so do the unsaved
   * clears owed ([unsavedClearOwners]).
   */
  linkDropped(daemonLink = false): void {
    if (this.unconfirmed || (daemonLink && this.unsavedClear)) this.unsent = true;
  }

  /**
   * The server's link to the daemon is up (the server says so on this client's every connect, and again when its
   * daemon link comes back): a declaration still held goes out again, as the server forwards none while its daemon
   * link is down, and so does a clear that didn't reach the daemon or that it couldn't save ([linkDropped]): an owed
   * clear first, naming its declaration's owner, else the first unsaved one, naming the owner of what it removed (a
   * refusal of it sends the next, [clearRefused]).
   */
  reconnected(): Record<string, unknown> | null {
    const unsent = this.unsent;
    this.unsent = false;
    if (this.declared !== null) {
      this.unconfirmed = true;
      return expectAccessoryMessage(this.declared, this.ownerId);
    }
    if (!unsent) return null;
    if (!this.clearOwed) return this.unsavedClear ? this.unsavedRetry() : null;
    this.unconfirmed = true;
    return this.clearMessage(this.clearOwner);
  }

  /**
   * The clear of the first unsaved clear's owner, stored as pending first ([UNSAVED_CLEAR_PENDING]), so a reload
   * before its reply sends it again, on the same daemon link too.
   */
  private unsavedRetry(): Record<string, unknown> {
    this.unconfirmed = true;
    this.save(UNSAVED_CLEAR_PENDING);
    return this.clearMessage(this.unsavedClearOwners[0]);
  }

  /**
   * A clear still owed (not settled by a reply) when this client declares again may not have landed, or the newer
   * declaration may not be saved: either way the file may still name what that clear removes, so its owner is owed an
   * unsaved clear until a reply shows a write saved after it ([replied]).
   */
  private declare(accessory: AccessoryType): Record<string, unknown> | null {
    if (this.declared === accessory) return null;
    if (this.clearOwed) {
      this.addUnsaved(this.clearOwner);
      // Sent and unanswered: awaited, so a reply to a write made before it landed doesn't rule its owner out.
      if (this.unconfirmed && this.sentClearOwner === this.clearOwner) {
        this.awaitedClears.push({ owner: this.clearOwner, seq: this.clearSeq });
      }
    }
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

  /** The count in [request] when it is a clear of this mount's ([clearMessage]), else null. */
  private requestSeq(request: unknown): number | null {
    const prefix = `${this.ownerId || 'mount'}.`;
    if (typeof request !== 'string' || !request.startsWith(prefix)) return null;
    const seq = Number(request.slice(prefix.length));
    return Number.isInteger(seq) ? seq : null;
  }

  /** A reply or refusal to this mount's clear [request] came: no clear sent before it is awaited any more. */
  private answered(request: unknown): void {
    const seq = this.requestSeq(request);
    if (seq !== null) this.awaitedClears = this.awaitedClears.filter((c) => c.seq > seq);
  }

  private addUnsaved(owner: string): void {
    if (!this.unsavedClearOwners.includes(owner)) this.unsavedClearOwners.push(owner);
  }

  /**
   * Stores what is owed now, when that can be told: the declaration held, or with none held and no clear of one owed,
   * the unsaved clears. With a clear owed the stored declaration stays for it, and the unsaved clears with it until
   * that clear settles (a reload in between sends a ruled-out one once more, which the daemon's owner check makes
   * harmless).
   */
  private saveState(): void {
    if (this.declared !== null) this.save(this.declared);
    else if (!this.unconfirmed && !this.clearOwed) this.save(this.unsavedClear ? UNSAVED_CLEAR : null);
  }

  /** Tells [persist] [declared], with the owners of the unsaved clears still owed. */
  private save(declared: PersistedDeclaration): void {
    this.persist(declared, this.unsavedClear ? [...this.unsavedClearOwners] : null);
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

/** Said for an OFF_TONAL_STEP hold: the kiosk shows a move done off the Tonal, so a handle button engages nothing. */
export const OFF_TONAL_STEP_NOTICE =
  "The button didn't turn the weight on: this move is done off the Tonal, so the motor stays off.";

/** Said for a STEP_LOAD_PENDING hold that carries no message of its own. */
export const STEP_LOAD_PENDING_FALLBACK =
  "The button didn't turn the weight on: the next step's weight loads once this set is logged.";

/** Said for a MODE_SWITCH_IN_PROGRESS hold (the daemon's own message is written for logs). */
export const MODE_SWITCH_IN_PROGRESS_NOTICE = 'Mode switch in progress. Weight On is blocked until it finishes.';

/** Said for a SLEEPING hold. */
export const MOTOR_SLEEPING_NOTICE = 'Tonal is asleep; tap its screen';
/** Said instead while it is waking: its screen is on already. */
export const MOTOR_WAKING_NOTICE = 'Tonal is waking up; try again in a moment';

/**
 * What to tell the lifter about a `safety_event` that is a Smart Handle / Bar engage the daemon held rather than a
 * cutout (the engage was held, not cut; the daemon's weight off for the press is best effort), or null for any
 * other reason (a real cutout).
 * ACCESSORY_PENDING: [accessoryPendingNotice], [ownDeclaration] being the attachment this client declares.
 * STEP_LOAD_PENDING: the daemon's own message. OFF_TONAL_STEP: [OFF_TONAL_STEP_NOTICE].
 * MODE_SWITCH_IN_PROGRESS: [MODE_SWITCH_IN_PROGRESS_NOTICE]. SLEEPING: [MOTOR_SLEEPING_NOTICE]. The daemon reports
 * one reason a press, in the order SLEEPING or MODE_SWITCH_IN_PROGRESS, OFF_TONAL_STEP, STEP_LOAD_PENDING,
 * ACCESSORY_PENDING (DECISIONS section 8).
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
  if (msg.reason === OFF_TONAL_STEP) return OFF_TONAL_STEP_NOTICE;
  if (msg.reason === MODE_SWITCH_IN_PROGRESS) {
    return MODE_SWITCH_IN_PROGRESS_NOTICE;
  }
  if (msg.reason === MOTOR_SLEEPING) {
    return MOTOR_SLEEPING_NOTICE;
  }
  return null;
}
