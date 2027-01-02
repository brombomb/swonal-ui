import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  formatTimedSeconds,
  isOffTonalTimedExercise,
  nextFreeLiftTimedDuration,
  resolveEffectiveTimedSeconds,
  resolveTimedAutoLogReps,
  timedPhaseLabel,
  TimedSetMachine,
} from '../src/client/src/utils/timedSet';

describe('timedSet formatting and helpers', () => {
  it('formats durations as abbreviated seconds-only values', () => {
    expect(formatTimedSeconds(30)).toBe('30s');
    expect(formatTimedSeconds(22)).toBe('22s');
    expect(formatTimedSeconds(8)).toBe('8s');
    expect(formatTimedSeconds(0)).toBe('0s');
    expect(formatTimedSeconds(90)).toBe('90s');
    expect(formatTimedSeconds(-4)).toBe('0s');
  });

  it('cycles Free Lift timed duration presets and turns off', () => {
    expect(nextFreeLiftTimedDuration(null)).toBe(30);
    expect(nextFreeLiftTimedDuration(30)).toBe(45);
    expect(nextFreeLiftTimedDuration(45)).toBe(60);
    expect(nextFreeLiftTimedDuration(60)).toBe(90);
    expect(nextFreeLiftTimedDuration(90)).toBeNull();
  });

  it('identifies canonical off-tonal place independently of bodyweight attachment', () => {
    expect(isOffTonalTimedExercise({ place: 'off-tonal', accessory: 'HANDLES' })).toBe(true);
    expect(isOffTonalTimedExercise({ place: 'tonal', accessory: 'BODYWEIGHT' })).toBe(true);
    expect(isOffTonalTimedExercise({ place: 'tonal', accessory: 'HANDLES' })).toBe(false);
  });

  it('uses Free Lift timed duration only outside routines', () => {
    expect(resolveEffectiveTimedSeconds(null, 45)).toBe(45);
    expect(resolveEffectiveTimedSeconds(undefined, 45)).toBe(45);
    expect(resolveEffectiveTimedSeconds({ targetSeconds: undefined }, 45)).toBe(0);
    expect(resolveEffectiveTimedSeconds({ targetSeconds: null }, 45)).toBe(0);
    expect(resolveEffectiveTimedSeconds({ targetSeconds: 30 }, 45)).toBe(30);
  });
});

describe('TimedSetMachine', () => {
  it('runs off-Tonal 8-second count-in -> work countdown -> completion', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('off-tonal-1', 30, true, false);

    const idle = m.snapshot(0);
    expect(idle.phase).toBe('idle');
    expect(idle.displaySeconds).toBe(30);
    expect(formatTimedSeconds(idle.displaySeconds!)).toBe('30s');
    expect(timedPhaseLabel(idle.phase, true, false)).toBe('TIMED SET');

    // Start enters 8s count-in
    const started = m.startOrToggle(1000, true);
    expect(started.state.phase).toBe('count_in');
    expect(started.state.displaySeconds).toBe(8);
    expect(formatTimedSeconds(started.state.displaySeconds!)).toBe('8s');
    expect(timedPhaseLabel(started.state.phase, true, false)).toBe('GET READY');

    // At 3s left in count-in -> tick cue
    const at3 = m.tick(6000, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(at3.state.phase).toBe('count_in');
    expect(at3.state.displaySeconds).toBe(3);
    expect(at3.cue).toBe('tick');

    // End of 8s count-in -> starts 30s work countdown
    const workStart = m.tick(9000, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(workStart.state.phase).toBe('work');
    expect(workStart.state.displaySeconds).toBe(30);
    expect(timedPhaseLabel(workStart.state.phase, true, false)).toBe('TIME LEFT');
    expect(workStart.cue).toBe('final');

    // 8s elapsed -> 22s remaining
    const mid = m.tick(17000, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(mid.state.phase).toBe('work');
    expect(mid.state.displaySeconds).toBe(22);

    // Completion at 9000 + 30000 = 39000
    const done = m.tick(39000, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(done.state.phase).toBe('completed');
    expect(done.state.displaySeconds).toBe(0);
    expect(done.workCompletedNow).toBe(true);
    expect(done.cue).toBe('final');
    expect(timedPhaseLabel(done.state.phase, true, false)).toBe('TIME UP');
  });

  it('allows skipping off-Tonal count-in directly into work countdown', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('off-tonal-skip', 20, true, false);

    m.startOrToggle(1000, true);
    const skipped = m.skipCountIn(3000);
    expect(skipped.state.phase).toBe('work');
    expect(skipped.state.displaySeconds).toBe(20);
    expect(skipped.cue).toBe('final');
  });

  it('starts on-Tonal work automatically on weight engage and safely pauses on early disengage', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('on-tonal-1', 30, false, false);

    // Weight off -> stays idle
    const waiting = m.tick(1000, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(waiting.state.phase).toBe('idle');
    expect(waiting.state.displaySeconds).toBe(30);
    expect(timedPhaseLabel(waiting.state.phase, false, false)).toBe('ENGAGE');

    // Weight engages -> immediately starts work (no 8s count-in)
    const engaged = m.tick(2000, { weightEnabled: true, hardwareConnected: true, resting: false });
    expect(engaged.state.phase).toBe('work');
    expect(engaged.state.displaySeconds).toBe(30);
    expect(timedPhaseLabel(engaged.state.phase, false, true)).toBe('TIME LEFT');

    // 8s later -> 22s left
    const mid = m.tick(10000, { weightEnabled: true, hardwareConnected: true, resting: false });
    expect(mid.state.displaySeconds).toBe(22);

    // Early weight disengage -> safely pauses at 22s
    const paused = m.tick(10100, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(paused.state.phase).toBe('paused');
    expect(paused.state.displaySeconds).toBe(22);
    expect(timedPhaseLabel(paused.state.phase, false, false)).toBe('PAUSED');

    // Remains paused while weight stays off
    const stillPaused = m.tick(15100, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(stillPaused.state.phase).toBe('paused');
    expect(stillPaused.state.displaySeconds).toBe(22);

    // Re-engaging weight resumes from remaining ~21.9s
    const resumed = m.tick(16000, { weightEnabled: true, hardwareConnected: true, resting: false });
    expect(resumed.state.phase).toBe('work');
    expect(resumed.state.displaySeconds).toBe(22);

    // Completes at 38000 -> RELEASE while weight still on, TIME UP after weight off
    const doneOn = m.tick(38000, { weightEnabled: true, hardwareConnected: true, resting: false });
    expect(doneOn.state.phase).toBe('completed');
    expect(doneOn.state.displaySeconds).toBe(0);
    expect(doneOn.workCompletedNow).toBe(true);
    expect(timedPhaseLabel(doneOn.state.phase, false, true)).toBe('RELEASE');

    const doneOff = m.tick(39000, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(doneOff.state.phase).toBe('completed');
    expect(doneOff.state.displaySeconds).toBe(0);
    expect(timedPhaseLabel(doneOff.state.phase, false, false)).toBe('TIME UP');
  });

  it('emits final cue when startOrToggle skips count-in', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('off-tonal-start-now', 25, true, false);

    m.startOrToggle(1000, true);
    const skipped = m.startOrToggle(3000, true);
    expect(skipped.state.phase).toBe('work');
    expect(skipped.state.displaySeconds).toBe(25);
    expect(skipped.cue).toBe('final');
  });

  it('preserves manual pause while weight remains engaged until resumed', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('on-tonal-manual-pause', 30, false, false);

    // Weight engages -> starts work
    m.tick(1000, { weightEnabled: true, hardwareConnected: true, resting: false });
    // User presses Pause at 5s elapsed
    const paused = m.startOrToggle(6000);
    expect(paused.state.phase).toBe('paused');
    expect(paused.state.displaySeconds).toBe(25);

    // Next ticks with weight still engaged must NOT auto-resume
    const nextTick = m.tick(7000, { weightEnabled: true, hardwareConnected: true, resting: false });
    expect(nextTick.state.phase).toBe('paused');
    expect(nextTick.state.displaySeconds).toBe(25);

    // Explicit user resume restarts countdown
    const resumed = m.startOrToggle(8000);
    expect(resumed.state.phase).toBe('work');
    expect(resumed.state.displaySeconds).toBe(25);
  });

  it('clears manualStartedOnTonal once connected engaged weight arrives so later disengage pauses', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('on-tonal-manual-start', 30, false, false);

    // User manually starts while weight is off
    const started = m.startOrToggle(1000);
    expect(started.state.phase).toBe('work');

    // Connected engaged weight arrives during WORK -> clears manual-start override
    const engaged = m.tick(4000, { weightEnabled: true, hardwareConnected: true, resting: false });
    expect(engaged.state.phase).toBe('work');
    expect(engaged.state.displaySeconds).toBe(27);

    // Subsequent weight disengage must safely pause automatically
    const disengaged = m.tick(6000, { weightEnabled: false, hardwareConnected: true, resting: false });
    expect(disengaged.state.phase).toBe('paused');
    expect(disengaged.state.displaySeconds).toBe(25);
  });

  it('completes expired work when Pause arrives after workDeadlineMs before next tick', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('expired-pause', 30, false, false);

    // Start 30s on-Tonal timer at 1000ms (deadline 31000ms)
    m.tick(1000, { weightEnabled: true, hardwareConnected: true, resting: false });

    // Pause arrives at 31001ms before next tick -> should complete, not stick at 1s paused
    const paused = m.startOrToggle(31001);
    expect(paused.state.phase).toBe('completed');
    expect(paused.state.displaySeconds).toBe(0);
    expect(paused.cue).toBe('final');
    expect(paused.workCompletedNow).toBe(true);

    // Subsequent engaged ticks stay completed
    const nextTick = m.tick(32000, { weightEnabled: true, hardwareConnected: true, resting: false });
    expect(nextTick.state.phase).toBe('completed');
    expect(nextTick.state.displaySeconds).toBe(0);
  });

  it('auto-starts off-Tonal count-in on step activation and immediately after rest completes/skips', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('step-1', 20, true, false);

    // Waiting while rest timer is running
    const resting = m.tick(1000, {
      weightEnabled: false,
      hardwareConnected: true,
      resting: true,
      autoStartOffTonal: true,
    });
    expect(resting.state.phase).toBe('idle');

    // Rest completes/skips -> starts 8s GET READY count-in immediately
    const started = m.tick(2000, {
      weightEnabled: false,
      hardwareConnected: true,
      resting: false,
      autoStartOffTonal: true,
    });
    expect(started.state.phase).toBe('count_in');
    expect(started.state.displaySeconds).toBe(8);
    expect(timedPhaseLabel(started.state.phase, true, false)).toBe('GET READY');

    // Advancing to next off-Tonal step auto-starts cleanly
    m.syncContext('step-2', 30, true, false);
    const step2 = m.tick(15000, {
      weightEnabled: false,
      hardwareConnected: true,
      resting: false,
      autoStartOffTonal: true,
    });
    expect(step2.state.phase).toBe('count_in');
    expect(step2.state.displaySeconds).toBe(8);
  });

  it('never auto-starts when paused, skip-reset, weight engaged, or on-Tonal', () => {
    const m = new TimedSetMachine(8);
    m.syncContext('off-tonal-guards', 20, true, false);

    // Weight engaged -> does not auto-start
    const weightOn = m.tick(1000, {
      weightEnabled: true,
      hardwareConnected: true,
      resting: false,
      autoStartOffTonal: true,
    });
    expect(weightOn.state.phase).toBe('idle');

    // Skip-reset suppresses auto-start for that same step
    m.reset(true);
    const skipped = m.tick(2000, {
      weightEnabled: false,
      hardwareConnected: true,
      resting: false,
      autoStartOffTonal: true,
    });
    expect(skipped.state.phase).toBe('idle');

    // Manual start -> work -> pause stays paused
    m.startOrToggle(3000, true);
    m.skipCountIn(4000);
    const paused = m.startOrToggle(6000);
    expect(paused.state.phase).toBe('paused');
    const stillPaused = m.tick(8000, {
      weightEnabled: false,
      hardwareConnected: true,
      resting: false,
      autoStartOffTonal: true,
    });
    expect(stillPaused.state.phase).toBe('paused');

    // On-Tonal move waits for confirmed weight engage
    m.syncContext('on-tonal-step', 20, false, false);
    const onTonal = m.tick(10000, {
      weightEnabled: false,
      hardwareConnected: true,
      resting: false,
      autoStartOffTonal: true,
    });
    expect(onTonal.state.phase).toBe('idle');
  });

  it('resolves auto-log reps to 1 when none entered and preserves entered reps', () => {
    expect(resolveTimedAutoLogReps(0)).toBe(1);
    expect(resolveTimedAutoLogReps(-1)).toBe(1);
    expect(resolveTimedAutoLogReps(1)).toBe(1);
    expect(resolveTimedAutoLogReps(6)).toBe(6);
  });

  it('increments completedRunId once per completion to guard duplicate logging', () => {
    const m = new TimedSetMachine(0);
    m.syncContext('dup-guard', 10, true, false);
    m.tick(1000, { weightEnabled: false, hardwareConnected: true, resting: false, autoStartOffTonal: true });
    const done = m.tick(11000, { weightEnabled: false, hardwareConnected: true, resting: false, autoStartOffTonal: true });
    expect(done.state.phase).toBe('completed');
    expect(done.state.completedRunId).toBe(1);
    expect(done.workCompletedNow).toBe(true);

    const repeat = m.tick(12000, { weightEnabled: false, hardwareConnected: true, resting: false, autoStartOffTonal: true });
    expect(repeat.state.phase).toBe('completed');
    expect(repeat.state.completedRunId).toBe(1);
    expect(repeat.workCompletedNow).toBe(false);
  });

  it('ProgramInterval keeps Start/Pause and Skip buttons single-line and non-shrinking', () => {
    const src = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/ProgramInterval.tsx'),
      'utf8',
    );
    expect(src).toContain('whitespace-nowrap shrink-0');
    expect(src).toContain("backgroundColor: 'var(--accent-primary)'");
    expect(src).toContain('min-w-[88px]');
    expect(src).toContain('min-w-[68px]');
  });
});
