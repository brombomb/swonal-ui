import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

// No React test harness: pins the wiring from source. The "No reps counted" prompt opens without turning the
// weight off, and since it is a modal that makes the page's Weight Off unreachable, it offers its own, wired to
// the lifter's own Weight Off.
const src = (rel: string) =>
  fs.readFileSync(path.resolve(__dirname, '../src/client/src', rel), 'utf8').replace(/\r\n/g, '\n');

describe('the "No reps counted" prompt and the weight', () => {
  it('opens without turning the weight off', () => {
    const hook = src('hooks/useSwonalState.ts');
    const log = hook.indexOf('\n  const logCompletedSet = useCallback(');
    const confirm = hook.indexOf("if (decision.kind === 'confirm') {", log);
    const opened = hook.indexOf("return 'needs_reps';", confirm);
    expect(confirm).toBeGreaterThan(log);
    expect(hook.slice(confirm, opened)).toContain('setRepConfirm({');
    expect(hook.slice(confirm, opened)).not.toContain('disable_weight');
  });

  it('has its own Weight Off button', () => {
    const dialog = src('components/RepCountDialog.tsx');
    expect(dialog).toContain('onWeightOff: () => void;');
    const button = dialog.indexOf('onClick={onWeightOff}');
    expect(button).toBeGreaterThanOrEqual(0);
    // Inside the <dialog>, so it stays reachable while the modal is up.
    expect(button).toBeGreaterThan(dialog.indexOf('<dialog'));
    expect(button).toBeLessThan(dialog.indexOf('</dialog>'));
    expect(dialog.slice(button, dialog.indexOf('</button>', button))).toContain('Weight Off');
  });

  it.each(['components/CompanionView.tsx', 'components/KioskView.tsx'])('%s wires it to the Weight Off', (view) => {
    const source = src(view);
    const at = source.indexOf('<RepCountDialog');
    expect(at).toBeGreaterThanOrEqual(0);
    expect(source.slice(at, source.indexOf('/>', at))).toContain('onWeightOff={() => setWeightEnabled(false)}');
  });
});
