/**
 * What the workout views say about how a move's two sides are worked. Display only: nothing here
 * changes steps, weights or logging. Same rules as the kiosk's `model/SidesLabel.kt`.
 *
 * - alternating: one side, then the other, rep by rep, in one set. The rep target counts both sides
 *   (Tonal's own convention, and the rep counter counts every rep): an even target also shows the per-side
 *   half, "Target 12 reps (6 per side)"; an odd one says "Target 13 reps total".
 * - one-side: all reps on one side. A routine runs each set of a one-side move as two per-side steps
 *   (Side 1, then Side 2, utils/perSide), whose set line names the side: "Set 1 of 2 • Side 1 of 2 • Target
 *   10 reps" (perSide.routineSetLine). An item with `perSide: false` runs one step per set, which is ONE
 *   side: the board count is compared to the target and logged once. That line says so, "Target 10 reps ·
 *   one side", so nobody does 10 left + 10 right in one step (the count would reach 10 halfway and 20 reps
 *   would be logged against 10).
 * - together: nothing extra.
 *
 * The Up Next card puts the sides word in its heading ("Up Next · One side") rather than after the reps, as
 * the kiosk does: there the one-line meta is cut off at the end and the sides wording was the part that got cut.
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

/**
 * Text added after "N reps": " (6 per side)" for an even alternating target, " total" for an odd one,
 * " · one side" for one-side.
 */
export function sidesRepsSuffix(targetReps: number, sides: Sides | null): string {
  if (targetReps <= 0) return '';
  if (sides === 'alternating') return targetReps % 2 === 0 ? ` (${targetReps / 2} per side)` : ' total';
  if (sides === 'one-side') return ' · one side';
  return '';
}

/** "Left side" / "Right side" for a step from a left or right library program row; else null. */
export function programSideTag(
  step: { side?: number | null; programSide?: string | null } | null | undefined
): string | null {
  // A step split into sides says which of the two it is instead.
  if (!step || step.side) return null;
  return step.programSide === 'left' ? 'Left side' : step.programSide === 'right' ? 'Right side' : null;
}

/** The Up Next card's heading: "Up Next", plus the sides word for an alternating or one-side move. */
export function upNextLabel(sides: Sides | null): string {
  if (sides === 'alternating') return 'Up Next · Alternating';
  if (sides === 'one-side') return 'Up Next · One side';
  return 'Up Next';
}
