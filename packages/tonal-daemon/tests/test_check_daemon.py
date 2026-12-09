"""Tests for check-daemon.sh, the start check the kiosk's in-app update runs on a new daemon tree.

The kiosk refuses an update whose daemon fails this check, so it must check what start-daemon.sh will
really run: the same environment, and imports that work for the current code.
"""

import os
import re
import shutil
import stat
import subprocess
import sys
from pathlib import Path

import pytest

DAEMON_DIR = Path(__file__).resolve().parents[1]
CHECK_DAEMON = DAEMON_DIR / "check-daemon.sh"
START_DAEMON = DAEMON_DIR / "start-daemon.sh"
SUPERVISOR = DAEMON_DIR / "supervise-daemon.sh"

SH = shutil.which("sh")
needs_sh = pytest.mark.skipif(SH is None, reason="no POSIX sh on this machine")


def _exports(script):
    return [
        line.strip()
        for line in script.read_text(encoding="utf-8").splitlines()
        if line.strip().startswith("export ")
    ]


def _check_code():
    match = re.search(r"^CHECK='([^']+)'$", CHECK_DAEMON.read_text(encoding="utf-8"), re.MULTILINE)
    assert match, "check-daemon.sh must define CHECK='...'"
    return match.group(1)


def test_check_uses_start_daemon_environment():
    start_exports = _exports(START_DAEMON)
    assert len(start_exports) == 5, start_exports
    check_exports = _exports(CHECK_DAEMON)
    assert check_exports == start_exports + ["export PYTHONDONTWRITEBYTECODE=1"]


def test_check_is_time_limited_with_or_without_timeout():
    text = CHECK_DAEMON.read_text(encoding="utf-8")
    assert re.search(r"^LIMIT=60$", text, re.MULTILINE)
    assert re.search(r"^KILL_AFTER=5$", text, re.MULTILINE)
    assert 'exec timeout -k "$KILL_AFTER" "$LIMIT" python3 -c "$CHECK"' in text
    assert re.search(r'^python3 -c "\$CHECK" &$', text, re.MULTILINE), "the fallback runs python under a watchdog"


def test_check_imports_what_the_daemon_needs():
    assert "python3 -m src.main" in START_DAEMON.read_text(encoding="utf-8")
    assert _check_code() == "import src.main, uvicorn; from swolectl import Controller, SafetyPolicy"


def test_check_imports_succeed_on_this_tree():
    env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
    result = subprocess.run(
        [sys.executable, "-c", _check_code()],
        cwd=str(DAEMON_DIR),
        env=env,
        capture_output=True,
        text=True,
        check=False,
        timeout=120,
    )
    assert result.returncode == 0, result.stderr


@needs_sh
def test_check_script_parses():
    subprocess.run([SH, "-n", str(CHECK_DAEMON)], check=True, timeout=30)


MAGISK_BUSYBOX = "/data/adb/magisk/busybox"


def _staged_tree(tmp_path, start_daemon_text, busybox=None, watchdog_limit=None):
    """A staged tree; with `busybox`, its check-daemon.sh uses that file as Magisk's BusyBox.

    With `watchdog_limit`, the check acts as if there were no timeout(1) and stops the import
    after that many seconds (SIGKILL 5 s later if needed).
    """
    tree = tmp_path / "tonal-daemon.new"
    tree.mkdir()
    check = CHECK_DAEMON.read_text(encoding="utf-8")
    if busybox is not None:
        assert check.count(MAGISK_BUSYBOX) == 1
        check = check.replace(MAGISK_BUSYBOX, str(busybox).replace("\\", "/"))
    if watchdog_limit is not None:
        for old, new in (
            ("command -v timeout ", "command -v no-such-timeout "),
            ("LIMIT=60\n", f"LIMIT={watchdog_limit}\n"),
        ):
            assert check.count(old) == 1, old
            check = check.replace(old, new)
    (tree / "check-daemon.sh").write_text(check, encoding="utf-8")
    shutil.copy(str(SUPERVISOR), str(tree / "supervise-daemon.sh"))
    (tree / "start-daemon.sh").write_text(start_daemon_text, encoding="utf-8")
    return tree


def _fake_python(tmp_path):
    """A python3 that records its arguments and environment instead of importing anything."""
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    record = tmp_path / "python3.args"
    fake = bin_dir / "python3"
    fake.write_text(
        "#!/bin/sh\n"
        'printf "%s\\n" "$@" > "$FAKE_RECORD"\n'
        'printf "%s\\n" "$PYTHONHOME" "$PREFIX" "$PYTHONDONTWRITEBYTECODE" "$(pwd)" >> "$FAKE_RECORD"\n',
        encoding="utf-8",
    )
    _make_executable(fake)
    return bin_dir, record


def _make_executable(path):
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _fake_busybox(tmp_path, rejects):
    """A BusyBox whose `sh -n` records each script it is given and rejects the one named `rejects`."""
    busybox = tmp_path / "busybox"
    record = tmp_path / "busybox.args"
    busybox.write_text(
        "#!/bin/sh\n"
        'printf "%s\\n" "$*" >> "' + str(record).replace("\\", "/") + '"\n'
        '[ "$1" = sh ] && [ "$2" = -n ] || exit 3\n'
        '[ "$3" != "' + rejects + '" ] || { echo "busybox: syntax error" >&2; exit 2; }\n',
        encoding="utf-8",
    )
    _make_executable(busybox)
    return busybox, record


def _run_check(tree, bin_dir, record, cwd):
    env = dict(os.environ, FAKE_RECORD=str(record))
    env["PATH"] = str(bin_dir) + os.pathsep + env.get("PATH", "")
    return subprocess.run(
        [SH, "check-daemon.sh" if cwd == tree else str(tree / "check-daemon.sh")],
        cwd=str(cwd),
        env=env,
        capture_output=True,
        text=True,
        check=False,
        timeout=60,
    )


@needs_sh
def test_check_runs_python_from_its_own_tree_with_start_daemon_environment(tmp_path):
    tree = _staged_tree(tmp_path, START_DAEMON.read_text(encoding="utf-8"))
    bin_dir, record = _fake_python(tmp_path)

    # Called by path from elsewhere: it still checks its own tree.
    result = _run_check(tree, bin_dir, record, cwd=tmp_path)

    assert result.returncode == 0, result.stderr
    lines = record.read_text(encoding="utf-8").splitlines()
    assert lines[:2] == ["-c", _check_code()]
    assert lines[2:5] == [
        "/data/data/com.termux/files/usr",
        "/data/data/com.termux/files/usr",
        "1",
    ]
    assert lines[5].rstrip("/").endswith("/tonal-daemon.new"), lines[5]


@needs_sh
def test_check_refuses_a_boot_script_that_does_not_parse(tmp_path):
    tree = _staged_tree(tmp_path, "#!/system/bin/sh\nif then\n")
    bin_dir, record = _fake_python(tmp_path)

    result = _run_check(tree, bin_dir, record, cwd=tree)

    assert result.returncode == 1
    assert result.stderr.strip().splitlines()[-1] == "start-daemon.sh: shell syntax check failed"
    assert not record.exists(), "python is not started when a script does not parse"


@needs_sh
def test_check_also_parses_the_scripts_with_magisk_busybox(tmp_path):
    busybox, busybox_record = _fake_busybox(tmp_path, rejects="none")
    tree = _staged_tree(tmp_path, START_DAEMON.read_text(encoding="utf-8"), busybox=busybox)
    bin_dir, record = _fake_python(tmp_path)

    result = _run_check(tree, bin_dir, record, cwd=tree)

    assert result.returncode == 0, result.stderr
    assert busybox_record.read_text(encoding="utf-8").splitlines() == [
        "sh -n start-daemon.sh",
        "sh -n supervise-daemon.sh",
    ]
    assert record.exists()


@needs_sh
def test_check_refuses_a_boot_script_that_magisk_busybox_cannot_parse(tmp_path):
    busybox, _ = _fake_busybox(tmp_path, rejects="start-daemon.sh")
    tree = _staged_tree(tmp_path, START_DAEMON.read_text(encoding="utf-8"), busybox=busybox)
    bin_dir, record = _fake_python(tmp_path)

    result = _run_check(tree, bin_dir, record, cwd=tree)

    assert result.returncode == 1
    assert result.stderr.strip().splitlines()[-1] == "start-daemon.sh: shell syntax check failed (Magisk BusyBox sh)"
    assert not record.exists(), "python is not started when a script does not parse"


def _hung_python(tmp_path):
    """A python3 that never finishes on its own, but ends on SIGTERM like Python does."""
    bin_dir = tmp_path / "hung-bin"
    bin_dir.mkdir()
    fake = bin_dir / "python3"
    fake.write_text("#!/bin/sh\nwhile :; do sleep 1; done\n", encoding="utf-8")
    _make_executable(fake)
    return bin_dir


@needs_sh
def test_check_without_timeout_stops_a_hung_import_like_timeout_does(tmp_path):
    tree = _staged_tree(tmp_path, START_DAEMON.read_text(encoding="utf-8"), watchdog_limit=1)
    bin_dir = _hung_python(tmp_path)

    # _run_check gives up after 60 s, so only the watchdog can end this check in time.
    result = _run_check(tree, bin_dir, tmp_path / "unused.args", cwd=tree)

    assert result.returncode == 124, result.stderr


@needs_sh
def test_check_without_timeout_returns_as_soon_as_the_import_ends(tmp_path):
    tree = _staged_tree(tmp_path, START_DAEMON.read_text(encoding="utf-8"), watchdog_limit=600)
    bin_dir, record = _fake_python(tmp_path)

    # _run_check gives up after 60 s, so waiting for the watchdog would fail this test.
    result = _run_check(tree, bin_dir, record, cwd=tree)

    assert result.returncode == 0, result.stderr
    assert record.read_text(encoding="utf-8").splitlines()[:2] == ["-c", _check_code()]
