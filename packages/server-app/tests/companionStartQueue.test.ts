import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

// No React test harness: pins the wiring from source. The Companion's Start queues the workout to the kiosk only
// once its start is out of the way: never for one held (the weight may be on) or refused while another start or
// finish is out, which sends nothing and must not replace the kiosk's queued workout or say it was sent.
const src = (rel: string) => fs.readFileSync(path.resolve(__dirname, '../src/client/src', rel), 'utf8');

describe("the Companion's Start of a workout held or refused while another is out", () => {
  it('reports how the start ended', () => {
    const hook = src('hooks/useSwonalState.ts');
    const start = hook.indexOf('const startWorkoutTemplate = useCallback(');
    const body = hook.slice(start, hook.indexOf('= useCallback(', start + 50));
    expect(body).toContain('Promise<WorkoutStartOutcome>');
    expect(body).toContain("if (transitionHeld()) return 'in_flight';");
    expect(body).toContain("if (stepChangeHeld()) return 'held';");
    expect(body).toContain("return 'started';");
    expect(hook).toContain("export type WorkoutStartOutcome = 'held' | 'in_flight' | 'started' | 'failed';");
  });

  it('queues the workout to the kiosk only after a start that was not held or in flight', () => {
    const view = src('components/CompanionView.tsx');
    const at = view.indexOf('startWorkoutTemplate(tpl)');
    expect(at).toBeGreaterThanOrEqual(0);
    const handler = view.slice(view.lastIndexOf('onClick={', at), view.indexOf('workoutPickerDialogRef.current?.close();', at));
    expect(handler).toContain('void startWorkoutTemplate(tpl).then((outcome) => {');
    const gate = handler.indexOf("if (outcome === 'started' || outcome === 'failed') {");
    expect(gate).toBeGreaterThanOrEqual(0);
    const queue = handler.indexOf('queueTemplateToTonal(tpl.id, tpl.name)');
    expect(queue).toBeGreaterThan(gate);
    // Nowhere else in that handler.
    expect(handler.indexOf('queueTemplateToTonal(', queue + 1)).toBe(-1);
  });
});
