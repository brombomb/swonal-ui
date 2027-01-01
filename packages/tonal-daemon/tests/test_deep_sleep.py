"""Deep sleep: the daemon lets go of the motor port so the board can lose its USB power and park.

What must hold: it only sleeps once the board itself confirmed the weight off and holds the minimum
profile; nothing engages while asleep or waking; every WEIGHT OFF meanwhile wakes the motor first;
a wake disengages, confirms and checks the firmware before anything can engage; a failed wake is a
FAULT. The board, port and screen are fakes (test_bring_up_profile.ProfileBoard, Tablet).
"""

import asyncio
import contextlib
import json
import struct
import threading
import time
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

import src.main as daemon_main
import src.motor_bridge as mb
from src.mode_switcher import ModeSwitcher
from src.motor_bridge import (
    MotorAsleepEngageRefused,
    MotorBridge,
    MotorLoadRefused,
    SleepRefused,
)
from swolectl.messages import ResistanceMode, ResistanceProfile
from tests.test_bring_up_profile import (  # noqa: F401  (_stop_board_readers is a fixture)
    COLD,
    MIN_LB,
    ProfileBoard,
    _config,
    _stop_board_readers,
    _stop_loop,
    _wait_for,
    _writes,
)

ARM_WRITES = ["timed_on", "timed_read"]  # Timed Weight Off on, then read back
CLEAR_WRITES = ["timed_off", "timed_read"]
WAKE_WRITES = ["disable_resistance", ("configure_resistance", MIN_LB)] + CLEAR_WRITES


def _state_reply(enabled, delay_ms):
    return struct.pack("<4H", 6, enabled, 0x12, delay_ms) + bytes(4)


ERROR_REPLY = struct.pack("<3H", 6, 3, 0)


class SleepyBoard(ProfileBoard):
    """A ProfileBoard that also has Timed Weight Off (0x102a set, 0x102b read, both answered with
    0x102c). ``setting`` is the board's own, so it is shared by the links to one board."""

    def __init__(self, *args, setting=None, **kwargs):
        super().__init__(*args, **kwargs)
        self.setting = {"enabled": 0, "delay": 1000} if setting is None else setting
        self.frame_callbacks = []
        self.answers = None  # (kind, default payload) -> the payloads sent back
        self.takes = lambda kind: True  # False: the set is lost
        self.late = 0.0  # seconds after send_raw returns that the answer arrives (0: during it)
        self.takes_profile = lambda profile: True  # False: the write is lost, and not echoed
        self.echo = lambda profile: profile.encode()  # None: taken, but no echo comes

    def add_frame_callback(self, callback):
        self.frame_callbacks.append(callback)

    def deliver(self, payload, message_type=0x102C):
        for callback in list(self.frame_callbacks):
            callback(SimpleNamespace(message_type=message_type, payload=payload, source=1))

    def configure_resistance(self, profile):
        held = self.held
        super().configure_resistance(profile)
        if not self.takes_profile(profile):
            self.held = held
            return
        echo = self.echo(profile)
        if echo is not None and self.late:
            threading.Timer(self.late, self.deliver, (echo, mb.MSG_PROFILE_ECHO)).start()
        elif echo is not None:
            self.deliver(echo, mb.MSG_PROFILE_ECHO)

    def send_raw(self, message_type, payload=b"", *, destination=1):
        if message_type not in (0x102A, 0x102B):
            return super().send_raw(message_type, payload, destination=destination)
        assert destination == 1
        if message_type == 0x102B:
            assert payload == struct.pack("<2H", 6, 0)
            kind = "timed_read"
        else:
            feature, enabled, two, delay = struct.unpack("<4H", payload)
            assert (feature, two) == (6, 2)
            kind = "timed_on" if enabled else "timed_off"
        self._write(kind)
        if kind != "timed_read" and self.takes(kind):
            self.setting.update(enabled=enabled, delay=delay)
        reply = _state_reply(self.setting["enabled"], self.setting["delay"])
        for sent in [reply] if self.answers is None else self.answers(kind, reply):
            if self.late:
                threading.Timer(self.late, self.deliver, (sent,)).start()
            else:
                self.deliver(sent)


def mb_profile(weight_lb):
    return ResistanceProfile.for_mode(weight_lb, ResistanceMode.BASIC).encode()


def _mute(kind, reply):
    return []


class FakeBle:
    _running = False

    async def start(self):
        pass

    async def disconnect_all(self):
        pass


class Tablet:
    """A bridge on a fake board, plus the tablet around it: a motor port that exists only while the
    screen (and so the hub) has power. Each open after the first gets the next of ``boards``."""

    def __init__(self, monkeypatch, config=None):
        self.log = []
        self.events = []
        self.node = ("/dev/ttyACM0", 1, 0, 0o600)
        self.screen_on_calls = 0
        self.screen_works = True
        self.open_error = None
        self.opened = []
        self.nodes = 1
        self.setting = {"enabled": 0, "delay": 1000}
        self.late = 0.0
        self.first = SleepyBoard("first", self.log, held_lb=80.0, setting=self.setting)
        self.boards = [self.another("second")]
        self.bridge = MotorBridge(
            config or _config(), controller=self.first, controller_factory=self.open
        )
        self.bridge.register_telemetry_callback(self.events.append)
        self.switcher = ModeSwitcher(self.bridge, FakeBle(), "http://127.0.0.1:3000")
        monkeypatch.setattr(self.bridge, "_motor_port_node", lambda: self.node)
        monkeypatch.setattr(self.bridge, "_turn_screen_on", self.turn_screen_on)
        monkeypatch.setattr(mb, "SLEEP_WATCH_INTERVAL_SEC", 0.02)
        monkeypatch.setattr(mb, "SLEEP_WAKE_PORT_SETTLE_SEC", 0.0)
        monkeypatch.setattr(mb, "SLEEP_WAKE_PORT_WAIT_SEC", 0.3)
        monkeypatch.setattr(mb, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
        monkeypatch.setattr(mb, "TIMED_OFF_REPLY_WAIT_SEC", 0.1, raising=False)
        monkeypatch.setattr(mb, "SLEEP_PROFILE_QUIET_SEC", 0.05, raising=False)
        monkeypatch.setattr(mb, "TIMED_OFF_OWED_SEC", 0.2, raising=False)
        # raising=False: the race tests must also run against a daemon without the grace.
        monkeypatch.setattr(mb, "SLEEP_SCREEN_OFF_GRACE_SEC", 0.3, raising=False)

    def another(self, name):
        board = SleepyBoard(
            name, self.log, held_lb=MIN_LB, announcement=None, setting=self.setting
        )
        board.late = self.late
        return board

    def answer_late(self, seconds=0.03):
        """As on the device: every answer arrives after send_raw has returned."""
        self.late = seconds
        for board in [self.first] + self.boards:
            board.late = seconds

    @property
    def second(self):
        return self.boards[0]

    def open(self, port):
        if self.node is None or self.open_error is not None:
            raise self.open_error or FileNotFoundError(2, "No such file or directory", port)
        board = next(b for b in self.boards if not b.closed and not b.broken)
        self.opened.append(board)
        return board

    def screen_off(self):
        """The screen goes off and the board's USB power with it: the port vanishes, and a link
        open on it dies."""
        self.node = None
        for board in self.opened:
            if not board.closed:
                board.break_link()

    def screen_on(self):
        self.nodes += 1  # a new node, Android's default owner
        self.node = ("/dev/ttyACM0", self.nodes, 1001, 0o660)

    async def turn_screen_on(self):
        self.screen_on_calls += 1
        if self.screen_works:
            self.screen_on()

    def named(self, reason):
        return [e for e in self.events if e.get("reason") == reason]

    def sleep_statuses(self):
        return [e["status"] for e in self.events if e.get("type") == "motor_sleep"]

    async def asleep(self, screen_off=True):
        await self.bridge.initialize()
        await self.switcher.sleep_motor()
        assert self.bridge.state == "SLEEPING"
        if screen_off:
            self.screen_off()
        self.log.clear()

    async def stop(self):
        self.bridge._stop_sleep_watch()
        await _stop_loop(self.bridge)


@pytest.fixture
async def tablet(monkeypatch):
    t = Tablet(monkeypatch)
    yield t
    await t.stop()


def _mock_config():
    config = _config()
    config["daemon"]["mock_mode"] = True
    return config


def _awake(bridge):
    return bridge.state == "IDLE_WEIGHT_OFF" and not bridge.weight_enabled and not bridge._waking


# ---- going to sleep ------------------------------------------------------------------------------


@pytest.mark.parametrize("late", [0.0, 0.03], ids=["prompt", "late"])
async def test_sleep_confirms_off_and_writes_the_minimum_before_it_closes_the_port(tablet, late):
    tablet.answer_late(late)
    await tablet.bridge.initialize()
    await tablet.bridge.set_target_weight(60.0)
    tablet.log.clear()
    await tablet.switcher.sleep_motor()
    writes = _writes(tablet.log, "first")
    assert writes[0] == "disable_resistance"
    assert writes[-4:] == [("configure_resistance", MIN_LB)] + ARM_WRITES + ["close"]
    assert tablet.setting == {"enabled": 1, "delay": 1000}
    assert tablet.first.held.base_tenths_lb == MIN_LB * 10
    assert tablet.bridge.state == "SLEEPING"
    assert tablet.bridge.weight_enabled is False
    assert tablet.bridge.supervised is False
    assert tablet.bridge._controller is None
    assert tablet.bridge.engage_block_reason is None
    assert tablet.sleep_statuses() == ["asleep"]


async def test_no_sleep_unless_the_board_confirms_off(tablet):
    await tablet.bridge.initialize()
    tablet.first.disable_takes_effect = False
    tablet.first.on_disable = tablet.first.press_handle  # on just as the disengage goes out
    with pytest.raises(SleepRefused, match="did not confirm"):
        await tablet.switcher.sleep_motor()
    tablet.first.on_disable = None
    assert not tablet.first.closed
    assert tablet.bridge.state != "SLEEPING"
    tablet.first.disable_takes_effect = True


async def test_no_sleep_when_the_minimum_profile_was_not_written(tablet):
    await tablet.bridge.initialize()
    tablet.first.profile_error = RuntimeError("nope")
    with pytest.raises(SleepRefused, match="minimum-weight profile"):
        await tablet.switcher.sleep_motor()
    assert not tablet.first.closed
    assert _awake(tablet.bridge)
    assert tablet.bridge.engage_block_reason is None


def _last_writes_lost(count):
    """takes_profile for a board that loses the next ``count`` profile writes."""
    lost = [count]

    def takes(_profile):
        lost[0] -= 1
        return lost[0] < 0

    return takes


@pytest.mark.parametrize(
    "what, state", [("lost", "unknown"), ("no echo", "unknown"), ("another profile", "mismatch")]
)
async def test_no_sleep_unless_the_board_confirms_the_minimum_profile(
    tablet, monkeypatch, what, state
):
    """Off telemetry says nothing of the profile the board holds, and a press engages that one."""
    monkeypatch.setattr(mb, "SLEEP_PROFILE_ECHO_WAIT_SEC", 0.1)
    await tablet.bridge.initialize()
    await tablet.bridge.set_target_weight(60.0)
    if what == "lost":
        tablet.first.takes_profile = lambda profile: False
    elif what == "no echo":
        tablet.first.echo = lambda profile: None
    else:
        other = mb_profile(70.0)
        tablet.first.echo = lambda profile: other
    tablet.log.clear()
    with pytest.raises(SleepRefused, match="minimum-weight profile .%s" % state):
        await tablet.switcher.sleep_motor()
    if what == "lost":
        assert tablet.first.held.base_tenths_lb == 600
    assert not tablet.first.closed
    assert _awake(tablet.bridge)
    assert tablet.setting["enabled"] == 0
    assert "timed_on" not in _writes(tablet.log, "first")
    assert tablet.bridge.engage_block_reason is None


async def test_a_lost_minimum_profile_is_written_once_more(tablet, monkeypatch):
    monkeypatch.setattr(mb, "SLEEP_PROFILE_ECHO_WAIT_SEC", 0.1)
    await tablet.bridge.initialize()
    await tablet.bridge.set_target_weight(60.0)
    tablet.first.takes_profile = _last_writes_lost(2)  # the disengage's own, and sleep's first
    await tablet.switcher.sleep_motor()
    assert tablet.bridge.state == "SLEEPING"
    assert tablet.first.held.base_tenths_lb == MIN_LB * 10


async def test_a_late_echo_does_not_confirm_a_lost_minimum_profile(tablet, monkeypatch):
    """Nor if the heavier load after it was never echoed: the sleep's own write waits it out."""
    monkeypatch.setattr(mb, "SLEEP_PROFILE_QUIET_SEC", 0.4)
    monkeypatch.setattr(mb, "SLEEP_PROFILE_ECHO_WAIT_SEC", 0.2)
    await tablet.bridge.initialize()
    original = tablet.bridge.disengage_and_confirm

    async def then_a_load_gets_in(**kwargs):
        tablet.first.echo = lambda profile: None
        confirmed = await original(**kwargs)
        await tablet.bridge.set_target_weight(60.0)
        tablet.first.takes_profile = lambda profile: False
        late = (mb_profile(MIN_LB), mb.MSG_PROFILE_ECHO)  # of the disengage's own write
        threading.Timer(0.15, tablet.first.deliver, late).start()
        return confirmed

    monkeypatch.setattr(tablet.bridge, "disengage_and_confirm", then_a_load_gets_in)
    with pytest.raises(SleepRefused, match="minimum-weight profile .unknown"):
        await tablet.switcher.sleep_motor()
    assert tablet.first.held.base_tenths_lb == 600
    assert not tablet.first.closed


@pytest.mark.parametrize("what", ["press", "wake"])
async def test_nothing_is_written_if_the_wait_before_it_ends_with_a_press_or_wake(
    tablet, monkeypatch, what
):
    """The sample that ends the wait may read the latch on: never a weight to an engaged board."""
    await tablet.bridge.initialize()
    original = tablet.bridge._sample_sent_after

    async def and_then(ctrl, mark, when):
        await original(ctrl, mark, when)
        if when == "before":
            tablet.log.clear()
            if what == "press":
                tablet.first.press_handle()
            else:
                tablet.bridge.cancel_sleep_entry()

    monkeypatch.setattr(tablet.bridge, "_sample_sent_after", and_then)
    with pytest.raises(SleepRefused):
        await tablet.switcher.sleep_motor()
    assert ("configure_resistance", MIN_LB) not in _writes(tablet.log, "first")
    assert not tablet.first.closed


async def test_an_echo_stuck_in_the_receive_path_does_not_confirm_either(tablet, monkeypatch):
    """However long it takes: what the board sent before is read before the sleep writes."""
    monkeypatch.setattr(mb, "SLEEP_PROFILE_ECHO_WAIT_SEC", 0.2)
    await tablet.bridge.initialize()
    original = tablet.bridge.disengage_and_confirm

    async def then_a_load_gets_in_and_reading_stalls(**kwargs):
        tablet.first.echo = lambda profile: None
        confirmed = await original(**kwargs)
        await tablet.bridge.set_target_weight(60.0)
        tablet.first.takes_profile = lambda profile: False
        tablet.first.streaming = False

        def read_again():  # in the order the board sent it
            tablet.first.deliver(mb_profile(MIN_LB), mb.MSG_PROFILE_ECHO)
            tablet.first.streaming = True

        threading.Timer(0.3, read_again).start()  # well after the quiet time
        return confirmed

    monkeypatch.setattr(
        tablet.bridge, "disengage_and_confirm", then_a_load_gets_in_and_reading_stalls
    )
    with pytest.raises(SleepRefused, match="minimum-weight profile .unknown"):
        await tablet.switcher.sleep_motor()
    assert tablet.first.held.base_tenths_lb == 600
    assert not tablet.first.closed


@pytest.mark.parametrize("wait", ["quiet", "echo", "sample"])
@pytest.mark.parametrize("what", ["wake", "weight off"])
async def test_a_wake_or_weight_off_ends_the_waits_after_the_profile_write(
    tablet, monkeypatch, wait, what
):
    monkeypatch.setattr(mb, "SLEEP_PROFILE_ECHO_WAIT_SEC", 5.0)
    monkeypatch.setattr(mb, "SLEEP_FRESH_SAMPLE_WAIT_SEC", 5.0)
    await tablet.bridge.initialize()
    written = 2
    if wait == "quiet":
        monkeypatch.setattr(mb, "SLEEP_PROFILE_QUIET_SEC", 5.0)
        written = 1  # the opening disengage's own alone
    tablet.log.clear()
    minimum = ("configure_resistance", MIN_LB)

    def echo(profile):
        if _writes(tablet.log, "first").count(minimum) < 2:
            return profile.encode()  # the opening disengage's own write
        if wait == "sample":
            tablet.first.streaming = False
            return profile.encode()
        return None

    tablet.first.echo = echo
    sleep = asyncio.ensure_future(tablet.switcher.sleep_motor())
    assert await _wait_for(lambda: _writes(tablet.log, "first").count(minimum) == written)
    await asyncio.sleep(0.3 if wait == "quiet" else 0.05)
    assert not sleep.done()
    tablet.log.clear()
    started = time.monotonic()
    if what == "wake":
        await tablet.bridge.wake_from_sleep("test")
    else:
        await tablet.bridge.disable_resistance()
        assert "disable_resistance" in _writes(tablet.log, "first")
    with pytest.raises(SleepRefused):
        await sleep
    assert time.monotonic() - started < 1.0
    assert minimum not in _writes(tablet.log, "first")
    assert not tablet.first.closed


async def test_an_earlier_writes_echo_does_not_confirm_a_lost_minimum_profile(tablet):
    """The 5 lb echo on its way is from before the lifter's 60 lb, whose echo comes right after."""
    await tablet.bridge.initialize()
    await tablet.bridge.set_target_weight(60.0)
    sixty = mb_profile(60.0)
    tablet.first.takes_profile = lambda profile: False
    answers = tablet.first.answers

    def timed_off_answers(kind, reply):
        if kind == "timed_on":
            tablet.first.deliver(sixty, mb.MSG_PROFILE_ECHO)
        return [reply]

    tablet.first.answers = timed_off_answers
    original = tablet.bridge._send_minimum_profile_unlocked

    async def lost_but_an_old_echo_comes(ctrl):
        written = await original(ctrl)
        tablet.first.deliver(mb_profile(MIN_LB), mb.MSG_PROFILE_ECHO)
        return written

    tablet.bridge._send_minimum_profile_unlocked = lost_but_an_old_echo_comes
    with pytest.raises(SleepRefused, match="minimum-weight profile"):
        await tablet.switcher.sleep_motor()
    tablet.first.answers = answers
    assert tablet.first.held.base_tenths_lb == 600
    assert not tablet.first.closed


async def test_a_press_after_the_last_profile_write_stops_the_sleep(tablet):
    """The press latches the board on between the confirmation and the close."""
    await tablet.bridge.initialize()
    writes = []

    def on_configure():
        writes.append(1)
        if len(writes) == 2:  # the second write is the one just before the close
            tablet.first.press_handle()

    tablet.first.on_configure = on_configure
    with pytest.raises(SleepRefused):
        await tablet.switcher.sleep_motor()
    assert not tablet.first.closed
    assert await _wait_for(lambda: tablet.first.telemetry.device_enabled is False), (
        "the uncommanded-engage guard still runs"
    )


async def test_no_sleep_without_fresh_telemetry(tablet, monkeypatch):
    monkeypatch.setattr(mb, "SLEEP_FRESH_SAMPLE_WAIT_SEC", 0.1)
    await tablet.bridge.initialize()
    count = []

    def on_configure():
        count.append(1)
        if len(count) == 2:
            tablet.first.streaming = False

    tablet.first.on_configure = on_configure
    with pytest.raises(SleepRefused, match="telemetry"):
        await tablet.switcher.sleep_motor()
    assert not tablet.first.closed


@pytest.mark.parametrize(
    "setup, why",
    [
        (lambda b: setattr(b, "maintenance_locked", True), "system update"),
        (lambda b: setattr(b, "weight_enabled", True), "not known to be off"),
        (lambda b: setattr(b, "state", "FAULT"), "FAULT"),
        (lambda b: setattr(b, "state", "STOCK_MODE"), "STOCK_MODE"),
        (lambda b: setattr(b, "_link_lost", True), "no motor board link"),
        (lambda b: setattr(b, "_firmware_problem", "not checked"), "firmware is not verified"),
        (
            lambda b: setattr(b, "machine_limits", b.machine_limits._replace(model="tonal2")),
            "not supported",
        ),
    ],
)
async def test_sleep_is_refused_unless_idle_live_and_verified(tablet, setup, why):
    await tablet.bridge.initialize()
    tablet.bridge._check_can_sleep()  # would sleep, but for the change below
    setup(tablet.bridge)
    tablet.log.clear()
    with pytest.raises(SleepRefused, match=why):
        await tablet.switcher.sleep_motor()
    assert tablet.log == []


async def test_a_weight_off_waiting_for_the_lock_stops_the_sleep(tablet):
    await tablet.bridge.initialize()
    offs = []

    def on_configure():
        tablet.first.on_configure = second

    def second():
        loop.call_soon_threadsafe(
            lambda: offs.append(asyncio.ensure_future(tablet.bridge.disable_resistance()))
        )

    loop = asyncio.get_running_loop()
    tablet.first.on_configure = on_configure
    with pytest.raises(SleepRefused):
        await tablet.switcher.sleep_motor()
    await offs[0]
    assert not tablet.first.closed
    assert tablet.bridge.state == "IDLE_WEIGHT_OFF"


async def test_an_engage_during_sleep_entry_is_refused(tablet):
    await tablet.bridge.initialize()
    going = asyncio.ensure_future(tablet.switcher.sleep_motor())
    await asyncio.sleep(0)
    with pytest.raises(RuntimeError, match="going to sleep"):
        await tablet.bridge.enable_resistance()
    assert not going.done() and tablet.bridge.state != "SLEEPING"  # refused, not queued
    await going
    assert "enable_resistance" not in _writes(tablet.log, "first")


async def test_a_wake_during_sleep_entry_stops_it_before_it_is_answered(tablet):
    await tablet.bridge.initialize()
    going = asyncio.ensure_future(tablet.switcher.sleep_motor())
    await asyncio.sleep(0)
    assert not going.done()
    assert await tablet.bridge.wake_from_sleep("test") is False
    with pytest.raises(SleepRefused, match="wake was asked for"):
        await going
    assert not tablet.first.closed
    assert _awake(tablet.bridge)
    await tablet.switcher.sleep_motor()  # nothing left over: the next sleep goes through
    assert tablet.bridge.state == "SLEEPING"


async def test_a_wake_while_the_port_closes_wakes_the_motor_right_after(tablet, monkeypatch):
    await tablet.bridge.initialize()
    close, wakes = tablet.bridge._stop_loop_and_close_port_unlocked, []

    async def closing(*args):
        wakes.append(asyncio.ensure_future(tablet.bridge.wake_from_sleep("test")))
        await asyncio.sleep(0)
        await close(*args)

    monkeypatch.setattr(tablet.bridge, "_stop_loop_and_close_port_unlocked", closing)
    with pytest.raises(SleepRefused, match="wake was asked for"):  # the screen must stay on
        await tablet.switcher.sleep_motor()
    assert await wakes[0] is True
    assert _awake(tablet.bridge)
    assert _writes(tablet.log, "second") == WAKE_WRITES
    assert tablet.sleep_statuses() == ["waking", "awake"]


async def test_a_refused_sleep_wakes_even_if_whoever_asked_gave_up(tablet, monkeypatch):
    await tablet.bridge.initialize()
    close = tablet.bridge._stop_loop_and_close_port_unlocked

    async def closing(*args):
        asked = asyncio.ensure_future(tablet.bridge.wake_from_sleep("test"))
        await asyncio.sleep(0)
        asked.cancel()
        await close(*args)

    monkeypatch.setattr(tablet.bridge, "_stop_loop_and_close_port_unlocked", closing)
    with pytest.raises(SleepRefused):
        await tablet.switcher.sleep_motor()
    assert await _wait_for(lambda: _awake(tablet.bridge))


async def test_a_wake_that_fails_before_there_is_a_link_keeps_reconnecting(tablet, monkeypatch):
    await tablet.asleep()

    async def broken():
        raise PermissionError(1, "no")

    monkeypatch.setattr(tablet.bridge, "_wait_for_motor_port", broken)
    with pytest.raises(PermissionError):
        await tablet.bridge.wake_from_sleep("test")
    assert (tablet.bridge.state, tablet.bridge.weight_enabled) == ("FAULT", True)
    assert tablet.named("MOTOR_LINK_LOST")
    tablet.screen_on()
    assert await _wait_for(lambda: _awake(tablet.bridge))


@pytest.mark.parametrize("what", ["weight off", "maintenance lock", "mode switch"])
async def test_whatever_needs_the_motor_while_the_port_closes_wakes_it(tablet, monkeypatch, what):
    await tablet.bridge.initialize()
    close, asked = tablet.bridge._stop_loop_and_close_port_unlocked, []

    async def steps(off_confirmed):
        return {"off_confirmed": off_confirmed, "state": tablet.bridge.state}

    ask = {
        "weight off": tablet.bridge.disable_resistance,
        "maintenance lock": lambda: tablet.bridge.set_maintenance_lock(True),
        "mode switch": lambda: tablet.switcher._transition("mode switch to Stock", steps),
    }[what]

    async def closing(*args):
        asked.append(asyncio.ensure_future(ask()))
        await asyncio.sleep(0.01)
        await close(*args)

    monkeypatch.setattr(tablet.bridge, "_stop_loop_and_close_port_unlocked", closing)
    with pytest.raises(SleepRefused, match="wake was asked for"):
        await tablet.switcher.sleep_motor()
    reply = await asked[0]
    if what == "mode switch":
        assert reply == {"off_confirmed": True, "state": "IDLE_WEIGHT_OFF"}
    assert _awake(tablet.bridge)
    assert "disable_resistance" in _writes(tablet.log, "second")


async def test_a_port_that_does_not_close_is_a_lost_link_not_sleep(tablet, monkeypatch):
    await tablet.bridge.initialize()

    def close():
        raise OSError(5, "close failed")

    with monkeypatch.context() as patch:
        patch.setattr(tablet.first, "close", close)
        with pytest.raises(OSError):
            await tablet.switcher.sleep_motor()
    assert tablet.named("MOTOR_LINK_LOST")
    assert tablet.bridge.state != "SLEEPING"


async def test_sleep_is_refused_during_a_mode_switch(tablet):
    await tablet.bridge.initialize()
    async with tablet.switcher._transition_lock:
        with pytest.raises(SleepRefused, match="mode switch"):
            await tablet.switcher.sleep_motor()


# ---- while asleep --------------------------------------------------------------------------------


async def test_the_planned_power_cut_raises_no_link_loss(tablet):
    await tablet.asleep()
    await asyncio.sleep(0.1)
    await tablet.bridge._on_link_lost("late reader error")
    assert tablet.bridge.state == "SLEEPING"
    assert not tablet.named("MOTOR_LINK_LOST")
    frames = [e for e in tablet.events if e.get("motor_state") == "SLEEPING"]
    assert frames and all(f["snapshot"] and not f["weight_enabled"] for f in frames)


async def test_engages_and_loads_are_refused_and_do_not_wake(tablet):
    await tablet.asleep()
    for engage in (
        tablet.bridge.enable_resistance,
        tablet.bridge.toggle_resistance,
        lambda: tablet.bridge.toggle_resistance(from_button=True),
    ):
        with pytest.raises(MotorAsleepEngageRefused) as refused:
            await engage()
        assert refused.value.code == "SLEEPING"
        assert str(refused.value) == "Refused: Tonal is asleep; tap its screen"
    with pytest.raises(ValueError, match="asleep"):
        await tablet.bridge.set_target_weight(40.0)
    with pytest.raises(MotorLoadRefused) as load:
        await tablet.bridge.set_target_weight(40.0, require_disengaged=True)
    assert load.value.code == "ENGAGED"
    assert tablet.bridge.state == "SLEEPING"
    assert tablet.log == [] and tablet.screen_on_calls == 0


async def test_the_kiosk_going_quiet_does_not_wake_the_motor(tablet):
    await tablet.asleep()
    assert tablet.bridge.automatic_disengage_wanted() is False


async def test_shutdown_while_asleep_sends_nothing(tablet):
    await tablet.asleep()
    await tablet.bridge.release_port()
    assert tablet.bridge.state == "SLEEPING"
    assert tablet.log == []
    assert tablet.bridge._sleep_watch_task is None


async def test_shutdown_while_a_wake_waits_for_the_port_ends_the_wake(tablet):
    await tablet.asleep()
    tablet.screen_works = False
    waking = asyncio.ensure_future(tablet.bridge.wake_from_sleep("test"))
    await asyncio.sleep(0.05)
    await tablet.bridge.release_port()
    with pytest.raises(asyncio.CancelledError):
        await waking
    assert tablet.log == [] and tablet.bridge._waking is False


# ---- waking --------------------------------------------------------------------------------------


async def test_the_port_coming_back_wakes_the_motor_disengage_first(tablet):
    await tablet.asleep()
    await asyncio.sleep(0.06)
    assert tablet.bridge.state == "SLEEPING"
    tablet.screen_on()
    assert await _wait_for(lambda: _awake(tablet.bridge))
    assert _writes(tablet.log, "second") == WAKE_WRITES
    assert tablet.bridge.supervised is True
    # A board that kept running announces nothing: accepted from the last cold start's record.
    assert tablet.bridge.firmware_status()["firmware_verified_by"] == "last_cold_start"
    assert tablet.sleep_statuses() == ["asleep", "waking", "awake"]
    assert not tablet.named("MOTOR_LINK_LOST")
    await tablet.bridge.enable_resistance()
    assert tablet.second.telemetry.device_enabled is True


async def test_a_port_replaced_between_two_looks_wakes_the_motor(tablet):
    await tablet.asleep(screen_off=False)
    tablet.screen_on()  # gone and back again: never seen missing, but another node
    assert await _wait_for(lambda: _awake(tablet.bridge))


async def test_a_port_that_never_goes_away_wakes_the_motor(tablet, monkeypatch):
    """The app died before it turned the screen off, or this tablet keeps the hub powered."""
    monkeypatch.setattr(mb, "SLEEP_POWER_OFF_WAIT_SEC", 0.1)
    await tablet.asleep(screen_off=False)
    assert await _wait_for(lambda: _awake(tablet.bridge))
    assert _writes(tablet.log, "second") == WAKE_WRITES


async def test_a_board_that_engaged_by_itself_is_disengaged_on_wake(tablet, caplog):
    await tablet.asleep()
    tablet.second.press_handle()
    tablet.screen_on()
    assert await _wait_for(lambda: _awake(tablet.bridge))
    assert tablet.second.telemetry.device_enabled is False
    assert "the board had engaged by itself" in caplog.text


async def test_nothing_engages_while_waking(tablet):
    await tablet.asleep()
    refused = []

    def during_handshake():
        async def engage():
            for call in (tablet.bridge.enable_resistance, tablet.bridge.toggle_resistance):
                try:
                    await call()
                    refused.append(None)
                except RuntimeError as exc:
                    refused.append(exc)

        asyncio.run_coroutine_threadsafe(engage(), loop).result(2.0)

    loop = asyncio.get_running_loop()
    tablet.second.bring_up = during_handshake
    await tablet.bridge.wake_from_sleep("test")
    assert [type(r) for r in refused] == [MotorAsleepEngageRefused] * 2
    assert "enable_resistance" not in _writes(tablet.log, "second")
    assert _awake(tablet.bridge)


async def test_a_debounced_press_while_waking_reads_as_asleep_too(tablet, monkeypatch):
    await tablet.asleep()
    sent = []

    async def broadcast(payload):
        sent.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", tablet.bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", broadcast)

    def during_handshake():
        asyncio.run_coroutine_threadsafe(
            daemon_main.handle_ble_event(
                {"type": "handle_event", "action": "toggle_weight", "debounced": True}
            ),
            loop,
        ).result(2.0)

    loop = asyncio.get_running_loop()
    tablet.second.bring_up = during_handshake
    await tablet.bridge.wake_from_sleep("test")
    assert [m.get("reason") for m in sent if m["type"] == "safety_event"] == ["SLEEPING"]
    assert "enable_resistance" not in _writes(tablet.log, "second")
    assert _awake(tablet.bridge)


async def test_weight_off_while_waking_goes_out_at_once_on_the_live_link(tablet):
    await tablet.asleep()
    tablet.bridge._stop_sleep_watch()

    def silent():  # no samples after the disengage: the wake keeps waiting for the board to confirm
        tablet.second.streaming = False

    tablet.second.on_disable = silent
    waking = asyncio.ensure_future(tablet.bridge.wake_from_sleep("test"))
    assert await _wait_for(lambda: "disable_resistance" in _writes(tablet.log, "second"))
    before = _writes(tablet.log, "second").count("disable_resistance")
    await tablet.bridge.disable_resistance()
    assert not waking.done()
    assert _writes(tablet.log, "second").count("disable_resistance") > before
    waking.cancel()
    tablet.bridge._wake_task.cancel()
    await asyncio.gather(waking, tablet.bridge._wake_task, return_exceptions=True)


async def test_a_sleep_asked_for_while_waking_is_refused(tablet):
    await tablet.asleep()
    tablet.bridge._stop_sleep_watch()
    waking = asyncio.ensure_future(tablet.bridge.wake_from_sleep("test"))
    await asyncio.sleep(0)
    with pytest.raises(SleepRefused, match="waking up"):
        await tablet.switcher.sleep_motor()
    await waking
    assert _awake(tablet.bridge)


async def test_wakes_asked_for_together_are_one_wake(tablet):
    await tablet.asleep()
    tablet.screen_on()
    woke = await asyncio.gather(*(tablet.bridge.wake_from_sleep("x%d" % i) for i in range(3)))
    assert woke == [True, True, True]
    assert _writes(tablet.log, "second") == WAKE_WRITES
    assert await tablet.bridge.wake_from_sleep("again") is False


async def test_a_wake_survives_its_caller_being_cancelled(tablet):
    await tablet.asleep()
    tablet.bridge._stop_sleep_watch()  # or it would start a wake of its own
    caller = asyncio.ensure_future(tablet.bridge.wake_from_sleep("test"))
    await asyncio.sleep(0)
    caller.cancel()
    with pytest.raises(asyncio.CancelledError):
        await caller
    assert not _awake(tablet.bridge)
    assert await _wait_for(lambda: _awake(tablet.bridge))
    assert tablet.screen_on_calls == 1


async def test_weight_off_while_asleep_turns_the_screen_on_and_reaches_the_board(tablet):
    await tablet.asleep()
    tablet.second.press_handle()  # engaged by itself, unseen
    await tablet.bridge.disable_resistance()
    assert tablet.screen_on_calls == 1
    assert _writes(tablet.log, "second")[0] == "disable_resistance"
    assert tablet.second.telemetry.device_enabled is False
    assert _awake(tablet.bridge)


async def test_weight_off_that_cannot_wake_the_board_fails_and_counts_it_on(tablet):
    await tablet.asleep()
    tablet.screen_works = False
    with pytest.raises(RuntimeError):
        await tablet.bridge.disable_resistance()
    assert tablet.bridge.state == "FAULT"
    assert tablet.bridge.weight_enabled is True
    assert len(tablet.named("MOTOR_LINK_LOST")) == 1
    assert tablet.sleep_statuses() == ["asleep", "waking", "wake_failed"]
    with pytest.raises(RuntimeError):
        await tablet.bridge.enable_resistance()
    tablet.screen_on()  # someone taps the screen: the reconnect takes it from there
    assert await _wait_for(lambda: _awake(tablet.bridge))
    assert _writes(tablet.log, "second") == WAKE_WRITES


async def test_a_wake_the_board_does_not_confirm_is_a_fault(tablet):
    await tablet.asleep()
    tablet.second.press_handle()
    tablet.second.disable_takes_effect = False
    tablet.screen_on()
    with pytest.raises(RuntimeError):
        await tablet.bridge.wake_from_sleep("test")
    assert tablet.bridge.state == "FAULT" and tablet.bridge.weight_enabled is True
    assert await _wait_for(
        lambda: any(e.get("motor_state") == "FAULT" for e in tablet.events)
    ), "telemetry says so"


async def test_a_wake_without_a_verified_firmware_is_a_fault(tablet):
    await tablet.asleep()
    tablet.bridge._record_known = True
    tablet.bridge._record_value = None
    tablet.bridge._record_problem = "there is no record of an earlier cold start"
    tablet.screen_on()
    with pytest.raises(RuntimeError):
        await tablet.bridge.wake_from_sleep("test")
    assert tablet.bridge.state == "FAULT"
    with pytest.raises(RuntimeError):
        await tablet.bridge.enable_resistance()


async def test_the_maintenance_lock_wakes_the_motor_first(tablet):
    await tablet.asleep()
    reply = await tablet.bridge.set_maintenance_lock(True)
    assert reply["maintenance_locked"] is True and reply["weight_enabled"] is False
    assert "disable_resistance" in _writes(tablet.log, "second")
    assert tablet.bridge.state == "IDLE_WEIGHT_OFF"


async def test_the_maintenance_lock_is_not_acknowledged_if_the_motor_does_not_wake(tablet):
    await tablet.asleep()
    tablet.screen_works = False
    with pytest.raises(RuntimeError):
        await tablet.bridge.set_maintenance_lock(True)
    assert tablet.bridge.maintenance_locked is True


async def test_recover_motor_wakes_it(tablet):
    await tablet.asleep()
    assert (await tablet.switcher.clear_motor_fault())["state"] == "IDLE_WEIGHT_OFF"


async def test_a_switch_to_stock_wakes_and_confirms_before_it_releases(tablet, monkeypatch):
    await tablet.asleep()
    order = []

    async def release():
        order.append((tablet.bridge.state, tablet.bridge._latest_disengage_write_confirmed()))
        raise RuntimeError("stop here")

    monkeypatch.setattr(tablet.bridge, "release_port", release)
    await tablet.switcher.switch_to_stock()
    assert order == [("IDLE_WEIGHT_OFF", True)]
    assert _writes(tablet.log, "second")[0] == "disable_resistance"


async def test_stock_is_not_handed_a_motor_that_did_not_wake(tablet, monkeypatch):
    await tablet.asleep()
    tablet.screen_works = False
    released = []
    monkeypatch.setattr(tablet.bridge, "release_port", lambda: released.append(1))
    assert (await tablet.switcher.switch_to_stock())["status"] == "error"
    assert not released


async def test_it_can_sleep_again_after_a_wake(tablet):
    await tablet.asleep()
    tablet.screen_on()
    assert await _wait_for(lambda: _awake(tablet.bridge))
    await tablet.switcher.sleep_motor()
    assert tablet.bridge.state == "SLEEPING"


async def test_an_unplanned_link_loss_still_warns(tablet):
    await tablet.bridge.initialize()
    tablet.first.break_link()
    assert await _wait_for(lambda: tablet.named("MOTOR_LINK_LOST"))


# ---- the other safety rules, asleep -------------------------------------------------------------


async def test_going_to_sleep_clears_a_start_point_notice(tablet, monkeypatch):
    await tablet.bridge.initialize()

    class Moved:
        moved = True

        def reset(self):
            self.moved = False
            return mb.START_POINT_CLEARED

        def update(self, *args, **kwargs):
            return None

    def notices():
        return [e["active"] for e in tablet.events if e.get("type") == "motor_notice"]

    await _stop_loop(tablet.bridge)  # the loop's own start resets the watch
    tablet.bridge._start_point = Moved()
    await tablet.switcher.sleep_motor()
    assert notices() == [False]


@pytest.mark.parametrize("hold", ["off_tonal", "step_load"])
async def test_a_press_an_app_also_holds_reads_as_asleep_and_wakes_to_turn_off(
    tablet, monkeypatch, hold
):
    await tablet.asleep()
    if hold == "off_tonal":
        tablet.bridge.set_off_tonal_step(True)
    else:
        tablet.bridge.set_button_engage_hold(True)
    sent = []

    async def broadcast(payload):
        sent.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", tablet.bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", broadcast)
    await daemon_main.handle_ble_event({"type": "handle_event", "action": "toggle_weight"})
    assert [m.get("reason") for m in sent if m["type"] == "safety_event"] == ["SLEEPING"]
    assert _awake(tablet.bridge)
    writes = _writes(tablet.log, "second")
    assert writes[0] == "disable_resistance" and "enable_resistance" not in writes


async def test_a_press_whose_wake_cannot_confirm_the_weight_off_says_so(tablet, monkeypatch):
    await tablet.asleep()
    tablet.second.press_handle()
    tablet.second.disable_takes_effect = False
    sent = []

    async def broadcast(payload):
        sent.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", tablet.bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", broadcast)
    await daemon_main.handle_ble_event({"type": "handle_event", "action": "toggle_weight"})
    assert (tablet.bridge.state, tablet.bridge.weight_enabled) == ("FAULT", True)
    (event,) = [m for m in sent if m["type"] == "safety_event"]
    assert (event["reason"], event["held_reason"]) == ("HELD_PRESS_NOT_CONFIRMED_OFF", "SLEEPING")
    assert "may still be on" in event["message"]
    assert "enable_resistance" not in _writes(tablet.log, "second")


async def test_an_engage_asked_for_before_the_sleep_does_not_go_out_after_it(tablet):
    await tablet.bridge.initialize()
    going = asyncio.ensure_future(tablet.switcher.sleep_motor())
    await asyncio.sleep(0)
    with pytest.raises(RuntimeError):
        await tablet.bridge.enable_resistance()
    await going
    with pytest.raises(MotorAsleepEngageRefused):
        await tablet.bridge.toggle_resistance(from_button=True)
    assert "enable_resistance" not in _writes(tablet.log, "first")


# ---- a WEIGHT OFF at any point of going to sleep --------------------------------------------------


async def _weight_off(tablet):
    await tablet.bridge.disable_resistance()


async def _refused_press(tablet):
    """What a handle press does while engages are held (main.handle_ble_event)."""
    with contextlib.suppress(RuntimeError):
        await tablet.bridge.toggle_resistance(from_button=True)
    await tablet.bridge.disengage_after_refused_press()


def _at(tablet, monkeypatch, window, action):
    """Run ``action`` at one point of the next sleep entry. Returns the list its task lands in."""
    asked = []
    loop = asyncio.get_running_loop()
    bridge = tablet.bridge

    def ask():
        asked.append(asyncio.ensure_future(action(tablet)))

    if window == "during the confirmation":
        def on_disable():
            tablet.first.on_disable = None
            loop.call_soon_threadsafe(ask)

        tablet.first.on_disable = on_disable
    elif window == "as the confirmation ends":
        wait = bridge._wait_for_board_resistance_off

        async def waited_then_ask(*args, **kwargs):
            await wait(*args, **kwargs)
            if not asked:
                ask()
                await asyncio.wait(asked)  # its write is newer than every sample so far

        monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", waited_then_ask)
    elif window == "between the confirmation and the close":
        confirm = bridge.disengage_and_confirm

        async def confirmed_then_ask(**kwargs):
            result = await confirm(**kwargs)
            ask()
            await asyncio.wait(asked)  # the lock is free: it runs to its end here
            return result

        monkeypatch.setattr(bridge, "disengage_and_confirm", confirmed_then_ask)
    elif window == "during the last profile write":
        def last():
            tablet.first.on_configure = None
            loop.call_soon_threadsafe(ask)
            time.sleep(0.05)

        tablet.first.on_configure = lambda: setattr(tablet.first, "on_configure", last)
    else:
        close = bridge._stop_loop_and_close_port_unlocked

        async def ask_then_close(what):
            ask()
            await asyncio.sleep(0)
            await close(what)

        monkeypatch.setattr(bridge, "_stop_loop_and_close_port_unlocked", ask_then_close)
    return asked


@pytest.mark.parametrize("action", [_weight_off, _refused_press], ids=["weight off", "press"])
@pytest.mark.parametrize(
    "window",
    [
        "during the confirmation",
        "as the confirmation ends",
        "between the confirmation and the close",
        "during the last profile write",
        "while the port closes",
    ],
)
async def test_a_weight_off_while_going_to_sleep_keeps_the_motor_awake(
    tablet, monkeypatch, window, action
):
    await tablet.bridge.initialize()
    asked = _at(tablet, monkeypatch, window, action)
    with pytest.raises(SleepRefused):
        await tablet.switcher.sleep_motor()
    await asyncio.wait_for(asked[0], 5.0)
    assert await _wait_for(lambda: _awake(tablet.bridge))
    assert tablet.bridge.supervised and tablet.bridge.engage_block_reason is None
    assert "asleep" not in tablet.sleep_statuses()
    assert tablet.named("MOTOR_LINK_LOST") == []


async def test_a_later_weight_off_the_board_never_confirms_is_a_fault(tablet, monkeypatch):
    """The confirmation waits for the newest disengage, but not for ever and never as "off"."""
    bridge = tablet.bridge
    await bridge.initialize()
    monkeypatch.setattr(mb, "LINK_DISENGAGE_CONFIRM_SEC", 0.4)
    seen = []

    async def waited(*_args, **_kwargs):
        monkeypatch.setattr(bridge, "_latest_disengage_write_confirmed", unconfirmed)

    def unconfirmed():
        seen.append((bridge.state, bridge.weight_enabled))
        return False

    monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", waited)
    assert await asyncio.wait_for(bridge.disengage_and_confirm(), 3.0) is False
    assert len(seen) > 1 and set(seen) == {("FAULT", True)}
    assert (bridge.state, bridge.weight_enabled) == ("FAULT", True)


async def test_a_weight_off_still_running_when_sleep_is_asked_for_refuses_it(tablet):
    await tablet.bridge.initialize()
    async with tablet.bridge._cmd_lock:
        off = asyncio.ensure_future(tablet.bridge.disable_resistance())
        await asyncio.sleep(0)
        going = asyncio.ensure_future(tablet.switcher.sleep_motor())
        await asyncio.sleep(0)
    with pytest.raises(SleepRefused, match="WEIGHT OFF"):
        await going
    await off
    assert _awake(tablet.bridge) and not tablet.first.closed


async def test_a_queued_mode_switch_refuses_sleep_as_a_running_one_does(tablet):
    await tablet.bridge.initialize()
    ran = []

    async def steps(off_confirmed):
        ran.append(off_confirmed)
        return {}

    await tablet.switcher._transition_lock.acquire()
    queued = asyncio.ensure_future(tablet.switcher._transition("switch", steps))
    await asyncio.sleep(0)
    tablet.switcher._transition_lock.release()  # free, with the switch not yet running
    with pytest.raises(SleepRefused, match="mode switch"):
        await tablet.switcher.sleep_motor()
    await queued
    assert ran and tablet.bridge.state != "SLEEPING"


async def test_a_wake_that_has_failed_before_its_caller_resumes_still_fails(monkeypatch):
    bridge = MotorBridge(_mock_config())
    await bridge.initialize()
    callers = []

    async def fail(**kwargs):
        bridge.state = "FAULT"  # as a real bring-up leaves it
        raise RuntimeError("no motor")  # at once: the wake is over before anyone resumes

    close = bridge._stop_loop_and_close_port_unlocked

    async def wake_then_close(what):
        callers.append(asyncio.ensure_future(bridge.wake_from_sleep("asked")))
        await asyncio.sleep(0)
        await close(what)
        monkeypatch.setattr(bridge, "initialize", fail)

    monkeypatch.setattr(bridge, "_stop_loop_and_close_port_unlocked", wake_then_close)
    with pytest.raises(SleepRefused):
        await bridge.enter_sleep()
    with pytest.raises(RuntimeError, match="no motor"):
        await callers[0]
    await _stop_loop(bridge)


async def test_a_failed_wake_says_so_before_it_turns_the_screen_on(tablet, monkeypatch):
    await tablet.asleep(screen_off=False)
    said = []

    async def turn_screen_on():
        said.append(tablet.sleep_statuses())
        tablet.screen_on()

    async def fail(**kwargs):
        tablet.node = None  # the screen went off under the wake
        raise RuntimeError("cut")

    monkeypatch.setattr(tablet.bridge, "_turn_screen_on", turn_screen_on)
    monkeypatch.setattr(tablet.bridge, "initialize", fail)
    with pytest.raises(RuntimeError, match="cut"):
        await tablet.bridge.wake_from_sleep("asked", screen_stays_on=True)
    assert said and "wake_failed" in said[0]


async def test_a_screen_on_that_brought_no_port_back_is_not_run_twice(tablet):
    tablet.screen_works = False
    await tablet.asleep()
    with pytest.raises((RuntimeError, OSError)):
        await tablet.bridge.wake_from_sleep("asked")
    assert tablet.screen_on_calls == 1


async def test_a_screen_command_that_hangs_is_killed_and_reaped(monkeypatch):
    bridge = MotorBridge(_mock_config())
    done = asyncio.Event()
    reaped = []

    class Hung:
        returncode = None

        async def wait(self):
            await done.wait()
            reaped.append(1)
            self.returncode = -9

        def kill(self):
            done.set()

    async def spawn(*args, **kwargs):
        return Hung()

    monkeypatch.setattr(mb.asyncio, "create_subprocess_exec", spawn)
    monkeypatch.setattr(mb, "SCREEN_ON_TIMEOUT_SEC", 0.05)
    await bridge._turn_screen_on()
    assert reaped == [1]


# ---- the screen going off right after "asleep" ---------------------------------------------------
# The app turns the screen off only once it has the daemon's "asleep". A WEIGHT OFF or a mode switch
# in between starts a wake, whose link the screen going off then cuts.


def _screen_off_lands(tablet, delay=0.15):
    """The app's screen-off, sent before the daemon was asked anything else, takes effect."""

    async def land():
        await asyncio.sleep(delay)
        tablet.screen_off()

    return asyncio.ensure_future(land())


async def _healthy(tablet):
    await asyncio.sleep(0.3)  # longer than a lost link takes to show
    assert _awake(tablet.bridge) and tablet.bridge.supervised
    assert tablet.node is not None  # the screen is on
    assert tablet.named("MOTOR_LINK_LOST") == []
    assert "wake_failed" not in tablet.sleep_statuses()


async def test_weight_off_before_the_screen_goes_off_ends_awake_and_healthy(tablet, monkeypatch):
    monkeypatch.setattr(mb, "SLEEP_SCREEN_OFF_GRACE_SEC", 5.0, raising=False)
    await tablet.asleep(screen_off=False)
    off = _screen_off_lands(tablet)
    await tablet.bridge.disable_resistance()
    await off
    await _healthy(tablet)
    assert tablet.screen_on_calls == 1


async def test_a_mode_switch_before_the_screen_goes_off_ends_healthy(tablet, monkeypatch):
    monkeypatch.setattr(mb, "SLEEP_SCREEN_OFF_GRACE_SEC", 5.0, raising=False)
    await tablet.asleep(screen_off=False)
    released = []

    async def release():
        released.append((tablet.bridge.state, tablet.node is not None))
        raise RuntimeError("stop here")

    monkeypatch.setattr(tablet.bridge, "release_port", release)
    off = _screen_off_lands(tablet)
    await tablet.switcher.switch_to_stock()
    await off
    assert released == [("IDLE_WEIGHT_OFF", True)]
    await _healthy(tablet)


async def test_the_maintenance_lock_before_the_screen_goes_off_ends_healthy(tablet, monkeypatch):
    monkeypatch.setattr(mb, "SLEEP_SCREEN_OFF_GRACE_SEC", 5.0, raising=False)
    await tablet.asleep(screen_off=False)
    off = _screen_off_lands(tablet)
    assert (await tablet.bridge.set_maintenance_lock(True))["maintenance_locked"] is True
    await off
    await _healthy(tablet)


async def test_a_wake_from_an_app_that_keeps_the_screen_on_does_not_wait(tablet, monkeypatch):
    monkeypatch.setattr(mb, "SLEEP_SCREEN_OFF_GRACE_SEC", 30.0)
    await tablet.asleep(screen_off=False)
    assert await asyncio.wait_for(
        tablet.bridge.wake_from_sleep("asked by an app", screen_stays_on=True), 2.0
    )
    await _healthy(tablet)
    assert tablet.screen_on_calls == 0


async def test_an_app_that_keeps_the_screen_on_ends_a_wait_already_running(tablet, monkeypatch):
    monkeypatch.setattr(mb, "SLEEP_SCREEN_OFF_GRACE_SEC", 30.0)
    await tablet.asleep(screen_off=False)
    off = asyncio.ensure_future(tablet.bridge.disable_resistance())
    await asyncio.sleep(0.1)
    assert not off.done()
    await tablet.bridge.wake_from_sleep("asked by an app", screen_stays_on=True)
    await asyncio.wait_for(off, 2.0)
    await _healthy(tablet)


async def test_a_screen_off_later_than_the_grace_still_recovers_by_itself(tablet, monkeypatch):
    monkeypatch.setattr(mb, "SLEEP_SCREEN_OFF_GRACE_SEC", 0.0, raising=False)
    tablet.boards.append(tablet.another("third"))
    await tablet.asleep(screen_off=False)
    loop = asyncio.get_running_loop()
    hit = []

    def screen_off_mid_bring_up():
        if not hit:
            hit.append(1)
            loop.call_soon_threadsafe(tablet.screen_off)
            time.sleep(0.05)

    tablet.second.on_disable = screen_off_mid_bring_up
    with contextlib.suppress(RuntimeError, OSError):
        await tablet.bridge.disable_resistance()
    assert await _wait_for(lambda: _awake(tablet.bridge) and not tablet.bridge._link_lost, 6.0)
    assert tablet.node is not None
    assert "disable_resistance" in _writes(tablet.log, "third")


# ---- Timed Weight Off ------------------------------------------------------------------------------


async def _refused_and_off_again(tablet, match="auto weight-off"):
    with pytest.raises(SleepRefused, match=match):
        await tablet.switcher.sleep_motor()
    assert not tablet.first.closed and _awake(tablet.bridge)
    assert tablet.bridge.engage_block_reason is None


@pytest.mark.parametrize(
    "answer",
    [
        _mute,
        lambda kind, reply: [ERROR_REPLY],
        lambda kind, reply: [_state_reply(1, 350)],
        lambda kind, reply: [_state_reply(0, 1000)],
        lambda kind, reply: [  # countdown events of feature 6, and another feature's state
            struct.pack("<4H", 6, 5, 0x12, 1000),
            struct.pack("<4H", 6, 6, 0x12, 1000),
            struct.pack("<4H", 6, 2, 0x12, 1000),
            struct.pack("<4H", 4, 1, 0x12, 1000),
        ],
    ],
    ids=["no_answer", "error", "wrong_delay", "reads_off", "unrelated"],
)
@pytest.mark.parametrize("late", [0.0, 0.03], ids=["prompt", "late"])
async def test_no_sleep_unless_the_auto_off_reads_on(tablet, answer, late):
    tablet.answer_late(late)
    await tablet.bridge.initialize()
    tablet.log.clear()
    # Only the arming goes wrong: the board answers again for the switch-off.
    armed = []

    def answers(kind, reply):
        armed.append(kind) if kind == "timed_on" else None
        return answer(kind, reply) if armed and "timed_off" not in armed else [reply]

    def takes(kind):
        armed.append(kind) if kind == "timed_off" else None
        return True

    tablet.first.answers, tablet.first.takes = answers, takes
    await _refused_and_off_again(tablet)
    assert _writes(tablet.log, "first")[-2:] == CLEAR_WRITES
    assert tablet.setting["enabled"] == 0
    await tablet.bridge.enable_resistance()


async def test_an_answer_from_before_the_request_does_not_count(tablet):
    await tablet.bridge.initialize()
    tablet.first.on_configure = lambda: tablet.first.deliver(_state_reply(1, 1000))
    tablet.first.answers = lambda kind, reply: [] if kind != "timed_off" else [reply]
    with pytest.raises(SleepRefused, match="auto weight-off"):
        await tablet.switcher.sleep_motor()
    assert not tablet.first.closed


@pytest.mark.parametrize("late", [0.0, 0.03], ids=["prompt", "late"])
async def test_no_engage_until_the_auto_off_reads_off_again(tablet, late):
    tablet.answer_late(late)
    await tablet.bridge.initialize()
    tablet.first.takes = lambda kind: kind == "timed_on"  # every switch-off is lost
    tablet.first.answers = _mute_from_arming()
    await _refused_and_off_again(tablet)
    assert tablet.setting["enabled"] == 1
    tablet.log.clear()
    for engage in (tablet.bridge.enable_resistance, tablet.bridge.toggle_resistance):
        with pytest.raises(RuntimeError, match="auto weight-off"):
            await engage()
    assert "enable_resistance" not in _writes(tablet.log, "first")
    await tablet.bridge.disable_resistance()
    assert "disable_resistance" in _writes(tablet.log, "first")

    tablet.first.answers, tablet.first.takes = None, lambda kind: True
    tablet.log.clear()
    await tablet.bridge.enable_resistance()
    writes = _writes(tablet.log, "first")
    assert writes[:2] == CLEAR_WRITES and writes[-1] == "enable_resistance"
    assert tablet.setting["enabled"] == 0


def _mute_from_arming():
    armed = []

    def answers(kind, reply):
        armed.append(kind) if kind == "timed_on" else None
        return [] if armed else [reply]

    return answers


@pytest.mark.parametrize("left_on", [True, False], ids=["left_on", "already_off"])
async def test_a_daemon_start_switches_the_auto_off_off_after_the_disengage(tablet, left_on):
    tablet.setting["enabled"] = int(left_on)
    await tablet.bridge.initialize()
    assert _writes(tablet.log, "first") == WAKE_WRITES
    assert tablet.setting["enabled"] == 0


async def test_no_engage_when_a_start_finds_it_on_and_cannot_switch_it_off(tablet):
    tablet.setting["enabled"] = 1
    tablet.first.takes = lambda kind: False
    await tablet.bridge.initialize()
    with pytest.raises(RuntimeError, match="auto weight-off"):
        await tablet.bridge.enable_resistance()
    assert "enable_resistance" not in _writes(tablet.log, "first")


@pytest.mark.parametrize("late", [0.0, 0.03], ids=["prompt", "late"])
async def test_a_wake_switches_the_auto_off_off_before_any_engage(tablet, late):
    tablet.answer_late(late)
    await tablet.asleep()
    assert tablet.setting["enabled"] == 1
    await tablet.bridge.wake_from_sleep("test")
    assert _writes(tablet.log, "second") == WAKE_WRITES
    assert tablet.setting["enabled"] == 0
    await tablet.bridge.enable_resistance()


async def test_a_wake_that_cannot_confirm_it_off_stays_awake_and_refuses_engages(tablet):
    await tablet.asleep()
    tablet.second.answers = _mute
    await tablet.bridge.wake_from_sleep("test")
    assert _awake(tablet.bridge)
    with pytest.raises(RuntimeError, match="auto weight-off"):
        await tablet.bridge.enable_resistance()


async def test_an_unconfirmed_disengage_leaves_the_auto_off_on(tablet):
    """While the weight may be on, the board's own drop is what takes it off."""
    await tablet.asleep()
    tablet.second.disable_takes_effect = False
    tablet.second.press_handle()
    with pytest.raises(RuntimeError):
        await tablet.bridge.wake_from_sleep("test")
    assert "timed_off" not in _writes(tablet.log, "second")
    assert tablet.setting["enabled"] == 1
    tablet.second.disable_takes_effect = True


@pytest.mark.parametrize("why", ["firmware", "profile"])
async def test_a_start_that_ends_in_a_fault_leaves_the_auto_off_alone(tablet, why):
    """Reviewed on #475: the weight counts as possibly on there, and nothing raw goes to firmware
    that isn't verified."""
    tablet.setting["enabled"] = 1
    if why == "firmware":
        tablet.first.last_announcement = None  # already running, and no record of a cold start
    else:
        tablet.first.profile_error = RuntimeError("nope")
    with pytest.raises(RuntimeError):
        await tablet.bridge.initialize()
    assert tablet.bridge.state == "FAULT" and tablet.bridge.weight_enabled
    assert not {"timed_off", "timed_read"} & set(_writes(tablet.log, "first"))
    assert tablet.setting["enabled"] == 1 and tablet.bridge._timed_off_pending


async def test_a_weight_off_as_a_wake_ends_still_sends_one(tablet):
    """Reviewed on #475: too late to go past the bring-up, so it joins the wake. The wake's own
    disengage was before it, and a handle press may have latched the board on since, unread yet."""
    await tablet.asleep()
    await tablet.bridge.wake_from_sleep("test")
    tablet.log.clear()
    ended = asyncio.Event()
    tablet.bridge._waking = True  # the bring-up is over, the wake is just about to be
    tablet.bridge._wake_task = asyncio.ensure_future(ended.wait())
    off = asyncio.ensure_future(tablet.bridge.disable_resistance())
    await asyncio.sleep(0.05)
    assert not off.done()
    tablet.bridge._waking = False
    ended.set()
    await off
    assert _writes(tablet.log, "second") == ["disable_resistance"]
    assert _awake(tablet.bridge)


async def test_a_press_that_finds_the_auto_off_on_is_refused_and_the_next_one_engages(tablet):
    """Reviewed on #475: the board latches on by itself before the daemon hears of the press, and
    the feature is never switched off on a loaded motor."""
    await tablet.bridge.initialize()
    tablet.setting["enabled"], tablet.bridge._timed_off_pending = 1, True
    tablet.log.clear()
    tablet.first.press_handle()
    with pytest.raises(RuntimeError, match="auto weight-off is still on"):
        await tablet.bridge.toggle_resistance(from_button=True)
    assert not {"timed_off", "enable_resistance"} & set(_writes(tablet.log, "first"))
    assert await tablet.bridge.disengage_after_refused_press()  # as the button handler does
    assert await _wait_for(lambda: not tablet.bridge._timed_off_pending)
    writes = _writes(tablet.log, "first")
    assert writes.index("disable_resistance") < writes.index("timed_off")
    assert tablet.setting["enabled"] == 0 and _awake(tablet.bridge)

    tablet.first.press_handle()
    assert await tablet.bridge.toggle_resistance(from_button=True) is True
    assert _writes(tablet.log, "first")[-1] == "enable_resistance"


async def test_the_auto_off_stays_on_while_a_refused_presss_latch_does(tablet):
    await tablet.bridge.initialize()
    tablet.setting["enabled"], tablet.bridge._timed_off_pending = 1, True
    tablet.first.disable_takes_effect = False
    tablet.log.clear()
    tablet.first.press_handle()
    with pytest.raises(RuntimeError, match="auto weight-off is still on"):
        await tablet.bridge.enable_resistance()
    await asyncio.sleep(0.3)
    assert "timed_off" not in _writes(tablet.log, "first")
    assert tablet.bridge._timed_off_pending
    tablet.first.disable_takes_effect = True


@pytest.mark.parametrize("answers", [True, False], ids=["it_comes", "it_never_comes"])
async def test_an_engage_waits_for_the_boards_word_before_it_switches_the_auto_off_off(
    tablet, monkeypatch, answers
):
    """The last disengage may be long ago: only a sample from after the engage was asked counts."""
    await tablet.bridge.initialize()
    tablet.setting["enabled"], tablet.bridge._timed_off_pending = 1, True
    if answers:
        monkeypatch.setattr(mb, "SLEEP_FRESH_SAMPLE_WAIT_SEC", 5.0)
    tablet.first.streaming = False
    await asyncio.sleep(0.05)
    tablet.log.clear()
    engage = asyncio.ensure_future(tablet.bridge.enable_resistance())
    await asyncio.sleep(0.2)
    assert not engage.done() and _writes(tablet.log, "first") == []
    if answers:
        tablet.first.streaming = True
        await engage
        assert tablet.setting["enabled"] == 0 and tablet.bridge.weight_enabled
    else:
        with pytest.raises(RuntimeError, match="auto weight-off"):
            await engage
        assert _writes(tablet.log, "first") == [] and tablet.setting["enabled"] == 1
        tablet.first.streaming = True


async def test_a_press_the_telemetry_does_not_show_yet_leaves_the_auto_off_on(tablet):
    await tablet.bridge.initialize()
    tablet.setting["enabled"], tablet.bridge._timed_off_pending = 1, True
    tablet.log.clear()
    with pytest.raises(RuntimeError, match="auto weight-off is still on"):
        await tablet.bridge.toggle_resistance(from_button=True)  # the latest sample reads off
    assert _writes(tablet.log, "first") == []
    assert await _wait_for(lambda: not tablet.bridge._timed_off_pending)


async def test_a_later_press_gets_its_own_time_to_clear_the_auto_off(tablet, monkeypatch):
    await tablet.bridge.initialize()
    tablet.setting["enabled"], tablet.bridge._timed_off_pending = 1, True
    tablet.first.disable_takes_effect = False
    tablet.first.press_handle()
    tasks = []
    for _ in range(2):
        with pytest.raises(RuntimeError, match="auto weight-off is still on"):
            await tablet.bridge.toggle_resistance(from_button=True)
        tasks.append(tablet.bridge._timed_off_clear_task)
    await asyncio.sleep(0)
    assert tasks[0].cancelled() and not tasks[1].done()
    tablet.first.disable_takes_effect = True
    assert await tablet.bridge.disengage_after_refused_press()
    assert await _wait_for(lambda: not tablet.bridge._timed_off_pending)


async def test_a_silent_board_is_asked_once_after_a_refused_press(tablet, monkeypatch):
    monkeypatch.setattr(mb, "TIMED_OFF_REPLY_WAIT_SEC", 0.02)
    await tablet.bridge.initialize()
    tablet.bridge._timed_off_pending = True
    tablet.first.answers = _mute
    tablet.log.clear()
    with pytest.raises(RuntimeError, match="auto weight-off is still on"):
        await tablet.bridge.toggle_resistance(from_button=True)
    await asyncio.wait_for(tablet.bridge._timed_off_clear_task, 3.0)
    assert _writes(tablet.log, "first").count("timed_off") == mb.TIMED_OFF_CLEAR_ATTEMPTS
    assert tablet.bridge._timed_off_pending


@pytest.mark.parametrize("disengages", [True, False], ids=["guard_off", "stays_on"])
async def test_a_press_during_the_read_back_leaves_the_auto_off_on(tablet, disengages):
    """Refused with the board latched on: the feature is what takes the weight off."""
    await tablet.bridge.initialize()

    def answers(kind, reply):
        if kind == "timed_on":
            tablet.first.disable_takes_effect = disengages
            tablet.first.press_handle()
        return [reply]

    tablet.first.answers = answers
    tablet.log.clear()
    with pytest.raises(SleepRefused):
        await tablet.switcher.sleep_motor()
    assert not tablet.first.closed
    assert "timed_off" not in _writes(tablet.log, "first")
    assert tablet.setting["enabled"] == 1 and tablet.bridge._timed_off_pending
    tablet.first.answers, tablet.first.disable_takes_effect = None, True


@pytest.mark.parametrize("wait", ["arming", "bring_up", "engage"])
async def test_weight_off_does_not_wait_for_the_auto_off(tablet, monkeypatch, wait):
    await tablet.bridge.initialize()
    monkeypatch.setattr(mb, "TIMED_OFF_REPLY_WAIT_SEC", 30.0)
    asked = asyncio.Event()
    loop = asyncio.get_running_loop()

    def answers(kind, reply):
        loop.call_soon_threadsafe(asked.set)
        return []

    tablet.first.answers = answers
    if wait == "arming":
        busy = tablet.switcher.sleep_motor()
    elif wait == "bring_up":
        busy = tablet.bridge.initialize()
    else:
        tablet.bridge._timed_off_pending = True
        busy = tablet.bridge.enable_resistance()
    busy = asyncio.ensure_future(busy)
    await asyncio.wait_for(asked.wait(), 3.0)
    tablet.log.clear()
    off = asyncio.ensure_future(tablet.bridge.disable_resistance())
    assert await _wait_for(lambda: "disable_resistance" in _writes(tablet.log, "first"), 2.0)
    await asyncio.wait_for(off, 3.0)
    if wait == "bring_up":  # its WEIGHT OFF went past the lock: let the board answer now
        tablet.first.answers = None
        tablet.first.deliver(_state_reply(0, 1000))
    with contextlib.suppress(RuntimeError, SleepRefused):
        await asyncio.wait_for(busy, 3.0)
    assert "enable_resistance" not in _writes(tablet.log, "first")
    assert not tablet.first.closed


OTHER_FW = "6.0.0.0"  # not known to have Timed Weight Off


@pytest.fixture
async def other_board(monkeypatch):
    """A verified board of a firmware not known to have the feature."""
    config = _config()
    config["serial"]["expected_firmware"] = OTHER_FW
    t = Tablet(monkeypatch, config)
    t.first.last_announcement = SimpleNamespace(**dict(vars(COLD), firmware_version=OTHER_FW))
    yield t
    await t.stop()


async def test_a_board_that_never_answers_works_without_deep_sleep(other_board):
    tablet = other_board
    tablet.first.answers = _mute
    await tablet.bridge.initialize()
    assert _writes(tablet.log, "first").count("timed_off") == 1  # one short wait at startup
    assert "timed_read" not in _writes(tablet.log, "first")
    assert tablet.bridge.sleep_modes == []
    with pytest.raises(SleepRefused, match="not supported"):
        await tablet.switcher.sleep_motor()
    await tablet.bridge.enable_resistance()
    await tablet.bridge.disable_resistance()
    assert _awake(tablet.bridge)


@pytest.mark.parametrize("warm", [False, True], ids=["cold_start", "warm_restart"])
async def test_silence_from_firmware_known_to_have_it_refuses_engages(
    tablet, firmware_record_path, warm
):
    """The answers lost at startup: the setting may be on."""
    if warm:  # no announcement: the firmware comes from the record of a cold start
        await tablet.bridge.initialize()
        await tablet.bridge.finish_record_writes(timeout=6.0)
        await _stop_loop(tablet.bridge)
        tablet.bridge = MotorBridge(_config(), controller=tablet.first)
        tablet.first.last_announcement = None
        tablet.first.frame_callbacks.clear()
    tablet.setting["enabled"] = 1
    tablet.first.answers, tablet.first.takes = _mute, lambda kind: False
    await tablet.bridge.initialize()
    with pytest.raises(RuntimeError, match="auto weight-off"):
        await tablet.bridge.enable_resistance()
    assert "enable_resistance" not in _writes(tablet.log, "first")


async def test_a_switch_off_cut_short_stays_pending(other_board):
    tablet = other_board
    tablet.first.answers = _mute
    await tablet.bridge.initialize()
    tablet.bridge._timed_off_pending = True
    tablet.log.clear()
    async with tablet.bridge._cmd_lock:
        assert not await tablet.bridge._switch_timed_off_off(tablet.first, lambda: True)
    assert tablet.bridge._timed_off_pending
    assert _writes(tablet.log, "first") == []  # nothing written ahead of what waits


async def test_a_start_that_skips_the_switch_off_stays_pending(tablet):
    tablet.setting["enabled"] = 1
    tablet.first.disable_takes_effect = False
    tablet.first.press_handle()
    with pytest.raises(RuntimeError):
        await tablet.bridge.initialize()
    assert "timed_off" not in _writes(tablet.log, "first")
    assert tablet.bridge._timed_off_pending
    tablet.first.disable_takes_effect = True


@pytest.mark.parametrize("late", [0.0, 0.03], ids=["prompt", "late"])
async def test_the_switch_off_is_read_back_not_taken_from_the_sets_answer(tablet, late):
    tablet.answer_late(late)
    tablet.setting["enabled"] = 1
    tablet.first.takes = lambda kind: False
    tablet.first.answers = lambda kind, reply: (
        [_state_reply(0, 1000)] if kind == "timed_off" else [reply]
    )
    await tablet.bridge.initialize()
    with pytest.raises(RuntimeError, match="auto weight-off"):
        await tablet.bridge.enable_resistance()


async def test_weight_off_while_arming_goes_out_before_any_feature_write(tablet, monkeypatch):
    await tablet.bridge.initialize()
    monkeypatch.setattr(mb, "TIMED_OFF_REPLY_WAIT_SEC", 30.0)
    asked = asyncio.Event()
    loop = asyncio.get_running_loop()

    def answers(kind, reply):
        loop.call_soon_threadsafe(asked.set)
        return []

    tablet.first.answers = answers
    going = asyncio.ensure_future(tablet.switcher.sleep_motor())
    await asyncio.wait_for(asked.wait(), 3.0)
    tablet.log.clear()
    await asyncio.wait_for(tablet.bridge.disable_resistance(), 3.0)
    with pytest.raises(SleepRefused):
        await going
    assert _writes(tablet.log, "first")[0] == "disable_resistance"


async def test_a_switch_to_stock_keeps_the_auto_off_while_the_weight_may_be_on(tablet):
    await tablet.bridge.initialize()
    tablet.setting["enabled"], tablet.bridge._timed_off_pending = 1, True
    tablet.first.press_handle()
    tablet.first.disable_takes_effect = False
    tablet.log.clear()
    await tablet.bridge.release_port()
    assert "timed_off" not in _writes(tablet.log, "first")
    assert tablet.setting["enabled"] == 1


async def test_a_press_waiting_for_the_lock_ends_the_engages_wait(tablet, monkeypatch):
    await tablet.bridge.initialize()
    monkeypatch.setattr(mb, "TIMED_OFF_REPLY_WAIT_SEC", 30.0)
    tablet.bridge._timed_off_pending = True
    asked = asyncio.Event()
    loop = asyncio.get_running_loop()

    def answers(kind, reply):
        loop.call_soon_threadsafe(asked.set)
        return []

    tablet.first.answers = answers
    engage = asyncio.ensure_future(tablet.bridge.enable_resistance())
    await asyncio.wait_for(asked.wait(), 3.0)
    tablet.first.answers = None
    press = asyncio.ensure_future(tablet.bridge.toggle_resistance())  # waits for the lock
    with pytest.raises(RuntimeError, match="WEIGHT OFF"):
        await asyncio.wait_for(engage, 3.0)
    await asyncio.wait_for(press, 3.0)


@pytest.mark.parametrize(
    "during, on", [("engage", "timed_off"), ("engage", "timed_read"), ("bring_up", "timed_off")]
)
async def test_a_press_waiting_as_the_answer_comes_goes_first(tablet, during, on):
    await tablet.bridge.initialize()
    tablet.bridge._timed_off_pending = True
    loop = asyncio.get_running_loop()
    press = loop.create_future()  # a press parked for _cmd_lock

    def answers(kind, reply):
        if kind == on and not tablet.bridge._weight_off_bypass_waiters:
            tablet.bridge._weight_off_bypass_waiters.append(press)
        return [reply]

    tablet.log.clear()
    if during == "engage":
        tablet.first.answers = answers
        with pytest.raises(RuntimeError, match="WEIGHT OFF"):
            await tablet.bridge.enable_resistance()
        assert "enable_resistance" not in _writes(tablet.log, "first")
    else:  # parked when the switch-off starts: no write ahead of it
        tablet.first.on_configure = lambda: tablet.bridge._weight_off_bypass_waiters.append(press)
        await tablet.bridge.initialize()
        assert "timed_off" not in _writes(tablet.log, "first")
        assert tablet.bridge._timed_off_pending
    tablet.bridge._weight_off_bypass_waiters.clear()


async def test_the_read_does_not_take_a_late_answer_to_the_set(tablet, monkeypatch):
    await tablet.bridge.initialize()
    monkeypatch.setattr(mb, "TIMED_OFF_OWED_SEC", 1.0, raising=False)
    tablet.setting["enabled"], tablet.bridge._timed_off_pending = 1, True
    tablet.first.takes = lambda kind: False  # the set is lost, its answer says off and is slow

    def answers(kind, reply):
        late, sent = (0.3, _state_reply(0, 1000)) if kind == "timed_off" else (0.15, reply)
        threading.Timer(late, tablet.first.deliver, (sent,)).start()
        return []

    monkeypatch.setattr(mb, "TIMED_OFF_REPLY_WAIT_SEC", 0.2)  # shorter than the set's answer
    tablet.first.answers = answers
    with pytest.raises(RuntimeError, match="auto weight-off"):
        await tablet.bridge.enable_resistance()
    assert "enable_resistance" not in _writes(tablet.log, "first")


async def test_weight_off_does_not_wait_for_an_owed_answer(tablet, monkeypatch):
    await tablet.bridge.initialize()
    monkeypatch.setattr(mb, "TIMED_OFF_OWED_SEC", 30.0)
    tablet.bridge._timed_off_pending = True
    tablet.first.answers = _mute
    tablet.log.clear()
    engage = asyncio.ensure_future(tablet.bridge.enable_resistance())  # set unanswered
    assert await _wait_for(lambda: "timed_off" in _writes(tablet.log, "first"))
    await asyncio.sleep(0.2)  # now waiting for the owed answer before the read
    assert not engage.done()
    await asyncio.wait_for(tablet.bridge.disable_resistance(), 3.0)
    with pytest.raises(RuntimeError, match="WEIGHT OFF"):
        await engage


async def test_silence_with_no_verified_firmware_stays_pending(other_board):
    tablet = other_board
    tablet.first.answers = _mute
    await tablet.bridge.initialize()
    tablet.bridge._firmware_version = None
    tablet.bridge._timed_off_pending = True
    async with tablet.bridge._cmd_lock:
        assert not await tablet.bridge._switch_timed_off_off(tablet.first, lambda: False)
    assert tablet.bridge._timed_off_pending


async def test_a_failed_write_stays_pending(other_board):
    tablet = other_board

    def broken(kind):
        raise OSError(5, "write failed")

    tablet.first.takes = broken
    await tablet.bridge.initialize()
    assert tablet.bridge._timed_off_pending
    with pytest.raises(RuntimeError, match="auto weight-off"):
        await tablet.bridge.enable_resistance()


@pytest.mark.parametrize("when", ["before", "during"])
async def test_weight_off_during_a_reconnect_does_not_wait_for_the_auto_off(
    tablet, monkeypatch, when
):
    """A reconnect's bring-up: WEIGHT OFF can't go past its lock, so it must let go."""
    await tablet.bridge.initialize()
    monkeypatch.setattr(mb, "TIMED_OFF_REPLY_WAIT_SEC", 30.0)
    loop = asyncio.get_running_loop()
    offs = []

    def ask():
        if not offs:
            offs.append(None)
            loop.call_soon_threadsafe(
                lambda: offs.append(asyncio.ensure_future(tablet.bridge.disable_resistance()))
            )
            time.sleep(0.1)  # parked on the lock before the bring-up goes on

    if when == "before":
        tablet.second.on_configure = ask
        tablet.second.answers = _mute
    else:
        tablet.second.answers = lambda kind, reply: ask() or []
    tablet.log.clear()
    tablet.first.break_link()
    assert await _wait_for(lambda: len(offs) == 2 and offs[1].done())
    await offs[1]
    writes = _writes(tablet.log, "second")
    last_off = len(writes) - 1 - writes[::-1].index("disable_resistance")
    assert writes[:last_off].count("timed_off") == (0 if when == "before" else 1)
    assert writes.count("disable_resistance") == 2
    assert tablet.bridge._timed_off_pending


@pytest.mark.parametrize("late", [0.0, 0.03], ids=["prompt", "late"])
async def test_a_reconnect_switches_the_auto_off_off(tablet, late):
    tablet.answer_late(late)
    await tablet.bridge.initialize()
    tablet.setting["enabled"] = 1
    tablet.first.break_link()
    assert await _wait_for(lambda: "timed_read" in _writes(tablet.log, "second"))
    assert await _wait_for(lambda: _awake(tablet.bridge) and not tablet.bridge._link_lost)
    assert _writes(tablet.log, "second") == WAKE_WRITES
    assert tablet.setting["enabled"] == 0


@pytest.mark.parametrize("late", [0.0, 0.03], ids=["prompt", "late"])
async def test_a_switch_to_stock_tries_again_to_switch_it_off(tablet, late):
    tablet.answer_late(late)
    await tablet.bridge.initialize()
    tablet.first.takes = lambda kind: kind == "timed_on"
    tablet.first.answers = _mute_from_arming()
    await _refused_and_off_again(tablet)
    tablet.first.takes = lambda kind: True
    await tablet.bridge.release_port()
    assert tablet.setting["enabled"] == 0


# ---- the port look and the API -------------------------------------------------------------------


def test_the_port_look_never_opens_the_port(monkeypatch):
    bridge = MotorBridge(_config(), controller=SimpleNamespace())
    monkeypatch.setattr(mb.glob, "glob", lambda pattern: ["/dev/ttyACM1"])
    seen = SimpleNamespace(st_ino=7, st_uid=1001, st_mode=0o20660)

    def stat(path, *args, **kwargs):
        if path != "/dev/ttyACM1":
            raise FileNotFoundError(path)
        return seen

    monkeypatch.setattr(mb, "os", SimpleNamespace(stat=stat))
    assert bridge._motor_port_node() == ("/dev/ttyACM1", 7, 1001, 0o20660)


def test_the_api_sleeps_refuses_and_wakes_a_mock_motor(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    with TestClient(daemon_main.app) as client:
        assert client.get("/health").json()["sleep_modes"] == ["deep"]
        assert client.get("/health").json()["supervised"] is True
        assert client.post("/api/motor/sleep").json()["state"] == "SLEEPING"
        health = client.get("/health").json()
        assert (health["state"], health["mode"]) == ("SLEEPING", "CUSTOM")
        assert (health["weight_enabled"], health["supervised"]) == (False, False)
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "enable_weight"})
            replies = (ws.receive_json() for _ in range(200))
            reply = next(r for r in replies if r["type"] == "error")
            assert (reply["code"], reply["command"]) == ("SLEEPING", "enable_weight")
        woke = client.post("/api/motor/wake").json()
        assert (woke["woke"], woke["state"]) == (True, "IDLE_WEIGHT_OFF")
        assert client.post("/api/motor/wake").json()["woke"] is False
        daemon_main.motor.maintenance_locked = True
        refused = client.post("/api/motor/sleep")
        assert refused.status_code == 409 and "update" in refused.json()["detail"]
        daemon_main.motor.maintenance_locked = False
        assert client.post("/api/motor/sleep").json()["state"] == "SLEEPING"
        assert client.post("/api/motor/disable").json()["state"] == "IDLE_WEIGHT_OFF"
