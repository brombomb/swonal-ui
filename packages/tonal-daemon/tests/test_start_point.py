"""The notice that the motor board moved the load's start point (src/start_point.py, issue #300)."""

from __future__ import annotations

import asyncio
import csv
from pathlib import Path
from types import SimpleNamespace

import pytest

from src import motor_bridge, start_point
from src.motor_bridge import MotorBridge
from src.start_point import CLEARED, JUMPED, MOVED, StartPointWatch

FIXTURE = Path(__file__).parent / "fixtures" / "start_point_shift.csv"
LOAD = (15.0, "standard", 0)
SAMPLE_SEC = 0.12


def _config() -> dict:
    return {
        "daemon": {"mock_mode": False, "watchdog_timeout_sec": 5.0},
        "serial": {"port": "/dev/ttyACM0", "baudrate": 115200},
        "safety": {"allow_motor_commands": True},
    }


def _sample(left: float, right: float, on: bool = True, applied: float = 15.0, reps: int = 0):
    return SimpleNamespace(
        left_cable_position=left,
        right_cable_position=right,
        left_cable_speed=0.0,
        right_cable_speed=0.0,
        applied_resistance_lb=applied,
        device_enabled=on,
        rep_count=reps,
    )


class Clock:
    """Stands in for the time module in motor_bridge."""

    def __init__(self) -> None:
        self.now = 1000.0

    def monotonic(self) -> float:
        return self.now

    def time(self) -> float:
        return self.now


class Watched:
    """A StartPointWatch fed one board sample per step."""

    def __init__(self) -> None:
        self.watch = StartPointWatch()
        self.now = 0.0
        self.changes: list = []

    def step(self, left, right, dt=SAMPLE_SEC, on=True, load=LOAD, reps=0, sample=True):
        self.now += dt
        self.sample = object() if sample is True else sample
        change = self.watch.update(self.now, self.sample, on, (left, right), load, reps)
        if change:
            self.changes.append(change)
        return change

    def hold(self, left, right, sec, **kw):
        for _ in range(round(sec / SAMPLE_SEC)):
            self.step(left, right, **kw)

    def shifted(self, left=209.0, right=205.0):
        self.hold(left, right, 29)
        self.hold(0.4, -0.2, 0.6)
        assert self.watch.moved and self.changes == [JUMPED, MOVED]
        return self


# --- the recording ----------------------------------------------------------------------------


@pytest.fixture
def replay(monkeypatch):
    """The recorded hold through a bridge's own frame building, notice and cutoff check."""
    clock = Clock()
    monkeypatch.setattr(motor_bridge, "time", clock)
    bridge = MotorBridge(_config(), controller=SimpleNamespace(telemetry=None))
    bridge.weight_enabled = True
    sent: list = []

    async def never(*args, **kwargs):
        sent.append(args)

    for name in (
        "enable_resistance",
        "disable_resistance",
        "set_target_weight",
        "_disable_resistance_unlocked",
    ):
        assert hasattr(bridge, name)
        monkeypatch.setattr(bridge, name, never)
    events: list = []
    bridge.register_telemetry_callback(events.append)

    async def run(offsets=(0.0, 0.0)):
        bridge.cable_zero_offsets = {"left": offsets[0], "right": offsets[1]}
        out = []
        with open(FIXTURE, newline="") as f:
            for row in csv.DictReader(f):
                clock.now = 1000.0 + int(row["t_ms"]) / 1000.0
                bridge._controller.telemetry = _sample(
                    float(row["left_pos"]),
                    float(row["right_pos"]),
                    on=row["weight_on"] == "1",
                    applied=float(row["applied_lb"]),
                    reps=int(row["rep_count"]),
                )
                frame = bridge._build_frame_from_swolectl()
                measured = frame.left_cable.velocity
                bridge._note_start_point(frame)
                await bridge._check_inactivity_safety(
                    frame.left_cable.position,
                    frame.right_cable.position,
                    frame.left_cable.velocity,
                    frame.right_cable.velocity,
                )
                active_ts = bridge._last_cable_activity_ts
                out.append((int(row["t_ms"]) / 1000.0, frame, measured, active_ts))
        return out

    return SimpleNamespace(run=run, bridge=bridge, events=events, sent=sent)


async def test_the_recorded_shift_is_noticed_and_cleared_when_the_cable_goes_in(replay):
    frames = await replay.run()
    moved = [t for t, frame, _, _ in frames if frame.start_point_moved]
    assert 34.6 <= moved[0] <= 34.7  # the jump is at 34.31, confirmed 0.3 s later
    assert 40.0 <= moved[-1] <= 40.5  # let in past -15 at ~40.2
    assert [(e["type"], e["notice"], e["active"]) for e in replay.events] == [
        ("motor_notice", "START_POINT_MOVED", True),
        ("motor_notice", "START_POINT_MOVED", False),
    ]


async def test_the_notice_never_sends_anything_to_the_motor(replay):
    await replay.run()
    assert replay.sent == []
    assert replay.bridge.weight_enabled is True


async def test_a_calibration_offset_does_not_hide_the_shift(replay):
    frames = await replay.run(offsets=(50.0, -30.0))
    assert any(frame.start_point_moved for _, frame, _, _ in frames)


async def test_the_jump_is_no_cable_velocity(replay):
    frames = await replay.run()
    # As measured it is the fastest "movement" of the whole recording ...
    curls = max(measured for t, _, measured, _ in frames if t < 34.3 or t > 36.0)
    assert max(measured for _, _, measured, _ in frames) > curls + 50.0
    # ... to clients the curls are, and nothing moved fast around the shift. Never 0 on the jump:
    # the kiosk would derive a velocity from the position change.
    assert max(frame.left_cable.velocity for _, frame, _, _ in frames) == curls
    around = [frame for t, frame, _, _ in frames if 34.3 <= t <= 35.4]
    assert all(0.0 < frame.left_cable.velocity < 15.0 for frame in around)
    assert all(0.0 < frame.right_cable.velocity < 15.0 for frame in around)
    # Everything outside that is untouched.
    assert all(
        frame.left_cable.velocity == measured
        for t, frame, measured, _ in frames
        if t < 34.3 or t > 36.0
    )


def test_a_speed_the_board_measured_is_left_alone(replay):
    """Only a velocity derived from the positions has the jump in it."""
    bridge, clock = replay.bridge, motor_bridge.time

    def tick(sample):
        clock.now += 0.04
        bridge._controller.telemetry = sample
        frame = bridge._build_frame_from_swolectl()
        bridge._note_start_point(frame)
        return frame

    for _ in range(700):
        tick(_sample(209.0, 205.0))
    assert tick(_sample(0.4, -0.2)).left_cable.velocity == 0.1
    moving = _sample(0.4, -0.2)
    moving.left_cable_speed = -30.0
    frame = tick(moving)
    assert bridge._start_point_spike[0] > 100.0  # still fading
    assert (frame.left_cable.velocity, frame.right_cable.velocity) == (-30.0, 0.1)


# --- the inactivity cutoff ----------------------------------------------------------------------


@pytest.fixture
def cutoff(replay, monkeypatch):
    """Ticks like the telemetry loop's (notice, then cutoff). `fired` holds when the cutoff did."""
    bridge, clock = replay.bridge, motor_bridge.time
    fired: list = []
    monkeypatch.setattr(bridge, "_dispatch_loop_stop", lambda *a, **kw: fired.append(clock.now))

    async def hold(left, right, sec, dt=0.04):
        for _ in range(round(sec / dt)):
            if fired:
                return
            clock.now += dt
            bridge._controller.telemetry = _sample(left, right)
            frame = bridge._build_frame_from_swolectl()
            bridge._note_start_point(frame)
            await bridge._check_inactivity_safety(
                frame.left_cable.position,
                frame.right_cable.position,
                frame.left_cable.velocity,
                frame.right_cable.velocity,
            )

    assert bridge.inactivity_cutoff_sec == 45.0
    return SimpleNamespace(hold=hold, fired=fired, bridge=bridge, clock=clock)


@pytest.mark.parametrize("offsets", [(0.0, 0.0), (50.0, -30.0)])
async def test_the_recorded_jump_does_not_restart_the_inactivity_cutoff(replay, offsets):
    seen = await replay.run(offsets=offsets)
    before = {ts for t, _, _, ts in seen if 30.0 <= t < 34.3}
    # The hands sprang out to 5.7/7.6 as the pull went (34.4-34.5 s): part of the jump.
    after = {ts for t, _, _, ts in seen if 34.3 <= t <= 36.7}
    assert len(before) == 1 and after == before
    # Letting the cable in is movement.
    assert next(ts for t, _, _, ts in seen if t > 40.5) > max(before) + 5.0


@pytest.mark.parametrize("held", [(209.0, 205.0), (209.0, 0.0)])
async def test_the_cutoff_fires_45_s_after_the_last_movement_across_a_shift(cutoff, held):
    start = cutoff.clock.now
    await cutoff.hold(*held, 29.4)
    await cutoff.hold(0.4, -0.2, 60.0)
    assert cutoff.bridge._start_point.moved
    assert cutoff.fired and 45.0 <= cutoff.fired[0] - start <= 45.2


@pytest.mark.parametrize("gaps", [1, 3], ids=["one-gap", "three-gaps"])
async def test_telemetry_gaps_after_a_shift_do_not_restart_the_cutoff(cutoff, gaps):
    """No velocity is worked out across a gap over 0.5 s, so the jump's part of it doesn't fade then."""
    start = cutoff.clock.now
    await cutoff.hold(209.0, 205.0, 29.4)
    await cutoff.hold(0.4, -0.2, 0.08)
    await cutoff.hold(0.4, -0.2, 0.6 * gaps, dt=0.6)
    await cutoff.hold(0.4, -0.2, 60.0)
    assert cutoff.bridge._start_point.moved
    assert cutoff.fired and 45.0 <= cutoff.fired[0] - start <= 45.7


@pytest.mark.parametrize(
    "wait, to",
    [(0.2, (-20.0, -20.0)), (0.2, (0.4, 20.0)), (1.6, (-3.0, -3.0))],
    ids=["further-than-a-spring", "one-hand", "after-the-spring-time"],
)
async def test_real_movement_after_a_shift_restarts_the_cutoff(cutoff, wait, to):
    await cutoff.hold(209.0, 205.0, 29.4)
    await cutoff.hold(0.4, -0.2, wait)
    await cutoff.hold(*to, 0.04)
    moved_at = cutoff.clock.now
    await cutoff.hold(*to, 60.0)
    assert cutoff.fired and 45.0 <= cutoff.fired[0] - moved_at <= 47.0


async def test_a_slow_move_out_of_the_spring_band_is_movement(cutoff):
    await cutoff.hold(209.0, 205.0, 29.4)
    for i in range(33):  # 0.4 units a tick: never 2 units, nor a velocity of 2
        await cutoff.hold(-0.4 * i, -0.4 * i, 0.04)
    left_at = cutoff.clock.now
    assert left_at - cutoff.bridge._last_cable_activity_ts < 0.2
    await cutoff.hold(-12.8, -12.8, 60.0)
    assert cutoff.fired and cutoff.fired[0] - left_at >= 44.8


async def test_a_jump_that_is_no_shift_still_counts_as_movement(cutoff):
    await cutoff.hold(209.0, 205.0, 10.0)  # too short a hold
    jumped_at = cutoff.clock.now
    await cutoff.hold(0.4, -0.2, 60.0)
    assert cutoff.fired and cutoff.fired[0] - jumped_at >= 45.0


async def test_the_cutoff_works_without_the_notice(cutoff):
    cutoff.bridge._start_point = None  # what an error in it leaves
    await cutoff.hold(209.0, 205.0, 29.4)
    jumped_at = cutoff.clock.now
    await cutoff.hold(0.4, -0.2, 60.0)
    assert cutoff.fired and cutoff.fired[0] - jumped_at >= 45.0


# --- the loop ---------------------------------------------------------------------------------


async def _until(condition, timeout=3.0):
    for _ in range(int(timeout / 0.01)):
        if condition():
            return
        await asyncio.sleep(0.01)
    raise AssertionError("timed out")


@pytest.fixture
async def looping(monkeypatch):
    monkeypatch.setattr(start_point, "STILL_SEC", 0.2)
    bridge = MotorBridge(_config(), controller=SimpleNamespace(telemetry=_sample(209.0, 205.0)))
    bridge.state = "ACTIVE_WEIGHT_ON"
    bridge.weight_enabled = True
    bridge.last_heartbeat = motor_bridge.time.monotonic() + 60.0
    events: list = []
    bridge.register_telemetry_callback(events.append)
    ctrl = bridge._controller

    async def feed():
        while True:  # a new sample object every 50 ms, like the board's
            ctrl.telemetry = SimpleNamespace(**vars(ctrl.telemetry))
            await asyncio.sleep(0.05)

    tasks = [asyncio.create_task(feed()), asyncio.create_task(bridge._hardware_telemetry_loop())]
    await asyncio.sleep(0.5)
    yield SimpleNamespace(bridge=bridge, ctrl=ctrl, events=events)
    bridge._loop_stall.disarm()  # the loop ends on purpose
    for task in tasks:
        task.cancel()
    await asyncio.gather(*tasks, return_exceptions=True)


def _frames(events):
    return [e for e in events if e["type"] == "telemetry"]


async def test_the_loop_puts_it_in_the_frames_and_emits_no_safety_event(looping):
    assert _frames(looping.events)[-1]["start_point_moved"] is False
    looping.ctrl.telemetry = _sample(0.4, -0.2)
    await _until(lambda: _frames(looping.events)[-1]["start_point_moved"])
    looping.ctrl.telemetry = _sample(0.4, -0.2, on=False)
    await _until(lambda: not _frames(looping.events)[-1]["start_point_moved"])
    kinds = {e["type"] for e in looping.events}
    assert kinds == {"telemetry", "motor_notice"}


async def test_a_lost_link_forgets_the_notice(looping, monkeypatch):
    async def no_recovery():
        return None

    monkeypatch.setattr(looping.bridge, "_link_recovery_step", no_recovery)
    looping.ctrl.telemetry = _sample(0.4, -0.2)
    await _until(lambda: looping.bridge._start_point.moved)
    looping.bridge._start_point_spike = (400.0, 400.0)
    looping.bridge._link_lost = True
    await _until(lambda: not looping.bridge._start_point.moved)
    assert [e["active"] for e in looping.events if e["type"] == "motor_notice"] == [True, False]
    assert looping.bridge._start_point_spike == (0.0, 0.0)


def test_a_sample_arriving_during_the_checks_belongs_to_the_next_frame(replay):
    """The reader thread can replace the newest sample between building a frame and the notice."""
    bridge, clock = replay.bridge, motor_bridge.time

    def tick(built_from, by_then=None):
        clock.now += 0.04
        bridge._controller.telemetry = built_from
        frame = bridge._build_frame_from_swolectl()
        bridge._controller.telemetry = by_then or built_from
        bridge._note_start_point(frame)
        return frame

    for _ in range(700):
        tick(_sample(209.0, 205.0))
    jump = _sample(0.4, -0.2)
    tick(_sample(209.0, 205.0), by_then=jump)
    assert tick(jump).left_cable.velocity == 0.1


async def test_an_error_in_it_never_fails_the_telemetry_tick(looping):
    def broken(*args):
        raise ValueError("boom")

    looping.bridge._start_point.update = broken
    await _until(lambda: looping.bridge._start_point is None)
    before = len(_frames(looping.events))
    await _until(lambda: len(_frames(looping.events)) > before + 3)
    assert looping.bridge.state == "ACTIVE_WEIGHT_ON"
    assert looping.bridge._loop_errors_since is None


# --- what is a shift, and what isn't ----------------------------------------------------------


@pytest.mark.parametrize(
    "held", [(209.0, 205.0), (209.0, 0.0), (0.0, 205.0), (-140.0, -137.0), (65.0, 64.0)]
)
def test_a_shift_from_either_side_of_zero_and_with_one_hand(held):
    w = Watched().shifted(*held)
    w.hold(5.7, 7.6, 5)  # hands settle; still slack
    assert w.watch.moved


def test_several_frames_from_one_sample_count_as_one():
    w = Watched()
    for _ in range(300):
        w.step(209.0, 205.0, dt=0.1)
        w.step(209.0, 205.0, dt=0.035, sample=w.sample)
    w.step(0.4, -0.2, dt=0.035)
    for _ in range(12):
        w.step(0.4, -0.2, dt=0.035, sample=w.sample)
    assert w.changes == [JUMPED]  # one sample alone never confirms it, however long it stands
    w.step(0.4, -0.2)
    assert w.changes == [JUMPED, MOVED]


def test_one_bad_sample_before_a_telemetry_gap_is_no_shift():
    w = Watched()
    w.hold(209.0, 205.0, 29)
    w.step(0.0, 0.0)
    for _ in range(12):
        w.step(0.0, 0.0, dt=0.035, sample=w.sample)
    w.hold(209.0, 205.0, 2)
    assert w.changes == [JUMPED]


def test_a_lost_sample_at_the_jump_still_counts():
    w = Watched()
    w.hold(209.0, 205.0, 29)
    w.step(5.7, 7.6, dt=0.25)
    w.hold(5.7, 7.6, 0.6)
    assert w.changes == [JUMPED, MOVED]


@pytest.mark.parametrize(
    "why, steps",
    [
        ("held too short", [(209.0, 205.0, 15)]),
        ("only just turned on", [(209.0, 205.0, 1)]),
        ("held close to zero", [(40.0, 38.0, 29)]),
        ("still moving slowly", [(209.0 - i, 205.0 - i, 0.24) for i in range(120)]),
    ],
)
def test_no_shift(why, steps):
    w = Watched()
    for left, right, sec in steps:
        w.hold(left, right, sec)
    w.hold(0.4, -0.2, 2)
    assert w.changes == [], why


def test_cables_let_in_fast_are_no_shift():
    w = Watched()
    w.hold(209.0, 205.0, 29)
    for left in (180.0, 130.0, 80.0, 40.0, 10.0, 0.0):  # ~400 units/s
        w.step(left, left)
    w.hold(0.0, 0.0, 2)
    assert w.changes == []


def test_movement_during_a_telemetry_gap_is_no_shift():
    w = Watched()
    w.hold(209.0, 205.0, 29)
    w.step(0.0, 0.0, dt=1.0)
    w.hold(0.0, 0.0, 2)
    assert w.changes == []


@pytest.mark.parametrize("landed", [(0.4, 205.0), (0.4, 60.0), (100.0, 100.0)])
def test_both_cables_must_land_at_zero(landed):
    w = Watched()
    w.hold(209.0, 205.0, 29)
    w.hold(*landed, 2)
    assert w.changes == []


def test_one_bad_sample_is_no_shift():
    w = Watched()
    w.hold(209.0, 205.0, 29)
    w.step(0.0, 0.0)
    w.hold(209.0, 205.0, 2)
    assert w.changes == [JUMPED] and not w.watch.moved


def test_a_board_reset_that_drops_the_weight_is_no_shift():
    w = Watched()
    w.hold(209.0, 205.0, 29)
    w.step(0.0, 0.0)
    w.hold(0.0, 0.0, 2, on=False)
    assert w.changes == [JUMPED] and not w.watch.moved


def test_no_live_telemetry_forgets_the_hold():
    w = Watched()
    w.hold(209.0, 205.0, 29)
    w.step(0.0, 0.0, sample=None)
    w.hold(0.0, 0.0, 2)
    assert w.changes == []


def test_a_new_load_restarts_the_still_time():
    w = Watched()
    w.hold(209.0, 205.0, 25)
    w.hold(209.0, 205.0, 5, load=(20.0, "standard", 0))
    w.hold(0.4, -0.2, 2, load=(20.0, "standard", 0))
    w.hold(209.0, 205.0, 29)
    w.hold(0.4, -0.2, 2, load=(20.0, "standard", 0))  # with the jump itself
    assert w.changes == []


# --- when it clears ---------------------------------------------------------------------------


def test_it_stays_while_the_cable_is_only_pulled_out():
    w = Watched().shifted()
    w.hold(100.0, 100.0, 10)
    w.hold(1.0, 1.0, 1)
    assert w.watch.moved


def test_it_clears_once_the_cables_go_in():
    w = Watched().shifted()
    w.step(-10.0, -10.0)
    assert w.watch.moved
    w.step(-16.0, -10.0)
    assert w.watch.moved  # one of them is still slack
    assert w.step(-16.0, -17.0) == CLEARED
    assert not w.watch.moved


def test_with_one_hand_only_that_cable_has_to_go_in():
    w = Watched().shifted(209.0, 0.0)
    assert w.step(-16.0, 0.0) == CLEARED


def test_it_clears_when_the_board_counts_a_rep():
    w = Watched().shifted()
    assert w.step(1.0, 1.0, reps=1) == CLEARED


def test_it_clears_with_the_weight_off():
    w = Watched().shifted()
    assert w.step(0.4, -0.2, on=False) == CLEARED
    assert w.step(0.4, -0.2, on=False) is None


def test_a_second_hold_is_noticed_again():
    w = Watched().shifted()
    w.hold(-140.0, -137.0, 29)
    w.hold(0.1, 0.2, 1)
    assert w.changes == [JUMPED, MOVED, CLEARED, JUMPED, MOVED]
