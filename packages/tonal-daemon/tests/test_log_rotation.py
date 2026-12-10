"""Tests for src/log_rotation.py: the daemon rotates its own logs by rename.

All deterministic: each test calls a rotation directly (no thread timing) on descriptors and files of
its own, except one that runs a real child process with its stdout and stderr on a log, as the
supervisor starts the daemon.
"""

import io
import logging
import os
import subprocess
import sys
import textwrap
import threading
from pathlib import Path

import pytest

from src import log_rotation
from src.librespot_bridge import LibrespotBridge
from src.log_rotation import (
    LogRotator,
    rotate_open_file,
    rotate_stdio_log,
    rotated_path,
)

# Renaming a file that is open, umask and mode bits, and inheritable descriptors are POSIX behaviour (the daemon runs on
# Linux).
pytestmark = pytest.mark.skipif(os.name == "nt", reason="POSIX file semantics")

DAEMON_DIR = Path(__file__).resolve().parents[1]
CAP = 1000


@pytest.fixture
def log_fds(tmp_path):
    """A log at CAP bytes and two descriptors on it sharing one append-mode open, like `>> LOG 2>&1`."""
    log = tmp_path / "daemon.log"
    log.write_bytes(b"x" * (CAP - 1) + b"\n")
    out = os.open(str(log), os.O_WRONLY | os.O_APPEND)
    err = os.dup(out)
    yield log, out, err
    for fd in (out, err):
        try:
            os.close(fd)
        except OSError:
            pass


def _ino(fd_or_path):
    st = os.fstat(fd_or_path) if isinstance(fd_or_path, int) else os.stat(fd_or_path)
    return st.st_dev, st.st_ino


def test_a_log_at_its_cap_is_renamed_and_both_descriptors_move_to_a_new_one(log_fds):
    log, out, err = log_fds
    old = _ino(log)

    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True

    assert _ino(rotated_path(str(log))) == old, "renamed, not copied"
    assert Path(rotated_path(str(log))).read_bytes() == b"x" * (CAP - 1) + b"\n"
    assert _ino(out) == _ino(log) == _ino(err) != old
    os.write(out, b"out\n")
    os.write(err, b"err\n")
    assert log.read_bytes() == b"out\nerr\n"


def test_a_log_below_its_cap_is_left_alone(log_fds):
    log, out, err = log_fds
    old = _ino(log)

    assert rotate_stdio_log(str(log), CAP + 1, fds=(out, err), streams=[]) is False

    assert not Path(rotated_path(str(log))).exists()
    assert _ino(out) == _ino(err) == _ino(log) == old


def test_nothing_happens_when_the_path_is_no_longer_the_file_on_stderr(log_fds, tmp_path):
    # Replaced or rotated by something else, or a daemon run from a terminal: not this process's log.
    log, out, err = log_fds
    os.replace(str(log), str(tmp_path / "elsewhere"))
    log.write_bytes(b"y" * (2 * CAP))

    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is False

    assert not Path(rotated_path(str(log))).exists()
    assert log.read_bytes() == b"y" * (2 * CAP)
    assert _ino(err) == _ino(tmp_path / "elsewhere")


def test_a_stream_that_is_not_on_the_log_is_not_flushed(log_fds):
    # A stdout on a stalled pipe would block the flush while every handler's lock is held.
    log, out, err = log_fds

    class Stalled:
        flushed = False

        def fileno(self):
            return 99999

        def flush(self):
            Stalled.flushed = True

    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[Stalled()]) is True
    assert not Stalled.flushed


def test_only_the_descriptors_on_the_log_are_moved(log_fds, tmp_path):
    log, _out, err = log_fds
    other = tmp_path / "terminal"
    other_fd = os.open(str(other), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
    try:
        assert rotate_stdio_log(str(log), CAP, fds=(other_fd, err), streams=[]) is True
        assert _ino(other_fd) == _ino(other)
        assert _ino(err) == _ino(log)
    finally:
        os.close(other_fd)


def test_what_a_stream_buffered_before_the_swap_goes_to_the_old_file(log_fds):
    # A buffered stream on one of the moved descriptors, as sys.stderr is on fd 2: unflushed, its text would land in the
    # new file after the swap.
    log, out, err = log_fds
    stream = os.fdopen(err, "w", buffering=8192, closefd=False)
    try:
        stream.write("buffered before\n")
        assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[stream]) is True
        stream.write("after\n")
    finally:
        stream.close()
    assert Path(rotated_path(str(log))).read_text().endswith("x\nbuffered before\n")
    assert log.read_text() == "after\n"


def test_every_logging_handler_is_locked_during_the_swap_and_released_after(log_fds, monkeypatch):
    log, out, err = log_fds
    handler = logging.StreamHandler(io.StringIO())
    victim = logging.getLogger("test-log-rotation-locks")
    victim.addHandler(handler)
    seen = []
    real_replace = os.replace

    def checking_replace(src, dst):
        # Another thread can't take the lock while the descriptors move: no record is split across the two files.
        result = []
        t = threading.Thread(target=lambda: result.append(handler.lock.acquire(blocking=False)))
        t.start()
        t.join()
        if result[0]:
            handler.lock.release()
        seen.append(result[0])
        return real_replace(src, dst)

    monkeypatch.setattr(log_rotation.os, "replace", checking_replace)
    try:
        assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True
        assert seen == [False]
        assert handler.lock.acquire(blocking=False), "released after the swap"
        handler.lock.release()
    finally:
        victim.removeHandler(handler)


def test_the_new_file_is_opened_close_on_exec_with_the_shells_mode_and_closed_after(log_fds, monkeypatch):
    log, out, err = log_fds
    opened = []
    real_open = os.open

    def recording_open(path, flags, mode=0o777):
        fd = real_open(path, flags, mode)
        opened.append((fd, flags, mode, os.get_inheritable(fd)))
        return fd

    monkeypatch.setattr(log_rotation.os, "open", recording_open)
    old_umask = os.umask(0)
    os.umask(old_umask)
    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True

    [(fd, flags, mode, inheritable)] = opened
    assert flags & (os.O_WRONLY | os.O_APPEND | os.O_CREAT) == os.O_WRONLY | os.O_APPEND | os.O_CREAT
    assert mode == 0o666
    assert not inheritable, "a child started meanwhile must not inherit it"
    with pytest.raises(OSError):
        os.fstat(fd)
    assert os.stat(log).st_mode & 0o777 == 0o666 & ~old_umask


def test_a_new_file_that_cannot_be_opened_puts_the_old_one_back(log_fds, monkeypatch):
    log, out, err = log_fds
    old = _ino(log)

    def failing_open(path, flags, mode=0o777):
        raise PermissionError(13, "denied", path)

    monkeypatch.setattr(log_rotation.os, "open", failing_open)
    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert _ino(log) == old == _ino(err) == _ino(out)
    assert not Path(rotated_path(str(log))).exists()


def test_a_failing_rotation_is_logged_once_and_never_raises(monkeypatch, caplog):
    calls = []

    def failing(path, cap):
        calls.append(path)
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(log_rotation, "rotate_stdio_log", failing)
    rotator = LogRotator("/nowhere/daemon.log", CAP, 30.0)
    with caplog.at_level(logging.WARNING, logger="tonal-daemon.logs"):
        assert rotator.check_once() is False
        assert rotator.check_once() is False
    assert len(calls) == 2
    assert [r.getMessage() for r in caplog.records].count(
        "Could not rotate /nowhere/daemon.log (it may grow past 1000 bytes until this works): [Errno 28] No space left on device"
    ) == 1

    # Once it works again, a later failure is logged again.
    monkeypatch.setattr(log_rotation, "rotate_stdio_log", lambda path, cap: True)
    caplog.clear()
    with caplog.at_level(logging.INFO, logger="tonal-daemon.logs"):
        assert rotator.check_once() is True
    monkeypatch.setattr(log_rotation, "rotate_stdio_log", failing)
    with caplog.at_level(logging.WARNING, logger="tonal-daemon.logs"):
        rotator.check_once()
    assert sum("Could not rotate" in r.getMessage() for r in caplog.records) == 1


def test_start_never_raises_and_leaves_a_log_that_is_not_stderr_alone(tmp_path, monkeypatch):
    log = tmp_path / "daemon.log"
    log.write_bytes(b"z" * 5000)
    monkeypatch.setenv("SWONAL_DAEMON_LOG", str(log))
    monkeypatch.setenv("SWONAL_LOG_ROTATE_BYTES", "1024")
    monkeypatch.setenv("SWONAL_LOG_ROTATE_INTERVAL", "3600")
    rotator = log_rotation.start_log_rotation()
    try:
        assert rotator is not None and rotator.daemon and rotator.is_alive()
        assert (rotator.path, rotator.cap, rotator.every) == (str(log), 1024, 3600.0)
        assert not Path(rotated_path(str(log))).exists()
    finally:
        rotator.stop()
        rotator.join(timeout=5)

    monkeypatch.setattr(log_rotation, "LogRotator", lambda *a: (_ for _ in ()).throw(RuntimeError("boom")))
    assert log_rotation.start_log_rotation() is None


@pytest.mark.parametrize(
    "raw, cap, every",
    [
        ("", 2621440, 30.0),
        ("abc", 2621440, 30.0),
        ("nan", 2621440, 30.0),
        ("-5", 2621440, 30.0),
        ("0.5", 2621440, 30.0),
        ("inf", 2621440, 30.0),
        ("-inf", 2621440, 30.0),
        ("1e999", 2621440, 30.0),
        ("100", 2621440, 100.0),
        ("4096", 4096, 4096.0),
    ],
)
def test_the_cap_and_interval_come_from_the_environment_within_safe_bounds(monkeypatch, raw, cap, every):
    monkeypatch.setenv("SWONAL_LOG_ROTATE_BYTES", raw)
    monkeypatch.setenv("SWONAL_LOG_ROTATE_INTERVAL", raw)
    assert log_rotation.max_bytes() == cap
    assert log_rotation.interval() == every


def test_defaults_without_the_environment(monkeypatch):
    for name in ("SWONAL_LOG_ROTATE_BYTES", "SWONAL_LOG_ROTATE_INTERVAL", "SWONAL_DAEMON_LOG"):
        monkeypatch.delenv(name, raising=False)
    assert log_rotation.max_bytes() == 2621440
    assert log_rotation.interval() == 30.0
    assert log_rotation.daemon_log_path() == "/data/swonal/daemon.log"


def test_the_daemon_starts_rotating_before_it_serves():
    source = (DAEMON_DIR / "src" / "main.py").read_text()
    entry = source[source.index("def entry_point"):]
    assert entry.index("start_log_rotation()") < entry.index("uvicorn.run(")


def test_a_real_process_keeps_writing_every_line_into_the_new_log(tmp_path):
    # As the supervisor starts it: stdout and stderr on one append-mode open of the log.
    log = tmp_path / "daemon.log"
    script = textwrap.dedent(
        """
        import logging, os, sys
        sys.path.insert(0, sys.argv[2])
        from src.log_rotation import rotate_stdio_log
        logging.basicConfig(level=logging.INFO, format="%(message)s")
        log = sys.argv[1]
        n = 0
        while os.path.getsize(log) < 2000:
            n += 1
            logging.info("before %d", n)
        print("stdout buffered before")  # block-buffered: a file, not a terminal
        assert rotate_stdio_log(log, 2000)
        print("stdout after", flush=True)
        logging.info("stderr after")
        os.system("echo child after")
        """
    )
    with open(log, "ab") as f:
        subprocess.run(
            [sys.executable, "-c", script, str(log), str(DAEMON_DIR)],
            stdout=f, stderr=subprocess.STDOUT, check=True, timeout=60,
        )
    old = Path(rotated_path(str(log))).read_text()
    new = log.read_text()
    assert "stdout buffered before\n" in old and "before 1\n" in old
    assert new == "stdout after\nstderr after\nchild after\n"


def test_rotate_open_file_renames_and_reopens(tmp_path):
    path = tmp_path / "swonal-librespot.log"
    f = open(path, "a")  # noqa: SIM115 - the rotation closes it
    f.write("old\n")
    f.flush()
    new = rotate_open_file(f, str(path))
    try:
        assert f.closed
        assert Path(rotated_path(str(path))).read_text() == "old\n"
        new.write("new\n")
        new.flush()
        assert path.read_text() == "new\n"
    finally:
        new.close()


def test_rotate_open_file_returns_none_when_no_file_can_be_opened(tmp_path, monkeypatch, caplog):
    path = tmp_path / "swonal-librespot.log"
    f = open(path, "a")  # noqa: SIM115 - the rotation closes it
    f.write("old\n")

    def failing_open(*args, **kwargs):
        raise OSError(28, "No space left on device")

    # rotate_open_file's own `open` (the module global shadows the builtin).
    monkeypatch.setattr(log_rotation, "open", failing_open, raising=False)
    with caplog.at_level(logging.WARNING, logger="tonal-daemon.logs"):
        assert rotate_open_file(f, str(path)) is None
    assert f.closed
    assert Path(rotated_path(str(path))).read_text() == "old\n"
    assert any("is no longer written" in r.getMessage() for r in caplog.records)


def test_a_failed_rename_goes_on_writing_the_same_log(tmp_path, monkeypatch):
    path = tmp_path / "swonal-librespot.log"
    f = open(path, "a")  # noqa: SIM115 - the rotation closes it
    f.write("old\n")

    def failing_replace(src, dst):
        raise PermissionError(13, "denied", src)

    monkeypatch.setattr(log_rotation.os, "replace", failing_replace)
    new = rotate_open_file(f, str(path))
    try:
        new.write("new\n")
        new.flush()
        assert path.read_text() == "old\nnew\n"
    finally:
        new.close()


def test_librespots_log_is_rotated_where_it_is_written(tmp_path):
    path = tmp_path / "swonal-librespot.log"
    bridge = LibrespotBridge(log_path=str(path), mock_mode=True)
    bridge.log_max_bytes = 100
    f = open(path, "a")  # noqa: SIM115 - the bridge replaces it as it rotates
    lines = [f"librespot line {i:03d}" for i in range(30)]
    for line in lines:
        f = bridge._write_log_line(f, line)
        assert f is not None and not f.closed
    f.close()

    assert path.stat().st_size < 100
    assert Path(rotated_path(str(path))).stat().st_size >= 100
    # Every line in order across the last two files, none split.
    kept = (Path(rotated_path(str(path))).read_text() + path.read_text()).splitlines()
    assert kept == lines[-len(kept):]
    assert len(kept) > 5


class _Clock:
    """A monotonic clock the test moves by hand."""

    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now


def _bridge_with_failing_renames(tmp_path, monkeypatch, fail_times):
    """A bridge with a 100-byte cap and a hand-moved clock, whose first `fail_times` renames fail (then real ones)."""
    path = tmp_path / "swonal-librespot.log"
    bridge = LibrespotBridge(log_path=str(path), mock_mode=True)
    bridge.log_max_bytes = 100
    bridge.log_rotation_retry_after = 30.0
    bridge._clock = _Clock()
    renames = []
    real_replace = os.replace

    def flaky_replace(src, dst):
        renames.append(src)
        if len(renames) <= fail_times:
            raise PermissionError(13, "denied", src)
        return real_replace(src, dst)

    monkeypatch.setattr(log_rotation.os, "replace", flaky_replace)
    return path, bridge, renames


def _write(bridge, f, lines):
    for line in lines:
        f = bridge._write_log_line(f, line)
    return f


def test_librespots_log_that_cannot_be_renamed_is_retried_after_a_cooldown_and_warned_once(
    tmp_path, monkeypatch, caplog
):
    path, bridge, renames = _bridge_with_failing_renames(tmp_path, monkeypatch, fail_times=10**6)
    f = open(path, "a")  # noqa: SIM115 - the bridge replaces it as it rotates
    lines = [f"librespot line {i:03d}" for i in range(60)]
    with caplog.at_level(logging.WARNING):
        f = _write(bridge, f, lines[:20])
        assert len(renames) == 1, "not retried on every line"
        bridge._clock.now += 29.9
        f = _write(bridge, f, lines[20:40])
        assert len(renames) == 1, "not retried before the cooldown"
        bridge._clock.now += 0.1
        f = _write(bridge, f, lines[40:60])
    f.close()

    assert len(renames) == 2, "retried once the cooldown is over"
    # One failure streak, warned about when it starts: the failed rename, then "trying again after 30 s".
    warnings = [r.getMessage() for r in caplog.records if r.levelno == logging.WARNING]
    assert len(warnings) == 2, warnings
    assert warnings[1] == f"{path} could not be rotated; trying again after 30 s"
    assert path.read_text().splitlines() == lines


def test_librespots_rotation_resumes_once_a_failed_rename_works_again(tmp_path, monkeypatch, caplog):
    # A transient failure: the next try, after the cooldown, rotates, and the log stays bounded from then on.
    path, bridge, renames = _bridge_with_failing_renames(tmp_path, monkeypatch, fail_times=1)
    f = open(path, "a")  # noqa: SIM115 - the bridge replaces it as it rotates
    lines = [f"librespot line {i:03d}" for i in range(40)]
    with caplog.at_level(logging.INFO):
        f = _write(bridge, f, lines[:10])
        assert len(renames) == 1
        bridge._clock.now += 30.0
        f = _write(bridge, f, lines[10:40])
    f.close()

    assert len(renames) >= 2
    assert path.stat().st_size < 100
    assert Path(rotated_path(str(path))).stat().st_size >= 100
    kept = (Path(rotated_path(str(path))).read_text() + path.read_text()).splitlines()
    assert kept == lines[-len(kept):]
    assert f"{path} rotated again" in [r.getMessage() for r in caplog.records]
    # The streak is over.
    assert not bridge._log_rotation_failing


def test_a_failed_rename_of_a_log_cut_meanwhile_is_not_taken_for_a_rotation(tmp_path, monkeypatch, caplog):
    # Whether a rename worked is judged by the file, not by its size: a retry whose rename fails while something else
    # has cut the log below the cap is still a failure, not "rotated again".
    path, bridge, renames = _bridge_with_failing_renames(tmp_path, monkeypatch, fail_times=10**6)
    failing_replace = log_rotation.os.replace

    def cut_then_fail(src, dst):
        if len(renames) == 1:
            with open(src, "w"):
                pass
        return failing_replace(src, dst)

    monkeypatch.setattr(log_rotation.os, "replace", cut_then_fail)
    f = open(path, "a")  # noqa: SIM115 - the bridge replaces it as it rotates
    with caplog.at_level(logging.INFO):
        f = _write(bridge, f, [f"librespot line {i:03d}" for i in range(10)])
        bridge._clock.now += 30.0
        f = _write(bridge, f, [f"librespot line {i:03d}" for i in range(10, 20)])
    f.close()

    assert len(renames) == 2
    assert not Path(rotated_path(str(path))).exists()
    assert bridge._log_rotation_failing
    assert f"{path} rotated again" not in [r.getMessage() for r in caplog.records]


def test_librespots_cap_comes_from_the_environment(monkeypatch):
    monkeypatch.setenv("SWONAL_LOG_ROTATE_BYTES", "4096")
    assert LibrespotBridge(mock_mode=True).log_max_bytes == 4096
