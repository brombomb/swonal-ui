"""Rep-detection config (message 0x0014): encoder, swolectl gating, daemon opt-in.

Reference bytes below were computed outside this code: a small C program that repeats the stock
service's conversion (libmcb-service.so, arm64, msgtype 20 at 0x49d38: float32 value * 100.0f,
truncating float-to-int, low 16 bits stored at fixed offsets), and a C CRC-16/BUYPASS for the
frame. See docs/REP-DETECTION-CONFIG.md in the tonal project.
"""

from __future__ import annotations

import asyncio
import json
import threading
import time
import uuid
from pathlib import Path
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

import src.main as daemon_main
import src.motor_bridge as motor_bridge_mod
from src.motor_bridge import (
    MotorBridge,
    _clean_exercise_text,
    _rep_detection_config_enabled,
)
from src.rep_profiles import (
    PROFILE_NORMAL,
    PROFILE_SHORT,
    SHORT_RANGE_CATALOG_KEYS,
    SHORT_RANGE_EXERCISE_IDS,
    START_AT_MAX,
    START_AT_MIN,
    build_rep_detection_config,
    rep_start_for,
    resolve_rep_profile,
    resolve_rep_start,
)
from swolectl.controller import Controller, SafetyError, SafetyPolicy
from swolectl.crc import crc16_bypass
from swolectl.frame import Frame
from swolectl.messages import MessageType, RepDetectionConfig, ResistanceState, encode_resistance_toggle
from swolectl.transport import MemoryTransport

# Stock normal preset (b85.g + vq9's fixed values), start 0 (not known), single/dual 0.
NORMAL_S0_D0 = bytes.fromhex(
    "d0073200320084036affbc0200003c00410087000300102732005802d4fe9cff9cff9cff9cff02000000"
)
# Normal preset, rep starts at minimum (-1), arms together (2).
NORMAL_M1_D2 = bytes.fromhex(
    "d0073200320084036affbc02ffff3c00410087000300102732005802d4fe9cff9cff9cff9cff02000200"
)
NORMAL_S0_D1 = bytes.fromhex(
    "d0073200320084036affbc0200003c00410087000300102732005802d4fe9cff9cff9cff9cff02000100"
)
# The same normal preset with the start word +1 (cable maximum) or -1, and single/dual 0/1/2:
# only the words at 0x0C and 0x28 differ from NORMAL_S0_D0.
NORMAL_P1_D2 = bytes.fromhex(
    "d0073200320084036affbc0201003c00410087000300102732005802d4fe9cff9cff9cff9cff02000200"
)
NORMAL_M1_D0 = bytes.fromhex(
    "d0073200320084036affbc02ffff3c00410087000300102732005802d4fe9cff9cff9cff9cff02000000"
)
NORMAL_M1_D1 = bytes.fromhex(
    "d0073200320084036affbc02ffff3c00410087000300102732005802d4fe9cff9cff9cff9cff02000100"
)
# Stock short-range preset (b85.h) exactly as stock sends it for Resisted Calf Raise, Barbell Calf
# Raise and Shoulder Shrug (repStartsOnMin true -> -1, trainerArmsPulledAtSameTime true -> 2).
SHORT_M1_D2 = bytes.fromhex(
    "dc051e001e002c01ceff9600ffff3c00410087000300102732005802d4fe9cff9cff9cff9cff02000200"
)
# SHORT_M1_D2 framed: type 0x0014, length 42, sequence 5, source 7, destination 1, ts 0x1234.
SHORT_FRAME_SEQ5 = bytes.fromhex(
    "aa55a01a14002a000517006934120000"
    "dc051e001e002c01ceff9600ffff3c00410087000300102732005802d4fe9cff9cff9cff9cff02000200"
)

# (field, byte offset, kind) as read from the stock converter: sp+0x40 is offset 0.
LAYOUT = [
    ("ext_speed_smoothing_span_ips", 0x00, "x100"),
    ("ext_std_multiplier_top_ips", 0x02, "x100"),
    ("ext_std_multiplier_bottom_ips", 0x04, "x100"),
    ("ext_min_speed_for_top_ips", 0x06, "x100"),
    ("ext_max_speed_for_bottom_ips", 0x08, "x100"),
    ("ext_min_dist_bet_opposite_ext_in", 0x0A, "x100"),
    ("mov_start_at_min_or_max", 0x0C, "i16"),
    ("mov_concentric_min_rom_in", 0x0E, "x100"),
    ("mov_eccentric_min_rom_in", 0x10, "x100"),
    ("mov_eccentric_over_rom_in", 0x12, "x100"),
    ("mov_eccentric_over_rep", 0x14, "u16"),
    ("mov_max_time_bet_oppos_ext_ms", 0x16, "u16"),
    ("mov_max_rom_ratio_diff_in", 0x18, "x100"),
    ("mov_idle_max_speed_th_ips", 0x1A, "x100"),
    ("mov_idle_min_speed_th_ips", 0x1C, "x100"),
    ("mov_predicted_rom_low_in", 0x1E, "x100"),
    ("mov_predicted_rom_high_in", 0x20, "x100"),
    ("mov_predicted_pos_low_in", 0x22, "x100"),
    ("mov_predicted_pos_high_in", 0x24, "x100"),
    ("location", 0x26, "u16"),
    ("mov_is_single_or_dual", 0x28, "i16"),
]


# --- swolectl message ------------------------------------------------------------------------


def test_message_type_is_0x0014_and_not_hardware_set():
    assert MessageType.REP_DETECTION_CONFIG == 0x0014
    assert MessageType.REP_DETECTION_CONFIG != 0x0015  # stock HARDWARE_SET, never sent
    assert MessageType.REP_DETECTION_CONFIG != MessageType.RESISTANCE_PROFILE


def test_presets_match_stock_bytes():
    assert RepDetectionConfig().encode() == NORMAL_S0_D0
    assert RepDetectionConfig.normal().encode() == NORMAL_S0_D0
    assert RepDetectionConfig.normal(start_at=-1, single_or_dual=2).encode() == NORMAL_M1_D2
    assert RepDetectionConfig.normal(single_or_dual=1).encode() == NORMAL_S0_D1
    assert RepDetectionConfig.short_range().encode() == SHORT_M1_D2
    assert len(SHORT_M1_D2) == 42


def test_layout_offsets_match_stock_converter():
    assert [offset for _, offset, _ in LAYOUT] == list(range(0, 42, 2))
    base = RepDetectionConfig.normal()
    base_bytes = base.encode()
    for name, offset, kind in LAYOUT:
        value = {"x100": 1.23, "i16": 1, "u16": 0x1234}[kind]
        if name == "mov_start_at_min_or_max":
            value = -1
        expected = {"x100": 123, "i16": value, "u16": 0x1234}[kind]
        changed = RepDetectionConfig(**dict(vars(base), **{name: value})).encode()
        diff = [i for i in range(42) if changed[i] != base_bytes[i]]
        assert set(diff) <= {offset, offset + 1}, name
        assert int.from_bytes(changed[offset:offset + 2], "little", signed=True) == expected, name


@pytest.mark.parametrize(
    "value, word",
    [
        (0.65, 65),
        (0.29, 29),
        (1.35, 135),
        (0.6, 60),
        (0.3, 30),
        (20.47, 2046),  # float32 product truncates below the decimal value, as stock does
        (-20.47, -2046),
        (-0.019, -1),  # truncation toward zero
        (0.007, 0),
        (327.67, 32767),
        (-327.68, -32768),
    ],
)
def test_float_fields_follow_stock_float32_truncation(value, word):
    payload = RepDetectionConfig(ext_min_dist_bet_opposite_ext_in=value).encode()
    assert int.from_bytes(payload[0x0A:0x0C], "little", signed=True) == word


@pytest.mark.parametrize(
    "changes",
    [
        {"ext_min_dist_bet_opposite_ext_in": 400.0},  # 40000 does not fit int16
        {"ext_min_speed_for_top_ips": float("nan")},
        {"ext_min_speed_for_top_ips": float("inf")},
        {"mov_start_at_min_or_max": 2},
        {"mov_is_single_or_dual": 3},
        {"location": 70000},
        {"mov_max_time_bet_oppos_ext_ms": -1},
        {"mov_eccentric_over_rep": 1.5},
    ],
)
def test_out_of_range_values_are_refused(changes):
    with pytest.raises(ValueError):
        RepDetectionConfig(**changes).encode()


def test_decode_round_trips_presets_and_checks_length():
    for payload in (NORMAL_S0_D0, NORMAL_M1_D2, SHORT_M1_D2):
        assert RepDetectionConfig.decode(payload).encode() == payload
    short = RepDetectionConfig.decode(SHORT_M1_D2)
    assert short.ext_min_dist_bet_opposite_ext_in == 1.5
    assert short.ext_min_speed_for_top_ips == 3.0
    assert short.mov_start_at_min_or_max == -1
    assert short.mov_max_time_bet_oppos_ext_ms == 10000
    with pytest.raises(ValueError):
        RepDetectionConfig.decode(SHORT_M1_D2[:-2])


def test_frame_bytes_match_reference():
    assert crc16_bypass(b"123456789") == 0xFEE8  # CRC-16/BUYPASS check value
    frame = Frame(
        message_type=MessageType.REP_DETECTION_CONFIG,
        payload=SHORT_M1_D2,
        sequence=5,
        source=7,
        destination=1,
        timestamp_ms=0x1234,
    )
    assert frame.encode() == SHORT_FRAME_SEQ5
    assert Frame.decode(SHORT_FRAME_SEQ5).payload == SHORT_M1_D2


# --- swolectl controller gating ----------------------------------------------------------------


class _QuietTransport(MemoryTransport):
    def read(self, size: int = 512) -> bytes:
        time.sleep(0.01)
        return super().read(size)


def _open_controller(allow: bool = True, latch_on=False) -> tuple:
    transport = _QuietTransport()
    ctrl = Controller(
        safety=SafetyPolicy(allow_motor_commands=allow, allow_unverified_firmware=True),
        transport_factory=lambda _port: transport,
    )
    ctrl.open()
    ctrl._timestamp = lambda: 0x1234  # type: ignore[method-assign]
    ctrl._sequence = 5
    if latch_on is not None:
        ctrl.telemetry = SimpleNamespace(device_enabled=latch_on)
    return ctrl, transport


def test_controller_sends_config_frame_with_resistance_off():
    ctrl, transport = _open_controller()
    try:
        ctrl.configure_rep_detection(RepDetectionConfig.short_range())
        assert transport.writes == [SHORT_FRAME_SEQ5]
        # It touches no resistance state.
        assert ctrl.configured_profile is None
        assert ctrl.resistance_state == ResistanceState.DISABLED
    finally:
        ctrl.close()


@pytest.mark.parametrize("raw", [False, True])
def test_controller_needs_an_off_sample_from_after_the_last_toggle(raw):
    ctrl, transport = _open_controller()
    try:
        if raw:
            ctrl.send_raw(MessageType.RESISTANCE_TOGGLE, encode_resistance_toggle(ResistanceState.DISABLED, 2))
        else:
            ctrl.disable_resistance()
        transport.writes.clear()
        with pytest.raises(SafetyError, match="since the last toggle"):
            ctrl.configure_rep_detection(RepDetectionConfig.short_range())
        assert transport.writes == []
        ctrl.telemetry = SimpleNamespace(device_enabled=True)
        with pytest.raises(SafetyError, match="resistance on"):
            ctrl.configure_rep_detection(RepDetectionConfig.short_range())
        ctrl.telemetry = SimpleNamespace(device_enabled=False)
        ctrl.configure_rep_detection(RepDetectionConfig.short_range())
        assert len(transport.writes) == 1
    finally:
        ctrl.close()


@pytest.mark.parametrize("case", ["read_only", "toggle_enabled", "latch_on", "no_telemetry"])
def test_controller_refuses_config_unless_resistance_is_off(case):
    ctrl, transport = _open_controller(
        allow=case != "read_only",
        latch_on={"latch_on": True, "no_telemetry": None}.get(case, False),
    )
    try:
        if case == "toggle_enabled":
            ctrl.resistance_state = ResistanceState.ENABLED
        with pytest.raises(SafetyError):
            ctrl.configure_rep_detection(RepDetectionConfig.short_range())
        with pytest.raises(SafetyError):
            ctrl.send_raw(MessageType.REP_DETECTION_CONFIG, SHORT_M1_D2)
        assert transport.writes == []
    finally:
        ctrl.resistance_state = ResistanceState.DISABLED
        ctrl.close()


def test_controller_raw_config_needs_42_bytes():
    ctrl, transport = _open_controller()
    try:
        with pytest.raises(SafetyError, match="malformed"):
            ctrl.send_raw(MessageType.REP_DETECTION_CONFIG, SHORT_M1_D2 + b"\0\0")
        assert transport.writes == []
        ctrl.send_raw(MessageType.REP_DETECTION_CONFIG, SHORT_M1_D2)
        assert transport.writes == [SHORT_FRAME_SEQ5]
    finally:
        ctrl.close()


# --- which preset ------------------------------------------------------------------------------


def test_short_range_list_matches_the_catalog():
    namespace = uuid.UUID("c0a421c4-d8b1-4b97-865f-0030209e4b18")
    catalog_path = Path(__file__).resolve().parents[2] / "catalog" / "exercises.json"
    catalog = {e["key"]: e for e in json.loads(catalog_path.read_text())["exercises"]}
    for key in SHORT_RANGE_CATALOG_KEYS:
        assert key in catalog, key
        assert str(uuid.uuid5(namespace, key)) == catalog[key]["id"]
        assert catalog[key]["id"] in SHORT_RANGE_EXERCISE_IDS
        assert catalog[key]["sides"] == "together"
    assert {catalog[k]["name"] for k in SHORT_RANGE_CATALOG_KEYS} == {
        "Resisted Calf Raise",
        "Standing Calf Raise",
        "Cable Shrug",
    }


def test_resolve_rep_profile():
    assert resolve_rep_profile("f69bdb16-e82d-5020-876e-c4421e5d8f20") == PROFILE_SHORT
    # Without a catalog key, the whole name decides; with one, the key does.
    assert resolve_rep_profile("own-1", None, name="Resisted Calf Raise") == PROFILE_SHORT
    assert resolve_rep_profile("own-2", None, name=" Shoulder  shrug ") == PROFILE_SHORT
    assert resolve_rep_profile("own-3", None, name="Squat to Calf Raise") == PROFILE_NORMAL
    assert resolve_rep_profile("own-4", "bench-press", name="Cable Shrug") == PROFILE_NORMAL
    assert resolve_rep_profile(None, "cable-shrug") == PROFILE_SHORT
    assert resolve_rep_profile("not-a-move", "bench-press") == PROFILE_NORMAL
    assert resolve_rep_profile() == PROFILE_NORMAL
    assert resolve_rep_profile("f69bdb16-e82d-5020-876e-c4421e5d8f20", rep_profile="normal") == PROFILE_NORMAL
    assert resolve_rep_profile(None, None, " Short ") == PROFILE_SHORT
    with pytest.raises(ValueError):
        resolve_rep_profile(rep_profile="sensitive")


def test_build_config_only_builds_the_two_presets():
    assert build_rep_detection_config(PROFILE_SHORT).encode() == SHORT_M1_D2
    assert build_rep_detection_config(PROFILE_SHORT, "alternating").encode() == SHORT_M1_D2
    assert build_rep_detection_config(PROFILE_SHORT, "one-side", START_AT_MAX).encode() == SHORT_M1_D2
    assert build_rep_detection_config(PROFILE_NORMAL).encode() == NORMAL_M1_D0
    assert build_rep_detection_config(PROFILE_NORMAL, "together", START_AT_MAX).encode() == NORMAL_P1_D2
    assert build_rep_detection_config(PROFILE_NORMAL, "one-side").encode() == NORMAL_M1_D1
    assert build_rep_detection_config(PROFILE_NORMAL, "alternating").encode()[0x28] == 1
    assert build_rep_detection_config(PROFILE_NORMAL, "weird").encode() == NORMAL_M1_D0
    with pytest.raises(ValueError):
        build_rep_detection_config("loose")
    # The daemon never sends "start not known" (0): stock treats it as degraded detection.
    with pytest.raises(ValueError):
        build_rep_detection_config(PROFILE_NORMAL, "together", 0)
    # Normal and short differ only in the six turning-point words (and the start word for +1).
    normal, short = NORMAL_M1_D0, SHORT_M1_D2
    assert [i // 2 for i in range(0, 42, 2) if normal[i:i + 2] != short[i:i + 2]] == [0, 1, 2, 3, 4, 5, 20]


@pytest.mark.parametrize(
    "text, start",
    [
        # Default: the cable's minimum (the first motion pulls it out).
        ("lat-pulldown", START_AT_MIN),
        ("seated-cable-row", START_AT_MIN),
        ("bicep-curl", START_AT_MIN),
        ("standing-overhead-press", START_AT_MIN),
        ("lateral-raise", START_AT_MIN),
        ("barbell-deadlift", START_AT_MIN),  # from the floor
        ("barbell-hip-thrust", START_AT_MIN),
        ("resisted-step-up", START_AT_MIN),
        ("resisted-calf-raise", START_AT_MIN),
        ("standing-reverse-fly", START_AT_MIN),  # not a chest fly
        ("pullover-crunch", START_AT_MIN),  # combined: the crunch starts from the bottom
        ("single-arm-pullover-with-single-leg-hip-thrust", START_AT_MIN),
        ("isometric-split-squat-single-arm-chest-press", START_AT_MIN),  # hold, then the press
        ("Iso Split Squat Lift", START_AT_MIN),
        ("", START_AT_MIN),
        (None, START_AT_MIN),
        ("squatter-machine", START_AT_MIN),  # whole words only
        # The cable's maximum (set up at full extension, the first motion lowers).
        ("bench-press", START_AT_MAX),
        ("close-grip-bench-press", START_AT_MAX),
        ("standing-chest-press", START_AT_MAX),
        ("bench-chest-fly", START_AT_MAX),
        ("cable-fly", START_AT_MAX),
        ("goblet-squat", START_AT_MAX),
        ("bulgarian-split-squat", START_AT_MAX),
        ("alternating-reverse-lunge", START_AT_MAX),
        ("romanian-deadlift", START_AT_MAX),
        ("single-leg-rdl", START_AT_MAX),
        ("skull-crusher", START_AT_MAX),
        ("barbell-pullover", START_AT_MAX),
        ("My Goblet Squat (heavy)", START_AT_MAX),  # a user-made exercise, by name
    ],
)
def test_rep_start_rule(text, start):
    assert rep_start_for(text) == start


def test_rep_start_hint_key_then_name():
    assert resolve_rep_start("goblet-squat", "anything", None) == START_AT_MAX
    assert resolve_rep_start(None, "Goblet Squat", None) == START_AT_MAX
    assert resolve_rep_start("goblet-squat", None, "min") == START_AT_MIN  # the hint wins
    assert resolve_rep_start("lat-pulldown", None, " MAX ") == START_AT_MAX
    with pytest.raises(ValueError):
        resolve_rep_start("lat-pulldown", None, "middle")


def test_every_catalog_move_gets_a_defined_start():
    catalog = json.loads(
        (Path(__file__).resolve().parents[2] / "catalog" / "exercises.json").read_text()
    )["exercises"]
    starts = {entry["key"]: rep_start_for(entry["key"]) for entry in catalog}
    assert set(starts.values()) == {START_AT_MIN, START_AT_MAX}
    for key in SHORT_RANGE_CATALOG_KEYS:  # the short preset always starts at the minimum
        assert starts[key] == START_AT_MIN


# --- daemon opt-in ------------------------------------------------------------------------------


def _config(enabled=None, allow=True, mock=False) -> dict:
    daemon = {"host": "127.0.0.1", "mock_mode": mock, "watchdog_timeout_sec": 5.0}
    if enabled is not None:
        daemon["rep_detection_config"] = enabled
    return {
        "daemon": daemon,
        "serial": {"port": "/dev/null"},
        "safety": {
            "allow_motor_commands": allow,
            "minimum_resistance_lb": 5.0,
            "maximum_resistance_lb": 30.0,
        },
    }


class RepFake:
    """Records rep-config sends, with the board latch it saw at that moment."""

    def __init__(self, latch_on=False, fail=False):
        self.telemetry = None if latch_on is None else SimpleNamespace(device_enabled=latch_on)
        self.fail = fail
        self.sent: list = []
        self.disables = 0

    def disable_resistance(self):
        self.disables += 1

    def close(self):
        pass

    def configure_rep_detection(self, config):
        latch = getattr(self.telemetry, "device_enabled", None)
        self.sent.append((config.encode(), latch))
        if self.fail:
            raise OSError(5, "write failed")


def _bridge(fake=None, **cfg) -> MotorBridge:
    bridge = MotorBridge(_config(**cfg), controller=fake if fake is not None else RepFake())
    bridge.state = "IDLE_WEIGHT_OFF"
    return bridge


async def test_off_by_default_sends_nothing(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake)
    assert bridge.rep_detection_config_enabled is False
    result = await bridge.set_exercise(catalog_key="resisted-calf-raise", name="Resisted Calf Raise")
    assert result["sent"] is False and result["reason"] == "DISABLED"
    assert result["rep_profile"] == PROFILE_SHORT
    assert fake.sent == []
    # A non-boolean config value doesn't turn it on.
    assert _bridge(RepFake(), enabled="true").rep_detection_config_enabled is False


async def test_env_turns_it_on(monkeypatch):
    monkeypatch.setenv("REP_DETECTION_CONFIG", "1")
    assert _bridge(RepFake()).rep_detection_config_enabled is True


async def test_sends_preset_once_per_change_with_weight_off(monkeypatch, caplog):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    caplog.set_level("INFO", logger="tonal-daemon.motor")

    r1 = await bridge.set_exercise(exercise_id="f69bdb16-e82d-5020-876e-c4421e5d8f20", name="Resisted Calf Raise")
    assert r1["sent"] is True and r1["rep_profile"] == PROFILE_SHORT
    assert fake.sent == [(SHORT_M1_D2, False)]
    assert "Rep detection config sent (0x0014): short for Resisted Calf Raise" in caplog.text
    assert SHORT_M1_D2.hex() in caplog.text

    # Same preset again (same or another short move): nothing is resent.
    r2 = await bridge.set_exercise(catalog_key="cable-shrug")
    assert r2["sent"] is False and r2["reason"] == "UNCHANGED"
    assert len(fake.sent) == 1

    r3 = await bridge.set_exercise(catalog_key="bench-press", sides="together")
    assert r3["sent"] is True and r3["rep_profile"] == PROFILE_NORMAL
    assert r3["rep_start"] == "max"
    assert fake.sent[-1] == (NORMAL_P1_D2, False)

    r4 = await bridge.set_exercise(catalog_key="standing-calf-raise")
    assert r4["sent"] is True
    assert fake.sent[-1][0] == SHORT_M1_D2
    assert len(fake.sent) == 3
    assert bridge.rep_detection_state() == {
        "enabled": True,
        "exercise": "standing-calf-raise",
        "rep_profile": PROFILE_SHORT,
        "rep_start": "min",
        "sent_profile": PROFILE_SHORT,
    }
    # Nothing else about the motor changed.
    assert bridge.weight_enabled is False
    assert bridge.state == "IDLE_WEIGHT_OFF"


@pytest.mark.parametrize(
    "setup, reason",
    [
        (lambda b: setattr(b, "weight_enabled", True), "ENGAGED"),
        (lambda b: setattr(b._controller, "telemetry", SimpleNamespace(device_enabled=True)), "ENGAGED"),
        (lambda b: setattr(b._controller, "telemetry", None), "LATCH_UNKNOWN"),
        (lambda b: setattr(b, "_link_lost", True), "LINK_LOST"),
        (lambda b: setattr(b, "state", "FAULT"), "STATE_FAULT"),
        (lambda b: setattr(b, "state", "STOCK_MODE"), "STATE_STOCK_MODE"),
        (lambda b: setattr(b, "state", "DISCONNECTED"), "STATE_DISCONNECTED"),
        (lambda b: setattr(b, "state", "ACTIVE_WEIGHT_ON"), "STATE_ACTIVE_WEIGHT_ON"),
        (lambda b: setattr(b, "maintenance_locked", True), "MAINTENANCE"),
        (lambda b: setattr(b, "_controller", None), "NO_LINK"),
    ],
)
async def test_never_sent_unless_weight_is_known_off(monkeypatch, setup, reason):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    setup(bridge)
    result = await bridge.set_exercise(catalog_key="resisted-calf-raise")
    assert result["sent"] is False and result["reason"] == reason
    assert fake.sent == []


async def test_waits_for_an_off_sample_sent_after_the_last_weight_off(monkeypatch):
    """The sample from before a WEIGHT OFF reads off too, but says nothing about it."""
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    monkeypatch.setattr(motor_bridge_mod, "_REP_CFG_RETRY_SEC", 0.02)
    fake = RepFake()
    rx = fake.swonal_rx_order = motor_bridge_mod._RxOrder()
    rx.controller = fake
    bridge = _bridge(fake, enabled=True)
    await bridge.disable_resistance()
    result = await bridge.set_exercise(catalog_key="resisted-calf-raise")
    assert result["sent"] is False and result["reason"] == "OFF_UNCONFIRMED"
    await asyncio.sleep(0.1)
    assert fake.sent == []
    monkeypatch.setattr(bridge, "_latest_disengage_write_confirmed", lambda: True)  # the next sample
    for _ in range(100):
        if fake.sent:
            break
        await asyncio.sleep(0.02)
    assert len(fake.sent) == 1, "tried again by itself"


async def test_read_only_and_mock_never_send(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    result = await _bridge(fake, enabled=True, allow=False).set_exercise(catalog_key="cable-shrug")
    assert result["reason"] == "READ_ONLY"
    mock = MotorBridge(_config(enabled=True, mock=True))
    assert (await mock.set_exercise(catalog_key="cable-shrug"))["reason"] == "MOCK"
    assert fake.sent == []


async def test_busy_command_lock_skips_never_queues(monkeypatch):
    """Anything holding the command lock (bring-up, reconnect, enable, weight change): the
    declaration returns BUSY at once, sends nothing and doesn't wait for the lock."""
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    await bridge._cmd_lock.acquire()
    try:
        result = await asyncio.wait_for(bridge.set_exercise(catalog_key="resisted-calf-raise"), 0.2)
    finally:
        bridge._cmd_lock.release()
    assert result["sent"] is False and result["reason"] == "BUSY"
    assert fake.sent == []
    # Not queued: nothing goes out as the lock comes free (a later retry does); a declaration sends.
    await asyncio.sleep(0.05)
    assert fake.sent == []
    assert (await bridge.set_exercise(catalog_key="resisted-calf-raise"))["sent"] is True


async def test_released_lock_with_a_queued_waiter_is_busy(monkeypatch):
    """A lock just released to a queued waiter (e.g. an enable) that hasn't run yet: still BUSY."""
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    lock = bridge._cmd_lock
    assert not lock.locked()
    await lock.acquire()
    waiter = asyncio.ensure_future(lock.acquire())
    await asyncio.sleep(0)  # the waiter queues
    lock.release()  # handed to the waiter, which hasn't run yet
    assert lock.locked()
    result = await bridge.set_exercise(catalog_key="resisted-calf-raise")
    assert result["reason"] == "BUSY"
    await waiter
    lock.release()
    assert fake.sent == []


async def test_block_reasons_are_checked_again_under_the_lock(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    answers = iter([None, "ENGAGED"])
    monkeypatch.setattr(bridge, "_rep_detection_block_reason", lambda: next(answers))
    result = await bridge.set_exercise(catalog_key="resisted-calf-raise")
    assert result["reason"] == "ENGAGED"
    assert fake.sent == []


async def test_weight_off_during_bring_up_is_not_held_up_by_set_exercise(monkeypatch):
    """During a bring-up (which holds the command lock) a declaration is skipped at once, and
    a WEIGHT OFF right after it still goes past the lock and reaches the board promptly."""
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    await bridge._cmd_lock.acquire()  # the bring-up's
    bridge._bring_up_active = True
    try:
        result = await asyncio.wait_for(bridge.set_exercise(catalog_key="cable-shrug"), 0.2)
        assert result["reason"] == "BUSY"
        await asyncio.wait_for(bridge.disable_resistance(), 0.5)
        assert fake.disables == 1
    finally:
        await bridge._end_bring_up_offs()
        bridge._cmd_lock.release()
    assert fake.sent == []


async def test_failed_send_is_logged_not_retried(monkeypatch, caplog):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake(fail=True)
    bridge = _bridge(fake, enabled=True)
    caplog.set_level("WARNING", logger="tonal-daemon.motor")
    result = await bridge.set_exercise(catalog_key="resisted-calf-raise")
    assert result["sent"] is False and result["reason"] == "SEND_FAILED"
    assert len(fake.sent) == 1  # one attempt, no retry loop
    assert "failed to send" in caplog.text
    assert bridge.weight_enabled is False and bridge.state == "IDLE_WEIGHT_OFF"
    # The next declaration tries once more (the board may not have it).
    fake.fail = False
    assert (await bridge.set_exercise(catalog_key="resisted-calf-raise"))["sent"] is True
    assert len(fake.sent) == 2


async def test_new_link_gets_the_preset_again(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    first, second = RepFake(), RepFake()
    bridge = _bridge(first, enabled=True)
    assert (await bridge.set_exercise(catalog_key="cable-shrug"))["sent"] is True
    bridge._controller = second  # a reconnect makes a new controller; the board may have reset
    assert bridge.rep_detection_state()["sent_profile"] is None
    assert (await bridge.set_exercise(catalog_key="cable-shrug"))["sent"] is True
    assert len(first.sent) == 1 and len(second.sent) == 1


async def test_bad_rep_profile_is_an_error_and_sends_nothing(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    with pytest.raises(ValueError):
        await bridge.set_exercise(catalog_key="cable-shrug", rep_profile="max")
    assert fake.sent == []


async def test_real_controller_end_to_end_bytes(monkeypatch):
    """The bridge with a real swolectl Controller writes exactly the reference frame."""
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    ctrl, transport = _open_controller()
    try:
        bridge = _bridge(ctrl, enabled=True)
        result = await bridge.set_exercise(catalog_key="resisted-calf-raise")
        assert result["sent"] is True
        assert transport.writes == [SHORT_FRAME_SEQ5]
    finally:
        ctrl.close()


def test_websocket_set_exercise_reply_error_and_health(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    def next_of(ws, msg_type: str) -> dict:
        for _ in range(30):
            msg = ws.receive_json()
            if msg.get("type") == msg_type:
                return msg
        raise AssertionError(f"no {msg_type} message")

    with TestClient(daemon_main.app) as client:
        with client.websocket_connect("/ws") as ws:
            ws.send_json(
                {"type": "set_exercise", "exercise_id": "f69bdb16-e82d-5020-876e-c4421e5d8f20",
                 "catalog_key": "resisted-calf-raise", "name": "Resisted Calf Raise", "sides": "together"}
            )
            state = next_of(ws, "exercise_state")
            assert state["rep_profile"] == "short"
            assert state["sent"] is False and state["reason"] == "DISABLED"
            assert state["rep_detection_config"] is False

            ws.send_json({"type": "set_exercise", "rep_profile": "max"})
            err = next_of(ws, "error")
            assert err["command"] == "set_exercise"
            assert "Unsupported rep_profile" in err["message"]

            ws.send_json({"type": "set_exercise", "catalog_key": "goblet-squat", "rep_start": "sideways"})
            err = next_of(ws, "error")
            assert "Unsupported rep_start" in err["message"]

        health = client.get("/health").json()
        assert health["rep_detection"] == {
            "enabled": False,
            "exercise": "Resisted Calf Raise",
            "rep_profile": "short",
            "rep_start": "min",
            "sent_profile": None,
        }


def test_example_config_keeps_it_off(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    assert _rep_detection_config_enabled(daemon_main.load_config()) is False


# --- review fixes: precedence, text, raw structure, reconnect resend, WebSocket promptness --------


@pytest.mark.parametrize(
    "config_value, env, enabled",
    [
        (None, None, False),
        (True, None, True),
        (False, None, False),
        (None, "1", True),
        (None, "on", True),
        (None, "TRUE", True),
        (False, "1", False),  # off wins: the file says off
        (True, "0", False),  # off wins: the environment says off
        (True, "off", False),
        (True, "maybe", True),  # unrecognised env value: ignored, the file decides
        (None, "maybe", False),
        ("true", None, False),  # a quoted string in YAML is not a boolean
        (1, None, False),
    ],
)
def test_enable_precedence_off_wins(monkeypatch, config_value, env, enabled):
    if env is None:
        monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    else:
        monkeypatch.setenv("REP_DETECTION_CONFIG", env)
    cfg = {"daemon": {} if config_value is None else {"rep_detection_config": config_value}}
    assert _rep_detection_config_enabled(cfg) is enabled


def test_yaml_booleans_as_pyyaml_reads_them(monkeypatch):
    yaml = pytest.importorskip("yaml")
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    for text, enabled in [("yes", True), ("On", True), ("TRUE", True), ("no", False), ('"true"', False), ("1", False)]:
        cfg = yaml.safe_load(f"daemon:\n  rep_detection_config: {text}\n")
        assert _rep_detection_config_enabled(cfg) is enabled, text
    assert _rep_detection_config_enabled(yaml.safe_load("daemon:\n")) is False  # empty section


def test_exercise_text_is_one_short_line():
    assert _clean_exercise_text(None) is None
    assert _clean_exercise_text("  ") is None
    assert _clean_exercise_text("Calf\nRaise\r\n\x1b[31m!\t") == "Calf Raise [31m!"
    long = _clean_exercise_text("x" * 500)
    assert len(long) == 80 and long.endswith("…")


async def test_app_text_is_cleaned_before_logs_and_health(monkeypatch, caplog):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    caplog.set_level("INFO", logger="tonal-daemon.motor")
    name = "Fake\nINFO Rep detection config sent " + "y" * 300
    result = await bridge.set_exercise(catalog_key="cable-shrug", name=name, exercise_id="id\n2")
    assert result["sent"] is True and result["exercise_id"] == "id 2"
    assert all("\n" not in r.getMessage() for r in caplog.records)
    shown = bridge.rep_detection_state()["exercise"]
    assert "\n" not in shown and len(shown) == 80


def test_decode_encode_round_trips_every_word():
    from swolectl.messages import _from_hundredths, _hundredths

    assert all(_hundredths(_from_hundredths(w), "w") == w for w in range(-0x8000, 0x8000))
    assert _from_hundredths(150) == 1.5 and _from_hundredths(-100) == -1.0


def _with_word(payload: bytes, offset: int, value: int, signed: bool = True) -> bytes:
    return payload[:offset] + value.to_bytes(2, "little", signed=signed) + payload[offset + 2:]


@pytest.mark.parametrize(
    "payload",
    [
        _with_word(SHORT_M1_D2, 0x0C, 2),  # start word not -1/0/1
        _with_word(SHORT_M1_D2, 0x28, 3),  # single/dual not 0/1/2
        _with_word(SHORT_M1_D2, 0x26, 1),  # location other than 2
        _with_word(SHORT_M1_D2, 0x0A, -150),  # distance sign flipped
        _with_word(SHORT_M1_D2, 0x06, 0x7FFF),  # 327 in/s top speed
        _with_word(SHORT_M1_D2, 0x16, 100, signed=False),  # 0.1 s between turning points
        _with_word(SHORT_M1_D2, 0x1E, -50),  # predicted field neither -1 nor >= 0
        SHORT_M1_D2[2:] + SHORT_M1_D2[:2],  # every field shifted by one word
        bytes(42),  # all zero
    ],
)
def test_controller_raw_config_is_checked_structurally(payload):
    ctrl, transport = _open_controller()
    try:
        with pytest.raises(SafetyError, match="malformed"):
            ctrl.send_raw(MessageType.REP_DETECTION_CONFIG, payload)
        assert transport.writes == []
    finally:
        ctrl.close()


@pytest.mark.parametrize(
    "field, value",
    [
        ("ext_min_speed_for_top_ips", 1e37),
        ("ext_min_speed_for_top_ips", float("nan")),
        ("mov_start_at_min_or_max", 1.0),
        ("mov_is_single_or_dual", True),
    ],
)
def test_encoder_refuses_odd_values_with_a_value_error(field, value):
    with pytest.raises(ValueError):
        RepDetectionConfig(**{field: value}).encode()


def test_controller_typed_config_is_range_checked():
    ctrl, transport = _open_controller()
    try:
        with pytest.raises(SafetyError, match="out of range"):
            ctrl.configure_rep_detection(RepDetectionConfig(ext_min_dist_bet_opposite_ext_in=-7.0))
        assert transport.writes == []
        for payload in (NORMAL_M1_D0, NORMAL_P1_D2, NORMAL_S0_D1, SHORT_M1_D2):
            ctrl.send_raw(MessageType.REP_DETECTION_CONFIG, payload)
        assert len(transport.writes) == 4
    finally:
        ctrl.close()


async def test_resend_after_reconnect_is_one_attempt_with_the_checks(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    first, second = RepFake(), RepFake()
    bridge = _bridge(first, enabled=True)
    assert (await bridge.set_exercise(catalog_key="goblet-squat", sides="together"))["sent"] is True
    # Same link: a re-init resends nothing (the board has these bytes).
    bridge._schedule_rep_detection_resend("after bring-up")
    await bridge._rep_resend_task
    assert len(first.sent) == 1
    # New link, weight confirmed off: once, the same bytes.
    bridge._controller = second
    bridge._schedule_rep_detection_resend("after reconnect")
    bridge._schedule_rep_detection_resend("after reconnect")  # no pile-up while one is pending
    await bridge._rep_resend_task
    assert second.sent == [(first.sent[0][0], False)]
    # Latch on: nothing goes out until it reads off, then once.
    monkeypatch.setattr(motor_bridge_mod, "_REP_CFG_RETRY_SEC", 0.01)
    third = RepFake(latch_on=True)
    bridge._controller = third
    bridge._schedule_rep_detection_resend("after reconnect")
    await asyncio.sleep(0.05)
    assert third.sent == [] and not bridge._rep_resend_task.done()
    third.telemetry = SimpleNamespace(device_enabled=False)
    await asyncio.wait_for(bridge._rep_resend_task, 1.0)
    assert third.sent == [(first.sent[0][0], False)]


async def test_skipped_while_the_weight_is_on_goes_out_once_it_is_off(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    monkeypatch.setattr(motor_bridge_mod, "_REP_CFG_RETRY_SEC", 0.01)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    bridge.weight_enabled = True
    assert (await bridge.set_exercise(catalog_key="goblet-squat"))["reason"] == "ENGAGED"
    # Another exercise shown meanwhile: that one goes out, not the first.
    assert (await bridge.set_exercise(catalog_key="resisted-calf-raise"))["reason"] == "ENGAGED"
    await asyncio.sleep(0.05)
    assert fake.sent == []
    bridge.weight_enabled = False
    await asyncio.wait_for(bridge._rep_resend_task, 1.0)
    assert fake.sent == [(SHORT_M1_D2, False)]


async def test_retry_never_waits_for_the_command_lock(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    monkeypatch.setattr(motor_bridge_mod, "_REP_CFG_RETRY_SEC", 0.01)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    await bridge._cmd_lock.acquire()
    assert (await bridge.set_exercise(catalog_key="cable-shrug"))["reason"] == "BUSY"
    await asyncio.sleep(0.05)
    assert not bridge._cmd_lock._waiters  # retries came and went, none queued
    assert fake.sent == []
    bridge._cmd_lock.release()
    await asyncio.wait_for(bridge._rep_resend_task, 1.0)
    assert fake.sent == [(SHORT_M1_D2, False)]


@pytest.mark.parametrize("state", ["FAULT", "STOCK_MODE", "DISCONNECTED"])
async def test_declared_in_a_fault_or_stock_mode_goes_out_when_that_ends(monkeypatch, state):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    monkeypatch.setattr(motor_bridge_mod, "_REP_CFG_RETRY_SEC", 0.01)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    bridge.state = state
    await bridge.set_exercise(catalog_key="cable-shrug")
    await asyncio.sleep(0.05)
    assert fake.sent == []
    bridge.state = "IDLE_WEIGHT_OFF"
    await asyncio.wait_for(bridge._rep_resend_task, 1.0)
    assert fake.sent == [(SHORT_M1_D2, False)]


async def test_send_cancelled_mid_write_forgets_what_the_board_holds(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    assert (await bridge.set_exercise(catalog_key="bench-press", sides="together"))["sent"] is True
    writing, finish = threading.Event(), threading.Event()
    plain = fake.configure_rep_detection

    def slow(config):
        writing.set()
        finish.wait(2.0)
        plain(config)

    fake.configure_rep_detection = slow
    task = asyncio.ensure_future(bridge.set_exercise(catalog_key="cable-shrug"))
    while not writing.is_set():
        await asyncio.sleep(0.005)
    task.cancel()
    finish.set()
    with pytest.raises(asyncio.CancelledError):
        await task
    fake.configure_rep_detection = plain
    # The short one reached the board, so the bench press's own must go out again.
    assert (await bridge.set_exercise(catalog_key="bench-press", sides="together"))["sent"] is True
    assert [payload for payload, _ in fake.sent] == [NORMAL_P1_D2, SHORT_M1_D2, NORMAL_P1_D2]


async def test_cold_board_keeps_its_own_settings_until_a_short_move(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    bridge._firmware_verified_by = motor_bridge_mod.FIRMWARE_VERIFIED_BY_ANNOUNCEMENT
    for key in ("bench-press", "goblet-squat"):
        assert (await bridge.set_exercise(catalog_key=key))["reason"] == "NOT_NEEDED"
    assert fake.sent == []
    assert (await bridge.set_exercise(catalog_key="resisted-calf-raise"))["sent"] is True
    # From then on every exercise gets its own, so no big move is counted with the short range.
    assert (await bridge.set_exercise(catalog_key="bench-press", sides="together"))["sent"] is True
    assert [payload for payload, _ in fake.sent] == [SHORT_M1_D2, NORMAL_P1_D2]


async def test_failed_short_send_still_gets_the_normal_preset_after_it(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake(fail=True)
    bridge = _bridge(fake, enabled=True)
    bridge._firmware_verified_by = motor_bridge_mod.FIRMWARE_VERIFIED_BY_ANNOUNCEMENT
    assert (await bridge.set_exercise(catalog_key="cable-shrug"))["reason"] == "SEND_FAILED"
    fake.fail = False  # the board may have got it all the same
    assert (await bridge.set_exercise(catalog_key="bench-press"))["sent"] is True


async def test_board_already_running_gets_the_normal_preset(monkeypatch):
    """A warm link: an earlier daemon or the Stock app may have left the short range on it."""
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    fake = RepFake()
    bridge = _bridge(fake, enabled=True)
    bridge._firmware_verified_by = motor_bridge_mod.FIRMWARE_VERIFIED_BY_LAST_COLD_START
    assert (await bridge.set_exercise(catalog_key="bench-press", sides="together"))["sent"] is True
    assert fake.sent == [(NORMAL_P1_D2, False)]


@pytest.mark.parametrize("profile", sorted(motor_bridge_mod.VALID_PROFILES - {"standard"}))
async def test_other_modes_are_refused_while_it_is_on(monkeypatch, profile):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    bridge = MotorBridge(_config(enabled=True, mock=True))
    bridge.experimental_modes_enabled = True
    before = (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct)
    with pytest.raises(ValueError, match="rep_detection_config"):
        await bridge.set_target_weight(10.0, profile, 10)
    assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == before
    await bridge.set_target_weight(12.0, "standard", 0)
    off = MotorBridge(_config(mock=True))
    off.experimental_modes_enabled = True
    await off.set_target_weight(10.0, profile, 10)
    assert off.profile_mode == profile


async def test_no_resend_when_off_or_nothing_declared(monkeypatch):
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    bridge = _bridge(RepFake(), enabled=True)
    bridge._schedule_rep_detection_resend("after reconnect")
    assert bridge._rep_resend_task is None  # no exercise declared yet
    off = _bridge(RepFake())
    await off.set_exercise(catalog_key="cable-shrug")
    off._schedule_rep_detection_resend("after reconnect")
    assert off._rep_resend_task is None


async def test_confirmed_off_reconnect_resends_the_current_preset(monkeypatch):
    """End to end through _try_reconnect(): the new link gets the disengage first, then the
    current exercise's preset once (in its own task), and nothing else."""
    from test_daemon import _LINK_FAKES, LinkFakeController, make_test_config

    class RepLinkFake(LinkFakeController):
        def configure_rep_detection(self, config):
            self.log.append((self.name, "rep_config:" + config.encode().hex()))

    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    log: list = []
    first, second = RepLinkFake("old", log), RepLinkFake("new", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["daemon"]["rep_detection_config"] = True
    bridge = MotorBridge(cfg, controller=first, controller_factory=lambda _port: second)
    try:
        await bridge.initialize()
        assert (await bridge.set_exercise(catalog_key="resisted-calf-raise"))["sent"] is True
        bridge._link_lost = True  # as the telemetry loop declares it
        assert await bridge._try_reconnect() is True
        await bridge._rep_resend_task
        new_calls = [what for name, what in log if name == "new"]
        assert new_calls[:2] == ["bring_up", "disable_resistance"]
        assert new_calls.count("rep_config:" + SHORT_M1_D2.hex()) == 1
        assert new_calls.index("rep_config:" + SHORT_M1_D2.hex()) > new_calls.index("disable_resistance")
        assert bridge.weight_enabled is False and bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        if bridge._loop_task is not None:
            bridge._loop_task.cancel()
            try:
                await bridge._loop_task
            except asyncio.CancelledError:
                pass
        for fake in (first, second):
            fake.close()
        while _LINK_FAKES:
            fake = _LINK_FAKES.pop()
            fake._stop.set()
            fake._thread.join(timeout=1.0)


def _next_of(ws, msg_type: str) -> dict:
    for _ in range(50):
        msg = ws.receive_json()
        if msg.get("type") == msg_type:
            return msg
    raise AssertionError(f"no {msg_type} message")


def test_websocket_weight_off_after_set_exercise_during_bring_up_is_prompt(monkeypatch):
    """A bring-up holds the command lock: set_exercise right before a WEIGHT OFF is skipped
    (BUSY), and the WEIGHT OFF still reaches the board past the lock."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)
    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        fake = RepFake()
        saved = (bridge._controller, bridge.mock_mode, bridge.rep_detection_config_enabled, bridge.state)
        bridge._controller, bridge.mock_mode = fake, False
        bridge.rep_detection_config_enabled, bridge.state = True, "IDLE_WEIGHT_OFF"
        client.portal.call(bridge._cmd_lock.acquire)  # the bring-up's lock
        bridge._bring_up_active = True
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "set_exercise", "catalog_key": "resisted-calf-raise"})
                ws.send_json({"type": "disable_weight"})
                ws.send_json({"type": "ping"})
                replies: dict = {}  # in either order: set_exercise answers from its own task
                for _ in range(50):
                    msg = ws.receive_json()
                    replies[msg.get("type")] = msg
                    if {"exercise_state", "pong"} <= set(replies):
                        break
                state = replies["exercise_state"]
                assert "pong" in replies
                assert state["sent"] is False and state["reason"] == "BUSY"
                deadline = time.monotonic() + 1.0
                while fake.disables == 0 and time.monotonic() < deadline:
                    time.sleep(0.01)
                assert fake.disables == 1
        finally:
            client.portal.call(bridge._end_bring_up_offs)
            client.portal.call(bridge._rep_resend_task.cancel)  # before the lock comes free
            client.portal.call(bridge._cmd_lock.release)
            bridge._controller, bridge.mock_mode, bridge.rep_detection_config_enabled, bridge.state = saved
            bridge.weight_enabled = False
        assert fake.sent == []


def test_websocket_loop_is_not_stalled_by_a_slow_set_exercise(monkeypatch):
    """Even if set_exercise took long (its one write runs in a worker thread), the loop reads
    and handles the next message (WEIGHT OFF) right away; the exercise reply comes later."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)
    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        gate = client.portal.call(lambda: _make_event())
        calls: list = []

        async def slow_set_exercise(**kwargs):
            await gate.wait()
            return {"sent": False, "reason": "DISABLED", "rep_profile": "short"}

        async def disable_resistance():
            calls.append("disable")

        monkeypatch.setattr(bridge, "set_exercise", slow_set_exercise)
        monkeypatch.setattr(bridge, "disable_resistance", disable_resistance)
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "set_exercise", "catalog_key": "resisted-calf-raise"})
            ws.send_json({"type": "disable_weight"})
            ws.send_json({"type": "ping"})
            _next_of(ws, "pong")
            assert calls == ["disable"]
            client.portal.call(_set_event, gate)
            assert _next_of(ws, "exercise_state")["reason"] == "DISABLED"


async def _make_event() -> asyncio.Event:
    return asyncio.Event()


async def _set_event(event: asyncio.Event) -> None:
    event.set()


async def test_releasing_the_port_ends_the_resend(monkeypatch):
    """Reviewed on #466: with no port there is nothing to try every half second. The next bring-up
    starts it again."""
    monkeypatch.delenv("REP_DETECTION_CONFIG", raising=False)
    bridge = _bridge(RepFake(), enabled=True)
    await bridge.set_exercise(catalog_key="cable-shrug")
    bridge.weight_enabled = True  # so the preset has to wait
    bridge._schedule_rep_detection_resend("retry")
    task = bridge._rep_resend_task
    await asyncio.sleep(0)
    assert not task.done()
    await bridge.release_port()
    await asyncio.sleep(0)
    assert bridge.state == "STOCK_MODE" and task.cancelled() and bridge._rep_resend_task is None


@pytest.mark.parametrize("field", ["mov_eccentric_over_rep", "mov_max_time_bet_oppos_ext_ms", "location"])
def test_a_bool_is_no_number_in_a_rep_config(field):
    with pytest.raises(ValueError, match=field):
        RepDetectionConfig(**{field: True}).encode()
