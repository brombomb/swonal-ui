"""Tests for supervise-daemon.sh, the loop that restarts tonal-daemon when it exits.

The motor board keeps the last resistance it was given when the daemon process dies, and every
daemon start turns resistance off, so the supervisor is what bounds a crash to a few seconds.

These run the real script under the POSIX shells found on this machine (sh, dash, bash in POSIX
mode, BusyBox ash) with a fake daemon, short delays and temporary paths. On the Tonal it runs under
mksh / Magisk BusyBox / Termux dash.
"""

import inspect
import os
import re
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

import pytest

DAEMON_DIR = Path(__file__).resolve().parents[1]
SUPERVISOR = DAEMON_DIR / "supervise-daemon.sh"
START_DAEMON = DAEMON_DIR / "start-daemon.sh"

FAKE_DAEMON = """\
echo "start $$" >> "$FAKE_STARTS"
mode=$(cat "$FAKE_MODE" 2>/dev/null || echo exit)
echo "mode $$ $mode" >> "$FAKE_STARTS"
case "$mode" in
    exit)
        exit 3
        ;;
    hang)
        trap 'echo "term $$" >> "$FAKE_STARTS"; exit 0' TERM
        while :; do sleep 0.05; done
        ;;
    up)
        # Serving, as uvicorn logs it (stderr goes to the daemon log).
        echo "INFO:     Application startup complete." >&2
        echo "INFO:     Uvicorn running on http://127.0.0.1:8765 (Press CTRL+C to quit)" >&2
        echo "up $$" >> "$FAKE_STARTS"
        while :; do sleep 0.05; done
        ;;
    bind-fail)
        # The app's startup finished, but the port is taken: uvicorn exits before it serves.
        echo "INFO:     Application startup complete." >&2
        echo "ERROR:    [Errno 98] error while attempting to bind on address: address already in use" >&2
        echo "INFO:     Application shutdown complete." >&2
        exit 1
        ;;
    ignore-term)
        trap '' TERM
        while :; do sleep 0.05; done
        ;;
    spew | up-spew)
        if [ "$mode" = up-spew ]; then
            echo "INFO:     Uvicorn running on http://127.0.0.1:8765 (Press CTRL+C to quit)" >&2
            echo "up $$" >> "$FAKE_STARTS"
        fi
        # Writes fast into both logs through descriptors held open for append, as the daemon does: stderr
        # (the supervisor's >> daemon.log) and librespot's log (LibrespotBridge opens it with "a").
        exec 3>> "$SWONAL_LIBRESPOT_LOG"
        n=0
        while :; do
            n=$((n + 1))
            echo "spew $$ $n" >&2
            echo "librespot $$ $n" >&3
            sleep 0.01
        done
        ;;
esac
"""


# Stands in for Android's `pm list packages -e`: prints $FAKE_PM_OUT, or fails if $FAKE_PM_FAIL exists.
# Each call is recorded in $FAKE_PM_CALLS.
FAKE_PM = """\
echo call >> "$FAKE_PM_CALLS"
[ -e "$FAKE_PM_FAIL" ] && exit 1
cat "$FAKE_PM_OUT" 2>/dev/null
exit 0
"""


def _shells():
    found = []
    for name, argv in (
        ("sh", ["sh"]),
        ("dash", ["dash"]),
        ("bash-posix", ["bash", "--posix"]),
        ("busybox-ash", ["busybox", "sh"]),
    ):
        if shutil.which(argv[0]):
            found.append(pytest.param(argv, id=name))
    return found


SHELLS = _shells()
# Tests that look at processes, descriptors or oom_score_adj through /proc.
needs_proc = pytest.mark.skipif(not os.path.isdir("/proc/self/fd"), reason="needs Linux /proc")


def _alive(pid):
    try:
        os.kill(pid, 0)
    except OSError:
        return False
    # A zombie still answers kill -0; ask ps whether it has really gone.
    out = subprocess.run(["ps", "-o", "stat=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()
    return bool(out) and not out.startswith("Z")


def _children(pid):
    """Pids of the live processes whose parent is `pid` (Linux /proc)."""
    kids = []
    for entry in os.listdir("/proc"):
        if not entry.isdigit():
            continue
        try:
            stat = Path("/proc", entry, "stat").read_text()
        except OSError:
            continue
        # Field 4 is the parent pid; the command name before it is in parentheses and may contain spaces.
        if int(stat.rsplit(")", 1)[1].split()[1]) == pid and _alive(int(entry)):
            kids.append(int(entry))
    return kids


def _no_trim_leftovers(path):
    """No copy of a trim (path.tmp.PID) and no trim lock left next to log `path`."""
    return not list(path.parent.glob(path.name + ".tmp*")) and not list(path.parent.glob(path.name + ".trimlock*"))


def _wait_for(cond, timeout=10.0, what="condition"):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if cond():
            return
        time.sleep(0.05)
    raise AssertionError("timed out waiting for " + what)


class Rig:
    def __init__(self, tmp_path, shell):
        self.shell = shell
        self.dir = tmp_path
        self.log = tmp_path / "daemon.log"
        self.pidfile = tmp_path / "supervisor.pid"
        self.stopfile = tmp_path / "supervisor.stop"
        self.starts = tmp_path / "starts"
        self.mode = tmp_path / "mode"
        fake = tmp_path / "fake_daemon.sh"
        fake.write_text(FAKE_DAEMON)
        fake_pm = tmp_path / "pm"
        fake_pm.write_text("#!/bin/sh\n" + FAKE_PM)
        fake_pm.chmod(0o755)
        self.pm_out = tmp_path / "pm_out"
        self.pm_fail = tmp_path / "pm_fail"
        self.pm_calls = tmp_path / "pm_calls"
        self.librespot_log = tmp_path / "librespot.log"
        self.oom_score_adj = tmp_path / "oom_score_adj"
        self.daemon_oom_score_adj = tmp_path / "daemon_oom_score_adj"
        # Swonal (Custom) mode: the stock motor service is disabled, so it is not in the enabled list.
        self.pm_out.write_text("package:com.swonal.kiosk\npackage:com.termux\n")
        self.env = dict(
            os.environ,
            SWONAL_DAEMON_DIR=str(tmp_path),
            SWONAL_DAEMON_LOG=str(self.log),
            SWONAL_SUPERVISOR_PIDFILE=str(self.pidfile),
            SWONAL_SUPERVISOR_STOPFILE=str(self.stopfile),
            SWONAL_DAEMON_CMD="sh " + str(fake),
            SWONAL_RESTART_DELAY="0",
            SWONAL_RESTART_DELAY_MAX="60",
            SWONAL_RESTART_WINDOW="60",
            SWONAL_STOP_TIMEOUT="5",
            FAKE_STARTS=str(self.starts),
            FAKE_MODE=str(self.mode),
            SWONAL_PM=str(fake_pm),
            FAKE_PM_OUT=str(self.pm_out),
            FAKE_PM_FAIL=str(self.pm_fail),
            FAKE_PM_CALLS=str(self.pm_calls),
            SWONAL_LIBRESPOT_LOG=str(self.librespot_log),
            # Stand-ins: only root may lower its own oom_score_adj. One test uses the real /proc files.
            SWONAL_OOM_SCORE_ADJ_FILE=str(self.oom_score_adj),
            SWONAL_DAEMON_OOM_SCORE_ADJ_FILE=str(self.daemon_oom_score_adj),
        )
        self.procs = []

    def set_mode(self, mode):
        self.mode.write_text(mode)

    def start(self, **env):
        e = dict(self.env, **{k: str(v) for k, v in env.items()})
        p = subprocess.Popen(
            self.shell + [str(SUPERVISOR), "run"],
            env=e,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        self.procs.append(p)
        return p

    def command(self, *args, timeout=30):
        return subprocess.run(
            self.shell + [str(SUPERVISOR)] + list(args), env=self.env, capture_output=True, text=True, timeout=timeout
        )

    def daemon_pids(self):
        if not self.starts.exists():
            return []
        return [int(line.split()[1]) for line in self.starts.read_text().splitlines() if line.startswith("start ")]

    def terms(self):
        if not self.starts.exists():
            return []
        return [int(line.split()[1]) for line in self.starts.read_text().splitlines() if line.startswith("term ")]

    def log_text(self):
        return self.log.read_text() if self.log.exists() else ""

    def delays(self):
        """The restart delays the supervisor logged, in order."""
        return [int(d) for d in re.findall(r"; restarting in (\d+) s", self.log_text())]

    def wait_log(self, text, timeout=10.0):
        _wait_for(lambda: text in self.log_text(), timeout, repr(text) + " in the log")

    def wait_starts(self, n, timeout=10.0):
        _wait_for(lambda: len(self.daemon_pids()) >= n, timeout, "%d daemon start(s)" % n)

    def wait_mode(self, pid, mode, timeout=10.0):
        """Wait until daemon `pid` has read its mode, and check it read `mode`."""
        line = re.compile(rf"^mode {pid} (\S+)$", re.MULTILINE)
        _wait_for(lambda: line.search(self.starts.read_text()), timeout, f"daemon {pid} to read its mode")
        assert line.search(self.starts.read_text()).group(1) == mode

    def trimmer(self, sup_pid, daemon):
        """The (trimmer, its child) pids of supervisor `sup_pid`, once it has exactly one of each: the child is its sleep,
        or the tail or cat of a trim that blocks.

        The trimmer is the supervisor's only live child besides the daemon (a daemon that hangs keeps the
        supervisor in `wait`, so no short-lived child of its own is running). An earlier trimmer that has
        ended is a zombie, which `_children` leaves out; callers wait for one still running first.
        """
        found = []

        def one():
            others = [c for c in _children(sup_pid) if c != daemon]
            if len(others) != 1:
                return False
            sleeps = _children(others[0])
            if len(sleeps) != 1:
                return False
            found[:] = [others[0], sleeps[0]]
            return True

        _wait_for(one, what="the supervisor's one trimmer and its sleep")
        return tuple(found)

    def cleanup(self):
        for p in self.procs:
            if p.poll() is None:
                # SIGTERM first, so the supervisor also stops its trimmer.
                p.terminate()
                try:
                    p.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    p.kill()
                    p.wait()
        for pid in self.daemon_pids():
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass


@pytest.fixture(params=SHELLS)
def rig(request, tmp_path):
    r = Rig(tmp_path, request.param)
    yield r
    r.cleanup()


def test_restarts_the_daemon_after_it_is_killed(rig):
    rig.set_mode("hang")
    sup = rig.start()
    rig.wait_starts(1)
    _wait_for(lambda: rig.pidfile.exists(), what="pidfile")
    assert rig.pidfile.read_text().strip() == str(sup.pid)
    first = rig.daemon_pids()[0]

    os.kill(first, signal.SIGKILL)
    rig.wait_starts(2, timeout=5)

    assert re.search(r"\[WARNING\] tonal-daemon\.supervisor: daemon exited \(status 137, signal 9\) after \d+ s; "
                     r"restarting in 0 s\n", rig.log_text())
    # A single crash asks the package manager once (it is slow on the Tonal), before the delay.
    assert rig.pm_calls.read_text().splitlines() == ["call"]
    second = rig.daemon_pids()[1]
    assert second != first and _alive(second)
    assert sup.poll() is None


def test_stop_ends_supervisor_and_daemon_with_sigterm_and_no_restart(rig):
    rig.set_mode("hang")
    sup = rig.start()
    rig.wait_starts(1)
    _wait_for(lambda: rig.pidfile.exists(), what="pidfile")
    daemon = rig.daemon_pids()[0]

    result = rig.command("stop")

    assert result.returncode == 0
    sup.wait(timeout=5)
    assert rig.terms() == [daemon], "the daemon gets SIGTERM, so it can turn resistance off"
    assert not _alive(daemon)
    assert not rig.pidfile.exists()
    time.sleep(0.5)
    assert len(rig.daemon_pids()) == 1, "no restart after a planned stop"
    assert "the daemon will not be restarted" in rig.log_text()


def test_stop_sends_sigkill_when_the_daemon_ignores_sigterm(rig):
    rig.set_mode("ignore-term")
    sup = rig.start(SWONAL_STOP_TIMEOUT=1)
    rig.wait_starts(1)
    _wait_for(lambda: rig.pidfile.exists(), what="pidfile")
    daemon = rig.daemon_pids()[0]

    rig.env["SWONAL_STOP_TIMEOUT"] = "1"
    assert rig.command("stop").returncode == 0

    sup.wait(timeout=5)
    _wait_for(lambda: not _alive(daemon), timeout=5, what="daemon gone")
    assert "status 137, signal 9" in rig.log_text()


def test_a_daemon_that_cannot_start_is_retried_forever_with_a_growing_capped_delay(rig):
    # Before, the supervisor gave up for good after 5 restarts within 60 s.
    rig.set_mode("exit")
    sup = rig.start(SWONAL_RESTART_DELAY=0, SWONAL_RESTART_DELAY_MAX=2)

    rig.wait_starts(7, timeout=20)

    assert sup.poll() is None, "still supervising"
    assert rig.pidfile.read_text().strip() == str(sup.pid)
    # A 0 s base still backs off: the first quick exit restarts at once, then 1 s, doubling up to the cap.
    assert rig.delays()[:6] == [0, 1, 2, 2, 2, 2]
    log = rig.log_text()
    assert log.count("[CRITICAL]") == 1, "the cap is logged once, not on every restart"
    critical = ("[CRITICAL] tonal-daemon.supervisor: daemon keeps exiting before it comes up (3 times in a row); "
                "restarting it every 2 s until it stays up")
    assert critical in log
    assert log.index("restarting in 2 s (3 quick exits in a row)\n") < log.index(critical), "logged after its exit"
    assert "restarting in 2 s (5 quick exits in a row)" in log
    assert "giving up" not in log


def test_a_run_that_lasts_the_window_resets_the_delay(rig):
    rig.set_mode("hang")
    sup = rig.start(SWONAL_RESTART_DELAY=0, SWONAL_RESTART_DELAY_MAX=8, SWONAL_RESTART_WINDOW=4)

    # Three quick exits: the delay grows 0, 1, 2.
    for n in range(1, 4):
        rig.wait_starts(n)
        os.kill(rig.daemon_pids()[n - 1], signal.SIGKILL)
    rig.wait_starts(4, timeout=5)
    # The fourth daemon stays up longer than the window, so its exit starts again at the base delay...
    time.sleep(5)
    os.kill(rig.daemon_pids()[3], signal.SIGKILL)
    rig.wait_starts(5, timeout=5)
    # ...and the next quick exit doubles from there.
    os.kill(rig.daemon_pids()[4], signal.SIGKILL)
    rig.wait_starts(6, timeout=5)

    assert rig.delays() == [0, 1, 2, 0, 1]
    log = rig.log_text()
    # The exit that ended the long run is not a quick one, so the count starts again with the next exit.
    assert re.findall(r"\((\d+) quick exits in a row\)", log) == ["2", "3"]
    assert "[CRITICAL]" not in log
    assert sup.poll() is None


def test_a_daemon_that_came_up_restarts_after_the_base_delay_however_short_its_run(rig):
    # uvicorn logs "Uvicorn running on ..." once the motor bring-up (resistance off first) is done and its port is
    # open, so from then on apps can connect and the daemon may hold an engaged weight: no grown delay.
    rig.set_mode("hang")
    sup = rig.start(SWONAL_RESTART_DELAY=0, SWONAL_RESTART_DELAY_MAX=8)

    # Two daemons that never come up: the delay grows 0, 1.
    rig.wait_starts(1)
    os.kill(rig.daemon_pids()[0], signal.SIGKILL)
    rig.wait_starts(2, timeout=5)
    # Switch only once the second has read "hang", or it could come up itself.
    rig.wait_mode(rig.daemon_pids()[1], "hang")
    rig.set_mode("up")
    os.kill(rig.daemon_pids()[1], signal.SIGKILL)
    # The third comes up and dies well inside the 60 s window: back to the base delay.
    rig.wait_starts(3, timeout=5)
    third = rig.daemon_pids()[2]
    _wait_for(lambda: f"up {third}" in rig.starts.read_text(), what="the third daemon's startup")
    rig.set_mode("hang")
    os.kill(third, signal.SIGKILL)
    # The fourth doesn't come up (the third's startup line before it doesn't count): it doubles from there.
    rig.wait_starts(4, timeout=5)
    os.kill(rig.daemon_pids()[3], signal.SIGKILL)
    rig.wait_starts(5, timeout=5)

    assert rig.delays() == [0, 1, 0, 1]
    assert re.findall(r"\((\d+) quick exits in a row\)", rig.log_text()) == ["2"]
    assert sup.poll() is None


def test_a_quick_exit_grows_the_delay_only_on_positive_evidence(rig):
    # A run counts as a quick exit only if the supervisor's own "daemon started" line for it is in the log and uvicorn's
    # line is not. A log cut during the run loses that line: unknown, so the base delay, not a doubled one.
    rig.set_mode("hang")
    rig.start(SWONAL_RESTART_DELAY=1)
    for n in (1, 2):
        rig.wait_starts(n)
        pid = rig.daemon_pids()[n - 1]
        rig.wait_log(f"daemon started (pid {pid})")
        rig.log.write_text("")
        os.kill(pid, signal.SIGKILL)
    rig.wait_starts(3)
    pid = rig.daemon_pids()[2]
    rig.wait_log(f"daemon started (pid {pid})")
    os.kill(pid, signal.SIGKILL)
    rig.wait_log("restarting in 2 s")
    # Only the lines since the second cut: its exit's delay, then the third's, a quick exit on the evidence.
    assert rig.delays() == [1, 2]


def test_a_quick_exit_whose_log_read_fails_keeps_the_base_delay(rig):
    # A read of the run's lines that fails partway, after this run's start line, is no evidence: the base delay. (A
    # pipeline into grep would find the start line and lose tail's failure.)
    if not _runs_from_path(rig, "tail"):
        pytest.skip("this shell runs its own tail, not the one on PATH")
    fake_tail = _fake_bin(rig) / "tail"
    fake_tail.write_text(
        "#!/bin/sh\n"
        f'case "$2" in +*) {shutil.which("tail")} "$@"; exit 1 ;; esac\n'
        f'exec {shutil.which("tail")} "$@"\n'
    )
    fake_tail.chmod(0o755)
    rig.start(PATH=_path_with(fake_tail.parent), SWONAL_RESTART_DELAY=1)
    # A doubled delay would only reach the 4th start after 1 + 2 + 4 s.
    rig.wait_starts(4, timeout=6.5)
    assert rig.delays()[:3] == [1, 1, 1]


@pytest.mark.skipif(not hasattr(os, "geteuid") or os.geteuid() == 0, reason="needs a non-root user: root reads any file")
def test_a_quick_exit_with_an_unreadable_log_keeps_the_base_delay(rig):
    rig.log.write_text("")
    rig.log.chmod(0o200)
    try:
        rig.start(SWONAL_RESTART_DELAY=1)
        # A doubled delay would only reach the 4th start after 1 + 2 + 4 s.
        rig.wait_starts(4, timeout=6.5)
    finally:
        rig.log.chmod(0o600)
    assert rig.delays()[:3] == [1, 1, 1]


def test_a_daemon_that_cannot_bind_its_port_still_backs_off(rig):
    # Its app startup finished ("Application startup complete."), but it never served: not "came up".
    rig.set_mode("bind-fail")
    sup = rig.start(SWONAL_RESTART_DELAY=0, SWONAL_RESTART_DELAY_MAX=2)

    rig.wait_starts(4, timeout=10)
    rig.wait_log("restarting in 2 s")

    assert rig.delays()[:3] == [0, 1, 2]
    assert "[CRITICAL] tonal-daemon.supervisor: daemon keeps exiting before it comes up" in rig.log_text()
    assert sup.poll() is None


def test_the_started_line_the_supervisor_looks_for_is_what_uvicorn_logs():
    uvicorn_server = pytest.importorskip("uvicorn.server")
    marker = re.search(r'^STARTED_LINE="([^"]+)"$', SUPERVISOR.read_text(), re.MULTILINE).group(1)
    assert marker == "Uvicorn running on "
    assert '"' + marker in inspect.getsource(uvicorn_server), "uvicorn logs it once it serves"


def test_stop_during_a_long_restart_delay_is_handled_at_once(rig):
    rig.set_mode("exit")
    sup = rig.start(SWONAL_RESTART_DELAY=30)
    rig.wait_log("restarting in 30 s")

    started = time.monotonic()
    assert rig.command("stop").returncode == 0
    assert sup.wait(timeout=5) == 0

    assert time.monotonic() - started < 5, "the stop must not wait for the delay to run out"
    assert f"supervisor pid {sup.pid} stopped; the daemon will not be restarted" in rig.log_text()
    assert len(rig.daemon_pids()) == 1
    assert not rig.pidfile.exists()


def test_stop_file_created_during_the_restart_delay_prevents_the_restart(rig):
    rig.set_mode("exit")
    sup = rig.start(SWONAL_RESTART_DELAY=2)
    rig.wait_log("restarting in 2 s")

    rig.stopfile.write_text("")

    assert sup.wait(timeout=5) == 0
    assert len(rig.daemon_pids()) == 1
    assert f"stop file {rig.stopfile} present, not restarting" in rig.log_text()
    assert not rig.pidfile.exists()


def test_stock_tonal_taking_the_motor_during_a_backoff_prevents_the_restart(rig):
    rig.set_mode("exit")
    sup = rig.start(SWONAL_RESTART_DELAY=1, SWONAL_RESTART_DELAY_MAX=4)
    # The second quick exit waits longer than the base delay; Stock Tonal is enabled meanwhile.
    rig.wait_log("restarting in 2 s")
    rig.pm_out.write_text("package:com.swonal.kiosk\npackage:com.riptlabs.mcb.service\n")

    assert sup.wait(timeout=6) == 0
    assert len(rig.daemon_pids()) == 2
    assert "not restarting it: com.riptlabs.mcb.service is enabled, so Stock Tonal owns the motor" in rig.log_text()
    assert not rig.pidfile.exists()


def test_bad_delay_settings_fall_back_to_the_defaults(rig):
    # Shell arithmetic is integer-only: a fractional or malformed value must not stop the supervisor.
    rig.set_mode("hang")
    sup = rig.start(SWONAL_RESTART_DELAY="0.5", SWONAL_RESTART_DELAY_MAX="x", SWONAL_RESTART_WINDOW="08")
    rig.wait_starts(1)
    rig.wait_log("daemon started")

    assert ("(restart after 2 s, doubled after each further exit before the daemon came up, up to 60 s)"
            in rig.log_text())
    os.kill(rig.daemon_pids()[0], signal.SIGKILL)
    rig.wait_starts(2, timeout=6)
    # A second quick exit doubles the delay: had 0.5 been kept, $(( )) would have ended the supervisor under dash.
    os.kill(rig.daemon_pids()[1], signal.SIGKILL)
    rig.wait_log("restarting in 4 s")
    assert rig.delays() == [2, 4]
    assert sup.poll() is None


def test_stop_file_lets_the_daemon_exit_without_a_restart(rig):
    rig.set_mode("hang")
    sup = rig.start()
    rig.wait_starts(1)
    _wait_for(lambda: rig.pidfile.exists(), what="pidfile")
    rig.stopfile.write_text("")

    os.kill(rig.daemon_pids()[0], signal.SIGKILL)

    assert sup.wait(timeout=5) == 0
    time.sleep(0.5)
    assert len(rig.daemon_pids()) == 1
    assert "stop file" in rig.log_text() and "not restarting" in rig.log_text()
    assert not rig.pidfile.exists()


def test_a_second_supervisor_replaces_the_first(rig):
    rig.set_mode("hang")
    first_sup = rig.start()
    rig.wait_starts(1)
    _wait_for(lambda: rig.pidfile.exists(), what="pidfile")
    first_daemon = rig.daemon_pids()[0]

    second_sup = rig.start()

    first_sup.wait(timeout=10)
    rig.wait_starts(2)
    _wait_for(lambda: rig.pidfile.read_text().strip() == str(second_sup.pid) if rig.pidfile.exists() else False,
              what="second supervisor's pidfile")
    assert rig.terms() == [first_daemon]
    alive = [p for p in rig.daemon_pids() if _alive(p)]
    assert len(alive) == 1 and alive[0] != first_daemon, "exactly one daemon, run by the new supervisor"
    assert second_sup.poll() is None


def test_no_restart_while_stock_tonal_owns_the_motor(rig):
    rig.set_mode("hang")
    sup = rig.start()
    rig.wait_starts(1)
    _wait_for(lambda: rig.pidfile.exists(), what="pidfile")
    # The kiosk switched to Stock Tonal (or Take over motor on boot is off): the stock service is enabled.
    rig.pm_out.write_text("package:com.swonal.kiosk\npackage:com.riptlabs.mcb.service\n")

    os.kill(rig.daemon_pids()[0], signal.SIGKILL)

    assert sup.wait(timeout=5) == 0
    time.sleep(0.5)
    assert len(rig.daemon_pids()) == 1
    assert "not restarting it: com.riptlabs.mcb.service is enabled, so Stock Tonal owns the motor" in rig.log_text()
    assert not rig.pidfile.exists()


def test_a_similar_package_name_is_not_the_stock_motor_service(rig):
    rig.pm_out.write_text("package:com.riptlabs.mcb.service.helper\n")
    rig.set_mode("hang")
    rig.start()
    rig.wait_starts(1)

    os.kill(rig.daemon_pids()[0], signal.SIGKILL)

    rig.wait_starts(2, timeout=5)


def test_restarts_when_pm_fails(rig):
    # If the package manager can't answer, restart: the daemon that died may be holding resistance.
    rig.pm_fail.write_text("")
    rig.pm_out.write_text("package:com.riptlabs.mcb.service\n")
    rig.set_mode("hang")
    rig.start()
    rig.wait_starts(1)

    os.kill(rig.daemon_pids()[0], signal.SIGKILL)

    rig.wait_starts(2, timeout=5)


def test_status_reports_the_running_supervisor(rig):
    assert rig.command("status").returncode == 1
    rig.set_mode("hang")
    sup = rig.start()
    _wait_for(lambda: rig.pidfile.exists(), what="pidfile")

    result = rig.command("status")

    assert result.returncode == 0 and result.stdout.strip() == str(sup.pid)


def test_stale_pidfile_is_not_trusted(rig):
    # A pidfile left behind by a supervisor that was SIGKILLed: its pid now belongs to something else.
    other = subprocess.Popen(["sleep", "30"])
    try:
        rig.pidfile.write_text(str(other.pid))
        assert rig.command("status").returncode == 1
        rig.set_mode("hang")
        rig.start()
        rig.wait_starts(1)
        assert other.poll() is None, "the stop step must not kill a pid that is not a supervisor"
    finally:
        other.kill()
        other.wait()


def test_log_is_rotated_before_each_start(rig):
    rig.log.write_text("".join("old line %d\n" % i for i in range(5000)))
    inode = rig.log.stat().st_ino
    rig.set_mode("hang")
    rig.start(SWONAL_LOG_MAX_BYTES=1000)
    rig.wait_starts(1)
    _wait_for(lambda: "daemon started" in rig.log_text(), what="start line")

    lines = rig.log_text().splitlines()
    assert len(lines) <= 2002, "the last 2000 lines are kept, then the trim and start lines"
    assert "old line 4999" in lines and "old line 2999" not in lines
    assert f"trimmed {rig.log} to its last 2000 lines" in rig.log_text()
    assert rig.log.stat().st_ino == inode, "trimmed in place"


def test_start_daemon_stops_the_old_supervisor_before_the_daemon_and_starts_a_new_one():
    text = START_DAEMON.read_text()
    stop = text.index('sh "$SUPERVISOR" stop')
    pkill = text.index('pkill -9 -f "python3 -m src.main"')
    run = text.index('nohup sh "$SUPERVISOR" run')
    assert stop < pkill < run
    # Without the supervisor file (an older install) the daemon is still started directly.
    assert 'nohup python3 -m src.main >> /data/swonal/daemon.log' in text


@pytest.mark.parametrize("script", [SUPERVISOR, START_DAEMON], ids=lambda p: p.name)
@pytest.mark.parametrize("shell", SHELLS)
def test_scripts_parse_under_posix_shells(shell, script):
    result = subprocess.run(shell + ["-n", str(script)], capture_output=True, text=True)
    assert result.returncode == 0, result.stderr


def test_a_stopped_daemon_is_not_restarted(rig):
    """SIGSTOP / SIGCONT on the daemon must not look like an exit (no second daemon next to it)."""
    rig.set_mode("hang")
    sup = rig.start()
    rig.wait_starts(1)
    daemon = rig.daemon_pids()[0]
    os.kill(daemon, signal.SIGSTOP)
    time.sleep(1.0)
    os.kill(daemon, signal.SIGCONT)
    time.sleep(1.0)
    assert rig.daemon_pids() == [daemon]
    assert _alive(daemon) and sup.poll() is None
    assert "daemon exited" not in rig.log_text()


def test_an_early_return_from_wait_while_the_daemon_lives_is_not_an_exit(rig):
    """Android's mksh returns from `wait` (status 128) when the child is only stopped or continued.

    Emulate that: the first `wait` returns 128 at once without reaping. The supervisor must check that
    the daemon is gone before it restarts it (it started a second daemon next to a paused one on a V1).
    """
    rig.set_mode("hang")
    flag = rig.log.parent / "early_wait_done"
    # Only the wait for the daemon: the trimmer waits for its sleep at about the same time, in a subshell.
    shim = (
        'wait() { if [ ! -e "%s" ] && [ "$1" = "$child" ]; then : > "%s"; sleep 0.3; return 128; fi; '
        'command wait "$@"; }; '
        "set -- run; . %s"
    ) % (flag, flag, SUPERVISOR)
    p = subprocess.Popen(
        rig.shell + ["-c", shim],
        env=rig.env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    rig.procs.append(p)
    rig.wait_starts(1)
    _wait_for(lambda: flag.exists(), what="the emulated early wait")
    time.sleep(1.5)
    assert len(rig.daemon_pids()) == 1, rig.log_text()
    assert "daemon exited" not in rig.log_text()
    os.kill(rig.daemon_pids()[0], signal.SIGKILL)
    rig.wait_starts(2, timeout=5)
    assert "daemon exited (status 137, signal 9)" in rig.log_text()


def _numbers(text, prefix):
    """The counters on the fake daemon's lines that start with `prefix` (a regex, e.g. "spew 123")."""
    return [int(m) for m in re.findall(rf"^{prefix} (\d+)$", text, re.MULTILINE)]


@needs_proc
def test_logs_are_trimmed_in_place_while_the_daemon_keeps_writing(rig):
    # Before, daemon.log was cut only before a start and librespot's log only at boot: a daemon that ran for weeks
    # while logging a fault every second could fill /data.
    rig.set_mode("spew")
    sup = rig.start(SWONAL_LOG_MAX_BYTES=2000, SWONAL_LOG_KEEP_LINES=20, SWONAL_LOG_TRIM_INTERVAL=1,
                    SWONAL_RESTART_WINDOW=1)
    rig.wait_starts(1)
    daemon = rig.daemon_pids()[0]
    rig.wait_mode(daemon, "spew")
    _wait_for(lambda: rig.librespot_log.exists(), what="librespot's log")
    inodes = (rig.log.stat().st_ino, rig.librespot_log.stat().st_ino)

    rig.wait_log(f"trimmed {rig.log} to its last 20 lines")
    rig.wait_log(f"trimmed {rig.librespot_log} to its last 20 lines")
    # The daemon goes on writing into the trimmed files: the same files, not unlinked copies of them (where a mv
    # would leave it, still filling /data).
    _wait_for(lambda: f"spew {daemon} 1\n" not in rig.log_text(), what="the daemon's first lines trimmed away")
    # `or [0]`: a read can land between a trim's truncate and its copy.
    trimmed_at = max(_numbers(rig.log_text(), rf"spew {daemon}") or [0])
    _wait_for(lambda: max(_numbers(rig.log_text(), rf"spew {daemon}") or [0]) > trimmed_at + 50, what="more daemon output")
    assert os.readlink(f"/proc/{daemon}/fd/2") == str(rig.log)
    assert os.readlink(f"/proc/{daemon}/fd/3") == str(rig.librespot_log)
    assert (rig.log.stat().st_ino, rig.librespot_log.stat().st_ino) == inodes
    assert rig.daemon_pids() == [daemon] and sup.poll() is None, "the daemon was not restarted"

    assert rig.command("stop").returncode == 0
    sup.wait(timeout=5)
    for path, prefix in ((rig.log, rf"spew {daemon}"), (rig.librespot_log, rf"librespot {daemon}")):
        text = path.read_text()
        assert "\0" not in text, "no hole: every writer appends"
        assert len(text) < 20000, "kept in bounds"
        numbers = _numbers(text, prefix)
        # The last trim's kept lines and everything after them. Like logrotate's copytruncate, a trim loses what the
        # daemon writes between tail's read and the truncation (a line or so here), never more.
        assert len(numbers) >= 20, path.name
        missing = set(range(min(numbers), max(numbers) + 1)) - set(numbers)
        assert len(missing) <= 10, (path.name, sorted(missing))
        assert _no_trim_leftovers(path)


def test_trimming_does_not_change_whether_a_daemon_came_up(rig):
    # came_up looks for uvicorn's started line after the log's line count before the start, so a trim during a short
    # run could hide it: that daemon would count as a quick exit and wait a grown delay while it may hold weight.
    rig.set_mode("spew")
    # A 5 s window: the short runs below last about 1-2 s, well clear of it in whole seconds.
    sup = rig.start(SWONAL_RESTART_DELAY=0, SWONAL_RESTART_DELAY_MAX=8, SWONAL_RESTART_WINDOW=5,
                    SWONAL_LOG_MAX_BYTES=500, SWONAL_LOG_KEEP_LINES=5, SWONAL_LOG_TRIM_INTERVAL=1)
    librespot_trim = f"trimmed {rig.librespot_log} to its last 5 lines"
    delays = []

    def kill_after_a_trim(n, mode, next_mode):
        """Let daemon n run until the trimmer trimmed librespot's log in its run, kill it, note the delay."""
        rig.wait_starts(n, timeout=5)
        pid = rig.daemon_pids()[n - 1]
        rig.wait_mode(pid, mode)
        rig.set_mode(next_mode)
        rig.wait_log(f"daemon started (pid {pid})")
        trims = rig.log_text().count(librespot_trim)
        _wait_for(lambda: rig.log_text().count(librespot_trim) > trims, what="a trim in this run")
        # Far more than 5 lines since its start, yet its first line is still there: daemon.log was not trimmed.
        assert len(_numbers(rig.log_text(), rf"spew {pid}")) > 5
        assert f"spew {pid} 1\n" in rig.log_text(), "daemon.log is left alone in a short run"
        os.kill(pid, signal.SIGKILL)
        # Read the delay now: the trim before the next start keeps only the last 5 lines.
        rig.wait_starts(n + 1, timeout=5)
        delays.append(rig.delays()[-1])

    kill_after_a_trim(1, "spew", "up-spew")
    # The second comes up, then writes far more than 5 lines. Had daemon.log been trimmed, its started line would be
    # gone and it would count as a quick exit (a 1 s delay instead of 0).
    kill_after_a_trim(2, "up-spew", "spew")
    # The third never comes up: the second's started line before its start doesn't count.
    kill_after_a_trim(3, "spew", "spew")
    # The fourth runs past the window, so daemon.log is trimmed during its run; it came up.
    fourth = rig.daemon_pids()[3]
    rig.wait_mode(fourth, "spew")
    rig.wait_log(f"spew {fourth} 1\n")
    _wait_for(lambda: f"spew {fourth} 1\n" not in rig.log_text(), what="daemon.log trimmed in the fourth run")
    os.kill(fourth, signal.SIGKILL)
    rig.wait_starts(5, timeout=5)
    delays.append(rig.delays()[-1])

    assert delays == [0, 0, 1, 0]
    assert sup.poll() is None


def test_a_daemon_that_dies_at_once_is_still_restarted(rig):
    # A daemon command that fails at once (python3 missing, or its exec failing for memory): its trimmer is stopped
    # microseconds after it was forked. A SIGTERM that reaches the trimmer before it has set its own trap is lost (dash,
    # mksh and BusyBox ash catch it with the handler inherited from the supervisor, then reset it), and the supervisor
    # must not then wait for it for good. The same goes for the trimmer's sleep, which the trimmer may signal just after
    # forking it (see test_the_trimmer_ends_its_sleep_with_a_signal_that_cannot_be_lost).
    sup = rig.start(SWONAL_DAEMON_CMD=rig.dir / "no-such-daemon", SWONAL_RESTART_DELAY=0, SWONAL_RESTART_DELAY_MAX=1)
    # On one CPU the supervisor usually runs on until it signals the trimmer before the trimmer runs at all.
    if hasattr(os, "sched_setaffinity"):
        os.sched_setaffinity(sup.pid, {min(os.sched_getaffinity(0))})

    _wait_for(lambda: rig.log_text().count("] tonal-daemon.supervisor: daemon started") >= 8, timeout=20,
              what="8 daemon starts")
    assert sup.poll() is None
    # A trimmer that lost its SIGTERM would stay until the supervisor is gone, and the stop waits for every
    # trimmer: the stop command then has to SIGKILL the supervisor after STOP_TIMEOUT + 5 s.
    assert rig.command("stop").returncode == 0
    assert sup.wait(timeout=5) == 0
    assert f"supervisor pid {sup.pid} stopped" in rig.log_text()


def _fake_bin(rig):
    """A directory to put first on the supervisor's PATH, for stand-ins of the commands it runs."""
    fake_bin = rig.dir / "bin"
    fake_bin.mkdir(exist_ok=True)
    return fake_bin


def _path_with(fake_bin):
    return f"{fake_bin}{os.pathsep}{os.environ.get('PATH', '')}"


@needs_proc
def test_the_trimmer_ends_its_sleep_with_a_signal_that_cannot_be_lost(rig):
    # A sleep forked a moment before is still a copy of the trimmer until it runs `sleep`, and the trimmer's TERM trap
    # catches a SIGTERM sent to it then and loses it (seen under dash): the trimmer then waited out its sleep (and the
    # supervisor, which then waited for its trimmer, didn't restart the daemon). A `sleep` that ignores SIGTERM stands
    # in for that, so the trimmer must end its sleep with SIGKILL: else it waits out the sleep, or, when the trap broke
    # its wait, leaves the sleep running.
    fake_sleep = _fake_bin(rig) / "sleep"
    fake_sleep.write_text(f"#!/bin/sh\ntrap '' TERM\nexec {shutil.which('sleep')} \"$@\"\n")
    fake_sleep.chmod(0o755)
    rig.set_mode("hang")
    sup = rig.start(PATH=_path_with(fake_sleep.parent), SWONAL_LOG_TRIM_INTERVAL=37)
    rig.wait_starts(1)
    first = rig.daemon_pids()[0]
    trimmer, sleep = rig.trimmer(sup.pid, first)

    os.kill(first, signal.SIGKILL)
    rig.wait_starts(2, timeout=5)
    # Far less than the 37 s the sleep would last.
    _wait_for(lambda: not _alive(trimmer) and not _alive(sleep), timeout=2, what="the first trimmer and its sleep gone")
    assert sup.poll() is None


def _runs_from_path(rig, name):
    """Whether the rig's shell runs `name` from PATH (BusyBox may run its own applet instead)."""
    probe = rig.dir / "probe"
    probe.mkdir(exist_ok=True)
    marker = rig.dir / f"probe_{name}"
    script = probe / name
    script.write_text(f'#!/bin/sh\ntouch "{marker}"\n')
    script.chmod(0o755)
    subprocess.run(
        rig.shell + ["-c", f"{name} < /dev/null > /dev/null 2>&1"],
        env=dict(rig.env, PATH=_path_with(probe)),
        timeout=10,
        check=False,
    )
    return marker.exists()


def _wait_loop(release_file):
    """Shell lines that wait for `release_file` (at most 45 s), standing in for stalled I/O."""
    return (
        "        n=0\n"
        f'        while [ ! -e "{release_file}" ] && [ "$n" -lt 900 ]; do\n'
        f"            {shutil.which('sleep')} 0.05\n"
        "            n=$((n + 1))\n"
        "        done\n"
    )


class _BlockingTail:
    """A `tail` on PATH that blocks on one log until `release()`: a trim stuck before it has emptied the log."""

    def __init__(self, rig, target):
        if not _runs_from_path(rig, "tail"):
            pytest.skip("this shell runs its own tail, not the one on PATH")
        self.calls = rig.dir / "tail_calls"
        self.release_file = rig.dir / "tail_release"
        self.bin = _fake_bin(rig)
        fake_tail = self.bin / "tail"
        fake_tail.write_text(
            "#!/bin/sh\n"
            'case "$*" in\n'
            f'    *"{target}"*)\n'
            f'        echo "$$" >> "{self.calls}"\n'
            + _wait_loop(self.release_file)
            + "        ;;\n"
            "esac\n"
            f'exec {shutil.which("tail")} "$@"\n'
        )
        fake_tail.chmod(0o755)

    def count(self):
        return len(self.calls.read_text().split()) if self.calls.exists() else 0

    def release(self):
        self.release_file.touch()


class _BlockingCopyBack:
    """A `cat` on PATH that blocks one log's copy back until `release()`: a trim stuck after it has emptied the log.

    `tail_calls()` counts the trims of that log that started, `copy_backs()` those whose copy back completed (counted
    outside the log, where a trim can't cut them)."""

    def __init__(self, rig, target):
        if not _runs_from_path(rig, "tail") or not _runs_from_path(rig, "cat"):
            pytest.skip("this shell runs its own tail or cat, not the ones on PATH")
        self.calls = rig.dir / "tail_calls"
        self.in_copy_back = rig.dir / "in_copy_back"
        self.copied_back = rig.dir / "copied_back"
        self.release_file = rig.dir / "cat_release"
        self.bin = _fake_bin(rig)
        (self.bin / "tail").write_text(
            "#!/bin/sh\n"
            f'case "$*" in *"{target}"*) echo "$$" >> "{self.calls}" ;; esac\n'
            f'exec {shutil.which("tail")} "$@"\n'
        )
        (self.bin / "cat").write_text(
            "#!/bin/sh\n"
            'case "$1" in\n'
            f'    "{target}.tmp."*)\n'
            f'        touch "{self.in_copy_back}"\n'
            + _wait_loop(self.release_file)
            + f'        {shutil.which("cat")} "$@" || exit\n'
            f'        echo done >> "{self.copied_back}"\n'
            "        exit 0\n"
            "        ;;\n"
            "esac\n"
            f'exec {shutil.which("cat")} "$@"\n'
        )
        for name in ("tail", "cat"):
            (self.bin / name).chmod(0o755)

    def tail_calls(self):
        return len(self.calls.read_text().split()) if self.calls.exists() else 0

    def copy_backs(self):
        return len(self.copied_back.read_text().split()) if self.copied_back.exists() else 0

    def release(self):
        self.release_file.touch()


PADDING = "".join(f"padding line {i}\n" for i in range(3000))


@needs_proc
@pytest.mark.parametrize("which", ["librespot", "daemon"])
def test_a_trim_that_blocks_does_not_hold_up_the_restart(rig, which):
    # Log I/O must never come before a restart: the board holds its last resistance until the daemon is back. A trim
    # stuck in its copy back (the log already emptied) is told to stop but finishes first. The restart must not wait for
    # it; the next run's trimmer (and, for daemon.log, the pre-start trim) must not trim next to it; once released, it
    # copies its lines back and ends, and the next trimmer trims the log again. For daemon.log, a run started while that
    # trim may still move its lines counts as having come up: its quick exit gets the base delay, not a doubled one.
    target = rig.librespot_log if which == "librespot" else rig.log
    block = _BlockingCopyBack(rig, target)
    rig.set_mode("hang")
    sup = rig.start(
        PATH=_path_with(block.bin),
        SWONAL_LOG_MAX_BYTES=1000,
        # A trimmed log is then under the limit, until more lines come.
        SWONAL_LOG_KEEP_LINES=5,
        SWONAL_LOG_TRIM_INTERVAL=1,
        SWONAL_RESTART_WINDOW=2,
        SWONAL_RESTART_DELAY=1,
    )
    rig.wait_starts(1)
    first = rig.daemon_pids()[0]
    if which == "daemon":
        with open(rig.log, "a") as f:
            f.write(PADDING)
    else:
        # Once the run has reached the window, so the stopped trimmer may be trimming daemon.log ("pid:log").
        time.sleep(2.2)
        rig.librespot_log.write_text(PADDING)
    _wait_for(block.in_copy_back.exists, timeout=8, what="the trim to block in its copy back")
    blocked, _ = rig.trimmer(sup.pid, first)
    # More lines come: the log is over the limit again, and neither the pre-start trim nor the next run's trimmer may
    # trim it (nor, for librespot's log, daemon.log) while the stopped trimmer runs.
    with open(target, "a") as f:
        f.write(PADDING)
    if which == "librespot":
        with open(rig.log, "a") as f:
            f.write(PADDING)

    os.kill(first, signal.SIGKILL)
    rig.wait_starts(2, timeout=3)
    if which == "daemon":
        # Run 2 started while the blocked trimmer may still move daemon.log's lines.
        os.kill(rig.daemon_pids()[1], signal.SIGKILL)
        rig.wait_starts(3, timeout=3)
        assert "; restarting in 2 s" not in rig.log_text()
        assert rig.log_text().count("; restarting in 1 s") == 2
    time.sleep(3.5)
    assert block.tail_calls() == 1, "nothing trims next to the blocked trim"
    assert _alive(blocked), "a trimmer told to stop after emptying the log finishes its copy back first"
    if which == "librespot":
        assert f"trimmed {rig.log} to its last" not in rig.log_text()

    block.release()
    _wait_for(lambda: not _alive(blocked), timeout=5, what="the blocked trimmer to end")
    _wait_for(lambda: block.copy_backs() == 2, timeout=8, what="the stopped trim's copy back, then the next trim's")
    assert block.tail_calls() == 2
    _wait_for(lambda: _no_trim_leftovers(target), timeout=3, what="no copy or lock left")
    assert sup.poll() is None


@needs_proc
def test_a_stopped_trimmer_that_has_not_emptied_its_log_ends_at_once(rig):
    # Told to stop while its tail is still copying (stalled I/O), a trimmer ends at once and leaves the log as it is.
    tail = _BlockingTail(rig, rig.librespot_log)
    rig.librespot_log.write_text(PADDING)
    rig.set_mode("hang")
    sup = rig.start(PATH=_path_with(tail.bin), SWONAL_LOG_MAX_BYTES=1000, SWONAL_LOG_KEEP_LINES=5,
                    SWONAL_LOG_TRIM_INTERVAL=1)
    rig.wait_starts(1)
    first = rig.daemon_pids()[0]
    _wait_for(lambda: tail.count() >= 1, timeout=8, what="the trim to block in tail")
    blocked, _ = rig.trimmer(sup.pid, first)

    os.kill(first, signal.SIGKILL)
    _wait_for(lambda: not _alive(blocked), timeout=3, what="the stopped trimmer to end at once")
    assert rig.librespot_log.read_text() == PADDING
    assert not Path(f"{rig.librespot_log}.tmp.{blocked}").exists()
    lock = Path(str(rig.librespot_log) + ".trimlock")
    assert not lock.exists() or lock.read_text().split()[0] != str(blocked)

    tail.release()
    rig.wait_log(f"trimmed {rig.librespot_log} to its last", timeout=8)
    _wait_for(lambda: _no_trim_leftovers(rig.librespot_log), timeout=3, what="no copy or lock left")
    assert sup.poll() is None


@needs_proc
@pytest.mark.parametrize("how", ["signal", "stop_file"])
def test_an_exit_waits_for_a_trim_in_progress(rig, how):
    # No restart follows a stop or a stop file, so the supervisor waits for its trimmers before it exits: a trimmer that
    # has emptied its log finishes its copy back first, and none is left to trim next to a later supervisor's.
    block = _BlockingCopyBack(rig, rig.librespot_log)
    rig.librespot_log.write_text(PADDING)
    rig.set_mode("hang")
    sup = rig.start(PATH=_path_with(block.bin), SWONAL_LOG_MAX_BYTES=1000, SWONAL_LOG_TRIM_INTERVAL=1)
    rig.wait_starts(1)
    daemon = rig.daemon_pids()[0]
    _wait_for(block.in_copy_back.exists, timeout=8, what="the trim to block in its copy back")
    blocked, _ = rig.trimmer(sup.pid, daemon)

    if how == "signal":
        os.kill(sup.pid, signal.SIGTERM)
    else:
        rig.stopfile.touch()
        os.kill(daemon, signal.SIGKILL)
    _wait_for(lambda: not _alive(daemon), timeout=10, what="the daemon to stop")
    time.sleep(1.5)
    assert sup.poll() is None, "the supervisor waits for the blocked trimmer"
    assert _alive(blocked)

    block.release()
    assert sup.wait(timeout=5) == 0
    assert not _alive(blocked)
    assert block.copy_backs() == 1
    assert not Path(str(rig.pidfile) + ".trimmers").exists()
    if how == "signal":
        assert f"supervisor pid {sup.pid} stopped" in rig.log_text()
    else:
        assert "present, not restarting" in rig.log_text()


@needs_proc
def test_a_new_supervisor_signals_only_the_trimmers_its_file_still_names(rig):
    # The trimmers file names "PID STARTTIME BOOTID". Only a process of this boot whose start time matches and whose
    # command line is supervise-daemon's gets SIGTERM; a reused pid (another start time, or none recorded), another
    # boot's entry, or another command is never signalled.
    def stand_in(name):
        # A process whose command line names `name`, which SIGTERM ends at once. (Not `sh -c`: mksh, as the sh on
        # PATH, holds a SIGTERM until its foreground child has exited.)
        return subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)", name])

    named = stand_in("supervise-daemon")
    reused = stand_in("supervise-daemon")
    other_boot = stand_in("supervise-daemon")
    other_command = stand_in("something-else")
    procs = (named, reused, other_boot, other_command)
    try:
        boot = _boot_id()
        trimmers = Path(str(rig.pidfile) + ".trimmers")
        trimmers.write_text(
            f"{named.pid} {_proc_start_time(named.pid)} {boot}\n"
            f"{reused.pid} 1 {boot}\n"
            f"{reused.pid}\n"
            f"{other_boot.pid} {_proc_start_time(other_boot.pid)} not-{boot}\n"
            f"{other_command.pid} {_proc_start_time(other_command.pid)} {boot}\n"
        )
        rig.set_mode("hang")
        rig.start()
        assert named.wait(timeout=5) == -signal.SIGTERM
        rig.wait_starts(1, timeout=5)
        for proc in (reused, other_boot, other_command):
            assert proc.poll() is None
        assert "left by an earlier supervisor" not in rig.log_text()
        if trimmers.exists():
            assert not {line.split()[0] for line in trimmers.read_text().splitlines()} & {
                str(p.pid) for p in procs
            }
    finally:
        for proc in procs:
            proc.kill()
            proc.wait()


def test_kept_lines_that_cannot_be_appended_back_are_kept_and_logged(rig):
    # Once the log is emptied, a failed append of its kept lines must not delete them: they stay in daemon.log.kept.PID
    # (PID: the trimming process), and a WARNING names that file.
    if not _runs_from_path(rig, "cat"):
        pytest.skip("this shell runs its own cat, not the one on PATH")
    calls = rig.dir / "cat_calls"
    fake_cat = _fake_bin(rig) / "cat"
    fake_cat.write_text(
        "#!/bin/sh\n"
        'case "$1" in\n'
        f'    *.tmp.*) echo call >> "{calls}"; exit 1 ;;\n'
        "esac\n"
        f'exec {shutil.which("cat")} "$@"\n'
    )
    fake_cat.chmod(0o755)
    rig.log.write_text("".join(f"old line {i}\n" for i in range(5000)))
    rig.set_mode("hang")
    sup = rig.start(PATH=_path_with(fake_cat.parent), SWONAL_LOG_MAX_BYTES=1000)
    rig.wait_starts(1)
    rig.wait_log("daemon started")
    assert calls.exists()

    (kept,) = rig.dir.glob(rig.log.name + ".kept.*")
    lines = kept.read_text().splitlines()
    # The last 2000 lines: the newest old lines, then the supervisor's own lines logged before the trim.
    assert len(lines) == 2000
    old_lines = [line for line in lines if line.startswith("old line ")]
    assert old_lines == [f"old line {i}" for i in range(5000 - len(old_lines), 5000)]
    assert len(old_lines) >= 1990
    assert _no_trim_leftovers(rig.log)
    assert (
        f"[WARNING] tonal-daemon.supervisor: could not copy the last 2000 lines of {rig.log} back after emptying it; "
        f"they are in {kept}" in rig.log_text()
    )
    assert "trimmed" not in rig.log_text()
    assert sup.poll() is None


def _proc_start_time(pid):
    """Field 22 of /proc/PID/stat: when the process started, in clock ticks since boot."""
    return Path(f"/proc/{pid}/stat").read_text().rsplit(") ", 1)[1].split()[19]


def _boot_id():
    return Path("/proc/sys/kernel/random/boot_id").read_text().strip()


@needs_proc
@pytest.mark.parametrize("which", ["librespot", "daemon"])
def test_a_trim_left_behind_by_a_killed_supervisor_keeps_the_next_one_off_its_log(rig, which):
    # A stop that times out SIGKILLs the supervisor and clears its pidfile, but a trimmer stuck in a trim's copy back
    # goes on. The next supervisor must leave that log alone (its trimmer and, for daemon.log, its pre-start trim)
    # until that trim is done, then trim it itself.
    if not _runs_from_path(rig, "tail") or not _runs_from_path(rig, "cat"):
        pytest.skip("this shell runs its own tail or cat, not the ones on PATH")
    target = rig.librespot_log if which == "librespot" else rig.log
    calls = rig.dir / "tail_calls"
    in_copy_back = rig.dir / "in_copy_back"
    # Completed copy backs, counted outside the log: a trim of daemon.log can cut the other trim's "trimmed" line.
    copied_back = rig.dir / "copied_back"
    release = rig.dir / "cat_release"
    fake_bin = _fake_bin(rig)
    (fake_bin / "tail").write_text(
        "#!/bin/sh\n"
        f'case "$*" in *"{target}"*) echo "$$" >> "{calls}" ;; esac\n'
        f'exec {shutil.which("tail")} "$@"\n'
    )
    (fake_bin / "cat").write_text(
        "#!/bin/sh\n"
        'case "$1" in\n'
        f'    "{target}.tmp."*)\n'
        f'        touch "{in_copy_back}"\n'
        "        n=0\n"
        f'        while [ ! -e "{release}" ] && [ "$n" -lt 900 ]; do\n'
        f"            {shutil.which('sleep')} 0.05\n"
        "            n=$((n + 1))\n"
        "        done\n"
        f'        {shutil.which("cat")} "$@" || exit\n'
        f'        echo done >> "{copied_back}"\n'
        "        exit 0\n"
        "        ;;\n"
        "esac\n"
        f'exec {shutil.which("cat")} "$@"\n'
    )
    for f in ("tail", "cat"):
        (fake_bin / f).chmod(0o755)

    def copy_backs():
        return len(copied_back.read_text().split()) if copied_back.exists() else 0

    def tail_calls():
        return len(calls.read_text().split()) if calls.exists() else 0

    env = {
        "PATH": _path_with(fake_bin),
        "SWONAL_LOG_MAX_BYTES": 1000,
        "SWONAL_LOG_KEEP_LINES": 5,
        "SWONAL_LOG_TRIM_INTERVAL": 1,
        "SWONAL_RESTART_WINDOW": 1,
        "SWONAL_STOP_TIMEOUT": 1,
    }
    if which == "librespot":
        rig.librespot_log.write_text(PADDING)
    rig.set_mode("hang")
    first = rig.start(**env)
    rig.wait_starts(1)
    if which == "daemon":
        with open(rig.log, "a") as f:
            f.write(PADDING)
    _wait_for(in_copy_back.exists, timeout=8, what="the trim to block in its copy back")
    worker = int(Path(str(target) + ".trimlock").read_text().split()[0])

    # The trimmer doesn't end for the stop: the stop times out and SIGKILLs the supervisor.
    rig.env.update({k: str(v) for k, v in env.items()})
    assert rig.command("stop").returncode == 0
    assert first.wait(timeout=5) == -signal.SIGKILL
    assert not rig.pidfile.exists()
    assert _alive(worker)
    # The daemon goes on writing (here: a new daemon, as far as the log can tell).
    with open(target, "a") as f:
        f.write(PADDING)

    # A window longer than the quick runs below, which then can't count as having come up by their length.
    second = rig.start(**dict(env, SWONAL_RESTART_WINDOW=3))
    rig.wait_starts(2)
    if which == "daemon":
        # Each start's pre-start trim can't take daemon.log's lock, and the trim holding it may still move that run's
        # lines: a quick exit then keeps the base delay (0 s here; doubled it would be at least 1 s).
        for n in (2, 3):
            rig.wait_starts(n)
            pid = rig.daemon_pids()[n - 1]
            rig.wait_log(f"daemon started (pid {pid})")
            os.kill(pid, signal.SIGKILL)
        rig.wait_starts(4)
        assert rig.delays() == [0, 0]
    time.sleep(3)
    assert tail_calls() == 1, "the next supervisor leaves the log alone while the left-behind trim holds it"
    assert _alive(worker)
    # It waited STOP_TIMEOUT s for the trimmer it was left, then carried it: every start while it runs says so.
    starts = len(rig.daemon_pids()) - 1
    assert rig.log_text().count(f"trimmer(s) {worker} left by an earlier supervisor still running") == starts

    release.touch()
    _wait_for(lambda: not _alive(worker), timeout=5, what="the left-behind trim to end")
    _wait_for(lambda: copy_backs() == 2, timeout=8, what="the next supervisor's trim")
    assert tail_calls() == 2
    _wait_for(lambda: _no_trim_leftovers(target), timeout=3, what="no copy or lock left")
    assert second.poll() is None


@needs_proc
@pytest.mark.parametrize("holder", ["gone", "reused_pid", "other_boot", "empty"])
def test_a_trim_lock_left_by_a_trim_that_is_gone_is_taken_over(rig, holder):
    # A trim killed mid-trim leaves its lock behind; the trimmer takes it over, logs that, trims, and keeps the gone
    # trim's copy of the kept lines (it may be the only one). A lock naming a live process that started at another
    # time, or in another boot, is not that process's; an empty one lost its data (a power cut).
    lock = Path(str(rig.librespot_log) + ".trimlock")
    gone_copy = None
    holder_proc = subprocess.Popen(["sleep", "30"])
    try:
        if holder == "gone":
            p = subprocess.Popen(["true"])
            p.wait()
            lock.write_text(f"{p.pid} 1 {_boot_id()}\n")
            gone_copy = Path(f"{rig.librespot_log}.tmp.{p.pid}")
            gone_copy.write_text("kept line\n")
        elif holder == "reused_pid":
            lock.write_text(f"{holder_proc.pid} 1 {_boot_id()}\n")
        elif holder == "other_boot":
            lock.write_text(f"{holder_proc.pid} {_proc_start_time(holder_proc.pid)} 00000000-0000-0000-0000-000000000000\n")
        else:
            lock.write_text("")
        _start_and_expect_takeover(rig, gone_copy)
    finally:
        holder_proc.kill()
        holder_proc.wait()


def _start_and_expect_takeover(rig, gone_copy):
    rig.librespot_log.write_text(PADDING)
    rig.set_mode("hang")
    sup = rig.start(SWONAL_LOG_MAX_BYTES=1000, SWONAL_LOG_KEEP_LINES=5, SWONAL_LOG_TRIM_INTERVAL=1)
    rig.wait_log(f"trimmed {rig.librespot_log} to its last", timeout=8)
    assert f"took over the trim lock of {rig.librespot_log}: the trim that held it" in rig.log_text()
    assert _no_trim_leftovers(rig.librespot_log)
    if gone_copy is not None:
        kept = Path(f"{rig.librespot_log}.kept.{gone_copy.name.rsplit('.', 1)[1]}")
        assert kept.read_text() == "kept line\n"
        assert f"did not finish; its copy of the kept lines may be the only one; they are in {kept}" in rig.log_text()
    assert sup.poll() is None


@needs_proc
@pytest.mark.parametrize("size", ["under_the_limit", "over_the_limit"])
def test_a_run_started_while_a_live_trim_holds_daemon_logs_lock_keeps_the_base_delay(rig, size):
    # A live trim holding daemon.log's lock may still move a run's lines, whether or not daemon.log needs a trim at that
    # start (over the limit, the pre-start trim can't take the lock): its quick exits are no evidence, so the base
    # delay.
    holder = subprocess.Popen(["sleep", "30"])
    try:
        Path(str(rig.log) + ".trimlock").write_text(f"{holder.pid} {_proc_start_time(holder.pid)} {_boot_id()}\n")
        if size == "over_the_limit":
            rig.log.write_text(PADDING)
        rig.start(SWONAL_RESTART_DELAY=1, SWONAL_LOG_MAX_BYTES=1000)
        # A doubled delay would only reach the 4th start after 1 + 2 + 4 s.
        rig.wait_starts(4, timeout=6.5)
        assert rig.delays()[:3] == [1, 1, 1]
    finally:
        holder.kill()
        holder.wait()


@needs_proc
def test_a_trim_lock_held_by_a_live_trim_is_left_alone(rig):
    holder = subprocess.Popen(["sleep", "30"])
    try:
        lock = Path(str(rig.librespot_log) + ".trimlock")
        lock.write_text(f"{holder.pid} {_proc_start_time(holder.pid)} {_boot_id()}\n")
        rig.librespot_log.write_text(PADDING)
        rig.set_mode("hang")
        sup = rig.start(SWONAL_LOG_MAX_BYTES=1000, SWONAL_LOG_KEEP_LINES=5, SWONAL_LOG_TRIM_INTERVAL=1)
        rig.wait_starts(1)
        time.sleep(3)
        assert "trimmed" not in rig.log_text()
        assert "took over" not in rig.log_text()
        assert rig.librespot_log.read_text() == PADDING
        assert lock.exists()
    finally:
        holder.kill()
        holder.wait()
    rig.wait_log(f"trimmed {rig.librespot_log} to its last", timeout=5)
    assert sup.poll() is None


@needs_proc
def test_the_trimmer_ends_with_its_daemon_and_on_stop(rig):
    rig.set_mode("hang")
    # A long interval, so the trimmer is in its sleep: neither may be left behind.
    sup = rig.start(SWONAL_LOG_TRIM_INTERVAL=37)
    rig.wait_starts(1)
    first = rig.daemon_pids()[0]
    trimmer, sleep = rig.trimmer(sup.pid, first)

    os.kill(first, signal.SIGKILL)
    rig.wait_starts(2, timeout=5)
    second = rig.daemon_pids()[1]
    _wait_for(lambda: not _alive(trimmer) and not _alive(sleep), timeout=5, what="the first trimmer gone")
    # The next daemon gets a trimmer of its own, and only one.
    trimmer, sleep = rig.trimmer(sup.pid, second)

    assert rig.command("stop").returncode == 0
    sup.wait(timeout=5)
    _wait_for(lambda: not _alive(trimmer) and not _alive(sleep), timeout=5, what="the second trimmer gone")


@needs_proc
@pytest.mark.parametrize("reaped", [True, False], ids=["reaped", "zombie"])
def test_the_trimmer_ends_if_the_supervisor_is_killed(rig, reaped):
    # SIGKILL can't be trapped: the trimmer notices on its next round, so it never runs next to a new supervisor's.
    # It goes by being reparented, not by kill -0, which still finds a supervisor that is not yet reaped.
    rig.set_mode("hang")
    sup = rig.start(SWONAL_LOG_TRIM_INTERVAL=1)
    rig.wait_starts(1)
    trimmer, _sleep = rig.trimmer(sup.pid, rig.daemon_pids()[0])

    sup.kill()
    if reaped:
        sup.wait()
    else:
        _wait_for(lambda: not _alive(sup.pid), timeout=5, what="the supervisor to die")
    try:
        _wait_for(lambda: not _alive(trimmer), timeout=5, what="the trimmer gone")
    finally:
        sup.wait()


@needs_proc
def test_the_trimmer_trims_nothing_while_the_pidfile_names_another_supervisor(rig):
    # A supervisor that took over (its pid in the pidfile) runs its own trimmer: an old one must not trim next to it.
    rig.set_mode("hang")
    sup = rig.start(SWONAL_LOG_TRIM_INTERVAL=1, SWONAL_RESTART_WINDOW=1, SWONAL_LOG_MAX_BYTES=1000,
                    SWONAL_LOG_KEEP_LINES=20)
    rig.wait_starts(1)
    trimmer, _sleep = rig.trimmer(sup.pid, rig.daemon_pids()[0])

    rig.pidfile.write_text("1\n")
    # Past any round that read the pidfile before it changed, then a log well over the limit.
    time.sleep(1.5)
    rig.log.write_text("".join(f"old line {i}\n" for i in range(3000)))

    # It trims nothing from then on (the next supervisor's trimmer does), but stays until its own supervisor stops it:
    # exiting by itself would let its pid be reused before that supervisor signals it.
    time.sleep(2.5)
    assert len(rig.log.read_text().splitlines()) >= 3000
    assert _alive(trimmer) and sup.poll() is None
    rig.pidfile.write_text(str(sup.pid))
    assert rig.command("stop").returncode == 0
    sup.wait(timeout=5)
    _wait_for(lambda: not _alive(trimmer), timeout=5, what="the trimmer gone")


def test_the_supervisor_and_each_daemon_are_shielded_from_the_low_memory_killer(rig):
    rig.set_mode("hang")
    rig.start()
    # The daemon's process writes its value before it runs the daemon command, so before it records its start.
    rig.wait_starts(1)

    assert rig.oom_score_adj.read_text() == "-1000\n"
    assert rig.daemon_oom_score_adj.read_text() == "-800\n"
    assert (
        "[INFO] tonal-daemon.supervisor: oom_score_adj set to -1000 for the supervisor; each daemon it starts will set -800"
        in rig.log_text()
    )

    # Set again for the next daemon.
    rig.daemon_oom_score_adj.unlink()
    os.kill(rig.daemon_pids()[0], signal.SIGKILL)
    rig.wait_starts(2, timeout=5)
    assert rig.daemon_oom_score_adj.read_text() == "-800\n"


def test_an_oom_score_adj_that_cannot_be_written_is_logged_once_and_changes_nothing_else(rig):
    rig.set_mode("hang")
    sup = rig.start(SWONAL_OOM_SCORE_ADJ_FILE=rig.dir / "no-such-dir" / "oom_score_adj")
    rig.wait_starts(1)
    os.kill(rig.daemon_pids()[0], signal.SIGKILL)
    rig.wait_starts(2, timeout=5)

    warning = "[WARNING] tonal-daemon.supervisor: could not set oom_score_adj to -1000"
    assert rig.log_text().count(warning) == 1
    # The daemon keeps the value it inherits: without root it could not lower it to -800 anyway.
    assert not rig.daemon_oom_score_adj.exists()
    assert "daemon's oom_score_adj" not in rig.log_text()
    assert sup.poll() is None


def test_a_daemon_oom_score_adj_that_cannot_be_written_is_logged_and_the_daemon_still_runs(rig):
    rig.set_mode("hang")
    sup = rig.start(SWONAL_DAEMON_OOM_SCORE_ADJ_FILE=rig.dir / "no-such-dir" / "oom_score_adj")
    rig.wait_starts(1)
    first = rig.daemon_pids()[0]
    rig.wait_mode(first, "hang")

    assert (
        "[WARNING] tonal-daemon.supervisor: could not set the daemon's oom_score_adj to -800" in rig.log_text()
    )
    assert _alive(first)
    assert sup.poll() is None


@needs_proc
def test_the_supervisor_and_the_daemon_each_get_their_own_oom_score_adj(rig):
    # The real /proc files. Negative values need root, so the test uses the next two values above what the test runner
    # already has, which any process may raise its own to: the supervisor writes its own file (/proc/$$), and each
    # daemon its own (/proc/self, before it runs the daemon command).
    ambient = int(Path("/proc/self/oom_score_adj").read_text())
    if ambient >= 999:
        pytest.skip("oom_score_adj is already at its highest")
    supervisor_value = str(max(ambient, 0) + 1)
    daemon_value = str(max(ambient, 0) + 2)
    env = dict(rig.env)
    del env["SWONAL_OOM_SCORE_ADJ_FILE"]
    del env["SWONAL_DAEMON_OOM_SCORE_ADJ_FILE"]
    rig.env = env
    rig.set_mode("hang")
    sup = rig.start(SWONAL_OOM_SCORE_ADJ=supervisor_value, SWONAL_DAEMON_OOM_SCORE_ADJ=daemon_value)
    rig.wait_starts(1)
    daemon = rig.daemon_pids()[0]
    rig.wait_mode(daemon, "hang")

    assert (
        f"oom_score_adj set to {supervisor_value} for the supervisor; each daemon it starts will set {daemon_value},"
        in rig.log_text()
    )
    assert Path(f"/proc/{sup.pid}/oom_score_adj").read_text().strip() == supervisor_value
    assert Path(f"/proc/{daemon}/oom_score_adj").read_text().strip() == daemon_value


@pytest.mark.parametrize("value", ["-5", "1001", "0500", "5x", ""])
def test_only_the_test_values_of_oom_score_adj_are_taken(rig, value):
    rig.set_mode("hang")
    rig.start(SWONAL_OOM_SCORE_ADJ=value, SWONAL_DAEMON_OOM_SCORE_ADJ=value)
    rig.wait_starts(1)

    assert rig.oom_score_adj.read_text() == "-1000\n"
    assert rig.daemon_oom_score_adj.read_text() == "-800\n"
