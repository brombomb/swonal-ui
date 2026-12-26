"""Notices when the motor board moves the load's start point by itself.

With the weight on and the cables held still for about 30 s, the board makes the held position its
new zero: the pull goes slack there, while the applied weight, the latch and the state stay as they
were. The full load is back once the cable goes in past the new zero (issue #300). The only sign of
it is that the cable positions jump to about 0 in one telemetry sample, which hands can't do.

This only watches telemetry. It sends nothing to the motor, and nothing here may ever do so: load
coming back by itself would pull without warning. It prefers a missed notice over a false one.

Positions are the board's own (no calibration offset). Recorded on one Tonal V1, one sample about
every 0.12 s: a biceps curl travels ~245 units, cables under load or reeling in reach ~330 units/s,
and the shift went from 209/205 to 0.4/-0.2 in one sample (~1800 units/s), 29.4 s after the last
movement.
"""

from __future__ import annotations

from typing import Any, Optional, Tuple

# Still for at least this long before the jump: well under the board's ~30 s, and far longer than a
# pause between reps, so a handle let go mid-set is never taken for a shift.
STILL_SEC = 20.0
# ... within this distance of where the cable stopped.
STILL_BAND = 5.0
# Both cables land this close to 0 (0.4/-0.2 recorded; up to ~8 one sample later, if one is lost).
ZERO_BAND = 10.0
# At least one cable was held this far from 0. A hold closer to it gives no notice.
MIN_JUMP = 60.0
# ... and got there at least this fast, from standstill, also when samples were lost in between.
MIN_JUMP_SPEED = 500.0
# A sample at least this much later must not be back where they were (one bad sample).
CONFIRM_SEC = 0.3
# When the pull goes, the hands spring out a little (4-8 units recorded, within 0.2 s), and the
# velocity derived from that takes about a second to fade. Up to this long after the jump, and only
# within SPRING_BAND of the new zero, that is no movement to the inactivity cutoff.
SPRING_SEC = 1.5
SPRING_BAND = 12.0
# The load counts as back once every cable that jumped is this far in past the new zero.
LET_IN = 15.0

JUMPED = "jumped"  # the jump, on its first frame: not confirmed yet
MOVED = "moved"  # confirmed: `moved` is True from now on
CLEARED = "cleared"  # the load is back, or the weight is off

Pair = Tuple[float, float]


class StartPointWatch:
    """Fed every telemetry frame; `moved` says whether to show the notice."""

    def __init__(self) -> None:
        self.moved = False
        self.reset()

    def reset(self) -> Optional[str]:
        """Forget everything: weight off, link lost, or no live telemetry."""
        cleared = CLEARED if self.moved else None
        self.moved = False
        self._sample: Any = None  # the board's last sample, compared by identity
        self._sample_at = 0.0
        self._last: Pair = (0.0, 0.0)
        self._anchor: Optional[Pair] = None  # where the cables stopped
        self._still_since = 0.0
        self._load: Any = None
        self._pending: Optional[Pair] = None  # the positions before an unconfirmed jump
        self._pending_since = 0.0
        self._jumped: Tuple[bool, bool] = (False, False)
        self._reps = 0
        return cleared

    def update(
        self, now: float, sample: Any, weight_on: bool, pos: Pair, load: Any, reps: int
    ) -> Optional[str]:
        """One frame. `sample` is the board's sample it was built from (several frames can share
        one), `load` what was last sent to the motor: a change restarts the still time, so a jump
        that follows a new load is never reported."""
        if not weight_on or sample is None:
            return self.reset()
        change = None
        if sample is not self._sample:
            if self._is_shift(now, pos, load):
                self._pending = self._last
                self._pending_since = now
                self._jumped = (
                    abs(self._last[0]) >= MIN_JUMP,
                    abs(self._last[1]) >= MIN_JUMP,
                )
                self._reps = reps
                change = JUMPED
            if (
                self._anchor is None
                or load != self._load
                or any(abs(p - a) > STILL_BAND for p, a in zip(pos, self._anchor))
            ):
                self._anchor = pos
                self._still_since = now
            self._load = load
            self._sample = sample
            self._sample_at = now
            self._last = pos

        if self._pending is not None:
            if self._went_back(pos):
                self._pending = None
            elif self._sample_at - self._pending_since >= CONFIRM_SEC:
                self._pending = None
                if not self._load_back(pos, reps):
                    self.moved = True
                    return MOVED
        elif self.moved and self._load_back(pos, reps):
            self.moved = False
            return CLEARED
        return change

    def _is_shift(self, now: float, pos: Pair, load: Any) -> bool:
        if self._anchor is None or load != self._load:
            return False
        if self._sample_at - self._still_since < STILL_SEC:
            return False
        if any(abs(p) > ZERO_BAND for p in pos):
            return False
        if max(abs(p) for p in self._last) < MIN_JUMP:
            return False
        jump = max(abs(p - last) for p, last in zip(pos, self._last))
        return jump >= MIN_JUMP_SPEED * max(now - self._sample_at, 0.0)

    def _went_back(self, pos: Pair) -> bool:
        before = self._pending or (0.0, 0.0)
        return any(
            jumped and abs(p - b) < abs(b) / 2 for p, b, jumped in zip(pos, before, self._jumped)
        )

    def _load_back(self, pos: Pair, reps: int) -> bool:
        """The cables went in past the new zero, or the board counted a rep since the jump."""
        let_in = all(p <= -LET_IN for p, jumped in zip(pos, self._jumped) if jumped)
        return let_in or reps > self._reps
