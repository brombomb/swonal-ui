/** Upper clamp per telemetry tick (2 seconds) to guard against suspend/reconnect gaps. */
export const MAX_TUT_TICK_DELTA_MS = 2000;

/** Upper bound for stored TUT per set (2 hours). */
export const MAX_TUT_SECONDS = 7200;

/**
 * Allocation-free tracker for active Time Under Tension (TUT) during a set.
 * Accumulates milliseconds while `weightEnabled === true`, clamping each tick delta
 * to [0, MAX_TUT_TICK_DELTA_MS] so background/suspend gaps never inflate TUT.
 */
export class TimeUnderTensionTracker {
  private accumulatedMs = 0;
  private lastTickMs = -1;
  private lastWeightEnabled = false;

  recordTelemetry(weightEnabled: boolean, nowMs: number = performance.now()): void {
    if (this.lastWeightEnabled && this.lastTickMs >= 0) {
      const delta = nowMs - this.lastTickMs;
      if (delta > 0) {
        this.accumulatedMs += delta > MAX_TUT_TICK_DELTA_MS ? MAX_TUT_TICK_DELTA_MS : delta;
      }
    }
    this.lastWeightEnabled = weightEnabled;
    this.lastTickMs = weightEnabled ? nowMs : -1;
  }

  elapsedSeconds(): number | null {
    if (this.accumulatedMs <= 0) return null;
    const rounded = Math.round(this.accumulatedMs / 1000);
    return Math.min(Math.max(1, rounded), MAX_TUT_SECONDS);
  }

  reset(): void {
    this.accumulatedMs = 0;
    this.lastTickMs = -1;
    this.lastWeightEnabled = false;
  }
}

/** Formats TUT seconds as `"42s"`, `"1m"`, or `"1m 15s"`. Returns `null` when absent or `<= 0`. */
export function formatTut(seconds: number | null | undefined): string | null {
  if (seconds == null || !Number.isFinite(seconds) || seconds <= 0) return null;
  const whole = Math.round(seconds);
  if (whole <= 0) return null;
  const mins = Math.floor(whole / 60);
  const rem = whole % 60;
  if (mins === 0) return `${rem}s`;
  if (rem === 0) return `${mins}m`;
  return `${mins}m ${rem}s`;
}

/** Sums positive TUT values across sets; returns `null` when no set has positive TUT. */
export function sumTutSeconds(
  logs: ReadonlyArray<{ timeUnderTensionSec?: number | null }> | null | undefined
): number | null {
  if (!logs || logs.length === 0) return null;
  let total = 0;
  let any = false;
  for (const log of logs) {
    const v = log.timeUnderTensionSec;
    if (v != null && Number.isFinite(v) && v > 0) {
      total += Math.min(Math.round(v), MAX_TUT_SECONDS);
      any = true;
    }
  }
  return any ? total : null;
}
