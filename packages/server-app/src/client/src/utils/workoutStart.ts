import { isAccessoryType, resolveAccessory } from './accessories';
import type { Exercise, WorkoutTemplate } from '../types';

// The socket broadcasts invalidations without row IDs. Track them across both
// calendar preflight and session creation, then compare only the selected rows.
let revision = 0;
export function invalidateWorkoutData() { revision++; }
export function workoutRevision() { return revision; }

// A trainer start can announce its new owner before answering the HTTP request.
// A manual switch, or leaving and returning to that owner, is a different selection.
export function startOwnerMatches(target: string, chosen: string | null, changes: number, switched: boolean) {
  return !switched && (changes === 0 || (changes === 1 && chosen === target));
}

export function shouldQueueAfterStart(result: 'started' | 'failed' | 'superseded', native: boolean) {
  return result === 'started' || (result === 'failed' && !native);
}

export async function readCurrentTemplate(userId: string, id: string, signal: AbortSignal,
  displayed?: WorkoutTemplate): Promise<WorkoutTemplate> {
  const before = revision;
  const response = await fetch('/api/templates?archived=include&userId=' + encodeURIComponent(userId), {
    signal, cache: 'no-store',
  });
  if (!response.ok) throw new Error('Could not verify workout');
  const templates: WorkoutTemplate[] = await response.json();
  const latest = templates.find(t => t.id === id && t.userId === userId);
  if (before !== revision || signal.aborted || !latest || (displayed && (displayed.userId !== userId ||
      displayed.id !== id ||
      // Standalone catalog templates are already archived to keep them out of Saved routines.
      (latest.archivedAt ?? null) !== (displayed.archivedAt ?? null) ||
      JSON.stringify(latest.blocks) !== JSON.stringify(displayed.blocks)))) {
    throw new Error('Workout changed. Refresh before starting.');
  }
  return latest;
}

// Older kiosks only reflect visibility in the open attribute. Close children
// before the library so the fallback can remove its shared backdrop.
export function closeTrainingDialogs(engaged: boolean, ...dialogs: (Pick<HTMLDialogElement, 'hasAttribute' | 'close'> | null)[]) {
  if (!engaged) return;
  for (const dialog of dialogs) {
    if (dialog?.hasAttribute('open')) dialog.close();
  }
}

export async function unchangedWorkout(owner: string, template: Pick<WorkoutTemplate, 'id' | 'blocks'>,
  exercises: Exercise[]) {
  const before = revision;
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 5000);
  try {
    const [latest, response] = await Promise.all([
      readCurrentTemplate(owner, template.id, controller.signal),
      fetch('/api/exercises', { signal: controller.signal, cache: 'no-store' }),
    ]);
    if (!response.ok || JSON.stringify(latest.blocks) !== JSON.stringify(template.blocks)) return false;
    const current: Exercise[] = await response.json();
    return before === revision && template.blocks.every(block => block.items.every(({ exerciseId }) => {
      const old = exercises.find(e => e.id === exerciseId);
      const next = current.find(e => e.id === exerciseId);
      return old && next && old.accessory === next.accessory && old.place === next.place &&
        old.unilateral === next.unilateral && old.sides === next.sides && old.tracking === next.tracking;
    }));
  } catch {
    return false;
  } finally {
    controller.abort(); // Also stop a sibling read if the other request failed.
    clearTimeout(timeout);
  }
}


export function canLoadExercise(exercise: Exercise | undefined, accessory?: string | null) {
  return !!exercise && isAccessoryType(exercise.accessory) &&
    isAccessoryType(resolveAccessory(exercise.accessory, accessory));
}

// A later session for the same lifter also invalidates this start.
export function sessionMatchesStart(requested: string | undefined, current: string | null) {
  return !!requested && requested === current;
}

export async function verifyWorkoutRevision(owner: string, template: Pick<WorkoutTemplate, 'id' | 'blocks'>,
  exercises: Exercise[], stillSelected: () => boolean = () => true) {
  // Only the reads are retried. Each request has a timeout, but a burst of
  // unrelated broadcasts cannot exhaust the selection's opportunity to settle.
  while (stillSelected()) {
    const before = revision;
    const matches = await unchangedWorkout(owner, template, exercises);
    if (!stillSelected()) return null;
    if (before === revision) return matches ? before : null;
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  return null;
}

export function canLogRoutineSet(installed: string | null, rendered: string | null, shared: string | null) {
  return !!installed && installed === rendered && installed === shared;
}
