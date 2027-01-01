"""The cables' real speed (src/cable_speed.py): in/s from the board's positions, for display only."""

from __future__ import annotations

import csv
from pathlib import Path
from types import SimpleNamespace

import pytest

from src import motor_bridge
from src.cable_speed import CableSpeed
from src.motor_bridge import MotorBridge

FIXTURE = Path(__file__).parent / "fixtures" / "start_point_shift.csv"
SAMPLE_SEC = 0.12
FRAME_SEC = 0.04


class Cables:
    """One board sample every 0.12 s, read by three frames."""

    def __init__(self) -> None:
        self.speed = CableSpeed()
        self.now = 10.0
        self.left = self.right = 200.0

    def move(self, left_per_sec: float, right_per_sec: float, sec: float):
        for _ in range(round(sec / SAMPLE_SEC)):
            self.left += left_per_sec * SAMPLE_SEC
            self.right += right_per_sec * SAMPLE_SEC
            sample = object()
            for _ in range(3):
                self.now += FRAME_SEC
                out = self.speed.update(self.now, sample, (self.left, self.right))
        return out


def test_a_cable_pulled_300_units_in_a_second_moves_30_inches_a_second():
    assert Cables().move(300.0, 150.0, 1.0) == (30.0, 15.0)


def test_it_reads_the_same_on_the_way_in():
    assert Cables().move(-300.0, -150.0, 1.0) == (30.0, 15.0)


def test_held_cables_read_0():
    cables = Cables()
    cables.move(300.0, 300.0, 1.0)
    assert cables.move(0.0, 0.0, 0.6) == (0.0, 0.0)
    assert cables.move(2.0, -2.0, 1.0) == (0.0, 0.0)  # a hand's tremble


def test_samples_that_stop_coming_are_no_speed():
    cables = Cables()
    cables.move(300.0, 300.0, 1.0)
    last = cables.speed._sample
    assert cables.speed.update(cables.now + 0.4, last, (500.0, 500.0)) == (30.0, 30.0)
    assert cables.speed.update(cables.now + 0.6, last, (500.0, 500.0)) == (0.0, 0.0)


def test_a_move_during_a_gap_is_no_speed():
    cables = Cables()
    cables.move(0.0, 0.0, 1.0)
    cables.now += 1.0
    cables.left = 900.0
    assert cables.move(0.0, 0.0, 0.6) == (0.0, 0.0)


def _config() -> dict:
    return {
        "daemon": {"mock_mode": False, "watchdog_timeout_sec": 5.0},
        "serial": {"port": "/dev/ttyACM0", "baudrate": 115200},
        "safety": {"allow_motor_commands": True},
    }


@pytest.fixture
def recorded(monkeypatch):
    """A V1 recording through the bridge: curls, a 30 s hold, and the board moving its zero."""
    clock = SimpleNamespace(now=0.0)
    clock.monotonic = clock.time = lambda: clock.now
    monkeypatch.setattr(motor_bridge, "time", clock)

    def run(rezero_at=None):
        bridge = MotorBridge(_config(), controller=SimpleNamespace(telemetry=None))
        bridge.weight_enabled = True
        out = []
        sample = None
        sampled_at = None
        with open(FIXTURE, newline="") as f:
            for row in csv.DictReader(f):
                t = int(row["t_ms"]) / 1000.0
                clock.now = 1000.0 + t
                left, right = float(row["left_pos"]), float(row["right_pos"])
                seen = sample and (sample.left_cable_position, sample.right_cable_position)
                # The recording has every frame: the same numbers again are the same sample, until
                # the next one is due.
                if seen != (left, right) or t - sampled_at > SAMPLE_SEC:
                    sampled_at = t
                    sample = SimpleNamespace(
                        left_cable_position=left,
                        right_cable_position=right,
                        left_cable_speed=0.0,
                        right_cable_speed=0.0,
                        applied_resistance_lb=float(row["applied_lb"]),
                        rep_count=int(row["rep_count"]),
                        device_enabled=row["weight_on"] == "1",
                    )
                bridge._controller.telemetry = sample
                if rezero_at is not None and t >= rezero_at:
                    bridge.cable_zero_offsets = {"left": 150.0, "right": 150.0}
                frame = bridge._build_frame_from_swolectl()
                bridge._note_start_point(frame)
                out.append((t, frame))
        return out

    return run


def test_recorded_curls_read_a_curl_s_speed(recorded):
    frames = recorded()
    curls = max(frame.left_cable.speed_in_s for t, frame in frames if t < 34.3)
    assert 15.0 < curls < 60.0


def test_the_board_moving_its_zero_is_no_speed(recorded):
    around = [frame for t, frame in recorded() if 34.3 <= t <= 35.4]
    assert around
    # 20 inches at once otherwise. The hands spring out a little as the pull goes.
    assert max(f.left_cable.speed_in_s for f in around) < 6.0
    assert max(f.right_cable.speed_in_s for f in around) < 6.0


def test_a_new_calibration_is_no_speed(recorded):
    plain = [frame.left_cable.speed_in_s for _, frame in recorded()]
    assert [frame.left_cable.speed_in_s for _, frame in recorded(rezero_at=20.0)] == plain


def test_what_the_cutoffs_read_is_unchanged(recorded):
    """`velocity` keeps the value the cutoffs are tuned on, to the decimal."""
    frames = [(t, f.left_cable) for t, f in recorded() if t < 34.3]
    smoothed = 0.0
    for (before, last), (t, cable) in zip(frames, frames[1:]):
        dt = (1000.0 + t) - (1000.0 + before)
        if 0.015 <= dt <= 0.5:
            moved = abs(cable.position - last.position)
            smoothed = 0.18 * ((moved / dt) * 0.5 if moved >= 0.4 else 0.0) + 0.82 * smoothed
            smoothed = smoothed if smoothed >= 1.0 else 0.0
            assert cable.velocity == (round(smoothed, 1) if smoothed >= 1.5 else 0.0)
    assert max(cable.velocity for _, cable in frames) > 100.0


async def test_the_mock_motor_sends_it_too():
    config = _config()
    config["daemon"]["mock_mode"] = True
    bridge = MotorBridge(config)
    assert bridge._cable_speed.update(1.0, object(), (0.0, 0.0)) == (0.0, 0.0)
    assert bridge._cable_speed.update(1.3, object(), (90.0, 30.0)) == (30.0, 10.0)
