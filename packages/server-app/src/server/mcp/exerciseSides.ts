import { SIDES, Sides } from '../utils/exerciseFields';

/**
 * What an exercise's `sides` value means when an agent programs it over MCP.
 *
 * An alternating set's target counts both sides, as in Tonal (Tonal logged Alternating Biceps Curl 20 =
 * 10 per side), in one step. A one-side move runs per side (workoutHistory.flattenPlanSteps): each set of
 * its item is two steps, Side 1 then Side 2, with the same targetReps (per side), weight and mode, as the
 * stock Tonal did. The board count is compared to targetReps and logged once per side. An item can opt out
 * with perSide: false (one step per set, one side only), or opt any move in with perSide: true.
 */
export const SIDES_GUIDE: Record<Sides, string> = {
  together: 'both sides at once',
  alternating:
    'sides take turns rep by rep in one set, and targetReps is the total for both sides (12 = 6 per side; ' +
    'the rep counter counts every rep)',
  'one-side':
    'all reps on one side: in a routine each set runs Side 1, then Side 2, as two steps, and targetReps is ' +
    'the reps for each side',
};

const sidesList = SIDES.map((s) => `${s} = ${SIDES_GUIDE[s]}`).join('; ');

/** How a one-side move is programmed: listed once, both sides run automatically. */
export const ONE_SIDE_PROGRAMMING =
  'List a one-side move (e.g. Pallof Press) once: each of its sets runs both sides automatically (Side 1, ' +
  'then Side 2, with a short switch between them), so targetReps is per side. Don\'t add it twice for the ' +
  'two sides (that gives four steps per set); set perSide: false on the item to train one side only.';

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
  '(12 = 6 per side), in one step; one-side = the reps for EACH side: every set runs Side 1, then Side 2, ' +
  'each to this target (with perSide: false, the reps for the one side done).';

/** Per-item perSide in the workout tools. */
export const PER_SIDE_DESCRIPTION =
  'Whether each set runs on both sides, as two steps (Side 1, then Side 2, same reps, weight and mode, ' +
  'with a short switch). Leave it out to follow the exercise: on for one-side moves, off for the rest. ' +
  'false = one side only (one step per set); true = both sides for any move. An item with sourceSet, ' +
  'programLoadPct, setTargets or targetSeconds is run as written: set true to run its sets on both sides.';

/** Appended to the tools that take workout blocks. */
export const SIDES_TOOL_NOTE =
  'Sides (list_exercises): an alternating targetReps counts both sides, in one step per set. ' +
  ONE_SIDE_PROGRAMMING;
