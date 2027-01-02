/**
 * The Workout Screen cards a lifter can show, shrink or hide on the kiosk, in the kiosk's order. This is
 * the one list the Companion uses; it mirrors the kiosk's allow-list (`WorkoutCard` in
 * android-kiosk `model/WorkoutLayout.kt`, checked by tests/screenPrefs.test.ts). The first mode is
 * today's screen and the default. WEIGHT OFF, the cable bars, ±weight, the rest timer, safety banners,
 * Complete & Log Set and the mode buttons have no entry, so no layout can reach them.
 */
export const WORKOUT_SCREEN_CARDS = [
  { id: 'lastTime', title: '"Last time" line', modes: [shown(), hidden()] },
  { id: 'prLine', title: 'PR & overload line', modes: [shown(), hidden()] },
  { id: 'symmetry', title: 'Form symmetry', modes: [shown(), hidden()] },
  { id: 'velocity', title: 'Velocity (VBT)', modes: [shown(), hidden()] },
  { id: 'upNext', title: 'Up Next', modes: [shown(), { id: 'compact', label: 'Compact' }, hidden()] },
  { id: 'routineProgress', title: 'Routine progress', modes: [shown(), { id: 'compact', label: 'Compact' }, hidden()] },
  { id: 'coach', title: 'AI coach bar', modes: [shown(), hidden()] },
  {
    id: 'audio',
    title: 'Audio bar (volume + Voice)',
    modes: [shown(), { id: 'button', label: 'Speaker button' }, hidden()],
  },
] as const satisfies ReadonlyArray<WorkoutScreenCard>;

export interface WorkoutScreenCard {
  id: string;
  title: string;
  modes: ReadonlyArray<{ id: string; label: string }>;
}

export type WorkoutScreenCardId = (typeof WORKOUT_SCREEN_CARDS)[number]['id'];

/** A stored layout: `{"v":1,"cards":{"upNext":{"mode":"hidden"}}}`, only cards away from their default. */
export interface WorkoutScreenPrefs {
  v: number;
  cards: Record<string, unknown>;
  [key: string]: unknown;
}

export const WORKOUT_SCREEN_VERSION = 1;

/** Today's screen, and what "Reset to default" stores. */
export const DEFAULT_WORKOUT_SCREEN: WorkoutScreenPrefs = { v: WORKOUT_SCREEN_VERSION, cards: {} };

function shown() {
  return { id: 'shown', label: 'Shown' } as const;
}

function hidden() {
  return { id: 'hidden', label: 'Hidden' } as const;
}

function cardDef(cardId: WorkoutScreenCardId): WorkoutScreenCard {
  return WORKOUT_SCREEN_CARDS.find((c) => c.id === cardId)!;
}

/** The card's mode as the kiosk shows it: an unknown mode, or another version's value, reads as the default. */
export function modeOfCard(prefs: WorkoutScreenPrefs | null | undefined, cardId: WorkoutScreenCardId): string {
  const card = cardDef(cardId);
  const entry = prefs?.v === WORKOUT_SCREEN_VERSION ? prefs.cards[cardId] : undefined;
  const mode = entry && typeof entry === 'object' ? (entry as { mode?: unknown }).mode : undefined;
  return card.modes.some((m) => m.id === mode) ? (mode as string) : card.modes[0].id;
}

/**
 * [prefs] with [cardId] set to [mode]; the default mode removes the card's entry, as the kiosk stores it.
 * Everything else is kept as it is (cards and modes this Companion doesn't know), so an edit here never
 * drops what a newer kiosk set. Another version's value can't be read, so the edit starts a fresh one.
 */
export function withCardMode(
  prefs: WorkoutScreenPrefs | null | undefined,
  cardId: WorkoutScreenCardId,
  mode: string
): WorkoutScreenPrefs {
  const base = prefs?.v === WORKOUT_SCREEN_VERSION ? prefs : DEFAULT_WORKOUT_SCREEN;
  const cards = { ...base.cards };
  if (mode === cardDef(cardId).modes[0].id) {
    delete cards[cardId];
  } else {
    const entry = cards[cardId];
    cards[cardId] = { ...(entry && typeof entry === 'object' ? entry : {}), mode };
  }
  return { ...base, cards };
}

/** The next mode in the card's list, wrapping round to the default, as the kiosk's Settings row cycles. */
export function cycleCardMode(prefs: WorkoutScreenPrefs | null | undefined, cardId: WorkoutScreenCardId): WorkoutScreenPrefs {
  const modes = cardDef(cardId).modes;
  const index = modes.findIndex((m) => m.id === modeOfCard(prefs, cardId));
  return withCardMode(prefs, cardId, modes[(index + 1) % modes.length].id);
}

/** The label of the card's current mode. */
export function modeLabel(prefs: WorkoutScreenPrefs | null | undefined, cardId: WorkoutScreenCardId): string {
  const mode = modeOfCard(prefs, cardId);
  return cardDef(cardId).modes.find((m) => m.id === mode)!.label;
}

/** Whether compact monotone icon lift modes are enabled for this lifter (defaults to false). */
export function isCompactModeIcons(prefs: WorkoutScreenPrefs | null | undefined): boolean {
  return prefs?.v === WORKOUT_SCREEN_VERSION && prefs.compactModeIcons === true;
}

/** [prefs] with `compactModeIcons` enabled or reset to default (omitted when false). */
export function withCompactModeIcons(
  prefs: WorkoutScreenPrefs | null | undefined,
  enabled: boolean
): WorkoutScreenPrefs {
  const base = prefs?.v === WORKOUT_SCREEN_VERSION ? prefs : DEFAULT_WORKOUT_SCREEN;
  const next: WorkoutScreenPrefs = { ...base, cards: { ...base.cards } };
  if (enabled) {
    next.compactModeIcons = true;
  } else {
    delete next.compactModeIcons;
  }
  return next;
}

/** Whether a value read from the server or a WS message is a stored layout. */
export function isWorkoutScreenPrefs(value: unknown): value is WorkoutScreenPrefs {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false;
  const v = (value as { v?: unknown }).v;
  const cards = (value as { cards?: unknown }).cards;
  return typeof v === 'number' && Number.isInteger(v) && v >= 1 && !!cards && typeof cards === 'object' && !Array.isArray(cards);
}

/**
 * One lifter's Workout Screen saves from this Companion, as the kiosk does them: one request at a time,
 * and the latest choice wins (each finished request sends the newest choice if it changed meanwhile), so
 * requests can't finish out of order. [onRemote] tells which `screen_prefs_updated` messages to apply:
 * echoes of this Companion's own saves are skipped (they would jump the buttons back mid-run), and a
 * change from elsewhere that arrives meanwhile is fetched again ([reload]) once the run's echoes are in,
 * or after [echoWaitMs] if an echo never comes. A request that doesn't answer within [sendTimeoutMs] is
 * aborted and counts as failed (the stored layout is fetched again). [beginLoad] keeps a fetch that was
 * already on its way from overwriting a choice made since.
 */
export class WorkoutScreenSaver {
  private latest: WorkoutScreenPrefs | null = null;
  private running = false;
  /** Each value sent since the last settle. */
  private readonly sent = new Set<string>();
  /** The echoes still to come, oldest first: a value sent twice echoes twice. */
  private readonly expected: string[] = [];
  private awaitEcho: string | null = null;
  private awaitUntil = 0;
  private missed = false;
  private generation = 0;
  private run = 0;

  constructor(
    private readonly send: (prefs: WorkoutScreenPrefs, signal: AbortSignal) => Promise<boolean>,
    private readonly reload: () => void,
    private readonly options: {
      now?: () => number;
      schedule?: (fn: () => void, ms: number) => unknown;
      cancel?: (handle: unknown) => void;
      echoWaitMs?: number;
      sendTimeoutMs?: number;
    } = {}
  ) {}

  private get now() {
    return this.options.now ?? (() => Date.now());
  }

  private schedule(fn: () => void, ms: number): unknown {
    return (this.options.schedule ?? ((f: () => void, t: number) => setTimeout(f, t)))(fn, ms);
  }

  private cancel(handle: unknown) {
    (this.options.cancel ?? ((h: unknown) => clearTimeout(h as ReturnType<typeof setTimeout>)))(handle);
  }

  /** Saves [prefs] (or queues it behind the request in flight). Resolves false if a request failed. */
  async save(prefs: WorkoutScreenPrefs): Promise<boolean> {
    this.latest = prefs;
    this.generation += 1;
    if (this.running) return true;
    this.running = true;
    const thisRun = ++this.run;
    let ok = true;
    let last: WorkoutScreenPrefs | null = null;
    try {
      while (this.latest !== last) {
        last = this.latest;
        const json = JSON.stringify(last);
        this.sent.add(json);
        this.expected.push(json);
        if (!(await this.sendWithTimeout(last))) {
          ok = false;
          break;
        }
      }
    } finally {
      this.running = false;
    }
    const lastJson = JSON.stringify(last);
    if (ok && this.expected.length > 0) {
      const waitMs = this.options.echoWaitMs ?? 5000;
      this.awaitEcho = lastJson;
      this.awaitUntil = this.now() + waitMs;
      // Stop waiting even if no message comes (the socket may be down); only this run's wait, not a later one's.
      this.schedule(() => {
        if (this.run === thisRun && this.awaitEcho !== null && !this.running) this.settle(false);
      }, waitMs);
    } else {
      this.settle(!ok);
    }
    return ok;
  }

  private sendWithTimeout(prefs: WorkoutScreenPrefs): Promise<boolean> {
    const controller = new AbortController();
    return new Promise<boolean>((resolve) => {
      let done = false;
      let timer: unknown;
      const finish = (ok: boolean) => {
        if (done) return;
        done = true;
        this.cancel(timer);
        resolve(ok);
      };
      timer = this.schedule(() => {
        if (!done) controller.abort();
        finish(false);
      }, this.options.sendTimeoutMs ?? 10_000);
      this.send(prefs, controller.signal).then(finish, () => finish(false));
    });
  }

  /** Whether to apply a `screen_prefs_updated` for this lifter. */
  onRemote(prefs: WorkoutScreenPrefs): boolean {
    const json = JSON.stringify(prefs);
    const waiting = this.awaitEcho !== null && this.now() < this.awaitUntil;
    if (!this.running && !waiting) {
      if (this.awaitEcho !== null) this.settle(false);
      // Newer than any fetch already on its way.
      this.generation += 1;
      return true;
    }
    if (!this.sent.has(json)) {
      this.missed = true;
      return false;
    }
    // Echoes come in the order sent, so one also covers any before it that never came.
    const echo = this.expected.indexOf(json);
    if (echo >= 0) this.expected.splice(0, echo + 1);
    if (!this.running && this.expected.length === 0) this.settle(false);
    return false;
  }

  /**
   * Call as a fetch of the stored layout starts; the returned check says whether its result may be shown:
   * not if a choice was made, a change applied or a later fetch started since it started, or a save is still
   * running or waiting for its echo.
   */
  beginLoad(): () => boolean {
    const startedAt = ++this.generation;
    return () => startedAt === this.generation && !this.running && this.awaitEcho === null;
  }

  private settle(forceReload: boolean) {
    const reload = forceReload || this.missed;
    this.awaitEcho = null;
    this.sent.clear();
    this.expected.length = 0;
    this.missed = false;
    if (reload) this.reload();
  }
}
