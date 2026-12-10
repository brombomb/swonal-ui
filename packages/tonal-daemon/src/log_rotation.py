"""Keep the daemon's logs bounded while it runs: each log is rotated by its writer, by rename.

supervise-daemon.sh (and start-daemon.sh without it) appends the daemon's stdout and stderr to
daemon.log, and the daemon writes librespot's log itself (LibrespotBridge). Both are written only by
this process while it runs, so this process rotates them: once a log reaches its cap it is renamed
to LOG.1 (replacing the previous one) and a new LOG is opened in its place. A rename is atomic and
moves no data, so nothing written is lost and no logging record is split between the two files
(text written in pieces outside logging, such as a traceback printed to stderr, can be), and
nothing outside this process takes part: there is nothing to coordinate with the supervisor and
nothing left behind when the daemon exits. Each log then takes at most about twice its cap on disk.

daemon.log is the daemon's stdout and stderr (file descriptors 1 and 2), which the daemon did not
open itself. A thread (LogRotator) checks it every interval: only while fd 2 is still that file
(same device and inode as the path), so a daemon run from a terminal, or a log replaced or rotated
by something else, is left alone. The new file is put on fds 1 and 2 with dup2, so every writer in
this process (logging, uvicorn, print, a traceback at exit) goes on into it. A child process that
inherited those fds keeps writing to LOG.1 until it exits.

Python 3.8 compatible. Nothing here raises into the daemon: a failure is logged once and the
daemon goes on as before.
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


def rotated_path(path: str) -> str:
    """Where a rotated log goes."""
    return path + ".1"


def _env_number(name: str, default: float, minimum: float) -> float:
    raw = os.environ.get(name, "")
    try:
        value = float(raw)
    except ValueError:
        return default
    if not math.isfinite(value) or value < minimum:
        return default
    return value


def max_bytes() -> int:
    """The cap of each log: SWONAL_LOG_ROTATE_BYTES, else DEFAULT_MAX_BYTES."""
    return int(_env_number("SWONAL_LOG_ROTATE_BYTES", DEFAULT_MAX_BYTES, MIN_MAX_BYTES))


def interval() -> float:
    """Seconds between checks of the daemon log: SWONAL_LOG_ROTATE_INTERVAL, else DEFAULT_INTERVAL."""
    return _env_number("SWONAL_LOG_ROTATE_INTERVAL", DEFAULT_INTERVAL, MIN_INTERVAL)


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


def rotate_stdio_log(
    path: str,
    cap: int,
    fds: Sequence[int] = (1, 2),
    streams: Iterable[TextIO] | None = None,
) -> bool:
    """Rotate `path` if the last of `fds` (stderr) writes to it and it has reached `cap` bytes.

    Returns True if it rotated. Every logging handler's lock is held from before the flush to after
    the dup2, so no record is written while the descriptors move and none is split across the two
    files. Of `fds`, only those that write to `path` are moved to the new file. Of `streams`
    (default: sys.stdout and sys.stderr), those on a moved descriptor are flushed first, so what
    they buffered goes to the old file; others are not touched (a stdout on a stalled pipe must not
    hold every handler's lock).
    Raises OSError if the rename or the new file fails; the old file is then put back if it can be.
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
        # Again under the locks: the file may have been rotated or replaced since the check above.
        try:
            if not _same_file(os.fstat(fds[-1]), os.stat(path)):
                return False
        except OSError:
            return False
        for stream in streams:
            try:
                if stream.fileno() in targets:
                    stream.flush()
            except (OSError, ValueError, AttributeError):
                pass
        os.replace(path, rotated_path(path))
        try:
            # Not inherited by child processes (PEP 446), and closed below once it is on the fds.
            new_fd = os.open(path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, LOG_FILE_MODE)
        except OSError:
            # Put the old file back, so the next check finds it again instead of a log that no
            # longer matches fd 2 (which would then grow as LOG.1, never rotated).
            try:
                if not os.path.exists(path):
                    os.replace(rotated_path(path), path)
            except OSError:
                pass
            raise
        try:
            for fd in targets:
                os.dup2(new_fd, fd)
        finally:
            os.close(new_fd)
    finally:
        for handler in reversed(handlers):
            handler.release()
    return True


def rotate_open_file(log_file: IO[str], path: str, warn: bool = True) -> IO[str] | None:
    """Rotate a log this process opened itself for append: close it, rename it to LOG.1, open a new one.

    For a log with one writer (librespot's, written only by LibrespotBridge). Returns the file to
    write to from now on: the new one, the old path opened again if the rename failed, or None if no
    file can be opened (the caller then stops writing the log). Never raises. A failed rename is
    logged only if `warn` (a caller retrying after a failure has already said so).
    """
    try:
        log_file.close()
    except OSError:
        pass
    try:
        os.replace(path, rotated_path(path))
    except OSError as exc:
        if warn:
            logger.warning("Could not rotate %s: %s", path, exc)
    try:
        return open(path, "a", encoding="utf-8")
    except OSError as exc:
        logger.warning("Could not open %s after rotating it; it is no longer written: %s", path, exc)
        return None


class LogRotator(threading.Thread):
    """Checks daemon.log every `every` seconds and rotates it once it has reached `cap` bytes."""

    def __init__(self, path: str, cap: int, every: float) -> None:
        super().__init__(name="log-rotator", daemon=True)
        self.path = path
        self.cap = cap
        self.every = every
        self._stop_event = threading.Event()
        self._failed = False

    def check_once(self) -> bool:
        """One check; True if it rotated. A failure is logged the first time only, never raised."""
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
        # A log that is already over its cap (a crash loop) is rotated at once, not after an interval.
        self.check_once()
        while not self._stop_event.wait(self.every):
            self.check_once()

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
