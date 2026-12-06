/**
 * What the workout views say about how a move's two sides are worked. Display only: nothing here
 * changes steps, weights or logging. Same rules as the kiosk's `model/SidesLabel.kt`.
 *
 * - alternating: one side, then the other, rep by rep, in one set. The rep target counts both sides
 *   (Tonal's own convention, and the rep counter counts every rep), so an even target also shows the
 *   per-side half: "Target 12 reps (6 per side)".
 * - one-side: all reps on one side, then the other. The rep target is per side: "Target 10 reps per side".
 * - together: nothing extra.
 */
import type { Exercise } from '../types';

export type Sides = 'together' | 'alternating' | 'one-side';

const SIDES: readonly Sides[] = ['together', 'alternating', 'one-side'];

/** The exercise's effective sides (none stored, or a value this version doesn't know: follows unilateral). */
export function sidesOf(ex: Pick<Exercise, 'sides' | 'unilateral'> | null | undefined): Sides | null {
  if (!ex) return null;
  if (ex.sides && SIDES.includes(ex.sides)) return ex.sides;
  return ex.unilateral ? 'one-side' : 'together';
}

/** The tag shown by the exercise name, or null when there is nothing to say. */
export function sidesTag(sides: Sides | null): string | null {
  if (sides === 'alternating') return 'Alternating';
  if (sides === 'one-side') return 'One side at a time';
  return null;
}

/** Text added after "Target N reps": " (6 per side)" for an even alternating target, " per side" for one-side. */
export function sidesRepsSuffix(targetReps: number, sides: Sides | null): string {
  if (sides === 'alternating' && targetReps > 0 && targetReps % 2 === 0) return ` (${targetReps / 2} per side)`;
  if (sides === 'one-side' && targetReps > 0) return ' per side';
  return '';
}
