"""Each cable's `load_lb` in telemetry frames is the per-cable weight, not half of it.

The profile's base weight is per cable (both cables pull the full weight), and the board reports
one applied weight for its single motor, with no force per cable. So `load_lb` on both sides is
the frame's `applied_resistance_lb` while the weight is on, and 0 while it is off.
"""

from __future__ import annotations

import asyncio
import struct
from types import SimpleNamespace

from src.motor_bridge import MotorBridge


def _config(mock_mode: bool) -> dict:
    return {
        "daemon": {"mock_mode": mock_mode, "watchdog_timeout_sec": 5.0},
        "serial": {"port": "/dev/ttyACM0", "baudrate": 115200},
        "safety": {
            "allow_motor_commands": True,
            "minimum_resistance_lb": 5.0,
            "maximum_resistance_lb": 200.0,
        },
    }


def _loads(frame) -> tuple:
    return (frame.left_cable.load_lb, frame.right_cable.load_lb)


def test_a_hardware_frame_gives_each_cable_the_whole_applied_weight():
    telemetry = SimpleNamespace(device_enabled=True, total_weight_lb=15.0, rep_count=0)
    bridge = MotorBridge(_config(mock_mode=False), controller=SimpleNamespace(telemetry=telemetry))
    frame = bridge._build_frame_from_swolectl()
    assert frame.applied_resistance_lb == 15.0
    assert _loads(frame) == (15.0, 15.0)


def test_a_hardware_frame_rounds_the_cable_load_like_the_applied_weight():
    telemetry = SimpleNamespace(device_enabled=True, total_weight_lb=9.84, rep_count=0)
    bridge = MotorBridge(_config(mock_mode=False), controller=SimpleNamespace(telemetry=telemetry))
    frame = bridge._build_frame_from_swolectl()
    assert _loads(frame) == (9.8, 9.8) == (frame.applied_resistance_lb,) * 2


def test_a_hardware_frame_with_the_weight_off_has_no_cable_load():
    telemetry = SimpleNamespace(device_enabled=False, total_weight_lb=15.0, rep_count=0)
    bridge = MotorBridge(_config(mock_mode=False), controller=SimpleNamespace(telemetry=telemetry))
    frame = bridge._build_frame_from_swolectl()
    assert frame.applied_resistance_lb == 0.0
    assert _loads(frame) == (0.0, 0.0)


def test_a_packed_hardware_frame_gives_each_cable_the_whole_applied_weight():
    bridge = MotorBridge(_config(mock_mode=False), controller=SimpleNamespace(telemetry=None))
    raw = struct.pack("<fffffI", 50.0, 52.0, 3.0, 3.0, 20.0, 1)
    frame = bridge._parse_hardware_frame(raw)
    assert frame.applied_resistance_lb == 20.0
    assert _loads(frame) == (20.0, 20.0)


async def _first_mock_frame(bridge: MotorBridge) -> dict:
    frames: list[dict] = []
    got_frame = asyncio.Event()

    def emit(payload: dict) -> None:
        if payload.get("type") == "telemetry":
            frames.append(payload)
            got_frame.set()

    bridge._emit_event = emit  # type: ignore[method-assign]
    task = asyncio.create_task(bridge._mock_telemetry_loop())
    try:
        await asyncio.wait_for(got_frame.wait(), 2.0)  # the loop emits about 30 frames a second
        return frames[0]
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)


async def test_a_mock_frame_gives_each_cable_the_whole_applied_weight():
    bridge = MotorBridge(_config(mock_mode=True))
    await bridge.set_target_weight(15.0, "standard", 0)
    await bridge.enable_resistance()
    frame = await _first_mock_frame(bridge)
    assert frame["applied_resistance_lb"] > 0.0
    assert frame["left_cable"]["load_lb"] == frame["applied_resistance_lb"]
    assert frame["right_cable"]["load_lb"] == frame["applied_resistance_lb"]


async def test_a_mock_frame_with_the_weight_off_has_no_cable_load():
    bridge = MotorBridge(_config(mock_mode=True))
    await bridge.set_target_weight(15.0, "standard", 0)
    frame = await _first_mock_frame(bridge)
    assert (frame["left_cable"]["load_lb"], frame["right_cable"]["load_lb"]) == (0.0, 0.0)
