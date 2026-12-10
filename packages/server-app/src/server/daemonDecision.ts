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
 * "profile_mode", "modifier_pct", "timestamp"?}`, from the daemon's own frame. One goes out at once when any of those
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
