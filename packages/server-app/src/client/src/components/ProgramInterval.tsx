import { useEffect, useState } from 'react';
import { soundEngine } from '../utils/soundEngine';

// A companion can cue a lift, but only the trainer can verify a fresh local
// motor release. Never issue a motor command or infer a rep from this clock.
export function ProgramInterval({
  seconds,
  engaged,
  cable,
  resting,
}: {
  seconds: number;
  engaged: boolean;
  cable: boolean;
  resting: boolean;
}) {
  const [end, setEnd] = useState(0);
  const [remaining, setRemaining] = useState(seconds);
  const [started, setStarted] = useState(false);
  useEffect(() => {
    if (!started && cable && engaged && !resting) {
      setStarted(true);
      setEnd(performance.now() + seconds * 1000);
    }
  }, [started, cable, engaged, resting, seconds]);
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
  return (
    <button
      type="button"
      className="elevated-pill min-h-12 rounded-xl font-bold px-3 tabular-nums"
      disabled={resting}
      onClick={() => {
        setStarted(true);
        setEnd(end ? 0 : performance.now() + (remaining || seconds) * 1000);
        if (!remaining) setRemaining(seconds);
      }}
    >
      {remaining === 0
        ? 'Time · Restart'
        : (end ? 'Pause ' : started ? 'Resume ' : 'Start ') + remaining + 's'}
    </button>
  );
}
