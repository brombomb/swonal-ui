"""Keep the daemon's logs bounded while it runs: each log is rotated by its writer, by rename.

supervise-daemon.sh (and start-daemon.sh without it) appends the daemon's stdout and stderr to
daemon.log, and the daemon writes librespot's log itself (LibrespotBridge). Both are written only by
this process while it runs, so this process rotates them: once a log reaches its cap it is renamed
to LOG.1 (replacing the previous one) and a new LOG takes its place. A rename is atomic and moves
no data, so nothing written is lost and no logging record is split between the two files (text
written in pieces outside logging, such as a traceback printed to stderr, can be), and nothing
outside this process takes part: there is nothing to coordinate with the supervisor. Each log
then takes at most about twice its cap on disk, and up to three times while a previous LOG.1 is
left aside as LOG.1.prev (a daemon killed in the middle of a rotation, or a rotation whose rollback
failed; the next rotation replaces it). A killed daemon can also leave an empty LOG.new, which the
next rotation reuses.

daemon.log is the daemon's stdout and stderr (file descriptors 1 and 2), which the daemon did not
open itself. A thread (LogRotator) checks it every interval: only while fd 2 is still that file
(same device and inode as the path), so a daemon run from a terminal, or a log replaced by
something else, is left alone. The new file is put on fds 1 and 2 with dup2, so every writer in
this process (logging, uvicorn, print, a traceback at exit) goes on into it. A child process that
inherited those fds keeps writing to LOG.1 until it exits. A rotation creates the new file first
(LOG.new), so one that can't be created moves nothing. If the log is renamed but LOG.new can't
take its place and the log can't be renamed back either, fds 1 and 2 are left on LOG.1: each check
first puts a new log on them once one can be opened (reattach_stdio_log).

Python 3.8 compatible. Nothing here raises into the daemon: a failure is logged once per streak
and the daemon goes on as before.
"""

from __future__ import annotations

import logging
import math
import os
import sys
import threading
from typing import IO, Iterable, Sequence, TextIO

logger = logging.getLogger("tonal-daemon.logs")

# The default cap of each log, in bytes: the log and LOG.1 together stay near the 5 MB the
# supervisor always allowed daemon.log.
DEFAULT_MAX_BYTES = 2621440
# How often the daemon log is checked, in seconds.
DEFAULT_INTERVAL = 30.0
DEFAULT_DAEMON_LOG = "/data/swonal/daemon.log"
# The mode the shell's ">>" creates a file with (before the umask), as the supervisor does.
LOG_FILE_MODE = 0o666
# Smallest cap and interval the environment may set, so a typo can't make the daemon rotate on
# every line or check in a busy loop.
MIN_MAX_BYTES = 1024
MIN_INTERVAL = 1.0
# Longest interval the environment may set: a week, well within what threading's waits accept
# (above threading.TIMEOUT_MAX they raise OverflowError, and on a 32-bit time_t far smaller values
# already wrap to a deadline in the past, which would make the thread check in a busy loop).
MAX_INTERVAL = min(7 * 24 * 3600.0, threading.TIMEOUT_MAX)
# How long the rotation thread waits after an error in its own loop before checking again.
LOOP_BACKOFF = DEFAULT_INTERVAL


def rotated_path(path: str) -> str:
    """Where a rotated log goes."""
    return path + ".1"


def previous_path(path: str) -> str:
    """Where a rotation keeps the previous LOG.1 until the new files are in place (same directory)."""
    return path + ".1.prev"


def replacement_path(path: str) -> str:
    """Where a rotation creates the new log before renaming it into place (same directory, so the rename is atomic)."""
    return path + ".new"


def _env_number(name: str, default: float, minimum: float, maximum: float = math.inf) -> float:
    raw = os.environ.get(name, "")
    try:
        value = float(raw)
    except ValueError:
        return default
    if not math.isfinite(value) or value < minimum or value > maximum:
        return default
    return value


def max_bytes() -> int:
    """The cap of each log: SWONAL_LOG_ROTATE_BYTES, else DEFAULT_MAX_BYTES."""
    return int(_env_number("SWONAL_LOG_ROTATE_BYTES", DEFAULT_MAX_BYTES, MIN_MAX_BYTES))


def interval() -> float:
    """Seconds between checks of the daemon log: SWONAL_LOG_ROTATE_INTERVAL, else DEFAULT_INTERVAL."""
    return _env_number("SWONAL_LOG_ROTATE_INTERVAL", DEFAULT_INTERVAL, MIN_INTERVAL, MAX_INTERVAL)


def daemon_log_path() -> str:
    """daemon.log's path: SWONAL_DAEMON_LOG (the supervisor's own setting), else the Tonal's."""
    return os.environ.get("SWONAL_DAEMON_LOG") or DEFAULT_DAEMON_LOG


def _all_handlers() -> list[logging.Handler]:
    """Every handler of every logger, each once, in a fixed order (by id) for taking their locks."""
    loggers: list[logging.Logger] = [logging.getLogger()]
    for item in list(logging.Logger.manager.loggerDict.values()):
        if isinstance(item, logging.Logger):
            loggers.append(item)
    handlers = {}
    for lg in loggers:
        for handler in list(lg.handlers):
            handlers[id(handler)] = handler
    return [handlers[key] for key in sorted(handlers)]


def _same_file(a: os.stat_result, b: os.stat_result) -> bool:
    return (a.st_dev, a.st_ino) == (b.st_dev, b.st_ino)


def _move_stdio_to_new_file(
    path: str,
    on_path: str,
    fds: Sequence[int],
    streams: Iterable[TextIO] | None,
    rename: bool,
) -> bool:
    """Put a newly opened `path` on those of `fds` that write to the file at `on_path`.

    Every logging handler's lock is held from before the flush to after the dup2, so no record is
    written while the descriptors move and none is split across the two files. Under the locks the
    last of `fds` (stderr) is checked again to be the file at `on_path`; if it no longer is, nothing
    happens and False is returned. Of `streams` (default: sys.stdout and sys.stderr), those on a
    moved descriptor are flushed first, so what they buffered goes to the old file; others are not
    touched (a stdout on a stalled pipe must not hold every handler's lock).

    With `rename` (`on_path` is then `path`), the log is rotated: the new file is created first, as
    LOG.new, then the previous LOG.1 is set aside as LOG.1.prev, `path` renamed to LOG.1 and LOG.new
    to `path`, and LOG.1.prev removed (_rename_into_place). So a new file that can't be created
    moves nothing, and a rename that fails puts back what moved: LOG and the previous LOG.1 both
    stay. Raises OSError if any of that fails.
    """
    try:
        on_disk = os.stat(on_path)
    except OSError:
        return False
    targets = []
    for fd in fds:
        try:
            if _same_file(os.fstat(fd), on_disk):
                targets.append(fd)
        except OSError:
            pass
    if streams is None:
        streams = [s for s in (sys.stdout, sys.stderr) if s is not None]
    handlers = _all_handlers()
    for handler in handlers:
        handler.acquire()
    try:
        # Again under the locks: the file may have been rotated or replaced since the caller's check.
        try:
            if not _same_file(os.fstat(fds[-1]), os.stat(on_path)):
                return False
        except OSError:
            return False
        for stream in streams:
            try:
                if stream.fileno() in targets:
                    stream.flush()
            except (OSError, ValueError, AttributeError):
                pass
        new_path = replacement_path(path) if rename else path
        # Not inherited by child processes (PEP 446), and closed below once it is on the fds. A
        # LOG.new left by a daemon killed mid-rotation is emptied; one that is a symlink is not
        # followed (the daemon runs as root).
        flags = os.O_WRONLY | os.O_APPEND | os.O_CREAT
        if rename:
            flags |= os.O_TRUNC | getattr(os, "O_NOFOLLOW", 0)
        new_fd = os.open(new_path, flags, LOG_FILE_MODE)
        try:
            if rename:
                _rename_into_place(path, new_path)
            for fd in targets:
                os.dup2(new_fd, fd)
        finally:
            os.close(new_fd)
    finally:
        for handler in reversed(handlers):
            handler.release()
    return True


def _rename_into_place(path: str, new_path: str) -> None:
    """Rename `path` to LOG.1 and `new_path` to `path`, keeping the previous LOG.1 until both have worked.

    The previous LOG.1 is set aside as LOG.1.prev first (renaming `path` over it would destroy it),
    and removed once `new_path` is in place. On a failure, what moved is put back and OSError raised.
    """
    backup = rotated_path(path)
    previous = previous_path(path)
    kept_previous = False
    if os.path.lexists(backup):
        try:
            os.replace(backup, previous)
        except OSError:
            _remove_quietly(new_path)
            raise
        kept_previous = True
    try:
        os.replace(path, backup)
    except OSError:
        if kept_previous:
            _replace_quietly(previous, backup)
        _remove_quietly(new_path)
        raise
    try:
        os.replace(new_path, path)
    except OSError:
        # Put the old file back, so the next check finds it again instead of a log that no longer
        # matches fd 2, then the previous LOG.1. If the old file can't go back, the fds stay on LOG.1
        # until reattach_stdio_log can open the log again, and the previous LOG.1 stays as
        # LOG.1.prev (putting it back would replace the file the daemon is writing).
        restored = False
        try:
            if not os.path.exists(path):
                os.replace(backup, path)
                restored = True
        except OSError:
            pass
        if restored and kept_previous:
            _replace_quietly(previous, backup)
        _remove_quietly(new_path)
        raise
    if kept_previous:
        _remove_quietly(previous)


def _replace_quietly(src: str, dst: str) -> None:
    try:
        os.replace(src, dst)
    except OSError:
        pass


def _remove_quietly(path: str) -> None:
    try:
        os.unlink(path)
    except OSError:
        pass


def rotate_stdio_log(
    path: str,
    cap: int,
    fds: Sequence[int] = (1, 2),
    streams: Iterable[TextIO] | None = None,
) -> bool:
    """Rotate `path` if the last of `fds` (stderr) writes to it and it has reached `cap` bytes.

    Returns True if it rotated: `path` renamed to LOG.1 and a new `path` put on those of `fds` that
    wrote to it, under every logging handler's lock (see _move_stdio_to_new_file). Raises OSError if
    the new file can't be created (nothing moved) or a rename fails (the old file put back if it can be).
    """
    try:
        current = os.fstat(fds[-1])
        on_disk = os.stat(path)
    except OSError:
        return False
    if not _same_file(current, on_disk):
        return False
    if current.st_size < cap:
        return False
    return _move_stdio_to_new_file(path, path, fds, streams, rename=True)


def reattach_stdio_log(
    path: str,
    fds: Sequence[int] = (1, 2),
    streams: Iterable[TextIO] | None = None,
) -> bool:
    """Move `fds` back to `path` if a rotation left them on LOG.1 (the last of `fds`, stderr, writes to it).

    A rotation that renamed `path` but could neither rename the new file into its place nor the old
    one back leaves stdout and stderr on LOG.1, which later checks then never rotate. This opens `path` again for append
    (whether it is missing or the supervisor's log lines have created it since) and puts it on those
    of `fds` that write to LOG.1, the same way a rotation does (_move_stdio_to_new_file, without the
    rename). Returns True if it moved them. Raises OSError if `path` can't be opened or put on them.
    """
    backup = rotated_path(path)
    try:
        current = os.fstat(fds[-1])
        stranded_on = os.stat(backup)
    except OSError:
        return False
    if not _same_file(current, stranded_on):
        return False
    return _move_stdio_to_new_file(path, backup, fds, streams, rename=False)


def rename_and_reopen(log_file: IO[str], path: str, warn: bool = True) -> tuple[IO[str] | None, bool]:
    """rotate_open_file, also telling whether the rename worked: (file to write to, renamed)."""
    try:
        log_file.close()
    except OSError:
        pass
    renamed = False
    try:
        os.replace(path, rotated_path(path))
        renamed = True
    except OSError as exc:
        if warn:
            logger.warning("Could not rotate %s: %s", path, exc)
    try:
        return open(path, "a", encoding="utf-8"), renamed
    except OSError as exc:
        logger.warning("Could not open %s after rotating it; it is not written until it can be opened again: %s",
                       path, exc)
        return None, renamed


def rotate_open_file(log_file: IO[str], path: str, warn: bool = True) -> IO[str] | None:
    """Rotate a log this process opened itself for append: close it, rename it to LOG.1, open a new one.

    For a log with one writer (librespot's, written only by LibrespotBridge). Returns the file to
    write to from now on: the new one, the old path opened again if the rename failed, or None if no
    file can be opened (the caller then opens it again later). Never raises. A failed rename is
    logged only if `warn` (a caller retrying after a failure has already said so).
    """
    return rename_and_reopen(log_file, path, warn)[0]


class LogRotator(threading.Thread):
    """Checks daemon.log every `every` seconds and rotates it once it has reached `cap` bytes."""

    def __init__(self, path: str, cap: int, every: float) -> None:
        super().__init__(name="log-rotator", daemon=True)
        self.path = path
        self.cap = cap
        self.every = every
        self._stop_event = threading.Event()
        self._failed = False
        self._stranded = False
        self._loop_failed = False

    def reattach_once(self) -> bool:
        """Put stdout and stderr back on the log if a failed rotation left them on LOG.1; True if it did.

        Tried every check until it works; warned about once per streak, never raised.
        """
        try:
            reattached = reattach_stdio_log(self.path)
        except Exception as exc:  # noqa: BLE001 - must never end the daemon
            if not self._stranded:
                self._stranded = True
                logger.warning("The daemon's output is left in %s by a failed rotation, and can't be put back on "
                               "%s yet (trying again every %g s): %s", rotated_path(self.path), self.path, self.every,
                               exc)
            return False
        if reattached:
            self._stranded = False
            # The rotation failure that stranded it is over: a later one is a new streak, warned about again.
            self._failed = False
            logger.info("Reattached the daemon's output to %s (a failed rotation had left it in %s)",
                        self.path, rotated_path(self.path))
        return reattached

    def check_once(self) -> bool:
        """One check; True if it rotated. A failure is logged the first time only, never raised.

        Output a failed rotation left on LOG.1 is first moved back (reattach_once).
        """
        self.reattach_once()
        try:
            rotated = rotate_stdio_log(self.path, self.cap)
        except Exception as exc:  # noqa: BLE001 - must never end the daemon
            if not self._failed:
                self._failed = True
                logger.warning("Could not rotate %s (it may grow past %d bytes until this works): %s",
                               self.path, self.cap, exc)
            return False
        if rotated:
            self._failed = False
            logger.info("Rotated %s to %s (it reached its cap of %d bytes)", self.path, rotated_path(self.path), self.cap)
        return rotated

    def run(self) -> None:
        """Check at once (a log already over its cap, in a crash loop, is rotated without waiting), then every `every`.

        Nothing ends the thread but stop(): an error from a check or from the wait itself is logged
        (once per streak), and the next check comes LOOP_BACKOFF seconds later.
        """
        delay = 0.0
        backing_off = False
        while True:
            try:
                if self._stop_event.wait(delay):
                    return
                self.check_once()
                # A streak ends only after a check that followed a normal wait: with a wait that keeps
                # raising, every other check follows the backoff, and must not warn again each time.
                if not backing_off:
                    self._loop_failed = False
                backing_off = False
                delay = self.every
            except Exception as exc:  # noqa: BLE001 - must never end log rotation
                if not self._loop_failed:
                    self._loop_failed = True
                    logger.warning("Log rotation check failed; trying again in %g s: %r", LOOP_BACKOFF, exc)
                backing_off = True
                delay = LOOP_BACKOFF

    def stop(self) -> None:
        self._stop_event.set()


def start_log_rotation() -> LogRotator | None:
    """Start rotating daemon.log in the background (a daemon thread). Never raises."""
    try:
        rotator = LogRotator(daemon_log_path(), max_bytes(), interval())
        rotator.start()
        return rotator
    except Exception as exc:  # noqa: BLE001 - must never end the daemon
        logger.warning("Log rotation not started: %s", exc)
        return None
