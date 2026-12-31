import { z } from 'zod';
import { repLag, type RepLag, type SetTracePath } from './setTrace';

/**
 * Each counted rep of a set as the cables moved, measured by the kiosk (its `model/RepMotion.kt`, RepRow). Stored as
 * sent in SetLog.repsJson, a list of rows in [COLUMNS]' order; null = not measured. Seconds, and
 * ranges and speeds in the motor board's own unit: [CM] turns them into cm where they are shown, never where they are kept.
 */
const COLUMNS = ['rep', 'at', 'lift', 'lower', 'top', 'bottom', 'weightLb', 'leftRange', 'rightRange', 'leftPeak', 'rightPeak'] as const;
const OPTIONAL = new Set<string>(['lower', 'top', 'bottom']);
const MAX_JSON = 20_000;

/** The board's unit is a tenth of an inch: 66 inches pulled out read 649 (Tonal V1, 2026-12-30). */
const CM = 0.254;

const RowsSchema = z.array(z.array(z.number().min(0).max(100_000).nullable()).min(COLUMNS.length).max(20)).min(1).max(150);

export interface SetRep {
  rep: number;
  at: number;
  lift: number;
  lower: number | null;
  top: number | null;
  bottom: number | null;
  weightLb: number;
  leftRange: number;
  rightRange: number;
  leftPeak: number;
  rightPeak: number;
}

export function parseSetReps(json: string | null | undefined): SetRep[] | null {
  if (!json || json.length > MAX_JSON) return null;
  try {
    const rows = RowsSchema.safeParse(JSON.parse(json));
    if (!rows.success) return null;
    if (rows.data.some((r) => COLUMNS.some((name, i) => r[i] == null && !OPTIONAL.has(name)))) return null;
    return rows.data.map((r) => Object.fromEntries(COLUMNS.map((name, i) => [name, r[i]])) as unknown as SetRep);
  } catch {
    return null;
  }
}

/** The column for a set sent by a kiosk: only what reads as reps, else null. */
export function storedSetReps(json: string | null | undefined): string | null {
  return parseSetReps(json) ? (json as string) : null;
}

const round = (n: number, places = 0) => Math.round(n * 10 ** places) / 10 ** places;
const mean = (xs: number[]) => xs.reduce((a, b) => a + b, 0) / xs.length;

/** An arm that moved less than this share of the other one wasn't lifting. */
const STILL = 0.15;

/** Each rep's [RepLag], in [reps]' order; null where the set's trace doesn't show it. */
export function lagsOf(reps: readonly SetRep[], path: SetTracePath | null): Array<RepLag | null> {
  return reps.map((r, i) => (path ? repLag(path, r, STILL, reps[i + 1]?.at) : null));
}

function lifted(r: SetRep): number[] {
  const most = Math.max(r.leftRange, r.rightRange);
  return [r.leftRange, r.rightRange].filter((x) => x > 0 && x >= STILL * most);
}

/** A rep's range: of the arm that lifted, or both averaged. */
const rangeOf = (r: SetRep) => (lifted(r).length ? mean(lifted(r)) : 0);
const speedOf = (r: SetRep) => (r.lift > 0 ? rangeOf(r) / r.lift : 0);

/**
 * What a coach reads first: how speed and range went over the set, and with [bothArms] (a lift on the bar, or both arms
 * together) how even they were. No balance when only one cable was used.
 */
export function summarizeReps(reps: readonly SetRep[], bothArms: boolean, lags: ReadonlyArray<RepLag | null> = []): Record<string, unknown> {
  const speeds = reps.map((r) => speedOf(r) * CM);
  const ranges = reps.map((r) => rangeOf(r) * CM);
  const fastest = Math.max(...speeds);
  const last = speeds[speeds.length - 1];
  const out: Record<string, unknown> = {
    repsMeasured: reps.length,
    firstRepSpeed: round(speeds[0]),
    lastRepSpeed: round(last),
    speedLossPct: fastest > 0 ? round((1 - last / fastest) * 100) : 0,
    averageRange: round(mean(ranges), 1),
    shortestRange: round(Math.min(...ranges), 1),
    shortestRangeRep: reps[ranges.indexOf(Math.min(...ranges))].rep,
  };
  const left = Math.max(...reps.map((r) => r.leftRange));
  const right = Math.max(...reps.map((r) => r.rightRange));
  if (bothArms && Math.min(left, right) >= STILL * Math.max(left, right) && Math.max(left, right) > 0) {
    // How much shorter the shorter side was; + = the right one
    const splits = reps.map((r) => {
      const most = Math.max(r.leftRange, r.rightRange);
      return most > 0 ? ((r.leftRange - r.rightRange) / most) * 100 : 0;
    });
    const sizes = splits.map(Math.abs);
    const worst = sizes.indexOf(Math.max(...sizes));
    const side = (n: number) => (Math.abs(n) < 0.5 ? 'even' : n > 0 ? 'right' : 'left');
    out.balance = {
      averageSplitPct: round(mean(sizes), 1),
      worstSplitPct: round(sizes[worst], 1),
      worstRep: reps[worst].rep,
      shorterSide: side(mean(splits)),
    };
    const seen = lags.flatMap((lag, i) => (lag ? [{ rep: reps[i].rep, ...lag }] : []));
    if (seen.length) {
      const apart = seen.reduce((a, b) => (b.gap > a.gap ? b : a));
      const delays = seen.flatMap((s) => [s.start, s.top, s.bottom].filter((d): d is number => d != null).map((d) => ({ rep: s.rep, d })));
      const latest = delays.length ? delays.reduce((a, b) => (Math.abs(b.d) > Math.abs(a.d) ? b : a)) : null;
      const average = delays.length ? mean(delays.map((x) => x.d)) : 0;
      out.lag = {
        averageGapCm: round(mean(seen.map((s) => s.gap)) * CM, 1),
        worstGapCm: round(apart.gap * CM, 1),
        worstGapRep: apart.rep,
        ...(latest
          ? {
              averageDelaySec: round(mean(delays.map((x) => Math.abs(x.d))), 2),
              worstDelaySec: round(Math.abs(latest.d), 2),
              worstDelayRep: latest.rep,
              laterSide: Math.abs(average) < 0.05 ? 'even' : average > 0 ? 'right' : 'left',
            }
          : {}),
      };
    }
  }
  return out;
}

export const REP_CSV_HEADER =
  'exercise,set,side,rep,start_s,lift_s,lower_s,top_hold_s,bottom_hold_s,weight,left_cm,right_cm,left_avg_cm_s,right_avg_cm_s,left_peak_cm_s,right_peak_cm_s,gap_cm,start_delay_s,top_delay_s,bottom_delay_s';

const csvText = (s: string) => (/[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s);

/** One line per rep; [side]: 1 or 2 for a one-side move, whose sides share a set number; [weight] gives it in the reader's unit. */
export function repCsvLines(exercise: string, set: number, side: number | null, reps: readonly SetRep[], weight: (lb: number) => number, lags: ReadonlyArray<RepLag | null> = []): string[] {
  return reps.map((r, i) => {
    const speed = (range: number) => (r.lift > 0 ? round((range * CM) / r.lift) : 0);
    const lag = lags[i];
    const delay = (s: number | null | undefined) => (s == null ? '' : round(s, 2));
    return [
      csvText(exercise), set, side ?? '', r.rep, r.at, r.lift, r.lower ?? '', r.top ?? '', r.bottom ?? '', weight(r.weightLb),
      round(r.leftRange * CM, 1), round(r.rightRange * CM, 1), speed(r.leftRange), speed(r.rightRange), round(r.leftPeak * CM), round(r.rightPeak * CM),
      lag ? round(lag.gap * CM, 1) : '', delay(lag?.start), delay(lag?.top), delay(lag?.bottom),
    ].join(',');
  });
}
