import { afterEach, expect, it, vi } from 'vitest';
import { stepLoadMessage } from '../src/client/src/utils/motorCommands';
import { canLogRoutineSet, canLoadExercise, sessionMatchesStart, verifyWorkoutRevision, workoutRevision, invalidateWorkoutData, unchangedWorkout, closeTrainingDialogs, readCurrentTemplate, shouldQueueAfterStart, startOwnerMatches } from '../src/client/src/utils/workoutStart';
import type { Exercise, WorkoutTemplate } from '../src/client/src/types';

afterEach(() => { vi.unstubAllGlobals(); vi.useRealTimers(); });

it('keeps the trainer-activated owner but never a different, manually chosen or reselected lifter', () => {
  expect(startOwnerMatches('B', 'A', 0, false)).toBe(true);
  expect(startOwnerMatches('B', 'B', 1, false)).toBe(true);
  expect(startOwnerMatches('B', 'C', 1, false)).toBe(false);
  expect(startOwnerMatches('B', 'B', 1, true)).toBe(false);
  expect(startOwnerMatches('B', 'B', 2, false)).toBe(false);
});

it('queues refused ordinary workouts, never refused native or superseded choices', () => {
  for (const native of [false, true]) {
    expect(shouldQueueAfterStart('started', native)).toBe(true);
    expect(shouldQueueAfterStart('failed', native)).toBe(!native);
    expect(shouldQueueAfterStart('superseded', native)).toBe(false);
  }
});

it('dismisses stacked attribute-only dialogs on engagement and ignores closed dialogs', () => {
  const open = new Set(['phone', 'library']);
  const closed: string[] = [];
  const dialog = (id: string) => ({
    hasAttribute: (key: string) => key === 'open' && open.has(id),
    close: () => { open.delete(id); closed.push(id); },
  });
  const stack = [dialog('phone'), null, dialog('music'), dialog('library')];
  closeTrainingDialogs(false, ...stack);
  expect(closed).toEqual([]);
  closeTrainingDialogs(true, ...stack);
  closeTrainingDialogs(true, ...stack);
  expect(closed).toEqual(['phone', 'library']);
  expect(open.size).toBe(0);
});

it('refuses same-ID load edits and returns only the current prescription on retry', async () => {
  const template = (targetWeightLb: number) => ({
    id: 'routine', userId: 'owner', blocks: [{ items: [{ targetWeightLb }] }],
  } as WorkoutTemplate);
  const signal = new AbortController().signal;
  vi.stubGlobal('fetch', async () => Response.json([template(10)]));
  await expect(readCurrentTemplate('owner', 'routine', signal, template(60))).rejects.toThrow('changed');
  await expect(readCurrentTemplate('owner', 'routine', signal, template(10))).resolves.toEqual(template(10));
  await expect(readCurrentTemplate('other', 'routine', signal)).rejects.toThrow('changed');
});

it('accepts an archived catalog preview but rejects a routine archived after preview', async () => {
  const template = { id: 'catalog', userId: 'owner', blocks: [] } as unknown as WorkoutTemplate;
  const catalog = { ...template, archivedAt: '2026-12-28T01:00:00Z' };
  const signal = new AbortController().signal;
  vi.stubGlobal('fetch', async () => Response.json([catalog]));
  await expect(readCurrentTemplate('owner', 'catalog', signal, catalog)).resolves.toEqual(catalog);
  await expect(readCurrentTemplate('owner', 'catalog', signal, template)).rejects.toThrow('changed');
});

it('rejects a delayed calendar read invalidated before its response', async () => {
  vi.stubGlobal('fetch', async () => {
    invalidateWorkoutData();
    return Response.json([{ id: 'routine', userId: 'owner', blocks: [] }]);
  });
  await expect(readCurrentTemplate('owner', 'routine', new AbortController().signal)).rejects.toThrow('changed');
});

it('accepts unrelated edits but refuses a changed attachment during start', async () => {
  const template = { id: 'routine', userId: 'owner', blocks: [{ items: [{ exerciseId: 'press' }] }] } as WorkoutTemplate;
  const old = [{ id: 'press', accessory: 'BAR' }] as Exercise[];
  let accessory = 'BAR';
  vi.stubGlobal('fetch', async (url: string) => Response.json(url === '/api/exercises'
    ? [{ id: 'press', accessory, mediaUrl: '/updated' }] : [template, { id: 'other' }]));
  invalidateWorkoutData();
  expect(await unchangedWorkout('owner', template, old)).toBe(true);
  accessory = 'HANDLES';
  expect(await unchangedWorkout('owner', template, old)).toBe(false);
});

it('retries invalidated reads and rejects a different session observed during verification', async () => {
  const template = { id: 'routine', userId: 'owner', blocks: [{ items: [{ exerciseId: 'press' }] }] } as WorkoutTemplate;
  const exercises = [{ id: 'press', accessory: 'BAR' }] as Exercise[];
  let current = 'A';
  let checks = 0;
  vi.stubGlobal('fetch', async (url: string) => {
    if (url !== '/api/exercises') return Response.json([template]);
    if (++checks === 1) invalidateWorkoutData();
    else current = 'B';
    return Response.json(exercises);
  });
  const verified = await verifyWorkoutRevision('owner', template, exercises);
  expect(verified).toBe(workoutRevision());
  expect(checks).toBe(2);
  expect(sessionMatchesStart('A', current)).toBe(false);
  expect(sessionMatchesStart('A', null)).toBe(false);
  expect(sessionMatchesStart('B', current)).toBe(true);
  expect(stepLoadMessage('load', 'owner', 'BAR', null, 'A')).toMatchObject({ sessionId: 'A' });
});

it('withholds BAR loads until the exercise bootstrap resolves', () => {
  expect(canLoadExercise(undefined, 'BAR')).toBe(false);
  expect(canLoadExercise({ id: 'press' } as Exercise, 'BAR')).toBe(false);
  expect(canLoadExercise({ id: 'press', accessory: 'BAR' } as Exercise, 'BAR')).toBe(true);
});

it('rechecks the selection after a burst of unrelated edits, for acceptance and refusal', async () => {
  const template = { id: 'routine', userId: 'owner', blocks: [{ items: [{ exerciseId: 'press' }] }] } as WorkoutTemplate;
  const exercises = [{ id: 'press', accessory: 'BAR' }] as Exercise[];
  vi.useFakeTimers();
  let changes = 6;
  vi.stubGlobal('fetch', async (url: string, options: RequestInit) => {
    expect(options.method ?? 'GET').toBe('GET');
    if (url !== '/api/exercises') return Response.json([template]);
    await new Promise(resolve => setTimeout(resolve, 1000));
    if (changes > 0) {
      changes--;
      invalidateWorkoutData();
    }
    return Response.json(exercises);
  });
  const verification = verifyWorkoutRevision('owner', template, exercises);
  await vi.advanceTimersByTimeAsync(8000);
  expect(await verification).toBe(workoutRevision());
  expect(changes).toBe(0);
  expect(shouldQueueAfterStart('started', false)).toBe(true);
  expect(shouldQueueAfterStart('failed', false)).toBe(true);
});

it('retains the step through provisional Finish and rollback, but never across replacement', () => {
  expect(sessionMatchesStart('A', null)).toBe(false);
  expect(canLogRoutineSet('A', 'A', null)).toBe(false);
  expect(sessionMatchesStart('A', 'A')).toBe(true);
  expect(canLogRoutineSet('A', 'A', 'A')).toBe(true);
  expect(sessionMatchesStart('A', 'B')).toBe(false);
  expect(canLogRoutineSet('A', 'B', 'B')).toBe(false);
  expect(canLogRoutineSet('A', 'A', 'B')).toBe(false);
  expect(canLogRoutineSet(null, null, null)).toBe(false);
});

it('binds a Free Lift reset to an idle trainer and leaves ordinary unbound picks alone', () => {
  const reset = stepLoadMessage('reset', 'owner', 'HANDLES', null, null);
  expect(reset).toMatchObject({ requireNoSession: true, accessory: 'HANDLES', userId: 'owner' });
  expect(reset).not.toHaveProperty('sessionId');
  expect(stepLoadMessage('pick', 'owner', 'BAR', null)).not.toHaveProperty('requireNoSession');
});

it('stops verification when a new selection supersedes a pending catalog read', async () => {
  let selected = true;
  const template = { id: 'routine', userId: 'owner', blocks: [] } as unknown as WorkoutTemplate;
  const read = vi.fn(async (url: string) => {
    selected = false;
    invalidateWorkoutData();
    return Response.json(url === '/api/exercises' ? [] : [template]);
  });
  vi.stubGlobal('fetch', read);
  expect(await verifyWorkoutRevision('owner', template, [], () => selected)).toBeNull();
  expect(read).toHaveBeenCalledTimes(2);
});
