import { z } from 'zod';

/** How a lifter said they felt before a workout (kiosk `model/CheckIn.kt`), in WorkoutSession.checkInJson; null = not told. */
const CheckInSchema = z.object({
  sleep: z.enum(['bad', 'ok', 'good']).nullish().catch(null),
  soreness: z.enum(['none', 'some', 'very']).nullish().catch(null),
  back: z.enum(['loose', 'a bit tight', 'tight']).nullish().catch(null),
});

/** Only what was answered; null when nothing was. */
export function parseCheckIn(json: string | null | undefined): Record<string, string> | null {
  if (!json || json.length > 500) return null;
  try {
    const parsed = CheckInSchema.safeParse(JSON.parse(json));
    if (!parsed.success) return null;
    const told: Record<string, string> = {};
    for (const [question, answer] of Object.entries(parsed.data)) if (answer != null) told[question] = answer;
    return Object.keys(told).length ? told : null;
  } catch {
    return null;
  }
}

/** The column after a push: each question's first answer stays, a later push adds the ones still missing. */
export function mergedCheckIn(stored: string | null | undefined, sent: string | null | undefined): string | null {
  const merged = { ...parseCheckIn(sent), ...parseCheckIn(stored) };
  return Object.keys(merged).length ? JSON.stringify(merged) : null;
}
