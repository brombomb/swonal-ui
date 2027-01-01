"""How fast each cable really moves, for display only.

The frame's `velocity` isn't that: while the board's own speed reads 0, it is a smoothed stand-in of
about half the speed, in the board's unit. The bar-tilt and inactivity cutoffs, the screen's sleep and
the kiosk's rest zone were tuned on it, so it stays as it is and nothing that acts reads this one.
"""

from __future__ import annotations

from collections import deque
from typing import Any, Tuple

# The board counts cable positions in tenths of an inch: 66 inches pulled out read 649 (Tonal V1).
INCHES_PER_UNIT = 0.1
# A speed is taken over at least this long: two of the board's samples (about 0.12 s apart), so when
# exactly each was seen matters less.
WINDOW_SEC = 0.2
# No new sample for this long: the cables' speed isn't known any more.
MAX_GAP_SEC = 0.5
# Less than this is a cable at rest.
STILL_IN_S = 0.3

Pair = Tuple[float, float]
STILL: Pair = (0.0, 0.0)


class CableSpeed:
    """Fed every telemetry frame; gives the (left, right) speed in in/s, out or in."""

    def __init__(self) -> None:
        self._seen: deque[tuple[float, Pair]] = deque()
        self._sample: Any = None
        self._speed: Pair = STILL

    def reset(self) -> None:
        """The positions so far say nothing about the next ones: a lost link, or a moved zero. The
        last sample stays known, so the next speed starts with a new one."""
        self._seen.clear()
        self._speed = STILL

    def update(self, now: float, sample: Any, position: Pair) -> Pair:
        """`sample` is the board's sample the frame was built from: several frames can share one.
        `position` is the board's own, without the calibration offset, which can change."""
        stale = bool(self._seen) and now - self._seen[-1][0] > MAX_GAP_SEC
        if stale:
            self.reset()
        if sample is self._sample:
            return self._speed
        self._sample = sample
        self._seen.append((now, position))
        while len(self._seen) > 2 and now - self._seen[1][0] >= WINDOW_SEC:
            self._seen.popleft()
        since, start = self._seen[0]
        took = now - since
        if took >= WINDOW_SEC:
            self._speed = (
                _speed(position[0] - start[0], took),
                _speed(position[1] - start[1], took),
            )
        return self._speed


def _speed(moved: float, took: float) -> float:
    speed = round(abs(moved) * INCHES_PER_UNIT / took, 1)
    return speed if speed >= STILL_IN_S else 0.0
