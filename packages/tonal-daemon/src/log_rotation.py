"""Keep the daemon's logs bounded while it runs: each log is rotated by its writer, by rename.

supervise-daemon.sh (and start-daemon.sh without it) appends the daemon's stdout and stderr to
daemon.log, and the daemon writes librespot's log itself (LibrespotBridge). Both are written only by
this process while it runs, so this process rotates them: once a log reaches its cap it becomes
LOG.1 (replacing the previous one) and a new LOG takes its place (_rename_into_place). The new file
is created first; the log is hard-linked as LOG.1 and the new file renamed over it, so LOG is never
missing (a line the supervisor appends at any moment lands in one of the two files), and links and
renames move no data, so nothing written is lost and no logging record is split between the two
files (text written in pieces outside logging, such as a traceback printed to stderr, can be).
Nothing outside this process takes part: there is nothing to coordinate with the supervisor. Each
log then normally takes about twice its cap on disk (more if it passed its cap between checks), and
one more backup's worth while a previous LOG.1 is left aside as LOG.1.prev (a daemon killed in the
middle of a rotation, a rollback that failed, or a switch to the new file that failed; the next
rotation that completes removes it). A killed daemon can also leave an empty LOG.new or a
LOG.1.tmp, which the next rotation empties or removes.

daemon.log is the daemon's stdout and stderr (file descriptors 1 and 2), which the daemon did not
open itself. A thread (LogRotator) checks it every interval: only while fd 2 is still that file
(same device and inode as the path), so a daemon run from a terminal, or a log replaced by
something else, is left alone. The new file is put on fds 1 and 2 with dup2, so every writer in
this process (logging, uvicorn, print, a traceback at exit) goes on into it. A child process that
inherited those fds keeps writing to LOG.1 until it exits. A rotation whose file operations fail
(creating, linking or renaming) leaves LOG where it was, so the fds stay on it. A dup2 that fails
once the new LOG is in place (EBADF, say) can't be undone: the fds it didn't move write to LOG.1
until a later check moves them. If something else
renames LOG to LOG.1 (a tool, or a daemon from before this scheme), fds 1 and 2 are left on LOG.1
the same way. Each check first puts the current LOG on fds left on LOG.1, once it can be opened
(reattach_stdio_log). Only LOG.1 is recognized: if something renames LOG to any other name (say
LOG.old), the output stays in that file, never rotated, until the daemon restarts (the supervisor
reopens LOG for each start). Following any file other than LOG isn't safe: it can't be told apart
from output deliberately sent elsewhere, such as a terminal or another log file.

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

# The default cap of each log, in bytes: the log and LOG.1 together normally stay near the 5 MB the
# supervisor always allowed daemon.log (a target, not a limit: see the module docstring).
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

    The file operations (creating or opening the new file, the renames, removing LOG.1.prev) run
    without any logging handler's lock, so a thread that logs meanwhile is not held up by the
    filesystem: the heartbeat watchdog logs its warning before it sends WEIGHT OFF. Records written
    meanwhile go on into the old file. Only the switch holds every handler's lock (_switch_fds): the
    last of `fds` (stderr) is checked again to be the old file, then `streams` (default: sys.stdout and
    sys.stderr) on a moved descriptor are flushed, so what they buffered goes to the old file (others
    are not touched: a stdout on a stalled pipe must not hold every handler's lock), and the new file
    is dup2'd onto the moved descriptors. So no record is written while the descriptors move and none
    is split across the two files. If stderr is no longer on the old file under the locks, nothing is
    moved and False is returned (after a rename, the new `path` is then in place with no fd on it).

    With `rename` (`on_path` is then `path`), the log is rotated: the new file is created first, as
    LOG.new, then put in place by _rename_into_place (`path` stays present throughout), and LOG.1.prev
    is removed only once the new file is on the fds. A failure in those file operations leaves `path`
    where it was and the previous LOG.1 kept (as LOG.1, or as LOG.1.prev if putting it back failed
    too; see _rename_into_place). Once the new file is in place, the fds are still on the old one,
    now LOG.1: if they aren't moved (a dup2 that fails, EBADF say, or stderr moved meanwhile), the fds
    not yet moved go on writing to LOG.1 until a later check reattaches them (reattach_stdio_log), and
    LOG.1.prev is kept. Raises OSError if any of that fails.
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
    if fds[-1] not in targets:
        return False
    if streams is None:
        streams = [s for s in (sys.stdout, sys.stderr) if s is not None]
    new_path = replacement_path(path) if rename else path
    # Not inherited by child processes (PEP 446), and closed below once it is on the fds.
    if rename:
        new_fd = _create_new_log(new_path)
    else:
        new_fd = os.open(new_path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, LOG_FILE_MODE)
    try:
        if rename:
            _rename_into_place(path, new_path)
        moved = _switch_fds(new_fd, on_disk, fds[-1], targets, streams)
    finally:
        os.close(new_fd)
    if rename and moved:
        # Only once the fds are on the new log: after a failed dup2 output still goes to LOG.1,
        # so the backup before it is kept too.
        _remove_quietly(previous_path(path))
    return moved


def _switch_fds(
    new_fd: int,
    old: os.stat_result,
    stderr_fd: int,
    targets: Sequence[int],
    streams: Iterable[TextIO],
) -> bool:
    """Under every logging handler's lock: if `stderr_fd` is still on `old`, flush those of `streams`
    on `targets` and dup2 `new_fd` onto `targets`. Returns whether it did. Only these hold the
    locks: no file is created, linked, renamed or removed under them (the flush only writes what the
    streams buffered). Raises OSError if a dup2 fails."""
    handlers = _all_handlers()
    for handler in handlers:
        handler.acquire()
    try:
        # Again under the locks: stderr may have been moved since the first check.
        try:
            if not _same_file(os.fstat(stderr_fd), old):
                return False
        except OSError:
            return False
        for stream in streams:
            try:
                if stream.fileno() in targets:
                    stream.flush()
            except (OSError, ValueError, AttributeError):
                pass
        for fd in targets:
            os.dup2(new_fd, fd)
    finally:
        for handler in reversed(handlers):
            handler.release()
    return True


def _create_new_log(new_path: str) -> int:
    """Create LOG.new for a rotation and return its fd (non-inheritable, PEP 446). Raises OSError.

    One left by a daemon killed mid-rotation is emptied; one that is a symlink is not followed (the
    daemon runs as root) but removed, as is anything else at `new_path` when the create fails, so the
    next rotation can create it.
    """
    flags = os.O_WRONLY | os.O_APPEND | os.O_CREAT | os.O_TRUNC | getattr(os, "O_NOFOLLOW", 0)
    try:
        return os.open(new_path, flags, LOG_FILE_MODE)
    except OSError:
        _remove_quietly(new_path)
        raise


def _rename_into_place(path: str, new_path: str) -> None:
    """Make `path` LOG.1 and `new_path` the new `path`, with `path` present throughout.

    1. The previous LOG.1, if any, is set aside as LOG.1.prev (so a failure below can put it back).
       A LOG.1 that is only another name for `path` (a daemon killed between 2 and 3) is unlinked
       instead: it holds nothing `path` doesn't, and a LOG.1.prev left with it is the real previous
       backup, which must not be replaced.
    2. `path` is hard-linked as LOG.1 (through LOG.1.tmp, so LOG.1 is replaced atomically): for a
       moment both names are the same file, and `path` keeps its name.
    3. `new_path` is renamed over `path`, atomically: `path` is never missing, so a line the
       supervisor appends (`>>`) at any moment lands in the old file (now LOG.1) or the new one.
    The caller removes LOG.1.prev (also one a daemon killed mid-rotation left) once its writers are
    on the new file.
    On a failure `path` hasn't moved: LOG.1's link to it is dropped, the previous LOG.1 put back and
    `new_path` removed, and OSError raised. That cleanup is best effort, and its own errors are
    ignored so the first one is raised: if putting the previous LOG.1 back fails too, it stays at
    LOG.1.prev (with LOG.1 missing, or still a link to `path`) until the next rotation that completes,
    which removes it as it would drop that LOG.1.
    """
    backup = rotated_path(path)
    previous = previous_path(path)
    link_tmp = backup + ".tmp"
    _remove_quietly(link_tmp)  # left by a daemon killed mid-rotation: os.link won't replace it
    kept_previous = False
    if os.path.lexists(backup):
        try:
            if _same_file(os.lstat(backup), os.stat(path)):
                os.unlink(backup)
            else:
                os.replace(backup, previous)
                kept_previous = True
        except OSError:
            _remove_quietly(new_path)
            raise
    linked = False
    try:
        os.link(path, link_tmp)
        os.replace(link_tmp, backup)
        linked = True
        os.replace(new_path, path)
    except OSError:
        _remove_quietly(link_tmp)
        if kept_previous:
            _replace_quietly(previous, backup)  # over the link, if it was made
        elif linked:
            _remove_quietly(backup)
        _remove_quietly(new_path)
        raise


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

    Returns True if it rotated: `path` made LOG.1 and a new `path` put on those of `fds` that wrote to
    it; only that switch holds every logging handler's lock, the file operations don't (see
    _move_stdio_to_new_file). Raises OSError if a step
    fails. If a file operation failed (creating, linking or renaming), `path` and the fds are where
    they were and the previous LOG.1 is kept (at LOG.1.prev if putting it back failed too). If only a
    dup2 failed, after the new `path` was in place, the fds it didn't move still write to LOG.1 (the
    old file) until a later check reattaches them to `path` (reattach_stdio_log); the previous LOG.1
    is kept as LOG.1.prev until a rotation completes.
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
    """Move `fds` back to `path` if they were left on LOG.1 (the last of `fds`, stderr, writes to it).

    Something that renamed `path` to LOG.1 without giving this process a new one (a tool, or a daemon
    from before this rotation scheme), or a rotation here whose dup2 failed once the new `path` was
    in place, leaves stdout and stderr on LOG.1, which later checks then never rotate. This opens
    `path` again for append
    (whether it is missing or the supervisor's log lines have created it since) and puts it on those
    of `fds` that write to LOG.1, the same way a rotation does (_move_stdio_to_new_file, without the
    rename). Returns True if it moved them. Raises OSError if `path` can't be opened or put on them.

    Only fds still on LOG.1 are recognized. After `path` is renamed to any other name, the fds stay on
    that file until the daemon restarts, and this returns False: a file other than `path` or LOG.1
    can't be told apart from output deliberately sent elsewhere (a terminal, another log).
    """
    backup = rotated_path(path)
    try:
        current = os.fstat(fds[-1])
        stranded_on = os.stat(backup)
    except OSError:
        return False
    if not _same_file(current, stranded_on):
        return False
    try:
        if _same_file(current, os.stat(path)):
            return False  # LOG.1 is only another name for the log the fds are on (a rotation stopped midway)
    except OSError:
        pass
    return _move_stdio_to_new_file(path, backup, fds, streams, rename=False)


def rename_and_reopen(log_file: IO[str], path: str, warn: bool = True) -> tuple[IO[str], bool]:
    """Rotate a log this process opened itself for append (librespot's): (file to write to, rotated).

    For a log with one writer (librespot's, written only by LibrespotBridge). The new file is
    created first (LOG.new) and put in place by _rename_into_place, and only then is `log_file`
    closed. If any step fails (EMFILE, a full disk, a read-only filesystem), nothing has moved and
    `log_file` is returned, still open, with False: the caller goes on writing it. A log deleted while
    open (nothing to link) is replaced by the new file, so writing doesn't go on into a deleted file.
    A failure is logged only if `warn` (a caller retrying after a failure has already said so). Never
    raises.
    """
    new_path = replacement_path(path)
    try:
        new_fd = _create_new_log(new_path)
        try:
            new_file = os.fdopen(new_fd, "a", encoding="utf-8")
        except BaseException:
            os.close(new_fd)
            raise
    except OSError as exc:
        if warn:
            logger.warning("Could not rotate %s: %s", path, exc)
        return log_file, False
    try:
        if os.path.lexists(path):
            _rename_into_place(path, new_path)
        else:
            os.replace(new_path, path)
    except OSError as exc:
        _close_quietly(new_file)
        _remove_quietly(new_path)
        if warn:
            logger.warning("Could not rotate %s: %s", path, exc)
        return log_file, False
    _remove_quietly(previous_path(path))
    _close_quietly(log_file)
    return new_file, True


def _close_quietly(f: IO[str]) -> None:
    try:
        f.close()
    except OSError:
        pass


def rotate_open_file(log_file: IO[str], path: str, warn: bool = True) -> IO[str]:
    """rename_and_reopen without the flag: the file to write to from now on (`log_file` if it didn't rotate)."""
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
        """Put stdout and stderr back on the log if they were left on LOG.1; True if it did.

        Tried every check until it works; warned about once per streak, never raised.
        """
        try:
            reattached = reattach_stdio_log(self.path)
        except Exception as exc:  # noqa: BLE001 - must never end the daemon
            if not self._stranded:
                self._stranded = True
                logger.warning("The daemon's output is left in %s (the log was renamed away from it), and can't be put back "
                               "on %s yet (trying again every %g s): %s", rotated_path(self.path), self.path,
                               self.every, exc)
            return False
        if reattached:
            self._stranded = False
            # The rotation failure that stranded it is over: a later one is a new streak, warned about again.
            self._failed = False
            logger.info("Reattached the daemon's output to %s (it had been left in %s)",
                        self.path, rotated_path(self.path))
        return reattached

    def check_once(self) -> bool:
        """One check; True if it rotated. A failure is logged the first time only, never raised.

        Output left on LOG.1 (the log renamed to LOG.1 by something else, or a rotation's failed dup2)
        is first moved back (reattach_once); output on a log renamed to any other name is not.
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
