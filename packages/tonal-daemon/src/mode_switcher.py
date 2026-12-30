"""System Execution Context Switcher between Stock Tonal Android app and swonal-ui."""
from __future__ import annotations

import asyncio
import errno
import logging
import os
import shlex
import subprocess
from urllib.parse import urlparse
from typing import Any, Dict, List, Optional, Tuple

from src.motor_bridge import (
    DisengageNotConfirmedError,
    LinkLostDuringBringUpError,
    MotorPortReleasedError,
    SleepRefused,
    _finish_even_if_cancelled,
)

logger = logging.getLogger("tonal-daemon.switcher")

STOCK_APP_PACKAGE = "com.tonal.apps.machineclient2.beta"
LEGACY_STOCK_APP_PACKAGE = "com.tonal.app"
LAUNCHER_PACKAGE = "com.tonal.tonallauncher"
SWONAL_KIOSK_COMPONENT = "com.swonal.kiosk/.ui.MainActivity"

# Each su command of a switch must finish within this, or it is killed. A switch holds the
# transition lock, so one hung `su`/`am`/`monkey` would otherwise block every later switch until
# the daemon restarts. The stock-app teardown takes about 12 s on a Tonal V1; the kiosk bounds
# its boot su calls at 30 s too.
SU_COMMAND_TIMEOUT_SEC = 30.0
# The stock-app teardown on Switch to Custom gets longer: if it is cut short, Stock may still hold
# the serial port (measured: about 12 s).
STOCK_TEARDOWN_TIMEOUT_SEC = 90.0
# Where the motor-port holder check looks (a test points it at a fake tree), and how long it may
# take: it lists every process's open files.
PROC_ROOT = "/proc"
PORT_HOLDER_SCAN_TIMEOUT_SEC = 10.0
# How long a switch waits for a command of an earlier switch that was cut short (its su client
# killed) and could undo this one, before Switch to Custom leaves the motor port closed or
# Switch to Stock refuses.
UNFINISHED_COMMAND_WAIT_SEC = 10.0

# The su commands of a switch, as named in its records and errors.
STOCK_LAUNCH = "Stock app launch"
STOCK_TEARDOWN = "Stock app teardown"
KIOSK_LAUNCH = "kiosk launch"


class SuCommandTimeout(RuntimeError):
    """A switch's su command didn't finish within its time limit (it was killed)."""


class EarlierCommandStillRunning(RuntimeError):
    """Switch to Stock: a Stock teardown or kiosk launch of an earlier Switch to Custom was cut
    short and is still running, so it could stop Stock again or bring the kiosk over it. The
    switch stopped after its WEIGHT OFF, before releasing anything; it can be retried."""


class MotorPortStillHeld(RuntimeError):
    """Switch to Custom: Stock may still have the motor port (a Stock teardown timed out and
    another process still has the port open or that couldn't be checked, or a Stock launch or
    teardown cut short earlier is still running), so the motor was not (re)initialized."""


Unfinished = List[Tuple[str, "asyncio.Future[None]"]]


async def _pipes_closed(proc: Any) -> None:
    """Return once the su command's stdout and stderr pipes are closed at the other end. Both
    are read at once, so a full pipe can't hold up the other."""

    async def to_eof(stream: Any) -> None:
        while await stream.read(65536):
            pass

    await asyncio.gather(*(to_eof(s) for s in (proc.stdout, proc.stderr) if s is not None))


async def _stop_su_client(proc: Any, what: str, unfinished: Optional[Unfinished]) -> None:
    """Kill and reap the su client of a command cut short. Its command may run on (see
    _communicate_bounded()): with `unfinished`, record a future that completes once it has."""
    try:
        proc.kill()
    except ProcessLookupError:
        pass
    # Wait for its exit status, not proc.wait(): from Python 3.12 that also waits for the
    # pipes, which the command su started may keep open.
    loop = asyncio.get_running_loop()
    deadline = loop.time() + 5.0
    while proc.returncode is None:
        if loop.time() >= deadline:
            logger.warning("%s: killed, but it hasn't exited yet", what)
            break
        await asyncio.sleep(0.05)
    if unfinished is not None:
        unfinished.append((what, asyncio.ensure_future(_pipes_closed(proc))))


async def _communicate_bounded(
    proc: Any, what: str, timeout: Optional[float] = None, unfinished: Optional[Unfinished] = None
) -> Tuple[bytes, bytes]:
    """proc.communicate() bounded by `timeout` (default SU_COMMAND_TIMEOUT_SEC). On timeout the
    su client is killed and reaped, and SuCommandTimeout is raised. If the caller is cancelled
    (e.g. daemon shutdown), the su client is killed and reaped before the cancellation goes on,
    so the switch keeps the transition lock until then.

    Killing the su client doesn't stop the command it started: Magisk's su runs that from its
    own daemon and hands it the client's stdin/stdout/stderr when they aren't a terminal, so the
    command keeps our pipes open until it (and whatever it started with them) has exited. With
    `unfinished`, a cut-short command is recorded there with a future that completes once both
    pipes are closed, so a later switch can tell whether it is still running."""
    if timeout is None:
        timeout = SU_COMMAND_TIMEOUT_SEC
    # Not asyncio.wait_for(): from Python 3.8.6 until 3.12 it returns the result instead of
    # raising when the caller is cancelled just as the command finishes, and a cancelled switch
    # would go on. asyncio.wait() always raises the caller's cancellation.
    comm = asyncio.ensure_future(proc.communicate())
    try:
        await asyncio.wait({comm}, timeout=timeout)
    except asyncio.CancelledError:
        # Shielded: the switch keeps the transition lock until the command is recorded.
        await _finish_even_if_cancelled(_stop_waiting(comm, proc, what, unfinished))
        raise
    if comm.done():
        return comm.result()
    # Shielded as above: a cancellation while the client is reaped must not skip recording the
    # command, or a later switch would take it as finished.
    await _finish_even_if_cancelled(_stop_waiting(comm, proc, what, unfinished))
    raise SuCommandTimeout("%s did not finish within %.0f s (killed)" % (what, timeout))


async def _stop_waiting(
    comm: "asyncio.Future[Any]", proc: Any, what: str, unfinished: Optional[Unfinished]
) -> None:
    """Stop waiting for a su command: cancel its communicate() and let it unwind (its pipe
    readers let go, so _pipes_closed() can read on), then stop the su client."""
    comm.cancel()
    await asyncio.wait({comm})
    if not comm.cancelled():
        comm.exception()  # finished meanwhile: retrieved, so nothing is logged as unhandled
    await _stop_su_client(proc, what, unfinished)


def _motor_port_holders(ports: List[str], proc_root: str, own_pid: int) -> List[str]:
    """The other processes that have one of `ports` (or any /dev/ttyACM*) open, as "pid (name)".
    The name is the first word of the process's command line only: its arguments can hold
    anything, and the result goes back in the HTTP error.

    Reads the fd links under `proc_root`, as root can for every process (the daemon runs as root).
    A process or fd that vanishes while it is read (ENOENT, ESRCH) is skipped. Anything else,
    such as an fd link that can't be read (EACCES), raises: the caller then can't tell, and
    treats the port as held."""
    vanished = (errno.ENOENT, errno.ESRCH)
    holders: List[str] = []
    for name in os.listdir(proc_root):
        if not name.isdigit() or int(name) == own_pid:
            continue
        fd_dir = os.path.join(proc_root, name, "fd")
        try:
            fds = os.listdir(fd_dir)
        except OSError as exc:
            if exc.errno in vanished:
                continue
            raise
        for fd in fds:
            try:
                target = os.readlink(os.path.join(fd_dir, fd))
            except OSError as exc:
                if exc.errno in vanished:
                    continue
                raise
            if target in ports or target.startswith("/dev/ttyACM"):
                try:
                    with open(os.path.join(proc_root, name, "cmdline"), "rb") as f:
                        first = f.read().split(b"\0", 1)[0].decode("utf-8", "replace").split()
                except OSError:
                    first = []
                argv0 = first[0] if first else ""
                holders.append("%s (%s)" % (name, argv0) if argv0 else name)
                break
    return holders


async def _motor_port_still_held(ports: List[str]) -> Optional[str]:
    """None if no other process has the motor port open; otherwise what holds it, or why that
    couldn't be checked (then it counts as held)."""
    loop = asyncio.get_running_loop()
    try:
        holders = await asyncio.wait_for(
            loop.run_in_executor(
                None, _motor_port_holders, ports, PROC_ROOT, os.getpid()
            ),
            PORT_HOLDER_SCAN_TIMEOUT_SEC,
        )
    except Exception as exc:
        logger.warning("Could not check who has the motor port open (%s): treating it as held", exc)
        return "could not check whether it is free (%s)" % (exc or type(exc).__name__)
    if holders:
        return "still held by pid %s" % ", ".join(holders)
    return None


def _cut_short(whats: List[str]) -> str:
    """'the X that was cut short is' / 'the X and the Y that were cut short are'."""
    names = list(dict.fromkeys(whats))
    if len(names) == 1:
        return "the %s that was cut short is" % names[0]
    return "the %s that were cut short are" % " and the ".join(names)


def _weight_off_sent(bridge: Any) -> Optional[str]:
    """What a switch can say right after its WEIGHT OFF returned, without waiting for the board:
    a returned write is no proof that it disengaged, and no sample since has been waited for.
    None when no motor link is open (nothing was written)."""
    if getattr(bridge, "_controller", None) is None:
        return None
    reports_engaged = getattr(bridge, "_hardware_reports_engaged", None)
    if callable(reports_engaged) and reports_engaged():
        return (
            "WEIGHT OFF was sent but not yet confirmed (the board's latest reading still shows "
            "the weight on)"
        )
    return "WEIGHT OFF was sent but not yet confirmed by the board"


class ModeSwitcher:
    """Coordinates safe hardware handoff between Custom swonal-ui and Stock Tonal app."""

    def __init__(self, motor_bridge: Any, ble_manager: Any, server_url: str):
        self.motor_bridge = motor_bridge
        self.ble_manager = ble_manager
        self.server_url = server_url
        # One Stock/Custom transition at a time (two requests, or Stock and Custom crossing).
        # Each one's order (BLE stopped before the serial port is released, the motor and BLE
        # brought up before the kiosk) only holds if the other can't interleave with it, and the
        # last request decides the final state. Neither transition calls the other.
        self._transition_lock = asyncio.Lock()
        # Switches and recoveries asked for and not finished. The lock alone reads free between
        # one's release and the next queued one taking it.
        self._transitions = 0
        # Su commands of a switch cut short (timed out, or cancelled) whose command may still be
        # running, each with a future that completes once it has (see _communicate_bounded()).
        self._unfinished: Unfinished = []

    async def _still_running(self, whats: Tuple[str, ...]) -> List[str]:
        """Those of the commands named `whats` that were cut short and are still running, after
        waiting up to UNFINISHED_COMMAND_WAIT_SEC for them. Finished ones (of any name) are
        forgotten; one whose pipes couldn't be read to the end counts as still running."""
        pending = [fut for what, fut in self._unfinished if what in whats and not fut.done()]
        if pending:
            await asyncio.wait(pending, timeout=UNFINISHED_COMMAND_WAIT_SEC)
        kept: Unfinished = []
        for what, fut in self._unfinished:
            if fut.done() and not fut.cancelled() and fut.exception() is None:
                continue
            if fut.done():
                logger.warning("Could not tell whether the %s cut short has finished", what)
            kept.append((what, fut))
        self._unfinished = kept
        return [what for what, _fut in kept if what in whats]

    async def clear_motor_fault(self) -> Dict[str, Any]:
        """Recover from motor FAULT (Recover Motor), one transition at a time, engages held.

        Runs under the transition lock, so it waits behind a Stock / Custom switch, and holds
        engages from the request until it has finished, success or not, as a switch does
        (_transition()). The hold begins before the lock is taken: no engage gets in between a
        switch it waited for and the recovery. Unlike a switch there is no disengage here first:
        clear_fault()'s own bring-up sends one and waits for the board to confirm it before it
        leaves FAULT.
        """
        reason = "motor fault recovery"
        self.motor_bridge.begin_engage_block(reason)
        self._transitions += 1
        try:
            async with self._transition_lock:
                return await self.motor_bridge.clear_fault()
        finally:
            self._transitions -= 1
            self.motor_bridge.end_engage_block(reason)

    async def sleep_motor(self) -> None:
        """Deep sleep (MotorBridge.enter_sleep()), engages held, never across a mode switch.

        Refused rather than queued while a switch runs: whoever asked has long stopped waiting by
        the time a switch is over. Raises SleepRefused with the motor left awake."""
        if self._transitions or self._transition_lock.locked():
            raise SleepRefused("Sleep refused: a mode switch is in progress")
        reason = "going to sleep"
        self.motor_bridge.begin_engage_block(reason)
        try:
            async with self._transition_lock:
                await self.motor_bridge.enter_sleep()
        finally:
            self.motor_bridge.end_engage_block(reason)

    async def _wake_before_switch(self, reason: str) -> None:
        """A switch from Deep sleep starts on an awake motor, confirmed off: Stock is never handed
        a board nobody has checked. A failed wake leaves FAULT with the weight counted as possibly
        on, which the switch's own steps then refuse (Stock) or bring up again (Custom)."""
        if getattr(self.motor_bridge, "state", None) != "SLEEPING" and not getattr(
            self.motor_bridge, "_waking", False
        ):
            return
        try:
            await self.motor_bridge.wake_from_sleep(reason)
        except Exception as exc:
            logger.error("%s: the motor did not wake up: %s", reason, exc)

    async def switch_to_stock(self) -> Dict[str, Any]:
        """Switch to the Stock Tonal app, with the weight off and engages held throughout."""
        return await self._transition("mode switch to Stock", self._switch_to_stock_steps)

    async def switch_to_custom(self) -> Dict[str, Any]:
        """Switch to Custom swonal-ui, with the weight off and engages held throughout."""
        return await self._transition("mode switch to Custom", self._switch_to_custom_steps)

    async def _transition(self, reason: str, steps: Any) -> Dict[str, Any]:
        """Run ``steps(off_confirmed)`` (a switch's coroutine function) with the weight off and
        engages held.

        Disengages first and holds engages until the switch has finished, success or not.
        ``off_confirmed`` tells the steps whether the board confirmed that disengage.

        The steps take seconds (the stock-app teardown alone ~12 s on a Tonal V1) before the
        motor is re-initialized. Without this the weight stayed on through them, and a handle
        button press could engage it again.

        One transition at a time (the transition lock): the disengage and the steps run under it,
        so a queued switch disengages only once the one before it has finished, on the link it
        will use. The hold begins before the lock is taken, so a switch that waits for an earlier
        one holds engages from the moment it was requested: there is no gap between two queued
        switches in which an engage could get through. The motor bridge never takes this lock.
        """
        self.motor_bridge.begin_engage_block(reason)
        cancel_sleep = getattr(self.motor_bridge, "cancel_sleep_entry", None)
        if callable(cancel_sleep):
            cancel_sleep()  # or the kiosk would cut the board's power under this switch
        self._transitions += 1
        try:
            async with self._transition_lock:
                await self._wake_before_switch(reason)
                off_confirmed = await self._disengage_before_switch(reason)
                return await steps(off_confirmed)
        finally:
            self._transitions -= 1
            self.motor_bridge.end_engage_block(reason)

    def _weight_possibly_on(self) -> bool:
        """MotorBridge.weight_possibly_on(): weight_enabled, or the board's newest sample reads
        its latch on, whatever the bridge's state. weight_enabled alone misses a latch the board
        set by itself (e.g. a handle button the firmware handles), and in FAULT one that a
        returned disengage write cleared. weight_enabled for a bridge without it."""
        check = getattr(self.motor_bridge, "weight_possibly_on", None)
        if callable(check):
            return bool(check())
        return bool(getattr(self.motor_bridge, "weight_enabled", False))

    async def _disengage_before_switch(self, reason: str) -> bool:
        """Turn the weight off and confirm it; warn, but go on, if that can't be confirmed.

        Returns whether it was confirmed. In Stock mode there is no controller (the stock app
        owns the motor), so nothing is sent and this returns True at once. On a read-only link
        (swolectl refuses every motor command, disable included) nothing is sent either, as with
        the automatic cutoffs: the write would only be refused and put an idle bridge in FAULT.
        That returns False (not confirmed), so a switch to Custom's bring-up checks the board's
        latch before it reports the weight off.

        Right after the disengage write the minimum-weight profile is written too
        (minimum_profile), so a handle press the board's firmware latches on by itself during the
        switch engages at the minimum, not at the lifter's weight (tonal-dsx.146).
        """
        read_only = getattr(self.motor_bridge, "_read_only_link", None)
        if callable(read_only) and read_only():
            logger.info("%s: read-only motor link, no disengage sent before the switch", reason)
            return False
        try:
            confirmed = await self.motor_bridge.disengage_and_confirm(minimum_profile=True)
        except Exception as exc:
            # e.g. the board link is lost (the board drops resistance when it stops hearing the
            # host). Engages stay held; the switch's own steps disengage again (Stock) or
            # re-initialize the motor with a disengage first (Custom).
            logger.warning("%s: disengage before the switch failed: %s", reason, exc)
            return False
        if not confirmed:
            logger.warning(
                "%s: the motor board did not report resistance off after the disengage; "
                "going on with engages held",
                reason,
            )
        return bool(confirmed)

    async def _switch_to_stock_steps(self, off_confirmed: bool) -> Dict[str, Any]:
        """Zero load, release serial/BLE locks, and launch Stock Tonal app."""
        logger.info("Executing Mode Transition: CUSTOM -> STOCK TONAL APP")

        # The last WEIGHT OFF failure zero_load() let pass (weight recorded off), for the
        # refusal's wording only.
        off_failed: Optional[Exception] = None

        def _writable_live_controller_with_sample() -> bool:
            if getattr(self.motor_bridge, "mock_mode", False):
                return False
            read_only = getattr(self.motor_bridge, "_read_only_link", None)
            if callable(read_only) and read_only():
                return False
            ctrl = getattr(self.motor_bridge, "_controller", None)
            if ctrl is None:
                return False
            return getattr(ctrl, "telemetry", None) is not None

        async def zero_load() -> None:
            # Safely zero load and disable power stage.
            # If the serial FD is already stale/disconnected (Errno 5 I/O error) and weight is
            # not engaged, log and proceed to release_port() so Stock handoff isn't bricked.
            # "Not engaged" includes the board's own latch reading (_weight_possibly_on()). A
            # WEIGHT OFF that failed on a link that could send it counts the weight possibly on
            # (see MotorBridge._disable_resistance_unlocked()), this one included, so after one
            # the switch is refused until a re-init or reconnect confirms the board off.
            nonlocal off_failed, off_confirmed
            confirm = getattr(self.motor_bridge, "disengage_and_confirm", None)
            # On a live writable link every zero is confirmed by the board (settle window), the
            # opening confirmation included: a later WEIGHT OFF's write is only proven by samples
            # sent after it, and if they don't come the bridge counts the weight possibly on.
            needs_confirm = _writable_live_controller_with_sample()
            try:
                if needs_confirm and callable(confirm):
                    off_confirmed = await confirm()
                    off_failed = None
                    if not off_confirmed:
                        raise RuntimeError(
                            "the motor board's latch still reads on: not handing the motor to "
                            "Stock. Turn the weight off and try again; if it stays on, Switch to Custom "
                            "Mode re-checks the board, or use the power switch"
                        )
                else:
                    await self.motor_bridge.disable_resistance()
                    off_failed = None
            except MotorPortReleasedError as released:
                # Already in Stock mode (the port is with the Stock app): nothing can be sent and
                # nothing changes, so the Stock app is relaunched. The weight stays counted as
                # possibly on until Switch to Custom Mode confirms it off.
                off_failed = None
                logger.warning("Switch to Stock while already in Stock mode: %s", released)
                return
            except Exception as disable_exc:
                if self._weight_possibly_on():
                    raise
                off_failed = disable_exc
                logger.warning(
                    "Ignoring disable_resistance error while weight is already off: %s",
                    disable_exc,
                )
            else:
                read_only = getattr(self.motor_bridge, "_read_only_link", None)
                if (
                    self._weight_possibly_on()
                    and callable(confirm)
                    and not (callable(read_only) and read_only())
                ):
                    # The write returned but the newest sample still reads the latch on: the
                    # board's off frame comes after the write, so this can be a reading from
                    # before it. Let the board confirm the weight off (settle window) before
                    # deciding; if it doesn't, the bridge counts the weight as possibly on (FAULT)
                    # and the check below refuses. A failed write raises, as above.
                    off_confirmed = await confirm()
                    if not off_confirmed:
                        logger.warning(
                            "Switch to Stock: the board did not confirm resistance off after "
                            "the weight off"
                        )
            # Releasing the port hands the motor to Stock and stops the daemon's guard,
            # watchdog and cutoffs: not while the weight may still be on (the board's latch
            # reads on, e.g. its disengage wasn't confirmed, or it latched on by itself during
            # the wait below). Checked after every zero, so the release follows a check made
            # after the last zero (only BLE's shutdown runs between them). No sample at all
            # goes ahead.
            if self._weight_possibly_on():
                raise RuntimeError(
                    "the motor board's latch still reads on: not handing the motor to "
                    "Stock. Turn the weight off and try again; if it stays on, Switch to Custom "
                    "Mode re-checks the board, or use the power switch"
                )

        try:
            # 1. Zero load.
            await zero_load()

            # 1b. A Stock teardown or kiosk launch of an earlier Switch to Custom that was cut
            #     short may still be running: a late `am force-stop` would stop the Stock app
            #     launched below, a late `am start` bring the kiosk over it. Give it a moment;
            #     if it still runs, stop here, before BLE or the motor port is released, so
            #     Custom stays as it was (WEIGHT OFF sent) and the switch can be retried.
            undoers = (STOCK_TEARDOWN, KIOSK_LAUNCH)
            waits = any(what in undoers and not fut.done() for what, fut in self._unfinished)
            earlier = await self._still_running(undoers)
            if waits:
                # The weight could have been turned on while this waited (the kiosk is still
                # up): zero it again, whether the switch goes on (the release below then
                # follows a disengage, as before) or stops. If that fails with the weight
                # possibly on, zero_load() raises and the switch reports that failure instead.
                await zero_load()
            if earlier:
                if off_failed is not None:
                    sent: Optional[str] = (
                        "WEIGHT OFF could not be sent (%s), with the weight recorded off"
                        % off_failed
                    )
                else:
                    sent = _weight_off_sent(self.motor_bridge)
                raise EarlierCommandStillRunning(
                    "%s still running and could undo the switch to Stock Mode, so the switch "
                    "stopped before releasing anything%s: switch to Stock Mode again in a "
                    "moment (reboot the Tonal if this persists)"
                    % (_cut_short(earlier), " (%s)" % sent if sent else "")
                )

            # 2. Shut down BLE observers
            ble_was_running = bool(getattr(self.ble_manager, "_running", False))
            await self.ble_manager.disconnect_all()

            # Revalidate after BLE cleanup: do not release the port if the board latched on or
            # the current controller / disengage is not confirmed off on a live link.
            # (If already in STOCK_MODE with no controller, the port is already released.)
            already_stock = (
                getattr(self.motor_bridge, "state", None) == "STOCK_MODE"
                and getattr(self.motor_bridge, "_controller", None) is None
            )
            board_confirmed = getattr(self.motor_bridge, "_board_disengage_confirmed", None)
            live_unconfirmed = _writable_live_controller_with_sample() and (
                not off_confirmed
                or (callable(board_confirmed) and board_confirmed() is False)
            )
            if not already_stock and (self._weight_possibly_on() or live_unconfirmed):
                if ble_was_running:
                    try:
                        await self.ble_manager.start()
                    except Exception as ble_exc:
                        logger.warning(
                            "Switch to Stock refused handoff; failed restoring BLE listeners: %s",
                            ble_exc,
                        )
                raise RuntimeError(
                    "the motor board's latch still reads on: not handing the motor to "
                    "Stock. Turn the weight off and try again; if it stays on, Switch to Custom "
                    "Mode re-checks the board, or use the power switch"
                )

            # 3. Release serial lock
            await self.motor_bridge.release_port()

            if getattr(self.motor_bridge, "mock_mode", False):
                logger.info("Mock mode: simulated Android handoff to %s", STOCK_APP_PACKAGE)
                return {
                    "status": "success",
                    "mode": "STOCK",
                    "detail": f"Simulated transition to Stock Tonal mode ({STOCK_APP_PACKAGE})",
                }

            # 4. Invoke native Android package commands via su
            cmd = (
                "su -c '"
                f"pm enable {STOCK_APP_PACKAGE} && "
                "pm enable com.riptlabs.mcb.service && "
                "{ for p in /dev/ttyACM*; do [ -c \"$p\" ] || continue; chmod 0666 \"$p\" || exit 1; done; } && "
                f"{{ pm enable {LEGACY_STOCK_APP_PACKAGE} 2>/dev/null || true; }} && "
                "{ appops set com.swonal.kiosk SYSTEM_ALERT_WINDOW allow 2>/dev/null || true; } && "
                "am startservice com.swonal.kiosk/.service.StockOverlayService && "
                f"monkey -p {STOCK_APP_PACKAGE} -c android.intent.category.LAUNCHER 1"
                "'"
            )
            process = await asyncio.create_subprocess_shell(
                cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE
            )
            stdout, stderr = await _communicate_bounded(
                process, STOCK_LAUNCH, unfinished=self._unfinished
            )
            if process.returncode != 0:
                err_msg = stderr.decode().strip() or f"su exited with {process.returncode}"
                return {"status": "error", "message": err_msg}

            return {
                "status": "success",
                "mode": "STOCK",
                "detail": stdout.decode().strip(),
            }
        except Exception as exc:
            logger.error("Failure during transition to stock mode: %s", exc)
            return {"status": "error", "message": str(exc)}

    async def _switch_to_custom_steps(self, off_confirmed: bool) -> Dict[str, Any]:
        """Stop Stock Tonal app, release lock-task mode, re-acquire hardware, and open swonal-ui."""
        logger.info("Executing Mode Transition: STOCK TONAL APP -> CUSTOM SWONAL-UI")
        try:
            if getattr(self.motor_bridge, "mock_mode", False):
                await self.motor_bridge.initialize()
                await self.ble_manager.start()
                logger.info("Mock mode: simulated Android handoff to Custom swonal-ui")
                return {
                    "status": "success",
                    "mode": "CUSTOM",
                    "detail": "Simulated transition to Custom swonal-ui mode",
                }

            # 0. A Stock launch or teardown cut short earlier may still be running. It has to be
            #    over before this teardown runs, or it can undo it (e.g. a late `monkey` brings
            #    Stock back, and with it the stock motor service): give it a moment.
            earlier = await self._still_running((STOCK_LAUNCH, STOCK_TEARDOWN))

            # 1. Release LockTaskMode (kiosk pinning) via Tonal launcher broadcast and stop stock processes.
            #    Run each teardown step independently (never `&& ... || true;`, which would skip
            #    stopping/disabling com.riptlabs.mcb.service if an earlier stop exited non-zero),
            #    and exit non-zero if com.riptlabs.mcb.service still reads enabled afterwards.
            cmd_stop = (
                "su -c '"
                "am broadcast -a com.tonal.apps.machineclient2.EXIT_KIOSK 2>/dev/null || true; "
                f"am force-stop {STOCK_APP_PACKAGE} 2>/dev/null || true; "
                f"am force-stop {LAUNCHER_PACKAGE} 2>/dev/null || true; "
                "am force-stop com.riptlabs.mcb.service 2>/dev/null || true; "
                "pm disable com.riptlabs.mcb.service 2>/dev/null || true; "
                f"pm disable {STOCK_APP_PACKAGE} 2>/dev/null || true; "
                f"am force-stop {LEGACY_STOCK_APP_PACKAGE} 2>/dev/null || true; "
                f"pm disable {LEGACY_STOCK_APP_PACKAGE} 2>/dev/null || true; "
                "for p in /dev/ttyACM*; do [ -c \"$p\" ] && chown 0:0 \"$p\" && chmod 0600 \"$p\"; done 2>/dev/null || true; "
                "am stopservice com.swonal.kiosk/.service.StockOverlayService 2>/dev/null || true; "
                "if pm list packages -e 2>/dev/null | tr -d \"\\r\" | grep -qx \"package:com.riptlabs.mcb.service\"; then exit 1; fi"
                "'"
            )
            proc = await asyncio.create_subprocess_shell(
                cmd_stop, stdout=subprocess.PIPE, stderr=subprocess.PIPE
            )
            teardown_timed_out = False
            teardown_failed = False
            try:
                await _communicate_bounded(
                    proc, STOCK_TEARDOWN, STOCK_TEARDOWN_TIMEOUT_SEC, self._unfinished
                )
            except SuCommandTimeout as exc:
                # As with a teardown command that fails: go on, but see step 3.
                logger.warning("%s; continuing the switch", exc)
                teardown_timed_out = True
            else:
                if proc.returncode != 0:
                    logger.warning(
                        "Stock teardown exited with status %s (stock motor service may still be enabled)",
                        proc.returncode,
                    )
                    teardown_failed = True

            # 2. Wait for system USB lock release
            await asyncio.sleep(1.0)

            # 3. Acquire serial controller. If the disengage at the start of the switch wasn't
            #    confirmed (its write failed, or no telemetry showed the latch off), the bring-up
            #    sends a disengage first and waits for the board to report it off, as after a
            #    link loss, instead of just saying IDLE_WEIGHT_OFF. If the board didn't confirm
            #    resistance off (the link is still up and the motor held in FAULT), or the link
            #    was lost during the bring-up (FAULT; the telemetry loop reconnects, disengage
            #    first): finish the handoff so the kiosk is back on screen (it can retry), then
            #    report the error.
            #    Don't open the port while Stock may still have it (the serial lock is only
            #    advisory): while a Stock launch or teardown cut short is still running, after a
            #    teardown that failed (e.g., com.riptlabs.mcb.service still enabled), or after
            #    a teardown that timed out while another process (the stock motor service) still
            #    has the port open or that can't be checked. Skip the motor, still restart BLE
            #    and the kiosk, and report it.
            held: Optional[RuntimeError] = None
            port_problem: Optional[str] = None
            running = earlier
            if teardown_timed_out and not running:
                running = await self._still_running((STOCK_LAUNCH, STOCK_TEARDOWN))
            if running:
                port_problem = "%s still running, so Stock may still take the motor port" % (
                    _cut_short(running)
                )
            elif teardown_timed_out:
                holder = await _motor_port_still_held(
                    [getattr(self.motor_bridge, "_configured_port", "/dev/ttyACM0")]
                )
                if holder is not None:
                    port_problem = "Stock teardown timed out and the motor port is %s" % holder
            elif teardown_failed:
                holder = await _motor_port_still_held(
                    [getattr(self.motor_bridge, "_configured_port", "/dev/ttyACM0")]
                )
                if holder is not None:
                    port_problem = "Stock teardown failed and the motor port is %s" % holder
                else:
                    port_problem = (
                        "Stock teardown failed (com.riptlabs.mcb.service may still be enabled)"
                    )
            if port_problem is not None:
                # No bring-up, so none of its disengage either. A controller still open (Switch
                # to Custom while already in Custom, or after a bring-up that failed) keeps its
                # link and state: send it a WEIGHT OFF instead, or say that the weight may be on
                # if that fails. With no controller open (after Stock) nothing can be written: a
                # weight counted as possibly on makes the WEIGHT OFF fail (MotorPortReleasedError),
                # so the message says the weight may be on. A read-only link gets none, as with
                # the automatic cutoffs: it would only be refused, and put the bridge in FAULT.
                read_only = getattr(self.motor_bridge, "_read_only_link", None)
                if callable(read_only) and read_only():
                    if self._weight_possibly_on():
                        port_problem += (
                            "; the motor link is read-only, so no WEIGHT OFF could be sent and "
                            "the weight may be on"
                        )
                else:
                    try:
                        await self.motor_bridge.disable_resistance()
                    except Exception as off_exc:
                        logger.error("WEIGHT OFF before reporting the port failed: %s", off_exc)
                        if self._weight_possibly_on():
                            port_problem += (
                                "; WEIGHT OFF failed too (%s), so the weight may be on" % off_exc
                            )
                    else:
                        sent = _weight_off_sent(self.motor_bridge)
                        if sent:  # a motor link is still open
                            port_problem += "; " + sent
                held = MotorPortStillHeld(
                    "%s: the motor was not (re)initialized; switch to Custom Mode again "
                    "(reboot the Tonal if this persists)" % port_problem
                )
            else:
                try:
                    await self.motor_bridge.initialize(disable_first=not off_confirmed)
                except (DisengageNotConfirmedError, LinkLostDuringBringUpError) as exc:
                    held = exc

            # 4. Re-establish BLE background listeners
            await self.ble_manager.start()

            # 5. Launch custom native kiosk activity, fallback to browser if not installed
            parsed_url = urlparse(self.server_url)
            safe_url = self.server_url if parsed_url.scheme in ("http", "https") else "http://127.0.0.1:3000"
            inner_cmd = (
                f"am start -n {SWONAL_KIOSK_COMPONENT} || "
                f"am start -a android.intent.action.VIEW -d {shlex.quote(safe_url)} com.android.chrome"
            )
            relaunch_failed: Optional[str] = None
            try:
                proc_launch = await asyncio.create_subprocess_exec(
                    "su", "-c", inner_cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE
                )
                # Tracked: if it is cut short, its `am start` can still bring the kiosk up
                # later, so the next Switch to Stock waits for it.
                _out, launch_err = await _communicate_bounded(
                    proc_launch, KIOSK_LAUNCH, unfinished=self._unfinished
                )
            except Exception as exc:
                if held is None:
                    raise
                relaunch_failed = "kiosk relaunch failed (%s)" % exc
            else:
                if proc_launch.returncode != 0:
                    detail = (launch_err or b"").decode("utf-8", "replace").strip()
                    relaunch_failed = "kiosk relaunch failed (exit %s)%s" % (
                        proc_launch.returncode,
                        ": " + detail if detail else "",
                    )

            if held is not None:
                if relaunch_failed is not None:
                    # Stock is already stopped, so neither interface is on screen: say so as well.
                    logger.error("Motor not ready (%s) and %s", held, relaunch_failed)
                    return {"status": "error", "message": "%s; %s" % (held, relaunch_failed)}
                logger.error("Custom mode is up, but the motor is not ready: %s", held)
                return {"status": "error", "message": str(held)}
            return {"status": "success", "mode": "CUSTOM"}
        except Exception as exc:
            logger.error("Failure during transition to custom mode: %s", exc)
            return {"status": "error", "message": str(exc)}
