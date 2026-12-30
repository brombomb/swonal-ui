"""Tests for removing the legacy 00-swonal-adbd.sh continuous watchdog loop and stock handoff shell guards."""
from __future__ import annotations

import os
import re
import shutil
import stat
import subprocess
import time
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

import pytest

from src.ble_handles import BLEHandleManager
from src.mode_switcher import ModeSwitcher
from src.motor_bridge import MotorBridge

REPO_ROOT = Path(__file__).resolve().parents[3]
INSTALL_DEVICE_SH = REPO_ROOT / "scripts" / "install-device.sh"
START_DAEMON_SH = REPO_ROOT / "packages" / "tonal-daemon" / "start-daemon.sh"
SH = shutil.which("sh")
needs_sh = pytest.mark.skipif(SH is None, reason="no POSIX sh on this machine")

LEGACY_ADBD_SCRIPT = """#!/system/bin/sh
# 00-swonal-adbd.sh - Persistent Wireless ADB & Hardware Isolation Watchdog

setprop persist.adb.tcp.port 5555

(
    while [ "$(getprop sys.boot_completed)" != "1" ]; do
        sleep 2
    done

    ip route add 224.0.0.0/4 dev wlan0 2>/dev/null || true

    # Continuous hardware serial shield
    while true; do
        if [ -c /dev/ttyACM0 ]; then
            chmod 0600 /dev/ttyACM0
            chown 0:0 /dev/ttyACM0
        fi
        pm disable com.riptlabs.mcb.service 2>/dev/null || true
        am force-stop com.riptlabs.mcb.service 2>/dev/null || true
        sleep 10
    done
) &
"""


def _extract_adbd_heredoc() -> str:
    text = INSTALL_DEVICE_SH.read_text(encoding="utf-8")
    match = re.search(
        r'cat > "\$\{BOOT_ADBD\}" << \'EOF\'\n(.*?)\nEOF',
        text,
        re.DOTALL,
    )
    assert match is not None, "Could not find BOOT_ADBD heredoc in scripts/install-device.sh"
    return match.group(1)


def _extract_migration_snippet() -> str:
    text = START_DAEMON_SH.read_text(encoding="utf-8")
    start = text.index('ADBD_BOOT_SCRIPT="${SWONAL_ADBD_BOOT_SCRIPT:-/data/adb/service.d/00-swonal-adbd.sh}"')
    end = text.index("# Path initialization for Termux / embedded Python runtime")
    return text[start:end]


@needs_sh
def test_install_device_adbd_script_has_no_continuous_watchdog_and_parses(tmp_path):
    adbd_script = _extract_adbd_heredoc()
    assert "# Continuous hardware serial shield" not in adbd_script
    assert "while true" not in adbd_script
    assert "pm disable com.riptlabs.mcb.service" in adbd_script

    rendered = tmp_path / "00-swonal-adbd.sh"
    rendered.write_text(adbd_script + "\n", encoding="utf-8")
    subprocess.run([SH, "-n", str(rendered)], check=True, timeout=15)


@needs_sh
def test_start_daemon_parses_cleanly():
    subprocess.run([SH, "-n", str(START_DAEMON_SH)], check=True, timeout=15)


@needs_sh
def test_start_daemon_migration_strips_legacy_loop_and_stops_running_watchdog(tmp_path):
    adbd_path = tmp_path / "00-swonal-adbd.sh"
    adbd_path.write_text(LEGACY_ADBD_SCRIPT, encoding="utf-8")
    adbd_path.chmod(0o700)

    # Simulate a running legacy 00-swonal-adbd.sh loop process with the exact target path in cmdline.
    fake_running = tmp_path / "fake-watchdog.sh"
    fake_running.write_text("#!/bin/sh\nwhile true; do sleep 60; done\n", encoding="utf-8")
    fake_running.chmod(0o700)

    # Launch a shell process whose argv[1] is adbd_path by running a harmless loop copy first, then
    # rewriting adbd_path to the legacy script content before running the migration snippet.
    sleeper_content = "#!/bin/sh\nwhile true; do sleep 60; done\n"
    adbd_path.write_text(sleeper_content, encoding="utf-8")
    proc = subprocess.Popen([SH, str(adbd_path)])
    try:
        # Give the shell a moment to start and then place the legacy script content on disk.
        time.sleep(0.1)
        adbd_path.write_text(LEGACY_ADBD_SCRIPT, encoding="utf-8")

        env = dict(os.environ, SWONAL_ADBD_BOOT_SCRIPT=str(adbd_path))
        result = subprocess.run(
            [SH, "-c", _extract_migration_snippet()],
            env=env,
            capture_output=True,
            text=True,
            check=False,
            timeout=15,
        )
        assert result.returncode == 0, result.stderr

        migrated = adbd_path.read_text(encoding="utf-8")
        assert "# Continuous hardware serial shield" not in migrated
        assert "while true" not in migrated
        assert "ip route add 224.0.0.0/4 dev wlan0 2>/dev/null || true" in migrated
        assert ") &" in migrated
        subprocess.run([SH, "-n", str(adbd_path)], check=True, timeout=15)
        assert stat.S_IMODE(adbd_path.stat().st_mode) == 0o700

        # The running legacy process should have been terminated by the migration.
        proc.wait(timeout=5)
        assert proc.returncode is not None
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=5)


@needs_sh
def test_start_daemon_migration_leaves_malformed_or_symlink_file_untouched(tmp_path):
    # 1. Missing matching `done` must leave the original file intact and clean up temp files.
    malformed = tmp_path / "malformed.sh"
    malformed_content = "#!/bin/sh\n(\n    # Continuous hardware serial shield\n    while true; do\n"
    malformed.write_text(malformed_content, encoding="utf-8")
    env = dict(os.environ, SWONAL_ADBD_BOOT_SCRIPT=str(malformed))
    result = subprocess.run([SH, "-c", _extract_migration_snippet()], env=env, timeout=15)
    assert result.returncode == 0
    assert malformed.read_text(encoding="utf-8") == malformed_content
    assert list(tmp_path.glob(".*.migrating.*")) == []

    # 2. Symlink must not be followed or modified.
    target = tmp_path / "real.sh"
    target.write_text(LEGACY_ADBD_SCRIPT, encoding="utf-8")
    link = tmp_path / "link.sh"
    link.symlink_to(target)
    env_link = dict(os.environ, SWONAL_ADBD_BOOT_SCRIPT=str(link))
    result_link = subprocess.run([SH, "-c", _extract_migration_snippet()], env=env_link, timeout=15)
    assert result_link.returncode == 0
    assert link.is_symlink()
    assert "# Continuous hardware serial shield" in target.read_text(encoding="utf-8")


@needs_sh
@pytest.mark.asyncio
async def test_stock_handoff_command_does_not_swallow_pm_enable_failure(tmp_path):
    fake_ctrl = MagicMock()
    fake_ctrl.open = MagicMock()
    fake_ctrl.handshake = AsyncMock(
        return_value=SimpleNamespace(board="501-0100_rev004", firmware="5.2.18.0")
    )
    fake_ctrl.bring_up = AsyncMock()
    fake_ctrl.disable_power = AsyncMock()
    fake_ctrl.close = AsyncMock()
    fake_ctrl.read_telemetry_frame = AsyncMock(return_value={})
    fake_ctrl.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")

    cfg = {
        "serial": {"port": "/dev/ttyACM0", "baudrate": 115200, "expected_firmware": "5.2.18.0"},
        "safety": {"minimum_resistance_lb": 5.0, "maximum_resistance_lb": 200.0},
        "daemon": {"firmware_record_path": str(tmp_path / "fw.json")},
    }
    bridge = MotorBridge(cfg, controller=fake_ctrl)
    bridge._controller = None
    bridge.state = "STOCK_MODE"
    ble = BLEHandleManager(cfg, lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://127.0.0.1:3000")

    mock_proc = MagicMock()
    mock_proc.returncode = 0
    mock_proc.communicate = AsyncMock(return_value=(b"ok", b""))

    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=mock_proc)) as sub_mock:
        res = await switcher.switch_to_stock()
        assert res["status"] == "success"
        stock_cmd = sub_mock.call_args.args[0]

    # Extract the inner command passed to `su -c '...'` and run it with a fake `pm` that fails
    # enabling com.riptlabs.mcb.service: the command must fail and NOT launch Stock Tonal.
    match = re.match(r"^su -c '(.*)'$", stock_cmd)
    assert match is not None, stock_cmd
    inner_cmd = match.group(1)

    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    marker = tmp_path / "launched"
    (bin_dir / "pm").write_text(
        "#!/bin/sh\n"
        'if [ "$1" = "enable" ] && [ "$2" = "com.riptlabs.mcb.service" ]; then exit 1; fi\n'
        "exit 0\n",
        encoding="utf-8",
    )
    (bin_dir / "pm").chmod(0o755)
    for tool in ("appops", "am", "monkey"):
        p = bin_dir / tool
        p.write_text(f"#!/bin/sh\necho {tool} >> '{marker}'\nexit 0\n", encoding="utf-8")
        p.chmod(0o755)

    env = dict(os.environ, PATH=f"{bin_dir}:{os.environ.get('PATH', '')}")
    run = subprocess.run([SH, "-c", inner_cmd], env=env, capture_output=True, text=True, timeout=15)
    assert run.returncode != 0
    assert not marker.exists(), "Stock Tonal must not be launched when pm enable mcb.service fails"


@needs_sh
@pytest.mark.asyncio
async def test_switch_to_custom_runs_mcb_disable_even_if_earlier_force_stop_fails_and_blocks_init_if_enabled(
    monkeypatch, tmp_path
):
    import src.mode_switcher as mode_switcher_mod

    fake_ctrl = MagicMock()
    fake_ctrl.open = MagicMock()
    fake_ctrl.close = AsyncMock()
    fake_ctrl.disable_power = AsyncMock()

    cfg = {
        "serial": {"port": "/dev/ttyACM0", "baudrate": 115200, "expected_firmware": "5.2.18.0"},
        "safety": {"minimum_resistance_lb": 5.0, "maximum_resistance_lb": 200.0},
        "daemon": {"firmware_record_path": str(tmp_path / "fw.json")},
    }
    bridge = MotorBridge(cfg, controller=fake_ctrl)
    bridge._controller = None
    bridge.state = "STOCK_MODE"
    bridge.initialize = AsyncMock()
    ble = BLEHandleManager(cfg, lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://127.0.0.1:3000")

    monkeypatch.setattr(mode_switcher_mod, "_motor_port_still_held", AsyncMock(return_value=None))

    fail_proc = MagicMock()
    fail_proc.returncode = 1
    fail_proc.communicate = AsyncMock(return_value=(b"", b""))
    ok_proc = MagicMock()
    ok_proc.returncode = 0
    ok_proc.communicate = AsyncMock(return_value=(b"", b""))

    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=fail_proc)) as sub_mock, patch(
        "asyncio.create_subprocess_exec", AsyncMock(return_value=ok_proc)
    ):
        res = await switcher.switch_to_custom()
        assert res["status"] == "error"
        assert "com.riptlabs.mcb.service" in res["message"]
        bridge.initialize.assert_not_awaited()
        teardown_cmd = sub_mock.call_args.args[0]

    # Run the extracted teardown command when EXIT_KIOSK fails: force-stop + pm disable of
    # com.riptlabs.mcb.service must STILL execute (no `&& ... || true;` short-circuit).
    match = re.match(r"^su -c '(.*)'$", teardown_cmd)
    assert match is not None, teardown_cmd
    inner_cmd = match.group(1)

    bin_dir = tmp_path / "bin2"
    bin_dir.mkdir()
    calls_log = tmp_path / "calls.log"
    (bin_dir / "am").write_text(
        "#!/bin/sh\n"
        f'echo "am $*" >> "{calls_log}"\n'
        'if [ "$1" = "broadcast" ]; then exit 1; fi\n'
        "exit 0\n",
        encoding="utf-8",
    )
    (bin_dir / "am").chmod(0o755)
    (bin_dir / "pm").write_text(
        "#!/bin/sh\n"
        f'echo "pm $*" >> "{calls_log}"\n'
        'if [ "$1" = "list" ]; then echo "package:com.example.other"; fi\n'
        "exit 0\n",
        encoding="utf-8",
    )
    (bin_dir / "pm").chmod(0o755)

    env = dict(os.environ, PATH=f"{bin_dir}:{os.environ.get('PATH', '')}")
    run = subprocess.run([SH, "-c", inner_cmd], env=env, capture_output=True, text=True, timeout=15)
    assert run.returncode == 0
    logged = calls_log.read_text(encoding="utf-8")
    assert "am force-stop com.riptlabs.mcb.service" in logged
    assert "pm disable com.riptlabs.mcb.service" in logged


def test_periodic_mcb_aux_frames_do_not_spam_info_log(caplog):
    import logging

    cfg = {
        "serial": {"port": "/dev/ttyACM0", "baudrate": 115200, "expected_firmware": "5.2.18.0"},
        "safety": {"minimum_resistance_lb": 5.0, "maximum_resistance_lb": 200.0},
    }
    bridge = MotorBridge(cfg)
    with caplog.at_level(logging.INFO, logger="tonal-daemon.motor"):
        for msg_type in (0x1022, 0x1023, 0x2004):
            frame = SimpleNamespace(message_type=msg_type, source=1, payload=bytes(24))
            bridge._on_swolectl_frame(frame)
    assert not any("MCB AUX FRAME" in r.getMessage() for r in caplog.records)
    # Non-periodic auxiliary frames still log for diagnostics.
    bridge._on_swolectl_frame(SimpleNamespace(message_type=0x1099, source=1, payload=b"\x01\x02"))
    assert any("MCB AUX FRAME type=0x1099" in r.getMessage() for r in caplog.records)


