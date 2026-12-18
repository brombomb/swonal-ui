import { SIDES, Sides } from '../utils/exerciseFields';

/**
 * What an exercise's `sides` value means when an agent programs it over MCP.
 *
 * An alternating set's target counts both sides, as in Tonal (Tonal logged Alternating Biceps Curl 20 =
 * 10 per side). swonal runs one step per set and has no per-side steps yet, so a one-side set is ONE side:
 * the board count is compared to targetReps and the set is logged once. Its targetReps is the reps for that
 * one side, and the kiosk shows "Target 10 reps · one side". An agent that wants both sides programs the
 * second side itself (ONE_SIDE_PROGRAMMING).
 */
export const SIDES_GUIDE: Record<Sides, string> = {
  together: 'both sides at once',
  alternating:
    'sides take turns rep by rep in one set, and targetReps is the total for both sides (12 = 6 per side; ' +
    'the rep counter counts every rep)',
  'one-side':
    'all reps on one side: each set is one step for ONE side, and targetReps is the reps for that one side',
};

const sidesList = SIDES.map((s) => `${s} = ${SIDES_GUIDE[s]}`).join('; ');

/** How to get both sides of a one-side move today, until swonal has per-side steps. */
export const ONE_SIDE_PROGRAMMING =
  'To train both sides of a one-side move, add it twice in a row in a SUPERSET or CIRCUIT block with the same ' +
  'sets, reps and weight (one item per side): each round then runs side 1, then side 2, with the block\'s ' +
  'restSeconds between them (in a STRAIGHT_SET block all sets of the first item would come first). ' +
  'Say "per side" or "total" in the routine description too.';

/** list_exercises description: what the sides field and the unilateral flag mean. */
export const LIST_EXERCISES_DESCRIPTION =
  'List Tonal exercises filtered by muscle group, accessory, unilateral flag, sides, place or tracking. ' +
  `Each exercise's sides says how its two sides are worked: ${sidesList}. ` +
  'unilateral is true for alternating and one-side. ' +
  'place is tonal (on the cables) or off-tonal (away from the machine); tracking is reps or time ' +
  '(create_exercise explains both). catalogKey null marks the lifter\'s own exercises.';

/** list_exercises `sides` filter. */
export const SIDES_FILTER_DESCRIPTION = 'Only exercises with this sides value (see the tool description).';

/** Per-item targetReps in the workout tools. */
export const TARGET_REPS_DESCRIPTION =
  'Reps per set, read with the exercise\'s sides (list_exercises): alternating = total for both sides ' +
  '(12 = 6 per side); one-side = the reps for ONE side, done in that step.';

/** Appended to the tools that take workout blocks. */
export const SIDES_TOOL_NOTE =
  'Sides (list_exercises): an alternating targetReps counts both sides; a one-side item is ONE side per set. ' +
  ONE_SIDE_PROGRAMMING;
