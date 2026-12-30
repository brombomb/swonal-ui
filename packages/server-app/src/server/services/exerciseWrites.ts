import { Exercise, Prisma } from '@prisma/client';
import { z } from 'zod';
import { AccessorySchema } from '../accessories';
import { prisma } from '../db';
import {
  allowedSetError,
  parsePositionSet,
  positionSetSchema,
  positionValueSchema,
  serializeAllowedPositions,
} from '../utils/armPositions';
import {
  explicitFieldsForCreate,
  fieldsForUpdate,
  MuscleGroupListSchema,
  PLACES,
  SIDES,
  TRACKING,
} from '../utils/exerciseFields';

/**
 * Creating and editing exercises, shared by REST (POST / PATCH /api/exercises) and the MCP
 * create_exercise / update_exercise tools, so both validate and store an exercise the same way.
 */

export const SafeMediaUrlSchema = z
  .string()
  .max(500)
  .refine((v) => v.startsWith('/media/') || /^https?:\/\//i.test(v), 'mediaUrl must be a /media/ path or http(s) URL');

export const ExerciseBaseSchema = z.object({
  name: z.string().min(1).max(80),
  // Short coaching cue shown during the set. Trimmed; null or "" clears it, leaving it out keeps it.
  notes: z
    .string()
    .trim()
    .max(500)
    .nullable()
    .optional()
    .transform((v) => (v === '' ? null : v)),
  // Required on create unless muscleGroups gives it (its first entry).
  muscleGroup: z.string().min(1).max(40).optional(),
  accessory: AccessorySchema,
  unilateral: z.boolean().optional(),
  isUnilateral: z.boolean().optional(),
  recommendedHeight: positionValueSchema('height'),
  recommendedRotation: positionValueSchema('rotation'),
  recommendedAngle: positionValueSchema('angle'),
  allowedHeights: positionSetSchema('height'),
  allowedRotations: positionSetSchema('rotation'),
  allowedAngles: positionSetSchema('angle'),
  mediaUrl: SafeMediaUrlSchema.nullable().optional(),
  // Optional; left out on update = keep. muscleGroups (main one first) also sets muscleGroup, and
  // sides also sets unilateral.
  muscleGroups: MuscleGroupListSchema.optional(),
  place: z.enum(PLACES).optional(),
  sides: z.enum(SIDES).optional(),
  tracking: z.enum(TRACKING).optional(),
});

export const CreateExerciseSchema = ExerciseBaseSchema.extend({
  accessory: ExerciseBaseSchema.shape.accessory.default('HANDLES'),
  recommendedHeight: ExerciseBaseSchema.shape.recommendedHeight.default(4),
  recommendedRotation: ExerciseBaseSchema.shape.recommendedRotation.default(2),
  recommendedAngle: ExerciseBaseSchema.shape.recommendedAngle.default(1),
  allowedHeights: ExerciseBaseSchema.shape.allowedHeights.default([]),
  allowedRotations: ExerciseBaseSchema.shape.allowedRotations.default([]),
  allowedAngles: ExerciseBaseSchema.shape.allowedAngles.default([]),
});

export const UpdateExerciseSchema = ExerciseBaseSchema.partial();

export type CreateExerciseInput = z.infer<typeof CreateExerciseSchema>;
export type UpdateExerciseInput = z.infer<typeof UpdateExerciseSchema>;

/** A write refused for a reason the caller should see: REST answers with [status], MCP with the message. */
export class ExerciseWriteError extends Error {
  constructor(
    readonly status: 400 | 404 | 409,
    message: string,
    /** For a name that is taken: the exercise that has it. */
    readonly existingId?: string
  ) {
    super(message);
    this.name = 'ExerciseWriteError';
  }
}

/**
 * Stores a new exercise. A name that exists:
 * - `replace` (REST, as before): that row is updated instead (and restored if it was deleted). The newer
 *   fields and unilateral are an update there, so a client that doesn't send them (an older one) keeps the
 *   stored values instead of resetting them to the defaults.
 * - `refuse` (MCP): a live exercise with that name is left alone ([ExerciseWriteError] 409 naming it), so an
 *   agent can't overwrite a catalog move by creating one with its name. A deleted one is restored as with
 *   `replace`: names are unique, so it would block the name for good otherwise.
 */
export async function createExercise(
  parsed: CreateExerciseInput,
  options: { onNameTaken: 'replace' | 'refuse' }
): Promise<Exercise> {
  const positionError = allowedSetError(parsed);
  if (positionError) throw new ExerciseWriteError(400, positionError);
  const {
    isUnilateral,
    unilateral,
    allowedHeights,
    allowedRotations,
    allowedAngles,
    muscleGroups,
    place,
    sides,
    tracking,
    ...rest
  } = parsed;
  const muscleGroup = rest.muscleGroup ?? muscleGroups?.[0];
  if (!muscleGroup) throw new ExerciseWriteError(400, 'muscleGroup or muscleGroups is required');
  const allowed = serializeAllowedPositions({ allowedHeights, allowedRotations, allowedAngles });
  const given = {
    muscleGroup,
    muscleGroups,
    unilateral: unilateral ?? isUnilateral ?? false,
    place,
    sides,
    tracking,
  };
  // The update only goes through while the row still has that name and the stored list and sides it was
  // worked out from, and reads again otherwise (a concurrent rename then sends it down the create path).
  for (let attempt = 1; attempt <= 5; attempt++) {
    const existing = await prisma.exercise.findUnique({ where: { name: rest.name } });
    if (!existing) {
      try {
        return await prisma.exercise.create({
          data: { ...rest, ...allowed, ...explicitFieldsForCreate(given), mediaUrl: rest.mediaUrl || null },
        });
      } catch (err) {
        // Created by a concurrent request in between: read it again.
        if (!(err instanceof Prisma.PrismaClientKnownRequestError && err.code === 'P2002')) throw err;
      }
      continue;
    }
    if (options.onNameTaken === 'refuse' && existing.deletedAt === null) {
      throw new ExerciseWriteError(
        409,
        `An exercise named "${existing.name}" already exists (id ${existing.id}). ` +
          'Use that one, or pick another name.',
        existing.id
      );
    }
    const { count } = await prisma.exercise.updateMany({
      where: {
        id: existing.id,
        name: rest.name,
        muscleGroups: existing.muscleGroups,
        sides: existing.sides,
        mediaUrl: existing.mediaUrl,
        videoPackMediaUrl: existing.videoPackMediaUrl,
        // A restore only goes through while the row is still deleted: if a concurrent create restored it first,
        // this matches nothing and the loop reads the live row again (refused in 'refuse' mode).
        deletedAt: existing.deletedAt,
      },
      data: {
        ...rest,
        ...allowed,
        ...fieldsForUpdate({ ...given, unilateral: unilateral ?? isUnilateral }, existing),
        mediaUrl: existing.videoPackMediaUrl && rest.mediaUrl === existing.videoPackMediaUrl
          ? existing.mediaUrl : rest.mediaUrl || null,
        videoPackMediaUrl: existing.videoPackMediaUrl && rest.mediaUrl === existing.videoPackMediaUrl
          ? existing.videoPackMediaUrl : null,
        deletedAt: null,
      },
    });
    if (count === 1) return prisma.exercise.findUniqueOrThrow({ where: { id: existing.id } });
  }
  throw new ExerciseWriteError(409, 'The exercise kept changing during this update; try again.');
}

/** Runs [write]; a rename onto a name another exercise has is refused (409) instead of failing as a server error. */
async function renameGuard<T>(name: string | undefined, write: () => Promise<T>): Promise<T> {
  try {
    return await write();
  } catch (err) {
    if (name !== undefined && err instanceof Prisma.PrismaClientKnownRequestError && err.code === 'P2002') {
      throw new ExerciseWriteError(409, `An exercise named "${name}" already exists.`);
    }
    throw err;
  }
}

/**
 * Applies a partial edit to a live exercise; fields left out keep their stored values.
 *
 * The write is worked out from the row it read (a muscleGroup alone moves to the front of the stored
 * list, unilateral alone keeps a one-sided sides, the positions are checked merged). So it only goes
 * through while the columns it read are unchanged; an edit committed in between makes it read again
 * instead of writing over that change with values derived from older ones.
 */
export async function updateExercise(id: string, parsed: UpdateExerciseInput): Promise<Exercise> {
  const {
    isUnilateral,
    unilateral,
    allowedHeights,
    allowedRotations,
    allowedAngles,
    muscleGroups,
    place,
    sides,
    tracking,
    ...rest
  } = parsed;
  for (let attempt = 1; attempt <= 5; attempt++) {
    const existing = await prisma.exercise.findFirst({ where: { id, deletedAt: null } });
    if (!existing) throw new ExerciseWriteError(404, 'Exercise not found');
    // Validate the merged result so a partial update can't strand recommended* outside its set.
    const positionError = allowedSetError({
      recommendedHeight: parsed.recommendedHeight ?? existing.recommendedHeight,
      recommendedRotation: parsed.recommendedRotation ?? existing.recommendedRotation,
      recommendedAngle: parsed.recommendedAngle ?? existing.recommendedAngle,
      allowedHeights: allowedHeights ?? parsePositionSet(existing.allowedHeights),
      allowedRotations: allowedRotations ?? parsePositionSet(existing.allowedRotations),
      allowedAngles: allowedAngles ?? parsePositionSet(existing.allowedAngles),
    });
    if (positionError) throw new ExerciseWriteError(400, positionError);
    const { count } = await renameGuard(rest.name, () =>
      prisma.exercise.updateMany({
        where: {
          id: existing.id,
          deletedAt: null,
          muscleGroup: existing.muscleGroup,
          muscleGroups: existing.muscleGroups,
          unilateral: existing.unilateral,
          place: existing.place,
          sides: existing.sides,
          tracking: existing.tracking,
          recommendedHeight: existing.recommendedHeight,
          recommendedRotation: existing.recommendedRotation,
          recommendedAngle: existing.recommendedAngle,
          allowedHeights: existing.allowedHeights,
          allowedRotations: existing.allowedRotations,
          allowedAngles: existing.allowedAngles,
          mediaUrl: existing.mediaUrl,
          videoPackMediaUrl: existing.videoPackMediaUrl,
        },
        data: {
          ...rest,
          ...(rest.mediaUrl !== undefined ? (
            existing.videoPackMediaUrl && rest.mediaUrl === existing.videoPackMediaUrl
              ? { mediaUrl: existing.mediaUrl }
              : { videoPackMediaUrl: null }
          ) : {}),
          ...serializeAllowedPositions({ allowedHeights, allowedRotations, allowedAngles }),
          ...fieldsForUpdate(
            {
              muscleGroup: rest.muscleGroup,
              muscleGroups,
              unilateral: unilateral ?? isUnilateral,
              place,
              sides,
              tracking,
            },
            existing
          ),
        },
      })
    );
    if (count === 1) return prisma.exercise.findUniqueOrThrow({ where: { id } });
  }
  throw new ExerciseWriteError(409, 'The exercise kept changing during this update; try again.');
}
