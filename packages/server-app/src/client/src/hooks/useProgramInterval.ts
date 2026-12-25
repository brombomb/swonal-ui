import { useEffect, useRef, useState } from 'react';
import { soundEngine } from '../utils/soundEngine';

// The workout owns the clock so navigation does not restart the current interval.
export function useProgramInterval(key: string, seconds: number, automatic: boolean) {
  const [end, setEnd] = useState(0);
  const [remaining, setRemaining] = useState(seconds);
  const [started, setStarted] = useState(false);
  const offAt = useRef<number | null>(null);
  useEffect(() => {
    offAt.current = null;
    setEnd(0);
    setRemaining(seconds);
    setStarted(false);
  }, [key, seconds]);
  useEffect(() => { offAt.current = null; }, [automatic]);
  function frame(reading: { snapshot?: boolean; weight_enabled: boolean; link_lost?: boolean }) {
    if (!automatic || !seconds || started || reading.snapshot || reading.link_lost) {
      offAt.current = null;
      return;
    }
    const now = performance.now();
    if (!reading.weight_enabled) {
      offAt.current = now;
      return;
    }
    if (offAt.current !== null && now - offAt.current < 1000) {
      setStarted(true);
      setEnd(now + seconds * 1000);
    }
    offAt.current = null;
  }
  useEffect(() => {
    if (!end) return;
    let last = Infinity;
    const timer = window.setInterval(() => {
      const n = Math.max(0, Math.ceil((end - performance.now()) / 1000));
      if (n === last) return;
      last = n;
      setRemaining(n);
      if (n <= 3) soundEngine.playCountdownTick(n === 0);
      if (!n) setEnd(0);
    }, 200);
    return () => window.clearInterval(timer);
  }, [end]);
  function toggle() {
    setStarted(true);
    setEnd(end ? 0 : performance.now() + (remaining || seconds) * 1000);
    if (!remaining) setRemaining(seconds);
  }
  return { frame, end, remaining, started, toggle };
}
