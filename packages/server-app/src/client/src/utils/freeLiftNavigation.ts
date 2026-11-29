/**
 * The exercise the free-lift prev/next buttons move to. When the current exercise isn't in the
 * library (deleted, or left over from a routine step whose exercise is missing), next starts at the
 * first exercise and previous at the last, so the buttons keep working.
 */
export function nextFreeLiftExercise<T extends { id: string }>(
  exercises: readonly T[],
  currentId: string | null,
  delta: number
): T | null {
  if (exercises.length === 0) return null;
  const idx = currentId ? exercises.findIndex((e) => e.id === currentId) : -1;
  if (idx < 0) return delta < 0 ? exercises[exercises.length - 1] : exercises[0];
  return exercises[(((idx + delta) % exercises.length) + exercises.length) % exercises.length];
}
