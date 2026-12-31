"""Unit and integration tests for packages/tonal-daemon."""

import asyncio
import contextlib
import functools
import os
import struct
import subprocess
import time
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

from fastapi.testclient import TestClient
import pytest
import serial
from swolectl import BringUpError, SafetyError

from src.ble_handles import BLEHandleManager
import src.main as daemon_main
from src.mode_switcher import ModeSwitcher
import src.mode_switcher as mode_switcher_mod
from src.motor_bridge import (
    ANGLE_FOLDED,
    MSG_ARM_POSITION,
    MSG_CART_POSITION,
    MSG_COLUMN_ROTATION,
    ButtonEngageHeld,
    ButtonEngageRefused,
    ModeSwitchEngageRefused,
    MotorBridge,
    MotorLoadRefused,
    OffTonalStepRefused,
    StepLoadPendingRefused,
    decode_arm_position,
    decode_cart_position,
    decode_column_rotation,
    decode_telescope_angle_notch,
)


def make_test_config(mock_mode: bool = True, watchdog_timeout_sec: float = 5.0) -> dict:
    return {
        "daemon": {
            "host": "127.0.0.1",
            "port": 8765,
            "mock_mode": mock_mode,
            "watchdog_timeout_sec": watchdog_timeout_sec,
            "server_url": "http://localhost:3000",
        },
        "serial": {
            "port": "/dev/ttyACM0",
            "baudrate": 115200,
            "expected_board": "501-0100_rev004",
            "expected_firmware": "5.2.18.0",
        },
        "safety": {
            "allow_motor_commands": True,
            "minimum_resistance_lb": 5.0,
            "maximum_resistance_lb": 200.0,
            "bar_tilt_cutoff_enabled": True,
            "bar_tilt_threshold_delta": 35.0,
            "bar_tilt_dwell_ms": 250,
        },
        "bluetooth": {
            "handle_left_mac": "AA:BB:CC:DD:EE:01",
            "gatt_characteristic_uuid": "00002a37-0000-1000-8000-00805f9b34fb",
        },
    }


class _SampleStream:
    """Stands in for the board's ~50 Hz telemetry on a simple fake controller: replaces
    ctrl.telemetry with a fresh copy every 20 ms (swolectl decodes a new object per frame), so the
    bring-up's disengage-then-confirm sees new samples. Each copy comes from a new read, through
    the controller's receive-order record (see _rx_deliver()). Pass `lock` when the fake also
    changes ctrl.telemetry in place (e.g. its disable), so a copy can't bring back a stale value.
    Stop it before the test itself mutates ctrl.telemetry."""

    def __init__(self, ctrl, lock=None, **initial):
        import threading

        self._ctrl = ctrl
        self._lock = lock if lock is not None else threading.Lock()
        if initial:
            ctrl.telemetry = SimpleNamespace(**initial)
        _rx_record(ctrl)
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def _run(self) -> None:
        while not self._stop.wait(0.02):
            with self._lock:
                _rx_deliver(self._ctrl, SimpleNamespace(**vars(self._ctrl.telemetry)))

    def stop(self) -> None:
        self._stop.set()
        self._thread.join(timeout=1.0)


@pytest.mark.asyncio
async def test_safety_bounds_enforced():
    bridge = MotorBridge(make_test_config(mock_mode=True))

    await bridge.set_target_weight(5.0, profile="standard", modifier_pct=0)
    assert bridge.target_weight_lb == 5.0

    # The config says 200, but a Tonal 1 (no serial in tests) takes at most 100 lb per cable.
    await bridge.set_target_weight(100.0, profile="standard", modifier_pct=0)
    assert bridge.target_weight_lb == 100.0

    with pytest.raises(ValueError, match="safety bounds"):
        await bridge.set_target_weight(4.5, profile="standard", modifier_pct=0)

    with pytest.raises(ValueError, match="safety bounds"):
        await bridge.set_target_weight(101.0, profile="standard", modifier_pct=0)

    # 85 lb with +25% eccentric = 106.25 lb -> exceeds the 100 lb limit
    with pytest.raises(ValueError, match="safety bounds"):
        await bridge.set_target_weight(85.0, profile="eccentric", modifier_pct=25)

    # 80 lb with +25% chains = 100.0 lb -> valid
    await bridge.set_target_weight(80.0, profile="chains", modifier_pct=25)
    assert bridge.target_weight_lb == 80.0
    assert bridge.profile_mode == "chains"


@pytest.mark.asyncio
async def test_heartbeat_watchdog_disables_resistance():
    bridge = MotorBridge(make_test_config(mock_mode=True, watchdog_timeout_sec=0.2))
    events = []
    bridge.register_telemetry_callback(events.append)

    await bridge.enable_resistance()
    assert bridge.weight_enabled is True
    assert bridge.state == "ACTIVE_WEIGHT_ON"

    # Simulate stale heartbeat older than 0.2s (monotonic clock)
    bridge.last_heartbeat = time.monotonic() - 0.5
    triggered = await bridge._check_watchdog()
    await bridge._settle_loop_stop()  # the stop runs beside the loop

    assert triggered is True
    assert bridge.weight_enabled is False
    assert bridge.state == "IDLE_WEIGHT_OFF"
    assert any(e.get("reason") == "WATCHDOG_HEARTBEAT_TIMEOUT" for e in events)


@pytest.mark.asyncio
async def test_bar_tilt_safety_cutout():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    events = []
    bridge.register_telemetry_callback(events.append)

    # 1. Should NOT trigger with HANDLES even with large delta
    await bridge.set_accessory("HANDLES")
    await bridge.enable_resistance()
    assert await bridge._check_bar_tilt_safety(120.0, 20.0) is False
    await asyncio.sleep(0.28)
    assert await bridge._check_bar_tilt_safety(120.0, 20.0) is False
    assert bridge.weight_enabled is True

    # 2. Switch to BAR (weight off for the switch, then back on): delta <= 35.0 should NOT trigger
    await bridge.disable_resistance()
    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    assert await bridge._check_bar_tilt_safety(100.0, 70.0) is False
    await asyncio.sleep(0.28)
    assert await bridge._check_bar_tilt_safety(100.0, 70.0) is False
    assert bridge.weight_enabled is True

    # 3. Delta > 35.0 on BAR: starts dwell timer, does not cut immediately before 250ms
    assert await bridge._check_bar_tilt_safety(120.0, 75.0) is False
    assert bridge.weight_enabled is True

    # 4. After 250ms dwell with delta > 35.0, cuts out resistance and emits safety_event
    await asyncio.sleep(0.27)
    triggered = await bridge._check_bar_tilt_safety(120.0, 75.0)
    await bridge._settle_loop_stop()  # the stop runs beside the loop
    assert triggered is True
    assert bridge.weight_enabled is False
    assert bridge.state == "IDLE_WEIGHT_OFF"
    safety_events = [e for e in events if e.get("type") == "safety_event"]
    assert len(safety_events) == 1
    assert safety_events[0]["reason"] == "BAR_TILT_CUTOUT"
    assert safety_events[0]["delta"] == 45.0


@pytest.mark.asyncio
async def test_set_accessory_accepts_ankle_straps_and_rejects_unknown():
    bridge = MotorBridge(make_test_config(mock_mode=True))

    await bridge.set_accessory("ANKLE_STRAPS")
    assert bridge.active_accessory == "ANKLE_STRAPS"

    # Same normalization as the other attachments (case and surrounding spaces ignored).
    await bridge.set_accessory("  ankle_straps ")
    assert bridge.active_accessory == "ANKLE_STRAPS"

    with pytest.raises(ValueError, match="Unsupported accessory"):
        await bridge.set_accessory("ANKLE_STRAP")
    with pytest.raises(ValueError, match="Unsupported accessory"):
        await bridge.set_accessory("KETTLEBELL")
    assert bridge.active_accessory == "ANKLE_STRAPS"


@pytest.mark.asyncio
async def test_bar_tilt_cutout_stays_off_with_ankle_straps_and_rearms_on_bar():
    """Ankle straps are used one leg at a time, so a big left/right cable gap is normal."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    events = []
    bridge.register_telemetry_callback(events.append)

    await bridge.set_accessory("ANKLE_STRAPS")
    await bridge.enable_resistance()
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is False
    await asyncio.sleep(0.28)
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is False
    assert bridge.weight_enabled is True
    assert not [e for e in events if e.get("type") == "safety_event"]

    # Back on the bar (weight off for the switch, then back on), the same gap cuts out after the dwell.
    await bridge.disable_resistance()
    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is False
    await asyncio.sleep(0.27)
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is True
    await bridge._settle_loop_stop()
    assert bridge.weight_enabled is False
    safety_events = [e for e in events if e.get("type") == "safety_event"]
    assert [e["reason"] for e in safety_events] == ["BAR_TILT_CUTOUT"]


@pytest.mark.asyncio
async def test_set_accessory_change_disengages_resistance_first():
    """Switching attachments with the weight on turns it off (BAR -> straps would drop the tilt cutout)."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    events = []
    bridge.register_telemetry_callback(events.append)

    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    await bridge.set_accessory("ANKLE_STRAPS")
    assert bridge.active_accessory == "ANKLE_STRAPS"
    assert bridge.weight_enabled is False
    assert bridge.state == "IDLE_WEIGHT_OFF"

    # Any real change does the same, not only leaving BAR.
    await bridge.enable_resistance()
    await bridge.set_accessory("HANDLES")
    assert bridge.weight_enabled is False

    # Re-selecting the current attachment (case/spaces ignored) leaves the weight on.
    await bridge.enable_resistance()
    await bridge.set_accessory(" handles ")
    assert bridge.weight_enabled is True

    # With the weight off, switching just switches and never engages.
    await bridge.disable_resistance()
    await bridge.set_accessory("BAR")
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is False

    # An unknown name is rejected without touching the weight or the selection.
    await bridge.enable_resistance()
    with pytest.raises(ValueError, match="Unsupported accessory"):
        await bridge.set_accessory("KETTLEBELL")
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is True
    assert not [e for e in events if e.get("type") == "safety_event"]


def test_websocket_set_accessory_ankle_straps_reported_in_telemetry(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "set_accessory", "accessory": "ANKLE_STRAPS"})
            reported = None
            for _ in range(15):
                msg = ws.receive_json()
                assert msg.get("type") != "error", msg
                if msg.get("type") == "telemetry" and msg.get("accessory") == "ANKLE_STRAPS":
                    reported = msg
                    break
            assert reported is not None
            assert daemon_main.motor.active_accessory == "ANKLE_STRAPS"

            ws.send_json({"type": "set_accessory", "accessory": "NOT_A_THING"})
            got_error = False
            for _ in range(15):
                msg = ws.receive_json()
                if msg.get("type") == "error":
                    assert "Unsupported accessory" in msg["message"]
                    got_error = True
                    break
            assert got_error is True
            assert daemon_main.motor.active_accessory == "ANKLE_STRAPS"

        assert client.get("/health").json()["accessory"] == "ANKLE_STRAPS"
        daemon_main.motor.active_accessory = "HANDLES"


# --- require_disengaged: app-initiated loads never reach an engaged motor (review on PR #73) ------


@pytest.mark.asyncio
async def test_flagged_loads_refused_while_engaged():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.set_target_weight(50.0, profile="standard", modifier_pct=0)
    await bridge.enable_resistance()

    with pytest.raises(MotorLoadRefused, match="weight is engaged") as weight_exc:
        await bridge.set_target_weight(
            120.0, profile="chains", modifier_pct=50, require_disengaged=True
        )
    assert weight_exc.value.code == "ENGAGED"
    with pytest.raises(MotorLoadRefused) as acc_exc:
        await bridge.set_accessory("HANDLES", require_disengaged=True)
    assert acc_exc.value.code == "ENGAGED"
    # Still a ValueError, so callers that only catch ValueError report it
    assert isinstance(acc_exc.value, ValueError)

    # Nothing changed: same weight, mode and attachment, and the lift in hand stays engaged
    # (a refused attachment change must not disengage like an unflagged one does)
    assert bridge.target_weight_lb == 50.0
    assert bridge.profile_mode == "standard"
    assert bridge.modifier_pct == 0
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is True


@pytest.mark.asyncio
async def test_flagged_loads_accepted_while_weight_off():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.weight_enabled is False

    await bridge.set_target_weight(
        75.0, profile="eccentric", modifier_pct=20, require_disengaged=True
    )
    await bridge.set_accessory("ROPE", require_disengaged=True)
    assert bridge.target_weight_lb == 75.0
    assert bridge.profile_mode == "eccentric"
    assert bridge.modifier_pct == 20
    assert bridge.active_accessory == "ROPE"
    assert bridge.weight_enabled is False

    # The usual validation still applies
    with pytest.raises(ValueError, match="safety bounds"):
        await bridge.set_target_weight(250.0, require_disengaged=True)
    with pytest.raises(ValueError, match="Unsupported accessory"):
        await bridge.set_accessory("KETTLEBELL", require_disengaged=True)


@pytest.mark.asyncio
async def test_flagged_loads_refused_while_hardware_latch_engaged():
    """A firmware-handled handle press engages the board while the daemon's flag stays off."""

    class LatchedCtrl:
        def __init__(self):
            self.telemetry = SimpleNamespace(device_enabled=True)
            self.configured_profile = object()
            self.profiles = []

        def configure_resistance(self, profile):
            self.profiles.append(profile)

    ctrl = LatchedCtrl()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"
    assert bridge.weight_enabled is False

    with pytest.raises(MotorLoadRefused) as weight_exc:
        await bridge.set_target_weight(80.0, require_disengaged=True)
    assert weight_exc.value.code == "ENGAGED"
    with pytest.raises(MotorLoadRefused) as acc_exc:
        await bridge.set_accessory("ROPE", require_disengaged=True)
    assert acc_exc.value.code == "ENGAGED"
    assert ctrl.profiles == []
    assert bridge.active_accessory == "HANDLES"

    # Both report weight off: accepted
    ctrl.telemetry.device_enabled = False
    await bridge.set_accessory("ROPE", require_disengaged=True)
    assert bridge.active_accessory == "ROPE"


@pytest.mark.asyncio
async def test_unflagged_loads_unchanged_while_engaged():
    """The lifter's own +/- and mode adjust the lift in hand; an attachment change disengages first."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.set_target_weight(50.0)
    await bridge.enable_resistance()

    await bridge.set_target_weight(55.0, profile="chains", modifier_pct=25)
    assert bridge.target_weight_lb == 55.0
    assert bridge.profile_mode == "chains"
    assert bridge.weight_enabled is True

    await bridge.set_accessory("HANDLES")
    assert bridge.active_accessory == "HANDLES"
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_flagged_load_queued_behind_enable_is_refused_under_the_lock():
    """Checked when the command runs, not when it arrives: an enable ahead of it in the queue wins."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.set_target_weight(50.0)

    await bridge._cmd_lock.acquire()
    try:
        weight_task = asyncio.ensure_future(
            bridge.set_target_weight(140.0, require_disengaged=True)
        )
        acc_task = asyncio.ensure_future(
            bridge.set_accessory("HANDLES", require_disengaged=True)
        )
        await asyncio.sleep(0)  # both passed the early check (weight still off) and wait on the lock
        assert not weight_task.done() and not acc_task.done()
        bridge.weight_enabled = True  # the enable that held the lock engaged the weight
    finally:
        bridge._cmd_lock.release()

    for task in (weight_task, acc_task):
        with pytest.raises(MotorLoadRefused) as exc:
            await task
        assert exc.value.code == "ENGAGED"
    assert bridge.target_weight_lb == 50.0
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is True


@pytest.mark.asyncio
async def test_flagged_load_queued_behind_a_handle_button_engage_is_refused():
    """The handle / bar button engages inside the daemon (no app gate sees it until the press is
    broadcast): an app load that queued behind that toggle is refused once it runs."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.set_target_weight(100.0)

    await bridge._cmd_lock.acquire()
    try:
        toggle_task = asyncio.ensure_future(bridge.toggle_resistance())
        await asyncio.sleep(0)  # the button press is first in line for the lock
        weight_task = asyncio.ensure_future(
            bridge.set_target_weight(150.0, require_disengaged=True)
        )
        acc_task = asyncio.ensure_future(
            bridge.set_accessory("HANDLES", require_disengaged=True)
        )
        await asyncio.sleep(0)
        assert not toggle_task.done() and not weight_task.done() and not acc_task.done()
    finally:
        bridge._cmd_lock.release()

    assert await toggle_task is True
    for task in (weight_task, acc_task):
        with pytest.raises(MotorLoadRefused) as exc:
            await task
        assert exc.value.code == "ENGAGED"
    assert bridge.target_weight_lb == 100.0
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is True


@pytest.mark.asyncio
async def test_flagged_loads_refused_while_link_lost():
    for mock_mode in (True, False):
        bridge = MotorBridge(make_test_config(mock_mode=True))
        await bridge.set_target_weight(50.0)
        bridge.mock_mode = mock_mode
        bridge._link_lost = True
        bridge.weight_enabled = False  # weight state unknown while the link is down

        with pytest.raises(MotorLoadRefused, match="link lost") as weight_exc:
            await bridge.set_target_weight(90.0, require_disengaged=True)
        assert weight_exc.value.code == "LINK_LOST"
        with pytest.raises(MotorLoadRefused) as acc_exc:
            await bridge.set_accessory("BAR", require_disengaged=True)
        assert acc_exc.value.code == "LINK_LOST"
        assert bridge.target_weight_lb == 50.0
        assert bridge.active_accessory == "HANDLES"


@pytest.mark.asyncio
async def test_flagged_loads_refused_with_no_controller_to_write_to():
    """After a Stock handoff (release_port: no controller, link not lost, weight off) a flagged
    load would change only the daemon's state, and be answered load_applied: refused instead,
    ENGAGED while Stock owns the motor (owed until Custom is back), LINK_LOST with no link."""
    for state, code, words in (
        ("STOCK_MODE", "ENGAGED", "Stock mode owns the motor"),
        ("IDLE_WEIGHT_OFF", "LINK_LOST", "no motor board link"),
    ):
        bridge = MotorBridge(make_test_config(mock_mode=True))
        await bridge.set_target_weight(50.0)
        bridge.mock_mode = False
        bridge._controller = None
        bridge._link_lost = False
        bridge.weight_enabled = False
        bridge.state = state

        with pytest.raises(MotorLoadRefused, match=words) as weight_exc:
            await bridge.set_target_weight(90.0, require_disengaged=True)
        assert weight_exc.value.code == code
        with pytest.raises(MotorLoadRefused) as acc_exc:
            await bridge.set_accessory("BAR", require_disengaged=True)
        assert acc_exc.value.code == code
        assert bridge.target_weight_lb == 50.0
        assert bridge.active_accessory == "HANDLES"

    # Mock mode has no controller and still takes them.
    mock = MotorBridge(make_test_config(mock_mode=True))
    assert mock._controller is None
    await mock.set_target_weight(70.0, require_disengaged=True)
    await mock.set_accessory("ROPE", require_disengaged=True)
    assert mock.target_weight_lb == 70.0
    assert mock.active_accessory == "ROPE"


def _receive_until(ws, pred, limit: int = 30):
    for _ in range(limit):
        msg = ws.receive_json()
        if pred(msg):
            return msg
    return None


def test_websocket_require_disengaged_refuses_with_error_code(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "set_accessory", "accessory": "BAR"})
                ws.send_json({"type": "set_weight", "weight_lb": 50})
                ws.send_json({"type": "enable_weight"})
                assert _receive_until(
                    ws, lambda m: m.get("type") == "telemetry" and m.get("weight_enabled") is True
                ) is not None

                ws.send_json(
                    {"type": "set_weight", "weight_lb": 120, "require_disengaged": True}
                )
                err = _receive_until(ws, lambda m: m.get("type") == "error")
                assert err == {
                    "type": "error",
                    "code": "ENGAGED",
                    "command": "set_weight",
                    "message": "Refused: weight is engaged",
                }
                ws.send_json(
                    {"type": "set_accessory", "accessory": "HANDLES", "require_disengaged": True}
                )
                err = _receive_until(ws, lambda m: m.get("type") == "error")
                assert err is not None
                assert err["code"] == "ENGAGED"
                assert err["command"] == "set_accessory"
                assert bridge.target_weight_lb == 50.0
                assert bridge.active_accessory == "BAR"
                assert bridge.weight_enabled is True

                # Only JSON true opts in; no flag (the lifter's own +/-) adjusts the lift in hand
                ws.send_json({"type": "set_weight", "weight_lb": 55, "require_disengaged": "yes"})
                ws.send_json({"type": "set_weight", "weight_lb": 60})
                ws.send_json({"type": "ping"})
                got = _receive_until(ws, lambda m: m.get("type") in ("error", "pong"))
                assert got == {"type": "pong"}
                assert bridge.target_weight_lb == 60.0
                assert bridge.weight_enabled is True

                # Weight off: the flagged load goes through
                ws.send_json({"type": "disable_weight"})
                ws.send_json(
                    {
                        "type": "set_weight",
                        "weight_lb": 80,
                        "profile": "chains",
                        "modifier_pct": 10,
                        "require_disengaged": True,
                    }
                )
                ws.send_json(
                    {"type": "set_accessory", "accessory": "ROPE", "require_disengaged": True}
                )
                ws.send_json({"type": "ping"})
                got = _receive_until(ws, lambda m: m.get("type") in ("error", "pong"))
                assert got == {"type": "pong"}
                assert bridge.target_weight_lb == 80.0
                assert bridge.profile_mode == "chains"
                assert bridge.active_accessory == "ROPE"
                assert bridge.weight_enabled is False
        finally:
            bridge.weight_enabled = False
            bridge.active_accessory = "HANDLES"


@pytest.mark.asyncio
async def test_mock_simulator_reps_and_dynamic_modes():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_target_weight(50.0, profile="eccentric", modifier_pct=25)
    await bridge.enable_resistance()

    observed_applied = []
    reps_completed = 0
    # Step ~3.2 seconds at 30Hz (enough for 1 full 2*pi cycle at 2.2 rad/s)
    for _ in range(100):
        l_pos, r_pos, l_vel, r_vel, applied, rep_done = bridge._mock_sim.step(
            dt=0.033,
            weight_enabled=True,
            target_weight_lb=50.0,
            profile_mode="eccentric",
            modifier_pct=25,
            current_rep_count=reps_completed,
        )
        observed_applied.append(applied)
        if rep_done:
            reps_completed += 1
        assert 0.0 <= l_pos <= 200.0
        assert 0.0 <= r_pos <= 200.0

    assert reps_completed >= 1
    assert max(observed_applied) == pytest.approx(62.5, abs=0.1)
    assert min(observed_applied) == pytest.approx(50.0, abs=0.1)


@pytest.mark.asyncio
async def test_ble_handle_clicks_and_long_press():
    events = []
    manager = BLEHandleManager(make_test_config(), events.append, mock_mode=True)

    # Single click (<350ms press) -> toggle_weight after 380ms debounce
    manager._notification_handler(0, bytearray([0x01]), now=100.0)
    manager._notification_handler(0, bytearray([0x00]), now=100.1)
    await asyncio.sleep(0.45)
    assert any(e["action"] == "toggle_weight" for e in events)

    # Double click -> spotify_next
    events.clear()
    manager._notification_handler(0, bytearray([0x01]), now=200.0)
    manager._notification_handler(0, bytearray([0x00]), now=200.05)
    manager._notification_handler(0, bytearray([0x01]), now=200.15)
    manager._notification_handler(0, bytearray([0x00]), now=200.20)
    assert len(events) == 1
    assert events[0]["action"] == "spotify_next"

    # Long press (>1000ms) -> emergency_stop
    events.clear()
    manager._notification_handler(0, bytearray([0x01]), now=300.0)
    manager._notification_handler(0, bytearray([0x00]), now=301.2)
    assert len(events) == 1
    assert events[0]["action"] == "emergency_stop"


async def test_ble_start_again_keeps_one_listener_per_accessory(monkeypatch):
    """switch_to_custom() starts BLE on every call, also when it reports a motor error and is
    retried while the listeners still run: start() adds no second listener for an accessory
    whose listener is alive. After disconnect_all() (Stock mode) it starts them again."""
    cfg = make_test_config(mock_mode=False)
    cfg["bluetooth"] = {"handle_left_mac": "AA:AA", "bar_control_mac": "BB:BB"}
    manager = BLEHandleManager(cfg, lambda _: None, mock_mode=False)
    started: list = []

    async def listen(mac):
        started.append(mac)
        while True:
            await asyncio.sleep(1.0)

    monkeypatch.setattr(manager, "_connect_and_listen", listen)
    await manager.start()
    await asyncio.sleep(0)
    await manager.start()  # e.g. Switch to Custom Mode retried after a motor error
    await asyncio.sleep(0)
    assert sorted(started) == ["AA:AA", "BB:BB"]
    assert len([t for t in manager._tasks if not t.done()]) == 2
    await manager.disconnect_all()
    await manager.start()
    await asyncio.sleep(0)
    assert sorted(started) == ["AA:AA", "AA:AA", "BB:BB", "BB:BB"]
    await manager.disconnect_all()


async def test_ble_start_during_disconnect_all_keeps_its_listeners(monkeypatch):
    """An overlapping Stock -> Custom switch: start() runs while disconnect_all() still waits for
    the cancelled listeners. The new listeners stay running and tracked, so a later start() adds
    none and disconnect_all() still stops them."""
    cfg = make_test_config(mock_mode=False)
    cfg["bluetooth"] = {"handle_left_mac": "AA:AA", "bar_control_mac": "BB:BB"}
    manager = BLEHandleManager(cfg, lambda _: None, mock_mode=False)
    started: list = []

    async def listen(mac):
        started.append(mac)
        try:
            while True:
                await asyncio.sleep(1.0)
        except asyncio.CancelledError:
            await asyncio.sleep(0.2)  # a BLE disconnect takes a while to unwind
            raise

    monkeypatch.setattr(manager, "_connect_and_listen", listen)
    await manager.start()
    await asyncio.sleep(0)
    stopping = asyncio.ensure_future(manager.disconnect_all())
    await asyncio.sleep(0.05)  # disconnect_all() is waiting for the old listeners
    await manager.start()
    await asyncio.sleep(0)
    await stopping
    live = [t for t in manager._tasks if not t.done()]
    assert len(live) == 2
    assert sorted(manager._task_by_mac) == ["AA:AA", "BB:BB"]
    await manager.start()  # nothing new: both listeners are alive and tracked
    await asyncio.sleep(0)
    assert sorted(started) == ["AA:AA", "AA:AA", "BB:BB", "BB:BB"]
    await manager.disconnect_all()
    assert all(t.done() for t in live)


def _switcher_with_ble_listeners(monkeypatch, order: list):
    """A ModeSwitcher on real-hardware paths with a fake motor bridge and a BLE manager whose
    listeners take 0.2 s to unwind when cancelled. `order` records listener ends and
    release_port() calls."""
    cfg = make_test_config(mock_mode=False)
    cfg["bluetooth"] = {"handle_left_mac": "AA:AA", "bar_control_mac": "BB:BB"}
    ble = BLEHandleManager(cfg, lambda _: None, mock_mode=False)

    async def listen(mac):
        try:
            while True:
                await asyncio.sleep(1.0)
        except asyncio.CancelledError:
            await asyncio.sleep(0.2)  # a BLE disconnect takes a while to unwind
            order.append("listener stopped")
            raise

    monkeypatch.setattr(ble, "_connect_and_listen", listen)

    async def release_port():
        order.append("release_port")

    motor = SimpleNamespace(
        mock_mode=False,
        weight_enabled=False,
        disable_resistance=AsyncMock(),
        release_port=release_port,
        initialize=AsyncMock(),
        # The mode switch's engage hold and disengage-first (tonal-dsx.77), as MotorBridge has them.
        begin_engage_block=MagicMock(),
        end_engage_block=MagicMock(),
        disengage_and_confirm=AsyncMock(return_value=True),
    )
    return ModeSwitcher(motor, ble, "http://192.168.1.50:3000"), ble


def _ok_subprocess() -> MagicMock:
    proc = MagicMock()
    proc.returncode = 0
    proc.communicate = AsyncMock(return_value=(b"", b""))
    return proc


async def test_overlapping_switches_to_stock_both_wait_for_the_ble_teardown(monkeypatch):
    """Two Switch to Stock requests at once run one after the other: neither releases the serial
    port before the BLE listeners have stopped."""
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    await ble.start()
    await asyncio.sleep(0)
    proc = _ok_subprocess()
    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)):
        first = asyncio.ensure_future(switcher.switch_to_stock())
        await asyncio.sleep(0)
        second = asyncio.ensure_future(switcher.switch_to_stock())
        results = await asyncio.gather(first, second)
    assert [r["status"] for r in results] == ["success", "success"]
    assert order == ["listener stopped", "listener stopped", "release_port", "release_port"]


@pytest.mark.parametrize("first", ["custom", "custom_motor_fault", "stock"])
async def test_crossing_stock_and_custom_switches_end_in_the_last_ones_state(monkeypatch, first):
    """A Switch to Custom and a Switch to Stock that cross run one after the other, so the BLE
    listeners end as the later request left them: running after Custom, stopped after Stock.
    That includes a Custom switch whose motor re-init fails: it still restarts BLE and relaunches
    the kiosk before it reports the fault, and only then does the Stock switch run."""
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    if first == "custom_motor_fault":
        switcher.motor_bridge.initialize = AsyncMock(
            side_effect=motor_bridge_mod.DisengageNotConfirmedError("not confirmed")
        )
        first = "custom"
        expected = ["error", "success"]
    else:
        expected = ["success", "success"]
    await ble.start()
    await asyncio.sleep(0)
    proc = _ok_subprocess()
    switches = {"custom": switcher.switch_to_custom, "stock": switcher.switch_to_stock}
    last = "stock" if first == "custom" else "custom"
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=proc)
        ):
            a = asyncio.ensure_future(switches[first]())
            await asyncio.sleep(0)
            b = asyncio.ensure_future(switches[last]())
            results = await asyncio.gather(a, b)
        assert [r["status"] for r in results] == expected
        live = [t for t in ble._tasks if not t.done()]
        if last == "custom":
            assert len(live) == 2 and sorted(ble._task_by_mac) == ["AA:AA", "BB:BB"]
        else:
            assert live == [] and ble._task_by_mac == {}
            # Stock released the port only after both listeners had stopped.
            assert order == ["listener stopped", "listener stopped", "release_port"]
    finally:
        await ble.disconnect_all()


async def test_a_hung_su_command_times_out_and_the_next_switch_runs(monkeypatch):
    """A switch holds the transition lock, so a hung su must not block every later switch: it is
    killed after SU_COMMAND_TIMEOUT_SEC, the switch reports the error, and the next one runs."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    hung = _hung_subprocess()
    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)):
        res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
    assert res["status"] == "error" and "did not finish within" in res["message"]
    hung.kill.assert_called_once()
    assert hung.returncode == -9  # reaped
    assert not switcher._transition_lock.locked()
    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())):
        res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
    assert res["status"] == "success"


async def _wait_for_as_in_python_3_8_6_to_3_11(aw, timeout):
    """asyncio.wait_for() as from Python 3.8.6 until 3.12 (simplified): cancelled while the
    awaited future has just completed, it returns that result instead of raising."""
    loop = asyncio.get_running_loop()
    fut = asyncio.ensure_future(aw)
    waiter = loop.create_future()

    def release(_fut=None):
        if not waiter.done():
            waiter.set_result(None)

    handle = loop.call_later(timeout, release)
    fut.add_done_callback(release)
    try:
        try:
            await waiter
        except asyncio.CancelledError:
            if fut.done():
                return fut.result()
            fut.remove_done_callback(release)
            fut.cancel()
            await asyncio.wait({fut})
            raise
        if fut.done():
            return fut.result()
        fut.remove_done_callback(release)
        fut.cancel()
        await asyncio.wait({fut})
        raise asyncio.TimeoutError()
    finally:
        handle.cancel()


async def test_a_switch_cancelled_as_its_su_command_finishes_is_still_cancelled(monkeypatch):
    """A Switch to Custom cancelled (e.g. daemon shutdown) in the same loop step as its Stock
    teardown finishes stays cancelled: it doesn't go on to bring the motor up. Run with the
    asyncio.wait_for() of Python 3.8.6 to 3.11, which returned the result then."""
    monkeypatch.setattr(asyncio, "wait_for", _wait_for_as_in_python_3_8_6_to_3_11)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    finish = asyncio.Event()

    async def communicate():
        await finish.wait()
        return (b"", b"")

    teardown = MagicMock()
    teardown.returncode = 0
    teardown.stdout, teardown.stderr = asyncio.StreamReader(), asyncio.StreamReader()
    teardown.stdout.feed_eof()
    teardown.stderr.feed_eof()
    teardown.kill = MagicMock(side_effect=ProcessLookupError)  # it has exited
    teardown.communicate = AsyncMock(side_effect=communicate)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=teardown)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            custom = asyncio.ensure_future(switcher.switch_to_custom())
            assert await _wait_for(lambda: teardown.communicate.called)
            await asyncio.sleep(0.02)  # waiting for the teardown
            finish.set()  # the teardown finishes ...
            custom.cancel()  # ... in the loop step the switch is cancelled
            await asyncio.wait({custom}, timeout=5.0)
        assert custom.cancelled()
        switcher.motor_bridge.initialize.assert_not_awaited()
        assert not switcher._transition_lock.locked()
    finally:
        await _let_cut_short_commands_finish(switcher)
        await ble.disconnect_all()


def _fake_proc(root, own_pid: int, holder: bool) -> int:
    """A /proc tree: our own process and an idle one have the motor port open or nothing, a
    third (the stock motor service) has it open if `holder`, and one has no fd dir (vanished).
    Returns the third one's pid. The other pids are derived from `own_pid`, so they never collide
    with it."""
    import os as _os

    if _os.name == "nt":
        # Skipped here rather than on each caller: the "check_fails" case of the hung-teardown
        # test builds no /proc tree, and it still runs.
        pytest.skip("POSIX /proc fd symlinks (os.symlink needs a privilege or Developer Mode on Windows)")

    def process(pid, links, cmdline=b""):
        fd = root / str(pid) / "fd"
        fd.mkdir(parents=True)
        for i, target in enumerate(links):
            _os.symlink(target, fd / str(i))
        (root / str(pid) / "cmdline").write_bytes(cmdline)

    service = own_pid + 2
    process(own_pid, ["/dev/ttyACM0", "socket:[1]"])  # the daemon itself: never counted
    process(own_pid + 1, ["/dev/null", "pipe:[2]"])
    process(
        service,
        ["/dev/ttyACM0"] if holder else ["/dev/null"],
        b"com.riptlabs.mcb.service --rewritten-arg\0--some-arg\0",
    )
    (root / str(own_pid + 3)).mkdir()  # exited while listed: no fd dir
    (root / "self").mkdir()
    return service


def test_motor_port_holders_reads_the_fd_links(tmp_path):
    """Holders are named by pid and the first word of their command line only (its arguments can
    hold anything, and the result goes back in the HTTP error)."""
    import os as _os

    service = _fake_proc(tmp_path, _os.getpid(), holder=True)
    assert mode_switcher_mod._motor_port_holders(["/dev/ttyACM0"], str(tmp_path), _os.getpid()) == [
        f"{service} (com.riptlabs.mcb.service)"
    ]
    free = tmp_path / "free"
    free.mkdir()
    _fake_proc(free, _os.getpid(), holder=False)
    assert mode_switcher_mod._motor_port_holders(["/dev/ttyACM0"], str(free), _os.getpid()) == []


@pytest.mark.skipif(os.name == "nt", reason="POSIX shell and background jobs")
async def test_a_cut_short_command_is_tracked_until_its_pipes_close(tmp_path):
    """A real subprocess: its direct child (as the su client) is killed and reaped at once, while
    a background child it started (as the command Magisk runs) keeps the pipes open until the
    test releases it. The cleanup returns while that child still waits; the recorded future
    completes once it has exited."""
    import shlex

    release = tmp_path / "release"
    proc = await asyncio.create_subprocess_shell(
        "(while [ ! -e %s ]; do sleep 0.05; done) & exec sleep 100" % shlex.quote(str(release)),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    unfinished: list = []
    cleanup = asyncio.ensure_future(
        mode_switcher_mod._communicate_bounded(proc, "test command", 0.2, unfinished)
    )
    try:
        # Returns on the killed client's exit, not on the pipes, which stay open until released.
        await asyncio.wait({cleanup}, timeout=10.0)
        assert cleanup.done()
        with pytest.raises(mode_switcher_mod.SuCommandTimeout):
            cleanup.result()
        assert proc.returncode is not None
        [(what, fut)] = unfinished
        assert what == "test command" and not fut.done()  # the background child holds the pipes
        release.touch()
        await asyncio.wait_for(fut, 10.0)
    finally:
        release.touch()
        await asyncio.wait({cleanup}, timeout=5.0)
        if proc.returncode is None:
            proc.kill()


async def test_an_fd_link_that_cannot_be_read_leaves_the_motor_port_unchecked(
    monkeypatch, tmp_path
):
    """An fd link that can't be read (EACCES) may be the stock motor service's: the check can't
    tell, so the port counts as held."""
    import errno as _errno
    import os as _os

    service = _fake_proc(tmp_path, _os.getpid(), holder=False)
    real_readlink = _os.readlink

    def readlink(path, *args, **kwargs):
        if str(path).startswith(str(tmp_path / str(service))):
            raise PermissionError(_errno.EACCES, "Permission denied", str(path))
        return real_readlink(path, *args, **kwargs)

    monkeypatch.setattr(mode_switcher_mod.os, "readlink", readlink)
    with pytest.raises(PermissionError):
        mode_switcher_mod._motor_port_holders(["/dev/ttyACM0"], str(tmp_path), _os.getpid())
    monkeypatch.setattr(mode_switcher_mod, "PROC_ROOT", str(tmp_path))
    problem = await mode_switcher_mod._motor_port_still_held(["/dev/ttyACM0"])
    assert problem is not None and "could not check whether it is free" in problem


async def _let_cut_short_commands_finish(switcher, *procs) -> None:
    """Test cleanup: the commands the killed su clients of `procs` started exit (both pipes at
    EOF), and the switcher's pipe tasks for them complete, so none is left pending."""
    for proc in procs:
        proc.stdout.feed_eof()
        proc.stderr.feed_eof()
    futs = [fut for _what, fut in switcher._unfinished]
    if futs:
        await asyncio.wait(futs, timeout=1.0)


@pytest.mark.parametrize("cut", ["timed_out", "cancelled", "cancelled_while_reaping"])
async def test_a_stock_launch_cut_short_keeps_the_motor_port_closed_until_it_has_finished(
    monkeypatch, cut
):
    """Killing a timed-out (or cancelled) Stock launch's su client doesn't stop the command it
    started, which can still start Stock. A cancelled launch's su client is killed and reaped
    before the switch ends too, also when the cancellation comes while a timed-out one is being
    reaped. While that command still holds its pipes, Switch to Custom runs the teardown, BLE
    and the kiosk as usual but leaves the motor port closed and says why. Once the command has
    finished, the next Switch to Custom opens it."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    ble_start = AsyncMock(wraps=ble.start)
    monkeypatch.setattr(ble, "start", ble_start)
    launch = _hung_subprocess(
        command_runs_on=True, exits_after=1.0 if cut == "cancelled_while_reaping" else 0.0
    )
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=launch)):
            if cut == "timed_out":
                res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
                assert res["status"] == "error" and "did not finish within" in res["message"]
            else:
                stock = asyncio.ensure_future(switcher.switch_to_stock())
                if cut == "cancelled":
                    assert await _wait_for(lambda: launch.communicate.called)
                    await asyncio.sleep(0.02)  # waiting in communicate()
                else:
                    # Timed out: the su client is killed, and the switch waits for it to exit.
                    assert await _wait_for(lambda: launch.kill.called)
                    await asyncio.sleep(0.05)
                    assert launch.returncode is None
                stock.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await stock
        launch.kill.assert_called_once()
        assert launch.returncode == -9  # reaped before the switch ended
        assert not switcher._transition_lock.locked()

        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ) as kiosk:
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app launch that was cut short is still running" in res["message"]
        switcher.motor_bridge.initialize.assert_not_awaited()
        assert ble_start.await_count == 1
        assert kiosk.call_count == 1  # the kiosk is back on screen

        launch.stdout.feed_eof()  # the command su started has exited
        launch.stderr.feed_eof()
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "success"
        switcher.motor_bridge.initialize.assert_awaited_once()
    finally:
        await _let_cut_short_commands_finish(switcher, launch)
        await ble.disconnect_all()


async def test_a_stock_launch_cut_short_that_ends_during_the_teardown_still_keeps_the_port_closed(
    monkeypatch,
):
    """The command of a Stock launch cut short has to be over before Switch to Custom's teardown
    runs: if it ends during the teardown, its last step (`monkey`) may have started Stock again
    after the teardown stopped it, so the motor port stays closed for this switch."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    launch = _hung_subprocess(command_runs_on=True)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=launch)):
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
        assert res["status"] == "error"

        teardown = _ok_subprocess()

        async def teardown_runs():
            launch.stdout.feed_eof()  # the stale launch ends while the teardown runs
            launch.stderr.feed_eof()
            await asyncio.sleep(0.05)
            return (b"", b"")

        teardown.communicate = AsyncMock(side_effect=teardown_runs)
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=teardown)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app launch that was cut short is still running" in res["message"]
        switcher.motor_bridge.initialize.assert_not_awaited()
    finally:
        await _let_cut_short_commands_finish(switcher, launch)
        await ble.disconnect_all()


@pytest.mark.parametrize("port", ["free", "held", "check_fails", "teardown_runs_on"])
async def test_a_hung_stock_teardown_does_not_stop_the_switch_to_custom(monkeypatch, tmp_path, port):
    """A hung Stock teardown is killed after STOCK_TEARDOWN_TIMEOUT_SEC. If its command has
    finished and no other process has the motor port open, the switch goes on as before. If one
    does (the stock motor service), or that can't be checked, or the command the killed su
    started is still running (Stock may not be stopped yet), the motor link is not opened, but
    BLE and the kiosk still come back and the switch reports why."""
    import os as _os

    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    service = None
    if port == "check_fails":
        monkeypatch.setattr(mode_switcher_mod, "PROC_ROOT", str(tmp_path / "no-proc-here"))
    else:
        service = _fake_proc(tmp_path, _os.getpid(), holder=(port == "held"))
        monkeypatch.setattr(mode_switcher_mod, "PROC_ROOT", str(tmp_path))
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    ble_start = AsyncMock(wraps=ble.start)
    monkeypatch.setattr(ble, "start", ble_start)
    hung = _hung_subprocess(command_runs_on=(port == "teardown_runs_on"))
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ) as launch:
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        hung.kill.assert_called_once()
        assert ble_start.await_count == 1
        assert launch.call_count == 1  # the kiosk is back on screen either way
        if port == "free":
            assert res["status"] == "success"
            switcher.motor_bridge.initialize.assert_awaited_once()
            return
        assert res["status"] == "error"
        switcher.motor_bridge.initialize.assert_not_awaited()
        if port == "held":
            assert f"still held by pid {service} (com.riptlabs.mcb.service)" in res["message"]
        elif port == "teardown_runs_on":
            assert "Stock app teardown that was cut short is still running" in res["message"]
        else:
            assert "could not check whether it is free" in res["message"]
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


@pytest.mark.parametrize("cut", ["teardown", "kiosk_launch"])
async def test_a_custom_switch_command_cut_short_holds_the_switch_to_stock_until_it_has_finished(
    monkeypatch, cut
):
    """A Stock teardown or kiosk launch of a Switch to Custom that was cut short can still run
    after it: a late `am force-stop` would stop the Stock app a later Switch to Stock launched, a
    late `am start` would bring the kiosk over it. While that command still holds its pipes,
    Switch to Stock turns the weight off, then stops with an error before BLE or the motor port
    is released and without launching Stock. Once it has finished, the next one goes through."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    hung = _hung_subprocess(command_runs_on=True)
    teardown = hung if cut == "teardown" else _ok_subprocess()
    kiosk = hung if cut == "kiosk_launch" else _ok_subprocess()
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=teardown)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=kiosk)
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        hung.kill.assert_called_once()
        assert len([t for t in ble._tasks if not t.done()]) == 2

        switcher.motor_bridge.disable_resistance.reset_mock()
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
        assert res["status"] == "error"
        what = "Stock app teardown" if cut == "teardown" else "kiosk launch"
        assert f"the {what} that was cut short is still running" in res["message"]
        # The weight is off: zeroed first, and again after the wait.
        assert switcher.motor_bridge.disable_resistance.await_count == 2
        stock_launch.assert_not_called()
        assert "release_port" not in order
        assert len([t for t in ble._tasks if not t.done()]) == 2  # BLE is still up

        hung.stdout.feed_eof()  # the command su started has exited
        hung.stderr.feed_eof()
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
        assert res["status"] == "success"
        assert stock_launch.call_count == 1
        assert order[-1] == "release_port"
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


async def test_a_switch_to_stock_that_waited_for_an_earlier_command_zeroes_the_weight_again(
    monkeypatch,
):
    """Switch to Stock waits for a cut-short command after it has zeroed the weight, while the
    kiosk is still up, so the weight could be turned on meanwhile. When the command finishes
    during the wait, the weight is zeroed again before BLE and the motor port are released."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    hung = _hung_subprocess(command_runs_on=True)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"  # the teardown is still running

        monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 3.0)
        switcher.motor_bridge.disable_resistance = AsyncMock(
            side_effect=lambda: order.append("weight off")
        )

        def teardown_finishes():
            order.append("teardown finished")
            hung.stdout.feed_eof()
            hung.stderr.feed_eof()

        asyncio.get_running_loop().call_later(0.2, teardown_finishes)
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())):
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "success"
        assert order == [
            "weight off",
            "teardown finished",
            "weight off",
            "listener stopped",
            "listener stopped",
            "release_port",
        ]
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


@pytest.mark.parametrize("second_off", ["works", "fails"])
async def test_a_switch_to_stock_refused_after_its_wait_turns_the_weight_off_again_first(
    monkeypatch, second_off
):
    """The weight can be turned on while Switch to Stock waits for a cut-short command (the kiosk
    is still up). If the command is still running at the end of the wait, the switch zeroes the
    weight again before it refuses, so its "turned the weight off" holds. If that disengage fails
    with the weight on, it reports that failure instead, and never says the weight is off."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    motor = switcher.motor_bridge
    hung = _hung_subprocess(command_runs_on=True)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"  # the teardown is still running

        monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.5)
        offs = [0]

        async def disable_resistance():
            offs[0] += 1
            if offs[0] == 2 and second_off == "fails":
                order.append("weight off failed")
                raise RuntimeError("disengage write failed")
            motor.weight_enabled = False
            order.append("weight off")

        motor.disable_resistance = disable_resistance

        def weight_on():  # e.g. an enable from the kiosk during the wait
            motor.weight_enabled = True
            order.append("weight on")

        asyncio.get_running_loop().call_later(0.2, weight_on)
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "error"
        stock_launch.assert_not_called()
        assert "release_port" not in order
        if second_off == "works":
            assert order == ["weight off", "weight on", "weight off"]
            assert "still running" in res["message"]
            assert "stopped before releasing anything" in res["message"]
            assert motor.weight_enabled is False
        else:
            assert order == ["weight off", "weight on", "weight off failed"]
            assert "disengage write failed" in res["message"]
            assert "weight off" not in res["message"]
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


@pytest.mark.parametrize(
    "off", ["works", "latch_stays_on", "fails", "fails_with_the_latch_on_unrecorded"]
)
async def test_a_custom_switch_that_leaves_the_port_closed_turns_a_live_controllers_weight_off(
    monkeypatch, off
):
    """Switch to Custom while already in Custom, with the weight on: if this switch leaves the
    motor port closed (here a Stock teardown cut short still runs), there is no re-init and so
    none of its disengage, and the controller already open stays live. The switch sends it a
    WEIGHT OFF instead, and says the board hasn't confirmed it, or that its latest reading still
    shows the weight on (the write returned, the latch didn't drop). If the write fails, it says
    the weight may be on, also when only the board's latch reads on (it latched on by itself
    while the daemon recorded the weight off)."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    if off == "fails_with_the_latch_on_unrecorded":
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
        log: list = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
        )
        await bridge.initialize()
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
    else:
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    if off == "latch_stays_on":
        ctrl.disable_takes_effect = False
    elif off != "works":

        def disable_eio():
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.disable_resistance = disable_eio
    ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    hung = _hung_subprocess(command_runs_on=True)
    try:
        mark = len(log)
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app teardown that was cut short is still running" in res["message"]
        # Deploy 12: the switch's own disengage at its start (dsx.77), then this path's WEIGHT
        # OFF (#125 c37551ff), which is the one this test is about.
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        if off == "works":
            assert bridge.weight_enabled is False
            assert ctrl.telemetry.device_enabled is False
            assert "may be on" not in res["message"]
            assert "WEIGHT OFF was sent but not yet confirmed by the board" in res["message"]
        elif off == "latch_stays_on":
            assert ctrl.telemetry.device_enabled is True
            assert (
                "not yet confirmed (the board's latest reading still shows the weight on)"
                in res["message"]
            )
        else:
            assert bridge.state == "FAULT"
            # Possibly on, also when only the latch read on: the write failed.
            assert bridge.weight_enabled is True
            assert "WEIGHT OFF failed too" in res["message"]
            assert "the weight may be on" in res["message"]
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["latch_drops", "latch_stays_on"])
async def test_a_switch_to_stock_refused_for_an_earlier_command_says_only_what_it_knows(
    monkeypatch, board
):
    """Switch to Stock refused because an earlier command is still running has sent WEIGHT OFF,
    but a returned write is no proof the board disengaged and it waits for no reading after it:
    the error says WEIGHT OFF was sent and not confirmed, and never that the weight is off.

    Deploy 12: [latch_stays_on] no longer reaches the earlier-command check: the zero after the
    switch's own disengage lets the board confirm the latch off, it doesn't, and the refusal to
    hand the motor to Stock comes first (the "latest reading still shows the weight on" wording
    is covered on Custom's port-closed path)."""
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    if board == "latch_stays_on":
        ctrl.disable_takes_effect = False
    ble = MagicMock()
    ble.disconnect_all = AsyncMock()
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    # A cut-short teardown, still running.
    teardown_runs = asyncio.get_running_loop().create_future()
    switcher._unfinished.append((mode_switcher_mod.STOCK_TEARDOWN, teardown_runs))
    try:
        mark = len(log)
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "error"
        stock_launch.assert_not_called()
        ble.disconnect_all.assert_not_awaited()
        assert "turning the weight off" not in res["message"]
        assert "weight is off" not in res["message"]
        writes = _motor_writes(log, "ctrl", mark)
        if board == "latch_stays_on":
            # Deploy 12: the latch still reads on after the zeros (and the board didn't confirm
            # it off), so the refusal to hand the motor to Stock comes first, before the earlier
            # command is even looked at.
            assert "not handing the motor to Stock" in res["message"]
            # The switch's own disengage (dsx.77), then the zero's confirm.
            assert writes == ["disable_resistance"] * 2
            assert bridge.state == "FAULT" and bridge.weight_possibly_on() is True
        else:
            assert "Stock app teardown that was cut short is still running" in res["message"]
            # Deploy 12: the switch's own disengage (dsx.77), then the two zeros.
            assert writes == ["disable_resistance"] * 3
            assert "WEIGHT OFF was sent but not yet confirmed by the board" in res["message"]
    finally:
        teardown_runs.set_result(None)
        await _stop_loop(bridge)


async def test_a_switch_to_stock_refused_after_a_weight_off_that_failed_says_it_was_not_sent(
    monkeypatch,
):
    """A WEIGHT OFF that fails while the weight is recorded off (e.g. the link is lost) lets
    Switch to Stock go on. If it then stops for an earlier command still running, its error says
    the WEIGHT OFF could not be sent, not that it was."""
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    motor = switcher.motor_bridge
    motor._controller = object()  # a motor link is still open (here: lost)
    motor.disable_resistance = AsyncMock(
        side_effect=RuntimeError("Motor board link lost: cannot send disengage")
    )
    # A cut-short teardown, still running.
    teardown_runs = asyncio.get_running_loop().create_future()
    switcher._unfinished.append((mode_switcher_mod.STOCK_TEARDOWN, teardown_runs))
    try:
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "error"
        assert "still running" in res["message"]
        stock_launch.assert_not_called()
        assert "WEIGHT OFF could not be sent (Motor board link lost" in res["message"]
        assert "was sent" not in res["message"]
    finally:
        teardown_runs.set_result(None)
        await ble.disconnect_all()


async def test_switch_to_stock_stops_when_its_weight_off_fails_and_the_board_reads_the_latch_on(
    monkeypatch,
):
    """Switch to Stock goes on past a failed WEIGHT OFF only while the weight is off. The daemon's
    record (weight_enabled) misses a latch the board set by itself: with the write failed (FAULT)
    and the board's newest sample reading on, the switch stops before BLE or the motor port is
    released, and the error doesn't say the weight is off."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    await bridge.initialize()
    ble = MagicMock()
    ble.disconnect_all = AsyncMock()
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself

        def disable_eio():
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.disable_resistance = disable_eio
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "error"
        assert "weight off" not in res["message"]
        stock_launch.assert_not_called()
        ble.disconnect_all.assert_not_awaited()
        assert bridge._controller is ctrl and bridge.state == "FAULT"  # the port is still ours
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("latch", ["off", "on"])
async def test_a_custom_switch_that_leaves_the_port_closed_sends_nothing_on_a_read_only_link(
    monkeypatch, latch
):
    """On a read-only link (swolectl refuses every motor command, disable included) the
    port-closed path of Switch to Custom sends no WEIGHT OFF, as the automatic cutoffs don't: it
    would only be refused and put an idle bridge in FAULT. If the board reads its latch on, the
    error says the weight may be on, also while the bridge still records it idle and off."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    refused: list = []

    def disable_refused():
        refused.append("disable_resistance")
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = disable_refused
    bridge = MotorBridge(cfg, controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    await bridge.initialize()
    ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    hung = _hung_subprocess(command_runs_on=True)
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        refused.clear()  # the startup bring-up's own attempt
        if latch == "on":
            ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app teardown that was cut short is still running" in res["message"]
        assert refused == []
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert ("the weight may be on" in res["message"]) is (latch == "on")
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["latch_stays_on", "off_frame_comes_late"])
async def test_a_switch_to_stock_whose_wait_ends_with_the_latch_on_does_not_release_the_port(
    monkeypatch, board
):
    """Deploy 12 merge of #125 rounds 2-4: Switch to Stock waits for an earlier cut-short
    teardown after its first zero (#125), and refuses to hand the motor to Stock while the weight
    may be on (deploy 12). If the board latches on by itself during that wait and its latch still
    reads on after the second zero's write returned (the bridge still records idle and off, not
    FAULT), the switch lets the board confirm it off; it doesn't, so the bridge goes to FAULT with
    the weight possibly on and the switch stops before BLE or the port is released. Fails if the
    refusal only follows the first zero, or if "possibly on" counts the latch only in FAULT.

    [off_frame_comes_late]: the board obeys, but its off sample arrives 40 ms after the write
    returned (as on real hardware): the switch waits for the board to confirm it and goes on,
    instead of refusing on a sample from before the write."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    await bridge.initialize()
    ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    hung = _hung_subprocess(command_runs_on=True)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"  # the teardown is still running
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False

        monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 3.0)
        loop = asyncio.get_running_loop()
        real_off = bridge.disengage_and_confirm
        zeros: list = []

        def latch_on_by_itself():  # e.g. a handle button the firmware handles
            if board == "latch_stays_on":
                ctrl.disable_takes_effect = False
            else:
                ctrl.disable_off_delay = 0.04
            ctrl._new_sample(device_enabled=True)

        def teardown_finishes():
            hung.stdout.feed_eof()
            hung.stderr.feed_eof()

        async def zero(**kwargs):
            confirmed = await real_off(**kwargs)
            zeros.append(confirmed)
            if len(zeros) == 2:  # the first zero (after the switch's own disengage): the wait follows
                loop.call_later(0.05, latch_on_by_itself)
                loop.call_later(0.3, teardown_finishes)
            return confirmed

        monkeypatch.setattr(bridge, "disengage_and_confirm", zero)
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        # the opening disengage, then the two zeros, each confirmed by the board (or not)
        assert zeros == [True, True, board != "latch_stays_on"]
        if board == "latch_stays_on":
            assert res["status"] == "error"
            assert "not handing the motor to Stock" in res["message"]
            stock_launch.assert_not_called()
            assert bridge._controller is ctrl and bridge.state == "FAULT"  # the port is ours
            assert bridge.weight_possibly_on() is True
        else:
            assert res["status"] == "success", res
            assert stock_launch.call_count == 1
            assert bridge.state == "STOCK_MODE"
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await _stop_loop(bridge)


@pytest.mark.parametrize("during", ["the_switch_disengage", "the_zero_confirm"])
async def test_weight_off_is_not_delayed_while_switch_to_stock_waits_for_the_board(
    monkeypatch, during
):
    """Deploy 12 review of the #125 rounds 2-4 merge: Switch to Stock waits up to
    LINK_DISENGAGE_CONFIRM_SEC for the board to confirm the latch off, twice when it stays on (the
    switch's own disengage, then the zero's confirm). A WEIGHT OFF during either wait goes
    through at once (the wait holds only the transition lock, never the command lock), and a
    handle press then never engages. Fails if a confirm holds _cmd_lock through its wait."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    await bridge.initialize()
    assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    ctrl.disable_takes_effect = False
    ctrl._new_sample(device_enabled=True)  # the board latched on by itself and stays on
    ble = MagicMock()
    ble.disconnect_all = AsyncMock()
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    writes_before = 1 if during == "the_switch_disengage" else 2  # 2: disengage, then zero's confirm
    switch = None
    try:
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            mark = len(log)
            switch = asyncio.ensure_future(switcher.switch_to_stock())
            assert await _wait_for(
                lambda: len(_motor_writes(log, "ctrl", mark)) >= writes_before, timeout=4.0
            )
            await asyncio.sleep(0.1)  # inside that confirm's wait
            assert len(_motor_writes(log, "ctrl", mark)) == writes_before
            started = time.monotonic()
            await bridge.disable_resistance()
            assert time.monotonic() - started < 0.15
            try:
                await bridge.toggle_resistance(from_button=True)
            except Exception:
                pass  # refused is fine; it must not engage
            res = await asyncio.wait_for(switch, timeout=5.0)
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
        assert res["status"] == "error" and "not handing the motor to Stock" in res["message"]
        stock_launch.assert_not_called()
    finally:
        if switch is not None and not switch.done():
            switch.cancel()
        await _stop_loop(bridge)


@pytest.mark.parametrize("cut", ["kiosk_launch", "stock_launch"])
async def test_a_command_cut_short_holds_only_the_switch_it_could_undo(monkeypatch, cut):
    """A kiosk launch cut short can't take the motor port, so the next Switch to Custom still
    brings the motor up. A Stock launch cut short only starts Stock, so the next Switch to Stock
    still goes through."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    hung = _hung_subprocess(command_runs_on=True)
    again = switcher.switch_to_custom if cut == "kiosk_launch" else switcher.switch_to_stock
    try:
        if cut == "kiosk_launch":
            with patch(
                "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
            ), patch("asyncio.create_subprocess_exec", AsyncMock(return_value=hung)):
                res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        else:
            with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)):
                res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
        assert res["status"] == "error" and "did not finish within" in res["message"]
        assert len(switcher._unfinished) == 1  # tracked, still running

        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ), patch("asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())):
            res = await asyncio.wait_for(again(), timeout=5.0)
        assert res["status"] == "success"
        if cut == "kiosk_launch":
            assert switcher.motor_bridge.initialize.await_count == 2
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


@pytest.mark.asyncio
async def test_mode_switcher_mock_and_hardware_transitions():
    # Mock mode transition
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.initialize()
    await bridge.enable_resistance()
    ble = BLEHandleManager(make_test_config(mock_mode=True), lambda _: None, mock_mode=True)
    await ble.start()
    switcher = ModeSwitcher(bridge, ble, "http://localhost:3000")

    stock_res = await switcher.switch_to_stock()
    assert stock_res["status"] == "success"
    assert stock_res["mode"] == "STOCK"
    assert bridge.weight_enabled is False
    assert bridge.state == "STOCK_MODE"

    custom_res = await switcher.switch_to_custom()
    assert custom_res["status"] == "success"
    assert custom_res["mode"] == "CUSTOM"
    assert bridge.state == "IDLE_WEIGHT_OFF"

    await bridge.release_port()

    # Non-mock transition checks su -c subprocess calls with fake controller
    fake_ctrl = MagicMock()
    fake_ctrl.get_board_info = AsyncMock(
        return_value=SimpleNamespace(board="501-0100_rev004", firmware="5.2.18.0")
    )
    fake_ctrl.bring_up = AsyncMock()
    fake_ctrl.disable_power = AsyncMock()
    fake_ctrl.close = AsyncMock()
    fake_ctrl.read_telemetry_frame = AsyncMock(return_value={})
    # A cold board: its firmware is verified from its announcement (a MagicMock's isn't a version)
    fake_ctrl.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")

    hw_bridge = MotorBridge(make_test_config(mock_mode=False), controller=fake_ctrl)
    stream = _SampleStream(fake_ctrl, device_enabled=False)
    try:
        await hw_bridge.initialize()
        hw_ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
        hw_switcher = ModeSwitcher(hw_bridge, hw_ble, "http://192.168.1.50:3000")

        mock_proc = MagicMock()
        mock_proc.returncode = 0
        mock_proc.communicate = AsyncMock(return_value=(b"ok", b""))

        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=mock_proc)) as sub_mock:
            res = await hw_switcher.switch_to_stock()
            assert res["status"] == "success"
            assert hw_bridge.state == "STOCK_MODE"
            stock_cmd = sub_mock.call_args.args[0]
            assert "pm enable com.tonal.apps.machineclient2.beta" in stock_cmd
            assert "pm enable com.riptlabs.mcb.service" in stock_cmd
            assert "pm enable com.tonal.app" in stock_cmd
    finally:
        stream.stop()

    hw_bridge._controller = fake_ctrl
    stream2 = _SampleStream(fake_ctrl, device_enabled=False)
    try:
        # The kiosk relaunch is an exec of su: stubbed too, so no real su runs on the test host.
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=mock_proc)
        ) as sub_mock, patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=mock_proc)
        ) as exec_mock:
            custom_res = await hw_switcher.switch_to_custom()
            assert custom_res["status"] == "success"
            teardown_cmd = sub_mock.call_args_list[0].args[0]
            assert "pm disable com.riptlabs.mcb.service" in teardown_cmd
            assert "pm disable com.tonal.apps.machineclient2.beta" in teardown_cmd
            assert "pm disable com.tonal.app" in teardown_cmd
            launch_args = exec_mock.call_args.args
            assert launch_args[:2] == ("su", "-c")
            assert "am start -n com.swonal.kiosk/" in launch_args[2]
    finally:
        stream2.stop()
        await hw_bridge.release_port()


def test_fastapi_rest_and_websocket_integration(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        health = client.get("/health")
        assert health.status_code == 200
        body = health.json()
        assert body["status"] == "ok"
        assert body["mock_mode"] is True
        assert body["mode"] == "CUSTOM"

        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "ping"})
            got_pong = False
            got_telemetry = False
            for _ in range(10):
                msg = ws.receive_json()
                if msg.get("type") == "pong":
                    got_pong = True
                elif msg.get("type") == "telemetry":
                    got_telemetry = True
                if got_pong and got_telemetry:
                    break
            assert got_pong is True
            assert got_telemetry is True

            ws.send_json(
                {
                    "type": "set_weight",
                    "weight_lb": 75,
                    "profile": "chains",
                    "modifier_pct": 25,
                }
            )
            ws.send_json({"type": "enable_weight"})

            saw_enabled = False
            for _ in range(15):
                msg = ws.receive_json()
                if msg.get("type") == "telemetry" and msg.get("weight_enabled"):
                    assert msg["target_weight_lb"] == 75.0
                    assert msg["profile_mode"] == "chains"
                    saw_enabled = True
                    break
            assert saw_enabled is True

            # Trigger simulated BLE emergency_stop via REST
            ble_resp = client.post("/api/mock/ble-event", json={"action": "emergency_stop"})
            assert ble_resp.status_code == 200
            assert daemon_main.motor.weight_enabled is False

        stock_resp = client.post("/api/mode/stock")
        assert stock_resp.status_code == 200
        assert stock_resp.json()["mode"] == "STOCK"

        custom_resp = client.post("/api/mode/custom")
        assert custom_resp.status_code == 200
        assert custom_resp.json()["mode"] == "CUSTOM"

        cal_resp = client.get("/api/calibration")
        assert cal_resp.status_code == 200
        cal_body = cal_resp.json()
        assert cal_body["zero_offsets"] == {"left": 0.0, "right": 0.0}
        assert isinstance(cal_body["bar_tilt_dwell_ms"], int)
        assert cal_body["bar_tilt_dwell_ms"] == 250

        zero_resp = client.post("/api/calibration/zero")
        assert zero_resp.status_code == 200
        assert zero_resp.json()["status"] == "calibrated"

        # Dedicated safety-critical /api/motor/disable endpoint works in mock mode
        asyncio.run(daemon_main.motor.enable_resistance())
        assert daemon_main.motor.weight_enabled is True
        dis_resp = client.post("/api/motor/disable")
        assert dis_resp.status_code == 200
        assert dis_resp.json()["weight_enabled"] is False
        assert daemon_main.motor.weight_enabled is False


def test_motor_disable_in_stock_mode_with_the_weight_possibly_on_is_not_acknowledged(monkeypatch):
    """After a release that left the weight counted as possibly on, the port is with the Stock
    app: a WEIGHT OFF can't be sent, so /api/motor/disable answers 503 (the kiosk's fail-safe
    client keeps retrying on a non-2xx) and the weight stays counted as possibly on. A
    maintenance-lock acquire is 503 too (the lock is set, the weight possibly on); its release
    is a 200. With the weight counted off, Stock mode's WEIGHT OFF and lock acquire are 200s."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        motor = daemon_main.motor
        saved = (motor.mock_mode, motor._controller, motor.state, motor.weight_enabled)
        try:
            motor.mock_mode = False
            motor._controller = None
            motor.state = "STOCK_MODE"
            motor.weight_enabled = True
            resp = client.post("/api/motor/disable")
            assert resp.status_code == 503
            assert "released to Stock mode" in resp.json()["detail"]
            assert motor.weight_enabled is True and motor.state == "STOCK_MODE"
            # The maintenance lock (the kiosk's app updater): set, but not acknowledged.
            resp = client.post("/api/motor/maintenance", json={"locked": True})
            assert resp.status_code == 503
            assert "released to Stock mode" in resp.json()["detail"]
            assert motor.maintenance_locked is True and motor.weight_enabled is True
            resp = client.post("/api/motor/maintenance", json={"locked": False})
            assert resp.status_code == 200 and resp.json()["maintenance_locked"] is False
            motor.weight_enabled = False
            resp = client.post("/api/motor/disable")
            assert resp.status_code == 200
            assert resp.json()["weight_enabled"] is False
            resp = client.post("/api/motor/maintenance", json={"locked": True})
            assert resp.status_code == 200 and resp.json()["maintenance_locked"] is True
        finally:
            motor.maintenance_locked = False
            motor.mock_mode, motor._controller, motor.state, motor.weight_enabled = saved
            motor.mock_mode = True


def test_mock_endpoints_rejected_on_live_hardware_and_motor_disable_works(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        # Simulate live hardware mode (mock_mode = False, ble = None)
        daemon_main.motor.mock_mode = False
        orig_ble = daemon_main.ble
        daemon_main.ble = None
        try:
            assert client.post("/api/mock/ble-event", json={"action": "toggle_weight"}).status_code == 403
            bar_tilt = client.post("/api/mock/bar-tilt", json={"auto_enable": True, "delta": 48.0})
            assert bar_tilt.status_code == 403
            assert daemon_main.motor.weight_enabled is False
            assert client.post("/api/mock/arm-positions", json={"height_left": 2}).status_code == 403

            # Dedicated /api/motor/disable STILL works when mock_mode=False and ble=None
            daemon_main.motor.weight_enabled = True
            daemon_main.motor.state = "ACTIVE_WEIGHT_ON"
            dis_resp = client.post("/api/motor/disable")
            assert dis_resp.status_code == 200
            assert dis_resp.json()["weight_enabled"] is False
            assert daemon_main.motor.weight_enabled is False
        finally:
            daemon_main.ble = orig_ble
            daemon_main.motor.mock_mode = True


@pytest.mark.asyncio
async def test_swolectl_arm_sensor_packets_and_sync_controller_telemetry():
    # 1. Verify raw 0x1020 / 0x1021 / 0x1025 decoders match swolectl wire format
    assert decode_cart_position(bytes([3, 5])) == (3, 5)
    assert decode_column_rotation(bytes([0, 2, 1, 1])) == (2, False, 1, True)
    # 0x1025: telescope=2, angle=1, side=0 (left), rot_locked=1 (bit 20), both_locked=1 (bit 21)
    left_locked_word = (2) | (1 << 8) | (0 << 16) | (1 << 20) | (1 << 21)
    left_arm = decode_arm_position(left_locked_word.to_bytes(4, "little"))
    assert left_arm["side"] == "left"
    assert left_arm["angle"] == 1
    assert left_arm["is_rotation_locked"] is True
    assert left_arm["is_rotation_and_telescope_locked"] is True

    # Right arm unlocked (bit 21 = 0)
    right_unlocked_word = (2) | (2 << 8) | (1 << 16) | (1 << 20)
    right_arm = decode_arm_position(right_unlocked_word.to_bytes(4, "little"))
    assert right_arm["side"] == "right"
    assert right_arm["angle"] == 2
    assert right_arm["is_rotation_and_telescope_locked"] is False

    # 2. Verify MotorBridge reads live swolectl.Controller attributes (sync API, no read_telemetry_frame)
    class FakeSwolectlController:
        def __init__(self):
            import threading

            self.sample_lock = threading.Lock()  # shared with _SampleStream
            self.brought_up = False
            self.closed = False
            self.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
            self.cart_position = SimpleNamespace(left=1, right=9)
            self.column_rotation = SimpleNamespace(
                left_position=0,
                left_unlocked=True,
                right_position=0,
                right_unlocked=True,
            )
            self.arm_positions = {
                "left": SimpleNamespace(
                    telescope_position=2,
                    rotation_position=37,
                    is_rotation_locked=False,
                    is_rotation_and_telescope_locked=False,
                ),
                "right": SimpleNamespace(
                    telescope_position=6,
                    rotation_position=138,
                    is_rotation_locked=False,
                    is_rotation_and_telescope_locked=False,
                ),
            }
            self.telemetry = SimpleNamespace(
                left_cable_position=12.4,
                right_cable_position=12.6,
                left_cable_speed=5.2,
                right_cable_speed=5.1,
                applied_resistance_lb=45.0,
                rep_count=3,
                device_enabled=True,
            )

        def bring_up(self):
            self.brought_up = True

        def enable_resistance(self):
            with self.sample_lock:
                self.telemetry.device_enabled = True

        def disable_resistance(self):
            with self.sample_lock:
                self.telemetry.device_enabled = False

        def close(self):
            self.closed = True

    ctrl = FakeSwolectlController()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    stream = _SampleStream(ctrl, lock=ctrl.sample_lock)
    try:
        await bridge.initialize()
    finally:
        stream.stop()
    assert ctrl.brought_up is True
    assert bridge.state == "IDLE_WEIGHT_OFF"
    assert ctrl.telemetry.device_enabled is False  # the bring-up disengaged first
    ctrl.telemetry.device_enabled = True  # weight on again for the frame checks below

    # Simulate live Tonal V1 0x1021 raw wire format (from libmcb-service.so @ 0x4d328):
    # [left_unlk, left_R, right_unlk, right_R]
    bridge._on_swolectl_frame(
        SimpleNamespace(message_type=MSG_COLUMN_ROTATION, payload=bytes.fromhex("00010003"), source=2)
    )
    frame = bridge._build_frame_from_swolectl()
    assert frame.arm_positions.height == {"left": 1, "right": 9}
    assert frame.arm_positions.rotation == {
        "left": 1,
        "right": 3,
        "left_unlocked": False,
        "right_unlocked": False,
    }
    assert frame.arm_positions.angle == {"left": 1, "right": 5}
    assert frame.rep_count == 3
    assert frame.applied_resistance_lb == 45.0

    # Verify live capture: Left=5, Right=3 -> 00050003
    bridge._on_swolectl_frame(
        SimpleNamespace(message_type=MSG_COLUMN_ROTATION, payload=bytes.fromhex("00050003"), source=2)
    )
    frame_r53 = bridge._build_frame_from_swolectl()
    assert frame_r53.arm_positions.rotation["left"] == 5
    assert frame_r53.arm_positions.rotation["right"] == 3

    # 0x2003 button frames (Tonal V1, fw 5.2.18.0): [8] = (button << 4) | event (1=press, 3=release),
    # [9] = 0x01/0x00 for handles + bar button, 0x21/0x20 for the arm rotation-release button.
    btn_events = []
    bridge.register_ble_button_callback(lambda ev: btn_events.append(ev))

    def send_button(hex_payload: str) -> None:
        bridge._last_mcb_button_ts = 0.0  # bypass the 0.4 s debounce between test frames
        bridge._on_swolectl_frame(
            SimpleNamespace(message_type=0x2003, payload=bytes.fromhex(hex_payload), source=2)
        )

    # Arm rotation-release button (adjusting an arm): press + release must NOT toggle weight
    send_button("ed232000c800030001210000fe130100fe130100")
    send_button("ed232000c8000300032000009815010098150100")
    send_button("ed232000c800030002210000a0150100a0150100")
    assert btn_events == []

    # Handle button 1 (one end): press toggles, release does not
    send_button("aabbcc002c01030001010000ffffffff65010000")
    send_button("aabbcc002c010300030000001101000065010000")
    assert len(btn_events) == 1
    assert btn_events[0]["action"] == "toggle_weight"

    # Handle button 2 (other end, [8] = 0x11 press / 0x13 release): also toggles, like the stock app
    send_button("aabbcc002c01030011010000ffffffff65010000")
    send_button("aabbcc002c010300130000001101000065010000")
    assert len(btn_events) == 2

    # Bar button press toggles
    send_button("ddeeff004c040200010100002505000025050000")
    assert len(btn_events) == 3

    # Simulate physical user unlocking right arm telescope/rotation pin (raw_flags bit 20/21 set)
    ctrl.arm_positions["right"].is_rotation_locked = True
    ctrl.arm_positions["right"].is_rotation_and_telescope_locked = True
    frame_unlk = bridge._build_frame_from_swolectl()
    assert frame_unlk.arm_positions.rotation["left_unlocked"] is False
    assert frame_unlk.arm_positions.rotation["right_unlocked"] is True

    # Simulate raw packet updates (0x1021 wire format: [left_unlk, left_pos, right_unlk, right_pos])
    bridge.update_hardware_arm_packet(MSG_CART_POSITION, bytes([4, 4]))
    bridge.update_hardware_arm_packet(MSG_COLUMN_ROTATION, bytes([1, 3, 0, 3]))
    bridge.update_hardware_arm_packet(MSG_ARM_POSITION, left_locked_word.to_bytes(4, "little"))
    assert bridge._hardware_arm_positions.height == {"left": 4, "right": 4}
    assert bridge._hardware_arm_positions.rotation["left_unlocked"] is True
    assert bridge._hardware_arm_positions.rotation["right_unlocked"] is False

    # Verify NaN and Infinity resistance are rejected by safety bounds
    with pytest.raises(ValueError, match="Non-finite"):
        await bridge.set_target_weight(float("nan"))
    with pytest.raises(ValueError, match="Non-finite"):
        await bridge.set_target_weight(float("inf"))

    await bridge.release_port()
    assert ctrl.closed is True


def test_arm_angle_detent_folded_is_distinct_from_pointing_down():
    # Tonal V1 (fw 5.2.18.0) detents: 1 = folded, 2 = down ... 6 = up, 0 = between
    assert decode_telescope_angle_notch(1) == ANGLE_FOLDED == 0
    assert decode_telescope_angle_notch(2) == 1
    assert decode_telescope_angle_notch(4) == 3
    assert decode_telescope_angle_notch(6) == 5
    assert decode_telescope_angle_notch(7) == 5
    assert decode_telescope_angle_notch(0) is None


@pytest.mark.asyncio
async def test_swolectl_folded_arm_reports_angle_zero_and_between_keeps_last():
    arms = {
        side: SimpleNamespace(
            telescope_position=2,
            rotation_position=36,
            is_rotation_locked=False,
            is_rotation_and_telescope_locked=False,
        )
        for side in ("left", "right")
    }
    ctrl = SimpleNamespace(
        cart_position=SimpleNamespace(left=1, right=1),
        column_rotation=None,
        arm_positions=arms,
    )
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    assert bridge._read_swolectl_arm_positions().angle == {"left": 1, "right": 1}

    arms["left"].telescope_position = 1  # folded
    arms["right"].telescope_position = 0  # between detents
    assert bridge._read_swolectl_arm_positions().angle == {"left": 0, "right": 1}

    # Raw 0x1025 packet path: folded left arm (detent 1, degrees byte 4)
    folded_word = (1) | (4 << 8) | (0 << 16)
    bridge.update_hardware_arm_packet(MSG_ARM_POSITION, folded_word.to_bytes(4, "little"))
    assert bridge._hardware_arm_positions.angle["left"] == 0


def test_cached_arm_positions_keep_real_rotation_and_folded_angle(tmp_path):
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=SimpleNamespace())
    bridge._arm_cache_path = tmp_path / "arms.json"
    bridge._arm_cache_path.write_text(
        '{"height": {"left": 9, "right": 1}, "rotation": {"left": 5, "right": 4},'
        ' "angle": {"left": 0, "right": 3}}',
        encoding="utf-8",
    )
    arms = bridge._load_cached_arm_positions()
    assert (arms.rotation.left, arms.rotation.right) == (5, 4)
    assert arms.angle == {"left": 0, "right": 3}


def test_librespot_bridge_endpoints(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        st = client.get("/api/spotify/status")
        assert st.status_code == 200
        body = st.json()
        assert body["device_name"] == "Tonal Speakers"
        assert body["pcm_stream_port"] == 41478

        auth_res = client.post("/api/spotify/auth", json={"access_token": "mock-keymaster-token"})
        assert auth_res.status_code == 200
        assert auth_res.json()["authenticated_user"] == "mock-spotify-user"

        wake_res = client.post("/api/spotify/wake")
        assert wake_res.status_code == 200
        assert wake_res.json()["running"] is True


async def test_inactivity_auto_cutoff_disables_resistance():
    cfg = make_test_config(mock_mode=True)
    cfg.setdefault("safety", {})["inactivity_cutoff_sec"] = 45.0
    bridge = MotorBridge(cfg)
    bridge.state = "IDLE_WEIGHT_OFF"
    events = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))

    await bridge.enable_resistance()
    assert bridge.weight_enabled is True

    # First check establishes baseline cable position
    assert await bridge._check_inactivity_safety(10.0, 10.0, 0.0, 0.0) is False
    assert bridge.weight_enabled is True

    # Simulate 46 seconds elapsed with stationary cables -> must auto-disengage
    bridge._last_cable_activity_ts -= 46.0
    assert await bridge._check_inactivity_safety(10.2, 10.1, 0.0, 0.0) is True
    await bridge._settle_loop_stop()
    assert bridge.weight_enabled is False
    assert any(ev.get("reason") == "INACTIVITY_AUTO_CUTOFF" for ev in events)


async def test_maintenance_lock_disengages_and_blocks_enable():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True

    res = await bridge.set_maintenance_lock(True)
    assert res["maintenance_locked"] is True
    assert res["weight_enabled"] is False
    assert bridge.weight_enabled is False

    with pytest.raises(RuntimeError, match="maintenance lock"):
        await bridge.enable_resistance()

    await bridge.set_maintenance_lock(False)
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True


# --- Motor serial link loss (Tonal V1 fw 5.2.18.0: the board resets its USB link after ~3 s of
# host silence and re-enumerates; the old serial handle then fails every write with EIO) --------

import threading

import src.motor_bridge as motor_bridge_mod
from swolectl.controller import ControllerError


_LINK_FAKES: list = []


@pytest.fixture(autouse=True)
def _stop_link_fake_readers():
    """Stop every fake reader thread a test created, including replacements the bridge never got."""
    yield
    while _LINK_FAKES:
        fake = _LINK_FAKES.pop()
        fake._stop.set()
        fake._thread.join(timeout=1.0)


_RX_OTHER_FRAME = SimpleNamespace(message_type=0x1025)  # e.g. electrical telemetry
_RX_MOTOR_FRAME = SimpleNamespace(message_type=0x1024)


def _rx_record(ctrl):
    """`ctrl`'s receive-order record (see _RxOrder), given one if it has none. Give it before
    the write whose confirmation a test checks: a mark taken without one has nothing after it."""
    rx = getattr(ctrl, "swonal_rx_order", None)
    if not isinstance(rx, motor_bridge_mod._RxOrder):
        rx = motor_bridge_mod._RxOrder()
        rx.controller = ctrl
        ctrl.swonal_rx_order = rx
    return rx


def _rx_read(rx, pending: int, size: int) -> None:
    """One read, as _RxCountingTransport records it: issued, in_waiting read, returned."""
    rx.on_read_pending(rx.on_read_issue(), pending)
    rx.on_read_return(size)


def _rx_deliver(ctrl, sample) -> None:
    """Deliver `sample` the way swolectl's reader does, sent after a disengage write that
    returned before this call: a read of 600 bytes of other frames issued now with nothing
    waiting (the first read after a mark sets its threshold), then a read with a frame before
    it in the chunk and the motor frame (stored in `telemetry`, then placed by the
    receive-order record), past the threshold by more than a maximal frame. Gives `ctrl` a
    record if it has none."""
    rx = _rx_record(ctrl)
    _rx_read(rx, 0, 600)
    rx.on_frame(_RX_OTHER_FRAME)
    _rx_read(rx, 0, 600)
    rx.on_frame(_RX_OTHER_FRAME)
    ctrl.telemetry = sample
    rx.on_frame(_RX_MOTOR_FRAME)


class LinkFakeController:
    """swolectl-like sync controller whose serial link can be 'reset'.

    Its reader thread starts streaming samples in __init__, so seed the board's latch with
    `latch_on`, not by mutating `telemetry` afterwards: the reader rebuilds the sample from a copy
    and can overwrite an unlocked change. Later changes go through _new_sample() (under the lock).

    It keeps the daemon's receive-order record (swonal_rx_order, see _RxOrder) as swolectl's
    transport and frame callback would: each new sample is one read of 600 bytes past what
    buffer_sample() left waiting in the kernel buffer (pending at its issue), decoding those
    frames first, then a non-motor frame, then the new motor frame. The first read after a mark
    only sets its threshold, so the second sample after a write is the first that counts. decode_late() decodes a frame from the read that
    already returned (no new read), as swolectl does with the rest of a chunk.
    """

    def __init__(self, name: str, log: list, latch_on: bool = False):
        self.name = name
        self.log = log
        self.broken = False
        self.closed = False
        self.disable_takes_effect = True  # False: the board keeps reporting its latch on
        # > 0: the off sample arrives this long after the disable write returns (a real board's
        # off frame comes after the write), instead of with it.
        self.disable_off_delay = 0.0
        self.sends_samples = True  # False: no telemetry arrives after open (stale last sample)
        self.configured_profile = object()
        self.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
        self.telemetry = SimpleNamespace(
            left_cable_position=10.0,
            right_cable_position=10.0,
            left_cable_speed=0.0,
            right_cable_speed=0.0,
            applied_resistance_lb=0.0,
            rep_count=0,
            device_enabled=latch_on,
        )
        self._sample_lock = threading.Lock()
        self.swonal_rx_order = motor_bridge_mod._RxOrder()
        self.swonal_rx_order.controller = self
        self._rx_buffered: list = []  # frames waiting in the kernel buffer (their changes)
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._stream_samples, daemon=True)
        self._thread.start()
        _LINK_FAKES.append(self)

    def _stream_samples(self) -> None:
        """The reader thread: the board streams motor telemetry at about 50 Hz."""
        while not self._stop.wait(0.02):
            self._new_sample()

    @property
    def is_open(self) -> bool:
        return not self.closed

    def _write(self, what: str) -> None:
        self.log.append((self.name, what))
        if self.broken:
            raise OSError(5, "write failed: [Errno 5] I/O error")

    def break_link(self) -> None:
        """Board reset its USB link: the reader thread exits, writes fail with EIO."""
        self.broken = True
        self._stop.set()
        self._thread.join(timeout=1.0)

    def bring_up(self):
        self.log.append((self.name, "bring_up"))

    def _rx_read(self) -> None:
        """One read: issued with the buffered frames' bytes waiting, returning them and a new
        frame; the buffered frames are decoded first. Caller holds _sample_lock."""
        rx = self.swonal_rx_order
        pending = 64 * len(self._rx_buffered)
        _rx_read(rx, pending, pending + 600)
        buffered, self._rx_buffered = self._rx_buffered, []
        for changes in buffered:
            self.telemetry = SimpleNamespace(**dict(vars(self.telemetry), **changes))
            rx.on_frame(_RX_MOTOR_FRAME)
        rx.on_frame(_RX_OTHER_FRAME)

    def _publish(self, **changes) -> None:
        """Store a new motor sample and place it (as swolectl's _handle() and the daemon's frame
        callback do). Caller holds _sample_lock."""
        self.telemetry = SimpleNamespace(**dict(vars(self.telemetry), **changes))
        self.swonal_rx_order.on_frame(_RX_MOTOR_FRAME)

    def _new_sample(self, **changes) -> None:
        """A new telemetry sample (swolectl decodes a new MotorTelemetry object per frame)."""
        with self._sample_lock:
            if self.sends_samples:
                self._rx_read()
                self._publish(**changes)

    def resume_samples(self, **changes) -> None:
        """Publish one new sample with `changes` and resume streaming, in one step under the lock:
        the reader can't slip a copy of the old sample in before it."""
        with self._sample_lock:
            self.sends_samples = True
            self._rx_read()
            self._publish(**changes)

    def buffer_sample(self, **changes) -> None:
        """A frame the board has sent that waits in the kernel's receive buffer: decoded by the
        next read, before that read's new frame."""
        with self._sample_lock:
            self._rx_buffered.append(changes)

    def read_once(self, **changes) -> None:
        """One read with one new frame, whether or not the reader is streaming."""
        with self._sample_lock:
            self._rx_read()
            self._publish(**changes)

    def release_upstream(self, quiet_reads: int = 3, **changes) -> None:
        """A frame the board sent before a write that waited upstream of the kernel's receive
        buffer (in the tty flip buffer, the driver, on the bus or in the board), where in_waiting
        can't see it: reads issued with nothing visibly pending come first, then it arrives in a
        later read and is decoded as a new sample."""
        with self._sample_lock:
            rx = self.swonal_rx_order
            for _ in range(quiet_reads):
                _rx_read(rx, 0, 600)
                rx.on_frame(_RX_OTHER_FRAME)
            _rx_read(rx, 0, 600)
            self._publish(**changes)

    def decode_late(self, **changes) -> None:
        """A frame from the read that already returned, decoded only now (swolectl decodes a
        chunk's frames one after another): no new read is issued."""
        with self._sample_lock:
            self._publish(**changes)

    def enable_resistance(self):
        self._write("enable_resistance")
        self._new_sample(device_enabled=True, applied_resistance_lb=20.0)

    def disable_resistance(self):
        self._write("disable_resistance")
        if self.disable_takes_effect and self.disable_off_delay > 0:
            timer = threading.Timer(
                self.disable_off_delay,
                self._new_sample,
                kwargs={"device_enabled": False, "applied_resistance_lb": 0.0},
            )
            timer.daemon = True
            timer.start()
        elif self.disable_takes_effect:
            self._new_sample(device_enabled=False, applied_resistance_lb=0.0)
        else:
            self._new_sample()

    def close(self):
        self.log.append((self.name, "close"))
        self.closed = True
        self._stop.set()


async def _wait_for(pred, timeout: float = 3.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return True
        await asyncio.sleep(0.02)
    return pred()


async def test_motor_link_loss_reports_refuses_then_reconnects_disengaging_first(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log)
    reconnect_allowed = {"ok": False}
    factory_ports = []

    def factory(port: str):
        factory_ports.append(port)
        if not reconnect_allowed["ok"]:
            raise OSError(2, "No such file or directory: device still re-enumerating")
        return second

    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    bridge = MotorBridge(cfg, controller=first, controller_factory=factory)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        await bridge.enable_resistance()
        assert await _wait_for(
            lambda: any(e.get("type") == "telemetry" and e.get("weight_enabled") for e in events)
        )

        first.break_link()
        assert await _wait_for(
            lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        ), "link loss was not detected"
        lost_at = next(i for i, e in enumerate(events) if e.get("reason") == "MOTOR_LINK_LOST")
        assert bridge.state == "FAULT"

        # While down: commands are refused with a clear error, nothing is queued
        with pytest.raises(RuntimeError, match="link lost"):
            await bridge.enable_resistance()
        with pytest.raises(RuntimeError, match="link lost"):
            await bridge.toggle_resistance()
        with pytest.raises(ValueError, match="link lost"):
            await bridge.set_target_weight(10.0)
        with pytest.raises(RuntimeError, match="link lost"):
            await bridge.disable_resistance()

        # Reconnect keeps retrying until the device is back; outage telemetry is never stale
        assert await _wait_for(lambda: len(factory_ports) >= 2)
        after = [e for e in events[lost_at:] if e.get("type") == "telemetry"]
        assert after, "no telemetry during the outage"
        assert all(e["weight_enabled"] is False and e["applied_resistance_lb"] == 0.0 for e in after)
        assert all(e.get("link_lost") is True for e in after)

        reconnect_allowed["ok"] = True
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        ), "link was not restored"

        assert first.closed is True
        new_calls = [what for name, what in log if name == "new"]
        assert new_calls[:2] == ["bring_up", "disable_resistance"]
        assert "enable_resistance" not in new_calls
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert sum(1 for e in events if e.get("reason") == "MOTOR_LINK_LOST") == 1

        # Normal operation resumes on the new link
        await bridge.enable_resistance()
        assert ("new", "enable_resistance") in log
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_single_io_error_is_not_link_loss_but_repeated_ones_are():
    reads = {"fail": 1}

    async def read_telemetry_frame():
        if reads["fail"] != 0:
            if reads["fail"] > 0:
                reads["fail"] -= 1
            raise OSError(5, "read failed: [Errno 5] I/O error")
        return {}

    ctrl = MagicMock()
    ctrl.get_board_info = None
    ctrl.bring_up = AsyncMock()
    ctrl.close = AsyncMock()
    ctrl.read_telemetry_frame = read_telemetry_frame
    # A cold board: its firmware is verified from its announcement (a MagicMock's isn't a version)
    ctrl.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    stream = _SampleStream(ctrl, device_enabled=False)
    try:
        await bridge.initialize()
    finally:
        stream.stop()
    try:
        await asyncio.sleep(0.4)  # one transient error, then normal frames
        assert not any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        assert bridge.state == "IDLE_WEIGHT_OFF"

        reads["fail"] = -1  # fail forever
        assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))
        assert bridge.state == "FAULT"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


# --- Telemetry-loop errors that are not link errors: a tick that raises skips the uncommanded-
# engage, bar-tilt and inactivity checks, so a streak of them must not leave the weight on --------


def _loop_fault_events(events: list) -> list:
    return [e for e in events if e.get("reason") == "TELEMETRY_LOOP_FAULT"]


def _loop_log_counts(caplog) -> tuple:
    """(per-error lines, fail-safe CRITICAL lines) logged so far."""
    msgs = [r.getMessage() for r in caplog.records]
    return (
        sum(m.startswith("Error in hardware telemetry loop") for m in msgs),
        sum("Hardware telemetry loop has failed" in m for m in msgs),
    )


async def _failing_frames_bridge(
    monkeypatch, fault_sec: float = 0.3, retry_sec: float = 0.3, read_only: bool = False
):
    """A live bridge on a LinkFakeController. Frames stop building (TypeError) once a test sends
    `ctrl._new_sample(left_cable_position=None)`."""
    monkeypatch.setattr(motor_bridge_mod, "TELEMETRY_LOOP_FAULT_SEC", fault_sec)
    monkeypatch.setattr(motor_bridge_mod, "TELEMETRY_LOOP_FAULT_RETRY_SEC", retry_sec)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    if read_only:
        cfg["safety"]["allow_motor_commands"] = False

        def refused():  # swolectl's SafetyPolicy refuses every motor command, disable included
            log.append(("ctrl", "disable_refused"))
            raise RuntimeError("motor commands are disabled by SafetyPolicy")

        ctrl.disable_resistance = refused
    bridge = MotorBridge(cfg, controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.initialize()
    return bridge, ctrl, log, events


async def test_failing_telemetry_frames_turn_the_weight_off_once_and_fault(monkeypatch, caplog):
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    try:
        await bridge.enable_resistance()
        mark = len(log)
        with caplog.at_level("WARNING", logger="tonal-daemon"):
            ctrl._new_sample(left_cable_position=None)  # every frame build now raises TypeError
            assert await _wait_for(lambda: _loop_fault_events(events))
            # weight_enabled stays True (possibly on), so it is sent again at its retry rate.
            assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) >= 3)
            assert _loop_log_counts(caplog) == (1, 1)  # not one line per failed tick
        assert set(log[mark:]) == {("ctrl", "disable_resistance")}
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # a returned write is no proof: possibly on
        faults = _loop_fault_events(events)
        assert len(faults) == 1
        assert faults[0]["type"] == "safety_event"
        assert faults[0]["detail"].startswith("TypeError: ")
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        assert not bridge._loop_task.done()
    finally:
        await _stop_loop(bridge)


async def test_failing_telemetry_frames_with_the_weight_off_fault_until_reinit(monkeypatch, caplog):
    """With the weight off WEIGHT OFF is still sent (a redundant one is harmless), and enables
    are refused while the checks can't run.
    A good tick ends the streak without clearing FAULT; a re-init (disengage first, board confirms
    off) does. A later streak is reported again."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    try:
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: bridge.state == "FAULT")
        assert len(_loop_fault_events(events)) == 1
        assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:])
        assert set(log[mark:]) == {("ctrl", "disable_resistance")}
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()

        with caplog.at_level("WARNING", logger="tonal-daemon"):
            ctrl._new_sample(left_cable_position=10.0)  # frames build again
            assert await _wait_for(
                lambda: any("recovered after" in r.getMessage() for r in caplog.records)
            )
        assert any("stays in FAULT" in r.getMessage() for r in caplog.records)
        assert bridge.state == "FAULT"

        await bridge.initialize()
        assert ("ctrl", "disable_resistance") in log[mark:]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        await bridge.enable_resistance()
        assert bridge.state == "ACTIVE_WEIGHT_ON"
        assert len(_loop_fault_events(events)) == 1

        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: len(_loop_fault_events(events)) == 2)
        assert await _wait_for(
            lambda: bridge.state == "FAULT" and ("ctrl", "disable_resistance") in log[mark:]
        )
        assert bridge.weight_enabled is True  # possibly on until a re-init confirms it off
    finally:
        await _stop_loop(bridge)


async def test_brief_telemetry_frame_errors_change_nothing(monkeypatch, caplog):
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, fault_sec=2.0)
    try:
        await bridge.enable_resistance()
        mark = len(log)
        with caplog.at_level("WARNING", logger="tonal-daemon"):
            ctrl._new_sample(left_cable_position=None)
            await asyncio.sleep(0.5)  # a few failed ticks, well under TELEMETRY_LOOP_FAULT_SEC
            ctrl._new_sample(left_cable_position=10.0)
            seen = len(events)
            assert await _wait_for(
                lambda: any(e.get("type") == "telemetry" for e in events[seen:])
            )
            assert _loop_log_counts(caplog) == (1, 0)  # one line, not one per failed tick
            assert not any("recovered after" in r.getMessage() for r in caplog.records)
        assert log[mark:] == []
        assert bridge.state == "ACTIVE_WEIGHT_ON"
        assert bridge.weight_enabled is True
        assert _loop_fault_events(events) == []
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("cause", ["write_fails", "latch_stays_on"])
async def test_telemetry_loop_failsafe_retries_the_disengage_at_a_bounded_rate(monkeypatch, cause):
    """While the weight still is or may be on after the fail-safe's disengage (its write failed,
    so the weight is still counted possibly on and never reported off; or the board's latch keeps
    reading on), the disengage is sent again, but not on every failed tick."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    try:
        await bridge.enable_resistance()
        attempts: list = []
        original_disable = ctrl.disable_resistance

        def counted_disable():
            # Stamped on the loop before the write's thread starts: the retry interval counts
            # from this stamp, so thread start delays don't move it.
            attempts.append(bridge._loop_fault_disengage_at)
            if cause == "write_fails":
                raise ControllerError("write timed out")
            original_disable()

        ctrl.disable_resistance = counted_disable
        ctrl.disable_takes_effect = False  # used by latch_stays_on only
        ctrl._new_sample(left_cable_position=None)
        # Observed retries, not elapsed time: wait (bounded) for the third attempt. Ticks fail
        # every ~0.1 s, so without the bound there would be one attempt per tick; with it each
        # attempt starts at least the retry interval (0.3 s) after the previous one started.
        assert await _wait_for(lambda: len(attempts) >= 3, timeout=10.0)
        assert all(b - a >= 0.29 for a, b in zip(attempts, attempts[1:]))
        # Possibly on either way: the write failed, or no sample after it read the latch off.
        assert bridge.weight_enabled is True
        assert bridge.state == "FAULT"
        assert len(_loop_fault_events(events)) == 1
        assert not bridge._loop_task.done()
    finally:
        await _stop_loop(bridge)


def _hold_failsafe(monkeypatch, bridge):
    """While the returned asyncio.Event is clear, a failed tick waits before the fail-safe runs
    (the loop holds that tick); set it to let the fail-safe run, at the time it is released."""
    gate = asyncio.Event()
    gate.set()
    held = []
    real_failsafe = bridge._telemetry_loop_failsafe

    async def failsafe(exc, now):
        if not gate.is_set():
            held.append(True)
            await gate.wait()
            now = time.monotonic()
        await real_failsafe(exc, now)

    monkeypatch.setattr(bridge, "_telemetry_loop_failsafe", failsafe)
    return gate, held


async def test_telemetry_loop_failsafe_turns_off_an_engage_after_a_reinit_at_once(monkeypatch):
    """A re-init while ticks still fail clears FAULT, and an enable completes before the next
    failed tick. That tick enters FAULT again and disengages at once (a new engagement, not a
    retry), and the kiosk gets a new TELEMETRY_LOOP_FAULT event for that new FAULT."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, retry_sec=60.0)
    gate, held = _hold_failsafe(monkeypatch, bridge)
    try:
        await bridge.enable_resistance()
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(
            lambda: bridge.state == "FAULT" and ("ctrl", "disable_resistance") in log[mark:]
        )
        assert len(_loop_fault_events(events)) == 1
        gate.clear()  # the next failed tick waits until the enable below has succeeded
        await bridge.initialize()  # confirms the board's latch off, then IDLE_WEIGHT_OFF
        assert bridge.state == "IDLE_WEIGHT_OFF"
        await bridge.enable_resistance()
        assert bridge.state == "ACTIVE_WEIGHT_ON" and bridge.weight_enabled is True
        assert await _wait_for(lambda: held)  # a failed tick is waiting: same streak
        mark = len(log)
        gate.set()
        # At once, not after the 60 s retry interval: a new engagement.
        assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:], timeout=1.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # possibly on until a re-init confirms it off
        assert len(_loop_fault_events(events)) == 2  # a new FAULT after a confirmed recovery
        await asyncio.sleep(0.5)
        assert log[mark:].count(("ctrl", "disable_resistance")) == 1  # retries stay quiet
        assert len(_loop_fault_events(events)) == 2
    finally:
        gate.set()
        await _stop_loop(bridge)


async def test_an_enable_after_a_reinit_is_refused_once_a_failed_tick_faults_again(monkeypatch):
    """A re-init while ticks still fail clears FAULT, but the next failed tick enters FAULT again
    before an enable: the enable is refused before any write. That is a new transition into
    FAULT, so the kiosk gets a new event. Nothing was engaged since the re-init confirmed the
    board off, but the fail-safe sends WEIGHT OFF anyway (confirmation changes only what is
    reported)."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, retry_sec=60.0)
    try:
        await bridge.enable_resistance()
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: bridge.state == "FAULT")
        # Its disengage runs beside the loop: let it finish, or it lands during the re-init (a
        # fault event, so that re-init would rightly stay in FAULT).
        await bridge._settle_loop_stop()
        await bridge.initialize()
        mark = len(log)
        assert await _wait_for(lambda: bridge.state == "FAULT")  # the next failed tick
        with pytest.raises(RuntimeError, match="Motor controller in FAULT state"):
            await bridge.enable_resistance()
        # The fail-safe's stop runs beside the loop: wait for its write, however long the
        # executor takes to run it.
        assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:])  # sent anyway
        assert ("ctrl", "enable_resistance") not in log[mark:]
        assert bridge.weight_enabled is False
        assert len(_loop_fault_events(events)) == 2  # one per transition into FAULT
    finally:
        await _stop_loop(bridge)


async def test_the_failsafe_disengage_runs_beside_the_telemetry_loop(monkeypatch):
    """The fail-safe's disengage is a task of its own: while it waits for _cmd_lock (held here as
    an enable write would), the telemetry loop keeps ticking (heartbeat expiry, dead-reader
    detection and the retry timing keep running), and no second disengage is queued behind it,
    however many retry intervals pass. Once the lock is free, the one write goes out."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    calls = []
    real_disable = bridge.disable_resistance

    async def counting_disable(report_off=True, **kwargs):
        calls.append(report_off)
        await real_disable(report_off, **kwargs)

    monkeypatch.setattr(bridge, "disable_resistance", counting_disable)
    try:
        await bridge.enable_resistance()
        mark = len(log)
        await bridge._cmd_lock.acquire()
        try:
            ctrl._new_sample(left_cable_position=None)
            assert await _wait_for(lambda: calls == [False])
            ticks = bridge._loop_errors
            await asyncio.sleep(1.0)  # more than 3 retry intervals, all with the lock held
            assert bridge._loop_errors > ticks + 3  # the loop kept ticking (inline: frozen)
            assert calls == [False]  # one in flight, no queue behind it
            assert log[mark:] == []  # still waiting for the lock
        finally:
            bridge._cmd_lock.release()
        assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:])
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("ends", ["cancelled", "write_fails"])
async def test_a_failsafe_disengage_that_fails_or_is_cancelled_counts_nothing(
    monkeypatch, caplog, ends
):
    """A fail-safe disengage task that is cancelled while it waits for _cmd_lock, or whose write
    fails, never counts as off: FAULT and weight_enabled stay, the board is not confirmed off,
    and the next failed tick past the retry interval sends it again. A failure is retrieved and
    logged by the task itself (no "Task exception was never retrieved")."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)

    def writes() -> int:
        return sum(1 for e in log[mark:] if e == ("ctrl", "disable_resistance"))

    try:
        await bridge.enable_resistance()
        mark = len(log)
        if ends == "write_fails":
            def disable_eio():
                ctrl._write("disable_resistance")
                raise OSError(5, "write failed: [Errno 5] I/O error")

            ctrl.disable_resistance = disable_eio
            with caplog.at_level("CRITICAL", logger="tonal-daemon"):
                ctrl._new_sample(left_cable_position=None)
                assert await _wait_for(lambda: writes() >= 1)
                task = bridge._loop_stop_task
                assert await _wait_for(task.done)
                assert not task.cancelled()
                assert task.exception() is None  # caught and logged inside the task
                assert any(
                    "fail-safe disengage failed" in r.getMessage() for r in caplog.records
                )
        else:
            await bridge._cmd_lock.acquire()
            try:
                ctrl._new_sample(left_cable_position=None)
                assert await _wait_for(lambda: bridge._loop_stop_task is not None)
                task = bridge._loop_stop_task
                task.cancel()
                assert await _wait_for(task.done)
                assert task.cancelled()
            finally:
                bridge._cmd_lock.release()
            assert writes() == 0
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # possibly on
        assert not bridge._board_disengage_confirmed()
        ctrl.disable_resistance = LinkFakeController.disable_resistance.__get__(ctrl)
        sent = writes()
        assert await _wait_for(lambda: writes() > sent)  # the next tick retries
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("cutoff", ["watchdog", "bar_tilt", "inactivity", "uncommanded"])
async def test_a_cutoff_stop_holding_the_lock_does_not_stop_the_loop(monkeypatch, cutoff):
    """Each in-loop cutoff's disengage is the loop-stop task, never awaited by the loop: while its
    write hangs holding _cmd_lock, frames keep coming and a reader that dies is detected. The
    link loss cancels the stuck stop, so _cmd_lock is free for the reconnect (which disengages
    first): it never counts as off (FAULT, weight possibly on), and its cutoff event, which comes
    only after a write that returned, never goes out (the guard's event comes first, as before)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 0.1)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(
        mock_mode=False, watchdog_timeout_sec=0.3 if cutoff == "watchdog" else 60.0
    )
    if cutoff == "inactivity":
        cfg.setdefault("safety", {})["inactivity_cutoff_sec"] = 0.3
    bridge = MotorBridge(cfg, controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    started, hang = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance

    def hangs():
        started.set()
        hang.wait(10.0)  # stuck in the write, holding _cmd_lock
        real_disable()

    def frames() -> int:
        return sum(1 for e in events if e.get("type") == "telemetry")

    reason = {
        "watchdog": "WATCHDOG_HEARTBEAT_TIMEOUT",
        "bar_tilt": "BAR_TILT_CUTOUT",
        "inactivity": "INACTIVITY_AUTO_CUTOFF",
        "uncommanded": "UNCOMMANDED_HARDWARE_ENGAGE",
    }[cutoff]
    try:
        if cutoff == "bar_tilt":
            await bridge.set_accessory("BAR")
        if cutoff != "uncommanded":
            bridge.update_heartbeat()
            await bridge.enable_resistance()
        ctrl.disable_resistance = hangs
        if cutoff == "bar_tilt":
            ctrl._new_sample(left_cable_position=120.0, right_cable_position=20.0)
        elif cutoff == "uncommanded":
            ctrl._new_sample(device_enabled=True)  # e.g. a button handled by firmware
        assert await _wait_for(started.is_set, timeout=5.0)
        assert bridge._cmd_lock.locked()
        if cutoff != "uncommanded":
            assert not any(e.get("reason") == reason for e in events)  # after the write
        seen = frames()
        await asyncio.sleep(0.3)
        assert frames() > seen + 3  # the loop kept polling (awaited inline: frozen)
        stuck = bridge._loop_stop_task
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)  # the reader dies meanwhile
        assert await _wait_for(lambda: bridge._link_lost)  # detected while the stop hangs
        assert await _wait_for(stuck.cancelled)  # by the link loss
        assert await _wait_for(lambda: not bridge._cmd_lock.locked())  # free for the reconnect
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        hang.set()
        await asyncio.sleep(0.2)
        if cutoff == "uncommanded":
            assert any(e.get("reason") == reason for e in events)  # sent before, as before
        else:
            assert not any(e.get("reason") == reason for e in events)  # no write returned
    finally:
        hang.set()
        await _stop_loop(bridge)


async def test_a_cutoff_skipped_while_a_stop_is_in_flight_is_not_marked_handled(monkeypatch):
    """While another loop stop is in flight, the uncommanded-engage guard does nothing and is not
    marked handled: its rate limit doesn't start and no event goes out. Once that stop has ended,
    the next tick decides again and sends the guard's own disengage."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 0.1)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    ctrl.disable_takes_effect = False  # the latch stays on through the first stop
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        mark = len(log)
        await bridge._cmd_lock.acquire()
        try:
            bridge._dispatch_loop_stop("Test", time.monotonic(), report_off=False, escalates=False)
            ctrl._new_sample(device_enabled=True)
            await asyncio.sleep(0.5)  # well past the guard's grace
            assert not any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
            assert bridge._last_uncommanded_alert_ts == 0.0  # not marked handled
        finally:
            bridge._cmd_lock.release()
        assert await _wait_for(
            lambda: any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        )
        assert await _wait_for(lambda: _motor_writes(log, "ctrl", mark).count("disable_resistance") >= 2)
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("cutoff", ["failsafe", "watchdog"])
async def test_a_loop_stop_stuck_in_its_write_declares_the_link_lost(monkeypatch, caplog, cutoff):
    """A loop stop whose write hangs (past swolectl's timeouts) holds the only slot. Nothing more
    is sent while it is young. Once it has been pending for LOOP_STOP_STUCK_SEC, the loop logs
    CRITICAL once and cancels it: it never counts as off (FAULT, enables refused, the weight
    counted as possibly on, also from ACTIVE_WEIGHT_ON). Its write is still in flight, so the
    write path itself is hung (in flight past DISENGAGE_WRITE_STUCK_SEC): the link is declared
    lost at once, _cmd_lock is free for the reconnect, and nothing more is written on the hung
    path. Then the reconnect runs. The fake's write and close() share one write lock, as in
    swolectl, whose close() sends its own disable: the close blocks behind the stuck write while
    the reconnect holds _cmd_lock. The honest outcome: FAULT stays, weight_enabled stays True,
    nothing reports off (recovery is a daemon restart). Hermetic in both branches: any attempt
    to open a new controller is recorded (and fails) instead of touching a serial port."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 2.0)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 1.0)
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    opened: list = []

    def no_new_controller(port):
        opened.append(port)
        raise RuntimeError("test: no replacement controller")

    if cutoff == "failsafe":
        bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    else:
        log = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=0.3), controller=ctrl
        )
        events = []
        bridge.register_telemetry_callback(events.append)
        await bridge.initialize()
    bridge._controller_factory = no_new_controller
    hang = threading.Event()
    real_disable = ctrl.disable_resistance
    write_lock = threading.Lock()  # swolectl's _write_lock

    def hangs_once():
        ctrl.disable_resistance = real_disable
        with write_lock:
            ctrl._write("disable_resistance")
            hang.wait(20.0)  # stuck in the write, holding the write lock

    def close_like_swolectl():
        log.append(("ctrl", "close"))
        with write_lock:  # swolectl's close() sends its own disable under the write lock
            ctrl._write("disable_resistance")
        ctrl.closed = True
        ctrl._stop.set()

    ctrl.close = close_like_swolectl

    def writes() -> int:
        return log[mark:].count(("ctrl", "disable_resistance"))

    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        ctrl.disable_resistance = hangs_once
        mark = len(log)
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            if cutoff == "failsafe":
                ctrl._new_sample(left_cable_position=None)
            assert await _wait_for(lambda: writes() >= 1, timeout=5.0)
            stuck = bridge._loop_stop_task
            await asyncio.sleep(0.4)  # well short of the bound: nothing more while it is young
            assert writes() == 1 and not stuck.done()
            assert await _wait_for(lambda: bridge._link_lost, timeout=6.0)
            assert await _wait_for(stuck.cancelled)
            assert await _wait_for(lambda: not bridge._cmd_lock.locked())  # for the reconnect
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
            assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
            with pytest.raises(RuntimeError):
                await bridge.enable_resistance()
            await asyncio.sleep(0.5)
            assert writes() == 1  # nothing more on the hung write path
            stuck_lines = [
                r for r in caplog.records if "still pending after" in r.getMessage()
            ]
            assert len(stuck_lines) == 1
            assert opened == []  # no replacement controller was opened
            assert bridge._controller is ctrl
            # Now the reconnect runs: its close of the old port blocks behind the stuck write.
            def restores():
                return [e for e in events if e.get("status") == "restored"]

            assert restores() == []
            monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
            assert await _wait_for(lambda: ("ctrl", "close") in log, timeout=5.0)
            await asyncio.sleep(0.5)
            assert bridge._cmd_lock.locked()  # the reconnect is blocked in the close
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
            assert bridge._link_lost and not bridge._board_disengage_confirmed()
            assert restores() == []  # no restore
            assert opened == [] and writes() == 1  # the close's disable never got through
    finally:
        hang.set()
        await _stop_loop(bridge)


async def test_a_failing_watchdog_stop_write_still_escalates_to_link_loss(monkeypatch):
    """The watchdog's stop runs beside the loop, and its write keeps failing with EIO while the
    reader stays alive. Failed loop stops are counted apart from the frame-error streak, so the
    good frames between the retries don't erase them: after LINK_LOST_IO_ERRORS failures in a
    row the link is declared lost, as when the tick awaited the stop."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=0.3), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        mark = len(log)
        ctrl.broken = True  # writes fail with EIO; the reader keeps streaming
        assert await _wait_for(lambda: bridge._link_lost, timeout=6.0)
        assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        writes = _motor_writes(log, "ctrl", mark).count("disable_resistance")
        assert writes >= motor_bridge_mod.LINK_LOST_IO_ERRORS
    finally:
        ctrl.broken = False
        await _stop_loop(bridge)


async def test_a_loop_stop_queued_behind_release_port_does_not_run_after_it(monkeypatch):
    """release_port() (Stock handoff) sends its own disengage under _cmd_lock. A loop stop that
    queued behind it is cancelled there: it must not run after the release and emit its cutoff's
    event with no write behind it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    written: list = []
    await bridge._cmd_lock.acquire()
    try:
        release = asyncio.ensure_future(bridge.release_port())
        await asyncio.sleep(0.05)  # queued for the lock first
        bridge._dispatch_loop_stop("Test", time.monotonic(), on_written=lambda: written.append(1))
        await asyncio.sleep(0.05)  # queued behind it
    finally:
        bridge._cmd_lock.release()
    await release
    await bridge._settle_loop_stop()
    assert bridge.state == "STOCK_MODE"
    assert written == []


@pytest.mark.parametrize("ending", ["write_hangs", "reader_dies", "waits_for_the_lock"])
@pytest.mark.parametrize("cutoff", ["watchdog_heartbeat_resumes", "bar_tilt_bar_levelled"])
async def test_a_stuck_stop_is_cancelled_on_a_plain_tick(monkeypatch, caplog, cutoff, ending):
    """The stuck-stop deadline is the loop's own, checked on every tick: it doesn't need a cutoff
    that still wants a stop. A cutoff's stop is stuck, then its trigger clears (the heartbeat
    resumes, or the lifter levels the bar), so no cutoff fires again while the loop keeps
    ticking. Expect, on a plain tick past LOOP_STOP_STUCK_SEC, one CRITICAL line and the stop
    cancelled and counted as a failed stop, never as off (FAULT, weight possibly on, enables
    refused); the uncommanded-engage guard, which FAULT would also wake, is held off here.
    - write_hangs: its write is in flight, so the link is declared lost at once and _cmd_lock is
      free for the reconnect; nothing more is written on the hung path.
    - reader_dies (before the deadline): the link loss cancels it, freeing _cmd_lock.
    - waits_for_the_lock (held by something else, no disengage write in flight): a fresh stop
      of the same kind is sent with the cutoff's callback: its event goes out exactly once,
      when the fresh write returns (the kiosk's cutout banner and bookkeeping need it). That
      write reports nothing off: the weight stays counted as possibly on, in FAULT, even once
      board samples follow it (a returned write is no proof; a re-init confirms)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(
        motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 60.0 if ending == "reader_dies" else 2.5
    )
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 1.0)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    watchdog = cutoff == "watchdog_heartbeat_resumes"
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=0.3 if watchdog else 60.0),
        controller=ctrl,
    )
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.initialize()
    hang = threading.Event()
    real_disable = ctrl.disable_resistance
    kind = "Heartbeat watchdog" if watchdog else "Bar tilt cutout"
    reason = "WATCHDOG_HEARTBEAT_TIMEOUT" if watchdog else "BAR_TILT_CUTOUT"

    def hangs_once():
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        hang.wait(20.0)  # stuck in the write, holding _cmd_lock

    def writes() -> int:
        return log[mark:].count(("ctrl", "disable_resistance"))

    keep_alive = True

    async def heartbeats():
        while keep_alive:
            bridge.update_heartbeat()
            await asyncio.sleep(0.05)

    beat = None
    held = False
    try:
        if not watchdog:
            await bridge.set_accessory("BAR")
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        mark = len(log)
        if ending == "waits_for_the_lock":
            await bridge._cmd_lock.acquire()  # e.g. a hung command that is not a disengage
            held = True
        else:
            ctrl.disable_resistance = hangs_once
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            if not watchdog:
                beat = asyncio.ensure_future(heartbeats())
                ctrl._new_sample(left_cable_position=120.0, right_cable_position=20.0)
            assert await _wait_for(lambda: bridge._loop_stop_task is not None, timeout=5.0)
            stuck = bridge._loop_stop_task
            assert bridge._loop_stop_kind == kind
            if watchdog:
                beat = asyncio.ensure_future(heartbeats())  # the heartbeat resumes
            else:
                ctrl._new_sample(left_cable_position=50.0, right_cable_position=50.0)  # levelled
            await asyncio.sleep(0.3)
            assert not stuck.done()  # young: still pending
            assert writes() == (0 if ending == "waits_for_the_lock" else 1)
            if ending == "reader_dies":
                ctrl._stop.set()
                ctrl._thread.join(timeout=1.0)  # the reader dies while the stop hangs
                assert await _wait_for(lambda: bridge._link_lost)
            elif ending == "write_hangs":
                assert await _wait_for(lambda: bridge._link_lost, timeout=8.0)
            else:
                assert await _wait_for(lambda: stuck.done(), timeout=8.0)
                assert not bridge._link_lost
                fresh = bridge._loop_stop_task
                assert fresh is not None and fresh is not stuck
                assert bridge._loop_stop_kind == kind  # sent afresh by the loop
                bridge._cmd_lock.release()
                held = False
                assert await _wait_for(lambda: writes() == 1, timeout=5.0)  # the fresh write
                assert await _wait_for(fresh.done, timeout=5.0)  # returned, callback run
            assert await _wait_for(stuck.cancelled)
            if ending != "waits_for_the_lock":
                assert await _wait_for(lambda: not bridge._cmd_lock.locked())  # for the reconnect
                await asyncio.sleep(0.3)
                assert writes() == 1  # nothing more on the hung or dead path
            if ending != "reader_dies":
                assert len(
                    [r for r in caplog.records if "still pending after" in r.getMessage()]
                ) == 1
                assert any("failed (1 in a row" in r.getMessage() for r in caplog.records)
            if ending == "waits_for_the_lock":
                await asyncio.sleep(0.2)  # board samples after the fresh write
            assert bridge.state == "FAULT"
            assert bridge.weight_enabled is True  # possibly on, whatever returned
            cutouts = [e for e in events if e.get("reason") == reason]
            if ending == "waits_for_the_lock":
                assert len(cutouts) == 1  # once, after the fresh write returned
            else:
                assert cutouts == []  # no write returned for it
            with pytest.raises(RuntimeError):
                await bridge.enable_resistance()
    finally:
        keep_alive = False
        if beat is not None:
            await beat
        if held:
            bridge._cmd_lock.release()
        hang.set()
        await _stop_loop(bridge)


@pytest.mark.parametrize("link", ["current", "retired"])
async def test_a_loop_stop_failure_counts_only_on_the_link_it_ran_on(link):
    """A loop stop's failure is tagged with the link it ran on: it counts toward the failed-stop
    escalation on that link, and is ignored once that link was retired (a reconnect or a release
    to Stock since), so it can't count against the new one."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)

    def eio():
        raise OSError(5, "write failed: [Errno 5] I/O error")

    ctrl.disable_resistance = eio
    gen = bridge._link_gen
    if link == "retired":
        bridge._link_gen += 1  # e.g. a link loss since the stop was sent
    await bridge._run_loop_stop("Test", True, None, True, gen)
    assert bridge._loop_stop_failures == (1 if link == "current" else 0)


async def test_a_good_frame_ends_the_frame_streak_but_keeps_failed_stop_evidence(monkeypatch):
    """Failed loop stops are counted apart from the frame-error streak. A watchdog-type stop
    fails once, then one frame fails with an I/O error (a link error: it opens the frame-error
    streak and counts once toward link loss). The next good frame ends that streak and resets
    the link-error count as usual (an isolated frame error is not a sustained failure), but the
    failed stop still counts until a disengage write returns."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    real_disable = ctrl.disable_resistance

    def eio_once():
        ctrl.disable_resistance = real_disable
        raise OSError(5, "write failed: [Errno 5] I/O error")

    try:
        bridge.update_heartbeat()
        ctrl.disable_resistance = eio_once
        bridge._dispatch_loop_stop("Test", time.monotonic(), escalates=True)
        assert await _wait_for(lambda: bridge._loop_stop_failures == 1)

        class EioOnce:
            """A cable position whose first read fails like a dead serial read, then reads 10."""

            def __init__(self):
                self.failed = False

            def __float__(self):
                if not self.failed:
                    self.failed = True
                    raise OSError(5, "read failed: [Errno 5] I/O error")
                return 10.0

        assert bridge._loop_errors_since is None and bridge._link_io_errors == 0
        ctrl._new_sample(left_cable_position=EioOnce())
        assert await _wait_for(lambda: bridge._link_io_errors == 1)  # the frame error counted
        assert bridge._loop_errors_since is not None
        # The next frames are good: both frame-error fields reset.
        assert await _wait_for(
            lambda: bridge._loop_errors_since is None and bridge._link_io_errors == 0
        )
        assert bridge._loop_stop_failures == 1  # the evidence stays
        assert not bridge._link_lost
        await bridge.disable_resistance()  # a write that returns
        assert bridge._loop_stop_failures == 0
    finally:
        await _stop_loop(bridge)


async def _bridge_with_supervision_by_hand(monkeypatch):
    """A live bridge whose telemetry loop is stopped, so a test drives _supervise_loop_stop() at
    times it chooses. Hermetic: any attempt to open a replacement controller is recorded and
    fails."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    opened: list = []

    def no_new_controller(port):
        opened.append(port)
        raise RuntimeError("test: no replacement controller")

    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=ctrl,
        controller_factory=no_new_controller,
    )
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.initialize()
    await _stop_loop(bridge)  # supervision ticks are driven by the test from here on
    bridge._loop_task = None
    return bridge, ctrl, log, events, opened


def _held_write(ctrl):
    """Replace ctrl's disengage write with one that blocks (once) until `gate` is set."""
    in_write, gate = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance

    def held_once():
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        in_write.set()
        gate.wait(10.0)

    ctrl.disable_resistance = held_once
    return in_write, gate


async def test_a_young_disengage_write_does_not_make_a_stuck_stop_a_link_loss(monkeypatch, caplog):
    """The stop deadline counts from dispatch, including the wait for _cmd_lock; each disengage
    write is judged by its own start. A watchdog stop waits behind a lock holder, and a
    disengage write is in flight (its worker inside the write). One supervision tick is driven
    at a time when the stop has passed its LOOP_STOP_STUCK_SEC but the write is still well
    short of DISENGAGE_WRITE_STUCK_SEC: the stop is cancelled (FAULT, weight possibly on) and
    sent afresh, but the young write is not a hung write path: no link loss. The fresh stop
    writes once the lock is free."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 5.0)
    bridge, ctrl, log, events, opened = await _bridge_with_supervision_by_hand(monkeypatch)
    in_write, gate = _held_write(ctrl)
    held = False
    write = None
    try:
        await bridge._cmd_lock.acquire()  # e.g. a WEIGHT OFF in its write
        held = True
        mark = len(log)
        write = asyncio.ensure_future(bridge._write_disengage(ctrl))
        assert await _wait_for(in_write.is_set)  # the write is in flight first
        (write_started,) = bridge._off_write_started.values()
        # The stop was dispatched 9 s before the write started (it waited for the lock).
        dispatched = write_started - 9.0
        bridge._dispatch_loop_stop("Heartbeat watchdog", dispatched, escalates=True)
        first = bridge._loop_stop_task
        tick = dispatched + 10.0 + 0.01  # the stop expired; the write is ~1 s old
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            await bridge._supervise_loop_stop(tick)
        assert await _wait_for(first.done)
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert not bridge._link_lost  # a young write is not a hung write path
        assert any("still pending after" in r.getMessage() for r in caplog.records)
        fresh = bridge._loop_stop_task
        assert fresh is not None and fresh is not first and not fresh.done()
        assert bridge._loop_stop_kind == "Heartbeat watchdog"
        gate.set()
        await write
        bridge._cmd_lock.release()
        held = False
        assert await _wait_for(fresh.done)
        assert _motor_writes(log, "ctrl", mark).count("disable_resistance") == 2
        assert not bridge._link_lost and opened == []
    finally:
        gate.set()
        if write is not None:
            await asyncio.gather(write, return_exceptions=True)
        if held:
            bridge._cmd_lock.release()
        await bridge._settle_loop_stop()


@pytest.mark.parametrize("then", ["write_hangs", "write_returns"])
async def test_a_cancelled_stops_young_write_stays_supervised(monkeypatch, caplog, then):
    """A fail-safe-type stop (not sent afresh) waits ~9 s for _cmd_lock, then its write stalls.
    At the stop's 10 s deadline the write is only ~1 s old: the stop is cancelled (FAULT,
    weight possibly on) without a link loss, and nothing new is queued. Its write is still
    supervised on later ticks with no stop pending:
    - write_hangs: once it is DISENGAGE_WRITE_STUCK_SEC old, the link is declared lost.
    - write_returns: its thread returns first; nothing is declared later."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 5.0)
    bridge, ctrl, log, events, opened = await _bridge_with_supervision_by_hand(monkeypatch)
    in_write, gate = _held_write(ctrl)
    try:
        dispatched = time.monotonic() - 9.0  # it has waited 9 s for the lock
        bridge._dispatch_loop_stop("Telemetry-loop fail-safe", dispatched, escalates=False)
        first = bridge._loop_stop_task
        assert await _wait_for(in_write.is_set)  # its write is in flight
        (write_started,) = bridge._off_write_started.values()
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            await bridge._supervise_loop_stop(dispatched + 10.01)  # stop expired, write young
            assert await _wait_for(first.done)
            assert not bridge._link_lost
            assert bridge._loop_stop_task is None  # nothing new queued
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
            assert len(bridge._off_write_started) == 1  # its thread still runs
            await bridge._supervise_loop_stop(write_started + 4.9)  # still young
            assert not bridge._link_lost
            if then == "write_returns":
                gate.set()
                assert await _wait_for(lambda: not bridge._off_write_started)
            await bridge._supervise_loop_stop(write_started + 5.01)
        if then == "write_hangs":
            assert bridge._link_lost  # the cancelled stop's write was still supervised
            assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
            assert any(
                "whose caller was cancelled" in r.getMessage() for r in caplog.records
            )
        else:
            assert not bridge._link_lost
            assert not bridge._orphaned_off_writes
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert opened == []
    finally:
        gate.set()
        await bridge._settle_loop_stop()
        await _wait_for(lambda: not bridge._off_write_started)  # the worker has returned


@pytest.mark.parametrize(
    "caller", ["stop_past_a_bring_up_lock", "shielded_and_cancelled", "still_waiting"]
)
async def test_a_hung_write_whose_caller_still_waits_declares_the_link_lost(
    monkeypatch, caplog, caller
):
    """A disengage write whose caller still waits for it is supervised too, once no stop is
    pending and with no release running:
    - stop_past_a_bring_up_lock: a bring-up holds _cmd_lock, so a fail-safe stop (not sent
      afresh) writes past it after waiting ~9 s. At the stop's 10 s deadline its write is ~1 s
      old: the stop is cancelled without a link loss, but the bring-up still waits for the
      write, so it is not orphaned.
    - shielded_and_cancelled: a bring-up's own disengage (keep_lock_if_cancelled), holding
      _cmd_lock, is cancelled while the write is young. Its caller keeps waiting for the worker
      thread (and keeps the lock), so the write is not orphaned.
    - still_waiting: a WEIGHT OFF's write, its caller never cancelled.
    Once the write is DISENGAGE_WRITE_STUCK_SEC old, the link is declared lost; not before."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 5.0)
    bridge, ctrl, _log, events, opened = await _bridge_with_supervision_by_hand(monkeypatch)
    in_write, gate = _held_write(ctrl)
    task = None
    held = False
    try:
        if caller == "stop_past_a_bring_up_lock":
            await bridge._cmd_lock.acquire()  # the bring-up's lock
            held = True
            bridge._bring_up_active = True
            dispatched = time.monotonic() - 9.0  # it has waited 9 s
            bridge._dispatch_loop_stop("Telemetry-loop fail-safe", dispatched, escalates=False)
            stop = bridge._loop_stop_task
            assert await _wait_for(in_write.is_set)  # written past the bring-up's lock
            await bridge._supervise_loop_stop(dispatched + 10.01)  # stop expired, write young
            assert await _wait_for(stop.done)
            assert not bridge._link_lost and bridge._loop_stop_task is None
            assert bridge._bring_up_offs  # the bring-up still waits for that write
        else:

            async def disengage():
                async with bridge._cmd_lock:
                    await bridge._write_disengage(
                        ctrl, keep_lock_if_cancelled=(caller == "shielded_and_cancelled")
                    )

            task = asyncio.ensure_future(disengage())
            assert await _wait_for(in_write.is_set)
            if caller == "shielded_and_cancelled":
                task.cancel()  # cancelled while the write is ~0 s old
                await asyncio.sleep(0.05)
                assert not task.done() and bridge._cmd_lock.locked()  # it still waits, locked
        (write_started,) = bridge._off_write_started.values()
        assert not bridge._orphaned_off_writes  # its caller still waits for it
        assert bridge._loop_stop_task is None and not bridge._loop_stops_blocked
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            await bridge._supervise_loop_stop(write_started + 4.9)
            assert not bridge._link_lost  # still young
            await bridge._supervise_loop_stop(write_started + 5.01)
        assert bridge._link_lost
        assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        assert any("whose caller still waits for it" in r.getMessage() for r in caplog.records)
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert opened == []
    finally:
        gate.set()
        if task is not None:
            await asyncio.gather(task, return_exceptions=True)
        offs, bridge._bring_up_offs = list(bridge._bring_up_offs), []
        await asyncio.gather(*offs, return_exceptions=True)
        bridge._bring_up_active = False
        if held:
            bridge._cmd_lock.release()
        await bridge._settle_loop_stop()
        await _wait_for(lambda: not bridge._off_write_started)


async def test_a_release_behind_a_hung_cancelled_stop_keeps_the_weight_possibly_on(monkeypatch):
    """A watchdog stop's write hangs inside swolectl (holding its write lock). At the stop's
    deadline the write is past DISENGAGE_WRITE_STUCK_SEC: the stop is cancelled and the link
    declared lost, which frees _cmd_lock while the worker still hangs. A queued Stock release
    then gets the lock; its own disengage fails (link lost), and its close (which sends a
    disable under the same write lock, as swolectl's does) waits behind the hung write. Nothing
    may report the weight off meanwhile: FAULT with weight_enabled True. Once the write lets go
    and the close returns, the release completes (STOCK_MODE) with the weight still counted as
    possibly on, so the next Custom bring-up disengages and confirms first."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 5.0)
    bridge, ctrl, log, _events, opened = await _bridge_with_supervision_by_hand(monkeypatch)
    write_lock = threading.Lock()  # swolectl's _write_lock
    in_write, hang = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance

    def hangs_once():
        ctrl.disable_resistance = real_disable
        with write_lock:
            ctrl._write("disable_resistance")
            in_write.set()
            hang.wait(10.0)

    def close_like_swolectl():
        log.append(("ctrl", "close"))
        with write_lock:  # swolectl's close() sends its own disable under the write lock
            ctrl._write("disable_resistance")
        ctrl.closed = True
        ctrl._stop.set()

    ctrl.close = close_like_swolectl
    release = None
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        assert bridge.weight_enabled is True
        ctrl.disable_resistance = hangs_once
        dispatched = time.monotonic()
        bridge._dispatch_loop_stop("Heartbeat watchdog", dispatched, escalates=True)
        stop = bridge._loop_stop_task
        assert await _wait_for(in_write.is_set)
        (started,) = bridge._off_write_started.values()
        await bridge._supervise_loop_stop(max(dispatched + 10.01, started + 5.01))
        assert bridge._link_lost
        assert await _wait_for(stop.done)
        assert not bridge._cmd_lock.locked()  # the release can take it
        release = asyncio.ensure_future(bridge.release_port())
        assert await _wait_for(lambda: ("ctrl", "close") in log)
        await asyncio.sleep(0.3)
        assert not release.done()  # the close waits behind the hung write
        assert bridge.weight_enabled is True and bridge.state == "FAULT"
        assert not bridge._board_disengage_confirmed()
        hang.set()  # the hung write lets go; the close's own disable goes out
        await asyncio.wait_for(release, timeout=5.0)
        assert bridge.state == "STOCK_MODE"
        assert bridge.weight_enabled is True  # still possibly on: a bring-up confirms first
        with pytest.raises(motor_bridge_mod.MotorPortReleasedError):
            await bridge.disable_resistance()  # nothing can be sent: not acknowledged
        assert bridge.weight_enabled is True
        await bridge.release_port()  # a second Switch to Stock (or shutdown): no command, no error
        assert bridge.weight_enabled is True and bridge.state == "STOCK_MODE"
        assert opened == []
    finally:
        hang.set()
        if release is not None:
            await asyncio.gather(release, return_exceptions=True)
        await bridge._settle_loop_stop()


async def test_a_release_does_not_hide_a_young_cancelled_stops_hung_write(monkeypatch, caplog):
    """A watchdog stop got _cmd_lock late; its write W hangs inside swolectl (holding its write
    lock). At the stop's deadline W is under DISENGAGE_WRITE_STUCK_SEC old, so it isn't counted
    as hung: the stop is cancelled and W runs on as an orphan. A release queued for _cmd_lock
    takes it, retires the link generation and blocks loop stops; its own disengage waits behind
    W. W must still be supervised by the controller it was sent to, not hidden by the release's
    generation bump: once W is DISENGAGE_WRITE_STUCK_SEC old, the link is declared lost (so the
    loop's reconnect waits behind the release's lock and a process watchdog can act), with FAULT
    and the weight possibly on. Nothing reports the weight off, also after W lets go and the
    release completes."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 5.0)
    bridge, ctrl, log, events, opened = await _bridge_with_supervision_by_hand(monkeypatch)
    write_lock = threading.Lock()  # swolectl's _write_lock
    in_write, hang = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance
    calls: list = []

    def disable_like_swolectl():
        calls.append(True)
        with write_lock:
            if len(calls) == 1:
                ctrl._write("disable_resistance")
                in_write.set()
                hang.wait(10.0)  # W: stuck in the write
            else:
                real_disable()

    def close_like_swolectl():
        log.append(("ctrl", "close"))
        with write_lock:
            ctrl._write("disable_resistance")
        ctrl.closed = True
        ctrl._stop.set()

    ctrl.close = close_like_swolectl
    release = None
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        ctrl.disable_resistance = disable_like_swolectl
        bridge._dispatch_loop_stop("Heartbeat watchdog", time.monotonic(), escalates=True)
        stop = bridge._loop_stop_task
        assert await _wait_for(in_write.is_set)
        (w_token,) = bridge._off_write_started
        # As if the stop was dispatched 10 s ago and got _cmd_lock 6 s late: W is 4 s old.
        t = time.monotonic()
        bridge._loop_stop_started = t - 10.01
        bridge._off_write_started[w_token] = t - 4.0
        release = asyncio.ensure_future(bridge.release_port())  # queued for _cmd_lock
        await asyncio.sleep(0.05)
        assert not release.done()
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            await bridge._supervise_loop_stop(t)  # the stop's deadline: W 4 s old
            assert await _wait_for(stop.done)
            assert not bridge._link_lost  # not counted as hung
            assert w_token in bridge._orphaned_off_writes
            # The release takes the lock; its own disengage waits behind W in swolectl.
            assert await _wait_for(lambda: len(calls) == 2)
            assert bridge._loop_stops_blocked
            assert bridge.weight_enabled is True and bridge.state == "FAULT"
            await bridge._supervise_loop_stop(t + 0.5)  # W still young: nothing yet
            assert not bridge._link_lost
            await bridge._supervise_loop_stop(t + 1.01)  # W hung; the release's is young
            assert bridge._link_lost
            assert any("whose caller was cancelled" in r.getMessage() for r in caplog.records)
        assert bridge.weight_enabled is True and bridge.state == "FAULT"
        assert not release.done()  # still behind W
        assert not any(e.get("reason") == "WATCHDOG_HEARTBEAT_TIMEOUT" for e in events)
        hang.set()  # W lets go: the release's write, then its close, go through
        await asyncio.wait_for(release, timeout=5.0)
        assert bridge.state == "STOCK_MODE"
        assert bridge.weight_enabled is True  # never reported off: a bring-up confirms first
        assert opened == []
    finally:
        hang.set()
        if release is not None:
            await asyncio.gather(release, return_exceptions=True)
        await bridge._settle_loop_stop()


async def test_a_release_whose_own_write_hangs_declares_the_link_lost(monkeypatch, caplog):
    """No loop stop involved: a release's own disengage write hangs. While it blocks loop stops
    no stop deadline sees that write, so the supervision checks every disengage write in flight
    on the current controller: once it is DISENGAGE_WRITE_STUCK_SEC old, the link is declared
    lost (FAULT, weight possibly on), so the loop's reconnect waits behind the release's lock.
    Before that, nothing. When the write lets go, the release completes, never reporting off."""
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 5.0)
    bridge, ctrl, _log, _events, opened = await _bridge_with_supervision_by_hand(monkeypatch)
    in_write, gate = _held_write(ctrl)
    release = None
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        release = asyncio.ensure_future(bridge.release_port())
        assert await _wait_for(in_write.is_set)
        (started,) = bridge._off_write_started.values()
        assert bridge._loop_stops_blocked
        await bridge._supervise_loop_stop(started + 4.9)
        assert not bridge._link_lost
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            await bridge._supervise_loop_stop(started + 5.01)
        assert bridge._link_lost
        assert any("being released" in r.getMessage() for r in caplog.records)
        assert bridge.weight_enabled is True and bridge.state == "FAULT"
        assert not release.done()
        gate.set()
        await asyncio.wait_for(release, timeout=5.0)
        assert bridge.state == "STOCK_MODE"
        assert bridge.weight_enabled is True  # its write was on a link since retired
        assert opened == []
    finally:
        gate.set()
        if release is not None:
            await asyncio.gather(release, return_exceptions=True)
        await bridge._settle_loop_stop()


async def test_a_release_that_fails_while_a_cancelled_write_runs_keeps_the_weight_possibly_on(
    monkeypatch,
):
    """The link is not lost: a guard-style stop (not resent) is cancelled at its deadline while
    its write is young and still running. A release then takes the lock and its own disengage
    fails at once. With the earlier write still running on that controller, nothing confirms
    the board off: the release keeps the weight counted as possibly on (FAULT, then STOCK_MODE
    with weight_enabled True)."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 5.0)
    bridge, ctrl, _log, _events, opened = await _bridge_with_supervision_by_hand(monkeypatch)
    in_write, gate = _held_write(ctrl)
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        t = time.monotonic()
        bridge._dispatch_loop_stop("Uncommanded-engage guard", t - 9.0, escalates=False)
        stop = bridge._loop_stop_task
        assert await _wait_for(in_write.is_set)
        await bridge._supervise_loop_stop(t + 1.01)  # the stop's deadline; its write ~1 s old
        assert await _wait_for(stop.done)
        assert not bridge._link_lost  # young: not a hung write path
        assert bridge._off_write_started  # but the cancelled stop's write still runs

        def fails():
            raise ControllerError("write failed")

        ctrl.disable_resistance = fails
        await asyncio.wait_for(bridge.release_port(), timeout=5.0)
        assert bridge.state == "STOCK_MODE"
        assert bridge.weight_enabled is True
        assert opened == []
    finally:
        gate.set()
        await bridge._settle_loop_stop()


async def test_a_release_between_reconnect_attempts_keeps_the_weight_possibly_on(monkeypatch):
    """The link is lost and a reconnect attempt failed, so no controller is open (not Stock
    mode). A release then can't send its disengage (it raises on the lost link): the weight is
    counted as possibly on, whatever was recorded, and stays so in STOCK_MODE."""
    bridge, ctrl, _log, _events, _opened = await _bridge_with_supervision_by_hand(monkeypatch)
    try:
        await bridge._on_link_lost("test: link down")
        bridge._controller = None  # a failed reconnect attempt leaves none open
        bridge.weight_enabled = False  # the record says off; the latch is unknown
        await bridge.release_port()
        assert bridge.state == "STOCK_MODE"
        assert bridge.weight_enabled is True
    finally:
        await bridge._settle_loop_stop()


async def test_stock_mode_with_the_weight_possibly_on_still_relaunches_stock_and_locks(
    monkeypatch,
):
    """In Stock mode with the weight counted as possibly on (no port open): a second Switch to
    Stock sends nothing and still relaunches the Stock app. The maintenance lock is set without
    a WEIGHT OFF, but not acknowledged (the kiosk's updater takes any success for a safe, locked
    motor); the weight stays counted as possibly on. Releasing the lock still works."""
    bridge, ctrl, _log, _events, _opened = await _bridge_with_supervision_by_hand(monkeypatch)
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        await bridge._on_link_lost("test: link down")
        await bridge.release_port()  # its disengage fails on the lost link: possibly on
        assert bridge.state == "STOCK_MODE" and bridge.weight_enabled is True
        ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
        switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
        proc = MagicMock()
        proc.returncode = 0
        proc.communicate = AsyncMock(return_value=(b"", b""))
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)) as sub:
            res = await switcher.switch_to_stock()
        assert res["status"] == "success"
        assert sub.call_count >= 1  # the Stock app was relaunched
        assert bridge.state == "STOCK_MODE" and bridge.weight_enabled is True
        with pytest.raises(motor_bridge_mod.MotorPortReleasedError):
            await bridge.set_maintenance_lock(True)
        assert bridge.maintenance_locked is True  # it still blocks every engage
        assert bridge.weight_enabled is True
        lock = await bridge.set_maintenance_lock(False)
        assert lock["maintenance_locked"] is False and lock["weight_enabled"] is True
    finally:
        bridge.maintenance_locked = False
        await bridge._settle_loop_stop()


async def test_a_cancelled_stops_running_write_blocks_confirmation_until_it_returns(monkeypatch):
    """A watchdog stop is cancelled at its deadline while its write is still young (in its
    worker thread), and sent afresh. The fresh write returns and clears the failed record, and
    off samples follow it. But the cancelled write still runs on the same link: no confirmation
    until its thread returns. When it returns (no sample after it yet), it still doesn't confirm:
    only a sample after its return does. The fresh write reports nothing off: the weight stays
    counted as possibly on, in FAULT, whatever the record says, until a re-init confirms it."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 5.0)
    bridge, ctrl, _log, _events, _opened = await _bridge_with_supervision_by_hand(monkeypatch)
    gate = None
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        in_write, gate = _held_write(ctrl)
        dispatched = time.monotonic() - 9.0  # it waited 9 s for the lock
        bridge._dispatch_loop_stop("Heartbeat watchdog", dispatched, escalates=True)
        first = bridge._loop_stop_task
        assert await _wait_for(in_write.is_set)
        await bridge._supervise_loop_stop(dispatched + 10.01)  # stop expired, write ~1 s old
        assert await _wait_for(first.done)
        assert not bridge._link_lost
        fresh = bridge._loop_stop_task
        assert fresh is not None and fresh is not first
        assert await _wait_for(fresh.done)  # the fresh write returned
        assert bridge._off_write_failed is False
        assert bridge.weight_enabled is True and bridge.state == "FAULT"  # possibly on
        after_fresh = ctrl.telemetry
        assert await _wait_for(lambda: ctrl.telemetry is not after_fresh)  # newer off samples
        assert ctrl.telemetry.device_enabled is False
        assert not bridge._latest_disengage_write_confirmed()  # the cancelled write still runs
        assert not bridge._board_disengage_confirmed()
        with ctrl._sample_lock:
            ctrl.sends_samples = False  # no sample after its return, yet
        gate.set()
        assert await _wait_for(lambda: not bridge._off_write_started)  # its thread returned
        assert not bridge._latest_disengage_write_confirmed()
        ctrl.resume_samples()  # samples after its return
        assert await _wait_for(bridge._latest_disengage_write_confirmed)
        assert bridge.weight_enabled is True  # nothing reported it off: a re-init confirms
    finally:
        if gate is not None:
            gate.set()
        await bridge._settle_loop_stop()


async def test_a_cancelled_disengage_write_stays_on_record_until_its_thread_returns(monkeypatch):
    """Cancelling the caller of a disengage write can't stop its worker thread. The write counts
    as failed at once, but its start time stays on record (the hang check in
    _supervise_loop_stop() reads it) until the thread returns, so a write path hung by an
    orphaned write is still seen as hung."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    in_write, gate = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance

    def held():
        ctrl._write("disable_resistance")
        in_write.set()
        gate.wait(10.0)

    try:
        ctrl.disable_resistance = held
        task = asyncio.ensure_future(bridge._write_disengage(ctrl))
        assert await _wait_for(in_write.is_set)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert bridge._off_writes_in_flight == 0 and bridge._off_write_failed is True
        assert len(bridge._off_write_started) == 1  # its thread still runs
        await asyncio.sleep(0.2)
        assert len(bridge._off_write_started) == 1
        gate.set()
        assert await _wait_for(lambda: not bridge._off_write_started)
        assert bridge._off_write_failed is True  # a cancelled write never counts as off
    finally:
        gate.set()
        ctrl.disable_resistance = real_disable
        await _stop_loop(bridge)


async def test_a_retired_preempting_stop_write_never_counts_the_weight_off(monkeypatch):
    """A watchdog-type stop preempts an idle re-init (its write goes past the re-init's lock,
    shielded). The reader dies while that write is in flight: the link loss cancels the stop and
    counts the weight as possibly on. The shielded write then returns: it ran on the retired
    link, so it does not clear weight_enabled or the failed-write record. The weight stays
    counted as possibly on until the reconnect confirms off on the new link."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    good = LinkFakeController("good", log)
    replacements = [good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=ctrl,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored.append((ev.get("disengaged"), bridge.state, bridge.weight_enabled))

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    in_write, gate = threading.Event(), threading.Event()
    seen_by_reconnect: list = []
    real_good_disable = good.disable_resistance

    def old_write():
        ctrl._write("disable_resistance")
        in_write.set()
        gate.wait(10.0)  # returns normally once released: the write "went out"

    def reconnect_write():
        seen_by_reconnect.append(bridge.weight_enabled)
        real_good_disable()

    init = None
    try:
        bridge.update_heartbeat()
        _slow_handshake(ctrl, 1.0)
        ctrl.disable_resistance = old_write
        good.disable_resistance = reconnect_write
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(bridge._can_preempt_bring_up)
        bridge._dispatch_loop_stop("Heartbeat watchdog", time.monotonic(), escalates=True)
        stop = bridge._loop_stop_task
        assert await _wait_for(in_write.is_set)
        ctrl.break_link()  # the reader dies mid-write
        assert await _wait_for(lambda: bridge._link_lost)
        assert await _wait_for(stop.done)  # cancelled by the link loss
        assert bridge.weight_enabled is True and bridge.state == "FAULT"
        gate.set()  # the shielded write now returns
        assert await _wait_for(lambda: bridge._off_writes_in_flight == 0)
        await asyncio.gather(init, return_exceptions=True)
        assert bridge.weight_enabled is True  # not cleared by the retired write
        assert bridge.state == "FAULT"
        assert bridge._off_write_failed is True
        assert not bridge._board_disengage_confirmed()
        with pytest.raises(RuntimeError):
            await bridge.enable_resistance()
        # Now let the reconnect run: it confirms off on the new link.
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
        assert await _wait_for(lambda: restored, timeout=5.0)
        assert seen_by_reconnect == [True]  # still possibly on until then
        assert restored == [(True, "IDLE_WEIGHT_OFF", False)]
    finally:
        gate.set()
        if init is not None:
            await asyncio.gather(init, return_exceptions=True)
        await _stop_loop(bridge)


async def test_a_stuck_preempting_stop_write_that_returns_later_never_counts_the_weight_off(
    monkeypatch,
):
    """A watchdog-type stop preempts an idle re-init (its write goes past the re-init's lock as a
    shielded task the re-init still waits for). It is still pending at its deadline, its write
    younger than the hung-write limit: the supervisor cancels it into FAULT with the weight
    possibly on and the stuck-stop hold. When that shielded write then returns, on the same live
    link, it must not report the weight off with its original arguments: the verdict stands
    while the re-init is still running, and after it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 0.3)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 60.0)  # no link loss
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    in_write, gate = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance

    def held_write():
        ctrl._write("disable_resistance")
        in_write.set()
        gate.wait(10.0)  # returns normally once released: the write "went out"

    init = None
    try:
        bridge.update_heartbeat()
        _slow_handshake(ctrl, 5.0)
        ctrl.disable_resistance = held_write
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(bridge._can_preempt_bring_up)
        bridge._dispatch_loop_stop("Heartbeat watchdog", time.monotonic(), escalates=True)
        stop = bridge._loop_stop_task
        assert await _wait_for(in_write.is_set)
        assert await _wait_for(stop.done)  # cancelled at its deadline by the supervisor
        assert bridge._link_lost is False
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert bridge._cutoff_stop_held()
        gate.set()  # the shielded write (and a resent one) now return, on the live link
        assert await _wait_for(lambda: bridge._off_writes_in_flight == 0)
        assert bridge._bring_up_active and not init.done()  # before the re-init's end check
        assert bridge.state == "FAULT" and bridge.weight_enabled is True  # not undone
        await asyncio.gather(init, return_exceptions=True)
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        gate.set()
        await _cancel_and_join(init)
        ctrl.disable_resistance = real_disable
        await _stop_loop(bridge)


async def test_a_preempting_write_whose_stop_is_cancelled_before_it_starts_keeps_the_verdict(
    monkeypatch,
):
    """A WEIGHT OFF past a bring-up's lock runs as a task whose coroutine starts a loop pass after
    it is created. If the supervisor cancels a stuck loop stop in that gap (FAULT, possibly on,
    the stuck-stop hold), the write, decided before that, still goes out but must not report the
    weight off when it returns: the count of cancelled stops is read when it is created."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    real_ensure_future = asyncio.ensure_future

    def created_then_cancelled(coro, *args, **kwargs):
        if getattr(coro, "__qualname__", "") == "MotorBridge._disable_resistance_unlocked":
            # The supervisor's cancellation of a stuck stop, in the gap before the task starts.
            bridge._loop_stop_abandons += 1
            bridge.state = "FAULT"
            bridge.weight_enabled = True
            bridge._stuck_stop_kinds = set()
        return real_ensure_future(coro, *args, **kwargs)

    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        mark = len(log)
        monkeypatch.setattr(asyncio, "ensure_future", created_then_cancelled)
        try:
            await bridge._disengage_during_bring_up()
        finally:
            monkeypatch.setattr(asyncio, "ensure_future", real_ensure_future)
        assert ("ctrl", "disable_resistance") in log[mark:]  # the write still went out
        assert bridge.state == "FAULT" and bridge.weight_enabled is True  # not reported off
    finally:
        await _stop_loop(bridge)


async def test_an_attachment_change_whose_weight_off_ends_possibly_on_keeps_the_bar(monkeypatch):
    """BAR -> HANDLES with the weight on sends WEIGHT OFF first. If a stuck loop stop is
    cancelled into FAULT (possibly on, the stuck-stop hold) while that write runs, the write
    returns without reporting the weight off. The change is then refused: the attachment stays
    BAR, so the bar-tilt cutout still fires while the weight may be on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 0.3)
    monkeypatch.setattr(motor_bridge_mod, "DISENGAGE_WRITE_STUCK_SEC", 60.0)  # no link loss
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    in_write, gate = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance

    def held_write():
        real_disable()
        in_write.set()
        gate.wait(10.0)  # returns normally once released: the write "went out"

    change = None
    try:
        await bridge.set_accessory("BAR")
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        assert bridge.weight_enabled is True and bridge.state == "ACTIVE_WEIGHT_ON"
        ctrl.disable_resistance = held_write
        change = asyncio.ensure_future(bridge.set_accessory("HANDLES"))
        assert await _wait_for(in_write.is_set)
        # A stop waiting for the lock the change holds, cancelled at its deadline.
        bridge._dispatch_loop_stop("Heartbeat watchdog", time.monotonic(), escalates=True)
        stop = bridge._loop_stop_task
        assert await _wait_for(stop.done)
        # No further deadline from here (repeated ones would declare the link lost).
        monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 1e9)
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert bridge._cutoff_stop_held()
        gate.set()  # the change's WEIGHT OFF now returns
        with pytest.raises(MotorLoadRefused):
            await asyncio.wait_for(change, timeout=5.0)
        assert bridge.active_accessory == "BAR"
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        await bridge._settle_loop_stop()
        bridge.bar_tilt_dwell_ms = 0.0
        assert not bridge._loop_stop_busy(time.monotonic())
        assert await bridge._check_bar_tilt_safety(0.0, 100.0) is False  # the dwell starts
        assert await bridge._check_bar_tilt_safety(0.0, 100.0) is True  # the cutout fires
    finally:
        gate.set()
        await _cancel_and_join(change)
        ctrl.disable_resistance = real_disable
        await bridge._settle_loop_stop()
        await _stop_loop(bridge)


async def test_a_reconnect_whose_latch_reads_on_after_the_arm_queries_stays_in_fault(
    monkeypatch, caplog
):
    """A reconnect's disengage is confirmed off before its arm-sensor queries. Its commit, after
    them, checks the latest sample again (the re-init's commit check): here the latch reads on
    during the queries, so the reconnect keeps the new link but publishes no IDLE_WEIGHT_OFF
    and no `disengaged: true`: FAULT, the weight counted as possibly on, enables refused. Its
    safety timers (bar tilt, inactivity) still restart for the new link."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    first = LinkFakeController("old", log)
    good = LinkFakeController("good", log)

    def send_raw(*_args, **_kwargs):
        good._write("send_raw")
        good._new_sample(device_enabled=True)  # the latch comes back on during the queries

    good.send_raw = send_raw
    replacements = [good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored.append((ev.get("disengaged"), bridge.state, bridge.weight_enabled))

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        # Safety timers from before the outage, which the new link must not inherit.
        bridge._bar_tilt_start_time = time.monotonic() - 100.0
        bridge._last_cable_activity_ts = 0.0
        broke_at = time.monotonic()
        with caplog.at_level("CRITICAL", logger="tonal-daemon"):
            first.break_link()
            assert await _wait_for(lambda: restored, timeout=5.0), "link was not restored"
        assert bridge._bar_tilt_start_time is None  # restarted for the new link
        assert bridge._last_cable_activity_ts >= broke_at
        assert ("good", "disable_resistance") in log and ("good", "send_raw") in log
        assert restored == [(False, "FAULT", True)]
        assert bridge._controller is good and not bridge._link_lost  # the link is kept
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert any("not confirmed off at the end" in r.getMessage() for r in caplog.records)
        with pytest.raises(RuntimeError):
            await bridge.enable_resistance()
    finally:
        await _stop_loop(bridge)


async def test_no_loop_stop_starts_during_the_release_write(monkeypatch):
    """release_port() blocks new loop stops while it runs. The heartbeat expires during the
    release's own disengage write: the live loop's watchdog must not queue a stop behind it (it
    would run after the release and emit its cutout event with no write behind it). The release's
    own write is not held up by this."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=0.3), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    in_write, go_on = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance

    def slow_release_write():
        ctrl.disable_resistance = real_disable
        in_write.set()
        go_on.wait(5.0)
        real_disable()

    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        mark = len(log)
        ctrl.disable_resistance = slow_release_write
        checks: list = []
        real_check = bridge._check_watchdog

        async def check_watchdog():
            expired = time.monotonic() - bridge.last_heartbeat > bridge.watchdog_timeout_sec
            handled = await real_check()
            checks.append((expired, handled))
            return handled

        monkeypatch.setattr(bridge, "_check_watchdog", check_watchdog)
        release = asyncio.ensure_future(bridge.release_port())
        assert await _wait_for(in_write.is_set)
        bridge.last_heartbeat = time.monotonic() - 10.0  # expired while the release writes
        # Two completed watchdog checks that saw it expired, with the weight still on.
        assert await _wait_for(lambda: sum(1 for e, _ in checks if e) >= 2)
        assert bridge.weight_enabled is True  # the watchdog's trigger holds
        assert bridge._loop_stop_task is None  # but no stop was started
        assert not any(handled for _, handled in checks)
        go_on.set()
        await release
        await asyncio.sleep(0.2)
        assert bridge.state == "STOCK_MODE"
        assert log[mark:].count(("ctrl", "disable_resistance")) == 1  # the release's own
        assert not any(e.get("reason") == "WATCHDOG_HEARTBEAT_TIMEOUT" for e in events)
    finally:
        go_on.set()
        await _stop_loop(bridge)


async def test_a_good_tick_in_fault_does_not_rearm_the_loop_fault_alert(monkeypatch, caplog):
    """A good tick ends the error streak but not FAULT, so failures that resume afterwards are the
    same FAULT: the fail-safe sends its disengage again (the weight may be on) and logs a
    WARNING, but sends the kiosk no second TELEMETRY_LOOP_FAULT event (no second banner or cutout
    cue). A re-init that confirms the board off ends that FAULT; the failed tick after it enters
    a new one, which gets one new event."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    try:
        await bridge.enable_resistance()
        with caplog.at_level("WARNING", logger="tonal-daemon"):
            ctrl._new_sample(left_cable_position=None)
            assert await _wait_for(lambda: _loop_fault_events(events))
            ctrl._new_sample(left_cable_position=10.0)  # a good tick ends the streak...
            assert await _wait_for(lambda: bridge._loop_errors_since is None)
            assert bridge.state == "FAULT"  # ...but not FAULT
            mark = len(log)
            ctrl._new_sample(left_cable_position=None)  # failures resume past the threshold
            assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:])
            await asyncio.sleep(0.5)
            assert bridge.state == "FAULT"
            assert len(_loop_fault_events(events)) == 1  # the same FAULT: no second alert
            assert _loop_log_counts(caplog)[1] == 1  # one CRITICAL line
            assert any(
                "in the FAULT already reported" in r.getMessage() for r in caplog.records
            )

        await bridge.initialize()  # confirms the board off: this FAULT is over
        assert await _wait_for(lambda: len(_loop_fault_events(events)) == 2)  # a new FAULT
        assert bridge.state == "FAULT"
        await asyncio.sleep(0.5)
        assert len(_loop_fault_events(events)) == 2  # once for it
    finally:
        await _stop_loop(bridge)


async def test_read_only_loop_fault_alerts_stay_scoped_to_their_streaks(monkeypatch):
    """A read-only link sends nothing and changes no state, so its alert is once per error
    streak: a good tick ends one, and failures after it alert again (once)."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, read_only=True)
    try:
        state = bridge.state
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: len(_loop_fault_events(events)) == 1)
        ctrl._new_sample(left_cable_position=10.0)  # a good tick ends the streak
        assert await _wait_for(lambda: bridge._loop_errors_since is None)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: len(_loop_fault_events(events)) == 2)
        await asyncio.sleep(0.5)
        assert len(_loop_fault_events(events)) == 2  # once per streak
        assert bridge.state == state  # unchanged
        assert log[mark:] == []  # nothing sent
    finally:
        await _stop_loop(bridge)


async def test_telemetry_loop_failsafe_retries_until_a_reinit_confirms_off(monkeypatch):
    """A returned disengage write is no proof, and swolectl keeps its last sample when frames
    stop: with the weight possibly on, the fail-safe sends its disengage again at its bounded
    rate, also once a fresh sample reads off, until a re-init confirms the board off."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, fault_sec=0.5)
    try:
        ctrl._new_sample(left_cable_position=None)  # latch reads off in this sample
        ctrl.sends_samples = False  # ...and it is the last one: no frame arrives after it
        await bridge.enable_resistance()  # the enable adds no sample: the latch still reads off
        mark = len(log)
        assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) >= 2)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # never reported off on a returned write

        ctrl.sends_samples = True
        ctrl._new_sample()  # a fresh sample with the latch off: weight_enabled is still True
        sent = log[mark:].count(("ctrl", "disable_resistance"))
        assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) > sent)

        await bridge.initialize()  # disengages and waits for the board to confirm off
        assert bridge.weight_enabled is False
        # Ticks still fail: FAULT again. The board confirms the weight off, which changes only
        # what is reported: WEIGHT OFF is still sent at the retry rate.
        assert await _wait_for(lambda: bridge.state == "FAULT")
        mark = len(log)
        await asyncio.sleep(0.8)  # more than two retry intervals
        assert ("ctrl", "disable_resistance") in log[mark:]  # sent anyway (DECISIONS section 9)
    finally:
        await _stop_loop(bridge)


async def test_telemetry_loop_failsafe_ignores_a_sample_decoded_during_its_disengage(monkeypatch):
    """Only a sample received after the disengage write returned confirms it. An off sample
    decoded while the write was pending, with no frame after it, must not end the retries."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    try:
        await bridge.enable_resistance()
        original_disable = ctrl.disable_resistance

        def disable_then_go_quiet():
            original_disable()  # an off sample arrives while the write is still pending...
            ctrl.sends_samples = False  # ...and is the last one

        ctrl.disable_resistance = disable_then_go_quiet
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:])
        await asyncio.sleep(1.2)  # retries at most every 0.3 s
        assert 2 <= log[mark:].count(("ctrl", "disable_resistance")) <= 6
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


async def test_a_self_latched_failsafe_write_needs_a_sample_after_it_returns(monkeypatch):
    """No commanded engagement: weight_enabled stays False while the board latches on by itself,
    so the confirmation check reads the sample boundary. The fail-safe's write returns, but its
    only off sample was decoded while it ran, with none after it: it is retried. Once a sample
    arrives after a returned write, the board is confirmed off and the attempts stop."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    original_disable = ctrl.disable_resistance
    quiet = {"on": True}

    def off_sample_during_the_write():
        original_disable()  # the latch reads off in a sample decoded during the write...
        if quiet["on"]:
            with ctrl._sample_lock:  # ...and it is the last one
                ctrl.sends_samples = False

    ctrl.disable_resistance = off_sample_during_the_write
    try:
        assert bridge.weight_enabled is False
        mark = len(log)
        ctrl._new_sample(device_enabled=True, left_cable_position=None)  # latched on by itself
        assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) >= 2)
        assert bridge.weight_enabled is False  # the fail-safe changes no reported state
        assert not bridge._board_disengage_confirmed()
        quiet["on"] = False
        sent = log[mark:].count(("ctrl", "disable_resistance"))
        assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) > sent)
        with ctrl._sample_lock:
            ctrl.sends_samples = True  # samples after that returned write
        assert await _wait_for(bridge._board_disengage_confirmed)
        mark = len(log)
        await asyncio.sleep(0.8)  # more than two retry intervals
        assert ("ctrl", "disable_resistance") in log[mark:]  # sent anyway (DECISIONS section 9)
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("timing", ["overdue", "too_early"])
async def test_a_queued_failsafe_stop_behind_an_unconfirmed_weight_off_waits_only_if_early(
    monkeypatch, timing
):
    """The fail-safe's stop waits for _cmd_lock while a WEIGHT OFF holds it; that WEIGHT OFF's
    write returns but the board's latch keeps reading on (unconfirmed). Once the stop holds the
    lock: if that write started less than the retry interval ago, the stop is skipped (the next
    failed tick retries on the interval); if it started longer ago (the stop is overdue), the
    stop is sent at once."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, retry_sec=1.0)
    ctrl.disable_takes_effect = False  # the latch keeps reading on: nothing confirms off
    queued: list = []
    real_disable = bridge.disable_resistance

    async def disable_resistance(report_off=True, **kwargs):
        if not report_off:
            queued.append(True)
        await real_disable(report_off, **kwargs)

    monkeypatch.setattr(bridge, "disable_resistance", disable_resistance)
    held = False
    try:
        await bridge.enable_resistance()
        await bridge._cmd_lock.acquire()  # e.g. a WEIGHT OFF holding the lock
        held = True
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: bridge.state == "FAULT" and queued)
        stop = bridge._loop_stop_task
        assert stop is not None and not stop.done()
        mark = len(log)
        await bridge._disable_resistance_unlocked()  # its write returns, unconfirmed
        assert log[mark:].count(("ctrl", "disable_resistance")) == 1
        if timing == "overdue":
            await asyncio.sleep(1.2)  # past the retry interval since that write started
        bridge._cmd_lock.release()
        held = False
        await asyncio.wait_for(asyncio.shield(stop), timeout=5.0)
        sent = log[mark:].count(("ctrl", "disable_resistance"))
        assert sent == (2 if timing == "overdue" else 1)
        assert bridge.state == "FAULT"
    finally:
        if held:
            bridge._cmd_lock.release()
        await _stop_loop(bridge)


async def test_a_reinit_that_wins_the_lock_over_the_failsafe_disengage_stays_idle(monkeypatch):
    """A re-init queued ahead of the fail-safe's disengage confirms the board off and publishes
    IDLE_WEIGHT_OFF. If ticks then succeed, that recovery stands: the disengage that ran after it
    does not latch FAULT on the earlier failures."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    held = False
    try:
        await bridge.enable_resistance()
        await bridge._cmd_lock.acquire()  # a command in flight
        held = True
        reinit = asyncio.ensure_future(bridge.initialize())  # queues for _cmd_lock first
        await asyncio.sleep(0.05)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: bridge._loop_fault_disengage_at is not None)
        assert bridge.state == "FAULT"  # its disengage now waits for _cmd_lock, behind the re-init
        ctrl._new_sample(left_cable_position=10.0)  # frames build again from here
        bridge._cmd_lock.release()
        held = False
        await reinit
        assert await _wait_for(lambda: bridge._loop_errors_since is None)  # a good tick
        await asyncio.sleep(0.3)
        assert bridge.state == "IDLE_WEIGHT_OFF"
        await bridge.enable_resistance()
        assert bridge.state == "ACTIVE_WEIGHT_ON"
    finally:
        if held:
            bridge._cmd_lock.release()
        await _stop_loop(bridge)


async def test_failsafe_disengage_is_not_reported_off_until_a_reinit(monkeypatch):
    """The fail-safe's disengage changes no reported state: /health keeps the weight possibly on
    (weight_enabled True, FAULT) after its write returns, also once the board reads off, until a
    re-init confirms it off. AGENTS.md section 2: a returned write is no proof."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    monkeypatch.setattr(daemon_main, "motor", bridge)
    try:
        await bridge.enable_resistance()
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        # Fresh samples read the latch off, but weight_enabled stays True: retried at its rate.
        assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) >= 2)
        health = await daemon_main.get_health()
        assert health["state"] == "FAULT"
        assert health["weight_enabled"] is True
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()

        ctrl._new_sample(left_cable_position=10.0)  # frames build again
        assert await _wait_for(lambda: bridge._loop_errors_since is None)
        assert (await daemon_main.get_health())["weight_enabled"] is True  # until a re-init
        await bridge.initialize()  # disengages and waits for the board to confirm off
        health = await daemon_main.get_health()
        assert health["state"] == "IDLE_WEIGHT_OFF"
        assert health["weight_enabled"] is False
    finally:
        await _stop_loop(bridge)


async def test_failsafe_disengage_leaves_the_heartbeat_watchdog_as_on_main(monkeypatch):
    """With weight_enabled left True, a heartbeat that expires gets the watchdog's one disengage
    (which, as on main, reports the weight off), not one per tick; the fail-safe goes on at its own
    bounded rate."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, retry_sec=0.6)
    original_disable = ctrl.disable_resistance
    sent_at: list = []

    def disable_then_go_quiet():
        sent_at.append(time.monotonic())
        original_disable()  # an off sample decoded during the write, and none after it
        with ctrl._sample_lock:  # no reader sample can land after the write's
            ctrl.sends_samples = False

    def watchdog_events():
        return [e for e in events if e.get("reason") == "WATCHDOG_HEARTBEAT_TIMEOUT"]

    try:
        await bridge.enable_resistance()
        ctrl.disable_resistance = disable_then_go_quiet
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: len(sent_at) >= 1)
        assert bridge.weight_enabled is True
        bridge.last_heartbeat = time.monotonic() - 3600.0  # the kiosk went quiet
        assert await _wait_for(lambda: len(watchdog_events()) == 1)
        after_watchdog = len(sent_at)
        # The fail-safe goes on (each write's off sample is decoded during it, none after it)...
        assert await _wait_for(lambda: len(sent_at) >= after_watchdog + 2, timeout=5.0)
        assert len(watchdog_events()) == 1  # ...and the watchdog fired once, as on main
        # Fail-safe writes after the watchdog's own are at least its retry interval apart.
        failsafe = sent_at[after_watchdog:]
        assert all(b - a >= 0.5 for a, b in zip(failsafe, failsafe[1:]))
        assert bridge.state == "FAULT"
        assert not bridge._loop_task.done()
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("failsafe", ["latched_on", "reads_off"])
async def test_an_idle_reinit_during_which_fault_is_entered_stays_in_fault(monkeypatch, failsafe):
    """A re-init that started idle with the weight off doesn't own the disengage (its own extra
    one comes after the handshake). If FAULT is entered during its handshake (here by the
    telemetry-loop fail-safe, which sends a disengage whether the board latched on by itself or
    still reads off),
    the re-init doesn't clear it, even once the board reads off: FAULT, the weight possibly on.
    The next re-init starts in FAULT, so it disengages and waits for the board to confirm off."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    entered = threading.Event()
    release = threading.Event()
    real_bring_up = ctrl.bring_up
    real_build = bridge._build_frame_from_swolectl
    frames_fail = {"on": False}

    def held_bring_up():
        real_bring_up()
        entered.set()
        release.wait(timeout=5.0)

    def build():
        if frames_fail["on"]:
            raise TypeError("frame build failed")
        return real_build()

    post_write: list = []  # the receive-stream marks the bridge recorded once a write returned
    real_write_disengage = bridge._write_disengage

    async def write_disengage(ctrl_, *args, **kwargs):
        baseline = await real_write_disengage(ctrl_, *args, **kwargs)
        post_write.append(baseline)
        return baseline

    monkeypatch.setattr(bridge, "_build_frame_from_swolectl", build)
    monkeypatch.setattr(bridge, "_write_disengage", write_disengage)
    ctrl.bring_up = held_bring_up
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(entered.is_set)
        mark = len(log)
        if failsafe == "latched_on":
            ctrl._new_sample(device_enabled=True)  # the board latches on by itself...
        frames_fail["on"] = True  # ...while frames stop building
        assert await _wait_for(lambda: bridge.state == "FAULT")
        if failsafe == "latched_on":
            # Past the re-init's lock; the fake's write leaves the latch reading off. Once the
            # bridge has recorded the write's end, a sample sent after it reads off.
            assert await _wait_for(lambda: len(post_write) >= 1)
            mark_ = post_write[-1]
            assert mark_.rx is not None

            def qualifying_off():
                sample = ctrl.telemetry  # one sample for both checks
                return getattr(sample, "device_enabled", None) is False and mark_.rx.after(
                    sample, mark_
                )

            assert await _wait_for(qualifying_off)
        else:
            assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:])
        assert not init.done()
        frames_fail["on"] = False
        release.set()
        with pytest.raises(Exception, match="fault event during the bring-up"):
            await init
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()

        ctrl.bring_up = real_bring_up
        mark = len(log)
        await bridge.initialize()  # from FAULT: disengage, then wait for the board's off reading
        assert ("ctrl", "disable_resistance") in log[mark:]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_a_reinit_from_fault_completes_while_the_failsafe_would_retry(monkeypatch):
    """A re-init from FAULT owns the disengage: while it runs, longer than the fail-safe's retry
    interval and with ticks failing throughout, the fail-safe sends nothing, so no fail-safe
    write is pending during its settle window and it can finish. Its own disengage is the only
    one sent, and the board confirms it off: IDLE_WEIGHT_OFF."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)  # retry every 0.3 s
    entered = threading.Event()
    release = threading.Event()
    real_bring_up = ctrl.bring_up

    def held_bring_up():
        real_bring_up()
        entered.set()
        release.wait(timeout=5.0)

    try:
        await bridge.enable_resistance()
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)  # frames fail from here to the end
        assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) >= 2)
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        ctrl.bring_up = held_bring_up
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(entered.is_set)
        mark = len(log)
        await asyncio.sleep(1.0)  # more than three retry intervals: nothing must be sent
        assert ("ctrl", "disable_resistance") not in log[mark:]
        release.set()
        await init  # no "fault event during the bring-up": it published IDLE_WEIGHT_OFF
        assert log[mark:].count(("ctrl", "disable_resistance")) == 1  # the re-init's own
        assert bridge.weight_enabled is False  # (the next failed tick may already be FAULT)
        # Ticks still fail: FAULT again. The board confirms the weight off, which changes only
        # what is reported: WEIGHT OFF is still sent.
        assert await _wait_for(lambda: bridge.state == "FAULT")
        mark = len(log)
        await asyncio.sleep(0.8)
        assert ("ctrl", "disable_resistance") in log[mark:]  # sent anyway (DECISIONS section 9)
    finally:
        release.set()
        await _stop_loop(bridge)


@pytest.mark.parametrize("samples", ["stop_during_the_write", "continue_after_it"])
async def test_failsafe_retries_after_a_failed_write_despite_an_off_sample_during_it(
    monkeypatch, samples
):
    """A disengage write that raises confirms nothing until a later write returns: neither an
    off sample decoded while it was pending, with none after it, nor fresh off samples after it
    end the fail-safe's retries, also with weight_enabled False (a board that latched on by
    itself). Once a write returns and a later sample reads off, they end."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    original_disable = ctrl.disable_resistance
    writes = {"fail": True, "in_flight": 0}

    def off_sample_then_raise():
        writes["in_flight"] += 1
        try:
            original_disable()  # the latch reads off in a sample decoded during the write...
            if writes["fail"]:
                if samples == "stop_during_the_write":
                    with ctrl._sample_lock:  # ...the last one...
                        ctrl.sends_samples = False
                raise ControllerError("write timed out")  # ...and the write reports a failure
        finally:
            writes["in_flight"] -= 1

    ctrl.disable_resistance = off_sample_then_raise
    try:
        assert bridge.weight_enabled is False
        mark = len(log)
        ctrl._new_sample(device_enabled=True, left_cable_position=None)  # latched on by itself
        assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) >= 2)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is False  # the fail-safe changes no reported state

        writes["fail"] = False  # from the next write on, it returns
        assert await _wait_for(lambda: writes["in_flight"] == 0)  # no failing write still running
        with ctrl._sample_lock:
            ctrl.sends_samples = True
        assert await _wait_for(bridge._board_disengage_confirmed)  # a write returned, then off
        mark = len(log)
        await asyncio.sleep(0.8)  # more than two retry intervals
        assert ("ctrl", "disable_resistance") in log[mark:]  # sent anyway (DECISIONS section 9)
    finally:
        await _stop_loop(bridge)


async def test_no_sample_confirms_off_while_a_disengage_write_is_pending(monkeypatch):
    """While a disengage write runs, no sample confirms the board off, not even fresh ones
    reading the latch off; once it has returned, a sample received after it does."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    entered = threading.Event()
    release = threading.Event()
    original_disable = ctrl.disable_resistance

    def held_disable():
        original_disable()  # the latch reads off, and samples keep arriving meanwhile
        entered.set()
        release.wait(timeout=5.0)

    ctrl.disable_resistance = held_disable
    try:
        assert await _wait_for(bridge._board_disengage_confirmed)
        off = asyncio.ensure_future(bridge.disable_resistance())
        assert await _wait_for(entered.is_set)
        await asyncio.sleep(0.1)  # fresh samples, the latch reading off, while the write runs
        assert ctrl.telemetry.device_enabled is False
        assert not bridge._board_disengage_confirmed()
        release.set()
        await off
        assert await _wait_for(bridge._board_disengage_confirmed)
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_an_off_sample_during_a_later_weight_off_write_confirms_nothing(monkeypatch):
    """A WEIGHT OFF's write returns, but the only sample reading off was decoded while it was
    pending, and none arrives after it: no confirmation (the baseline is the sample current when
    the write returned, not when it started). When ticks then fail, the fail-safe still sends its
    disengage and retries it, until a sample received after a returned write reads off."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    real_build = bridge._build_frame_from_swolectl
    frames_fail = {"on": False}
    original_disable = ctrl.disable_resistance
    writes = {"last_sample": True, "in_flight": 0}

    def build():
        if frames_fail["on"]:
            raise TypeError("frame build failed")
        return real_build()

    def off_sample_during_the_write():
        writes["in_flight"] += 1
        try:
            original_disable()  # the latch reads off in a sample decoded during the write...
            if writes["last_sample"]:
                with ctrl._sample_lock:  # ...the last one: none arrives after the write returns
                    ctrl.sends_samples = False
        finally:
            writes["in_flight"] -= 1

    monkeypatch.setattr(bridge, "_build_frame_from_swolectl", build)
    try:
        await bridge.enable_resistance()
        ctrl.disable_resistance = off_sample_during_the_write
        await bridge.disable_resistance()  # WEIGHT OFF: its write returned
        assert bridge.weight_enabled is False and bridge.state == "IDLE_WEIGHT_OFF"
        assert ctrl.telemetry.device_enabled is False
        assert not bridge._board_disengage_confirmed()  # decoded before the write returned
        mark = len(log)
        frames_fail["on"] = True
        assert await _wait_for(lambda: log[mark:].count(("ctrl", "disable_resistance")) >= 2)
        assert bridge.state == "FAULT"

        writes["last_sample"] = False  # from the next write on, samples keep arriving after it
        assert await _wait_for(lambda: writes["in_flight"] == 0)  # none of the others running
        with ctrl._sample_lock:
            ctrl.sends_samples = True
        assert await _wait_for(bridge._board_disengage_confirmed)  # a write returned, then off
        mark = len(log)
        await asyncio.sleep(0.8)  # more than two retry intervals
        assert ("ctrl", "disable_resistance") in log[mark:]  # sent anyway (DECISIONS section 9)
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize(
    "meanwhile", ["reinit_confirms_off", "reinit_then_a_failed_weight_off", "nothing"]
)
async def test_a_failsafe_disengage_that_waited_for_the_lock_is_rechecked(monkeypatch, meanwhile):
    """The fail-safe decides to disengage, then waits for _cmd_lock. If a re-init holds it and
    confirms the board off meanwhile, the stop is no longer needed and isn't sent (it could only
    fail into a FAULT without a failed tick after that confirmation). If a WEIGHT OFF whose
    write failed ran after that re-init, the board is no longer confirmed off: it is sent. With
    no re-init, it is sent."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    real_build = bridge._build_frame_from_swolectl
    frames_fail = {"on": False}
    queued = []
    real_disable = bridge.disable_resistance

    def build():
        if frames_fail["on"]:
            raise TypeError("frame build failed")
        return real_build()

    async def disable_resistance(report_off=True, **kwargs):
        if not report_off:
            queued.append(True)  # the fail-safe decided to send it
        await real_disable(report_off, **kwargs)

    monkeypatch.setattr(bridge, "_build_frame_from_swolectl", build)
    monkeypatch.setattr(bridge, "disable_resistance", disable_resistance)
    try:
        await bridge.enable_resistance()
        async with bridge._cmd_lock:  # e.g. a re-init that can't be preempted yet
            frames_fail["on"] = True
            assert await _wait_for(lambda: len(queued) >= 1)  # waiting for the lock
            await asyncio.sleep(0.05)
            frames_fail["on"] = False  # the loop goes on; the stop waits for the lock
            mark = len(log)
            if meanwhile != "nothing":
                await bridge._bring_up_link_unlocked()
                assert log[mark:].count(("ctrl", "disable_resistance")) == 1  # its own
                assert bridge.weight_enabled is False
            if meanwhile == "reinit_confirms_off":
                # Past the retry interval since the re-init's own write: within it, the rate
                # limit alone (not the confirmation) would leave this one to the next failed tick.
                await asyncio.sleep(motor_bridge_mod.TELEMETRY_LOOP_FAULT_RETRY_SEC + 0.05)
            if meanwhile == "reinit_then_a_failed_weight_off":
                real_ctrl_disable = ctrl.disable_resistance

                def write_fails():
                    raise ControllerError("write timed out")

                ctrl.disable_resistance = write_fails
                with pytest.raises(ControllerError):  # a WEIGHT OFF queued behind the re-init
                    await bridge._disable_resistance_unlocked()
                ctrl.disable_resistance = real_ctrl_disable
                assert bridge.state == "FAULT"
                await asyncio.sleep(0.1)  # fresh samples, the latch reading off, after it failed
                assert ctrl.telemetry.device_enabled is False
                assert not bridge._board_disengage_confirmed()
            mark = len(log)
        # The stop runs beside the loop: wait for it, not for the streak to end.
        assert await _wait_for(lambda: bridge._loop_stop_task.done())
        if meanwhile == "reinit_confirms_off":
            # Sent though the re-init confirmed the board off: the write only, no state change.
            assert ("ctrl", "disable_resistance") in log[mark:]
            assert bridge.state == "IDLE_WEIGHT_OFF"
        else:
            assert ("ctrl", "disable_resistance") in log[mark:]
            assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


async def test_failsafe_retry_interval_counts_from_the_write_not_the_lock_wait(monkeypatch):
    """A fail-safe disengage that waited for _cmd_lock is retried no sooner than the retry
    interval after its write started, not right after (the wait doesn't count)."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, retry_sec=0.6)
    original_disable = ctrl.disable_resistance
    sent_at: list = []

    def timed_disable():
        sent_at.append(time.monotonic())
        original_disable()

    ctrl.disable_resistance = timed_disable
    try:
        await bridge.enable_resistance()
        async with bridge._cmd_lock:  # e.g. a command that holds the lock for a while
            ctrl._new_sample(left_cable_position=None)
            assert await _wait_for(lambda: bridge.state == "FAULT")
            await asyncio.sleep(1.0)  # the fail-safe's disengage waits for the lock
            assert sent_at == []
        assert await _wait_for(lambda: len(sent_at) >= 2, timeout=5.0)
        assert sent_at[1] - sent_at[0] >= 0.5
    finally:
        await _stop_loop(bridge)


async def test_a_later_fault_gets_the_failsafe_disengage_again(monkeypatch):
    """The fail-safe's own sample check belongs to its streak. After a good tick and a re-init, a
    later FAULT with the weight possibly on (here a WEIGHT OFF whose write failed) gets the
    fail-safe's disengage again when frames fail, not an old write's confirmation."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    original_disable = ctrl.disable_resistance
    try:
        await bridge.enable_resistance()
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:])
        ctrl._new_sample(left_cable_position=10.0)  # frames build again
        assert await _wait_for(lambda: bridge._loop_errors_since is None)
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        await bridge.enable_resistance()

        def off_sample_then_timeout():
            original_disable()  # the latch reads off in a sample...
            raise ControllerError("write timed out")  # ...but the write reports a failure

        ctrl.disable_resistance = off_sample_then_timeout
        with pytest.raises(ControllerError):
            await bridge.disable_resistance()
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        ctrl.disable_resistance = original_disable
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[mark:])
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


async def test_failsafe_disengage_changes_no_reported_state_for_a_self_latched_board(monkeypatch):
    """The board latches on by itself while weight_enabled is False, and frames stop building.
    The fail-safe adds a WEIGHT OFF and enters FAULT, but its write changes no reported state:
    /health's weight_enabled before, during and after that unconfirmed write is what it was before
    the latch, as on main, which reports a self-latched board the same way. Reporting it possibly
    on is the planned follow-up D2."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    monkeypatch.setattr(daemon_main, "motor", bridge)
    entered = threading.Event()
    release = threading.Event()
    original_disable = ctrl.disable_resistance

    def held_disable():
        entered.set()
        release.wait(timeout=5.0)
        original_disable()

    ctrl.disable_resistance = held_disable
    ctrl.disable_takes_effect = False  # the board keeps reporting its latch on
    write_returned = []  # the bridge recorded the write's end: it has processed the write
    real_write_disengage = bridge._write_disengage

    async def write_disengage(ctrl_, *args, **kwargs):
        baseline = await real_write_disengage(ctrl_, *args, **kwargs)
        write_returned.append(True)
        return baseline

    monkeypatch.setattr(bridge, "_write_disengage", write_disengage)
    try:
        before = await daemon_main.get_health()
        assert before["state"] == "IDLE_WEIGHT_OFF" and before["weight_enabled"] is False
        mark = len(log)
        ctrl._new_sample(device_enabled=True, left_cable_position=None)
        await asyncio.sleep(0.1)  # latched, frames failing, before the fail-safe's 0.3 s
        assert (await daemon_main.get_health())["weight_enabled"] is before["weight_enabled"]
        assert await _wait_for(entered.is_set)
        during = await daemon_main.get_health()
        assert during["weight_enabled"] is before["weight_enabled"]
        assert during["state"] == "FAULT"  # the fail-safe's own addition, besides the WEIGHT OFF
        release.set()
        assert await _wait_for(lambda: len(write_returned) >= 1)  # the bridge has resumed
        assert ("ctrl", "disable_resistance") in log[mark:]
        after = await daemon_main.get_health()
        assert after["weight_enabled"] is before["weight_enabled"]
        assert after["state"] == "FAULT"
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_an_enable_whose_write_runs_when_the_failsafe_faults_ends_in_fault(monkeypatch):
    """The fail-safe sets FAULT without _cmd_lock. An enable already past its FAULT check must
    not finish as ACTIVE_WEIGHT_ON: it counts the weight as possibly on, disengages and fails."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    entered = threading.Event()
    release = threading.Event()
    original_enable = ctrl.enable_resistance

    def slow_enable():
        entered.set()
        release.wait(timeout=5.0)
        original_enable()

    ctrl.enable_resistance = slow_enable
    try:
        start = len(log)
        enabling = asyncio.ensure_future(bridge.enable_resistance())
        assert await _wait_for(entered.is_set)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: bridge.state == "FAULT")
        await asyncio.sleep(0.3)
        assert log[start:] == []  # the weight read off: nothing sent (the enable write waits)
        mark = len(log)
        release.set()
        with pytest.raises(RuntimeError, match="entered FAULT during the enable"):
            await enabling
        assert log[mark:][:2] == [("ctrl", "enable_resistance"), ("ctrl", "disable_resistance")]
        assert ("ctrl", "enable_resistance") not in log[mark + 1:]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # possibly on until a re-init confirms it off
        await asyncio.sleep(0.3)
        assert bridge.state == "FAULT"
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_a_queued_failsafe_disengage_leaves_the_retry_to_the_loop_after_a_cleanup(
    monkeypatch,
):
    """A repeat enable, with the weight on, is writing when the fail-safe enters FAULT; the
    fail-safe's disengage waits for _cmd_lock. The enable ends in FAULT and sends its own cleanup
    disengage. The queued one is then not sent right after it: the next disengage follows the
    retry interval."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, retry_sec=60.0)
    entered = threading.Event()
    release = threading.Event()
    original_enable = ctrl.enable_resistance
    queued = []
    real_disable = bridge.disable_resistance

    def slow_enable():
        entered.set()
        release.wait(timeout=5.0)
        original_enable()

    async def disable_resistance(report_off=True, **kwargs):
        if not report_off:
            queued.append(True)  # the fail-safe decided to send it
        await real_disable(report_off, **kwargs)

    monkeypatch.setattr(bridge, "disable_resistance", disable_resistance)
    try:
        await bridge.enable_resistance()  # the weight is on
        ctrl.enable_resistance = slow_enable
        enabling = asyncio.ensure_future(bridge.enable_resistance())  # a repeat enable
        assert await _wait_for(entered.is_set)
        mark = len(log)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: bridge.state == "FAULT" and queued)  # waiting for the lock
        queued_stop = bridge._loop_stop_task
        assert queued_stop is not None and not queued_stop.done()
        assert log[mark:] == []
        release.set()
        with pytest.raises(RuntimeError, match="entered FAULT during the enable"):
            await enabling
        await asyncio.wait_for(asyncio.shield(queued_stop), timeout=5.0)  # it has run
        assert log[mark:].count(("ctrl", "disable_resistance")) == 1  # the cleanup's only
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_an_enable_cleanup_disengage_needs_a_sample_after_its_write(monkeypatch):
    """The disengage after an enable that ended in FAULT confirms only with a sample received
    after its write returned. An off sample decoded during that write, with no frame after it,
    leaves the weight possibly on, so the fail-safe goes on sending the disengage."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    entered = threading.Event()
    release = threading.Event()
    original_enable = ctrl.enable_resistance
    original_disable = ctrl.disable_resistance

    def slow_enable():
        entered.set()
        release.wait(timeout=5.0)
        original_enable()

    def disable_then_go_quiet():
        original_disable()  # an off sample arrives while the write is still pending...
        with ctrl._sample_lock:  # no reader sample can land after the write's
            ctrl.sends_samples = False  # ...and is the last one

    ctrl.enable_resistance = slow_enable
    ctrl.disable_resistance = disable_then_go_quiet
    try:
        enabling = asyncio.ensure_future(bridge.enable_resistance())
        assert await _wait_for(entered.is_set)
        ctrl._new_sample(left_cable_position=None)
        assert await _wait_for(lambda: bridge.state == "FAULT")
        mark = len(log)
        release.set()
        with pytest.raises(RuntimeError, match="entered FAULT during the enable"):
            await enabling
        await asyncio.sleep(1.2)  # the fail-safe retries at most every 0.3 s
        sent = log[mark:].count(("ctrl", "disable_resistance"))
        assert 2 <= sent <= 7  # the cleanup's disengage, then the fail-safe's retries
        assert bridge.state == "FAULT"
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_a_failed_enable_write_cleanup_disengage_needs_a_sample_after_its_write(monkeypatch):
    """Likewise after an enable write that failed (the board may have taken it): the cleanup's
    disengage is not confirmed by an off sample decoded during its own write."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch)
    original_disable = ctrl.disable_resistance

    def enable_fails_and_frames_break():
        ctrl._write("enable_resistance")
        ctrl._new_sample(device_enabled=True, left_cable_position=None)  # frames stop building
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def disable_then_go_quiet():
        original_disable()  # an off sample arrives while the write is still pending...
        with ctrl._sample_lock:  # no reader sample can land after the write's
            ctrl.sends_samples = False  # ...and is the last one

    ctrl.enable_resistance = enable_fails_and_frames_break
    ctrl.disable_resistance = disable_then_go_quiet
    try:
        mark = len(log)
        with pytest.raises(OSError):
            await bridge.enable_resistance()
        assert log[mark:] == [("ctrl", "enable_resistance"), ("ctrl", "disable_resistance")]
        assert bridge.state == "FAULT"
        assert not bridge._link_lost
        await asyncio.sleep(1.2)  # fail-safe after 0.3 s, then retries at most every 0.3 s
        assert 2 <= log[mark:].count(("ctrl", "disable_resistance")) <= 7
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


async def test_telemetry_loop_errors_are_logged_at_a_bounded_rate(monkeypatch, caplog):
    monkeypatch.setattr(motor_bridge_mod, "TELEMETRY_LOOP_ERROR_LOG_INTERVAL_SEC", 0.5)
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, fault_sec=60.0)
    try:
        with caplog.at_level("ERROR", logger="tonal-daemon"):
            ctrl._new_sample(left_cable_position=None)
            await asyncio.sleep(1.3)  # ~13 failed ticks
        lines = [
            r for r in caplog.records
            if r.getMessage().startswith("Error in hardware telemetry loop")
        ]
        assert 2 <= len(lines) <= 4
        assert all(r.exc_info for r in lines)  # with the traceback
        assert "more not logged in the last" in lines[1].getMessage()
        assert bridge.state == "IDLE_WEIGHT_OFF"  # under the fail-safe's threshold
    finally:
        await _stop_loop(bridge)


async def test_telemetry_loop_failsafe_sends_nothing_on_a_read_only_link(monkeypatch):
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, read_only=True)
    try:
        state = bridge.state
        mark = len(log)
        ctrl._new_sample(device_enabled=True, left_cable_position=None)  # latch on, frames failing
        assert await _wait_for(lambda: _loop_fault_events(events))
        await asyncio.sleep(0.5)
        assert log[mark:] == []
        assert bridge.state == state
        assert len(_loop_fault_events(events)) == 1
        assert not bridge._loop_task.done()
    finally:
        await _stop_loop(bridge)


# --- Link loss vs. the WebSocket-cleanup and BLE-button paths (review on PR #21) ------------------

import json


def test_ws_cleanup_survives_disengage_refused_during_link_loss(monkeypatch, caplog):
    """While the motor link is down, disable_resistance() raises. The WebSocket disconnect and
    error cleanups must log that, not crash the handler, and must not mark the weight as off."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        try:
            for trigger in ("disconnect", "bad_message"):
                caplog.clear()
                with client.websocket_connect("/ws") as ws:
                    ws.send_json({"type": "ping"})
                    for _ in range(20):
                        if ws.receive_json().get("type") == "pong":
                            break
                    # Live-hardware rules, link down, weight engaged
                    bridge.mock_mode = False
                    bridge._link_lost = True
                    bridge.weight_enabled = True
                    if trigger == "bad_message":
                        ws.send_text("not json")  # -> the generic `except Exception` cleanup
                # Leaving the block closes the client; the TestClient re-raises here any
                # exception that escaped the server-side handler.
                assert bridge.weight_enabled is True, trigger  # never claimed off while down
                assert any(
                    "Safety disengage after WebSocket client" in r.getMessage()
                    for r in caplog.records
                ), trigger
        finally:
            bridge._link_lost = False
            bridge.weight_enabled = False
            bridge.mock_mode = True


async def test_ble_buttons_during_link_loss_are_broadcast_and_reconnect_disengages(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log)
    reconnect_allowed = {"ok": False}

    def factory(port: str):
        if not reconnect_allowed["ok"]:
            raise OSError(2, "No such file or directory: device still re-enumerating")
        return second

    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=factory,
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    await bridge.initialize()
    try:
        await bridge.enable_resistance()
        first.break_link()
        assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))
        # The first reconnect attempt closes the dead controller at once, in a worker thread: wait
        # for that (close() logs before it sets closed), so only what the presses do is checked below.
        assert await _wait_for(lambda: first.closed)
        writes_before = len(log)

        for action in ("emergency_stop", "toggle_weight"):
            await daemon_main.handle_ble_event(
                {"type": "handle_event", "action": action, "source": "ble"}
            )
        assert [b["action"] for b in broadcasts] == ["emergency_stop", "toggle_weight"]
        assert bridge.weight_enabled is True  # refused, so not claimed off while the link is down
        assert log[writes_before:] == []  # nothing was written to the dead link

        reconnect_allowed["ok"] = True
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        )
        new_calls = [what for name, what in log if name == "new"]
        assert new_calls[:2] == ["bring_up", "disable_resistance"]
        assert "enable_resistance" not in new_calls  # the refused toggle is not replayed
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_release_port_and_initialize_do_not_inherit_stale_link_lost(monkeypatch):
    # The telemetry loop never reconnects by itself here, so only release_port()/initialize() act.
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    made: list = []

    def factory(port: str):
        ctrl = LinkFakeController("c%d" % len(made), log)
        made.append(ctrl)
        return ctrl

    first = LinkFakeController("first", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=factory,
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))

    def lost_count() -> int:
        return sum(1 for e in events if e.get("reason") == "MOTOR_LINK_LOST")

    await bridge.initialize()
    try:
        # 1. switch_to_stock() -> switch_to_custom() during an outage: release_port, initialize
        first.break_link()
        assert await _wait_for(lambda: lost_count() == 1)
        await bridge.release_port()
        assert bridge._link_lost is False
        assert bridge._link_io_errors == 0
        assert bridge.state == "STOCK_MODE"

        mark = len(events)
        await bridge.initialize()
        assert await _wait_for(
            lambda: sum(1 for e in events[mark:] if e.get("type") == "telemetry") >= 3
        )
        assert not any(e.get("link_lost") for e in events[mark:])
        assert lost_count() == 1
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge._controller is made[0] and made[0].closed is False

        # 2. initialize() while still link-lost (no release_port, e.g. /api/mode/custom):
        #    goes through the reconnect path, so the new link's first command is a disengage.
        made[0].break_link()
        assert await _wait_for(lambda: lost_count() == 2)
        await bridge.initialize()
        assert bridge._link_lost is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert made[0].closed is True
        assert [what for name, what in log if name == "c1"][:2] == ["bring_up", "disable_resistance"]
        mark = len(events)
        assert await _wait_for(
            lambda: sum(1 for e in events[mark:] if e.get("type") == "telemetry") >= 3
        )
        assert not any(e.get("link_lost") for e in events[mark:])
        assert lost_count() == 2
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_initialize_waiting_on_reconnect_fails_if_release_port_runs_first(monkeypatch):
    # The telemetry loop never reconnects by itself here, so only release_port()/initialize() act.
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    first = LinkFakeController("first", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: LinkFakeController("unexpected", log),
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    first.break_link()
    assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))

    # Stock handoff (release_port) and a custom switch (initialize) race during the outage.
    # asyncio.Lock is FIFO: release_port queues on _cmd_lock first, then initialize() sees
    # _link_lost still set and queues behind it inside _try_reconnect().
    await bridge._cmd_lock.acquire()
    release = asyncio.ensure_future(bridge.release_port())
    await asyncio.sleep(0.05)
    init = asyncio.ensure_future(bridge.initialize())
    await asyncio.sleep(0.05)
    assert not release.done() and not init.done()
    bridge._cmd_lock.release()

    await release
    with pytest.raises(RuntimeError, match="port was released"):
        await init
    # Still in Stock mode with the port released: no controller, no telemetry loop, no new link.
    assert bridge.state == "STOCK_MODE"
    assert bridge._controller is None
    assert bridge._loop_task is None
    assert not any(name == "unexpected" for name, _ in log)


@pytest.mark.parametrize("lost_during", ["profile", "enable"])
async def test_link_lost_during_enable_keeps_fault_and_skips_later_writes(monkeypatch, lost_during):
    """The telemetry loop declares link loss without _cmd_lock, so it can happen while
    enable_resistance() waits on the profile write or the enable write (worker threads)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def lose_reader_and_wait():
        # The reader thread exits but the transport still accepts writes; the bridge's
        # telemetry loop notices the dead reader while this write is still "in flight".
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)
        time.sleep(0.3)

    def configure_resistance(profile):
        ctrl._write("configure_resistance")
        if lost_during == "profile":
            lose_reader_and_wait()
        ctrl.configured_profile = profile

    real_enable = ctrl.enable_resistance

    def enable_resistance():
        real_enable()
        if lost_during == "enable":
            lose_reader_and_wait()

    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    # Installed after the bring-up, which writes its own minimum-weight profile: the write under
    # test is the one enable_resistance() sends first.
    ctrl.configured_profile = None  # enable_resistance() has to send the profile first
    ctrl.configure_resistance = configure_resistance
    ctrl.enable_resistance = enable_resistance
    try:
        with pytest.raises(RuntimeError, match="link lost"):
            await bridge.enable_resistance()
        assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        assert bridge.state == "FAULT"  # not overwritten with ACTIVE_WEIGHT_ON
        if lost_during == "profile":
            assert ("ctrl", "enable_resistance") not in log  # nothing sent after the loss
            assert bridge.weight_enabled is False
        else:
            # The enable write went out, so the weight counts as possibly engaged (as for a loss
            # with weight on) until the reconnect's disengage-first clears it.
            assert bridge.weight_enabled is True
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.parametrize(
    "failure",
    [
        "link_lost_then_raises",
        "link_lost_then_runtime_error",
        "write_raises_eio",
        "short_write",
        "write_raises_eio_disengage_fails",
        "refused_before_write",
    ],
)
async def test_enable_that_raises_after_a_possible_send_counts_weight_as_on(monkeypatch, failure):
    """An enable call that raises after its write may have reached the board (link lost under
    it, or an I/O error from the write) enters FAULT with the weight counted as possibly on.
    While the link is still usable a disengage is sent at once; only if it succeeds is the weight
    counted off (FAULT stays). A refusal raised before anything is written (swolectl's
    SafetyError) changes nothing."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    def disable_fails():
        log.append(("ctrl", "disable_resistance"))
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def enable_resistance():
        if failure == "refused_before_write":
            raise RuntimeError("motor-controller firmware is unknown")  # SafetyError's base
        log.append(("ctrl", "enable_resistance"))  # the bytes went out...
        if failure == "short_write":
            raise ControllerError("short write: 7/18")  # part of the frame went out
        if failure.startswith("link_lost_then"):
            # ...the reader exits and the telemetry loop declares the loss while the call is
            # still in flight, then the call fails.
            ctrl._stop.set()
            ctrl._thread.join(timeout=1.0)
            time.sleep(0.3)
        if failure == "link_lost_then_runtime_error":
            raise RuntimeError("not an I/O error")  # only the declared link loss says "maybe sent"
        raise OSError(5, "write failed: [Errno 5] I/O error")

    ctrl.enable_resistance = enable_resistance
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()  # startup sends its own confirmed disengage first
    if failure == "write_raises_eio_disengage_fails":
        ctrl.disable_resistance = disable_fails
    try:
        mark = len(log)
        with pytest.raises((OSError, RuntimeError)):
            await bridge.enable_resistance()
        writes = [what for _name, what in log[mark:]]
        if failure == "refused_before_write":
            assert bridge.weight_enabled is False
            assert bridge.state == "IDLE_WEIGHT_OFF"
            assert "disable_resistance" not in writes
        elif failure in ("write_raises_eio", "short_write"):
            # The reader is still alive, so the fail-safe disengage goes out right after the
            # failed enable, and its success counts the weight off. FAULT stays.
            assert writes[-2:] == ["enable_resistance", "disable_resistance"]
            assert bridge.weight_enabled is False
            assert bridge.state == "FAULT"
        else:
            assert bridge.weight_enabled is True  # possibly engaged until a disengage clears it
            assert bridge.state == "FAULT"  # never ACTIVE_WEIGHT_ON, and enable stays refused
        if failure == "write_raises_eio_disengage_fails":
            assert writes[-2:] == ["enable_resistance", "disable_resistance"]
        if failure.startswith("link_lost_then"):
            assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
            assert "disable_resistance" not in writes  # not on the dead link; the reconnect does it
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_failed_enable_and_failed_failsafe_disengage_leave_the_guard_retrying(monkeypatch):
    """A failed enable write that reached the board (latch on) is followed by a fail-safe disengage
    that fails too, on a link that stays up. weight_enabled True in FAULT only means "possibly
    on", so the uncommanded-engage guard still retries the disengage while the board reports its
    latch on, instead of taking it as commanded. FAULT stays."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    real_enable, real_disable = ctrl.enable_resistance, ctrl.disable_resistance

    def enable_eio_once():
        ctrl.enable_resistance = real_enable
        real_enable()  # reached the board: its latch reads on
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def disable_eio_once():  # the fail-safe disengage right after it fails too; the link stays up
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")

    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        ctrl.enable_resistance = enable_eio_once
        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await bridge.enable_resistance()
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert ctrl.telemetry.device_enabled is True and bridge._link_lost is False
        bridge.update_heartbeat()  # a kiosk keeps the watchdog fed
        # Both the board's latch and the bridge's bookkeeping: the fake publishes the latch off
        # in the executor thread before _disable_resistance_unlocked() resumes.
        assert await _wait_for(
            lambda: ctrl.telemetry.device_enabled is False and bridge.weight_enabled is False,
            timeout=3.0,
        )
        writes = [what for _name, what in log if what != "bring_up"]
        assert writes[-3:] == ["enable_resistance", "disable_resistance", "disable_resistance"]
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        assert bridge.weight_enabled is False
        assert bridge.state == "FAULT"  # only a confirmed re-init clears FAULT
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.parametrize("board", ["confirms_off", "latch_stays_on"])
async def test_switch_to_custom_after_a_failed_enable_disengages_first(monkeypatch, board):
    """FAULT with weight_enabled True after a failed enable and a failed fail-safe disengage, on a
    link that stays up. Switch to Custom Mode re-inits that live link: it must disengage and see
    the board report off before IDLE_WEIGHT_OFF. If the board doesn't, FAULT and the "possibly
    on" flag stay, so the uncommanded-engage guard keeps retrying."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    real_enable, real_disable = ctrl.enable_resistance, ctrl.disable_resistance

    def enable_eio_once():
        ctrl.enable_resistance = real_enable
        real_enable()  # reached the board: its latch reads on
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def disable_eio_once():  # the fail-safe disengage right after it fails too; the link stays up
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")

    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    # Keep the guard out of the switch, so only the re-init can turn the weight off.
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)
    await bridge.initialize()
    try:
        ctrl.enable_resistance = enable_eio_once
        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await bridge.enable_resistance()
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert ctrl.telemetry.device_enabled is True and bridge._link_lost is False
        if board == "latch_stays_on":
            ctrl.disable_takes_effect = False
        ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
        switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
        proc = MagicMock()
        proc.returncode = 0
        proc.communicate = AsyncMock(return_value=(b"", b""))
        mark = len(log)
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=proc)
        ):
            res = await switcher.switch_to_custom()
        writes = [what for _name, what in log[mark:] if what != "bring_up"]
        assert writes[:1] == ["disable_resistance"]  # the re-init disengages first
        if board == "confirms_off":
            assert res["status"] == "success"
            assert bridge.state == "IDLE_WEIGHT_OFF"
            assert bridge.weight_enabled is False
            assert ctrl.telemetry.device_enabled is False
            return
        assert res["status"] == "error" and "resistance off" in res["message"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # still possibly on
        # The guard keeps retrying the disengage while the board reports its latch on.
        monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 0.5)
        bridge.update_heartbeat()
        retries = len(log)
        assert await _wait_for(
            lambda: ("ctrl", "disable_resistance") in log[retries:], timeout=4.0
        ), "the uncommanded-engage guard stopped retrying"
        assert bridge.state == "FAULT"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.parametrize("board", ["latch_still_on", "no_new_sample"])
async def test_reconnect_waits_for_board_to_report_resistance_off(monkeypatch, board):
    """The outage only ends once a telemetry sample received after the reconnect disengage
    shows the board's own enable latch off; otherwise that link is closed and retried."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("old", log)
    bad = LinkFakeController("bad", log, latch_on=(board == "latch_still_on"))
    if board == "latch_still_on":
        bad.disable_takes_effect = False
    else:
        bad.sends_samples = False  # the last sample says off, but nothing new after the disengage
    good = LinkFakeController("good", log)
    replacements = [bad, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    events: list = []
    restored_on: list = []

    def on_event(ev):
        events.append(ev)
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append((bridge._controller.name, ev.get("disengaged")))

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == [("good", True)]  # never restored on the unconfirmed link
        assert bad.closed is True
        assert [what for name, what in log if name == "bad"][:2] == ["bring_up", "disable_resistance"]
        assert [what for name, what in log if name == "good"][:2] == ["bring_up", "disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_reconnect_ignores_an_off_sample_received_while_the_disengage_is_pending(monkeypatch):
    """A sample that arrives while the disengage write is still pending says nothing about that
    write. Only a sample received after the write completes may end the outage."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("old", log)
    pending = LinkFakeController("pending", log, latch_on=True)  # latch on when the link opens

    def disable_resistance():
        pending._write("disable_resistance")
        # An "off" frame arrives while the write is still pending, then nothing more.
        pending._new_sample(device_enabled=False, applied_resistance_lb=0.0)
        pending.sends_samples = False
        time.sleep(0.05)

    pending.disable_resistance = disable_resistance
    good = LinkFakeController("good", log)
    replacements = [pending, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]  # never restored on the unconfirmed link
        assert pending.closed is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_reconnect_needs_the_latch_off_across_the_settle_window(monkeypatch):
    """Frames arrive in batches up to ~100 ms old, so an off sample right after the disengage
    write can predate the board applying it. A sample with the latch on inside the settle window
    means the disengage is not confirmed on that link."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("old", log)
    flaky = LinkFakeController("flaky", log, latch_on=True)

    def disable_resistance():
        flaky._write("disable_resistance")
        flaky._new_sample(device_enabled=False, applied_resistance_lb=0.0)
        # Off samples for ~60 ms after the write, then the latch reads on again and stays on.
        threading.Timer(0.06, lambda: flaky._new_sample(device_enabled=True)).start()

    flaky.disable_resistance = disable_resistance
    good = LinkFakeController("good", log)
    replacements = [flaky, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]  # never restored on the link whose latch came back on
        assert flaky.closed is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task



async def test_reconnect_needs_fresh_samples_to_finish_the_settle_window(monkeypatch):
    """The window is only accepted on a fresh off sample. If the board sends a few off samples and
    then goes quiet, the latch has not been shown off for the whole window: no restore on that
    link (the deadline passes and the next link is tried)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    class GoesQuiet(LinkFakeController):
        """After the disengage: 8 off samples (~160 ms at 50 Hz, well inside the 0.25 s window,
        enough for the 3-sample minimum), then no telemetry at all."""

        after_disengage = None

        def _new_sample(self, **changes) -> None:
            if self.after_disengage is not None:
                if self.after_disengage >= 8:
                    return
                self.after_disengage += 1
            super()._new_sample(**changes)

    log: list = []
    first = LinkFakeController("old", log)
    quiet = GoesQuiet("quiet", log, latch_on=True)

    def disable_resistance():
        quiet._write("disable_resistance")
        quiet.after_disengage = 0
        quiet._new_sample(device_enabled=False, applied_resistance_lb=0.0)

    quiet.disable_resistance = disable_resistance
    good = LinkFakeController("good", log)
    replacements = [quiet, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]  # never restored on the link that went quiet
        assert quiet.closed is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


def _scripted_latch_wait(monkeypatch, script):
    """Run _wait_for_board_resistance_off() against a frame tap on a fake clock.

    `script` maps each of the wait loop's sleeps (0, 1, 2, ...) to a list of steps run during
    that sleep: ("at", t) moves the clock to t, ("off",) / ("on",) delivers one motor telemetry
    frame with that latch at the current clock. ("stored", "off") only stores the frame in
    `telemetry`, and ("tap",) then calls the tap for it, like swolectl's _handle() does in two
    steps. Every frame comes from a read issued after the write returned (see _rx_deliver()).
    A sleep with no entry advances the clock 20 ms. "baseline": "off" stores a frame in
    `telemetry` from a read issued before the write returned (the wait gets the mark taken
    then).
    Returns the coroutine; the clock starts at 0.0.
    """
    clock = [0.0]
    monkeypatch.setattr(
        motor_bridge_mod, "time", SimpleNamespace(monotonic=lambda: clock[0], time=time.time)
    )
    ctrl = SimpleNamespace(telemetry=None)
    if "baseline" in script:
        _rx_deliver(ctrl, SimpleNamespace(device_enabled=(script["baseline"] == "on")))
    mark = _rx_record(ctrl).mark()  # the write returns
    tap = motor_bridge_mod._LatchSampleTap(ctrl)
    tap.start()

    def run(steps):
        for step in steps:
            if step[0] == "at":
                clock[0] = step[1]
            elif step[0] == "stored":
                _rx_deliver(ctrl, SimpleNamespace(device_enabled=(step[1] == "on")))
            elif step[0] == "tap":
                tap.on_frame(SimpleNamespace(message_type=motor_bridge_mod.MSG_MOTOR_TELEMETRY))
            else:
                _rx_deliver(ctrl, SimpleNamespace(device_enabled=(step[0] == "on")))
                tap.on_frame(SimpleNamespace(message_type=motor_bridge_mod.MSG_MOTOR_TELEMETRY))

    real_sleep = asyncio.sleep
    sleeps = [0]

    async def fake_sleep(_delay):
        steps = script.get(sleeps[0])
        sleeps[0] += 1
        if steps is None:
            clock[0] += 0.02
            steps = script.get("every", [])
        run(steps)
        await real_sleep(0)

    run(script.get("before", []))
    monkeypatch.setattr(motor_bridge_mod.asyncio, "sleep", fake_sleep)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0))
    return bridge._wait_for_board_resistance_off(ctrl, mark, tap), clock


async def test_settle_window_is_measured_from_frame_receipt_times(monkeypatch):
    """The settle window is how long the frames themselves span, not how long the event loop took
    to drain them. Three off frames received within 40 ms, drained late after an event-loop stall
    and followed by silence, do not confirm the latch off."""
    wait, _clock = _scripted_latch_wait(
        monkeypatch,
        {
            "before": [("at", 0.02), ("off",)],
            # The loop stalls: two more off frames arrive at 40 and 60 ms, then telemetry stops,
            # and the loop only drains them at 320 ms.
            0: [("at", 0.04), ("off",), ("at", 0.06), ("off",), ("at", 0.32)],
        },
    )
    with pytest.raises(RuntimeError, match="did not report resistance off"):
        await wait


async def test_settle_window_does_not_count_a_polled_frame_again_when_the_tap_takes_over(
    monkeypatch,
):
    """swolectl stores a frame in `telemetry` before it calls the tap, so polling can count a frame
    that the tap then delivers again. Two distinct off frames 0.3 s apart, the first one polled
    and then tapped, are not three samples: with telemetry stopping after them, no confirmation."""
    wait, _clock = _scripted_latch_wait(
        monkeypatch,
        {
            # Off frame 1 is stored, and the first pass polls it before the tap is called.
            "before": [("stored", "off")],
            # Then the tap gets frame 1, and off frame 2 arrives 0.3 s later. Telemetry stops.
            0: [("tap",), ("at", 0.3), ("off",)],
        },
    )
    with pytest.raises(RuntimeError, match="did not report resistance off"):
        await wait


async def test_settle_window_does_not_count_the_baseline_frame_when_its_callback_comes_late(
    monkeypatch,
):
    """The frame read from `telemetry` right after the write is the baseline: it says nothing
    about the write. swolectl stores a frame before it calls the tap, so the baseline's callback
    can arrive after the capture started. It must not count: two fresh off frames 0.26 s apart
    are not three samples, and with telemetry stopping after them there is no confirmation."""
    wait, _clock = _scripted_latch_wait(
        monkeypatch,
        {
            "baseline": "off",  # stored before the capture started, its callback still pending
            0: [("tap",), ("at", 0.1), ("off",), ("at", 0.36), ("off",)],
        },
    )
    with pytest.raises(RuntimeError, match="did not report resistance off"):
        await wait


async def test_settle_window_completes_on_continuous_off_frames(monkeypatch):
    """With an off frame every 20 ms the window completes once the frames span the settle time."""
    wait, clock = _scripted_latch_wait(
        monkeypatch, {"before": [("off",)], "every": [("off",)]}
    )
    await wait
    assert motor_bridge_mod.LINK_DISENGAGE_SETTLE_SEC <= clock[0] < 0.4


class BatchedLinkFake(LinkFakeController):
    """A link whose reader decodes frames in batches, like swolectl's read(512): `telemetry` only
    ever shows the last frame of a batch, while frame callbacks see every frame."""

    def __init__(self, name: str, log: list, latch_on: bool = False):
        # Re-entrant: a frame callback reads `telemetry` while _new_sample() holds the lock.
        self._batch_lock = threading.RLock()
        self._telemetry = None
        self._callbacks: list = []
        self.latch_on_inside_batches = False
        self._ticks = 0
        super().__init__(name, log, latch_on=latch_on)

    @property
    def telemetry(self):
        with self._batch_lock:
            return self._telemetry

    @telemetry.setter
    def telemetry(self, value):
        with self._batch_lock:
            self._telemetry = value

    def add_frame_callback(self, callback):
        self._callbacks.append(callback)

    def _emit(self, **changes) -> None:
        """One frame: store its sample, then call the callbacks (as swolectl's _handle() does).
        Caller holds _batch_lock."""
        self._telemetry = SimpleNamespace(**dict(vars(self._telemetry), **changes))
        frame = SimpleNamespace(message_type=0x1024, payload=b"")
        self.swonal_rx_order.on_frame(frame)  # the daemon's own callback, registered first
        for callback in tuple(self._callbacks):
            callback(frame)

    def _new_sample(self, **changes) -> None:
        if not self.sends_samples:
            return
        with self._batch_lock:
            self._rx_read()
            self._ticks += 1
            if self.latch_on_inside_batches and self._ticks % 3 == 0:
                # One read decodes [latch on, latch off]: polling only ever sees the off frame.
                self._emit(device_enabled=True)
                self._emit(device_enabled=False, applied_resistance_lb=0.0)
            else:
                self._emit(**changes)


async def test_reconnect_sees_every_frame_of_a_batch(monkeypatch):
    """swolectl keeps only the newest frame in `telemetry`, so a latch-on frame followed by an off
    frame in the same read is invisible to polling. The reconnect watches every frame through a
    frame callback: a link that keeps reporting the latch on inside its batches is not confirmed."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("old", log)
    batched = BatchedLinkFake("batched", log, latch_on=True)

    def disable_resistance():
        batched._write("disable_resistance")
        batched.latch_on_inside_batches = True
        batched._new_sample(device_enabled=False, applied_resistance_lb=0.0)

    batched.disable_resistance = disable_resistance
    good = LinkFakeController("good", log)
    replacements = [batched, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]  # the hidden latch-on frames kept that link unconfirmed
        assert batched.closed is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task



async def test_reconnect_polls_when_frame_callbacks_never_fire(monkeypatch):
    """A controller that offers add_frame_callback but never calls it (as some test doubles do)
    still gets its disengage confirmed from the polled telemetry."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)

    class SilentCallbacks(LinkFakeController):
        def add_frame_callback(self, _callback):
            pass

    log: list = []
    first = LinkFakeController("old", log)
    silent = SilentCallbacks("silent", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: silent,
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["silent"]
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task

def test_latch_tap_is_registered_once_per_controller():
    """swolectl can't remove a frame callback, so the tap is added once per controller and reused
    by later confirmations on the same link (e.g. a re-init)."""
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0))
    added: list = []
    ctrl = SimpleNamespace(telemetry=None, add_frame_callback=added.append)
    tap = bridge._latch_tap_for(ctrl)
    assert bridge._latch_tap_for(ctrl) is tap
    assert len(added) == 1
    other = SimpleNamespace(telemetry=None, add_frame_callback=added.append)
    assert bridge._latch_tap_for(other) is not tap
    assert len(added) == 2
    assert bridge._latch_tap_for(SimpleNamespace(telemetry=None)) is None  # no callbacks: poll


async def test_reconnect_fails_if_new_reader_stops_during_bring_up(monkeypatch):
    """poll_arm_sensors() swallows write errors, so a replacement link whose reader thread dies
    during bring-up must be caught before the outage is declared over."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    dying = LinkFakeController("dying", log)
    good = LinkFakeController("good", log)

    def send_raw(*_args, **_kwargs):  # the arm-sensor queries at the end of bring_up()
        dying._write("send_raw")
        dying._stop.set()
        dying._thread.join(timeout=1.0)

    dying.send_raw = send_raw
    replacements = [dying, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    events: list = []
    restored_on: list = []

    def on_event(ev):
        events.append(ev)
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]
        assert dying.closed is True
        assert sum(1 for e in events if e.get("reason") == "MOTOR_LINK_LOST") == 1
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_read_only_reconnect_does_not_claim_a_disengage(monkeypatch, caplog):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log)

    def refused():  # swolectl's SafetyPolicy refuses every motor command, disable included
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    first.disable_resistance = refused
    second.disable_resistance = refused
    second.sends_samples = False
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=first, controller_factory=lambda port: second)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: any(e.get("type") == "motor_link" for e in events))
        restored = [e for e in events if e.get("type") == "motor_link"]
        assert [(e["status"], e["disengaged"]) for e in restored] == [("restored", False)]
        assert not any("resistance off" in r.getMessage() for r in caplog.records)
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.asyncio
async def test_uncommanded_hardware_engage_is_disengaged():
    """The motor board latching resistance on without a daemon command must be turned off."""

    class LatchController:
        def __init__(self):
            self.telemetry = SimpleNamespace(device_enabled=True)
            self.disable_calls = 0

        def disable_resistance(self):
            self.disable_calls += 1
            self.telemetry.device_enabled = False

    ctrl = LatchController()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"
    events = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    assert bridge.weight_enabled is False

    # First sighting only starts the grace window
    assert await bridge._check_uncommanded_engage(True) is False
    assert ctrl.disable_calls == 0
    # Still latched after the grace window -> disengage + safety event
    bridge._uncommanded_latch_since -= bridge.UNCOMMANDED_LATCH_GRACE_SEC + 0.1
    assert await bridge._check_uncommanded_engage(True) is True
    await bridge._settle_loop_stop()
    assert ctrl.disable_calls == 1
    assert any(ev.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for ev in events)

    # Latch cleared -> guard resets
    assert await bridge._check_uncommanded_engage(False) is False
    assert bridge._uncommanded_latch_since is None


@pytest.mark.asyncio
async def test_uncommanded_engage_guard_ignores_commanded_and_mock():
    class Ctrl:
        def __init__(self):
            self.telemetry = SimpleNamespace(device_enabled=False)
            self.disable_calls = 0
            self.configured_profile = object()

        def enable_resistance(self):
            self.telemetry.device_enabled = True

        def disable_resistance(self):
            self.disable_calls += 1
            self.telemetry.device_enabled = False

    ctrl = Ctrl()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"

    # Commanded engage: daemon flag is True, so a hardware latch is expected
    await bridge.enable_resistance()
    bridge._uncommanded_latch_since = time.monotonic() - 5.0
    assert await bridge._check_uncommanded_engage(True) is False

    # Just after a disable the latch may lag a moment; within the settle window after an
    # enable command nothing fires either
    bridge.weight_enabled = False
    bridge._last_enable_cmd_ts = time.monotonic()
    bridge._uncommanded_latch_since = time.monotonic() - 5.0
    assert await bridge._check_uncommanded_engage(True) is False
    assert ctrl.disable_calls == 0

    # Mock mode never acts
    mock_bridge = MotorBridge(make_test_config(mock_mode=True))
    mock_bridge._uncommanded_latch_since = time.monotonic() - 5.0
    assert await mock_bridge._check_uncommanded_engage(True) is False



def test_target_weight_starts_at_configured_minimum():
    # A fixed 45 lb start target meant a handle press right after a daemon start engaged 45 lb
    # nobody chose (seen on a Tonal V1 once the cap was above 45).
    cfg = make_test_config(mock_mode=True)
    cfg["safety"]["minimum_resistance_lb"] = 7.0
    cfg["safety"]["maximum_resistance_lb"] = 60.0
    assert MotorBridge(cfg).target_weight_lb == 7.0

def test_health_reports_configured_resistance_range(monkeypatch):
    # The kiosk reads the range from /health so its dial and steppers match what set_weight
    # accepts, instead of a hardcoded 5-200 lb range.
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True
    cfg = make_test_config(mock_mode=True)
    cfg["safety"]["minimum_resistance_lb"] = 7.0
    cfg["safety"]["maximum_resistance_lb"] = 60.0
    monkeypatch.setattr(daemon_main, "load_config", lambda path=None: cfg)

    with TestClient(daemon_main.app) as client:
        body = client.get("/health").json()
    assert body["minimum_resistance_lb"] == 7.0
    assert body["maximum_resistance_lb"] == 60.0


def test_load_config_reads_yaml_and_logs_source(tmp_path, caplog):
    cfg_file = tmp_path / "config.yaml"
    cfg_file.write_text('daemon:\n  host: "127.0.0.1"\nsafety:\n  allow_motor_commands: false\n')
    with caplog.at_level("INFO", logger="tonal-daemon"):
        cfg = daemon_main.load_config(str(cfg_file))
    assert cfg["daemon"]["host"] == "127.0.0.1"
    assert cfg["safety"]["allow_motor_commands"] is False
    assert f"Loaded daemon config from {cfg_file}" in caplog.text


def test_load_config_without_pyyaml_reports_ignored_file(tmp_path, monkeypatch, caplog):
    cfg_file = tmp_path / "config.yaml"
    cfg_file.write_text('safety:\n  allow_motor_commands: false\n')
    monkeypatch.setattr(daemon_main, "yaml", None)
    with caplog.at_level("INFO", logger="tonal-daemon"):
        cfg = daemon_main.load_config(str(cfg_file))
    # Falls back to built-in defaults, but says so loudly instead of silently.
    assert cfg["safety"]["allow_motor_commands"] is True
    assert "PyYAML is not installed" in caplog.text
    assert "IGNORED" in caplog.text


def test_lan_exposure_warning(monkeypatch):
    monkeypatch.delenv("DAEMON_API_TOKEN", raising=False)
    lan_no_token = {"daemon": {"host": "0.0.0.0"}}
    assert "no api_token" in daemon_main._lan_exposure_warning(lan_no_token, mock_mode=False)
    assert daemon_main._lan_exposure_warning({}, mock_mode=False) is not None  # default host is 0.0.0.0
    assert daemon_main._lan_exposure_warning(lan_no_token, mock_mode=True) is None
    assert daemon_main._lan_exposure_warning({"daemon": {"host": "127.0.0.1"}}, mock_mode=False) is None
    assert daemon_main._lan_exposure_warning(
        {"daemon": {"host": "0.0.0.0", "api_token": "s3cret"}}, mock_mode=False
    ) is None
    monkeypatch.setenv("DAEMON_API_TOKEN", "s3cret")
    assert daemon_main._lan_exposure_warning(lan_no_token, mock_mode=False) is None


# --- Opt-in expected attachment: a button press can't engage while the app owes one ---


async def _press_button(monkeypatch, bridge: MotorBridge) -> list:
    """Run one Smart Handle / Bar toggle press through handle_ble_event; return the broadcasts."""
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    await daemon_main.handle_ble_event(
        {"type": "handle_event", "action": "toggle_weight", "source": "ble"}
    )
    return broadcasts


@pytest.mark.asyncio
async def test_button_engage_refused_while_expected_attachment_differs(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.active_accessory == "HANDLES"
    state = await bridge.set_expected_accessory("bar")  # a HANDLES -> BAR step, not yet sent
    assert state == {
        "expected_accessory": "BAR",
        "active_accessory": "HANDLES",
        "button_engage_held": True,
        "step_load_hold": False,
        "off_tonal_step": False,
        "weight_enabled": False,
        "persisted": None,  # --mock with no file configured
        "superseded": False,
    }

    with pytest.raises(ButtonEngageRefused) as refused:
        await bridge.toggle_resistance(from_button=True)
    assert refused.value.code == "ACCESSORY_PENDING"
    assert bridge.weight_enabled is False

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert broadcasts[0]["type"] == "safety_event"
    assert broadcasts[0]["reason"] == "ACCESSORY_PENDING"
    assert broadcasts[0]["source"] == "button"
    assert broadcasts[0]["expected_accessory"] == "BAR"
    assert broadcasts[0]["active_accessory"] == "HANDLES"
    # The press itself is still broadcast, as before.
    assert broadcasts[1] == {"type": "handle_event", "action": "toggle_weight", "source": "ble"}


@pytest.mark.asyncio
async def test_button_engage_allowed_once_attachment_matches_and_bar_tilt_armed(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_expected_accessory("BAR")
    await bridge.set_accessory("BAR")  # the kiosk's set_accessory lands
    assert bridge.accessory_expectation_state()["button_engage_held"] is False

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]
    # Engaged on the BAR, so the bar-tilt cutout is armed for this lift.
    assert await bridge._check_bar_tilt_safety(0.0, 0.0) is False
    bridge._bar_tilt_start_time = time.monotonic() - 1.0
    assert await bridge._check_bar_tilt_safety(0.0, 80.0) is True
    await bridge._settle_loop_stop()
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_button_disengage_never_refused_by_expected_attachment(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    await bridge.set_expected_accessory("HANDLES")  # next step declared mid-lift
    assert bridge.accessory_expectation_state()["weight_enabled"] is True

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert [b["type"] for b in broadcasts] == ["handle_event"]


@pytest.mark.asyncio
async def test_button_and_app_engage_unchanged_without_opt_in(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.expected_accessory is None
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]
    await bridge.disable_resistance()

    # A cleared declaration is the same as none.
    await bridge.set_expected_accessory("BAR")
    await bridge.set_expected_accessory(None)
    assert await bridge.toggle_resistance(from_button=True) is True
    await bridge.disable_resistance()

    # The guard is for button presses only: an app's own toggle / enable is unchanged.
    await bridge.set_expected_accessory("BAR")
    assert await bridge.toggle_resistance() is True
    await bridge.disable_resistance()
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True


@pytest.mark.asyncio
async def test_declaration_holds_a_button_press_already_waiting_for_the_lock(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    disengages = _count_disengages(monkeypatch, bridge)
    await bridge._cmd_lock.acquire()  # e.g. a reconnect or an earlier command in flight
    try:
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)  # the press passed its first check and waits for the lock
        assert not press.done()
        ack = asyncio.ensure_future(bridge.set_expected_accessory("BAR"))
        await asyncio.sleep(0)
        assert bridge.expected_accessory == "BAR"  # applied before the lock is free
        assert not ack.done()  # its reply waits for what was in flight
    finally:
        bridge._cmd_lock.release()
    with pytest.raises(ButtonEngageRefused):
        await press
    assert disengages == ["IDLE_WEIGHT_OFF"]  # refused under the lock: disengaged there
    assert (await ack)["weight_enabled"] is False
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_set_expected_accessory_rejects_unknown():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    with pytest.raises(ValueError):
        await bridge.set_expected_accessory("SKATEBOARD")
    assert bridge.expected_accessory is None


def test_websocket_expect_accessory_ack_error_and_health(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    def next_of(ws, msg_type: str) -> dict:
        for _ in range(30):
            msg = ws.receive_json()
            if msg.get("type") == msg_type:
                return msg
        raise AssertionError("no %s message" % msg_type)

    with TestClient(daemon_main.app) as client:
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "expect_accessory", "accessory": "BAR"})
            ack = next_of(ws, "accessory_expectation")
            assert ack["expected_accessory"] == "BAR"
            assert ack["active_accessory"] == "HANDLES"
            assert ack["button_engage_held"] is True
            assert ack["weight_enabled"] is False
            assert "code" not in ack  # a normal acknowledgement
            assert client.get("/health").json()["expected_accessory"] == "BAR"

            ws.send_json({"type": "expect_accessory", "accessory": "NOPE"})
            err = next_of(ws, "error")
            assert err["command"] == "expect_accessory"
            assert "Unsupported accessory" in err["message"]
            assert daemon_main.motor.expected_accessory == "BAR"

            ws.send_json({"type": "expect_accessory", "accessory": None})
            ack = next_of(ws, "accessory_expectation")
            assert ack["expected_accessory"] is None
            assert ack["button_engage_held"] is False
        assert client.get("/health").json()["expected_accessory"] is None


@pytest.mark.asyncio
async def test_button_engage_refused_while_an_off_tonal_step_is_shown(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.off_tonal_step_held is False  # opt-in: off until an app sets it
    bridge.set_off_tonal_step(True)

    with pytest.raises(OffTonalStepRefused) as refused:
        await bridge.toggle_resistance(from_button=True)
    assert isinstance(refused.value, ButtonEngageHeld)  # handled wherever a held press is
    assert not isinstance(refused.value, ButtonEngageRefused)  # not an owed attachment
    assert refused.value.code == "OFF_TONAL_STEP"
    assert bridge.weight_enabled is False

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert len(broadcasts) == 2
    event = broadcasts[0]
    assert set(event) == {"type", "reason", "source", "message", "timestamp"}
    assert event["type"] == "safety_event"
    assert event["reason"] == "OFF_TONAL_STEP"
    assert event["source"] == "button"
    assert event["message"] == str(refused.value)
    assert "off the Tonal" in event["message"]
    # The press itself is still broadcast, as before.
    assert broadcasts[1] == {"type": "handle_event", "action": "toggle_weight", "source": "ble"}

    # Cleared (the app moved on to a Tonal step): the next press engages as before.
    bridge.set_off_tonal_step(False)
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]


@pytest.mark.asyncio
async def test_off_tonal_step_never_holds_weight_off_or_an_app_engage(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.enable_resistance()
    bridge.set_off_tonal_step(True)  # moved to an off-Tonal step with the weight still on

    # A press that turns the weight off is never held.
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert [b["type"] for b in broadcasts] == ["handle_event"]

    # emergency_stop is never held either.
    await bridge.enable_resistance()
    await daemon_main.handle_ble_event({"type": "handle_event", "action": "emergency_stop", "source": "ble"})
    assert bridge.weight_enabled is False

    # The hold is for button presses only: an app refuses its own Weight On on such a step.
    assert await bridge.toggle_resistance() is True
    await bridge.disable_resistance()


@pytest.mark.asyncio
async def test_off_tonal_step_rejects_anything_but_a_bool():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    for held in (True, False):
        bridge.set_off_tonal_step(held)
        for bad in (None, 1, 0, "true", "false", [], {}):
            with pytest.raises(ValueError):
                bridge.set_off_tonal_step(bad)
            assert bridge.off_tonal_step_held is held  # unchanged


@pytest.mark.asyncio
async def test_off_tonal_and_step_load_holds_are_separate(monkeypatch):
    """Both holds can be on at once, each with its own reason, and clearing one leaves the other:
    a press engages only once neither holds it."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.set_button_engage_hold(True)
    bridge.set_off_tonal_step(True)
    state = bridge.accessory_expectation_state()
    assert state["button_engage_held"] is True
    assert state["step_load_hold"] is True
    assert state["off_tonal_step"] is True
    broadcasts = await _press_button(monkeypatch, bridge)
    assert broadcasts[0]["reason"] == "OFF_TONAL_STEP"  # reported first
    assert bridge.weight_enabled is False

    # The step load went out: the off-Tonal hold still holds the press.
    bridge.set_button_engage_hold(False)
    assert bridge.off_tonal_step_held is True
    broadcasts = await _press_button(monkeypatch, bridge)
    assert broadcasts[0]["reason"] == "OFF_TONAL_STEP"
    assert bridge.weight_enabled is False

    # The other way round: the off-Tonal step is left while a step load is still held.
    bridge.set_button_engage_hold(True)
    bridge.set_off_tonal_step(False)
    assert bridge.step_load_hold is True
    state = bridge.accessory_expectation_state()
    assert state["button_engage_held"] is True
    assert state["off_tonal_step"] is False
    broadcasts = await _press_button(monkeypatch, bridge)
    assert broadcasts[0]["reason"] == "STEP_LOAD_PENDING"
    assert bridge.weight_enabled is False

    bridge.set_button_engage_hold(False)
    assert bridge.accessory_expectation_state()["button_engage_held"] is False
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]


@pytest.mark.asyncio
async def test_off_tonal_step_is_reported_before_an_owed_attachment(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_expected_accessory("BAR")
    bridge.set_off_tonal_step(True)
    assert bridge.accessory_expectation_state()["off_tonal_step"] is True
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert broadcasts[0]["reason"] == "OFF_TONAL_STEP"
    assert "expected_accessory" not in broadcasts[0]  # no attachment would make it right

    # Without the off-Tonal hold the owed attachment still holds it, as before.
    bridge.set_off_tonal_step(False)
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert broadcasts[0]["reason"] == "ACCESSORY_PENDING"


@pytest.mark.asyncio
async def test_off_tonal_step_holds_a_button_press_already_waiting_for_the_lock(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    disengages = _count_disengages(monkeypatch, bridge)
    await bridge._cmd_lock.acquire()  # e.g. an earlier command in flight
    try:
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)  # the press passed its first check and waits for the lock
        assert not press.done()
        bridge.set_off_tonal_step(True)  # applied at once, without the lock
    finally:
        bridge._cmd_lock.release()
    with pytest.raises(OffTonalStepRefused):
        await press
    assert disengages == ["IDLE_WEIGHT_OFF"]  # refused under the lock: disengaged there
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_off_tonal_step_is_not_kept_across_a_daemon_restart(monkeypatch, tmp_path):
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(tmp_path / "expected.json")
    bridge = MotorBridge(config)
    bridge.set_off_tonal_step(True)
    assert list(tmp_path.iterdir()) == []  # nothing written to disk

    restarted = MotorBridge(config)  # the daemon restarts: the kiosk sends it again on reconnect
    assert restarted.off_tonal_step_held is False
    broadcasts = await _press_button(monkeypatch, restarted)
    assert restarted.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]


def test_websocket_off_tonal_step_sets_and_clears_the_hold(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    def next_of(ws, msg_type: str) -> dict:
        for _ in range(30):
            msg = ws.receive_json()
            if msg.get("type") == msg_type:
                return msg
        raise AssertionError("no %s message" % msg_type)

    with TestClient(daemon_main.app) as client:
        health = client.get("/health").json()
        assert health["off_tonal_step"] is False
        assert health["step_load_hold"] is False
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "off_tonal_step", "held": True})
            # No reply to a valid one: an invalid one that follows answers, so the first was applied.
            ws.send_json({"type": "off_tonal_step", "held": "yes"})
            err = next_of(ws, "error")
            assert err["command"] == "off_tonal_step"
            assert "held must be true or false" in err["message"]
            assert daemon_main.motor.off_tonal_step_held is True
            health = client.get("/health").json()
            assert health["off_tonal_step"] is True
            assert health["step_load_hold"] is False  # its own hold, not the step-load one

            ws.send_json({"type": "off_tonal_step"})  # missing: refused, unchanged
            assert next_of(ws, "error")["command"] == "off_tonal_step"
            assert daemon_main.motor.off_tonal_step_held is True
        # It survives the client's disconnect (the kiosk sends it again on reconnect).
        assert client.get("/health").json()["off_tonal_step"] is True
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "off_tonal_step", "held": False})
            ws.send_json({"type": "off_tonal_step", "held": 1})
            next_of(ws, "error")
            assert client.get("/health").json()["off_tonal_step"] is False


def _link_bridge_with_reconnect(
    monkeypatch, tmp_path, log: list, controller_cls: type = LinkFakeController
):
    """A live-hardware bridge on LinkFakeController (or `controller_cls`) whose reconnect waits
    for gate["ok"]."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    first = controller_cls("old", log)
    second = LinkFakeController("new", log)
    gate = {"ok": False}

    def factory(port: str):
        if not gate["ok"]:
            raise OSError(2, "No such file or directory: device still re-enumerating")
        return second

    config = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    config["daemon"]["expected_accessory_path"] = str(tmp_path / "expected-accessory.json")
    config["daemon"]["arm_cache_path"] = str(tmp_path / "arms.json")
    bridge = MotorBridge(config, controller=first, controller_factory=factory)
    return bridge, first, gate


def _bar_button_press(bridge: MotorBridge, button_byte: int = 0x01) -> list:
    """A Smart Bar / handle button press as the motor board relays it (0x2003 frame).
    ``button_byte`` is payload byte 8: 0x01 = button 1, 0x11 = button 2 (which the board also
    latches on by itself)."""
    relayed: list = []
    bridge._ble_button_callbacks = [relayed.append]
    bridge._last_mcb_button_ts = 0.0
    payload = bytearray.fromhex("aabbcc002c01030001010000ffffffff65010000")
    payload[8] = button_byte
    bridge._on_swolectl_frame(
        SimpleNamespace(message_type=0x2003, payload=bytes(payload), source=2)
    )
    assert [ev["action"] for ev in relayed] == ["toggle_weight"]
    return relayed


def _capture_broadcasts(monkeypatch, bridge: MotorBridge) -> list:
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    return broadcasts


HANDLE_TOGGLE = {"type": "handle_event", "action": "toggle_weight", "source": "ble"}


@pytest.mark.asyncio
async def test_long_outage_bar_step_press_before_resend_cannot_engage_old_attachment(
    monkeypatch, tmp_path
):
    """Issue #79: a long outage, an offline change to a BAR step, reconnect, then a press before
    the kiosk resends the attachment. The press must not engage on HANDLES. Once BAR is
    confirmed it engages with the bar-tilt cutout armed, and weight-off always works."""
    log: list = []
    bridge, first, gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    try:
        assert bridge.active_accessory == "HANDLES"
        await bridge.enable_resistance()  # lifting on HANDLES when the board link drops
        first.break_link()
        assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))

        # During the outage the kiosk moves to a BAR step and declares it. Its set_accessory
        # can't land yet: the kiosk resends it on a weight-off frame after the reconnect.
        ack = await asyncio.wait_for(bridge.set_expected_accessory("BAR"), timeout=3.0)
        assert ack["expected_accessory"] == "BAR"
        assert ack["active_accessory"] == "HANDLES"
        assert ack["button_engage_held"] is True

        gate["ok"] = True
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        )
        assert bridge.weight_enabled is False  # the reconnect disengaged first
        writes_after_reconnect = len(log)

        # Handle press (BLE) before the resend: refused, no engage written (only its disengage).
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        # Bar button relayed by the motor board: refused too.
        for relayed in _bar_button_press(bridge):
            await daemon_main.handle_ble_event(relayed)
        assert bridge.weight_enabled is False
        assert "enable_resistance" not in [what for _, what in log[writes_after_reconnect:]]
        refusals = [b for b in broadcasts if b.get("reason") == "ACCESSORY_PENDING"]
        assert len(refusals) == 2
        assert all(r["expected_accessory"] == "BAR" for r in refusals)
        assert all(r["active_accessory"] == "HANDLES" for r in refusals)

        # The kiosk's resend lands: now the Bar button engages, on BAR.
        await bridge.set_accessory("BAR")
        for relayed in _bar_button_press(bridge):
            await daemon_main.handle_ble_event(relayed)
        assert bridge.weight_enabled is True
        assert ("new", "enable_resistance") in log[writes_after_reconnect:]
        assert bridge.active_accessory == "BAR"
        bridge._bar_tilt_start_time = time.monotonic() - 1.0
        assert await bridge._check_bar_tilt_safety(0.0, 80.0) is True  # cutout armed
        await bridge._settle_loop_stop()
        assert bridge.weight_enabled is False

        # Weight-off by handle is never held.
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert bridge.weight_enabled is True
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert bridge.weight_enabled is False
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.asyncio
async def test_weight_reported_on_when_declared_can_always_be_turned_off(monkeypatch, tmp_path):
    """The weight is already on (on the old attachment) when the declaration lands: the reply
    says so, the handle and emergency stop still turn it off, and only the next engage is held."""
    log: list = []
    bridge, first, gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    try:
        await bridge.enable_resistance()  # e.g. a press won the race, on HANDLES
        ack = await bridge.set_expected_accessory("BAR")
        assert ack["weight_enabled"] is True
        assert ack["button_engage_held"] is True

        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert bridge.weight_enabled is False  # weight-off by handle: allowed

        await bridge.enable_resistance()  # an app's own engage is not held
        await daemon_main.handle_ble_event(
            {"type": "handle_event", "action": "emergency_stop", "source": "ble"}
        )
        assert bridge.weight_enabled is False  # emergency stop: allowed

        for relayed in _bar_button_press(bridge):
            await daemon_main.handle_ble_event(relayed)
        assert bridge.weight_enabled is False  # the next button engage is held
        assert broadcasts[-2]["reason"] == "ACCESSORY_PENDING"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.asyncio
async def test_expected_attachment_survives_daemon_restart(tmp_path):
    """After a restart active_accessory is a HANDLES guess. A kept BAR declaration holds button
    engages until the kiosk's set_accessory confirms BAR. Clearing removes the kept file."""
    path = tmp_path / "expected-accessory.json"
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(path)

    before = MotorBridge(config)
    await before.set_expected_accessory("BAR")
    assert path.exists()

    after = MotorBridge(config)  # the daemon restarted
    assert after.active_accessory == "HANDLES"
    assert after.expected_accessory == "BAR"
    with pytest.raises(ButtonEngageRefused):
        await after.toggle_resistance(from_button=True)
    await after.set_accessory("BAR")
    assert await after.toggle_resistance(from_button=True) is True
    await after.disable_resistance()

    await after.set_expected_accessory(None)
    assert not path.exists()
    assert MotorBridge(config).expected_accessory is None


@pytest.mark.asyncio
async def test_unreadable_kept_declaration_holds_button_engages(tmp_path):
    path = tmp_path / "expected-accessory.json"
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(path)
    for content in ("{not json", '{"expected_accessory": "SKATEBOARD"}'):
        path.write_text(content, encoding="utf-8")
        bridge = MotorBridge(config)
        assert bridge.expected_accessory == motor_bridge_mod.UNKNOWN_ACCESSORY
        with pytest.raises(ButtonEngageRefused):
            await bridge.toggle_resistance(from_button=True)
        await bridge.set_expected_accessory(None)  # the app declares again (here: clears)
        assert await bridge.toggle_resistance(from_button=True) is True
        await bridge.disable_resistance()


def test_mock_mode_keeps_no_declaration_on_disk_unless_configured():
    assert MotorBridge(make_test_config(mock_mode=True))._expected_accessory_path is None
    live = MotorBridge(make_test_config(mock_mode=False))
    assert live._expected_accessory_path is not None
    assert live._expected_accessory_path.name == "swonal-expected-accessory.json"


def test_kept_declaration_load_survives_unreachable_directory(tmp_path, monkeypatch):
    """A path whose directory the daemon can't enter (PermissionError) must not abort startup;
    it loads as UNKNOWN (held). A missing file is no declaration."""
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(tmp_path / "missing" / "expected.json")
    assert MotorBridge(config).expected_accessory is None

    config["daemon"]["expected_accessory_path"] = str(tmp_path / "locked" / "expected.json")

    def denied(self, *args, **kwargs):
        raise PermissionError(13, "Permission denied", str(self))

    monkeypatch.setattr(motor_bridge_mod.Path, "exists", denied)
    monkeypatch.setattr(motor_bridge_mod.Path, "read_text", denied)
    assert MotorBridge(config).expected_accessory == motor_bridge_mod.UNKNOWN_ACCESSORY


@pytest.mark.asyncio
async def test_failed_save_still_holds_and_is_reported(tmp_path, monkeypatch):
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(tmp_path / "expected.json")
    bridge = MotorBridge(config)
    assert (await bridge.set_expected_accessory("BAR"))["persisted"] is True

    def read_only(self, *args, **kwargs):
        raise OSError(30, "Read-only file system", str(self))

    monkeypatch.setattr(motor_bridge_mod.Path, "write_text", read_only)
    monkeypatch.setattr(motor_bridge_mod.Path, "unlink", read_only)
    state = await bridge.set_expected_accessory("ROPE")
    assert state["persisted"] is False
    assert bridge.expected_accessory == "ROPE"  # still holds in memory
    with pytest.raises(ButtonEngageRefused):
        await bridge.toggle_resistance(from_button=True)
    assert (await bridge.set_expected_accessory(None))["persisted"] is False

    assert (await MotorBridge(make_test_config(mock_mode=True)).set_expected_accessory("BAR"))[
        "persisted"
    ] is None  # no file configured


def _owned_bridge(tmp_path):
    config = make_test_config(mock_mode=True)
    path = tmp_path / "expected-accessory.json"
    config["daemon"]["expected_accessory_path"] = str(path)
    return MotorBridge(config), path, config


def _kept(path):
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else None


@pytest.mark.asyncio
async def test_owned_clear_never_removes_a_newer_kiosk_declaration(tmp_path):
    """A web client's clear names the owner of the declaration it clears. The kiosk declares on its
    own link with no owner: a later owned clear is refused, the slot, its file and the hold stay."""
    bridge, path, _ = _owned_bridge(tmp_path)
    await bridge.set_expected_accessory("BAR", "tab-a")
    await bridge.set_expected_accessory("ROPE")  # the kiosk, after the web client
    state = await bridge.set_expected_accessory(None, "tab-a")
    assert state["code"] == "NOT_OWNER"
    assert state["owner"] == "tab-a"
    assert state["expected_accessory"] == "ROPE"
    assert state["superseded"] is False
    # The held declaration's own save result: the app keeps its clear owed only if that one wasn't saved.
    assert state["persisted"] is True
    # Memory and file agree: nothing was written.
    assert bridge.expected_accessory == "ROPE"
    assert bridge._expected_owner is None
    assert _kept(path) == {"expected_accessory": "ROPE"}
    with pytest.raises(ButtonEngageRefused):
        await bridge.toggle_resistance(from_button=True)


@pytest.mark.asyncio
async def test_not_owner_reply_reports_whether_the_held_declaration_was_saved(tmp_path, monkeypatch):
    """A refusal's persisted is the held declaration's save result: False when that save failed, so the
    file may still name the declaration the refused clear removes (the app keeps that clear owed)."""
    bridge, path, _ = _owned_bridge(tmp_path)
    await bridge.set_expected_accessory("BAR", "tab-a")
    monkeypatch.setattr(bridge, "_save_expected_accessory", lambda: False)
    assert (await bridge.set_expected_accessory("ROPE", "tab-b"))["persisted"] is False
    state = await bridge.set_expected_accessory(None, "tab-a")
    assert state["code"] == "NOT_OWNER"
    assert state["persisted"] is False
    assert _kept(path) == {"expected_accessory": "BAR", "owner": "tab-a"}


@pytest.mark.asyncio
async def test_owned_clear_clears_its_own_declaration_only(tmp_path):
    bridge, path, _ = _owned_bridge(tmp_path)
    await bridge.set_expected_accessory("BAR", "tab-a")
    await bridge.set_expected_accessory("ROPE", "tab-b")  # another web client, after it
    assert (await bridge.set_expected_accessory(None, "tab-a"))["code"] == "NOT_OWNER"
    assert _kept(path) == {"expected_accessory": "ROPE", "owner": "tab-b"}
    state = await bridge.set_expected_accessory(None, "tab-b")
    assert "code" not in state
    assert state["expected_accessory"] is None
    assert bridge._expected_owner is None
    assert not path.exists()
    # None held: an owned clear is accepted (a resend after an unsaved clear removes a stale file).
    path.write_text(json.dumps({"expected_accessory": "BAR", "owner": "tab-b"}), encoding="utf-8")
    state = await bridge.set_expected_accessory(None, "tab-c")
    assert "code" not in state and state["persisted"] is True
    assert not path.exists()


@pytest.mark.asyncio
async def test_clear_naming_no_owner_clears_any_declaration_as_before(tmp_path):
    bridge, path, _ = _owned_bridge(tmp_path)
    await bridge.set_expected_accessory("BAR", "tab-a")
    state = await bridge.set_expected_accessory(None)  # the kiosk
    assert "code" not in state
    assert bridge.expected_accessory is None
    assert not path.exists()


@pytest.mark.asyncio
async def test_declaration_owner_is_kept_across_a_restart(tmp_path):
    bridge, path, config = _owned_bridge(tmp_path)
    await bridge.set_expected_accessory("BAR", "tab-a")
    after = MotorBridge(config)  # the daemon restarted
    assert after.expected_accessory == "BAR"
    assert after._expected_owner == "tab-a"
    assert (await after.set_expected_accessory(None, "tab-b"))["code"] == "NOT_OWNER"
    assert "code" not in await after.set_expected_accessory(None, "tab-a")
    # A file kept before owners were (or naming an invalid one) names none: only a clear naming no
    # owner, or a new declaration, removes it.
    for kept, held in (
        ({"expected_accessory": "BAR"}, "BAR"),
        ({"expected_accessory": "BAR", "owner": 7}, "BAR"),
        ({"expected_accessory": "SKATEBOARD", "owner": "tab-a"}, motor_bridge_mod.UNKNOWN_ACCESSORY),
    ):
        path.write_text(json.dumps(kept), encoding="utf-8")
        old = MotorBridge(config)
        assert old.expected_accessory == held and old._expected_owner is None
        assert (await old.set_expected_accessory(None, "tab-a"))["code"] == "NOT_OWNER"
        assert "code" not in await old.set_expected_accessory(None)


@pytest.mark.asyncio
async def test_set_expected_accessory_rejects_an_invalid_owner(tmp_path):
    bridge, _, _ = _owned_bridge(tmp_path)
    await bridge.set_expected_accessory("BAR", "tab-a")
    for owner in ("", "x" * (motor_bridge_mod.MAX_DECLARATION_OWNER_LEN + 1), 7):
        with pytest.raises(ValueError):
            await bridge.set_expected_accessory(None, owner)
        with pytest.raises(ValueError):
            await bridge.set_expected_accessory("ROPE", owner)
    assert bridge.expected_accessory == "BAR" and bridge._expected_owner == "tab-a"
    await bridge.set_expected_accessory("ROPE", "x" * motor_bridge_mod.MAX_DECLARATION_OWNER_LEN)
    assert bridge.expected_accessory == "ROPE"


@pytest.mark.asyncio
async def test_refused_clear_and_a_declaration_behind_a_command_keep_memory_and_file_agreeing(
    tmp_path,
):
    """The owner check and the slot write take no await between them: a refused clear writes
    nothing, and a declaration landing while it waits for the command lock is kept in both."""
    bridge, path, _ = _owned_bridge(tmp_path)
    await bridge.set_expected_accessory("ROPE")  # the kiosk's
    await bridge._cmd_lock.acquire()  # a command in flight
    try:
        refused = asyncio.ensure_future(bridge.set_expected_accessory(None, "tab-a"))
        await asyncio.sleep(0)
        declared = asyncio.ensure_future(bridge.set_expected_accessory("BAR", "tab-a"))
        await asyncio.sleep(0)
        assert bridge.expected_accessory == "BAR"
        assert _kept(path) == {"expected_accessory": "BAR", "owner": "tab-a"}
    finally:
        bridge._cmd_lock.release()
    refused_state = await asyncio.wait_for(refused, timeout=3.0)
    assert refused_state["code"] == "NOT_OWNER"
    await asyncio.wait_for(declared, timeout=3.0)
    assert bridge.expected_accessory == "BAR" and bridge._expected_owner == "tab-a"
    assert _kept(path) == {"expected_accessory": "BAR", "owner": "tab-a"}


def test_websocket_owned_clear_of_another_apps_declaration_is_answered_not_owner(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    def next_of(ws, msg_type: str) -> dict:
        for _ in range(30):
            msg = ws.receive_json()
            if msg.get("type") == msg_type:
                return msg
        raise AssertionError("no %s message" % msg_type)

    with TestClient(daemon_main.app) as client:
        # A failed save must not hide the refusal under NOT_PERSISTED.
        monkeypatch.setattr(daemon_main.motor, "_save_expected_accessory", lambda: False)
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "expect_accessory", "accessory": "BAR", "owner": "tab-a"})
            assert next_of(ws, "accessory_expectation")["expected_accessory"] == "BAR"
            ws.send_json({"type": "expect_accessory", "accessory": "ROPE"})  # no owner: the kiosk
            next_of(ws, "accessory_expectation")
            ws.send_json(
                {"type": "expect_accessory", "accessory": None, "owner": "tab-a", "request": "a.1"}
            )
            msg = next_of(ws, "accessory_expectation")
            assert msg["code"] == "NOT_OWNER"
            assert msg["owner"] == "tab-a"
            assert msg["request"] == "a.1"  # names the clear it answers
            assert msg["expected_accessory"] == "ROPE"
            for bad in (7, "", "x" * 65):  # not a request id: not echoed
                ws.send_json(
                    {"type": "expect_accessory", "accessory": None, "owner": "tab-a", "request": bad}
                )
                msg = next_of(ws, "accessory_expectation")
                assert msg["code"] == "NOT_OWNER" and msg["request"] is None
            assert client.get("/health").json()["expected_accessory"] == "ROPE"
            ws.send_json({"type": "expect_accessory", "accessory": None, "owner": 7})
            err = next_of(ws, "error")
            assert err["command"] == "expect_accessory" and "Invalid owner" in err["message"]
            # Every reply names the request it answers, an accepted one's too: the app settles a
            # clear only on that clear's own reply. One naming none is answered None.
            ws.send_json({"type": "expect_accessory", "accessory": "BAR", "owner": "tab-a"})
            msg = next_of(ws, "accessory_expectation")
            assert msg["expected_accessory"] == "BAR" and msg["request"] is None
            ws.send_json(
                {"type": "expect_accessory", "accessory": None, "owner": "tab-a", "request": "a.3"}
            )
            msg = next_of(ws, "accessory_expectation")  # an accepted clear, failed to save
            assert msg["expected_accessory"] is None and msg["request"] == "a.3"
            assert msg["code"] == "NOT_PERSISTED" and msg["persisted"] is False
            monkeypatch.setattr(daemon_main.motor, "_save_expected_accessory", lambda: True)
            ws.send_json({"type": "expect_accessory", "accessory": "BAR", "owner": "tab-a"})
            next_of(ws, "accessory_expectation")
            ws.send_json(
                {"type": "expect_accessory", "accessory": None, "owner": "tab-a", "request": "a.4"}
            )
            msg = next_of(ws, "accessory_expectation")  # an accepted clear, saved
            assert msg["expected_accessory"] is None and msg["request"] == "a.4"
            assert msg["persisted"] is True and "code" not in msg
            ws.send_json({"type": "expect_accessory", "accessory": None})
            msg = next_of(ws, "accessory_expectation")
            assert msg["expected_accessory"] is None and msg["request"] is None
        daemon_main.motor.expected_accessory = None


def test_websocket_expect_accessory_flags_unsaved_declaration(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        monkeypatch.setattr(daemon_main.motor, "_save_expected_accessory", lambda: False)
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "expect_accessory", "accessory": "BAR"})
            for _ in range(30):
                msg = ws.receive_json()
                if msg.get("type") == "accessory_expectation":
                    break
            assert msg["type"] == "accessory_expectation"
            assert msg["expected_accessory"] == "BAR"
            assert msg["persisted"] is False
            assert msg["code"] == "NOT_PERSISTED"
        daemon_main.motor.expected_accessory = None


# --- Opt-in button engage hold: a button press can't engage while an app owes a step load ---


@pytest.mark.asyncio
async def test_button_engage_hold_refuses_engage_and_broadcasts_step_load_pending(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.step_load_hold is False  # opt-in: off until an app holds
    bridge.set_button_engage_hold(True)
    assert bridge.step_load_hold is True

    with pytest.raises(StepLoadPendingRefused) as refused:
        await bridge.toggle_resistance(from_button=True)
    assert refused.value.code == "STEP_LOAD_PENDING"
    assert bridge.weight_enabled is False

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert len(broadcasts) == 2
    event = broadcasts[0]
    assert set(event) == {"type", "reason", "source", "message", "timestamp"}
    assert event["type"] == "safety_event"
    assert event["reason"] == "STEP_LOAD_PENDING"
    assert event["source"] == "button"
    assert event["message"] == str(refused.value)
    # The press itself is still broadcast, as before.
    assert broadcasts[1] == {"type": "handle_event", "action": "toggle_weight", "source": "ble"}


@pytest.mark.asyncio
async def test_button_engage_hold_never_holds_turning_the_weight_off(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.enable_resistance()  # lifting the old step when the app holds the next one
    bridge.set_button_engage_hold(True)

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False  # weight-off by handle: never held
    assert [b["type"] for b in broadcasts] == ["handle_event"]

    await bridge.enable_resistance()
    await daemon_main.handle_ble_event(
        {"type": "handle_event", "action": "emergency_stop", "source": "ble"}
    )
    assert bridge.weight_enabled is False  # emergency stop: never held
    assert [b.get("action") for b in broadcasts] == ["toggle_weight", "emergency_stop"]
    assert all(b["type"] == "handle_event" for b in broadcasts)  # no refusal for either


@pytest.mark.asyncio
async def test_button_engage_hold_never_holds_a_press_while_the_board_latch_reads_on(monkeypatch):
    """In FAULT, a press while the board's own latch reads on is a WEIGHT OFF (weight_enabled
    can be False there: a WEIGHT OFF whose write returned, or the board latching on by itself).
    The hold must not refuse it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
    )
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the press acts
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    try:
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        bridge.state = "FAULT"
        assert bridge.weight_enabled is False
        bridge.set_button_engage_hold(True)
        mark = len(log)
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert [b["type"] for b in broadcasts] == ["handle_event"]  # not refused
    finally:
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_button_engage_hold_leaves_app_engages_alone():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.set_button_engage_hold(True)
    # The kiosk's Weight On (enable_weight / toggle_weight) still continues the set.
    assert await bridge.toggle_resistance() is True
    await bridge.disable_resistance()
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True
    assert bridge.step_load_hold is True


@pytest.mark.asyncio
async def test_released_button_engage_hold_lets_the_button_engage(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.set_button_engage_hold(True)
    bridge.set_button_engage_hold(False)  # the owed load was delivered, or the set logged
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]


@pytest.mark.asyncio
async def test_button_engage_hold_rejects_anything_but_a_bool():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    for held in (True, False):
        bridge.set_button_engage_hold(held)
        for bad in (None, 1, 0, "true", "false", [], {}):
            with pytest.raises(ValueError):
                bridge.set_button_engage_hold(bad)
            assert bridge.step_load_hold is held  # unchanged


@pytest.mark.asyncio
async def test_button_engage_hold_holds_a_press_already_waiting_for_the_lock(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    disengages = _count_disengages(monkeypatch, bridge)
    await bridge._cmd_lock.acquire()  # e.g. a reconnect or an earlier command in flight
    try:
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)  # the press passed its first check and waits for the lock
        assert not press.done()
        bridge.set_button_engage_hold(True)
    finally:
        bridge._cmd_lock.release()
    with pytest.raises(StepLoadPendingRefused):
        await press
    assert disengages == ["IDLE_WEIGHT_OFF"]  # refused under the lock: disengaged there
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_step_load_hold_is_reported_before_the_owed_attachment(monkeypatch):
    """The kiosk declares the attachment of the step load it owes (a HANDLES -> BAR step) and
    holds button engages until the set is logged: the press is refused for the step load."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.set_button_engage_hold(True)
    state = await bridge.set_expected_accessory("BAR")
    assert state["button_engage_held"] is True
    assert state["step_load_hold"] is True
    broadcasts = await _press_button(monkeypatch, bridge)
    assert broadcasts[0]["reason"] == "STEP_LOAD_PENDING"
    assert bridge.weight_enabled is False

    # The set is logged: the hold is released, and until the owed BAR lands the press is
    # still refused, now for the attachment.
    bridge.set_button_engage_hold(False)
    state = bridge.accessory_expectation_state()
    assert state["button_engage_held"] is True  # held for the attachment alone
    assert state["step_load_hold"] is False
    broadcasts = await _press_button(monkeypatch, bridge)
    assert broadcasts[0]["reason"] == "ACCESSORY_PENDING"
    assert bridge.weight_enabled is False

    await bridge.set_accessory("BAR")
    assert bridge.accessory_expectation_state()["button_engage_held"] is False
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]


@pytest.mark.asyncio
async def test_button_engage_hold_is_not_kept_across_a_daemon_restart(monkeypatch, tmp_path):
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(tmp_path / "expected.json")
    bridge = MotorBridge(config)
    bridge.set_button_engage_hold(True)
    assert list(tmp_path.iterdir()) == []  # nothing written to disk

    restarted = MotorBridge(config)  # the daemon restarts: the kiosk sends it again on reconnect
    assert restarted.step_load_hold is False
    assert restarted.accessory_expectation_state()["button_engage_held"] is False
    broadcasts = await _press_button(monkeypatch, restarted)
    assert restarted.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]


@pytest.mark.asyncio
@pytest.mark.parametrize("held_by", ["step_load", "attachment", "off_tonal"])
async def test_held_board_relayed_button_2_press_disengages_the_firmware_latch(
    monkeypatch, tmp_path, held_by
):
    """Live-hardware path: a button-2 press the motor board relays (0x2003) also latches
    resistance on in the board's firmware. A held press (step load or owed attachment) sends a
    disengage at once, not after the uncommanded-engage guard's grace period, and never an
    engage. Once nothing holds it, the press engages."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    try:
        if held_by == "step_load":
            bridge.set_button_engage_hold(True)
        elif held_by == "off_tonal":
            bridge.set_off_tonal_step(True)
        else:
            await bridge.set_expected_accessory("BAR")
        writes_before = len(log)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        for relayed in _bar_button_press(bridge, button_byte=0x11):
            await daemon_main.handle_ble_event(relayed)
        assert bridge.weight_enabled is False
        assert _motor_writes(log, "old", writes_before) == ["disable_resistance"]
        assert first.telemetry.device_enabled is False  # the latch is off again
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert not any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        reason = {
            "step_load": "STEP_LOAD_PENDING",
            "off_tonal": "OFF_TONAL_STEP",
            "attachment": "ACCESSORY_PENDING",
        }[held_by]
        assert [b.get("reason") for b in broadcasts if b["type"] == "safety_event"] == [reason]

        if held_by == "step_load":
            bridge.set_button_engage_hold(False)
        elif held_by == "off_tonal":
            bridge.set_off_tonal_step(False)
        else:
            await bridge.set_accessory("BAR")
        writes_before = len(log)
        for relayed in _bar_button_press(bridge, button_byte=0x11):
            await daemon_main.handle_ble_event(relayed)
        assert bridge.weight_enabled is True
        assert _motor_writes(log, "old", writes_before) == ["enable_resistance"]
    finally:
        await _stop_loop(bridge)


def _slow_first_disable(ctrl: "LinkFakeController"):
    """Make ctrl's first disengage write block (the board is slow to take it) until `release` is
    set; later writes go through at once. Returns (writing, release) threading.Events."""
    writing = threading.Event()
    release = threading.Event()
    real_disable = ctrl.disable_resistance
    calls: list = []

    def slow_first_disable():
        calls.append("disable_resistance")
        if len(calls) == 1:
            writing.set()
            release.wait(5.0)
        real_disable()

    ctrl.disable_resistance = slow_first_disable
    return writing, release


async def _finish_task(task) -> None:
    """Cancel a test's task if it is still running, and wait for it either way."""
    if task is None:
        return
    if not task.done():
        task.cancel()
    await asyncio.gather(task, return_exceptions=True)  # the test has asserted what it needs


@pytest.mark.asyncio
async def test_held_press_counts_the_weight_possibly_on_until_the_board_confirms_off(
    monkeypatch, tmp_path
):
    """While the held press's disengage write is in flight the board's latch may be on: the
    bridge is in FAULT with weight_enabled True, and a WEIGHT OFF meanwhile doesn't wait for the
    lock but leaves the weight possibly on. Once fresh telemetry after both writes confirms the
    latch off, it is back in IDLE_WEIGHT_OFF."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    writing, release = _slow_first_disable(first)
    press = None
    try:
        bridge.set_button_engage_hold(True)
        assert bridge.state == "IDLE_WEIGHT_OFF"
        writes_before = len(log)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        (relayed,) = _bar_button_press(bridge, button_byte=0x11)
        press = asyncio.ensure_future(daemon_main.handle_ble_event(relayed))
        assert await _wait_for(writing.is_set)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert not bridge._board_disengage_confirmed()

        epoch = bridge._off_epoch
        await asyncio.wait_for(bridge.disable_resistance(), 1.0)  # past the lock
        assert bridge._off_epoch == epoch + 1
        assert not press.done()
        # A returned WEIGHT OFF write is no latch reading: still possibly on.
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True

        release.set()
        await asyncio.wait_for(press, 3.0)
        assert _motor_writes(log, "old", writes_before) == [
            "disable_resistance",
            "disable_resistance",
        ]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
        assert bridge._board_disengage_confirmed()
        assert [b.get("reason") for b in broadcasts] == ["STEP_LOAD_PENDING", None]
    finally:
        release.set()
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_stays_possibly_on_without_fresh_telemetry_after_its_write(
    monkeypatch, tmp_path
):
    """The disengage write returns, but no board telemetry follows it: nothing confirms the
    latch off. A WEIGHT OFF sent meanwhile (past the lock) returns too and still leaves the
    weight possibly on; the bridge ends in FAULT with weight_enabled True (the watchdog and
    WEIGHT OFF keep retrying), and the press is broadcast as HELD_PRESS_NOT_CONFIRMED_OFF (the
    weight may be on), not as the hold's refusal."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    press = None
    try:
        bridge.set_button_engage_hold(True)
        writes_before = len(log)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        first.sends_samples = False  # from here no telemetry arrives
        (relayed,) = _bar_button_press(bridge, button_byte=0x11)
        press = asyncio.ensure_future(daemon_main.handle_ble_event(relayed))
        assert await _wait_for(lambda: len(_motor_writes(log, "old", writes_before)) == 1)
        await asyncio.wait_for(bridge.disable_resistance(), 1.0)  # past the lock, returns
        assert not press.done()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True

        await asyncio.wait_for(press, 3.0)
        assert _motor_writes(log, "old", writes_before) == [
            "disable_resistance",
            "disable_resistance",
        ]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert [b.get("reason") for b in broadcasts] == ["HELD_PRESS_NOT_CONFIRMED_OFF", None]
        assert broadcasts[0]["held_reason"] == "STEP_LOAD_PENDING"

        first.sends_samples = True
        await bridge.disable_resistance()  # WEIGHT OFF retries it
        assert bridge.weight_enabled is False
        assert bridge.state == "FAULT"  # as after any disengage that wasn't confirmed
    finally:
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_confirms_again_after_a_weight_off_sent_meanwhile(monkeypatch, tmp_path):
    """A WEIGHT OFF goes past the lock while the held press confirms, and its write is still in
    flight when the press's own write has landed and the board reads off; the board then latches
    on again and that write doesn't turn it off. The press doesn't report off on its own write's
    samples: the newer write supersedes that confirmation, and the press waits for the write and
    confirms again from samples received after it, so it ends in FAULT with the weight possibly
    on, not IDLE_WEIGHT_OFF."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    real_disable = first.disable_resistance
    started = [threading.Event(), threading.Event()]
    gates = [threading.Event(), threading.Event()]
    calls: list = []

    def gated_disable():
        k = len(calls)
        calls.append(k)
        if k == 0:  # the held press's write: lands once released
            started[0].set()
            gates[0].wait(5.0)
            real_disable()
        elif k == 1:  # the WEIGHT OFF's write: returns once released, the latch stays on
            started[1].set()
            gates[1].wait(5.0)
            first._write("disable_resistance")
        else:
            real_disable()

    first.disable_resistance = gated_disable
    confirmations: list = []
    real_wait = bridge._wait_for_board_resistance_off

    async def counted_wait(*args, **kwargs):
        await real_wait(*args, **kwargs)
        confirmations.append(True)

    monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", counted_wait)
    press = None
    weight_off = None
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(started[0].is_set)
        weight_off = asyncio.ensure_future(bridge.disable_resistance())  # past the lock
        assert await _wait_for(started[1].is_set)
        gates[0].set()  # the press's write lands: the board reports off
        assert await _wait_for(lambda: first.telemetry.device_enabled is False)
        await asyncio.sleep(0.5)  # longer than a confirmation takes while the latch reads off
        assert not press.done()
        # Nothing confirmed yet: the WEIGHT OFF's write is the latest, and the press waits for it.
        assert confirmations == []
        first._new_sample(device_enabled=True)  # the board latched on again
        gates[1].set()
        await asyncio.wait_for(weight_off, 3.0)
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(press, 3.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        for gate in gates:
            gate.set()
        await _finish_task(weight_off)
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
@pytest.mark.parametrize("more_presses", [1, 2])
@pytest.mark.parametrize("latch", ["turns_off", "stays_on"])
async def test_a_press_while_a_held_press_confirms_joins_its_confirmation(
    monkeypatch, tmp_path, more_presses, latch
):
    """Button mashing on a held step: the next press (or two) comes while the first refused
    press is still confirming its disengage. The board latches each press on by itself, so the
    first confirmation sees the latch on again, and the press goes out as a WEIGHT OFF past the
    lock (the weight reads possibly on meanwhile). That WEIGHT OFF's write is the latest: the
    first press confirms from samples after it, instead of failing on its own write's window
    (which ran out while the board read the new press's latch). If the board turns off, the
    press ends in IDLE_WEIGHT_OFF with the weight off, not in FAULT; if the latch stays on, it
    still ends in FAULT with the weight possibly on."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    real_disable = first.disable_resistance
    second_write = threading.Event()
    release = threading.Event()
    calls: list = []

    def disable():
        calls.append("disable_resistance")
        if len(calls) == 2:  # the next press's WEIGHT OFF: lands once released
            second_write.set()
            release.wait(5.0)
        real_disable()

    first.disable_resistance = disable
    press = None
    later: list = []
    try:
        bridge.set_button_engage_hold(True)
        writes_before = len(log)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        (relayed,) = _bar_button_press(bridge, button_byte=0x11)
        press = asyncio.ensure_future(daemon_main.handle_ble_event(relayed))
        assert await _wait_for(lambda: len(_motor_writes(log, "old", writes_before)) == 1)
        assert not press.done()  # still confirming its disengage
        for _ in range(more_presses):
            first._new_sample(device_enabled=True)  # the board latches this press on too
            (relayed,) = _bar_button_press(bridge, button_byte=0x11)
            later.append(asyncio.ensure_future(daemon_main.handle_ble_event(relayed)))
            assert await _wait_for(second_write.is_set)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # possibly on while it confirms
        # Longer than the first write's own confirmation window: the board reads the latch on
        # (the new press's) until the WEIGHT OFF's write lands.
        await asyncio.sleep(0.8)
        assert not press.done()
        if latch == "stays_on":
            first.disable_takes_effect = False  # the board ignores the WEIGHT OFF too
        release.set()
        await asyncio.wait_for(asyncio.gather(press, *later), 3.0)  # the refusal is broadcast
        # One write per press: the third press shares the follow-up write (_held_press_off_to_join).
        assert _motor_writes(log, "old", writes_before) == ["disable_resistance"] * (1 + more_presses)
        if latch == "turns_off":
            assert bridge.state == "IDLE_WEIGHT_OFF"
            assert bridge.weight_enabled is False
            assert bridge._board_disengage_confirmed()
        else:
            assert bridge.state == "FAULT"
            assert bridge.weight_enabled is True
        events = [b for b in broadcasts if b["type"] == "safety_event"]
        # One refusal: the later presses were WEIGHT OFFs. Unconfirmed off, it is reported as
        # possibly on, with the hold's reason alongside, never as a plain held press.
        if latch == "turns_off":
            assert [e.get("reason") for e in events] == ["STEP_LOAD_PENDING"]
        else:
            assert [e.get("reason") for e in events] == ["HELD_PRESS_NOT_CONFIRMED_OFF"]
            assert events[0]["held_reason"] == "STEP_LOAD_PENDING"
        assert [b["type"] for b in broadcasts].count("handle_event") == 1 + more_presses
    finally:
        release.set()
        for task in later:
            await _finish_task(task)
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
@pytest.mark.parametrize("shared", [False, True], ids=["own_write", "shares_the_follow_up"])
async def test_failsafe_disengage_during_a_held_press_goes_out_and_keeps_fault(
    monkeypatch, tmp_path, shared
):
    """The telemetry-loop fail-safe sends its disengage (report_off False) while a held press
    confirms: it goes past the press's lock at once, while the press's own write is still in
    flight (a press doesn't hold the fail-safe back), and, as after a bring-up, it is a fault
    event that keeps the press in FAULT with the weight possibly on, although the board then
    confirms off. With a WEIGHT OFF's write in flight it shares the follow-up write
    (_held_press_off_to_join) and still counts."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    real_disable = first.disable_resistance
    started = [threading.Event(), threading.Event()]
    gates = [threading.Event(), threading.Event()]
    calls: list = []

    def gated_disable():
        k = len(calls)
        calls.append(k)
        if k < 2 and (k == 0 or shared):  # the press's write; with `shared`, the WEIGHT OFF's
            started[k].set()
            gates[k].wait(5.0)
        real_disable()

    first.disable_resistance = gated_disable
    press = None
    weight_off = None
    failsafe = None
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(started[0].is_set)
        if shared:
            weight_off = asyncio.ensure_future(bridge.disable_resistance())  # past the lock
            assert await _wait_for(started[1].is_set)
        failsafe = asyncio.ensure_future(bridge.disable_resistance(report_off=False))
        if shared:
            await asyncio.sleep(0.05)
            assert len(calls) == 2  # it waits for the WEIGHT OFF's write, then shares the next
            gates[1].set()
            await asyncio.wait_for(weight_off, 3.0)
        await asyncio.wait_for(failsafe, 3.0)  # out while the press's own write is held
        assert len(calls) == (3 if shared else 2)
        assert not gates[0].is_set() and not press.done()
        gates[0].set()  # the press's write lands: the board reports off
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(press, 4.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        for gate in gates:
            gate.set()
        await _finish_task(failsafe)
        await _finish_task(weight_off)
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_telemetry_loop_failsafe_is_not_silenced_by_a_held_press(monkeypatch, tmp_path):
    """The telemetry-loop fail-safe sends nothing while a bring-up that owns the disengage runs
    (_bring_up_sends_disengage). A held press doesn't own it: with the flag left True by an
    earlier bring-up, a fail-safe that comes due while the press confirms still sends its
    disengage, past the press's lock, and the press ends in FAULT."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    await _stop_loop(bridge)  # drive the fail-safe by hand
    real_disable = first.disable_resistance
    press_writing = threading.Event()
    press_go = threading.Event()
    calls: list = []

    def gated_disable():
        calls.append(len(calls))
        if len(calls) == 1:  # the press's write
            press_writing.set()
            press_go.wait(5.0)
        real_disable()

    first.disable_resistance = gated_disable
    press = None
    try:
        bridge._bring_up_sends_disengage = True  # as a bring-up with the weight possibly on left it
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(press_writing.is_set)
        now = time.monotonic()
        bridge._loop_errors_since = now - motor_bridge_mod.TELEMETRY_LOOP_FAULT_SEC - 1.0
        await bridge._telemetry_loop_failsafe(TypeError("frame build failed"), now)
        await asyncio.wait_for(bridge._settle_loop_stop(), 3.0)
        assert len(calls) == 2  # sent while the press's own write is held
        press_go.set()
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(press, 4.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        press_go.set()
        bridge._loop_errors_since = None
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_failsafe_stop_parked_before_a_held_press_goes_past_it(monkeypatch, tmp_path):
    """A telemetry-loop fail-safe stop queued on the lock behind a refused press goes past the
    press's lock once the press opens it (_failsafe_may_pass_bring_up), while the press's own
    write is still in flight: unlike a re-init, which it waits out, a press doesn't hold the
    fail-safe back."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    real_disable = first.disable_resistance
    press_writing = threading.Event()
    press_go = threading.Event()
    calls: list = []

    def gated_disable():
        calls.append(len(calls))
        if len(calls) == 1:  # the press's write
            press_writing.set()
            press_go.wait(5.0)
        real_disable()

    first.disable_resistance = gated_disable
    real_unlocked = bridge._disable_resistance_unlocked

    async def failsafe_after_press(*args, **kwargs):
        # Only the fail-safe's write comes through here (the press's own goes through
        # _send_disengage_after_reconnect()): it starts once the press's write is in flight, so
        # the first controller call is the press's whichever worker thread runs first.
        await _wait_for(press_writing.is_set)
        await real_unlocked(*args, **kwargs)

    monkeypatch.setattr(bridge, "_disable_resistance_unlocked", failsafe_after_press)
    press = None
    failsafe = None
    held = False
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        await bridge._cmd_lock.acquire()  # e.g. a command in flight
        held = True
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)  # refused at once; its disengage waits for the lock
        failsafe = asyncio.ensure_future(bridge.disable_resistance(report_off=False))
        await asyncio.sleep(0.05)
        assert calls == [] and not failsafe.done()  # parked behind the press
        bridge._cmd_lock.release()
        held = False
        assert await _wait_for(press_writing.is_set)
        await asyncio.wait_for(failsafe, 3.0)  # out while the press's own write is held
        assert len(calls) == 2
        assert not press.done()
        press_go.set()
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(press, 4.0)
        assert bridge.state == "FAULT"  # a fault event during the press
        assert bridge.weight_enabled is True
    finally:
        press_go.set()
        if held:
            bridge._cmd_lock.release()
        await _finish_task(failsafe)
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_failsafe_fault_during_a_held_press_stands_when_its_stop_queues_behind_it(
    monkeypatch, tmp_path
):
    """The telemetry-loop fail-safe enters FAULT while a refused press, begun outside FAULT,
    holds its provisional FAULT, and its stop only reaches the bridge once the press's
    confirmation has closed the WEIGHT OFF bypass, before the press commits: the stop waits for
    the lock and its write starts only after the press. The press must not publish
    IDLE_WEIGHT_OFF over that FAULT (the fail-safe's own decision, not the press's), and FAULT
    must stay once the stop has gone out and the ticks have recovered: only a re-init ends it."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    await _stop_loop(bridge)  # drive the fail-safe by hand
    real_confirm = bridge._send_and_confirm_held_press_off
    stop_parked: list = []

    async def confirm_then_failsafe(epoch, watches):
        result = await real_confirm(epoch, watches)
        # The press's confirmation is done; the press itself hasn't resumed yet. A failed tick
        # past the threshold dispatches the fail-safe's stop, which reaches the bridge now.
        now = time.monotonic()
        bridge._loop_errors_since = now - motor_bridge_mod.TELEMETRY_LOOP_FAULT_SEC - 1.0
        await bridge._telemetry_loop_failsafe(TypeError("frame build failed"), now)
        for _ in range(5):
            await asyncio.sleep(0)  # the stop task's first steps
        stop_parked.append(bool(bridge._cmd_lock.locked()) and not bridge._loop_stop_task.done())
        return result

    monkeypatch.setattr(bridge, "_send_and_confirm_held_press_off", confirm_then_failsafe)
    press = None
    try:
        bridge.set_button_engage_hold(True)
        assert bridge.state == "IDLE_WEIGHT_OFF"
        writes_before = len(log)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        with pytest.raises(StepLoadPendingRefused) as held:
            await asyncio.wait_for(press, 4.0)
        assert held.value.off_not_confirmed is True  # reported as possibly on, not a held press
        assert stop_parked == [True]  # it reached the bridge while the press held the lock
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        await asyncio.wait_for(bridge._settle_loop_stop(), 3.0)
        assert _motor_writes(log, "old", writes_before) == ["disable_resistance"] * 2
        bridge._end_loop_error_streak(recovered=True)  # the ticks recover
        assert bridge.state == "FAULT"
    finally:
        bridge._loop_errors_since = None
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_reports_off_only_if_the_write_record_confirms_it(monkeypatch, tmp_path):
    """The press's own confirmation passes, but the shared disengage-write record doesn't
    confirm the latest write: here a write whose caller was cancelled is still running in its
    worker thread on this controller (see _off_writes_running_on()). As a bring-up's commit, the
    press then stays in FAULT with the weight possibly on, not IDLE_WEIGHT_OFF."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    orphan = -1  # a token no real write uses
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        bridge._off_write_ctrl[orphan] = first  # an orphaned write still running on it
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 4.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        bridge._off_write_ctrl.pop(orphan, None)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_link_lost_while_confirming_stays_in_fault(monkeypatch, tmp_path):
    """The link is declared lost (by the telemetry loop, without the lock) while the held
    press's disengage waits for confirmation: later off samples prove nothing, so it stays in
    FAULT with the weight possibly on for the reconnect, never IDLE_WEIGHT_OFF."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    writing, release = _slow_first_disable(first)
    press = None
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        (relayed,) = _bar_button_press(bridge, button_byte=0x11)
        press = asyncio.ensure_future(daemon_main.handle_ble_event(relayed))
        assert await _wait_for(writing.is_set)
        await bridge._on_link_lost("test: link lost during the confirmation")
        release.set()  # the write returns and the samples read off, but the link is gone
        await asyncio.wait_for(press, 3.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_cancelled_while_confirming_on_the_board_stays_possibly_on(
    monkeypatch, tmp_path
):
    """Cancelled during the held press's disengage on the motor board: the write still finishes
    (it runs in a worker thread), then the cancellation leaves FAULT with weight_enabled True and
    the command lock released."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    writing, release = _slow_first_disable(first)
    press = None
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(writing.is_set)
        press.cancel()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(press, 3.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert not bridge._cmd_lock.locked()
    finally:
        release.set()
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_in_fault_on_the_board_confirms_off_and_keeps_fault(
    monkeypatch, tmp_path
):
    """A held press while the bridge is already in FAULT (weight recorded off, latch reading
    off): the disengage is sent and confirmed, the weight ends off, and FAULT stays (only a
    re-init leaves it), as for WEIGHT OFF in FAULT."""
    log: list = []
    bridge, _first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    try:
        bridge.state = "FAULT"
        bridge.weight_enabled = False
        bridge.set_button_engage_hold(True)
        writes_before = len(log)
        for relayed in _bar_button_press(bridge, button_byte=0x11):
            await daemon_main.handle_ble_event(relayed)
        assert _motor_writes(log, "old", writes_before) == ["disable_resistance"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is False
        assert bridge._board_disengage_confirmed()
    finally:
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_frames_mark_a_held_press_fault_as_only_its_confirmation(monkeypatch, tmp_path):
    """tonal-dsx.180: while a refused press (here on an off-Tonal step) confirms its disengage, the
    bridge reads FAULT with the weight possibly on, as before; its frames also say that this FAULT
    is only the press's own (held_press_confirming), so the kiosk can hold back its fault banner
    until the press's safety_event says how it ended. Before the press and once it is confirmed
    off the flag is False."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    writing, release = _slow_first_disable(first)
    press = None
    try:
        bridge.set_off_tonal_step(True)
        frame = bridge._build_frame_from_swolectl()
        assert (frame.motor_state, frame.held_press_confirming) == ("IDLE_WEIGHT_OFF", False)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        (relayed,) = _bar_button_press(bridge, button_byte=0x11)
        press = asyncio.ensure_future(daemon_main.handle_ble_event(relayed))
        assert await _wait_for(writing.is_set)
        frame = bridge._build_frame_from_swolectl()
        assert frame.motor_state == "FAULT"  # the weight still counts as possibly on
        assert frame.held_press_confirming is True
        assert frame.weight_enabled is True  # the board's own latch, as read
        assert broadcasts == []  # the refusal waits for the confirmation

        release.set()
        await asyncio.wait_for(press, 3.0)
        assert [b.get("reason") for b in broadcasts] == ["OFF_TONAL_STEP", None]
        frame = bridge._build_frame_from_swolectl()
        assert (frame.motor_state, frame.held_press_confirming) == ("IDLE_WEIGHT_OFF", False)
    finally:
        release.set()
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_a_held_press_that_ends_unconfirmed_is_no_longer_marked_as_only_its_confirmation(
    monkeypatch, tmp_path
):
    """The same press, but no telemetry follows its write: once the confirmation gives up, the
    FAULT stands (HELD_PRESS_NOT_CONFIRMED_OFF) and the frames no longer mark it as the press's
    own, so the kiosk shows it."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)  # after bring-up
    press = None
    try:
        bridge.set_off_tonal_step(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        first.sends_samples = False  # from here no telemetry arrives
        (relayed,) = _bar_button_press(bridge, button_byte=0x11)
        press = asyncio.ensure_future(daemon_main.handle_ble_event(relayed))
        assert await _wait_for(lambda: bridge._build_frame_from_swolectl().held_press_confirming)
        await asyncio.wait_for(press, 3.0)
        assert [b.get("reason") for b in broadcasts] == ["HELD_PRESS_NOT_CONFIRMED_OFF", None]
        frame = bridge._build_frame_from_swolectl()
        assert (frame.motor_state, frame.held_press_confirming) == ("FAULT", False)
    finally:
        first.sends_samples = True
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_a_fault_a_held_press_did_not_cause_is_never_marked_as_its_confirmation(
    monkeypatch, tmp_path
):
    """A press made in a FAULT that was already there (here a failed disengage's) confirms its own
    disengage too, but that FAULT is not the press's: never held_press_confirming. Nor is one the
    telemetry-loop fail-safe enters while a press from IDLE_WEIGHT_OFF confirms: from then on the
    frames read a real FAULT."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    await _stop_loop(bridge)  # drive the fail-safe by hand
    writing, release = _slow_first_disable(first)
    writing2 = threading.Event()
    release2 = threading.Event()  # set in finally too, so a failed check never leaves a write blocked
    press = None
    try:
        bridge.state = "FAULT"
        bridge.weight_enabled = False
        bridge.set_off_tonal_step(True)
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(writing.is_set)
        assert bridge._held_press_confirming is True
        frame = bridge._build_frame_from_swolectl()
        assert (frame.motor_state, frame.held_press_confirming) == ("FAULT", False)
        release.set()
        with pytest.raises(OffTonalStepRefused):
            await asyncio.wait_for(press, 4.0)

        # From IDLE_WEIGHT_OFF: the press's own FAULT, until the fail-safe decides one.
        bridge.state = "IDLE_WEIGHT_OFF"
        real_disable = first.disable_resistance
        calls: list = []

        def slow_press_write():
            calls.append("disable_resistance")
            if len(calls) == 1:
                writing2.set()
                release2.wait(5.0)
            real_disable()

        first.disable_resistance = slow_press_write
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(writing2.is_set)
        assert bridge._build_frame_from_swolectl().held_press_confirming is True
        now = time.monotonic()
        bridge._loop_errors_since = now - motor_bridge_mod.TELEMETRY_LOOP_FAULT_SEC - 1.0
        await bridge._telemetry_loop_failsafe(TypeError("frame build failed"), now)
        frame = bridge._build_frame_from_swolectl()
        assert (frame.motor_state, frame.held_press_confirming) == ("FAULT", False)
        release2.set()
        with pytest.raises(OffTonalStepRefused) as held:
            await asyncio.wait_for(press, 4.0)
        assert held.value.off_not_confirmed is True
        assert bridge._build_frame_from_swolectl().held_press_confirming is False
    finally:
        release.set()
        release2.set()
        bridge._loop_errors_since = None
        await _finish_task(press)
        await asyncio.gather(bridge._settle_loop_stop(), return_exceptions=True)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_a_held_press_fault_shows_at_the_cap_while_a_slow_disengage_write_still_runs(
    monkeypatch, tmp_path
):
    """CodeRabbit (#339, 4996058830): the press's flags are cleared only after its own disengage
    write returns (and the drain after it), which can outlast the cap. The frames stop marking the
    FAULT as only the press's own at the cap, so the kiosk shows it and Recover Motor then, while
    the flags (and fault accounting) stay as they were until the press ends."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "HELD_PRESS_CONFIRM_CAP_SEC", 0.4)
    writing, release = _slow_first_disable(first)
    press = None
    try:
        bridge.set_off_tonal_step(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(writing.is_set)
        assert bridge._build_frame_from_swolectl().held_press_confirming is True
        await asyncio.sleep(0.6)  # past the cap; the write is still blocked in its worker thread
        assert not press.done()
        assert bridge._held_press_confirming is True  # the flags stay until the write returns
        assert bridge._held_press_fault_provisional is True
        frame = bridge._build_frame_from_swolectl()
        assert (frame.motor_state, frame.held_press_confirming) == ("FAULT", False)
        release.set()
        with pytest.raises(OffTonalStepRefused) as held:
            await asyncio.wait_for(press, 4.0)
        assert held.value.off_not_confirmed is True
        assert bridge._build_frame_from_swolectl().held_press_confirming is False
    finally:
        release.set()
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_a_held_press_whose_confirmation_fails_early_shows_its_fault_before_the_drain_ends(
    monkeypatch, tmp_path
):
    """The same, when the confirmation raises before the cap: the frames read the FAULT as real at
    once, while the drain of WEIGHT OFF writes sent past the lock still waits."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    draining = asyncio.Event()
    drain_release = asyncio.Event()
    seen: list = []

    async def failing_confirmation(epoch, watches):
        seen.append(bridge._build_frame_from_swolectl().held_press_confirming)
        raise RuntimeError("disengage write failed")

    real_end = bridge._end_bring_up_offs

    async def slow_drain():
        draining.set()
        await drain_release.wait()
        return await real_end()

    monkeypatch.setattr(bridge, "_send_and_confirm_held_press_off", failing_confirmation)
    monkeypatch.setattr(bridge, "_end_bring_up_offs", slow_drain)
    press = None
    try:
        bridge.set_off_tonal_step(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.wait_for(draining.wait(), 3.0)
        assert seen == [True]  # marked while it confirmed
        assert bridge._held_press_confirming is True  # still draining
        frame = bridge._build_frame_from_swolectl()
        assert (frame.motor_state, frame.held_press_confirming) == ("FAULT", False)
        drain_release.set()
        with pytest.raises(OffTonalStepRefused) as held:
            await asyncio.wait_for(press, 4.0)
        assert held.value.off_not_confirmed is True
    finally:
        drain_release.set()
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.parametrize("first_hold", ["step_load", "attachment"])
async def test_a_press_waiting_for_the_lock_reports_the_app_hold_that_applies_once_it_has_it(
    monkeypatch, first_hold
):
    """CodeRabbit (#339 round 3): a press refused by one app hold before the lock, while the
    kiosk sets the off-Tonal hold as it waits, is reported as OFF_TONAL_STEP, as a press that finds
    both set is (the order of _check_button_engage_allowed()). A hold that clears while it waits
    keeps the refusal it first met: the press is still answered as refused, never as an engage."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    if first_hold == "step_load":
        bridge.set_button_engage_hold(True)
    else:
        await bridge.set_expected_accessory("BAR")
    await bridge._cmd_lock.acquire()  # e.g. a command in flight
    try:
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        for _ in range(5):
            await asyncio.sleep(0)  # refused by the first hold, now waiting for the lock
        assert not press.done()
        bridge.set_off_tonal_step(True)
    finally:
        bridge._cmd_lock.release()
    with pytest.raises(OffTonalStepRefused):
        await asyncio.wait_for(press, 3.0)
    assert bridge.weight_enabled is False

    # The hold it met clears while the press waits (and none other is set): still that refusal, nothing engages.
    bridge.set_off_tonal_step(False)
    await bridge.set_expected_accessory(None)  # takes the lock: before the press waits for it
    bridge.set_button_engage_hold(True)
    await bridge._cmd_lock.acquire()
    try:
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        for _ in range(5):
            await asyncio.sleep(0)
        assert not press.done()
        bridge.set_button_engage_hold(False)
    finally:
        bridge._cmd_lock.release()
    with pytest.raises(StepLoadPendingRefused):
        await asyncio.wait_for(press, 3.0)
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_held_press_with_no_controller_on_hardware_is_not_reported_off(monkeypatch):
    """CodeRabbit (#339 round 3): on hardware with no controller (a bring-up that failed before it
    made one), the held press's disengage reaches nothing, so the board's own latch from the press
    is not confirmed off: reported as HELD_PRESS_NOT_CONFIRMED_OFF, never as the hold's own reason.
    Only --mock, where nothing can latch, counts a returned disengage as off."""
    bridge = MotorBridge(make_test_config(mock_mode=False))
    monkeypatch.setattr(daemon_main, "motor", bridge)
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    bridge._controller = None
    bridge.state = "FAULT"
    bridge.weight_enabled = False
    bridge.set_off_tonal_step(True)
    await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
    safety = [b for b in broadcasts if b.get("type") == "safety_event"]
    assert [b["reason"] for b in safety] == ["HELD_PRESS_NOT_CONFIRMED_OFF"]
    assert safety[0]["held_reason"] == "OFF_TONAL_STEP"

    mock = MotorBridge(make_test_config(mock_mode=True))
    mock.state = "IDLE_WEIGHT_OFF"
    mock.set_off_tonal_step(True)
    with pytest.raises(OffTonalStepRefused) as held:
        await mock.toggle_resistance(from_button=True)
    assert held.value.off_not_confirmed is False


def _watchdog_firings(bridge: MotorBridge) -> list:
    """Record, for each WATCHDOG_HEARTBEAT_TIMEOUT event, whether a held press was confirming
    its disengage when the watchdog's disengage returned."""
    firings: list = []

    def on_event(payload: dict) -> None:
        if payload.get("reason") == "WATCHDOG_HEARTBEAT_TIMEOUT":
            firings.append(bridge._held_press_confirming)

    bridge.register_telemetry_callback(on_event)
    return firings


@pytest.mark.asyncio
async def test_held_press_confirms_once_with_a_stale_heartbeat(monkeypatch, tmp_path):
    """Regression: no client heartbeat (kiosk disconnected or rebooting) while a held press
    confirms its disengage. The weight counts as possibly on then, but the heartbeat watchdog
    pauses instead of asking for a disengage every telemetry tick (each one would make the press
    confirm again, holding the command lock): one write, confirmed, back to IDLE_WEIGHT_OFF, and
    no WATCHDOG_HEARTBEAT_TIMEOUT."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    _capture_broadcasts(monkeypatch, bridge)
    firings = _watchdog_firings(bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    bridge.watchdog_timeout_sec = 0.1
    try:
        bridge.set_button_engage_hold(True)
        writes_before = len(log)
        bridge.last_heartbeat = time.monotonic() - 10.0  # no client has pinged for a while
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        (relayed,) = _bar_button_press(bridge, button_byte=0x11)
        await asyncio.wait_for(daemon_main.handle_ble_event(relayed), 3.0)
        assert _motor_writes(log, "old", writes_before) == ["disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
        assert bridge._held_press_confirming is False
        assert firings == []
    finally:
        await _stop_loop(bridge)


@pytest.mark.asyncio
@pytest.mark.parametrize("ending", ["unconfirmed", "cancelled"])
async def test_paused_cutoffs_act_again_once_a_held_press_stops_confirming(
    monkeypatch, tmp_path, ending
):
    """The heartbeat watchdog pauses only while the held press confirms. Once that ends without
    confirmation (no fresh telemetry, or cancelled), the bridge is in FAULT with the weight
    possibly on, and with the heartbeat still stale the watchdog disengages on a following
    tick."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    firings = _watchdog_firings(bridge)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.4)  # after bring-up
    bridge.watchdog_timeout_sec = 0.1
    writing = release = None
    if ending == "cancelled":
        writing, release = _slow_first_disable(first)
    press = None
    try:
        bridge.set_button_engage_hold(True)
        bridge.last_heartbeat = time.monotonic() - 10.0  # no client has pinged for a while
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        if ending == "unconfirmed":
            first.sends_samples = False  # the write returns, no telemetry follows
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        if ending == "cancelled":
            assert await _wait_for(writing.is_set)
            await asyncio.sleep(0.3)  # several telemetry ticks with the heartbeat stale
            press.cancel()
            release.set()
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(press, 3.0)
        else:
            with pytest.raises(StepLoadPendingRefused):
                await asyncio.wait_for(press, 3.0)
        assert bridge._held_press_confirming is False
        assert await _wait_for(lambda: len(firings) > 0, 2.0)  # the watchdog acts again
        assert True not in firings  # never while the press was confirming
        assert await _wait_for(lambda: bridge.weight_enabled is False, 2.0)
        assert bridge.state == "FAULT"
    finally:
        if release is not None:
            release.set()
        await _finish_task(press)
        await _stop_loop(bridge)


def _timed_disables(
    ctrl: "LinkFakeController", slow_after_first: float = 0.0, serialized: bool = False
):
    """Record when each disable write starts, and the most writes in flight at once. Every write
    after the first takes `slow_after_first` seconds in its worker thread. `serialized`: one
    write at a time, as swolectl's _write_lock sends them."""
    starts: list = []
    in_flight = [0, 0]  # now, most at once
    lock = threading.Lock()
    write_lock = threading.Lock()
    original = ctrl.disable_resistance

    def disable_resistance():
        with lock:
            starts.append(time.monotonic())
            later = len(starts) > 1
            in_flight[0] += 1
            in_flight[1] = max(in_flight[1], in_flight[0])
        try:
            if serialized:
                write_lock.acquire()
            try:
                if later and slow_after_first:
                    time.sleep(slow_after_first)
                original()
            finally:
                if serialized:
                    write_lock.release()
        finally:
            with lock:
                in_flight[0] -= 1

    ctrl.disable_resistance = disable_resistance
    return starts, in_flight


@pytest.mark.asyncio
async def test_held_press_confirmation_is_capped_when_weight_offs_keep_coming(
    monkeypatch, tmp_path
):
    """WEIGHT OFF keeps arriving past the lock (any source that bumps _off_epoch, e.g. a
    failsafe in a loop) while the held press confirms, new ones while earlier writes are still
    in flight: each makes it confirm again, but the whole confirmation is capped at
    HELD_PRESS_CONFIRM_CAP_SEC from the press's write. Then it stops (no write of its own after
    the first), releases the command lock, and stays in FAULT with the weight possibly on."""
    cap = 0.6
    write_time = 0.15  # each WEIGHT OFF write; one arrives every 50 ms, so they overlap
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "HELD_PRESS_CONFIRM_CAP_SEC", cap)
    starts, in_flight = _timed_disables(first, slow_after_first=write_time)
    weight_offs: list = []

    async def keep_sending_weight_off():
        stop_at = time.monotonic() + 2.0  # well past the cap; bounded so a broken cap fails
        while time.monotonic() < stop_at:
            if bridge._can_preempt_bring_up():  # only past the lock, never queued behind it
                weight_offs.append(asyncio.ensure_future(bridge.disable_resistance()))
            await asyncio.sleep(0.05)

    press = None
    spam = None
    try:
        bridge.set_button_engage_hold(True)
        writes_before = len(log)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(lambda: bridge._held_press_confirming)
        spam = asyncio.ensure_future(keep_sending_weight_off())
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(press, 5.0)
        ended = time.monotonic()
        spam.cancel()
        assert ended - starts[0] <= cap + write_time + 0.3  # the cap, plus one write draining
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert bridge._held_press_confirming is False
        assert not bridge._cmd_lock.locked()
        assert len(weight_offs) >= 3  # it did have to confirm again several times
        writes = len(_motor_writes(log, "old", writes_before))
        # The press wrote once; every other write is one of the WEIGHT OFFs, and those arriving
        # while one was in flight shared the write that followed it.
        assert writes < 1 + len(weight_offs)
        assert in_flight[1] <= 2  # the press's own write and at most one WEIGHT OFF
    finally:
        await _finish_task(spam)
        await _finish_task(press)
        for task in weight_offs:
            await _finish_task(task)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_weight_off_behind_a_held_press_waits_for_at_most_two_slow_writes(
    monkeypatch, tmp_path
):
    """A stalled port: each WEIGHT OFF write takes 0.3 s, one at a time (as swolectl sends
    them), and WEIGHT OFFs arrive every 20 ms while the held press confirms. Those arriving
    while one is in flight share the write that follows it, so the press drains at most two
    of them, and a WEIGHT OFF queued for the lock right after the bypass closed gets it soon
    after the cap, not after one write per request."""
    cap = 0.6
    write_time = 0.3
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "HELD_PRESS_CONFIRM_CAP_SEC", cap)
    starts, _in_flight = _timed_disables(first, slow_after_first=write_time, serialized=True)
    weight_offs: list = []
    queued: list = []

    async def keep_sending_weight_off():
        while True:
            if bridge._can_preempt_bring_up():
                weight_offs.append(asyncio.ensure_future(bridge.disable_resistance()))
            elif not bridge._bring_up_active and bridge._cmd_lock.locked() and not queued:
                # The bypass just closed: an emergency WEIGHT OFF now waits for the lock.
                emergency = asyncio.ensure_future(bridge.disable_resistance())
                queued.append((time.monotonic(), emergency))
            await asyncio.sleep(0.02)

    press = None
    spam = None
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(lambda: bridge._held_press_confirming)
        spam = asyncio.ensure_future(keep_sending_weight_off())
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(press, 5.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert len(weight_offs) >= 10
        # The press's own write, plus at most one in flight and one follow-up at each moment.
        assert len(starts) <= 1 + int(cap / write_time) + 2
        assert time.monotonic() - starts[0] <= cap + 2 * write_time + 0.3
        assert queued, "no WEIGHT OFF was queued behind the closed bypass"
        queued_at, emergency = queued[0]
        await asyncio.wait_for(emergency, 3.0)
        assert time.monotonic() - queued_at <= 3 * write_time + 0.4
    finally:
        await _finish_task(spam)
        await _finish_task(press)
        for task in weight_offs + [task for _t, task in queued]:
            await _finish_task(task)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_confirmation_that_would_finish_after_the_cap_fails(
    monkeypatch, tmp_path
):
    """The cap bounds each confirmation pass too, not only when the next one starts: a board
    that only reports its latch off after the cap would still confirm within the pass's own
    LINK_DISENGAGE_CONFIRM_SEC, but the press must end at the cap, in FAULT with the weight
    possibly on."""
    cap = 0.4
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "HELD_PRESS_CONFIRM_CAP_SEC", cap)
    starts, _in_flight = _timed_disables(first)
    late_off = None
    try:
        bridge.set_button_engage_hold(True)
        first.disable_takes_effect = False
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        late_off = asyncio.get_event_loop().call_later(
            0.5, lambda: first._new_sample(device_enabled=False)  # past the cap, within 1 s
        )
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 3.0)
        assert time.monotonic() - starts[0] <= cap + 0.3
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert bridge._held_press_confirming is False
    finally:
        if late_off is not None:
            late_off.cancel()
        await _stop_loop(bridge)


@pytest.mark.asyncio
@pytest.mark.parametrize("during_drain", ["latch_on", "past_the_cap"])
async def test_held_press_checks_the_board_and_the_cap_after_the_last_drain(
    monkeypatch, tmp_path, during_drain
):
    """After the last confirmation the press still waits for the WEIGHT OFF writes sent past
    the lock (_end_bring_up_offs), which yields to the event loop. A frame reading the latch on
    in that time (even one the newest sample no longer shows), or the cap running out
    meanwhile, must leave it in FAULT with the weight possibly on, not report it off."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(
        monkeypatch, tmp_path, log, controller_cls=BatchedLinkFake
    )
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "HELD_PRESS_CONFIRM_CAP_SEC", 0.8)
    original_end = bridge._end_bring_up_offs

    async def end_bring_up_offs():
        if during_drain == "latch_on":
            # No WEIGHT OFF: one read decodes [latch on, latch off], so the newest sample reads
            # off and only the frame tap sees the on frame.
            with first._batch_lock:
                first._emit(device_enabled=True)
                first._emit(device_enabled=False)
            await asyncio.sleep(0.05)
        else:
            await asyncio.sleep(0.9)  # the drain outlasts the cap
        return await original_end()

    monkeypatch.setattr(bridge, "_end_bring_up_offs", end_bring_up_offs)
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 3.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert bridge._held_press_confirming is False
    finally:
        await _stop_loop(bridge)


@pytest.mark.asyncio
@pytest.mark.parametrize("off", ["weight_off", "toggle"])
async def test_weight_off_queued_behind_refused_presses_does_not_wait_for_them(
    monkeypatch, tmp_path, off
):
    """Three refused button presses queue for the command lock while another command holds it,
    then a WEIGHT OFF (or an app's toggle) queues behind them. Each press holds the lock while it
    confirms its own disengage (here it can't: no fresh telemetry, so each takes the full confirm
    window). The WEIGHT OFF must go out once the first press opens the WEIGHT OFF bypass, not
    after every press's confirmation; so must the toggle, which turns the weight off once that
    press counts it possibly on."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 1.0)  # after bring-up
    presses: list = []
    weight_off = None
    held = False
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        first.sends_samples = False  # no press can confirm off: each waits 1 s
        await bridge._cmd_lock.acquire()  # another command holds the lock
        held = True
        for _ in range(3):
            presses.append(asyncio.ensure_future(bridge.toggle_resistance(from_button=True)))
            await asyncio.sleep(0.01)  # queued in this order
        if off == "weight_off":
            weight_off = asyncio.ensure_future(bridge.disable_resistance())
        else:
            weight_off = asyncio.ensure_future(bridge.toggle_resistance())
        await asyncio.sleep(0.01)
        assert not weight_off.done()  # waiting for the lock, behind the presses
        # Gate the first press's own disengage (its _send_disengage_after_reconnect(), which the
        # request's write never goes through), so the order doesn't depend on scheduling: the
        # request must go out and return while the press holds the lock with its write not sent.
        real_send = bridge._send_disengage_after_reconnect
        press_sends: list = []
        press_writing = asyncio.Event()
        press_go = asyncio.Event()

        async def gated_send(superseded=None):
            press_sends.append(True)
            if len(press_sends) == 1:  # the first press's
                press_writing.set()
                await press_go.wait()
            return await real_send(superseded)

        monkeypatch.setattr(bridge, "_send_disengage_after_reconnect", gated_send)
        mark = len(log)  # before anything can write
        released = time.monotonic()
        bridge._cmd_lock.release()
        held = False

        def disengages() -> list:
            return [w for w in _motor_writes(log, first.name, mark) if w == "disable_resistance"]

        try:
            await asyncio.wait_for(weight_off, 3.0)
            assert time.monotonic() - released < 0.8  # not 3 confirmations (3 s and more)
            assert press_writing.is_set()  # the first press holds the lock, its write gated
            assert len(press_sends) == 1
            assert not all(p.done() for p in presses)  # it didn't wait for them
            # The request's own disengage went out past the lock, not folded into the press's.
            assert disengages() == ["disable_resistance"]
        finally:
            press_go.set()
        # Then the first press's write lands; the next press can't write before the first one's
        # confirmation (1 s) ends.
        assert await _wait_for(lambda: len(disengages()) == 2)
        assert disengages() == ["disable_resistance", "disable_resistance"]
        for press in presses:
            with pytest.raises(StepLoadPendingRefused):
                await asyncio.wait_for(press, 5.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # no press could confirm off
    finally:
        if held:
            bridge._cmd_lock.release()
        for task in presses + [weight_off]:
            await _finish_task(task)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_queued_toggle_that_would_engage_ignores_the_weight_off_bypass(
    monkeypatch, tmp_path
):
    """The WEIGHT OFF bypass opening while a toggle waits for the lock wakes it, but a toggle
    that would engage (weight off, not FAULT) keeps waiting and engages under the lock: only a
    toggle that turns the weight off goes past the lock holder."""
    log: list = []
    bridge, _first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    toggle = None
    held = False
    try:
        assert bridge.weight_enabled is False
        await bridge._cmd_lock.acquire()  # a bring-up holds the lock ...
        held = True
        toggle = asyncio.ensure_future(bridge.toggle_resistance())
        await asyncio.sleep(0.01)
        bridge._bring_up_offs = []
        bridge._bring_up_active = True  # ... and opens the WEIGHT OFF bypass
        await asyncio.sleep(0.05)
        assert not toggle.done()  # still waiting for the lock
        assert bridge._bring_up_offs == []  # sent no disengage
        bridge._bring_up_active = False
        bridge._cmd_lock.release()
        held = False
        assert await asyncio.wait_for(toggle, 3.0) is True
        assert bridge.weight_enabled is True
    finally:
        if held:
            bridge._cmd_lock.release()
        await _finish_task(toggle)
        await _stop_loop(bridge)


@pytest.mark.asyncio
@pytest.mark.parametrize("ticks", range(8))
async def test_weight_off_woken_by_a_bypass_that_closes_at_once_is_still_waited_for(ticks):
    """A WEIGHT OFF waiting for the lock is woken when the bypass opens, but the lock holder
    may close it again (drain its WEIGHT OFFs and leave) within a few loop iterations, e.g. a
    held press whose write failed at once. The WEIGHT OFF's write must then go out either while
    the bypass is open, so the holder's drain waits for it, or under the lock: never after that
    drain without the lock, beside the next lock holder."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.mock_mode = False
    # first: the first holder has the lock; between: it released it; next: the next holder has
    # it; after: the next holder released it
    seen: dict = {"phase": "first", "drained": False}
    writes: list = []

    async def disable():
        writes.append(
            {
                "open": bridge._bring_up_active,
                "drained": seen["drained"],
                "phase": seen["phase"],
                "locked": bridge._cmd_lock.locked(),
            }
        )
        await asyncio.sleep(0.01)

    bridge._controller = SimpleNamespace(is_open=True, disable_resistance=disable, telemetry=None)
    lock = bridge._cmd_lock
    await lock.acquire()  # the lock holder, bypass closed
    weight_off = asyncio.ensure_future(bridge.disable_resistance())
    try:
        for _ in range(3):
            await asyncio.sleep(0)
        bridge._bring_up_offs = []
        bridge._bring_up_active = True  # the holder opens the bypass ...
        for _ in range(ticks):
            await asyncio.sleep(0)
        assert await bridge._end_bring_up_offs() is None  # ... drains it and closes it
        seen["drained"] = True
        lock.release()
        seen["phase"] = "between"
        await lock.acquire()  # the next lock holder
        seen["phase"] = "next"
        lock.release()
        seen["phase"] = "after"
        await asyncio.wait_for(weight_off, 2.0)
        assert len(writes) == 1
        write = writes[0]
        # Inside the bypass before the holder's drain, or holding the lock itself: before the
        # next holder (it stayed queued) or after it (it queued again).
        assert (write["open"] and not write["drained"] and write["phase"] == "first") or (
            write["phase"] in ("between", "after") and write["locked"]
        )
        assert bridge._bring_up_offs == []  # nothing left that no one waits for
    finally:
        await _finish_task(weight_off)


@pytest.mark.asyncio
@pytest.mark.parametrize("off", ["weight_off", "toggle"])
async def test_weight_off_keeps_its_place_ahead_of_a_later_enable(monkeypatch, tmp_path, off):
    """Another command holds the lock and the bypass is closed. A WEIGHT OFF (or a toggle that
    turns the weight off), then an enable from another connection, ask for the lock in the same
    loop iteration: the WEIGHT OFF queued first, so it runs first, and the newer engagement
    stands (off, then on), as with a plain `async with` on main."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    held = False
    tasks: list = []
    try:
        await bridge.enable_resistance()
        assert bridge.weight_enabled is True
        await bridge._cmd_lock.acquire()  # another command holds the lock
        held = True
        mark = len(log)
        if off == "weight_off":
            tasks.append(asyncio.ensure_future(bridge.disable_resistance()))
        else:
            tasks.append(asyncio.ensure_future(bridge.toggle_resistance()))
        tasks.append(asyncio.ensure_future(bridge.enable_resistance()))
        await asyncio.sleep(0.05)  # both are waiting for the lock
        assert not any(t.done() for t in tasks)
        bridge._cmd_lock.release()
        held = False
        await asyncio.wait_for(asyncio.gather(*tasks), 5.0)
        writes = [w for w in _motor_writes(log, first.name, mark) if "resistance" in w]
        assert writes == ["disable_resistance", "enable_resistance"], writes
        assert bridge.weight_enabled is True  # the newer engagement stands
        assert not bridge._cmd_lock.locked()
    finally:
        if held:
            bridge._cmd_lock.release()
        for task in tasks:
            await _finish_task(task)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_weight_off_that_leaves_for_the_bypass_frees_its_place_in_the_lock_queue():
    """A WEIGHT OFF queued for the lock that goes past it when the bypass opens gives up its
    place: once the holder releases, the lock goes to the next waiter, and ends free."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.mock_mode = False

    async def disable():
        await asyncio.sleep(0)

    bridge._controller = SimpleNamespace(is_open=True, disable_resistance=disable, telemetry=None)
    lock = bridge._cmd_lock
    await lock.acquire()  # the holder
    weight_off = asyncio.ensure_future(bridge.disable_resistance())
    other = None
    try:
        await asyncio.sleep(0)
        other = asyncio.ensure_future(lock.acquire())  # queued behind the WEIGHT OFF
        await asyncio.sleep(0)
        bridge._bring_up_offs = []
        bridge._bring_up_active = True  # the holder opens the bypass
        await asyncio.wait_for(weight_off, 2.0)  # sent without the lock
        assert not other.done()
        assert list(lock._waiters) == [w for w in lock._waiters if not w.done()]  # place given up
        assert len(lock._waiters) == 1  # only the other waiter
        assert await bridge._end_bring_up_offs() is None
        lock.release()
        await asyncio.wait_for(other, 2.0)  # the next waiter got it
        assert lock.locked()
        lock.release()
        assert not lock.locked()
        assert not lock._waiters  # no place left behind
    finally:
        await _finish_task(weight_off)
        await _finish_task(other)


@pytest.mark.asyncio
async def test_weight_off_cancelled_right_after_the_lock_is_handed_to_it_passes_it_on():
    """The holder releases the lock to a queued WEIGHT OFF, which is cancelled before it runs
    (e.g. its WebSocket closed): the lock goes on to the next waiter, or ends free, never held
    by nobody."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.mock_mode = False

    async def disable():
        await asyncio.sleep(0)

    bridge._controller = SimpleNamespace(is_open=True, disable_resistance=disable, telemetry=None)
    lock = bridge._cmd_lock
    await lock.acquire()
    weight_off = asyncio.ensure_future(bridge.disable_resistance())
    await asyncio.sleep(0)
    assert len(lock._waiters) == 1
    lock.release()  # handed to the WEIGHT OFF's place ...
    assert lock.locked()
    weight_off.cancel()  # ... which is cancelled before it runs
    with pytest.raises(asyncio.CancelledError):
        await weight_off
    assert not lock.locked()
    await asyncio.wait_for(lock.acquire(), 1.0)  # free for the next command
    lock.release()


@pytest.mark.asyncio
async def test_weight_off_parked_before_the_port_opens_goes_out_once_it_opens():
    """A bring-up opens the WEIGHT OFF bypass before swolectl has opened the port (that happens
    in its worker thread, during the handshake). A WEIGHT OFF queued then finds the bypass
    unusable and parks; once the port opens it goes past the lock within a few re-checks, while
    the bring-up still holds the lock, not after the whole handshake."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.mock_mode = False
    writes: list = []

    async def disable():
        writes.append(("disable", bridge._cmd_lock.locked(), bridge._bring_up_active))

    ctrl = SimpleNamespace(is_open=False, disable_resistance=disable, telemetry=None)
    bridge._controller = ctrl
    lock = bridge._cmd_lock
    await lock.acquire()  # the bring-up holds the lock ...
    bridge._bring_up_offs = []
    bridge._bring_up_active = True  # ... and opened the bypass, before the port is open
    weight_off = asyncio.ensure_future(bridge.disable_resistance())
    try:
        await asyncio.sleep(0.1)
        assert not weight_off.done() and writes == []  # parked: nothing to send on yet
        ctrl.is_open = True  # swolectl opened the port (in its worker thread, no loop event)
        opened = time.monotonic()
        await asyncio.wait_for(weight_off, 1.0)
        assert time.monotonic() - opened < 0.5  # a few 20 ms re-checks, not the handshake
        assert writes == [("disable", True, True)]  # past the lock, inside the bypass
        assert await bridge._end_bring_up_offs() is None
    finally:
        bridge._bring_up_active = False
        lock.release()
        await _finish_task(weight_off)
    assert not lock.locked()


@pytest.mark.asyncio
async def test_weight_off_parked_before_a_bring_up_goes_past_it_but_the_failsafe_waits():
    """A client WEIGHT OFF and the telemetry-loop fail-safe's stop both park on the lock behind a
    command in flight, before a bring-up takes it. Once the bring-up opens the bypass, the WEIGHT
    OFF goes past its lock at once (a change from main, where it waited out the bring-up); the
    fail-safe's stop still waits it out, as on main (DECISIONS.md section 9: a fail-safe write
    during a re-init that owns the disengage would end it in FAULT). It runs after it and, as on
    main, skips its write: the WEIGHT OFF's returned less than the retry interval ago."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.mock_mode = False
    writes: list = []

    async def disable():
        writes.append(("disable", bridge._bring_up_active))

    ctrl = SimpleNamespace(is_open=True, disable_resistance=disable, telemetry=None)
    bridge._controller = ctrl
    lock = bridge._cmd_lock
    await lock.acquire()  # a command in flight
    held = True
    weight_off = asyncio.ensure_future(bridge.disable_resistance())
    failsafe = asyncio.ensure_future(bridge.disable_resistance(report_off=False))
    try:
        await asyncio.sleep(0.05)
        assert writes == [] and not weight_off.done() and not failsafe.done()
        # The command ends and a bring-up (queued ahead of both) takes the lock and opens the
        # bypass, owning the disengage, as _bring_up_link_unlocked() does.
        bridge._bring_up_offs = []
        bridge._bring_up_sends_disengage = True
        bridge._bring_up_active = True
        await asyncio.wait_for(weight_off, 1.0)
        assert writes == [("disable", True)]  # past the bring-up's lock
        await asyncio.sleep(0.1)
        assert not failsafe.done()  # waits the bring-up out
        assert await bridge._end_bring_up_offs() is None
        bridge._bring_up_active = False
        held = False
        lock.release()  # the bring-up ends: the fail-safe's stop takes the lock
        await asyncio.wait_for(failsafe, 1.0)
        assert writes == [("disable", True)]  # its write skipped, at the retry interval
    finally:
        bridge._bring_up_active = False
        if held:
            lock.release()
        await _finish_task(weight_off)
        await _finish_task(failsafe)


@pytest.mark.asyncio
async def test_command_lock_waiter_cancelled_right_after_the_hand_off_passes_it_on():
    """Every `async with self._cmd_lock` (enable, set_target, initialize, ...) uses
    _CommandLock.acquire(). A waiter cancelled after the lock was handed to it, before it ran,
    passes the lock to the next waiter instead of keeping it: a WEIGHT OFF queued behind it still
    gets the lock."""
    lock = motor_bridge_mod._CommandLock()
    await lock.acquire()
    first = asyncio.ensure_future(lock.acquire())
    await asyncio.sleep(0)
    second = asyncio.ensure_future(lock.acquire())
    await asyncio.sleep(0)
    lock.release()  # handed to `first` ...
    first.cancel()  # ... which is cancelled before it runs
    with pytest.raises(asyncio.CancelledError):
        await first
    assert await asyncio.wait_for(second, 1.0) is True  # passed on
    assert lock.locked()
    lock.release()
    assert not lock.locked()
    assert not lock._waiters


@pytest.mark.asyncio
async def test_uncontended_weight_off_runs_without_yielding_to_the_event_loop():
    """With _cmd_lock free and nobody queued, WEIGHT OFF takes the lock and reaches its write (or
    here its link-lost refusal) without an extra trip through the event loop, as on main, where
    the WebSocket-disconnect cleanup relies on it: driven by hand, the coroutine finishes on its
    first step instead of suspending."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.mock_mode = False
    bridge._link_lost = True
    bridge.weight_enabled = True
    coro = bridge.disable_resistance()
    try:
        with pytest.raises(RuntimeError, match="link lost"):
            coro.send(None)  # suspending instead would return a future here
    finally:
        coro.close()
    assert bridge.weight_enabled is True  # refused, never claimed off
    assert not bridge._cmd_lock.locked()


def test_latch_watch_end_counts_every_frame_the_tap_recorded():
    """Ending a latch watch reads its frames, reads the newest sample and stops the watch in one
    step: an on frame can't be recorded after the read and then dropped by the stop (here an on
    frame then an off frame arrive the moment the tap's lock is first released). Whatever the
    watch recorded counts; a frame whose callback runs after the step belongs after it."""
    on = SimpleNamespace(device_enabled=True)
    off = SimpleNamespace(device_enabled=False)
    ctrl = SimpleNamespace(telemetry=off)
    tap = motor_bridge_mod._LatchSampleTap(ctrl)
    frame = SimpleNamespace(message_type=motor_bridge_mod.MSG_MOTOR_TELEMETRY, payload=b"")
    real_lock = tap._lock
    fired: list = []
    recorded: list = []

    class InterleavingLock:
        def __enter__(self):
            real_lock.acquire()
            return self

        def __exit__(self, *exc):
            real_lock.release()
            if ending and not fired:
                fired.append(True)
                ctrl.telemetry = on
                tap.on_frame(frame)
                ctrl.telemetry = off
                tap.on_frame(frame)
                with real_lock:  # what the watch holds now, before anything else can clear it
                    recorded.extend(latch for _seq, latch, _s in tap._watch_samples)
            return False

    ending = False
    tap.watch_start()
    tap._lock = InterleavingLock()
    bridge = MotorBridge(make_test_config(mock_mode=True))
    ending = True
    latch_seen_on = bridge._end_latch_watch([ctrl, tap, 0])
    assert fired
    # An on frame the watch recorded but the verdict ignored would be the bug.
    assert latch_seen_on or True not in recorded
    assert recorded == []  # the frames came after the step: the watch no longer records


class _TapController:
    """A controller that calls its frame callbacks the way swolectl does (store, then call)."""

    def __init__(self):
        self.telemetry = SimpleNamespace(device_enabled=False)
        self.callbacks: list = []
        self.is_open = True

    def add_frame_callback(self, callback):
        self.callbacks.append(callback)

    def frame(self, latch_on: bool) -> None:
        self.telemetry = SimpleNamespace(device_enabled=latch_on)
        frame = SimpleNamespace(message_type=motor_bridge_mod.MSG_MOTOR_TELEMETRY, payload=b"")
        for callback in self.callbacks:
            callback(frame)


@pytest.mark.asyncio
@pytest.mark.parametrize("after_the_last_look", [True, False])
async def test_held_press_watches_the_latch_without_a_gap_after_its_confirmation(
    monkeypatch, after_the_last_look
):
    """The confirmation drains its capture, returns, and stops that capture (which drops what it
    still held); the press's latch watch must still see a frame reading the latch on that
    arrived in between, even one that reads off again right after: the watch records every frame
    continuously and counts each one after the confirmation's last look. An on frame the
    confirmation saw itself, before it settled off, doesn't count."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.mock_mode = False
    ctrl = _TapController()
    bridge._controller = ctrl

    async def confirm(superseded=None):
        tap = bridge._latch_tap_for(ctrl)
        tap.start()
        if not after_the_last_look:
            ctrl.frame(True)  # seen by the confirmation, before it settles
        for _ in range(3):
            ctrl.frame(False)
        tap.drain()  # the confirmation's last look: off
        if after_the_last_look:
            ctrl.frame(True)  # a transient engage after that look ...
            ctrl.frame(False)  # ... that reads off again before the watch ends
        tap.stop()  # drops whatever the capture still held
        return True

    monkeypatch.setattr(bridge, "_send_disengage_after_reconnect", confirm)
    watches: list = []
    epoch = bridge._off_epoch
    assert await bridge._send_and_confirm_held_press_off(epoch, watches) == epoch
    assert len(watches) == 1
    assert bridge._end_latch_watch(watches[0]) is after_the_last_look
    assert not bridge._latch_tap._watching  # ended


@pytest.mark.asyncio
async def test_toggle_sent_while_a_held_press_drains_does_not_engage(monkeypatch, tmp_path):
    """A toggle sent while the held press drains the WEIGHT OFF writes sent meanwhile finds the
    weight possibly on (a WEIGHT OFF), but the bypass is closed by then, so it waits for the
    lock. Once the press confirms off, that toggle must not engage the weight: its direction was
    decided when it arrived, so under the lock it is still a WEIGHT OFF (one more disengage,
    returning False), not an engage."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    original_end = bridge._end_bring_up_offs
    toggles: list = []

    async def end_bring_up_offs():
        assert bridge._toggle_turns_off() and not bridge._can_preempt_bring_up()
        toggles.append(asyncio.ensure_future(bridge.toggle_resistance()))
        await asyncio.sleep(0)
        await asyncio.sleep(0)  # the toggle reads its epoch and waits for the lock
        return await original_end()

    monkeypatch.setattr(bridge, "_end_bring_up_offs", end_bring_up_offs)
    original_disable = bridge._disable_resistance_unlocked
    toggle_disables: list = []

    async def disable_unlocked(*args, **kwargs):
        if toggles and asyncio.current_task() is toggles[0]:
            toggle_disables.append(True)
        await original_disable(*args, **kwargs)

    monkeypatch.setattr(bridge, "_disable_resistance_unlocked", disable_unlocked)
    try:
        bridge.set_button_engage_hold(True)
        writes_before = len(log)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 3.0)
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert await asyncio.wait_for(toggles[0], 3.0) is False  # a WEIGHT OFF, not an engage
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert toggle_disables == [True]  # the toggle sent its own disengage, after the press's
        assert "enable_resistance" not in _motor_writes(log, "old", writes_before)
    finally:
        for task in toggles:
            await _finish_task(task)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_cancelled_twice_keeps_the_lock_until_its_write_returns(
    monkeypatch, tmp_path
):
    """The press's own disengage write runs in a worker thread that cancelling can't stop.
    Cancelled (twice, as a shutdown that retries would), the press keeps the command lock
    until that write has returned, then stays in FAULT with the weight possibly on."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    writing, release = _slow_first_disable(first)
    press = None
    try:
        bridge.set_button_engage_hold(True)
        first._new_sample(device_enabled=True)  # the board latched button 2 on by itself
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(writing.is_set)
        press.cancel()
        await asyncio.sleep(0.05)
        press.cancel()
        await asyncio.sleep(0.1)
        assert not press.done()
        assert bridge._cmd_lock.locked()  # the write is still running
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(press, 3.0)
        assert not bridge._cmd_lock.locked()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert bridge._held_press_confirming is False
    finally:
        release.set()
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_weight_off_late_in_a_failed_held_press_keeps_the_bar_tilt_dwell(
    monkeypatch, tmp_path
):
    """The bar stays tilted while a held press confirms, and a WEIGHT OFF goes past the lock
    late in a confirmation that then fails. That WEIGHT OFF must not restart the bar-tilt
    dwell: the press ends in FAULT with the weight possibly on, and the tilt that came due
    meanwhile fires on the next tick, not a full dwell later."""
    log: list = []
    bridge, first, _gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    cutouts: list = []
    bridge.register_telemetry_callback(
        lambda e: cutouts.append(time.monotonic()) if e.get("reason") == "BAR_TILT_CUTOUT" else None
    )
    await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the refusal acts
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.8)  # after bring-up
    bridge.active_accessory = "BAR"
    bridge.bar_tilt_enabled = True
    bridge.bar_tilt_dwell_ms = 500
    press = None
    try:
        bridge.set_button_engage_hold(True)
        # The board latched button 2 on by itself, with the bar tilted; then no fresh telemetry,
        # so the press can't confirm off. The telemetry loop keeps reading the tilted sample.
        first._new_sample(
            device_enabled=True, left_cable_position=120.0, right_cable_position=0.0
        )
        first.sends_samples = False
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        assert await _wait_for(lambda: bridge._held_press_confirming)
        await asyncio.sleep(0.65)  # the dwell came due, held while the press confirms
        assert cutouts == []
        assert bridge._can_preempt_bring_up()
        await bridge.disable_resistance()  # late in the confirmation, past the lock
        with pytest.raises(StepLoadPendingRefused):
            await asyncio.wait_for(press, 3.0)
        ended = time.monotonic()
        assert bridge.state == "FAULT"
        assert await _wait_for(lambda: len(cutouts) > 0, 2.0)
        assert cutouts[0] - ended < 0.25  # next tick, not a new 0.5 s dwell
    finally:
        await _finish_task(press)
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_bar_tilt_and_inactivity_keep_timing_while_a_held_press_confirms():
    """While a held press confirms its disengage, the bar-tilt and inactivity cutoffs hold their
    own disengage but keep their dwell and timer: once it ends with the weight still possibly
    on, a cutoff that came due fires on the very next tick, without a new full dwell."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    events: list = []
    bridge.register_telemetry_callback(events.append)
    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    bridge.bar_tilt_dwell_ms = 100
    bridge.inactivity_cutoff_sec = 0.1
    bridge._held_press_confirming = True
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is False  # the dwell starts
    assert await bridge._check_inactivity_safety(10.0, 10.0, 0.0, 0.0) is False  # timer starts
    await asyncio.sleep(0.15)
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is False  # due, held
    assert await bridge._check_inactivity_safety(10.0, 10.0, 0.0, 0.0) is False  # due, held
    assert bridge.weight_enabled is True
    assert events == []
    bridge._held_press_confirming = False  # it ended without confirming the board off
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is True
    await bridge._settle_loop_stop()  # the cutoff's write runs as the loop-stop task
    assert bridge.weight_enabled is False
    await bridge.enable_resistance()
    bridge._held_press_confirming = True
    assert await bridge._check_inactivity_safety(10.0, 10.0, 0.0, 0.0) is False  # timer starts
    await asyncio.sleep(0.15)
    assert await bridge._check_inactivity_safety(10.0, 10.0, 0.0, 0.0) is False  # due, held
    bridge._held_press_confirming = False
    assert await bridge._check_inactivity_safety(10.0, 10.0, 0.0, 0.0) is True
    await bridge._settle_loop_stop()
    assert [e["reason"] for e in events] == ["BAR_TILT_CUTOUT", "INACTIVITY_AUTO_CUTOFF"]


def _count_disengages(monkeypatch, bridge: MotorBridge) -> list:
    """Record the bridge state at each _disable_resistance_unlocked call, then run it."""
    calls: list = []
    real = bridge._disable_resistance_unlocked

    async def spy(*args, **kwargs) -> None:
        # Any arguments (a switch's disengage_after_refused_press() passes report_off / hold_on): a
        # spy that refused them would raise, and the disengage would never run.
        calls.append(bridge.state)
        await real(*args, **kwargs)

    monkeypatch.setattr(bridge, "_disable_resistance_unlocked", spy)
    return calls


def _count_held_press_confirmations(monkeypatch, bridge: MotorBridge) -> list:
    """Record the bridge state at each held-press confirmation (_disengage_after_held_press_unlocked),
    then run it."""
    calls: list = []
    real = bridge._disengage_after_held_press_unlocked

    async def spy() -> bool:
        calls.append(bridge.state)
        return await real()

    monkeypatch.setattr(bridge, "_disengage_after_held_press_unlocked", spy)
    return calls


@pytest.mark.asyncio
async def test_held_press_disengage_never_undoes_an_app_engage_that_came_first(monkeypatch):
    """The kiosk's Weight On is waiting for the lock ahead of a held press: it engages, and
    the press's disengage (queued behind it) leaves that engage alone."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    bridge.set_button_engage_hold(True)
    disengages = _count_disengages(monkeypatch, bridge)
    await bridge._cmd_lock.acquire()  # e.g. a command in flight
    try:
        app_on = asyncio.ensure_future(bridge.enable_resistance())
        await asyncio.sleep(0)
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)  # refused at once; its disengage waits for the lock
        assert not press.done()
    finally:
        bridge._cmd_lock.release()
    await app_on
    with pytest.raises(StepLoadPendingRefused):
        await press
    assert bridge.weight_enabled is True
    assert disengages == []


@pytest.mark.asyncio
@pytest.mark.parametrize("hold", ["STEP_LOAD_PENDING", "OFF_TONAL_STEP", "ACCESSORY_PENDING"])
async def test_held_press_disengage_failure_is_reported_as_possibly_on_not_as_a_refusal(
    monkeypatch, hold
):
    """The disengage write fails (EIO) after a press that came while the weight was off: the
    latch may still be on, so the bridge goes to FAULT with the weight reported possibly on, and
    the press is broadcast as HELD_PRESS_NOT_CONFIRMED_OFF (a reason no app treats as a held
    press, so they show a cutout), never as the hold's own reason, which apps take as "nothing
    engaged". The hold's reason rides along as held_reason. The heartbeat watchdog retries the
    disengage."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
    )
    await bridge.initialize()
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    try:

        def disable_eio():
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        real_disable = ctrl.disable_resistance
        ctrl.disable_resistance = disable_eio
        if hold == "OFF_TONAL_STEP":
            bridge.set_off_tonal_step(True)
        elif hold == "ACCESSORY_PENDING":
            await bridge.set_expected_accessory("BAR")
        else:
            bridge.set_button_engage_hold(True)
        assert bridge.weight_enabled is False
        mark = len(log)
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # not confirmed off: /health must not say off
        assert [b.get("reason") for b in broadcasts] == ["HELD_PRESS_NOT_CONFIRMED_OFF", None]
        event = broadcasts[0]
        assert event["type"] == "safety_event"
        assert event["source"] == "button"
        assert event["held_reason"] == hold
        if hold == "ACCESSORY_PENDING":  # the owed attachment's fields ride along
            assert event["expected_accessory"] == "BAR"
        assert "may still be on" in event["message"]
        assert broadcasts[1]["type"] == "handle_event"

        ctrl.disable_resistance = real_disable
        # One watchdog driver: the telemetry loop calls _check_watchdog() on every tick too, and
        # a tick during this call's write would queue a second disengage.
        await _stop_loop(bridge)
        bridge.last_heartbeat = time.monotonic() - 61.0
        mark = len(log)
        assert await bridge._check_watchdog() is True
        await bridge._settle_loop_stop()  # its write runs as the loop-stop task
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.weight_enabled is False
        assert bridge.state == "FAULT"  # as for any failed disengage
    finally:
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_held_press_disengage_cancelled_mid_write_is_not_reported_off(monkeypatch):
    """Cancelled while the disengage write is in flight: it may not have reached the board, so
    the bridge stays in FAULT with the weight reported possibly on, never IDLE_WEIGHT_OFF."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    bridge.set_button_engage_hold(True)
    writing = asyncio.Event()

    async def hung_disable() -> None:
        writing.set()
        await asyncio.Event().wait()

    monkeypatch.setattr(bridge, "_disable_resistance_unlocked", hung_disable)
    press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
    await asyncio.wait_for(writing.wait(), 1.0)
    press.cancel()
    with pytest.raises(asyncio.CancelledError):
        await press
    assert bridge.weight_enabled is True
    assert bridge.state == "FAULT"
    assert not bridge._cmd_lock.locked()


@pytest.mark.asyncio
async def test_held_press_disengages_in_fault_where_the_weight_may_be_on(monkeypatch):
    """The kiosk's Weight On fails while a held press waits for the lock: the bridge is in FAULT
    with weight_enabled True ("possibly on"), so the press's disengage still goes out."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    bridge.set_button_engage_hold(True)
    disengages = _count_disengages(monkeypatch, bridge)

    async def failing_enable() -> None:
        bridge.weight_enabled = True
        bridge.state = "FAULT"
        raise RuntimeError("enable write failed")

    monkeypatch.setattr(bridge, "_enable_resistance_unlocked", failing_enable)
    await bridge._cmd_lock.acquire()
    try:
        app_on = asyncio.ensure_future(bridge.enable_resistance())
        await asyncio.sleep(0)
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)
    finally:
        bridge._cmd_lock.release()
    with pytest.raises(RuntimeError):
        await app_on
    with pytest.raises(StepLoadPendingRefused):
        await press
    assert disengages == ["FAULT"]
    assert bridge.weight_enabled is False
    assert bridge.state == "FAULT"


@pytest.mark.asyncio
@pytest.mark.parametrize("hold", ["STEP_LOAD_PENDING", "OFF_TONAL_STEP", "ACCESSORY_PENDING"])
async def test_held_press_sends_nothing_on_a_read_only_link(monkeypatch, hold):
    """allow_motor_commands: false: like the automatic cutoffs, the refused press sends no
    disengage (swolectl would refuse it) and leaves the state alone. Nothing confirmed off the
    latch the board may have set on by itself for the press, so it is broadcast as
    HELD_PRESS_NOT_CONFIRMED_OFF (a cutout in every app), never as the hold's own reason, which
    apps take to mean the motor stayed off."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    refused: list = []

    def refuse():  # swolectl's SafetyPolicy refuses every motor command, disable included
        refused.append("disable_resistance")
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refuse
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    try:
        state = bridge.state
        assert state != "FAULT"
        refused.clear()
        if hold == "OFF_TONAL_STEP":
            bridge.set_off_tonal_step(True)
        elif hold == "ACCESSORY_PENDING":
            await bridge.set_expected_accessory("BAR")
        else:
            bridge.set_button_engage_hold(True)
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert refused == []
        assert bridge.state == state
        assert broadcasts[0]["reason"] == "HELD_PRESS_NOT_CONFIRMED_OFF"
        assert broadcasts[0]["held_reason"] == hold
        if hold == "ACCESSORY_PENDING":
            assert broadcasts[0]["expected_accessory"] == "BAR"
        assert "may still be on" in broadcasts[0]["message"]
    finally:
        await _stop_loop(bridge)


@pytest.mark.asyncio
@pytest.mark.parametrize("state", ["STOCK_MODE", "DISCONNECTED"])
async def test_held_press_sends_no_disengage_while_the_daemon_does_not_drive_the_motor(
    monkeypatch, state
):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = state
    bridge.set_button_engage_hold(True)
    disengages = _count_disengages(monkeypatch, bridge)
    with pytest.raises(StepLoadPendingRefused):
        await bridge.toggle_resistance(from_button=True)
    assert disengages == []
    assert bridge.state == state


def _next_ws_message_of(ws, msg_type: str) -> dict:
    """The next message of msg_type, skipping the 30 Hz telemetry frames in between."""
    msg = _receive_until(ws, lambda m: m.get("type") == msg_type, limit=300)
    assert msg is not None, f"no {msg_type} message"
    return msg


def test_websocket_hold_button_engage(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        assert client.get("/health").json()["step_load_hold"] is False
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "hold_button_engage", "held": True})
            ws.send_json({"type": "ping"})
            # A valid hold gets no reply: nothing but broadcasts comes before the ping's answer.
            seen: list = []
            pong = _receive_until(
                ws, lambda m: seen.append(m.get("type")) or m.get("type") == "pong", limit=300
            )
            assert pong == {"type": "pong"}
            assert set(seen[:-1]) <= {"telemetry"}
            assert client.get("/health").json()["step_load_hold"] is True

            for bad in (
                {"type": "hold_button_engage"},
                {"type": "hold_button_engage", "held": None},
                {"type": "hold_button_engage", "held": 0},
                {"type": "hold_button_engage", "held": "false"},
            ):
                ws.send_json(bad)
                err = _next_ws_message_of(ws, "error")
                assert err["command"] == "hold_button_engage"
                assert err["message"] == "held must be true or false"
                assert daemon_main.motor.step_load_hold is True  # unchanged

            ws.send_json({"type": "expect_accessory", "accessory": None})
            ack = _next_ws_message_of(ws, "accessory_expectation")
            assert ack["step_load_hold"] is True
            assert ack["button_engage_held"] is True

            ws.send_json({"type": "simulate_ble", "action": "toggle_weight"})
            event = _next_ws_message_of(ws, "safety_event")
            assert event["reason"] == "STEP_LOAD_PENDING"
            assert event["source"] == "button"
            assert daemon_main.motor.weight_enabled is False

            ws.send_json({"type": "enable_weight"})  # the app's own Weight On is never held
            ws.send_json({"type": "ping"})
            _next_ws_message_of(ws, "pong")
            assert daemon_main.motor.weight_enabled is True
            ws.send_json({"type": "disable_weight"})

            ws.send_json({"type": "hold_button_engage", "held": False})
            ws.send_json({"type": "ping"})
            _next_ws_message_of(ws, "pong")
            assert client.get("/health").json()["step_load_hold"] is False


# --- Re-init (POST /api/mode/custom while already in custom mode) on a live link (tonal-dsx.55) ---


def _motor_writes(log: list, name: str, since: int = 0) -> list:
    return [what for n, what in log[since:] if n == name and what != "bring_up"]


async def _stop_loop(bridge: MotorBridge) -> None:
    """Stop the telemetry loop (so it can't start another stop), then let a loop stop already in
    flight end: a write already running in a worker returns before the fake is torn down."""
    if bridge._loop_task is not None:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task
    await bridge._settle_loop_stop()


async def _bridge_with_weight_possibly_on(monkeypatch, cause: str):
    """A live, not link-lost bridge whose weight may be on: FAULT after a failed disengage or a
    failed enable write whose fail-safe disengage failed too (both leave weight_enabled True), or
    plain ACTIVE_WEIGHT_ON."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    real_enable, real_disable = ctrl.enable_resistance, ctrl.disable_resistance
    if cause == "disengage_failed":
        await bridge.enable_resistance()

        def disable_eio_once():
            ctrl.disable_resistance = real_disable
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")  # one-off; the link stays up

        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await bridge.disable_resistance()
    elif cause == "enable_write_failed":
        def enable_eio_once():
            ctrl.enable_resistance = real_enable
            real_enable()  # reached the board: its latch reads on
            raise OSError(5, "write failed: [Errno 5] I/O error")

        def disable_eio_once():  # the fail-safe disengage sent right after it fails too
            ctrl.disable_resistance = real_disable
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.enable_resistance = enable_eio_once
        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await bridge.enable_resistance()
    else:
        assert cause == "weight_on"
        await bridge.enable_resistance()
    assert bridge.weight_enabled is True
    assert bridge.state == ("ACTIVE_WEIGHT_ON" if cause == "weight_on" else "FAULT")
    assert ctrl.telemetry.device_enabled is True
    assert bridge._link_lost is False
    return bridge, ctrl, log


@pytest.mark.parametrize("cause", ["disengage_failed", "enable_write_failed", "weight_on"])
async def test_reinit_with_weight_possibly_on_disengages_and_confirms_first(monkeypatch, cause):
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, cause)
    try:
        mark = len(log)
        await bridge.initialize()  # what switch_to_custom() runs
        assert _motor_writes(log, "ctrl", mark)[:1] == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge._controller is ctrl and ctrl.closed is False  # same live link, not reopened

        # FAULT cleared the safe way: enables work again
        await bridge.enable_resistance()
        assert bridge.state == "ACTIVE_WEIGHT_ON"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["latch_stays_on", "disengage_write_fails", "no_new_sample"])
async def test_reinit_from_fault_stays_in_fault_unless_board_reports_off(monkeypatch, board):
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    try:
        if board == "latch_stays_on":
            ctrl.disable_takes_effect = False
        elif board == "disengage_write_fails":
            def disable_eio():
                ctrl._write("disable_resistance")
                raise OSError(5, "write failed: [Errno 5] I/O error")

            ctrl.disable_resistance = disable_eio
        else:
            ctrl.disable_takes_effect = False
            # The stream stops, and the last sample it left says off: a retained sample, not
            # the board's answer to the disengage. The re-init must not accept it.
            with ctrl._sample_lock:
                ctrl.sends_samples = False
                ctrl.telemetry = SimpleNamespace(
                    **dict(vars(ctrl.telemetry), device_enabled=False, applied_resistance_lb=0.0)
                )
        mark = len(log)
        with pytest.raises((OSError, RuntimeError)):
            await bridge.initialize()
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # still counted as possibly on
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)

        # Once the board does report off, a re-init clears FAULT.
        ctrl.disable_resistance = LinkFakeController.disable_resistance.__get__(ctrl)
        ctrl.disable_takes_effect = True
        ctrl.sends_samples = True
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("start", ["weight_on", "idle"])
@pytest.mark.parametrize(
    "after", ["no_new_sample", "fresh_off_sample", "latch_reads_on", "reader_dies"]
)
async def test_reinit_commits_idle_only_if_the_latest_disengage_write_is_confirmed(
    monkeypatch, start, after
):
    """A WEIGHT OFF goes past a re-init's lock late (during the arm-sensor queries at its end),
    after the re-init's own disengage (from possibly on) or with none (an idle re-init), and its
    write returns with no sample after it. The re-init waits for nothing (that would hold
    _cmd_lock and queue the next WEIGHT OFF behind it): at commit it publishes IDLE_WEIGHT_OFF
    only if the newest sample is newer than that write's completion and reads off. Otherwise it
    fails closed: FAULT, possibly on, DisengageNotConfirmedError. A reader that dies before the
    commit fails it as a lost link, even after a fresh off sample."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    if start == "idle":
        await bridge.disable_resistance()
        await asyncio.sleep(0.1)  # fresh samples confirm it off
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge._board_disengage_confirmed()
    entered, release = threading.Event(), threading.Event()

    def send_raw(*_args, **_kwargs):  # the arm-sensor queries, at the end of the re-init
        if not entered.is_set():
            entered.set()
            release.wait(5.0)

    ctrl.send_raw = send_raw
    try:
        reinit = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(entered.is_set)
        with ctrl._sample_lock:
            ctrl.sends_samples = False  # no frame after the WEIGHT OFF's write for now
        mark = len(log)
        await bridge.disable_resistance()  # past the lock (the bring-up holds it)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        if after == "fresh_off_sample":
            ctrl.resume_samples()  # a sample after the write, reading off
        elif after == "latch_reads_on":
            ctrl.resume_samples(device_enabled=True)  # the board latched on by itself
        elif after == "reader_dies":
            ctrl.resume_samples()
            ctrl._stop.set()
            ctrl._thread.join(timeout=1.0)
        release.set()
        if after == "fresh_off_sample":
            await reinit
            assert bridge.state == "IDLE_WEIGHT_OFF"
            assert bridge.weight_enabled is False
            return
        if after == "reader_dies":
            with pytest.raises(motor_bridge_mod.LinkLostDuringBringUpError):
                await reinit
            assert bridge.state == "FAULT"
            assert bridge._link_lost is True
            return
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
            await reinit
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # possibly on
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
    finally:
        release.set()
        await _stop_loop(bridge)


@pytest.mark.parametrize("earlier_write", ["returns_last", "fails_last"])
async def test_overlapping_disengage_writes_are_confirmed_after_the_last_completion(
    earlier_write,
):
    """Two disengage writes overlap (e.g. two WEIGHT OFFs past a bring-up's lock), and the one
    that started first ends last. An off sample between their completions confirms nothing: only
    a sample after the LAST completion does. If the last one to end failed, nothing confirms until
    a later write returns."""
    gate = threading.Event()
    first_waiting = threading.Event()
    calls_lock = threading.Lock()
    calls: list = []

    def disable():
        with calls_lock:
            calls.append(1)
            first_call = len(calls) == 1
        if first_call:  # the first write hangs until the test lets it end
            first_waiting.set()
            gate.wait(5.0)
            if earlier_write == "fails_last":
                raise OSError(5, "write failed: [Errno 5] I/O error")

    ctrl = SimpleNamespace(telemetry=SimpleNamespace(device_enabled=False), disable_resistance=disable)
    _rx_record(ctrl)  # frames come from reads (see _rx_deliver())
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    first = asyncio.ensure_future(bridge._write_disengage(ctrl))
    try:
        assert await _wait_for(first_waiting.is_set)  # committed to the gate
        await bridge._write_disengage(ctrl)  # the second write returns first
        _rx_deliver(ctrl, SimpleNamespace(device_enabled=False))  # a sample after it, reading off
        assert not bridge._board_disengage_confirmed()  # the first write is still in flight
        gate.set()
        if earlier_write == "fails_last":
            with pytest.raises(OSError):
                await first
        else:
            await first
        assert not bridge._board_disengage_confirmed()  # that sample predates the last completion
        _rx_deliver(ctrl, SimpleNamespace(device_enabled=False))  # a sample after it
        if earlier_write == "fails_last":
            assert not bridge._board_disengage_confirmed()  # failed: no sample confirms
            await bridge._write_disengage(ctrl)  # a later write returns
            _rx_deliver(ctrl, SimpleNamespace(device_enabled=False))
        assert bridge._board_disengage_confirmed()
    finally:
        gate.set()
        if not first.done():
            await asyncio.wait([first])


def _hung_subprocess(command_runs_on: bool = False, exits_after: float = 0.0) -> MagicMock:
    """A subprocess whose communicate() never returns (e.g. a hung su), until it is killed.
    Killed, it exits at once, or `exits_after` seconds later.

    Its stdout/stderr are real stream readers. They are at EOF unless `command_runs_on`: then
    the command su started still holds them after the su client is killed (as with Magisk) until
    the test calls feed_eof() on both."""
    proc = MagicMock()
    proc.returncode = None
    proc.stdout, proc.stderr = asyncio.StreamReader(), asyncio.StreamReader()

    def exited():
        proc.returncode = -9

    def kill():
        if exits_after:
            asyncio.get_running_loop().call_later(exits_after, exited)
        else:
            exited()

    proc.kill = MagicMock(side_effect=kill)
    if not command_runs_on:
        proc.stdout.feed_eof()
        proc.stderr.feed_eof()

    async def hang():
        await asyncio.sleep(3600)

    proc.communicate = AsyncMock(side_effect=hang)
    proc.wait = AsyncMock(return_value=-9)
    return proc


def _kiosk_launch_mock(launch: str) -> AsyncMock:
    """create_subprocess_exec for the kiosk relaunch: it works ("ok"), exits 1 ("exit_1"), can't
    be spawned at all ("raises"), or never finishes ("hangs"; patch SU_COMMAND_TIMEOUT_SEC)."""
    if launch == "raises":
        return AsyncMock(side_effect=FileNotFoundError(2, "No such file or directory", "su"))
    if launch == "hangs":
        return AsyncMock(return_value=_hung_subprocess())
    launch_proc = MagicMock()
    launch_proc.returncode = 0 if launch == "ok" else 1
    launch_proc.communicate = AsyncMock(return_value=(b"", b"Error: Activity not started"))
    return AsyncMock(return_value=launch_proc)


def _assert_relaunch_reported(message: str, launch: str) -> None:
    if launch == "ok":
        assert "relaunch" not in message
    else:
        # Stock is already stopped: say the kiosk didn't come back too, not only the motor.
        assert "kiosk relaunch failed" in message
        if launch == "exit_1":
            assert "Activity not started" in message
        elif launch == "hangs":
            assert "did not finish within" in message
        else:
            assert "No such file or directory" in message


@pytest.mark.parametrize("launch", ["ok", "exit_1", "raises", "hangs"])
async def test_switch_to_custom_from_fault_reports_the_failed_disengage(monkeypatch, launch):
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    ctrl.disable_takes_effect = False
    ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    proc = MagicMock()
    proc.returncode = 0
    proc.communicate = AsyncMock(return_value=(b"", b""))
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", _kiosk_launch_mock(launch)
        ) as launch_exec:
            # Bounded, so a hung relaunch fails the test instead of waiting an hour.
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=10.0)
        assert res["status"] == "error"  # route_mode_custom answers 500 with this message
        assert "resistance off" in res["message"]
        assert launch_exec.call_count == 1  # the kiosk is still put back on screen
        _assert_relaunch_reported(res["message"], launch)
        assert bridge.state == "FAULT"
        # kevin-deploy-12: since #125 d75c5e02 the guard watches this bring-up, and its retry
        # write in FAULT clears weight_enabled while the latch still reads on; "possibly on" is
        # weight_possibly_on() (what Switch to Stock checks).
        assert bridge.weight_possibly_on() is True
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("launch", ["ok", "exit_1", "raises", "hangs"])
async def test_switch_to_custom_finishes_the_handoff_when_the_link_is_lost_during_bring_up(
    monkeypatch, launch
):
    """Stock is already stopped when initialize() runs. If the motor link is lost during that
    bring-up (FAULT, the telemetry loop reconnects with a disengage first), BLE still starts and
    the kiosk is still relaunched before the error is reported."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()

    def send_raw(*_args, **_kwargs):  # the arm-sensor queries: the reader stops meanwhile
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)

    ctrl.send_raw = send_raw
    ble = MagicMock()
    ble.start = AsyncMock()
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    proc = MagicMock()
    proc.returncode = 0
    proc.communicate = AsyncMock(return_value=(b"", b""))
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", _kiosk_launch_mock(launch)
        ) as launch_exec:
            # Bounded, so a hung relaunch fails the test instead of waiting an hour.
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=10.0)
        assert res["status"] == "error"
        assert "link lost during bring-up" in res["message"]
        assert ble.start.await_count == 1
        assert launch_exec.call_count == 1  # the kiosk is put back on screen
        _assert_relaunch_reported(res["message"], launch)
        assert bridge.state == "FAULT"
        assert bridge._link_lost is True  # left to the reconnect
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("link", ["writable", "read_only_latch_on", "read_only_no_sample"])
async def test_idle_reinit_checks_the_boards_latch_before_counting_the_weight_off(
    monkeypatch, link
):
    """IDLE_WEIGHT_OFF with weight_enabled False is the daemon's own record; the board can still
    report its latch on (e.g. a handle button the firmware handled). A re-init then disengages
    and confirms first on a writable link. A read-only link, which can't send one, stays in
    FAULT with DisengageNotConfirmedError when the latch reads on or there is no sample."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    if link != "writable":
        def refused():
            raise RuntimeError("motor commands are disabled by SafetyPolicy")

        ctrl.disable_resistance = refused
        cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the re-init acts
    await bridge.initialize()
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        if link == "read_only_no_sample":
            with ctrl._sample_lock:
                ctrl.sends_samples = False
                ctrl.telemetry = None
        else:
            ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        mark = len(log)
        if link == "writable":
            await bridge.initialize()
            assert _motor_writes(log, "ctrl", mark)[:1] == ["disable_resistance"]
            assert ctrl.telemetry.device_enabled is False
            assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
            return
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError, match="read-only"):
            await bridge.initialize()
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_reinit_with_weight_off_sends_only_a_disengage(monkeypatch):
    """Normal re-init (IDLE, weight off): a disengage (redundant, harmless: no reading proves the
    board's newest state), no other motor write, and it stays idle."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    try:
        mark = len(log)
        await bridge.initialize()
        assert log[mark:] == [("ctrl", "bring_up"), ("ctrl", "disable_resistance")]
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


async def test_reinit_waits_for_the_command_lock(monkeypatch):
    """Re-init must not interleave with an enable/disable that holds _cmd_lock."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    try:
        await bridge._cmd_lock.acquire()
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        assert not init.done()
        assert log[mark:] == []  # nothing sent while another command holds the lock
        bridge._cmd_lock.release()
        await init
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        if bridge._cmd_lock.locked():
            bridge._cmd_lock.release()
        await _stop_loop(bridge)


def _slow_handshake(ctrl, seconds: float) -> None:
    """swolectl's bring_up() can wait up to 3 s for a frame; make the fake's take `seconds`."""
    real_bring_up = ctrl.bring_up

    def bring_up():
        real_bring_up()
        time.sleep(seconds)

    ctrl.bring_up = bring_up


@pytest.mark.parametrize("start", ["weight_on", "fault"])
async def test_weight_off_does_not_wait_for_a_live_reinit(monkeypatch, start):
    """Re-init holds _cmd_lock for the whole bring-up, including swolectl's handshake, which can
    wait seconds for a frame. WEIGHT OFF (and the watchdog / bar-tilt / inactivity cutoffs, which
    use the same disable_resistance()) must not queue behind it while the link still works."""
    cause = "weight_on" if start == "weight_on" else "disengage_failed"
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, cause)
    _slow_handshake(ctrl, 1.0)
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)  # re-init holds the lock, inside the handshake
        assert bridge._cmd_lock.locked() and not init.done()
        started = time.monotonic()
        await asyncio.wait_for(bridge.disable_resistance(), timeout=0.5)
        assert time.monotonic() - started < 0.5
        assert not init.done()  # it went out while the handshake was still running
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.weight_enabled is False
        await init  # the re-init still sends and confirms its own disengage
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_enable_queued_behind_a_reinit_is_dropped_by_a_weight_off(monkeypatch):
    """A WEIGHT OFF that goes past the re-init's lock must not be undone by an enable that was
    already waiting for that lock: the enable is refused when it gets the lock. An enable asked
    for after the WEIGHT OFF still runs."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    _slow_handshake(ctrl, 0.5)
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        queued_enable = asyncio.ensure_future(bridge.enable_resistance())
        await asyncio.sleep(0.05)
        await asyncio.wait_for(bridge.disable_resistance(), timeout=0.3)
        later_enable = asyncio.ensure_future(bridge.enable_resistance())
        await init
        with pytest.raises(RuntimeError, match="turned off"):
            await queued_enable
        await later_enable
        # The WEIGHT OFF past the lock, then the re-init's own (sent though idle), then the
        # later enable.
        assert _motor_writes(log, "ctrl", mark) == [
            "disable_resistance", "disable_resistance", "enable_resistance"
        ]
        assert bridge.state == "ACTIVE_WEIGHT_ON"
    finally:
        await _stop_loop(bridge)


async def test_toggle_off_during_a_reinit_turns_off_and_a_queued_toggle_on_is_refused(monkeypatch):
    """A handle-button toggle pressed while the weight is on means WEIGHT OFF: it goes past the
    re-init's lock too. A toggle that would engage, queued behind a re-init that disengages,
    is refused: it must not engage what the re-init just turned off."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    _slow_handshake(ctrl, 0.5)
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), timeout=0.3) is False
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        queued_toggle = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await init
        with pytest.raises(RuntimeError, match="turned off"):
            await queued_toggle
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert await bridge.toggle_resistance(from_button=True) is True  # asked again: engages
    finally:
        await _stop_loop(bridge)


def _hold_next_disengage(ctrl):
    """Hold the controller's next disable_resistance write until the returned `release` is set
    (a cutoff mid-disengage, holding _cmd_lock); `started` is set once it is in the write."""
    started, release = threading.Event(), threading.Event()
    real_disable = ctrl.disable_resistance

    def held_disable():
        started.set()
        release.wait(5.0)
        ctrl.disable_resistance = real_disable
        real_disable()

    ctrl.disable_resistance = held_disable
    return started, release


@pytest.mark.parametrize("caller", ["app", "button", "button_with_declaration"])
@pytest.mark.parametrize("cutoff", ["weight_off", "set_accessory"])
async def test_press_meant_as_weight_off_never_engages_after_a_cutoff_wins_the_lock(
    monkeypatch, tmp_path, cutoff, caller
):
    """The weight is on; a cutoff holds _cmd_lock in its disengage (weight_off: the watchdog,
    inactivity, bar tilt, uncommanded-engage guard and WebSocket-loss cutoffs all call
    disable_resistance(); set_accessory: an attachment change while on). A toggle pressed
    meanwhile is a WEIGHT OFF: when it gets the lock and finds the weight already off, it must
    not engage it (nor be refused as an engage), only disengage once more."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    if caller == "button_with_declaration":
        bridge._expected_accessory_path = tmp_path / "expected-accessory.json"  # not the device's
        await bridge.set_expected_accessory("ROPE")  # an app's step owes another attachment
    try:
        started, release = _hold_next_disengage(ctrl)
        mark = len(log)
        if cutoff == "weight_off":
            cut = asyncio.ensure_future(bridge.disable_resistance())
        else:
            cut = asyncio.ensure_future(bridge.set_accessory("BAR"))
        try:
            assert await _wait_for(started.is_set)  # the cutoff holds the lock, write in flight
            assert bridge.weight_enabled is True
            press = asyncio.ensure_future(bridge.toggle_resistance(from_button=caller != "app"))
            await asyncio.sleep(0.05)
            assert not press.done()  # waits for the cutoff's lock
        finally:
            release.set()
        await asyncio.wait_for(cut, timeout=2.0)
        assert await asyncio.wait_for(press, timeout=2.0) is False
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert ctrl.telemetry.device_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_press_meant_as_weight_off_goes_past_a_reinit_queued_ahead_of_it(monkeypatch):
    """A cutoff holds _cmd_lock and a re-init is queued ahead of a toggle pressed while the weight
    is on. The re-init takes the lock with the weight already off; the toggle is still a WEIGHT
    OFF, so it goes past the re-init's lock instead of waiting it out and engaging after it."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    _slow_handshake(ctrl, 0.5)
    try:
        started, release = _hold_next_disengage(ctrl)
        mark = len(log)
        cut = asyncio.ensure_future(bridge.disable_resistance())
        try:
            assert await _wait_for(started.is_set)
            init = asyncio.ensure_future(bridge.initialize())  # queued for the lock first
            await asyncio.sleep(0)
            press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
            await asyncio.sleep(0.05)
            assert not press.done()
        finally:
            release.set()
        await asyncio.wait_for(cut, timeout=2.0)
        assert await asyncio.wait_for(press, timeout=0.3) is False
        assert bridge._bring_up_active  # the re-init holds the lock: the press went past it
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        await init
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


async def test_press_meant_as_weight_on_that_finds_the_weight_on_turns_it_off():
    """The reverse race keeps its behaviour: a press made while the weight was off, queued behind
    a command that engaged it, toggles it off (never a second engage)."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge._cmd_lock.acquire()
    try:
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)
        assert not press.done()
        await bridge._enable_resistance_unlocked()  # e.g. the app's enable_weight held the lock
    finally:
        bridge._cmd_lock.release()
    assert await press is False
    assert bridge.weight_enabled is False
    assert bridge.state == "IDLE_WEIGHT_OFF"


@pytest.mark.parametrize("engage", ["enable", "toggle", "button"])
@pytest.mark.parametrize("off", ["cutoff", "failsafe", "automatic"])
async def test_an_engage_queued_behind_a_cutoff_does_not_engage_after_it(monkeypatch, off, engage):
    """An enable is in flight (it holds _cmd_lock), a disengage nobody asked for waits behind it
    (a telemetry-loop cutoff, the loop's fail-safe, or the automatic one when the kiosk's
    WebSocket goes away), and another engage waits behind that. It is refused, not sent right
    after the cutoff."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    cut = asked = None
    try:
        mark = len(log)
        await bridge._cmd_lock.acquire()
        try:
            if off == "automatic":
                cut = asyncio.ensure_future(bridge.disengage_automatically())
            else:
                bridge._dispatch_loop_stop(
                    "Test cutoff", time.monotonic(), report_off=off == "cutoff"
                )
                cut = bridge._loop_stop_task
            await asyncio.sleep(0)
            # Asked for while the weight still reads off (the enable in flight has not reported
            # yet), so a toggle is meant as WEIGHT ON.
            bridge.weight_enabled = False
            ctrl.telemetry.device_enabled = False
            asked = asyncio.ensure_future(
                bridge.enable_resistance()
                if engage == "enable"
                else bridge.toggle_resistance(from_button=engage == "button")
            )
            await asyncio.sleep(0)
            assert not cut.done() and not asked.done()
        finally:
            bridge._cmd_lock.release()
        with pytest.raises(RuntimeError, match="turned off .* while this enable waited"):
            await asyncio.wait_for(asked, timeout=2.0)
        await asyncio.wait_for(cut, timeout=2.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False

        await bridge.enable_resistance()  # asked for after the cutoff: engages as before
        assert bridge.weight_enabled is True
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "enable_resistance"]
    finally:
        for task in (cut, asked):
            if task is not None:
                await _finish_task(task)
        await _stop_loop(bridge)


@pytest.mark.parametrize("by_daemon", [True, False])
async def test_an_engage_asked_for_during_an_off_past_an_idle_reinit(monkeypatch, by_daemon):
    """The weight is off and a re-init holds the lock, so a disengage goes past it. An enable asked
    for while that write runs waits for the re-init. After the automatic disengage (the kiosk's
    connection went away) it is refused; after a WEIGHT OFF someone asked for, the newer engage
    stands, as on main."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    _slow_handshake(ctrl, 0.5)
    writing, release = _slow_first_disable(ctrl)
    tasks: list = []
    try:
        mark = len(log)
        tasks.append(asyncio.ensure_future(bridge.initialize()))
        assert await _wait_for(bridge._can_preempt_bring_up)
        off = bridge.disengage_automatically if by_daemon else bridge.disable_resistance
        tasks.append(asyncio.ensure_future(off()))
        assert await _wait_for(writing.is_set)
        tasks.append(asyncio.ensure_future(bridge.enable_resistance()))
        await asyncio.sleep(0.05)
        assert not tasks[2].done()
        release.set()
        await asyncio.wait_for(asyncio.gather(*tasks[:2]), timeout=3.0)
        if by_daemon:
            with pytest.raises(RuntimeError, match="turned off .* while this enable waited"):
                await asyncio.wait_for(tasks[2], timeout=2.0)
            assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
            assert bridge.state == "IDLE_WEIGHT_OFF"
        else:
            await asyncio.wait_for(tasks[2], timeout=2.0)
            assert bridge.state == "ACTIVE_WEIGHT_ON"
    finally:
        release.set()
        for task in tasks:
            await _finish_task(task)
        await _stop_loop(bridge)


async def test_an_engage_queued_behind_a_failsafe_stop_that_needs_no_write_is_refused(monkeypatch):
    """A WEIGHT OFF someone asked for runs first, so the fail-safe's stop queued behind it leaves
    its own write out (that one was just sent). The engage behind it is refused all the same."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    tasks: list = []
    try:
        mark = len(log)
        await bridge._cmd_lock.acquire()
        try:
            tasks.append(asyncio.ensure_future(bridge.disable_resistance()))
            tasks.append(
                asyncio.ensure_future(bridge.disable_resistance(report_off=False, by_daemon=True))
            )
            tasks.append(asyncio.ensure_future(bridge.enable_resistance()))
            await asyncio.sleep(0)
        finally:
            bridge._cmd_lock.release()
        with pytest.raises(RuntimeError, match="turned off .* while this enable waited"):
            await asyncio.wait_for(tasks[2], timeout=2.0)
        await asyncio.wait_for(asyncio.gather(*tasks[:2]), timeout=2.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
    finally:
        for task in tasks:
            await _finish_task(task)
        await _stop_loop(bridge)


async def test_an_engage_asked_for_while_a_cutoff_is_being_sent_does_not_engage(monkeypatch):
    """The cutoff's write is already running when the enable is asked for: refused too."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    writing, release = _slow_first_disable(ctrl)
    asked = None
    try:
        mark = len(log)
        bridge._dispatch_loop_stop("Test cutoff", time.monotonic())
        assert await _wait_for(writing.is_set)
        asked = asyncio.ensure_future(bridge.enable_resistance())
        await asyncio.sleep(0.05)
        assert not asked.done()
        release.set()
        with pytest.raises(RuntimeError, match="turned off .* while this enable waited"):
            await asyncio.wait_for(asked, timeout=2.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        release.set()
        if asked is not None:
            await _finish_task(asked)
        await _stop_loop(bridge)


async def test_failed_weight_off_during_a_reinit_keeps_fault(monkeypatch):
    """A WEIGHT OFF sent past the re-init's lock whose write fails leaves the weight possibly on:
    the re-init then ends in FAULT, not IDLE_WEIGHT_OFF."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    _slow_handshake(ctrl, 0.5)
    real_disable = ctrl.disable_resistance

    def disable_eio_once():
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")

    try:
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await asyncio.wait_for(bridge.disable_resistance(), timeout=0.3)
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
            await init
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_reinit_whose_confirmation_failed_stays_in_fault_while_a_weight_off_drains(
    monkeypatch,
):
    """When the re-init's own confirmation fails, the bridge is in FAULT from then on, also while
    the bring-up waits for a WEIGHT OFF that went past its lock: not IDLE_WEIGHT_OFF with the
    weight counted on, which /health would show as idle and the uncommanded-engage guard would
    take for a commanded engagement."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    ctrl.disable_takes_effect = False  # the re-init's confirmation fails
    real_disable = ctrl.disable_resistance
    calls = [0]
    slow_off_sent = threading.Event()
    release = threading.Event()

    def disable():
        calls[0] += 1
        if calls[0] == 2:  # the WEIGHT OFF sent during the re-init: still writing at the drain
            slow_off_sent.set()
            release.wait(3.0)
        real_disable()

    ctrl.disable_resistance = disable
    real_finish = bridge._bring_up_finish
    finished = asyncio.Event()

    async def finish_then_mark(*args, **kwargs):
        await real_finish(*args, **kwargs)
        finished.set()

    bridge._bring_up_finish = finish_then_mark
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(lambda: calls[0] == 1)  # its disengage is out; confirmation waits
        off = asyncio.ensure_future(bridge.disable_resistance())
        assert await _wait_for(slow_off_sent.is_set)
        await asyncio.wait_for(finished.wait(), timeout=3.0)
        await asyncio.sleep(0.05)  # the bring-up is now waiting for the WEIGHT OFF
        assert not init.done() and not off.done()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        release.set()
        await off
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
            await init
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_latch_on_during_an_idle_reinit_is_disengaged_by_the_guard(monkeypatch):
    """A re-init of an idle link whose latch reads off doesn't own the disengage (on a writable
    link it sends its own only after the handshake). If the board latches on during its handshake (e.g. a handle button the firmware handles), the
    uncommanded-engage guard must not wait for the bring-up to end: it disengages within its
    grace time, as outside a bring-up."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    real_bring_up = ctrl.bring_up

    def bring_up_while_the_latch_comes_on():
        real_bring_up()
        ctrl._new_sample(device_enabled=True)
        time.sleep(2.0)  # swolectl's handshake steps can wait up to 3 s each

    ctrl.bring_up = bring_up_while_the_latch_comes_on
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and ctrl.telemetry.device_enabled is False
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(
            lambda: "disable_resistance" in _motor_writes(log, "ctrl", mark), timeout=1.5
        ), "the guard waited for the bring-up"
        assert not init.done()  # still in the handshake
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        await init
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_guard_is_back_on_after_a_possibly_on_bring_up_whose_handshake_failed(monkeypatch):
    """A bring-up that may find the weight on leaves the latch to its own disengage. If its
    handshake fails before that disengage is sent, the guard must not stay stood down: in FAULT
    it disengages the latch that still reads on."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    bridge._last_enable_cmd_ts = 0.0  # the enable was long ago: no settle time hides the guard

    def handshake_fails():
        raise RuntimeError("bring-up handshake timed out")

    ctrl.bring_up = handshake_fails
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        mark = len(log)
        with pytest.raises(RuntimeError, match="handshake timed out"):
            await bridge.initialize()
        assert bridge.state == "FAULT" and ctrl.telemetry.device_enabled is True
        bridge.update_heartbeat()
        assert await _wait_for(
            lambda: "disable_resistance" in _motor_writes(log, "ctrl", mark), timeout=3.0
        ), "the guard stayed stood down after the failed bring-up"
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
    finally:
        await _stop_loop(bridge)


async def test_guard_watches_the_arm_queries_after_a_confirmed_bring_up_disengage(monkeypatch):
    """Once a possibly-on bring-up has confirmed its disengage, the latch is the guard's again for
    the rest of the bring-up: a latch that comes on during the arm-sensor queries is disengaged
    before the bring-up ends."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    bridge._last_enable_cmd_ts = 0.0
    calls = [0]

    def slow_send_raw(*_args, **_kwargs):  # the first arm query: the board latches on meanwhile
        calls[0] += 1
        if calls[0] == 1:
            ctrl._new_sample(device_enabled=True)
            time.sleep(1.5)

    ctrl.send_raw = slow_send_raw
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(
            lambda: _motor_writes(log, "ctrl", mark).count("disable_resistance") >= 2, timeout=1.4
        ), "the guard waited for the bring-up to end"
        assert not init.done()  # still in the arm queries
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        await init
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["confirms_off", "latch_stays_on"])
async def test_reinit_from_weight_on_raises_no_uncommanded_engage_alarm(monkeypatch, board):
    """A re-init that starts with the weight on reads FAULT while its handshake runs, with the
    board still reporting the latch on. That is the engagement the lifter had: no
    UNCOMMANDED_HARDWARE_ENGAGE (and no extra disengage) while the bring-up disengages and
    confirms it itself. If the latch is still on after a failed bring-up, the guard does fire."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    bridge._last_enable_cmd_ts = 0.0  # the enable was long ago: no settle time hides the guard
    if board == "latch_stays_on":
        ctrl.disable_takes_effect = False
    _slow_handshake(ctrl, 1.0)  # longer than the guard's 0.5 s grace
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        mark = len(log)
        if board == "confirms_off":
            await bridge.initialize()
        else:
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await bridge.initialize()
        assert not any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]  # only its own
        if board == "confirms_off":
            assert bridge.state == "IDLE_WEIGHT_OFF"
            return
        # After the bring-up, a latch that stays on in FAULT is the guard's again.
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        bridge.update_heartbeat()
        assert await _wait_for(
            lambda: any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events),
            timeout=3.0,
        ), "the guard did not fire after the failed bring-up"
        assert await _wait_for(lambda: _motor_writes(log, "ctrl", mark).count("disable_resistance") >= 2)
    finally:
        await _stop_loop(bridge)


def _held_handshake(ctrl, fails: bool = False):
    """Make the fake's bring_up() stay in its handshake until the test sets `release` (then
    raise, if `fails`). Returns the threading Events (entered, release)."""
    entered, release = threading.Event(), threading.Event()
    real_bring_up = ctrl.bring_up

    def bring_up():
        real_bring_up()
        entered.set()
        if not release.wait(10.0):
            raise RuntimeError("test never released the handshake")
        if fails:
            raise RuntimeError("bring-up handshake timed out")

    ctrl.bring_up = bring_up
    return entered, release


async def _settle(task) -> None:
    """Test cleanup: wait for `task` and retrieve its outcome, so nothing is logged as unhandled."""
    await asyncio.wait({task}, timeout=5.0)
    if task.done() and not task.cancelled():
        task.exception()


async def test_a_reinit_that_fails_after_a_failed_weight_off_counts_the_weight_on(monkeypatch):
    """A re-init of an idle link with the weight off (no disengage of its own) whose handshake
    fails after a WEIGHT OFF sent meanwhile failed (the board had latched on by itself) counts the
    weight on, even with no latch reading left: as the bring-up's success path does."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the test acts
    await bridge.initialize()
    assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    entered, release = _held_handshake(ctrl, fails=True)
    init = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(entered.is_set)
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself

        def disable_eio():
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.disable_resistance = disable_eio
        with pytest.raises(OSError):
            await asyncio.wait_for(bridge.disable_resistance(), 1.0)  # WEIGHT OFF, past the lock
        with ctrl._sample_lock:  # and the board gives no reading
            ctrl.sends_samples = False
            ctrl.telemetry = None
        release.set()
        with pytest.raises(RuntimeError, match="handshake timed out"):
            await init
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        release.set()
        await _settle(init)
        await _stop_loop(bridge)


async def test_a_failed_bring_up_from_stock_with_no_latch_reading_keeps_the_weight_off(monkeypatch):
    """A Switch to Custom bring-up (from STOCK_MODE, weight recorded off) whose handshake fails
    with no latch reading leaves the weight recorded off, as before: only a bring-up that started
    with the weight counted on, or a WEIGHT OFF that failed, or a latch reading on, counts it on.
    Otherwise every failed bring-up from Stock would block Switch to Stock until a WEIGHT OFF
    write got through, also on a link whose writes fail."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    fresh = LinkFakeController("fresh", log)

    def handshake_fails():
        raise RuntimeError("bring-up handshake timed out")

    fresh.bring_up = handshake_fails
    with fresh._sample_lock:
        fresh.sends_samples = False
        fresh.telemetry = None
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=ctrl,
        controller_factory=lambda _port: fresh,
    )
    await bridge.initialize()
    try:
        await bridge.release_port()
        assert bridge.state == "STOCK_MODE" and bridge.weight_enabled is False
        with pytest.raises(RuntimeError, match="handshake timed out"):
            await bridge.initialize()
        assert bridge.state == "FAULT" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_a_reinit_that_fails_unconfirmed_counts_the_weight_on_after_a_weight_off(monkeypatch):
    """A re-init from weight on that fails before its own disengage is confirmed still counts the
    weight on (FAULT, weight_enabled True), even when a WEIGHT OFF sent during the handshake
    cleared weight_enabled as its write returned and the board then gives no reading: a
    returned write is no latch reading."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    entered, release = _held_handshake(ctrl, fails=True)
    init = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(entered.is_set)
        await asyncio.wait_for(bridge.disable_resistance(), 1.0)  # WEIGHT OFF, past the lock
        assert bridge.weight_enabled is False  # its write returned
        with ctrl._sample_lock:  # and the board gives no reading
            ctrl.sends_samples = False
            ctrl.telemetry = None
        release.set()
        with pytest.raises(RuntimeError, match="handshake timed out"):
            await init
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        release.set()
        await _settle(init)
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["latch_stays_on", "latch_drops"])
async def test_a_weight_off_during_a_reinit_from_weight_on_hands_the_latch_back_to_the_guard(
    monkeypatch, board
):
    """A re-init from ACTIVE_WEIGHT_ON leaves the lifter's latch to its own disengage. A WEIGHT
    OFF during its handshake ends that engagement as a commanded one: if the latch still reads
    on after it, the guard retries the disengage within its grace time instead of waiting for
    the handshake to end. If the board drops the latch, nothing more happens (no false alarm).
    The handshake is held open until the test has checked the guard."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    bridge._last_enable_cmd_ts = 0.0  # the enable was long ago: no settle time hides the guard
    if board == "latch_stays_on":
        ctrl.disable_takes_effect = False
    entered, release = _held_handshake(ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))

    def alarms():
        return [e for e in events if e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE"]

    mark = len(log)
    init = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(entered.is_set)
        await asyncio.sleep(0.7)  # past the guard's grace: it leaves the latch to the bring-up
        assert _motor_writes(log, "ctrl", mark) == [] and not alarms()
        await asyncio.wait_for(bridge.disable_resistance(), 1.0)  # WEIGHT OFF, past the lock
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        if board == "latch_stays_on":
            assert await _wait_for(
                lambda: _motor_writes(log, "ctrl", mark).count("disable_resistance") >= 2,
                timeout=3.0,
            ), "the guard stayed stood down after the WEIGHT OFF"
            assert not init.done()  # still in the handshake
            assert alarms()
            release.set()
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await init
            return
        await asyncio.sleep(1.0)  # well past the guard's grace
        assert not init.done()  # still in the handshake
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        release.set()
        await init
        assert not alarms()
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        release.set()
        await _settle(init)
        await _stop_loop(bridge)


@pytest.mark.parametrize("start", ["recorded_off", "fault"])
async def test_guard_keeps_watching_an_uncommanded_latch_during_a_reinit_handshake(
    monkeypatch, start
):
    """Only an engagement the daemon commanded is left to a bring-up's own disengage. A latch
    that was already uncommanded when the re-init started (on while the daemon recorded the
    weight off, or still on in FAULT) stays the guard's during the handshake: it disengages it
    within its grace time instead of waiting for the bring-up's disengage after the handshake."""
    if start == "fault":
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
        bridge._last_enable_cmd_ts = 0.0  # the enable was long ago: no settle time hides the guard
    else:
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
        monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
        log = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
        )
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
    _slow_handshake(ctrl, 2.5)  # much longer than the guard's 0.5 s grace
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(
            lambda: "disable_resistance" in _motor_writes(log, "ctrl", mark), timeout=2.0
        ), "the guard stood down for the handshake"
        assert not init.done()  # still in the handshake
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        await init
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("press", ["attachment_declared", "no_declaration", "handshake_fails"])
async def test_reinit_that_finds_the_latch_on_counts_the_weight_on_from_its_start(
    monkeypatch, press
):
    """A re-init of a link the daemon recorded as off, whose board reads its latch on, counts the
    weight as on (weight_enabled True, FAULT) from before its first await until it has confirmed
    off. A handle-button press during its handshake is then a WEIGHT OFF, sent at once, even while
    an app's declared attachment would refuse an engage. A failed handshake leaves the weight
    counted as on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the press and re-init act
    await bridge.initialize()
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        if press == "handshake_fails":
            def handshake_fails():
                raise RuntimeError("bring-up handshake timed out")

            ctrl.bring_up = handshake_fails
            with pytest.raises(RuntimeError, match="handshake timed out"):
                await bridge.initialize()
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
            return
        if press == "attachment_declared":
            bridge.expected_accessory = "BAR"  # an app's next step; the active one is HANDLES
        _slow_handshake(ctrl, 1.0)
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        assert not init.done()  # in the handshake
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 0.5) is False
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert not init.done()
        await init
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("case", ["second_press_in_bring_up", "handshake_fails_after_a_press", "fault"])
async def test_a_press_while_fault_and_the_latch_reads_on_is_a_weight_off(monkeypatch, case):
    """A WEIGHT OFF whose write returned clears weight_enabled, but the board may still read its
    latch on. In FAULT (where enables are refused anyway) a handle-button press is then still a
    WEIGHT OFF, sent at once during a bring-up, even with an app's declared attachment pending:
    not an engage request. A bring-up that fails with the latch still on counts the weight as on,
    even after such a write."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    if case == "fault":
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    else:
        log = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
        )
        await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the presses act
    ctrl.disable_takes_effect = False  # the board keeps reading its latch on
    bridge.expected_accessory = "BAR"  # an app's next step; the active one is HANDLES
    try:
        if case == "fault":
            await bridge.disable_resistance()  # its write returned: weight_enabled False
            assert bridge.state == "FAULT" and bridge.weight_enabled is False
            mark = len(log)
            assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 0.5) is False
            assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
            return
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        real_bring_up = ctrl.bring_up
        release = threading.Event()

        def blocking_bring_up():
            real_bring_up()
            release.wait(3.0)
            if case == "handshake_fails_after_a_press":
                raise RuntimeError("bring-up handshake timed out")

        ctrl.bring_up = blocking_bring_up
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 0.5) is False
        assert bridge.weight_enabled is False  # its write returned; the latch still reads on
        if case == "second_press_in_bring_up":
            assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 0.5) is False
            assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"] * 2
            release.set()
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await init
        else:
            release.set()
            with pytest.raises(RuntimeError, match="handshake timed out"):
                await init
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
    finally:
        await _stop_loop(bridge)


async def test_weight_off_during_a_reinit_from_weight_on_does_not_publish_idle(monkeypatch):
    """A WEIGHT OFF that goes past the lock of a re-init that started with the weight on returns
    as soon as its write did. The board may still report the latch on: until the re-init has
    confirmed off itself, the bridge must not read IDLE_WEIGHT_OFF."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    ctrl.disable_takes_effect = False  # the latch stays on
    real_bring_up = ctrl.bring_up
    in_handshake = threading.Event()
    release = threading.Event()

    def blocking_bring_up():
        real_bring_up()
        in_handshake.set()
        release.wait(3.0)

    ctrl.bring_up = blocking_bring_up
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_handshake.is_set)
        await asyncio.wait_for(bridge.disable_resistance(), timeout=0.5)  # returned at once
        assert not init.done()  # the handshake is still blocked
        assert ctrl.telemetry.device_enabled is True
        assert bridge.state == "FAULT"  # not IDLE_WEIGHT_OFF on a write that returned
        release.set()
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
            await init
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


@pytest.mark.parametrize("case", ["off_fails_during_finish", "off_pending_after_weight_on"])
async def test_reinit_publishes_idle_only_after_the_weight_offs_drain(monkeypatch, case):
    """IDLE_WEIGHT_OFF is published at the end of a bring-up, not while it still waits for the
    WEIGHT OFFs sent past its lock. A WEIGHT OFF that failed during the arm-sensor queries keeps
    FAULT, and a re-init that started with the weight possibly on reads FAULT until the drain
    and the checks after it are done. A WEIGHT OFF still writing at the drain returns right
    before the commit, with no newer sample: the commit fails closed (round 18; nothing waits for
    a sample under _cmd_lock), and the next re-init confirms the board off."""
    if case == "off_fails_during_finish":
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
        log: list = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
        )
        await bridge.initialize()  # idle, weight off
    else:
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    real_disable = ctrl.disable_resistance
    in_poll = threading.Event()
    go_on = threading.Event()
    release_off = threading.Event()

    def send_raw(*_args, **_kwargs):  # the arm-sensor queries in _bring_up_finish()
        if not in_poll.is_set():
            in_poll.set()
            go_on.wait(3.0)

    def disable_eio():
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def slow_disable():  # still writing when the bring-up reaches the drain
        ctrl.disable_resistance = real_disable
        release_off.wait(3.0)
        real_disable()
        with ctrl._sample_lock:
            ctrl.sends_samples = False  # no sample after it before the commit

    ctrl.send_raw = send_raw
    states_at_drain: list = []
    real_drain = bridge._end_bring_up_offs

    async def record_then_drain():
        states_at_drain.append(bridge.state)
        return await real_drain()

    bridge._end_bring_up_offs = record_then_drain
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_poll.is_set)
        if case == "off_fails_during_finish":
            ctrl.disable_resistance = disable_eio
            with pytest.raises(OSError):
                await bridge.disable_resistance()
            assert bridge.state == "FAULT"
            go_on.set()
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await init
            assert states_at_drain == ["FAULT"]
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
        else:
            ctrl.disable_resistance = slow_disable
            off = asyncio.ensure_future(bridge.disable_resistance())
            await asyncio.sleep(0.05)
            go_on.set()
            assert await _wait_for(lambda: states_at_drain)
            await asyncio.sleep(0.05)
            assert not init.done()  # waiting for the WEIGHT OFF
            assert states_at_drain == ["FAULT"] and bridge.state == "FAULT"
            release_off.set()
            await off
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await init
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
            ctrl.resume_samples()
            await bridge.initialize()  # its own disengage, confirmed by samples after it
            assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        go_on.set()
        release_off.set()
        await _stop_loop(bridge)


async def test_cancelled_bring_up_keeps_the_lock_until_the_handshake_thread_returns(monkeypatch):
    """swolectl's bring_up() runs in a worker thread that cancelling can't stop. A bring-up
    cancelled during its handshake keeps _cmd_lock until that thread has returned, so the next
    bring-up on the same controller can't interleave with it, and ends in FAULT."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    real_bring_up = ctrl.bring_up
    in_handshake = threading.Event()
    release = threading.Event()
    handshake_done = threading.Event()

    def blocking_bring_up():
        real_bring_up()
        in_handshake.set()
        release.wait(3.0)
        handshake_done.set()

    ctrl.bring_up = blocking_bring_up
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_handshake.is_set)
        init.cancel()
        await asyncio.sleep(0.1)
        assert not init.done()  # still waiting for the handshake thread
        assert bridge._cmd_lock.locked()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await init
        assert handshake_done.is_set()  # the lock was only released after the thread returned
        assert not bridge._cmd_lock.locked()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_cancelled_bring_up_keeps_the_lock_until_its_own_disengage_write_returns(
    monkeypatch,
):
    """The bring-up's own disengage runs in a worker thread too. Cancelled while that write is
    in flight, the bring-up keeps _cmd_lock until the write has returned, then ends in FAULT
    with the weight counted as possibly on."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    real_disable = ctrl.disable_resistance
    in_write = threading.Event()
    release = threading.Event()
    write_done = threading.Event()

    def blocking_disable():
        in_write.set()
        release.wait(3.0)
        real_disable()
        write_done.set()

    ctrl.disable_resistance = blocking_disable
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_write.is_set)
        init.cancel()
        await asyncio.sleep(0.1)
        assert not init.done()  # still waiting for the write
        assert bridge._cmd_lock.locked()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await init
        assert write_done.is_set()  # the lock was only released after the write returned
        assert not bridge._cmd_lock.locked()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_cancelled_bring_up_keeps_the_lock_until_its_arm_sensor_write_returns(monkeypatch):
    """The arm-sensor queries that finish a bring-up are worker-thread writes too. Cancelled
    while one is in flight, the bring-up keeps _cmd_lock until it returns, sends no further
    query, and ends in FAULT."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    calls = [0]
    in_write = threading.Event()
    release = threading.Event()
    write_done = threading.Event()

    def blocking_send_raw(*_args, **_kwargs):
        calls[0] += 1
        if calls[0] == 1:
            in_write.set()
            release.wait(3.0)
            write_done.set()

    ctrl.send_raw = blocking_send_raw
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_write.is_set)
        init.cancel()
        await asyncio.sleep(0.1)
        assert not init.done()  # still waiting for the write
        assert bridge._cmd_lock.locked()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await init
        assert write_done.is_set()  # the lock was only released after the write returned
        assert not bridge._cmd_lock.locked()
        assert calls[0] == 1  # no further arm query after the cancellation
        assert bridge.state == "FAULT"
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_cancelled_bring_up_waits_for_its_weight_off_and_stays_in_fault(monkeypatch):
    """A bring-up cancelled while it waits for a WEIGHT OFF that went past its lock (e.g. daemon
    shutdown) keeps _cmd_lock until that write has finished and its result is recorded, then
    ends in FAULT with the weight counted as possibly on, not IDLE_WEIGHT_OFF."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    _slow_handshake(ctrl, 0.3)
    real_disable = ctrl.disable_resistance
    calls = [0]
    release = threading.Event()
    write_done = threading.Event()

    def disable():
        calls[0] += 1
        if calls[0] == 1:  # the WEIGHT OFF sent during the handshake: still writing at the drain
            release.wait(3.0)
            real_disable()
            write_done.set()
        else:
            real_disable()

    ctrl.disable_resistance = disable
    real_finish = bridge._bring_up_finish
    finished = asyncio.Event()

    async def finish_then_mark(*args, **kwargs):
        await real_finish(*args, **kwargs)
        finished.set()

    bridge._bring_up_finish = finish_then_mark
    try:
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)  # inside the handshake
        off = asyncio.ensure_future(bridge.disable_resistance())
        assert await _wait_for(lambda: calls[0] == 1)
        await asyncio.wait_for(finished.wait(), timeout=3.0)  # now draining the WEIGHT OFF
        init.cancel()
        await asyncio.sleep(0.1)
        assert not init.done()  # still waiting for the write
        assert bridge._cmd_lock.locked()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await init
        assert write_done.is_set()  # the lock was only released after the write
        assert not bridge._cmd_lock.locked()
        await off  # the WEIGHT OFF itself completed normally
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_reinit_that_finds_the_link_lost_after_the_lock_reconnects(monkeypatch):
    """Link loss declared while re-init waited for _cmd_lock: reconnect (new link, disengage
    first) instead of bringing up the dead handle."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    fresh = LinkFakeController("fresh", log)
    bridge._controller_factory = lambda port: fresh
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        await bridge._cmd_lock.acquire()
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.05)
        ctrl.break_link()
        assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))
        bridge._cmd_lock.release()
        await init
        assert ctrl.closed is True
        assert bridge._controller is fresh
        assert [what for name, what in log if name == "fresh"][:2] == ["bring_up", "disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        if bridge._cmd_lock.locked():
            bridge._cmd_lock.release()
        await _stop_loop(bridge)


async def test_read_only_reinit_from_fault_does_not_claim_a_disengage(monkeypatch, caplog):
    """A read-only daemon can't send a disengage (swolectl refuses it) nor enable. As on the
    reconnect path, re-init proceeds without one and says so; enables stay refused by swolectl."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    try:
        # e.g. the board latched on by itself and the guard's disengage was refused
        with pytest.raises(RuntimeError):
            await bridge.disable_resistance()
        assert bridge.state == "FAULT"
        mark = len(log)
        caplog.clear()
        with caplog.at_level("WARNING", logger="tonal-daemon"):
            await bridge.initialize()
        assert log[mark:] == [("ctrl", "bring_up")]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert any("read-only: no disengage sent" in r.getMessage() for r in caplog.records)
        assert not any("resistance off" in r.getMessage() for r in caplog.records)
    finally:
        await _stop_loop(bridge)


async def test_read_only_reinit_with_the_latch_on_does_not_report_off(monkeypatch):
    """A read-only daemon sends no disengage, so "not checked" must not read as "confirmed off":
    with the board's latch on, re-init keeps FAULT with the weight counted as possibly on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    try:
        ctrl._new_sample(device_enabled=True)  # e.g. a handle button the firmware handles itself
        with pytest.raises(RuntimeError):
            await bridge.disable_resistance()
        assert bridge.state == "FAULT"
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError, match="read-only"):
            await bridge.initialize()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        # Once the board's own latch reads off, re-init reports off again.
        ctrl._new_sample(device_enabled=False)
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_idle_reinit_right_after_a_weight_off_faults_until_a_newer_sample(monkeypatch):
    """A WEIGHT OFF write returns while the bridge is idle; no frame arrives after it, so the
    write record is unconfirmed (the newest sample is the one retained at its completion, and it
    reads off, but nothing places it after the write). An idle re-init then starts and sends its
    own disengage; with no frame after it, the board never confirms it: FAULT with the weight
    counted as possibly on, never IDLE_WEIGHT_OFF. Once frames arrive again, the next re-init (from FAULT: it disengages and
    waits for the board) succeeds."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
    )
    await bridge.initialize()
    try:
        assert await _wait_for(bridge._board_disengage_confirmed)
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        ctrl.sends_samples = False  # no frame arrives after the WEIGHT OFF
        await asyncio.sleep(0.05)
        await bridge.disable_resistance()  # its write returns: unconfirmed until a newer sample
        assert not bridge._latest_disengage_write_confirmed()
        assert bridge._read_only_latch_off()  # the retained sample reads off
        mark = len(log)
        with pytest.raises(
            motor_bridge_mod.DisengageNotConfirmedError, match="did not confirm resistance off"
        ):
            await bridge.initialize()
        assert ("ctrl", "disable_resistance") in log[mark:]  # its own, sent though idle
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        ctrl.sends_samples = True  # frames again
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        ctrl.sends_samples = True
        await _stop_loop(bridge)


@pytest.mark.parametrize("link", ["read_only", "writable", "writable_guard_queued"])
async def test_idle_reinit_whose_latch_turns_on_meanwhile_does_not_report_off(monkeypatch, link):
    """An idle re-init starts with the board's latch reading off. On a writable link it still
    sends a disengage (a redundant one is harmless), right after the handshake; read-only, it
    sends nothing. The latch turns on during the arm-sensor queries after that (e.g. a
    firmware-handled button): the commit rechecks the newest sample and keeps FAULT with the
    weight counted as possibly on, never IDLE_WEIGHT_OFF. On a writable link the
    uncommanded-engage guard's stop may still be queued then (not yet a write on record), so the
    latch check applies on every link. An idle re-init whose latch stays off still succeeds.
    writable_guard_queued: the guard's stop is queued as the latch turns on; the re-init still
    fails closed, and the stop then sends its WEIGHT OFF once the lock is free, with the bridge
    staying in FAULT."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)  # the guard waits
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    if link == "read_only":
        cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    try:
        ctrl._new_sample(device_enabled=False)
        assert await _wait_for(lambda: bridge.state == "IDLE_WEIGHT_OFF")
        assert bridge.weight_enabled is False
        if link != "read_only":
            assert await _wait_for(bridge._board_disengage_confirmed)
            mark = len(log)
            await bridge.initialize()  # idle, latch off throughout: succeeds
            assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
            assert log[mark:].count(("ctrl", "disable_resistance")) == 1  # sent anyway
        real_finish = bridge._bring_up_finish

        async def latch_turns_on_during_the_arm_queries(*args, **kwargs):
            ctrl._new_sample(device_enabled=True)
            await real_finish(*args, **kwargs)
            if link == "writable_guard_queued":
                # The guard sees the latch on: its stop is a task, not yet a write on record.
                bridge._dispatch_loop_stop(
                    "Uncommanded-engage guard", time.monotonic(), escalates=False
                )

        monkeypatch.setattr(bridge, "_bring_up_finish", latch_turns_on_during_the_arm_queries)
        mark = len(log)
        with pytest.raises(
            motor_bridge_mod.DisengageNotConfirmedError, match="latch not reported off"
        ) as raised:
            await bridge.initialize()
        assert ("read-only" in str(raised.value)) is (link == "read_only")
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        own = 0 if link == "read_only" else 1  # the re-init's, before the latch turned on
        assert log[mark:].count(("ctrl", "disable_resistance")) == own
        if link == "writable_guard_queued":
            await bridge._settle_loop_stop()
            assert log[mark:].count(("ctrl", "disable_resistance")) == 2  # the guard's too
            assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


async def test_read_only_reconnect_with_the_latch_on_does_not_report_off(monkeypatch):
    """Same on the reconnect path: the link is restored (no retry loop) but stays in FAULT with
    the weight counted as possibly on while the board's latch reads on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log, latch_on=True)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    second.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=first, controller_factory=lambda port: second)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: any(e.get("type") == "motor_link" for e in events))
        restored = [e for e in events if e.get("type") == "motor_link"]
        assert [(e["status"], e["disengaged"]) for e in restored] == [("restored", False)]
        assert bridge._link_lost is False
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_read_only_initialize_during_an_outage_with_the_latch_on_reports_not_confirmed(
    monkeypatch,
):
    """initialize() during an outage (e.g. Switch to Custom Mode while reconnecting) reconnects
    itself. On a read-only daemon whose new link reports the latch on, that reconnect keeps the
    link but stays in FAULT: initialize() must not report success for it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)  # loop won't retry
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log, latch_on=True)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    second.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=first, controller_factory=lambda port: second)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: bridge._link_lost), "link loss was not detected"
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError, match="read-only"):
            await bridge.initialize()
        assert bridge._controller is second and second.closed is False  # link kept
        assert bridge._link_lost is False
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        mark = len(events)
        assert await _wait_for(
            lambda: any(
                e.get("type") == "telemetry" and not e.get("link_lost") for e in events[mark:]
            )
        ), "telemetry did not resume on the kept link"
    finally:
        await _stop_loop(bridge)


# --- Every fresh open disengages first: startup and Stock -> Custom (tonal-dsx.55 follow-up) --------


async def test_startup_with_the_latch_on_disengages_and_confirms_first(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)  # e.g. left on by a daemon that crashed
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    assert bridge.state == "DISCONNECTED"
    await bridge.initialize()
    try:
        assert _motor_writes(log, "ctrl")[:1] == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["confirms_off", "latch_stays_on"])
async def test_stock_to_custom_disengages_first_on_the_new_link(monkeypatch, board):
    """release_port() hands the board to the Stock app, which may leave resistance on (and
    release_port() reports the weight off once its own disengage write returned, which confirms
    nothing). The next open must disengage and confirm before reporting IDLE_WEIGHT_OFF."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("first", log)
    after_stock = LinkFakeController("after_stock", log, latch_on=True)  # Stock left the weight on
    if board == "latch_stays_on":
        after_stock.disable_takes_effect = False
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: after_stock,
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        await bridge.release_port()
        assert bridge.state == "STOCK_MODE" and bridge.weight_enabled is False
        ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
        switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
        proc = MagicMock()
        proc.returncode = 0
        proc.communicate = AsyncMock(return_value=(b"", b""))
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=proc)
        ) as launch:
            res = await switcher.switch_to_custom()
        assert _motor_writes(log, "after_stock")[:1] == ["disable_resistance"]
        assert launch.call_count == 1  # the kiosk is put back on screen either way
        if board == "confirms_off":
            assert res["status"] == "success"
            assert bridge.state == "IDLE_WEIGHT_OFF"
            assert bridge.weight_enabled is False
            return
        assert res["status"] == "error" and "resistance off" in res["message"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        assert "enable_resistance" not in _motor_writes(log, "after_stock")
        # The link is up: telemetry flows and WEIGHT OFF still works
        mark = len(events)
        assert await _wait_for(lambda: any(e.get("type") == "telemetry" for e in events[mark:]))
        await bridge.disable_resistance()
        assert bridge.state == "FAULT"  # a plain disable doesn't clear FAULT; re-init does
        # Once the board does report off, re-init clears FAULT the safe way.
        after_stock.disable_takes_effect = True
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


def test_startup_confirm_failure_keeps_the_daemon_up_in_fault(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)
    ctrl.disable_takes_effect = False  # the board never reports off
    made: list = []

    def make_bridge(config):
        cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
        bridge = MotorBridge(cfg, controller=ctrl)
        made.append(bridge)
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main, "BLEHandleManager", lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True)
    )
    monkeypatch.setattr(daemon_main, "LibrespotBridge", lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()))
    proc = MagicMock()
    proc.returncode = 0
    proc.communicate = AsyncMock(return_value=(b"", b""))

    with TestClient(daemon_main.app) as client:  # startup must not raise
        bridge = made[0]
        health = client.get("/health").json()
        assert health["state"] == "FAULT"
        assert health["weight_enabled"] is True
        assert bridge._loop_task is not None and not bridge._loop_task.done()
        assert _motor_writes(log, "ctrl") == ["disable_resistance", "disable_resistance"]

        # WEIGHT OFF still works (and doesn't clear FAULT)
        assert client.post("/api/motor/disable").status_code == 200
        assert client.get("/health").json()["state"] == "FAULT"

        # Diagnostics -> Switch to Custom Mode: still not confirmed -> 500, still FAULT
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=proc)
        ):
            assert client.post("/api/mode/custom").status_code == 500
            assert client.get("/health").json()["state"] == "FAULT"
            ctrl.disable_takes_effect = True  # now the board reports off
            assert client.post("/api/mode/custom").status_code == 200
        health = client.get("/health").json()
        assert health["state"] == "IDLE_WEIGHT_OFF"
        assert health["weight_enabled"] is False


async def test_read_only_link_in_fault_keeps_publishing_frames_after_the_heartbeat_expires(
    monkeypatch,
):
    """A read-only link whose latch reads on stays in FAULT with the weight counted as possibly
    on. When the heartbeat then expires, the watchdog must not try a disengage swolectl refuses:
    that raised on every tick and stopped the telemetry frames."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)
    refused_calls = [0]

    def refused():
        refused_calls[0] += 1
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=0.2)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError, match="read-only"):
        await bridge.initialize()
    try:
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        await asyncio.sleep(0.4)  # no heartbeat: expired
        refused_before = refused_calls[0]
        mark = len(events)
        await asyncio.sleep(0.4)
        frames = [e for e in events[mark:] if e.get("type") == "telemetry"]
        assert len(frames) >= 5, "telemetry stopped after the heartbeat expired"
        # No refused disengage per tick. (The uncommanded-engage guard still tries at most once
        # every 2 s while the latch reads on; it handles the refusal itself.)
        assert refused_calls[0] - refused_before <= 1
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_read_only_startup_starts_normally(monkeypatch, caplog):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    with caplog.at_level("WARNING", logger="tonal-daemon"):
        await bridge.initialize()
    try:
        assert log == [("ctrl", "bring_up")]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert any("read-only: no disengage sent" in r.getMessage() for r in caplog.records)
    finally:
        await _stop_loop(bridge)


async def test_link_lost_during_bring_up_keeps_fault(monkeypatch):
    """The telemetry loop declares link loss without _cmd_lock, so it can happen while
    initialize() is in the bring-up (here: during the arm-sensor queries)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        def send_raw(*_args, **_kwargs):
            if not ctrl._stop.is_set():
                ctrl._stop.set()  # the reader exits; the loop notices while this call is in flight
                ctrl._thread.join(timeout=1.0)
                time.sleep(0.3)

        ctrl.send_raw = send_raw
        with pytest.raises(RuntimeError, match="link lost during bring-up"):
            await bridge.initialize()
        assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("reader_stops", ["after_confirm", "before_confirm"])
async def test_startup_whose_reader_stops_during_bring_up_goes_to_link_recovery(
    monkeypatch, reader_stops
):
    """At startup the telemetry loop isn't running yet, so nothing has set _link_lost when the
    reader thread dies during the bring-up. The bring-up checks the reader itself before it
    commits: no success after an earlier off confirmation, and no DisengageNotConfirmedError for
    a link that can't deliver telemetry. It hands the link to the reconnect instead."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    # before_confirm can only time out; after_confirm must really confirm, even on a slow runner.
    monkeypatch.setattr(
        motor_bridge_mod,
        "LINK_DISENGAGE_CONFIRM_SEC",
        0.3 if reader_stops == "before_confirm" else 2.0,
    )
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)
    confirmed: list = []  # results of the bring-up's disengage confirmation
    confirmed_before_stop: list = []

    def stop_reader():
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)

    if reader_stops == "after_confirm":
        def send_raw(*_args, **_kwargs):  # the arm-sensor queries, after the confirmed disengage
            ctrl._write("send_raw")
            if not confirmed_before_stop:
                confirmed_before_stop.append(confirmed == [True])
            stop_reader()

        ctrl.send_raw = send_raw
    else:
        real_disable = ctrl.disable_resistance

        def disable_then_reader_stops():
            stop_reader()
            real_disable()

        ctrl.disable_resistance = disable_then_reader_stops
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    real_confirm = bridge._send_disengage_after_reconnect

    async def confirm_and_record(*args, **kwargs):
        result = await real_confirm(*args, **kwargs)
        confirmed.append(result)
        return result

    bridge._send_disengage_after_reconnect = confirm_and_record
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        with pytest.raises(RuntimeError, match="link lost during bring-up") as raised:
            await bridge.initialize()
        assert not isinstance(raised.value, motor_bridge_mod.DisengageNotConfirmedError)
        if reader_stops == "after_confirm":
            # The confirmation succeeded before the reader stopped: link loss still wins.
            assert confirmed_before_stop == [True]
        assert bridge._link_lost is True  # the telemetry loop reconnects (disengage first)
        assert bridge.state == "FAULT"
        assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
    finally:
        await _stop_loop(bridge)


async def test_fault_with_the_latch_still_on_retries_the_disengage(monkeypatch):
    """FAULT never commands resistance, so weight_enabled True in FAULT only means "possibly on".
    If the startup disengage write fails once but the link stays usable and the board keeps
    reporting its latch on, the uncommanded-engage guard retries the disengage (at its bounded
    rate) instead of skipping because weight_enabled is True. FAULT stays."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)
    real_disable = ctrl.disable_resistance

    def disable_eio_once():
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")  # one-off; the link stays up

    ctrl.disable_resistance = disable_eio_once
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
        await bridge.initialize()
    try:
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        bridge.update_heartbeat()  # a kiosk keeps the watchdog fed
        # Both the board's latch and the bridge's bookkeeping: the fake publishes the latch off
        # in the executor thread before _disable_resistance_unlocked() resumes.
        assert await _wait_for(
            lambda: ctrl.telemetry.device_enabled is False and bridge.weight_enabled is False,
            timeout=3.0,
        )
        assert _motor_writes(log, "ctrl") == ["disable_resistance", "disable_resistance"]
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        assert bridge.weight_enabled is False
        assert bridge.state == "FAULT"  # only a confirmed re-init clears FAULT
    finally:
        await _stop_loop(bridge)


async def test_latch_on_after_the_bring_up_confirmed_off_is_disengaged_by_the_guard(monkeypatch):
    """The bring-up's confirmation covers its settle window. If the board latches on later (here
    during the arm-sensor queries that finish the bring-up), the commit fails closed (round 18):
    the newest sample after its disengage write reads on, so it stays in FAULT with the weight
    counted as possibly on and raises; it used to report IDLE_WEIGHT_OFF. The uncommanded-engage
    guard still disengages the latch within its grace time, and FAULT stays until a re-init."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)

    def send_raw(*_args, **_kwargs):
        if not any(what == "latched" for _n, what in log):
            log.append(("ctrl", "latched"))
            ctrl._new_sample(device_enabled=True)  # e.g. handle button 2, handled by firmware

    ctrl.send_raw = send_raw
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
        await bridge.initialize()
    try:
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert await _wait_for(lambda: ctrl.telemetry.device_enabled is False, timeout=2.0)
        assert _motor_writes(log, "ctrl").count("disable_resistance") == 2
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        assert bridge.state == "FAULT"  # only a re-init clears it
    finally:
        await _stop_loop(bridge)


def test_startup_link_loss_during_bring_up_keeps_the_daemon_up(monkeypatch):
    """The daemon stays up (FAULT, reconnecting) instead of exiting when the first bring-up loses
    its reader."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def send_raw(*_args, **_kwargs):
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)

    ctrl.send_raw = send_raw
    made: list = []

    def make_bridge(config):
        bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
        made.append(bridge)
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main, "BLEHandleManager", lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True)
    )
    monkeypatch.setattr(daemon_main, "LibrespotBridge", lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()))
    with TestClient(daemon_main.app) as client:  # startup must not raise
        assert client.get("/health").json()["state"] == "FAULT"
        assert made[0]._link_lost is True


class _FailingBringUpController(LinkFakeController):
    """swolectl-like controller whose bring_up() fails before the link is up, as a real one does
    when it can't open the port (pyserial's SerialException) or the board never reaches motor
    telemetry (swolectl's BringUpError, which is also what a handshake timeout becomes)."""

    def __init__(self, name: str, log: list, error: Exception):
        super().__init__(name, log)
        self.error = error

    def bring_up(self):
        self.log.append((self.name, "bring_up"))
        raise self.error


# How the daemon's first bring-up can fail before the link is up. "controller_not_created" is a
# controller factory that raises (real swolectl opens nothing until bring_up()).
_STARTUP_LINK_FAILURES = {
    "port_open_error": lambda: serial.SerialException(
        "could not open port /dev/ttyACM0: [Errno 13] Permission denied"
    ),
    "bring_up_error": lambda: BringUpError("bring-up did not reach motor telemetry"),
    "controller_not_created": lambda: OSError(2, "No such file or directory: '/dev/ttyACM0'"),
}


def _startup_link_factory(
    cause: str, log: list, made_ctrls: list, attempts: list, allow: dict, good=LinkFakeController
):
    """Controller factory that fails the way `cause` says until allow["ok"] is set, then returns
    a working controller (`good`, a LinkFakeController by default) named "new"."""

    def factory(port: str):
        attempts.append(port)
        if allow["ok"]:
            ctrl = good("new", log)
        elif cause == "controller_not_created":
            raise _STARTUP_LINK_FAILURES[cause]()
        else:
            ctrl = _FailingBringUpController("failed", log, _STARTUP_LINK_FAILURES[cause]())
        made_ctrls.append(ctrl)
        return ctrl

    return factory


def _poll_until(pred, timeout: float = 5.0) -> bool:
    """For TestClient tests, whose event loop runs in another thread."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return True
        time.sleep(0.02)
    return pred()


def _patch_daemon_startup(monkeypatch, make_bridge) -> None:
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main, "BLEHandleManager", lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True)
    )
    monkeypatch.setattr(daemon_main, "LibrespotBridge", lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()))


@pytest.mark.parametrize("cause", sorted(_STARTUP_LINK_FAILURES))
def test_startup_whose_link_never_comes_up_stays_up_and_reconnects_disengaging_first(
    monkeypatch, caplog, cause
):
    """The daemon's first bring-up fails before the link is up (the port can't be opened, the
    board never reaches telemetry, the controller can't be created). The daemon must not exit
    with no disengage sent: it stays up in FAULT with the link marked lost, the reconnect keeps
    retrying, and once the board answers the first motor command on the new link is a disengage
    the board confirms before the bridge reports IDLE_WEIGHT_OFF."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    ctrls: list = []
    attempts: list = []
    allow = {"ok": False}
    factory = _startup_link_factory(cause, log, ctrls, attempts, allow)
    made: list = []
    events: list = []

    def make_bridge(config):
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller_factory=factory
        )
        bridge.register_telemetry_callback(events.append)
        made.append(bridge)
        return bridge

    _patch_daemon_startup(monkeypatch, make_bridge)
    with caplog.at_level("WARNING", logger="tonal-daemon"):
        with TestClient(daemon_main.app) as client:  # startup must not raise
            bridge = made[0]
            health = client.get("/health").json()
            assert health["state"] == "FAULT"
            # Nothing confirmed the weight off: it counts as possibly on until the reconnect does.
            assert health["weight_enabled"] is True
            assert bridge._link_lost is True
            assert bridge._loop_task is not None and not bridge._loop_task.done()
            if cause != "controller_not_created":
                assert ctrls[0].closed is True  # the half-open controller is not left holding the port

            # The reconnect keeps retrying while the link stays down, and nothing engages.
            assert _poll_until(lambda: len(attempts) >= 3), attempts
            assert bridge._link_lost is True and bridge.state == "FAULT"
            outage = [e for e in list(events) if e.get("type") == "telemetry"]
            assert outage, "no telemetry during the outage"
            assert all(e.get("link_lost") is True and e["weight_enabled"] is False for e in outage)
            with pytest.raises(RuntimeError, match="link lost"):
                client.portal.call(bridge.enable_resistance)
            assert not any(what == "enable_resistance" for _n, what in log)

            allow["ok"] = True
            assert _poll_until(
                lambda: any(
                    e.get("type") == "motor_link" and e.get("status") == "restored" for e in list(events)
                )
            ), "link was not restored"
            assert [what for name, what in log if name == "new"][:2] == ["bring_up", "disable_resistance"]
            restored = next(e for e in list(events) if e.get("type") == "motor_link")
            assert restored["disengaged"] is True
            assert bridge._link_lost is False
            assert bridge.weight_enabled is False
            health = client.get("/health").json()
            assert health["state"] == "IDLE_WEIGHT_OFF"
            assert health["weight_enabled"] is False
            assert sum(1 for e in list(events) if e.get("reason") == "MOTOR_LINK_LOST") == 1

    messages = [r.getMessage() for r in caplog.records]
    assert any("Daemon starting with the motor link lost" in m for m in messages)
    link_lost_logs = [m for m in messages if "serial link LOST" in m]
    assert len(link_lost_logs) == 1
    # #93: a board that stops hearing the host can keep its resistance (rev006 indefinitely).
    assert "drops resistance" not in link_lost_logs[0]
    assert "may keep its last resistance" in link_lost_logs[0]


def test_shutdown_while_the_startup_link_is_still_down_exits_cleanly(monkeypatch):
    """Daemon shutdown during a startup outage: no error, the reconnect loop stops and the port
    is released (release_port(), as for a Stock handoff)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    ctrls: list = []
    attempts: list = []
    factory = _startup_link_factory("bring_up_error", log, ctrls, attempts, {"ok": False})
    made: list = []

    def make_bridge(config):
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller_factory=factory
        )
        made.append(bridge)
        return bridge

    _patch_daemon_startup(monkeypatch, make_bridge)
    with TestClient(daemon_main.app):
        assert _poll_until(lambda: len(attempts) >= 2), attempts
        assert made[0]._link_lost is True
    bridge = made[0]
    assert bridge._loop_task is None
    assert bridge._controller is None
    assert bridge._link_lost is False
    assert bridge.state == "STOCK_MODE"
    assert all(c.closed for c in ctrls)
    assert not any(what == "enable_resistance" for _n, what in log)


@pytest.mark.parametrize("cause", sorted(_STARTUP_LINK_FAILURES))
async def test_bring_up_failure_outside_daemon_startup_still_raises(monkeypatch, cause):
    """Stock -> Custom and re-init call initialize() without `startup`: a link that doesn't come
    up still raises its own error there, with no link-loss state and no reconnect loop started
    (the mode switch reports it; switching again retries)."""
    log: list = []
    ctrls: list = []
    attempts: list = []
    factory = _startup_link_factory(cause, log, ctrls, attempts, {"ok": False})
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller_factory=factory
    )
    expected = type(_STARTUP_LINK_FAILURES[cause]())
    with pytest.raises(expected):
        await bridge.initialize()
    assert bridge.state == "FAULT"
    assert bridge._link_lost is False
    assert bridge._loop_task is None
    assert len(attempts) == 1


@pytest.mark.parametrize("where", ["board_info", "announcement", "programming_error"])
def test_startup_error_that_is_no_link_failure_still_stops_the_daemon(monkeypatch, where):
    """Only link failures are handed to the reconnect loop. A firmware mismatch (the board
    answered: a reconnect would retry the same board forever) or a programming / configuration
    error still makes the startup bring-up raise. "board_info" fails in the handshake (before any
    disengage), "announcement" after the disengage went out, "programming_error" while creating
    the controller. The failed startup then releases the motor port before the daemon exits,
    with its disengage where there is a controller to send it to."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    if where == "board_info":
        ctrl.get_board_info = lambda: SimpleNamespace(board="501-0100_rev004", firmware="9.9.9.9")
    elif where == "announcement":
        ctrl.last_announcement = SimpleNamespace(firmware_version="9.9.9.9")
    made: list = []

    def factory(port: str):
        raise TypeError("SafetyPolicy() got an unexpected keyword argument")

    def make_bridge(config):
        cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
        if where == "programming_error":
            bridge = MotorBridge(cfg, controller_factory=factory)
        else:
            bridge = MotorBridge(cfg, controller=ctrl)
        made.append(bridge)
        return bridge

    _patch_daemon_startup(monkeypatch, make_bridge)
    expected = TypeError if where == "programming_error" else RuntimeError
    with pytest.raises(expected, match="unexpected keyword" if expected is TypeError else "Firmware mismatch"):
        with TestClient(daemon_main.app):
            pass
    bridge = made[0]
    assert bridge.state == "STOCK_MODE"  # released before the daemon exits
    assert bridge._link_lost is False
    assert bridge._loop_task is None
    # The release disengages and closes the port wherever a controller exists.
    expected_writes = {
        "board_info": ["disable_resistance", "close"],
        # The bring-up's disengage, then the release's.
        "announcement": ["disable_resistance", "disable_resistance", "close"],
        "programming_error": [],  # no controller was made
    }[where]
    assert _motor_writes(log, "ctrl") == expected_writes


class _ReadOnlyLinkFake(LinkFakeController):
    """A read-only link: swolectl's SafetyPolicy refuses every motor command, disable included,
    before anything is written."""

    def enable_resistance(self):
        raise SafetyError("motor commands are disabled by SafetyPolicy")

    def disable_resistance(self):
        raise SafetyError("motor commands are disabled by SafetyPolicy")


@pytest.mark.parametrize("latch_on", [False, True])
def test_read_only_startup_whose_link_never_comes_up_stays_up_and_reconnects(monkeypatch, latch_on):
    """A read-only daemon (allow_motor_commands False) whose first bring-up fails also stays up
    and reconnects. No disengage can be sent there, so the restored link claims none, and a
    latch that doesn't read off keeps FAULT with the weight counted as possibly on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    ctrls: list = []
    attempts: list = []
    allow = {"ok": False}

    def good(name, log_):
        return _ReadOnlyLinkFake(name, log_, latch_on=latch_on)

    factory = _startup_link_factory("bring_up_error", log, ctrls, attempts, allow, good=good)
    made: list = []
    events: list = []

    def make_bridge(config):
        cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
        cfg["safety"]["allow_motor_commands"] = False
        bridge = MotorBridge(cfg, controller_factory=factory)
        bridge.register_telemetry_callback(events.append)
        made.append(bridge)
        return bridge

    _patch_daemon_startup(monkeypatch, make_bridge)
    with TestClient(daemon_main.app) as client:  # startup must not raise
        bridge = made[0]
        assert client.get("/health").json()["state"] == "FAULT"
        assert bridge._link_lost is True and bridge.weight_enabled is True
        allow["ok"] = True
        assert _poll_until(
            lambda: any(
                e.get("type") == "motor_link" and e.get("status") == "restored" for e in list(events)
            )
        ), "link was not restored"
        restored = next(e for e in list(events) if e.get("type") == "motor_link")
        assert restored["disengaged"] is False
        assert bridge._link_lost is False
        assert not any(name == "new" and what != "bring_up" for name, what in log)  # nothing written
        if latch_on:
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
        else:
            assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False


@pytest.mark.parametrize("cause", ["disengage_retried_ok", "firmware_mismatch"])
async def test_reinit_from_fault_with_weight_off_still_disengages_first(monkeypatch, cause):
    """FAULT with weight_enabled False (the watchdog's retried disengage went through, or a
    firmware mismatch at bring-up) still gets a confirmed disengage before FAULT is cleared."""
    if cause == "disengage_retried_ok":
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
        await bridge.disable_resistance()  # e.g. the watchdog's retry
    else:
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
        log = []
        ctrl = LinkFakeController("ctrl", log)
        ctrl.last_announcement = SimpleNamespace(firmware_version="9.9.9.9")
        bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        ctrl.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
    assert bridge.state == "FAULT"
    assert bridge.weight_enabled is False
    try:
        ctrl._new_sample(device_enabled=True)  # don't take the daemon's word for it
        mark = len(log)
        await bridge.initialize()
        assert _motor_writes(log, "ctrl", mark)[:1] == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


def _frame_callbacks_by_kind(ctrl, bridge) -> dict:
    """Frame callbacks on a controller: the bridge's own handler, its profile echo callback for
    that controller, and the reconnect's latch tap."""
    kinds: dict = {}
    for cb in ctrl.callbacks:
        if cb == bridge._on_swolectl_frame:
            kind = "bridge"
        elif (
            isinstance(cb, functools.partial)
            and cb.func == bridge._on_profile_echo_frame
            and cb.args == (ctrl,)
        ):
            kind = "profile echo"
        elif isinstance(getattr(cb, "__self__", None), motor_bridge_mod._LatchSampleTap):
            kind = "latch tap"
        else:
            kind = repr(cb)
        kinds[kind] = kinds.get(kind, 0) + 1
    return kinds


async def test_reinit_registers_the_frame_callback_once_per_controller(monkeypatch):
    """Re-init on the same live controller must not add _on_swolectl_frame (or its profile
    echo callback, or the disengage's latch tap) again: each copy would run once more per
    frame. A new controller after a reconnect gets its own."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)

    class CallbackFake(LinkFakeController):
        def __init__(self, name, log):
            super().__init__(name, log)
            self.callbacks = []

        def add_frame_callback(self, cb):
            self.callbacks.append(cb)

    log: list = []
    first = CallbackFake("first", log)
    second = CallbackFake("second", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: second,
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        await bridge.initialize()
        await bridge.initialize()
        assert _frame_callbacks_by_kind(first, bridge) == {
            "bridge": 1,
            "profile echo": 1,
            "latch tap": 1,
        }

        first.break_link()
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        )
        assert bridge._controller is second
        await bridge.initialize()
        assert _frame_callbacks_by_kind(second, bridge) == {
            "bridge": 1,
            "profile echo": 1,
            "latch tap": 1,
        }
    finally:
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_overlapping_declarations_reply_with_the_shown_declarations_save_result(
    tmp_path, monkeypatch
):
    """Two clients declare while a command holds the lock; the second save fails. Each reply's
    `persisted` must describe the declaration it shows, and the first is marked superseded."""
    path = tmp_path / "expected.json"
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(path)
    bridge = MotorBridge(config)
    real_write = motor_bridge_mod.Path.write_text

    def read_only(self, *args, **kwargs):
        raise OSError(30, "Read-only file system", str(self))

    await bridge._cmd_lock.acquire()  # a command in flight
    try:
        first = asyncio.ensure_future(bridge.set_expected_accessory("HANDLES"))  # saved
        await asyncio.sleep(0)
        monkeypatch.setattr(motor_bridge_mod.Path, "write_text", read_only)
        second = asyncio.ensure_future(bridge.set_expected_accessory("BAR"))  # save fails
        await asyncio.sleep(0)
        monkeypatch.setattr(motor_bridge_mod.Path, "write_text", real_write)
    finally:
        bridge._cmd_lock.release()
    a, b = await first, await second

    assert json.loads(path.read_text(encoding="utf-8")) == {"expected_accessory": "HANDLES"}
    assert b["expected_accessory"] == "BAR"
    assert b["persisted"] is False
    assert b["superseded"] is False
    # Before the fix: {"expected_accessory": "BAR", "persisted": True}, though BAR isn't saved.
    assert a["expected_accessory"] == "BAR"
    assert a["persisted"] is False
    assert a["superseded"] is True
    assert bridge.accessory_expectation_state()["persisted"] is False


def test_persisted_state_after_restart_matches_the_kept_file(tmp_path):
    path = tmp_path / "expected.json"
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(path)
    assert MotorBridge(config).accessory_expectation_state()["persisted"] is True  # nothing kept
    path.write_text('{"expected_accessory": "BAR"}', encoding="utf-8")
    assert MotorBridge(config).accessory_expectation_state()["persisted"] is True
    path.write_text("{not json", encoding="utf-8")
    state = MotorBridge(config).accessory_expectation_state()
    assert state["expected_accessory"] == motor_bridge_mod.UNKNOWN_ACCESSORY
    assert state["persisted"] is False


def test_swolectl_experimental_rom_profiles_require_opt_in():
    from swolectl.messages import (
        EXPERIMENTAL_RESISTANCE_MODES,
        ResistanceMode,
        ResistanceProfile,
    )

    expected_flags = {
        ResistanceMode.BELL_ECCENTRIC: 0x0001,
        ResistanceMode.REVERSE_CHAINS_ECCENTRIC: 0x0002,
        ResistanceMode.CHAINS_ECCENTRIC: 0x0003,
        ResistanceMode.QUADRATIC_ECCENTRIC: 0x0005,
        ResistanceMode.PERTURBATION: 0x0006,
        ResistanceMode.REVERSE_CHAINS: 0x0007,
        ResistanceMode.ECCENTRIC_REDUCTION: 0x0008,
    }
    assert set(expected_flags.keys()) == set(EXPERIMENTAL_RESISTANCE_MODES)

    for mode, expected_flag in expected_flags.items():
        with pytest.raises(ValueError, match="experimental"):
            ResistanceProfile.for_mode(40.0, mode, intensity_percent=25.0)

        profile = ResistanceProfile.for_mode(
            40.0, mode, intensity_percent=25.0, allow_experimental=True
        )
        assert profile.base_tenths_lb == 400
        assert profile.modifier_04 == 100
        assert profile.flags == expected_flag
        assert profile.peak_tenths_lb == 500

        with pytest.raises(ValueError, match="between 0 and 60%"):
            ResistanceProfile.for_mode(
                40.0, mode, intensity_percent=65.0, allow_experimental=True
            )


@pytest.mark.asyncio
async def test_motor_bridge_experimental_modes_opt_in_and_revert():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.experimental_modes_enabled is False

    # Refused before opt-in
    with pytest.raises(ValueError, match="Experimental resistance mode"):
        await bridge.set_target_weight(40.0, "perturbation", 25)

    # Allowed after opt-in
    res = await bridge.set_experimental_modes_enabled(True)
    assert res["experimental_modes_enabled"] is True

    await bridge.set_target_weight(40.0, "perturbation", 25)
    assert bridge.profile_mode == "perturbation"
    assert bridge.modifier_pct == 25

    # Clamps modifier_pct to 60% for experimental ROM modes and enforces max_weight
    await bridge.set_target_weight(40.0, "reverse_chains", 80)
    assert bridge.profile_mode == "reverse_chains"
    assert bridge.modifier_pct == 60

    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.set_target_weight(150.0, "bell_eccentric", 50)

    # Disabling while disengaged reverts active experimental profile back to standard
    res_off = await bridge.set_experimental_modes_enabled(False)
    assert res_off["experimental_modes_enabled"] is False
    assert res_off["profile_mode"] == "standard"
    assert bridge.profile_mode == "standard"
    assert bridge.modifier_pct == 0


@pytest.mark.asyncio
async def test_motor_bridge_opt_out_while_engaged_reverts_before_reengage():
    from swolectl.messages import ResistanceMode, ResistanceProfile

    configured_profiles = []
    enabled_count = 0
    disabled_count = 0

    class FakeController:
        def __init__(self):
            self.configured_profile = None
            self.telemetry = type("T", (), {"device_enabled": False})()

        def configure_resistance(self, profile):
            self.configured_profile = profile
            configured_profiles.append(profile)

        def enable_resistance(self):
            nonlocal enabled_count
            enabled_count += 1
            self.telemetry.device_enabled = True

        def disable_resistance(self):
            nonlocal disabled_count
            disabled_count += 1
            # A board telemetry frame decoded while the write runs: it reads device_enabled ==
            # False, but proves nothing about the write (see _board_disengage_confirmed())
            _rx_deliver(self, type("T", (), {"device_enabled": False})())

    ctrl = FakeController()
    _rx_record(ctrl)
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"

    await bridge.set_experimental_modes_enabled(True)
    await bridge.set_target_weight(40.0, "perturbation", 25)
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True
    assert ctrl.configured_profile.flags == 0x0006

    # Opt out while weight is engaged: active lift is not mutated mid-set
    res_off = await bridge.set_experimental_modes_enabled(False)
    assert res_off["experimental_modes_enabled"] is False
    assert bridge.profile_mode == "perturbation"

    # Disengage weight
    await bridge.disable_resistance()
    assert bridge.weight_enabled is False
    # The board's next frame, sent after the write returned, confirms device_enabled == False
    _rx_deliver(ctrl, type("T", (), {"device_enabled": False})())

    # Re-engage: must revert to standard profile BEFORE enabling, even though configured_profile was cached
    await bridge.enable_resistance()
    assert bridge.profile_mode == "standard"
    assert bridge.modifier_pct == 0
    assert ctrl.configured_profile == ResistanceProfile.for_mode(40.0, ResistanceMode.BASIC)
    assert enabled_count == 2
    assert disabled_count == 1


def test_daemon_experimental_modes_endpoint_requires_enabled_field(monkeypatch):
    from fastapi.testclient import TestClient
    import src.main as daemon_main

    monkeypatch.setenv("MOCK_TONAL", "true")
    with TestClient(daemon_main.app) as client:
        resp = client.post("/api/motor/experimental-modes", json={})
        assert resp.status_code == 422


# --- A refused set_weight is answered, not a dropped link ---------------------------------------

import queue

from swolectl.controller import BringUpError, SafetyError, SafetyPolicy


class _CapCheckingController:
    """Sync swolectl-like controller whose configure_resistance applies the bounds part of
    swolectl's Controller._check_profile (SafetyPolicy on the base and the peak; no firmware
    check), or raises ``fail`` instead when one is set."""

    def __init__(self, fail=None):
        self.fail = fail
        self.profiles: list = []
        self.configured_profile = None
        self.telemetry = SimpleNamespace(device_enabled=False)
        self._policy = SafetyPolicy(allow_motor_commands=True)

    def configure_resistance(self, profile):
        if self.fail is not None:
            raise self.fail
        self._policy.validate_resistance(profile.base_tenths_lb / 10.0)
        self._policy.validate_resistance(profile.peak_tenths_lb / 10.0)
        self.profiles.append(profile)
        self.configured_profile = profile


def _receive_json_within(ws, timeout_sec: float = 5.0) -> dict:
    """ws.receive_json(), but fail instead of hanging when nothing comes: this TestClient's
    receive() waits forever after the server's handler returned without a close (the link was
    dropped). The receive runs in a daemon thread, left blocked only when the test fails."""
    results = queue.Queue()

    def receive() -> None:
        try:
            results.put((True, ws.receive_json()))
        except BaseException as exc:  # noqa: BLE001 - re-raised in the test thread
            results.put((False, exc))

    threading.Thread(target=receive, daemon=True).start()
    try:
        ok, value = results.get(timeout=timeout_sec)
    except queue.Empty:
        raise AssertionError(f"nothing received in {timeout_sec:.0f} s: the server dropped the link")
    if not ok:
        raise value
    return value


def _next_of(ws, msg_type: str, timeout_sec: float = 5.0) -> dict:
    """The next message of ``msg_type``, skipping others (telemetry), within ``timeout_sec``."""
    deadline = time.monotonic() + timeout_sec
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError(f"no {msg_type} message in {timeout_sec:.0f} s")
        msg = _receive_json_within(ws, remaining)
        if msg.get("type") == msg_type:
            return msg


@pytest.mark.parametrize("weight_on", [False, True])
def test_ws_set_weight_refused_by_swolectl_answers_error_and_keeps_link(monkeypatch, weight_on):
    """swolectl refuses the profile before writing it (SafetyError): the client gets an error
    reply, its socket stays open, the weight state is what it was, and nothing disengages."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        disables = AsyncMock()
        monkeypatch.setattr(bridge, "disable_resistance", disables)
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "ping"})
                _next_of(ws, "pong")
                # Live-hardware rules on a controller that refuses every profile
                bridge.mock_mode = False
                bridge._controller = _CapCheckingController(
                    fail=SafetyError("motor-controller firmware is unknown")
                )
                bridge.weight_enabled = weight_on
                before = (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct)

                ws.send_json(
                    {"type": "set_weight", "weight_lb": 60.0, "profile": "chains", "modifier_pct": 20}
                )
                err = _next_of(ws, "error")
                assert err == {"type": "error", "message": "motor-controller firmware is unknown"}
                assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == before

                ws.send_json({"type": "ping"})  # the link is still up
                assert _next_of(ws, "pong") == {"type": "pong"}
                assert len(daemon_main.active_websockets) == 1
                assert bridge.weight_enabled is weight_on
                disables.assert_not_awaited()
        finally:
            bridge._controller = None
            bridge.weight_enabled = False
            bridge.mock_mode = True


def test_ws_set_weight_over_the_cap_after_rounding_answers_error_and_keeps_link(monkeypatch):
    """The Chains request whose 0.1 lb profile peaks at 100.1 lb (a Tonal 1's limit is 100) gets the daemon's own error
    reply over the socket, which stays open; no profile goes to the board."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        ctrl = _CapCheckingController()
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "ping"})
                _next_of(ws, "pong")
                bridge.mock_mode = False
                bridge._controller = ctrl
                before = (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct)

                ws.send_json(
                    {"type": "set_weight", "weight_lb": 72.45, "profile": "chains", "modifier_pct": 38}
                )
                err = _next_of(ws, "error")
                assert err == {
                    "type": "error",
                    "message": "Requested resistance 100.1lb (in the motor's 0.1 lb steps) "
                    "exceeds safety bounds (5.0-100.0lb)",
                }
                assert ctrl.profiles == []
                assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == before

                ws.send_json({"type": "ping"})
                assert _next_of(ws, "pong") == {"type": "pong"}
        finally:
            bridge._controller = None
            bridge.mock_mode = True


@pytest.mark.parametrize(
    "failure",
    [
        OSError(5, "write failed: [Errno 5] I/O error"),
        ControllerError("short write: 7/18"),  # part of the frame may have reached the board
    ],
    ids=["serial_error", "short_write"],
)
def test_ws_set_weight_link_error_still_drops_link_and_disengages(monkeypatch, failure):
    """A serial error or a short write during set_weight is not a refusal: it still ends the
    connection through the error cleanup, which disengages (last client, weight on), and the
    bridge puts its weight state back. Unchanged by answering swolectl's refusals."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        disengaged = threading.Event()
        disables = AsyncMock(side_effect=lambda *args, **kwargs: disengaged.set())
        monkeypatch.setattr(bridge, "disable_resistance", disables)
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "ping"})
                _next_of(ws, "pong")
                bridge.mock_mode = False
                bridge._controller = _CapCheckingController(fail=failure)
                bridge.weight_enabled = True
                before = (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct)

                ws.send_json({"type": "set_weight", "weight_lb": 60.0})
                # The error cleanup drops the socket, then disengages. (This TestClient's
                # receive() can't see a handler that returned without a close: don't wait on it.)
                assert disengaged.wait(5.0)
                assert daemon_main.active_websockets == []
            assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == before
            disables.assert_awaited_once()
        finally:
            bridge._controller = None
            bridge.weight_enabled = False
            bridge.mock_mode = True


def _next_non_telemetry(ws, timeout_sec: float = 5.0) -> dict:
    deadline = time.monotonic() + timeout_sec
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError(f"nothing but telemetry in {timeout_sec:.0f} s")
        msg = _receive_json_within(ws, remaining)
        if msg.get("type") != "telemetry":
            return msg


def test_ws_flagged_load_is_answered_load_applied_after_its_write_returned(monkeypatch):
    """A flagged set_weight is answered load_applied naming its request, only once the
    controller write returned; a flagged set_accessory too. An unflagged one gets no answer."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        ctrl = _CapCheckingController()
        written_at_reply = []
        reply = daemon_main._load_applied_reply

        def recording_reply(command, data):
            written_at_reply.append((command, len(ctrl.profiles)))
            return reply(command, data)

        monkeypatch.setattr(daemon_main, "_load_applied_reply", recording_reply)
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "ping"})
                _next_of(ws, "pong")
                bridge.mock_mode = False
                bridge._controller = ctrl
                bridge.weight_enabled = False

                ws.send_json(
                    {"type": "set_weight", "weight_lb": 60.0, "require_disengaged": True, "request": "w-1"}
                )
                assert _next_non_telemetry(ws) == {
                    "type": "load_applied",
                    "command": "set_weight",
                    "request": "w-1",
                }
                assert written_at_reply == [("set_weight", 1)]  # the write had returned
                ws.send_json(
                    {"type": "set_accessory", "accessory": "BAR", "require_disengaged": True, "request": "a-1"}
                )
                assert _next_non_telemetry(ws) == {
                    "type": "load_applied",
                    "command": "set_accessory",
                    "request": "a-1",
                }
                assert bridge.active_accessory == "BAR"
                # No request, or an invalid one: answered naming none.
                ws.send_json({"type": "set_weight", "weight_lb": 70.0, "require_disengaged": True})
                assert _next_non_telemetry(ws)["request"] is None
                ws.send_json(
                    {"type": "set_weight", "weight_lb": 70.0, "require_disengaged": True, "request": "x" * 65}
                )
                assert _next_non_telemetry(ws)["request"] is None
                ws.send_json(
                    {"type": "set_accessory", "accessory": "ROPE", "require_disengaged": True, "request": 7}
                )
                assert _next_non_telemetry(ws)["request"] is None
                # Unflagged: nothing comes back before the pong.
                ws.send_json({"type": "set_weight", "weight_lb": 80.0, "request": "w-2"})
                ws.send_json({"type": "set_accessory", "accessory": "HANDLES", "request": "a-2"})
                ws.send_json({"type": "ping"})
                assert _next_non_telemetry(ws) == {"type": "pong"}
                assert bridge.target_weight_lb == 80.0
        finally:
            bridge._controller = None
            bridge.mock_mode = True


@pytest.mark.parametrize(
    "failure",
    [
        SafetyError("motor-controller firmware is unknown"),  # refused before the write
        OSError(5, "write failed: [Errno 5] I/O error"),
        ControllerError("short write: 7/18"),  # puts the previous target back, drops the link
    ],
    ids=["refused_before_write", "serial_error", "short_write"],
)
def test_ws_flagged_set_weight_whose_write_failed_is_never_answered_load_applied(monkeypatch, failure):
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        replies = []
        monkeypatch.setattr(
            daemon_main, "_load_applied_reply", lambda command, data: replies.append(command) or "{}"
        )
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "ping"})
                _next_of(ws, "pong")
                bridge.mock_mode = False
                bridge._controller = _CapCheckingController(fail=failure)
                bridge.weight_enabled = False
                before = (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct)

                ws.send_json(
                    {"type": "set_weight", "weight_lb": 60.0, "require_disengaged": True, "request": "w-1"}
                )
                if isinstance(failure, SafetyError):
                    assert _next_non_telemetry(ws)["type"] == "error"
                else:
                    # The link drops (see the test above): wait for the cleanup, don't receive.
                    deadline = time.monotonic() + 5.0
                    while daemon_main.active_websockets and time.monotonic() < deadline:
                        time.sleep(0.02)
                    assert daemon_main.active_websockets == []
            assert replies == []
            assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == before
        finally:
            bridge._controller = None
            bridge.weight_enabled = False
            bridge.mock_mode = True


def test_ws_flagged_set_weight_is_not_answered_load_applied_after_a_link_loss_during_its_write(monkeypatch):
    """The telemetry loop declares a link loss without the command lock, so one can land while the
    write runs: that write may not have reached the board, so it isn't answered load_applied."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        replies = []
        monkeypatch.setattr(
            daemon_main, "_load_applied_reply", lambda command, data: replies.append(command) or "{}"
        )

        class _LinkLostDuringWrite(_CapCheckingController):
            def configure_resistance(self, profile):
                super().configure_resistance(profile)
                bridge._link_lost = True

        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "ping"})
                _next_of(ws, "pong")
                bridge.mock_mode = False
                ctrl = _LinkLostDuringWrite()
                bridge._controller = ctrl
                bridge.weight_enabled = False
                ws.send_json(
                    {"type": "set_weight", "weight_lb": 60.0, "require_disengaged": True, "request": "w-1"}
                )
                ws.send_json({"type": "ping"})
                assert _next_non_telemetry(ws) == {"type": "pong"}
                assert len(ctrl.profiles) == 1  # the write returned
                assert replies == []
        finally:
            bridge._link_lost = False
            bridge._controller = None
            bridge.mock_mode = True


def test_ws_flagged_load_after_a_stock_handoff_is_refused_never_answered_load_applied(monkeypatch):
    """A Stock handoff released the port (no controller, link not lost, weight off): a flagged
    set_weight must not be answered load_applied, as nothing was written to the motor. It is
    refused ENGAGED, which an app owes until Custom mode is back with the weight off."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        replies = []
        monkeypatch.setattr(
            daemon_main, "_load_applied_reply", lambda command, data: replies.append(command) or "{}"
        )
        before = (bridge.target_weight_lb, bridge.state)
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "ping"})
            _next_of(ws, "pong")
            # Restored before the socket closes, so its cleanup runs on the mock motor as usual.
            try:
                bridge.mock_mode = False
                bridge._controller = None
                bridge._link_lost = False
                bridge.weight_enabled = False
                bridge.state = "STOCK_MODE"
                ws.send_json(
                    {"type": "set_weight", "weight_lb": 60.0, "require_disengaged": True, "request": "w-1"}
                )
                assert _next_non_telemetry(ws) == {
                    "type": "error",
                    "code": "ENGAGED",
                    "command": "set_weight",
                    "message": "Refused: Stock mode owns the motor",
                }
                assert replies == []
                assert bridge.target_weight_lb == before[0]
            finally:
                bridge._controller = None
                bridge.mock_mode = True
                bridge.state = before[1]


@pytest.mark.parametrize("command", ["toggle_weight", "enable_weight", "disable_weight"])
def test_ws_failed_engage_or_disengage_error_names_its_command(monkeypatch, command):
    """So no app takes it for an error answering one of its loads (those name no command)."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        method = {
            "toggle_weight": "toggle_resistance",
            "enable_weight": "enable_resistance",
            "disable_weight": "disable_resistance",
        }[command]

        async def refuse(*args, **kwargs):
            raise RuntimeError("refused for this test")

        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "ping"})
            _next_of(ws, "pong")
            # Only for this command: the socket's close and the shutdown disengage as usual.
            with monkeypatch.context() as patched:
                patched.setattr(bridge, method, refuse)
                ws.send_json({"type": command})
                assert _next_non_telemetry(ws) == {
                    "type": "error",
                    "command": command,
                    "message": "refused for this test",
                }


def test_daemon_says_it_answers_flagged_loads(monkeypatch):
    """Every telemetry frame and /health carry load_acks, so an app knows to wait for load_applied."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        assert client.get("/health").json()["load_acks"] is True
        with client.websocket_connect("/ws") as ws:
            frame = _receive_until(ws, lambda m: m.get("type") == "telemetry")
            assert frame is not None
            assert frame["load_acks"] is True


@pytest.mark.parametrize("mock_mode", [True, False])
async def test_set_weight_whose_rounded_peak_exceeds_cap_is_refused_by_the_daemon(mock_mode):
    """At a Tonal 1's 100 lb per cable: 72.45 lb + 38% Chains is 99.98 lb unrounded, but swolectl
    sends 72.5 lb with a floor(725 * 0.38 + 0.5) = 276 tenths modifier: a 100.1 lb peak. The daemon
    refuses it with its own ValueError, before any state change or write, instead of swolectl's
    SafetyError."""
    ctrl = _CapCheckingController()
    bridge = MotorBridge(make_test_config(mock_mode=mock_mode), controller=None if mock_mode else ctrl)
    await bridge.set_target_weight(100.0, "standard", 0)
    before = (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct)
    sent = len(ctrl.profiles)

    with pytest.raises(ValueError, match="100.1lb"):
        await bridge.set_target_weight(72.45, "chains", 38)

    assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == before
    assert len(ctrl.profiles) == sent

    # Just under: 72.4 lb + 38% rounds to a 99.9 lb peak, which still goes out.
    await bridge.set_target_weight(72.4, "chains", 38)
    assert bridge.target_weight_lb == 72.4
    if not mock_mode:
        assert ctrl.profiles[-1].peak_tenths_lb == 999


async def test_profile_peak_matches_the_profile_the_bridge_sends():
    """_profile_peak_lb is the peak of the profile the bridge really builds (its own mode map and
    modifier cap, swolectl's ResistanceProfile.for_mode) for every profile it accepts."""
    sent: list = []

    class Recorder:
        configured_profile = None
        telemetry = SimpleNamespace(device_enabled=False)

        async def configure_resistance(self, profile):
            sent.append(profile)

    cfg = make_test_config(mock_mode=False)
    bridge = MotorBridge(cfg, controller=Recorder())
    # No cap refusal: compare every profile built, up to 200 lb (above any model's own limit, which
    # this test is not about).
    bridge.max_weight = 400.0
    bridge.experimental_modes_enabled = True
    checked = 0
    for profile in sorted(motor_bridge_mod.VALID_PROFILES):
        for pct in (0, 1, 13, 25, 36, 47, 60, 77, 100):
            for hundredths in range(500, 20001, 397):
                weight = hundredths / 100.0
                await bridge.set_target_weight(weight, profile, pct)
                assert motor_bridge_mod._profile_peak_lb(weight, profile, bridge.modifier_pct) == (
                    sent[-1].peak_tenths_lb / 10.0
                ), (profile, pct, weight)
                checked += 1
    assert checked == len(sent)
    assert any(p.peak_tenths_lb > p.base_tenths_lb for p in sent)  # modifiers were exercised


@pytest.mark.parametrize(
    "exc, refused",
    [
        (SafetyError("resistance 200.1 lb is outside [5.0, 200.0]"), True),
        (ControllerError("controller is not open"), True),
        (ControllerError("short write: 7/18"), False),  # part of the frame may be out
        (BringUpError("bring-up did not reach motor telemetry"), False),  # frames went out
        (type("ControllerError", (RuntimeError,), {})("another backend's"), False),
        (OSError(5, "write failed: [Errno 5] I/O error"), False),
        (RuntimeError("not swolectl's"), False),
    ],
)
def test_is_refused_before_write_only_for_swolectl_refusals(exc, refused):
    assert MotorBridge.is_refused_before_write(exc) is refused


class _ScriptedSerialTransport:
    """A serial port for swolectl's real Controller: bytes the test queues wait in a kernel-like
    receive buffer (`serial.in_waiting`, as pyserial reports it), and read() returns at most
    `size` of them once `gate` is set, or nothing after a short wait."""

    def __init__(self):
        self._cond = threading.Condition()
        self._buffer = bytearray()
        self.gate = threading.Event()
        self.closed = False
        self.serial = self  # pyserial's Serial, for in_waiting

    @property
    def in_waiting(self) -> int:
        with self._cond:
            return len(self._buffer)

    def queue(self, data: bytes) -> None:
        with self._cond:
            self._buffer.extend(data)
            self._cond.notify_all()

    def read(self, size: int = 512) -> bytes:
        if not self.gate.wait(1.0):
            return b""
        with self._cond:
            self._cond.wait_for(lambda: bool(self._buffer) or self.closed, timeout=0.05)
            data = bytes(self._buffer[:size])
            del self._buffer[:size]
            return data

    def write(self, data: bytes) -> int:
        return len(data)

    def close(self) -> None:
        with self._cond:
            self.closed = True
            self._cond.notify_all()
        self.gate.set()


def _motor_telemetry_frame(index: int, latch_on: bool) -> bytes:
    """A 66-byte swolectl motor telemetry frame; rep_count carries `index`."""
    from swolectl.frame import Frame as SwolectlFrame

    words = [0] * 25
    words[16] = 0 if latch_on else 1  # status bit 0 set: racked, the enable latch off
    words[17] = index
    return SwolectlFrame(
        message_type=0x1024,
        payload=struct.pack("<25H", *words),
        source=1,
        destination=7,
        timestamp_ms=index,
    ).encode()


def test_a_frame_sent_before_a_disengage_write_never_confirms_it():
    """swolectl's real Controller and reader thread, on a serial port whose receive buffer the
    test controls. Ten frames reading the latch off were sent before the write returned: the
    reader's read was already issued, and they wait in the kernel buffer at the mark. They are
    decoded after the write returned, each a new MotorTelemetry object (which the old rule took
    for a sample after the write), but none is placed after the mark: 512 bytes come from the
    read issued before it, and the rest come with the next read, so the mark's threshold is the
    end of those 660 bytes. Of ten frames sent after the write, the 512-byte chunk that starts at
    the threshold doesn't count (FrameStream could have carried bytes from before it over); the
    frames of the next chunk do."""
    from swolectl import Controller
    from swolectl.controller import SafetyPolicy as SwolectlSafetyPolicy

    rx = motor_bridge_mod._RxOrder()
    transport = _ScriptedSerialTransport()
    ctrl = Controller(
        port="test",
        safety=SwolectlSafetyPolicy(allow_motor_commands=True),
        transport_factory=motor_bridge_mod._rx_transport_factory(rx, lambda port: transport),
    )
    rx.controller = ctrl
    ctrl.add_frame_callback(rx.on_frame)
    seen: dict = {}

    def keep(frame):
        if frame.message_type == 0x1024:
            seen[ctrl.telemetry.rep_count] = ctrl.telemetry

    ctrl.add_frame_callback(keep)
    ctrl.open()

    def wait_until(pred) -> bool:
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline:
            if pred():
                return True
            time.sleep(0.01)
        return pred()

    try:
        transport.queue(b"".join(_motor_telemetry_frame(i, latch_on=False) for i in range(1, 11)))
        mark = rx.mark()  # the disengage write returns now
        transport.gate.set()
        assert wait_until(lambda: 10 in seen and mark.threshold is not None)
        assert mark.threshold == 660
        for i in range(1, 11):
            assert seen[i].device_enabled is False
            assert not rx.after(seen[i], mark)
        transport.queue(b"".join(_motor_telemetry_frame(i, latch_on=False) for i in range(11, 21)))
        assert wait_until(lambda: 20 in seen)
        for i in range(11, 18):  # the chunk of bytes 660-1171
            assert not rx.after(seen[i], mark)
        for i in (18, 19, 20):  # decoded from the chunk that starts at 1172
            assert rx.after(seen[i], mark)
        assert rx.after(ctrl.telemetry, mark)
        # A mark from another record (another controller) places nothing.
        assert not motor_bridge_mod._RxOrder().after(ctrl.telemetry, mark)
    finally:
        ctrl.close()


@pytest.mark.parametrize("held", ["decoded_late", "in_the_receive_buffer"])
async def test_a_frame_sent_before_a_weight_off_does_not_confirm_it(monkeypatch, held):
    """A WEIGHT OFF's write returns; a frame the board sent before it is decoded afterwards, a
    new sample reading the latch off. It must not confirm the write (the board may have latched
    on since):
    - decoded_late: it comes from the read that had already returned (swolectl decodes a chunk's
      frames one after another), so no read was issued after the write;
    - in_the_receive_buffer: it waited in the kernel buffer and comes with the next read, which
      found it waiting; that read's new frame shares its chunk, which starts before the mark's
      threshold, so it doesn't count either.
    Frames from later reads, sent after the write, confirm it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
    )
    await bridge.initialize()
    try:
        assert await _wait_for(bridge._board_disengage_confirmed)
        ctrl.sends_samples = False  # the test delivers every frame from here
        await asyncio.sleep(0.05)
        await bridge.disable_resistance()
        assert not bridge._latest_disengage_write_confirmed()
        if held == "decoded_late":
            ctrl.decode_late(device_enabled=False)
        else:
            ctrl.buffer_sample(device_enabled=False)
            ctrl.read_once(device_enabled=False)
        assert ctrl.telemetry.device_enabled is False
        assert not bridge._latest_disengage_write_confirmed()
        assert not bridge._board_disengage_confirmed()
        # Frames sent after the write: the first later read sets the threshold, the next one's
        # frames are past it.
        ctrl.read_once(device_enabled=False)
        ctrl.read_once(device_enabled=False)
        assert bridge._latest_disengage_write_confirmed()
        assert bridge._board_disengage_confirmed()
    finally:
        ctrl.sends_samples = True
        await _stop_loop(bridge)


async def test_a_bring_ups_off_wait_skips_frames_sent_before_its_write(monkeypatch):
    """The bring-up's confirmation wait counts only frames sent after its disengage write: off
    frames decoded late, from the read that had returned before it, never satisfy the settle
    window, however long they keep coming, and the wait gives up; frames from later reads do."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_SETTLE_SEC", 0.1)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_SETTLE_SAMPLES", 2)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
    )
    await bridge.initialize()
    stop = threading.Event()

    def feed(deliver):
        while not stop.wait(0.02):
            deliver(device_enabled=False)

    try:
        ctrl.sends_samples = False
        await asyncio.sleep(0.05)
        mark = motor_bridge_mod._rx_mark(ctrl)  # a disengage write returned now
        feeder = threading.Thread(target=feed, args=(ctrl.decode_late,), daemon=True)
        feeder.start()
        with pytest.raises(RuntimeError, match="did not report resistance off"):
            await bridge._wait_for_board_resistance_off(ctrl, mark, None)
        stop.set()
        feeder.join(1.0)
        stop.clear()
        feeder = threading.Thread(target=feed, args=(ctrl.read_once,), daemon=True)
        feeder.start()
        await bridge._wait_for_board_resistance_off(ctrl, mark, None)  # later reads: confirmed
    finally:
        stop.set()
        ctrl.sends_samples = True
        await _stop_loop(bridge)


def test_the_daemons_swolectl_controller_places_frames_in_its_receive_stream(monkeypatch):
    """_make_controller() builds swolectl's Controller with every read going through the
    receive-order transport (in_waiting at each read's issue, from the pyserial port) and the
    record's frame callback registered first: a frame waiting in the receive buffer when the
    write returned isn't after the mark; frames from later reads are."""
    import swolectl.transport as swolectl_transport

    transport = _ScriptedSerialTransport()
    opened: list = []

    def serial_transport(port):
        opened.append(port)
        return transport

    monkeypatch.setattr(swolectl_transport, "SerialTransport", serial_transport)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0))
    ctrl = bridge._make_controller("/dev/ttyTEST")
    rx = motor_bridge_mod._rx_order_of(ctrl)
    assert rx is not None and rx.controller is ctrl
    seen: dict = {}

    def keep(frame):
        if frame.message_type == 0x1024:
            # The record has already placed this frame (its callback comes first).
            seen[ctrl.telemetry.rep_count] = (ctrl.telemetry, rx.position_of(ctrl.telemetry))

    ctrl.add_frame_callback(keep)
    ctrl.open()
    try:
        assert opened == ["/dev/ttyTEST"]
        transport.queue(_motor_telemetry_frame(1, latch_on=False))
        mark = motor_bridge_mod._rx_mark(ctrl)  # a write returns with frame 1 waiting
        transport.gate.set()
        deadline = time.monotonic() + 3.0
        while 1 not in seen and time.monotonic() < deadline:
            time.sleep(0.01)
        assert seen[1][1] is not None
        index = 1
        while not rx.after(ctrl.telemetry, mark) and time.monotonic() < deadline:
            transport.queue(
                b"".join(_motor_telemetry_frame(index + i, latch_on=False) for i in range(1, 9))
            )
            index += 8
            while index not in seen and time.monotonic() < deadline:
                time.sleep(0.01)
        assert rx.after(ctrl.telemetry, mark)  # frames sent later are placed after it
        # Frame 1 is no longer the current sample: only the record's own callback placed it.
        assert rx.position_of(seen[1][0]) == seen[1][1] and seen[1][1] is not None
        assert not rx.after(seen[1][0], mark)
    finally:
        ctrl.close()


class _SteppedSerialTransport(_ScriptedSerialTransport):
    """One read per step(): it returns what is queued then (at most `size`), or nothing."""

    def __init__(self):
        super().__init__()
        self._steps = threading.Semaphore(0)
        self.gate.set()

    def step(self) -> None:
        self._steps.release()

    def read(self, size: int = 512) -> bytes:
        if not self._steps.acquire(timeout=1.0):
            return b""
        with self._cond:
            data = bytes(self._buffer[:size])
            del self._buffer[:size]
            return data

    def close(self) -> None:
        super().close()
        self._steps.release()


def test_frames_held_behind_a_bad_header_never_count_after_the_mark():
    """swolectl's FrameStream holds every byte behind a header whose length field is damaged
    until it has that many bytes; then the CRC fails and the frames behind it come out, in a
    chunk read after the write returned. They were all sent before it: none counts, though only
    the first of them is the first frame of its chunk. Frames sent after the write still do."""
    from swolectl import Controller
    from swolectl.controller import SafetyPolicy as SwolectlSafetyPolicy
    from swolectl.frame import MAGIC_BYTES

    rx = motor_bridge_mod._RxOrder()
    transport = _SteppedSerialTransport()
    ctrl = Controller(
        port="test",
        safety=SwolectlSafetyPolicy(allow_motor_commands=False),
        transport_factory=motor_bridge_mod._rx_transport_factory(rx, lambda port: transport),
    )
    rx.controller = ctrl
    ctrl.add_frame_callback(rx.on_frame)
    seen: dict = {}

    def keep(frame):
        if frame.message_type == 0x1024:
            seen[ctrl.telemetry.rep_count] = ctrl.telemetry

    ctrl.add_frame_callback(keep)

    def read_settles(pred) -> bool:
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline:
            if pred():
                return True
            time.sleep(0.01)
        return pred()

    ctrl.open()
    try:
        bad_header = MAGIC_BYTES + struct.pack("<HHHHI", 0x1024, 300, 0, 0, 0)
        transport.queue(
            bad_header + b"".join(_motor_telemetry_frame(i, latch_on=False) for i in (1, 2, 3))
        )
        transport.step()  # read 1 returns them: nothing decodes behind the damaged header
        assert read_settles(lambda: transport.in_waiting == 0)
        time.sleep(0.05)
        assert not seen
        mark = rx.mark()  # the disengage write returns now
        transport.step()  # read 2, issued after the mark, finds nothing: the threshold is 214
        assert read_settles(lambda: mark.threshold is not None)
        assert mark.threshold == 214
        transport.queue(
            b"".join(_motor_telemetry_frame(i, latch_on=False) for i in range(10, 24))
        )
        deadline = time.monotonic() + 3.0
        while 23 not in seen and time.monotonic() < deadline:
            transport.step()  # one 512-byte read at a time
            time.sleep(0.05)
        for i in (1, 2, 3):
            assert not rx.after(seen[i], mark)
        assert rx.after(seen[23], mark)
    finally:
        ctrl.close()


def test_a_mark_taken_while_a_read_is_being_issued_waits_for_the_next_read():
    """The read is recorded as issued before in_waiting is read: a write that returns between
    the two (here, from inside in_waiting) is not given that read's pending count, which was
    measured with bytes sent before the write possibly still on their way; the next read sets
    its threshold."""
    rx = motor_bridge_mod._RxOrder()
    marks: list = []

    class Port:
        def __init__(self):
            self.pending = 0

        @property
        def in_waiting(self):
            if not marks:
                marks.append(rx.mark())  # the write returns while the read is being issued
            return self.pending

    class Transport:
        serial = Port()

        def read(self, size=512):
            return b"x" * 100

    wrapped = motor_bridge_mod._rx_transport_factory(rx, lambda port: Transport())("test")
    wrapped.read()
    assert marks and marks[0].threshold is None
    wrapped.read()
    assert marks[0].threshold == 100


def test_a_backlogged_reader_sets_no_threshold_until_two_quiet_reads():
    """in_waiting can't see bytes the driver holds once the tty's queue fills: a read issued with
    more than RX_QUIET_PENDING_BYTES waiting sets no threshold, nor does the next one, however
    little it finds waiting; the read after that does."""
    rx = motor_bridge_mod._RxOrder()
    _rx_read(rx, 0, 600)
    mark = rx.mark()
    _rx_read(rx, 4000, 512)  # the reader fell behind: 4000 bytes waiting
    assert mark.threshold is None
    _rx_read(rx, 0, 512)  # quiet, but right after a backlogged issue
    assert mark.threshold is None
    _rx_read(rx, 0, 512)
    assert mark.threshold == 600 + 512 + 512
    unknown = rx.mark()
    rx.on_read_pending(rx.on_read_issue(), None)  # in_waiting failed: nothing set
    rx.on_read_return(0)
    assert unknown.threshold is None


async def test_a_stuck_stops_resend_keeps_the_weight_possibly_on_while_its_trigger_persists(
    monkeypatch,
):
    """A watchdog stop waits for _cmd_lock past its deadline and is cancelled into FAULT, weight
    possibly on, then sent afresh. The kiosk stays away, so the heartbeat stays stale. The fresh
    write returns: its cutout event goes out once and nothing reports the weight off. The watchdog
    doesn't fire again on later ticks (no second write or event, weight still possibly on). The
    kiosk-disconnect disengage reports nothing off either. A disengage write that fails lets the
    watchdog act once more, still reporting nothing off. A re-init that confirms the board off
    ends that FAULT, and the watchdog acts as usual again."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    bridge, ctrl, log, events, _opened = await _bridge_with_supervision_by_hand(monkeypatch)
    held = False
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        mark = len(log)
        await bridge._cmd_lock.acquire()  # e.g. a hung command that is not a disengage
        held = True
        bridge.last_heartbeat = time.monotonic() - 100.0  # the kiosk is gone
        assert await bridge._check_watchdog()
        stuck = bridge._loop_stop_task
        await asyncio.sleep(0.05)
        await bridge._supervise_loop_stop(time.monotonic() + 10.01)  # past its deadline
        assert await _wait_for(stuck.done)
        fresh = bridge._loop_stop_task
        assert fresh is not None and fresh is not stuck
        bridge._cmd_lock.release()
        held = False
        assert await _wait_for(fresh.done)  # the fresh write returned
        await asyncio.sleep(0.1)  # board samples after it
        cutouts = lambda: [e for e in events if e.get("reason") == "WATCHDOG_HEARTBEAT_TIMEOUT"]
        assert len(cutouts()) == 1
        assert bridge.state == "FAULT" and bridge.weight_enabled is True  # possibly on
        for _ in range(5):  # later ticks, the heartbeat still stale
            assert not await bridge._check_watchdog()
            await bridge._supervise_loop_stop(time.monotonic())
            await asyncio.sleep(0.02)
        assert bridge._loop_stop_task is fresh  # nothing more dispatched
        assert log[mark:].count(("ctrl", "disable_resistance")) == 1
        assert len(cutouts()) == 1
        assert bridge.weight_enabled is True
        await bridge.disengage_automatically()  # e.g. the kiosk's WebSocket closed
        assert log[mark:].count(("ctrl", "disable_resistance")) == 2
        assert bridge.weight_enabled is True  # automatic: reports nothing off here
        assert not await bridge._check_watchdog()  # still held quiet
        real_disable = ctrl.disable_resistance

        def fails():
            ctrl.disable_resistance = real_disable
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.disable_resistance = fails
        with pytest.raises(OSError):
            await bridge._write_disengage(ctrl)  # a disengage write fails
        assert await bridge._check_watchdog()  # the watchdog acts once more
        await bridge._settle_loop_stop()
        assert log[mark:].count(("ctrl", "disable_resistance")) == 3
        assert bridge.weight_enabled is True and len(cutouts()) == 2
        assert not await bridge._check_watchdog()  # and is held quiet again
        bridge.update_heartbeat()
        await bridge.initialize()  # a re-init confirms the board off: FAULT ends
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge._stuck_stop_kinds is None
        await bridge.enable_resistance()
        bridge.last_heartbeat = time.monotonic() - 100.0
        assert await bridge._check_watchdog()  # acts as usual again
        await bridge._settle_loop_stop()
        assert bridge.weight_enabled is False and len(cutouts()) == 3
    finally:
        if held:
            bridge._cmd_lock.release()
        await bridge._settle_loop_stop()


def test_the_current_sample_not_placed_yet_belongs_to_the_chunk_being_decoded():
    """swolectl stores a frame's sample in `telemetry` before it calls the record's callback: a
    confirmation that reads `telemetry` in between finds it not placed yet. It is from the chunk
    being decoded (the reader can't start another read before placing it), so it is placed
    there; an older sample the record never saw is not placed at all."""
    ctrl = SimpleNamespace(telemetry=None)
    rx = _rx_record(ctrl)
    _rx_read(rx, 0, 600)
    mark = rx.mark()  # a write returns
    _rx_read(rx, 0, 600)  # sets the threshold (600)
    _rx_read(rx, 0, 600)  # a chunk starting at 1200: past it by more than a maximal frame
    unseen = SimpleNamespace(device_enabled=False)
    ctrl.telemetry = SimpleNamespace(device_enabled=False)  # stored; on_frame not called yet
    assert rx.position_of(ctrl.telemetry) == (3, 1200)
    assert rx.after(ctrl.telemetry, mark)
    assert rx.position_of(unseen) is None and not rx.after(unseen, mark)


async def test_an_automatic_disengage_queued_before_a_stuck_stop_is_cancelled_is_held(monkeypatch):
    """The kiosk's WebSocket closes while a watchdog stop waits for _cmd_lock: its automatic
    disengage queues behind the lock too. The stop is then cancelled into FAULT, weight possibly
    on. Whether the automatic disengage reports off is decided once it holds the lock: it
    doesn't, though nothing was held when it was queued."""
    monkeypatch.setattr(motor_bridge_mod, "LOOP_STOP_STUCK_SEC", 10.0)
    bridge, ctrl, log, _events, _opened = await _bridge_with_supervision_by_hand(monkeypatch)
    held = False
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        await bridge._cmd_lock.acquire()  # e.g. a hung command that is not a disengage
        held = True
        bridge.last_heartbeat = time.monotonic() - 100.0
        assert await bridge._check_watchdog()
        stuck = bridge._loop_stop_task
        auto = asyncio.ensure_future(bridge.disengage_automatically())  # the kiosk went away
        await asyncio.sleep(0.05)
        assert not bridge._cutoff_stop_held()  # nothing held when it was queued
        await bridge._supervise_loop_stop(time.monotonic() + 10.01)  # past the stop's deadline
        assert await _wait_for(stuck.done)
        assert bridge._cutoff_stop_held()
        bridge._cmd_lock.release()
        held = False
        await auto
        await bridge._settle_loop_stop()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # possibly on: no returned write reported it off
    finally:
        if held:
            bridge._cmd_lock.release()
        await bridge._settle_loop_stop()


async def test_a_pre_write_off_frame_released_from_upstream_never_stops_a_weight_off(monkeypatch):
    """CodeRabbit's case (DECISIONS section 9, the known limit): ticks start failing, and a
    WEIGHT OFF returns without taking effect (the board stays on). Off frames the board sent
    before that write waited upstream of in_waiting (e.g. after a reader backlog) and arrive
    after quiet reads: no host-side reading can tell them from frames sent after the write, so
    the write record reads confirmed. That changes only what is reported: the fail-safe still
    enters FAULT and sends WEIGHT OFF, at its retry rate, and once the board's newer frames
    (latch on) arrive and ticks build again, the uncommanded-engage guard sends it too."""
    bridge, ctrl, log, events = await _failing_frames_bridge(monkeypatch, fault_sec=1.0)
    try:
        await bridge.enable_resistance()
        ctrl.disable_takes_effect = False  # the board stays on whatever is written
        ctrl._new_sample(left_cable_position=None)  # every frame build now raises TypeError
        ctrl.sends_samples = False  # the board's newer frames (latch on) are still on their way
        await bridge.disable_resistance()  # returns: recorded off, though the board is on
        assert bridge.weight_enabled is False
        ctrl.release_upstream(
            device_enabled=False, applied_resistance_lb=0.0, left_cable_position=None
        )
        assert bridge._board_disengage_confirmed()  # the known limit: it can't be told apart
        released = len(log)
        assert await _wait_for(lambda: ("ctrl", "disable_resistance") in log[released:])
        assert bridge.state == "FAULT"  # the fail-safe's, whatever the record says
        await asyncio.sleep(0.7)  # more than two retry intervals
        assert log[released:].count(("ctrl", "disable_resistance")) >= 2

        await bridge._settle_loop_stop()
        newer = len(log)
        ctrl.resume_samples(device_enabled=True, left_cable_position=10.0)  # ticks build again
        assert await _wait_for(
            lambda: ("ctrl", "disable_resistance") in log[newer:], timeout=4.0
        )  # the guard
        assert bridge.state == "FAULT"
        assert not bridge._board_disengage_confirmed()  # the newer frames read the latch on
    finally:
        await _stop_loop(bridge)


async def test_an_idle_reinit_sends_its_disengage_though_the_latch_reads_off():
    """An idle re-init with the weight recorded off and the latch reading off still sends a
    disengage (a redundant one is harmless; no reading proves the board's newest state), and
    stays idle once the board confirms it."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    try:
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        mark = len(log)
        await bridge.initialize()
        assert ("ctrl", "disable_resistance") in log[mark:]
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)
        ctrl.close()


def test_the_kiosk_websocket_closing_sends_weight_off_with_the_weight_recorded_off(monkeypatch):
    """The kiosk's WebSocket going away sends WEIGHT OFF whatever the weight is recorded as:
    a redundant one is harmless, and no reading proves the board's newest state. In Stock mode
    nothing is sent (the daemon doesn't own the port)."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        disengaged = threading.Event()
        disables = AsyncMock(side_effect=lambda *args, **kwargs: disengaged.set())
        monkeypatch.setattr(bridge, "disable_resistance", disables)
        assert bridge.weight_enabled is False
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "ping"})
            _next_of(ws, "pong")
        assert disengaged.wait(5.0)
        disables.assert_awaited_once()

        disengaged.clear()
        state = bridge.state
        bridge.state = "STOCK_MODE"
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "ping"})
                _next_of(ws, "pong")
            assert not disengaged.wait(0.5)
        finally:
            bridge.state = state
        disables.assert_awaited_once()


@pytest.mark.parametrize("latch", ["off", "on", "unknown"])
async def test_an_automatic_weight_off_during_a_bring_up_goes_past_its_lock(monkeypatch, latch):
    """With the weight recorded off, an automatic WEIGHT OFF during a bring-up (the kiosk's
    WebSocket closing, e.g. its background socket reconnecting during Stock -> Custom) goes past
    the bring-up's lock at once, whatever the latch reads: a reading of off may be stale, and the
    bring-up's own disengage only follows its handshake, which can take seconds. Sent during the
    handshake, it comes before the bring-up's own disengage, so a latch that reads off still lets
    the bring-up confirm off and end idle."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)  # the guard waits
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    _slow_handshake(ctrl, 0.5)
    try:
        assert bridge.weight_enabled is False
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(lambda: bridge._bring_up_active)
        assert bridge.automatic_disengage_wanted()
        if latch == "on":
            ctrl._new_sample(device_enabled=True)  # e.g. a firmware-handled button
        elif latch == "unknown":
            ctrl.sends_samples = False
            with ctrl._sample_lock:
                ctrl._publish(device_enabled=None)  # e.g. a fresh link with no reading yet
        auto = asyncio.ensure_future(bridge.disengage_automatically())
        assert await _wait_for(lambda: auto.done())  # past the lock, during the handshake
        assert not init.done()
        assert log[mark:].count(("ctrl", "disable_resistance")) == 1  # before the re-init's own
        ctrl.sends_samples = True
        if latch == "off":
            await init
            assert bridge.state == "IDLE_WEIGHT_OFF"
            # The automatic one, then the re-init's own after its handshake.
            assert log[mark:].count(("ctrl", "disable_resistance")) == 2
            assert bridge.weight_enabled is False
        else:
            # The fake board turns off on it, so the bring-up may confirm off or not: only when
            # the WEIGHT OFF went out is the point here.
            await asyncio.gather(init, return_exceptions=True)
    finally:
        await _stop_loop(bridge)


async def test_a_maintenance_lock_acquire_sends_weight_off_with_the_weight_recorded_off():
    """A maintenance-lock acquire sends WEIGHT OFF whatever the weight is recorded as (no reading
    proves the board's newest state; a redundant disengage is harmless), and stays idle."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    try:
        assert bridge.weight_enabled is False
        mark = len(log)
        result = await bridge.set_maintenance_lock(True)
        assert ("ctrl", "disable_resistance") in log[mark:]
        assert result["maintenance_locked"] is True and result["weight_enabled"] is False
        mark = len(log)
        await bridge.set_maintenance_lock(False)
        assert ("ctrl", "disable_resistance") not in log[mark:]  # a release sends nothing
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("link", ["writable", "read_only"])
async def test_a_release_whose_disengage_fails_never_reports_the_weight_off(link):
    """A release to Stock mode whose own disengage fails on a live link (a write timeout here: not
    a link error, so the link isn't lost, and no earlier write is running) counts the weight as
    possibly on: nothing
    confirms the board is off. A read-only link can't send one: its record is left as it was."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    if link == "read_only":
        cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    try:
        if link == "writable":
            await bridge.enable_resistance()
            assert bridge.weight_enabled is True

            def disable_times_out():
                log.append(("ctrl", "disable_resistance"))
                raise TimeoutError("write timed out")

            ctrl.disable_resistance = disable_times_out
        else:
            bridge.weight_enabled = True  # possibly on, e.g. after a FAULT

            def refused():
                raise RuntimeError("motor commands are disabled by SafetyPolicy")

            ctrl.disable_resistance = refused
        assert not bridge._link_lost
        await bridge.release_port()
        assert bridge.state == "STOCK_MODE"
        assert bridge.weight_enabled is True  # never reported off without a disengage
    finally:
        await _stop_loop(bridge)


def test_rx_order_drops_open_marks_no_one_holds():
    """While reads never settle (the pending count unknown, or never quiet twice), marks wait.
    One that no caller or write record holds any more is dropped, so failed WEIGHT OFF attempts
    don't pile up marks; one still held keeps waiting and gets its threshold."""
    rx = motor_bridge_mod._RxOrder()
    kept = rx.mark()
    for _ in range(1000):
        rx.mark()  # e.g. a failed write's mark that no caller receives
        rx.on_read_pending(rx.on_read_issue(), None)
    assert len(rx._open_marks) == 1
    assert kept.threshold is None
    rx.on_read_pending(rx.on_read_issue(), 0)
    rx.on_read_pending(rx.on_read_issue(), 0)
    assert kept.threshold is not None
    assert rx._open_marks == []


async def test_disabling_experimental_modes_writes_no_profile_until_the_next_enable():
    """Disabling experimental modes with the weight confirmed off shows the standard profile at
    once but writes nothing to the motor: the confirmation may rest on a stale off frame, and a
    profile write to a board still on would change the curve mid-lift. The standard profile is
    written right before the next enable."""
    from swolectl.messages import ResistanceMode, ResistanceProfile

    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def configure(profile):
        log.append(("ctrl", "configure_resistance"))
        ctrl.configured_profile = profile

    ctrl.configure_resistance = configure
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    try:
        await bridge.set_experimental_modes_enabled(True)
        await bridge.set_target_weight(40.0, "perturbation", 25)
        await bridge.enable_resistance()
        await bridge.disable_resistance()
        assert await _wait_for(bridge._board_disengage_confirmed)
        mark = len(log)
        res = await bridge.set_experimental_modes_enabled(False)
        assert res["profile_mode"] == "standard"
        assert bridge.modifier_pct == 0
        assert bridge._pending_experimental_revert is True
        assert not [e for e in log[mark:] if e[1] == "configure_resistance"]  # nothing written
        await bridge.enable_resistance()
        writes = [e[1] for e in log[mark:] if e[1] in ("configure_resistance", "enable_resistance")]
        assert writes[:2] == ["configure_resistance", "enable_resistance"]
        assert ctrl.configured_profile == ResistanceProfile.for_mode(40.0, ResistanceMode.BASIC)
        assert bridge._pending_experimental_revert is False
    finally:
        await _stop_loop(bridge)


async def test_a_profile_chosen_after_an_experimental_opt_out_is_kept_at_the_next_enable():
    """Opting out of experimental modes with the weight off defers the revert to the next
    enable. A supported profile the lifter then chooses (Chains here), once written, ends that
    pending revert: the next enable engages Chains, not Standard. A profile write that fails
    leaves the revert pending."""
    from swolectl.messages import ResistanceMode, ResistanceProfile

    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    fail = {"on": False}

    def configure(profile):
        log.append(("ctrl", "configure_resistance"))
        if fail["on"]:
            raise OSError(5, "write failed: [Errno 5] I/O error")
        ctrl.configured_profile = profile

    ctrl.configure_resistance = configure
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    try:
        await bridge.set_experimental_modes_enabled(True)
        await bridge.set_target_weight(40.0, "perturbation", 25)
        assert await _wait_for(bridge._board_disengage_confirmed)
        await bridge.set_experimental_modes_enabled(False)
        assert bridge._pending_experimental_revert is True
        fail["on"] = True
        with pytest.raises(OSError):
            await bridge.set_target_weight(40.0, "chains", 30)
        assert bridge._pending_experimental_revert is True  # nothing replaced it
        fail["on"] = False
        await bridge.set_target_weight(40.0, "chains", 30)
        assert bridge._pending_experimental_revert is False
        chains = ctrl.configured_profile
        await bridge.enable_resistance()
        assert bridge.profile_mode == "chains"
        # Chains again (every enable resends the current profile first), not Standard
        assert ctrl.configured_profile == chains
        assert ctrl.configured_profile != ResistanceProfile.for_mode(40.0, ResistanceMode.BASIC)
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("link", ["writable", "read_only"])
async def test_a_failed_weight_off_with_the_weight_recorded_off_counts_it_possibly_on(link):
    """An automatic WEIGHT OFF with the weight recorded off (e.g. the kiosk's WebSocket closing)
    whose write fails on a link that can send one leaves the weight possibly on, not just FAULT:
    /health must not report it off, and the watchdogs keep retrying the disengage. A read-only
    link can't send one: its record is left as it was."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    if link == "read_only":
        cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    try:
        assert bridge.weight_enabled is False

        def disable_times_out():
            log.append(("ctrl", "disable_resistance"))
            raise TimeoutError("write timed out")  # not a link error: the link stays up

        ctrl.disable_resistance = disable_times_out
        with pytest.raises(Exception):
            await bridge._disable_resistance_unlocked()
        assert bridge.state == "FAULT"
        assert not bridge._link_lost
        assert bridge.weight_enabled is (link == "writable")
    finally:
        await _stop_loop(bridge)


async def test_a_maintenance_acquire_after_a_stuck_stop_keeps_the_weight_possibly_on():
    """After a stuck stop's FAULT (the weight counted possibly on), a maintenance-lock acquire
    still sends WEIGHT OFF, but like the cutoffs it reports nothing off: a returned write is not
    proof the board disengaged."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    try:
        bridge._stuck_stop_kinds = {"watchdog"}  # as _supervise_loop_stop() leaves it
        bridge.state = "FAULT"
        bridge.weight_enabled = True
        assert bridge._cutoff_stop_held()
        mark = len(log)
        await bridge.set_maintenance_lock(True)
        assert ("ctrl", "disable_resistance") in log[mark:]
        assert bridge.maintenance_locked is True
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def _cancel_and_join(task) -> None:
    """Test cleanup: cancel a test-owned task if it is still pending and wait for it to end,
    before the fakes it uses are restored or the telemetry loop is stopped."""
    if task is None:
        return
    if not task.done():
        task.cancel()
    # asyncio.wait() doesn't cancel the task if the test itself is cancelled (e.g. a timeout),
    # so that cancellation propagates instead of being taken for the task's own.
    await asyncio.wait([task], timeout=15.0)
    if task.done() and not task.cancelled():
        task.exception()  # retrieved, so nothing is logged as unhandled


@pytest.mark.parametrize(
    "cancelled",
    [
        "before_confirmation",
        "after_confirmation",
        "latch_on_after_confirmation",
        "off_failed",
        "other_off_unconfirmed",
        "other_off_unconfirmed_then_fails",
        "mid_settle",
    ],
)
async def test_a_cancelled_idle_reinit_with_its_disengage_unconfirmed_counts_the_weight_on(
    monkeypatch, cancelled
):
    """An idle re-init (the weight recorded off, the latch reading off) sends its own disengage.
    Cancelled after that write returned and before any sample placed after it read the latch off
    (here none arrives), it stays in FAULT with the weight possibly on: an unconfirmed write is no
    proof the board is off. One such sample is not enough either: until its settle window has
    completed, a cancelled re-init still counts the weight possibly on (mid_settle). Cancelled once
    the board confirmed it (the window completed), the weight stays recorded off (FAULT, as any cancelled bring-up), unless
    the board then reads its latch on, a WEIGHT OFF sent past its lock failed, or one returned
    and no sample since confirms it (the shared record decides, not the re-init's own
    confirmation); also when the re-init fails instead of being cancelled. Cancelled after a
    sample placed after its write reads off but before its settle window completed, it is not
    confirmed either (mid_settle)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    if cancelled == "mid_settle":
        monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_SETTLE_SEC", 60.0)  # never settles
        monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 60.0)  # nor times out
    init = None
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert bridge._read_only_latch_off()
        real_disable = ctrl.disable_resistance

        def disable_then_quiet():
            real_disable()
            if cancelled == "before_confirmation":
                ctrl.sends_samples = False  # no sample after the write: nothing confirms it

        ctrl.disable_resistance = disable_then_quiet
        confirming = asyncio.Event()
        real_wait = bridge._wait_for_board_resistance_off

        async def signalled_wait(*args, **kwargs):
            confirming.set()  # the re-init's own write has returned; it waits for a sample
            return await real_wait(*args, **kwargs)

        monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", signalled_wait)
        finishing, proceed = asyncio.Event(), asyncio.Event()

        async def held_finish(*args, **kwargs):
            finishing.set()  # confirmed; the arm queries would run now
            await proceed.wait()
            raise RuntimeError("test: arm queries failed")

        if cancelled not in ("before_confirmation", "mid_settle"):
            monkeypatch.setattr(bridge, "_bring_up_finish", held_finish)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.wait_for(confirming.wait(), timeout=5.0)
        if cancelled == "before_confirmation":
            assert not init.done()
        elif cancelled == "mid_settle":
            # A sample placed after its write reads off: the shared record confirms it, but the
            # settle window (several samples over LINK_DISENGAGE_SETTLE_SEC) hasn't completed.
            assert await _wait_for(bridge._latest_disengage_write_confirmed)
            assert not init.done()
        else:
            await asyncio.wait_for(finishing.wait(), timeout=5.0)
            if cancelled == "latch_on_after_confirmation":
                ctrl._new_sample(device_enabled=True)  # the board latched on by itself
                assert await _wait_for(bridge._hardware_reports_engaged)
            elif cancelled == "off_failed":

                def fails():
                    raise TimeoutError("write timed out")

                ctrl.disable_resistance = fails
                with pytest.raises(TimeoutError):  # a fail-safe write past the re-init's lock
                    await bridge._disengage_during_bring_up(report_off=False)
                assert bridge.weight_enabled is False  # the fail-safe's write leaves it
            elif cancelled.startswith("other_off_unconfirmed"):
                ctrl.sends_samples = False  # nothing confirms the next write
                await bridge._disengage_during_bring_up()  # e.g. a kiosk disconnect's
                assert bridge.weight_enabled is False  # its write returned (D2)
                assert not bridge._latest_disengage_write_confirmed()
        if cancelled == "other_off_unconfirmed_then_fails":
            proceed.set()
            with pytest.raises(RuntimeError, match="arm queries failed"):
                await asyncio.wait_for(init, timeout=5.0)
        else:
            init.cancel()
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(init, timeout=5.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is (cancelled != "after_confirmation")
    finally:
        await _cancel_and_join(init)
        ctrl.sends_samples = True
        ctrl.__dict__.pop("disable_resistance", None)  # the class's write again
        await _stop_loop(bridge)


@pytest.mark.parametrize("seen", ["latch_on", "off_refused", "latch_on_then_fails"])
async def test_a_cancelled_read_only_reinit_counts_the_weight_possibly_on_from_what_it_saw(
    monkeypatch, seen
):
    """On a read-only link an idle re-init sends no disengage, so no write record decides.
    Cancelled while the board reads its latch on, or after a WEIGHT OFF sent past its lock was
    refused, it stays in FAULT with the weight possibly on; so does one that fails (here its arm
    queries) while the latch reads on, though it started idle."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    init = None
    try:
        assert bridge._read_only_link()
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        finishing = asyncio.Event()

        proceed = asyncio.Event()

        async def held_finish(*args, **kwargs):
            finishing.set()
            await proceed.wait()
            raise RuntimeError("test: arm queries failed")

        monkeypatch.setattr(bridge, "_bring_up_finish", held_finish)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.wait_for(finishing.wait(), timeout=5.0)
        if seen.startswith("latch_on"):
            ctrl._new_sample(device_enabled=True)  # the board latched on by itself
            assert await _wait_for(bridge._hardware_reports_engaged)
        else:

            def refused():
                raise RuntimeError("test: motor commands refused (read-only)")

            ctrl.disable_resistance = refused
            with pytest.raises(RuntimeError, match="refused"):
                await bridge._disengage_during_bring_up()
            assert bridge.weight_enabled is False  # read-only: its record is left as it was
        if seen == "latch_on_then_fails":
            proceed.set()
            with pytest.raises(RuntimeError, match="arm queries failed"):
                await asyncio.wait_for(init, timeout=5.0)
        else:
            init.cancel()
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(init, timeout=5.0)
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        await _cancel_and_join(init)
        ctrl.__dict__.pop("disable_resistance", None)
        await _stop_loop(bridge)


@pytest.mark.parametrize("kind", ["weight_off", "maintenance", "failsafe"])
async def test_a_weight_off_cancelled_during_its_write_counts_the_weight_possibly_on(kind):
    """A disengage write whose caller is cancelled after it started (a WEIGHT OFF or maintenance
    request cancelled, e.g. at shutdown) is recorded as failed: nothing confirms it. Like a write
    that fails, it enters FAULT, and one that would have reported the weight off leaves it
    possibly on instead, also when it was recorded off. The fail-safe's own write leaves
    weight_enabled as it was."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    in_write, gate = _held_write(ctrl)
    task = None
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        if kind == "weight_off":
            task = asyncio.ensure_future(bridge.disable_resistance())
        elif kind == "maintenance":
            task = asyncio.ensure_future(bridge.set_maintenance_lock(True))
        else:
            task = asyncio.ensure_future(bridge._disable_resistance_unlocked(report_off=False))
        assert await _wait_for(in_write.is_set)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is (kind != "failsafe")
        assert bridge._off_write_failed is True
        if kind == "maintenance":
            assert bridge.maintenance_locked is True
        gate.set()
        assert await _wait_for(lambda: not bridge._off_write_started)
        assert bridge.state == "FAULT" and bridge.weight_enabled is (kind != "failsafe")
    finally:
        gate.set()
        await _cancel_and_join(task)
        await _stop_loop(bridge)


@pytest.mark.parametrize(
    "cancelled",
    ["before_its_disengage", "during_its_disengage", "mid_settle", "after_its_confirmation"],
)
async def test_a_cancelled_reconnect_counts_the_weight_possibly_on_once_its_disengage_was_sent(
    monkeypatch, cancelled
):
    """A reconnect cancelled (e.g. at shutdown) stays in FAULT with the link lost. If its own
    disengage was already sent, nothing confirmed it: the weight counts as possibly on, also when
    it was recorded off; also after an off sample placed after it, while its settle window
    hasn't completed (mid_settle). Cancelled before that write, nothing new was sent, and
    cancelled after the board confirmed it (during the arm queries) it has its proof: the record
    stays."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    good = LinkFakeController("good", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=ctrl,
        controller_factory=lambda port: good,
    )
    await bridge.initialize()
    await _stop_loop(bridge)
    bridge._loop_task = None
    in_write, gate = _held_write(good)
    handshake = asyncio.Event()
    task = other = None
    try:
        await bridge._on_link_lost("test: link down")
        assert bridge.state == "FAULT" and bridge.weight_enabled is False  # recorded off
        if cancelled == "before_its_disengage":
            real_handshake = bridge._bring_up_handshake

            async def held_handshake():
                handshake.set()
                await asyncio.sleep(30.0)
                await real_handshake()

            monkeypatch.setattr(bridge, "_bring_up_handshake", held_handshake)
        elif cancelled == "mid_settle":
            monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_SETTLE_SEC", 60.0)
            monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 60.0)
            gate.set()  # its write returns at once; off samples follow, the window never settles
        elif cancelled == "after_its_confirmation":
            gate.set()  # its write returns at once; the board's samples confirm it
            finishing = asyncio.Event()

            async def held_finish(*args, **kwargs):
                finishing.set()  # confirmed; the arm queries would run now
                await asyncio.sleep(30.0)

            monkeypatch.setattr(bridge, "_bring_up_finish", held_finish)
        task = asyncio.ensure_future(bridge._try_reconnect())
        if cancelled == "before_its_disengage":
            await asyncio.wait_for(handshake.wait(), timeout=5.0)
        elif cancelled == "after_its_confirmation":
            await asyncio.wait_for(finishing.wait(), timeout=5.0)
            assert bridge._latest_disengage_write_confirmed()
        elif cancelled == "mid_settle":
            assert await _wait_for(lambda: in_write.is_set() and bridge._latest_disengage_write_confirmed())
            assert not task.done()
        else:
            assert await _wait_for(in_write.is_set)
        task.cancel()
        if cancelled == "during_its_disengage":
            # Cancelled, the reconnect keeps _cmd_lock until its write has finished: a second
            # acquirer gets it only after the fake write's release.
            other = asyncio.ensure_future(bridge._cmd_lock.acquire())
            for _ in range(20):
                await asyncio.sleep(0)
            assert bridge._cmd_lock.locked() and not other.done() and not task.done()
            good.sends_samples = False  # no sample after the write: nothing confirms it
            gate.set()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(task, timeout=5.0)
        if other is not None:
            assert await asyncio.wait_for(other, timeout=5.0) is True  # only now
            bridge._cmd_lock.release()
            other = None
        assert bridge.state == "FAULT" and bridge._link_lost is True
        assert bridge.weight_enabled is (cancelled in ("during_its_disengage", "mid_settle"))
    finally:
        gate.set()
        await _cancel_and_join(task)
        if other is not None:
            await _cancel_and_join(other)
            if other.done() and not other.cancelled() and bridge._cmd_lock.locked():
                bridge._cmd_lock.release()
        good.sends_samples = True
        await bridge._settle_loop_stop()
        await _stop_loop(bridge)


@pytest.mark.parametrize(
    "failed",
    [
        "before_its_disengage",
        "its_disengage",
        "settle_incomplete",
        "after_its_confirmation",
        "latch_on_after_confirmation",
    ],
)
async def test_a_failed_reconnect_judges_the_weight_by_the_latest_disengage_record(
    monkeypatch, failed
):
    """A reconnect whose own disengage was sent and that then failed, with the latest write
    unconfirmed, stays in FAULT with the link lost and the weight possibly on, also when it was
    recorded off; that verdict is recorded before the controller's close (which awaits). One
    that failed before sending it (here its handshake) sent nothing new, and one whose write the
    board confirmed before a later step failed (here the new reader died) has its proof: the
    record stays, unless the board then reads its latch on. One whose write is followed by an off
    sample but whose settle window never completes (the confirmation wait times out) has none:
    possibly on, before the next attempt."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(MotorBridge, "UNCOMMANDED_LATCH_GRACE_SEC", 60.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    good = LinkFakeController("good", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=ctrl,
        controller_factory=lambda port: good,
    )
    await bridge.initialize()
    await _stop_loop(bridge)
    bridge._loop_task = None
    at_timeout: list = []
    try:
        await bridge._on_link_lost("test: link down")
        assert bridge.state == "FAULT" and bridge.weight_enabled is False  # recorded off
        if failed == "before_its_disengage":

            async def handshake_fails():
                raise RuntimeError("test: handshake failed")

            monkeypatch.setattr(bridge, "_bring_up_handshake", handshake_fails)
        elif failed == "settle_incomplete":
            monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_SETTLE_SEC", 60.0)
            monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
            real_wait = bridge._wait_for_board_resistance_off

            async def timed_out_wait(*args, **kwargs):
                try:
                    return await real_wait(*args, **kwargs)
                finally:
                    # The record confirms the write by then: refused for the window alone.
                    at_timeout.append(bridge._latest_disengage_write_confirmed())

            monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", timed_out_wait)
        elif failed == "its_disengage":

            def write_fails():
                good._write("disable_resistance")
                raise TimeoutError("write timed out")

            good.disable_resistance = write_fails
        else:

            def reader_died():
                if failed == "latch_on_after_confirmation":
                    good._new_sample(device_enabled=True)  # its last sample reads the latch on
                return True

            monkeypatch.setattr(bridge, "_controller_link_dead", reader_died)
        at_close: list = []
        real_close = good.close

        def recording_close():
            at_close.append((bridge.state, bridge.weight_enabled))
            real_close()

        good.close = recording_close
        assert await bridge._try_reconnect() is False
        assert bridge.state == "FAULT" and bridge._link_lost is True
        possibly_on = failed in ("its_disengage", "settle_incomplete", "latch_on_after_confirmation")
        if failed == "settle_incomplete":
            assert at_timeout == [True]
        assert bridge.weight_enabled is possibly_on
        assert at_close == [("FAULT", possibly_on)]  # recorded before the close
    finally:
        await bridge._settle_loop_stop()
        await _stop_loop(bridge)



# --- Motor board thermal sample (0x1018): read-only decode into /health -------------------------

import logging

from src.motor_bridge import (
    MSG_THERMAL_SAMPLE,
    THERMAL_LOG_INTERVAL_SEC,
    THERMAL_MAX_LOCATIONS,
    decode_thermal_sample,
)
from swolectl import Controller
from swolectl.frame import Frame

# motor 31.2 C, driver 40.5 C, shunt 28.7 C, MCU -5.3 C, fan 35 %, 1820 rpm, location 0, written
# out byte by byte (little-endian) so the test doesn't share the decoder's struct format.
_THERMAL_HEX = "3801" "9501" "1f01" "cbff" "2300" "1c07" "0000"
_THERMAL_KEYS = {"motor_c", "driver_c", "shunt_c", "mcu_c", "fan_pct", "fan_rpm", "location"}


def _thermal_payload(location: int = 0, fan_pct: int = 35, fan_rpm: int = 1820) -> bytes:
    raw = bytearray(bytes.fromhex(_THERMAL_HEX))
    raw[8:10] = fan_pct.to_bytes(2, "little")
    raw[10:12] = fan_rpm.to_bytes(2, "little")
    raw[12:14] = location.to_bytes(2, "little")
    return bytes(raw)


def _thermal_frame(payload: bytes) -> SimpleNamespace:
    return SimpleNamespace(message_type=MSG_THERMAL_SAMPLE, payload=payload, source=1)


def _thermal_bridge() -> MotorBridge:
    return MotorBridge(make_test_config(mock_mode=False), controller=SimpleNamespace())


def _only_thermal(bridge: MotorBridge) -> dict:
    status = bridge.get_thermal_status()
    assert isinstance(status, list) and len(status) == 1
    return status[0]


def test_decode_thermal_sample_known_vector_with_negative_temperature():
    sample = decode_thermal_sample(bytes.fromhex(_THERMAL_HEX))
    assert sample == {
        "motor_c": pytest.approx(31.2),
        "driver_c": pytest.approx(40.5),
        "shunt_c": pytest.approx(28.7),
        "mcu_c": pytest.approx(-5.3),
        "fan_pct": 35,
        "fan_rpm": 1820,
        "location": 0,
    }
    # Temperatures are signed, fan and location unsigned: 0xffff is -0.1 C but 65535 rpm.
    edge = decode_thermal_sample(bytes.fromhex("ffff" "0080" "ff7f" "0000" "6400" "ffff" "0100"))
    assert edge["motor_c"] == pytest.approx(-0.1)
    assert edge["driver_c"] == pytest.approx(-3276.8)
    assert edge["shunt_c"] == pytest.approx(3276.7)
    assert edge["mcu_c"] == 0.0
    assert (edge["fan_pct"], edge["fan_rpm"], edge["location"]) == (100, 65535, 1)


@pytest.mark.parametrize("size", [0, 1, 12, 13, 15, 16, 28])
def test_decode_thermal_sample_rejects_other_lengths(size):
    with pytest.raises(ValueError, match="0x1018"):
        decode_thermal_sample(bytes(size))


def test_thermal_sample_kept_with_age_and_bad_lengths_ignored_and_logged_once(caplog):
    bridge = _thermal_bridge()
    assert bridge.get_thermal_status() is None  # nothing until the board sends a sample

    caplog.set_level(logging.INFO, logger="src.motor_bridge")
    for bad in (b"", bytes(13), bytes(15), bytes(28)):
        bridge._on_swolectl_frame(_thermal_frame(bad))  # must not raise
    assert bridge.get_thermal_status() is None
    warnings = [r for r in caplog.records if "THERMAL_SAMPLE (0x1018) ignored" in r.getMessage()]
    assert len(warnings) == 1  # once, not once per frame

    bridge._on_swolectl_frame(_thermal_frame(bytes.fromhex(_THERMAL_HEX)))
    status = _only_thermal(bridge)
    assert set(status) == _THERMAL_KEYS | {"age_s"}
    assert status["mcu_c"] == pytest.approx(-5.3)
    assert status["fan_pct"] == 35 and status["fan_rpm"] == 1820
    assert 0.0 <= status["age_s"] < 1.0

    # A bad sample after a good one keeps the good one (and logs nothing more).
    bridge._on_swolectl_frame(_thermal_frame(bytes(13)))
    assert _only_thermal(bridge)["fan_rpm"] == 1820
    assert len([r for r in caplog.records if "ignored" in r.getMessage()]) == 1
    # The thermal sample is no auxiliary frame for the diagnostics list.
    assert bridge._recent_aux_frames == []


def test_thermal_samples_are_kept_per_location_and_the_table_is_bounded(caplog):
    bridge = _thermal_bridge()
    caplog.set_level(logging.INFO, logger="src.motor_bridge")
    bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(location=1, fan_rpm=1500)))
    bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(location=0, fan_rpm=1820)))
    bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(location=1, fan_rpm=1600)))
    status = bridge.get_thermal_status()
    # One entry per location, sorted, each the latest for its motor (no flipping between them).
    assert [(s["location"], s["fan_rpm"]) for s in status] == [(0, 1820), (1, 1600)]
    assert all(set(s) == _THERMAL_KEYS | {"age_s"} for s in status)

    for location in range(2, 40):
        bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(location=location)))
    status = bridge.get_thermal_status()
    assert [s["location"] for s in status] == list(range(THERMAL_MAX_LOCATIONS))
    extra = [r for r in caplog.records if "for location" in r.getMessage()]
    assert len(extra) == 1  # logged once
    # A known location still updates once the table is full.
    bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(location=1, fan_rpm=1700)))
    assert bridge.get_thermal_status()[1]["fan_rpm"] == 1700


def test_thermal_sample_age_grows_while_no_new_sample_arrives():
    bridge = _thermal_bridge()
    bridge._on_swolectl_frame(_thermal_frame(bytes.fromhex(_THERMAL_HEX)))
    sample, received_at = bridge._thermal_samples[0]
    bridge._thermal_samples = {0: (sample, received_at - 90.0)}  # as if it came 90 s ago
    stale = _only_thermal(bridge)
    assert 90.0 <= stale["age_s"] < 91.0
    assert stale["fan_rpm"] == 1820  # the values stay; the age tells it's old

    bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(fan_rpm=900)))
    fresh = _only_thermal(bridge)
    assert fresh["fan_rpm"] == 900 and fresh["age_s"] < 1.0


def test_thermal_log_line_is_rate_limited_per_location(caplog):
    bridge = _thermal_bridge()
    caplog.set_level(logging.INFO, logger="src.motor_bridge")

    def thermal_lines() -> list:
        return [r.getMessage() for r in caplog.records if r.getMessage().startswith("MCB thermal:")]

    for _ in range(5):
        bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(location=0)))
        bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(location=1)))
    assert len(thermal_lines()) == 2  # the first sample of each location, then quiet
    for location in (0, 1):
        bridge._thermal_last_log_ts[location] -= THERMAL_LOG_INTERVAL_SEC
    bridge._on_swolectl_frame(_thermal_frame(_thermal_payload(location=0)))
    assert len(thermal_lines()) == 3
    assert thermal_lines()[-1].endswith("fan=35% 1820rpm loc=0")


def test_thermal_sample_handling_never_raises_into_the_reader_thread(monkeypatch, caplog):
    bridge = _thermal_bridge()

    def broken_decode(payload):
        raise RuntimeError("unexpected")

    monkeypatch.setattr(motor_bridge_mod, "decode_thermal_sample", broken_decode)
    caplog.set_level(logging.INFO, logger="src.motor_bridge")
    for _ in range(3):
        bridge._on_swolectl_frame(_thermal_frame(bytes.fromhex(_THERMAL_HEX)))  # must not raise
    assert bridge.get_thermal_status() is None
    failed = [r for r in caplog.records if "handling failed" in r.getMessage()]
    assert len(failed) == 1 and failed[0].levelno == logging.WARNING  # visible once, then quiet


def test_thermal_sample_touches_no_controller_and_no_client_callback():
    bridge = _thermal_bridge()
    ctrl = MagicMock()
    bridge._controller = ctrl
    relayed: list = []
    bridge._ble_button_callbacks = [relayed.append]
    for payload in (bytes.fromhex(_THERMAL_HEX), bytes(13), _thermal_payload(location=1)):
        bridge._on_swolectl_frame(_thermal_frame(payload))
    assert len(bridge.get_thermal_status()) == 2
    assert ctrl.mock_calls == []  # no command, no read, nothing on the controller
    assert relayed == []  # nothing relayed to the clients (the event loop)


class _RecordingTransport:
    """swolectl transport fake: hands the reader the queued byte chunks, records every write."""

    def __init__(self, chunks: list):
        self._chunks = queue.Queue()
        for chunk in chunks:
            self._chunks.put(chunk)
        self.writes: list = []

    def read(self, size: int = 512) -> bytes:
        try:
            return self._chunks.get(timeout=0.02)
        except queue.Empty:
            return b""

    def write(self, data: bytes) -> int:
        self.writes.append(bytes(data))
        return len(data)

    def close(self) -> None:
        pass


def test_thermal_samples_through_swolectl_send_nothing_to_the_board():
    """Read only: thermal samples (good and malformed) arriving through swolectl's real reader and
    frame callback write no byte to the board, call no controller command, and leave the reader
    running."""
    chunks = [
        Frame(MSG_THERMAL_SAMPLE, _thermal_payload(), source=1, destination=7).encode(),
        Frame(MSG_THERMAL_SAMPLE, bytes(13), source=1, destination=7).encode(),
        Frame(MSG_THERMAL_SAMPLE, bytes(15), source=1, destination=7).encode(),
        Frame(MSG_THERMAL_SAMPLE, _thermal_payload(fan_pct=60), source=1, destination=7).encode(),
    ]
    transport = _RecordingTransport(chunks)
    # Motor commands allowed, as on a live Tonal, so a stray write would not be refused first.
    ctrl = Controller(
        "/dev/null",
        safety=SafetyPolicy(allow_motor_commands=True, disable_on_close=False),
        transport_factory=lambda port: transport,
    )
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    ctrl.add_frame_callback(bridge._on_swolectl_frame)
    calls: list = []
    for name in ("send_raw", "enable_resistance", "disable_resistance", "configure_resistance"):
        if hasattr(ctrl, name):
            real = getattr(ctrl, name)

            def record(*args, _name=name, _real=real, **kwargs):
                calls.append(_name)
                return _real(*args, **kwargs)

            setattr(ctrl, name, record)
    ctrl.open()
    try:
        deadline = time.monotonic() + 5.0
        while time.monotonic() < deadline:
            status = bridge.get_thermal_status()
            if status is not None and status[0]["fan_pct"] == 60:
                break
            time.sleep(0.01)
        status = bridge.get_thermal_status()
        assert status is not None and status[0]["fan_pct"] == 60  # the last good sample
        assert ctrl._thread is not None and ctrl._thread.is_alive()  # reader survived bad lengths
    finally:
        ctrl.close()
    assert transport.writes == []  # zero bytes sent to the board
    assert calls == []


def test_health_reports_thermal_null_then_the_latest_sample(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True
    monkeypatch.setattr(daemon_main, "load_config", lambda path=None: make_test_config(mock_mode=True))

    with TestClient(daemon_main.app) as client:
        body = client.get("/health").json()
        assert "thermal" in body and body["thermal"] is None
        before = dict(body)

        daemon_main.motor._on_swolectl_frame(_thermal_frame(bytes.fromhex(_THERMAL_HEX)))
        body = client.get("/health").json()
        assert isinstance(body["thermal"], list) and len(body["thermal"]) == 1
        thermal = body["thermal"][0]
        assert set(thermal) == _THERMAL_KEYS | {"age_s"}
        assert thermal["motor_c"] == pytest.approx(31.2)
        assert thermal["driver_c"] == pytest.approx(40.5)
        assert thermal["shunt_c"] == pytest.approx(28.7)
        assert thermal["mcu_c"] == pytest.approx(-5.3)
        assert (thermal["fan_pct"], thermal["fan_rpm"], thermal["location"]) == (35, 1820, 0)
        assert 0.0 <= thermal["age_s"] < 5.0
        # Every other /health field is unchanged by a thermal sample.
        assert {k: v for k, v in body.items() if k != "thermal"} == {
            k: v for k, v in before.items() if k != "thermal"
        }

        sample, received_at = daemon_main.motor._thermal_samples[0]
        daemon_main.motor._thermal_samples = {0: (sample, received_at - 300.0)}
        assert client.get("/health").json()["thermal"][0]["age_s"] >= 300.0


class ProfileFakeController:
    """swolectl-like controller that records profile / enable / disable writes in order.

    Each write returns a frame with a sequence number, like swolectl's Controller. With
    ``latches`` False the board takes the enable write but its latch (device_enabled) stays off.
    """

    def __init__(self, latches: bool = True, configured: bool = True):
        self.calls: list = []
        self.latches = latches
        self.seq = 0
        # configured: the controller already holds a profile from an earlier set in this daemon
        # run. A freshly opened swolectl Controller (daemon start, link reconnect) has none.
        self.configured_profile = SimpleNamespace(base_tenths_lb=200) if configured else None
        self.telemetry = SimpleNamespace(device_enabled=False, applied_resistance_lb=0.0)

    def _frame(self):
        frame = SimpleNamespace(sequence=self.seq)
        self.seq += 1
        return frame

    def configure_resistance(self, profile):
        self.calls.append(("profile", profile.base_tenths_lb / 10.0))
        self.configured_profile = profile
        return self._frame()

    def enable_resistance(self):
        self.calls.append(("enable",))
        if self.latches:
            lb = self.configured_profile.base_tenths_lb / 10.0
            self.telemetry = SimpleNamespace(device_enabled=True, applied_resistance_lb=lb)
        return self._frame()

    def disable_resistance(self):
        self.calls.append(("disable",))
        self.telemetry = SimpleNamespace(device_enabled=False, applied_resistance_lb=0.0)
        return self._frame()


def _live_bridge(ctrl) -> MotorBridge:
    _rx_record(ctrl)  # as on hardware, before any write whose confirmation is checked
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"
    return bridge


def _board_frame(ctrl, **changes) -> None:
    """The board's next telemetry frame, sent after the writes made so far (see _rx_deliver)."""
    _rx_deliver(ctrl, SimpleNamespace(**dict(vars(ctrl.telemetry), **changes)))


# --- Mode switch: disengage first, hold engages until the switch has finished ---


def _fake_su(during=None):
    """Fake asyncio subprocess factory for ModeSwitcher's su calls.

    Records each call's args; ``during(args)`` runs while that call's communicate() is awaited,
    i.e. while that step (the stock-app teardown, ~12 s on a Tonal V1) is in progress.
    """
    calls: list = []

    async def create(*args, **kwargs):
        calls.append(args)
        proc = MagicMock()
        proc.returncode = 0

        async def communicate():
            if during is not None:
                await during(args)
            return (b"", b"")

        proc.communicate = communicate
        return proc

    return create, calls


def _fake_ble():
    ble = MagicMock()
    ble.start = AsyncMock()
    ble.disconnect_all = AsyncMock()
    return ble


def _hw_bridge(ctrl, tmp_path=None) -> MotorBridge:
    """A live-mode bridge on a fake controller. Its device files (arm cache, declaration, firmware
    record, maintenance lock) default into the test's tmp_path (conftest.py); passing tmp_path
    names the declaration's file explicitly."""
    config = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    if tmp_path is not None:
        config["daemon"]["expected_accessory_path"] = str(tmp_path / "expected-accessory.json")
    return MotorBridge(config, controller=ctrl)


async def _stop_loop_if_running(bridge: MotorBridge) -> None:
    task = bridge._loop_task
    if task is not None and not task.done():
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task


async def test_switch_to_custom_disengages_before_teardown_and_holds_engages(monkeypatch):
    """On the Tonal (11-30) the weight stayed on through the ~12 s stock-app teardown of
    /api/mode/custom, and handle button presses engaged it again in that window."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    seen: dict = {}

    async def during(args):
        if "force-stop" not in args[0]:
            return
        # What the teardown finds when it starts: weight off and the board confirming it.
        seen["writes"] = [what for name, what in log if name == "ctrl"]
        seen["weight_enabled"] = bridge.weight_enabled
        seen["latch"] = ctrl.telemetry.device_enabled
        seen["hold"] = bridge.engage_block_reason
        # A handle button press during the teardown: refused and broadcast, weight stays off.
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        # App engages (WebSocket enable_weight / toggle_weight) are refused too.
        with pytest.raises(ModeSwitchEngageRefused):
            await bridge.enable_resistance()
        with pytest.raises(ModeSwitchEngageRefused):
            await bridge.toggle_resistance()
        seen["after_presses"] = (bridge.weight_enabled, ctrl.telemetry.device_enabled)
        # WEIGHT OFF (/api/motor/disable, the kiosk closing) still goes through.
        await bridge.disable_resistance()
        seen["writes_after_off"] = [what for name, what in log if name == "ctrl"]

    create, calls = _fake_su(during)
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    try:
        await bridge.enable_resistance()
        assert bridge.weight_enabled is True and ctrl.telemetry.device_enabled is True
        mark = len([what for name, what in log if name == "ctrl"])
        assert log[-1] == ("ctrl", "enable_resistance")

        res = await switcher.switch_to_custom()

        assert res == {"status": "success", "mode": "CUSTOM"}
        assert "force-stop" in calls[0][0]  # the teardown is the first su call
        assert seen["writes"][mark:] == ["disable_resistance"]  # sent before the teardown
        assert seen["weight_enabled"] is False
        assert seen["latch"] is False
        assert seen["hold"] == "mode switch to Custom"
        assert seen["after_presses"] == (False, False)
        assert "enable_resistance" not in seen["writes_after_off"][mark:]
        assert seen["writes_after_off"][-1] == "disable_resistance"
        refused = [b for b in broadcasts if b.get("type") == "safety_event"]
        assert len(refused) == 1
        assert refused[0]["reason"] == "MODE_SWITCH_IN_PROGRESS"
        assert refused[0]["source"] == "button"
        assert HANDLE_TOGGLE in broadcasts  # the press itself is still broadcast

        # Hold released once the switch is done: a normal engage works again.
        assert bridge.engage_block_reason is None
        await bridge.enable_resistance()
        assert bridge.weight_enabled is True
        await bridge.disable_resistance()
    finally:
        await _stop_loop_if_running(bridge)


async def test_switch_to_stock_disengages_first_and_holds_engages_until_done(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    ble = _fake_ble()
    seen: dict = {}

    async def ble_teardown():
        seen["writes"] = [what for name, what in log if name == "ctrl"]
        seen["latch"] = ctrl.telemetry.device_enabled
        with pytest.raises(ModeSwitchEngageRefused):
            await bridge.toggle_resistance(from_button=True)
        seen["weight_enabled"] = bridge.weight_enabled

    ble.disconnect_all = AsyncMock(side_effect=ble_teardown)
    switcher = ModeSwitcher(bridge, ble, "http://127.0.0.1:3000")
    create, calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    try:
        await bridge.enable_resistance()
        mark = len([what for name, what in log if name == "ctrl"])
        assert log[-1] == ("ctrl", "enable_resistance")
        res = await switcher.switch_to_stock()
        assert res["status"] == "success" and res["mode"] == "STOCK"
        # Disengaged (and confirmed) before the switch's own steps; nothing engaged after it.
        assert seen["writes"][mark] == "disable_resistance"
        assert "enable_resistance" not in seen["writes"][mark:]
        assert seen["latch"] is False
        assert seen["weight_enabled"] is False
        assert bridge.state == "STOCK_MODE"
        assert bridge.engage_block_reason is None
    finally:
        await _stop_loop_if_running(bridge)


async def test_switch_goes_on_with_a_warning_when_the_board_does_not_confirm(monkeypatch, caplog):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    # kevin-deploy-12: the switch's disengage uses the reconnect's deadline (ec6fb773). Shorter
    # than the settle window, after the start-up bring-up (which must confirm).
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.1)
    ctrl.sends_samples = False  # no telemetry after the disengage: it can't be confirmed
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    create, _calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    try:
        started = time.monotonic()
        with caplog.at_level("WARNING", logger="tonal-daemon.switcher"):
            res = await switcher.switch_to_custom()
        assert res["status"] == "error"  # bring-up also sees silence and holds FAULT, after running
        assert time.monotonic() - started < 2.0  # bounded wait, never blocks the switch
        assert "did not report resistance off" in caplog.text
        assert bridge.engage_block_reason is None
    finally:
        await _stop_loop_if_running(bridge)


async def test_switch_disengage_failure_is_logged_and_the_switch_goes_on(monkeypatch, caplog):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    monkeypatch.setattr(
        bridge, "disengage_and_confirm", AsyncMock(side_effect=RuntimeError("link lost"))
    )
    try:
        with caplog.at_level("WARNING", logger="tonal-daemon.switcher"):
            res = await switcher.switch_to_custom()
        assert res["status"] == "success"
        assert "disengage before the switch failed: link lost" in caplog.text
        assert bridge.engage_block_reason is None
    finally:
        await bridge.release_port()


async def test_engage_hold_released_after_failed_and_cancelled_switches(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.initialize()
    # Not mock_mode for the switcher's steps: they run the (faked) su commands.
    ble = _fake_ble()
    switcher = ModeSwitcher(bridge, ble, "http://127.0.0.1:3000")
    monkeypatch.setattr(bridge, "mock_mode", False)
    try:
        # 1. The teardown command can't even start: the switch fails, the hold goes.
        async def no_su(*args, **kwargs):
            raise OSError("su: not found")

        monkeypatch.setattr(asyncio, "create_subprocess_shell", no_su)
        res = await switcher.switch_to_custom()
        assert res["status"] == "error" and "su: not found" in res["message"]
        assert bridge.engage_block_reason is None

        # 2. The request is dropped (task cancelled) mid-teardown: the hold goes too.
        started = asyncio.Event()

        async def stuck(args):
            started.set()
            await asyncio.Event().wait()

        create, _calls = _fake_su(stuck)
        monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
        task = asyncio.ensure_future(switcher.switch_to_custom())
        await asyncio.wait_for(started.wait(), 2.0)
        assert bridge.engage_block_reason == "mode switch to Custom"
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert bridge.engage_block_reason is None

        monkeypatch.setattr(bridge, "mock_mode", True)
        await bridge.enable_resistance()  # engages work again
        assert bridge.weight_enabled is True
    finally:
        monkeypatch.setattr(bridge, "mock_mode", True)
        await bridge.release_port()


async def test_engage_hold_refuses_engages_but_never_weight_off(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.initialize()
    try:
        await bridge.enable_resistance()
        bridge.begin_engage_block("mode switch to Custom")
        # A button toggle with the weight on turns it off, as always.
        broadcasts = await _press_button(monkeypatch, bridge)
        assert bridge.weight_enabled is False
        assert [b["type"] for b in broadcasts] == ["handle_event"]
        # The next press would engage: refused.
        broadcasts = await _press_button(monkeypatch, bridge)
        assert bridge.weight_enabled is False
        assert broadcasts[0]["reason"] == "MODE_SWITCH_IN_PROGRESS"
        with pytest.raises(ModeSwitchEngageRefused) as refused:
            await bridge.enable_resistance()
        assert refused.value.code == "MODE_SWITCH_IN_PROGRESS"
        await bridge.disable_resistance()  # WEIGHT OFF is never refused

        # Holds nest (e.g. two switch requests): engages wait for the last one to end.
        bridge.begin_engage_block("mode switch to Stock")
        bridge.end_engage_block("mode switch to Custom")
        with pytest.raises(ModeSwitchEngageRefused):
            await bridge.toggle_resistance()
        bridge.end_engage_block("mode switch to Stock")
        assert bridge.engage_block_reason is None
        assert await bridge.toggle_resistance() is True
    finally:
        await bridge.release_port()


def test_websocket_engage_refused_during_mode_switch_with_error_code(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        bridge.begin_engage_block("mode switch to Custom")
        try:
            with client.websocket_connect("/ws") as ws:
                for command in ("enable_weight", "toggle_weight"):
                    ws.send_json({"type": command})
                    err = _receive_until(ws, lambda m: m.get("type") == "error")
                    assert err == {
                        "type": "error",
                        "code": "MODE_SWITCH_IN_PROGRESS",
                        "command": command,
                        "message": "Refused: mode switch to Custom in progress; Weight On is "
                        "blocked until it finishes",
                    }
                    assert bridge.weight_enabled is False
                ws.send_json({"type": "disable_weight"})
                ws.send_json({"type": "ping"})
                got = _receive_until(ws, lambda m: m.get("type") in ("error", "pong"))
                assert got == {"type": "pong"}

                bridge.end_engage_block("mode switch to Custom")
                ws.send_json({"type": "enable_weight"})
                assert _receive_until(
                    ws, lambda m: m.get("type") == "telemetry" and m.get("weight_enabled") is True
                ) is not None
        finally:
            if bridge.engage_block_reason is not None:
                bridge.end_engage_block("mode switch to Custom")
            bridge.weight_enabled = False


async def test_switch_to_custom_bring_up_disengages_when_the_first_disengage_failed(monkeypatch):
    """The disengage at the start of the switch fails (write error): the bridge is in FAULT with
    weight_enabled True. The Custom re-init must then disengage first and confirm it, not just
    say IDLE_WEIGHT_OFF with weight_enabled still True."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    real_disable = ctrl.disable_resistance

    def failing_disable():
        log.append(("ctrl", "disable_resistance (failed)"))
        ctrl.disable_resistance = real_disable  # only this one write fails
        raise OSError(5, "write failed: [Errno 5] I/O error")

    seen: dict = {}

    async def during(args):
        if "force-stop" in args[0]:
            seen["at_teardown"] = (bridge.state, bridge.weight_enabled)

    create, _calls = _fake_su(during)
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    try:
        await bridge.enable_resistance()
        mark = len(log)
        ctrl.disable_resistance = failing_disable

        res = await switcher.switch_to_custom()

        assert res == {"status": "success", "mode": "CUSTOM"}
        assert seen["at_teardown"] == ("FAULT", True)  # the first disengage failed
        writes = [what for name, what in log[mark:] if name == "ctrl"]
        # The re-init's first motor command after the board's bring-up is a disengage.
        assert writes == ["disable_resistance (failed)", "bring_up", "disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        health = await daemon_main.get_health()
        assert health["weight_enabled"] is False
        assert health["state"] == "IDLE_WEIGHT_OFF"
        assert bridge.engage_block_reason is None
    finally:
        await _stop_loop_if_running(bridge)


async def test_button_press_during_a_switch_reports_the_switch_not_the_attachment(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_expected_accessory("BAR")  # would hold a button engage (ACCESSORY_PENDING)
    bridge.begin_engage_block("mode switch to Custom")
    with pytest.raises(ModeSwitchEngageRefused):
        await bridge.toggle_resistance(from_button=True)
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert broadcasts[0]["type"] == "safety_event"
    assert broadcasts[0]["reason"] == "MODE_SWITCH_IN_PROGRESS"

    bridge.end_engage_block("mode switch to Custom")
    with pytest.raises(ButtonEngageRefused):  # the attachment hold still applies afterwards
        await bridge.toggle_resistance(from_button=True)


async def test_a_press_during_a_switch_on_an_off_tonal_step_never_engages(monkeypatch):
    """A mode switch (#315) while the kiosk shows an off-Tonal step: the press is reported as the
    switch (its hold covers every engage, and its press gets the switch's own disengage), never
    engages, and once the switch ends the off-Tonal hold still holds the next press. Order:
    MODE_SWITCH_IN_PROGRESS, OFF_TONAL_STEP, STEP_LOAD_PENDING, ACCESSORY_PENDING."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    refused_answers: list = []
    real_answer = bridge.disengage_after_refused_press

    async def answer() -> bool:
        refused_answers.append(bridge.state)
        return await real_answer()

    monkeypatch.setattr(bridge, "disengage_after_refused_press", answer)
    await bridge.set_expected_accessory("BAR")
    bridge.set_button_engage_hold(True)
    bridge.set_off_tonal_step(True)
    bridge.begin_engage_block("mode switch to Custom")

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert broadcasts[0]["reason"] == "MODE_SWITCH_IN_PROGRESS"
    assert "held_reason" not in broadcasts[0]
    assert len(refused_answers) == 1  # the switch's own disengage for its press

    # The switch ends: the app holds report in their order, and none engages.
    bridge.end_engage_block("mode switch to Custom")
    for clear, reason in (
        (lambda: bridge.set_off_tonal_step(False), "OFF_TONAL_STEP"),
        (lambda: bridge.set_button_engage_hold(False), "STEP_LOAD_PENDING"),
        (lambda: None, "ACCESSORY_PENDING"),
    ):
        broadcasts = await _press_button(monkeypatch, bridge)
        assert bridge.weight_enabled is False
        assert broadcasts[0]["reason"] == reason
        clear()
    assert len(refused_answers) == 1  # an app hold's press is answered by toggle_resistance()


async def test_a_switch_that_begins_while_an_off_tonal_press_waits_for_the_lock(monkeypatch):
    """The press passed its first check, then the off-Tonal hold and a mode switch both landed
    while it waited for the command lock: under the lock the switch's refusal comes first, and
    nothing engages."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    disengages = _count_disengages(monkeypatch, bridge)
    await bridge._cmd_lock.acquire()  # e.g. an earlier command in flight
    try:
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)
        assert not press.done()
        bridge.set_off_tonal_step(True)
        bridge.begin_engage_block("mode switch to Stock")
    finally:
        bridge._cmd_lock.release()
    with pytest.raises(ModeSwitchEngageRefused):
        await press
    assert bridge.weight_enabled is False
    # Not the held-press disengage under the lock: handle_ble_event answers a switch's press
    # (disengage_after_refused_press()), which doesn't queue behind a release of the port.
    assert disengages == []
    bridge.end_engage_block("mode switch to Stock")
    with pytest.raises(OffTonalStepRefused):
        await bridge.toggle_resistance(from_button=True)
    assert bridge.weight_enabled is False


@pytest.mark.parametrize("hold", ["off_tonal_step", "step_load", "accessory"])
async def test_a_switch_that_begins_while_a_held_press_waits_for_the_lock_takes_over(monkeypatch, hold):
    """An app hold refused the press before the lock (it was set already), and a mode switch
    began while the press waited for the lock to disengage: under the lock the switch comes
    first, as on the engage path. The press is reported as MODE_SWITCH_IN_PROGRESS and answered by
    disengage_after_refused_press(), not by the held-press confirmation (which would hold the lock
    for the switch's bring-up or, once the port is released to Stock, send nothing and report a
    HELD_PRESS_NOT_CONFIRMED_OFF cutout)."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    if hold == "off_tonal_step":
        bridge.set_off_tonal_step(True)
    elif hold == "step_load":
        bridge.set_button_engage_hold(True)
    else:
        await bridge.set_expected_accessory("BAR")
    held_press_confirmations = _count_held_press_confirmations(monkeypatch, bridge)
    refused_answers: list = []
    real_answer = bridge.disengage_after_refused_press

    async def answer() -> bool:
        sent = await real_answer()
        refused_answers.append(sent)
        return sent

    monkeypatch.setattr(bridge, "disengage_after_refused_press", answer)
    monkeypatch.setattr(daemon_main, "motor", bridge)
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    await bridge._cmd_lock.acquire()  # e.g. a command in flight
    try:
        press = asyncio.ensure_future(
            daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        )
        for _ in range(5):
            await asyncio.sleep(0)  # refused by the app hold, now waiting for the lock
        assert not press.done()
        bridge.begin_engage_block("mode switch to Stock")
    finally:
        bridge._cmd_lock.release()
    await asyncio.wait_for(press, 3.0)
    assert bridge.weight_enabled is False
    assert [b.get("reason") for b in broadcasts if b.get("type") == "safety_event"] == [
        "MODE_SWITCH_IN_PROGRESS"
    ]
    assert held_press_confirmations == []  # no held-press confirmation under the lock
    assert refused_answers == [True]  # the switch's own answer, its disengage sent
    bridge.end_engage_block("mode switch to Stock")


async def test_switch_disengage_needs_the_settle_window_not_one_off_sample(monkeypatch):
    """The switch's own disengage counts as confirmed only with the reconnect's settle window.
    A latch that reads off in one or two samples and then on again is not confirmed, so the
    switch to Custom disengages again in its bring-up instead of reporting the weight off."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.4)  # < the guard's grace
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    try:
        await bridge.enable_resistance()
        real_disable = ctrl.disable_resistance

        def disable_then_latch_on_again():
            # One-shot: a later disengage (e.g. the uncommanded-engage guard's) is a plain one.
            ctrl.disable_resistance = real_disable
            real_disable()  # the next samples read the latch off...
            threading.Timer(0.05, lambda: ctrl._new_sample(device_enabled=True)).start()  # ...then on

        ctrl.disable_resistance = disable_then_latch_on_again
        assert await bridge.disengage_and_confirm() is False
        assert ctrl.disable_resistance == real_disable
        assert await bridge.disengage_and_confirm() is True  # a steady off is confirmed
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


# --- kevin-deploy-12: the mode switch's hold + disengage-first inside #125's transition lock -----


async def test_switch_to_custom_bring_up_disengages_when_the_first_disengage_was_not_confirmed(
    monkeypatch, caplog
):
    """The switch's disengage was written and the board's newest sample reads the latch off, but
    no sample came after it, so the settle window was not met. The daemon must not report the
    weight off meanwhile (FAULT, weight counted as possibly on, through the teardown), and the
    re-init must disengage again and wait for the board's confirmation before IDLE_WEIGHT_OFF
    (deploy 11 merge of c9d3c29b with #94; kept with #125's latch term; review of deploy 12)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    # Short deadline for the switch's own disengage only (the start-up bring-up above needs the
    # full 0.25 s settle window).
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.3)
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    seen: dict = {}

    async def during(args):
        if "force-stop" in args[0]:
            seen["at_teardown"] = (
                bridge.state,
                bridge.weight_enabled,
                bridge._read_only_latch_off(),
            )
            ctrl.sends_samples = True  # telemetry is back for the re-init
            # ...and the re-init's confirmation gets the normal deadline again.
            monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 1.0)

    create, _calls = _fake_su(during)
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    real_disable = ctrl.disable_resistance

    def disable_then_no_more_samples():
        real_disable()  # the board's newest sample reads the latch off...
        ctrl.sends_samples = False  # ...and no sample follows it
        ctrl.disable_resistance = real_disable

    try:
        await bridge.enable_resistance()
        mark = len(log)
        ctrl.disable_resistance = disable_then_no_more_samples
        with caplog.at_level("WARNING"):
            res = await switcher.switch_to_custom()
        assert res == {"status": "success", "mode": "CUSTOM"}
        # Written, latch reads off, but not confirmed: not reported off during the teardown.
        assert seen["at_teardown"] == ("FAULT", True, True)
        assert "did not report resistance off" in caplog.text
        writes = [what for name, what in log[mark:] if name == "ctrl"]
        assert writes == ["disable_resistance", "bring_up", "disable_resistance"]
        assert "Motor bring-up from FAULT: board reports resistance off." in caplog.text
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.engage_block_reason is None
    finally:
        await _stop_loop_if_running(bridge)


async def test_queued_switches_each_hold_and_disengage_inside_the_transition_lock(monkeypatch):
    """Two switch requests at once: each one's disengage and steps run under the transition lock,
    so the second disengages only after the first has finished (its off_confirmed is about the
    link it will use). The second's hold begins when it is requested, before it waits for the
    lock, so engages stay held from the first switch's start to the second's end with no gap."""
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    motor = switcher.motor_bridge
    held: list = []
    motor.begin_engage_block = MagicMock(
        side_effect=lambda reason: (held.append(reason), order.append("hold"))
    )
    motor.end_engage_block = MagicMock(
        side_effect=lambda reason: (held.remove(reason), order.append("release"))
    )

    async def disengage(**_kwargs):
        order.append("disengage")
        return True

    motor.disengage_and_confirm = AsyncMock(side_effect=disengage)

    async def release_port():
        assert held, "the port is released with engages held"
        order.append("release_port")

    motor.release_port = release_port
    await ble.start()
    await asyncio.sleep(0)
    proc = _ok_subprocess()
    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)):
        first = asyncio.ensure_future(switcher.switch_to_stock())
        await asyncio.sleep(0)
        second = asyncio.ensure_future(switcher.switch_to_stock())
        results = await asyncio.gather(first, second)
    assert [r["status"] for r in results] == ["success", "success"]
    steps = [o for o in order if o != "listener stopped"]
    assert [o for o in steps if o in ("disengage", "release_port")] == ["disengage", "release_port"] * 2
    # Both holds began before the first switch ended; the last release comes after everything.
    assert steps.index("release") > max(i for i, o in enumerate(steps) if o == "hold")
    assert steps[-1] == "release" and steps.count("hold") == 2 and steps.count("release") == 2
    assert held == []


async def test_weight_off_during_a_switch_does_not_wait_for_the_transition_lock(monkeypatch):
    """While a switch holds the transition lock (here in its stock-app teardown), WEIGHT OFF still
    goes straight to the motor and an engage is refused at once: neither waits for the switch, and
    the switch then finishes normally (no deadlock between the transition lock and _cmd_lock)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    seen: dict = {}

    async def during(args):
        if "force-stop" in args[0]:
            seen["locked"] = switcher._transition_lock.locked()
            with pytest.raises(ModeSwitchEngageRefused):
                await asyncio.wait_for(bridge.enable_resistance(), 1.0)
            mark = len(log)
            await asyncio.wait_for(bridge.disable_resistance(), 1.0)
            seen["weight_off_writes"] = [w for n, w in log[mark:] if n == "ctrl"]

    create, _calls = _fake_su(during)
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    try:
        await bridge.enable_resistance()
        res = await asyncio.wait_for(switcher.switch_to_custom(), 5.0)
        assert res == {"status": "success", "mode": "CUSTOM"}
        assert seen["locked"] is True
        assert seen["weight_off_writes"] == ["disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert bridge.engage_block_reason is None
        assert not switcher._transition_lock.locked()
    finally:
        await _stop_loop_if_running(bridge)


async def test_a_hold_that_begins_during_the_profile_write_stops_the_enable():
    """enable_resistance() checks the hold, then (on a controller with no profile yet, e.g. after a
    reconnect) writes the profile in a worker thread, then the enable. A mode switch's hold that
    begins while the profile write runs (it doesn't wait for _cmd_lock) must still stop the
    enable: nothing is written after the profile (deploy 12 review)."""
    ctrl = ProfileFakeController(configured=False)
    bridge = _live_bridge(ctrl)
    bridge.target_weight_lb = 20.0
    in_write = threading.Event()
    go_on = threading.Event()
    real_configure = ctrl.configure_resistance

    def slow_configure(profile):
        in_write.set()
        go_on.wait(2.0)
        return real_configure(profile)

    ctrl.configure_resistance = slow_configure
    enable = asyncio.ensure_future(bridge.enable_resistance())
    assert await asyncio.get_running_loop().run_in_executor(None, in_write.wait, 2.0)
    bridge.begin_engage_block("mode switch to Stock")  # the switch starts during the write
    go_on.set()
    with pytest.raises(ModeSwitchEngageRefused):
        await enable
    assert ctrl.calls == [("profile", 20.0)]  # no enable written
    assert bridge.weight_enabled is False
    bridge.end_engage_block("mode switch to Stock")


async def test_a_press_during_a_switch_in_fault_with_the_latch_on_is_a_weight_off():
    """kevin-deploy-12 merge of #125 eccf8c78 with the mode switch's hold: in FAULT while the
    board reads its latch on (e.g. the switch's own disengage wasn't confirmed and a WEIGHT OFF
    write already cleared weight_enabled), a handle press is a WEIGHT OFF. The switch's engage
    hold refuses engages only, so it must not refuse that press."""
    ctrl = ProfileFakeController()
    bridge = _live_bridge(ctrl)
    ctrl.telemetry = SimpleNamespace(device_enabled=True, applied_resistance_lb=20.0)
    bridge.state = "FAULT"
    bridge.weight_enabled = False  # cleared by an earlier WEIGHT OFF write; the latch still reads on
    bridge.begin_engage_block("mode switch to Custom")
    try:
        await bridge.toggle_resistance(from_button=True)
        assert ctrl.calls == [("disable",)]  # a disengage went out, no engage
        assert bridge.weight_enabled is False
    finally:
        bridge.end_engage_block("mode switch to Custom")


async def test_a_guard_retry_in_fault_leaves_the_weight_possibly_on_until_the_latch_reads_off():
    """kevin-deploy-12 merge of #125 (d75c5e02: the guard watches a FAULT bring-up) with #94 and
    the mode switch: the guard's retry disengage in FAULT, sent because the board reads its latch
    on, returns before any new sample (as on real hardware). Its write clears weight_enabled, but
    the weight stays possibly on until the board's latch reads off."""
    ctrl = ProfileFakeController()
    bridge = _live_bridge(ctrl)
    ctrl.telemetry = SimpleNamespace(device_enabled=True, applied_resistance_lb=20.0)

    def disable_without_a_new_sample():
        ctrl.calls.append(("disable",))
        return ctrl._frame()

    ctrl.disable_resistance = disable_without_a_new_sample
    bridge.state = "FAULT"
    bridge.weight_enabled = True  # possibly on
    now = time.monotonic()
    bridge._uncommanded_latch_since = now - 5.0  # past the grace period
    bridge._last_uncommanded_alert_ts = 0.0
    bridge._last_enable_cmd_ts = 0.0
    assert await bridge._check_uncommanded_engage(True) is True
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",)]  # the retry went out
    assert bridge.state == "FAULT"
    assert bridge.weight_possibly_on() is True  # the latch still reads on
    ctrl.telemetry = SimpleNamespace(device_enabled=False, applied_resistance_lb=0.0)  # next frame
    assert bridge.weight_possibly_on() is False
    assert bridge.state == "FAULT"  # only a confirmed re-init clears FAULT


async def _bridge_engaged_with_a_latch_that_stays_on(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    await bridge.enable_resistance()
    ctrl.disable_takes_effect = False  # the board keeps its latch on
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    create, _calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    return log, ctrl, bridge


async def test_switch_to_stock_is_refused_after_an_unconfirmed_disengage_with_the_latch_on(monkeypatch):
    """Deploy 12 review: the switch's disengage writes return but the board keeps its latch on.
    Releasing the port would hand an engaged motor to Stock and stop the daemon's guard, so the
    switch reports an error and keeps the port."""
    log, ctrl, bridge = await _bridge_engaged_with_a_latch_that_stays_on(monkeypatch)
    try:
        res = await asyncio.wait_for(
            ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000").switch_to_stock(), 10.0
        )
        assert res["status"] == "error" and "not handing the motor to Stock" in res["message"]
        assert ("ctrl", "close") not in log  # the port was not released
        assert bridge.state == "FAULT" and bridge.weight_possibly_on() is True
        assert bridge.engage_block_reason is None
    finally:
        await _stop_loop_if_running(bridge)


async def test_switch_to_stock_is_refused_when_a_returned_weight_off_left_the_latch_on(monkeypatch):
    """Deploy 12 review: in FAULT with the latch on, a WEIGHT OFF whose write returned cleared
    weight_enabled; then every disengage write fails. Step 1's failed disengage must not be taken
    for a harmless one: the switch reports an error and keeps the port."""
    log, ctrl, bridge = await _bridge_engaged_with_a_latch_that_stays_on(monkeypatch)
    try:
        bridge.state = "FAULT"
        bridge.weight_enabled = True
        await bridge.disable_resistance()  # the write returns; the latch still reads on
        assert bridge.weight_enabled is False and bridge.weight_possibly_on() is True

        def refused():
            ctrl.log.append(("ctrl", "disable_refused"))
            raise RuntimeError("write refused")

        ctrl.disable_resistance = refused
        res = await asyncio.wait_for(
            ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000").switch_to_stock(), 10.0
        )
        assert res["status"] == "error"
        assert ("ctrl", "close") not in log
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop_if_running(bridge)


async def test_a_press_during_an_unconfirmed_custom_switch_is_a_weight_off(monkeypatch):
    """Deploy 12 review (end to end): Custom re-init whose disengage isn't confirmed (FAULT,
    possibly on); during the teardown a WEIGHT OFF write returns (weight_enabled False, latch still
    on), then a handle press: it sends a disengage, never an enable, and is not refused by the
    switch's hold. The switch ends in FAULT with the weight counted as possibly on."""
    log, ctrl, bridge = await _bridge_engaged_with_a_latch_that_stays_on(monkeypatch)
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    seen: dict = {}

    async def during(args):
        if "force-stop" in args[0]:
            seen["state"] = (bridge.state, bridge.weight_enabled)
            await bridge.disable_resistance()
            mark = len(log)
            await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 1.0)
            seen["press_writes"] = [w for n, w in log[mark:] if n == "ctrl"]

    create, _calls = _fake_su(during)
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    try:
        res = await asyncio.wait_for(switcher.switch_to_custom(), 10.0)
        assert seen["state"] == ("FAULT", True)
        assert "disable_resistance" in seen["press_writes"]
        assert "enable_resistance" not in seen["press_writes"]
        assert res["status"] == "error"
        assert bridge.state == "FAULT" and bridge.weight_possibly_on() is True
    finally:
        await _stop_loop_if_running(bridge)


@pytest.mark.parametrize("sample", ["latch_off", "no_sample"])
async def test_switch_to_stock_from_fault_goes_ahead_unless_the_latch_reads_on(monkeypatch, sample):
    """Deploy 12 review: the Stock refusal is for a latch that reads on. FAULT with the latch
    reading off, or with no sample at all (the board sent none: refusing then would leave only the
    power switch), goes ahead as before."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    create, _calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    try:
        bridge.state = "FAULT"
        bridge.weight_enabled = False
        if sample == "no_sample":
            ctrl.sends_samples = False
            with ctrl._sample_lock:
                ctrl.telemetry = None
        assert bridge.weight_possibly_on() is False
        res = await asyncio.wait_for(
            ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000").switch_to_stock(), 10.0
        )
        assert res["status"] == "success" and res["mode"] == "STOCK"
        assert ("ctrl", "close") in log
        assert bridge.state == "STOCK_MODE"
    finally:
        await _stop_loop_if_running(bridge)


# --- A refused button press is answered with a disengage (tonal-dsx.146) ---


async def _refused_press_bridge(monkeypatch, cause: str, tmp_path):
    """An idle live-link bridge set up so that a handle press's engage is refused for `cause`.
    The uncommanded-engage guard is kept out of it (only the press's own answer may act)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    if cause.startswith("mode_switch"):
        bridge.begin_engage_block("mode switch to Custom")
    if cause in ("off_tonal_step", "mode_switch_off_tonal"):
        bridge.set_off_tonal_step(True)  # the kiosk shows a move done off the Tonal
    elif cause == "accessory_pending":
        await bridge.set_expected_accessory("BAR")
    elif cause == "maintenance":
        await bridge.set_maintenance_lock(True)
    elif cause == "fault":
        bridge.state = "FAULT"  # e.g. an earlier write failed; enables are refused
    return bridge, ctrl, log, broadcasts


@pytest.mark.parametrize(
    "cause, reason",
    [
        ("mode_switch", "MODE_SWITCH_IN_PROGRESS"),
        ("accessory_pending", "ACCESSORY_PENDING"),
        ("off_tonal_step", "OFF_TONAL_STEP"),
        # Both at once: the switch's reason, and its own disengage (DECISIONS section 8's order).
        ("mode_switch_off_tonal", "MODE_SWITCH_IN_PROGRESS"),
        ("maintenance", None),
        ("fault", None),
    ],
)
async def test_refused_button_press_turns_off_the_boards_own_engage(monkeypatch, tmp_path, cause, reason):
    """Build 16 on a Tonal V1 (12-12, B4.2): a handle press at the end of a switch to Custom
    (after its bring-up had confirmed the weight off) was refused by the switch's hold, but the
    motor board engages by itself on a button-2 press. Nothing answered the press, so ~0.5 s of
    resistance stood, with no app on screen, until the uncommanded-engage guard turned it off.
    Every refused press is now answered with a disengage before the clients are told."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, cause, tmp_path)
    try:
        if cause != "fault":
            # The board engaged by itself on the press. (In FAULT a latch that reads on makes the
            # press a WEIGHT OFF already; the refusal there is for a latch that still reads off.)
            ctrl._new_sample(device_enabled=True, applied_resistance_lb=20.0)
        mark = len(log)
        await asyncio.wait_for(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.weight_enabled is False
        safety = [b for b in broadcasts if b.get("type") == "safety_event"]
        assert [b["reason"] for b in safety] == ([reason] if reason else [])
        assert broadcasts[-1] == HANDLE_TOGGLE  # the press itself is still broadcast, last
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
        if cause.startswith("mode_switch"):
            bridge.end_engage_block("mode switch to Custom")
            assert bridge.state == "IDLE_WEIGHT_OFF"  # an idle bridge stays idle, not FAULT
    finally:
        await _stop_loop(bridge)


async def test_refused_press_disengage_goes_past_a_mode_switch_bring_up(monkeypatch, tmp_path):
    """A press during a switch to Custom's bring-up (it holds the command lock through the board's
    handshake) is refused by the switch's hold, and its disengage goes out at once, past the lock,
    as WEIGHT OFF does: it neither waits for the bring-up nor deadlocks with the switch."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    entered, release = _held_handshake(ctrl)
    init = asyncio.ensure_future(bridge.initialize(disable_first=True))
    try:
        assert await _wait_for(entered.is_set)
        assert bridge._cmd_lock.locked()
        mark = len(log)
        await asyncio.wait_for(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)), 1.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert not init.done()  # sent while the bring-up still held the lock
        assert [b.get("reason") for b in broadcasts if b.get("type") == "safety_event"] == [
            "MODE_SWITCH_IN_PROGRESS"
        ]
        release.set()
        await asyncio.wait_for(init, 5.0)
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
    finally:
        release.set()
        bridge.end_engage_block("mode switch to Custom")
        await _settle(init)
        await _stop_loop(bridge)


def _relay_presses_to_the_handler(bridge: MotorBridge) -> list:
    """Run every press the board relays through handle_ble_event, as main.py's callback does
    (one task per press). Returns the list of those tasks."""
    handled: list = []
    bridge._ble_button_callbacks = [
        lambda ev: handled.append(asyncio.ensure_future(daemon_main.handle_ble_event(ev)))
    ]
    return handled


def _press_relayed_by_the_board(bridge: MotorBridge, ctrl, latch_lb: float = 15.0) -> None:
    """A handle button-1 press during a switch, as on build 18 (12-18): the board's firmware
    latches its resistance on by itself, then relays the press (0x2003, payload 01 01)."""
    ctrl._new_sample(device_enabled=True, applied_resistance_lb=latch_lb)
    bridge._on_swolectl_frame(
        SimpleNamespace(
            message_type=0x2003,
            payload=bytes.fromhex("aabbcc002c01030001010000ffffffff65010000"),
            source=2,
        )
    )


async def test_a_second_press_inside_the_debounce_window_during_a_switch_is_refused_too(
    monkeypatch, tmp_path, caplog
):
    """Build 18 on a Tonal V1 (12-18, DEPLOY-18 B3.1, tonal-dsx.146): during a Switch to Custom
    with 15 lb on, presses about a second apart were each refused and disengaged within ms, but
    a press 0.32 s after a refused one got no answer at all: the 0.40 s button debounce dropped
    it before any handler saw it. The board's firmware had latched on for it (at the 15 lb it
    still held), and only the uncommanded-engage guard turned it off ~0.56 s later. Every press
    during a switch is now answered with a refusal and a disengage, however close together."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    handled = _relay_presses_to_the_handler(bridge)
    caplog.set_level(logging.WARNING)
    try:
        mark = len(log)
        _press_relayed_by_the_board(bridge, ctrl)
        await asyncio.wait_for(asyncio.gather(*handled), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False

        await asyncio.sleep(0.05)  # well inside the 0.40 s debounce window
        _press_relayed_by_the_board(bridge, ctrl)
        assert len(handled) == 2, "the second press never reached the handler"
        await asyncio.wait_for(asyncio.gather(*handled), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert ctrl.telemetry.device_enabled is False  # the firmware's latch was answered
        refusals = [
            r for r in caplog.records if r.getMessage().startswith("Button engage refused")
        ]
        assert len(refusals) == 2
        # The second one came through the debounce path (the one that used to drop it).
        assert "(a press inside the debounce window)" not in refusals[0].getMessage()
        assert "(a press inside the debounce window)" in refusals[1].getMessage()
        assert [b["reason"] for b in broadcasts if b.get("type") == "safety_event"] == [
            "MODE_SWITCH_IN_PROGRESS",
            "MODE_SWITCH_IN_PROGRESS",
        ]
        # Both presses are still broadcast, as they were, with the wire format unchanged.
        presses = [b for b in broadcasts if b.get("type") == "handle_event"]
        assert len(presses) == 2 and not any("debounced" in b for b in presses)
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
        assert bridge.weight_enabled is False
    finally:
        bridge.end_engage_block("mode switch to Custom")
        await _stop_loop(bridge)


async def test_a_press_inside_the_debounce_window_still_toggles_nothing_without_a_hold(
    monkeypatch, tmp_path
):
    """Outside a switch the debounce is unchanged: a press inside 0.40 s of an accepted one is
    not a new toggle. It sends nothing and is not broadcast (so a bouncing button can't engage
    and at once disengage). Also when engages were held as the board relayed it but no longer
    are when it is handled: such a press never engages."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    handled = _relay_presses_to_the_handler(bridge)
    press = bytes.fromhex("aabbcc002c01030001010000ffffffff65010000")
    try:
        mark = len(log)
        bridge._on_swolectl_frame(SimpleNamespace(message_type=0x2003, payload=press, source=2))
        await asyncio.wait_for(asyncio.gather(*handled), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["enable_resistance"]
        assert bridge.weight_enabled is True

        await asyncio.sleep(0.05)
        bridge._on_swolectl_frame(SimpleNamespace(message_type=0x2003, payload=press, source=2))
        await asyncio.wait_for(asyncio.gather(*handled), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["enable_resistance"]
        assert bridge.weight_enabled is True
        assert len([b for b in broadcasts if b.get("type") == "handle_event"]) == 1

        # Relayed while a switch held engages, handled after the hold ended: still nothing.
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE, source="mcb_ble", debounced=True))
        assert _motor_writes(log, "ctrl", mark) == ["enable_resistance"]
        assert len([b for b in broadcasts if b.get("type") == "handle_event"]) == 1
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("takes_effect", [True, False], ids=["turns_off", "stays_on"])
@pytest.mark.parametrize(
    "cause, reason", [("off_tonal_step", "OFF_TONAL_STEP"), ("accessory_pending", "ACCESSORY_PENDING")]
)
async def test_a_press_inside_the_debounce_window_is_answered_while_an_app_holds_engages(
    monkeypatch, tmp_path, caplog, cause, reason, takes_effect
):
    """CodeRabbit on #339: the debounce path only knew the mode switch's hold, so with an app's hold
    alone a press the board latched on for got no answer until the uncommanded-engage guard. It gets
    the held press's confirmed disengage and report, and never toggles."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.6)
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, cause, tmp_path)
    handled = _relay_presses_to_the_handler(bridge)
    caplog.set_level(logging.WARNING)
    try:
        mark = len(log)
        ctrl.disable_takes_effect = takes_effect
        bridge._last_mcb_button_ts = time.monotonic()  # a press was accepted just now
        _press_relayed_by_the_board(bridge, ctrl)
        assert len(handled) == 1
        await asyncio.wait_for(asyncio.gather(*handled), 5.0)
        writes = _motor_writes(log, "ctrl", mark)
        assert writes and set(writes) == {"disable_resistance"}
        events = [b for b in broadcasts if b.get("type") == "safety_event"]
        assert len(events) == 1
        if takes_effect:
            assert events[0]["reason"] == reason
            assert ctrl.telemetry.device_enabled is False
            assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        else:
            assert events[0]["reason"] == "HELD_PRESS_NOT_CONFIRMED_OFF"
            assert events[0]["held_reason"] == reason
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
        presses = [b for b in broadcasts if b.get("type") == "handle_event"]
        assert len(presses) == 1 and "debounced" not in presses[0]
        assert any("(a press inside the debounce window)" in r.getMessage() for r in caplog.records)
    finally:
        ctrl.disable_takes_effect = True
        await _stop_loop(bridge)


@pytest.mark.parametrize("hold_clears", [False, True], ids=["still_held", "hold_cleared"])
async def test_a_bounce_while_a_held_press_confirms_joins_it_and_is_reported_once(
    monkeypatch, tmp_path, hold_clears
):
    """The bounce of a press on an off-Tonal step comes while that press still confirms its
    disengage: its latch is turned off by one more WEIGHT OFF, and the lifter gets one notice. Also
    when the lifter has moved on to a Tonal step by then: its latch would fail the confirmation."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "off_tonal_step", tmp_path)
    handled = _relay_presses_to_the_handler(bridge)
    try:
        mark = len(log)
        _press_relayed_by_the_board(bridge, ctrl)
        assert await _wait_for(lambda: len(_motor_writes(log, "ctrl", mark)) == 1)
        assert bridge._held_press_confirming
        if hold_clears:
            bridge.set_off_tonal_step(False)
        _press_relayed_by_the_board(bridge, ctrl)
        await asyncio.wait_for(asyncio.gather(*handled), 5.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert [b["reason"] for b in broadcasts if b.get("type") == "safety_event"] == ["OFF_TONAL_STEP"]
    finally:
        await _stop_loop(bridge)


async def test_a_bounce_of_the_press_that_turns_the_weight_off_is_answered_after_its_write(
    monkeypatch, tmp_path
):
    """The weight is on while an app holds engages for the next step, and a press turns it off. Its
    bounce comes before that write has returned (the weight still reads on) and latches the board on
    again: it waits for the write and is then disengaged, not taken for a press with the weight on."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "none", tmp_path)
    await bridge.enable_resistance()
    bridge.set_button_engage_hold(True)
    real_disable = ctrl.disable_resistance
    writing, release = threading.Event(), threading.Event()

    def slow_disable():
        real_disable()
        if not writing.is_set():
            writing.set()
            release.wait(5.0)  # sent; its write hasn't returned

    ctrl.disable_resistance = slow_disable
    try:
        mark = len(log)
        first = asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)))
        assert await _wait_for(writing.is_set)
        assert bridge.weight_enabled is True
        ctrl._new_sample(device_enabled=True)  # the bounce: the board latched on for it
        bounce = asyncio.ensure_future(
            daemon_main.handle_ble_event(dict(HANDLE_TOGGLE, source="mcb_ble", debounced=True))
        )
        await asyncio.sleep(0.05)
        release.set()
        await asyncio.wait_for(asyncio.gather(first, bounce), 5.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert [b["reason"] for b in broadcasts if b.get("type") == "safety_event"] == ["STEP_LOAD_PENDING"]
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_a_press_inside_the_debounce_window_leaves_an_engaged_weight_on(monkeypatch, tmp_path):
    """The weight was turned on by an app while an off-Tonal step is held: a bounce turns nothing
    off (it is never a toggle), as before the holds."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "off_tonal_step", tmp_path)
    try:
        await bridge.enable_resistance()  # an app's own engage is never held
        mark = len(log)
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE, source="mcb_ble", debounced=True))
        assert _motor_writes(log, "ctrl", mark) == []
        assert bridge.weight_enabled is True
        assert broadcasts == []
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("from_button", [True, False], ids=["button", "app"])
async def test_off_tonal_step_set_during_the_enables_profile_write_holds_a_button_press(
    monkeypatch, tmp_path, from_button
):
    """CodeRabbit on #339: the hold needs no command lock, so it can land while a press that passed
    both checks waits for its enable's profile write. The press must not engage then; an app's own
    toggle still does."""
    bridge, ctrl, log, _broadcasts = await _refused_press_bridge(monkeypatch, "none", tmp_path)
    real_set = bridge._set_target_weight_unlocked

    async def set_target(*args, **kwargs):
        await real_set(*args, **kwargs)
        bridge.set_off_tonal_step(True)  # the kiosk moves to an off-Tonal step meanwhile

    monkeypatch.setattr(bridge, "_set_target_weight_unlocked", set_target)
    ctrl.configured_profile = None  # the enable has to send the profile first
    try:
        mark = len(log)
        if from_button:
            with pytest.raises(OffTonalStepRefused) as refused:
                await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 5.0)
            assert refused.value.off_not_confirmed is False
            assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
            assert "disable_resistance" in _motor_writes(log, "ctrl", mark)
            assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        else:
            assert await bridge.toggle_resistance() is True
            assert "enable_resistance" in _motor_writes(log, "ctrl", mark)
    finally:
        await _stop_loop(bridge)


async def test_refused_presses_queued_behind_the_command_lock_share_one_disengage(
    monkeypatch, tmp_path
):
    """Presses refused while another command holds the lock (e.g. a switch's commit, or a profile
    write) don't each queue a disengage: one write, sent after all of them, answers them all.
    A burst of presses (or a button relayed over and over) can't queue a burst of writes ahead of
    the switch's own commands, and each new disengage write would also move the point a switch's
    commit must see a newer off sample after."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    await bridge._cmd_lock.acquire()
    presses: list = []
    try:
        ctrl._new_sample(device_enabled=True)
        mark = len(log)
        presses = [
            asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)))
            for _ in range(5)
        ]
        await asyncio.sleep(0.1)
        assert _motor_writes(log, "ctrl", mark) == []
        bridge._cmd_lock.release()
        await asyncio.wait_for(asyncio.gather(*presses), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert [b["reason"] for b in broadcasts if b.get("type") == "safety_event"] == [
            "MODE_SWITCH_IN_PROGRESS"
        ] * 5
    finally:
        if bridge._cmd_lock.locked() and not presses:
            bridge._cmd_lock.release()
        bridge.end_engage_block("mode switch to Custom")
        await _settle_tasks(*presses)
        await _stop_loop(bridge)


async def test_presses_during_a_refused_press_disengage_write_get_one_write_after_them(
    monkeypatch, tmp_path
):
    """A write already going out when a press comes may reach the board before that press's
    latch: such presses are not answered by it. They share one more write, sent after them."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    entered = threading.Event()
    go_on = threading.Event()
    real_disable = ctrl.disable_resistance

    def slow_disable():
        entered.set()
        go_on.wait(3.0)
        real_disable()

    ctrl.disable_resistance = slow_disable
    presses: list = []
    try:
        ctrl._new_sample(device_enabled=True)
        mark = len(log)
        presses.append(asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))))
        assert await _wait_for(entered.is_set)
        for _ in range(2):
            presses.append(
                asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)))
            )
        await asyncio.sleep(0.05)
        go_on.set()
        await asyncio.wait_for(asyncio.gather(*presses), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert len([b for b in broadcasts if b.get("type") == "safety_event"]) == 3
    finally:
        go_on.set()
        bridge.end_engage_block("mode switch to Custom")
        await _settle_tasks(*presses)
        await _stop_loop(bridge)


async def test_presses_sharing_a_disengage_that_fails_do_not_each_retry(monkeypatch, tmp_path):
    """Second-model review (12-18): a shared write that fails must not turn the presses that
    waited for it into one more write each, one after another (each a full write timeout under
    the lock on a failing link). A press that waited for an attempt begun after it came takes
    that attempt's outcome as its one try, as each press had one try before."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    entered = threading.Event()
    go_on = threading.Event()
    real_disable = ctrl.disable_resistance
    calls: list = []

    def disable():
        calls.append(1)
        if len(calls) == 1:  # the first press's write: in flight while the others come
            entered.set()
            go_on.wait(3.0)
            real_disable()
            return
        log.append(("ctrl", "disable_resistance"))
        raise RuntimeError("serial write timed out")  # every later write fails

    ctrl.disable_resistance = disable
    presses: list = []
    try:
        ctrl._new_sample(device_enabled=True)
        mark = len(log)
        presses.append(asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))))
        assert await _wait_for(entered.is_set)
        for _ in range(3):
            presses.append(
                asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)))
            )
        await asyncio.sleep(0.05)
        go_on.set()
        await asyncio.wait_for(asyncio.gather(*presses), 3.0)
        # The first write, then one follow-up for the three presses that came during it (it
        # fails); not one more failing write per press.
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert len([b for b in broadcasts if b.get("type") == "safety_event"]) == 4
        assert bridge.state == "FAULT" and bridge.weight_enabled is True  # possibly on
    finally:
        go_on.set()
        bridge.end_engage_block("mode switch to Custom")
        await _settle_tasks(*presses)
        await _stop_loop(bridge)


async def test_presses_queued_behind_the_lock_share_a_disengage_that_fails(monkeypatch, tmp_path):
    """Second-model review, run 2 (12-18): presses refused while a disengage they wait for is
    still queued for the lock are answered by its write, which starts after them, also when it
    fails: one failing write for the burst, not a second one for the first press that waited."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)

    def failing_disable():
        log.append(("ctrl", "disable_resistance"))
        raise RuntimeError("serial write timed out")

    ctrl.disable_resistance = failing_disable
    await bridge._cmd_lock.acquire()
    presses: list = []
    try:
        mark = len(log)
        presses = [
            asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)))
            for _ in range(5)
        ]
        await asyncio.sleep(0.1)
        assert _motor_writes(log, "ctrl", mark) == []
        bridge._cmd_lock.release()
        await asyncio.wait_for(asyncio.gather(*presses), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert len([b for b in broadcasts if b.get("type") == "safety_event"]) == 5
        assert bridge.state == "FAULT" and bridge.weight_enabled is True  # possibly on
    finally:
        if bridge._cmd_lock.locked() and not presses:
            bridge._cmd_lock.release()
        bridge.end_engage_block("mode switch to Custom")
        await _settle_tasks(*presses)
        await _stop_loop(bridge)


async def test_a_press_waiting_behind_one_parked_before_a_bring_up_still_goes_past_its_lock(
    monkeypatch, tmp_path
):
    """Second-model review (12-18, checked: not a bug): a refused press whose disengage is parked
    on the lock behind a switch's bring-up, and a second press during that bring-up which waits
    for it. The parked disengage goes past the bring-up's lock once its WEIGHT OFF bypass opens,
    and answers both (its write starts after both presses) while the bring-up still holds the
    lock, not after it. The bypass is held shut until the second press is waiting, so the test
    always takes that path."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    entered, release = _held_handshake(ctrl)
    bypass = {"open": False}
    real_can_preempt = bridge._can_preempt_bring_up
    monkeypatch.setattr(
        bridge, "_can_preempt_bring_up", lambda: bypass["open"] and real_can_preempt()
    )
    await bridge._cmd_lock.acquire()  # e.g. a weight change an app sent during the switch
    init = asyncio.ensure_future(bridge.initialize(disable_first=True))
    presses: list = []
    try:
        await asyncio.sleep(0.05)  # the bring-up is queued for the lock first
        # No latch reading for either press (a sample reading it on in FAULT would make a press
        # a WEIGHT OFF, which goes past the lock by itself): both take the refused path.
        mark = len(log)
        presses.append(asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))))
        await asyncio.sleep(0.05)
        bridge._cmd_lock.release()
        assert await _wait_for(entered.is_set)  # the bring-up holds the lock, in its handshake
        presses.append(asyncio.ensure_future(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))))
        await asyncio.sleep(0.1)
        assert _motor_writes(log, "ctrl", mark) == []  # the first one's disengage is parked
        assert not any(p.done() for p in presses)  # and the second press waits for it
        bypass["open"] = True  # the bring-up's port is writable (rechecked by parked WEIGHT OFFs)
        await asyncio.wait_for(asyncio.gather(*presses), 3.0)
        assert not init.done()  # answered while the bring-up still held the lock
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]  # one write for both
        assert len([b for b in broadcasts if b.get("type") == "safety_event"]) == 2
        release.set()
        await asyncio.wait_for(init, 5.0)
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
    finally:
        bypass["open"] = True
        release.set()
        if bridge._cmd_lock.locked() and not init.done() and not entered.is_set():
            bridge._cmd_lock.release()
        bridge.end_engage_block("mode switch to Custom")
        await _settle(init)
        await _settle_tasks(*presses)
        await _stop_loop(bridge)


async def test_refused_press_sends_nothing_on_a_read_only_link(monkeypatch, tmp_path):
    """A read-only daemon (allow_motor_commands False): swolectl refuses disable too, so the
    refused press sends nothing (the refused write would put an idle bridge in FAULT). It is
    still broadcast."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    try:
        bridge.config["safety"]["allow_motor_commands"] = False
        ctrl._new_sample(device_enabled=True)
        mark = len(log)
        await asyncio.wait_for(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)), 3.0)
        assert _motor_writes(log, "ctrl", mark) == []
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert [b.get("reason") for b in broadcasts if b.get("type") == "safety_event"] == [
            "MODE_SWITCH_IN_PROGRESS"
        ]
        assert broadcasts[-1] == HANDLE_TOGGLE
    finally:
        bridge.end_engage_block("mode switch to Custom")
        await _stop_loop(bridge)


async def test_refused_press_on_a_lost_link_neither_writes_nor_waits_for_the_lock(monkeypatch):
    """With the board link lost there is nothing to send on (the board drops resistance when it
    stops hearing the host; the reconnect disengages first). The press's answer must not queue
    behind the lock a reconnect holds: the press is still broadcast at once."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    bridge._link_lost = True
    await bridge._cmd_lock.acquire()  # e.g. a reconnect in progress
    try:
        assert await bridge.disengage_after_refused_press() is False
        await asyncio.wait_for(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)), 1.0)
        assert _motor_writes(log, "ctrl") == []
        assert broadcasts == [HANDLE_TOGGLE]
    finally:
        bridge._cmd_lock.release()


async def test_disengage_after_refused_press_never_raises(monkeypatch, tmp_path, caplog):
    """Best effort: a failed disengage is logged (CRITICAL) and reported as not sent, so the button
    handler still tells the clients. The failed write leaves FAULT, as any failed WEIGHT OFF."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    try:
        def disable_eio():
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.disable_resistance = disable_eio
        await asyncio.wait_for(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)), 3.0)
        assert "Disengage after a refused button press FAILED" in caplog.text
        assert bridge.state == "FAULT"
        assert [b.get("reason") for b in broadcasts if b.get("type") == "safety_event"] == [
            "MODE_SWITCH_IN_PROGRESS"
        ]
        assert broadcasts[-1] == HANDLE_TOGGLE
    finally:
        bridge.end_engage_block("mode switch to Custom")
        await _stop_loop(bridge)


async def test_refused_press_during_a_port_release_is_not_queued_behind_it(monkeypatch, tmp_path):
    """CodeRabbit on #315: release_port() (a switch to Stock, or shutdown) holds the command lock
    through its own disengage and the port close, and the close can wait behind a running write.
    A press refused by the switch's hold meanwhile used to queue its disengage behind the release,
    where it found the port closed and wrote nothing, and the clients heard of the press only
    once the release ended. Now nothing is queued: the refusal and the press are broadcast at once,
    and the release's own disengage stays the only write."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    closing, finish_close = threading.Event(), threading.Event()
    real_close = ctrl.close

    def close():
        closing.set()
        if not finish_close.wait(10.0):
            raise RuntimeError("test never let the close finish")
        real_close()

    ctrl.close = close
    mark = len(log)
    release = asyncio.ensure_future(bridge.release_port())
    try:
        assert await _wait_for(closing.is_set)
        assert bridge._cmd_lock.locked()
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]  # the release's own
        await asyncio.wait_for(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)), 1.0)
        assert not release.done()  # told while the release still held the lock
        assert [b.get("reason") for b in broadcasts if b.get("type") == "safety_event"] == [
            "MODE_SWITCH_IN_PROGRESS"
        ]
        assert broadcasts[-1] == HANDLE_TOGGLE
        finish_close.set()
        await asyncio.wait_for(release, 5.0)
        await asyncio.sleep(0.1)  # a disengage queued behind the release would run now
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "close"]
        assert bridge.state == "STOCK_MODE" and bridge.weight_enabled is False
        assert bridge._port_releases == 0
    finally:
        finish_close.set()
        bridge.end_engage_block("mode switch to Custom")
        await _settle(release)
        await _stop_loop_if_running(bridge)


async def test_refused_press_is_not_queued_behind_a_release_waiting_for_the_lock(
    monkeypatch, tmp_path
):
    """The same once the release has been asked for but still waits for the command lock: a
    disengage asked for after it would run after it (the lock is first come, first served), on a
    closed port. The release, once it has the lock, sends the one disengage."""
    bridge, _ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    await bridge._cmd_lock.acquire()  # an earlier command still running
    mark = len(log)
    release = asyncio.ensure_future(bridge.release_port())
    try:
        await asyncio.sleep(0)
        assert bridge._port_releases == 1 and not release.done()
        await asyncio.wait_for(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)), 1.0)
        assert _motor_writes(log, "ctrl", mark) == []
        assert [b.get("reason") for b in broadcasts if b.get("type") == "safety_event"] == [
            "MODE_SWITCH_IN_PROGRESS"
        ]
        assert broadcasts[-1] == HANDLE_TOGGLE
        bridge._cmd_lock.release()
        await asyncio.wait_for(release, 5.0)
        await asyncio.sleep(0.1)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "close"]
        assert bridge.state == "STOCK_MODE" and bridge.weight_enabled is False
        assert bridge._port_releases == 0
    finally:
        if not release.done() and bridge._cmd_lock.locked():
            bridge._cmd_lock.release()
        bridge.end_engage_block("mode switch to Custom")
        await _settle(release)
        await _stop_loop_if_running(bridge)


async def test_refused_press_after_a_cancelled_release_is_answered_again(monkeypatch, tmp_path):
    """A release cancelled while it waits for the lock is no longer counted: the port stays open,
    so the next refused press gets its disengage as before."""
    bridge, ctrl, log, _broadcasts = await _refused_press_bridge(monkeypatch, "mode_switch", tmp_path)
    await bridge._cmd_lock.acquire()
    release = asyncio.ensure_future(bridge.release_port())
    try:
        await asyncio.sleep(0)
        assert bridge._port_releases == 1
        release.cancel()
        await _settle(release)
        assert release.cancelled() and bridge._port_releases == 0
        bridge._cmd_lock.release()
        mark = len(log)
        await asyncio.wait_for(daemon_main.handle_ble_event(dict(HANDLE_TOGGLE)), 3.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge._controller is ctrl
    finally:
        if bridge._cmd_lock.locked():
            bridge._cmd_lock.release()
        bridge.end_engage_block("mode switch to Custom")
        await _stop_loop(bridge)


def test_live_bridges_in_tests_keep_their_device_files_in_tmp(tmp_path):
    """CodeRabbit on #315: a hardware-mode bridge on a fake controller uses the device paths
    unless told otherwise; conftest.py points every default into the test's tmp_path."""
    ctrl = LinkFakeController("c", [])
    try:
        bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
        for path in (
            bridge._arm_cache_path,
            bridge._expected_accessory_path,
            bridge._firmware_record_path,
            bridge._maintenance_lock_path,
        ):
            assert tmp_path in path.parents, path
        bridge._save_cached_arm_positions(
            motor_bridge_mod.ArmPositions(height={"left": 5, "right": 5})
        )
        assert bridge._arm_cache_path.exists()
    finally:
        ctrl.close()


async def test_switch_to_stock_does_not_release_port_on_stale_off_sample(monkeypatch, tmp_path):
    """CodeRabbit #1 on #315: if the initial confirmation times out with one off sample followed
    by silence, zero_load() must not treat the unchanged off sample as proof weight is off."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    await bridge.initialize()
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.2)
    create, _calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    try:
        await bridge.enable_resistance()
        real_disable = ctrl.disable_resistance

        def disable_then_one_off_then_silence():
            real_disable()
            ctrl.sends_samples = False
            ctrl._new_sample(device_enabled=False)

        ctrl.disable_resistance = disable_then_one_off_then_silence
        res = await asyncio.wait_for(
            ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000").switch_to_stock(), 10.0
        )
        assert res["status"] == "error"
        assert ("ctrl", "close") not in log
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _stop_loop_if_running(bridge)


async def test_switch_to_stock_revalidates_after_ble_cleanup(monkeypatch, tmp_path):
    """CodeRabbit #1 on #315: if the board latches on during BLE cleanup, do not release port."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    await bridge.initialize()
    create, _calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    ble = _fake_ble()
    ble._running = True

    async def latch_on_during_ble_cleanup():
        ctrl._new_sample(device_enabled=True)

    ble.disconnect_all = AsyncMock(side_effect=latch_on_during_ble_cleanup)
    try:
        res = await asyncio.wait_for(
            ModeSwitcher(bridge, ble, "http://127.0.0.1:3000").switch_to_stock(), 10.0
        )
        assert res["status"] == "error"
        assert ("ctrl", "close") not in log
        ble.start.assert_awaited_once()
    finally:
        await _stop_loop_if_running(bridge)


async def test_switch_to_stock_does_not_release_port_if_telemetry_stops_after_opening_confirm(
    monkeypatch, tmp_path
):
    """CodeRabbit #1 (round 2) on #315: even if the opening disengage_and_confirm() succeeded,
    if telemetry stops before zero_load() confirms its own disengage, do not release the port."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    await bridge.initialize()
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.3)
    create, _calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    ble = _fake_ble()
    ble._running = True
    real_disable = ctrl.disable_resistance
    disables = 0

    def silence_on_second_disable():
        nonlocal disables
        disables += 1
        real_disable()
        if disables >= 2:
            # Telemetry stops after zero_load()'s disengage; retained off sample must not suffice.
            ctrl.sends_samples = False

    ctrl.disable_resistance = silence_on_second_disable
    try:
        await bridge.enable_resistance()
        res = await asyncio.wait_for(
            ModeSwitcher(bridge, ble, "http://127.0.0.1:3000").switch_to_stock(), 10.0
        )
        assert res["status"] == "error"
        assert ("ctrl", "close") not in log
        assert bridge.state == "FAULT" and bridge.weight_possibly_on() is True
    finally:
        await _stop_loop_if_running(bridge)


async def test_disengage_and_confirm_stays_in_fault_until_confirmed_and_on_cancel(
    monkeypatch, tmp_path
):
    """CodeRabbit #2 on #315: disengage_and_confirm() keeps the bridge in FAULT with
    weight_enabled=True until the board confirms disengagement, including if cancelled."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 2.0)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    await bridge.initialize()
    try:
        await bridge.enable_resistance()
        ctrl.sends_samples = False
        confirming = asyncio.Event()
        real_wait = bridge._wait_for_board_resistance_off

        async def signalled_wait(*args, **kwargs):
            confirming.set()
            return await real_wait(*args, **kwargs)

        monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", signalled_wait)
        task = asyncio.create_task(bridge.disengage_and_confirm())
        await asyncio.wait_for(confirming.wait(), 2.0)
        # Before confirmation, /health must see FAULT and weight_enabled=True, not IDLE_WEIGHT_OFF.
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        # A concurrent WEIGHT OFF is not blocked, and must not clear weight_enabled while waiting.
        await asyncio.wait_for(bridge.disable_resistance(), 1.0)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _stop_loop_if_running(bridge)


async def test_disengage_and_confirm_keeps_the_weight_possibly_on_until_its_commit(
    monkeypatch, tmp_path
):
    """CodeRabbit round 4 on #315: the board confirms off, but another command holds the command
    lock, and a WEIGHT OFF queued for it ahead of the confirmation's commit runs first. Its write
    returning is no latch reading, and no sample after it arrives: the weight must still count as
    possibly on (FAULT, weight_enabled True), not off, both right after that WEIGHT OFF returns
    (before the commit runs) and after the confirmation reports False. The WEIGHT OFF itself
    still goes out."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    await bridge.initialize()
    weight_off = None
    after_weight_off: list = []

    async def weight_off_noting_the_record():
        await bridge.disable_resistance()
        # Its release of the lock only wakes the commit: this runs first.
        after_weight_off.append((bridge.state, bridge.weight_enabled))

    try:
        await bridge.enable_resistance()
        real_wait = bridge._wait_for_board_resistance_off

        async def confirmed_then_weight_off_queued(*args, **kwargs):
            nonlocal weight_off
            await real_wait(*args, **kwargs)  # the board confirmed off
            ctrl.sends_samples = False  # nothing confirms a newer write
            await bridge._cmd_lock.acquire()  # another command (e.g. a profile write) holds it
            weight_off = asyncio.ensure_future(weight_off_noting_the_record())
            for _ in range(5):
                await asyncio.sleep(0)  # the WEIGHT OFF takes its place in the lock's queue
            # The command ends once the confirmation has queued for the lock behind it.
            asyncio.get_event_loop().call_soon(bridge._cmd_lock.release)

        monkeypatch.setattr(
            bridge, "_wait_for_board_resistance_off", confirmed_then_weight_off_queued
        )
        mark = len(log)
        confirmed = await asyncio.wait_for(bridge.disengage_and_confirm(), 5.0)
        await asyncio.wait_for(weight_off, 2.0)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"] * 2
        assert after_weight_off == [("FAULT", True)]
        assert confirmed is False
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _finish_task(weight_off)
        await _stop_loop_if_running(bridge)


async def test_disengage_and_confirm_cancelled_while_waiting_to_commit_stays_possibly_on(
    monkeypatch, tmp_path
):
    """CodeRabbit round 4 on #315: cancelled after the board confirmed off, while the commit
    waits for the command lock: FAULT with weight_enabled True, and the switch's marker is gone
    (a later WEIGHT OFF reports as usual)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    await bridge.initialize()
    task = None
    try:
        await bridge.enable_resistance()
        real_wait = bridge._wait_for_board_resistance_off
        confirmed_off = asyncio.Event()

        async def confirmed_then_lock_taken(*args, **kwargs):
            await real_wait(*args, **kwargs)
            await bridge._cmd_lock.acquire()  # another command holds it
            confirmed_off.set()

        monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", confirmed_then_lock_taken)
        task = asyncio.ensure_future(bridge.disengage_and_confirm())
        await asyncio.wait_for(confirmed_off.wait(), 5.0)
        for _ in range(5):
            await asyncio.sleep(0)  # the commit queues for the lock
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert bridge._switch_confirming_ctrl is None
    finally:
        if bridge._cmd_lock.locked():
            bridge._cmd_lock.release()
        await _finish_task(task)
        await _stop_loop_if_running(bridge)


@pytest.mark.parametrize("before", ["recent_stop", "stop_in_flight"])
async def test_failsafe_fault_during_a_switch_confirmation_counts_whether_or_not_it_dispatches(
    monkeypatch, tmp_path, before
):
    """CodeRabbit round 4 on #315: the telemetry-loop fail-safe crosses its threshold while a mode
    switch's disengage_and_confirm(), begun outside FAULT, holds its provisional FAULT. Its last
    stop went out just before, inside the retry interval, which on its own held this tick's stop
    back; or a loop stop is still in flight, so this tick dispatches none at all. That FAULT is
    the fail-safe's own decision: the switch must not clear it when the board confirms off, so the
    confirmation reports False and the bridge stays in FAULT with the weight possibly on, also
    once the ticks recover. As for a held press's provisional FAULT, it is a new FAULT, not a
    retry: with no stop in flight its stop goes out now."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    await bridge.initialize()
    await _stop_loop(bridge)  # drive the fail-safe by hand
    try:
        await bridge.enable_resistance()
        assert bridge.state == "ACTIVE_WEIGHT_ON"
        real_wait = bridge._wait_for_board_resistance_off
        dispatched: list = []

        async def failsafe_then_wait(*args, **kwargs):
            now = time.monotonic()
            bridge._loop_errors_since = now - motor_bridge_mod.TELEMETRY_LOOP_FAULT_SEC - 1.0
            bridge._loop_fault_disengage_at = now  # its last stop went out just now
            in_flight = asyncio.get_event_loop().create_future()
            if before == "stop_in_flight":
                bridge._loop_stop_task = in_flight  # one loop stop at a time
            try:
                await bridge._telemetry_loop_failsafe(TypeError("frame build failed"), now)
            finally:
                if bridge._loop_stop_task is in_flight:
                    bridge._loop_stop_task = None
            dispatched.append(bridge._loop_stop_task is not None)
            return await real_wait(*args, **kwargs)

        monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", failsafe_then_wait)
        confirmed = await asyncio.wait_for(bridge.disengage_and_confirm(), 5.0)
        assert dispatched == [before == "recent_stop"]
        assert confirmed is False
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        await asyncio.wait_for(bridge._settle_loop_stop(), 3.0)
        bridge._end_loop_error_streak(recovered=True)  # the ticks recover
        assert bridge.state == "FAULT"
    finally:
        bridge._loop_errors_since = None
        await _stop_loop(bridge)


async def test_held_engages_refused_before_waiting_for_cmd_lock(monkeypatch, tmp_path):
    """CodeRabbit #3 on #315: enable_resistance() and non-button toggle_resistance() refuse
    with ModeSwitchEngageRefused before waiting for _cmd_lock."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl, tmp_path)
    await bridge.initialize()
    bridge.begin_engage_block("mode switch to Stock")
    await bridge._cmd_lock.acquire()
    try:
        with pytest.raises(ModeSwitchEngageRefused):
            await asyncio.wait_for(bridge.enable_resistance(), 0.2)
        with pytest.raises(ModeSwitchEngageRefused):
            await asyncio.wait_for(bridge.toggle_resistance(from_button=False), 0.2)
    finally:
        bridge._cmd_lock.release()
        bridge.end_engage_block("mode switch to Stock")
        await _stop_loop_if_running(bridge)


async def test_retired_link_disengage_confirm_timeout_does_not_overwrite_recovered_link(
    monkeypatch, tmp_path
):
    """CodeRabbit #4 on #315: a retired link's confirmation timeout must not overwrite a
    recovered link's IDLE_WEIGHT_OFF state."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl1 = LinkFakeController("ctrl1", log)
    ctrl2 = LinkFakeController("ctrl2", log)
    bridge = _hw_bridge(ctrl1, tmp_path)
    await bridge.initialize()
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.25)
    try:
        await bridge.enable_resistance()
        ctrl1.sends_samples = False
        confirming = asyncio.Event()
        real_wait = bridge._wait_for_board_resistance_off

        async def signalled_wait(*args, **kwargs):
            confirming.set()
            return await real_wait(*args, **kwargs)

        monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", signalled_wait)
        task = asyncio.create_task(bridge.disengage_and_confirm())
        await asyncio.wait_for(confirming.wait(), 2.0)
        # Simulate reconnect replacing ctrl1 with ctrl2 and confirming IDLE_WEIGHT_OFF.
        bridge._controller = ctrl2
        bridge.state = "IDLE_WEIGHT_OFF"
        bridge.weight_enabled = False
        confirmed = await task
        assert confirmed is False
        assert bridge._controller is ctrl2
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        ctrl2.close()
        await _stop_loop_if_running(bridge)


async def test_initialize_with_disable_first_counts_the_weight_possibly_on_even_when_idle(monkeypatch):
    """Deploy 12 review: the `disable_first or` term of possibly_on on its own. From
    IDLE_WEIGHT_OFF with the weight recorded off and the latch reading off, a re-init with
    disable_first shows FAULT until its disengage is confirmed; without it, it stays idle. Since
    #240 both send their own disengage (every bring-up on a writable link does)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and ctrl.telemetry.device_enabled is False
        states_at_bring_up: list = []
        real_bring_up = ctrl.bring_up

        def bring_up_noting_the_state():
            states_at_bring_up.append(bridge.state)
            return real_bring_up()

        monkeypatch.setattr(ctrl, "bring_up", bring_up_noting_the_state)
        mark = len(log)
        await bridge.initialize()
        assert [w for n, w in log[mark:] if n == "ctrl"] == ["bring_up", "disable_resistance"]
        mark = len(log)
        await bridge.initialize(disable_first=True)
        assert [w for n, w in log[mark:] if n == "ctrl"] == ["bring_up", "disable_resistance"]
        assert states_at_bring_up == ["IDLE_WEIGHT_OFF", "FAULT"]
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop_if_running(bridge)


async def test_refused_press_disengage_keeps_a_possibly_on_weight_in_fault(monkeypatch, tmp_path):
    """Merge with #240: the telemetry fail-safe can end a press's enable in FAULT with the weight
    counted as possibly on (weight_enabled True). The refused press's disengage still goes out,
    but changes nothing the daemon has recorded: the weight stays possibly on in FAULT until a
    confirmed disengage (or a client's own WEIGHT OFF) clears it."""
    bridge, ctrl, log, broadcasts = await _refused_press_bridge(monkeypatch, "fault", tmp_path)
    try:
        bridge.weight_enabled = True  # possibly on, as the fail-safe leaves it
        mark = len(log)
        assert await bridge.disengage_after_refused_press() is True
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert bridge.weight_possibly_on() is True
    finally:
        await _stop_loop_if_running(bridge)


async def test_switch_to_custom_bring_up_after_a_confirmed_disengage_shows_no_fault(monkeypatch):
    """The switch's own disengage at its start was confirmed, so its bring-up doesn't count the
    weight as possibly on (no FAULT shown while it runs). Since #240 every bring-up on a writable
    link sends its own disengage, so that one still goes out."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    create, _calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    try:
        await bridge.enable_resistance()
        states_at_bring_up: list = []
        real_bring_up = ctrl.bring_up

        def bring_up_noting_the_state():
            states_at_bring_up.append(bridge.state)
            return real_bring_up()

        monkeypatch.setattr(ctrl, "bring_up", bring_up_noting_the_state)
        mark = len(log)
        res = await switcher.switch_to_custom()
        assert res == {"status": "success", "mode": "CUSTOM"}
        writes = [what for name, what in log[mark:] if name == "ctrl"]
        assert writes == ["disable_resistance", "bring_up", "disable_resistance"]
        assert states_at_bring_up == ["IDLE_WEIGHT_OFF"]
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop_if_running(bridge)


# --- Recover Motor (#327's clear-fault) inside the mode switch's hold (#315) ---


async def _settle_tasks(*tasks) -> None:
    """Cleanup after a failed assertion: cancel what is still running and wait for it."""
    for task in tasks:
        if task is not None and not task.done():
            task.cancel()
    for task in tasks:
        if task is not None:
            try:
                await task
            except BaseException:  # noqa: BLE001 - cleanup only; the test's own failure counts
                pass


async def test_recover_motor_holds_engages_until_it_has_finished(monkeypatch):
    """Recover Motor (/api/motor/clear-fault) runs under the switcher's transition lock (#327)
    and, like a mode switch, holds engages from the request until it has finished. In FAULT an
    engage is refused anyway; the hold names the recovery as the reason, answers a handle press
    the way a switch does (disengage + MODE_SWITCH_IN_PROGRESS), and doesn't depend on the
    recovery staying in FAULT until its end."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    seen: dict = {}
    real_clear_fault = bridge.clear_fault

    async def clear_fault_checking_the_hold():
        seen["hold"] = bridge.engage_block_reason
        with pytest.raises(ModeSwitchEngageRefused):
            await bridge.enable_resistance()
        with pytest.raises(ModeSwitchEngageRefused):
            await bridge.toggle_resistance()
        before_press = len(log)
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        seen["press_writes"] = [what for name, what in log[before_press:] if name == "ctrl"]
        return await real_clear_fault()

    monkeypatch.setattr(bridge, "clear_fault", clear_fault_checking_the_hold)
    try:
        # A FAULT that left the weight counted off (e.g. a WEIGHT OFF after a failed bring-up).
        bridge.state = "FAULT"
        bridge.weight_enabled = False
        mark = len(log)
        res = await switcher.clear_motor_fault()

        assert res["recovered"] is True
        assert res["state"] == "IDLE_WEIGHT_OFF" and res["weight_enabled"] is False
        assert seen["hold"] == "motor fault recovery"
        writes = [what for name, what in log[mark:] if name == "ctrl"]
        assert seen["press_writes"] == ["disable_resistance"]  # the refused press's disengage
        assert "enable_resistance" not in writes
        assert writes[-1] == "disable_resistance"  # the recovery's own confirmed disengage
        refused = [b for b in broadcasts if b.get("type") == "safety_event"]
        assert [r["reason"] for r in refused] == ["MODE_SWITCH_IN_PROGRESS"]
        assert "motor fault recovery" in refused[0]["message"]

        # Released once the recovery is done: a normal engage works again.
        assert bridge.engage_block_reason is None
        await bridge.enable_resistance()
        assert bridge.weight_enabled is True
        await bridge.disable_resistance()
    finally:
        await _stop_loop_if_running(bridge)


async def test_recover_motor_releases_its_hold_when_refused():
    """A recovery refused in Stock mode (#327) still releases its hold."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    bridge.state = "STOCK_MODE"
    with pytest.raises(motor_bridge_mod.MotorPortReleasedError):
        await switcher.clear_motor_fault()
    assert bridge.state == "STOCK_MODE"
    assert bridge.engage_block_reason is None


async def test_recover_motor_waits_for_a_switch_disengage_confirmation(monkeypatch):
    """A Recover Motor tap while a switch waits for the board to confirm its opening disengage
    (provisional FAULT, _switch_confirming_ctrl set) doesn't run until the switch has finished:
    its bring-up never overlaps the switch's confirmation or commit. Its hold begins at the
    request, so engages stay held from the switch through the recovery."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    create, _calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    confirming = asyncio.Event()
    go_on = asyncio.Event()
    real_wait = bridge._wait_for_board_resistance_off

    async def first_confirmation_held(*args, **kwargs):
        if not confirming.is_set():  # the switch's opening confirmation only
            confirming.set()
            await go_on.wait()
        return await real_wait(*args, **kwargs)

    monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", first_confirmation_held)
    inits: list = []
    real_initialize = bridge.initialize

    async def initialize_noting(*args, **kwargs):
        inits.append(bridge._switch_confirming_ctrl)
        return await real_initialize(*args, **kwargs)

    monkeypatch.setattr(bridge, "initialize", initialize_noting)
    try:
        switch = asyncio.create_task(switcher.switch_to_custom())
        await confirming.wait()
        assert bridge._switch_confirming_ctrl is ctrl
        assert bridge.state == "FAULT"  # the switch's provisional FAULT

        recover = asyncio.create_task(switcher.clear_motor_fault())
        await asyncio.sleep(0.05)
        assert not recover.done()
        assert inits == []  # no bring-up while the switch confirms
        # The recovery's hold began at the request, before it got the transition lock.
        assert bridge._engage_blocks == ["mode switch to Custom", "motor fault recovery"]

        go_on.set()
        assert await switch == {"status": "success", "mode": "CUSTOM"}
        res = await recover
        # The switch's own bring-up only (after its commit); the recovery found the motor idle.
        assert inits == [None]
        assert res["recovered"] is False
        assert res["state"] == "IDLE_WEIGHT_OFF" and res["weight_enabled"] is False
        assert bridge.engage_block_reason is None
    finally:
        go_on.set()
        await _settle_tasks(locals().get("switch"), locals().get("recover"))
        await _stop_loop_if_running(bridge)


async def test_link_loss_declared_by_a_failed_weight_off_during_a_switch_confirmation(monkeypatch):
    """#327's handlers declare the link lost on one serial error. One that hits a WEIGHT OFF
    while a switch to Stock waits for the board to confirm its opening disengage (the link
    otherwise fine: samples keep coming) must not let the switch's commit report the weight off,
    and the port is not handed to Stock: FAULT, weight counted as possibly on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    switcher = ModeSwitcher(bridge, _fake_ble(), "http://127.0.0.1:3000")
    create, su_calls = _fake_su()
    monkeypatch.setattr(asyncio, "create_subprocess_shell", create)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", create)
    released: list = []
    real_release = bridge.release_port

    async def release_noting():
        released.append(True)
        return await real_release()

    monkeypatch.setattr(bridge, "release_port", release_noting)
    verdicts: list = []
    real_confirm = bridge.disengage_and_confirm

    async def confirm_noting(*args, **kwargs):
        result = await real_confirm(*args, **kwargs)
        verdicts.append((result, bridge.state, bridge.weight_enabled))
        return result

    monkeypatch.setattr(bridge, "disengage_and_confirm", confirm_noting)
    confirming = asyncio.Event()
    go_on = asyncio.Event()
    real_wait = bridge._wait_for_board_resistance_off

    async def first_confirmation_held(*args, **kwargs):
        if not confirming.is_set():
            confirming.set()
            await go_on.wait()
        return await real_wait(*args, **kwargs)

    monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", first_confirmation_held)
    try:
        switch = asyncio.create_task(switcher.switch_to_stock())
        await confirming.wait()
        assert bridge._switch_confirming_ctrl is ctrl

        # A WEIGHT OFF (/api/motor/disable) whose write fails once with EIO.
        ctrl.broken = True
        with pytest.raises(daemon_main.HTTPException):
            await daemon_main.route_motor_disable()
        ctrl.broken = False
        assert bridge._link_lost is True  # declared by #327's handler

        go_on.set()
        res = await switch
        # The opening confirmation itself: not confirmed, FAULT, weight counted possibly on.
        assert verdicts[0] == (False, "FAULT", True)
        assert res["status"] == "error"
        assert released == []
        assert not any(mode_switcher_mod.STOCK_APP_PACKAGE in str(c) for c in su_calls)
        assert bridge.state == "FAULT"
        assert bridge.weight_possibly_on() is True
        assert bridge.engage_block_reason is None
    finally:
        go_on.set()
        await _settle_tasks(locals().get("switch"))
        await _stop_loop_if_running(bridge)


async def test_a_fail_safe_fault_begun_during_the_switch_disengage_write_is_not_cleared(
    monkeypatch,
):
    """The telemetry-loop fail-safe enters FAULT without _cmd_lock, so it can begin while the
    switch's disengage write runs in its worker thread. That FAULT is not the switch's
    provisional one: a confirmed settle window afterwards clears weight_enabled but leaves the
    bridge in FAULT, as for a switch that began in FAULT (Neon review of the #327 rebase)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    real_disable = bridge._disable_resistance_unlocked

    async def disable_during_which_the_fail_safe_faults(*args, **kwargs):
        await real_disable(*args, **kwargs)
        if kwargs.get("hold_on") is True:
            bridge.state = "FAULT"  # as _telemetry_loop_failsafe() does, on the event loop

    monkeypatch.setattr(
        bridge, "_disable_resistance_unlocked", disable_during_which_the_fail_safe_faults
    )
    try:
        await bridge.enable_resistance()
        assert bridge.state == "ACTIVE_WEIGHT_ON" and bridge.weight_enabled is True
        assert await bridge.disengage_and_confirm() is True  # the board did confirm it off
        assert bridge.weight_enabled is False  # cleared by the confirmation
        assert bridge.state == "FAULT"  # the fail-safe's FAULT stays
    finally:
        await _stop_loop_if_running(bridge)


async def test_a_link_loss_declared_before_the_switch_commit_keeps_fault(monkeypatch):
    """The telemetry loop (or, since #327, a handler's serial error) can declare the link lost
    after the switch's settle window and before its commit retakes _cmd_lock. The reconnect owns
    the link from then on (it disengages first): the commit doesn't report the weight off or
    leave FAULT while _link_lost is set (Neon review of the #327 rebase)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _hw_bridge(ctrl)
    await bridge.initialize()
    real_wait = bridge._wait_for_board_resistance_off

    async def confirmed_then_link_lost(*args, **kwargs):
        await real_wait(*args, **kwargs)
        await bridge._on_link_lost("test: declared before the commit")

    monkeypatch.setattr(bridge, "_wait_for_board_resistance_off", confirmed_then_link_lost)
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert await bridge.disengage_and_confirm() is False
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        assert bridge._switch_confirming_ctrl is None
    finally:
        await _stop_loop_if_running(bridge)


# --- Engage confirmation: resend the profile when turning the weight on, check the board latched on ---


async def test_enable_resends_current_profile_even_when_one_is_configured(caplog):
    ctrl = ProfileFakeController()
    bridge = _live_bridge(ctrl)
    await bridge.set_target_weight(20.0)
    ctrl.calls.clear()
    caplog.set_level("INFO", logger="tonal-daemon.motor")
    caplog.clear()

    await bridge.enable_resistance()
    assert ctrl.calls == [("profile", 20.0), ("enable",)]  # configure, then enable
    assert bridge.weight_enabled is True
    assert bridge.state == "ACTIVE_WEIGHT_ON"
    sent = [r.getMessage() for r in caplog.records if r.getMessage().startswith("Motor command sent")]
    assert sent == [
        "Motor command sent: profile 20.0 lb standard +0% (seq 1)",
        "Motor command sent: enable (seq 2)",
    ]

    # Every engage resends it, also a handle-button toggle
    await bridge.disable_resistance()
    ctrl.calls.clear()
    assert await bridge.toggle_resistance(from_button=True) is True
    assert ctrl.calls == [("profile", 20.0), ("enable",)]


@pytest.mark.parametrize("commanded", [True, False])
async def test_an_enable_with_the_weight_already_on_writes_no_profile(commanded):
    """A repeated enable, or one while the board latched on by itself, sends no profile to the
    loaded motor: only an enable that turns the weight on resends it."""
    ctrl = ProfileFakeController()
    bridge = _live_bridge(ctrl)
    await bridge.set_target_weight(20.0)
    await bridge.enable_resistance()
    assert bridge._hardware_reports_engaged()
    if not commanded:
        bridge.weight_enabled = False  # the daemon's record says off, the board's latch reads on
        bridge.state = "IDLE_WEIGHT_OFF"
    ctrl.calls.clear()
    await bridge.enable_resistance()
    assert ctrl.calls == [("enable",)]
    assert bridge.weight_enabled is True and bridge.state == "ACTIVE_WEIGHT_ON"


async def test_fresh_controller_first_enable_configures_min_weight():
    """A restarted daemon starts at the minimum with a new controller that holds no profile.

    Its first enable sends the minimum before the enable (main did this too, through the
    ``configured_profile is None`` branch); this keeps that case covered now that every enable
    resends the profile.
    """
    ctrl = ProfileFakeController(configured=False)
    bridge = _live_bridge(ctrl)
    assert bridge.target_weight_lb == 5.0

    await bridge.enable_resistance()
    assert ctrl.calls == [("profile", 5.0), ("enable",)]
    assert ctrl.configured_profile.base_tenths_lb == 50


async def _off_once_the_board_says_so(ctrl, bridge) -> None:
    """After the engage check's disengage: still counted as on, and off with the next sample."""
    assert bridge.weight_enabled is True and bridge.state == "ACTIVE_WEIGHT_ON"
    _board_frame(ctrl)  # sent after the disengage: the latch reads off
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert bridge.weight_enabled is False and bridge.state == "IDLE_WEIGHT_OFF"


async def test_engage_not_confirmed_turns_weight_off_and_reports(caplog):
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.set_target_weight(20.0)
    await bridge.enable_resistance()
    assert bridge.state == "ACTIVE_WEIGHT_ON"

    # Within the grace period nothing happens yet
    assert await bridge._check_engage_confirmed() is False
    assert bridge.weight_enabled is True

    _board_frame(ctrl)  # sent after the enable: the latch reads off
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    ctrl.calls.clear()
    with caplog.at_level("CRITICAL", logger="tonal-daemon.motor"):
        assert await bridge._check_engage_confirmed() is True
    # The disengage is a telemetry-loop stop (not awaited by the check, as on main since #254).
    await bridge._settle_loop_stop()
    assert any(
        r.levelname == "CRITICAL" and "did not engage after enable" in r.getMessage()
        for r in caplog.records
    )
    safety = [e for e in events if e.get("type") == "safety_event"]
    assert len(safety) == 1
    assert safety[0]["reason"] == "ENGAGE_NOT_CONFIRMED"
    assert safety[0]["target_weight_lb"] == 20.0
    assert ctrl.calls == [("disable",)]  # a disengage, never a retried enable
    await _off_once_the_board_says_so(ctrl, bridge)
    assert ("enable",) not in ctrl.calls

    # Fires once per enable
    assert await bridge._check_engage_confirmed() is False


async def test_a_repeated_enable_running_when_the_engage_check_fires_does_not_report_on():
    """Its write can't be called back, but the check's disengage is queued behind it: the caller gets
    the refusal, not an "on" that is turned off a moment later."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    _board_frame(ctrl)  # sent after the enable: the latch reads off
    writing, release = threading.Event(), threading.Event()
    enable = ctrl.enable_resistance

    def slow_enable():
        writing.set()
        assert release.wait(5)
        enable()

    ctrl.enable_resistance = slow_enable
    again = asyncio.ensure_future(bridge.enable_resistance())
    assert await asyncio.get_running_loop().run_in_executor(None, writing.wait, 5)
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    assert await bridge._check_engage_confirmed() is True
    release.set()
    with pytest.raises(RuntimeError, match="was not confirmed"):
        await again
    await bridge._settle_loop_stop()
    assert ctrl.calls[-2:] == [("enable",), ("disable",)]
    await _off_once_the_board_says_so(ctrl, bridge)


async def test_a_load_accepted_at_the_limit_can_be_turned_on():
    """75.18 lb + 33 % is 99.99 lb, but the stored 75.2 lb + 33 % is 100.02 lb. The motor gets 100.0
    in its 0.1 lb steps both times, so the resend at the enable takes it too."""
    ctrl = ProfileFakeController()
    bridge = _live_bridge(ctrl)
    bridge.max_weight = 100.0
    await bridge.set_target_weight(75.18, "chains", 33)
    assert bridge.target_weight_lb == 75.2
    await bridge.enable_resistance()
    assert ctrl.calls[-2:] == [("profile", 75.2), ("enable",)]
    assert ctrl.configured_profile.peak_tenths_lb == 1000
    # A request for that weight is still judged as before, and so is a stored load over a lowered limit.
    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.set_target_weight(75.2, "chains", 33)
    await bridge.disable_resistance()
    bridge.max_weight = 90.0
    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.enable_resistance()
    assert bridge.weight_enabled is False


async def test_engage_not_confirmed_by_a_latch_on_sample_from_before_the_enable(caplog):
    """Only telemetry sent after the enable counts: a stale latch-on sample doesn't confirm. With
    none, nothing shows the weight off either: it counts as on although the disengage went out."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    # The last sample before the enable already reads the latch on, and no new one arrives.
    ctrl.telemetry = SimpleNamespace(device_enabled=True, applied_resistance_lb=5.0)
    await bridge.enable_resistance()
    assert await bridge._check_engage_confirmed() is False
    assert bridge._engage_pending_since is not None  # not confirmed by the stale sample

    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    with caplog.at_level("CRITICAL", logger="tonal-daemon.motor"):
        assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()  # the disengage runs as the loop-stop task
    assert any(
        "did not engage after enable" in r.getMessage()
        and "no telemetry sample sent since the enable" in r.getMessage()
        for r in caplog.records
    )
    assert [e["reason"] for e in events if e.get("type") == "safety_event"] == [
        "ENGAGE_NOT_CONFIRMED"
    ]
    assert ctrl.calls[-1] == ("disable",)
    assert bridge.weight_enabled is True
    assert bridge.state == "ACTIVE_WEIGHT_ON"
    with pytest.raises(MotorLoadRefused):
        bridge._check_disengaged_for_load()  # no attachment or load change on a guess


async def test_an_off_reading_from_before_the_disengage_does_not_report_the_weight_off():
    """CodeRabbit on #422: the board may take the enable after that reading, ignore the disengage and
    then say nothing more. The weight counts as on, and the disengage is sent again."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    _board_frame(ctrl)  # sent after the enable: the latch reads off
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    ctrl.calls.clear()
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert await bridge._check_engage_confirmed() is False  # not sent again at once
    assert bridge.weight_enabled is True and bridge.state == "ACTIVE_WEIGHT_ON"
    bridge._engage_silent_stop_at -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",), ("disable",)]
    await _off_once_the_board_says_so(ctrl, bridge)


async def _silent_engage_stopped(**changes):
    """An engage the board says nothing about at all, after the check sent its disengage."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.enable_resistance()
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    ctrl.calls.clear()
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",)]
    assert bridge.weight_enabled is True and bridge.state == "ACTIVE_WEIGHT_ON"
    return ctrl, bridge, events


async def test_a_silent_engage_is_reported_off_once_the_board_reads_off():
    ctrl, bridge, events = await _silent_engage_stopped()
    assert await bridge._check_engage_confirmed() is False  # still silent, and not sent again yet
    assert bridge.weight_enabled is True
    _board_frame(ctrl)  # sent after the disengage: the latch reads off
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert bridge.weight_enabled is False and bridge.state == "IDLE_WEIGHT_OFF"
    assert ("enable",) not in ctrl.calls
    assert await bridge._check_engage_confirmed() is False  # done
    assert [e["reason"] for e in events if e.get("type") == "safety_event"] == ["ENGAGE_NOT_CONFIRMED"]


async def test_a_late_engage_is_turned_off_again_as_fast_as_an_uncommanded_one():
    """The board takes the enable after the check gave up, drops the disengage and reads on."""
    ctrl, bridge, _ = await _silent_engage_stopped()
    _board_frame(ctrl, device_enabled=True)  # sent after the disengage
    assert await bridge._check_engage_confirmed() is False  # not on the same tick
    bridge._engage_silent_stop_at -= bridge.UNCOMMANDED_LATCH_GRACE_SEC + 0.01
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",), ("disable",)]
    assert bridge.weight_enabled is True
    await _off_once_the_board_says_so(ctrl, bridge)


async def test_a_late_engage_after_a_failed_stop_is_turned_off_by_the_guard():
    """The check's disengage fails, then the board takes the enable: FAULT (no enables), and the
    uncommanded-engage guard sends the next one after its 0.5 s, not after 2."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    works = ctrl.disable_resistance

    def fails():
        raise ValueError("write failed")

    ctrl.disable_resistance = fails
    ctrl.calls.clear()
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert bridge.state == "FAULT" and bridge.weight_enabled is True
    ctrl.disable_resistance = works
    _board_frame(ctrl, device_enabled=True)
    bridge._last_enable_cmd_ts -= bridge.ENABLE_CMD_SETTLE_SEC + 0.1
    assert await bridge._check_uncommanded_engage(True) is False  # first seen
    bridge._last_uncommanded_alert_ts = time.monotonic() - 2.1  # its rate limit is not under test
    bridge._uncommanded_latch_since -= bridge.UNCOMMANDED_LATCH_GRACE_SEC + 0.01
    assert await bridge._check_uncommanded_engage(True) is True
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",)]


async def test_a_failed_last_stop_after_an_unconfirmed_engage_is_a_fault():
    """The board already reads off, but the disengage that goes with the report fails: FAULT, which
    every client shows, and not a weight that just stays on."""
    ctrl, bridge, _ = await _silent_engage_stopped()
    _board_frame(ctrl)  # sent after the disengage: the latch reads off

    def fails():
        raise ValueError("write failed")

    ctrl.disable_resistance = fails
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert bridge.state == "FAULT" and bridge.weight_enabled is True


async def test_an_enable_is_refused_while_the_last_stop_is_on_its_way():
    """Otherwise it would be turned off again by the stop that is already queued."""
    ctrl, bridge, _ = await _silent_engage_stopped()
    _board_frame(ctrl)  # sent after the disengage: the latch reads off
    assert await bridge._check_engage_confirmed() is True  # queued, not sent yet
    with pytest.raises(RuntimeError, match="was not confirmed"):
        await bridge.enable_resistance()
    await bridge._settle_loop_stop()
    assert ("enable",) not in ctrl.calls
    assert bridge.weight_enabled is False and bridge.state == "IDLE_WEIGHT_OFF"
    await bridge.enable_resistance()  # and now it works
    assert bridge.weight_enabled is True


async def test_an_off_reading_while_the_disengage_waits_does_not_report_the_weight_off():
    """Only a sample sent after the disengage write returned counts, not one from the time it queued."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    _board_frame(ctrl)
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    ctrl.calls.clear()
    await bridge._cmd_lock.acquire()
    try:
        assert await bridge._check_engage_confirmed() is True
        await asyncio.sleep(0.02)
        _board_frame(ctrl)  # the latch reads off, the disengage isn't written yet
    finally:
        bridge._cmd_lock.release()
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",)]
    assert await bridge._check_engage_confirmed() is False
    await _off_once_the_board_says_so(ctrl, bridge)


@pytest.mark.parametrize("board", ["silent", "latch on"])
async def test_a_silent_engage_is_turned_off_again_until_the_board_reads_off(board):
    ctrl, bridge, _ = await _silent_engage_stopped()
    if board == "latch on":
        _board_frame(ctrl, device_enabled=True)  # the enable got through after all
        assert await bridge._check_engage_confirmed() is False  # at the bounded rate
    bridge._engage_silent_stop_at -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",), ("disable",)]
    assert bridge.weight_enabled is True  # until a sample after this one reads off


async def test_a_weight_off_or_a_new_enable_ends_the_silent_engages_stop():
    ctrl, bridge, _ = await _silent_engage_stopped()
    await bridge.disable_resistance()  # the lifter's own
    assert await bridge._check_engage_confirmed() is False
    assert bridge._engage_silent_stop_at is None

    ctrl, bridge, _ = await _silent_engage_stopped()
    await bridge.enable_resistance()
    assert bridge._engage_silent_stop_at is None and bridge._engage_pending_since is not None


@pytest.mark.parametrize("latched_late", [False, True])
async def test_engaging_again_after_an_unconfirmed_engage_sends_the_profile_again(latched_late):
    """Reviewed on #422: the weight still counts as on then, but it was turned off. Only a board that
    reads on gets no profile write."""
    ctrl, bridge, _ = await _silent_engage_stopped()
    if latched_late:
        _board_frame(ctrl, device_enabled=True)
    ctrl.calls.clear()
    await bridge.enable_resistance()
    profile = [] if latched_late else [("profile", bridge.target_weight_lb)]
    assert ctrl.calls == profile + [("enable",)]


async def test_a_silent_engages_stop_waits_while_a_command_holds_the_lock():
    """A new enable may be on its way: a stop queued behind it would turn that one off."""
    ctrl, bridge, _ = await _silent_engage_stopped()
    bridge._engage_silent_stop_at -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    async with bridge._cmd_lock:
        assert await bridge._check_engage_confirmed() is False
        assert not bridge._loop_stop_busy(time.monotonic())
    assert await bridge._check_engage_confirmed() is True  # still due
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",), ("disable",)]


@pytest.mark.parametrize("ahead", ["load changes", "a new enable"])
async def test_commands_without_a_gap_do_not_hold_off_a_silent_engages_stop(ahead):
    """CodeRabbit on #422: each command hands the lock to the next, so no tick finds it free."""
    ctrl, bridge, _ = await _silent_engage_stopped()
    _board_frame(ctrl, device_enabled=True)  # the board took the enable late
    bridge._engage_silent_stop_at -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    await bridge._cmd_lock.acquire()  # the command running now
    if ahead == "load changes":
        queued = asyncio.ensure_future(bridge.set_target_weight(12.0))
    else:
        queued = asyncio.ensure_future(bridge.enable_resistance())
    await asyncio.sleep(0)
    assert await bridge._check_engage_confirmed() is False  # they go first
    bridge._engage_stop_held_since -= bridge.ENGAGE_STOP_LOCK_WAIT_SEC + 0.01
    assert await bridge._check_engage_confirmed() is True  # now it has its place in the queue
    await asyncio.sleep(0)
    behind = asyncio.ensure_future(bridge.set_target_weight(14.0))
    await asyncio.sleep(0)
    assert bridge._cmd_lock.locked() and ctrl.calls == [("disable",)]
    bridge._cmd_lock.release()
    results = await asyncio.gather(queued, behind, return_exceptions=True)
    await bridge._settle_loop_stop()
    names = [call[0] for call in ctrl.calls]
    assert names.count("disable") == 2 and "enable" not in names
    if ahead == "load changes":
        assert results[0] is None or not isinstance(results[0], Exception)
        assert names.index("disable", 1) < len(names) - 1  # ahead of the change that came later
    else:
        assert "was not confirmed" in str(results[0])  # refused, not turned off unseen
    assert bridge.weight_enabled is True  # until the board reads off
    await _off_once_the_board_says_so(ctrl, bridge)


async def test_a_new_enable_that_got_the_lock_is_not_cut_off_by_what_ran_before_it():
    """Commands ahead of it used up the wait of the unconfirmed engage's next disengage."""
    ctrl, bridge, _ = await _silent_engage_stopped()
    bridge._engage_silent_stop_at -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    bridge._engage_stop_held_since = time.monotonic() - 10.0
    writing, go_on = threading.Event(), threading.Event()
    configure = ctrl.configure_resistance

    def slow(profile):
        writing.set()
        go_on.wait(5.0)
        return configure(profile)

    ctrl.configure_resistance = slow
    ctrl.calls.clear()
    engage = asyncio.ensure_future(bridge.enable_resistance())
    assert await _wait_for(writing.is_set)
    assert await bridge._check_engage_confirmed() is False
    go_on.set()
    await engage
    assert ctrl.calls == [("profile", bridge.target_weight_lb), ("enable",)]
    assert bridge.weight_enabled is True and bridge._engage_silent_stop_at is None


async def test_a_silent_engages_stop_waits_afresh_once_the_lock_was_free():
    ctrl, bridge, _ = await _silent_engage_stopped()
    async with bridge._cmd_lock:
        assert await bridge._check_engage_confirmed() is False
    assert bridge._engage_stop_held_since is not None
    assert await bridge._check_engage_confirmed() is False  # not due yet, and the lock is free
    assert bridge._engage_stop_held_since is None


async def test_a_silent_engages_next_stop_counts_from_the_end_of_the_last_one():
    ctrl, bridge, _ = await _silent_engage_stopped()
    bridge._engage_silent_stop_at -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    release = asyncio.Event()
    busy = asyncio.ensure_future(release.wait())
    bridge._loop_stop_task = busy  # a slow write
    assert await bridge._check_engage_confirmed() is False
    release.set()
    await busy
    assert await bridge._check_engage_confirmed() is False  # the board gets time to answer
    assert ctrl.calls == [("disable",)]


async def test_a_silent_engage_whose_disengage_fails_is_never_reported_off():
    """An off reading confirmed for an earlier set's disengage doesn't count for this engage."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.disable_resistance()
    _board_frame(ctrl)
    assert bridge._board_disengage_confirmed()
    await bridge.enable_resistance()

    def fails():
        raise OSError("write failed")

    ctrl.disable_resistance = fails
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    for _ in range(3):
        await bridge._check_engage_confirmed()
        await bridge._settle_loop_stop()
    assert bridge.weight_enabled is True and bridge.state == "FAULT"


@pytest.mark.parametrize("decoded", ["during the enable write", "late, from a read already returned"])
async def test_engage_not_confirmed_by_a_latch_on_frame_sent_before_the_enable_returned(decoded):
    """A frame the board sent before the enable write returned says nothing about the enable,
    even when it is decoded afterwards (receive buffer), so it is a new object to the daemon."""
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    ctrl._stop.set()  # no streaming: the test delivers every frame
    ctrl._thread.join(timeout=1.0)

    def enable():
        ctrl._write("enable_resistance")
        if decoded == "during the enable write":
            ctrl.read_once(device_enabled=True)

    ctrl.enable_resistance = enable
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    if decoded != "during the enable write":
        ctrl.decode_late(device_enabled=True)
    assert await bridge._check_engage_confirmed() is False
    assert bridge._engage_pending_since is not None  # not confirmed

    ctrl.read_once(device_enabled=True)  # the first read after the write sets the threshold
    ctrl.read_once(device_enabled=True)
    assert await bridge._check_engage_confirmed() is False
    assert bridge._engage_pending_since is None  # a frame sent after it does confirm


async def test_repeated_enables_do_not_put_off_the_engage_check():
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    _board_frame(ctrl)  # sent after the enable: the latch reads off
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    first = bridge._engage_pending_since
    await bridge.enable_resistance()  # a client's second enable, the latch still off
    assert bridge._engage_pending_since == first
    assert await bridge._check_engage_confirmed() is True
    await bridge._settle_loop_stop()
    await _off_once_the_board_says_so(ctrl, bridge)


@pytest.mark.parametrize("when", ["queued for the command lock", "during its profile write"])
async def test_no_enable_is_sent_after_the_engage_check_fired(monkeypatch, when):
    """An enable already queued, or writing its profile (a controller with none on record), when
    the check fires is refused: the check's disengage waits behind it for the command lock."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    _board_frame(ctrl)  # sent after the enable: the latch reads off
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    ctrl.calls.clear()

    if when == "queued for the command lock":
        await bridge._cmd_lock.acquire()
        second = asyncio.ensure_future(bridge.enable_resistance())
        await asyncio.sleep(0.01)
        assert await bridge._check_engage_confirmed() is True
        bridge._cmd_lock.release()
    else:
        write_profile = bridge._set_target_weight_unlocked

        async def fire_during_write(*args, **kwargs):
            await write_profile(*args, **kwargs)
            assert await bridge._check_engage_confirmed() is True

        monkeypatch.setattr(bridge, "_set_target_weight_unlocked", fire_during_write)
        ctrl.configured_profile = None
        second = asyncio.ensure_future(bridge.enable_resistance())
    with pytest.raises(RuntimeError, match="not confirmed"):
        await second
    await bridge._settle_loop_stop()
    assert ("enable",) not in ctrl.calls
    assert ctrl.calls[-1] == ("disable",)
    await _off_once_the_board_says_so(ctrl, bridge)


async def test_an_enable_after_the_weight_went_off_starts_a_new_engage_check():
    """A path that records the weight off without clearing the check (a bring-up's or a mode
    switch's disengage), followed by an enable before the loop's next tick."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    old_mark = bridge._engage_mark
    bridge._mark_disengaged()
    await bridge.enable_resistance()
    assert bridge._engage_mark is not old_mark
    assert await bridge._check_engage_confirmed() is False  # a full grace period again
    assert bridge.weight_enabled is True


async def test_engage_logs_latch_and_applied_weight_once_after_grace(caplog):
    ctrl = ProfileFakeController()
    bridge = _live_bridge(ctrl)
    await bridge.set_target_weight(20.0)
    caplog.set_level("INFO", logger="tonal-daemon.motor")
    caplog.clear()
    await bridge.enable_resistance()
    _board_frame(ctrl)
    assert await bridge._check_engage_confirmed() is False  # latch on in a new sample
    assert bridge._engage_pending_since is None
    assert any(r.getMessage().startswith("Board latched on") for r in caplog.records)
    assert not any(r.getMessage().startswith("Engage check") for r in caplog.records)

    bridge._engage_report_due -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    assert await bridge._check_engage_confirmed() is False
    assert await bridge._check_engage_confirmed() is False
    reports = [r.getMessage() for r in caplog.records if r.getMessage().startswith("Engage check")]
    assert reports == [
        "Engage check 2.0 s after enable: latch on, applied 20.0 lb per cable, "
        "motor tension ? lb; target 20.0 lb standard"
    ]
    assert bridge.weight_enabled is True
    assert bridge.state == "ACTIVE_WEIGHT_ON"


async def test_engage_confirmed_when_latch_comes_on_within_grace():
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.enable_resistance()
    assert await bridge._check_engage_confirmed() is False

    # The board's latch comes on (ramp finished) before the grace period ends
    _board_frame(ctrl, device_enabled=True, applied_resistance_lb=5.0)
    assert await bridge._check_engage_confirmed() is False
    assert bridge._engage_pending_since is None

    # Later samples are not judged for this enable
    _board_frame(ctrl, device_enabled=False, applied_resistance_lb=0.0)
    assert await bridge._check_engage_confirmed() is False
    assert bridge.weight_enabled is True
    assert bridge.state == "ACTIVE_WEIGHT_ON"
    assert not any(e.get("type") == "safety_event" for e in events)
    assert ("disable",) not in ctrl.calls


async def test_engage_confirm_skipped_after_disable_and_in_mock_mode():
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    await bridge.disable_resistance()  # turned off before the grace period ended
    assert bridge._engage_pending_since is None
    assert await bridge._check_engage_confirmed() is False

    mock_bridge = MotorBridge(make_test_config(mock_mode=True))
    mock_bridge.state = "IDLE_WEIGHT_OFF"
    events: list = []
    mock_bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await mock_bridge.enable_resistance()
    assert mock_bridge._engage_pending_since is None
    mock_bridge._engage_pending_since = time.monotonic() - 10.0  # even if one were pending
    assert await mock_bridge._check_engage_confirmed() is False
    assert mock_bridge.weight_enabled is True
    assert mock_bridge.state == "ACTIVE_WEIGHT_ON"
    assert events == []


async def test_engage_not_confirmed_waits_for_a_loop_stop_in_flight_and_never_blocks_the_loop():
    """The unconfirmed-engage disengage is one of the telemetry loop's stops. While another
    stop is in flight (here one stuck waiting) the check decides again on a later tick instead of
    awaiting _cmd_lock or a write inside the loop; a disengage among those stops clears it."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.set_target_weight(20.0)
    await bridge.enable_resistance()
    _board_frame(ctrl)  # sent after the enable: the latch reads off
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    release = asyncio.Event()
    busy = asyncio.ensure_future(release.wait())
    bridge._loop_stop_task = busy
    ctrl.calls.clear()
    try:
        assert await bridge._check_engage_confirmed() is False  # returns at once, nothing sent
        assert bridge._engage_pending_since is not None
        assert bridge.weight_enabled is True and ctrl.calls == []
    finally:
        release.set()
        await busy
    assert await bridge._check_engage_confirmed() is True  # the next tick sends it
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",)]
    await _off_once_the_board_says_so(ctrl, bridge)


async def test_engage_not_confirmed_does_not_hold_the_loop_while_the_command_lock_is_held():
    """The check itself never waits for _cmd_lock (the loop would stall: heartbeat watchdog,
    loop-stall watchdog); the dispatched stop sends the disengage once the lock is free."""
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    _board_frame(ctrl)  # sent after the enable: the latch reads off
    bridge._engage_pending_since -= motor_bridge_mod.ENGAGE_CONFIRM_GRACE_SEC + 0.1
    ctrl.calls.clear()
    await bridge._cmd_lock.acquire()
    try:
        assert await asyncio.wait_for(bridge._check_engage_confirmed(), timeout=1.0) is True
        await asyncio.sleep(0.05)
        assert ctrl.calls == []  # waiting for the lock, in the loop-stop task
        assert bridge._loop_stop_busy(time.monotonic())
    finally:
        bridge._cmd_lock.release()
    await bridge._settle_loop_stop()
    assert ctrl.calls == [("disable",)]
    await _off_once_the_board_says_so(ctrl, bridge)


async def test_disengage_writes_are_logged_with_their_sequence(caplog):
    """Every disengage goes through _write_disengage(); it logs the written frame's
    sequence number as the profile and enable writes do (engage-confirm's command log)."""
    ctrl = ProfileFakeController()
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    caplog.set_level("INFO", logger="tonal-daemon.motor")
    caplog.clear()
    await bridge.disable_resistance()
    sent = [r.getMessage() for r in caplog.records if r.getMessage().startswith("Motor command sent")]
    assert sent == ["Motor command sent: disable (seq 2)"]


async def test_telemetry_loop_reports_engage_that_never_latched(monkeypatch):
    """On the hardware telemetry loop: the board takes the enable write, its latch stays off."""
    monkeypatch.setattr(motor_bridge_mod, "ENGAGE_CONFIRM_GRACE_SEC", 0.2)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    ctrl.enable_resistance = lambda: ctrl._write("enable_resistance")  # no latch
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        await bridge.enable_resistance()
        assert bridge.state == "ACTIVE_WEIGHT_ON"
        assert await _wait_for(lambda: bridge.state == "IDLE_WEIGHT_OFF")
        assert bridge.weight_enabled is False
        assert any(e.get("reason") == "ENGAGE_NOT_CONFIRMED" for e in events)
        assert log.count(("ctrl", "enable_resistance")) == 1
        assert log[-1] == ("ctrl", "disable_resistance")
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


# --- The board turns the weight off by itself (its latch drops mid-engagement) ---


async def _latched_bridge(ctrl=None):
    """A live bridge with the weight on and the engage confirmed by the board's latch."""
    ctrl = ctrl if ctrl is not None else ProfileFakeController()
    bridge = _live_bridge(ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.set_target_weight(20.0)
    await bridge.enable_resistance()
    _board_frame(ctrl)
    assert await bridge._check_engage_confirmed() is False
    assert bridge._engage_pending_since is None  # confirmed
    ctrl.calls.clear()
    return ctrl, bridge, events


async def _run_latch_off(ctrl, bridge, samples=None, age=None) -> bool:
    """The latch reads off in ``samples`` new samples, the first of them ``age`` seconds old."""
    samples = motor_bridge_mod.LATCH_DROP_SAMPLES if samples is None else samples
    age = motor_bridge_mod.LATCH_DROP_DEBOUNCE_SEC + 0.1 if age is None else age
    fired = False
    for i in range(samples):
        _board_frame(ctrl, device_enabled=False, applied_resistance_lb=0.0)
        counts_from = bridge._latch_off_after
        fired = await bridge._check_dropped_latch() or fired
        if i == 0 and bridge._latch_off_after == counts_from:  # it counts: nothing of ours running
            _rx_record(ctrl)._latch_off_times[-1] -= age
            bridge._latch_off_after = min(counts_from, counts_from - age)
    return fired


def _button_press(bridge) -> None:
    bridge._on_swolectl_frame(
        SimpleNamespace(message_type=0x1033, payload=b"\x01\x01", source=1)
    )


async def test_dropped_latch_turns_weight_off_and_reports(caplog):
    ctrl, bridge, events = await _latched_bridge()
    with caplog.at_level("WARNING", logger="tonal-daemon.motor"):
        assert await _run_latch_off(ctrl, bridge) is True
    await bridge._settle_loop_stop()
    assert any(
        r.levelname == "WARNING" and "turned the weight off by itself" in r.getMessage()
        for r in caplog.records
    )
    safety = [e for e in events if e.get("type") == "safety_event"]
    assert [e["reason"] for e in safety] == ["MOTOR_BOARD_WEIGHT_OFF"]
    assert safety[0]["target_weight_lb"] == 20.0
    assert safety[0]["profile_mode"] == bridge.profile_mode  # the apps explain a Burnout release
    assert bridge.weight_enabled is False and bridge.state == "IDLE_WEIGHT_OFF"
    assert ctrl.calls == [("disable",)]  # a disengage, never an enable
    assert await _run_latch_off(ctrl, bridge) is False  # once


@pytest.mark.parametrize("short_of", ["time", "samples", "new samples"])
async def test_dropped_latch_needs_the_debounce_in_new_samples(short_of):
    ctrl, bridge, events = await _latched_bridge()
    if short_of == "time":
        assert await _run_latch_off(ctrl, bridge, samples=10, age=0.0) is False
    elif short_of == "samples":
        assert await _run_latch_off(ctrl, bridge, samples=2) is False
    else:  # telemetry stopped: the same off sample, however long it is read
        assert await _run_latch_off(ctrl, bridge, samples=1) is False
        for _ in range(10):
            assert await bridge._check_dropped_latch() is False
    assert bridge.weight_enabled is True and events == [] and ctrl.calls == []


@pytest.mark.parametrize("latch", [True, None])
async def test_dropped_latch_starts_over_when_the_latch_reads_on_or_unknown(latch):
    ctrl, bridge, events = await _latched_bridge()
    assert await _run_latch_off(ctrl, bridge, samples=2) is False
    _board_frame(ctrl, device_enabled=latch)
    assert await bridge._check_dropped_latch() is False
    _board_frame(ctrl, device_enabled=False)
    assert await bridge._check_dropped_latch() is False
    assert _rx_record(ctrl).latch_off_run(0.0) == (1, 0.0)
    assert bridge.weight_enabled is True and events == []


@pytest.mark.parametrize("latch", [True, None])
async def test_dropped_latch_starts_over_for_a_sample_the_loop_never_saw(latch):
    """CodeRabbit on #468: an off frame replaced it before the next tick."""
    ctrl, bridge, events = await _latched_bridge()
    assert await _run_latch_off(ctrl, bridge, samples=2) is False
    _board_frame(ctrl, device_enabled=latch)
    for _ in range(motor_bridge_mod.LATCH_DROP_SAMPLES):
        _board_frame(ctrl, device_enabled=False)
    assert await bridge._check_dropped_latch() is False
    assert bridge.weight_enabled is True and events == [] and ctrl.calls == []


async def test_dropped_latch_is_timed_by_the_samples_not_by_the_ticks():
    """CodeRabbit on #468: off samples close together, looked at only after a slow tick."""
    ctrl, bridge, events = await _latched_bridge()
    for _ in range(motor_bridge_mod.LATCH_DROP_SAMPLES):
        _board_frame(ctrl, device_enabled=False)
        assert await bridge._check_dropped_latch() is False
    times = _rx_record(ctrl)._latch_off_times
    for i in range(len(times)):  # all of them long ago
        times[i] -= 10.0
    bridge._latch_off_after -= 20.0
    assert await bridge._check_dropped_latch() is False
    assert bridge.weight_enabled is True and events == []


async def test_dropped_latch_does_not_count_a_presss_time_no_tick_came_in():
    ctrl, bridge, events = await _latched_bridge()
    now = time.monotonic()
    bridge._latch_off_after = now - 20.0
    bridge._last_mcb_button_ts = now - 0.55  # its time ended 0.05 s ago, and the loop stood still
    _rx_record(ctrl)._latch_off_times.extend([now - 0.54, now - 0.3, now - 0.01])
    assert await bridge._check_dropped_latch() is False
    assert bridge.weight_enabled is True and events == [] and ctrl.calls == []


async def test_dropped_latch_is_noticed_at_any_frame_rate(monkeypatch):
    ctrl, bridge, _ = await _latched_bridge()
    clock = [time.monotonic() + 1.0]
    monkeypatch.setattr(motor_bridge_mod.time, "monotonic", lambda: clock[0])
    rx = _rx_record(ctrl)
    ctrl.telemetry = SimpleNamespace(device_enabled=False, applied_resistance_lb=0.0)
    for _ in range(12_000):  # 2000 a second for 6 s
        clock[0] += 0.0005
        rx.on_frame(_RX_MOTOR_FRAME)
    samples, off_for = rx.latch_off_run(0.0)
    assert samples <= 10_001 and off_for >= motor_bridge_mod.LATCH_DROP_DEBOUNCE_SEC


async def test_no_engage_slips_in_before_a_dropped_latchs_disengage():
    """Reviewed on #468: it would report the weight on, just to be turned off by that disengage."""
    ctrl, bridge, _ = await _latched_bridge()
    assert await _run_latch_off(ctrl, bridge) is True  # its disengage is a task not yet started
    with pytest.raises(RuntimeError, match="turned the weight off by itself"):
        await bridge.enable_resistance()
    await bridge._settle_loop_stop()
    assert ("enable",) not in ctrl.calls and bridge.weight_enabled is False
    await bridge.enable_resistance()  # after it, as usual
    assert bridge.weight_enabled is True


async def test_a_weight_off_forgets_the_confirmed_latch_at_once():
    ctrl, bridge, _ = await _latched_bridge()
    assert bridge._latched_ctrl is ctrl
    await bridge.disable_resistance()
    assert bridge._latched_ctrl is None


async def test_dropped_latch_is_not_judged_before_the_latch_confirmed_the_engage():
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    _board_frame(ctrl)
    assert await bridge._check_engage_confirmed() is False  # still within its grace period
    assert await _run_latch_off(ctrl, bridge) is False
    assert bridge.weight_enabled is True


async def test_dropped_latch_needs_a_new_confirmation_after_another_enable():
    ctrl, bridge, events = await _latched_bridge()
    ctrl.latches = False
    await bridge.enable_resistance()
    ctrl.calls.clear()
    assert await _run_latch_off(ctrl, bridge) is False  # the engage check's case now
    assert bridge.weight_enabled is True and events == [] and ctrl.calls == []


async def test_a_button_press_that_turns_the_latch_off_stays_a_plain_toggle(caplog):
    """The board turns its own latch off on the press, before the daemon handles it."""
    ctrl, bridge, events = await _latched_bridge()
    presses: list = []
    bridge.register_ble_button_callback(presses.append)
    _button_press(bridge)
    assert len(presses) == 1
    with caplog.at_level("WARNING", logger="tonal-daemon.motor"):
        assert await _run_latch_off(ctrl, bridge) is False  # held for the press to be handled
    assert await bridge.toggle_resistance(from_button=True) is False
    bridge._last_mcb_button_ts = 0.0
    assert await _run_latch_off(ctrl, bridge) is False
    assert ctrl.calls == [("disable",)]
    assert [e for e in events if e.get("type") == "safety_event"] == []
    assert "by itself" not in caplog.text
    assert bridge.state == "IDLE_WEIGHT_OFF"


@pytest.mark.parametrize("busy", ["command lock held", "disengage write running"])
async def test_dropped_latch_waits_while_a_command_of_ours_is_in_flight(busy):
    ctrl, bridge, events = await _latched_bridge()
    if busy == "command lock held":  # a WEIGHT OFF, a press or a weight change being sent
        await bridge._cmd_lock.acquire()
    else:  # a disengage write whose worker thread has not returned
        bridge._off_write_ctrl[99] = ctrl
    assert await _run_latch_off(ctrl, bridge) is False
    assert bridge.weight_enabled is True and events == [] and ctrl.calls == []
    if busy == "command lock held":
        bridge._cmd_lock.release()
    else:
        del bridge._off_write_ctrl[99]
    # The debounce starts only now
    assert await _run_latch_off(ctrl, bridge, samples=10, age=0.0) is False


@pytest.mark.parametrize(
    "change", ["weight off", "FAULT", "STOCK_MODE", "link lost", "new controller", "read-only"]
)
async def test_dropped_latch_is_forgotten_when_the_engagement_is_over(change):
    ctrl, bridge, events = await _latched_bridge()
    if change == "weight off":
        bridge.weight_enabled = False
    elif change in ("FAULT", "STOCK_MODE"):
        bridge.state = change
    elif change == "link lost":
        bridge._link_lost = True
    elif change == "new controller":
        bridge._controller = ProfileFakeController()
    else:
        bridge.config["safety"]["allow_motor_commands"] = False
    assert await _run_latch_off(ctrl, bridge) is False
    assert bridge._latched_ctrl is None
    assert events == [] and ctrl.calls == []


async def test_dropped_latch_is_not_judged_without_a_latch_field_or_in_mock_mode():
    ctrl = ProfileFakeController(latches=False)
    bridge = _live_bridge(ctrl)
    await bridge.enable_resistance()
    _rx_deliver(ctrl, SimpleNamespace(applied_resistance_lb=5.0))
    assert await bridge._check_engage_confirmed() is False
    assert await bridge._check_dropped_latch() is False
    assert bridge._latched_ctrl is None and bridge.weight_enabled is True

    mock_bridge = MotorBridge(make_test_config(mock_mode=True))
    mock_bridge.state = "IDLE_WEIGHT_OFF"
    await mock_bridge.enable_resistance()
    assert await mock_bridge._check_engage_confirmed() is False
    assert await mock_bridge._check_dropped_latch() is False
    assert mock_bridge.weight_enabled is True


async def test_dropped_latch_waits_for_a_loop_stop_in_flight():
    ctrl, bridge, events = await _latched_bridge()
    other = asyncio.ensure_future(asyncio.sleep(60))
    bridge._loop_stop_task = other
    try:
        assert await _run_latch_off(ctrl, bridge) is False
        assert events == []
    finally:
        other.cancel()
    bridge._loop_stop_task = None
    assert await bridge._check_dropped_latch() is True
    await bridge._settle_loop_stop()
    assert bridge.weight_enabled is False


async def test_one_press_engages_again_after_the_board_dropped_its_latch():
    """Without the check the daemon still counts the weight as on, so the next press (on which
    the board turns its latch on) is taken for a WEIGHT OFF."""
    ctrl, bridge, _ = await _latched_bridge()
    await _run_latch_off(ctrl, bridge)
    await bridge._settle_loop_stop()
    ctrl.calls.clear()
    assert await bridge.toggle_resistance(from_button=True) is True
    assert ctrl.calls == [("profile", 20.0), ("enable",)]


async def test_telemetry_loop_notices_a_dropped_latch():
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = _live_bridge(ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    loop_task = asyncio.ensure_future(bridge._hardware_telemetry_loop())
    try:
        bridge.update_heartbeat()
        await bridge.enable_resistance()
        assert await _wait_for(lambda: bridge._latched_ctrl is ctrl)
        ctrl._new_sample(device_enabled=False, applied_resistance_lb=0.0)
        assert await _wait_for(lambda: bridge.state == "IDLE_WEIGHT_OFF")
        await bridge._settle_loop_stop()
    finally:
        loop_task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await loop_task
        ctrl._stop.set()
    assert bridge.weight_enabled is False
    assert [e["reason"] for e in events if e.get("type") == "safety_event"] == [
        "MOTOR_BOARD_WEIGHT_OFF"
    ]
    assert [what for _, what in log if what.endswith("resistance")] == [
        "enable_resistance",
        "disable_resistance",
    ]


async def test_dropped_latch_is_not_counted_from_a_sample_that_came_during_a_button_press():
    ctrl, bridge, events = await _latched_bridge()
    _button_press(bridge)
    _board_frame(ctrl, device_enabled=False)
    assert await bridge._check_dropped_latch() is False
    bridge._last_mcb_button_ts -= 10.0  # the press is long over, the telemetry stalled
    assert await bridge._check_dropped_latch() is False
    rx = _rx_record(ctrl)
    assert rx.latch_off_run(bridge._latch_off_after) == (0, 0.0)  # that old sample starts nothing
    _board_frame(ctrl, device_enabled=False)
    assert await bridge._check_dropped_latch() is False
    assert rx.latch_off_run(bridge._latch_off_after)[0] == 1
    assert bridge.weight_enabled is True and events == []
