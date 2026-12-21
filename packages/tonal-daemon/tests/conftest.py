import os

import pytest

import src.main as daemon_main
import src.motor_bridge as motor_bridge


@pytest.fixture(autouse=True)
def firmware_record_path(tmp_path, monkeypatch):
    """Keep the motor firmware record (MotorBridge._verify_link_firmware()) out of the real
    /data/local: a hardware bridge with no daemon.firmware_record_path uses
    DEFAULT_FIRMWARE_RECORD_PATH. Returns the path every test's bridges use."""
    import src.motor_bridge as bridge_module

    path = tmp_path / "swonal-motor-firmware.json"
    # raising=False: so tests also run (and fail) on a daemon without the record.
    monkeypatch.setattr(bridge_module, "DEFAULT_FIRMWARE_RECORD_PATH", str(path), raising=False)
    return path


@pytest.fixture(autouse=True)
def use_example_config(monkeypatch):
    """Run every test against config.example.yaml, never a local config.yaml.

    The app's startup calls load_config() with no path, which prefers
    packages/tonal-daemon/config.yaml. That file is gitignored and is what a
    developer or a device install edits (for example a lower weight cap), so
    without this the TestClient tests depend on whoever runs them.
    Tests that pass an explicit path to load_config() still load that file.
    """
    real_load_config = daemon_main.load_config
    example = str(daemon_main.BASE_DIR / "config.example.yaml")

    def load_config(path=None):
        return real_load_config(path or example)

    monkeypatch.setattr(daemon_main, "load_config", load_config)


@pytest.fixture(autouse=True)
def keep_the_maintenance_lock_in_tmp(monkeypatch, tmp_path):
    """A hardware-mode MotorBridge keeps a held maintenance lock on disk (see
    MotorBridge._load_maintenance_lock()). Point its default file into this test's tmp_path, so no
    test writes the device's /data/local or comes up locked by another test's lock."""
    monkeypatch.setattr(
        motor_bridge, "DEFAULT_MAINTENANCE_LOCK_PATH", str(tmp_path / "maintenance-lock.json")
    )


@pytest.fixture(autouse=True)
def keep_arm_cache_and_expected_accessory_in_tmp(monkeypatch, tmp_path):
    """A hardware-mode MotorBridge (a fake controller included) with no daemon.arm_cache_path or
    daemon.expected_accessory_path reads and writes the device's /data/local files: the telemetry
    loop's first arm update saves the arm cache, a declared attachment saves the declaration.
    Point both defaults into this test's tmp_path (same file names), so no test reads the
    device's state at startup or writes it. A test that sets either path in its config still
    uses that path."""
    monkeypatch.setattr(
        motor_bridge, "DEFAULT_ARM_CACHE_PATH", str(tmp_path / "swonal-arm-positions.json")
    )
    monkeypatch.setattr(
        motor_bridge,
        "DEFAULT_EXPECTED_ACCESSORY_PATH",
        str(tmp_path / "swonal-expected-accessory.json"),
    )


@pytest.fixture(autouse=True)
def never_end_the_test_run(monkeypatch):
    """The daemon's loop-stall watchdog (src.motor_bridge.LoopStallWatchdog) ends the process
    with os._exit. If it fires during a test, report an error in that test's teardown instead of
    ending the whole run. Every test runs as a daemon supervise-daemon.sh started, the only kind
    that exits on a stall, so a stall anywhere is caught here (tests of an unsupervised daemon
    change the variables).
    Tests of the watchdog patch os._exit themselves (and so replace this recorder). A stall that
    fired leaves the process-wide "only WEIGHT OFF frames" gate set: clear it for the next test.
    The commit is checked as well as the recorder: a watchdog that committed can still be waiting
    for its WEIGHT OFF or log worker, and so not have called os._exit yet, at teardown."""
    monkeypatch.setenv(motor_bridge.LOOP_STALL_SUPERVISED_ENV, "1")
    monkeypatch.setenv(motor_bridge.LOOP_STALL_SUPERVISOR_PID_ENV, str(os.getppid()))
    calls = []
    recorder = calls.append
    monkeypatch.setattr(os, "_exit", recorder)
    yield
    # Still this recorder: the test didn't expect an exit (the watchdog tests that do replace it).
    unexpected_commit = motor_bridge._STALL_EXIT_COMMITTED.is_set() and os._exit is recorder
    motor_bridge._STALL_EXIT_COMMITTED.clear()
    assert not calls, "os._exit%r was called during this test (the loop-stall watchdog?)" % (
        tuple(calls),
    )
    assert not unexpected_commit, "the loop-stall watchdog committed to exit during this test"


@pytest.fixture(autouse=True)
def no_tablet_serial(monkeypatch):
    """A MotorBridge tells the Tonal model from the tablet serial (Android's getprop; see
    machine_model.py). Never run getprop from a test: every bridge reads no serial, so Tonal 1
    limits apply unless a test sets safety.machine_model or passes serial_reader."""
    monkeypatch.setattr(motor_bridge, "read_android_serial", lambda: None)
