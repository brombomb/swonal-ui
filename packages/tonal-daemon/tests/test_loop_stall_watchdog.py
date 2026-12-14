"""Tests for the event-loop stall watchdog (src.motor_bridge.LoopStallWatchdog).

Most tests inject a clock and run the watchdog's checks themselves (the `manual_checks` fixture
keeps its thread from checking on its own): advancing the clock and calling check() with no await
in between is a loop that did not tick for that long. One test blocks the real event loop and lets
the real thread catch it. os._exit is always patched (see the `exits` fixture and conftest.py).
"""

import asyncio
import logging
import os
import queue
import threading
import time
from types import SimpleNamespace

import pytest

import src.motor_bridge as motor_bridge_mod
from src.main import BASE_DIR
from src.mode_switcher import ModeSwitcher
from src.motor_bridge import (
    LOOP_STALL_EXIT_CODE,
    LOOP_STALL_PAUSE_MAX_SEC,
    LOOP_STALL_SUPERVISED_ENV,
    LOOP_STALL_SUPERVISOR_PID_ENV,
    LOOP_STALL_TIMEOUT_SEC,
    LoopStallWatchdog,
    MotorBridge,
    MaintenanceLockNotKeptError,
    MotorPortReleasedError,
)
from swolectl.controller import Controller, ControllerError, SafetyPolicy
from swolectl.frame import Frame
from swolectl.messages import MessageType, ResistanceState


def _config(mock_mode: bool = False, allow_motor_commands: bool = True) -> dict:
    return {
        "daemon": {"mock_mode": mock_mode, "watchdog_timeout_sec": 60.0},
        "serial": {
            "port": "/dev/ttyACM0",
            "expected_board": "501-0100_rev004",
            "expected_firmware": "5.2.18.0",
        },
        "safety": {"allow_motor_commands": allow_motor_commands},
    }


class _Clock:
    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now


_BOARDS: list = []


_OTHER_FRAME = SimpleNamespace(message_type=0x1025)
_MOTOR_FRAME = SimpleNamespace(message_type=motor_bridge_mod.MSG_MOTOR_TELEMETRY)


class _Board:
    """swolectl-like sync controller. A reader thread streams ~50 Hz motor samples, so a
    bring-up's disengage is confirmed: each is one read of 600 bytes issued with nothing waiting
    in the kernel buffer, recorded in the daemon's receive-order record (swonal_rx_order, see
    _RxOrder) as swolectl's transport and frame callback would, so the second sample after a
    disengage write returns is the first provably sent after it. `hold_bring_up` (a threading.Event) holds the handshake
    in its worker thread until set; break_link() stops the reader, as a USB link reset does."""

    def __init__(self, log: list, name: str = "board") -> None:
        self.log = log
        self.name = name
        self.broken = False
        self.closed = False
        self.hold_bring_up = None
        self.configured_profile = object()
        self.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
        self.telemetry = SimpleNamespace(
            left_cable_position=10.0,
            right_cable_position=10.0,
            left_cable_speed=0.0,
            right_cable_speed=0.0,
            applied_resistance_lb=0.0,
            rep_count=0,
            device_enabled=False,
        )
        self._sample_lock = threading.Lock()
        self.swonal_rx_order = motor_bridge_mod._RxOrder()
        self.swonal_rx_order.controller = self
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._stream, daemon=True)
        self._thread.start()
        _BOARDS.append(self)

    def _stream(self) -> None:
        while not self._stop.wait(0.02):
            self._new_sample()

    def _new_sample(self, **changes) -> None:
        with self._sample_lock:
            rx = self.swonal_rx_order
            rx.on_read_pending(rx.on_read_issue(), 0)
            rx.on_read_return(600)
            rx.on_frame(_OTHER_FRAME)  # e.g. electrical telemetry, decoded first
            self.telemetry = SimpleNamespace(**dict(vars(self.telemetry), **changes))
            rx.on_frame(_MOTOR_FRAME)

    @property
    def is_open(self) -> bool:
        return not self.closed

    def bring_up(self) -> None:
        self.log.append((self.name, "bring_up"))
        if self.hold_bring_up is not None:
            assert self.hold_bring_up.wait(5.0), "test never released the held handshake"

    def disable_resistance(self) -> None:
        self.log.append((self.name, "disable_resistance"))
        if self.broken:
            raise OSError(5, "write failed: [Errno 5] I/O error")
        self._new_sample(device_enabled=False, applied_resistance_lb=0.0)

    def break_link(self) -> None:
        self.broken = True
        self._stop.set()
        self._thread.join(timeout=1.0)

    def close(self) -> None:
        self.log.append((self.name, "close"))
        self.closed = True
        self._stop.set()


@pytest.fixture(autouse=True)
def _stop_boards():
    yield
    while _BOARDS:
        board = _BOARDS.pop()
        if board.hold_bring_up is not None:
            board.hold_bring_up.set()
        board._stop.set()
        board._thread.join(timeout=1.0)


@pytest.fixture
def exits(monkeypatch):
    """Records the watchdog's os._exit calls instead of ending the test run. conftest.py makes
    every test a daemon supervise-daemon.sh started, the only kind that exits on a stall."""
    record = SimpleNamespace(codes=[], fired=threading.Event())

    def fake_exit(code: int) -> None:
        record.codes.append(code)
        record.fired.set()

    monkeypatch.setattr(motor_bridge_mod.os, "_exit", fake_exit)
    return record


@pytest.fixture
def manual_checks(monkeypatch):
    """The watchdog thread starts but never checks: the test calls check() itself."""
    monkeypatch.setattr(LoopStallWatchdog, "_run", lambda self: None)


@pytest.fixture(autouse=True)
def hardware_mode_by_default(monkeypatch):
    """An exported MOCK_TONAL=true would override _config()'s hardware mode (the watchdog never
    arms in mock mode); test_never_armed_in_mock_mode asks for mock mode through its config."""
    monkeypatch.delenv("MOCK_TONAL", raising=False)


async def _wait_for(pred, timeout: float = 3.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return True
        await asyncio.sleep(0.02)
    return pred()


async def _live_bridge(
    board: _Board, clock=None, factory=None, read_lock_in_background: bool = False
) -> MotorBridge:
    """A hardware-mode bridge on `board`, its telemetry loop running and the watchdog armed."""
    bridge = MotorBridge(
        _config(),
        controller=board,
        controller_factory=factory,
        read_lock_in_background=read_lock_in_background,
    )
    if clock is not None:
        bridge._loop_stall._clock = clock
    await bridge.initialize()
    assert await _wait_for(lambda: bridge._loop_stall.armed), "the first tick did not arm it"
    return bridge


async def _started(config: dict) -> MotorBridge:
    """A bridge as the daemon builds it (on its event loop), once its startup read of the kept
    maintenance lock has answered."""
    bridge = MotorBridge(config, read_lock_in_background=True)
    await asyncio.wait_for(bridge._maintenance_lock_restored.wait(), timeout=10.0)
    return bridge


def _forget(watchdog: LoopStallWatchdog) -> None:
    """Test cleanup: disarm, forgetting a stall first if the watchdog fired (its os._exit faked
    here), since disarm() refuses by design after one."""
    with watchdog._lock:
        watchdog._fired = False
    assert watchdog.disarm()


async def _release(bridge: MotorBridge) -> None:
    """Test cleanup: release_port() after _forget() (release_port() refuses after a fire)."""
    _forget(bridge._loop_stall)
    await bridge.release_port()


async def test_no_tick_for_the_timeout_sends_weight_off_and_exits(manual_checks, exits, caplog):
    clock = _Clock()
    log: list = []
    bridge = await _live_bridge(_Board(log), clock)
    watchdog = bridge._loop_stall
    try:
        mark = len(log)
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            clock.now += LOOP_STALL_TIMEOUT_SEC  # exactly the limit: not yet a stall
            assert watchdog.check() is False
            clock.now += 0.1
            assert watchdog.check() is True
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
        assert log[mark:] == [("board", "disable_resistance")]
        critical = [r.getMessage() for r in caplog.records if r.levelname == "CRITICAL"]
        assert len(critical) == 1
        assert critical[0].startswith("Hardware telemetry loop STALLED (no tick for 10.1 s)")
        assert "Sending a last-resort WEIGHT OFF (best effort" in critical[0]
        assert "then exiting with status 70" in critical[0]
        assert watchdog.check() is False  # it fires once
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
    finally:
        await _release(bridge)


async def test_a_blocked_event_loop_is_caught_by_the_watchdog_thread(monkeypatch, exits):
    """No injected clock or manual checks: the real thread, while the event loop is blocked."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STALL_TIMEOUT_SEC", 2.0)
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STALL_CHECK_INTERVAL_SEC", 0.05)
    log: list = []
    bridge = await _live_bridge(_Board(log))
    try:
        await asyncio.sleep(0.5)  # ticking: nothing fires
        assert exits.codes == []
        mark = len(log)
        # A blocking wait on the event loop's own thread, as a hung callback would do: the
        # telemetry loop can't tick until it returns.
        assert exits.fired.wait(6.0), "the watchdog thread did not fire"
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
        assert log[mark:] == [("board", "disable_resistance")]
    finally:
        await _release(bridge)


async def test_normal_ticks_never_fire(manual_checks, exits):
    clock = _Clock()
    bridge = await _live_bridge(_Board([]), clock)
    watchdog = bridge._loop_stall
    try:
        for _ in range(60):  # 30 s of clock, far past the timeout, with the loop ticking
            clock.now += 0.5
            now = clock.now
            assert await _wait_for(lambda now=now: watchdog._last_real_tick == now)  # ticked
            assert watchdog.check() is False
        assert watchdog.armed
        assert exits.codes == []
    finally:
        await _release(bridge)


def _loop_stop_waiting(bridge: MotorBridge) -> bool:
    """A telemetry-loop cutoff's WEIGHT OFF is in flight (see MotorBridge._dispatch_loop_stop())."""
    task = bridge._loop_stop_task
    return task is not None and not task.done()


async def test_a_failsafe_weight_off_waiting_for_the_write_lock_never_fires(
    manual_checks, exits, monkeypatch
):
    """The loop's cutoffs (the telemetry-loop fail-safe here) run their WEIGHT OFF as a task
    beside the loop: while it waits for _cmd_lock (held here, as an enable write would), the loop
    keeps ticking, so the watchdog sees no stall however long the wait. Awaited inline, the loop
    would stop ticking."""
    monkeypatch.setattr(motor_bridge_mod, "TELEMETRY_LOOP_FAULT_SEC", 0.1)
    # Real time, not the injected clock: a slow run must not cancel the WEIGHT OFF as stuck.
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 1000.0)
    clock = _Clock()
    log: list = []
    board = _Board(log)
    bridge = await _live_bridge(board, clock)
    watchdog = bridge._loop_stall
    try:
        mark = len(log)
        await bridge._cmd_lock.acquire()
        try:
            # Every frame build now fails, with the latch reading on: the fail-safe sends WEIGHT OFF.
            board._new_sample(left_cable_position=None, device_enabled=True)
            assert await _wait_for(lambda: _loop_stop_waiting(bridge))
            stop = bridge._loop_stop_task
            for _ in range(30):  # 15 s of clock, past the timeout, with the WEIGHT OFF waiting
                clock.now += 0.5
                now = clock.now
                assert await _wait_for(lambda now=now: watchdog._last_real_tick == now)  # ticked
                assert watchdog.check() is False
            assert bridge._loop_stop_task is stop and not stop.done()  # waiting all along
            assert log[mark:] == []
        finally:
            bridge._cmd_lock.release()
        assert await _wait_for(lambda: ("board", "disable_resistance") in log[mark:])
        assert await _wait_for(stop.done)
        assert exits.codes == []
        assert bridge.state == "FAULT"
    finally:
        board._new_sample(left_cable_position=10.0, device_enabled=False)
        await _release(bridge)


async def test_a_weight_off_in_flight_never_hides_a_stalled_loop(manual_checks, exits, monkeypatch):
    """A cutoff's WEIGHT OFF waiting for _cmd_lock beside the loop is no tick: a loop that stops
    ticking meanwhile is a stall, and the last-resort WEIGHT OFF goes out without that lock."""
    monkeypatch.setattr(motor_bridge_mod, "TELEMETRY_LOOP_FAULT_SEC", 0.1)
    # Real time, not the injected clock: a slow run must not cancel the WEIGHT OFF as stuck.
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 1000.0)
    clock = _Clock()
    log: list = []
    board = _Board(log)
    bridge = await _live_bridge(board, clock)
    watchdog = bridge._loop_stall
    try:
        mark = len(log)
        await bridge._cmd_lock.acquire()
        try:
            board._new_sample(left_cable_position=None, device_enabled=True)
            assert await _wait_for(lambda: _loop_stop_waiting(bridge))
            # No await from here on: the loop doesn't tick, with the WEIGHT OFF still waiting.
            clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
            assert watchdog.check() is True
            assert exits.codes == [LOOP_STALL_EXIT_CODE]
            assert log[mark:] == [("board", "disable_resistance")]  # the last-resort one
            assert _loop_stop_waiting(bridge)
        finally:
            bridge._cmd_lock.release()
    finally:
        board._new_sample(left_cable_position=10.0, device_enabled=False)
        await _release(bridge)


async def test_never_armed_in_mock_mode(manual_checks, exits):
    clock = _Clock()
    bridge = MotorBridge(_config(mock_mode=True))
    bridge._loop_stall._clock = clock
    await bridge.initialize()
    try:
        await asyncio.sleep(0.2)
        bridge._loop_stall.tick()  # not even a tick arms it
        assert not bridge._loop_stall.armed
        clock.now += 1000.0
        assert bridge._loop_stall.check() is False
        assert exits.codes == []
    finally:
        await _release(bridge)


async def test_disarmed_while_released_and_rearmed_on_reacquire_without_a_false_fire(
    manual_checks, exits
):
    clock = _Clock()
    log: list = []
    second = _Board(log, "second")
    bridge = await _live_bridge(_Board(log, "first"), clock, factory=lambda port: second)
    watchdog = bridge._loop_stall
    await bridge.release_port()  # Stock mode: telemetry loop stopped, port closed
    assert bridge.state == "STOCK_MODE"
    assert not watchdog.armed
    clock.now += 1000.0
    assert watchdog.check() is False

    await bridge.initialize()  # Stock -> Custom: new controller, new telemetry loop
    try:
        assert await _wait_for(lambda: watchdog.armed)
        # Armed from the new loop's first tick, not from the tick 1000 s ago.
        assert watchdog.check() is False
        mark = len(log)
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert watchdog.check() is True
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
        assert log[mark:] == [("second", "disable_resistance")]
    finally:
        await _release(bridge)


async def test_not_armed_during_the_startup_bring_up(manual_checks, exits):
    """The daemon's first bring-up runs before the telemetry loop exists."""
    clock = _Clock()
    board = _Board([])
    board.hold_bring_up = threading.Event()
    bridge = MotorBridge(_config(), controller=board)
    bridge._loop_stall._clock = clock
    startup = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(lambda: ("board", "bring_up") in board.log)
        clock.now += 1000.0
        assert not bridge._loop_stall.armed
        assert bridge._loop_stall.check() is False
    finally:
        board.hold_bring_up.set()
        await startup
    try:
        assert await _wait_for(lambda: bridge._loop_stall.armed)
        assert bridge._loop_stall.check() is False
        assert exits.codes == []
    finally:
        await _release(bridge)


async def test_a_reinit_bring_up_never_pauses_it(manual_checks, exits):
    """A re-init (/api/mode/custom while in Custom mode) holds _cmd_lock through its handshake,
    but the loop never waits for it (its cutoffs' WEIGHT OFF runs beside it), so it is no pause:
    a loop that stops ticking during one is a stall after the usual LOOP_STALL_TIMEOUT_SEC."""
    clock = _Clock()
    board = _Board([])
    bridge = await _live_bridge(board, clock)
    watchdog = bridge._loop_stall
    board.hold_bring_up = threading.Event()
    reinit = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(lambda: board.log.count(("board", "bring_up")) == 2)
        assert watchdog._pauses == []
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1  # no await from here on: the loop doesn't tick
        assert watchdog.check() is True
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
    finally:
        board.hold_bring_up.set()
        await reinit
        await _release(bridge)


class _SteppedBoard(_Board):
    """While `stepping`, each swolectl call a bring-up makes (the handshake, the disengage write,
    each arm-sensor query) blocks in its worker thread until the test releases it."""

    def __init__(self, log: list) -> None:
        super().__init__(log)
        self.stepping = False
        self.steps: "queue.Queue" = queue.Queue()
        self.held: list = []

    def _step(self, name: str) -> None:
        if not self.stepping:
            return
        done = threading.Event()
        self.held.append(done)
        self.steps.put((name, done))
        assert done.wait(10.0), "test never released " + name

    def bring_up(self) -> None:
        super().bring_up()
        self._step("bring_up")

    def disable_resistance(self) -> None:
        self._step("disable_resistance")
        super().disable_resistance()

    def send_raw(self, *_args, **_kwargs) -> None:
        self._step("send_raw")


async def test_a_reinit_whose_every_step_takes_its_longest_never_fires(manual_checks, exits):
    """With no pause, a re-init must leave the loop ticking however long its steps take. Each
    swolectl call runs in a worker thread and is held here for its worst-case bound: swolectl's
    bring_up() waits up to 4 x 3 s for frames and makes 6 writes of up to 1 s each; the disengage
    write, up to 1 s (plus LINK_DISENGAGE_CONFIRM_SEC, though that wait for the board polls on
    the event loop); each arm-sensor query, up to 1 s. The watchdog's clock runs on in half-second
    ticks through each one, far past LOOP_STALL_TIMEOUT_SEC in all, and never fires."""
    longest = {
        "bring_up": 4 * 3.0 + 6 * 1.0,
        "disable_resistance": 1.0 + motor_bridge_mod.LINK_DISENGAGE_CONFIRM_SEC,
        "send_raw": 1.0,
    }
    clock = _Clock()
    board = _SteppedBoard([])
    bridge = await _live_bridge(board, clock)
    watchdog = bridge._loop_stall
    bridge.weight_enabled = True  # possibly on: the re-init sends its own disengage first
    board.stepping = True
    reinit = asyncio.ensure_future(bridge.initialize())
    steps = []
    try:
        while not reinit.done():
            try:
                name, done = board.steps.get_nowait()
            except queue.Empty:
                await asyncio.sleep(0.01)
                continue
            steps.append(name)
            for _ in range(int(longest[name] / 0.5)):
                clock.now += 0.5
                now = clock.now
                assert await _wait_for(lambda now=now: watchdog._last_real_tick == now)  # ticked
                assert watchdog._pauses == []
                assert watchdog.check() is False
            done.set()
        await reinit
        assert steps[:2] == ["bring_up", "disable_resistance"]
        assert steps[2:] and set(steps[2:]) == {"send_raw"}  # the arm-sensor queries
        assert sum(longest[name] for name in steps) > 2 * LOOP_STALL_TIMEOUT_SEC
        assert exits.codes == []
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        board.stepping = False
        for done in board.held:
            done.set()
        if not reinit.done():
            reinit.cancel()
        await asyncio.gather(reinit, return_exceptions=True)
        await _release(bridge)


async def test_a_reconnect_pauses_it_without_a_false_fire(manual_checks, exits, monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    clock = _Clock()
    log: list = []
    first = _Board(log, "first")
    second = _Board(log, "second")
    second.hold_bring_up = threading.Event()
    bridge = await _live_bridge(first, clock, factory=lambda port: second)
    watchdog = bridge._loop_stall
    try:
        first.break_link()
        # The loop's reconnect is held in its handshake: the loop can't tick meanwhile.
        assert await _wait_for(lambda: ("second", "bring_up") in log)
        clock.now += 30.0
        assert watchdog.check() is False
        second.hold_bring_up.set()
        assert await _wait_for(lambda: not bridge._link_lost and bridge.state == "IDLE_WEIGHT_OFF")
        assert watchdog.armed
        assert watchdog.check() is False
        assert exits.codes == []
    finally:
        await _release(bridge)


class _StuckCloseBoard(_Board):
    """close() blocks until released, as swolectl's does when its own disable waits behind a
    write stuck in its write lock."""

    def __init__(self, log: list, name: str = "board") -> None:
        super().__init__(log, name)
        self.release_close = threading.Event()

    def close(self) -> None:
        self.log.append((self.name, "close_blocked"))
        assert self.release_close.wait(10.0), "test never released the stuck close"
        super().close()


async def test_a_reconnect_stuck_closing_the_old_port_ends_in_an_exit(
    manual_checks, exits, monkeypatch
):
    """A reconnect whose close of the dead port never returns (see #240's _supervise_loop_stop())
    keeps the loop from ticking; once its pause has run LOOP_STALL_PAUSE_MAX_SEC the daemon exits,
    so the supervisor restarts it. No last-resort WEIGHT OFF: the reconnect has let go of the
    controller (and on the real board it would wait behind the stuck write anyway)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    clock = _Clock()
    log: list = []
    first = _StuckCloseBoard(log, "first")
    bridge = await _live_bridge(first, clock, factory=lambda port: _Board(log, "second"))
    watchdog = bridge._loop_stall
    try:
        first.break_link()
        assert await _wait_for(lambda: ("first", "close_blocked") in log)
        assert bridge._controller is None
        mark = len(log)
        # No await from here on: the loop is stuck in the reconnect's close.
        clock.now += LOOP_STALL_PAUSE_MAX_SEC  # paused that long: still covered
        assert watchdog.check() is False
        clock.now += 0.1
        assert watchdog.check() is True
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
        assert log[mark:] == []  # no controller: no last-resort WEIGHT OFF
    finally:
        first.release_close.set()
        await _release(bridge)


async def test_leaving_a_pause_restarts_the_timeout(manual_checks, exits):
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config()), clock=clock)
    watchdog.tick()  # armed by this task
    with watchdog.pause():
        clock.now += 30.0
        assert watchdog.check() is False
    assert watchdog.check() is False  # no tick for 30 s, but the pause just ended
    clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
    assert watchdog.check() is True
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


async def test_a_ticking_loop_never_fires_during_a_long_pause(manual_checks, exits):
    """Another task's bring-up can outlast the pause limit while the loop keeps ticking (e.g. a
    re-init on a live link, whose WEIGHT OFF goes past the lock): that is no stall. Once the loop
    stops ticking too, it is."""
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config()), clock=clock)
    watchdog.tick()  # this test's task is the armed "loop"
    entered = asyncio.Event()
    leave = asyncio.Event()

    async def other_task() -> None:
        with watchdog.pause():
            entered.set()
            await leave.wait()

    other = asyncio.ensure_future(other_task())
    try:
        await entered.wait()
        for _ in range(20):  # 100 s of clock, far past the pause limit, ticking every 5 s
            clock.now += 5.0
            assert watchdog.check() is False
            watchdog.tick()
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert watchdog.check() is True
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
    finally:
        leave.set()
        await other
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


async def test_a_loop_task_that_ends_without_release_port_stays_armed(
    manual_checks, exits, monkeypatch, caplog
):
    """E.g. a CancelledError from an inner await ends the loop: its cutoffs no longer run."""
    clock = _Clock()
    bridge = await _live_bridge(_Board([]), clock)
    watchdog = bridge._loop_stall

    async def cancelled_inside() -> bool:
        raise asyncio.CancelledError()

    try:
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            monkeypatch.setattr(bridge, "_check_watchdog", cancelled_inside)
            assert await _wait_for(lambda: bridge._loop_task.done())
            await asyncio.sleep(0)  # let the task's done callbacks run
        assert watchdog.armed
        ended = "Hardware telemetry loop ended without release_port() (cancelled)"
        assert any(r.getMessage().startswith(ended) for r in caplog.records)
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert watchdog.check() is True
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
    finally:
        await _release(bridge)


async def test_the_exit_happens_even_if_its_worker_threads_cannot_start(
    manual_checks, exits, monkeypatch
):
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config(), controller=_Board([])), clock=clock)
    watchdog.tick()
    monkeypatch.setattr(motor_bridge_mod, "threading", SimpleNamespace(Thread=_NoThreads))
    clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
    assert watchdog.check() is True
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


async def test_the_exit_happens_even_if_a_thread_cannot_be_made(manual_checks, exits, monkeypatch):
    """Not even a Thread object can be made: no worker runs, the exit still happens."""
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config(), controller=_Board([])), clock=clock)
    watchdog.tick()
    monkeypatch.setattr(motor_bridge_mod, "threading", SimpleNamespace(Thread=_no_thread))
    clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
    assert watchdog.check() is True
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


async def test_the_exit_happens_even_if_its_deadline_cannot_be_set(
    manual_checks, exits, monkeypatch
):
    """Guards the finally in _fire(): an error nothing else catches still ends in the exit."""
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config(), controller=_Board([])), clock=clock)
    watchdog.tick()
    clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1

    def broken_clock() -> float:
        raise RuntimeError("clock gone")

    monkeypatch.setattr(motor_bridge_mod, "time", SimpleNamespace(monotonic=broken_clock))
    with pytest.raises(RuntimeError, match="clock gone"):
        watchdog.check()  # on the Tonal os._exit doesn't return; the fake here does
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


async def test_a_loop_task_that_returns_is_reported_as_returned(manual_checks, exits, caplog):
    watchdog = LoopStallWatchdog(MotorBridge(_config()))

    async def one_tick() -> None:
        watchdog.tick()

    with caplog.at_level("CRITICAL", logger="tonal-daemon"):
        await asyncio.ensure_future(one_tick())
        await asyncio.sleep(0)  # let the task's done callbacks run
    ended = "Hardware telemetry loop ended without release_port() (returned)"
    assert any(r.getMessage().startswith(ended) for r in caplog.records)
    watchdog.disarm()


async def test_the_stall_is_logged_even_if_the_weight_off_thread_cannot_start(
    manual_checks, exits, monkeypatch, caplog
):
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config(), controller=_Board([])), clock=clock)
    watchdog.tick()
    monkeypatch.setattr(motor_bridge_mod, "threading", SimpleNamespace(Thread=_NoWeightOffThread))
    clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
    with caplog.at_level("CRITICAL", logger="tonal-daemon"):
        assert watchdog.check() is True
        for thread in threading.enumerate():  # don't count on the exit's grace time
            if thread.name == "swonal-stall-log":
                thread.join(timeout=5.0)
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    critical = [r.getMessage() for r in caplog.records if r.levelname == "CRITICAL"]
    assert len(critical) == 1
    assert "Sending a last-resort WEIGHT OFF" not in critical[0]
    assert (
        "The last-resort WEIGHT OFF's thread could not start (can't start new thread): "
        "no WEIGHT OFF sent." in critical[0]
    )
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


def test_the_thread_stops_once_its_event_loop_is_closed(monkeypatch, exits):
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STALL_CHECK_INTERVAL_SEC", 0.01)
    watchdog = LoopStallWatchdog(MotorBridge(_config()))
    loop = asyncio.new_event_loop()
    loop.close()
    watchdog._event_loop = loop
    watchdog._last_tick = 0.0  # armed long ago: would fire, but the loop is gone
    thread = threading.Thread(target=watchdog._run, daemon=True)
    watchdog._thread = thread
    thread.start()
    thread.join(timeout=2.0)
    assert not thread.is_alive()
    assert watchdog._thread is None  # a tick on a new event loop starts a new thread
    assert exits.codes == []


async def test_a_pause_longer_than_its_limit_is_a_stall(manual_checks, exits):
    """A bring-up that never ends (e.g. the event loop blocked during it) is caught too."""
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config()), clock=clock)
    watchdog.tick()
    with watchdog.pause():
        clock.now += LOOP_STALL_PAUSE_MAX_SEC
        assert watchdog.check() is False
        with watchdog.pause():  # a newer pause doesn't extend the older one
            clock.now += 0.1
            assert watchdog.check() is True
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


class _NoThreads(threading.Thread):
    """A Thread that can't start, as under thread exhaustion. Patched into the watchdog's module
    only (threading itself is left alone)."""

    def start(self) -> None:
        raise RuntimeError("can't start new thread")


class _UnreadableBoard(_Board):
    """A controller whose is_open raises, as a serial property on a half-closed port might."""

    @property
    def is_open(self) -> bool:
        raise OSError("port gone")


def _no_thread(**_kwargs):
    """A Thread that can't even be made, as under memory exhaustion."""
    raise MemoryError()


class _NoWeightOffThread(threading.Thread):
    """Only the last-resort WEIGHT OFF's worker thread can't start."""

    def start(self) -> None:
        if self.name == "swonal-stall-weight-off":
            raise RuntimeError("can't start new thread")
        super().start()


class _Transport:
    def __init__(self) -> None:
        self.writes: list = []

    def write(self, data: bytes) -> int:
        self.writes.append(data)
        return len(data)

    def close(self) -> None:
        pass


async def test_the_weight_off_attempt_never_blocks_the_exit_when_the_write_lock_is_held(
    manual_checks, exits, monkeypatch
):
    """The daemon's swolectl Controller, its write lock held as by a write the stalled loop is
    stuck in: the watchdog still exits within its grace time, and its disengage goes out once
    the lock is free."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STALL_EXIT_GRACE_SEC", 0.3)
    clock = _Clock()
    transport = _Transport()
    ctrl = _gated_controller(transport)  # the daemon's controller, its write lock re-entrant
    watchdog = LoopStallWatchdog(MotorBridge(_config(), controller=ctrl), clock=clock)
    watchdog.tick()
    assert ctrl._write_lock.acquire(timeout=1.0)
    try:
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        result: list = []
        checker = threading.Thread(target=lambda: result.append(watchdog.check()), daemon=True)
        started = time.monotonic()
        checker.start()
        checker.join(timeout=0.3 + 2.0)  # bounded: a check that blocks fails here, not hangs
        assert not checker.is_alive(), "the watchdog's exit waited for the held write lock"
        assert time.monotonic() - started < 0.3 + 1.5
        assert result == [True]
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
        assert transport.writes == []
    finally:
        ctrl._write_lock.release()
    assert await _wait_for(lambda: len(transport.writes) == 1)
    frame = Frame.decode(transport.writes[0])
    assert frame.message_type == MessageType.RESISTANCE_TOGGLE
    assert int.from_bytes(frame.payload[:2], "little") == ResistanceState.DISABLED
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


@pytest.mark.parametrize(
    "case", ["read_only", "no_controller", "not_open", "lookup_fails", "write_fails"]
)
async def test_the_exit_goes_ahead_without_a_weight_off(manual_checks, exits, case, caplog):
    clock = _Clock()
    log: list = []
    board = _Board(log)
    if case == "write_fails":
        board.broken = True
    if case == "not_open":
        board.closed = True  # e.g. a reconnect's new controller before its bring-up opened it
    if case == "lookup_fails":
        board = _UnreadableBoard(log)
    bridge = MotorBridge(
        _config(allow_motor_commands=case != "read_only"),
        controller=None if case == "no_controller" else board,
    )
    watchdog = LoopStallWatchdog(bridge, clock=clock)
    watchdog.tick()
    clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
    with caplog.at_level("WARNING", logger="tonal-daemon"):
        assert watchdog.check() is True
        for thread in threading.enumerate():  # don't count on the exit's grace time
            if thread.name in ("swonal-stall-weight-off", "swonal-stall-log"):
                thread.join(timeout=5.0)
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    critical = [r.getMessage() for r in caplog.records if r.levelname == "CRITICAL"]
    assert len(critical) == 1
    warnings = [r.getMessage() for r in caplog.records if r.levelname == "WARNING"]
    if case == "write_fails":
        assert "Sending a last-resort WEIGHT OFF" in critical[0]
        assert log == [("board", "disable_resistance")]
        assert warnings == [
            "Loop-stall last-resort WEIGHT OFF failed: [Errno 5] write failed: [Errno 5] I/O error"
        ]
    else:
        # Nothing to send on, or (read-only) swolectl would refuse it: nothing is tried.
        reason = {
            "read_only": "Read-only link (swolectl refuses every motor command)",
            "no_controller": "No motor controller",
            "not_open": "The motor controller is not open",
            "lookup_fails": "Could not look up the motor controller's disengage (port gone)",
        }[case]
        assert "%s: no WEIGHT OFF sent." % reason in critical[0]
        assert log == []
        assert warnings == []
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


async def test_a_loop_weight_off_waiting_behind_a_bring_up_never_stops_the_ticks(
    manual_checks, exits, monkeypatch
):
    """When the loop's WEIGHT OFF can't go past a bring-up's _cmd_lock (see
    _can_preempt_bring_up()), it waits for the lock beside the loop (see _dispatch_loop_stop()):
    the loop keeps ticking meanwhile, so it needs no pause to cover it."""
    clock = _Clock()
    board = _Board([])
    bridge = await _live_bridge(board, clock)
    watchdog = bridge._loop_stall
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 1000.0)  # real time (see above)
    board.hold_bring_up = threading.Event()
    reinit = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(lambda: board.log.count(("board", "bring_up")) == 2)
        monkeypatch.setattr(bridge, "_can_preempt_bring_up", lambda: False)
        bridge.weight_enabled = True
        bridge.watchdog_timeout_sec = 0.0  # the heartbeat watchdog's WEIGHT OFF on the next tick
        # The loop's next tick sends that WEIGHT OFF, which waits for _cmd_lock.
        assert await _wait_for(lambda: bool(bridge._cmd_lock._waiters))
        assert _loop_stop_waiting(bridge)
        # 80 s of clock, past the pause's limit and the 70 s bound: check() would fire unless
        # the loop ticked.
        for _ in range(40):
            clock.now += 2.0
            now = clock.now
            assert await _wait_for(lambda now=now: watchdog._last_real_tick == now)  # ticked
            assert watchdog.check() is False
        assert _loop_stop_waiting(bridge)
    finally:
        board.hold_bring_up.set()
        await reinit
    try:
        assert await _wait_for(lambda: not bridge.weight_enabled)  # its WEIGHT OFF went out
        assert exits.codes == []
    finally:
        await _release(bridge)


@pytest.mark.parametrize("fails", ["start", "make"])
async def test_a_watchdog_thread_that_cannot_start_never_ends_the_loop(
    manual_checks, exits, monkeypatch, caplog, fails
):
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config()), clock=clock)
    thread = _NoThreads if fails == "start" else _no_thread
    monkeypatch.setattr(motor_bridge_mod, "threading", SimpleNamespace(Thread=thread))
    with caplog.at_level("ERROR", logger="tonal-daemon"):
        for _ in range(30):  # a second of ticks: no exception into the telemetry loop
            watchdog.tick()
            clock.now += 0.033
    assert watchdog.armed
    assert watchdog._thread is None
    failed = [r for r in caplog.records if "thread could not start" in r.getMessage()]
    assert len(failed) == 1  # retried every LOOP_STALL_TIMEOUT_SEC, not every tick
    monkeypatch.setattr(motor_bridge_mod, "threading", threading)
    watchdog.tick()
    assert watchdog._thread is None  # not yet
    clock.now += LOOP_STALL_TIMEOUT_SEC
    watchdog.tick()
    assert watchdog._thread is not None
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


async def test_back_to_back_pauses_cannot_put_the_exit_off_for_ever(manual_checks, exits):
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config()), clock=clock)
    watchdog.tick()
    for _ in range(7):  # 63 s of pauses, each ending (and restarting the timeout) after 9 s
        with watchdog.pause():
            clock.now += 9.0
            assert watchdog.check() is False
    with watchdog.pause():
        clock.now += LOOP_STALL_PAUSE_MAX_SEC + LOOP_STALL_TIMEOUT_SEC - 63.0
        assert watchdog.check() is False  # exactly 70 s without a tick of the loop's own
        clock.now += 0.1
        assert watchdog.check() is True
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    _forget(watchdog)  # this test's task is no telemetry loop: don't log its end


def test_the_stall_timeout_exceeds_the_heartbeat_watchdog():
    default = MotorBridge({"daemon": {"mock_mode": True}}).watchdog_timeout_sec
    assert LOOP_STALL_TIMEOUT_SEC > default
    assert LOOP_STALL_EXIT_CODE not in (0, 1, 2, 3)  # 3: uvicorn's "Application startup failed"
    assert 0 < LOOP_STALL_EXIT_CODE < 128  # above 128 the supervisor reports a signal


def test_the_stall_timeout_exceeds_the_example_configs_heartbeat_watchdog():
    yaml = pytest.importorskip("yaml")  # a dependency on Python 3.10+ only (pyproject.toml)
    with open(BASE_DIR / "config.example.yaml", encoding="utf-8") as f:
        example = yaml.safe_load(f)
    assert LOOP_STALL_TIMEOUT_SEC > float(example["daemon"]["watchdog_timeout_sec"])


def _gated_controller(transport=None):
    """The production controller (swolectl's, gated by _stall_gated()), open on a fake transport
    without a reader thread, with a 20 lb target configured."""
    ctrl = motor_bridge_mod._stall_gated(Controller)(
        port="/dev/null",
        safety=SafetyPolicy(allow_motor_commands=True, allow_unverified_firmware=True),
    )
    ctrl._transport = transport or _Transport()
    # Re-entrant, or the gate's _send() would deadlock on swolectl's: fail here, don't hang.
    assert ctrl._write_lock.acquire(timeout=0.5)
    try:
        assert ctrl._write_lock.acquire(timeout=0.5), "the gated write lock is not re-entrant"
        ctrl._write_lock.release()
    finally:
        ctrl._write_lock.release()
    ctrl.set_resistance(20.0)
    ctrl._transport.writes.clear()
    return ctrl


def _toggles(writes: list) -> list:
    """The frames written, as (message type, resistance state or None)."""
    frames = [Frame.decode(data) for data in writes]
    return [
        (
            f.message_type,
            int.from_bytes(f.payload[:2], "little")
            if f.message_type == MessageType.RESISTANCE_TOGGLE
            else None,
        )
        for f in frames
    ]


def test_the_daemons_controllers_are_gated():
    ctrl = MotorBridge(_config())._make_controller("/dev/null")  # not opened
    assert isinstance(ctrl, Controller)
    assert type(ctrl) is motor_bridge_mod._stall_gated(Controller)


def test_once_the_exit_is_committed_only_weight_off_frames_are_written():
    ctrl = _gated_controller()
    ctrl.enable_resistance()  # before the commit: written
    motor_bridge_mod._STALL_EXIT_COMMITTED.set()
    try:
        with pytest.raises(ControllerError, match="only WEIGHT OFF"):
            ctrl.enable_resistance()
        with pytest.raises(ControllerError, match="only WEIGHT OFF"):
            ctrl.set_resistance(30.0)
        ctrl.disable_resistance()
    finally:
        motor_bridge_mod._STALL_EXIT_COMMITTED.clear()  # set by hand: no watchdog committed
    assert _toggles(ctrl._transport.writes) == [
        (MessageType.RESISTANCE_TOGGLE, ResistanceState.ENABLED),
        (MessageType.RESISTANCE_TOGGLE, ResistanceState.DISABLED),
    ]


class _CountingLock:
    """An RLock that counts the threads waiting for it."""

    def __init__(self) -> None:
        self._lock = threading.RLock()
        self._count = threading.Lock()
        self.waiting = 0

    def acquire(self, blocking: bool = True, timeout: float = -1) -> bool:
        with self._count:
            self.waiting += 1
        try:
            return self._lock.acquire(blocking, timeout)
        finally:
            with self._count:
                self.waiting -= 1

    def release(self) -> None:
        self._lock.release()

    def __enter__(self) -> "_CountingLock":
        self.acquire()
        return self

    def __exit__(self, *_exc) -> None:
        self.release()


class _HeldTransport(_Transport):
    """Its first write blocks until `release` is set, as a write in progress."""

    def __init__(self) -> None:
        super().__init__()
        self.hold = False
        self.entered = threading.Event()
        self.release = threading.Event()

    def write(self, data: bytes) -> int:
        if self.hold:
            self.hold = False
            self.entered.set()
            assert self.release.wait(5.0)
        return super().write(data)


async def test_a_write_in_progress_goes_out_before_the_weight_off_and_a_later_one_never(
    manual_checks, exits, monkeypatch
):
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STALL_EXIT_GRACE_SEC", 3.0)
    transport = _HeldTransport()
    ctrl = _gated_controller(transport)
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config(), controller=ctrl), clock=clock)
    watchdog.tick()
    lock = ctrl._write_lock = _CountingLock()
    transport.hold = True
    in_progress = threading.Thread(target=ctrl.set_resistance, args=(25.0,), daemon=True)
    in_progress.start()
    assert transport.entered.wait(2.0)  # a new target is being written, holding the write lock
    dropped: list = []

    def enable() -> None:
        try:
            ctrl.enable_resistance()  # e.g. an enable already handed to a worker thread
        except ControllerError as exc:
            dropped.append(exc)

    try:
        early_enable = threading.Thread(target=enable, daemon=True)
        early_enable.start()  # waits for the write lock from before the commit
        assert await _wait_for(lambda: lock.waiting == 1)
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        checker = threading.Thread(target=watchdog.check, daemon=True)
        checker.start()
        assert await _wait_for(motor_bridge_mod._STALL_EXIT_COMMITTED.is_set)
        late_enable = threading.Thread(target=enable, daemon=True)
        late_enable.start()
    finally:
        transport.release.set()
    for thread in (in_progress, early_enable, checker, late_enable):
        thread.join(timeout=5.0)
        assert not thread.is_alive()
    for thread in threading.enumerate():  # the WEIGHT OFF's worker: don't count on the grace
        if thread.name == "swonal-stall-weight-off":
            thread.join(timeout=5.0)
    assert exits.codes == [LOOP_STALL_EXIT_CODE]
    assert _toggles(transport.writes) == [
        (MessageType.RESISTANCE_PROFILE, None),  # the write in progress finished first
        (MessageType.RESISTANCE_TOGGLE, ResistanceState.DISABLED),
    ]
    assert len(dropped) == 2 and all("only WEIGHT OFF" in str(exc) for exc in dropped)
    assert watchdog.disarm() is False  # fired: refuses
    _forget(watchdog)


async def test_once_the_exit_is_committed_release_port_keeps_the_port(manual_checks, exits):
    clock = _Clock()
    log: list = []
    board = _Board(log)
    bridge = await _live_bridge(board, clock)
    try:
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert bridge._loop_stall.check() is True
        mark = len(log)  # the watchdog's own WEIGHT OFF is before this
        with pytest.raises(RuntimeError, match="motor port is not released"):
            await bridge.release_port()
        assert ("board", "disable_resistance") in log[mark:]  # release_port()'s, before refusing
        assert not board.closed
        assert bridge._controller is board
        assert not bridge._loop_task.done()
        assert bridge.state != "STOCK_MODE"
    finally:
        await _release(bridge)


async def test_a_release_refused_after_a_failed_weight_off_leaves_the_weight_possibly_on(
    manual_checks, exits
):
    clock = _Clock()
    board = _Board([])
    bridge = await _live_bridge(board, clock)
    try:
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert bridge._loop_stall.check() is True
        bridge.weight_enabled = False  # recorded off; the release's own WEIGHT OFF then fails
        board.broken = True  # the disengage before the release fails
        with pytest.raises(RuntimeError, match="motor port is not released"):
            await bridge.release_port()
        assert bridge.weight_enabled is True
        assert bridge.state == "FAULT"
    finally:
        board.broken = False
        await _release(bridge)


async def test_a_release_refused_on_a_lost_link_leaves_the_weight_possibly_on(manual_checks, exits):
    """The release's disengage is refused before any write (the link is lost), so only the
    release's own rule counts the weight possibly on: a refused release applies it too."""
    clock = _Clock()
    board = _Board([])
    bridge = await _live_bridge(board, clock)
    try:
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert bridge._loop_stall.check() is True
        bridge.weight_enabled = False
        bridge._link_lost = True
        with pytest.raises(RuntimeError, match="motor port is not released"):
            await bridge.release_port()
        assert bridge.weight_enabled is True
        assert bridge.state == "FAULT"
    finally:
        bridge._link_lost = False
        await _release(bridge)


async def test_once_the_exit_is_committed_the_switch_to_stock_stops(
    manual_checks, exits, monkeypatch
):
    clock = _Clock()
    board = _Board([])
    bridge = await _live_bridge(board, clock)
    launched: list = []

    async def shell(cmd, **_kwargs):
        launched.append(cmd)
        raise AssertionError("the Stock app must not be launched")

    monkeypatch.setattr("src.mode_switcher.asyncio.create_subprocess_shell", shell)
    ble = SimpleNamespace(disconnect_all=lambda: asyncio.sleep(0))
    switcher = ModeSwitcher(bridge, ble, "http://127.0.0.1:3000")
    try:
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert bridge._loop_stall.check() is True
        res = await switcher.switch_to_stock()
        assert res["status"] == "error"
        assert "telemetry-loop stall" in res["message"]
        assert launched == []
        assert not board.closed
    finally:
        await _release(bridge)


async def test_a_watchdog_disarmed_first_never_commits(manual_checks, exits):
    """The other order: release_port() disarms before a check sees the stall."""
    clock = _Clock()
    board = _Board([])
    bridge = await _live_bridge(board, clock)
    await bridge.release_port()
    assert board.closed
    clock.now += LOOP_STALL_PAUSE_MAX_SEC + LOOP_STALL_TIMEOUT_SEC + 1.0
    assert bridge._loop_stall.check() is False
    assert not motor_bridge_mod._STALL_EXIT_COMMITTED.is_set()
    assert exits.codes == []


async def test_a_release_stuck_closing_the_port_ends_in_an_exit(manual_checks, exits, caplog):
    """release_port()'s close can block behind a hung stop's disengage write (swolectl's close
    sends its own disable under the write lock the stuck worker holds). The loop is stopped by
    then, so the watchdog must stay armed through the close: paused like a reconnect, then the
    stall exit (and no Stock launch: the release fails)."""
    clock = _Clock()
    log: list = []
    board = _StuckCloseBoard(log)
    bridge = await _live_bridge(board, clock)
    watchdog = bridge._loop_stall
    release = asyncio.ensure_future(bridge.release_port())
    try:
        assert await _wait_for(lambda: ("board", "close_blocked") in log)
        assert bridge._loop_task is None  # the loop is stopped: no more ticks
        assert watchdog.armed
        assert "ended without release_port()" not in caplog.text
        mark = len(log)
        clock.now += LOOP_STALL_PAUSE_MAX_SEC  # paused that long: still covered
        assert watchdog.check() is False
        clock.now += 0.1
        assert watchdog.check() is True
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
        # The close hasn't returned, so the controller is still there: the last resort is tried
        # (on the real board it waits behind the stuck write too).
        assert await _wait_for(lambda: ("board", "disable_resistance") in log[mark:])
        board.release_close.set()
        with pytest.raises(RuntimeError, match="telemetry-loop stall during the motor release"):
            await release
        assert bridge.state != "STOCK_MODE"
    finally:
        board.release_close.set()
        if not release.done():
            await asyncio.wait([release], timeout=5.0)
        _forget(watchdog)
        await _release(bridge)


class _HangingOffBoard(_Board):
    """disable_resistance() blocks once `hang` is set, until `release_off` is (a write stuck inside
    swolectl)."""

    def __init__(self, log: list, name: str = "board") -> None:
        super().__init__(log, name)
        self.hang = threading.Event()
        self.release_off = threading.Event()

    def disable_resistance(self) -> None:
        if self.hang.is_set():
            self.log.append((self.name, "disable_resistance_blocked"))
            assert self.release_off.wait(10.0), "test never released the stuck write"
        super().disable_resistance()


async def test_a_release_whose_own_weight_off_hangs_ends_in_an_exit(
    manual_checks, exits, monkeypatch
):
    """The release's own disengage hangs while the loop still ticks: #240's supervision declares
    the link lost once that write is DISENGAGE_WRITE_STUCK_SEC old, the loop's reconnect then
    waits (paused) behind the release's _cmd_lock, and the watchdog ends a supervised daemon once
    that pause has run out. The release then refuses: no Stock launch."""
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 0.3)
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    clock = _Clock()
    log: list = []
    board = _HangingOffBoard(log)
    bridge = await _live_bridge(board, clock, factory=lambda port: _Board(log, "second"))
    watchdog = bridge._loop_stall
    board.hang.set()
    release = asyncio.ensure_future(bridge.release_port())
    try:
        assert await _wait_for(lambda: ("board", "disable_resistance_blocked") in log)
        assert await _wait_for(lambda: bridge._link_lost)  # the hung write, by its age
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert await _wait_for(lambda: bool(watchdog._pauses))  # the reconnect, behind the lock
        assert not release.done()
        clock.now += LOOP_STALL_PAUSE_MAX_SEC  # paused that long: still covered
        assert watchdog.check() is False
        clock.now += 0.1
        assert watchdog.check() is True
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
        board.release_off.set()
        with pytest.raises(RuntimeError, match="motor port is not released"):
            await asyncio.wait_for(release, timeout=5.0)
        assert bridge.state != "STOCK_MODE"
        assert bridge.weight_enabled is True
    finally:
        board.release_off.set()
        if not release.done():
            await asyncio.wait([release], timeout=5.0)
        _forget(watchdog)
        await _release(bridge)


class _Stalls(logging.Handler):
    """Collects the watchdog's STALLED lines; with `blocked` set, emit() waits for it to clear."""

    def __init__(self) -> None:
        super().__init__(logging.CRITICAL)
        self.lines: list = []
        self.blocked = threading.Event()
        self.unblocked = threading.Event()
        self.unblocked.set()

    def emit(self, record: logging.LogRecord) -> None:
        if "STALLED" in record.getMessage():
            self.blocked.set()  # a log write is in progress
            self.unblocked.wait(10.0)
            self.lines.append(record.getMessage())


@pytest.fixture
def stalls():
    handler = _Stalls()
    target = logging.getLogger("tonal-daemon.motor")
    target.addHandler(handler)
    yield handler
    handler.unblocked.set()
    target.removeHandler(handler)


async def test_an_unsupervised_daemon_only_logs_and_keeps_running(
    manual_checks, exits, monkeypatch, stalls
):
    """Started without supervise-daemon.sh, nothing would restart it: no motor command, no
    commit, no exit. It runs on as it would without the watchdog."""
    monkeypatch.delenv(LOOP_STALL_SUPERVISED_ENV)
    clock = _Clock()
    log: list = []
    board = _Board(log)
    bridge = await _live_bridge(board, clock)
    watchdog = bridge._loop_stall
    mark = len(log)  # after the bring-up's own disengage
    try:
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert watchdog.check() is True

        def logged(n):  # the line written and its thread gone, so the next alarm can log
            return len(stalls.lines) == n and not watchdog._log_worker.is_alive()

        def wait_still_stalled(n):  # on the event loop's own thread: the loop can't tick
            deadline = time.monotonic() + 3.0
            while not logged(n) and time.monotonic() < deadline:
                time.sleep(0.01)
            return logged(n)

        assert wait_still_stalled(1)
        assert watchdog.check() is False  # still stalled, but once per timeout, not every check
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert watchdog.check() is True  # still stalled: again
        assert wait_still_stalled(2)
        assert exits.codes == []
        assert not motor_bridge_mod._STALL_EXIT_COMMITTED.is_set()
        assert ("board", "disable_resistance") not in log[mark:]  # the motor is left alone
        why = "Not exiting, as nothing would restart this daemon: SWONAL_SUPERVISED=1 is not set"
        assert all(why in m for m in stalls.lines)
        assert all("No WEIGHT OFF is sent from here" in m for m in stalls.lines)
        # The loop ticks again: its cutoffs run, the watch goes on.
        clock.now += 1.0
        assert await _wait_for(lambda: watchdog._last_real_tick == clock.now)
        assert watchdog.armed
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert watchdog.check() is True  # a new stall alarms at once
        assert await _wait_for(lambda: len(stalls.lines) == 3)
    finally:
        await bridge.release_port()  # never refused: nothing was committed
    assert board.closed


async def test_a_blocked_log_sink_never_piles_up_log_threads(
    manual_checks, exits, monkeypatch, stalls
):
    monkeypatch.delenv(LOOP_STALL_SUPERVISED_ENV)
    clock = _Clock()
    watchdog = LoopStallWatchdog(MotorBridge(_config(), controller=_Board([])), clock=clock)
    watchdog.tick()
    before = set(threading.enumerate())  # other tests' leftovers don't count
    stalls.unblocked.clear()  # the log write hangs
    try:
        for _ in range(3):
            clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
            assert watchdog.check() is True
        assert stalls.blocked.wait(2.0)
        logging_threads = [
            t for t in threading.enumerate() if t.name == "swonal-stall-log" and t not in before
        ]
        assert logging_threads == [watchdog._log_worker]  # the later alarms were skipped
    finally:
        stalls.unblocked.set()
    assert await _wait_for(lambda: not watchdog._log_worker.is_alive())
    assert len(stalls.lines) == 1
    clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
    assert watchdog.check() is True  # the sink is free again: logging resumes
    assert await _wait_for(lambda: len(stalls.lines) == 2)
    assert exits.codes == []
    _forget(watchdog)


def test_only_a_daemon_its_supervisor_would_restart_exits(monkeypatch):
    blocker = LoopStallWatchdog.restart_blocker
    assert blocker() is None  # conftest.py: as supervise-daemon.sh starts it
    monkeypatch.setenv(LOOP_STALL_SUPERVISOR_PID_ENV, str(os.getppid() + 1))
    assert "no longer its parent" in blocker()  # an orphan: its supervisor was killed
    monkeypatch.delenv(LOOP_STALL_SUPERVISOR_PID_ENV)
    assert "no longer its parent" in blocker()
    monkeypatch.setenv(LOOP_STALL_SUPERVISOR_PID_ENV, "\u00b2")  # a digit, not a decimal
    assert "no longer its parent" in blocker()
    monkeypatch.setenv(LOOP_STALL_SUPERVISOR_PID_ENV, str(os.getppid()))
    monkeypatch.setenv(LOOP_STALL_SUPERVISED_ENV, "0")
    assert "not set" in blocker()


async def test_an_orphaned_daemon_alarms_instead_of_exiting(
    manual_checks, exits, monkeypatch, stalls
):
    monkeypatch.setenv(LOOP_STALL_SUPERVISOR_PID_ENV, str(os.getppid() + 1))
    clock = _Clock()
    log: list = []
    board = _Board(log)
    bridge = await _live_bridge(board, clock)
    mark = len(log)
    try:
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert bridge._loop_stall.check() is True
        assert await _wait_for(lambda: len(stalls.lines) == 1)
        assert "is no longer its parent" in stalls.lines[0]
        assert exits.codes == []
        assert not motor_bridge_mod._STALL_EXIT_COMMITTED.is_set()
        assert ("board", "disable_resistance") not in log[mark:]
    finally:
        await bridge.release_port()
    assert board.closed


async def test_an_unsupervised_watchdog_thread_keeps_watching(monkeypatch, exits, stalls):
    """The real thread: it alarms again while the loop stays stalled, and after it recovers and
    stalls again; it never exits, and never sends a motor command."""
    monkeypatch.delenv(LOOP_STALL_SUPERVISED_ENV)
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STALL_TIMEOUT_SEC", 0.5)
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STALL_CHECK_INTERVAL_SEC", 0.05)
    log: list = []
    bridge = await _live_bridge(_Board(log))

    def block_until(n):  # on the event loop's own thread, as a hung callback would
        deadline = time.monotonic() + 6.0
        while len(stalls.lines) < n and time.monotonic() < deadline:
            time.sleep(0.02)
        return len(stalls.lines) >= n

    mark = len(log)
    try:
        assert block_until(2), "no repeated alarm while stalled"
        resumed = time.monotonic()
        assert await _wait_for(lambda: bridge._loop_stall._last_real_tick >= resumed)  # ticking
        # Every line from the first stall written (none comes while the loop ticks), then count:
        # the second stall has to add one of its own.
        assert await _wait_for(lambda: not bridge._loop_stall._log_worker.is_alive())
        first_stall = len(stalls.lines)
        assert block_until(first_stall + 1), "no alarm on a second stall"
        assert exits.codes == []
        assert ("board", "disable_resistance") not in log[mark:]
        assert bridge._loop_stall._thread.is_alive()
    finally:
        await bridge.release_port()


# The maintenance lock across a daemon restart. The kiosk's app updater acquires it once, so a
# supervised stall exit (or any restart) mid-update must not hand it a daemon that starts unlocked.


async def test_a_maintenance_lock_held_through_a_stall_exit_holds_in_the_restarted_daemon(
    manual_checks, exits
):
    clock = _Clock()
    bridge = await _live_bridge(_Board([]), clock)
    try:
        lock = await bridge.set_maintenance_lock(True)
        assert lock["maintenance_locked"] is True and lock["persisted"] is True
        clock.now += LOOP_STALL_TIMEOUT_SEC + 0.1
        assert bridge._loop_stall.check() is True
        assert await _wait_for(exits.fired.is_set)
        assert exits.codes == [LOOP_STALL_EXIT_CODE]
    finally:
        await _release(bridge)
    successor = await _started(_config())  # the supervisor's restart: same lock file
    assert successor.maintenance_locked is True
    with pytest.raises(RuntimeError, match="maintenance lock active"):
        await successor._enable_resistance_unlocked()


async def test_releasing_the_maintenance_lock_removes_the_kept_one():
    await (await _started(_config())).set_maintenance_lock(True)
    successor = await _started(_config())
    path = successor._maintenance_lock_path
    assert successor.maintenance_locked is True and path.exists()
    released = await successor.set_maintenance_lock(False)
    assert released["maintenance_locked"] is False and released["persisted"] is True
    assert not path.exists()
    assert (await _started(_config())).maintenance_locked is False


async def test_a_kept_maintenance_lock_lapses_but_a_live_one_does_not():
    live = await _started(_config())
    await live.set_maintenance_lock(True)
    successor = await _started(_config())
    path = successor._maintenance_lock_path
    assert successor._maintenance_lock_active()
    left = successor._maintenance_lock_until - time.monotonic()
    assert 0 < left <= motor_bridge_mod.MAINTENANCE_LOCK_KEEP_SEC  # the kept deadline
    successor._maintenance_lock_until = time.monotonic() - 0.001  # its deadline passed
    removals = []
    save = successor._save_maintenance_lock

    def in_a_worker(locked):
        removals.append(threading.current_thread() is threading.main_thread())
        return save(locked)

    successor._save_maintenance_lock = in_a_worker
    assert not successor._maintenance_lock_active()  # kept: lapsed, and released
    assert successor.maintenance_locked is False
    assert await _wait_for(lambda: not path.exists())
    assert removals == [False]  # removed in a worker thread, not on the event loop
    assert live._maintenance_lock_until is None  # acquired in its own process: no deadline
    assert live._maintenance_lock_active()


async def test_a_daemon_started_after_the_kept_lock_lapsed_starts_unlocked():
    path = (await _started(_config()))._maintenance_lock_path
    path.write_text(
        '{"boot_id": null, "until_monotonic": %r}' % (time.monotonic() - 1.0), encoding="utf-8"
    )
    later = await _started(_config())
    assert later.maintenance_locked is False
    assert not path.exists()


async def test_an_acquire_whose_weight_off_fails_still_keeps_the_lock(monkeypatch):
    """The acquire is not acknowledged (REST 503), but the lock holds, in this daemon and in a
    restarted one: the file is written whatever the WEIGHT OFF did."""
    bridge = await _started(_config())
    bridge.weight_enabled = True

    async def port_released(*_args, **_kwargs):
        raise MotorPortReleasedError("Stock mode")

    monkeypatch.setattr(bridge, "_disable_resistance_unlocked", port_released)
    with pytest.raises(MotorPortReleasedError):
        await bridge.set_maintenance_lock(True)
    assert bridge.maintenance_locked is True and bridge._maintenance_lock_path.exists()
    assert (await _started(_config())).maintenance_locked is True


async def test_an_acquire_whose_weight_off_write_fails_keeps_the_lock_and_the_weight_on():
    """A live link whose disengage write fails: the acquire is not acknowledged, the weight is
    counted as possibly on (FAULT), and the lock is still kept for a restarted daemon."""
    board = _Board([])
    bridge = await _live_bridge(board)
    try:
        bridge.weight_enabled = False  # recorded off: the acquire's WEIGHT OFF still goes out
        board.broken = True
        with pytest.raises(OSError, match="I/O error"):
            await bridge.set_maintenance_lock(True)
        assert bridge.weight_enabled is True and bridge.state == "FAULT"
        assert bridge.maintenance_locked is True and bridge._maintenance_lock_path.exists()
        assert (await _started(_config())).maintenance_locked is True
    finally:
        board.broken = False
        await _release(bridge)


def _unwritable_lock_config(tmp_path) -> dict:
    config = _config()
    blocker = tmp_path / "not-a-dir"
    blocker.write_text("", encoding="utf-8")
    config["daemon"]["maintenance_lock_path"] = str(blocker / "lock.json")
    return config


async def test_an_acquire_whose_lock_file_cannot_be_written_is_not_acknowledged(tmp_path):
    """A restart would lose the lock, so the acquire answers an error (REST 503: the kiosk's
    updater aborts and releases it), but it holds in this daemon meanwhile."""
    bridge = MotorBridge(_unwritable_lock_config(tmp_path))
    with pytest.raises(MaintenanceLockNotKeptError):
        await bridge.set_maintenance_lock(True)
    assert bridge._maintenance_lock_active()  # held in memory


async def test_a_release_whose_lock_file_cannot_be_removed_is_still_released(tmp_path):
    """Fails locked (a known limit): the release is acknowledged, and only a restarted daemon
    would find the kept lock, until it lapses."""
    bridge = MotorBridge(_unwritable_lock_config(tmp_path))
    bridge.maintenance_locked = True
    calls = []

    def no_removal(locked):
        calls.append(locked)
        return False

    bridge._save_maintenance_lock = no_removal
    released = await bridge.set_maintenance_lock(False)
    assert calls == [False]
    assert released["maintenance_locked"] is False and released["persisted"] is False
    assert not bridge._maintenance_lock_active()


def _slow_lock_writes(bridge: MotorBridge) -> threading.Event:
    """Make the first lock-file write block until the returned event is set (at most 5 s).
    go.timed_out records a wait that ran out: only a write that blocks the event loop (so the
    test can't set the event) does."""
    real = bridge._save_maintenance_lock
    go = threading.Event()
    started = threading.Event()
    calls = []
    timed_out = []

    def slow(locked):
        calls.append(locked)
        if len(calls) == 1:
            started.set()
            if not go.wait(5.0):
                timed_out.append(True)
        return real(locked)

    bridge._save_maintenance_lock = slow
    go.started = started
    go.calls = calls
    go.timed_out = timed_out
    return go


async def test_a_slow_lock_file_write_never_delays_a_weight_off(manual_checks, exits):
    """The file is written after the acquire's WEIGHT OFF, off the event loop and outside the
    command lock: a WEIGHT OFF asked for while it is slow goes out at once, and the telemetry
    loop keeps ticking."""
    clock = _Clock()
    board = _Board([])
    bridge = await _live_bridge(board, clock)
    go = _slow_lock_writes(bridge)
    ticks = []
    tick = bridge._loop_stall.tick

    def counted_tick():
        ticks.append(1)
        tick()

    bridge._loop_stall.tick = counted_tick
    try:
        acquire = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(go.started.is_set)
        assert not acquire.done()  # its answer waits for the file
        mark = len(board.log)
        seen = len(ticks)
        # Well under the blocked write's 5 s: only a write that holds _cmd_lock or the loop
        # runs past it.
        await asyncio.wait_for(bridge.disable_resistance(), timeout=3.0)
        assert (board.name, "disable_resistance") in board.log[mark:]
        assert await _wait_for(lambda: len(ticks) > seen + 2, timeout=3.0)
        go.set()
        lock = await asyncio.wait_for(acquire, timeout=3.0)
        assert lock["persisted"] is True and bridge._maintenance_lock_path.exists()
        assert go.timed_out == []  # the write never held up the event loop
    finally:
        go.set()
        await _release(bridge)


def _lock_waiters(bridge: MotorBridge) -> int:
    """Lock-file writes queued on _lock_persist_lock (asyncio.Lock keeps its waiters there)."""
    return len(bridge._lock_persist_lock._waiters or ())


async def test_an_acquire_a_release_supersedes_before_its_answer_is_not_acknowledged():
    """Two acquires and a release queue behind a slow write: the second acquire's write runs
    after the release and removes the file, and the first one's lock is released before its
    answer. Neither acquire is acknowledged; the release is, and the file ends removed."""
    bridge = await _started(_config())
    path = bridge._maintenance_lock_path
    go = _slow_lock_writes(bridge)
    try:
        first = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(go.started.is_set)
        second = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(lambda: _lock_waiters(bridge) == 1)
        release = asyncio.ensure_future(bridge.set_maintenance_lock(False))
        assert await _wait_for(lambda: _lock_waiters(bridge) == 2)
        go.set()
        released = await asyncio.wait_for(release, timeout=3.0)
        for acquire in (first, second):
            with pytest.raises(MaintenanceLockNotKeptError, match="released before it was saved"):
                await asyncio.wait_for(acquire, timeout=3.0)
    finally:
        go.set()
    assert released["maintenance_locked"] is False and released["persisted"] is True
    assert go.calls == [True, False, False]
    assert not path.exists() and bridge.maintenance_locked is False


async def test_an_acquire_overtaken_by_a_release_and_a_new_acquire_is_not_acknowledged():
    """The lock is held again when the first acquire answers, but it was released in between
    (the weight could have been engaged then): only the later acquire is acknowledged."""
    bridge = await _started(_config())
    path = bridge._maintenance_lock_path
    go = _slow_lock_writes(bridge)
    try:
        first = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(go.started.is_set)
        release = asyncio.ensure_future(bridge.set_maintenance_lock(False))
        assert await _wait_for(lambda: _lock_waiters(bridge) == 1)
        again = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(lambda: _lock_waiters(bridge) == 2)
        go.set()
        await asyncio.wait_for(release, timeout=3.0)
        lock = await asyncio.wait_for(again, timeout=3.0)
        with pytest.raises(MaintenanceLockNotKeptError, match="released before it was saved"):
            await asyncio.wait_for(first, timeout=3.0)
    finally:
        go.set()
    assert lock["maintenance_locked"] is True and lock["persisted"] is True
    assert path.exists() and bridge.maintenance_locked is True


async def test_an_empty_lock_path_keeps_the_lock_in_the_default_file_on_hardware():
    config = _config()
    config["daemon"]["maintenance_lock_path"] = "  "
    bridge = await _started(config)
    assert bridge._maintenance_lock_path == (await _started(_config()))._maintenance_lock_path
    lock = await bridge.set_maintenance_lock(True)
    assert lock["persisted"] is True and bridge._maintenance_lock_path.exists()
    mock = _config(mock_mode=True)
    mock["daemon"]["maintenance_lock_path"] = ""
    assert (await _started(mock))._maintenance_lock_path is None  # mock mode: no file, as before
    assert (await (await _started(mock)).set_maintenance_lock(True))["persisted"] is None


async def test_a_hardware_acquire_with_no_lock_file_is_not_acknowledged():
    bridge = await _started(_config())
    bridge._maintenance_lock_path = None  # cannot happen from the config; refused all the same
    with pytest.raises(MaintenanceLockNotKeptError, match="could not be kept"):
        await bridge.set_maintenance_lock(True)
    assert bridge._maintenance_lock_active()


async def test_a_cancelled_lock_file_write_still_holds_off_the_next_one():
    """Cancelling a write (only the event loop's shutdown does) can't stop its worker thread, so
    the next write still waits for it: a release's removal can't land before a late rename."""
    bridge = await _started(_config())
    path = bridge._maintenance_lock_path
    go = _slow_lock_writes(bridge)
    try:
        acquire = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(go.started.is_set)
        next(iter(bridge._lock_persist_tasks)).cancel()
        release = asyncio.ensure_future(bridge.set_maintenance_lock(False))
        # The release's write reaches _lock_persist_lock and waits there (or, if the cancel let
        # go of that lock, runs at once and shows up in go.calls).
        assert await _wait_for(
            lambda: _lock_waiters(bridge) == 1 or len(go.calls) > 1
        )
        assert go.calls == [True]  # it can't take the lock while the cancelled write runs
        assert _lock_waiters(bridge) == 1 and bridge._lock_persist_lock.locked()
        go.set()
        await asyncio.wait_for(release, timeout=3.0)
        with pytest.raises(asyncio.CancelledError):
            await acquire
    finally:
        go.set()
    assert go.calls == [True, False]
    assert not path.exists()


async def test_a_lock_file_that_keeps_failing_warns_once(tmp_path, caplog):
    """A kiosk keeper re-acquiring every second on a full disk must not flood the log."""
    bridge = MotorBridge(_unwritable_lock_config(tmp_path))
    with caplog.at_level(logging.DEBUG, logger=motor_bridge_mod.logger.name):
        for _ in range(3):
            with pytest.raises(MaintenanceLockNotKeptError):
                await bridge.set_maintenance_lock(True)
    kept = [r for r in caplog.records if "Could not keep the maintenance lock" in r.getMessage()]
    assert [r.levelno for r in kept] == [logging.WARNING, logging.DEBUG, logging.DEBUG]


async def test_a_late_lock_file_write_never_brings_back_a_released_lock():
    """An acquire's write still running when the lock is released: the release's removal runs
    after it, so the file ends removed and a restarted daemon starts unlocked. The acquire,
    released before its answer, is not acknowledged."""
    bridge = await _started(_config())
    path = bridge._maintenance_lock_path
    go = _slow_lock_writes(bridge)
    try:
        acquire = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(go.started.is_set)
        release = asyncio.ensure_future(bridge.set_maintenance_lock(False))
        assert await _wait_for(lambda: bridge.maintenance_locked is False)
        go.set()
        await asyncio.wait_for(release, timeout=3.0)
        with pytest.raises(MaintenanceLockNotKeptError, match="released before it was saved"):
            await asyncio.wait_for(acquire, timeout=3.0)
    finally:
        go.set()
    assert go.calls == [True, False]  # in the order asked for
    assert go.timed_out == []
    assert not path.exists()
    assert (await _started(_config())).maintenance_locked is False


async def test_a_kept_maintenance_lock_never_outlives_a_reboot(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "_boot_id", lambda: "boot-a")
    await (await _started(_config())).set_maintenance_lock(True)
    assert (await _started(_config())).maintenance_locked is True  # same boot
    monkeypatch.setattr(motor_bridge_mod, "_boot_id", lambda: None)
    assert (await _started(_config())).maintenance_locked is True  # can't tell: stays locked
    monkeypatch.setattr(motor_bridge_mod, "_boot_id", lambda: "boot-b")
    after_reboot = await _started(_config())
    assert after_reboot.maintenance_locked is False
    assert not after_reboot._maintenance_lock_path.exists()


async def test_an_unreadable_kept_maintenance_lock_holds_for_the_keep_period():
    bridge = await _started(_config())
    bridge._maintenance_lock_path.write_text("{not json", encoding="utf-8")
    successor = await _started(_config())
    assert successor.maintenance_locked is True
    left = successor._maintenance_lock_until - time.monotonic()
    assert 0 < left <= motor_bridge_mod.MAINTENANCE_LOCK_KEEP_SEC
    acquired = await successor.set_maintenance_lock(True)  # a client takes it over: no deadline
    assert acquired["persisted"] is True and successor._maintenance_lock_until is None


def test_a_kept_deadline_far_ahead_is_capped_at_the_keep_period(monkeypatch):
    """time.monotonic() restarts at a reboot: a deadline from an earlier boot whose id can't be
    told may lie far ahead. It never holds more than MAINTENANCE_LOCK_KEEP_SEC from startup."""
    monkeypatch.setattr(motor_bridge_mod, "_boot_id", lambda: None)
    path = MotorBridge(_config())._maintenance_lock_path
    path.write_text(
        '{"boot_id": null, "until_monotonic": %r}' % (time.monotonic() + 1e6), encoding="utf-8"
    )
    successor = MotorBridge(_config())
    assert successor.maintenance_locked is True
    left = successor._maintenance_lock_until - time.monotonic()
    assert 0 < left <= motor_bridge_mod.MAINTENANCE_LOCK_KEEP_SEC


def test_mock_mode_keeps_no_maintenance_lock_file():
    assert MotorBridge(_config(mock_mode=True))._maintenance_lock_path is None


def _held_lock_read(monkeypatch) -> threading.Event:
    """Make the startup read of the kept maintenance lock (in its worker thread) block until the
    returned event is set (at most 30 s), then read as usual."""
    real = MotorBridge._load_maintenance_lock
    go = threading.Event()

    def held(self, now):
        go.wait(30.0)
        return real(self, now)

    monkeypatch.setattr(MotorBridge, "_load_maintenance_lock", held)
    return go


async def test_a_stalled_lock_read_never_delays_the_startup_weight_off(
    manual_checks, exits, monkeypatch
):
    """The daemon starts locked while the kept lock is read: the motor is brought up and
    disengaged, and the watchdog armed, with the read still stalled. One that doesn't answer in
    time leaves the lock held for the keep period; the late answer changes nothing."""
    monkeypatch.setattr(motor_bridge_mod, "MAINTENANCE_LOCK_RESTORE_TIMEOUT_SEC", 0.2)
    go = _held_lock_read(monkeypatch)
    board = _Board([])
    bridge = None
    try:
        bridge = await _live_bridge(board, _Clock(), read_lock_in_background=True)
        assert (board.name, "disable_resistance") in board.log
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert bridge.maintenance_locked is True and not go.is_set()
        await asyncio.wait_for(bridge._maintenance_lock_restored.wait(), timeout=3.0)
        # Timed out: held, as if unreadable.
        with pytest.raises(RuntimeError, match="maintenance lock active"):
            await asyncio.wait_for(bridge.enable_resistance(), timeout=3.0)
        left = bridge._maintenance_lock_until - time.monotonic()
        assert motor_bridge_mod.MAINTENANCE_LOCK_KEEP_SEC - 5 < left
        assert bridge._lock_persist_lock.locked()  # later writes wait for the stalled read
        go.set()  # the late answer (no file: unlocked) is ignored
        assert await _wait_for(lambda: not bridge._lock_persist_lock.locked())
        assert bridge.maintenance_locked is True
    finally:
        go.set()
        if bridge is not None:
            await _release(bridge)


async def test_an_engage_during_the_startup_lock_read_is_refused_not_queued(monkeypatch):
    """An engage asked for while the kept lock is read is refused at once (retryable), never
    queued: a queued engage could undo a WEIGHT OFF asked for meanwhile. Once the read answers
    (no kept lock), the lock is released and no longer blocks engages."""
    go = _held_lock_read(monkeypatch)
    try:
        bridge = MotorBridge(_config(), read_lock_in_background=True)
        decided = []
        real = bridge._enable_resistance_unlocked

        async def enable_unlocked():
            try:
                await real()
            except RuntimeError as exc:
                decided.append(str(exc))
                raise
            decided.append("engaged")

        bridge._enable_resistance_unlocked = enable_unlocked
        with pytest.raises(RuntimeError, match="maintenance lock not read yet; ask again"):
            await asyncio.wait_for(bridge.enable_resistance(), timeout=1.0)
        assert bridge.maintenance_locked is True and not bridge._cmd_lock.locked()
        go.set()
        await asyncio.wait_for(bridge._maintenance_lock_restored.wait(), timeout=3.0)
        assert bridge.maintenance_locked is False and not bridge._maintenance_lock_restoring
        assert not bridge._maintenance_lock_active()
    finally:
        go.set()
    assert decided == []  # refused before it waited for the motor lock


async def test_an_engage_during_the_startup_lock_read_is_refused_without_waiting_for_the_lock(
    monkeypatch,
):
    """With the motor lock held by someone else, an enable or an engaging toggle is still refused
    at once while the kept lock is read; a toggle that turns the weight off still goes ahead."""
    go = _held_lock_read(monkeypatch)
    try:
        bridge = MotorBridge(_config(), read_lock_in_background=True)
        offs = []

        async def disable_unlocked(*_args, **_kwargs):
            offs.append(True)
            bridge.weight_enabled = False

        bridge._disable_resistance_unlocked = disable_unlocked
        await bridge._cmd_lock.acquire()
        try:
            for engage in (bridge.enable_resistance(), bridge.toggle_resistance(from_button=True)):
                with pytest.raises(RuntimeError, match="maintenance lock not read yet"):
                    await asyncio.wait_for(engage, timeout=1.0)
            bridge.weight_enabled = True
            turn_off = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
            await asyncio.sleep(0.1)
            assert not turn_off.done()  # waits for the lock: a WEIGHT OFF is never refused
        finally:
            bridge._cmd_lock.release()
        assert await asyncio.wait_for(turn_off, timeout=3.0) is False
        assert offs == [True]
    finally:
        go.set()


async def test_a_client_release_during_the_startup_lock_read_wins(monkeypatch):
    """A release asked for while the kept lock is read replaces it; its file removal waits for
    the read, so a read that removes a lapsed file can't race a later write."""
    await (await _started(_config())).set_maintenance_lock(True)
    go = _held_lock_read(monkeypatch)
    try:
        bridge = MotorBridge(_config(), read_lock_in_background=True)
        assert bridge.maintenance_locked is True and bridge._maintenance_lock_restoring
        release = asyncio.ensure_future(bridge.set_maintenance_lock(False))
        assert await _wait_for(lambda: _lock_waiters(bridge) == 1)
        assert not release.done()  # its removal waits for the read
        go.set()
        released = await asyncio.wait_for(release, timeout=3.0)
    finally:
        go.set()
    assert released["maintenance_locked"] is False and released["persisted"] is True
    assert bridge.maintenance_locked is False and bridge._maintenance_lock_until is None
    assert not bridge._maintenance_lock_path.exists()


async def test_a_release_an_acquire_overtakes_reports_the_lock_it_left():
    """A release whose file write runs after a later acquire took the lock writes that lock: its
    answer says the lock is held, and that it was superseded."""
    bridge = await _started(_config())
    path = bridge._maintenance_lock_path
    go = _slow_lock_writes(bridge)
    try:
        first = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(go.started.is_set)
        release = asyncio.ensure_future(bridge.set_maintenance_lock(False))
        assert await _wait_for(lambda: _lock_waiters(bridge) == 1)
        second = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        assert await _wait_for(lambda: _lock_waiters(bridge) == 2)
        go.set()
        released = await asyncio.wait_for(release, timeout=3.0)
        acquired = await asyncio.wait_for(second, timeout=3.0)
        with pytest.raises(MaintenanceLockNotKeptError, match="released before it was saved"):
            await asyncio.wait_for(first, timeout=3.0)
    finally:
        go.set()
    assert released["maintenance_locked"] is True and released["superseded"] is True
    assert released["persisted"] is True
    assert acquired["maintenance_locked"] is True and "superseded" not in acquired
    assert go.calls == [True, True, True]
    assert path.exists() and bridge.maintenance_locked is True


def test_a_bridge_built_by_any_other_caller_reads_the_kept_lock_at_once():
    """Only the daemon's own bridge reads the kept lock in the background: built on an event loop
    with no controller handed in (main.py's lifespan). Any other bridge reads it when built."""
    path = MotorBridge(_config())._maintenance_lock_path
    path.write_text('{"boot_id": null, "until_monotonic": %r}' % (time.monotonic() + 60.0))

    async def built_on_a_loop(**kwargs):
        return MotorBridge(_config(), **kwargs)

    for bridge in (
        MotorBridge(_config()),
        asyncio.run(built_on_a_loop(controller=object())),
        asyncio.run(built_on_a_loop(read_lock_in_background=False)),
    ):
        assert bridge.maintenance_locked is True and not bridge._maintenance_lock_restoring
        assert bridge._maintenance_lock_restored.is_set() and bridge._maintenance_lock_until


async def test_the_daemons_own_bridge_reads_the_kept_lock_in_the_background():
    """Built on the event loop with no controller handed in, as main.py's lifespan builds it."""
    bridge = MotorBridge(_config())
    assert bridge._maintenance_lock_restoring and bridge.maintenance_locked is True
    await asyncio.wait_for(bridge._maintenance_lock_restored.wait(), timeout=10.0)
    assert bridge.maintenance_locked is False and not bridge._maintenance_lock_restoring


async def test_the_daemons_startup_builds_its_bridge_with_the_background_lock_read(monkeypatch):
    """main.py's lifespan, as the daemon runs it in hardware mode: the bridge it builds reads the
    kept lock in the background (startup stops right after, before any motor I/O)."""
    import src.main as daemon_main

    class Built(Exception):
        pass

    real = daemon_main.MotorBridge
    built = []

    def recording(*args, **kwargs):
        bridge = real(*args, **kwargs)
        built.append((bridge.mock_mode, bridge._maintenance_lock_restoring))
        raise Built()

    monkeypatch.delenv("MOCK_TONAL", raising=False)
    monkeypatch.setattr(daemon_main, "_cli_mock_override", None)
    monkeypatch.setattr(daemon_main, "MotorBridge", recording)
    with pytest.raises(Built):
        async with daemon_main.lifespan(daemon_main.app):
            pass
    assert built == [(False, True)]
