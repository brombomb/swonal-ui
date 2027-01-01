import { readFileSync } from 'node:fs';
import { afterEach, expect, it, vi } from 'vitest';
import { createEngageHold } from '../src/client/src/utils/companionEngageHold';

afterEach(() => { vi.useRealTimers(); });

it('cancels a multi-touch hold before Home, weight off or teardown and allows a fresh hold', () => {
  vi.useFakeTimers();
  const engage = vi.fn();
  const holding = vi.fn();
  const hold = createEngageHold(holding);
  hold.begin(engage);
  vi.advanceTimersByTime(200);
  hold.begin(engage);
  vi.advanceTimersByTime(249);
  hold.cancel();
  hold.cancel();
  vi.advanceTimersByTime(500);
  expect(holding).toHaveBeenLastCalledWith(false);
  expect(engage).not.toHaveBeenCalled();
  hold.begin(engage);
  vi.advanceTimersByTime(449);
  expect(engage).not.toHaveBeenCalled();
  vi.advanceTimersByTime(1);
  expect(engage).toHaveBeenCalledTimes(1);
});

it('cancels before changing tabs or sending weight off and on Remote teardown', () => {
  const view = readFileSync('src/client/src/components/CompanionView.tsx', 'utf8');
  expect(view).toMatch(/const selectTab = useCallback\([^{}]+\{\s*cancelHoldEngage\(\);/);
  expect(view).toMatch(/cancelHoldEngage\(\);\s*if \(enabled && swonal.safetyEvent\) return false;\s*return sendWeightEnabled\(enabled, 'preserve'\)/);
  const deps = view.match(/useLayoutEffect\(\(\) => cancelHoldEngage, \[([^\]]+)\]\)/)?.[1];
  expect(deps?.split(',').map(dep => dep.trim())).toEqual(expect.arrayContaining([
    'cancelHoldEngage', 'tab', 'activeUser?.id', 'activeExercise?.id', 'isSyncHub',
    'showInitialBootstrapState', 'telemetry.weight_enabled', 'swonal.safetyEvent',
  ]));
  expect(view).toContain('onClick={() => setWeightEnabled(false)}>WEIGHT OFF');
});

it('gates both engage gestures on cutout while keeping stop and acknowledgment separate', () => {
  const view = readFileSync('src/client/src/components/CompanionView.tsx', 'utf8');
  expect(view).toContain('const canEngage = !telemetry.weight_enabled && !swonal.safetyEvent;');
  expect(view).toContain('if (canEngage) begin(toggleWeight)');
  expect(view).toMatch(/onDoubleClick=\{\(\) => \{\s*if \(canEngage\) \{\s*cancelHoldEngage\(\);\s*toggleWeight\(\)/);
  expect(view).toContain('onClick={swonal.clearSafetyEvent}>Acknowledge');
  expect(view).toContain('disabled={!telemetry.weight_enabled && !!swonal.safetyEvent}');
});
