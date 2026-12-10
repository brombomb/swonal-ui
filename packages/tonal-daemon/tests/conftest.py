import pytest

import src.main as daemon_main
import src.motor_bridge as motor_bridge_mod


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
def firmware_record_path(tmp_path, monkeypatch):
    """Keep the motor firmware record (MotorBridge._verify_link_firmware()) out of the real
    /data/local: a hardware bridge with no daemon.firmware_record_path uses
    DEFAULT_FIRMWARE_RECORD_PATH. Returns the path every test's bridges use."""
    path = tmp_path / "swonal-motor-firmware.json"
    # raising=False: so tests also run (and fail) on a daemon without the record.
    monkeypatch.setattr(motor_bridge_mod, "DEFAULT_FIRMWARE_RECORD_PATH", str(path), raising=False)
    return path
