import os

import pytest

import src.main as daemon_main
import src.motor_bridge as motor_bridge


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
def never_end_the_test_run(monkeypatch, tmp_path):
    """The daemon's loop-stall watchdog (src.motor_bridge.LoopStallWatchdog) ends the process
    with os._exit. If it fires during a test, report an error in that test's teardown instead of
    ending the whole run. Every test runs as a daemon supervise-daemon.sh started, the only kind
    that exits on a stall, so a stall anywhere is caught here (tests of an unsupervised daemon
    remove the variables).
    Tests of the watchdog patch os._exit themselves (and so replace this recorder). A stall that
    fired leaves the process-wide "only WEIGHT OFF frames" gate set: clear it for the next test."""
    monkeypatch.setenv(motor_bridge.LOOP_STALL_SUPERVISED_ENV, "1")
    monkeypatch.setenv(motor_bridge.LOOP_STALL_SUPERVISOR_PID_ENV, str(os.getppid()))
    monkeypatch.setenv(motor_bridge.LOOP_STALL_SUPERVISOR_STOPFILE_ENV, str(tmp_path / "no.stop"))
    calls = []
    monkeypatch.setattr(os, "_exit", calls.append)
    yield
    motor_bridge._STALL_EXIT_COMMITTED.clear()
    assert not calls, "os._exit%r was called during this test (the loop-stall watchdog?)" % (
        tuple(calls),
    )
