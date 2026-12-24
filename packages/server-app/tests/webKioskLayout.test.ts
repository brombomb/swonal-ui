import { describe, expect, it } from 'vitest';
import fs from 'node:fs';
import path from 'node:path';

// No React test harness: pin the web kiosk's order, and what must not reach its load dial, from the source.
const view = fs
  .readFileSync(path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'), 'utf8')
  .replace(/\r\n/g, '\n');
const stage = view.slice(view.indexOf('<main '), view.indexOf('</main>'));
const at = (text: string): number => {
  const i = stage.indexOf(text);
  expect(i, text).toBeGreaterThanOrEqual(0);
  return i;
};

describe("the web kiosk is grouped like the machine's own screen", () => {
  it('goes exercise, setup, set, live form, weight, coach', () => {
    const order = [
      'activeExercise?.name',
      'upNextLabel(',
      'stepRoutine(-1)',
      "openLibrary('routines')",
      'stepRoutine(1)',
      'formatArmTarget(activeExercise)}</span>',
      'ATTACHMENT_BUTTONS.map(',
      'MODE_PILLS.map(',
      'Completed Reps',
      'completeSet()',
      'Rest Timer',
      'symmetryMetrics.leftLoadPct',
      'onClick={toggleWeight}',
      'PR 1RM',
      'Voice Coach (',
    ].map(at);
    expect(order).toEqual([...order].sort((a, b) => a - b));
  });

  it('labels the pick-one modes apart from the optional assists', () => {
    expect(stage).toMatch(/id === 'standard' && \([\s\S]{0,120}?MODE · pick one/);
    expect(stage).toMatch(/id === 'spotter' && \([\s\S]{0,120}?ASSIST · optional, adds to mode/);
  });
});

describe('live form', () => {
  it('shows as soon as the weight is on, before the first rep', () => {
    expect(stage).toMatch(/telemetry\.weight_enabled \|\| telemetry\.rep_count > 0\) && \(\s*<section/);
  });
});

describe('SAFETY nothing covers or moves the web kiosk WEIGHT OFF', () => {
  it('keeps the rest timer out of the dial and in the room kept above it', () => {
    const dial = stage.slice(at('onClick={toggleWeight}'));
    expect(dial).not.toContain('restSecondsRemaining');
    expect(stage).toMatch(/<div className="h-\[104px\] shrink-0">\s*\{restSecondsRemaining > 0 \? \(/);
  });

  it('lays warnings over the exercise card, out of the column', () => {
    const cutout = view.indexOf('{safetyEvent && (');
    expect(cutout).toBeGreaterThanOrEqual(0);
    expect(cutout).toBeLessThan(view.indexOf('<main '));
    expect(view.slice(cutout - 200, cutout)).toContain('absolute inset-x-0 top-4');
  });
});
