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


def _alive(pid):
    try:
        os.kill(pid, 0)
    except OSError:
        return False
    # A zombie still answers kill -0; ask ps whether it has really gone.
    out = subprocess.run(["ps", "-o", "stat=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()
    return bool(out) and not out.startswith("Z")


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

    def cleanup(self):
        for p in self.procs:
            if p.poll() is None:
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
    rig.set_mode("hang")
    rig.start(SWONAL_LOG_MAX_BYTES=1000)
    rig.wait_starts(1)
    _wait_for(lambda: "daemon started" in rig.log_text(), what="start line")

    lines = rig.log_text().splitlines()
    assert len(lines) <= 2002, "the last 2000 lines are kept, then the new start lines"
    assert "old line 4999" in lines and "old line 2999" not in lines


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
    shim = (
        'wait() { if [ ! -e "%s" ]; then : > "%s"; sleep 0.3; return 128; fi; command wait "$@"; }; '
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


@pytest.mark.skipif(os.name == "nt", reason="the pids of Windows shells are not the process's")
@pytest.mark.parametrize("shell", SHELLS)
def test_the_daemon_is_told_its_supervisor_restarts_it(shell, tmp_path):
    """The daemon's loop-stall watchdog exits only while SWONAL_SUPERVISED=1 and its parent is
    SWONAL_SUPERVISOR_PID (motor_bridge.LoopStallWatchdog.restart_blocker())."""
    stop = tmp_path / "supervisor.stop"
    # Records what the daemon sees, then ends the run (the stop file: no restart).
    (tmp_path / "fake_daemon.sh").write_text(
        'echo "${SWONAL_SUPERVISED-unset} ${SWONAL_SUPERVISOR_PID-unset} $PPID" > seen\n'
        'touch "%s"\n' % stop
    )
    env = {k: v for k, v in os.environ.items() if not k.startswith("SWONAL_SUPERVIS")}
    env.update(
        SWONAL_DAEMON_DIR=str(tmp_path),  # the supervisor runs the daemon from there
        SWONAL_DAEMON_LOG=str(tmp_path / "daemon.log"),
        SWONAL_SUPERVISOR_PIDFILE=str(tmp_path / "supervisor.pid"),
        SWONAL_SUPERVISOR_STOPFILE=str(stop),
        SWONAL_DAEMON_CMD="sh fake_daemon.sh",
        SWONAL_PM=str(tmp_path / "no-pm"),
    )
    sup = subprocess.Popen(
        shell + [str(SUPERVISOR), "run"],
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    try:
        assert sup.wait(timeout=20) == 0
    finally:
        if sup.poll() is None:
            sup.kill()
            sup.wait()
    supervised, supervisor, parent = (tmp_path / "seen").read_text().split()
    assert supervised == "1"
    assert supervisor == parent == str(sup.pid)  # the daemon's parent is the supervisor
