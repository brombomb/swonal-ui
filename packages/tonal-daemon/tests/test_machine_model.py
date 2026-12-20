"""The per-cable weight limit by Tonal model (machine_model.py) and how the daemon applies it."""

import logging

import pytest
from fastapi.testclient import TestClient

import src.main as daemon_main
from src import machine_model
from src.machine_model import (
    ABSOLUTE_MAX_PER_CABLE_LB,
    MODEL_MAX_PER_CABLE_LB,
    model_from_serial,
    resolve_machine_limits,
)
from src.motor_bridge import MotorBridge
from tests.test_daemon import make_test_config


# Made-up serials: only the first four characters matter.
@pytest.mark.parametrize(
    "serial, model",
    [
        ("0806XYZ0000001", "tonal2"),
        ("0800XYZ0000001", "tonal1"),
        ("0803XYZ0000001", "tonal1"),
        (" 0806XYZ ", "tonal2"),
        ("0801XYZ0000001", None),  # another Tonal model: Tonal 1 limits, like stock's 100
        ("XYZ0806", None),  # only a prefix counts, as in Tonal's app
        ("", None),
        (None, None),
    ],
)
def test_model_from_serial_follows_tonals_prefixes(serial, model):
    assert model_from_serial(serial) == model


def test_limits_are_100_on_a_tonal_1_and_125_on_a_tonal_2():
    assert MODEL_MAX_PER_CABLE_LB == {"tonal1": 100.0, "tonal2": 125.0}
    assert ABSOLUTE_MAX_PER_CABLE_LB == 125.0


def test_detected_tonal_2_gets_125_and_says_so(caplog):
    with caplog.at_level(logging.INFO, logger="tonal-daemon"):
        lim = resolve_machine_limits({"maximum_resistance_lb": 200.0}, lambda: "0806XYZ0000001")
    assert (lim.model, lim.source, lim.model_max_lb, lim.max_lb) == ("tonal2", "serial", 125.0, 125.0)
    assert "tonal2 (from the tablet serial)" in caplog.text
    # The serial itself never goes to the log.
    assert "0806XYZ0000001" not in caplog.text


def test_unreadable_serial_falls_back_to_tonal_1_limits():
    lim = resolve_machine_limits({"maximum_resistance_lb": 200.0}, lambda: None)
    assert (lim.model, lim.source, lim.max_lb) == ("tonal1", "default", 100.0)


def test_unknown_serial_prefix_falls_back_to_tonal_1_limits():
    lim = resolve_machine_limits({"maximum_resistance_lb": 200.0}, lambda: "0801XYZ")
    assert (lim.model, lim.source, lim.max_lb) == ("tonal1", "default", 100.0)


def test_configured_200_is_capped_by_the_model_and_logged(caplog):
    with caplog.at_level(logging.INFO, logger="tonal-daemon"):
        lim = resolve_machine_limits({"maximum_resistance_lb": 200.0}, lambda: "0800XYZ")
    assert lim.configured_max_lb == 200.0
    assert lim.max_lb == 100.0
    assert "above the tonal1 limit; using 100.0 lb per cable" in caplog.text


def test_a_lower_configured_maximum_still_wins():
    lim = resolve_machine_limits({"maximum_resistance_lb": 60.0}, lambda: "0806XYZ")
    assert lim.max_lb == 60.0


def test_owner_override_is_used_and_a_mismatch_is_logged(caplog):
    with caplog.at_level(logging.INFO, logger="tonal-daemon"):
        lim = resolve_machine_limits(
            {"maximum_resistance_lb": 200.0, "machine_model": "Tonal2"}, lambda: "0800XYZ"
        )
    assert (lim.model, lim.source, lim.max_lb) == ("tonal2", "config", 125.0)
    assert "serial reads as tonal1" in caplog.text


def test_owner_override_to_tonal_1_on_a_tonal_2():
    lim = resolve_machine_limits({"machine_model": "tonal1"}, lambda: "0806XYZ")
    assert (lim.model, lim.source, lim.max_lb) == ("tonal1", "config", 100.0)


def test_unknown_override_is_ignored_with_a_warning(caplog):
    with caplog.at_level(logging.WARNING, logger="tonal-daemon"):
        lim = resolve_machine_limits(
            {"maximum_resistance_lb": 200.0, "machine_model": "tonal3"}, lambda: None
        )
    assert (lim.model, lim.source, lim.max_lb) == ("tonal1", "default", 100.0)
    assert "'tonal3' is not auto, tonal1 or tonal2" in caplog.text


def test_no_model_can_go_above_125_per_cable(monkeypatch):
    # Even a model table someone edits upward stays at the absolute ceiling.
    monkeypatch.setitem(machine_model.MODEL_MAX_PER_CABLE_LB, "tonal2", 200.0)
    lim = resolve_machine_limits({"maximum_resistance_lb": 400.0, "machine_model": "tonal2"}, lambda: None)
    assert lim.max_lb == 125.0


@pytest.mark.parametrize("bad", [float("nan"), float("inf"), "lots"])
def test_a_configured_maximum_that_is_not_a_number_never_lifts_the_cap(bad):
    lim = resolve_machine_limits({"maximum_resistance_lb": bad}, lambda: None)
    assert lim.max_lb == 100.0


def test_getprop_missing_reads_as_no_serial(monkeypatch):
    def boom(*a, **k):
        raise FileNotFoundError("getprop")

    monkeypatch.setattr(machine_model.subprocess, "run", boom)
    assert machine_model.read_android_serial() is None


def _bridge(serial=None, **safety):
    cfg = make_test_config(mock_mode=True)
    cfg["safety"].update(safety)
    return MotorBridge(cfg, serial_reader=lambda: serial)


@pytest.mark.asyncio
async def test_tonal_1_refuses_150_per_cable_and_takes_100():
    bridge = _bridge("0800XYZ", maximum_resistance_lb=200.0)
    assert bridge.max_weight == 100.0
    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.set_target_weight(150.0)
    await bridge.set_target_weight(100.0)
    assert bridge.target_weight_lb == 100.0


@pytest.mark.asyncio
async def test_tonal_2_takes_125_per_cable_but_not_more():
    bridge = _bridge("0806XYZ", maximum_resistance_lb=200.0)
    await bridge.set_target_weight(125.0)
    assert bridge.target_weight_lb == 125.0
    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.set_target_weight(125.5)


@pytest.mark.asyncio
async def test_a_modes_extra_load_counts_toward_the_per_cable_limit():
    bridge = _bridge(None, maximum_resistance_lb=200.0)
    # 100 lb with Eccentric +60 % peaks at 160 lb per cable: over a Tonal 1's 100.
    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.set_target_weight(100.0, profile="eccentric", modifier_pct=60)
    # The kiosk lowers the base to 62.5 lb: 100 lb at the peak.
    await bridge.set_target_weight(62.5, profile="eccentric", modifier_pct=60)
    assert bridge.target_weight_lb == 62.5
    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.set_target_weight(63.0, profile="eccentric", modifier_pct=60)


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "serial, base, mode, pct, ok",
    [
        # What the kiosk and web client send now (base kept, the mode's extra trimmed, Tonal's own rule)
        (None, 100.0, "eccentric", 0, True),
        (None, 80.0, "eccentric", 25, True),
        (None, 70.0, "eccentric", 42, True),
        (None, 60.0, "chains", 66, True),
        ("0806XYZ", 100.0, "eccentric", 25, True),
        # ...and one % more is still refused: the daemon's check stays the final word
        (None, 100.0, "eccentric", 1, False),
        (None, 80.0, "eccentric", 26, False),
        (None, 70.0, "eccentric", 43, False),
        (None, 60.0, "chains", 67, False),
        ("0806XYZ", 100.0, "eccentric", 26, False),
        # An old client's untrimmed command
        (None, 100.0, "eccentric", 60, False),
    ],
)
async def test_the_daemon_takes_a_trimmed_extra_and_refuses_one_over_the_cap(serial, base, mode, pct, ok):
    bridge = _bridge(serial, maximum_resistance_lb=200.0)
    if ok:
        await bridge.set_target_weight(base, profile=mode, modifier_pct=pct)
        assert (bridge.target_weight_lb, bridge.profile_mode, bridge.modifier_pct) == (base, mode, pct)
    else:
        with pytest.raises(ValueError, match="exceeds safety bounds"):
            await bridge.set_target_weight(base, profile=mode, modifier_pct=pct)


def test_health_reports_the_model_and_its_per_cable_limit(monkeypatch):
    # config.example.yaml as it ships (see conftest): a Tonal 2 gets its 125 lb, not a config default's lower one.
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)
    import src.motor_bridge as bridge_module

    monkeypatch.setattr(bridge_module, "read_android_serial", lambda: "0806XYZ")
    with TestClient(daemon_main.app) as client:
        body = client.get("/health").json()
    assert body["maximum_resistance_lb"] == 125.0
    assert body["weight_is_per_cable"] is True
    assert body["machine_model"] == "tonal2"
    assert body["machine_model_source"] == "serial"
    assert body["model_max_per_cable_lb"] == 125.0


def test_health_defaults_to_tonal_1_limits_without_a_serial(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    monkeypatch.setattr(daemon_main, "_cli_mock_override", True)
    with TestClient(daemon_main.app) as client:
        body = client.get("/health").json()
    # config.example.yaml (see conftest) and no serial: a Tonal 1's 100 lb per cable.
    assert body["maximum_resistance_lb"] == 100.0
    assert body["machine_model"] == "tonal1"
    assert body["machine_model_source"] == "default"


def test_example_config_says_100_per_cable_and_auto():
    import yaml

    with open(daemon_main.BASE_DIR / "config.example.yaml", encoding="utf-8") as handle:
        example = yaml.safe_load(handle)
    # 125: the model's own limit decides (100 on a Tonal 1), so a Tonal 2 isn't held at a Tonal 1's.
    assert example["safety"]["maximum_resistance_lb"] == 125.0
    assert example["safety"]["machine_model"] == "auto"
    for serial, expected in (("0806XYZ", 125.0), ("0800XYZ", 100.0), (None, 100.0)):
        assert resolve_machine_limits(example["safety"], lambda s=serial: s).max_lb == expected


def test_no_config_at_all_gives_a_tonal_2_its_125(monkeypatch, tmp_path):
    # The built-in defaults (no config file found) must not hold a Tonal 2 at 100 either.
    monkeypatch.setattr(daemon_main, "BASE_DIR", tmp_path)
    cfg = daemon_main.load_config(str(tmp_path / "missing.yaml"))
    assert cfg["safety"]["machine_model"] == "auto"
    for serial, expected in (("0806XYZ", 125.0), ("0800XYZ", 100.0), (None, 100.0)):
        assert resolve_machine_limits(cfg["safety"], lambda s=serial: s).max_lb == expected


def test_a_left_out_or_null_maximum_means_the_models_limit(caplog):
    with caplog.at_level(logging.WARNING, logger="tonal-daemon"):
        assert resolve_machine_limits({}, lambda: "0806XYZ").max_lb == 125.0
        assert resolve_machine_limits({"maximum_resistance_lb": None}, lambda: "0806XYZ").max_lb == 125.0
        assert resolve_machine_limits({"maximum_resistance_lb": None}, lambda: None).max_lb == 100.0
    assert "not a number" not in caplog.text


@pytest.mark.parametrize(
    "configured, expected",
    [(60.26, 60.2), (60.06, 60.0), (60.29999999, 60.3), (60.3, 60.3), (60.0, 60.0), (55.55, 55.5), (200.0, 100.0)],
)
def test_the_max_is_put_on_the_motors_0_1_lb_steps(configured, expected, caplog):
    with caplog.at_level(logging.INFO, logger="tonal-daemon"):
        lim = resolve_machine_limits({"maximum_resistance_lb": configured}, lambda: None)
    assert lim.max_lb == expected
    if configured in (60.26, 60.06, 55.55):
        assert "not on the motor's 0.1 lb steps" in caplog.text
    else:
        # Float noise snapped onto a step, or already on one: nothing to say
        assert "not on the motor's 0.1 lb steps" not in caplog.text


@pytest.mark.asyncio
async def test_a_grid_max_takes_its_own_top_and_refuses_the_next_step():
    # 60.26 configured: 60.2 is the max /health reports, and it goes out; 60.3 (what 60.26 rounds to) never could.
    bridge = _bridge(None, maximum_resistance_lb=60.26)
    assert bridge.max_weight == 60.2
    await bridge.set_target_weight(60.2)
    assert bridge.target_weight_lb == 60.2
    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.set_target_weight(60.3)
