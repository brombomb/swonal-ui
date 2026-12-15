"""Tests for motor FAULT recovery endpoint, OSError/SerialException safety, and startup retry."""
from __future__ import annotations

import errno
from unittest.mock import AsyncMock, MagicMock, patch

from fastapi.testclient import TestClient
import pytest

import src.main as daemon_main
from src.motor_bridge import DisengageNotConfirmedError, MotorBridge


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
                reply = ws.receive_json()
                assert reply["type"] == "error"
                assert "I/O error" in reply["message"]
                on_link_lost.assert_awaited_once()
                # Socket stays alive for subsequent messages
                ws.send_json({"type": "ping"})
                pong = ws.receive_json()
                assert pong["type"] == "pong"


@pytest.mark.asyncio
async def test_startup_disengage_retries_once_on_timeout():
    bridge = MotorBridge(config={"mock_hardware": False, "safety": {"allow_motor_commands": True}})
    bridge._controller = MagicMock()
    write_mock = AsyncMock(return_value=None)
    wait_mock = AsyncMock(side_effect=[RuntimeError("timeout 1"), None])
    with patch.object(bridge, "_write_disengage", new=write_mock), patch.object(
        bridge, "_wait_for_board_resistance_off", new=wait_mock
    ), patch.object(bridge, "_latch_tap_for", return_value=None):
        ok = await bridge._send_disengage_after_reconnect(retry_on_timeout=True)
    assert ok is True
    assert write_mock.await_count == 2
    assert wait_mock.await_count == 2
