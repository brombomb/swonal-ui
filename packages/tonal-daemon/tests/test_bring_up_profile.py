"""Every hardware bring-up writes a minimum-weight profile to the motor board.

The board keeps the last resistance profile it was sent (by a daemon that crashed or was
restarted, or by the Stock app), and a handle button it handles in firmware engages with that
profile, until the uncommanded-engage guard disengages it after its grace period. The daemon
reports the configured minimum at startup, so the board must hold that minimum too.

A board that is already running when the port opens (a warm link) sends no firmware version
announcement; the firmware is then checked against the record of an earlier cold start.
"""

import asyncio
import functools
import json
import os
import subprocess
import sys
import textwrap
import threading
import time
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from fastapi.testclient import TestClient

import src.main as daemon_main
import src.motor_bridge as motor_bridge_mod
from src.ble_handles import BLEHandleManager
from src.mode_switcher import ModeSwitcher
from src.motor_bridge import DisengageNotConfirmedError, MotorBridge
from swolectl import ControllerError, SafetyError
from swolectl.messages import ResistanceMode, ResistanceProfile

MIN_LB = 5.0
STALE_LB = 150.0  # a profile some earlier owner of the board left on it
FIRMWARE = "5.2.18.0"
COLD = SimpleNamespace(  # swolectl's DeviceAnnouncement, as a cold board sends it
    firmware_version=FIRMWARE,
    part_number="500-0104",
    serial_number="12345678",
    build_date="20190412",
    revision="004",
)


def _config(allow_motor_commands: bool = True) -> dict:
    return {
        "daemon": {"mock_mode": False, "watchdog_timeout_sec": 60.0},
        "serial": {
            "port": "/dev/ttyACM0",
            "expected_board": "501-0100_rev004",
            "expected_firmware": "5.2.18.0",
        },
        "safety": {
            "allow_motor_commands": allow_motor_commands,
            "minimum_resistance_lb": MIN_LB,
            "maximum_resistance_lb": 200.0,
        },
    }


_BOARDS: list = []
_RX_OTHER_FRAME = SimpleNamespace(message_type=0x1025)  # e.g. electrical telemetry
_RX_MOTOR_FRAME = SimpleNamespace(message_type=0x1024)


@pytest.fixture
def record_path(firmware_record_path):
    """The motor firmware record a hardware bridge keeps (conftest.py: in tmp_path)."""
    return firmware_record_path


@pytest.fixture(autouse=True)
def _stop_board_readers():
    yield
    while _BOARDS:
        board = _BOARDS.pop()
        board._stop.set()
        board._thread.join(timeout=1.0)


class ProfileBoard:
    """swolectl-like controller for a board that holds a resistance profile.

    Like swolectl, a newly opened controller has no profile on record (configured_profile None),
    whatever the board itself holds (``held``). The board engages with ``held``, whether the
    enable comes from the daemon or from a handle button it handles in firmware
    (press_handle()). Its reader thread streams telemetry at about 50 Hz.

    It keeps the daemon's receive-order record (swonal_rx_order, see _RxOrder) as swolectl's
    transport and frame callback would: each new sample is one read of 600 bytes issued with
    nothing waiting, decoding a non-motor frame and then the new motor frame. The first read
    after a disengage write only sets its mark's threshold, so the second sample after the write
    is the first the daemon counts as sent after it.
    """

    def __init__(
        self,
        name: str,
        log: list,
        *,
        held_lb: float = STALE_LB,
        latch_on: bool = False,
        announcement=COLD,
    ):
        self.name = name
        self.log = log
        self.held = ResistanceProfile.for_mode(held_lb, ResistanceMode.BASIC)
        self.configured_profile = None
        # None: the board was already running (a warm link), so swolectl saw no announcement.
        self.last_announcement = announcement
        self.profile_error = None  # an exception configure_resistance raises instead of writing
        self.disable_takes_effect = True
        self.on_configure = None  # called before a profile write is applied
        self.on_send_raw = None  # called on each raw write (the arm-sensor queries)
        self.on_disable = None  # called after a disengage write is logged, before it applies
        self.streaming = True  # False: the reader stays up but no new sample arrives
        self.read_only = False  # swolectl's SafetyPolicy refuses every motor command
        self.broken = False
        self.closed = False
        self.telemetry = self._sample(latch_on)
        self._lock = threading.Lock()
        self.swonal_rx_order = motor_bridge_mod._RxOrder()
        self.swonal_rx_order.controller = self
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._stream, daemon=True)
        self._thread.start()
        _BOARDS.append(self)

    def _sample(self, latch_on: bool) -> SimpleNamespace:
        return SimpleNamespace(
            left_cable_position=10.0,
            right_cable_position=10.0,
            left_cable_speed=0.0,
            right_cable_speed=0.0,
            applied_resistance_lb=self.held.base_tenths_lb / 10.0 if latch_on else 0.0,
            rep_count=0,
            device_enabled=latch_on,
        )

    def _new_sample(self, latch_on=None) -> None:
        with self._lock:
            on = self.telemetry.device_enabled if latch_on is None else latch_on
            rx = self.swonal_rx_order
            rx.on_read_pending(rx.on_read_issue(), 0)  # a read issued with nothing waiting
            rx.on_read_return(600)
            rx.on_frame(_RX_OTHER_FRAME)
            self.telemetry = self._sample(on)
            rx.on_frame(_RX_MOTOR_FRAME)  # stored first, then placed, as swolectl does

    def _stream(self) -> None:
        while not self._stop.wait(0.02):
            if self.streaming:
                self._new_sample()

    def _write(self, what) -> None:
        self.log.append((self.name, what))
        if self.read_only and what != "send_raw":
            raise SafetyError("motor commands are disabled by SafetyPolicy")
        if self.broken:
            raise OSError(5, "write failed: [Errno 5] I/O error")

    @property
    def is_open(self) -> bool:
        return not self.closed

    def break_link(self) -> None:
        self.broken = True
        self._stop.set()
        self._thread.join(timeout=1.0)

    def bring_up(self):
        self.log.append((self.name, "bring_up"))

    def send_raw(self, message_type, payload=b"", *, destination=1):
        self._write("send_raw")
        if self.on_send_raw is not None:
            self.on_send_raw()

    def configure_resistance(self, profile):
        if self.on_configure is not None:
            self.on_configure()
        self._write(("configure_resistance", profile))
        if self.profile_error is not None:
            raise self.profile_error
        self.held = profile
        self.configured_profile = profile

    def enable_resistance(self):
        self._write("enable_resistance")
        self._new_sample(latch_on=True)

    def press_handle(self):
        """A handle button the firmware handles: the board engages with the profile it holds."""
        self._new_sample(latch_on=True)

    def disable_resistance(self):
        self._write("disable_resistance")
        if self.on_disable is not None:
            self.on_disable()
        if self.disable_takes_effect:
            self._new_sample(latch_on=False)
        else:
            self._new_sample()

    def close(self):
        self.log.append((self.name, "close"))
        self.closed = True
        self._stop.set()


def _writes(log: list, name: str) -> list:
    """The motor commands sent to one board, in order (profile writes as their base weight)."""
    out = []
    for who, what in log:
        if who != name or what in ("bring_up", "send_raw"):
            continue
        if isinstance(what, tuple):
            out.append(("configure_resistance", what[1].base_tenths_lb / 10.0))
        else:
            out.append(what)
    return out


def _is_minimum_standard(profile) -> bool:
    return profile == ResistanceProfile.for_mode(MIN_LB, ResistanceMode.BASIC)


async def _stop_loop(bridge: MotorBridge) -> None:
    task = bridge._loop_task
    if task is not None and not task.done():
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    await bridge.finish_record_writes(timeout=6.0)  # no write left behind for the next test


async def _wait_for(pred, timeout: float = 3.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return True
        await asyncio.sleep(0.02)
    return pred()


async def test_startup_writes_the_minimum_profile_after_the_disengage_and_before_idle(monkeypatch):
    """A daemon that crashed mid-set left 150 lb on the board (and the weight on). The restarted
    daemon reports 5 lb; a handle press the firmware handles must engage 5 lb, not 150."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log, latch_on=True)
    bridge = MotorBridge(_config(), controller=board)
    states_at_write: list = []
    board.on_configure = lambda: states_at_write.append(bridge.state)
    await bridge.initialize()
    try:
        assert _writes(log, "board") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        assert states_at_write == ["FAULT"]  # written before IDLE_WEIGHT_OFF was published
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert _is_minimum_standard(board.held)
        assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == (
            MIN_LB,
            "standard",
            0,
        )

        board.press_handle()
        assert board.telemetry.applied_resistance_lb == MIN_LB
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("path", ["reinit", "stock_to_custom"])
async def test_reinit_and_stock_to_custom_write_the_minimum_profile(monkeypatch, path):
    """Switch to Custom Mode: on the live link (re-init) the board holds the lifter's last
    weight; after Stock, a new link to a board that holds whatever the Stock app last sent. Either
    way the bring-up leaves the board, and the target the daemon reports, at the minimum."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    first = ProfileBoard("first", log, held_lb=MIN_LB)
    after_stock = ProfileBoard("after_stock", log, held_lb=80.0)
    bridge = MotorBridge(_config(), controller=first, controller_factory=lambda port: after_stock)
    await bridge.initialize()
    try:
        await bridge.set_target_weight(100.0)
        assert first.held.base_tenths_lb == 1000
        if path == "stock_to_custom":
            await bridge.release_port()
            assert bridge.state == "STOCK_MODE"
            board, name = after_stock, "after_stock"
        else:
            board, name = first, "first"
        mark = len(_writes(log, name))
        await bridge.initialize()
        # Every bring-up on a writable link disengages first (#240): a re-init that finds the
        # weight off too (a redundant disengage is harmless), and after Stock nobody knows.
        assert _writes(log, name)[mark:] == ["disable_resistance", ("configure_resistance", MIN_LB)]
        assert _is_minimum_standard(board.held)
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.target_weight_lb == MIN_LB and bridge.profile_mode == "standard"
    finally:
        await _stop_loop(bridge)


async def test_reconnect_writes_the_minimum_profile_after_its_disengage(monkeypatch):
    """After a link loss the board may have reset, so the profile it holds is unknown. The
    reconnect disengages first, then writes the minimum before it reports the link restored."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = ProfileBoard("old", log, held_lb=MIN_LB)
    second = ProfileBoard("new", log, held_lb=120.0)
    bridge = MotorBridge(_config(), controller=first, controller_factory=lambda port: second)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.initialize()
    try:
        await bridge.set_target_weight(60.0)
        first.break_link()
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        ), "link was not restored"
        assert _writes(log, "new") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        assert _is_minimum_standard(second.held)
        assert bridge.target_weight_lb == MIN_LB
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize(
    "failure",
    [OSError(5, "write failed: [Errno 5] I/O error"), ControllerError("short write: 10/30")],
    ids=["eio", "short_write"],
)
async def test_a_failed_profile_write_leaves_the_bring_up_in_fault_with_enables_refused(
    monkeypatch, failure
):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    board.profile_error = failure
    bridge = MotorBridge(_config(), controller=board)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    with pytest.raises(DisengageNotConfirmedError, match="minimum-weight profile") as raised:
        await bridge.initialize()
    try:
        assert type(raised.value).__name__ == "BringUpProfileNotWrittenError"
        assert raised.value.__cause__ is failure
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # stale profile on the board: counts as possibly on
        # Disengaged, the profile tried once, never an enable
        assert _writes(log, "board") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        assert "enable_resistance" not in _writes(log, "board")
        # The link stays up: telemetry flows and WEIGHT OFF works
        assert bridge._loop_task is not None and not bridge._loop_task.done()
        mark = len(events)
        assert await _wait_for(lambda: any(e.get("type") == "telemetry" for e in events[mark:]))
        await bridge.disable_resistance()

        # Switch to Custom Mode again once the board takes the write: disengage, then the profile
        board.profile_error = None
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert _is_minimum_standard(board.held)
    finally:
        await _stop_loop(bridge)


def test_startup_whose_profile_write_fails_keeps_the_daemon_up_in_fault(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    log: list = []
    board = ProfileBoard("board", log)
    board.profile_error = OSError(5, "write failed: [Errno 5] I/O error")
    made: list = []

    def make_bridge(config):
        bridge = MotorBridge(_config(), controller=board)
        made.append(bridge)
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main,
        "BLEHandleManager",
        lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True),
    )
    monkeypatch.setattr(
        daemon_main,
        "LibrespotBridge",
        lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()),
    )
    with TestClient(daemon_main.app) as client:  # startup must not raise
        health = client.get("/health").json()
        assert health["state"] == "FAULT"
        assert health["weight_enabled"] is True
        assert made[0]._loop_task is not None and not made[0]._loop_task.done()
        assert client.post("/api/motor/disable").status_code == 200


@pytest.mark.parametrize(
    "failure",
    [OSError(5, "write failed: [Errno 5] I/O error"), ControllerError("short write: 10/30")],
    ids=["eio", "short_write"],
)
async def test_reconnect_whose_profile_write_fails_on_a_live_link_keeps_it_in_fault(
    monkeypatch, failure
):
    """The board confirmed the weight off and its link still works, but it didn't take the
    minimum profile. The link is kept, in FAULT, as at startup: closing it would leave
    telemetry, the uncommanded-engage guard and WEIGHT OFF without a link until a reconnect
    succeeds. Switch to Custom Mode tries the bring-up again."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = ProfileBoard("old", log, held_lb=MIN_LB)
    refusing = ProfileBoard("refusing", log)
    refusing.profile_error = failure
    opened: list = []

    def factory(port: str):
        opened.append(port)
        return refusing

    bridge = MotorBridge(_config(), controller=first, controller_factory=factory)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        ), "link was not restored"
        await asyncio.sleep(0.3)  # several reconnect intervals: no reopening
        assert len(opened) == 1
        assert bridge._controller is refusing and refusing.closed is False
        assert bridge._link_lost is False
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert _writes(log, "refusing") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        mark = len(events)
        assert await _wait_for(lambda: any(e.get("type") == "telemetry" for e in events[mark:]))
        await bridge.disable_resistance()
        assert _writes(log, "refusing")[-1] == "disable_resistance"  # WEIGHT OFF went out
        assert "enable_resistance" not in _writes(log, "refusing")

        refusing.profile_error = None  # Switch to Custom Mode once the board takes the write
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert _is_minimum_standard(refusing.held)
    finally:
        await _stop_loop(bridge)


async def test_reconnect_whose_profile_write_fails_on_a_dead_link_closes_it_and_retries(
    monkeypatch,
):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = ProfileBoard("old", log, held_lb=MIN_LB)
    refusing = ProfileBoard("refusing", log)
    refusing.on_configure = refusing.break_link  # the link dies as the profile goes out
    good = ProfileBoard("good", log)
    made: list = []

    def factory(port: str):
        ctrl = refusing if not made else good
        made.append(ctrl)
        return ctrl

    bridge = MotorBridge(_config(), controller=first, controller_factory=factory)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        ), "link was not restored"
        assert refusing.closed is True  # the reconnect that couldn't write the profile gave up
        assert _writes(log, "refusing") == [
            "disable_resistance",
            ("configure_resistance", MIN_LB),
            "close",
        ]
        assert refusing.telemetry.device_enabled is False
        assert _writes(log, "good") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        assert bridge._controller is good
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_no_profile_is_written_when_the_disengage_is_not_confirmed(monkeypatch):
    """The weight may be on: a load change must never reach an engaged motor."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.3)
    log: list = []
    board = ProfileBoard("board", log, latch_on=True)
    board.disable_takes_effect = False
    bridge = MotorBridge(_config(), controller=board)
    with pytest.raises(DisengageNotConfirmedError, match="resistance off"):
        await bridge.initialize()
    try:
        assert _writes(log, "board") == ["disable_resistance"]
        assert board.held.base_tenths_lb == STALE_LB * 10
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_a_latch_on_before_the_profile_write_is_turned_off_again_first(monkeypatch):
    """The board confirmed off, then a handle press the firmware handles latched it on again
    (during the arm-sensor queries) before the profile write: the bring-up disengages again and
    waits for the board to confirm it, then writes the profile."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log, latch_on=True)
    pressed: list = []

    def press_once():
        if not pressed:
            pressed.append(True)
            board.press_handle()

    board.on_send_raw = press_once
    states_at_write: list = []
    board.on_configure = lambda: states_at_write.append(board.telemetry.device_enabled)
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        assert pressed
        assert _writes(log, "board") == [
            "disable_resistance",
            "disable_resistance",
            ("configure_resistance", MIN_LB),
        ]
        assert states_at_write == [False]  # never written while the latch read on
        assert _is_minimum_standard(board.held)
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_a_weight_off_failing_before_the_profile_write_is_confirmed_off_again_first(
    monkeypatch,
):
    """A WEIGHT OFF sent past the bring-up's lock during its arm-sensor queries fails, while the
    latch still reads off: the latch alone doesn't let the minimum profile through. The bring-up
    sends its disengage again and waits for the board to confirm it before the write, and the
    failed WEIGHT OFF still leaves it in FAULT."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    loop = asyncio.get_running_loop()
    weight_off: list = []

    def fail_once():
        board.on_disable = None
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def weight_off_fails_once():
        if weight_off:
            return
        board.on_disable = fail_once
        fut = asyncio.run_coroutine_threadsafe(bridge.disable_resistance(), loop)
        try:
            fut.result(timeout=5.0)
            weight_off.append(None)
        except Exception as exc:  # the WEIGHT OFF's own failure
            weight_off.append(exc)

    board.on_send_raw = weight_off_fails_once
    record_at_write: list = []
    board.on_configure = lambda: record_at_write.append(
        (board.telemetry.device_enabled, bridge._latest_disengage_write_confirmed())
    )
    try:
        with pytest.raises(DisengageNotConfirmedError, match="I/O error"):
            await bridge.initialize()
        assert len(weight_off) == 1 and isinstance(weight_off[0], OSError)
        assert _writes(log, "board") == [
            "disable_resistance",  # the bring-up's own, confirmed
            "disable_resistance",  # the WEIGHT OFF, failed
            "disable_resistance",  # sent again before the profile, confirmed
            ("configure_resistance", MIN_LB),
        ]
        assert record_at_write == [(False, True)]  # written only once confirmed off again
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        board.on_send_raw = None
        await _stop_loop(bridge)


async def test_a_press_during_the_profile_write_is_turned_off_before_the_bring_up_ends(
    monkeypatch,
):
    """A handle press the firmware handles lands while the minimum profile is written, after
    the latch check before the write: the bring-up sees it once the write has returned and
    disengages it, confirmed, before it releases the lock, instead of leaving it to a queued
    WEIGHT OFF or the uncommanded-engage guard."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    board.on_configure = board.press_handle  # the press lands as the write goes out
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        assert _writes(log, "board") == [
            "disable_resistance",
            ("configure_resistance", MIN_LB),
            "disable_resistance",
        ]
        assert board.telemetry.device_enabled is False  # off before initialize() returned
        assert _is_minimum_standard(board.held)
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_a_press_during_the_profile_write_that_stays_on_faults_the_bring_up(monkeypatch):
    """As above, but the board ignores the disengage: the bring-up raises
    DisengageNotConfirmedError and stays in FAULT with the weight counted as possibly on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)

    def press_and_stick():
        # The bring-up's own disengage has confirmed by now, with the full window. Only the
        # re-sent one, which can't confirm, gets a short window, so the test fails it quickly.
        monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.3)
        board.disable_takes_effect = False  # from now on the board ignores the disengage
        board.press_handle()

    board.on_configure = press_and_stick
    bridge = MotorBridge(_config(), controller=board)
    with pytest.raises(DisengageNotConfirmedError, match="after the minimum-weight profile"):
        await bridge.initialize()
    try:
        assert _writes(log, "board") == [
            "disable_resistance",
            ("configure_resistance", MIN_LB),
            "disable_resistance",
        ]
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
    finally:
        await _stop_loop(bridge)


async def _idle_re_init_with_a_press_during_the_profile_write(board, bridge, stick=False):
    """Start an idle re-init (weight recorded off, latch reading off: its own disengage refuses
    no queued enable) whose profile write a handle press lands on. Returns the re-init task once
    the write has gone out, with the worker thread held until release() is called."""
    written = threading.Event()
    go_on = threading.Event()

    def press_during_the_write():
        if stick:
            board.disable_takes_effect = False
        board.press_handle()
        written.set()
        go_on.wait(5.0)

    board.on_configure = press_during_the_write
    re_init = asyncio.ensure_future(bridge.initialize())
    deadline = time.monotonic() + 5.0
    while not written.is_set():
        assert time.monotonic() < deadline, "the re-init never wrote its profile"
        await asyncio.sleep(0.005)
    return re_init, go_on.set


async def test_an_enable_queued_before_a_re_sent_disengage_is_refused(monkeypatch):
    """An idle re-init's own disengage doesn't refuse queued enables (the weight was known off). A
    press during its profile write makes it disengage after all: an enable that was already
    waiting for the lock must then be refused, not engage the board once the re-init ends, and
    so must one asked for while the board's confirmation of that disengage is awaited."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 5.0)  # not the guard's
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        mark = len(_writes(log, "board"))
        re_init, release = await _idle_re_init_with_a_press_during_the_profile_write(
            board, bridge
        )
        enable = asyncio.ensure_future(bridge.enable_resistance())
        await asyncio.sleep(0.05)  # the enable has read the epoch and waits for the lock
        assert not enable.done()
        release()
        deadline = time.monotonic() + 5.0
        # The re-init's own disengage (#240: on a writable link even when idle), the profile,
        # then the re-sent disengage.
        sent = ["disable_resistance", ("configure_resistance", MIN_LB), "disable_resistance"]
        while _writes(log, "board")[mark:] != sent:
            assert time.monotonic() < deadline, "the re-sent disengage never went out"
            await asyncio.sleep(0.005)
        assert not re_init.done()  # the board's confirmation is still awaited
        during = asyncio.ensure_future(bridge.enable_resistance())
        await asyncio.sleep(0)
        await re_init
        with pytest.raises(RuntimeError, match="turned off"):
            await enable
        with pytest.raises(RuntimeError, match="turned off"):
            await during
        assert _writes(log, "board")[mark:] == sent
        assert board.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        await bridge.enable_resistance()  # one asked for after the disengage still engages
        assert bridge.weight_enabled is True
    finally:
        board.on_configure = None
        await _stop_loop(bridge)


async def test_a_cancelled_re_sent_disengage_keeps_the_weight_possibly_on(monkeypatch):
    """As above, but the board ignores the re-sent disengage and the re-init is cancelled (e.g.
    daemon shutdown) while it waits for the confirmation: the latch read on and nothing has
    confirmed it off, so FAULT with the weight counted as possibly on, although the re-init
    started with the weight recorded off."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 5.0)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 10.0)  # not the guard's
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        mark = len(_writes(log, "board"))
        re_init, release = await _idle_re_init_with_a_press_during_the_profile_write(
            board, bridge, stick=True
        )
        release()
        deadline = time.monotonic() + 5.0
        sent = ["disable_resistance", ("configure_resistance", MIN_LB), "disable_resistance"]
        while _writes(log, "board")[mark:] != sent:
            assert time.monotonic() < deadline, "the re-sent disengage never went out"
            await asyncio.sleep(0.005)
        await asyncio.sleep(0.05)  # now waiting for the board to confirm it
        assert not re_init.done()
        re_init.cancel()
        with pytest.raises(asyncio.CancelledError):
            await re_init
        assert board.telemetry.device_enabled is True
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
    finally:
        board.on_configure = None
        await _stop_loop(bridge)


async def test_a_weight_off_returning_during_a_cancelled_re_init_keeps_it_possibly_on(monkeypatch):
    """As above, and a WEIGHT OFF sent past the re-init's lock is still in flight when the
    re-init is cancelled: it returns during the re-init's cleanup (which waits for it) and clears
    weight_enabled. The board takes it (the newest sample reads the latch off), but no sample
    sent after that write arrives (the reader stops): a returned write is no confirmation, so the
    re-init still ends in FAULT with the weight counted as possibly on (#240's
    _disengage_unconfirmed_since(), checked after the cleanup), not on the latch reading alone."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 5.0)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 10.0)  # not the guard's
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    off = None
    held = threading.Event()
    go_on = threading.Event()
    try:
        re_init, release = await _idle_re_init_with_a_press_during_the_profile_write(
            board, bridge, stick=True
        )
        release()
        deadline = time.monotonic() + 5.0
        sent = [("configure_resistance", MIN_LB), "disable_resistance"]
        while _writes(log, "board")[-2:] != sent:
            assert time.monotonic() < deadline, "the re-sent disengage never went out"
            await asyncio.sleep(0.005)

        def hold_the_weight_off():
            board.disable_takes_effect = True  # this one takes: its own sample reads off
            board.streaming = False  # ... and no sample comes after it (the link stays up)
            held.set()
            go_on.wait(5.0)

        board.on_disable = hold_the_weight_off
        off = asyncio.ensure_future(bridge.disable_resistance())  # past the re-init's lock
        while not held.is_set():
            assert time.monotonic() < deadline, "the WEIGHT OFF never went out"
            await asyncio.sleep(0.005)
        assert not re_init.done()
        re_init.cancel()
        asyncio.get_running_loop().call_later(0.1, go_on.set)  # returns during the cleanup
        with pytest.raises(asyncio.CancelledError):
            await re_init
        assert go_on.is_set()  # the cleanup waited for the WEIGHT OFF
        assert board.telemetry.device_enabled is False  # the latch reads off ...
        assert not bridge._latest_disengage_write_confirmed()  # ... in no sample after the write
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
    finally:
        go_on.set()
        board.on_disable = None
        board.on_configure = None
        if off is not None:
            await asyncio.gather(off, return_exceptions=True)
        await _stop_loop(bridge)


@pytest.mark.parametrize("profile", ["full", "weight_only"])
async def test_the_bring_up_profile_ends_a_pending_experimental_revert_only_in_full(
    monkeypatch, profile
):
    """The bring-up's minimum standard profile, written in full, ends a revert to standard still
    owed (the board now holds standard), as any supported profile written in full does. A
    controller that takes only a weight (no swolectl messages) keeps the board's profile, so the
    revert stays owed for the next enable."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        bridge._pending_experimental_revert = True  # e.g. experimental modes turned off
        if profile == "weight_only":
            monkeypatch.setitem(sys.modules, "swolectl.messages", None)  # its import fails
        mark = len(log)
        await bridge.initialize()  # a re-init
        sent = [what for who, what in log[mark:] if isinstance(what, tuple)]
        assert len(sent) == 1
        if profile == "full":
            assert _is_minimum_standard(sent[0][1])
            assert bridge._pending_experimental_revert is False
        else:
            assert sent[0][1] == MIN_LB  # the weight alone
            assert bridge._pending_experimental_revert is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


async def test_no_profile_is_written_while_the_latch_stays_on(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log, latch_on=True)

    def press_and_stick():
        if not board.telemetry.device_enabled:
            # As above: the full window for the bring-up's own disengage, which has confirmed by
            # now, and a short one for the re-sent disengage, which can't confirm.
            monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.3)
            board.disable_takes_effect = False  # from now on the board ignores the disengage
            board.press_handle()

    board.on_send_raw = press_and_stick
    bridge = MotorBridge(_config(), controller=board)
    with pytest.raises(DisengageNotConfirmedError, match="latched on again") as raised:
        await bridge.initialize()
    try:
        # Not "profile not written": the weight may be on
        assert type(raised.value) is DisengageNotConfirmedError
        assert _writes(log, "board") == ["disable_resistance", "disable_resistance"]
        assert board.held.base_tenths_lb == STALE_LB * 10
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
    finally:
        await _stop_loop(bridge)


async def test_read_only_bring_up_writes_no_profile(monkeypatch, caplog):
    """A read-only link can't write one (swolectl refuses every motor command); its bring-up is
    unchanged."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    board.read_only = True
    bridge = MotorBridge(_config(allow_motor_commands=False), controller=board)
    with caplog.at_level("WARNING", logger="tonal-daemon.motor"):
        await bridge.initialize()
    try:
        assert _writes(log, "board") == ["disable_resistance"]  # tried, refused by swolectl
        assert board.held.base_tenths_lb == STALE_LB * 10
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert "no minimum-weight profile written" in caplog.text
    finally:
        await _stop_loop(bridge)


# --- Firmware on a warm link: checked against the record of an earlier cold start ------------


def _write_record(path, **fields) -> None:
    path.write_text(json.dumps(fields), encoding="utf-8")


async def _record_writes_done(bridge: MotorBridge) -> None:
    """Wait for the record writes the bridge started (they run in the background)."""
    if bridge._record_io is not None:
        await asyncio.wait([bridge._record_io])


async def _lose_record(bridge: MotorBridge, path) -> None:
    """No usable record for the next warm link, as for a daemon restarted without one: the file
    is gone and the process keeps no copy of it."""
    await _record_writes_done(bridge)
    if path.exists():
        path.unlink()
    bridge._record_known = False
    bridge._record_read = None


def _warm_bridge(log: list) -> MotorBridge:
    """A bridge whose board ("warm") was already running: no version announcement on its link."""
    return MotorBridge(_config(), controller=ProfileBoard("warm", log, announcement=None))


def _assert_refused(bridge: MotorBridge, raised, log: list, *why: str) -> None:
    assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
    message = str(raised.value)
    assert "power-cycle the Tonal to verify motor firmware" in message
    for part in why:
        assert part in message
    assert bridge.state == "FAULT" and bridge.weight_enabled is True
    # Disengaged, then the minimum written over whatever the board held; never an enable
    assert _writes(log, "warm") == ["disable_resistance", ("configure_resistance", MIN_LB)]
    assert _is_minimum_standard(bridge._controller.held)
    status = bridge.firmware_status()
    assert status["firmware_verified_by"] == "none"
    assert status["firmware_version"] is None
    assert status["firmware_problem"] == message


async def test_a_warm_link_without_a_firmware_record_is_refused(monkeypatch, record_path):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    assert await _wait_for(lambda: not record_path.exists())
    log: list = []
    bridge = _warm_bridge(log)
    with pytest.raises(DisengageNotConfirmedError) as raised:
        await bridge.initialize()
    try:
        _assert_refused(bridge, raised, log, "no record of an earlier cold start")
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        assert "enable_resistance" not in _writes(log, "warm")
        # Still up: telemetry, the guard and WEIGHT OFF keep working
        assert bridge._loop_task is not None and not bridge._loop_task.done()
        await bridge.disable_resistance()
        # Switch to Custom Mode on the same (still warm) link checks again, and still refuses
        with pytest.raises(DisengageNotConfirmedError, match="power-cycle"):
            await bridge.initialize()
        assert bridge.state == "FAULT"
        assert await _wait_for(lambda: not record_path.exists())
    finally:
        await _stop_loop(bridge)


async def test_a_warm_link_with_a_matching_record_is_accepted(monkeypatch, record_path):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    log: list = []
    bridge = _warm_bridge(log)
    await bridge.initialize()
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert bridge.firmware_status() == {
            "firmware_verified_by": "last_cold_start",
            "firmware_version": FIRMWARE,
            "firmware_problem": None,
        }
        assert _writes(log, "warm") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        assert json.loads(record_path.read_text(encoding="utf-8"))["verified_at"] == 1.0
    finally:
        await _stop_loop(bridge)


async def test_a_warm_link_with_a_record_of_other_firmware_is_refused(monkeypatch, record_path):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version="5.3.0.0", verified_at=1.0)
    log: list = []
    bridge = _warm_bridge(log)
    with pytest.raises(DisengageNotConfirmedError) as raised:
        await bridge.initialize()
    try:
        _assert_refused(bridge, raised, log, "names 5.3.0.0, expected 5.2.18.0")
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize(
    "content, why",
    [
        (b"{not json", "can't be read"),
        (b"\xff\xfe\x00", "can't be read"),
        (b"[]", "is malformed"),
        (b"{}", "is malformed"),
        (b'{"firmware_version": 5218}', "is malformed"),
        (b'{"firmware_version": ""}', "is malformed"),
        (b'{"firmware_version": "5.2.1', "can't be read"),
        (b'{"invalid": "distrusted: the board announced other firmware"}', "was invalidated"),
    ],
    ids=[
        "not_json",
        "not_text",
        "not_an_object",
        "no_version",
        "version_not_text",
        "empty_version",
        "partial",
        "invalidated",
    ],
)
async def test_a_warm_link_with_an_unusable_record_is_refused(
    monkeypatch, record_path, content, why
):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    record_path.write_bytes(content)
    log: list = []
    bridge = _warm_bridge(log)
    with pytest.raises(DisengageNotConfirmedError) as raised:
        await bridge.initialize()
    try:
        _assert_refused(bridge, raised, log, why)
        assert record_path.read_bytes() == content  # left for the next cold start to replace
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("announced", ["mismatched", "no_version"])
async def test_a_record_is_written_only_from_a_matching_cold_announcement(
    monkeypatch, record_path, announced
):
    """A cold announcement that names other firmware is refused and deletes the record (see
    test_a_restart_after_an_announced_mismatch_is_not_accepted_from_an_old_record). So does one
    with no readable version (too short to decode): the board just started cold, so the record
    describes an earlier start. Neither writes a record; the next announcement that matches
    does."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    log: list = []
    if announced == "mismatched":
        bad = SimpleNamespace(firmware_version="9.9.9.9", serial_number="87654321")
    else:
        bad = SimpleNamespace(firmware_version=None, serial_number="87654321")
    board = ProfileBoard("bad", log, announcement=bad)
    bridge = MotorBridge(_config(), controller=board)
    if announced == "mismatched":
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        assert "announced firmware 9.9.9.9" in bridge.firmware_status()["firmware_problem"]
        assert not any(isinstance(what, tuple) for who, what in log if who == "bad")
        assert await _wait_for(lambda: not record_path.exists())
    else:
        with pytest.raises(DisengageNotConfirmedError, match="no readable firmware version") as raised:
            await bridge.initialize()
        assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
        assert bridge.state == "FAULT"
        assert "power-cycle" in bridge.firmware_status()["firmware_problem"]
        assert await _wait_for(lambda: not record_path.exists())
        # The same, now warm, board after a port reopen: not accepted from any record
        bridge._controller.last_announcement = None
        with pytest.raises(DisengageNotConfirmedError, match="isn't trusted.*power-cycle"):
            await bridge.initialize()
    assert bridge.firmware_status()["firmware_verified_by"] == "none"
    await _stop_loop(bridge)

    if record_path.exists():
        record_path.unlink()
    good = ProfileBoard("good", log)  # a cold board announcing the expected firmware
    bridge = MotorBridge(_config(), controller=good)
    await bridge.initialize()
    try:
        await _record_writes_done(bridge)
        record = json.loads(record_path.read_text(encoding="utf-8"))
        assert record["firmware_version"] == FIRMWARE
        assert record["part_number"] == "500-0104"
        assert record["serial_number"] == "12345678"
        assert record["build_date"] == "20190412"
        assert record["revision"] == "004"
        assert isinstance(record["verified_at"], float)
        assert bridge.firmware_status()["firmware_verified_by"] == "announcement"
        assert not list(record_path.parent.glob("*.tmp"))
    finally:
        await _stop_loop(bridge)


async def test_a_failed_record_write_keeps_the_old_record(monkeypatch, record_path, caplog):
    """Written through a temporary file and os.replace(): a failure leaves the old record whole.
    The cold link itself is verified, so the bring-up goes on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    before = record_path.read_bytes()

    def replace_fails(src, dst):
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(os, "replace", replace_fails)
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    with caplog.at_level("WARNING", logger="tonal-daemon.motor"):
        await bridge.initialize()
        await _record_writes_done(bridge)
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.firmware_status()["firmware_verified_by"] == "announcement"
        assert record_path.read_bytes() == before
        assert not list(record_path.parent.glob("*.tmp"))
        assert "Could not save the motor firmware record" in caplog.text
    finally:
        await _stop_loop(bridge)


async def test_the_record_survives_a_hand_off_to_stock(monkeypatch, record_path):
    """Cold start (record written), Switch to Stock, then back to Custom on a board the Stock
    service kept running (warm): accepted from the record, no power cycle needed."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    cold = ProfileBoard("cold", log)
    warm = ProfileBoard("warm", log, announcement=None, held_lb=80.0)
    bridge = MotorBridge(_config(), controller=cold, controller_factory=lambda port: warm)
    await bridge.initialize()
    try:
        assert bridge.firmware_status()["firmware_verified_by"] == "announcement"
        await bridge.release_port()
        assert bridge.state == "STOCK_MODE"
        assert bridge.firmware_status()["firmware_verified_by"] == "none"
        await _record_writes_done(bridge)
        assert record_path.exists()
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.firmware_status()["firmware_verified_by"] == "last_cold_start"
        assert _is_minimum_standard(warm.held)
    finally:
        await _stop_loop(bridge)


async def test_a_restart_after_an_announced_mismatch_is_not_accepted_from_an_old_record(
    monkeypatch, record_path
):
    """A cold board announcing other firmware is refused, and the daemon may exit on it: the
    supervisor (or the lifter) then restarts it on the same, now warm, board. The record of an
    earlier cold start must not vouch for that link."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    log: list = []
    reflashed = ProfileBoard("reflashed", log, announcement=SimpleNamespace(firmware_version="5.3.0.0"))
    bridge = MotorBridge(_config(), controller=reflashed)
    with pytest.raises(RuntimeError, match="Firmware mismatch"):
        await bridge.initialize()
    await _stop_loop(bridge)
    assert await _wait_for(lambda: not record_path.exists())

    restarted = _warm_bridge(log)
    with pytest.raises(DisengageNotConfirmedError) as raised:
        await restarted.initialize()
    try:
        _assert_refused(restarted, raised, log, "no record of an earlier cold start")
    finally:
        await _stop_loop(restarted)


async def test_a_board_info_mismatch_deletes_the_record(monkeypatch, record_path):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    log: list = []
    board = ProfileBoard("board", log)
    board.get_board_info = lambda: SimpleNamespace(board="501-0100_rev004", firmware="5.3.0.0")
    bridge = MotorBridge(_config(), controller=board)
    with pytest.raises(RuntimeError, match="Firmware mismatch"):
        await bridge.initialize()
    try:
        assert await _wait_for(lambda: not record_path.exists())
        status = bridge.firmware_status()
        assert status["firmware_verified_by"] == "none"
        assert "5.3.0.0" in status["firmware_problem"]
    finally:
        await _stop_loop(bridge)


async def test_a_warm_reconnect_without_a_record_keeps_the_link_in_fault(monkeypatch, record_path):
    """A link loss without a board reset: the new link is warm. With no usable record it is
    refused but kept, as at startup (telemetry, the guard and WEIGHT OFF keep working, and
    /health says why), instead of being closed and reopened every reconnect interval: only a
    power cycle changes the answer."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = ProfileBoard("old", log, held_lb=MIN_LB)
    warm = ProfileBoard("warm", log, announcement=None)
    opened: list = []

    def factory(port: str):
        opened.append(port)
        return warm

    bridge = MotorBridge(_config(), controller=first, controller_factory=factory)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.initialize()
    try:
        await _lose_record(bridge, record_path)  # e.g. a restart after its save failed
        first.break_link()
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        ), "link was not restored"
        await asyncio.sleep(0.3)  # several reconnect intervals: no reopening
        assert len(opened) == 1
        assert bridge._controller is warm and warm.closed is False
        assert bridge._link_lost is False
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        status = bridge.firmware_status()
        assert status["firmware_verified_by"] == "none"
        assert "no record of an earlier cold start" in status["firmware_problem"]
        assert "power-cycle the Tonal to verify motor firmware" in status["firmware_problem"]
        assert _writes(log, "warm") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        mark = len(events)
        assert await _wait_for(lambda: any(e.get("type") == "telemetry" for e in events[mark:]))
        await bridge.disable_resistance()
        assert "enable_resistance" not in _writes(log, "warm")
    finally:
        await _stop_loop(bridge)


async def test_a_link_whose_firmware_is_not_verified_takes_no_load(monkeypatch, record_path):
    """The bring-up wrote the minimum to an unverified board; no load may replace it there (a
    handle button the firmware handles would engage it). Refused as a plain error: no code, so
    no client owes it or re-sends it. WEIGHT OFF and the bring-up's own write still work."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    bridge = _warm_bridge(log)
    with pytest.raises(DisengageNotConfirmedError):
        await bridge.initialize()
    try:
        for kwargs in (
            {"weight_lb": 150.0},
            {"weight_lb": MIN_LB, "profile": "eccentric", "modifier_pct": 20},
            {"weight_lb": 150.0, "require_disengaged": True},
        ):
            with pytest.raises(ValueError) as refused:
                await bridge.set_target_weight(**kwargs)
            assert not isinstance(refused.value, motor_bridge_mod.MotorLoadRefused)
            message = str(refused.value)
            assert message.startswith("Cannot change resistance:")
            assert "no record of an earlier cold start" in message
            assert motor_bridge_mod.FIRMWARE_POWER_CYCLE_HINT in message
        assert _writes(log, "warm") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        assert _is_minimum_standard(bridge._controller.held)
        assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == (
            MIN_LB,
            "standard",
            0,
        )
        await bridge.disable_resistance()  # WEIGHT OFF still goes out
        assert _writes(log, "warm")[-1] == "disable_resistance"
        # Switch to Custom Mode on the same link: its own minimum write still goes out
        with pytest.raises(DisengageNotConfirmedError):
            await bridge.initialize()
        assert _writes(log, "warm")[-1] == ("configure_resistance", MIN_LB)
    finally:
        await _stop_loop(bridge)


async def test_a_bring_up_that_fails_before_its_firmware_check_leaves_loads_refused(
    monkeypatch, record_path
):
    """Switch to Custom Mode on an unverified link whose swolectl handshake then fails: the
    link stays up, and its firmware is no more verified than before, so loads stay refused."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    bridge = _warm_bridge(log)
    with pytest.raises(DisengageNotConfirmedError):
        await bridge.initialize()
    board = bridge._controller

    def handshake_times_out():
        raise TimeoutError("no bring-up reply from the motor board")

    board.bring_up = handshake_times_out
    try:
        with pytest.raises(TimeoutError):
            await bridge.initialize()
        assert bridge._controller is board and bridge._link_lost is False
        assert bridge.state == "FAULT"
        status = bridge.firmware_status()
        assert status["firmware_verified_by"] == "none"
        assert status["firmware_problem"] == motor_bridge_mod.FIRMWARE_NOT_CHECKED_PROBLEM
        with pytest.raises(ValueError, match="power-cycle the Tonal to verify motor firmware"):
            await bridge.set_target_weight(150.0)
        assert _is_minimum_standard(board.held)
        assert not any(
            what == ("configure_resistance", 150.0) for what in _writes(log, "warm")
        )
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("start", ["cold", "warm_with_record"])
async def test_a_link_whose_firmware_is_verified_takes_loads(monkeypatch, record_path, start):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    if start == "cold":
        board = ProfileBoard("board", log)
    else:
        _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
        board = ProfileBoard("board", log, announcement=None)
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        await bridge.set_target_weight(100.0)
        assert board.held == ResistanceProfile.for_mode(100.0, ResistanceMode.BASIC)
        assert bridge.target_weight_lb == 100.0
    finally:
        await _stop_loop(bridge)


async def test_other_faults_still_take_loads(monkeypatch, record_path):
    """Only an unverified firmware refuses loads: a FAULT from a failed profile write on a
    verified board keeps today's behaviour."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    board.profile_error = OSError(5, "write failed: [Errno 5] I/O error")
    bridge = MotorBridge(_config(), controller=board)
    with pytest.raises(DisengageNotConfirmedError, match="minimum-weight profile"):
        await bridge.initialize()
    try:
        assert bridge.state == "FAULT"
        assert bridge.firmware_status()["firmware_problem"] is None
        board.profile_error = None
        await bridge.set_target_weight(20.0)
        assert board.held == ResistanceProfile.for_mode(20.0, ResistanceMode.BASIC)
    finally:
        await _stop_loop(bridge)


async def test_a_record_that_could_not_be_deleted_after_a_mismatch_is_not_trusted(
    monkeypatch, record_path, caplog
):
    """The board announced other firmware, but its record couldn't be deleted: this daemon
    accepts no warm link from that record until a matching cold announcement."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)

    def remove_fails(path):
        raise OSError(30, "Read-only file system")

    monkeypatch.setattr(motor_bridge_mod, "_remove_file_if_present", remove_fails)
    log: list = []
    board = ProfileBoard("board", log, announcement=SimpleNamespace(firmware_version="5.3.0.0"))
    bridge = MotorBridge(_config(), controller=board, controller_factory=lambda port: board)
    with caplog.at_level("CRITICAL", logger="tonal-daemon.motor"):
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
    try:
        assert record_path.exists()
        assert await _wait_for(lambda: "Could not delete the motor firmware record" in caplog.text)
        board.last_announcement = None  # the same board, now warm
        with pytest.raises(DisengageNotConfirmedError) as raised:
            await bridge.initialize()
        assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
        assert "isn't trusted" in str(raised.value)
        assert bridge.firmware_status()["firmware_verified_by"] == "none"

        board.last_announcement = COLD  # a power cycle: the expected firmware again
        await bridge.initialize()
        assert bridge.firmware_status()["firmware_verified_by"] == "announcement"
        board.last_announcement = None
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.firmware_status()["firmware_verified_by"] == "last_cold_start"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("announced", ["5.3.0.0", None, FIRMWARE])
async def test_an_announcement_captured_before_a_failed_handshake(
    monkeypatch, record_path, announced
):
    """swolectl keeps the announcement as it arrives, before the rest of its handshake. One
    naming other firmware, or none readable, deletes the record even if the handshake then
    times out: the next link to the same board may be warm. A matching one neither saves nor
    deletes it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    before = record_path.read_bytes()
    log: list = []
    board = ProfileBoard("board", log, announcement=SimpleNamespace(firmware_version=announced))

    def handshake_times_out():
        raise TimeoutError("no bring-up reply from the motor board")

    board.bring_up = handshake_times_out
    bridge = MotorBridge(_config(), controller=board)
    with pytest.raises(TimeoutError):
        await bridge.initialize()
    try:
        problem = bridge.firmware_status()["firmware_problem"]
        if announced == FIRMWARE:
            assert record_path.read_bytes() == before
            assert problem == motor_bridge_mod.FIRMWARE_NOT_CHECKED_PROBLEM
        else:
            assert await _wait_for(lambda: not record_path.exists())
            assert "power-cycle the Tonal to verify motor firmware" in problem
            if announced:
                assert "announced firmware 5.3.0.0" in problem
            else:
                assert "without a readable firmware version" in problem
    finally:
        await _stop_loop(bridge)


async def test_a_bring_up_cancelled_after_a_mismatched_announcement_still_deletes_the_record(
    monkeypatch, record_path
):
    """E.g. the daemon shuts down during swolectl's handshake, after the board announced other
    firmware: the next daemon start finds the board warm, so the record must be gone."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    started = threading.Event()
    release = threading.Event()
    log: list = []
    board = ProfileBoard("board", log, announcement=SimpleNamespace(firmware_version="5.3.0.0"))

    def slow_handshake():
        started.set()
        release.wait(3.0)

    board.bring_up = slow_handshake
    bridge = MotorBridge(_config(), controller=board)
    task = asyncio.ensure_future(bridge.initialize())
    assert await asyncio.get_running_loop().run_in_executor(None, started.wait, 3.0)
    task.cancel()
    release.set()
    with pytest.raises(asyncio.CancelledError):
        await task
    try:
        assert await _wait_for(lambda: not record_path.exists())
    finally:
        await _stop_loop(bridge)


async def test_a_bring_up_cancelled_while_its_record_delete_runs_still_distrusts_the_record(
    monkeypatch, record_path
):
    """A bring-up refused for other firmware is cancelled while the record's deletion is still
    running in its worker thread. The cancellation doesn't stop that worker: the deletion fails
    here (read-only), and the record is then overwritten in place as invalid. This process also
    stops trusting the record: a warm link on the same board is refused."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    started = threading.Event()
    release = threading.Event()

    def slow_failing_remove(path):
        started.set()
        release.wait(3.0)
        raise OSError(30, "Read-only file system")

    monkeypatch.setattr(motor_bridge_mod, "_remove_file_if_present", slow_failing_remove)
    log: list = []
    board = ProfileBoard("board", log, announcement=SimpleNamespace(firmware_version="5.3.0.0"))
    bridge = MotorBridge(_config(), controller=board, controller_factory=lambda port: board)
    task = asyncio.ensure_future(bridge.initialize())
    assert await asyncio.get_running_loop().run_in_executor(None, started.wait, 3.0)
    task.cancel()
    release.set()
    with pytest.raises(asyncio.CancelledError):
        await task

    def invalidated() -> bool:
        try:
            return "invalid" in json.loads(record_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return False

    try:
        # The outcome on disk: not deleted (the removal failed), but overwritten as invalid.
        assert await _wait_for(invalidated)
        board.last_announcement = None  # the same board, now warm
        with pytest.raises(DisengageNotConfirmedError, match="isn't trusted"):
            await bridge.initialize()
        assert bridge.firmware_status()["firmware_verified_by"] == "none"
    finally:
        await _stop_loop(bridge)


async def test_switch_to_custom_during_an_outage_keeps_the_firmware_reason(
    monkeypatch, record_path
):
    """initialize() while the link is lost reconnects; a warm board without a record is kept in
    FAULT, and the caller gets the firmware reason and the power-cycle hint."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    first = ProfileBoard("old", log, held_lb=MIN_LB)
    warm = ProfileBoard("warm", log, announcement=None)
    bridge = MotorBridge(_config(), controller=first, controller_factory=lambda port: warm)
    await bridge.initialize()
    try:
        await _lose_record(bridge, record_path)
        first.break_link()
        assert await _wait_for(lambda: bridge._link_lost)
        with pytest.raises(DisengageNotConfirmedError) as raised:
            await bridge.initialize()
        assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
        assert "no record of an earlier cold start" in str(raised.value)
        assert "power-cycle the Tonal to verify motor firmware" in str(raised.value)
        assert bridge._controller is warm and bridge._link_lost is False
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


async def test_an_unconfirmed_disengage_is_reported_before_a_firmware_refusal(
    monkeypatch, record_path
):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.3)
    log: list = []
    board = ProfileBoard("warm", log, latch_on=True, announcement=None)
    board.disable_takes_effect = False
    bridge = MotorBridge(_config(), controller=board)
    with pytest.raises(DisengageNotConfirmedError) as raised:
        await bridge.initialize()
    try:
        assert type(raised.value) is DisengageNotConfirmedError
        assert "did not confirm resistance off" in str(raised.value)
        assert "power-cycle the Tonal to verify motor firmware" in str(raised.value)
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert "no record of an earlier cold start" in bridge.firmware_status()["firmware_problem"]
        assert not any(isinstance(what, tuple) for who, what in log)  # no profile written
    finally:
        await _stop_loop(bridge)


async def test_a_stalled_record_delete_does_not_hold_up_the_bring_ups_disengage(
    monkeypatch, record_path
):
    """The record of a board that announced other firmware is deleted in a worker thread: slow
    storage must not delay the disengage that follows the handshake."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    real_remove = motor_bridge_mod._remove_file_if_present

    def stalled_remove(path):
        release.wait(3.0)
        return real_remove(path)

    monkeypatch.setattr(motor_bridge_mod, "_remove_file_if_present", stalled_remove)
    log: list = []
    board = ProfileBoard(
        "board", log, latch_on=True, announcement=SimpleNamespace(firmware_version="5.3.0.0")
    )
    bridge = MotorBridge(_config(), controller=board)
    task = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(lambda: "disable_resistance" in _writes(log, "board"), 2.0)
        assert record_path.exists()  # its deletion was still stalled
    finally:
        release.set()
    with pytest.raises(RuntimeError, match="Firmware mismatch"):
        await task
    try:
        assert await _wait_for(lambda: not record_path.exists())
    finally:
        await _stop_loop(bridge)


async def test_a_deletion_left_from_an_earlier_bring_up_does_not_remove_a_fresh_record(
    monkeypatch, record_path
):
    """A bring-up that failed or was cancelled after starting the record's deletion doesn't wait
    for it. If the next one verifies a cold board meanwhile, the record it saves must stay."""
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    real_remove = motor_bridge_mod._remove_file_if_present

    def stalled_remove(path):
        release.wait(3.0)
        return real_remove(path)

    monkeypatch.setattr(motor_bridge_mod, "_remove_file_if_present", stalled_remove)
    log: list = []
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", log))
    bridge._refuse_detected_firmware("Motor firmware not verified: other firmware")
    asyncio.get_running_loop().call_later(0.3, release.set)
    problem = await bridge._verify_link_firmware(
        SimpleNamespace(firmware_version=FIRMWARE), FIRMWARE
    )
    await _record_writes_done(bridge)
    assert problem is None
    assert json.loads(record_path.read_text(encoding="utf-8"))["firmware_version"] == FIRMWARE
    assert bridge._firmware_record_distrusted is None


async def test_a_record_that_cannot_be_deleted_is_overwritten_so_a_restart_refuses_it(
    monkeypatch, record_path, caplog
):
    """The board announced other firmware, but the record can't be deleted (e.g. its directory
    lost write permission). It is overwritten in place as invalid, so a restarted daemon on the
    still-warm board refuses it too."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)

    def unlink_denied(path):
        raise PermissionError(13, "Permission denied")

    monkeypatch.setattr(os, "unlink", unlink_denied)
    log: list = []
    board = ProfileBoard("board", log, announcement=SimpleNamespace(firmware_version="5.3.0.0"))
    bridge = MotorBridge(_config(), controller=board)
    with caplog.at_level("CRITICAL", logger="tonal-daemon.motor"):
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        try:
            assert await _wait_for(lambda: "overwrote it in place as invalid" in caplog.text)
            assert "Permission denied" in caplog.text
        finally:
            await _stop_loop(bridge)
    assert "invalid" in json.loads(record_path.read_text(encoding="utf-8"))

    restarted = _warm_bridge(log)  # a new daemon process, the board still warm
    try:
        with pytest.raises(DisengageNotConfirmedError) as raised:
            await restarted.initialize()
        assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
        assert "was invalidated" in str(raised.value)
        assert "power-cycle the Tonal to verify motor firmware" in str(raised.value)
        assert restarted.state == "FAULT"
    finally:
        await _stop_loop(restarted)


async def test_a_record_that_can_be_neither_deleted_nor_overwritten_is_reported(
    monkeypatch, record_path, caplog
):
    """E.g. a read-only filesystem: both errors are logged with the delete-by-hand instruction,
    and this daemon still distrusts the record."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)

    def unlink_denied(path):
        raise PermissionError(13, "Permission denied")

    def overwrite_fails(path, data):
        raise OSError(30, "Read-only file system")

    monkeypatch.setattr(os, "unlink", unlink_denied)
    monkeypatch.setattr(motor_bridge_mod, "_invalidate_file_in_place", overwrite_fails)
    log: list = []
    board = ProfileBoard("board", log, announcement=SimpleNamespace(firmware_version="5.3.0.0"))
    bridge = MotorBridge(_config(), controller=board, controller_factory=lambda port: board)
    with caplog.at_level("CRITICAL", logger="tonal-daemon.motor"):
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        try:
            assert await _wait_for(lambda: "nor overwrite it as invalid" in caplog.text)
            assert "Permission denied" in caplog.text and "Read-only file system" in caplog.text
            assert "delete it by hand" in caplog.text
            assert await _wait_for(
                lambda: "couldn't be deleted" in (bridge._firmware_record_distrusted or "")
            )
            assert "overwriting it as invalid failed too" in bridge._firmware_record_distrusted
            board.last_announcement = None  # the same board, now warm
            with pytest.raises(DisengageNotConfirmedError, match="isn't trusted"):
                await bridge.initialize()
        finally:
            await _stop_loop(bridge)


async def test_a_record_deletion_that_cannot_be_synced_is_reported(
    monkeypatch, record_path, caplog
):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    monkeypatch.setattr(
        motor_bridge_mod, "_fsync_directory", lambda directory: OSError(5, "I/O error")
    )
    log: list = []
    board = ProfileBoard("board", log, announcement=SimpleNamespace(firmware_version="5.3.0.0"))
    bridge = MotorBridge(_config(), controller=board)
    with caplog.at_level("WARNING", logger="tonal-daemon.motor"):
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        try:
            assert await _wait_for(lambda: not record_path.exists())
            assert await _wait_for(lambda: "could not be synced to storage" in caplog.text)
        finally:
            await _stop_loop(bridge)


async def test_a_read_only_reconnect_keeps_the_firmware_reason(monkeypatch, record_path):
    """Read-only, a warm board without a record whose latch reads off: Switch to Custom Mode
    during the outage gets the firmware reason and hint, not a latch warning."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    first = ProfileBoard("old", log, held_lb=MIN_LB)
    warm = ProfileBoard("warm", log, announcement=None)
    first.read_only = warm.read_only = True  # as swolectl's SafetyPolicy on a read-only link
    bridge = MotorBridge(
        _config(allow_motor_commands=False), controller=first, controller_factory=lambda port: warm
    )
    await bridge.initialize()
    try:
        await _lose_record(bridge, record_path)
        first.break_link()
        assert await _wait_for(lambda: bridge._link_lost)
        with pytest.raises(DisengageNotConfirmedError) as raised:
            await bridge.initialize()
        assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
        assert "power-cycle the Tonal to verify motor firmware" in str(raised.value)
        assert bridge._controller is warm and bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("latch_on", [True, False], ids=["latch_on", "latch_off"])
async def test_a_read_only_bring_up_on_an_unverified_warm_link_leads_with_the_latch(
    monkeypatch, record_path, latch_on
):
    """Read-only, a warm board without a record: with its latch on, the latch warning comes
    first and keeps the firmware reason (as a reconnect reports it); with it off, the firmware
    reason alone."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("warm", log, latch_on=latch_on, announcement=None)
    board.read_only = True
    bridge = MotorBridge(_config(allow_motor_commands=False), controller=board)
    try:
        with pytest.raises(DisengageNotConfirmedError) as raised:
            await bridge.initialize()
        message = str(raised.value)
        assert "power-cycle the Tonal to verify motor firmware" in message
        if latch_on:
            assert type(raised.value) is DisengageNotConfirmedError
            assert message.startswith("Motor board latch not reported off")
        else:
            assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
            assert "latch" not in message
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


async def test_a_stalled_record_delete_does_not_hold_the_command_lock(monkeypatch, record_path):
    """A cold board without a readable firmware version: the bring-up refuses the link without
    waiting for the record's deletion, so WEIGHT OFF (which waits for the command lock during a
    reconnect) never waits on storage."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    real_remove = motor_bridge_mod._remove_file_if_present

    def stalled_remove(path):
        release.wait(3.0)
        return real_remove(path)

    monkeypatch.setattr(motor_bridge_mod, "_remove_file_if_present", stalled_remove)
    log: list = []
    board = ProfileBoard("board", log, announcement=SimpleNamespace(firmware_version=None))
    bridge = MotorBridge(_config(), controller=board)
    task = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(task.done, 1.5)  # the bring-up (and its lock) didn't wait
        assert record_path.exists()  # its deletion is still stalled
    finally:
        release.set()
    with pytest.raises(DisengageNotConfirmedError):
        await task
    try:
        assert await _wait_for(lambda: not record_path.exists())
        assert bridge._firmware_record_distrusted is not None
    finally:
        await _stop_loop(bridge)


async def test_a_failed_weight_off_during_the_bring_up_is_reported_before_a_firmware_refusal(
    monkeypatch, record_path
):
    """A WEIGHT OFF sent during the bring-up fails while the firmware can't be verified: Switch
    to Custom Mode reports first that the weight may be on. The failed WEIGHT OFF leaves the
    latest disengage write unconfirmed, so the bring-up re-sends its disengage after the profile
    write; that fails too here (the board takes no disengage), and its error, with the firmware
    reason and its power-cycle hint, is what is raised."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("warm", log, announcement=None)
    bridge = MotorBridge(_config(), controller=board)
    loop = asyncio.get_running_loop()
    offs: list = []

    def failing_disable():
        log.append(("warm", "disable_resistance"))
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def weight_off_during_the_profile_write():
        if not offs:
            offs.append(None)
            board.disable_resistance = failing_disable
            loop.call_soon_threadsafe(
                lambda: offs.append(asyncio.ensure_future(bridge.disable_resistance()))
            )

    board.on_configure = weight_off_during_the_profile_write
    try:
        with pytest.raises(DisengageNotConfirmedError) as raised:
            await bridge.initialize()
        assert type(raised.value) is DisengageNotConfirmedError
        assert "the re-sent disengage was not confirmed" in str(raised.value)
        assert "I/O error" in str(raised.value)
        assert "power-cycle the Tonal to verify motor firmware" in str(raised.value)
        writes = _writes(log, "warm")
        # The bring-up's own (confirmed), the WEIGHT OFF during the write (failed; its thread
        # can log before or after the write) and the re-send after the write (failed).
        assert writes[0] == "disable_resistance" and writes[-1] == "disable_resistance"
        assert writes.count("disable_resistance") == 3
        assert writes.count(("configure_resistance", MIN_LB)) == 1
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        await asyncio.gather(*[t for t in offs if t is not None], return_exceptions=True)
        await _stop_loop(bridge)


def _experimental_config() -> dict:
    config = _config()
    config["safety"]["experimental_modes_enabled"] = True
    return config


async def _experimental_board_back_from_stock(monkeypatch, record_path, log):
    """Experimental mode at 100 lb, a hand-off to Stock (which left 20 lb on the board), then a
    warm return without a record whose minimum profile wasn't taken (link live), and WEIGHT OFF
    confirmed by a fresh sample."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    first = ProfileBoard("first", log, held_lb=MIN_LB)
    after_stock = ProfileBoard("after_stock", log, held_lb=20.0, announcement=None)
    bridge = MotorBridge(
        _experimental_config(), controller=first, controller_factory=lambda port: after_stock
    )
    await bridge.initialize()
    try:
        await bridge.set_target_weight(100.0, "bell_eccentric")
        await bridge.release_port()
        await _lose_record(bridge, record_path)  # e.g. the first start after updating
        after_stock.profile_error = OSError(5, "write failed: [Errno 5] I/O error")
        with pytest.raises(DisengageNotConfirmedError) as raised:
            await bridge.initialize()
        assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
        assert bridge._controller is after_stock and bridge.state == "FAULT"
        assert bridge.profile_mode == "bell_eccentric" and bridge.target_weight_lb == 100.0
        await bridge.disable_resistance()  # WEIGHT OFF, confirmed by a fresh sample
        assert await _wait_for(bridge._board_disengage_confirmed)  # a sample after the write
    except BaseException:
        await _stop_loop(bridge)
        raise
    return bridge, after_stock


async def test_disabling_experimental_modes_on_an_unverified_link_writes_nothing(
    monkeypatch, record_path
):
    """After a Stock hand-off the board holds what Stock left, which can be below the daemon's
    retained experimental target. Turning experimental modes off writes nothing to the motor (as
    on main: the revert is owed until the next enable), and on an unverified link that enable is
    refused, so the retained target never reaches that board."""
    log: list = []
    bridge, after_stock = await _experimental_board_back_from_stock(monkeypatch, record_path, log)
    try:
        after_stock.profile_error = None  # the board would take a write now
        mark = len(_writes(log, "after_stock"))
        reply = await bridge.set_experimental_modes_enabled(False)
        assert _writes(log, "after_stock")[mark:] == []
        assert after_stock.held.base_tenths_lb == 200  # what Stock left
        assert reply["status"] == "ok" and reply["experimental_modes_enabled"] is False
        assert bridge._pending_experimental_revert is True
        assert bridge.state == "FAULT"  # the firmware is still not verified
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        assert _writes(log, "after_stock")[mark:] == []
    finally:
        await _stop_loop(bridge)


async def test_disabling_experimental_modes_on_a_contradicted_link_writes_nothing(
    monkeypatch, record_path
):
    """A cold start announcing other firmware: the bring-up writes nothing to that board, and
    neither does turning experimental modes off."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log, held_lb=MIN_LB)
    bridge = MotorBridge(_experimental_config(), controller=board)
    await bridge.initialize()
    try:
        await bridge.set_target_weight(100.0, "bell_eccentric")
        board.last_announcement = SimpleNamespace(firmware_version="5.3.0.0")
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        await bridge.disable_resistance()
        assert await _wait_for(bridge._board_disengage_confirmed)  # a sample after the write
        mark = len(_writes(log, "board"))
        reply = await bridge.set_experimental_modes_enabled(False)
        assert _writes(log, "board")[mark:] == []
        assert reply["status"] == "ok" and reply["experimental_modes_enabled"] is False
        assert bridge._pending_experimental_revert is True
        assert "5.3.0.0" in bridge.firmware_status()["firmware_problem"]
    finally:
        await _stop_loop(bridge)


# --- Record I/O never holds the command lock without a bound --------------------------------


def _stall(monkeypatch, name, release, *, on_class=False):
    """Make motor_bridge's ``name`` (or MotorBridge.``name``) wait for ``release`` first."""
    owner = MotorBridge if on_class else motor_bridge_mod
    real = getattr(owner, name)

    def stalled(*args, **kwargs):
        release.wait(5.0)
        return real(*args, **kwargs)

    monkeypatch.setattr(owner, name, stalled)


async def test_a_pending_record_read_faults_the_bring_up_with_the_board_disengaged(
    monkeypatch, record_path
):
    """A warm board whose record read storage hasn't answered by the firmware check: that
    bring-up doesn't wait for it. It counts as no usable record (FAULT, power cycle, the weight
    counted as possibly on), after the board confirmed the weight off; the minimum profile is
    still written."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    _stall(monkeypatch, "_read_firmware_record", release, on_class=True)
    log: list = []
    bridge = _warm_bridge(log)
    started = time.monotonic()
    try:
        with pytest.raises(DisengageNotConfirmedError) as raised:
            await bridge.initialize()
        assert time.monotonic() - started < 1.0  # no wait on the read
        assert not bridge._record_read.done()
        assert type(raised.value).__name__ == "MotorFirmwareNotVerifiedError"
        assert "was not read in time" in str(raised.value)
        assert "power-cycle the Tonal to verify motor firmware" in str(raised.value)
        assert _writes(log, "warm") == ["disable_resistance", ("configure_resistance", MIN_LB)]
        assert not bridge._hardware_reports_engaged()  # the board's latch reads off
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_a_read_that_ends_after_a_faulted_bring_up_is_used_by_the_next_one(
    monkeypatch, record_path
):
    """The FAULT from a read that hadn't ended isn't kept until a restart: once the read ends,
    the next bring-up (here Switch to Custom Mode) is checked against what it read, without
    reading again."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    _stall(monkeypatch, "_read_firmware_record", release, on_class=True)
    reads: list = []
    stalled_read = MotorBridge._read_firmware_record
    monkeypatch.setattr(
        MotorBridge, "_read_firmware_record", lambda self: reads.append(1) or stalled_read(self)
    )
    log: list = []
    bridge = _warm_bridge(log)
    try:
        with pytest.raises(DisengageNotConfirmedError, match="was not read in time"):
            await bridge.initialize()
        release.set()
        assert await _wait_for(lambda: bridge._record_known)
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.firmware_status()["firmware_verified_by"] == "last_cold_start"
        assert reads == [1]
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_a_stalled_deletion_does_not_hold_up_a_matching_cold_start(
    monkeypatch, record_path
):
    """A deletion from an earlier bring-up is still running when a cold board announces the
    expected firmware: the bring-up doesn't wait for it; the new record is saved after it."""
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    _stall(monkeypatch, "_remove_file_if_present", release)
    log: list = []
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", log))
    bridge._refuse_detected_firmware("Motor firmware not verified: other firmware")
    started = time.monotonic()
    try:
        problem = await bridge._verify_link_firmware(
            SimpleNamespace(firmware_version=FIRMWARE), FIRMWARE
        )
        assert time.monotonic() - started < 0.5
        assert problem is None
        assert record_path.exists() and json.loads(record_path.read_text(encoding="utf-8"))[
            "verified_at"
        ] == 1.0  # the old record: its deletion hasn't run yet
    finally:
        release.set()
    await _record_writes_done(bridge)
    record = json.loads(record_path.read_text(encoding="utf-8"))
    assert record["firmware_version"] == FIRMWARE and record["verified_at"] != 1.0


async def test_a_stalled_record_save_does_not_hold_up_the_bring_up(monkeypatch, record_path):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    release = threading.Event()
    _stall(monkeypatch, "_write_json_atomically", release)
    log: list = []
    bridge = MotorBridge(_config(), controller=ProfileBoard("cold", log))
    started = time.monotonic()
    try:
        await bridge.initialize()
        assert time.monotonic() - started < 1.5
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert not record_path.exists()  # its save is still stalled
    finally:
        release.set()
    try:
        await _record_writes_done(bridge)
        assert json.loads(record_path.read_text(encoding="utf-8"))["firmware_version"] == FIRMWARE
    finally:
        await _stop_loop(bridge)


async def test_a_warm_reconnect_after_the_first_read_touches_no_storage(monkeypatch, record_path):
    """The daemon is the record's only writer and keeps a copy: once it has read the record,
    a later warm link is checked against that copy, so a read that would stall doesn't delay it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    log: list = []
    first = ProfileBoard("first", log, announcement=None)
    warm = ProfileBoard("warm", log, announcement=None)
    bridge = MotorBridge(_config(), controller=first, controller_factory=lambda port: warm)
    await bridge.initialize()  # warm: reads the record once
    try:
        assert bridge.firmware_status()["firmware_verified_by"] == "last_cold_start"
        release = threading.Event()
        _stall(monkeypatch, "_read_firmware_record", release, on_class=True)
        reads: list = []
        real_read = MotorBridge._read_firmware_record
        monkeypatch.setattr(
            MotorBridge,
            "_read_firmware_record",
            lambda self: reads.append(1) or real_read(self),
        )
        first.break_link()
        assert await _wait_for(lambda: bridge._controller is warm and not bridge._link_lost)
        assert await _wait_for(lambda: bridge.state == "IDLE_WEIGHT_OFF")
        assert bridge.firmware_status()["firmware_verified_by"] == "last_cold_start"
        assert reads == []
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_the_record_copy_follows_saves_and_deletions(monkeypatch, record_path):
    log: list = []
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", log))
    assert bridge._record_known is False
    await bridge._verify_link_firmware(SimpleNamespace(firmware_version=FIRMWARE), FIRMWARE)
    assert bridge._record_known and bridge._record_value["firmware_version"] == FIRMWARE
    bridge._refuse_detected_firmware("Motor firmware not verified: other firmware")
    assert bridge._record_known and bridge._record_value is None  # at once, before the delete
    await bridge._verify_link_firmware(SimpleNamespace(firmware_version=FIRMWARE), FIRMWARE)
    assert bridge._record_value["firmware_version"] == FIRMWARE
    await _record_writes_done(bridge)
    assert json.loads(record_path.read_text(encoding="utf-8"))["firmware_version"] == FIRMWARE


async def test_a_pending_read_fills_the_copy_when_it_ends(monkeypatch, record_path):
    """A read that hadn't ended by a firmware check isn't wasted: when it ends, a later warm link
    is checked against what it read, without a power cycle or another read."""
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    _stall(monkeypatch, "_read_firmware_record", release, on_class=True)
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", []))
    bridge._start_loading_firmware_record()
    with pytest.raises(ValueError, match="was not read in time"):
        bridge._firmware_record()
    release.set()
    assert await _wait_for(lambda: bridge._record_known)
    assert bridge._firmware_record()["firmware_version"] == FIRMWARE


async def test_a_read_that_ends_after_a_write_does_not_replace_the_copy(monkeypatch, record_path):
    """The record on disk is older than a write started meanwhile: the write's copy stands."""
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    _stall(monkeypatch, "_read_firmware_record", release, on_class=True)
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", []))
    bridge._start_loading_firmware_record()
    with pytest.raises(ValueError, match="was not read in time"):
        bridge._firmware_record()
    bridge._refuse_detected_firmware("Motor firmware not verified: other firmware")
    read = bridge._record_read
    release.set()
    await asyncio.wait([read])
    await _record_writes_done(bridge)
    with pytest.raises(ValueError, match="deleted"):
        bridge._firmware_record()


async def test_a_failed_save_still_lets_this_process_accept_the_warm_board(
    monkeypatch, record_path, caplog
):
    """This process saw the matching cold announcement itself: a warm link to the same board
    (no power cycle since) is accepted from its copy even though the file couldn't be written.
    A restart, which has only the file, fails closed."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)

    def replace_fails(src, dst):
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(os, "replace", replace_fails)
    log: list = []
    cold = ProfileBoard("cold", log)
    warm = ProfileBoard("warm", log, announcement=None)
    bridge = MotorBridge(_config(), controller=cold, controller_factory=lambda port: warm)
    with caplog.at_level("WARNING", logger="tonal-daemon.motor"):
        await bridge.initialize()
        await _record_writes_done(bridge)
    try:
        assert "Could not save the motor firmware record" in caplog.text
        assert not record_path.exists()
        await bridge.release_port()
        await bridge.initialize()  # Stock -> Custom on the still-warm board
        assert bridge.firmware_status()["firmware_verified_by"] == "last_cold_start"
    finally:
        await _stop_loop(bridge)
    restarted = _warm_bridge(log)
    try:
        with pytest.raises(DisengageNotConfirmedError, match="no record of an earlier cold start"):
            await restarted.initialize()
    finally:
        await _stop_loop(restarted)


async def test_shutdown_finishes_a_write_queued_behind_a_stalled_one(monkeypatch, record_path):
    """A deletion queued behind a stalled save still runs before the daemon exits, instead of
    being dropped with the event loop (a restart on the warm board would accept the record)."""
    release = threading.Event()
    _stall(monkeypatch, "_write_json_atomically", release)
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", []))
    await bridge._verify_link_firmware(SimpleNamespace(firmware_version=FIRMWARE), FIRMWARE)
    bridge._refuse_detected_firmware("Motor firmware not verified: other firmware")
    threading.Timer(0.2, release.set).start()
    assert await bridge.finish_record_writes(timeout=3.0)
    assert not record_path.exists()


async def test_shutdown_does_not_wait_forever_on_stalled_storage(monkeypatch, record_path, caplog):
    release = threading.Event()
    _stall(monkeypatch, "_write_json_atomically", release)
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", []))
    await bridge._verify_link_firmware(SimpleNamespace(firmware_version=FIRMWARE), FIRMWARE)
    try:
        with caplog.at_level("CRITICAL", logger="tonal-daemon.motor"):
            assert not await bridge.finish_record_writes(timeout=0.2)
        assert "did not finish within 0.2 s of shutdown" in caplog.text
    finally:
        release.set()
        await _record_writes_done(bridge)


async def test_a_slow_record_read_does_not_delay_the_reconnect_disengage_or_weight_off(
    monkeypatch, record_path
):
    """A reconnect starts the record read but doesn't wait for it: its disengage, the first
    write on the new link, goes out while storage still hasn't answered (gated for 3 s), and a
    WEIGHT OFF meanwhile isn't held up by the read either. The reconnect then fails closed for
    that read (FAULT, power cycle) with the board disengaged. (Before this, a bring-up waited
    up to 1 s for the read before its disengage.)"""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = ProfileBoard("first", log)
    warm = ProfileBoard("warm", log, announcement=None)
    bridge = MotorBridge(_config(), controller=first, controller_factory=lambda port: warm)
    await bridge.initialize()
    release = threading.Event()
    try:
        await _record_writes_done(bridge)
        # As for a process whose startup bring-up never read it
        bridge._record_known = False
        bridge._record_read = None
        _stall(monkeypatch, "_read_firmware_record", release, on_class=True)
        threading.Timer(3.0, release.set).start()
        lost = time.monotonic()
        first.break_link()
        assert await _wait_for(lambda: bridge._controller is warm)
        assert await _wait_for(lambda: "disable_resistance" in _writes(log, "warm"))
        assert time.monotonic() - lost < 0.9  # no wait on the read before the disengage
        assert not bridge._record_read.done()  # the disengage went out before the read ended
        await bridge.disable_resistance()  # WEIGHT OFF
        assert time.monotonic() - lost < 2.0
        assert not bridge._record_read.done()
        assert not bridge._link_lost
        assert "was not read in time" in bridge.firmware_status()["firmware_problem"]
        assert bridge.state == "FAULT"
        assert not bridge._hardware_reports_engaged()
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_a_record_read_that_storage_failed_is_tried_again(monkeypatch, record_path):
    """A read error from storage (not an answer about the record) fails that bring-up closed,
    but isn't kept: the next bring-up (Switch to Custom Mode) reads the record again."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    real_read_text = type(record_path).read_text
    failures: list = []

    def flaky_read_text(self, *args, **kwargs):
        if self == record_path and not failures:
            failures.append(1)
            raise PermissionError(13, "Permission denied")
        return real_read_text(self, *args, **kwargs)

    monkeypatch.setattr(type(record_path), "read_text", flaky_read_text)
    log: list = []
    bridge = _warm_bridge(log)
    try:
        with pytest.raises(DisengageNotConfirmedError, match="Permission denied"):
            await bridge.initialize()
        assert bridge.state == "FAULT" and not bridge._record_known
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.firmware_status()["firmware_verified_by"] == "last_cold_start"
    finally:
        await _stop_loop(bridge)


async def test_a_corrupt_record_is_kept_as_unusable(monkeypatch, record_path):
    """Unlike a storage error, a record that can't be parsed is an answer: it isn't read again."""
    record_path.write_text("{not json", encoding="utf-8")
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", []))
    bridge._start_loading_firmware_record()
    assert await _wait_for(lambda: bridge._record_known)
    assert bridge._record_value is None
    with pytest.raises(ValueError, match="can't be read"):
        bridge._firmware_record()


async def test_an_announcement_that_arrives_during_the_record_check_decides(
    monkeypatch, record_path
):
    """The board resets (starts cold) after the bring-up read its announcement, here while the
    minimum profile is written: the cold announcement, not the record of an earlier cold start,
    decides the link's firmware before the link is reported ready."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    log: list = []
    bridge = _warm_bridge(log)
    real_write = bridge._write_bring_up_profile

    async def board_resets_meanwhile():
        written = await real_write()
        bridge._controller.last_announcement = SimpleNamespace(firmware_version="9.9.9.9")
        return written

    monkeypatch.setattr(bridge, "_write_bring_up_profile", board_resets_meanwhile)
    try:
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        assert bridge.state == "FAULT"
        assert "announced firmware 9.9.9.9" in bridge.firmware_status()["firmware_problem"]
        assert await _wait_for(lambda: not record_path.exists())
    finally:
        await _stop_loop(bridge)


async def test_a_re_init_does_not_queue_a_second_save_of_the_same_announcement(
    monkeypatch, record_path
):
    """A save still queued (behind a stalled deletion) keeps a re-init's identical
    announcement; after a later deletion, a fresh save is queued."""
    _write_record(record_path, firmware_version=FIRMWARE, verified_at=1.0)
    release = threading.Event()
    _stall(monkeypatch, "_remove_file_if_present", release)
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", []))
    try:
        bridge._refuse_detected_firmware("Motor firmware not verified: other firmware")
        await bridge._verify_link_firmware(COLD, FIRMWARE)
        first_save = bridge._record_io
        await bridge._verify_link_firmware(COLD, FIRMWARE)
        assert bridge._record_io is first_save  # the same observation: still the one save
        bridge._refuse_detected_firmware("Motor firmware not verified: other firmware")
        await bridge._verify_link_firmware(COLD, FIRMWARE)
        assert bridge._record_io is not first_save  # after a deletion: a fresh save
    finally:
        release.set()
    await _record_writes_done(bridge)
    assert json.loads(record_path.read_text(encoding="utf-8"))["firmware_version"] == FIRMWARE


async def test_a_re_init_queues_a_fresh_save_after_one_that_has_started(monkeypatch, record_path):
    """A save already running may still fail: the same announcement seen again is saved again
    after it, so a failure isn't left without a retry."""
    release = threading.Event()
    _stall(monkeypatch, "_write_json_atomically", release)
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", []))
    try:
        await bridge._verify_link_firmware(COLD, FIRMWARE)
        first_save = bridge._record_io
        assert await _wait_for(lambda: bridge._record_save_started.is_set())
        await bridge._verify_link_firmware(COLD, FIRMWARE)
        assert bridge._record_io is not first_save
    finally:
        release.set()
    await _record_writes_done(bridge)
    assert json.loads(record_path.read_text(encoding="utf-8"))["firmware_version"] == FIRMWARE


def test_a_record_thread_that_storage_never_answers_does_not_keep_the_process_alive():
    """Python joins the default executor's workers at exit; the record's daemon threads aren't,
    so a daemon shutdown isn't held up by storage that never answers."""
    code = textwrap.dedent(
        """
        import asyncio, threading
        from src.motor_bridge import _in_daemon_thread

        async def main():
            blocked = asyncio.ensure_future(_in_daemon_thread(threading.Event().wait))
            await asyncio.wait([blocked], timeout=0.05)
            assert not blocked.done()

        asyncio.run(main())
        print("exited")
        """
    )
    proc = subprocess.run(
        [sys.executable, "-c", code],
        cwd=str(Path(__file__).resolve().parents[1]),
        capture_output=True,
        text=True,
        timeout=20,
    )
    assert proc.returncode == 0, proc.stderr
    assert "exited" in proc.stdout


async def test_the_bring_up_profile_never_falls_below_a_configured_minimum(monkeypatch):
    """A minimum with more than one decimal is rounded up, never down below it (where set_weight
    and swolectl refuse it)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    config = _config()
    config["safety"]["minimum_resistance_lb"] = 7.25
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(config, controller=board)
    await bridge.initialize()
    try:
        assert board.held == ResistanceProfile.for_mode(7.3, ResistanceMode.BASIC)
        assert bridge.target_weight_lb == 7.3
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("release_raises", [None, "error", "cancelled", "drain_cancelled"])
def test_a_startup_failing_after_the_motor_is_up_releases_the_motor(
    monkeypatch, record_path, release_raises, caplog
):
    """librespot fails to start after the motor bring-up succeeded: before the daemon exits, the
    motor port is released (its disengage goes out) and the record writes are drained; the
    startup's own error propagates. If the release itself raises (an error, or a cancellation),
    that is logged, the drain still runs and the startup's error still propagates; so does a
    cancelled drain ("drain_cancelled")."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    board = ProfileBoard("board", [])
    calls: list = []

    def make_bridge(config):
        bridge = MotorBridge(_config(), controller=board)
        real_release = bridge.release_port
        real_finish = bridge.finish_record_writes

        async def release():
            calls.append(("release_port", len(board.log)))
            await real_release()  # the port is closed and the loop stopped in every variant
            if release_raises == "error":
                raise RuntimeError("release failed")
            if release_raises == "cancelled":
                raise asyncio.CancelledError()

        async def finish_record_writes(*args, **kwargs):
            calls.append(("finish_record_writes", len(board.log)))
            result = await real_finish(*args, **kwargs)
            if release_raises == "drain_cancelled":
                raise asyncio.CancelledError()
            return result

        bridge.release_port = release
        bridge.finish_record_writes = finish_record_writes
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main,
        "BLEHandleManager",
        lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True),
    )
    monkeypatch.setattr(
        daemon_main,
        "LibrespotBridge",
        lambda mock_mode=False: MagicMock(
            start=AsyncMock(side_effect=RuntimeError("audio start failed")), stop=AsyncMock()
        ),
    )
    with caplog.at_level("CRITICAL", logger="tonal-daemon"):
        with pytest.raises(RuntimeError, match="audio start failed"):
            with TestClient(daemon_main.app):
                pass
    release_logged = "Releasing the motor port after the failed startup raised" in caplog.text
    assert release_logged is (release_raises in ("error", "cancelled"))
    drain_logged = (
        "Draining the firmware-record writes after the failed startup raised" in caplog.text
    )
    assert drain_logged is (release_raises == "drain_cancelled")
    assert [name for name, _ in calls] == ["release_port", "finish_record_writes"]
    at_release = calls[0][1]
    # The motor had come up (its bring-up wrote the minimum) before the release.
    assert ("configure_resistance", MIN_LB) in _writes(board.log[:at_release], "board")
    assert "disable_resistance" in _writes(board.log[at_release:], "board")


def test_shutdown_releases_the_motor_even_when_the_audio_teardown_fails(monkeypatch, record_path):
    """The daemon's shutdown still releases the motor port (its disengage) and drains the queued
    record writes when stopping the audio bridge raised; that error still propagates."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    board = ProfileBoard("board", [])
    calls: list = []

    def make_bridge(config):
        bridge = MotorBridge(_config(), controller=board)
        real_release = bridge.release_port
        real_finish = bridge.finish_record_writes

        async def release():
            calls.append("release_port")
            await real_release()

        async def finish_record_writes(*args, **kwargs):
            calls.append("finish_record_writes")
            return await real_finish(*args, **kwargs)

        bridge.release_port = release
        bridge.finish_record_writes = finish_record_writes
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main,
        "BLEHandleManager",
        lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True),
    )
    monkeypatch.setattr(
        daemon_main,
        "LibrespotBridge",
        lambda mock_mode=False: MagicMock(
            start=AsyncMock(), stop=AsyncMock(side_effect=RuntimeError("audio stop failed"))
        ),
    )
    before_shutdown: list = []
    with pytest.raises(RuntimeError, match="audio stop failed"):
        with TestClient(daemon_main.app):
            before_shutdown.append(len(board.log))
    assert calls == ["release_port", "finish_record_writes"]
    # The release's own disengage went out during the shutdown.
    assert "disable_resistance" in [what for _, what in board.log[before_shutdown[0]:]]


def test_shutdown_drains_record_writes_even_when_the_port_release_fails(monkeypatch, record_path):
    """The daemon's shutdown waits for the queued record writes also when releasing the motor
    port raised; the release's error still propagates. Here a deletion is queued behind a
    stalled save: dropped with the event loop, the save would leave the record behind. The save
    stays stalled until the shutdown's drain starts (or the stall's 5 s cap), so only that
    drain can let it finish in time."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    board = ProfileBoard("board", [])
    release = threading.Event()
    drains: list = []

    def make_bridge(config):
        bridge = MotorBridge(_config(), controller=board)
        real_release = bridge.release_port
        real_finish = bridge.finish_record_writes

        async def release_fails():
            bridge._refuse_detected_firmware("Motor firmware not verified: other firmware")
            await real_release()
            raise OSError(5, "Input/output error")

        async def finish_record_writes(*args, **kwargs):
            drains.append(release.is_set())  # the save is still stalled when the drain starts
            release.set()
            return await real_finish(*args, **kwargs)

        bridge.release_port = release_fails
        bridge.finish_record_writes = finish_record_writes
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main,
        "BLEHandleManager",
        lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True),
    )
    monkeypatch.setattr(
        daemon_main,
        "LibrespotBridge",
        lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()),
    )
    _stall(monkeypatch, "_write_json_atomically", release)
    saved = threading.Event()
    stalled_save = motor_bridge_mod._write_json_atomically

    def save_then_mark(*args, **kwargs):
        try:
            return stalled_save(*args, **kwargs)
        finally:
            saved.set()

    monkeypatch.setattr(motor_bridge_mod, "_write_json_atomically", save_then_mark)
    try:
        with pytest.raises(OSError, match="Input/output error"):
            with TestClient(daemon_main.app):
                pass  # the cold start's save stays stalled until the shutdown's drain
        assert drains == [False]  # the drain ran, and found the save still stalled
        assert saved.is_set()  # the drain waited for the save it released
        assert not record_path.exists()  # and for the deletion queued behind it
    finally:
        release.set()  # bounded fallback: never leave the stalled save waiting


@pytest.mark.parametrize("start", ["cold", "warm_without_record"])
def test_health_and_calibration_report_how_the_firmware_was_verified(monkeypatch, start):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    log: list = []
    board = ProfileBoard("board", log, announcement=COLD if start == "cold" else None)

    def make_bridge(config):
        return MotorBridge(_config(), controller=board)

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main,
        "BLEHandleManager",
        lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True),
    )
    monkeypatch.setattr(
        daemon_main,
        "LibrespotBridge",
        lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()),
    )
    with TestClient(daemon_main.app) as client:  # a warm start without a record stays up
        health = client.get("/health").json()
        calibration = client.get("/api/calibration").json()
        if start != "cold":
            # A load on the unverified link: a plain error (no code), which no client owes
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "set_weight", "weight_lb": 150.0})
                reply = None
                for _ in range(200):
                    msg = ws.receive_json()
                    if msg.get("type") == "error":
                        reply = msg
                        break
            assert reply is not None
            assert "code" not in reply
            assert "power-cycle the Tonal to verify motor firmware" in reply["message"]
            assert _is_minimum_standard(board.held)
    for report in (health, calibration):
        if start == "cold":
            assert report["firmware_verified_by"] == "announcement"
            assert report["firmware_version"] == FIRMWARE
            assert report["firmware_problem"] is None
            assert report["state"] == "IDLE_WEIGHT_OFF"
        else:
            assert report["firmware_verified_by"] == "none"
            assert report["firmware_version"] is None
            assert "power-cycle the Tonal to verify motor firmware" in report["firmware_problem"]
            assert report["state"] == "FAULT"
    assert "serial_number" not in json.dumps(health)


async def test_other_firmware_announced_during_the_re_sent_disengage_gets_no_profile(
    monkeypatch, record_path
):
    """The board's latch read on again before the profile write (a handle press), and while the
    bring-up disengaged it again the board reset and announced other firmware: no profile is
    written to that firmware, and the bring-up refuses it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    pressed: list = []

    def press_once():
        if not pressed:
            pressed.append(True)
            board.press_handle()

    board.on_send_raw = press_once
    real_disable = board.disable_resistance
    disables: list = []

    def disable_and_reset():
        disables.append(True)
        real_disable()
        if len(disables) == 2:  # the re-sent disengage: the board resets meanwhile
            board.last_announcement = SimpleNamespace(firmware_version="9.9.9.9")

    board.disable_resistance = disable_and_reset
    bridge = MotorBridge(_config(), controller=board)
    try:
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        assert pressed
        assert _writes(log, "board") == ["disable_resistance", "disable_resistance"]
        assert bridge.state == "FAULT"
        assert await bridge.finish_record_writes()  # the save, then the deletion
        assert not record_path.exists()
    finally:
        await _stop_loop(bridge)


async def test_a_reset_to_other_firmware_after_a_matching_announcement_is_refused(
    monkeypatch, record_path
):
    """The board announced the expected firmware at a cold start, then reset and announced other
    firmware while the profile was written: the newer announcement decides before the link is
    reported ready."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    bridge = MotorBridge(_config(), controller=ProfileBoard("board", log))
    real_write = bridge._write_bring_up_profile

    async def board_resets_meanwhile():
        written = await real_write()
        bridge._controller.last_announcement = SimpleNamespace(firmware_version="9.9.9.9")
        return written

    monkeypatch.setattr(bridge, "_write_bring_up_profile", board_resets_meanwhile)
    try:
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        assert bridge.state == "FAULT"
        assert "announced firmware 9.9.9.9" in bridge.firmware_status()["firmware_problem"]
        assert await bridge.finish_record_writes()  # the save, then the deletion
        assert not record_path.exists()
    finally:
        await _stop_loop(bridge)


def test_a_startup_refused_for_other_firmware_drains_the_record_deletion(
    monkeypatch, record_path
):
    """A cold start announcing other firmware makes the daemon's startup fail. The record
    deletion that refusal queued (here behind a stalled save) still reaches storage before the
    startup error ends the process: a supervised restart on the still-warm board finds no
    record."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    board = ProfileBoard("board", [], announcement=SimpleNamespace(firmware_version="9.9.9.9"))

    def make_bridge(config):
        bridge = MotorBridge(_config(), controller=board)
        bridge._start_saving_firmware_record(COLD)  # e.g. an earlier cold start's, still stalled
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main,
        "BLEHandleManager",
        lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True),
    )
    monkeypatch.setattr(
        daemon_main,
        "LibrespotBridge",
        lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()),
    )
    release = threading.Event()
    _stall(monkeypatch, "_write_json_atomically", release)
    threading.Timer(2.0, release.set).start()  # after the startup fails, before the drain's bound
    with pytest.raises(RuntimeError, match="Firmware mismatch"):
        with TestClient(daemon_main.app):
            pass
    assert release.wait(5.0)
    time.sleep(0.3)  # the stalled save has ended by now, whatever the startup waited for
    assert not record_path.exists()


# --- the board's profile echo (0x1023) -----------------------------------------------------------


def _echo_frame(payload: bytes) -> SimpleNamespace:
    return SimpleNamespace(
        message_type=motor_bridge_mod.MSG_PROFILE_ECHO, payload=payload, source=1
    )


def _echo(bridge: MotorBridge, payload: bytes) -> None:
    """The board's 0x1023 frame, as swolectl's reader thread hands it to the callback the
    bring-up registers for the current controller."""
    bridge._on_profile_echo_frame(bridge._controller, _echo_frame(payload))


def _basic(lb: float) -> bytes:
    return ResistanceProfile.for_mode(lb, ResistanceMode.BASIC).encode()


def test_profile_echo_tracker_compares_the_echo_with_the_latest_write():
    now = [100.0]
    tracker = motor_bridge_mod._ProfileEchoTracker(clock=lambda: now[0])
    assert tracker.state == "unknown"
    assert tracker.note_echo(_basic(80.0)) == (False, None)  # nothing sent on this link yet
    assert tracker.state == "unknown" and tracker.snapshot()["echo_hex"] is None

    tracker.note_sent(_basic(20.0))
    assert tracker.state == "unknown"  # no echo since the write
    tracker.note_echo(_basic(20.0))
    assert tracker.state == "confirmed"

    tracker.note_sent(_basic(50.0))
    snapshot = tracker.snapshot()
    assert snapshot["state"] == "unknown"
    assert snapshot["echo_hex"] is None  # the echo shown is always one since the latest write
    assert tracker.note_echo(_basic(20.0)) == (False, None)  # a late echo of 20 lb: ignored
    assert tracker.state == "unknown" and tracker.snapshot()["echo_hex"] is None
    tracker.note_echo(_basic(50.0))
    assert tracker.state == "confirmed"
    now[0] += 0.5
    tracker.note_echo(_basic(20.0))  # still a late echo: ignored, the confirmation stays
    assert tracker.state == "confirmed"
    assert tracker.snapshot()["echo_hex"] == _basic(50.0).hex()
    assert tracker.snapshot()["echo_age_s"] == 0.5

    assert tracker.note_echo(_basic(150.0)) == (True, _basic(50.0))
    assert tracker.state == "mismatch"
    assert tracker.note_echo(_basic(150.0)) == (False, _basic(50.0))  # warned once per write
    assert tracker.note_echo(_basic(160.0)) == (False, _basic(50.0))  # even for another echo
    assert tracker.state == "mismatch"
    tracker.note_echo(_basic(50.0))  # a later echo of the write confirms it
    assert tracker.state == "confirmed"

    now[0] += motor_bridge_mod.PROFILE_ECHO_LATE_SEC
    # Past the window, the board echoing an earlier profile still holds it: a mismatch (not
    # warned again: this write already had its warning).
    assert tracker.note_echo(_basic(20.0)) == (False, _basic(50.0))
    assert tracker.state == "mismatch"
    assert tracker.snapshot()["echo_hex"] == _basic(20.0).hex()

    tracker.note_sent(_basic(60.0))
    assert tracker.state == "unknown"  # the earlier write's state doesn't carry over
    now[0] += motor_bridge_mod.PROFILE_ECHO_LATE_SEC
    # Past the window, an earlier profile's echo is the new write's first mismatch: warned.
    assert tracker.note_echo(_basic(50.0)) == (True, _basic(60.0))
    assert tracker.state == "mismatch"
    tracker.note_echo(b"\x01\x02\x03")  # doesn't decode as a profile
    snapshot = tracker.snapshot()
    assert snapshot["state"] == "unknown" and snapshot["enforced"] is False
    assert snapshot["sent_hex"] == _basic(60.0).hex()
    assert snapshot["sent"] == {"base_lb": 60.0, "peak_lb": 60.0}
    assert snapshot["echo_hex"] == "010203" and snapshot["echo"] is None

    tracker.note_unknown_write()  # a write whose bytes aren't known
    assert tracker.state == "unknown"
    assert tracker.note_echo(_basic(60.0)) == (False, None)  # nothing to compare it with
    snapshot = tracker.snapshot()
    assert snapshot["state"] == "unknown"
    assert snapshot["sent_hex"] is None and snapshot["echo_hex"] is None

    tracker.note_sent(_basic(20.0))
    tracker.reset()
    snapshot = tracker.snapshot()
    assert snapshot["state"] == "unknown"
    assert snapshot["sent_hex"] is None and snapshot["echo_hex"] is None
    assert snapshot["echo_age_s"] is None


def test_an_earlier_echo_after_the_confirming_one_takes_deep_sleeps_word_back():
    """5, 60, then 5 lb written, the last one lost: the two echoes still on their way end with 60."""
    now = [100.0]
    tracker = motor_bridge_mod._ProfileEchoTracker(clock=lambda: now[0])
    for weight in (5.0, 60.0, 5.0):
        tracker.note_sent(_basic(weight))
    tracker.note_echo(_basic(5.0))
    assert tracker.held_confirmed
    tracker.note_echo(_basic(60.0))
    assert not tracker.held_confirmed
    assert tracker.state == "confirmed"  # what /health says is as before, no false warning
    tracker.note_echo(_basic(5.0))  # the last one had arrived after all
    assert tracker.held_confirmed
    tracker.note_sent(_basic(60.0))
    assert not tracker.held_confirmed


def test_profile_echo_history_keeps_each_earlier_profile_once():
    """A lifter going back and forth between two weights doesn't push an earlier profile out
    of the history: each profile is kept once, most recent last."""
    tracker = motor_bridge_mod._ProfileEchoTracker(clock=lambda: 0.0)
    tracker.note_sent(_basic(100.0))
    for _ in range(motor_bridge_mod.PROFILE_ECHO_HISTORY + 2):
        tracker.note_sent(_basic(50.0))
        tracker.note_sent(_basic(60.0))
    assert tracker.note_echo(_basic(100.0)) == (False, None)  # a late echo: ignored
    assert tracker.state == "unknown"
    tracker.note_echo(_basic(60.0))
    assert tracker.state == "confirmed"


def test_going_back_to_an_earlier_profile_keeps_the_full_history():
    """With the history full, going back to one of its profiles must not push out the oldest:
    a late echo of that oldest write, within the window, is still ignored. A new profile does
    push it out: the history keeps PROFILE_ECHO_HISTORY profiles."""
    tracker = motor_bridge_mod._ProfileEchoTracker(clock=lambda: 0.0)
    weights = [10.0 * (i + 1) for i in range(motor_bridge_mod.PROFILE_ECHO_HISTORY + 1)]
    for lb in weights:  # the history is now full: every weight but the last
        tracker.note_sent(_basic(lb))
    tracker.note_sent(_basic(weights[-2]))  # back to the newest profile in the history
    assert tracker.note_echo(_basic(weights[0])) == (False, None)  # a late echo: ignored
    assert tracker.state == "unknown"
    tracker.note_echo(_basic(weights[-2]))
    assert tracker.state == "confirmed"
    newest = _basic(weights[-1] + 10.0)
    tracker.note_sent(newest)  # a new profile: the oldest leaves the full history
    assert tracker.note_echo(_basic(weights[0])) == (True, newest)
    assert tracker.state == "mismatch"


@pytest.mark.parametrize("filled", [0x03, 0x08, 0x3D, 0x40, 0xBA, 0xFF])
def test_the_byte_the_board_fills_in_is_no_mismatch(filled):
    """A Tonal V1 echoes the profile as sent except byte 0x0F, which it fills in itself (these
    are the values seen): that still confirms the write, and an earlier profile echoed that way is
    still a late echo of it. What is reported keeps the byte."""

    def echoed(lb: float) -> bytes:
        payload = bytearray(_basic(lb))
        assert payload[motor_bridge_mod.PROFILE_ECHO_BOARD_BYTE] == 0
        payload[motor_bridge_mod.PROFILE_ECHO_BOARD_BYTE] = filled
        return bytes(payload)

    tracker = motor_bridge_mod._ProfileEchoTracker(clock=lambda: 0.0)
    tracker.note_sent(_basic(15.0))
    assert tracker.note_echo(echoed(15.0)) == (False, _basic(15.0))
    assert tracker.state == "confirmed"
    assert tracker.snapshot()["echo_hex"] == echoed(15.0).hex()

    tracker.note_sent(_basic(20.0))
    assert tracker.note_echo(echoed(15.0)) == (False, None)  # a late echo of 15 lb: ignored
    assert tracker.state == "unknown"
    assert tracker.note_echo(echoed(50.0)) == (True, _basic(20.0))  # another weight still is one
    assert tracker.state == "mismatch"


def test_every_other_byte_of_the_echo_still_counts():
    """Only byte 0x0F is left out: a difference in any other one, the flags' low byte (the ROM
    curve, Spotter and Burnout bits) included, is a mismatch."""
    sent = _basic(15.0)
    for i in range(motor_bridge_mod.PROFILE_ECHO_LEN):
        tracker = motor_bridge_mod._ProfileEchoTracker(clock=lambda: 0.0)
        tracker.note_sent(sent)
        changed = bytearray(sent)
        changed[i] ^= 0x01
        tracker.note_echo(bytes(changed))
        expected = "confirmed" if i == 0x0F else "mismatch"
        assert tracker.state == expected, f"byte 0x{i:02X}"


def test_no_profile_the_daemon_can_send_uses_the_byte_left_out():
    """The comparison may only skip byte 0x0F while nothing the daemon sends is in it."""
    kinds = [(mode, None) for mode in ResistanceMode]
    kinds += [
        (mode, assist)
        for mode in (
            ResistanceMode.BASIC,
            ResistanceMode.CHAINS,
            ResistanceMode.ECCENTRIC,
            ResistanceMode.SMART_FLEX,
        )
        for assist in (ResistanceMode.SPOTTER, ResistanceMode.DROP_SET)
    ]
    for mode, assist in kinds:
        profile = ResistanceProfile.for_mode(
            100.0,
            mode,
            intensity_percent=60.0,
            allow_experimental=True,
            assist=assist,
        )
        assert profile.encode()[motor_bridge_mod.PROFILE_ECHO_BOARD_BYTE] == 0, (mode, assist)


def test_profile_fields_include_the_modifiers_in_the_peak():
    chains = ResistanceProfile.for_mode(40.0, ResistanceMode.CHAINS, intensity_percent=50.0)
    assert motor_bridge_mod._profile_fields(chains.encode()) == {
        "base_lb": 40.0,
        "peak_lb": 60.0,
    }
    assert motor_bridge_mod._profile_fields(b"\x00" * 23) is None


async def test_the_echo_of_the_weight_sent_confirms_it(monkeypatch):
    """Every profile write (the bring-up's minimum, then the lifter's weight) is compared with
    the board's echo: unknown until the echo of that write comes, confirmed by it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "PROFILE_ECHO_LATE_SEC", 60.0)  # however slow the run
    board = ProfileBoard("board", [])
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown"
        assert status["sent_hex"] == _basic(MIN_LB).hex()  # the bring-up's minimum
        _echo(bridge, _basic(MIN_LB))
        assert bridge.profile_echo_status()["state"] == "confirmed"

        await bridge.set_target_weight(50.0, "chains", 50)
        chains = ResistanceProfile.for_mode(50.0, ResistanceMode.CHAINS, intensity_percent=50.0)
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown"
        assert status["sent_hex"] == chains.encode().hex()
        assert status["sent"] == {"base_lb": 50.0, "peak_lb": 75.0}
        _echo(bridge, _basic(MIN_LB))  # a late echo of the minimum: nothing about the new write
        assert bridge.profile_echo_status()["state"] == "unknown"
        _echo(bridge, chains.encode())
        status = bridge.profile_echo_status()
        assert status["state"] == "confirmed"
        assert status["echo"] == {"base_lb": 50.0, "peak_lb": 75.0}
    finally:
        await _stop_loop(bridge)


async def test_a_mismatched_profile_echo_warns_but_never_refuses_an_engage(monkeypatch, caplog):
    """The echo is not checked on a Tonal in every mode yet: a mismatch is reported and logged, and
    the engage the lifter asked for still goes to the motor (as does WEIGHT OFF)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        await bridge.set_target_weight(50.0)
        with caplog.at_level("WARNING", logger="tonal-daemon"):
            _echo(bridge, _basic(150.0))
            assert bridge.profile_echo_status()["state"] == "mismatch"
            assert "does not match the profile sent" in caplog.text
            assert "base 150.0 lb" in caplog.text and "base 50.0 lb" in caplog.text
            caplog.clear()

            await bridge.enable_resistance()
            assert bridge.weight_enabled is True and bridge.state == "ACTIVE_WEIGHT_ON"
            assert _writes(log, "board")[-1] == "enable_resistance"
            assert "Engaging while the motor board's last profile echo" in caplog.text

        await bridge.disable_resistance()
        assert _writes(log, "board")[-1] == "disable_resistance"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_a_new_link_forgets_the_writes_of_the_old_one(monkeypatch):
    """After Stock (a new link), an echo of a profile the daemon sent on the old link is not
    taken for a late echo: on the new link the board was sent only the bring-up's minimum."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    # However slow the run: only a reset can make the old link's 100 lb echo a mismatch.
    monkeypatch.setattr(motor_bridge_mod, "PROFILE_ECHO_LATE_SEC", 60.0)
    first = ProfileBoard("first", [], held_lb=MIN_LB)
    after_stock = ProfileBoard("after_stock", [], held_lb=80.0)
    bridge = MotorBridge(_config(), controller=first, controller_factory=lambda port: after_stock)
    await bridge.initialize()
    try:
        await bridge.set_target_weight(100.0)
        _echo(bridge, _basic(100.0))
        assert bridge.profile_echo_status()["state"] == "confirmed"
        await bridge.release_port()
        status = bridge.profile_echo_status()  # Stock mode owns the motor: nothing known
        assert status["state"] == "unknown"
        assert status["sent_hex"] is None and status["echo_hex"] is None
        await bridge.initialize()
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown"
        assert status["sent_hex"] == _basic(MIN_LB).hex()
        assert status["echo_hex"] is None
        _echo(bridge, _basic(100.0))
        assert bridge.profile_echo_status()["state"] == "mismatch"
    finally:
        await _stop_loop(bridge)


def test_health_reports_the_profile_echo(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    board = ProfileBoard("board", [])
    made: list = []

    def make_bridge(config):
        bridge = MotorBridge(_config(), controller=board)
        made.append(bridge)
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main,
        "BLEHandleManager",
        lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True),
    )
    monkeypatch.setattr(
        daemon_main,
        "LibrespotBridge",
        lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()),
    )
    with TestClient(daemon_main.app) as client:
        echo = client.get("/health").json()["profile_echo"]
        assert echo["state"] == "unknown" and echo["enforced"] is False
        assert echo["sent"] == {"base_lb": MIN_LB, "peak_lb": MIN_LB}
        assert echo["echo"] is None and echo["echo_age_s"] is None
        _echo(made[0], _basic(MIN_LB))
        echo = client.get("/health").json()["profile_echo"]
        assert echo["state"] == "confirmed"
        assert echo["echo_hex"] == _basic(MIN_LB).hex()


async def test_an_echo_that_comes_before_the_write_call_returns_confirms_it(monkeypatch, caplog):
    """swolectl's reader thread can decode the echo while the write call is still returning: it
    still answers that write. With the echo confirmed, an engage logs no echo warning."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    board = ProfileBoard("board", [])
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        board.on_configure = lambda: _echo(bridge, _basic(70.0))  # before the write applies
        await bridge.set_target_weight(70.0)
        assert bridge.profile_echo_status()["state"] == "confirmed"
        with caplog.at_level("WARNING", logger="tonal-daemon"):
            await bridge.enable_resistance()
            assert bridge.weight_enabled is True
            assert "profile echo" not in caplog.text
        await bridge.disable_resistance()
    finally:
        await _stop_loop(bridge)


async def test_a_write_whose_profile_bytes_are_unknown_leaves_nothing_to_compare():
    """A weight-only or mode-name controller call (no swolectl profile), or a profile that can't
    be encoded: the echo state is unknown until the next profile write, never a stale one."""
    board = ProfileBoard("board", [])
    bridge = MotorBridge(_config(), controller=board)

    class _Unencodable:
        def encode(self):
            raise RuntimeError("cannot encode")

    class _NotAProfile:
        def encode(self):
            return b"\x00" * 10

    for written in (12.5, None, "standard", _Unencodable(), _NotAProfile()):
        bridge._note_profile_sent(ResistanceProfile.for_mode(40.0, ResistanceMode.BASIC))
        _echo(bridge, _basic(40.0))
        assert bridge.profile_echo_status()["state"] == "confirmed"
        bridge._note_profile_sent(written)
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown" and status["sent_hex"] is None
        _echo(bridge, _basic(12.5))
        assert bridge.profile_echo_status()["state"] == "unknown"


class _CallbackBoard(ProfileBoard):
    """A ProfileBoard that, like swolectl, takes frame callbacks: its echoes reach the bridge
    only through the callback the bring-up registered."""

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.callbacks: list = []

    def add_frame_callback(self, callback):
        self.callbacks.append(callback)

    def echo(self, payload: bytes) -> None:
        for callback in list(self.callbacks):
            callback(_echo_frame(payload))


def _echo_callbacks(board: "_CallbackBoard", bridge: MotorBridge) -> int:
    """How many profile echo callbacks for ``board`` the bridge registered on it."""
    return sum(
        1
        for cb in board.callbacks
        if isinstance(cb, functools.partial)
        and cb.func == bridge._on_profile_echo_frame
        and cb.args == (board,)
    )


async def test_a_re_init_on_the_same_link_keeps_its_earlier_writes(monkeypatch):
    """Switch to Custom Mode on the live link writes the minimum again; a late echo of the
    lifter's weight sent before it is an earlier write's echo there, not a mismatch."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "PROFILE_ECHO_LATE_SEC", 60.0)  # however slow the re-init
    board = _CallbackBoard("board", [])
    board.on_configure = lambda: board.echo(_basic(MIN_LB))  # echoed during the write
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        assert board.callbacks.count(bridge._on_swolectl_frame) == 1
        assert _echo_callbacks(board, bridge) == 1
        # The echo callback was registered before the bring-up's profile write: its echo counts.
        assert bridge.profile_echo_status()["state"] == "confirmed"
        board.on_configure = None
        await bridge.set_target_weight(100.0)
        board.echo(_basic(100.0))
        assert bridge.profile_echo_status()["state"] == "confirmed"
        await bridge.initialize()
        assert board.callbacks.count(bridge._on_swolectl_frame) == 1  # registered once
        assert _echo_callbacks(board, bridge) == 1
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown" and status["sent_hex"] == _basic(MIN_LB).hex()
        board.echo(_basic(100.0))  # the late echo of the lifter's weight
        assert bridge.profile_echo_status()["state"] == "unknown"
        board.echo(_basic(MIN_LB))
        assert bridge.profile_echo_status()["state"] == "confirmed"
    finally:
        await _stop_loop(bridge)


async def test_a_lost_link_reports_the_profile_echo_unknown(monkeypatch):
    """While the link is down (and in Stock mode) the board's profile is not known: /health
    reports no write and no echo instead of the old link's confirmation."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    board = _CallbackBoard("board", [])
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        board.echo(_basic(MIN_LB))
        assert bridge.profile_echo_status()["state"] == "confirmed"
        board.break_link()
        assert await _wait_for(
            lambda: bridge.profile_echo_status()["sent_hex"] is None
        ), "the lost link's profile echo is still reported"
        assert bridge._link_lost
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown"
        assert status["sent_hex"] is None and status["echo_hex"] is None
    finally:
        await _stop_loop(bridge)


async def test_a_read_only_link_records_no_profile_write():
    """swolectl refuses every profile write on a read-only link before it is sent: /health must
    not report one as the latest write."""
    board = ProfileBoard("board", [])
    bridge = MotorBridge(_config(allow_motor_commands=False), controller=board)
    bridge._note_profile_sent(ResistanceProfile.for_mode(50.0, ResistanceMode.BASIC))
    assert bridge.profile_echo_status()["sent_hex"] is None


async def test_only_the_current_controllers_echo_counts_and_a_bad_one_never_raises(caplog):
    """A retired controller's reader can still deliver a frame after the tracker was reset for a
    new link: it is not counted. A failure while recording an echo is logged, never raised into
    swolectl's reader thread (that would end it)."""
    board = ProfileBoard("board", [])
    bridge = MotorBridge(_config(), controller=board)
    bridge._note_profile_sent(ResistanceProfile.for_mode(40.0, ResistanceMode.BASIC))
    retired = ProfileBoard("retired", [])
    bridge._on_profile_echo_frame(retired, _echo_frame(_basic(150.0)))
    assert bridge.profile_echo_status()["state"] == "unknown"
    assert bridge.profile_echo_status()["echo_hex"] is None

    def broken(payload, owner=None):
        raise RuntimeError("tracker broke")

    bridge._profile_echo.note_echo = broken
    with caplog.at_level("ERROR", logger="tonal-daemon"):
        bridge._on_profile_echo_frame(board, _echo_frame(_basic(40.0)))  # must not raise
    assert "profile echo (0x1023) not recorded: tracker broke" in caplog.text


async def test_weight_only_writes_leave_nothing_to_compare(monkeypatch):
    """A controller without swolectl's messages takes a weight alone (the bring-up's minimum,
    the lifter's weight): its profile bytes aren't known, so no earlier confirmation stays."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    board = ProfileBoard("board", [])
    bridge = MotorBridge(_config(), controller=board)
    await bridge.initialize()
    try:
        _echo(bridge, _basic(MIN_LB))
        assert bridge.profile_echo_status()["state"] == "confirmed"
        messages = sys.modules["swolectl.messages"]
        monkeypatch.setitem(sys.modules, "swolectl.messages", None)  # its import fails
        await bridge.set_target_weight(30.0)
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown" and status["sent_hex"] is None
        monkeypatch.setitem(sys.modules, "swolectl.messages", messages)
        await bridge.set_target_weight(30.0)  # a profile again
        _echo(bridge, _basic(30.0))
        assert bridge.profile_echo_status()["state"] == "confirmed"
        monkeypatch.setitem(sys.modules, "swolectl.messages", None)
        await bridge.initialize()  # a re-init writes the minimum as a weight alone
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown" and status["sent_hex"] is None
    finally:
        await _stop_loop(bridge)


# --- a mode switch writes the minimum right after its opening disengage (tonal-dsx.146) ----------


def _switch_ble() -> SimpleNamespace:
    return SimpleNamespace(start=AsyncMock(), disconnect_all=AsyncMock(), _running=False)


def _su(finished=None) -> MagicMock:
    """An su command that exits 0, once the asyncio.Event ``finished`` is set (at once without
    one)."""
    proc = MagicMock()
    proc.returncode = 0

    async def communicate():
        if finished is not None:
            await finished.wait()
        return b"", b""

    proc.communicate = communicate
    return proc


async def _board_at_15_lb_on(monkeypatch, log: list):
    """A live link with the lifter's 15 lb on. The uncommanded-engage guard is kept out of it:
    only the switch acts on the board."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    board = ProfileBoard("board", log, held_lb=MIN_LB)
    bridge = MotorBridge(_config(), controller=board)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)
    await bridge.initialize()
    await bridge.set_target_weight(15.0)
    await bridge.enable_resistance()
    assert board.held.base_tenths_lb == 150 and board.telemetry.device_enabled
    return board, bridge


async def test_a_switch_to_custom_writes_the_minimum_right_after_its_opening_disengage(
    monkeypatch,
):
    """Build 18 on a Tonal V1 (12-18, DEPLOY-18 B3.1, tonal-dsx.146): Switch to Custom with
    15 lb on. A press the board's firmware latched on by itself during the switch engaged at
    15 lb, the profile the board still held: the switch wrote its minimum only at the
    bring-up, seconds later. It now writes the minimum right after its opening disengage,
    before the board's confirmation and the Stock teardown, so such a latch is at the minimum
    anywhere in the switch window."""
    log: list = []
    board, bridge = await _board_at_15_lb_on(monkeypatch, log)
    switcher = ModeSwitcher(bridge, _switch_ble(), "http://127.0.0.1:3000")
    teardown_done = asyncio.Event()
    teardown = AsyncMock(return_value=_su(teardown_done))
    mark = len(_writes(log, "board"))
    try:
        with patch("asyncio.create_subprocess_shell", teardown), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_su())
        ):
            switch = asyncio.ensure_future(switcher.switch_to_custom())
            try:
                assert await _wait_for(lambda: teardown.await_count == 1)  # in the teardown
                assert _writes(log, "board")[mark:] == [
                    "disable_resistance",
                    ("configure_resistance", MIN_LB),
                ]
                assert _is_minimum_standard(board.held)
                assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == (
                    MIN_LB,
                    "standard",
                    0,
                )
                assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
                board.press_handle()  # the firmware latches on by itself, no answer yet
                assert board.telemetry.applied_resistance_lb == MIN_LB  # not 15
                board._new_sample(latch_on=False)  # (a refused press's disengage: test_daemon)
            finally:
                teardown_done.set()
                res = await asyncio.wait_for(switch, 10.0)
        assert res == {"status": "success", "mode": "CUSTOM"}
        # The bring-up disengages and writes the same minimum again.
        assert _writes(log, "board")[mark + 2 :] == [
            "disable_resistance",
            ("configure_resistance", MIN_LB),
        ]
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_a_switch_to_stock_hands_over_a_board_that_holds_the_minimum(monkeypatch):
    """Switch to Stock with 15 lb on: the minimum goes out right after the opening disengage,
    before the port is released, so a press the firmware handles before the Stock app sends its
    own profile for a move engages at the minimum. The Stock handoff's later zero and
    confirmation still run, and the release follows them."""
    log: list = []
    board, bridge = await _board_at_15_lb_on(monkeypatch, log)
    switcher = ModeSwitcher(bridge, _switch_ble(), "http://127.0.0.1:3000")
    mark = len(_writes(log, "board"))
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_su())):
            res = await asyncio.wait_for(switcher.switch_to_stock(), 10.0)
        assert res["status"] == "success" and res["mode"] == "STOCK"
        writes = _writes(log, "board")[mark:]
        assert writes[:2] == ["disable_resistance", ("configure_resistance", MIN_LB)]
        assert writes[-1] == "close"
        assert writes.count(("configure_resistance", MIN_LB)) == 1  # the opening one only
        assert _is_minimum_standard(board.held)
        board.press_handle()
        assert board.telemetry.applied_resistance_lb == MIN_LB
    finally:
        await _stop_loop(bridge)


async def test_a_refused_switch_to_stock_leaves_the_record_matching_the_board(monkeypatch):
    """A switch that ends before any bring-up (here a Switch to Stock refused because the
    board's latch stays on) leaves the board at the minimum, and the target the daemon reports
    says so: a later engage, a handle press included, is at the minimum, never at a weight the
    record doesn't show."""
    log: list = []
    board, bridge = await _board_at_15_lb_on(monkeypatch, log)
    board.disable_takes_effect = False  # the board keeps reporting its latch on
    switcher = ModeSwitcher(bridge, _switch_ble(), "http://127.0.0.1:3000")
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_su())):
            res = await asyncio.wait_for(switcher.switch_to_stock(), 10.0)
        assert res["status"] == "error"
        assert "close" not in _writes(log, "board")  # the port was not released
        assert _is_minimum_standard(board.held)
        assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == (
            MIN_LB,
            "standard",
            0,
        )
        assert bridge.state == "FAULT" and bridge.weight_enabled is True  # possibly on
    finally:
        await _stop_loop(bridge)


async def test_the_switch_minimum_is_compared_with_the_boards_profile_echo(monkeypatch):
    """#372's echo tracking: the switch's minimum is the latest write, so /health
    profile_echo is unknown until its echo confirms it. A late echo of the lifter's weight is
    not a mismatch, and the bring-up's identical minimum afterwards is confirmed by its echo."""
    monkeypatch.setattr(motor_bridge_mod, "PROFILE_ECHO_LATE_SEC", 60.0)  # however slow the run
    _board, bridge = await _board_at_15_lb_on(monkeypatch, [])
    try:
        _echo(bridge, _basic(15.0))
        assert bridge.profile_echo_status()["state"] == "confirmed"
        assert await bridge.disengage_and_confirm(minimum_profile=True) is True
        status = bridge.profile_echo_status()
        assert status["state"] == "unknown" and status["sent_hex"] == _basic(MIN_LB).hex()
        _echo(bridge, _basic(15.0))  # late, for the earlier write
        assert bridge.profile_echo_status()["state"] == "unknown"
        _echo(bridge, _basic(MIN_LB))
        assert bridge.profile_echo_status()["state"] == "confirmed"
        await bridge.initialize()  # the switch to Custom's bring-up
        _echo(bridge, _basic(MIN_LB))
        assert bridge.profile_echo_status()["state"] == "confirmed"
    finally:
        await _stop_loop(bridge)


async def test_a_failed_switch_minimum_is_logged_and_the_switch_goes_on(monkeypatch, caplog):
    """Best effort: a profile write that fails is logged CRITICAL; the disengage was already
    sent, its confirmation still runs, and the target stays what the board was last known to
    hold."""
    log: list = []
    board, bridge = await _board_at_15_lb_on(monkeypatch, log)
    board.profile_error = ControllerError("profile write refused")
    try:
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            assert await bridge.disengage_and_confirm(minimum_profile=True) is True
        assert "minimum-weight profile could not be written" in caplog.text
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert bridge.target_weight_lb == 15.0 and board.held.base_tenths_lb == 150
    finally:
        await _stop_loop(bridge)


async def test_a_switch_cancelled_during_its_minimum_write_stays_possibly_on(monkeypatch):
    """Cancelled while the profile write runs (its worker thread can't be stopped): the switch
    waits for the write, and the bridge stays in FAULT with the weight counted possibly on,
    as for a cancelled disengage: nothing has confirmed the board off."""
    log: list = []
    board, bridge = await _board_at_15_lb_on(monkeypatch, log)
    writing = threading.Event()
    go_on = threading.Event()

    def stall():
        writing.set()
        go_on.wait(3.0)

    board.on_configure = stall
    try:
        task = asyncio.ensure_future(bridge.disengage_and_confirm(minimum_profile=True))
        assert await _wait_for(writing.is_set)
        task.cancel()
        await asyncio.sleep(0.05)
        assert not task.done()  # waits for the write in its worker thread
        go_on.set()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(task, 3.0)
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert bridge._switch_confirming_ctrl is None
    finally:
        go_on.set()
        await _stop_loop(bridge)


async def test_a_read_only_switch_writes_no_minimum(monkeypatch):
    """Read-only (allow_motor_commands False): swolectl refuses every motor command, so nothing
    is written, as before."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log, held_lb=15.0)
    bridge = MotorBridge(_config(allow_motor_commands=False), controller=board)
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _switch_ble(), "http://127.0.0.1:3000")
    mark = len(log)
    try:
        assert await switcher._disengage_before_switch("mode switch to Custom") is False
        assert [w for _, w in log[mark:]] == []
        assert board.held.base_tenths_lb == 150
    finally:
        await _stop_loop(bridge)


# --- an off-Tonal step (off_tonal_step) with the profile echo and FAULT recovery -------------------


def _capture_presses(monkeypatch, bridge: MotorBridge) -> list:
    """Point handle_ble_event at [bridge] and collect what it broadcasts."""
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    return broadcasts


async def _press(board: ProfileBoard) -> None:
    """A handle button-2 press: the board latches on by itself, then the daemon gets the event."""
    board.press_handle()
    await asyncio.wait_for(
        daemon_main.handle_ble_event({"type": "handle_event", "action": "toggle_weight", "source": "ble"}),
        5.0,
    )


@pytest.mark.parametrize("echo", ["confirmed", "mismatch"])
async def test_an_off_tonal_press_latches_the_lowest_weight_writes_no_profile_and_is_turned_off(
    monkeypatch, echo
):
    """The kiosk sends only the lowest weight on an off-Tonal step (#339), so the board's own
    engage on a handle press is at that weight. The daemon holds the press (OFF_TONAL_STEP) and
    turns that latch off, confirmed, without writing a profile: the profile echo (#372) of the
    lowest weight is left as it was. With a mismatched echo (the board may hold another profile,
    say 150 lb) the hold still refuses and turns off the press: the echo is report only, and the
    hold is the layer that doesn't depend on what the board holds."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "PROFILE_ECHO_LATE_SEC", 60.0)  # however slow the run
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the press's answer acts
    broadcasts = _capture_presses(monkeypatch, bridge)
    await bridge.initialize()
    try:
        await bridge.set_target_weight(40.0, "chains", 30)  # the Tonal step before
        bridge.set_off_tonal_step(True)  # the kiosk sets the hold before the off-Tonal load
        await bridge.set_target_weight(MIN_LB, "standard", 0, require_disengaged=True)
        assert _is_minimum_standard(board.held)
        _echo(bridge, _basic(MIN_LB) if echo == "confirmed" else _basic(STALE_LB))
        assert bridge.profile_echo_status()["state"] == echo
        sent_before = bridge.profile_echo_status()["sent_hex"]
        assert sent_before == _basic(MIN_LB).hex()

        mark = len(log)
        await _press(board)
        assert [b.get("reason") for b in broadcasts if b.get("type") == "safety_event"] == [
            "OFF_TONAL_STEP"
        ]
        assert broadcasts[-1]["type"] == "handle_event"
        # Only a disengage: no profile write, no enable.
        assert [w for w in _writes(log[mark:], "board")] == ["disable_resistance"]
        assert board.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        status = bridge.profile_echo_status()
        assert status["state"] == echo and status["sent_hex"] == sent_before
        assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == (
            MIN_LB,
            "standard",
            0,
        )
    finally:
        await _stop_loop(bridge)


async def test_fault_recovery_keeps_the_off_tonal_hold(monkeypatch):
    """Recover Motor (#327, clear_fault) on an off-Tonal step: the recovery's bring-up confirms
    the weight off and writes the minimum profile, and it doesn't touch the kiosk's off-Tonal
    hold (memory only, set by the kiosk): a press after it is still held and turned off, and
    nothing engages. The kiosk doesn't send the hold again after a recovery (its socket stayed
    up), so the hold must outlive it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log)
    bridge = MotorBridge(_config(), controller=board)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)
    broadcasts = _capture_presses(monkeypatch, bridge)
    await bridge.initialize()
    try:
        bridge.set_off_tonal_step(True)
        await bridge.set_target_weight(MIN_LB, "standard", 0, require_disengaged=True)
        bridge.state = "FAULT"  # e.g. an earlier disengage that wasn't confirmed
        bridge.weight_enabled = True

        mark = len(log)
        result = await bridge.clear_fault()
        assert result["recovered"] is True
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert _is_minimum_standard(board.held)
        assert "enable_resistance" not in _writes(log[mark:], "board")
        assert bridge.off_tonal_step_held is True
        assert bridge.accessory_expectation_state()["off_tonal_step"] is True

        mark = len(log)
        await _press(board)
        assert [b.get("reason") for b in broadcasts if b.get("type") == "safety_event"] == [
            "OFF_TONAL_STEP"
        ]
        assert _writes(log[mark:], "board") == ["disable_resistance"]
        assert board.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)
