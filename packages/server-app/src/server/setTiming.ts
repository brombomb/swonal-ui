import { z } from 'zod';

/**
 * How long a set and the break before it took, as the kiosk measured it (its `model/SetTiming.kt`). Stored as sent
 * in SetLog.timingJson; null = not measured. Nothing here is ever worked out from other data.
 */
const seconds = z.number().min(0).nullish();
export const SetTimingSchema = z.object({
  workSec: seconds,
  pausedSec: seconds,
  repsSec: seconds,
  breakSec: seconds,
  plannedBreakSec: z.number().int().min(0).max(3600000).nullish(),
  breakKind: z.enum(['setup', 'rest']).nullish(),
});
export type SetTiming = z.infer<typeof SetTimingSchema>;

export function parseSetTiming(json: string | null | undefined): SetTiming | null {
  if (!json || json.length > 4000) return null;
  try {
    const parsed = SetTimingSchema.safeParse(JSON.parse(json));
    // Nothing measured in it is the same as none
    return parsed.success && Object.values(parsed.data).some((v) => v != null) ? parsed.data : null;
  } catch {
    return null;
  }
}

/** The column for a set sent by a kiosk: only what reads as timing, else null. */
export function storedSetTiming(json: string | null | undefined): string | null {
  const timing = parseSetTiming(json);
  return timing ? JSON.stringify(timing) : null;
}
