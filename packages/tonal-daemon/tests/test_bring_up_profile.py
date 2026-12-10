"""Every hardware bring-up writes a minimum-weight profile to the motor board.

The board keeps the last resistance profile it was sent (by a daemon that crashed or was
restarted, or by the Stock app), and a handle button it handles in firmware engages with that
profile, until the uncommanded-engage guard disengages it after its grace period. The daemon
reports the configured minimum at startup, so the board must hold that minimum too.
"""

import asyncio
import threading
import time
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import pytest
from fastapi.testclient import TestClient

import src.main as daemon_main
import src.motor_bridge as motor_bridge_mod
from src.ble_handles import BLEHandleManager
from src.motor_bridge import DisengageNotConfirmedError, MotorBridge
from swolectl import ControllerError, SafetyError
from swolectl.messages import ResistanceMode, ResistanceProfile

MIN_LB = 5.0
STALE_LB = 150.0  # a profile some earlier owner of the board left on it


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
    """

    def __init__(self, name: str, log: list, *, held_lb: float = STALE_LB, latch_on: bool = False):
        self.name = name
        self.log = log
        self.held = ResistanceProfile.for_mode(held_lb, ResistanceMode.BASIC)
        self.configured_profile = None
        self.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
        self.profile_error = None  # an exception configure_resistance raises instead of writing
        self.disable_takes_effect = True
        self.on_configure = None  # called before a profile write is applied
        self.on_send_raw = None  # called on each raw write (the arm-sensor queries)
        self.read_only = False  # swolectl's SafetyPolicy refuses every motor command
        self.broken = False
        self.closed = False
        self.telemetry = self._sample(latch_on)
        self._lock = threading.Lock()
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
            self.telemetry = self._sample(on)

    def _stream(self) -> None:
        while not self._stop.wait(0.02):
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
        # A re-init that finds the weight off (recorded off, latch reading off) sends no
        # disengage; after Stock nobody knows, so it disengages first.
        expected = [("configure_resistance", MIN_LB)]
        if path == "stock_to_custom":
            expected.insert(0, "disable_resistance")
        assert _writes(log, name)[mark:] == expected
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
        assert board.telemetry.device_enabled is False  # never left engaged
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


async def test_reconnect_whose_profile_write_fails_closes_the_link_and_retries(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = ProfileBoard("old", log, held_lb=MIN_LB)
    refusing = ProfileBoard("refusing", log)
    refusing.profile_error = OSError(5, "write failed: [Errno 5] I/O error")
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


async def test_no_profile_is_written_when_the_latch_turns_on_before_the_write(monkeypatch):
    """The board confirmed off, then a handle press the firmware handles latched it on again
    (during the arm-sensor queries) before the profile was written: no write while it may be
    engaged, and the bring-up doesn't report the weight off."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    board = ProfileBoard("board", log, latch_on=True)
    board.on_send_raw = board.press_handle
    bridge = MotorBridge(_config(), controller=board)
    with pytest.raises(DisengageNotConfirmedError, match="latch reads on"):
        await bridge.initialize()
    try:
        assert _writes(log, "board") == ["disable_resistance"]
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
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
