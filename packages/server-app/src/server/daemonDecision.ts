// The browser decides from live telemetry when to send a step load it owes (the web client's OwedStepLoad: once the
// weight reads off for a moment), whether one it sent is on the motor, and whether someone else changed it. Those
// readings must come from the daemon its commands go to. This server shows its browsers a paired kiosk's frames
// instead of the daemon's while that kiosk streams, and a kiosk frame is merged over the daemon's last one, so the
// browser can't tell them apart. So every relayed frame says where it came from ([tagDaemonFrame], [tagKioskFrame]),
// and while the kiosk's frames are shown the daemon's decision fields go out on their own ([DaemonDecisionRelay]).

/** How often at least a `daemon_decision` goes out while its fields hold, well within the browser's 1 s gap rule. */
export const DAEMON_DECISION_INTERVAL_MS = 250;

/** The daemon frame fields the browser's owed step load reads. */
const DECISION_FIELDS = [
  'weight_enabled',
  'link_lost',
  'mode',
  'accessory',
  'target_weight_lb',
  'profile_mode',
  'modifier_pct',
  // Whether this daemon answers a flagged load with load_applied (the browser then waits for that, not a frame).
  'load_acks',
] as const;

/** A frame relayed from the daemon on link [daemonLinkId]: `source: 'daemon'` and that link's id. */
export function tagDaemonFrame(
  frame: Record<string, unknown>,
  daemonLinkId: string | null
): Record<string, unknown> {
  return { ...frame, source: 'daemon', daemonLinkId };
}

/** [frame] without the tags a relay sets ([tagDaemonFrame], [tagKioskFrame]): what the frame cache keeps. */
export function untaggedFrame(frame: Record<string, unknown>): Record<string, unknown> {
  const untagged: Record<string, unknown> = { ...frame };
  delete untagged.source;
  delete untagged.daemonLinkId;
  return untagged;
}

/** A paired kiosk's frame (merged over the daemon's last one): `source: 'kiosk'`, and no daemon link id. */
export function tagKioskFrame(frame: Record<string, unknown>): Record<string, unknown> {
  const tagged: Record<string, unknown> = { ...frame, source: 'kiosk' };
  delete tagged.daemonLinkId;
  return tagged;
}

/**
 * The `daemon_decision` messages sent in place of the daemon's frames while a paired kiosk's are shown:
 * `{"type": "daemon_decision", "daemonLinkId", "weight_enabled", "link_lost", "mode", "accessory", "target_weight_lb",
 * "profile_mode", "modifier_pct", "load_acks", "timestamp"?}`, from the daemon's own frame. One goes out at once when any of those
 * fields (or the link) changed, and otherwise at most every [DAEMON_DECISION_INTERVAL_MS].
 */
export class DaemonDecisionRelay {
  private lastKey: string | null = null;
  private lastSentAtMs = 0;

  /** The message for the daemon's [frame] on link [daemonLinkId] at [nowMs] (a monotonic clock), or null for now. */
  next(
    frame: Record<string, unknown>,
    daemonLinkId: string | null,
    nowMs: number
  ): Record<string, unknown> | null {
    if (daemonLinkId === null) return null;
    const fields: Record<string, unknown> = {};
    for (const field of DECISION_FIELDS) fields[field] = frame[field];
    const key = JSON.stringify([daemonLinkId, fields]);
    if (key === this.lastKey && nowMs - this.lastSentAtMs < DAEMON_DECISION_INTERVAL_MS) return null;
    this.lastKey = key;
    this.lastSentAtMs = nowMs;
    const message: Record<string, unknown> = { type: 'daemon_decision', daemonLinkId, ...fields };
    if (frame.timestamp !== undefined) message.timestamp = frame.timestamp;
    return message;
  }

  /**
   * One of the daemon's frames went out as it came (not suppressed): the next reading sent in place of its frames
   * goes out at once, whatever it reads, as the browser has since seen that frame instead.
   */
  frameRelayed(): void {
    this.lastKey = null;
  }
}

/**
 * How long the command daemon's last frame counts as its current state for server-app's own load checks. Its
 * frames come about 30 times a second, so a longer gap means it stopped reporting, and nothing is known: the same
 * bound as the browser's for an owed load (OWED_LOAD_MAX_FRAME_GAP_MS). Kept short, as a daemon older than
 * `require_disengaged` relies on this check alone.
 */
export const DAEMON_STATE_FRESH_MS = 1000;

/** Why server-app refuses a load itself: the code it answers with, and what it read. */
export interface DaemonLoadRefusal {
  code: 'ENGAGED' | 'LINK_LOST';
  reason: 'engaged' | 'link_lost' | 'unknown';
}

/**
 * The command daemon's own state, from its frames on the current link, suppressed ones included: what server-app
 * checks a set_weight or flagged set_accessory against before forwarding it (a daemon older than
 * `require_disengaged` would apply it under load). Never a paired kiosk's frame, which can read otherwise.
 * Unknown (no frame yet on this link, or none for [DAEMON_STATE_FRESH_MS]) never reads as off (AGENTS.md 2.2).
 */
export class CommandDaemonState {
  private weightEnabled: boolean | null = null;
  private linkLost = false;
  private atMs: number | null = null;

  /** One of the daemon's frames came in at [nowMs] (a monotonic clock). */
  frame(frame: Record<string, unknown>, nowMs: number): void {
    this.weightEnabled = typeof frame.weight_enabled === 'boolean' ? frame.weight_enabled : null;
    this.linkLost = frame.link_lost === true;
    this.atMs = nowMs;
  }

  /** A new daemon link, or none: nothing is known until its first frame. */
  reset(): void {
    this.weightEnabled = null;
    this.linkLost = false;
    this.atMs = null;
  }

  /** Whether its board link was down in its last frame (kept however old that frame is). */
  get boardLinkLost(): boolean {
    return this.linkLost;
  }

  /**
   * Null when a load may go to the daemon at [nowMs]: its last frame, fresh, read the weight off and its board link
   * up. Otherwise the refusal: `ENGAGED` while it reads the weight on, `LINK_LOST` while its board link is down, and
   * `ENGAGED` while its state is unknown (not known to be off).
   */
  loadRefusal(nowMs: number): DaemonLoadRefusal | null {
    if (this.weightEnabled === true) return { code: 'ENGAGED', reason: 'engaged' };
    if (this.linkLost) return { code: 'LINK_LOST', reason: 'link_lost' };
    if (this.weightEnabled === null || this.atMs === null || nowMs - this.atMs > DAEMON_STATE_FRESH_MS) {
      return { code: 'ENGAGED', reason: 'unknown' };
    }
    return null;
  }
}
