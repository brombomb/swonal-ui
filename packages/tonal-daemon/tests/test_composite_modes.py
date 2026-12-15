"""Spotter / Burnout combined with Eccentric, Chains or Smart Flex ("chains+burnout").

The pair is one profile string. The motor profile is the weight mode's profile plus the assist's
flags and, for Burnout, drop set's unknown_06/unknown_08 (swolectl
ResistanceProfile.for_mode(..., assist=...)); bounds, cap and peak are the weight mode's.
Experimental modes never combine.
"""

from __future__ import annotations

import asyncio
import math
import sys
from types import SimpleNamespace
from typing import List

import pytest
from fastapi.testclient import TestClient

import src.main as daemon_main
import src.motor_bridge as motor_bridge_mod
from src.mock_motor import MockMotorSimulator
from src.motor_bridge import MotorBridge, MotorLoadRefused
from swolectl.messages import ResistanceMode, ResistanceProfile

COMPOSITES = (
    "eccentric+spotter",
    "eccentric+burnout",
    "chains+spotter",
    "chains+burnout",
    "smart_flex+spotter",
    "smart_flex+burnout",
)
WEIGHT_MODES = {
    "eccentric": ResistanceMode.ECCENTRIC,
    "chains": ResistanceMode.CHAINS,
    "smart_flex": ResistanceMode.SMART_FLEX,
}
ASSISTS = {"spotter": ResistanceMode.SPOTTER, "burnout": ResistanceMode.DROP_SET}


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


class _ProfileRecorder:
    """A swolectl-like controller that records the profiles written to it (weight off)."""

    def __init__(self) -> None:
        self.sent: List[ResistanceProfile] = []
        self.configured_profile = None
        self.telemetry = SimpleNamespace(device_enabled=False)

    async def configure_resistance(self, profile: ResistanceProfile) -> None:
        self.sent.append(profile)
        self.configured_profile = profile


# --- swolectl: ResistanceProfile.for_mode(..., assist=...) -------------------------------------


@pytest.mark.parametrize("assist", [ResistanceMode.SPOTTER, ResistanceMode.DROP_SET])
@pytest.mark.parametrize("pounds", [5.0, 40.0, 123.4, 200.0])
def test_basic_with_an_assist_is_the_lone_assist_profile(assist, pounds):
    combined = ResistanceProfile.for_mode(pounds, ResistanceMode.BASIC, assist=assist)
    assert combined == ResistanceProfile.for_mode(pounds, assist)
    assert combined.encode() == ResistanceProfile.for_mode(pounds, assist).encode()


@pytest.mark.parametrize("weight_mode", list(WEIGHT_MODES.values()))
@pytest.mark.parametrize("assist", list(ASSISTS.values()))
@pytest.mark.parametrize("pct", [0.0, 25.0, 60.0])
def test_an_assist_keeps_the_weight_modes_load_and_adds_only_its_flags(weight_mode, assist, pct):
    alone = ResistanceProfile.for_mode(80.0, weight_mode, intensity_percent=pct)
    lone_assist = ResistanceProfile.for_mode(80.0, assist)
    combined = ResistanceProfile.for_mode(80.0, weight_mode, intensity_percent=pct, assist=assist)
    assert combined.base_tenths_lb == alone.base_tenths_lb
    assert combined.modifier_02 == alone.modifier_02
    assert combined.modifier_04 == alone.modifier_04
    assert combined.peak_tenths_lb == alone.peak_tenths_lb
    assert combined.flags == alone.flags | lone_assist.flags
    assert combined.unknown_06 == lone_assist.unknown_06
    assert combined.unknown_08 == lone_assist.unknown_08
    for name in ("unknown_0a", "constant_0c", "unknown_10", "mode", "constant_14", "unknown_16"):
        assert getattr(combined, name) == getattr(alone, name), name


def test_combined_profile_fields():
    chains_burnout = ResistanceProfile.for_mode(
        100.0, ResistanceMode.CHAINS, intensity_percent=100.0, assist=ResistanceMode.DROP_SET
    )
    assert chains_burnout == ResistanceProfile(
        1000, modifier_04=1000, unknown_06=8000, unknown_08=800, flags=0x0080
    )
    assert chains_burnout.peak_tenths_lb == 2000
    smart_flex_spotter = ResistanceProfile.for_mode(
        100.0, ResistanceMode.SMART_FLEX, intensity_percent=60.0, assist=ResistanceMode.SPOTTER
    )
    assert smart_flex_spotter == ResistanceProfile(1000, modifier_04=600, flags=0x0044)


def test_profiles_without_an_assist_are_unchanged():
    """Every existing call (no assist) builds the profile it built before."""
    for_mode = ResistanceProfile.for_mode
    assert for_mode(40.0, ResistanceMode.BASIC) == ResistanceProfile(400)
    assert for_mode(40.0, ResistanceMode.SPOTTER) == ResistanceProfile(400, flags=0x0040)
    assert for_mode(40.0, ResistanceMode.DROP_SET) == ResistanceProfile(
        400, unknown_06=8000, unknown_08=800, flags=0x0080
    )
    assert for_mode(40.0, ResistanceMode.CHAINS) == ResistanceProfile(400, modifier_04=100)
    assert for_mode(40.0, ResistanceMode.ECCENTRIC) == ResistanceProfile(400, modifier_02=100)
    assert for_mode(40.0, ResistanceMode.SMART_FLEX) == ResistanceProfile(
        400, modifier_04=100, flags=0x0004
    )
    assert for_mode(
        40.0, ResistanceMode.CHAINS_ECCENTRIC, allow_experimental=True
    ) == ResistanceProfile(400, modifier_04=100, flags=0x0003)


@pytest.mark.parametrize(
    "mode, assist",
    [
        (ResistanceMode.CHAINS_ECCENTRIC, ResistanceMode.SPOTTER),  # experimental
        (ResistanceMode.PERTURBATION, ResistanceMode.DROP_SET),  # experimental
        (ResistanceMode.SPOTTER, ResistanceMode.DROP_SET),  # two assists
        (ResistanceMode.DROP_SET, ResistanceMode.DROP_SET),
        (ResistanceMode.CHAINS, ResistanceMode.ECCENTRIC),  # not an assist
        (ResistanceMode.CHAINS, ResistanceMode.BASIC),
        (ResistanceMode.CHAINS, "spotter"),  # a string, not the enum
        ("chains", ResistanceMode.SPOTTER),
    ],
)
def test_other_combinations_are_refused(mode, assist):
    with pytest.raises(ValueError):
        ResistanceProfile.for_mode(
            40.0, mode, intensity_percent=25.0, allow_experimental=True, assist=assist
        )


def test_an_assist_keeps_the_weight_modes_intensity_bounds():
    with pytest.raises(ValueError):
        ResistanceProfile.for_mode(
            40.0, ResistanceMode.ECCENTRIC, intensity_percent=61.0, assist=ResistanceMode.SPOTTER
        )


# --- daemon: accepted profiles, cap, peak, set path ---------------------------------------------


def test_the_six_composites_are_the_only_new_profiles():
    assert motor_bridge_mod.COMPOSITE_PROFILES == set(COMPOSITES)
    assert motor_bridge_mod.VALID_PROFILES - motor_bridge_mod.COMPOSITE_PROFILES == {
        "standard",
        "eccentric",
        "chains",
        "spotter",
        "burnout",
        "smart_flex",
    } | motor_bridge_mod.EXPERIMENTAL_PROFILES
    assert motor_bridge_mod.COMPOSITE_PROFILES <= motor_bridge_mod.MODIFIER_PROFILES
    assert not motor_bridge_mod.COMPOSITE_PROFILES & motor_bridge_mod.EXPERIMENTAL_PROFILES


@pytest.mark.parametrize(
    "profile",
    [
        "standard+spotter",  # written "spotter"
        "standard+burnout",
        "spotter+chains",  # weight mode first
        "chains+spotter+burnout",
        "chains+chains",
        "chains_eccentric+spotter",  # experimental modes never combine
        "eccentric_reduction+burnout",
        "CHAINS+BURNOUT",  # canonical lowercase only
        "chains+",
        "chains + burnout",
    ],
)
async def test_other_combined_strings_are_refused(profile):
    bridge = MotorBridge(_config(mock_mode=True))
    bridge.experimental_modes_enabled = True
    await bridge.set_target_weight(30.0, "chains", 20)
    with pytest.raises(ValueError, match="Unsupported resistance profile"):
        await bridge.set_target_weight(40.0, profile, 25)
    state = (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct)
    assert state == (30.0, "chains", 20)


@pytest.mark.parametrize("profile", COMPOSITES)
async def test_a_composite_sends_the_weight_modes_profile_with_the_assist(profile):
    weight, assist = profile.split("+")
    ctrl = _ProfileRecorder()
    bridge = MotorBridge(_config(mock_mode=False), controller=ctrl)
    await bridge.set_target_weight(50.0, profile, 100)
    cap = 100 if weight == "chains" else 60
    assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == (
        50.0,
        profile,
        cap,
    )
    assert ctrl.sent == [
        ResistanceProfile.for_mode(
            50.0, WEIGHT_MODES[weight], intensity_percent=float(cap), assist=ASSISTS[assist]
        )
    ]


@pytest.mark.parametrize("profile", COMPOSITES)
async def test_a_composite_has_its_weight_modes_bounds(profile):
    weight = profile.split("+")[0]
    alone_ctrl, combined_ctrl = _ProfileRecorder(), _ProfileRecorder()
    alone = MotorBridge(_config(mock_mode=False), controller=alone_ctrl)
    combined = MotorBridge(_config(mock_mode=False), controller=combined_ctrl)
    for pct in (0, 20, 36, 60, 100):
        for lb in (5.0, 100.0, 125.0, 147.05, 160.0, 200.0):
            try:
                await alone.set_target_weight(lb, weight, pct)
                alone_ok = True
            except ValueError:
                alone_ok = False
            try:
                await combined.set_target_weight(lb, profile, pct)
                combined_ok = True
            except ValueError:
                combined_ok = False
            assert combined_ok == alone_ok, (profile, pct, lb)
            assert len(combined_ctrl.sent) == len(alone_ctrl.sent)
            if combined_ok:
                assert combined_ctrl.sent[-1].peak_tenths_lb == alone_ctrl.sent[-1].peak_tenths_lb
    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await MotorBridge(_config(mock_mode=True)).set_target_weight(201.0, profile, 0)


async def test_lone_spotter_and_burnout_send_what_they_sent_before():
    ctrl = _ProfileRecorder()
    bridge = MotorBridge(_config(mock_mode=False), controller=ctrl)
    await bridge.set_target_weight(40.0, "spotter", 30)
    await bridge.set_target_weight(40.0, "burnout", 30)
    assert ctrl.sent == [
        ResistanceProfile(400, flags=0x0040),
        ResistanceProfile(400, unknown_06=8000, unknown_08=800, flags=0x0080),
    ]
    assert bridge.modifier_pct == 30  # no modifier for a lone assist, as before


SINGLE_MODES = {
    "standard": ResistanceMode.BASIC,
    "eccentric": ResistanceMode.ECCENTRIC,
    "chains": ResistanceMode.CHAINS,
    "spotter": ResistanceMode.SPOTTER,
    "burnout": ResistanceMode.DROP_SET,
    "smart_flex": ResistanceMode.SMART_FLEX,
    "bell_eccentric": ResistanceMode.BELL_ECCENTRIC,
    "reverse_chains_eccentric": ResistanceMode.REVERSE_CHAINS_ECCENTRIC,
    "chains_eccentric": ResistanceMode.CHAINS_ECCENTRIC,
    "quadratic_eccentric": ResistanceMode.QUADRATIC_ECCENTRIC,
    "perturbation": ResistanceMode.PERTURBATION,
    "reverse_chains": ResistanceMode.REVERSE_CHAINS,
    "eccentric_reduction": ResistanceMode.ECCENTRIC_REDUCTION,
}


def test_single_modes_cover_every_single_profile():
    assert set(SINGLE_MODES) == {p for p in motor_bridge_mod.VALID_PROFILES if "+" not in p}


@pytest.mark.parametrize(
    "profile, experimental_on",
    [
        (profile, experimental_on)
        for profile in sorted(SINGLE_MODES)
        for experimental_on in (
            (True,) if profile in motor_bridge_mod.EXPERIMENTAL_PROFILES else (False, True)
        )
    ],
)
async def test_a_single_mode_calls_for_mode_exactly_as_before(
    profile, experimental_on, monkeypatch
):
    # No assist keyword for a single mode: the same for_mode call as before combined modes.
    calls: List[tuple] = []
    original = ResistanceProfile.for_mode.__func__

    def recording_for_mode(cls, *args, **kwargs):
        calls.append((args, kwargs))
        return original(cls, *args, **kwargs)

    monkeypatch.setattr(ResistanceProfile, "for_mode", classmethod(recording_for_mode))
    ctrl = _ProfileRecorder()
    bridge = MotorBridge(_config(mock_mode=False), controller=ctrl)
    bridge.experimental_modes_enabled = experimental_on
    await bridge.set_target_weight(50.0, profile, 40)
    expected_kwargs = {"intensity_percent": 40.0, "allow_experimental": experimental_on}
    assert calls == [((50.0, SINGLE_MODES[profile]), expected_kwargs)]
    monkeypatch.undo()
    assert ctrl.sent == [ResistanceProfile.for_mode(50.0, SINGLE_MODES[profile], **expected_kwargs)]


@pytest.mark.parametrize("profile", COMPOSITES)
async def test_a_composite_passes_its_assist_to_for_mode(profile, monkeypatch):
    calls: List[tuple] = []
    original = ResistanceProfile.for_mode.__func__

    def recording_for_mode(cls, *args, **kwargs):
        calls.append((args, kwargs))
        return original(cls, *args, **kwargs)

    monkeypatch.setattr(ResistanceProfile, "for_mode", classmethod(recording_for_mode))
    bridge = MotorBridge(_config(mock_mode=False), controller=_ProfileRecorder())
    await bridge.set_target_weight(50.0, profile, 40)
    weight_mode, assist = profile.split("+")
    # The bridge's own call is the first (for_mode builds the weight mode's profile with a call
    # of its own).
    assert calls[0] == (
        (50.0, WEIGHT_MODES[weight_mode]),
        {"intensity_percent": 40.0, "allow_experimental": False, "assist": ASSISTS[assist]},
    )


async def test_a_mode_name_controller_is_never_sent_a_composite():
    calls: List[dict] = []

    class ModeNameController:
        telemetry = SimpleNamespace(device_enabled=False)

        async def set_profile(self, **kwargs):
            calls.append(kwargs)

    bridge = MotorBridge(_config(mock_mode=False), controller=ModeNameController())
    await bridge.set_target_weight(40.0, "chains", 25)
    with pytest.raises(ValueError, match="Unsupported resistance profile: chains\\+burnout"):
        await bridge.set_target_weight(60.0, "chains+burnout", 50)
    assert calls == [{"weight_lb": 40.0, "mode": "chains", "modifier_pct": 25}]
    state = (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct)
    assert state == (40.0, "chains", 25)


async def test_without_swolectl_a_composite_is_refused_not_sent_as_a_weight(monkeypatch):
    ctrl = _ProfileRecorder()
    bridge = MotorBridge(_config(mock_mode=False), controller=ctrl)
    monkeypatch.setitem(sys.modules, "swolectl.messages", None)  # the import raises ImportError
    with pytest.raises(ValueError, match="Unsupported resistance profile: chains\\+spotter"):
        await bridge.set_target_weight(60.0, "chains+spotter", 50)
    assert ctrl.sent == []
    assert bridge.profile_mode == "standard"
    await bridge.set_target_weight(60.0, "chains", 50)  # a lone mode: the weight only, as before
    assert ctrl.sent == [60.0]


async def test_enable_resends_a_composite_whole():
    ctrl = _ProfileRecorder()
    bridge = MotorBridge(_config(mock_mode=False), controller=ctrl)
    await bridge.set_target_weight(70.0, "smart_flex+burnout", 40)
    ctrl.configured_profile = None  # e.g. a new link: the board holds no profile
    await bridge.enable_resistance()  # rewrites the profile before it engages
    expected = ResistanceProfile.for_mode(
        70.0, ResistanceMode.SMART_FLEX, intensity_percent=40.0, assist=ResistanceMode.DROP_SET
    )
    assert ctrl.sent == [expected, expected]
    assert bridge.profile_mode == "smart_flex+burnout"


async def test_an_app_composite_load_is_refused_while_engaged():
    bridge = MotorBridge(_config(mock_mode=True))
    await bridge.enable_resistance()
    with pytest.raises(MotorLoadRefused):
        await bridge.set_target_weight(40.0, "chains+burnout", 25, require_disengaged=True)
    assert bridge.profile_mode == "standard"
    # The lifter's own change while engaged goes through, as for a lone mode.
    await bridge.set_target_weight(40.0, "chains+burnout", 25)
    assert bridge.profile_mode == "chains+burnout"


async def test_a_composite_is_not_taken_for_an_experimental_profile():
    ctrl = _ProfileRecorder()
    bridge = MotorBridge(_config(mock_mode=False), controller=ctrl)
    for profile in COMPOSITES:
        await bridge.set_target_weight(40.0, profile, 25)
        await bridge.set_experimental_modes_enabled(False)
        assert bridge._pending_experimental_revert is False, profile
        assert bridge.profile_mode == profile


# --- frames and /health --------------------------------------------------------------------------


def test_hardware_frames_carry_the_motors_base_and_spotted_weight_while_engaged():
    telemetry = SimpleNamespace(
        device_enabled=True,
        total_weight_lb=37.5,
        base_weight_lb=41.26,
        spotted_weight_lb=3.04,
        rep_count=2,
    )
    bridge = MotorBridge(_config(mock_mode=False), controller=SimpleNamespace(telemetry=telemetry))
    frame = bridge._build_frame_from_swolectl()
    assert (frame.motor_base_weight_lb, frame.spotted_weight_lb) == (41.3, 3.0)

    telemetry.device_enabled = False
    frame = bridge._build_frame_from_swolectl()
    assert (frame.motor_base_weight_lb, frame.spotted_weight_lb) == (None, None)


def test_hardware_frames_without_device_enabled_follow_weight_enabled():
    # A sample with no device_enabled is read as the bridge's own weight_enabled.
    telemetry = SimpleNamespace(
        total_weight_lb=37.5, base_weight_lb=41.26, spotted_weight_lb=3.04, rep_count=2
    )
    bridge = MotorBridge(_config(mock_mode=False), controller=SimpleNamespace(telemetry=telemetry))
    bridge.weight_enabled = True
    frame = bridge._build_frame_from_swolectl()
    assert (frame.motor_base_weight_lb, frame.spotted_weight_lb) == (41.3, 3.0)

    bridge.weight_enabled = False
    frame = bridge._build_frame_from_swolectl()
    assert (frame.motor_base_weight_lb, frame.spotted_weight_lb) == (None, None)


def test_hardware_frames_without_the_fields_report_none():
    telemetry = SimpleNamespace(device_enabled=True, total_weight_lb=40.0, rep_count=0)
    bridge = MotorBridge(_config(mock_mode=False), controller=SimpleNamespace(telemetry=telemetry))
    frame = bridge._build_frame_from_swolectl()
    assert (frame.motor_base_weight_lb, frame.spotted_weight_lb) == (None, None)
    assert frame.model_dump()["motor_base_weight_lb"] is None


async def _first_mock_frame(bridge: MotorBridge) -> dict:
    frames: List[dict] = []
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


async def test_mock_frames_echo_a_composite_and_simulate_the_motor_fields():
    bridge = MotorBridge(_config(mock_mode=True))
    await bridge.set_target_weight(60.0, "chains+burnout", 50)
    bridge.rep_count = 7  # Burnout's mock taper: 1 - (7 - 2) x 5% = 75%
    await bridge.enable_resistance()
    frame = await _first_mock_frame(bridge)
    assert frame["profile_mode"] == "chains+burnout"
    assert frame["modifier_pct"] == 50
    assert frame["motor_base_weight_lb"] == 45.0
    assert frame["spotted_weight_lb"] == 0.0


async def test_mock_frames_have_no_motor_fields_without_an_assist_or_weight():
    bridge = MotorBridge(_config(mock_mode=True))
    await bridge.set_target_weight(60.0, "chains+burnout", 50)
    frame = await _first_mock_frame(bridge)  # weight off
    assert (frame["motor_base_weight_lb"], frame["spotted_weight_lb"]) == (None, None)

    await bridge.set_target_weight(60.0, "chains", 50)
    await bridge.enable_resistance()
    frame = await _first_mock_frame(bridge)
    assert (frame["motor_base_weight_lb"], frame["spotted_weight_lb"]) == (None, None)


async def test_a_mock_frame_after_a_weight_off_has_no_motor_fields(monkeypatch):
    """A frame built after a WEIGHT OFF carries no motor fields, even if the WEIGHT OFF came
    between step() and the frame (no check yields there today; the test makes one)."""
    bridge = MotorBridge(_config(mock_mode=True))
    await bridge.set_target_weight(60.0, "chains+burnout", 50)
    await bridge.enable_resistance()

    async def weight_off_during_the_check(*_args) -> None:
        await bridge.disable_resistance()

    monkeypatch.setattr(bridge, "_check_bar_tilt_safety", weight_off_during_the_check)
    frame = await _first_mock_frame(bridge)
    assert frame["weight_enabled"] is False
    assert (frame["motor_base_weight_lb"], frame["spotted_weight_lb"]) == (None, None)


def test_health_says_composite_modes_and_ws_set_weight_takes_one(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)

    with TestClient(daemon_main.app) as client:
        assert client.get("/health").json()["composite_modes"] is True
        with client.websocket_connect("/ws") as ws:
            ws.send_json(
                {
                    "type": "set_weight",
                    "weight_lb": 50,
                    "profile": "eccentric+spotter",
                    "modifier_pct": 80,
                    "require_disengaged": True,
                }
            )
            reported = None
            for _ in range(30):
                msg = ws.receive_json()
                assert msg.get("type") != "error", msg
                if (
                    msg.get("type") == "telemetry"
                    and msg.get("profile_mode") == "eccentric+spotter"
                ):
                    reported = msg
                    break
            assert reported is not None
            assert reported["modifier_pct"] == 60  # Eccentric's cap

            ws.send_json(
                {"type": "set_weight", "weight_lb": 50, "profile": "perturbation+spotter"}
            )
            error = None
            for _ in range(30):
                msg = ws.receive_json()
                if msg.get("type") == "error":
                    error = msg
                    break
            assert error is not None
            assert "Unsupported resistance profile" in error["message"]
        health = client.get("/health").json()
        assert health["profile_mode"] == "eccentric+spotter"


# --- mock simulator ------------------------------------------------------------------------------

STALL = math.pi  # extension 1.0, velocity ~0: Spotter's mock stall
LIFTING = math.pi / 2.0  # extension 0.5, velocity +35
LOWERING = 1.5 * math.pi  # extension 0.5, velocity -35


def _mock_sim_after_step(profile: str, phase: float, target: float, pct: int, reps: int):
    sim = MockMotorSimulator()
    sim.rep_progress = phase
    applied = sim.step(0.0, True, target, profile, pct, reps)[4]
    return sim, applied


def _mock_applied(profile: str, phase: float, target: float = 100.0, pct: int = 50, reps: int = 0):
    """The applied weight only, so the "unchanged" tests also run on the mock before this PR."""
    return _mock_sim_after_step(profile, phase, target, pct, reps)[1]


def _mock_step(profile: str, phase: float, target: float = 100.0, pct: int = 50, reps: int = 0):
    sim, applied = _mock_sim_after_step(profile, phase, target, pct, reps)
    return applied, sim.last_base_weight_lb, sim.last_spotted_weight_lb


def test_mock_lone_spotter_and_burnout_are_unchanged():
    assert _mock_applied("spotter", STALL) == 85.0
    assert _mock_applied("spotter", LIFTING) == 100.0
    assert _mock_applied("burnout", LIFTING, reps=2) == 100.0
    assert _mock_applied("burnout", LIFTING, reps=6) == 80.0
    assert _mock_applied("burnout", LIFTING, reps=40) == 50.0
    assert _mock_applied("burnout", LIFTING, target=8.0, reps=40) == 5.0  # never below minimum


@pytest.mark.parametrize(
    "profile, phase, applied",
    [
        ("standard", LOWERING, 100.0),
        ("eccentric", LOWERING, 150.0),
        ("eccentric", LIFTING, 100.0),
        ("chains", LIFTING, 125.0),
        ("chains", STALL, 150.0),
        ("smart_flex", LIFTING, 150.0),
        ("bell_eccentric", LOWERING, 150.0),
        ("bell_eccentric", LIFTING, 132.5),
        ("reverse_chains", LIFTING, 125.0),
        ("eccentric_reduction", LOWERING, 50.0),
    ],
)
def test_mock_weight_modes_are_unchanged(profile, phase, applied):
    assert _mock_applied(profile, phase) == applied


def test_mock_composites_apply_the_assist_to_the_weight_modes_curve():
    # Chains at full extension adds the whole 50%; Spotter's stall then takes 15% off.
    assert _mock_step("chains+spotter", STALL) == (127.5, 85.0, 0.0)
    assert _mock_step("chains+spotter", LIFTING) == (125.0, 100.0, 0.0)
    # Eccentric's +50% while lowering, then Burnout's 80% at rep 6.
    assert _mock_step("eccentric+burnout", LOWERING, reps=6) == (120.0, 80.0, 0.0)
    assert _mock_step("eccentric+burnout", LIFTING, reps=6) == (80.0, 80.0, 0.0)
    # Smart Flex mid-ROM peak, capped at 60% like Smart Flex alone.
    assert _mock_step("smart_flex+burnout", LIFTING, pct=100, reps=2) == (
        _mock_step("smart_flex", LIFTING, pct=100)[0],
        100.0,
        0.0,
    )


def test_mock_lone_assists_simulate_the_motor_fields():
    assert _mock_step("spotter", STALL)[1:] == (85.0, 0.0)
    assert _mock_step("burnout", LIFTING, reps=6)[1:] == (80.0, 0.0)


def test_mock_motor_base_weight_never_goes_below_the_minimum():
    assert _mock_step("burnout", LIFTING, target=8.0, reps=40)[1:] == (5.0, 0.0)
    assert _mock_step("chains+burnout", LIFTING, target=8.0, reps=40)[1:] == (5.0, 0.0)


def test_mock_motor_fields_are_none_without_an_assist_or_weight():
    for profile in ("standard", "chains", "eccentric", "smart_flex"):
        assert _mock_step(profile, STALL)[1:] == (None, None)
    sim = MockMotorSimulator()
    sim.step(0.0, True, 100.0, "chains+spotter", 50, 0)
    sim.step(0.0, False, 100.0, "chains+spotter", 50, 0)
    assert (sim.last_base_weight_lb, sim.last_spotted_weight_lb) == (None, None)
