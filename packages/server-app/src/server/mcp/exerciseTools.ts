import { z } from 'zod';
import { ACCESSORIES } from '../accessories';
import { ARM_POSITION_RANGES, ArmAxis } from '../utils/armPositions';
import { MAX_MUSCLE_GROUPS, PLACES, SIDES, TRACKING } from '../utils/exerciseFields';
import { SIDES_GUIDE } from './exerciseSides';

/**
 * The MCP create_exercise / update_exercise tools: what agents are told, and their input. The arguments are
 * checked again with the REST schemas (services/exerciseWrites.ts), so both store an exercise the same way.
 */

/** What place means, and what an off-tonal step does on the Tonal today. */
export const PLACE_DESCRIPTION =
  "Where the move is done: tonal (default, on the Tonal's cables) or off-tonal (away from the machine: " +
  'dumbbells, kettlebells, bodyweight, cardio). An off-tonal move is left out of the Strength Score. ' +
  "On an off-tonal step the Tonal's motor stays at its lowest weight and can't be turned on from the app; the step's " +
  'targetWeightLb is the weight to pick up, and completing the set on the Tonal asks for the reps and the weight used. ' +
  'So program off-tonal items at the weight to pick up, as it is (not per arm, never halved), and only a move with no ' +
  'weight to pick up at the 5 lb minimum. For a move with a weight, set accessory to HANDLES (dumbbells, kettlebells) ' +
  'or BAR (a barbell): with BODYWEIGHT, the off-tonal default, the Tonal shows the rep target instead of the weight and ' +
  'asks only for the reps. Changing place on an exercise that routines already use changes how their saved weights are ' +
  'read (off-tonal: the weight picked up; tonal: per arm), so check those weights too.';

/** What tracking means today. */
export const TRACKING_DESCRIPTION =
  'How the move is measured: reps (default) or time (a plank, a carry, an interval). time is stored, synced and ' +
  'keeps the move out of the Strength Score, but Swonal has no set timer yet: sets are still logged with a rep count.';

export const ACCESSORY_DESCRIPTION =
  'The Tonal attachment the move uses: HANDLES (default for tonal), BAR, ROPE, ANKLE_STRAPS, PILATES_LOOPS, or BODYWEIGHT for a move ' +
  'with no weight to hold (default for off-tonal; see place for off-tonal moves with a weight). Records for a BODYWEIGHT move compare reps, not weight.';

const sidesList = SIDES.map((s) => `${s} = ${SIDES_GUIDE[s]}`).join('; ');

export const CREATE_EXERCISE_DESCRIPTION =
  'Add a custom exercise to the library, e.g. a move the catalog lacks or one done away from the Tonal. ' +
  'Returns the stored exercise: use its id in workout items. A name already in use is refused (the error names ' +
  "that exercise's id): call list_exercises first, and update_exercise to change one. " +
  'Arm positions only matter for tonal moves; leave them out for off-tonal ones. ' +
  'The exercise syncs to the Tonal like any other.';

export const UPDATE_EXERCISE_DESCRIPTION =
  'Change an exercise in the library (a custom one, or a catalog move). Only the fields given change. ' +
  'Returns the stored exercise. Exercises with logged sets keep their history.';

const positionValue = (axis: ArmAxis) =>
  z.number().int().min(ARM_POSITION_RANGES[axis].min).max(ARM_POSITION_RANGES[axis].max);

const positionSet = (axis: ArmAxis) =>
  z
    .array(positionValue(axis))
    .max(ARM_POSITION_RANGES[axis].max)
    .describe(
      `Every ${axis} that counts as aligned; must include the recommended one. Empty = only the recommended one.`
    );

/** The fields create_exercise and update_exercise share (all optional here; create requires name and a muscle group). */
export const exerciseToolFields = {
  muscleGroup: z
    .string()
    .min(1)
    .max(40)
    .optional()
    .describe('Main muscle group, e.g. Chest, Back, Shoulders, Legs, Arms, Core, Full Body.'),
  muscleGroups: z
    .array(z.string().max(40))
    .max(MAX_MUSCLE_GROUPS)
    .optional()
    .describe('Every muscle group the move works, main one first (sets muscleGroup too).'),
  place: z.enum(PLACES).optional().describe(PLACE_DESCRIPTION),
  tracking: z.enum(TRACKING).optional().describe(TRACKING_DESCRIPTION),
  accessory: z.enum(ACCESSORIES).optional().describe(ACCESSORY_DESCRIPTION),
  sides: z.enum(SIDES).optional().describe(`How the two sides are worked: ${sidesList}.`),
  notes: z
    .string()
    .max(500)
    .nullable()
    .optional()
    .describe('A short coaching cue shown during the set; null clears it.'),
  mediaUrl: z
    .string()
    .max(500)
    .nullable()
    .optional()
    .describe('Form demo: a /media/ path or an http(s) URL; null clears it.'),
  recommendedHeight: positionValue('height').optional().describe('Tonal arm height, 1 bottom to 9 top.'),
  recommendedRotation: positionValue('rotation').optional().describe('Arm rotation: 1 stowed, 2-6 latches.'),
  recommendedAngle: positionValue('angle').optional().describe('Arm angle: 1 down to 5 up.'),
  allowedHeights: positionSet('height').optional(),
  allowedRotations: positionSet('rotation').optional(),
  allowedAngles: positionSet('angle').optional(),
};

export const CreateExerciseToolSchema = z.object({
  name: z.string().min(1).max(80).describe('The exercise name, unique in the library.'),
  ...exerciseToolFields,
});

export const UpdateExerciseToolSchema = z.object({
  exerciseId: z.string().uuid(),
  name: z.string().min(1).max(80).optional().describe('A new name, unique in the library.'),
  ...exerciseToolFields,
});

/**
 * The attachment a new exercise gets when the agent names none: BODYWEIGHT for a move done away from the
 * Tonal (it has no Tonal attachment), else the REST default (HANDLES).
 */
export function defaultAccessoryFor(place: string | undefined): 'BODYWEIGHT' | undefined {
  return place === 'off-tonal' ? 'BODYWEIGHT' : undefined;
}
