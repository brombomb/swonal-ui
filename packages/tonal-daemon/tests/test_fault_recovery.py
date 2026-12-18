"""Tests for motor FAULT recovery endpoint, OSError/SerialException safety, and startup retry."""
from __future__ import annotations

import asyncio
import errno
import queue
import threading
import time
from unittest.mock import AsyncMock, MagicMock, patch

from fastapi.testclient import TestClient
import pytest

import src.main as daemon_main
from src.mode_switcher import ModeSwitcher
from src.motor_bridge import DisengageNotConfirmedError, MotorBridge, MotorPortReleasedError


def _receive_json_within(ws, timeout_sec: float = 5.0) -> dict:
    """Receive one JSON message from TestClient WebSocket with a bounded timeout."""
    results: queue.Queue = queue.Queue()

    def receive() -> None:
        try:
            results.put((True, ws.receive_json()))
        except BaseException as exc:  # noqa: BLE001
            results.put((False, exc))

    threading.Thread(target=receive, daemon=True).start()
    try:
        ok, value = results.get(timeout=timeout_sec)
    except queue.Empty:
        raise AssertionError(f"no WebSocket message received within {timeout_sec:.1f} s") from None
    if not ok:
        raise value
    return value


def _next_of(ws, msg_type: str, timeout_sec: float = 5.0) -> dict:
    """Return the next message of ``msg_type``, skipping telemetry frames, within ``timeout_sec``."""
    deadline = time.monotonic() + timeout_sec
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError(f"no {msg_type} message received within {timeout_sec:.1f} s")
        msg = _receive_json_within(ws, remaining)
        if msg.get("type") == msg_type:
            return msg


def test_clear_fault_endpoint_mock_recovers(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "1")
    client = TestClient(daemon_main.app)
    with client:
        assert daemon_main.motor is not None
        daemon_main.motor.state = "FAULT"
        daemon_main.motor.weight_enabled = True

        resp = client.post("/api/motor/clear-fault")
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "ok"
        assert body["state"] == "IDLE_WEIGHT_OFF"
        assert body["weight_enabled"] is False
        assert body["recovered"] is True

        # Second call when already idle is a no-op with recovered=False
        resp2 = client.post("/api/motor/clear-fault")
        assert resp2.status_code == 200
        assert resp2.json()["recovered"] is False


def test_clear_fault_endpoint_returns_409_when_disengage_unconfirmed(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "1")
    client = TestClient(daemon_main.app)
    with client:
        assert daemon_main.motor is not None
        with patch.object(
            daemon_main.motor,
            "clear_fault",
            new=AsyncMock(side_effect=DisengageNotConfirmedError("latch still engaged")),
        ):
            resp = client.post("/api/motor/clear-fault")
            assert resp.status_code == 409
            assert "latch still engaged" in resp.json()["detail"]


def test_clear_fault_refuses_recovery_in_stock_mode(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "1")
    client = TestClient(daemon_main.app)
    with client:
        assert daemon_main.motor is not None
        daemon_main.motor.state = "STOCK_MODE"
        resp = client.post("/api/motor/clear-fault")
        assert resp.status_code == 503
        assert "Stock mode" in resp.json()["detail"]
        assert daemon_main.motor.state == "STOCK_MODE"


@pytest.mark.asyncio
async def test_clear_fault_serialized_with_stock_handoff_never_reopens_port():
    bridge = MotorBridge(config={"mock_hardware": False, "safety": {"allow_motor_commands": True}})
    bridge.state = "FAULT"
    bridge.weight_enabled = False
    ble = MagicMock(disconnect_all=AsyncMock())
    switcher = ModeSwitcher(bridge, ble, "http://127.0.0.1:3000")

    release_started = asyncio.Event()
    allow_release_finish = asyncio.Event()
    init_called = []

    async def slow_release():
        release_started.set()
        await allow_release_finish.wait()
        bridge._controller = None
        bridge._link_lost = False
        bridge.state = "STOCK_MODE"

    async def spy_initialize(*args, **kwargs):
        init_called.append((args, kwargs))

    bridge.disable_resistance = AsyncMock()
    bridge.release_port = slow_release
    bridge.initialize = spy_initialize

    stock_task = asyncio.create_task(switcher.switch_to_stock())
    await release_started.wait()
    recover_task = asyncio.create_task(switcher.clear_motor_fault())
    await asyncio.sleep(0.02)
    # Recovery must still be blocked on switcher._transition_lock while Stock handoff runs.
    assert not recover_task.done()
    assert not init_called

    allow_release_finish.set()
    proc = MagicMock(returncode=0, communicate=AsyncMock(return_value=(b"", b"")))
    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)):
        await stock_task

    with pytest.raises(MotorPortReleasedError):
        await recover_task
    assert bridge.state == "STOCK_MODE"
    assert not init_called


@pytest.mark.asyncio
async def test_lost_link_reconnect_disengage_timeout_preserves_disengage_not_confirmed_error():
    bridge = MotorBridge(config={"mock_hardware": False, "safety": {"allow_motor_commands": True}})
    bridge.state = "FAULT"
    bridge.weight_enabled = True
    bridge._link_lost = True
    fake_ctrl = MagicMock()
    fake_ctrl.close = MagicMock()

    async def failing_bring_up(disable_first: bool = False):
        raise DisengageNotConfirmedError(
            "motor board did not report resistance off within 1.0 s of the disengage"
        )

    with patch.object(bridge, "_detect_port", return_value="/dev/ttyACM0"), patch.object(
        bridge, "_make_controller", return_value=fake_ctrl
    ), patch.object(bridge, "bring_up", side_effect=failing_bring_up), patch.object(
        bridge, "_controller_link_dead", return_value=False
    ):
        with pytest.raises(DisengageNotConfirmedError, match="did not report resistance off"):
            await bridge.clear_fault()
    assert bridge.state == "FAULT"
    assert bridge.weight_enabled is True
    assert bridge._link_lost is True


def test_motor_disable_handles_serial_oserror_without_500(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "1")
    client = TestClient(daemon_main.app)
    with client:
        assert daemon_main.motor is not None
        io_err = OSError(errno.EIO, "write failed: [Errno 5] I/O error")
        on_link_lost = AsyncMock()
        with patch.object(
            daemon_main.motor, "disable_resistance", new=AsyncMock(side_effect=io_err)
        ), patch.object(daemon_main.motor, "_on_link_lost", new=on_link_lost):
            resp = client.post("/api/motor/disable")
            assert resp.status_code == 503
            assert "I/O error" in resp.json()["detail"]
            on_link_lost.assert_awaited_once()


def test_ws_disable_handles_serial_oserror_without_dropping_socket(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "1")
    client = TestClient(daemon_main.app)
    with client:
        assert daemon_main.motor is not None
        io_err = OSError(errno.EIO, "write failed: [Errno 5] I/O error")
        on_link_lost = AsyncMock()
        with patch.object(
            daemon_main.motor, "disable_resistance", new=AsyncMock(side_effect=io_err)
        ), patch.object(daemon_main.motor, "_on_link_lost", new=on_link_lost):
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "disable_weight"})
                reply = _next_of(ws, "error")
                assert "I/O error" in reply["message"]
                on_link_lost.assert_awaited_once()
                # Socket stays alive for subsequent messages
                ws.send_json({"type": "ping"})
                pong = _next_of(ws, "pong")
                assert pong["type"] == "pong"


@pytest.mark.asyncio
async def test_startup_disengage_retries_once_on_timeout():
    bridge = MotorBridge(config={"mock_hardware": False, "safety": {"allow_motor_commands": True}})
    bridge._controller = MagicMock()
    write_mock = AsyncMock(return_value=None)
    wait_mock = AsyncMock(side_effect=[DisengageNotConfirmedError("timeout 1"), None])
    with patch.object(bridge, "_write_disengage", new=write_mock), patch.object(
        bridge, "_wait_for_board_resistance_off", new=wait_mock
    ), patch.object(bridge, "_latch_tap_for", return_value=None), patch.object(
        bridge, "_controller_link_dead", return_value=False
    ):
        ok = await bridge._send_disengage_after_reconnect(retry_on_timeout=True)
    assert ok is True
    assert write_mock.await_count == 2
    assert wait_mock.await_count == 2
