"""Tests for src/log_rotation.py: the daemon rotates daemon.log itself, by rename.

All deterministic: each test calls a rotation directly (no thread timing) on descriptors and files of
its own, except one that runs a real child process with its stdout and stderr on a log, as the
supervisor starts the daemon.
"""

import functools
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
from src.log_rotation import (
    LogRotator,
    reattach_stdio_log,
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


def test_without_hard_links_the_log_is_renamed(log_fds, monkeypatch):
    """Termux's Python on the Tonal has no os.link."""
    monkeypatch.delattr(log_rotation.os, "link", raising=False)
    log, out, err = log_fds
    old = _ino(log)
    Path(rotated_path(str(log))).write_bytes(b"older\n")

    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True

    assert _ino(rotated_path(str(log))) == old
    assert _ino(out) == _ino(log) == _ino(err) != old
    assert sorted(p.name for p in log.parent.iterdir()) == ["daemon.log", "daemon.log.1"]


def test_without_hard_links_a_failed_rename_puts_both_logs_back(log_fds, monkeypatch):
    monkeypatch.delattr(log_rotation.os, "link", raising=False)
    log, out, err = log_fds
    old = _ino(log)
    Path(rotated_path(str(log))).write_bytes(b"older\n")
    real_replace = os.replace

    def replace(src, dst):
        if src == log_rotation.replacement_path(str(log)):
            raise OSError("no")
        real_replace(src, dst)

    monkeypatch.setattr(log_rotation.os, "replace", replace)
    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert _ino(log) == _ino(err) == old
    assert Path(rotated_path(str(log))).read_bytes() == b"older\n"
    assert sorted(p.name for p in log.parent.iterdir()) == ["daemon.log", "daemon.log.1"]


def test_without_hard_links_the_log_in_use_is_never_replaced(log_fds, monkeypatch):
    """Neither the new log nor the old one can take the path: LOG.1 is then the log the daemon writes to."""
    monkeypatch.delattr(log_rotation.os, "link", raising=False)
    log, out, err = log_fds
    old = _ino(log)
    Path(rotated_path(str(log))).write_bytes(b"older\n")
    real_replace = os.replace

    def replace(src, dst):
        if dst == str(log):
            raise OSError("no")
        real_replace(src, dst)

    monkeypatch.setattr(log_rotation.os, "replace", replace)
    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert _ino(rotated_path(str(log))) == _ino(err) == old
    assert Path(log_rotation.previous_path(str(log))).read_bytes() == b"older\n"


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


def _lock_free_in_another_thread(handler):
    """Whether another thread can take `handler`'s lock now (its RLock is reentrant, so this thread can't tell)."""
    result = []

    def probe():
        got = handler.lock.acquire(blocking=False)
        if got:
            handler.lock.release()
        result.append(got)

    t = threading.Thread(target=probe)
    t.start()
    t.join()
    return result[0]


def _record_lock_state(monkeypatch, handler, names):
    """Patch each of `names` in log_rotation.os to record (name, whether another thread could take `handler`'s lock)."""
    seen = []

    def wrap(name, real):
        def checking(*args, **kwargs):
            seen.append((name, _lock_free_in_another_thread(handler)))
            return real(*args, **kwargs)
        return checking

    for name in names:
        monkeypatch.setattr(log_rotation.os, name, wrap(name, getattr(os, name)))
    return seen


def test_only_the_switch_holds_the_logging_handlers_locks_not_the_file_operations(log_fds, monkeypatch):
    # The heartbeat watchdog logs its warning before it sends WEIGHT OFF: a rotation must not hold that up while the
    # filesystem creates, links, renames or removes files. Only the dup2s hold every handler's lock, so no record is
    # split across the two files.
    log, out, err = log_fds
    Path(log_rotation.previous_path(str(log))).write_bytes(b"left by a killed rotation\n")
    Path(rotated_path(str(log))).write_bytes(b"the previous backup\n")
    handler = logging.StreamHandler(io.StringIO())
    victim = logging.getLogger("test-log-rotation-locks")
    victim.addHandler(handler)
    seen = _record_lock_state(monkeypatch, handler, ["open", "link", "replace", "unlink", "dup2"])

    class FlushProbe:  # a buffered stream on stderr, as sys.stderr is
        def fileno(self):
            return err

        def flush(self):
            seen.append(("flush", _lock_free_in_another_thread(handler)))

    try:
        assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[FlushProbe()]) is True
        assert _lock_free_in_another_thread(handler), "released after the switch"
    finally:
        victim.removeHandler(handler)

    names = [name for name, _ in seen]
    start = names.index("flush")
    assert names[start:start + 3] == ["flush", "dup2", "dup2"], names
    assert {"open", "link", "replace"} <= set(names[:start]) and names[start + 3:] == ["unlink"], names
    assert not any(free for _, free in seen[start:start + 3]), seen
    assert all(free for _, free in seen[:start] + seen[start + 3:]), seen
    assert not Path(log_rotation.previous_path(str(log))).exists()


def test_a_record_logged_while_the_files_move_goes_to_the_old_file_whole(log_fds, monkeypatch):
    # Another thread logs while the rotation renames: it isn't held up, and its record lands in the old file (LOG.1).
    log, out, err = log_fds
    handler = logging.StreamHandler(os.fdopen(os.dup(err), "w", buffering=1))
    victim = logging.getLogger("test-log-rotation-meanwhile")
    victim.addHandler(handler)
    victim.propagate = False
    real_replace = os.replace

    def logging_replace(src, dst):
        if src.endswith(".new"):
            t = threading.Thread(target=victim.warning, args=("Heartbeat missed meanwhile",))
            t.start()
            t.join(timeout=5)
            assert not t.is_alive(), "the record waited on the rotation"
        return real_replace(src, dst)

    monkeypatch.setattr(log_rotation.os, "replace", logging_replace)
    try:
        assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True
    finally:
        victim.removeHandler(handler)
        victim.propagate = True
        handler.close()
    assert Path(rotated_path(str(log))).read_text().endswith("x\nHeartbeat missed meanwhile\n")
    assert log.read_bytes() == b""


def test_no_file_is_touched_if_stderr_is_not_on_the_log_by_the_time_the_files_would_move(log_fds, tmp_path):
    # rotate_stdio_log checked stderr first; if it was moved before the helper's own check, nothing is created.
    log, out, err = log_fds
    other = tmp_path / "elsewhere.log"
    fd = os.open(str(other), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o644)
    os.dup2(fd, err)
    os.close(fd)

    assert log_rotation._move_stdio_to_new_file(str(log), str(log), (out, err), [], rename=True) is False

    assert sorted(p.name for p in tmp_path.iterdir()) == ["daemon.log", "elsewhere.log"]
    assert _ino(out) == _ino(log)


def test_a_rotation_moves_nothing_if_stderr_moved_before_the_locks_were_taken(log_fds, monkeypatch, tmp_path):
    # The check under the locks: between the first check and the locks, stderr was put on another file. The new log is
    # already in place by then (the renames run before the locks); the fds are left where they are and LOG.1.prev kept.
    log, out, err = log_fds
    old = _ino(log)
    previous = Path(log_rotation.previous_path(str(log)))
    Path(rotated_path(str(log))).write_bytes(b"the previous backup\n")
    other = tmp_path / "elsewhere.log"

    class MovingHandler:
        def acquire(self):
            fd = os.open(str(other), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o644)
            os.dup2(fd, err)
            os.close(fd)

        def release(self):
            pass

    monkeypatch.setattr(log_rotation, "_all_handlers", lambda: [MovingHandler()])
    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is False

    assert _ino(out) == old == _ino(rotated_path(str(log))), "nothing moved: stdout still on the old file, now LOG.1"
    assert _ino(err) == _ino(other)
    assert log.read_bytes() == b""
    assert previous.read_bytes() == b"the previous backup\n", "kept: no rotation completed"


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


def test_a_new_file_that_cannot_be_created_moves_nothing(log_fds, monkeypatch):
    log, out, err = log_fds
    old = _ino(log)
    moves = []

    def failing_open(path, flags, mode=0o777):
        raise PermissionError(13, "denied", path)

    monkeypatch.setattr(log_rotation.os, "open", failing_open)
    monkeypatch.setattr(log_rotation.os, "replace", lambda src, dst: moves.append(src))
    monkeypatch.setattr(log_rotation.os, "link", lambda src, dst: moves.append(src))
    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert moves == [], "created first: nothing linked or renamed when it can't be"
    assert _ino(log) == old == _ino(err) == _ino(out)
    assert not Path(rotated_path(str(log))).exists()


def test_a_new_file_that_cannot_be_created_keeps_the_log_and_the_previous_backup(log_fds, monkeypatch):
    # Both daemon.log and daemon.log.1 present: a rotation whose new file can't be created loses neither.
    log, out, err = log_fds
    backup = Path(rotated_path(str(log)))
    backup.write_bytes(b"the previous backup\n")
    log_bytes = log.read_bytes()

    def failing_open(path, flags, mode=0o777):
        raise OSError(28, "No space left on device", path)

    monkeypatch.setattr(log_rotation.os, "open", failing_open)
    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert backup.read_bytes() == b"the previous backup\n"
    assert log.read_bytes() == log_bytes
    assert _ino(err) == _ino(out) == _ino(log)


def _assert_no_leftovers(log):
    for leftover in (log_rotation.replacement_path(str(log)), log_rotation.previous_path(str(log)),
                     rotated_path(str(log)) + ".tmp"):
        assert not os.path.lexists(leftover), leftover


def test_a_new_file_that_cannot_take_the_logs_place_leaves_the_log_where_it_was(log_fds, monkeypatch):
    # No previous LOG.1: the link made as LOG.1 is dropped, and the log never moved.
    log, out, err = log_fds
    old = _ino(log)
    log_bytes = log.read_bytes()
    calls = _failing_replace(monkeypatch, lambda call: call == ("daemon.log.new", "daemon.log"))

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert calls == [("daemon.log.1.tmp", "daemon.log.1"), ("daemon.log.new", "daemon.log")]
    assert _ino(log) == old == _ino(err) == _ino(out)
    assert log.read_bytes() == log_bytes
    assert not Path(rotated_path(str(log))).exists(), "the link made as LOG.1 dropped"
    _assert_no_leftovers(log)


def test_a_failed_link_into_place_removes_the_new_file(log_fds, monkeypatch):
    log, out, err = log_fds
    old = _ino(log)

    def failing_replace(src, dst):
        raise PermissionError(13, "denied", src)

    monkeypatch.setattr(log_rotation.os, "replace", failing_replace)
    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert _ino(log) == old == _ino(err)
    assert not Path(rotated_path(str(log))).exists()
    _assert_no_leftovers(log)


def test_a_filesystem_without_hard_links_moves_nothing(log_fds, monkeypatch):
    log, out, err = log_fds
    backup = _with_a_previous_backup(log)
    old = _ino(log)

    def no_links(src, dst):
        raise PermissionError(1, "Operation not permitted", src)

    monkeypatch.setattr(log_rotation.os, "link", no_links)
    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert _ino(log) == old == _ino(err) == _ino(out)
    assert backup.read_bytes() == b"the previous backup\n"
    _assert_no_leftovers(log)


def test_a_new_file_path_that_is_a_symlink_is_not_followed(log_fds, tmp_path):
    # The daemon runs as root: a LOG.new planted as a symlink must not truncate (or become) its target.
    log, out, err = log_fds
    target = tmp_path / "precious"
    target.write_bytes(b"not a log\n")
    os.symlink(str(target), log_rotation.replacement_path(str(log)))
    old = _ino(log)

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert target.read_bytes() == b"not a log\n"
    assert _ino(log) == old == _ino(err), "nothing moved"
    assert not os.path.lexists(log_rotation.replacement_path(str(log))), "the symlink removed, so the next one works"
    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True


def _with_a_previous_backup(log):
    backup = Path(rotated_path(str(log)))
    backup.write_bytes(b"the previous backup\n")
    return backup


def _failing_replace(monkeypatch, fails):
    """os.replace that fails for the (src, dst) pairs `fails` picks, recording every call."""
    real_replace = os.replace
    calls = []

    def replace(src, dst):
        calls.append((os.path.basename(src), os.path.basename(dst)))
        if fails(calls[-1]):
            raise PermissionError(13, "denied", src)
        return real_replace(src, dst)

    monkeypatch.setattr(log_rotation.os, "replace", replace)
    return calls


def test_a_rotation_keeps_the_previous_backup_until_the_new_log_is_in_place(log_fds):
    log, out, err = log_fds
    _with_a_previous_backup(log)
    log_bytes = log.read_bytes()

    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True

    assert Path(rotated_path(str(log))).read_bytes() == log_bytes
    assert not Path(log_rotation.previous_path(str(log))).exists(), "removed once the rotation worked"


def test_a_failed_second_rename_keeps_the_log_and_the_previous_backup(log_fds, monkeypatch):
    log, out, err = log_fds
    backup = _with_a_previous_backup(log)
    log_bytes = log.read_bytes()
    old = _ino(log)
    calls = _failing_replace(monkeypatch, lambda call: call[0] == "daemon.log.new")

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert calls == [
        ("daemon.log.1", "daemon.log.1.prev"),
        ("daemon.log.1.tmp", "daemon.log.1"),
        ("daemon.log.new", "daemon.log"),
        ("daemon.log.1.prev", "daemon.log.1"),
    ]
    assert log.read_bytes() == log_bytes
    assert backup.read_bytes() == b"the previous backup\n"
    assert _ino(log) == old == _ino(err) == _ino(out)
    _assert_no_leftovers(log)


def test_a_failed_link_into_place_keeps_the_previous_backup(log_fds, monkeypatch):
    log, out, err = log_fds
    backup = _with_a_previous_backup(log)
    _failing_replace(monkeypatch, lambda call: call == ("daemon.log.1.tmp", "daemon.log.1"))

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert backup.read_bytes() == b"the previous backup\n"
    _assert_no_leftovers(log)


def _failing_dup2(monkeypatch, fails_for):
    """os.dup2 that fails with EBADF for the target fds in `fails_for` (as with a lowered RLIMIT_NOFILE)."""
    real_dup2 = os.dup2

    def dup2(fd, fd2, *args, **kwargs):
        if fd2 in fails_for:
            raise OSError(9, "Bad file descriptor")
        return real_dup2(fd, fd2, *args, **kwargs)

    monkeypatch.setattr(log_rotation.os, "dup2", dup2)


def test_a_failed_dup2_keeps_the_previous_backup_until_the_output_is_reattached(log_fds, monkeypatch):
    # The new log is in place before the dup2s, so a failed dup2 can't be undone: the output goes on
    # into LOG.1 (the old file), and the backup before it is kept until a rotation completes.
    log, out, err = log_fds
    _with_a_previous_backup(log)
    log_bytes = log.read_bytes()
    old = _ino(log)
    _failing_dup2(monkeypatch, {out, err})

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])
    monkeypatch.undo()

    previous = Path(log_rotation.previous_path(str(log)))
    assert previous.read_bytes() == b"the previous backup\n", "kept while the output still goes to LOG.1"
    assert _ino(out) == _ino(err) == _ino(rotated_path(str(log))) == old != _ino(log)
    assert log.read_bytes() == b""

    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is True
    assert _ino(out) == _ino(err) == _ino(log)
    os.write(err, b"err\n")
    assert log.read_bytes() == b"err\n"
    assert Path(rotated_path(str(log))).read_bytes() == log_bytes

    # The next rotation completes and drops the kept backup.
    os.write(err, b"x" * CAP)
    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True
    assert not previous.exists()


def test_a_dup2_that_fails_for_stderr_only_leaves_just_stderr_to_reattach(log_fds, monkeypatch):
    log, out, err = log_fds
    old = _ino(log)
    _failing_dup2(monkeypatch, {err})

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])
    monkeypatch.undo()

    assert _ino(out) == _ino(log) != old
    assert _ino(err) == _ino(rotated_path(str(log))) == old
    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is True
    assert _ino(out) == _ino(err) == _ino(log)


def test_a_previous_backup_that_cannot_be_set_aside_moves_nothing(log_fds, monkeypatch):
    log, out, err = log_fds
    backup = _with_a_previous_backup(log)
    old = _ino(log)
    calls = _failing_replace(monkeypatch, lambda call: call[1] == "daemon.log.1.prev")

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert len(calls) == 1
    assert backup.read_bytes() == b"the previous backup\n"
    assert _ino(log) == old == _ino(err)
    assert not Path(log_rotation.replacement_path(str(log))).exists()


def test_the_log_is_never_missing_during_a_rotation(log_fds, monkeypatch):
    # The supervisor appends (`>>`) to daemon.log at any moment. Before and after every link and rename of a
    # rotation, the log exists and a line appended to it ends up in LOG.1 or the new log: none is lost.
    log, out, err = log_fds
    _with_a_previous_backup(log)
    real_link, real_replace = os.link, os.replace
    markers = []

    def append_marker():
        assert log.exists(), f"daemon.log missing at step {len(markers)}"
        markers.append(f"supervisor marker {len(markers)}")
        with open(str(log), "a") as f:
            f.write(markers[-1] + "\n")

    def link(src, dst):
        append_marker()
        real_link(src, dst)
        append_marker()

    def replace(src, dst):
        append_marker()
        real_replace(src, dst)
        append_marker()

    monkeypatch.setattr(log_rotation.os, "link", link)
    monkeypatch.setattr(log_rotation.os, "replace", replace)
    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True
    monkeypatch.undo()

    assert len(markers) == 8, "set aside, link, link into place, new log into place"
    kept = Path(rotated_path(str(log))).read_text() + log.read_text()
    for marker in markers:
        assert kept.count(marker + "\n") == 1, marker
    assert _ino(err) == _ino(log)
    _assert_no_leftovers(log)


def test_a_previous_backup_a_killed_rotation_left_is_removed_by_the_next_one(log_fds):
    # A daemon killed between setting LOG.1 aside and finishing: LOG.1.prev (and LOG.1.tmp) are left, with no LOG.1.
    log, out, err = log_fds
    Path(log_rotation.previous_path(str(log))).write_bytes(b"set aside by a killed daemon\n")
    Path(rotated_path(str(log)) + ".tmp").write_bytes(b"linked by a killed daemon\n")
    log_bytes = log.read_bytes()

    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True

    assert Path(rotated_path(str(log))).read_bytes() == log_bytes
    _assert_no_leftovers(log)


def test_a_backup_that_is_still_a_link_to_the_log_is_unlinked_not_set_aside(log_fds, monkeypatch):
    # A daemon killed between the link and the rename: LOG.1 is another name for LOG, and LOG.1.prev the real previous
    # backup. A failed rotation then must not have replaced LOG.1.prev with that link.
    log, out, err = log_fds
    previous = Path(log_rotation.previous_path(str(log)))
    previous.write_bytes(b"the real previous backup\n")
    os.link(str(log), rotated_path(str(log)))
    log_bytes = log.read_bytes()
    _failing_replace(monkeypatch, lambda call: call[0] == "daemon.log.new")

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert previous.read_bytes() == b"the real previous backup\n"
    assert log.read_bytes() == log_bytes
    assert _ino(err) == _ino(log)
    monkeypatch.undo()
    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True
    assert Path(rotated_path(str(log))).read_bytes() == log_bytes
    _assert_no_leftovers(log)


def test_a_backup_that_is_a_link_to_the_log_is_not_reattached(log_fds):
    # The fds are on LOG, which LOG.1 only names again: nothing to move.
    log, out, err = log_fds
    os.link(str(log), rotated_path(str(log)))
    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is False
    assert _ino(err) == _ino(log)


def test_a_failed_rotation_keeps_a_previous_backup_a_killed_rotation_left(log_fds, monkeypatch):
    log, out, err = log_fds
    previous = Path(log_rotation.previous_path(str(log)))
    previous.write_bytes(b"set aside by a killed daemon\n")
    _failing_replace(monkeypatch, lambda call: call[0] == "daemon.log.new")

    with pytest.raises(OSError):
        rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[])

    assert previous.read_bytes() == b"set aside by a killed daemon\n"
    assert not Path(rotated_path(str(log))).exists()


def test_a_new_file_a_killed_daemon_left_is_emptied(log_fds):
    log, out, err = log_fds
    Path(log_rotation.replacement_path(str(log))).write_bytes(b"left by a daemon killed mid-rotation\n")

    assert rotate_stdio_log(str(log), CAP, fds=(out, err), streams=[]) is True

    os.write(err, b"err\n")
    assert log.read_bytes() == b"err\n"
    assert not Path(log_rotation.replacement_path(str(log))).exists()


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


def _strand_on_the_backup(log, out, err, monkeypatch):
    """Something other than a rotation here (a rotation never moves the log) renames the log to LOG.1: both fds are
    left on LOG.1, and there is no log."""
    backup = Path(rotated_path(str(log)))
    os.replace(str(log), str(backup))
    assert not log.exists()
    assert _ino(out) == _ino(err) == _ino(backup)
    return backup


def test_output_left_on_the_backup_is_reattached_to_a_new_log(log_fds, monkeypatch):
    log, out, err = log_fds
    backup = _strand_on_the_backup(log, out, err, monkeypatch)
    size = backup.stat().st_size

    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is True

    assert _ino(out) == _ino(err) == _ino(log) != _ino(backup)
    os.write(out, b"out\n")
    os.write(err, b"err\n")
    assert log.read_bytes() == b"out\nerr\n"
    assert backup.stat().st_size == size, "the backup no longer grows"
    assert os.stat(str(log)).st_mode & 0o777 == 0o666 & ~_umask()


def _umask():
    mask = os.umask(0)
    os.umask(mask)
    return mask


def test_reattaching_appends_to_a_log_the_supervisor_has_created_meanwhile(log_fds, monkeypatch):
    # The supervisor's own log lines (`>> "$LOG"`) recreate daemon.log while the daemon's output is on the backup.
    log, out, err = log_fds
    _strand_on_the_backup(log, out, err, monkeypatch)
    log.write_bytes(b"supervisor line\n")

    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is True

    os.write(err, b"err\n")
    assert log.read_bytes() == b"supervisor line\nerr\n"


def test_reattaching_leaves_output_that_is_not_on_the_backup_alone(log_fds):
    log, out, err = log_fds
    old = _ino(log)
    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is False, "no backup"

    Path(rotated_path(str(log))).write_bytes(b"an older backup\n")
    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is False, "stderr is on the log, not the backup"
    assert _ino(out) == _ino(err) == _ino(log) == old


def test_reattaching_moves_only_the_descriptors_left_on_the_backup(log_fds, monkeypatch, tmp_path):
    log, out, err = log_fds
    _strand_on_the_backup(log, out, err, monkeypatch)
    other = tmp_path / "elsewhere.log"
    fd = os.open(str(other), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o644)
    os.dup2(fd, out)
    os.close(fd)

    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is True

    assert _ino(out) == _ino(other)
    assert _ino(err) == _ino(log)


def test_what_a_stream_buffered_before_reattaching_goes_to_the_backup(log_fds, monkeypatch):
    log, out, err = log_fds
    backup = _strand_on_the_backup(log, out, err, monkeypatch)
    stream = os.fdopen(err, "w", buffering=8192, closefd=False)
    try:
        stream.write("buffered before\n")
        assert reattach_stdio_log(str(log), fds=(out, err), streams=[stream]) is True
        stream.write("after\n")
    finally:
        stream.close()
    assert backup.read_text().endswith("x\nbuffered before\n")
    assert log.read_text() == "after\n"


def test_reattaching_opens_the_log_without_the_locks_and_switches_under_them(log_fds, monkeypatch):
    log, out, err = log_fds
    _strand_on_the_backup(log, out, err, monkeypatch)
    handler = logging.StreamHandler(io.StringIO())
    victim = logging.getLogger("test-log-rotation-reattach-locks")
    victim.addHandler(handler)
    seen = _record_lock_state(monkeypatch, handler, ["open", "dup2"])
    try:
        assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is True
        assert _lock_free_in_another_thread(handler), "released after"
    finally:
        victim.removeHandler(handler)
    assert seen == [("open", True), ("dup2", False), ("dup2", False)], seen


def test_the_rotator_reattaches_once_the_filesystem_recovers_and_warns_once_meanwhile(log_fds, monkeypatch, caplog):
    log, out, err = log_fds
    backup = Path(rotated_path(str(log)))
    monkeypatch.setattr(log_rotation, "rotate_stdio_log",
                        functools.partial(rotate_stdio_log, fds=(out, err), streams=[]))
    monkeypatch.setattr(log_rotation, "reattach_stdio_log",
                        functools.partial(reattach_stdio_log, fds=(out, err), streams=[]))
    rotator = LogRotator(str(log), CAP, 30.0)

    def no_links(src, dst):
        raise PermissionError(13, "denied", src)

    def failing_open(path, flags, mode=0o777):
        raise OSError(28, "No space left on device", path)

    with caplog.at_level(logging.INFO, logger="tonal-daemon.logs"):
        with monkeypatch.context() as m:
            m.setattr(log_rotation.os, "link", no_links)
            assert rotator.check_once() is False  # a failed rotation (warned about), the log left where it was
        assert rotator._failed and _ino(err) == _ino(log)
        os.replace(str(log), str(backup))  # then something else renames the log away
        with monkeypatch.context() as m:
            m.setattr(log_rotation.os, "open", failing_open)
            os.write(err, b"while stranded\n")
            assert rotator.check_once() is False
            assert rotator.check_once() is False
            assert _ino(err) == _ino(backup), "not reattached while the log can't be opened"
        # The filesystem recovers.
        assert rotator.check_once() is False
        size = backup.stat().st_size
        os.write(err, b"after\n")

    assert _ino(out) == _ino(err) == _ino(log)
    assert log.read_bytes() == b"after\n"
    assert backup.stat().st_size == size, "the backup stops growing"
    messages = [r.getMessage() for r in caplog.records]
    assert sum("is left in" in m for m in messages) == 1, messages
    assert f"Reattached the daemon's output to {log} (it had been left in {backup})" in messages
    assert not rotator._stranded
    assert not rotator._failed, "the rotation failure is over: a later one is warned about again"


def test_reattaching_does_nothing_if_stderr_moved_before_the_locks_were_taken(log_fds, monkeypatch, tmp_path):
    # The check under the locks: between the first check and the locks, stderr was put on another file. The log was
    # opened (created, empty) before the locks; nothing is put on it.
    log, out, err = log_fds
    backup = _strand_on_the_backup(log, out, err, monkeypatch)
    other = tmp_path / "elsewhere.log"

    class MovingHandler:
        def acquire(self):
            fd = os.open(str(other), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o644)
            os.dup2(fd, err)
            os.close(fd)

        def release(self):
            pass

    monkeypatch.setattr(log_rotation, "_all_handlers", lambda: [MovingHandler()])
    assert reattach_stdio_log(str(log), fds=(out, err), streams=[]) is False
    assert _ino(out) == _ino(backup), "nothing moved"
    assert _ino(err) == _ino(other)
    assert log.read_bytes() == b""


def test_a_new_stranded_streak_is_warned_about_again(monkeypatch, caplog):
    outcomes = iter([OSError(28, "full"), True, OSError(28, "full")])

    def scripted(path):
        outcome = next(outcomes)
        if isinstance(outcome, Exception):
            raise outcome
        return outcome

    monkeypatch.setattr(log_rotation, "reattach_stdio_log", scripted)
    rotator = LogRotator("/nowhere/daemon.log", CAP, 30.0)
    with caplog.at_level(logging.WARNING, logger="tonal-daemon.logs"):
        assert rotator.reattach_once() is False
        assert rotator.reattach_once() is True
        assert rotator.reattach_once() is False
    assert sum("is left in" in r.getMessage() for r in caplog.records) == 2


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
        # Above a week (and above threading.TIMEOUT_MAX on Linux, where Event.wait raises OverflowError).
        ("1e10", 10000000000, 30.0),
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


@pytest.mark.parametrize(
    "raw, every",
    [
        (str(7 * 24 * 3600), 7 * 24 * 3600.0),
        (str(7 * 24 * 3600 + 1), 30.0),
        (repr(threading.TIMEOUT_MAX * 2), 30.0),
    ],
)
def test_an_interval_above_a_week_is_not_used(monkeypatch, raw, every):
    monkeypatch.setenv("SWONAL_LOG_ROTATE_INTERVAL", raw)
    assert log_rotation.interval() == every


def _run_rotator_until(rotator, enough):
    """Run the thread until `enough` (an Event its fake check sets) is set, then stop it; it must end."""
    rotator.start()
    try:
        assert enough.wait(10), "the thread went on checking"
    finally:
        # Stopped even when the wait times out, so a failing test leaves no thread checking behind it.
        rotator.stop()
        rotator.join(timeout=5)
    assert not rotator.is_alive()


def test_the_rotation_thread_outlives_a_wait_that_raises(monkeypatch, caplog):
    # An interval the wait refuses (OverflowError): the thread logs it once and goes on checking after the backoff.
    monkeypatch.setattr(log_rotation, "LOOP_BACKOFF", 0.01)
    rotator = LogRotator("/nowhere/daemon.log", CAP, threading.TIMEOUT_MAX * 4)
    checks = []
    enough = threading.Event()

    def check():
        checks.append(1)
        if len(checks) >= 4:
            enough.set()
        return False

    monkeypatch.setattr(rotator, "check_once", check)
    with caplog.at_level(logging.WARNING, logger="tonal-daemon.logs"):
        _run_rotator_until(rotator, enough)

    assert len(checks) >= 4, "still checking"
    warnings = [r.getMessage() for r in caplog.records if "Log rotation check failed" in r.getMessage()]
    assert len(warnings) == 1, warnings
    assert "OverflowError" in warnings[0]


def test_the_rotation_thread_outlives_a_check_that_raises(monkeypatch, caplog):
    monkeypatch.setattr(log_rotation, "LOOP_BACKOFF", 0.01)
    rotator = LogRotator("/nowhere/daemon.log", CAP, 0.01)
    checks = []
    enough = threading.Event()

    def flaky():
        checks.append(1)
        if len(checks) >= 6:
            enough.set()
        if len(checks) <= 3:
            raise RuntimeError("boom")
        return False

    monkeypatch.setattr(rotator, "check_once", flaky)
    with caplog.at_level(logging.WARNING, logger="tonal-daemon.logs"):
        _run_rotator_until(rotator, enough)

    assert len(checks) >= 6
    assert sum("Log rotation check failed" in r.getMessage() for r in caplog.records) == 1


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
