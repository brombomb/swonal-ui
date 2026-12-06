import { SIDES, Sides } from '../utils/exerciseFields';

/**
 * What an exercise's `sides` value means when an agent programs it over MCP.
 *
 * Rep targets follow Tonal's own convention: an alternating set's target counts both sides (Tonal logged
 * Alternating Biceps Curl 20 = 10 per side), a one-side set's target is per side (Tonal ran and logged each
 * side as its own set with the same target). swonal runs one step per set and has no per-side steps yet:
 * a one-side set is done once, on one side, so agents have to program the second side themselves.
 */
export const SIDES_GUIDE: Record<Sides, string> = {
  together: 'both sides at once; targetReps is the reps of the set',
  alternating:
    'one side, then the other, rep by rep, in one set; targetReps is the total for both sides (12 = 6 per side), ' +
    'and the rep counter counts every rep on either side',
  'one-side':
    'all reps on one side, then all on the other; targetReps is per side, but swonal runs each set once, ' +
    'on one side (one step, one logged set) and does not prompt for the second side yet',
};

const sidesList = SIDES.map((s) => `${s} = ${SIDES_GUIDE[s]}`).join('; ');

/** How to get both sides of a one-side move today, until swonal has per-side steps. */
export const ONE_SIDE_PROGRAMMING =
  'To program both sides of a one-side move, list it twice in a row as two items with the same weight and reps ' +
  '(one per side) in a SUPERSET or CIRCUIT block: each round then runs side 1, then side 2 (in a STRAIGHT_SET block ' +
  'all sets of the first item come before the second). The block\'s restSeconds also runs between the two sides. ' +
  'Say "per side" or "total" in the routine description too.';

/** list_exercises description: what the sides field and the unilateral flag mean. */
export const LIST_EXERCISES_DESCRIPTION =
  'List Tonal exercises filtered by muscle group, accessory, unilateral flag or sides. ' +
  `Each exercise's sides says how its two sides are worked: ${sidesList}. ` +
  'unilateral is true for alternating and one-side.';

/** list_exercises `sides` filter. */
export const SIDES_FILTER_DESCRIPTION =
  'Only exercises worked this way: together (both sides at once), alternating (sides take turns rep by rep; ' +
  'targetReps counts both sides) or one-side (one side, then the other; targetReps is per side).';

/** Per-item targetReps in the workout tools. */
export const TARGET_REPS_DESCRIPTION =
  'Reps per set. Read with the exercise\'s sides (list_exercises): together = reps of the set; ' +
  'alternating = total for both sides (12 = 6 per side); one-side = per side, and each set is done once, ' +
  'on one side (see the tool description for programming both sides).';

/** Appended to the tools that take workout blocks. */
export const SIDES_TOOL_NOTE =
  'Sides (each exercise\'s sides field in list_exercises): alternating targetReps is the total for both sides ' +
  '(12 = 6 per side); one-side targetReps is per side, but swonal runs each set once, on one side. ' +
  ONE_SIDE_PROGRAMMING;
