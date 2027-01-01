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
    onWorkComplete?: () => void;
  },
) {
  const { isOffTonal, hardwareConnected, resting, onWorkComplete } = options;
  const machineRef = useRef<TimedSetMachine | null>(null);
  if (!machineRef.current) {
    machineRef.current = new TimedSetMachine();
  }
  const weightEnabledRef = useRef(false);
  const hwConnectedRef = useRef(hardwareConnected);
  const restingRef = useRef(resting);
  const onWorkCompleteRef = useRef(onWorkComplete);
  hwConnectedRef.current = hardwareConnected;
  restingRef.current = resting;
  onWorkCompleteRef.current = onWorkComplete;

  const [snapshot, setSnapshot] = useState<TimedSetSnapshot>(() => {
    const m = machineRef.current!;
    m.syncContext(key, seconds > 0 ? seconds : null, isOffTonal, false);
    return m.snapshot(performance.now());
  });

  const applySnapshot = useCallback((next: TimedSetSnapshot) => {
    setSnapshot((prev) =>
      prev.phase === next.phase &&
      prev.displaySeconds === next.displaySeconds &&
      prev.targetSeconds === next.targetSeconds &&
      prev.isOffTonal === next.isOffTonal &&
      Math.abs(prev.progress - next.progress) < 0.005 &&
      prev.isActiveTimedSet === next.isActiveTimedSet
        ? prev
        : next,
    );
  }, []);

  useEffect(() => {
    const m = machineRef.current!;
    m.syncContext(key, seconds > 0 ? seconds : null, isOffTonal, false);
    applySnapshot(m.snapshot(performance.now()));
  }, [key, seconds, isOffTonal, applySnapshot]);

  const frame = useCallback(
    (reading: { snapshot?: boolean; weight_enabled: boolean; link_lost?: boolean }) => {
      if (reading.snapshot || reading.link_lost) return;
      weightEnabledRef.current = !!reading.weight_enabled;
      const m = machineRef.current!;
      const res = m.tick(performance.now(), {
        weightEnabled: weightEnabledRef.current,
        hardwareConnected: hwConnectedRef.current,
        resting: restingRef.current,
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
    if (restingRef.current) return;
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

  const reset = useCallback(() => {
    const m = machineRef.current!;
    m.reset();
    applySnapshot(m.snapshot(performance.now()));
  }, [applySnapshot]);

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
    remaining,
    started: snapshot.phase !== 'idle',
    end: snapshot.phase === 'count_in' || snapshot.phase === 'work' ? 1 : 0,
  };
}
