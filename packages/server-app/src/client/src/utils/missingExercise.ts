/**
 * The step's (or selection's) exercise id when it isn't in the library (deleted, or a routine from
 * another install). Null until the library has loaded, so nothing is reported during startup; once
 * loaded, an empty library still reports the id (e.g. the last exercise was removed).
 */
export function findMissingExerciseId(
  exercises: readonly { id: string }[],
  targetId: string | null | undefined,
  libraryLoaded: boolean
): string | null {
  if (!targetId || !libraryLoaded) return null;
  return exercises.some((e) => e.id === targetId) ? null : targetId;
}
