import { useCallback, useEffect, useRef, useState } from 'react';
import { soundEngine } from '../utils/soundEngine';
import {
  formatTimedSeconds,
  TimedSetMachine,
  type TimedSetSnapshot,
} from '../utils/timedSet';

// The workout owns the clock so navigation does not restart the current timed set.
export function useProgramInterval(
  key: string,
  seconds: number,
  options: {
    isOffTonal: boolean;
    hardwareConnected: boolean;
    resting: boolean;
    blocked?: boolean;
    autoStartOffTonal?: boolean;
    onWorkComplete?: () => void;
  },
) {
  const {
    isOffTonal,
    hardwareConnected,
    resting,
    blocked = false,
    autoStartOffTonal = false,
    onWorkComplete,
  } = options;
  const machineRef = useRef<TimedSetMachine | null>(null);
  if (!machineRef.current) {
    machineRef.current = new TimedSetMachine();
  }
  const weightEnabledRef = useRef(false);
  const hwConnectedRef = useRef(hardwareConnected);
  const restingRef = useRef(resting);
  const blockedRef = useRef(blocked);
  const autoStartOffTonalRef = useRef(autoStartOffTonal);
  const onWorkCompleteRef = useRef(onWorkComplete);
  hwConnectedRef.current = hardwareConnected;
  restingRef.current = resting;
  blockedRef.current = blocked;
  autoStartOffTonalRef.current = autoStartOffTonal;
  onWorkCompleteRef.current = onWorkComplete;

  const [snapshot, setSnapshot] = useState<TimedSetSnapshot>(() => {
    const m = machineRef.current!;
    m.syncContext(key, seconds > 0 ? seconds : null, isOffTonal, blocked);
    return m.snapshot(performance.now());
  });

  const applySnapshot = useCallback((next: TimedSetSnapshot) => {
    setSnapshot((prev) =>
      prev.phase === next.phase &&
      prev.displaySeconds === next.displaySeconds &&
      prev.targetSeconds === next.targetSeconds &&
      prev.isOffTonal === next.isOffTonal &&
      Math.abs(prev.progress - next.progress) < 0.005 &&
      prev.isActiveTimedSet === next.isActiveTimedSet &&
      prev.completedRunId === next.completedRunId
        ? prev
        : next,
    );
  }, []);

  useEffect(() => {
    const m = machineRef.current!;
    const now = performance.now();
    m.syncContext(key, seconds > 0 ? seconds : null, isOffTonal, blocked);
    const res = m.tick(now, {
      weightEnabled: weightEnabledRef.current,
      hardwareConnected: hwConnectedRef.current,
      resting,
      blocked,
      autoStartOffTonal,
    });
    if (res.cue === 'tick') soundEngine.playCountdownTick(false);
    else if (res.cue === 'final') soundEngine.playCountdownTick(true);
    applySnapshot(res.state);
    if (res.workCompletedNow) {
      onWorkCompleteRef.current?.();
    }
  }, [key, seconds, isOffTonal, blocked, resting, autoStartOffTonal, applySnapshot]);

  const frame = useCallback(
    (reading: { snapshot?: boolean; weight_enabled: boolean; link_lost?: boolean }) => {
      if (reading.snapshot || reading.link_lost) return;
      weightEnabledRef.current = !!reading.weight_enabled;
      const m = machineRef.current!;
      const res = m.tick(performance.now(), {
        weightEnabled: weightEnabledRef.current,
        hardwareConnected: hwConnectedRef.current,
        resting: restingRef.current,
        blocked: blockedRef.current,
        autoStartOffTonal: autoStartOffTonalRef.current,
      });
      if (res.cue === 'tick') soundEngine.playCountdownTick(false);
      else if (res.cue === 'final') soundEngine.playCountdownTick(true);
      applySnapshot(res.state);
      if (res.workCompletedNow) {
        onWorkCompleteRef.current?.();
      }
    },
    [applySnapshot],
  );

  useEffect(() => {
    if (!snapshot.isActiveTimedSet) return;
    if (snapshot.phase !== 'count_in' && snapshot.phase !== 'work') return;
    const timer = window.setInterval(() => {
      const m = machineRef.current!;
      const res = m.tick(performance.now(), {
        weightEnabled: weightEnabledRef.current,
        hardwareConnected: hwConnectedRef.current,
        resting: restingRef.current,
        blocked: blockedRef.current,
        autoStartOffTonal: autoStartOffTonalRef.current,
      });
      if (res.cue === 'tick') soundEngine.playCountdownTick(false);
      else if (res.cue === 'final') soundEngine.playCountdownTick(true);
      applySnapshot(res.state);
      if (res.workCompletedNow) {
        onWorkCompleteRef.current?.();
      }
    }, 150);
    return () => window.clearInterval(timer);
  }, [snapshot.isActiveTimedSet, snapshot.phase, applySnapshot]);

  const toggle = useCallback(() => {
    if (restingRef.current || blockedRef.current) return;
    const m = machineRef.current!;
    const res = m.startOrToggle(performance.now(), true);
    if (res.cue === 'tick') soundEngine.playCountdownTick(false);
    else if (res.cue === 'final') soundEngine.playCountdownTick(true);
    applySnapshot(res.state);
    if (res.workCompletedNow) {
      onWorkCompleteRef.current?.();
    }
  }, [applySnapshot]);

  const skipCountIn = useCallback(() => {
    const m = machineRef.current!;
    const res = m.skipCountIn(performance.now());
    if (res.cue === 'final') soundEngine.playCountdownTick(true);
    applySnapshot(res.state);
  }, [applySnapshot]);

  const reset = useCallback(
    (suppressAutoStart = false) => {
      const m = machineRef.current!;
      m.reset(suppressAutoStart);
      applySnapshot(m.snapshot(performance.now()));
    },
    [applySnapshot],
  );

  const remaining = snapshot.displaySeconds ?? 0;
  return {
    frame,
    toggle,
    skipCountIn,
    reset,
    phase: snapshot.phase,
    displaySeconds: snapshot.displaySeconds,
    formatted: snapshot.displaySeconds != null ? formatTimedSeconds(snapshot.displaySeconds) : '0s',
    targetSeconds: snapshot.targetSeconds,
    isOffTonal: snapshot.isOffTonal,
    isActiveTimedSet: snapshot.isActiveTimedSet,
    progress: snapshot.progress,
    completedRunId: snapshot.completedRunId,
    remaining,
    started: snapshot.phase !== 'idle',
    end: snapshot.phase === 'count_in' || snapshot.phase === 'work' ? 1 : 0,
  };
}
