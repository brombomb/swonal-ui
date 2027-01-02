import { AccessoryType, Exercise } from '../types';
import { withRecommended } from './armPositions';

export type ExercisePlace = NonNullable<Exercise['place']>;
export type ExerciseTracking = NonNullable<Exercise['tracking']>;

/** The Admin "Add Custom Exercise" form's attachment choices (BODYWEIGHT: a move with no Tonal attachment). */
export const CUSTOM_EXERCISE_ACCESSORIES: AccessoryType[] = ['HANDLES', 'BAR', 'ROPE', 'ANKLE_STRAPS', 'PILATES_LOOPS', 'BODYWEIGHT'];

export const PLACE_LABELS: Record<ExercisePlace, string> = {
  tonal: 'On the Tonal',
  'off-tonal': 'Off the Tonal',
};

export const TRACKING_LABELS: Record<ExerciseTracking, string> = {
  reps: 'Reps',
  time: 'Time',
};

/**
 * The attachment to show after the form's place changes: a move done away from the Tonal starts as
 * BODYWEIGHT, and one moved back onto it leaves BODYWEIGHT for HANDLES. Any other pick is kept.
 */
export function accessoryForPlace(place: ExercisePlace, current: AccessoryType): AccessoryType {
  if (place === 'off-tonal') return current === 'HANDLES' ? 'BODYWEIGHT' : current;
  return current === 'BODYWEIGHT' ? 'HANDLES' : current;
}

export interface CustomExerciseForm {
  name: string;
  muscleGroup: string;
  accessory: AccessoryType;
  unilateral: boolean;
  place: ExercisePlace;
  tracking: ExerciseTracking;
  height: number;
  rotation: number;
  angle: number;
  /** Parsed allowed sets (parsePositionSetInput); empty = only the recommended value. */
  allowedHeights: number[];
  allowedRotations: number[];
  allowedAngles: number[];
  mediaUrl: string;
}

/**
 * POST /api/exercises body for the form. Arm positions only matter on the Tonal, so an off-Tonal move
 * leaves them out (the server stores its defaults) instead of sending values the lifter couldn't see.
 */
export function customExerciseBody(form: CustomExerciseForm): Record<string, unknown> {
  const body: Record<string, unknown> = {
    name: form.name.trim(),
    muscleGroup: form.muscleGroup,
    accessory: form.accessory,
    isUnilateral: form.unilateral,
    place: form.place,
    tracking: form.tracking,
    mediaUrl: form.mediaUrl.trim() || null,
  };
  if (form.place === 'tonal') {
    Object.assign(body, {
      recommendedHeight: form.height,
      recommendedRotation: form.rotation,
      recommendedAngle: form.angle,
      // The recommended value always belongs to its set, so the form adds it for you.
      allowedHeights: withRecommended(form.allowedHeights, form.height),
      allowedRotations: withRecommended(form.allowedRotations, form.rotation),
      allowedAngles: withRecommended(form.allowedAngles, form.angle),
    });
  }
  return body;
}

/** Short tags for an exercise in a list: where it's done and how it's measured, when not the usual. */
export function exerciseTags(ex: Pick<Exercise, 'place' | 'tracking'>): string[] {
  const tags: string[] = [];
  if (ex.place === 'off-tonal') tags.push('Off-Tonal');
  if (ex.tracking === 'time') tags.push('Timed');
  return tags;
}
