import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

// No React test harness: pins the wiring from source. The Companion's Start queues the workout to the kiosk only
// once the start has been answered: a start that goes ahead clears the kiosk's queued workout, and that must not
// wipe the workout this same tap queues.
const src = (rel: string) =>
  fs.readFileSync(path.resolve(__dirname, '../src/client/src', rel), 'utf8').replace(/\r\n/g, '\n');

describe("the Companion's Start of a workout", () => {
  it('reports how the start ended', () => {
    const hook = src('hooks/useSwonalState.ts');
    const start = hook.indexOf('\n  const startWorkoutTemplate = useCallback(');
    const body = hook.slice(start, hook.indexOf('\n  const ', start + 1));
    expect(body).toContain('Promise<WorkoutStartOutcome>');
    expect(body).toContain("return 'started';");
    expect(body).toContain("return 'failed';");
    expect(hook).toContain("export type WorkoutStartOutcome = 'started' | 'failed';");
  });

  it('queues the workout to the kiosk only after the start was answered', () => {
    const view = src('components/CompanionView.tsx');
    const at = view.indexOf('startWorkoutTemplate(tpl)');
    expect(at).toBeGreaterThanOrEqual(0);
    const handler = view.slice(view.lastIndexOf('onClick={', at), view.indexOf('workoutPickerDialogRef.current?.close();', at));
    expect(handler).toContain('void startWorkoutTemplate(tpl).then(() => queueTemplateToTonal(tpl.id, tpl.name));');
    // Nowhere else in that handler.
    expect(handler.split('queueTemplateToTonal(').length - 1).toBe(1);
  });
});
