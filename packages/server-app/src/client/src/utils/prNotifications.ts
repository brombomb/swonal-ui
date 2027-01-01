import type { WeightUnit } from './units';
import { shownWeight, totalSuffix } from './barWeight';

export type PrAchievementType = 'one_rep_max' | 'max_weight' | 'max_reps' | 'set_volume';

export interface PrAchievementPayload {
  type: PrAchievementType;
  value: number;
  previousBest: number | null;
  delta: number | null;
  unit: 'lb' | 'reps';
  firstTime: boolean;
}

export interface PrNotificationItem {
  /** Stable key for deduplication (typically setLog.id). */
  id: string;
  type: PrAchievementType;
  /** Primary PR type badge, e.g. "1RM PR", "MAX WEIGHT PR", "REP PR", "VOLUME PR". */
  badgeText: string;
  /** Secondary PR type badges when multiple PRs were broken on the same set. */
  secondaryBadges: string[];
  exerciseName: string;
  /** Lifter name shown in partner mode, or null when solo. */
  lifterName: string | null;
  /** Formatted new record value, e.g. "150 lb", "12 reps", "1,450 lb". */
  valueText: string;
  /** Formatted callout pill, e.g. "NEW PR · +5 lb" or "FIRST RECORD". */
  deltaText: string;
  /** Formatted prior best, e.g. "Prev 145 lb", or null for a first-time record. */
  previousBestText: string | null;
  firstTime: boolean;
  /** Optional lifter accent hex ("#RRGGBB"). */
  accentHex: string | null;
  /** Auto-dismiss duration in ms. */
  durationMs: number;
}

export interface FormatPrNotificationInput {
  id: string;
  exerciseName: string;
  achievements: readonly PrAchievementPayload[];
  unit: WeightUnit;
  barMove?: boolean;
  lifterName?: string | null;
  accentHex?: string | null;
  durationMs?: number;
}

export const DEFAULT_PR_NOTIFICATION_DURATION_MS = 5500;
const MAX_SEEN_IDS = 64;

const TYPE_PRIORITY: Record<PrAchievementType, number> = {
  one_rep_max: 0,
  max_weight: 1,
  max_reps: 2,
  set_volume: 3,
};

const VALID_TYPES = new Set<string>(['one_rep_max', 'max_weight', 'max_reps', 'set_volume']);

export function prTypeBadgeLabel(type: PrAchievementType): string {
  switch (type) {
    case 'one_rep_max':
      return '1RM PR';
    case 'max_weight':
      return 'MAX WEIGHT PR';
    case 'max_reps':
      return 'REP PR';
    case 'set_volume':
      return 'VOLUME PR';
  }
}

export function prTypeShortLabel(type: PrAchievementType): string {
  switch (type) {
    case 'one_rep_max':
      return '1RM';
    case 'max_weight':
      return 'WEIGHT';
    case 'max_reps':
      return 'REPS';
    case 'set_volume':
      return 'VOLUME';
  }
}

function formatNumber(n: number): string {
  const rounded = Math.round(n * 10) / 10;
  if (Math.abs(rounded - Math.round(rounded)) < 0.05) {
    return Math.round(rounded).toLocaleString('en-US');
  }
  return rounded.toLocaleString('en-US', { minimumFractionDigits: 1, maximumFractionDigits: 1 });
}

function displayMetricValue(
  rawValue: number,
  unit: 'lb' | 'reps',
  displayUnit: WeightUnit,
  barMove: boolean
): number {
  if (unit === 'reps') return Math.round(rawValue);
  return shownWeight(rawValue, displayUnit, barMove, false);
}

function formatMetricWithUnit(
  value: number,
  canonicalUnit: 'lb' | 'reps',
  displayUnit: WeightUnit,
  barMove: boolean
): string {
  if (canonicalUnit === 'reps') {
    const n = Math.round(value);
    return `${n.toLocaleString('en-US')} ${n === 1 ? 'rep' : 'reps'}`;
  }
  const suffix = `${displayUnit.toLowerCase()}${totalSuffix(barMove)}`;
  return `${formatNumber(value)} ${suffix}`;
}

/**
 * Returns true when the payload explicitly includes a `prAchievements` array (even if empty),
 * indicating a structured-PR-aware server whose empty array is authoritative and must not fall
 * back to legacy `newPr` synthesis.
 */
export function hasExplicitPrAchievements(body: unknown): boolean {
  if (body === null || typeof body !== 'object') return false;
  return Array.isArray((body as { prAchievements?: unknown }).prAchievements);
}

/** Parses `prAchievements` from a POST /sets HTTP body or `set_logged` WS payload safely. */
export function parsePrAchievements(body: unknown): PrAchievementPayload[] {
  if (body === null || typeof body !== 'object') return [];
  const raw = (body as { prAchievements?: unknown }).prAchievements;
  if (!Array.isArray(raw)) return [];
  const out: PrAchievementPayload[] = [];
  for (const item of raw) {
    if (item === null || typeof item !== 'object') continue;
    const obj = item as Record<string, unknown>;
    const type = typeof obj.type === 'string' && VALID_TYPES.has(obj.type)
      ? (obj.type as PrAchievementType)
      : null;
    const value = typeof obj.value === 'number' && Number.isFinite(obj.value) ? obj.value : null;
    const unit = obj.unit === 'lb' || obj.unit === 'reps' ? obj.unit : null;
    if (!type || value === null || !unit) continue;
    const previousBest =
      typeof obj.previousBest === 'number' && Number.isFinite(obj.previousBest)
        ? obj.previousBest
        : null;
    const delta =
      typeof obj.delta === 'number' && Number.isFinite(obj.delta) ? obj.delta : null;
    const firstTime = obj.firstTime === true;
    out.push({ type, value, previousBest, delta, unit, firstTime });
  }
  return out;
}

/**
 * Formats one or more PR achievements from a logged set into a Pelotonal-style notification banner
 * model. Returns null if there are no achievements.
 */
export function formatPrNotification(input: FormatPrNotificationInput): PrNotificationItem | null {
  if (input.achievements.length === 0) return null;

  const sorted = [...input.achievements].sort(
    (a, b) => TYPE_PRIORITY[a.type] - TYPE_PRIORITY[b.type]
  );
  const primary = sorted[0];
  const barMove = input.barMove === true && primary.unit === 'lb';

  const displayNow = displayMetricValue(primary.value, primary.unit, input.unit, barMove);
  const valueText = formatMetricWithUnit(displayNow, primary.unit, input.unit, barMove);

  let deltaText: string;
  let previousBestText: string | null = null;

  if (primary.firstTime) {
    deltaText = 'FIRST RECORD';
  } else if (primary.previousBest === null) {
    deltaText = 'NEW PR';
  } else {
    const displayPrev = displayMetricValue(primary.previousBest, primary.unit, input.unit, barMove);
    const displayDelta =
      primary.unit === 'reps'
        ? Math.max(0, Math.round(displayNow - displayPrev))
        : Math.max(0, Math.round((displayNow - displayPrev) * 10) / 10);
    if (displayDelta > 0) {
      deltaText = `NEW PR · +${formatMetricWithUnit(displayDelta, primary.unit, input.unit, barMove)}`;
    } else {
      deltaText = 'NEW PR';
    }
    previousBestText = `Prev ${formatMetricWithUnit(displayPrev, primary.unit, input.unit, barMove)}`;
  }

  const secondaryBadges = sorted.slice(1).map((a) => prTypeShortLabel(a.type));
  const cleanLifter = input.lifterName?.trim() ? input.lifterName.trim() : null;

  return {
    id: input.id,
    type: primary.type,
    badgeText: prTypeBadgeLabel(primary.type),
    secondaryBadges,
    exerciseName: input.exerciseName.trim() || 'Exercise',
    lifterName: cleanLifter,
    valueText,
    deltaText,
    previousBestText,
    firstTime: primary.firstTime,
    accentHex: input.accentHex ?? null,
    durationMs: input.durationMs ?? DEFAULT_PR_NOTIFICATION_DURATION_MS,
  };
}

/**
 * Fallback builder when connected to an older backend that only returns `newPr: true` without
 * `prAchievements`.
 *
 * Distinguishes unavailable history (`priorMaxWeightLb === undefined && priorOneRepMaxLb === undefined`)
 * from a confirmed absence of prior records (`null` / `0`), so unknown history produces a neutral
 * `NEW PR` rather than a misleading `FIRST RECORD`.
 */
export function buildFallbackPrAchievement(
  weightLb: number,
  repsCompleted: number,
  priorMaxWeightLb?: number | null,
  priorOneRepMaxLb?: number | null
): PrAchievementPayload[] {
  if (repsCompleted < 1 || weightLb <= 0) return [];
  const est1Rm =
    repsCompleted <= 1
      ? weightLb
      : Math.round(weightLb * (1 + repsCompleted / 30) * 10) / 10;
  const historyUnavailable =
    priorMaxWeightLb === undefined && priorOneRepMaxLb === undefined;
  if (historyUnavailable) {
    return [
      {
        type: repsCompleted > 1 ? 'one_rep_max' : 'max_weight',
        value: repsCompleted > 1 ? est1Rm : weightLb,
        previousBest: null,
        delta: null,
        unit: 'lb',
        firstTime: false,
      },
    ];
  }
  const hasPrior =
    (priorOneRepMaxLb != null && priorOneRepMaxLb > 0) ||
    (priorMaxWeightLb != null && priorMaxWeightLb > 0);
  if (!hasPrior) {
    return [
      {
        type: repsCompleted > 1 ? 'one_rep_max' : 'max_weight',
        value: repsCompleted > 1 ? est1Rm : weightLb,
        previousBest: null,
        delta: null,
        unit: 'lb',
        firstTime: true,
      },
    ];
  }
  const out: PrAchievementPayload[] = [];
  if (priorOneRepMaxLb != null && est1Rm > priorOneRepMaxLb + 0.05) {
    out.push({
      type: 'one_rep_max',
      value: est1Rm,
      previousBest: priorOneRepMaxLb,
      delta: Math.round((est1Rm - priorOneRepMaxLb) * 10) / 10,
      unit: 'lb',
      firstTime: false,
    });
  }
  if (priorMaxWeightLb != null && weightLb > priorMaxWeightLb + 0.05) {
    out.push({
      type: 'max_weight',
      value: weightLb,
      previousBest: priorMaxWeightLb,
      delta: Math.round((weightLb - priorMaxWeightLb) * 10) / 10,
      unit: 'lb',
      firstTime: false,
    });
  }
  if (out.length === 0) {
    out.push({
      type: 'one_rep_max',
      value: est1Rm,
      previousBest: priorOneRepMaxLb ?? null,
      delta:
        priorOneRepMaxLb != null && est1Rm > priorOneRepMaxLb
          ? Math.round((est1Rm - priorOneRepMaxLb) * 10) / 10
          : null,
      unit: 'lb',
      firstTime: false,
    });
  }
  return out;
}

export interface PrNotificationQueueState {
  active: PrNotificationItem | null;
  queued: PrNotificationItem[];
  seenIds: string[];
}

export function createPrNotificationQueue(): PrNotificationQueueState {
  return { active: null, queued: [], seenIds: [] };
}

/**
 * Enqueues a PR notification with deduplication by `item.id`. If none is active, it becomes active
 * immediately; otherwise it is appended FIFO behind the current banner.
 */
export function enqueuePrNotification(
  state: PrNotificationQueueState,
  item: PrNotificationItem
): PrNotificationQueueState {
  if (state.seenIds.includes(item.id)) return state;
  const nextSeen = [...state.seenIds, item.id];
  if (nextSeen.length > MAX_SEEN_IDS) {
    nextSeen.splice(0, nextSeen.length - MAX_SEEN_IDS);
  }
  if (!state.active) {
    return { active: item, queued: state.queued, seenIds: nextSeen };
  }
  return { active: state.active, queued: [...state.queued, item], seenIds: nextSeen };
}

/** Dismisses the currently active PR notification and advances to the next queued item, if any. */
export function dismissCurrentPrNotification(
  state: PrNotificationQueueState
): PrNotificationQueueState {
  if (!state.active && state.queued.length === 0) return state;
  const [next, ...rest] = state.queued;
  return {
    active: next ?? null,
    queued: rest,
    seenIds: state.seenIds,
  };
}

/** Clears all active and queued PR notifications (e.g. on auth lock or profile switch). */
export function clearPrNotifications(
  state: PrNotificationQueueState
): PrNotificationQueueState {
  if (!state.active && state.queued.length === 0) return state;
  return { active: null, queued: [], seenIds: state.seenIds };
}
