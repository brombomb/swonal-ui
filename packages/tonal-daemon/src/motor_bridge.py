"""Motor controller abstraction, safety watchdog, and Phase 1.5 Bar Tilt Cutout."""
from __future__ import annotations

import asyncio
import collections
import contextlib
import functools
import glob
import inspect
import json
import logging
import math
import os
from pathlib import Path
import stat
import struct
import threading
import time
import weakref
from typing import Any, Callable, Dict, Optional, Tuple, Union

from pydantic import BaseModel, Field

if not hasattr(BaseModel, "model_dump"):
    BaseModel.model_dump = BaseModel.dict  # type: ignore[attr-defined]

from src.machine_model import TONAL1, read_android_serial, resolve_machine_limits
from src.mock_motor import MockMotorSimulator
from src.profile_modes import COMPOSITE_PROFILES, profile_parts
from src.start_point import (
    CLEARED as START_POINT_CLEARED,
    JUMPED as START_POINT_JUMPED,
    MOVED as START_POINT_MOVED,
    SPRING_BAND,
    SPRING_SEC,
    StartPointWatch,
)

logger = logging.getLogger("tonal-daemon.motor")

# What the kiosk/companion says is attached; the Tonal does not detect attachments. It only
# changes behaviour in one place: the bar-tilt cutout runs with BAR and nothing else.
VALID_ACCESSORIES = {"HANDLES", "BAR", "ROPE", "ANKLE_STRAPS", "BODYWEIGHT"}
# A combined profile ("chains+burnout", see src/profile_modes.py) is its weight mode's profile
# with the assist's flags (and, for Burnout, drop set's unknown_06/unknown_08) added
# (ResistanceProfile.for_mode's assist): base, modifier, cap and peak are the weight mode's.
# Experimental modes never combine.
STANDARD_PROFILES = {
    "standard", "eccentric", "chains", "spotter", "burnout", "smart_flex"
} | COMPOSITE_PROFILES
EXPERIMENTAL_PROFILES = {
    "bell_eccentric",
    "reverse_chains_eccentric",
    "chains_eccentric",
    "quadratic_eccentric",
    "perturbation",
    "reverse_chains",
    "eccentric_reduction",
}
MODIFIER_PROFILES = (
    {"eccentric", "chains", "smart_flex"} | COMPOSITE_PROFILES | EXPERIMENTAL_PROFILES
)
VALID_PROFILES = STANDARD_PROFILES | EXPERIMENTAL_PROFILES

MSG_CART_POSITION = 0x1020
MSG_COLUMN_ROTATION = 0x1021
MSG_ARM_POSITION = 0x1025
MSG_MOTOR_TELEMETRY = 0x1024
MSG_BLE_CONNECTION = 0x1031
MSG_BLE_CONTROL = 0x1032
MSG_BLE_BUTTON = 0x1033
MSG_BLE_BATT_LEVEL = 0x1037
MSG_BLE_CONNECTION_V2 = 0x2000
MSG_BLE_BUTTON_V2 = 0x2003
MSG_BLE_BATT_V2 = 0x2007
# A relayed button press this soon after the last accepted one is not a new toggle (see
# _on_swolectl_frame(): it is still passed on, marked "debounced").
MCB_BUTTON_DEBOUNCE_SEC = 0.40
# Motor board thermal sample (swolectl's SLOW_STATUS): read only, see decode_thermal_sample().
MSG_THERMAL_SAMPLE = 0x1018
THERMAL_SAMPLE_LEN = 14
# At most one "MCB thermal" log line per location this often (the first sample is logged right away).
THERMAL_LOG_INTERVAL_SEC = 600.0
# Locations kept (Tonal's own tools name 0 left, 1 right, 2 virtual differential, 3 all motors);
# samples for further locations are ignored, so bad data can't grow the table.
THERMAL_MAX_LOCATIONS = 4

# The board's echo of the resistance profile it was sent (swolectl's PROFILE_ECHO). Upstream
# swolectl's protocol notes describe it as the 24-byte 0x0013 profile, echoed back, validated on
# board rev004 with firmware 5.2.18.0 only. The comparison below only reports and warns (see
# _ProfileEchoTracker).
MSG_PROFILE_ECHO = 0x1023
PROFILE_ECHO_LEN = 24
# The one byte the board does not echo: the high byte of the flags word (0x0E-0x0F). Every profile
# swolectl encodes has it 0. A Tonal V1 (board 501-0104, firmware 5.2.18.0) echoed it as 0x03, 0x08,
# 0x3d, 0x40, 0xba or 0xff in 236 of 6874 logged echoes, also for a profile it echoed with 0 before
# and after, and never changed another byte (Basic and Eccentric at 14 weights).
PROFILE_ECHO_BOARD_BYTE = 0x0F
# Earlier profile writes on the link that an echo may still be answering: its bytes can wait in
# the receive path after the next write went out (see _RxOrder), so an echo of one of them, for a
# while after the latest write started, says nothing about it. After PROFILE_ECHO_LATE_SEC the
# board is taken to still hold that earlier profile (a mismatch).
PROFILE_ECHO_HISTORY = 8
PROFILE_ECHO_LATE_SEC = 1.0
PROFILE_ECHO_CONFIRMED = "confirmed"
PROFILE_ECHO_MISMATCH = "mismatch"
PROFILE_ECHO_UNKNOWN = "unknown"

# Physical Tonal V1 rotation degree thresholds (0x1025 rotation_position: ~37° -> R1, ~88° -> R2, ~138° -> R3)
ROTATION_NOTCH_BOUNDARIES = (62, 112)
ROTATION_HYSTERESIS_DEG = 8

# Motor serial link loss. Seen on a Tonal V1 (fw 5.2.18.0): when the motor board hears nothing
# from the host for ~3 s it resets its USB link and drops resistance by itself; /dev/ttyACM0
# disappears and comes back ~0.25 s later (as /dev/ttyACM1). The old serial handle then fails
# every read/write with EIO, so the daemon must reopen the port instead of retrying the dead one.
# I/O failures in the telemetry loop, with no good telemetry frame in between, before declaring loss.
# Only a good frame resets the count: a timeout is not counted, but it is no sign of a live link either.
LINK_LOST_IO_ERRORS = 3
LINK_RECONNECT_INTERVAL_SEC = 1.0
# Deep sleep (MotorBridge.enter_sleep()): how often the released port is looked at (a stat, never an
# open) and a SLEEPING frame goes out.
SLEEP_WATCH_INTERVAL_SEC = 1.0
# The app turns the screen off right after the daemon let go, and the tablet then cuts the motor
# board's USB power. If the port is still there after this long, that didn't happen: the board is
# powered with nobody watching it, so the daemon takes it back.
SLEEP_POWER_OFF_WAIT_SEC = 15.0
# How long after "asleep" the app's screen-off may still be on its way (the app gives its screen
# command 5 s, and the hub loses power a moment later). A wake asked for meanwhile waits for the
# port to vanish first: brought up before that, the link would be cut under it.
SLEEP_SCREEN_OFF_GRACE_SEC = 7.0
# A wake waits this long for the port to come back (screen on, hub powered, board enumerated: about
# 1-2 s on a Tonal V1), then this long for Android to finish setting up the new device node.
SLEEP_WAKE_PORT_WAIT_SEC = 10.0
SLEEP_WAKE_PORT_SETTLE_SEC = 0.5
# After sleep's minimum-weight profile write: how long to wait for a sample the board sent after it.
SLEEP_FRESH_SAMPLE_WAIT_SEC = 0.5
# How long sleep entry waits for the board to echo the minimum-weight profile, and how often it
# writes it. A Tonal V1 echoed all 54 profile writes in one day's log, after 146 ms at the latest.
SLEEP_PROFILE_ECHO_WAIT_SEC = 0.5
SLEEP_PROFILE_WRITES = 2
# Before that, how long after any earlier profile write: the board has echoed that one by then, or
# never will. Then a sample sent later still, so what waited in the receive path has been read too:
# no earlier echo can pass for the one of the sleep's own write.
SLEEP_PROFILE_QUIET_SEC = PROFILE_ECHO_LATE_SEC
# Turns the tablet's screen on, and with it the motor board's USB power (KEYCODE_WAKEUP: does
# nothing if it is on already).
SCREEN_ON_COMMAND = ("su", "-c", "input keyevent 224")
SCREEN_ON_TIMEOUT_SEC = 5.0

# The board's "Timed Weight Off" (feature 6): while on, the board takes the weight off by itself
# once the cables have been still for the delay. On only in Deep sleep, when nothing else watches
# the board; left on in normal use it would drop the weight during a still hold.
MSG_TIMED_OFF_SET = 0x102A  # <4H: feature, enable, 2, delay_ms
MSG_TIMED_OFF_GET = 0x102B  # <2H: feature, 0
MSG_TIMED_OFF_REPLY = 0x102C  # <4H: feature, enabled, 0x12, delay_ms, ...; error <3H: feature, 3, 0
TIMED_OFF_FEATURE = 6
TIMED_OFF_READ = (MSG_TIMED_OFF_GET, struct.pack("<2H", TIMED_OFF_FEATURE, 0))
TIMED_OFF_DELAY_MS = 1000  # the board raises anything under 350
TIMED_OFF_REPLY_WAIT_SEC = 0.5
TIMED_OFF_OWED_SEC = 1.0  # from a request: until then its answer may still be on the way
TIMED_OFF_CLEAR_ATTEMPTS = 2  # for a board known to have the feature, else one
# How long after an engage refused with the weight on to look for the weight off (see
# _clear_timed_off_once_off()).
TIMED_OFF_CLEAR_WAIT_SEC = 3.0
TIMED_OFF_FIRMWARE = ("5.2.18.0",)  # has it (seen on a V1): silence from it is not "no feature"
# After the reconnect disengage, how long to wait for the board's own enable latch to read off.
# Without that the outage continues and the link is retried.
LINK_DISENGAGE_CONFIRM_SEC = 1.0
# A telemetry-loop cutoff's disengage still pending after this long (waiting for _cmd_lock or a
# write stuck past swolectl's timeouts) is cancelled and sent afresh; the loop checks it on every
# tick (see _supervise_loop_stop()).
LOOP_STOP_STUCK_SEC = 10.0
# A disengage write still in flight this long after it started is hung (swolectl's serial writes
# time out after 1 s, its replies after 3 s): a stuck loop stop then declares the link lost
# instead of sending a fresh write on the same path (see _supervise_loop_stop()).
DISENGAGE_WRITE_STUCK_SEC = 5.0
# The latch must read off in every new sample seen for this long (and in at least
# LINK_DISENGAGE_SETTLE_SAMPLES of them). swolectl's reader does read(512) with a 0.1 s timeout,
# so frames arrive in batches up to ~100 ms old: the first sample after the write can predate the
# board applying the disengage. The window spans more than two such batches.
LINK_DISENGAGE_SETTLE_SEC = 0.25
LINK_DISENGAGE_SETTLE_SAMPLES = 3
# A refused button press sends a disengage and waits for the board to confirm it, again after each
# WEIGHT OFF sent past the command lock meanwhile (_disengage_after_held_press_unlocked). The whole
# confirmation is capped at this, counted from before its write: past it the press stays in FAULT
# with the weight counted possibly on.
# The heartbeat watchdog, bar-tilt and inactivity cutoffs hold their disengage while it confirms
# (_held_press_confirming): the press is already sending and confirming that disengage, and each
# cutoff write would make it confirm again (with a stale heartbeat the watchdog fires again as soon
# as its previous loop stop has ended, so the press would never finish). Their timers and the
# bar's dwell keep running, so a cutoff that came due fires on the first tick after a press that
# ends in FAULT (or once a loop stop still in flight then has ended, see _loop_stop_busy()): at
# most this long after the press's write, plus the writes still outstanding then (the press's
# own, if it hasn't returned, and at most two WEIGHT OFF writes sent past the lock: one in flight
# and its one follow-up, _held_press_off_to_join()), sent one at a time, plus the write of a loop
# stop still in flight then (itself a disengage). Resending sooner would
# not help: each confirmation pass gives up LINK_DISENGAGE_CONFIRM_SEC after it starts, and every
# pass starts once the latest disengage write has returned, so while the press confirms none is
# much older than that.
HELD_PRESS_CONFIRM_CAP_SEC = 3 * LINK_DISENGAGE_CONFIRM_SEC
# A WEIGHT OFF waiting for _cmd_lock while the WEIGHT OFF bypass is open but not yet usable (e.g.
# a bring-up whose port swolectl hasn't opened yet) checks it again this often (see
# MotorBridge._cmd_lock_or_weight_off_bypass()).
WEIGHT_OFF_BYPASS_RECHECK_SEC = 0.02

# A telemetry-loop tick that raises skips the uncommanded-engage, bar-tilt and inactivity checks,
# which run after the frame is built. If ticks keep failing for this long and the latest error is
# not a link error (e.g. a sample field the frame build can't convert), the loop's fail-safe
# enters FAULT and sends WEIGHT OFF, whatever the board reads (a redundant one is harmless).
TELEMETRY_LOOP_FAULT_SEC = 2.0
# Minimum time between the fail-safe's disengages, counted from when the previous write started.
TELEMETRY_LOOP_FAULT_RETRY_SEC = 2.0
# Telemetry-loop errors are logged (with their traceback) at most once per this many seconds,
# with a count of the ones not logged since, instead of one line per failed tick (~10 per second).
TELEMETRY_LOOP_ERROR_LOG_INTERVAL_SEC = 10.0

# Event-loop stall watchdog (LoopStallWatchdog). The heartbeat watchdog, the bar-tilt, inactivity
# and uncommanded-engage checks and the link recovery all run in the hardware telemetry loop. If it
# stops ticking (the asyncio event loop is blocked, or the loop task hangs on an await), the process
# stays up with none of them running, and the supervisor only restarts a daemon that exits. No tick
# for this long, in hardware mode once the loop has ticked and while no motor link reconnect or port
# release is running, ends the process. It is a backstop behind the loop's own cutoffs, so it is
# longer than the heartbeat watchdog's default watchdog_timeout_sec (5 s).
LOOP_STALL_TIMEOUT_SEC = 10.0
LOOP_STALL_CHECK_INTERVAL_SEC = 1.0
# A motor link reconnect pauses the watchdog (see _pauses_loop_stall_watchdog()), and so does
# release_port()'s loop stop and port close: swolectl's handshake alone can wait 4 x 3 s for frames,
# plus up to 1 s per write and LINK_DISENGAGE_CONFIRM_SEC (the bring-up's minimum-profile write and
# a disengage re-sent before and after it add about 5 s more). Pauses stop covering a loop that hasn't
# ticked once the oldest one in progress has lasted this long, and no tick at all for this plus
# LOOP_STALL_TIMEOUT_SEC is a stall whatever pauses there are (see LoopStallWatchdog.check()).
LOOP_STALL_PAUSE_MAX_SEC = 60.0
# How long the watchdog waits for its last-resort WEIGHT OFF and its CRITICAL log line before it
# exits anyway (swolectl's serial write timeout is 1 s).
LOOP_STALL_EXIT_GRACE_SEC = 1.5
# The exit status the supervisor logs for a stall ("daemon exited (status 70)"; EX_SOFTWARE).
LOOP_STALL_EXIT_CODE = 70
# supervise-daemon.sh sets SWONAL_SUPERVISED=1 and its own pid for the daemon it starts. Only a
# daemon whose supervisor is still there to restart it exits on a stall (see
# LoopStallWatchdog.restart_blocker()): started any other way (start-daemon.sh's fallback without
# the supervisor, by hand), nothing would start it again and do the startup disengage.
LOOP_STALL_SUPERVISED_ENV = "SWONAL_SUPERVISED"
LOOP_STALL_SUPERVISOR_PID_ENV = "SWONAL_SUPERVISOR_PID"


def quantize_arm_rotation_notch(raw_value: int, prev_notch: int = 1) -> int:
    """Convert raw 0x1025 rotation_position degrees (or already-discrete 1..3 notch) into R1..R3."""
    if raw_value <= 3:
        return max(1, int(raw_value))
    b1, b2 = ROTATION_NOTCH_BOUNDARIES
    h = ROTATION_HYSTERESIS_DEG
    if prev_notch <= 1:
        if raw_value >= b2 + h:
            return 3
        if raw_value >= b1 + h:
            return 2
        return 1
    if prev_notch == 2:
        if raw_value < b1 - h:
            return 1
        if raw_value >= b2 + h:
            return 3
        return 2
    # prev_notch >= 3
    if raw_value < b1 - h:
        return 1
    if raw_value < b2 - h:
        return 2
    return 3


ANGLE_FOLDED = 0


def decode_telescope_angle_notch(raw_telescope: int) -> Optional[int]:
    """Convert the raw 0x1025 angle detent (swolectl's telescope_position) into the reported angle.

    Seen on a Tonal V1 (firmware 5.2.18.0), setting each detent by hand: raw 1 = arm folded,
    2 = pointing down (~36 deg) ... 6 = pointing up (~135 deg), 0 = between detents.
    Reported: folded -> 0 (ANGLE_FOLDED), 2..6 -> A1..A5, between -> None (keep the last value).
    Folded used to read A1, the same as pointing down, so a folded arm looked aligned.
    """
    raw = int(raw_telescope)
    if raw <= 0:
        return None
    if raw == 1:
        return ANGLE_FOLDED
    return min(5, raw - 1)


def decode_cart_position(payload: bytes) -> tuple[int, int]:
    """Decode swolectl 0x1020 (2 bytes: left height, right height)."""
    if len(payload) != 2:
        raise ValueError("cart position (0x1020) must be 2 bytes")
    return int(payload[0]), int(payload[1])


def decode_column_rotation(payload: bytes) -> tuple[int, bool, int, bool]:
    """Decode swolectl 0x1021 (4 bytes: [left_unlocked, left_pos, right_unlocked, right_pos])."""
    if len(payload) != 4:
        raise ValueError("column rotation (0x1021) must be 4 bytes")
    return int(payload[1]), bool(payload[0]), int(payload[3]), bool(payload[2])


def decode_arm_position(payload: bytes) -> dict[str, Any]:
    """Decode swolectl 0x1025 (4-byte LE per-side telescope, angle, side, lock flags)."""
    if len(payload) != 4:
        raise ValueError("arm position (0x1025) must be 4 bytes")
    packed = int.from_bytes(payload, "little")
    side_id = (packed >> 16) & 0x0F
    return {
        "telescope_position": packed & 0xFF,
        "angle": (packed >> 8) & 0xFF,
        "side": "left" if side_id == 0 else "right",
        "is_rotation_locked": bool(packed & (1 << 20)),
        "is_rotation_and_telescope_locked": bool(packed & (1 << 21)),
    }


def decode_thermal_sample(payload: bytes) -> dict[str, Any]:
    """Decode the motor board's 0x1018 thermal sample (swolectl: "slow status", 14 bytes).

    Seven little-endian 16-bit fields: motor, driver (inverter), shunt and MCU temperatures as
    signed tenths of a degree C, then fan duty (%), fan speed (rpm) and location (0 = left motor,
    1 = right motor) unsigned. The board's firmware runs the fan itself; this only reads it.
    """
    if len(payload) != THERMAL_SAMPLE_LEN:
        raise ValueError(
            f"thermal sample (0x1018) must be {THERMAL_SAMPLE_LEN} bytes, got {len(payload)}"
        )
    motor, driver, shunt, mcu, fan_pct, fan_rpm, location = struct.unpack(
        "<hhhhHHH", bytes(payload)
    )
    return {
        "motor_c": motor / 10.0,
        "driver_c": driver / 10.0,
        "shunt_c": shunt / 10.0,
        "mcu_c": mcu / 10.0,
        "fan_pct": fan_pct,
        "fan_rpm": fan_rpm,
        "location": location,
    }


def _profile_peak_lb(weight_lb: float, profile: str, modifier_pct: int) -> float:
    """The peak load, in lb, of the profile swolectl builds for this weight, mode and modifier.

    The bridge sends the weight rounded to 0.1 lb. swolectl's ResistanceProfile.for_mode works in
    tenths of a pound (base = round(lb * 10), modifier = floor(base * pct / 100 + 0.5)), and its
    SafetyPolicy checks that peak (base + modifier) against the cap. So a request whose
    unrounded total is just under the cap can still round over it: 147.05 lb + 36% is 199.99 lb,
    but its peak is 200.1 lb. ``modifier_pct`` is the effective (already capped) modifier; only
    MODIFIER_PROFILES add one.
    """
    base_tenths = round(round(float(weight_lb), 1) * 10)
    modifier_tenths = (
        math.floor(base_tenths * modifier_pct / 100.0 + 0.5) if profile in MODIFIER_PROFILES else 0
    )
    return (base_tenths + modifier_tenths) / 10.0


def _engaged_reading_lb(sample: Any, name: str, engaged: bool) -> Optional[float]:
    """A motor telemetry weight field, in lb, while the board reads engaged; else None."""
    value = getattr(sample, name, None) if engaged else None
    return None if value is None else round(float(value), 1)


def _is_accessory_button_press(payload: bytes) -> bool:
    """True only for a handle/bar button press in a 0x2003 frame (see _on_swolectl_frame).

    Seen on a Tonal V1 (firmware 5.2.18.0): byte 8 = (button << 4) | event, byte 9 = 0x01 on
    press for handles and the bar button, 0x21 for the arm rotation-release button (rejected:
    it only unlocks the arm). Each handle has two buttons, one at each end, which both toggle
    weight on the stock app: button 1 = 0x01, button 2 = 0x11. The motor board also engages
    by itself on a button-2 press, so ignoring it leaves resistance the daemon doesn't track.
    """
    if len(payload) < 10:
        return False
    return payload[8] in (0x01, 0x11) and payload[9] == 0x01


async def _to_thread(fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
    if hasattr(asyncio, "to_thread"):
        return await asyncio.to_thread(fn, *args, **kwargs)
    import functools
    loop = asyncio.get_running_loop()
    return await loop.run_in_executor(None, functools.partial(fn, *args, **kwargs))


async def _in_daemon_thread(fn: Callable[[], Any]) -> Any:
    """Run the blocking ``fn`` in a daemon thread of its own and wait for its result. For the
    firmware record's reads and writes: Python joins the default executor's workers when the
    interpreter exits, so one that storage never answers would keep the daemon process alive
    after its shutdown (and its supervisor from restarting it); a daemon thread is abandoned
    instead. A save replaces the record atomically (see _write_json_atomically()), so a
    process that ends mid-save leaves the old file or the new one. An in-place invalidation
    (see _invalidate_file_in_place()) cut short once it has started writing leaves a file that
    doesn't parse, which counts as no usable record (fail closed); one that ends before it
    writes anything leaves the old record, as a daemon that dies before the record is changed
    does (a residual risk: see DECISIONS.md)."""
    loop = asyncio.get_running_loop()
    future = loop.create_future()

    def settle(result: Any, exc: Optional[BaseException]) -> None:
        if future.done():  # the waiter was cancelled
            return
        if exc is not None:
            future.set_exception(exc)
        else:
            future.set_result(result)

    def run() -> None:
        result: Any = None
        error: Optional[BaseException] = None
        try:
            result = fn()
        except Exception as exc:
            error = exc
        try:
            loop.call_soon_threadsafe(settle, result, error)
        except Exception:
            pass  # the event loop has closed (daemon shutdown): nobody is waiting

    threading.Thread(target=run, name="swonal-firmware-record", daemon=True).start()
    return await future


async def _invoke_controller(fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
    """Invoke either an async mock method or a blocking synchronous swolectl method."""
    if inspect.iscoroutinefunction(fn):
        return await fn(*args, **kwargs)
    result = await _to_thread(fn, *args, **kwargs)
    if inspect.isawaitable(result):
        return await result
    return result


def _write_json_atomically(path: Path, data: dict) -> None:
    """Write ``data`` as JSON to ``path`` through a temporary file in the same directory and
    os.replace(), so a crash or a full disk leaves the old file or the new one, never a torn one;
    then sync the directory so the rename survives a power loss. Blocking: run it in a worker
    thread."""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    try:
        with open(str(tmp), "w", encoding="utf-8") as f:
            json.dump(data, f)
            f.flush()
            os.fsync(f.fileno())
        os.replace(str(tmp), str(path))
    except BaseException:
        try:
            os.unlink(str(tmp))
        except OSError:
            pass
        raise
    _fsync_directory(path.parent)


def _remove_file_if_present(path: Path) -> Optional[OSError]:
    """Delete ``path``; raise FileNotFoundError if there was none, or another OSError if it
    can't be deleted (e.g. no permission: never mistaken for absence). After a deletion, return
    the error that kept it from being synced to storage (see _fsync_directory()), or None.
    Blocking: run it in a worker thread."""
    os.unlink(str(path))
    return _fsync_directory(path.parent)


def _invalidate_file_in_place(path: Path, data: dict) -> None:
    """Overwrite the existing file ``path`` in place with ``data`` as JSON, for when it can't be
    deleted: needs read and write permission on the file, not write permission on its
    directory. Never creates the file (FileNotFoundError if it is gone) and never follows a
    symlink (an unlink would only have removed the link). The file is flushed and synced; until
    then a power loss can leave the old contents, as an unsynced deletion can. Raises OSError if
    it can't be written. Blocking: run it in a worker thread."""
    encoded = json.dumps(data).encode("utf-8")
    fd = os.open(str(path), os.O_RDWR | getattr(os, "O_NOFOLLOW", 0))
    with os.fdopen(fd, "r+b") as handle:
        handle.write(encoded)
        handle.truncate()
        handle.flush()
        os.fsync(handle.fileno())
    _fsync_directory(path.parent)  # best effort: nothing in the directory itself changed


def _fsync_directory(directory: Path) -> Optional[OSError]:
    """Best effort: make a rename or deletion in ``directory`` survive a power loss. Not every
    platform can open a directory (Windows can't); the file operation itself has happened.
    Returns the error that kept it from being synced (None once synced), for callers that
    report it."""
    if os.name == "nt":
        return None  # a directory can't be opened there (development only)
    try:
        fd = os.open(str(directory), os.O_RDONLY)
    except OSError as exc:
        return exc
    try:
        os.fsync(fd)
    except OSError as exc:
        return exc
    finally:
        try:
            os.close(fd)
        except OSError:
            pass
    return None


async def _finish_even_if_cancelled(awaitable: Any) -> Any:
    """Await `awaitable` to the end, even if the caller is cancelled meanwhile, then re-raise
    the cancellation. For controller calls running in a worker thread, which cancelling can't
    stop: the caller keeps holding its lock until the thread has returned."""
    fut = asyncio.ensure_future(awaitable)
    cancelled = False
    while True:
        try:
            result = await asyncio.shield(fut)
            break
        except asyncio.CancelledError:
            if fut.cancelled():
                raise
            cancelled = True  # wait on; the next pass returns once it is done
        except Exception:
            if cancelled:
                raise asyncio.CancelledError()
            raise
    if cancelled:
        raise asyncio.CancelledError()
    return result


class MotorLoadRefused(ValueError):
    """A ``require_disengaged`` load (weight / mode / attachment) was refused.

    Apps set ``require_disengaged`` on loads they start themselves (next routine step, a Work-In
    partner's settings, a remembered exercise), which must never land on an engaged motor: the
    lifter would get a different weight in hand, and on the BAR the attachment drives the bar-tilt
    cutout. The lifter's own +/- and mode buttons don't set it and still adjust the lift in hand.

    ``code`` is ``"ENGAGED"`` (the weight is on, or Stock mode owns the motor: either way not now,
    so an app owes it until the motor is its own again with the weight off) or ``"LINK_LOST"``
    (the motor board link is down, or there is no controller to write to, so the weight state
    isn't known). A ValueError, so callers that only catch ValueError still report it instead of
    dropping the client.
    """

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


class ModeSwitchEngageRefused(RuntimeError):
    """An engage was refused because a mode switch (Custom / Stock) is in progress.

    Raised from every engage path (WebSocket enable / toggle, a Smart Handle / Bar button press,
    the mock bar-tilt auto enable) while ``begin_engage_block`` holds engages for a switch. Its
    stock-app teardown and motor re-init take seconds, and nothing should put weight on in that
    window. Turning the weight off is never refused. A RuntimeError, so callers that already
    catch RuntimeError from enable / toggle keep working.
    """

    code = "MODE_SWITCH_IN_PROGRESS"

    def __init__(self, reason: str) -> None:
        super().__init__("Refused: %s in progress; Weight On is blocked until it finishes" % reason)
        self.reason = reason


class CableState(BaseModel):
    """One cable: position and velocity are measured per cable (telemetry words 12-15).

    `load_lb` is not: the board reports one applied weight for its single motor and no force per
    cable. That weight is what each cable pulls (the profile's base weight is per cable), so
    `load_lb` is the frame's `applied_resistance_lb`, the same on both sides, with the weight on
    (else 0). It was `applied / 2` before, half of each cable's real pull. Kept for older clients.
    """

    position: float = 0.0
    velocity: float = 0.0
    load_lb: float = 0.0


class ArmRotationState(BaseModel):
    left: int = 2
    right: int = 2
    left_unlocked: bool = False
    right_unlocked: bool = False

    def __getitem__(self, key: str) -> Any:
        return getattr(self, key)

    def get(self, key: str, default: Any = None) -> Any:
        return getattr(self, key, default)

    def __eq__(self, other: Any) -> bool:
        if isinstance(other, dict):
            return self.model_dump() == other
        return super().__eq__(other)


class ArmPositions(BaseModel):
    height: Dict[str, int] = Field(default_factory=lambda: {"left": 4, "right": 4})
    rotation: ArmRotationState = Field(default_factory=ArmRotationState)
    angle: Dict[str, int] = Field(default_factory=lambda: {"left": 1, "right": 1})


class TelemetryFrame(BaseModel):
    type: str = "telemetry"
    mode: str = "CUSTOM"
    weight_enabled: bool = False
    target_weight_lb: float = 45.0
    applied_resistance_lb: float = 0.0
    profile_mode: str = "standard"
    modifier_pct: int = 0
    rep_count: int = 0
    accessory: str = "HANDLES"
    left_cable: CableState = Field(default_factory=CableState)
    right_cable: CableState = Field(default_factory=CableState)
    arm_positions: ArmPositions = Field(default_factory=ArmPositions)
    link_lost: bool = False  # True while the motor board link is down (values are not live)
    motor_state: Optional[str] = None  # Bridge state ("IDLE_WEIGHT_OFF", "ENGAGED", "FAULT", "STOCK_MODE")
    # True only while motor_state reads FAULT because a refused handle / bar press is confirming its
    # disengage (the board latched the press on by itself; MotorBridge.
    # _disengage_after_held_press_unlocked() counts the weight possibly on until the board confirms
    # off). A safety_event for the press follows within HELD_PRESS_CONFIRM_CAP_SEC either way: the
    # hold's reason once the board confirms off, else HELD_PRESS_NOT_CONFIRMED_OFF (a cutout). False
    # in every other FAULT, including one the press began in and one the telemetry-loop fail-safe
    # enters while it confirms. An app may hold back a fault banner meanwhile; nothing else changes.
    held_press_confirming: bool = False
    # The motor's own base weight (telemetry word 3) and spotted weight (word 7), lb: on swolectl
    # hardware frames while the board reads engaged; on mock frames while the weight is on with
    # Spotter or Burnout (alone or combined). Else None.
    # What they show under Spotter / Burnout has not been measured on a Tonal.
    motor_base_weight_lb: Optional[float] = None
    spotted_weight_lb: Optional[float] = None
    # The board moved the load's start point to where the cables were held (see start_point.py): the
    # pull is slack until the cable goes in past it, with the weight still on. Informational.
    start_point_moved: bool = False


# expected_accessory after a daemon restart when the kept declaration can't be read: matches no
# attachment, so button engages stay held until an app declares (or clears) one again.
UNKNOWN_ACCESSORY = "UNKNOWN"
# The longest owner an expect_accessory may name (an app's id for its declaration; see
# MotorBridge.set_expected_accessory).
MAX_DECLARATION_OWNER_LEN = 64
# The maintenance lock (the kiosk's app updater and Restart / Shut Down, see set_maintenance_lock())
# is kept on disk while held, so a daemon restarted meanwhile (the loop-stall watchdog's exit, a
# crash the supervisor restarts, the updater's own daemon restart) comes up locked. A kept lock
# holds at most this long after the last acquire, and never past a reboot: it can't keep a
# motor locked for good if nothing comes back to release it. A live client re-acquires to extend
# it (the Restart / Shut Down keeper does every 5 s); a single acquire covers an app update.
MAINTENANCE_LOCK_KEEP_SEC = 15 * 60.0
# How long a daemon waits for the kept maintenance lock to be read at startup before it takes the
# file for unreadable (held for MAINTENANCE_LOCK_KEEP_SEC). Engages are refused until it answers.
MAINTENANCE_LOCK_RESTORE_TIMEOUT_SEC = 5.0
DEFAULT_MAINTENANCE_LOCK_PATH = "/data/local/swonal-maintenance-lock.json"
BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id"


def _boot_id() -> Optional[str]:
    """This boot's id (Linux), or None if it can't be read."""
    try:
        with open(BOOT_ID_PATH, encoding="ascii") as f:
            return f.read().strip() or None
    except Exception:
        return None

# Where the motor firmware verified from the board's cold-start version announcement (0x1000) is
# kept, so a warm link (the board already streaming, which never announces) can be checked against
# it. Next to the arm-position and expected-accessory files. See _verify_link_firmware().
DEFAULT_FIRMWARE_RECORD_PATH = "/data/local/swonal-motor-firmware.json"
# The arm-position cache and the expected-accessory declaration on hardware, when the config
# names no daemon.arm_cache_path / daemon.expected_accessory_path (--mock keeps neither).
DEFAULT_ARM_CACHE_PATH = "/data/local/swonal-arm-positions.json"
DEFAULT_EXPECTED_ACCESSORY_PATH = "/data/local/swonal-expected-accessory.json"
# How the firmware on the current motor link was verified (/health "firmware_verified_by").
FIRMWARE_VERIFIED_BY_ANNOUNCEMENT = "announcement"
FIRMWARE_VERIFIED_BY_LAST_COLD_START = "last_cold_start"
FIRMWARE_VERIFIED_BY_NONE = "none"
# How long a daemon shutdown waits for firmware-record writes still queued (see
# MotorBridge.finish_record_writes()); nothing is waiting on the motor by then.
FIRMWARE_RECORD_SHUTDOWN_WAIT_SEC = 5.0
_NO_RECORD_PATH = "no firmware record is kept (daemon.firmware_record_path is not set)"

FIRMWARE_POWER_CYCLE_HINT = "power-cycle the Tonal to verify motor firmware"
# firmware_problem from the start of a bring-up until its firmware check: a bring-up that fails
# before that check (e.g. swolectl's handshake times out) leaves the link unverified.
FIRMWARE_NOT_CHECKED_PROBLEM = (
    "Motor firmware not verified: this link's bring-up did not get as far as its firmware check"
)


# The safety_event reason for a held button press whose weight off was not confirmed (see
# ButtonEngageHeld.off_not_confirmed): the weight may be on. Not one of the held-press reasons, so
# every app shows it as a cutout; the hold's own reason goes in its held_reason field.
HELD_PRESS_NOT_CONFIRMED_OFF = "HELD_PRESS_NOT_CONFIRMED_OFF"


class ButtonEngageHeld(RuntimeError):
    """A Smart Handle / Bar button press asked to engage while an app holds button engages.

    Raised by ``toggle_resistance(from_button=True)``, after it has tried to send a disengage
    (the board latches a button-2 press on by itself; see _disengage_after_held_press_unlocked);
    the subclasses say why (``code`` is the ``reason``
    of the ``safety_event`` the daemon broadcasts). Turning the weight off is never refused. A
    RuntimeError, so callers that already catch RuntimeError from toggle_resistance keep
    working.

    ``off_not_confirmed`` is True unless that disengage was sent and the board confirmed the
    weight off: the write failed or wasn't confirmed in time (the bridge is then in FAULT with the
    weight possibly on), or no disengage could be sent (a read-only link, STOCK_MODE or
    DISCONNECTED) or was skipped because an app turned the weight on meanwhile. The press must then
    be reported as that (HELD_PRESS_NOT_CONFIRMED_OFF), not as a held press, which apps take to
    mean nothing engaged.
    """

    code = ""
    off_not_confirmed = False

    def safety_event_fields(self) -> dict:
        """Extra fields for the broadcast ``safety_event`` (between ``source`` and ``message``)."""
        return {}


class ButtonEngageRefused(ButtonEngageHeld):
    """A Smart Handle / Bar button press asked to engage while the app still owes an attachment.

    Raised when an app has declared, with ``set_expected_accessory``, the attachment of the step
    it shows and the daemon's ``active_accessory`` is still another one (the app's
    ``set_accessory`` hasn't landed yet).
    """

    code = "ACCESSORY_PENDING"

    def __init__(self, expected_accessory: str, active_accessory: str) -> None:
        super().__init__(
            "Refused: the attachment for this step (%s) has not reached the daemon yet "
            "(active: %s)" % (expected_accessory, active_accessory)
        )
        self.expected_accessory = expected_accessory
        self.active_accessory = active_accessory

    def safety_event_fields(self) -> dict:
        return {
            "expected_accessory": self.expected_accessory,
            "active_accessory": self.active_accessory,
        }


class StepLoadPendingRefused(ButtonEngageHeld):
    """A Smart Handle / Bar button press asked to engage while an app holds the next step's load.

    Raised while an app has set ``set_button_engage_hold(True)``: it owes the next step's
    attachment and weight (the kiosk owes a Companion's step load while the set just lifted
    isn't logged), so an engage now would lift the old step's load. The app's own engage is not
    held.
    """

    code = "STEP_LOAD_PENDING"

    def __init__(self) -> None:
        super().__init__(
            "Refused: an app is holding button engages until the next step's load is sent"
        )


class OffTonalStepRefused(ButtonEngageHeld):
    """A Smart Handle / Bar button press asked to engage while an app shows an off-Tonal step.

    Raised while an app has said, with ``set_off_tonal_step(True)``, that the step it shows is
    done away from the Tonal (dumbbells, bodyweight): nothing should engage then. A
    ButtonEngageHeld (code OFF_TONAL_STEP), so a refused press is handled as any held press:
    toggle_resistance sends a disengage first (the board latches a button-2 press on by itself)
    and the daemon broadcasts the refusal. Its own hold, apart from step_load_hold: each is set
    and cleared by its own command. The app's own engage is not held (the kiosk refuses its own
    Weight On on such a step).
    """

    code = "OFF_TONAL_STEP"

    def __init__(self) -> None:
        super().__init__(
            "Refused: the step shown is done off the Tonal, so a handle button doesn't turn the "
            "weight on"
        )


class MotorAsleepEngageRefused(ModeSwitchEngageRefused):
    """An engage was refused because the motor is in Deep sleep or still waking from it.

    Never an implicit wake and engage. A ModeSwitchEngageRefused, so every engage path answers it
    the same way (coded reply; a refused button press gets a disengage, which wakes the motor)."""

    code = "SLEEPING"

    def __init__(self, waking: bool = False) -> None:
        RuntimeError.__init__(
            self,
            "Refused: the motor is waking up; try again in a moment"
            if waking
            else "Refused: Tonal is asleep; tap its screen",
        )
        self.reason = "motor waking up" if waking else "motor asleep"


class MotorAsleepError(RuntimeError):
    """A disengage reached the write step in Deep sleep, where there is no link to write to. The
    caller wakes the motor (whose bring-up disengages and confirms) or fails; it is never taken
    for a WEIGHT OFF."""


class SleepRefused(RuntimeError):
    """Deep sleep was refused; the motor stays awake and supervised, as before the request."""


class DisengageOnRetiredLinkError(RuntimeError):
    """A disengage write returned after its link was retired (link loss, or a release to Stock
    mode): it says nothing about the current link, so it never counts as off."""


class MotorPortReleasedError(RuntimeError):
    """WEIGHT OFF while the motor port is released to Stock mode with the weight counted as
    possibly on: nothing can be sent, so it is not acknowledged (REST 503, a WebSocket error),
    and the weight stays counted as possibly on until the next Custom bring-up confirms off."""


class MaintenanceLockNotKeptError(RuntimeError):
    """A maintenance-lock acquire that is not acknowledged (REST 503; the kiosk's app updater then
    aborts and releases it): its lock file could not be written (or there is none, in hardware
    mode), so a restart would come up unlocked, though the lock holds in this daemon; or the lock
    was released before the acquire was answered."""


class DisengageNotConfirmedError(RuntimeError):
    """The link came up, but the board did not confirm resistance off after the disengage.

    The bridge is left in FAULT with weight_enabled True; telemetry, the watchdog and
    disable_resistance() keep working, and a later initialize() tries again.
    """


class _OffConfirmationSuperseded(Exception):
    """A held press's confirmation pass stopped early because a newer WEIGHT OFF went past the
    lock while it waited (see _send_and_confirm_held_press_off()): that write is now the latest,
    so the press confirms from samples after it instead. Never raised outside that confirmation."""


class LinkLostDuringBringUpError(RuntimeError):
    """The motor link was lost (or its reader stopped) during a bring-up on that link, or, at
    daemon startup, never came up (port open error, swolectl BringUpError, handshake timeout).

    The bridge is left in FAULT with _link_lost set, so the telemetry loop reconnects the way it
    does after any link loss (new link, disengage first and confirmed).
    """

class BringUpProfileNotWrittenError(DisengageNotConfirmedError):
    """The board confirmed resistance off, but the bring-up could not write its minimum-weight
    profile (see MotorBridge._write_bring_up_profile()), so the board may still hold a stale one
    that a handle button it handles in firmware would engage.

    Handled like DisengageNotConfirmedError (its base): the bridge is left in FAULT, enables are
    refused, and weight_enabled is set True (counted as possibly on; a WEIGHT OFF sent during the
    bring-up that completes as it ends turns it off again). A later bring-up tries again:
    initialize() (Switch to Custom Mode), or the reconnect after a later link loss. A reconnect
    whose link still works keeps it in FAULT (see _try_reconnect()); one whose link died retries.
    """


class MotorFirmwareNotVerifiedError(DisengageNotConfirmedError):
    """The board confirmed resistance off (or its latch read off), but the motor firmware on this
    link could not be verified (see MotorBridge._verify_link_firmware()): the board was already
    running, so it sent no usable version announcement, and no matching record from an earlier
    cold start was found. The message says why and to power-cycle the Tonal.

    Handled like DisengageNotConfirmedError (its base): the bridge is left in FAULT, enables are
    refused, and weight_enabled is set True (counted as possibly on; a WEIGHT OFF sent during the
    bring-up that completes as it ends turns it off again). The link is kept (telemetry, the
    watchdog, the uncommanded-engage guard and WEIGHT OFF keep working), also after a reconnect:
    only a power cycle changes the answer. A later initialize() checks again.
    """


class _CommandLock:
    """The command lock (MotorBridge._cmd_lock): an asyncio.Lock with strict FIFO hand-off, plus
    a place in the queue that can be taken without awaiting (reserve()) and given up again
    (withdraw()).

    A WEIGHT OFF waiting for the lock must also be able to go past it when the WEIGHT OFF bypass
    opens (MotorBridge._cmd_lock_or_weight_off_bypass()), so it can't simply await acquire(). It
    reserves its place before its first await, so a command that asks for the lock after it
    still queues behind it, as with ``async with``.

    release() hands the lock straight to the oldest live waiter (it stays locked meanwhile),
    otherwise frees it. Not thread-safe: used from the event loop only, like asyncio.Lock."""

    def __init__(self) -> None:
        self._locked = False
        self._waiters: collections.deque = collections.deque()

    def locked(self) -> bool:
        return self._locked

    def reserve(self) -> asyncio.Future:
        """Take a place in the queue now. The future's result is set once the lock is handed to
        it; if the lock is free and nobody waits, it is taken at once (the future is done)."""
        fut = asyncio.get_event_loop().create_future()
        if not self._locked and all(w.done() for w in self._waiters):
            self._locked = True
            fut.set_result(True)
        else:
            self._waiters.append(fut)
        return fut

    def withdraw(self, fut: asyncio.Future) -> None:
        """Give up a place from reserve(): released (to the next waiter) if the lock was already
        handed to it, otherwise taken out of the queue. Once per reservation."""
        if fut.done() and not fut.cancelled():
            self.release()
            return
        fut.cancel()
        try:
            self._waiters.remove(fut)
        except ValueError:
            pass

    async def acquire(self) -> bool:
        fut = self.reserve()
        if not fut.done():
            try:
                await fut
            except BaseException:
                # Cancelled while waiting: if the lock was handed over meanwhile, pass it on.
                self.withdraw(fut)
                raise
        return True

    def release(self) -> None:
        if not self._locked:
            raise RuntimeError("Lock is not acquired.")
        while self._waiters:
            fut = self._waiters.popleft()
            if not fut.done():
                fut.set_result(True)  # handed over: stays locked
                return
        self._locked = False

    async def __aenter__(self) -> None:
        await self.acquire()

    async def __aexit__(self, exc_type, exc, tb) -> None:
        self.release()


# The largest swolectl frame: its header plus the largest payload (frame.HEADER, MAX_PAYLOAD).
# swolectl's FrameStream carries at most one byte less than this over from one read to the next.
RX_MAX_FRAME_BYTES = 16 + 0x1F0
# A read issued with more than this already waiting means the reader is behind (see _RxOrder).
RX_QUIET_PENDING_BYTES = 512


class _RxMark:
    """A point in a controller's receive stream: a disengage write returned here. See _RxOrder."""

    __slots__ = ("rx", "issued", "threshold", "__weakref__")

    def __init__(self, rx: Optional["_RxOrder"], issued: int):
        self.rx = rx  # None: the controller has no receive-order record, so nothing is after it
        self.issued = issued  # reads issued before the mark
        self.threshold: Optional[int] = None  # stream offset from which bytes arrived after it


class _RxOrder:
    """Proves that a telemetry frame reached the host after a disengage write returned, from the
    order of the serial receive stream, never from timing.

    What the transport guarantees: one USB CDC ACM serial port, read by one swolectl reader
    thread, delivers the board's bytes in the order it sent them (FIFO), and swolectl decodes
    frames in stream order. Nothing bounds how long bytes wait: in the kernel's receive buffer,
    in a read() still collecting (pyserial gathers up to 512 bytes or 0.1 s), or in a chunk
    already returned but not yet decoded. So a frame decoded after the write returned may have
    been sent before it, and a receive time proves nothing.

    The proof: when a disengage write returns, mark() records how many reads were issued. A read
    is first recorded as issued, then the kernel's pending byte count (in_waiting) is read, so a
    mark taken in between waits for the next read. At the first read issued after the mark,
    every byte that had arrived by then is either already returned by an earlier read (the
    stream offset `consumed`) or pending, so bytes from offset consumed + pending onward arrived
    after that read was issued, which is after the write returned: the mark's threshold. A frame
    is after the mark only if its chunk (the read it was decoded from) was issued after the mark
    and starts at least a maximal frame past the threshold: swolectl's FrameStream carries up to
    RX_MAX_FRAME_BYTES - 1 undecoded bytes over from earlier reads (a partial frame, or frames
    queued behind a header it can't decode yet), so any frame of the chunk may have begun there.

    in_waiting counts only the tty's read queue (about 4 KB on Linux). When that fills, because
    the reader fell behind, the tty throttles the driver and further bytes wait upstream (the
    driver's buffers, the board), where in_waiting doesn't see them, and the tty only lets them
    in again once its queue has drained almost empty. So a threshold is set only at an issue that
    finds at most RX_QUIET_PENDING_BYTES waiting and follows an issue that did too; while the
    reader is visibly behind, the mark waits for a later read. That narrows the backlog case but
    can't close it: what the driver still holds once the queue drains is invisible to any
    host-side count (see DECISIONS.md section 9).

    Fail closed: a mark whose threshold isn't set (no such read issued yet, or in_waiting
    failed) has nothing after it, and neither does a sample this record didn't see decoded. What
    it can't see: bytes the board had sent that are still on their way when the read is issued
    (in the board, on the USB bus, or in the driver before they reach the tty's read queue), and
    how soon the board applies the write. Without a backlog those last milliseconds; no
    host-side check can close them, and they are the same for every disengage, and the confirmation
    reads only the board's own latch.

    swolectl calls on_frame from its reader thread for every frame, right after _handle() stored
    it; reads go through _RxCountingTransport. A test controller may drive the same methods.
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.controller: Any = None
        self._issued = 0  # reads issued
        self._consumed = 0  # bytes returned by reads
        # Marks still waiting for a read issued after them, held weakly: one that no caller or
        # write record holds any more can't confirm anything, so it is dropped (they all get
        # their threshold at the same read, so dropping one changes no other).
        self._open_marks: list = []
        self._reading: tuple = (0, 0)  # (issue number, start offset) of the read in progress
        self._chunk: tuple = (0, 0)  # (issue number, start offset) of the chunk being decoded
        self._last_issue_quiet = True  # nothing read yet: the tty was just opened
        self._latest: tuple = (None, None)  # (newest motor sample, its position)
        self._positions: Dict[int, tuple] = {}  # id(sample) -> (sample, position), recent ones

    def mark(self) -> _RxMark:
        with self._lock:
            mark = _RxMark(self, self._issued)
            self._open_marks.append(weakref.ref(mark))
            return mark

    def on_read_issue(self) -> tuple:
        """A read is being issued: recorded before in_waiting is read. Returns the marks waiting
        for it and its start offset, for on_read_pending()."""
        with self._lock:
            self._issued += 1
            self._reading = (self._issued, self._consumed)
            refs, self._open_marks = self._open_marks, []
            marks = [m for m in (ref() for ref in refs) if m is not None]
            return marks, self._consumed

    def on_read_pending(self, issue: tuple, pending: Optional[int]) -> None:
        """`pending`: bytes waiting in the kernel buffer, read after on_read_issue() returned
        `issue` (None if unknown). Sets the marks' threshold, or leaves them for a later read."""
        marks, start = issue
        with self._lock:
            quiet = pending is not None and 0 <= pending <= RX_QUIET_PENDING_BYTES
            settled = quiet and self._last_issue_quiet
            self._last_issue_quiet = quiet
            if not marks:
                return
            if settled:
                for mark in marks:
                    mark.threshold = start + pending
            else:
                self._open_marks = [weakref.ref(m) for m in marks] + self._open_marks

    def on_read_return(self, size: int) -> None:
        with self._lock:
            self._chunk = self._reading
            self._consumed += max(0, size)

    def on_frame(self, frame: Any) -> None:
        with self._lock:
            position = self._chunk
            if getattr(frame, "message_type", None) != MSG_MOTOR_TELEMETRY:
                return
            sample = getattr(self.controller, "telemetry", None)
            if sample is None:
                return
            self._latest = (sample, position)
            self._positions[id(sample)] = (sample, position)
            if len(self._positions) > 256:
                # Keep the newest: dicts keep insertion order.
                for key in list(self._positions)[:128]:
                    del self._positions[key]

    def position_of(self, sample: Any) -> Optional[tuple]:
        """Where `sample` was decoded in the stream, if this record saw it decoded, or, for the
        controller's current sample not placed yet (swolectl stores it before it calls on_frame),
        the chunk being decoded: on_frame takes this lock, so the reader is still decoding the
        latest chunk, the one that frame came from."""
        if sample is None:
            return None
        with self._lock:
            latest, position = self._latest
            if latest is sample:
                return position
            entry = self._positions.get(id(sample))
            if entry is not None and entry[0] is sample:
                return entry[1]
            if sample is getattr(self.controller, "telemetry", None):
                return self._chunk
            return None

    def after(self, sample: Any, mark: Optional[_RxMark]) -> bool:
        """True only if `sample` was provably sent after `mark`'s write returned (see above)."""
        if mark is None or mark.rx is not self:
            return False
        position = self.position_of(sample)
        threshold = mark.threshold
        if position is None or threshold is None:
            return False
        seq, start = position
        return seq > mark.issued and start - RX_MAX_FRAME_BYTES >= threshold


def _rx_order_of(ctrl: Any) -> Optional[_RxOrder]:
    rx = getattr(ctrl, "swonal_rx_order", None)
    return rx if isinstance(rx, _RxOrder) else None


def _rx_mark(ctrl: Any) -> _RxMark:
    """A mark in `ctrl`'s receive stream, now. Without a receive-order record nothing is ever
    after it (fail closed)."""
    rx = _rx_order_of(ctrl)
    return rx.mark() if rx is not None else _RxMark(None, 0)


class _RxCountingTransport:
    """swolectl transport wrapper that feeds _RxOrder: the kernel's pending byte count when each
    read is issued, and the size of what it returned. Writes and close pass through."""

    def __init__(self, transport: Any, rx: _RxOrder):
        self._transport = transport
        self._rx = rx

    def _pending(self) -> Optional[int]:
        serial_port = getattr(self._transport, "serial", None)
        try:
            pending = getattr(serial_port, "in_waiting")
        except Exception:
            return None
        return pending if isinstance(pending, int) else None

    def read(self, size: int = 512) -> bytes:
        issue = self._rx.on_read_issue()
        self._rx.on_read_pending(issue, self._pending())
        data = self._transport.read(size)
        self._rx.on_read_return(len(data) if data else 0)
        return data

    def write(self, data: bytes) -> int:
        return self._transport.write(data)

    def close(self) -> None:
        self._transport.close()


def _lock_motor_port(port: str) -> None:
    """Make the motor board's serial device root-only (0:0, 0600), as the boot script does.

    The boot script and a Switch to Custom lock the device node once. When the board drops off USB
    and comes back (a cable glitch, a board reset, a real screen-off that cuts the hub's power)
    Android creates a new node with its own default owner and mode (radio:system 0660 on a Tonal
    V1), so the Stock motor service could open it again. Called right before every open (see
    _build_controller()), in the worker thread that opens the port. That also covers a node that
    comes back under another name (/dev/ttyACM1).

    Best effort, and never raises: the open that follows is what a reconnect needs to send its
    disengage, so a lock that fails is logged and the port is opened anyway. Nothing is touched
    when the node is already locked, isn't a character device, or this process isn't root (a
    development machine).
    """
    try:
        if os.geteuid() != 0:
            return
        st = os.stat(port)
        if not stat.S_ISCHR(st.st_mode):
            return
        mode = stat.S_IMODE(st.st_mode)
        if (st.st_uid, st.st_gid, mode) == (0, 0, 0o600):
            return
        os.chown(port, 0, 0)
        os.chmod(port, 0o600)
        logger.warning(
            "Motor port %s was not root-only (owner %d:%d, mode %04o; USB re-enumeration?): "
            "locked to 0:0 0600 before opening it",
            port,
            st.st_uid,
            st.st_gid,
            mode,
        )
    except FileNotFoundError:
        pass  # the open reports it
    except Exception as exc:
        logger.error("Could not make motor port %s root-only (opening it anyway): %s", port, exc)


def _rx_transport_factory(rx: _RxOrder, base: Callable[[str], Any]) -> Callable[[str], Any]:
    def factory(port: str) -> Any:
        return _RxCountingTransport(base(port), rx)

    return factory


def _profile_fields(payload: Optional[bytes]) -> Optional[dict]:
    """Base and peak (lb) of a 24-byte resistance profile, as swolectl encodes it (twelve
    little-endian uint16, in 0.1 lb: base, then modifier_02 (Eccentric) and modifier_04 (Chains,
    Smart Flex, ROM curves); the peak as swolectl's peak_tenths_lb), or None."""
    if payload is None or len(payload) != PROFILE_ECHO_LEN:
        return None
    base, eccentric, rom = struct.unpack_from("<3H", payload)
    return {"base_lb": base / 10.0, "peak_lb": (base + eccentric + rom) / 10.0}


def _comparable_profile(payload: bytes) -> bytes:
    """A 24-byte profile without the byte the board fills in itself (PROFILE_ECHO_BOARD_BYTE), to
    compare an echo with a write. Anything else as it is."""
    if len(payload) != PROFILE_ECHO_LEN:
        return payload
    return payload[:PROFILE_ECHO_BOARD_BYTE] + b"\x00" + payload[PROFILE_ECHO_BOARD_BYTE + 1 :]


class _ProfileEchoTracker:
    """Compares the board's profile echo (0x1023) with the profile the daemon sent last.

    The profile write (0x0013) has no acknowledgement: swolectl's configure_resistance records
    the profile as configured once its bytes are written. Upstream swolectl's protocol notes say
    the board answers each write with an echo of the 24-byte profile; this compares that echo,
    byte for byte except the one the board fills in itself (PROFILE_ECHO_BOARD_BYTE), with the
    latest write on the link, recorded as that write starts (so a write that then fails stays the
    latest write attempted). "Equal" below leaves that byte out; what is reported and logged has it:

    - ``confirmed``: the newest echo since the latest write equals it.
    - ``mismatch``: the newest echo since the latest write decodes (24 bytes) but doesn't equal
      it. Logged as a warning once per write; a later echo that equals the write confirms it.
    - ``unknown``: no echo since the latest write, no write on this link yet, a write whose
      bytes aren't known (note_unknown_write()), or an echo that doesn't decode (not 24 bytes).

    An echo equal to one of the PROFILE_ECHO_HISTORY earlier different profiles written on the
    link, within PROFILE_ECHO_LATE_SEC of the latest write starting, is taken for a late echo of
    that earlier write: it is ignored (not the "newest echo" above). After that it is a mismatch:
    the board still holds the earlier profile. So a board that kept an earlier profile and
    echoed it at once, as its answer to the latest write, leaves the state ``unknown`` (not
    ``mismatch``) until another echo comes.

    Report only for lifting: no load or engage is refused for any state, because the echo has only
    been checked on a Tonal in two weight modes so far (DECISIONS.md section 13). Deep sleep alone
    asks for ``confirmed``, for the plain minimum weight (_check_sleep_profile()). What it can't tell: a write the
    board dropped without echoing stays ``unknown``, not ``mismatch``; and with no proof of order
    for the echo (see _RxOrder), a late echo of an earlier write with the same bytes as the
    latest one confirms the latest. A write whose bytes aren't known isn't kept as an earlier
    write, so a late echo of it after the next write would be a mismatch (such writes only come
    from a controller other than swolectl's, or carry a profile swolectl's write refuses too).

    note_sent(), note_unknown_write() and reset() run on the event loop, note_echo() on
    swolectl's reader thread: all under one lock. Reset for each new controller (a new link),
    which becomes its ``owner``: an echo from any other controller (a retired one's reader) is
    dropped, checked under the same lock as the reset. A re-init on the same live link keeps
    its earlier writes.
    """

    def __init__(self, clock: Callable[[], float] = time.monotonic, owner: Any = None) -> None:
        self._lock = threading.Lock()
        self._clock = clock
        self._owner = owner
        self._sent: Optional[bytes] = None
        self._sent_ts: Optional[float] = None
        self._earlier: collections.deque = collections.deque(maxlen=PROFILE_ECHO_HISTORY)
        self._state = PROFILE_ECHO_UNKNOWN
        self._echo: Optional[bytes] = None
        self._echo_ts: Optional[float] = None
        self._mismatch_warned = False  # a mismatch was reported for the latest write
        # An earlier write's echo came after the one that confirmed the latest: see held_confirmed.
        self._other_since_confirmed = False

    def reset(self, owner: Any = None) -> None:
        with self._lock:
            self._owner = owner
            self._sent = None
            self._sent_ts = None
            self._earlier.clear()
            self._state = PROFILE_ECHO_UNKNOWN
            self._echo = None
            self._echo_ts = None
            self._mismatch_warned = False

    def _new_write_locked(self, payload: Optional[bytes]) -> None:
        # Each profile is kept once, most recent last: the latest write is never in the history.
        # The new write leaves the history before the previous one goes in, so going back to an
        # earlier profile with a full history doesn't push out the oldest one too.
        if payload is not None and payload in self._earlier:
            self._earlier.remove(payload)
        if self._sent is not None and self._sent != payload:
            self._earlier.append(self._sent)
        self._sent = payload
        self._sent_ts = self._clock()
        self._state = PROFILE_ECHO_UNKNOWN
        self._other_since_confirmed = False
        self._echo = None  # the echo shown is always one since the latest write
        self._echo_ts = None
        self._mismatch_warned = False

    def note_sent(self, payload: bytes) -> None:
        """A profile write is about to go out: until its echo comes, the state is unknown (an
        earlier write's confirmation or mismatch never carries over to it). Called before the
        write, so an echo decoded before the write call returns still counts."""
        with self._lock:
            self._new_write_locked(bytes(payload))

    def note_unknown_write(self) -> None:
        """A write whose profile bytes aren't known (a weight-only or mode-name controller call,
        or a profile that can't be encoded) is about to go out: nothing can be compared until the
        next known write."""
        with self._lock:
            self._new_write_locked(None)

    def note_echo(self, payload: bytes, owner: Any = None) -> Tuple[bool, Optional[bytes]]:
        """Record an echo from controller ``owner``. Returns whether it is the first mismatch
        for the latest write and the write it was compared with (None when it wasn't compared),
        so the caller logs outside the lock."""
        echo = bytes(payload)
        compared = _comparable_profile(echo)
        with self._lock:
            if owner is not self._owner:
                return False, None  # a retired controller's: says nothing of this link
            sent = self._sent
            if sent is None:
                return False, None  # nothing written on this link to compare it with
            now = self._clock()
            if (
                any(compared == _comparable_profile(earlier) for earlier in self._earlier)
                and self._sent_ts is not None
                and now - self._sent_ts < PROFILE_ECHO_LATE_SEC
            ):
                self._other_since_confirmed = True
                return False, None  # a late echo of an earlier write: says nothing of the latest
            self._other_since_confirmed = False
            self._echo = echo
            self._echo_ts = now
            if len(echo) != PROFILE_ECHO_LEN:
                self._state = PROFILE_ECHO_UNKNOWN
            elif compared == _comparable_profile(sent):
                self._state = PROFILE_ECHO_CONFIRMED
            else:
                self._state = PROFILE_ECHO_MISMATCH
            new_mismatch = self._state == PROFILE_ECHO_MISMATCH and not self._mismatch_warned
            if new_mismatch:
                self._mismatch_warned = True
            return new_mismatch, sent

    @property
    def state(self) -> str:
        with self._lock:
            return self._state

    @property
    def held_confirmed(self) -> bool:
        """``confirmed``, and no other profile's echo has come since the one that said so. Echoes
        come in the order of the writes, so another one after it means that it answered an earlier
        write of the same bytes, and the latest may be lost. For Deep sleep, which relies on it."""
        with self._lock:
            return self._state == PROFILE_ECHO_CONFIRMED and not self._other_since_confirmed

    @property
    def since_write(self) -> float:
        """Seconds since the latest profile write on this link started; infinite before any."""
        with self._lock:
            return float("inf") if self._sent_ts is None else self._clock() - self._sent_ts

    def snapshot(self) -> dict:
        """The /health ``profile_echo`` object."""
        with self._lock:
            sent, echo, echo_ts, state = self._sent, self._echo, self._echo_ts, self._state
            now = self._clock()
        return _profile_echo_report(state, sent, echo, echo_ts, now)


def _profile_echo_report(
    state: str,
    sent: Optional[bytes] = None,
    echo: Optional[bytes] = None,
    echo_ts: Optional[float] = None,
    now: float = 0.0,
) -> dict:
    """The /health ``profile_echo`` object (with only a state: no write and no echo)."""
    return {
        "state": state,
        # Report only: no state refuses an engage (see _ProfileEchoTracker).
        "enforced": False,
        "sent_hex": sent.hex() if sent is not None else None,
        "sent": _profile_fields(sent),
        "echo_hex": echo.hex() if echo is not None else None,
        "echo": _profile_fields(echo),
        "echo_age_s": round(max(0.0, now - echo_ts), 1) if echo_ts is not None else None,
    }


class _LatchSampleTap:
    """Collects the board's enable latch from every motor telemetry frame while capturing.

    `Controller.telemetry` only holds the newest sample, so when one 512-byte read decodes several
    frames, polling it misses the ones in between. swolectl calls frame callbacks from its reader
    thread for every frame, right after `_handle()` stored that frame's MotorTelemetry in
    `Controller.telemetry`, so the callback reads the latch of exactly that frame. Each latch is
    kept with the monotonic time the frame was received, so the settle window measures the
    frames themselves, not when the event loop got round to draining them.

    swolectl has no way to remove a callback, so one tap is registered per controller and stays
    idle (one flag check per frame) outside a capture.

    Besides the capture (start/drain/stop, used by a disengage confirmation), a watch
    (watch_start/watch_finish) records every frame into a buffer of its own, untouched by the
    capture's start and stop, so a refused button press can watch the latch continuously across
    its confirmations. Every recorded frame gets a sequence number; drained_seq() is the number
    of the newest frame recorded when the capture was last drained, which tells the watch which
    of its frames came after the confirmation's last look.
    """

    def __init__(self, controller: Any):
        self._controller = controller
        self._lock = threading.Lock()
        self._capturing = False
        self._samples: list = []
        self._watching = False
        self._watch_samples: list = []
        self._seq = 0
        self._drained_seq = 0

    def on_frame(self, frame: Any) -> None:
        if getattr(frame, "message_type", None) != MSG_MOTOR_TELEMETRY:
            return
        with self._lock:
            if not self._capturing and not self._watching:
                return
            sample = getattr(self._controller, "telemetry", None)
            latch = getattr(sample, "device_enabled", None)
            self._seq += 1
            if self._capturing:
                self._samples.append((time.monotonic(), latch, sample))
            if self._watching:
                self._watch_samples.append((self._seq, latch, sample))

    def start(self) -> None:
        """Capture from now on, dropping anything seen before."""
        with self._lock:
            self._samples = []
            self._capturing = True

    def stop(self) -> None:
        with self._lock:
            self._capturing = False
            self._samples = []

    def drain(self) -> list:
        """(received_at, latch, sample) of the frames received since the last drain, oldest
        first. `sample` is the MotorTelemetry object the callback read."""
        with self._lock:
            samples, self._samples = self._samples, []
            self._drained_seq = self._seq
        return samples

    def drained_seq(self) -> int:
        """Sequence number of the newest frame recorded when the capture was last drained."""
        with self._lock:
            return self._drained_seq

    def watch_start(self) -> None:
        """Record every frame into the watch buffer from now on (see the class docstring)."""
        with self._lock:
            self._watch_samples = []
            self._watching = True

    def watch_finish(self) -> tuple:
        """Stop the watch, in one step with reading its frames and the newest sample, so no frame
        it records is dropped. Returns ((seq, latch, sample) of every watched frame, oldest
        first, the newest sample)."""
        with self._lock:
            samples, self._watch_samples = self._watch_samples, []
            self._watching = False
            return samples, getattr(self._controller, "telemetry", None)


def _same_observation(a: Optional[Dict[str, Any]], b: Dict[str, Any]) -> bool:
    """Whether two firmware records keep the same announcement (verified_at aside)."""
    if a is None:
        return False
    return {k: v for k, v in a.items() if k != "verified_at"} == {
        k: v for k, v in b.items() if k != "verified_at"
    }


class _RecordStorageError(ValueError):
    """The firmware record couldn't be read because storage failed (permissions, I/O): no
    answer about the record itself, so the next bring-up reads it again."""


def _log_record_write_failure(future: "asyncio.Future") -> None:
    """Done callback of a queued firmware-record write: each write logs its own outcome, so
    this only reports what escaped it (e.g. the event loop ended before the write did)."""
    if future.cancelled():
        logger.critical(
            "A motor firmware record write did not finish before the daemon stopped (dropped, "
            "or cut short in its thread): the record may not reflect the last cold start"
        )
        return
    exc = future.exception()
    if exc is not None:
        logger.critical("A motor firmware record write failed: %s", exc)


# Set once the loop-stall watchdog has committed to exit (LoopStallWatchdog.check()). From then on
# the motor controller writes WEIGHT OFF frames only (see _stall_gated()). Never cleared: the
# process is about to end.
_STALL_EXIT_COMMITTED = threading.Event()


@functools.lru_cache(maxsize=None)
def _stall_gated(controller_cls: type) -> type:
    """swolectl's Controller, dropping every frame but a WEIGHT OFF once _STALL_EXIT_COMMITTED is
    set: an enable or a new target already handed to a worker thread must not reach the board
    after the watchdog's last-resort WEIGHT OFF. The check runs under the write lock the write
    itself takes (made re-entrant, so swolectl's _send() can take it again), so a write already
    in progress when the exit is committed finishes before the WEIGHT OFF, and none starts after
    the commit."""
    from swolectl.controller import ControllerError
    from swolectl.messages import MessageType, ResistanceState

    class StallGatedController(controller_cls):
        def __init__(self, *args: Any, **kwargs: Any) -> None:
            super().__init__(*args, **kwargs)
            self._write_lock = threading.RLock()

        def _send(self, message_type: int, payload: bytes = b"", *, destination: int = 1) -> Any:
            with self._write_lock:
                if _STALL_EXIT_COMMITTED.is_set() and not (
                    message_type == MessageType.RESISTANCE_TOGGLE
                    and int.from_bytes(bytes(payload[:2]), "little") == ResistanceState.DISABLED
                ):
                    raise ControllerError(
                        "the daemon is exiting after a telemetry-loop stall: only WEIGHT OFF is "
                        "sent to the motor board"
                    )
                return super()._send(message_type, payload, destination=destination)

    return StallGatedController


class LoopStallWatchdog:
    """Ends the process when the hardware telemetry loop stops ticking, so the supervisor can
    restart the daemon (see LOOP_STALL_TIMEOUT_SEC); with no supervisor to restart it, only logs
    CRITICAL.

    A daemon thread, not an asyncio task: it has to run while the event loop doesn't. The loop
    calls tick() at the top of every iteration (good, failed and link-lost ones alike). The first
    tick of a loop task arms the watchdog and starts the thread. release_port() (Stock mode or
    shutdown) keeps it armed while it cancels the loop and closes the port (begin_release()), and
    disarms it once the port is closed, so the next loop task's first tick arms it again from a
    fresh timestamp. A loop task that ends any other way stays armed: its cutoffs no longer run,
    so that ends in a restart too. Never armed in mock mode.

    pause() covers work during which the loop legitimately doesn't tick: a motor link reconnect,
    and release_port()'s loop stop and port close. The loop's own reconnect runs on the loop's
    task, waits for _cmd_lock (behind a bring-up, say) and holds it through swolectl's handshake
    for seconds; initialize()'s during an outage holds the lock while the loop's waits behind it.
    Nothing else legitimately stops the ticks: the loop's cutoffs
    run their WEIGHT OFF beside it (see MotorBridge._dispatch_loop_stop()), so a bring-up it
    doesn't run itself (a re-init) doesn't pause it, as a pause would only delay catching a loop
    that stalls meanwhile. While a pause is in progress the loop not ticking is no stall, until
    the oldest pause in progress has lasted LOOP_STALL_PAUSE_MAX_SEC. A tick or the end of a pause
    restarts the timeout (the loop needs a moment to get the lock and tick again). Overlapping or
    repeated pauses can't put it off for
    ever: no tick at all for LOOP_STALL_PAUSE_MAX_SEC + LOOP_STALL_TIMEOUT_SEC (70 s) is a stall
    whatever pauses there are. A loop that keeps ticking never fires, however long a pause lasts.

    It exits only if a supervisor is there to restart it (restart_blocker(), checked at each
    stall). Otherwise it never touches the motor: no WEIGHT OFF, no commit (below), no exit. The
    daemon runs on as it would without the watchdog, which keeps watching and logs CRITICAL (see
    _alarm()) about every LOOP_STALL_TIMEOUT_SEC while the loop stays stalled.

    Committing to an exit and starting or ending a release are exclusive (all under _lock): once
    check() has committed, begin_release() and disarm() refuse, so release_port() keeps the port
    (or, if the commit came while it was closing, still fails) and a Stock handoff stops there,
    before the Stock app is enabled. From the commit on, the controller writes WEIGHT OFF
    frames only (see _stall_gated()).

    On a supervised stall it sends a last-resort WEIGHT OFF (if an open controller with a
    synchronous disengage is there and motor commands are allowed, see _weight_off_call()) and
    logs CRITICAL, each from a thread of its own that it waits for at most
    LOOP_STALL_EXIT_GRACE_SEC (the stalled loop may hold a lock either one needs), then calls
    os._exit(LOOP_STALL_EXIT_CODE). Whether the daemon is restarted is the supervisor's call. A
    restarted daemon's first motor command is a disengage, sent once its handshake has returned,
    and it waits for the board to report resistance off (see _bring_up_link_unlocked(): the state
    starts as DISCONNECTED, so the weight counts as possibly on). A read-only daemon can send
    neither.

    Limit: the thread needs the GIL, so a hang inside a C call that holds it is not caught.
    """

    def __init__(self, bridge: "MotorBridge", clock: Callable[[], float] = time.monotonic):
        self._bridge = bridge
        self._clock = clock
        self._lock = threading.Lock()
        self._last_tick: Optional[float] = None  # None: disarmed. The end of a pause sets it too.
        self._last_real_tick: Optional[float] = None  # the loop's own last tick
        self._thread_retry_at = float("-inf")  # after a failed thread start, retry from then
        self._task: Optional[asyncio.Task] = None  # the loop task that armed it
        self._event_loop: Optional[asyncio.AbstractEventLoop] = None
        self._pauses: list[float] = []  # start times of the pauses in progress
        self._thread: Optional[threading.Thread] = None
        self._fired = False
        self._alarmed_at: Optional[float] = None  # unsupervised: the last stall alarm
        # The last CRITICAL line's thread: one at a time, so a blocked log sink can't pile them up.
        self._log_worker: Optional[threading.Thread] = None

    @staticmethod
    def restart_blocker() -> Optional[str]:
        """None if a supervisor is there to restart this daemon when it exits, else why not: it was
        not started by supervise-daemon.sh, or that supervisor is gone (this process's parent is
        someone else, e.g. init once the supervisor was killed). Read at each stall, not once: the
        parent can change. No disk I/O: a stall can be a blocked filesystem. The supervisor's own
        no-restart cases (its stop file, Stock Tonal owning the motor) are not checked here."""
        env = os.environ
        if env.get(LOOP_STALL_SUPERVISED_ENV) != "1":
            return "%s=1 is not set (not started by supervise-daemon.sh)" % (
                LOOP_STALL_SUPERVISED_ENV
            )
        supervisor = env.get(LOOP_STALL_SUPERVISOR_PID_ENV, "")
        if not supervisor.isdecimal() or int(supervisor) != os.getppid():
            return "its supervisor (pid %s) is no longer its parent" % (supervisor or "unknown")
        return None

    @property
    def armed(self) -> bool:
        return self._last_tick is not None

    def tick(self) -> None:
        """Called by the hardware telemetry loop at the top of each iteration. Never raises."""
        if self._bridge.mock_mode:
            return
        now = self._clock()
        task = asyncio.current_task()
        with self._lock:
            arming = self._task is not task or self._last_tick is None
            if arming:
                self._task = task
                self._event_loop = asyncio.get_running_loop()
            self._last_tick = now
            self._last_real_tick = now
            thread = None
            start_error: Optional[Exception] = None
            if self._thread is None and now >= self._thread_retry_at:
                try:
                    thread = self._thread = threading.Thread(
                        target=self._run, name="swonal-loop-stall-watchdog", daemon=True
                    )
                except Exception as exc:  # e.g. MemoryError: never end the telemetry loop
                    self._thread_retry_at = now + LOOP_STALL_TIMEOUT_SEC
                    start_error = exc
        if arming and task is not None:
            task.add_done_callback(self._on_task_done)
        if thread is not None:
            try:
                thread.start()
            except Exception as exc:  # never end the telemetry loop: retry later
                with self._lock:
                    if self._thread is thread:
                        self._thread = None
                    self._thread_retry_at = now + LOOP_STALL_TIMEOUT_SEC
                start_error = exc
        if start_error is not None:
            logger.error(
                "Loop-stall watchdog thread could not start (retrying in %.0f s): %s",
                LOOP_STALL_TIMEOUT_SEC,
                start_error,
            )

    def begin_release(self) -> bool:
        """release_port() is about to stop the telemetry loop on purpose and close the port. False,
        and nothing changed, once check() has committed to the exit: the caller must not release
        the port. Otherwise the watchdog stays armed, but stopping the loop task is no longer
        reported as unexpected: the release runs its loop stop and port close in a pause(), so a
        close stuck behind a hung write (swolectl's close sends its own disable under its write
        lock) still ends in the stall exit once that pause has run out. disarm() once the port is
        closed. A release that raises or is cancelled before that leaves the watchdog armed with no
        loop task: with no cutoffs running, a supervised daemon then exits once the timeout passes
        (intended, as for a loop task that ends without release_port())."""
        with self._lock:
            if self._fired:
                return False
            self._task = None
            return True

    def disarm(self) -> bool:
        """The telemetry loop has stopped on purpose and the port is closed (release_port()).
        False, and nothing changed, once check() has committed to the exit: the caller must not
        report the port released."""
        with self._lock:
            if self._fired:
                return False
            self._task = None
            self._last_tick = None
            return True

    def _on_task_done(self, task: "asyncio.Task") -> None:
        with self._lock:
            unexpected = self._task is task and self._last_tick is not None
        if unexpected:
            exc = None if task.cancelled() else task.exception()
            logger.critical(
                "Hardware telemetry loop ended without release_port() (%s): its cutoffs are not "
                "running. If the daemon keeps running, the loop-stall watchdog %s once it has "
                "seen no tick for %.0f s (longer during a reconnect).",
                "cancelled" if task.cancelled() else "returned" if exc is None else repr(exc),
                "exits, after a best-effort WEIGHT OFF if the link allows motor commands (the "
                "supervisor decides on a restart),"
                if self.restart_blocker() is None
                else "logs CRITICAL (nothing would restart this daemon)",
                LOOP_STALL_TIMEOUT_SEC,
                exc_info=exc,
            )

    @contextlib.contextmanager
    def pause(self):
        """See the class docstring. Leaving restarts the timeout if armed: the loop may have been
        waiting behind this pause, and needs a moment to get the lock and tick again."""
        with self._lock:
            started = self._clock()
            self._pauses.append(started)
        try:
            yield
        finally:
            with self._lock:
                self._pauses.remove(started)
                if self._last_tick is not None:
                    self._last_tick = self._clock()

    def _run(self) -> None:
        while True:
            try:
                time.sleep(LOOP_STALL_CHECK_INTERVAL_SEC)
                with self._lock:
                    loop = self._event_loop
                    if loop is not None and loop.is_closed():
                        # The daemon is shutting down (or a test's event loop ended). A tick on
                        # a new event loop starts a new thread.
                        self._thread = None
                        return
                if self.check() and self._fired:
                    return  # exiting; an alarm without an exit keeps watching
            except Exception as exc:  # keep watching: this thread is the only one that would
                logger.error("Loop-stall watchdog check failed: %s", exc)

    def check(self) -> bool:
        """One watchdog pass. Fires (and returns True) on a stall: no tick for longer than
        LOOP_STALL_TIMEOUT_SEC, unless a pause is in progress and the oldest one has lasted no
        longer than LOOP_STALL_PAUSE_MAX_SEC; or no tick of the loop's own for longer than
        LOOP_STALL_PAUSE_MAX_SEC + LOOP_STALL_TIMEOUT_SEC, whatever pauses there are."""
        now = self._clock()
        with self._lock:
            loop = self._event_loop
            if (
                self._fired
                or self._last_tick is None
                or self._bridge.mock_mode
                or loop is None
                or loop.is_closed()
                or not loop.is_running()
            ):
                return False
            stalled_for = now - self._last_tick
            # The end of a pause sets _last_tick, not _last_real_tick (both are set when armed).
            real_tick = self._last_real_tick if self._last_real_tick is not None else now
            silent_for = now - real_tick
            if silent_for > LOOP_STALL_PAUSE_MAX_SEC + LOOP_STALL_TIMEOUT_SEC:
                reason = "no tick for %.1f s" % silent_for
            elif stalled_for <= LOOP_STALL_TIMEOUT_SEC:
                return False
            elif self._pauses:
                paused_for = now - min(self._pauses)
                if paused_for <= LOOP_STALL_PAUSE_MAX_SEC:
                    return False  # the loop may be in its reconnect, or released
                reason = "no tick for %.1f s, during a reconnect or port release" % stalled_for
                reason += " running for %.1f s" % paused_for
            else:
                reason = "no tick for %.1f s" % stalled_for
            blocker = self.restart_blocker()
            if blocker is None:
                self._fired = True
                _STALL_EXIT_COMMITTED.set()  # no frame but a WEIGHT OFF from now on
                # Read with the commit, under the lock: a test's patched os._exit must still be
                # the one used (see conftest.py).
                exit_process = os._exit
            else:
                # Nothing would restart this daemon: leave the motor alone and keep watching.
                # While the loop stays stalled, log again every timeout.
                alarmed = self._alarmed_at
                if alarmed is not None and now - alarmed <= LOOP_STALL_TIMEOUT_SEC:
                    return False
                self._alarmed_at = now
        if blocker is None:
            self._fire(reason, exit_process)
        else:
            self._alarm(reason, blocker)
        return True

    def _fire(self, reason: str, exit_process: Callable[[int], Any]) -> None:
        try:
            self._last_resort(reason)
        finally:
            # Whatever failed above: exiting is what lets the supervisor restart the daemon.
            exit_process(LOOP_STALL_EXIT_CODE)

    def _alarm(self, reason: str, blocker: str) -> None:
        """An unsupervised stall: the CRITICAL line only, not waited for. No motor command: with
        nothing to restart the daemon, it runs on as it would without the watchdog."""
        self._start_log(
            "Hardware telemetry loop STALLED (%s): the heartbeat watchdog, the bar-tilt, "
            "inactivity and uncommanded-engage checks and the link recovery are not running. "
            "Not exiting, as nothing would restart this daemon: %s. No WEIGHT OFF is sent from "
            "here; the daemon keeps running, and this repeats about every %.0f s while the loop "
            "stays stalled. Restart it with start-daemon.sh (which stops only `python3 -m "
            "src.main`: stop any other start first), or turn the Tonal off."
            % (reason, blocker, LOOP_STALL_TIMEOUT_SEC)
        )

    def _start_log(self, message: str) -> Optional[threading.Thread]:
        """Logs CRITICAL from a thread of its own (a log write to a stuck flash is one way the loop
        stalls). None, and no line, while the last such thread is still running, or if it can't
        start."""
        with self._lock:
            previous = self._log_worker
            if previous is not None and previous.is_alive():
                return None
            try:
                worker = threading.Thread(
                    target=logger.critical, args=(message,), name="swonal-stall-log", daemon=True
                )
            except Exception:  # nothing to report it with that can't block
                return None
            self._log_worker = worker
        try:  # started outside the lock, as in tick()
            worker.start()
        except Exception:
            with self._lock:
                if self._log_worker is worker:
                    self._log_worker = None
            return None
        return worker

    def _last_resort(self, reason: str) -> None:
        """The last-resort WEIGHT OFF and the CRITICAL line, each from a worker thread, waited for
        at most LOOP_STALL_EXIT_GRACE_SEC together."""
        try:
            off, no_off = self._weight_off_call()
        except Exception as exc:
            off, no_off = None, "Could not look up the motor controller's disengage (%s)" % exc
        # Real time, not self._clock: this bounds how long the exit can wait.
        deadline = time.monotonic() + LOOP_STALL_EXIT_GRACE_SEC
        # Each worker made and started on its own, the WEIGHT OFF first: one that can't start
        # (e.g. thread exhaustion) must not stop the other, and the log says what was sent.
        started = []
        if off is not None:
            try:
                worker = threading.Thread(
                    target=self._last_resort_weight_off,
                    args=(off,),
                    name="swonal-stall-weight-off",
                    daemon=True,
                )
                worker.start()
            except Exception as exc:
                no_off = "The last-resort WEIGHT OFF's thread could not start (%s)" % exc
            else:
                started.append(worker)
        restart = (
            "the supervisor decides whether to restart the daemon (its stop file or Stock Tonal "
            "owning the motor can stop it). A restarted daemon's first "
            "motor command is a disengage, which it waits for the board to confirm."
        )
        if started:
            action = (
                "Sending a last-resort WEIGHT OFF (best effort: a blocked motor link can keep it "
                "from going out before the exit), then exiting with status %d; %s"
                % (LOOP_STALL_EXIT_CODE, restart)
            )
        else:
            action = "%s: no WEIGHT OFF sent. Exiting with status %d; %s" % (
                no_off,
                LOOP_STALL_EXIT_CODE,
                restart,
            )
        log_worker = self._start_log(
            "Hardware telemetry loop STALLED (%s): the heartbeat watchdog, the bar-tilt, "
            "inactivity and uncommanded-engage checks and the link recovery are not running. "
            "No frame but a WEIGHT OFF goes to the motor board from now on. %s" % (reason, action)
        )
        if log_worker is not None:
            started.append(log_worker)
        for worker in started:
            worker.join(max(0.0, deadline - time.monotonic()))

    def _weight_off_call(self) -> tuple[Optional[Callable[[], Any]], str]:
        """The controller's synchronous disengage, or None and why there is none."""
        bridge = self._bridge
        if not bridge._motor_commands_allowed():
            return None, "Read-only link (swolectl refuses every motor command)"
        ctrl = bridge._controller
        if ctrl is None:
            return None, "No motor controller"
        if not getattr(ctrl, "is_open", True):
            # E.g. a reconnect's new controller before its bring-up opened the port.
            return None, "The motor controller is not open"
        off = getattr(ctrl, "disable_resistance", None)
        if not callable(off):
            off = getattr(ctrl, "disable_power", None)
        if not callable(off):
            return None, "The motor controller has no disengage call"
        if inspect.iscoroutinefunction(off):
            # An async (test/mock) controller would need the event loop that is stalled.
            return None, "The motor controller's disengage is async"
        return off, ""

    @staticmethod
    def _last_resort_weight_off(off: Callable[[], Any]) -> None:
        """Best effort, from a worker thread. The asyncio _cmd_lock can't be taken from another
        thread, and the stalled loop may hold it, so this goes straight to swolectl: its _send()
        takes its own threading lock, so the frame can't interleave with one the loop is writing.
        If that lock is held by a write that hangs, this thread waits, but _fire() does not."""
        try:
            # Not through _write_disengage(): its record only matters to a process that goes on,
            # and this one exits next.
            off()
        except Exception as exc:
            logger.warning("Loop-stall last-resort WEIGHT OFF failed: %s", exc)


def _pauses_loop_stall_watchdog(method: Callable[..., Any]) -> Callable[..., Any]:
    """Decorator for MotorBridge coroutines that can keep the telemetry loop from ticking for
    seconds without a stall (see LoopStallWatchdog.pause()): a motor link reconnect, the loop's own
    (it waits for _cmd_lock and runs swolectl's handshake on the loop's task) or initialize()'s
    during an outage (the loop's own waits behind it). Not a bring-up the loop doesn't
    run itself (a re-init, _bring_up_link_unlocked()): the loop keeps ticking through it, as its
    cutoffs never wait for its _cmd_lock (their WEIGHT OFF runs beside the loop, see
    _dispatch_loop_stop()) and every swolectl call in it runs in a worker thread. Pausing for one
    would only delay catching a loop that stalls meanwhile, by up to LOOP_STALL_PAUSE_MAX_SEC."""

    @functools.wraps(method)
    async def wrapper(self: "MotorBridge", *args: Any, **kwargs: Any) -> Any:
        with self._loop_stall.pause():
            return await method(self, *args, **kwargs)

    return wrapper


class MotorBridge:
    """Manages communication with Tonal V1 Luminary Micro controller or offline mock.

    The kept maintenance lock (a lock held across a daemon restart, see _load_maintenance_lock())
    is read in one of two ways. The daemon's own bridge, the one main.py's lifespan builds
    (MotorBridge(config) on the running event loop, with no controller or controller_factory
    handed in), reads it in a worker thread: it starts locked, and engages are refused until the
    read answers (see _restore_maintenance_lock()), so a stalled /data never delays the startup
    WEIGHT OFF. Every other bridge (one handed a controller or factory, as the tests' are, or one
    built with no running loop) reads it in the constructor, as before.
    read_lock_in_background=True/False overrides that choice."""

    @property
    def state(self) -> str:
        return self._state

    @state.setter
    def state(self, value: str) -> None:
        was = getattr(self, "_state", None)
        # Every entry into FAULT, from any path, is a fault event: a bring-up during which one
        # happened doesn't clear FAULT (see _bring_up_link_unlocked()).
        if value == "FAULT" and was != "FAULT":
            self._fault_events += 1
        elif was == "FAULT" and value != "FAULT":
            # This FAULT is over (a re-init or reconnect that confirmed the board off, or
            # release_port() to Stock mode, ends it): a later one gets its own telemetry-loop
            # alert (see _telemetry_loop_failsafe()), and the cutoffs act as usual again.
            self._fault_alerted = False
            self._stuck_stop_kinds = None
        self._state = value

    def __init__(
        self,
        config: dict,
        controller: Any = None,
        controller_factory: Optional[Callable[[str], Any]] = None,
        read_lock_in_background: Optional[bool] = None,
        serial_reader: Optional[Callable[[], Optional[str]]] = None,
    ):
        """read_lock_in_background: read the kept maintenance lock in a worker thread, starting
        locked (see _restore_maintenance_lock()), instead of here. By default only the daemon's
        own bridge does: built on its event loop (main.py's lifespan), opening its own port (no
        controller handed in). Any other caller reads it here, at once.
        serial_reader: returns the tablet serial the model is told from (see machine_model.py);
        default: Android's getprop."""
        self.config = config
        env_mock = os.getenv("MOCK_TONAL", "").strip().lower() in {"1", "true", "yes"}
        self.mock_mode = env_mock or bool(config.get("daemon", {}).get("mock_mode", False))
        self.port = config.get("serial", {}).get("port", "/dev/ttyACM0")
        self._configured_port = self.port
        self._controller_factory = controller_factory
        self._link_lost = False
        self._link_io_errors = 0
        self._last_reconnect_attempt = 0.0
        # Telemetry-loop error streak, ended by a good tick, and the error-log throttle
        # (_loop_errors_unlogged, _loop_errors_logged_at), kept across streaks. See
        # _on_telemetry_loop_error().
        self._loop_errors_since: Optional[float] = None
        self._loop_errors = 0
        self._loop_errors_unlogged = 0
        self._loop_errors_logged_at: Optional[float] = None
        # This streak reached the fail-safe's threshold. On a read-only link it scopes the alert;
        # on a writable one only the log line (see _telemetry_loop_failsafe()).
        self._loop_fault_reported = False
        # The current FAULT got its TELEMETRY_LOOP_FAULT alert (writable links). Cleared only when
        # the bridge leaves FAULT (the state setter: a confirmed re-init or reconnect, or
        # release_port()), not by a good tick.
        self._fault_alerted = False
        # Set (to the cutoff kinds whose stop has returned since) when a stuck loop stop was
        # cancelled into FAULT with the weight counted as possibly on; None otherwise, and again
        # once the bridge leaves FAULT. While set and in FAULT, a cutoff stop's write reports
        # nothing off (hold_on), and a cutoff whose stop has returned doesn't fire again: no
        # write returning clears the weight, and the kiosk gets each cutout event once.
        self._stuck_stop_kinds: Optional[set] = None
        # Loop stops cancelled at their deadline so far (see _abandon_loop_stop()).
        self._loop_stop_abandons = 0
        self._loop_fault_disengage_at: Optional[float] = None
        # The telemetry loop's cutoffs (heartbeat watchdog, uncommanded-engage guard, bar tilt,
        # inactivity, the fail-safe) never await their disengage: one task at a time runs it
        # beside the loop, which keeps polling the reader and the heartbeat meanwhile (see
        # _dispatch_loop_stop()). The loop supervises it on every tick (_supervise_loop_stop()).
        self._loop_stop_task: Optional[asyncio.Task] = None
        self._loop_stop_kind = ""
        self._loop_stop_started = 0.0  # when that task was started (monotonic)
        # How it was dispatched (report_off, on_written, escalates), to send it afresh.
        self._loop_stop_args: tuple = (True, None, False)
        # Bumped whenever the controller is retired (link loss, release_port()): a loop stop's
        # result is counted only on the link it ran on.
        self._link_gen = 0
        # Start time (monotonic) of each disengage write in flight, by its _off_write_gen.
        self._off_write_started: dict = {}
        # Worker-thread disengage writes whose caller was cancelled before they returned, by
        # _off_write_gen, with the link generation they were sent on: still supervised (see
        # _supervise_loop_stop()) until their thread returns.
        self._orphaned_off_writes: dict = {}
        # The controller each disengage write still running (in flight, or a worker thread whose
        # caller was cancelled) was sent to, by _off_write_gen.
        self._off_write_ctrl: dict = {}
        # When the latest disengage write (any writer) started (monotonic), for the fail-safe's
        # check under the lock (see disable_resistance()).
        self._off_write_last_start: Optional[float] = None
        # Failed loop stops in a row on the current link, kept apart from the frame-error streak:
        # only a disengage write that returns successfully to a caller that wasn't cancelled resets
        # it, and LINK_LOST_IO_ERRORS of them declare the link lost (see _supervise_loop_stop()).
        self._loop_stop_failures = 0
        # release_port() holds this while it runs: no new loop stop is started (see
        # _loop_stop_busy()).
        self._loop_stops_blocked = False

        safety_cfg = config.get("safety", {})
        # Per cable: the lower of safety.maximum_resistance_lb and the model's own limit (100 lb on a
        # Tonal 1, 125 on a Tonal 2), never above 125. See machine_model.py.
        self.machine_limits = resolve_machine_limits(
            safety_cfg, serial_reader if serial_reader is not None else read_android_serial
        )
        self.max_weight = self.machine_limits.max_lb
        self.min_weight = float(safety_cfg.get("minimum_resistance_lb", 5.0))
        self.bar_tilt_enabled = bool(safety_cfg.get("bar_tilt_cutoff_enabled", True))
        self.bar_tilt_threshold = float(safety_cfg.get("bar_tilt_threshold_delta", 35.0))
        self.bar_tilt_dwell_ms = float(safety_cfg.get("bar_tilt_dwell_ms", 250.0))
        self.inactivity_cutoff_sec = float(safety_cfg.get("inactivity_cutoff_sec", 45.0))
        self.experimental_modes_enabled = bool(safety_cfg.get("experimental_modes_enabled", False))
        self._pending_experimental_revert = False
        self.watchdog_timeout_sec = float(
            config.get("daemon", {}).get("watchdog_timeout_sec", 5.0)
        )
        self._bar_tilt_start_time: Optional[float] = None
        self._last_cable_activity_ts: float = time.monotonic()
        self._last_activity_cable_pos: Optional[tuple[float, float]] = None

        # Fault events so far: entries into FAULT (see the state setter) and fail-safe disengage
        # writes that started (see _disable_resistance_unlocked()). A bring-up compares it at its
        # end.
        self._fault_events = 0
        self.state = "DISCONNECTED"
        self.weight_enabled = False
        self.maintenance_locked = False
        # Reasons engages are held for (begin_engage_block): a mode switch. Disengages still run.
        self._engage_blocks: list[str] = []
        # release_port() calls in progress, counted from the call (before the release queues for
        # _cmd_lock) until it returns. A refused button press's disengage is not queued behind
        # one (see disengage_after_refused_press()).
        self._port_releases = 0
        # Deep sleep (enter_sleep()): the task that watches the released port, the wake in progress
        # (shared by everyone who asks for one), and whether that wake has begun.
        self._sleep_watch_task: Optional[asyncio.Task] = None
        self._wake_task: Optional[asyncio.Task] = None
        # Set while enter_sleep() runs, done when it ends; a wake meanwhile asks it to stop.
        self._sleep_entry: Optional[asyncio.Future] = None
        self._sleep_entry_cancelled = False
        self._sleep_node: Optional[Tuple[str, int, int, int]] = None  # the port as released
        # Timed Weight Off (see TIMED_OFF_FEATURE). Supported: the board has answered about it.
        # Pending: it is on or unknown; an engage first switches it off. Set at every bring-up,
        # as the setting outlives the daemon and Stock uses it too.
        self._timed_off_supported = False
        self._timed_off_pending = True
        self._timed_off_clear_task: Optional[asyncio.Future] = None
        self._timed_off_replies: Optional[list] = None  # answers to the request now waiting
        self._timed_off_owed_until = 0.0  # an unanswered request's answer may arrive until then
        self._timed_off_write_failed = False
        # Until when the app's screen-off may still land (SLEEP_SCREEN_OFF_GRACE_SEC), or None.
        self._sleep_screen_off_due: Optional[float] = None
        self._weight_offs_running = 0  # disable_resistance() calls not yet returned
        self._waking = False
        # Start at the configured minimum, not a fixed 45 lb: a handle/bar press right after the
        # daemon starts (or the board engaging on its own) must not apply a weight nobody chose.
        # This is only the daemon's record: the board keeps the last profile it was sent, so every
        # hardware bring-up also writes this minimum to it (see _write_bring_up_profile()).
        self.target_weight_lb = self.min_weight
        self.profile_mode = "standard"
        self.modifier_pct = 0
        self.rep_count = 0
        self.active_accessory = "HANDLES"
        # Opt-in (set_expected_accessory): the attachment of the step an app shows. While it is
        # set and differs from active_accessory, a handle / bar button press can't engage. Kept on
        # disk (see _load_expected_accessory) so a daemon restart, which resets active_accessory
        # to a HANDLES guess, still holds button engages until the app confirms the attachment.
        daemon_cfg = config.get("daemon", {})
        expected_path = daemon_cfg.get("expected_accessory_path")
        if expected_path is None and not self.mock_mode:
            expected_path = DEFAULT_EXPECTED_ACCESSORY_PATH
        self._expected_accessory_path: Optional[Path] = (
            Path(expected_path) if expected_path else None
        )
        # The owner the declaration was made under (an app's id, so only its owner clears it), or
        # None for one made with no owner (the kiosk's) or none held. Kept on disk with it.
        self._expected_owner: Optional[str] = None
        self.expected_accessory: Optional[str] = self._load_expected_accessory()
        # Whether the declaration in expected_accessory is the one kept on disk (True), isn't
        # (False: its save failed, or the kept file was unreadable), or there is no file (None).
        # Updated with every declaration, so a reply never pairs one declaration with another's
        # save result. _expected_seq counts declarations, to tell a caller it was superseded.
        if self._expected_accessory_path is None:
            self._expected_persisted: Optional[bool] = None
        else:
            self._expected_persisted = self.expected_accessory != UNKNOWN_ACCESSORY
        self._expected_seq = 0
        # The firmware record (see _verify_link_firmware()): /data/local by default on hardware.
        # --mock never reads or writes it (it has no hardware bring-up).
        firmware_path = daemon_cfg.get("firmware_record_path")
        if firmware_path is None and not self.mock_mode:
            firmware_path = DEFAULT_FIRMWARE_RECORD_PATH
        self._firmware_record_path: Optional[Path] = Path(firmware_path) if firmware_path else None
        # Set by every hardware bring-up: how the current link's firmware was verified, the
        # version, and why it couldn't be (None when verified). See firmware_status().
        self._firmware_verified_by = FIRMWARE_VERIFIED_BY_NONE
        self._firmware_version: Optional[str] = None
        self._firmware_problem: Optional[str] = None
        # Why the firmware record can't be trusted (it couldn't be deleted after the board
        # reported other firmware), until a matching cold announcement verifies the board again.
        self._firmware_record_distrusted: Optional[str] = None
        # The firmware record's writes (saves, deletions, invalidations), run one after another
        # in worker threads and never awaited under _cmd_lock: the tail of that chain (see
        # _chain_record_io()). A task nobody awaits must stay referenced.
        self._record_io: "Optional[asyncio.Future]" = None
        self._record_deletion: "Optional[asyncio.Future]" = None  # the last deletion queued
        self._record_save: "Optional[asyncio.Future]" = None  # the last save queued
        self._record_save_value: Optional[Dict[str, Any]] = None  # and what it writes
        self._record_save_started = threading.Event()  # set once that save's thread runs it
        # The daemon is the record's only writer, so it keeps a copy (see _firmware_record()):
        # loaded by the first read in this process that gets an answer (see
        # _start_loading_firmware_record()), then updated with every write it starts.
        self._record_known = False
        self._record_value: Optional[Dict[str, Any]] = None  # None: no usable record
        self._record_problem: Optional[str] = None  # why there is none, when known
        self._record_read: "Optional[asyncio.Future]" = None  # the latest read
        # Why the last reconnect kept its link in FAULT (see _try_reconnect()), for initialize().
        self._retained_link_fault: Optional[DisengageNotConfirmedError] = None
        # Confirmation failure from the last failed _try_reconnect() (link opened, disengage not confirmed).
        self._last_reconnect_confirm_error: Optional[DisengageNotConfirmedError] = None
        # Opt-in (set_button_engage_hold, WS hold_button_engage): an app owes the next step's
        # load, so a handle / bar button press can't engage. In memory only: a daemon restart
        # clears it, and the kiosk sends its current value again after every (re)connect.
        self.step_load_hold = False
        # Opt-in (set_off_tonal_step, WS off_tonal_step): an app shows a step done off the Tonal,
        # so a handle / bar button press can't engage. Its own flag, set and cleared apart from
        # step_load_hold. In memory only, like it: the kiosk sends it again on every connection.
        self.off_tonal_step_held = False
        lock_path = daemon_cfg.get("maintenance_lock_path")
        if isinstance(lock_path, str):
            lock_path = lock_path.strip()
        if not lock_path and not self.mock_mode:
            # Hardware mode always keeps it (an empty setting too): a lock that isn't kept would
            # be lost by a restart mid-update.
            lock_path = DEFAULT_MAINTENANCE_LOCK_PATH
        self._maintenance_lock_path: Optional[Path] = Path(lock_path) if lock_path else None
        # Decided with the path, from the mode the daemon started in: a hardware daemon must keep
        # the lock on disk to acknowledge an acquire (see set_maintenance_lock()).
        self._maintenance_lock_file_required = not self.mock_mode
        # Set only for a lock kept from before a restart (see _load_maintenance_lock()): the
        # time.monotonic() at which it lapses unless a client acquires it again. A lock a client
        # acquired in this process holds until it is released.
        self._maintenance_lock_until: Optional[float] = None
        # Lock-file writes run off the event loop and outside _cmd_lock (see
        # _persist_maintenance_lock()), one at a time in the order they were asked for.
        self._lock_persist_lock = asyncio.Lock()
        self._lock_persist_tasks: set = set()
        self._lock_persist_failing = False  # logs a repeated failure once (a keeper retries)
        self._lock_releases = 0  # releases (and lapses) so far: an acquire they overtake isn't acked
        # Set while the kept lock is being read at startup (see _restore_maintenance_lock()).
        self._maintenance_lock_restoring = False
        self._maintenance_lock_restored = asyncio.Event()
        loop: Optional[asyncio.AbstractEventLoop] = None
        try:
            running: Optional[asyncio.AbstractEventLoop] = asyncio.get_running_loop()
        except RuntimeError:
            running = None
        if read_lock_in_background is None:
            read_lock_in_background = controller is None and controller_factory is None
        if read_lock_in_background and running is not None and self._maintenance_lock_path:
            loop = running
        if loop is None:
            self.maintenance_locked, self._maintenance_lock_until = self._load_maintenance_lock(
                time.monotonic()
            )
            self._maintenance_lock_restored.set()
        else:
            # The daemon: the file is read in a worker thread, so a stalled /data never holds up
            # the startup WEIGHT OFF or the watchdog. Locked until it answers: engages are refused
            # meanwhile (the read normally takes milliseconds), never queued.
            self.maintenance_locked = True
            self._maintenance_lock_restoring = True
            task = loop.create_task(self._restore_maintenance_lock())
            self._lock_persist_tasks.add(task)
            task.add_done_callback(self._lock_persist_tasks.discard)
        self.cable_zero_offsets = {"left": 0.0, "right": 0.0}
        self.last_calibrated_at: Optional[float] = None

        self.last_heartbeat = time.monotonic()
        self.last_interaction = time.monotonic()
        self._cmd_lock = _CommandLock()
        # WEIGHT OFF during a bring-up on a usable link (see disable_resistance()): while
        # _bring_up_link_unlocked() holds _cmd_lock, disable_resistance() (and a toggle that turns
        # the weight off) sends its disengage without waiting for the lock. The bring-up waits for
        # those writes before it releases the lock. Each one bumps _off_epoch, and so does a
        # bring-up that disengaged, so an enable that was already waiting for the lock is refused
        # when it gets it instead of undoing the off. A refused button press's disengage
        # (_disengage_after_held_press_unlocked()) sets it the same way while it waits for the
        # board to confirm off. So does a disengage the daemon sends by itself under the lock (see
        # disable_resistance(), by_daemon).
        # WEIGHT OFFs waiting for _cmd_lock, woken when the bypass opens (see
        # _cmd_lock_or_weight_off_bypass()). Set before _bring_up_active, whose setter wakes them.
        self._weight_off_bypass_waiters: list = []
        self._bring_up_active = False
        # True while a refused button press waits for the board to confirm its disengage: then
        # only that confirmation clears weight_enabled, not a WEIGHT OFF sent past the lock.
        self._held_press_confirming = False
        self._switch_confirming_ctrl: Any = None
        # Meanwhile, True while that switch's FAULT is only provisional (it began outside FAULT),
        # as _held_press_fault_provisional below.
        self._switch_fault_provisional = False
        # Meanwhile, True while that press's FAULT is only provisional (it began outside FAULT):
        # the telemetry-loop fail-safe's own FAULT then still counts as a fault event (see
        # _telemetry_loop_failsafe()).
        self._held_press_fault_provisional = False
        # Meanwhile, until when frames may mark its FAULT as only the press's own
        # (_held_press_fault_only()): its cap's deadline, or 0.0 once the confirmation failed or gave
        # up. Display only: the flags above stay set until the drain after it has finished.
        self._held_press_display_until = 0.0
        # Meanwhile, the WEIGHT OFF write waiting to follow the one in flight, which every WEIGHT
        # OFF arriving until it starts shares (see _held_press_off_to_join()).
        self._held_press_follow_up: Optional[asyncio.Future] = None
        # The latest refused press's disengage (disengage_after_refused_press()), which presses
        # refused before it is done wait for and, if a disengage write started after them, share.
        self._refused_press_off: Optional[asyncio.Future] = None
        self._refused_press_off_seq = 0  # attempts created so far; the latest is the one above
        # True from the start of a bring-up that will send its own disengage to end an engagement
        # the daemon commanded (e.g. a re-init from ACTIVE_WEIGHT_ON) until that disengage has
        # been confirmed or has failed, or a WEIGHT OFF has been sent meanwhile: until then the
        # uncommanded-engage guard leaves the latch to it.
        self._bring_up_disengaging = False
        # With _bring_up_active: the running bring-up may find the weight on, so it sends its own
        # disengage and waits for the board to confirm off. The telemetry-loop fail-safe leaves
        # the disengage to it meanwhile (see _telemetry_loop_failsafe()).
        self._bring_up_sends_disengage = False
        # The disengage-write record: the one record the disengage confirmation reads (see
        # _latest_disengage_write_confirmed()), kept across ALL writers. Every disengage write
        # (WEIGHT OFF and the cutoffs, the fail-safe's, a bring-up's or reconnect's own) goes
        # through _write_disengage(), which updates it when the write starts and when it ends,
        # whichever write that is, but two whose record would never be read: the loop-stall
        # watchdog's last-resort one (the process exits next) and the one swolectl's close() sends
        # to a controller being discarded. _off_write_gen counts the writes started (a "did one
        # start since?" counter). _off_writes_in_flight: started, not ended. _off_write_failed: a
        # write raised or was cancelled, and none has returned since. _off_write_boundary: the point
        # in the controller's receive stream where the most recent write RETURNED (an _RxMark, from
        # any writer, in completion order); only a sample the board provably sent after it confirms
        # (see _RxOrder). None before any write (and after a read-only bring-up or reconnect, see
        # _mark_disengaged()).
        self._off_write_gen = 0
        # The count of the latest disengage write whose settle window completed (see
        # _send_disengage_after_reconnect()): a bring-up, re-init or reconnect that fails or is
        # cancelled keeps an off verdict only if its own write's window completed (see
        # _disengage_unconfirmed_since()).
        self._off_write_settled_gen = -1
        self._off_writes_in_flight = 0
        self._off_write_failed = False
        self._off_write_boundary: Any = None
        self._bring_up_offs: list = []
        self._off_epoch = 0
        self._telemetry_callbacks: list[Callable[[dict], Any]] = []
        self._loop_task: Optional[asyncio.Task] = None
        self._loop_stall = LoopStallWatchdog(self)  # ticked by _hardware_telemetry_loop()
        self._controller = controller
        # The controller the frame callbacks (_on_swolectl_frame and the profile-echo partial)
        # are registered on.
        self._frame_callback_ctrl: Any = None
        self._arm_cache_path = Path(
            config.get("daemon", {}).get("arm_cache_path", DEFAULT_ARM_CACHE_PATH)
        )
        self._hardware_arm_positions = self._load_cached_arm_positions()
        self._last_saved_arm_key = ""
        self._hardware_arm_0x1025_unlocked = {"left": False, "right": False}
        self._ble_button_callbacks: list[Callable[[dict], Any]] = []
        # Per-controller frame tap for the reconnect's disengage confirmation (see _LatchSampleTap).
        self._latch_tap: Optional[_LatchSampleTap] = None
        self._last_mcb_button_ts: float = 0.0
        # Uncommanded-engage guard: the motor board can latch resistance on by itself
        # (e.g. a handle button it handles in firmware) while weight_enabled stays False,
        # which would bypass the watchdog and inactivity cutoffs.
        self._last_enable_cmd_ts: float = 0.0
        self._uncommanded_latch_since: Optional[float] = None
        self._last_uncommanded_alert_ts: float = 0.0
        self._connected_ble_accessories: dict[int, dict[str, Any]] = {}
        self._recent_aux_frames: list[dict[str, Any]] = []
        # The board's profile echo (0x1023) against the latest profile write: report only.
        self._profile_echo = _ProfileEchoTracker(owner=controller)
        # Latest 0x1018 thermal sample per location, with when it arrived (monotonic). The reader
        # thread replaces the whole dict on each sample (never changes it in place), /health reads it.
        self._thermal_samples: dict[int, tuple[dict[str, Any], float]] = {}
        # Reader-thread only: last "MCB thermal" log line per location, and the log-once flags.
        self._thermal_last_log_ts: dict[int, float] = {}
        self._thermal_bad_sample_logged = False
        self._thermal_extra_location_logged = False
        self._thermal_error_logged = False
        self._raw_column_rotation_bytes: Optional[bytes] = None
        self._prev_cable_pos: Optional[tuple[float, float]] = None
        self._prev_cable_ts: float = 0.0
        self._smoothed_cable_vel: tuple[float, float] = (0.0, 0.0)
        self._start_point: Optional[StartPointWatch] = StartPointWatch()
        # What a start-point jump added to _smoothed_cable_vel, fading with it.
        self._start_point_spike: tuple[float, float] = (0.0, 0.0)
        # Whether this frame's velocity was smoothed: not across a telemetry gap.
        self._velocity_smoothed = False
        # Until when the hands springing out after a jump is no activity to the inactivity cutoff.
        self._start_point_spring_until = 0.0
        # Whether the last frame's velocities are the board's own speeds, not derived from positions.
        self._board_speeds: tuple[bool, bool] = (False, False)
        # The board sample the last frame was built from (the reader thread replaces the newest one
        # at any time).
        self._frame_sample: Any = None
        self._mock_sim = MockMotorSimulator(
            min_weight=self.min_weight, max_weight=self.max_weight
        )

    def register_ble_button_callback(self, cb: Callable[[dict], Any]) -> None:
        """Register callback invoked when MCB/Bobble relays a 0x1033 BLE_BUTTON event."""
        self._ble_button_callbacks.append(cb)

    def _on_swolectl_frame(self, frame: Any) -> None:
        """Handle asynchronous MCB/Bobble protocol frames (0x1031 BLE_CONNECTION, 0x1033 BLE_BUTTON, 0x1037 BLE_BATT_LEVEL)."""
        msg_type = getattr(frame, "message_type", None)
        payload = getattr(frame, "payload", b"") or b""
        source = int(getattr(frame, "source", 0))

        if msg_type == MSG_THERMAL_SAMPLE:
            self._record_thermal_sample(payload)
            return

        if msg_type == MSG_TIMED_OFF_REPLY:
            self._note_timed_off_frame(bytes(payload))  # and recorded as an aux frame below

        if msg_type == MSG_COLUMN_ROTATION and len(payload) == 4:
            raw_bytes = bytes(payload)
            if raw_bytes != self._raw_column_rotation_bytes:
                logger.info(
                    "MCB COLUMN_ROTATION (0x1021) raw=%s (L_unlk=%d L_pos=%d R_unlk=%d R_pos=%d)",
                    raw_bytes.hex(),
                    raw_bytes[0],
                    raw_bytes[1],
                    raw_bytes[2],
                    raw_bytes[3],
                )
            self._raw_column_rotation_bytes = raw_bytes

        # Record non-periodic/auxiliary protocol frames (BLE, device announcements, etc.) for diagnostics.
        # Exclude high-frequency and periodic housekeeping frames (0x1022 hardware inventory with serials,
        # 0x1023 60 s resistance profile echo, 0x2004 5 min status) so daemon.log isn't flooded.
        if msg_type not in (0x1024, 0x102E, 0x1020, 0x1021, 0x1025, 0x1001, 0x1018, 0x1019, 0x1010, 0x1022, 0x1023, 0x2004):
            entry = {
                "msg_type": hex(int(msg_type)) if msg_type is not None else "none",
                "source": source,
                "payload_hex": payload.hex(),
                "ts": round(time.time(), 2),
            }
            self._recent_aux_frames.append(entry)
            if len(self._recent_aux_frames) > 20:
                self._recent_aux_frames = self._recent_aux_frames[-20:]
            logger.info("MCB AUX FRAME type=%s src=%d payload=%s", entry["msg_type"], source, entry["payload_hex"])

        if msg_type in (MSG_BLE_CONNECTION, MSG_BLE_CONNECTION_V2):
            acc_key = int.from_bytes(payload[:4], "little") if len(payload) >= 4 else source
            logger.info("MCB BLE_CONNECTION (%s) src=%d payload=%s", hex(int(msg_type)), source, payload.hex())
            self._connected_ble_accessories[acc_key] = {
                "source": source,
                "device_id": payload[:8].hex() if len(payload) >= 8 else str(source),
                "payload_hex": payload.hex(),
                "last_seen": time.time(),
            }
        elif msg_type in (MSG_BLE_BATT_LEVEL, MSG_BLE_BATT_V2):
            if payload:
                acc_key = int.from_bytes(payload[:4], "little") if len(payload) >= 4 else source
                acc = self._connected_ble_accessories.setdefault(acc_key, {"source": source})
                acc["battery_payload_hex"] = payload.hex()
                acc["last_seen"] = time.time()
        elif msg_type in (MSG_BLE_BUTTON, MSG_BLE_BUTTON_V2):
            logger.info("MCB BLE_BUTTON (%s) src=%d payload=%s", hex(int(msg_type)), source, payload.hex())
            now = time.monotonic()
            if msg_type == MSG_BLE_BUTTON_V2:
                # Physical Tonal V1 0x2003 payload: [0:8]=device_id, [8]=(button << 4) | event
                # (event 0x1=press, 0x3=release), [9]=button state.
                # Handles and the bar button report [9]=0x01 on press / 0x00 on release.
                # The arm modules' rotation-release button uses the same message with
                # [9]=0x21/0x20; pressing it to adjust an arm must never toggle resistance.
                if not _is_accessory_button_press(payload):
                    return
            else:
                if len(payload) >= 2 and payload[1] == 0:
                    return
            # A press within MCB_BUTTON_DEBOUNCE_SEC of the last accepted one is no new toggle.
            # It is still passed on, marked "debounced", never dropped here: the board's firmware
            # can latch its resistance on by itself for it, so while engages are held (a mode
            # switch, Recover Motor) it must be answered with a disengage like any refused press
            # (tonal-dsx.146; see main.handle_ble_event()). It never toggles, engages or counts
            # as the last accepted press.
            debounced = now - self._last_mcb_button_ts < MCB_BUTTON_DEBOUNCE_SEC
            if not debounced:
                self._last_mcb_button_ts = now
            event = {
                "type": "handle_event",
                "action": "toggle_weight",
                "source": "mcb_ble",
                "accessory_source": source,
                "payload_hex": payload.hex(),
                "timestamp": time.time(),
            }
            if debounced:
                event["debounced"] = True
            for cb in list(self._ble_button_callbacks):
                try:
                    cb(event)
                except Exception as exc:
                    logger.error("BLE button callback error: %s", exc)

    def _on_profile_echo_frame(self, ctrl: Any, frame: Any) -> None:
        """Reader thread, for every frame of ``ctrl``: compare a 0x1023 profile echo with the
        latest profile write (report only, see _ProfileEchoTracker). Only the echoes of the
        controller the tracker was last reset for count: a retired one's reader can still
        deliver a frame after the tracker was reset for a new link. A mismatch is logged as a
        warning once per write. Never raises: an exception here would end swolectl's reader.
        (The frame is also recorded and logged as an aux frame by _on_swolectl_frame(), as
        before.)"""
        try:
            if getattr(frame, "message_type", None) != MSG_PROFILE_ECHO:
                return
            self._record_profile_echo(bytes(getattr(frame, "payload", b"") or b""), ctrl)
        except Exception as exc:
            logger.error("Motor board profile echo (0x1023) not recorded: %s", exc)

    def _record_profile_echo(self, payload: bytes, ctrl: Any) -> None:
        new_mismatch, sent = self._profile_echo.note_echo(payload, ctrl)
        if new_mismatch:
            echo_fields = _profile_fields(payload) or {}
            sent_fields = _profile_fields(sent) or {}
            logger.warning(
                "Motor board profile echo (0x1023) does not match the profile sent: echo %s "
                "(base %s lb, peak %s lb), sent %s (base %s lb, peak %s lb). Report only: "
                "engages are not refused for it.",
                payload.hex(),
                echo_fields.get("base_lb"),
                echo_fields.get("peak_lb"),
                sent.hex() if sent is not None else None,
                sent_fields.get("base_lb"),
                sent_fields.get("peak_lb"),
            )

    def _note_profile_sent(self, profile: Any) -> None:
        """A profile write is about to go out: a swolectl ResistanceProfile's echo is compared
        with its bytes. Anything else (a weight only, a mode-name call) leaves nothing to compare
        until the next profile write. Never raises: it must not stop the write. On a read-only
        link swolectl refuses every profile write before it is sent, so nothing is recorded."""
        try:
            if not self._motor_commands_allowed():
                return
            payload = None
            encode = getattr(profile, "encode", None)
            if callable(encode) and not isinstance(profile, str):
                try:
                    payload = encode()
                except Exception:  # e.g. values that don't fit: swolectl's write raises it too
                    payload = None
            if isinstance(payload, (bytes, bytearray)) and len(payload) == PROFILE_ECHO_LEN:
                self._profile_echo.note_sent(bytes(payload))
            else:
                self._profile_echo.note_unknown_write()
        except Exception as exc:
            logger.error("Profile write not recorded for the echo comparison: %s", exc)

    def profile_echo_status(self) -> dict:
        """/health ``profile_echo``: the board's last profile echo against the latest profile
        write on this link (``state`` confirmed, mismatch or unknown). Report only. Without a
        live link (lost, or released to Stock mode) nothing is known: unknown, with no write and
        no echo."""
        if self._link_lost or self._controller is None:
            return _profile_echo_report(PROFILE_ECHO_UNKNOWN)
        return self._profile_echo.snapshot()

    def _record_thermal_sample(self, payload: bytes) -> None:
        """Keep the latest 0x1018 thermal sample per location for /health (see get_thermal_status()).

        Read only: nothing is sent to the board. Runs on swolectl's reader thread, so it never
        raises (an exception there would end the reader): a sample that doesn't decode is logged
        once and ignored.
        """
        try:
            try:
                sample = decode_thermal_sample(payload)
            except ValueError as exc:
                if not self._thermal_bad_sample_logged:
                    self._thermal_bad_sample_logged = True
                    logger.warning(
                        "MCB THERMAL_SAMPLE (0x1018) ignored: %s, payload=%s (not logged again)",
                        exc,
                        bytes(payload).hex(),
                    )
                return
            location = sample["location"]
            samples = self._thermal_samples
            if location not in samples and len(samples) >= THERMAL_MAX_LOCATIONS:
                if not self._thermal_extra_location_logged:
                    self._thermal_extra_location_logged = True
                    logger.warning(
                        "MCB THERMAL_SAMPLE (0x1018) for location %d ignored: already %d locations"
                        " (not logged again)",
                        location,
                        len(samples),
                    )
                return
            now = time.monotonic()
            updated = dict(samples)
            updated[location] = (sample, now)
            self._thermal_samples = updated
            last = self._thermal_last_log_ts.get(location)
            if last is None or now - last >= THERMAL_LOG_INTERVAL_SEC:
                self._thermal_last_log_ts[location] = now
                logger.info(
                    "MCB thermal: motor=%.1fC driver=%.1fC shunt=%.1fC mcu=%.1fC fan=%d%% %drpm loc=%d",
                    sample["motor_c"],
                    sample["driver_c"],
                    sample["shunt_c"],
                    sample["mcu_c"],
                    sample["fan_pct"],
                    sample["fan_rpm"],
                    sample["location"],
                )
        except Exception:  # never let a diagnostic end swolectl's reader thread
            if not self._thermal_error_logged:
                self._thermal_error_logged = True
                logger.warning("MCB THERMAL_SAMPLE handling failed (not logged again)", exc_info=True)
            else:
                logger.debug("MCB THERMAL_SAMPLE handling failed", exc_info=True)

    def get_thermal_status(self) -> Optional[list[dict[str, Any]]]:
        """The latest 0x1018 thermal sample of each location (sorted by location), each with its age
        in seconds, or None before the first sample.

        The values stay after the link drops (Stock mode, a reconnect); age_s keeps growing, so a
        reader can tell an old sample from a live one.
        """
        samples = self._thermal_samples  # replaced whole by the reader thread, never changed in place
        if not samples:
            return None
        now = time.monotonic()
        status = []
        for location in sorted(samples):
            sample, received_at = samples[location]
            entry = dict(sample)
            entry["age_s"] = round(max(0.0, now - received_at), 1)
            status.append(entry)
        return status

    def _load_cached_arm_positions(self) -> ArmPositions:
        if not self.mock_mode and self._arm_cache_path.exists():
            try:
                raw = json.loads(self._arm_cache_path.read_text(encoding="utf-8"))
                arms = ArmPositions(**raw)
                arms.height = {
                    "left": max(1, min(12, int(arms.height.get("left", 1)))),
                    "right": max(1, min(12, int(arms.height.get("right", 1)))),
                }
                # Same scales as the live path: raw rotation detent 1..7 passed through,
                # angle 0 (folded) .. 5.
                arms.rotation = ArmRotationState(
                    left=max(1, min(7, int(arms.rotation.left))),
                    right=max(1, min(7, int(arms.rotation.right))),
                    left_unlocked=False,
                    right_unlocked=False,
                )
                arms.angle = {
                    "left": max(ANGLE_FOLDED, min(5, int(arms.angle.get("left", 1)))),
                    "right": max(ANGLE_FOLDED, min(5, int(arms.angle.get("right", 1)))),
                }
                return arms
            except Exception:
                pass
        return ArmPositions()

    def _save_cached_arm_positions(self, arms: ArmPositions) -> None:
        if self.mock_mode:
            return
        key = f"{arms.height}|{arms.rotation.left}:{arms.rotation.right}:{arms.rotation.left_unlocked}:{arms.rotation.right_unlocked}|{arms.angle}"
        if key == self._last_saved_arm_key:
            return
        self._last_saved_arm_key = key
        try:
            self._arm_cache_path.parent.mkdir(parents=True, exist_ok=True)
            self._arm_cache_path.write_text(
                json.dumps(arms.model_dump()), encoding="utf-8"
            )
        except Exception:
            pass

    def update_hardware_arm_packet(self, message_type: int, payload: bytes) -> ArmPositions:
        """Decode raw 0x1020/0x1021/0x1025 arm sensor payloads into live hardware arm state."""
        height = dict(self._hardware_arm_positions.height)
        rot_state = self._hardware_arm_positions.rotation
        rotation: Dict[str, Any] = {
            "left": int(rot_state.left),
            "right": int(rot_state.right),
            "left_unlocked": bool(rot_state.left_unlocked),
            "right_unlocked": bool(rot_state.right_unlocked),
        }
        angle = dict(self._hardware_arm_positions.angle)

        if message_type == MSG_CART_POSITION:
            left_h, right_h = decode_cart_position(payload)
            height = {"left": left_h, "right": right_h}
        elif message_type == MSG_COLUMN_ROTATION:
            left_r, left_unlk, right_r, right_unlk = decode_column_rotation(payload)
            rotation = {
                "left": left_r,
                "right": right_r,
                "left_unlocked": bool(left_unlk or self._hardware_arm_0x1025_unlocked["left"]),
                "right_unlocked": bool(right_unlk or self._hardware_arm_0x1025_unlocked["right"]),
            }
        elif message_type == MSG_ARM_POSITION:
            decoded = decode_arm_position(payload)
            side = decoded["side"]
            quant_angle = decode_telescope_angle_notch(decoded["telescope_position"])
            if quant_angle is not None:
                angle[side] = quant_angle
            unlocked = not (
                decoded["is_rotation_locked"] and decoded["is_rotation_and_telescope_locked"]
            )
            self._hardware_arm_0x1025_unlocked[side] = unlocked
            rotation[f"{side}_unlocked"] = bool(rotation.get(f"{side}_unlocked", False) or unlocked)

        self._hardware_arm_positions = ArmPositions(
            height=height,
            rotation=ArmRotationState(**rotation),
            angle=angle,
        )
        self._save_cached_arm_positions(self._hardware_arm_positions)
        return self._hardware_arm_positions

    def _read_swolectl_arm_positions(self) -> ArmPositions:
        """Read live 0x1020/0x1021/0x1025 arm positions from a swolectl.Controller instance."""
        ctrl = self._controller
        if ctrl is None:
            return self._hardware_arm_positions

        # Drain internal queue so swolectl._frames doesn't grow unbounded at 30Hz
        frames_q = getattr(ctrl, "_frames", None)
        if frames_q is not None and hasattr(frames_q, "empty") and hasattr(frames_q, "get_nowait"):
            try:
                while not frames_q.empty():
                    frames_q.get_nowait()
            except Exception:
                pass

        height = dict(self._hardware_arm_positions.height)
        rot_state = self._hardware_arm_positions.rotation
        rotation: Dict[str, Any] = {
            "left": int(rot_state.left),
            "right": int(rot_state.right),
            "left_unlocked": bool(rot_state.left_unlocked),
            "right_unlocked": bool(rot_state.right_unlocked),
        }
        angle = dict(self._hardware_arm_positions.angle)

        # 1. Horizontal Column Rotation (R) & Moving/Unlocked state from raw 0x1021
        # Disassembled from Tonal McbDevice::processUpstreamMessage (libmcb-service.so @ 0x4d328):
        #   byte 0 = left_unlocked  (0=locked, non-zero=moving/unlocked)
        #   byte 1 = left_position  (raw column detent: 1 = stowed, 2..6 = latching positions, 0 = between;
        #            seen on a Tonal V1, fw 5.2.18.0; passed through as R1..R6)
        #   byte 2 = right_unlocked (0=locked, non-zero=moving/unlocked)
        #   byte 3 = right_position (raw column detent)
        col_rot = getattr(ctrl, "column_rotation", None)
        arm_map = getattr(ctrl, "arm_positions", None)

        left_unlk = False
        right_unlk = False

        raw_1021 = self._raw_column_rotation_bytes
        if raw_1021 is not None and len(raw_1021) == 4:
            left_unlk = bool(raw_1021[0])
            left_r_raw = int(raw_1021[1])
            right_unlk = bool(raw_1021[2])
            right_r_raw = int(raw_1021[3])
            if 1 <= left_r_raw <= 7:
                rotation["left"] = left_r_raw
            if 1 <= right_r_raw <= 7:
                rotation["right"] = right_r_raw
        elif col_rot is not None and hasattr(col_rot, "left_position") and hasattr(col_rot, "right_position"):
            # Fallback when running against unit-test mock controller without raw 0x1021 frame callback
            if int(col_rot.left_position) != 0:
                left_unlk = True
            if int(col_rot.right_position) != 0:
                right_unlk = True

        if isinstance(arm_map, dict):
            for side in ("left", "right"):
                arm = arm_map.get(side)
                if arm is None:
                    continue
                rot_flag = bool(getattr(arm, "is_rotation_locked", False))
                both_flag = bool(getattr(arm, "is_rotation_and_telescope_locked", False))
                # Physical Tonal V1 0x1025 reports raw_flags=0x0/0x1 (bits 20 & 21 == 0) when LOCKED,
                # and sets bit 20/21 when UNLOCKED/in-transition.
                if rot_flag or both_flag:
                    if side == "left":
                        left_unlk = True
                    else:
                        right_unlk = True

        # 2. Vertical Cart Height (0x1020: 1..12)
        cart = getattr(ctrl, "cart_position", None)
        if cart is not None and hasattr(cart, "left") and hasattr(cart, "right"):
            cand_l = int(cart.left)
            cand_r = int(cart.right)
            if 1 <= cand_l <= 12:
                height["left"] = cand_l
            if 1 <= cand_r <= 12:
                height["right"] = cand_r

        # 3. Vertical Arm Angle (0x1025 detent: folded -> A0, 2..6 -> A1..A5, between -> keep last)
        if isinstance(arm_map, dict):
            for side in ("left", "right"):
                arm = arm_map.get(side)
                if arm is None:
                    continue

                if hasattr(arm, "telescope_position"):
                    raw_tele = int(getattr(arm, "telescope_position", 2))
                    quant_angle = decode_telescope_angle_notch(raw_tele)
                    if quant_angle is not None:
                        angle[side] = quant_angle
                elif raw_1021 is None:
                    # Fallback for mock controllers that only expose rotation_position
                    raw_rot_deg = int(getattr(arm, "rotation_position", getattr(arm, "angle", rotation[side])))
                    rotation[side] = quantize_arm_rotation_notch(raw_rot_deg, prev_notch=rotation[side])

        rotation["left_unlocked"] = bool(left_unlk)
        rotation["right_unlocked"] = bool(right_unlk)

        self._hardware_arm_positions = ArmPositions(
            height=height,
            rotation=ArmRotationState(**rotation),
            angle=angle,
        )
        self._save_cached_arm_positions(self._hardware_arm_positions)
        return self._hardware_arm_positions

    async def initialize(
        self,
        disable_first: bool = False,
        *,
        startup: bool = False,
        allow_stock_reacquire: bool = True,
    ) -> None:
        """Start hardware or mock motor loop.

        ``disable_first``: the first motor command after the board's bring-up is a disengage that
        the board must confirm (see _bring_up_link_unlocked()), even if the daemon's state says
        idle with the weight off and the board's latch reads off. A mode switch passes it when its
        own disengage at the start of the switch wasn't confirmed.

        ``startup`` marks the daemon's first bring-up (lifespan). If its link never comes up
        (see _bring_up_link_unlocked()), the bridge is left in FAULT with the telemetry loop
        reconnecting and LinkLostDuringBringUpError is raised, which lifespan logs and stays up.
        Stock -> Custom and re-init leave it False and get the failure raised as before.
        """
        self.update_heartbeat()
        self._link_io_errors = 0
        self._stop_sleep_watch()
        if self.mock_mode:
            if not allow_stock_reacquire and self.state == "STOCK_MODE":
                raise MotorPortReleasedError(
                    "Motor port is released to Stock mode; switch to Custom mode to re-acquire"
                )
            self._link_lost = False
            logger.info("Initializing Motor Bridge in MOCK MODE")
            self.state = "IDLE_WEIGHT_OFF"
            if self._loop_task is None or self._loop_task.done():
                self._loop_task = asyncio.create_task(self._mock_telemetry_loop())
            return

        # Started, not awaited: the bring-up's disengage and firmware check never wait on storage.
        self._start_loading_firmware_record()
        if not self._link_lost:
            async with self._cmd_lock:
                if not allow_stock_reacquire and self.state == "STOCK_MODE":
                    raise MotorPortReleasedError(
                        "Motor port is released to Stock mode; switch to Custom mode to re-acquire"
                    )
                if not self._link_lost:
                    await self._bring_up_link_unlocked(disable_first, startup=startup)
                    return
            # The telemetry loop declared link loss while we waited for _cmd_lock: reconnect.

        if not allow_stock_reacquire and self.state == "STOCK_MODE":
            raise MotorPortReleasedError(
                "Motor port is released to Stock mode; switch to Custom mode to re-acquire"
            )

        # release_port() clears _link_lost, so it is only still set if initialize() runs during an
        # outage (e.g. /api/mode/custom while reconnecting) or the old handle failed to close.
        # Don't just clear it: that would reuse the dead handle, or open a new link without a
        # disengage while weight_enabled may still be True. Reconnect the way the telemetry
        # loop does (close, reopen, disengage first), which clears the flag on success.
        if await self._try_reconnect():
            # _try_reconnect() also returns True when the flag was cleared while it waited for
            # _cmd_lock. release_port() (Stock handoff) clears it too, but leaves no controller
            # and no telemetry loop: that is not a reconnect, so don't report success.
            if self._controller is None:
                raise RuntimeError(
                    "Motor board link lost: port was released during reconnect; no controller open"
                )
            if self.state == "FAULT":
                # A read-only reconnect keeps a link whose latch reads on or unknown, but stays in
                # FAULT with the weight counted as possibly on. Link and telemetry are kept; this
                # is not a success. (Another caller's reconnect can also have ended in FAULT.)
                fault = self._retained_link_fault
                if not self._motor_commands_allowed() and not (
                    fault is not None and self._read_only_latch_off()
                ):
                    raise DisengageNotConfirmedError(
                        "Motor board link restored, but its latch is not reported off "
                        "(read-only: no disengage can be sent)%s"
                        % ("" if fault is None else "; also: %s" % fault)
                    )
                if fault is not None:
                    # The reconnect kept the link (firmware not verified, or no minimum profile):
                    # keep its reason and recovery hint for the caller.
                    raise type(fault)(
                        "Motor board link restored, but staying in FAULT: %s" % fault
                    ) from fault
                raise DisengageNotConfirmedError(
                    "Motor board link restored, but the motor is still in FAULT"
                )
            return
        if self._last_reconnect_confirm_error is not None:
            confirm_err = self._last_reconnect_confirm_error
            raise DisengageNotConfirmedError(
                "Motor board reconnected, but disengage was not confirmed: %s" % confirm_err
            ) from confirm_err
        raise RuntimeError("Motor board link lost: reconnect failed (see log)")

    async def clear_fault(self) -> Dict[str, Any]:
        """Safely recover from a motor FAULT state.

        On live hardware this delegates to initialize(startup=False, allow_stock_reacquire=False),
        which reopens a lost link if needed, sends a disengage, and only transitions
        FAULT -> IDLE_WEIGHT_OFF after fresh board telemetry confirms device_enabled == False.
        Refuses recovery if motor ownership has been handed off to Stock mode.
        """
        if self.state == "STOCK_MODE":
            raise MotorPortReleasedError(
                "Motor port is released to Stock mode; switch to Custom mode to re-acquire"
            )
        if self.state == "SLEEPING":
            await self.wake_from_sleep("fault recovery")
            return {
                "status": "ok",
                "state": self.state,
                "weight_enabled": self.weight_enabled,
                "recovered": True,
            }
        was_fault = self.state == "FAULT" or self._link_lost
        if self.mock_mode:
            if was_fault:
                self.state = "IDLE_WEIGHT_OFF"
                self.weight_enabled = False
                self._link_lost = False
                logger.warning("Cleared mock motor FAULT state -> IDLE_WEIGHT_OFF")
            return {
                "status": "ok",
                "state": self.state,
                "weight_enabled": self.weight_enabled,
                "recovered": was_fault,
            }
        if not was_fault:
            return {
                "status": "ok",
                "state": self.state,
                "weight_enabled": self.weight_enabled,
                "recovered": False,
            }
        await self.initialize(startup=False, allow_stock_reacquire=False)
        return {
            "status": "ok",
            "state": self.state,
            "weight_enabled": self.weight_enabled,
            "recovered": True,
        }

    async def _bring_up_link_unlocked(
        self, disable_first: bool = False, *, startup: bool = False
    ) -> None:
        """Open the controller if needed and bring it up (caller holds _cmd_lock, link not lost).

        Runs at daemon startup, on Stock -> Custom, and on re-init (/api/mode/custom while already
        in custom mode, on the live link). Unless the daemon already knows the weight is off (an
        idle link with weight_enabled False), the weight may be on: at startup or after the Stock
        app drove the motor nobody knows, and FAULT means a disengage or enable write failed. On
        any link that can send one (an idle re-init too: a redundant disengage is harmless, and no
        reading proves the board's newest state, see _RxOrder), send a disengage first and wait
        for the board to report resistance off, as the reconnect does, before saying
        IDLE_WEIGHT_OFF. Then, at commit, with no await left: if ANY
        disengage write started while it ran (its own, or a WEIGHT OFF sent past the lock, idle
        re-init included), the write record must be confirmed, by the newest sample being newer
        than the latest write's completion and reading the latch off (see
        _latest_disengage_write_confirmed()). Nothing waits for that while holding _cmd_lock: if
        it isn't confirmed, the bring-up fails closed. On a writable link the record must be
        confirmed even if no write started meanwhile (a WEIGHT OFF that returned just before an
        idle re-init is unconfirmed until a sample sent after it reads off). On every link, the newest
        sample must also read the board's latch off (_read_only_latch_off()), including an idle
        re-init (read-only: it sent nothing): a latch that turned on meanwhile may have only a
        guard stop queued, with no write on record yet. If that fails, the link is still brought up (so
        telemetry, the watchdog and WEIGHT OFF keep working) but the bridge ends in FAULT with
        weight_enabled True and raises DisengageNotConfirmedError. A later initialize() retries.

        With ``startup`` (the daemon's first bring-up), a link failure before the link has come up
        (creating the controller or the handshake raised one, see _is_link_bring_up_error()) is
        handed to the reconnect loop (see _hand_failed_startup_to_reconnect()) and raised as
        LinkLostDuringBringUpError, so the daemon stays up instead of exiting with no disengage
        sent. Without it, for other errors (e.g. a firmware mismatch: the board answered) and for
        failures after the handshake, the error is raised as before.

        ``disable_first`` (a mode switch whose own disengage at its start wasn't confirmed) counts
        the weight as possibly on even when the daemon's state says idle and off and the board's
        newest sample reads its latch off: one off sample is not the settle window.
        """
        was_state = self.state
        # IDLE_WEIGHT_OFF with weight_enabled False is only the daemon's record: on a live link
        # the board's own latch must read off in its newest sample too (it can latch on by
        # itself, e.g. a handle button the firmware handles). Otherwise the weight may be on.
        possibly_on = (
            disable_first
            or self.weight_enabled
            or was_state != "IDLE_WEIGHT_OFF"
            or not self._read_only_latch_off()
        )
        self.port = self._detect_port()
        logger.info("Connecting to physical Tonal motor on %s", self.port)
        disengage_error: Optional[BaseException] = None
        off_error: Optional[BaseException] = None
        checked = True  # False: read-only, no disengage could be sent
        confirmed_off = False  # this bring-up's own disengage was confirmed by the board
        link_up = False  # the controller is open and its handshake has returned
        # The guard's own test of a commanded engagement (see _check_uncommanded_engage()), taken
        # before FAULT below would turn it into an uncommanded one.
        # A weight counted as possibly on in FAULT or after a release to Stock mode was not commanded.
        was_commanded_on = self.weight_enabled and was_state not in ("FAULT", "STOCK_MODE")
        if possibly_on:
            # Not shown off until this bring-up has confirmed it: FAULT from before the first
            # await until IDLE_WEIGHT_OFF is published at the end. A WEIGHT OFF that goes past the
            # lock meanwhile keeps FAULT (its write returning is no latch reading), so neither its
            # reply nor /health reads idle, and the uncommanded-engage guard treats a latch that
            # reads on as uncommanded.
            self.state = "FAULT"
            if self._hardware_reports_engaged():
                # The board reads its latch on (e.g. it latched on by itself while the daemon
                # recorded the weight off): count the weight as on until this bring-up confirms
                # it off, as its failure paths do. A button press meanwhile is then a WEIGHT OFF
                # (toggle_resistance()), not an engage request.
                self.weight_enabled = True
        # Whether the weight counted as on when this bring-up started: if it fails before it
        # has confirmed the weight off, it is counted on again (see the failure branch below).
        counted_on = self.weight_enabled
        # A fault event while this runs is not cleared by it (see the end of this method): FAULT
        # entered by any path (the telemetry-loop fail-safe, the uncommanded-engage guard, a
        # failed WEIGHT OFF...), or a fail-safe disengage write that started. A bring-up that
        # owns the disengage (possibly_on) gets no fail-safe write meanwhile (see
        # _telemetry_loop_failsafe()), and one that held _cmd_lock before it started has
        # finished: none is pending unseen during its settle window. The count is a backstop.
        fault_events = self._fault_events
        # Disengage writes started before this bring-up: any started after (its own, or a WEIGHT
        # OFF past the lock) must be confirmed by the record before IDLE_WEIGHT_OFF (see below).
        off_writes_at_start = self._off_write_gen
        self._bring_up_offs = []
        # The disengage is sent whenever it can be, also by an idle re-init that reads the latch
        # off: a redundant disengage is harmless, and no reading proves the board's newest state
        # (see _RxOrder). possibly_on decides what is reported meanwhile, and whether this
        # bring-up owns the disengage: an idle re-init's is an extra one, so the fail-safe doesn't
        # wait for it (it comes only after the handshake).
        sends_off = possibly_on or not self._read_only_link()
        self._bring_up_sends_disengage = possibly_on
        self._bring_up_active = True  # WEIGHT OFF bypasses _cmd_lock once the link is usable
        # Only an engagement the daemon commanded is left to this bring-up's own disengage. A
        # latch that was already uncommanded (on while recorded off, or in FAULT) stays the
        # guard's, during the handshake too.
        self._bring_up_disengaging = possibly_on and was_commanded_on
        try:
            try:
                if self._controller is None:
                    self._controller = self._make_controller(self.port)
                await self._bring_up_handshake()
                link_up = True
                if was_state == "SLEEPING" and self._hardware_reports_engaged():
                    logger.critical(
                        "Woke from sleep: the board had engaged by itself; disengaging it now"
                    )
                if sends_off:
                    try:
                        checked = await self._send_disengage_after_reconnect(
                            retry_on_timeout=startup
                        )
                        confirmed_off = checked
                    except Exception as exc:
                        # Logged here too: if the rest of the bring-up then fails, only that is
                        # raised.
                        logger.critical(
                            "Motor bring-up from %s: disengage NOT confirmed: %s", was_state, exc
                        )
                        disengage_error = exc
                        self.weight_enabled = True  # not confirmed off: counts as possibly on
                        self.state = "FAULT"
                self._bring_up_disengaging = False  # the guard watches the latch again
                # IDLE_WEIGHT_OFF is only published at the end, once the drain below has found no
                # failed WEIGHT OFF and the checks after it pass. A WEIGHT OFF that fails during
                # the bring-up sets FAULT, and nothing here overwrites it. (A bring-up that started
                # idle with the weight off keeps that state; one that may find it on is in FAULT.)
                # After a disengage that wasn't confirmed no profile is written: the weight may
                # be on, and a load change must never reach an engaged motor.
                await self._bring_up_finish(
                    publish_idle=False, write_profile=disengage_error is None
                )
            finally:
                self._bring_up_disengaging = False  # also when the handshake raised
                # Before anything is committed or the lock is released: no more WEIGHT OFF past
                # the lock, and every one already sent has finished.
                off_error = await self._end_bring_up_offs()
                if possibly_on:
                    # This bring-up turned the weight off. An enable (or a toggle meant as on)
                    # that has waited for the lock since must not engage it now.
                    self._off_epoch += 1
            # The last await of the bring-up is above: from these link checks to the commit at the
            # end nothing awaits, so a link lost or a reader that died during the bring-up is seen
            # here, and nothing can change after the checks before the commit.
            if not self._link_lost and self._controller_link_dead():
                # The telemetry loop would notice a dead reader, but at startup it has only just
                # been created, and poll_arm_sensors() swallows write errors. Check the reader
                # before trusting the result, as the reconnect does, and hand the link to the
                # reconnect (which disengages first): neither success nor "not confirmed".
                await self._on_link_lost("serial reader stopped during bring-up")
            if self._link_lost:
                # Declared by the telemetry loop (it doesn't take _cmd_lock) during the bring-up,
                # or just above.
                raise LinkLostDuringBringUpError(
                    "Motor board link lost during bring-up (reconnecting; the reconnect disengages first)"
                )
        except Exception as exc:
            logger.error("Failed to bind motor controller hardware: %s", exc)
            self.state = "FAULT"
            if (
                off_error is not None
                or disengage_error is not None
                or (possibly_on and counted_on and not confirmed_off)
                or self._hardware_reports_engaged()
                or self._disengage_unconfirmed_since(off_writes_at_start)
            ):
                # Possibly on: a WEIGHT OFF sent meanwhile failed; or the weight counted as on
                # when this bring-up started and it didn't confirm it off (a WEIGHT OFF whose
                # write returned meanwhile cleared weight_enabled, but a returned write is no
                # latch reading); or the board reads the latch on, whatever it started as (also
                # an idle read-only re-init, as on cancellation); or a disengage write started
                # meanwhile and its own wasn't settled or the latest isn't confirmed (see
                # _disengage_unconfirmed_since()). Otherwise a bring-up that started with the
                # weight recorded off keeps it off.
                self.weight_enabled = True
            if startup and not link_up and self._is_link_bring_up_error(exc):
                detail = "%s: %s" % (type(exc).__name__, exc)
                when = "on wake from sleep" if was_state == "SLEEPING" else "at daemon startup"
                await self._hand_failed_startup_to_reconnect(detail, when)
                raise LinkLostDuringBringUpError(
                    "Motor board link did not come up %s (%s); reconnecting, and "
                    "the reconnect disengages first" % (when, detail)
                ) from exc
            if isinstance(exc, MotorFirmwareNotVerifiedError) and (
                disengage_error is not None or off_error is not None
            ):
                # The weight may be on: say that first (its firmware reason stays in /health).
                if disengage_error is not None:
                    what, cause = "did not confirm resistance off", disengage_error
                else:
                    what, cause = "WEIGHT OFF sent during the bring-up FAILED", off_error
                raise DisengageNotConfirmedError(
                    "Motor board %s: %s (and %s)" % (what, cause, exc)
                ) from cause
            if (
                isinstance(exc, MotorFirmwareNotVerifiedError)
                and possibly_on
                and not checked
                and not self._read_only_latch_off()
            ):
                # Read-only, and the latch doesn't read off: say that first, as a reconnect does
                # (see initialize()); with the latch off, the firmware reason alone is raised.
                raise DisengageNotConfirmedError(
                    "Motor board latch not reported off (read-only: no disengage can be sent); "
                    "also: %s" % exc
                ) from exc
            raise
        except asyncio.CancelledError:
            # E.g. daemon shutdown during the bring-up. Every WEIGHT OFF sent past the lock has
            # finished (see _end_bring_up_offs()), but nothing here is confirmed: never report
            # this bring-up as idle with the weight off.
            logger.error("Motor bring-up cancelled; staying in FAULT")
            self.state = "FAULT"
            if (
                possibly_on
                or off_error is not None
                or self._hardware_reports_engaged()
                or self._disengage_unconfirmed_since(off_writes_at_start)
            ):
                # Also an idle re-init (the weight recorded off, the latch reading off) during
                # which any disengage write started (its own, or a WEIGHT OFF past its lock) and
                # the latest one isn't confirmed: an unconfirmed write is not proof the board is
                # off, so don't keep reporting it off. Likewise if a WEIGHT OFF sent past its lock
                # failed, or the board reads its latch on (as the commit checks).
                self.weight_enabled = True
            raise
        if disengage_error is None and self._fault_events != fault_events:
            # FAULT was entered, or the fail-safe sent a disengage, while this bring-up ran (e.g.
            # a re-init during which telemetry frames kept failing): FAULT stays. The next re-init
            # starts in FAULT, so it disengages and waits for the board to confirm off.
            logger.critical(
                "Motor bring-up from %s: FAULT was entered or the telemetry-loop fail-safe sent a "
                "disengage while it ran; staying in FAULT.",
                was_state,
            )
            disengage_error = RuntimeError("fault event during the bring-up")
        if off_error is not None and disengage_error is None:
            # A WEIGHT OFF sent during the bring-up failed. It may have been asked for because the
            # board latched on after any confirmation above, so don't report the weight off.
            logger.critical("Motor bring-up from %s: WEIGHT OFF sent meanwhile FAILED: %s", was_state, off_error)
            disengage_error = off_error
        if disengage_error is None and not self._read_only_latch_off():
            # The board's own latch doesn't read off in its newest sample, on any link: never
            # publish IDLE_WEIGHT_OFF over it. Checked before the write record (below), which
            # would fail on the same sample, so the log says the board latched on.
            # - Read-only: nothing was sent or checked.
            # - An idle re-init whose latch read off at its start but turned on meanwhile (e.g. a
            #   firmware-handled button during the arm queries, after its own disengage on a
            #   writable link). On a writable link the uncommanded-engage guard's stop may still be
            #   queued (a task, not yet a write on record).
            # - Any latch that turned on after this bring-up's own confirmation.
            # The guard's stop still goes out; a later re-init checks again.
            self.state = "FAULT"
            self.weight_enabled = True
            read_only = not checked or self._read_only_link()
            logger.critical(
                "Motor bring-up from %s%s: the board's latch is on or unknown in its newest "
                "sample, so staying in FAULT with the weight counted as possibly on.",
                was_state,
                " (read-only: no disengage sent)" if read_only else "",
            )
            raise DisengageNotConfirmedError(
                "Motor board latch not reported off"
                + (" (read-only: no disengage can be sent)" if read_only else "")
            )
        if (
            disengage_error is None
            and checked
            and (self._off_write_gen != off_writes_at_start or not self._read_only_link())
            and not self._latest_disengage_write_confirmed()
        ):
            # The write record isn't confirmed: the newest sample isn't provably sent after the
            # latest write's completion (see _RxOrder), or it reads the latch on or unknown. Checked when a disengage
            # write went out while this bring-up ran (its own, or a WEIGHT OFF past the lock, also
            # during an idle re-init), and on a writable link always (a backstop: every bring-up
            # on a writable link sends its own disengage now), and the latch check above accepts
            # the sample retained at a write's completion. A returned write is no latch reading, and nothing waits for one here
            # (that would hold _cmd_lock): fail closed. A later re-init checks again. (Read-only:
            # no write can go out, so the latch check above is the only reading.)
            logger.critical(
                "Motor bring-up from %s: the latest disengage write is not confirmed by a newer "
                "sample reading the board's latch off.",
                was_state,
            )
            disengage_error = RuntimeError("latest disengage write not confirmed off")
        if disengage_error is not None:
            self.state = "FAULT"  # already, unless the bring-up started idle: keep it explicit
            self.weight_enabled = True  # not confirmed off (a WEIGHT OFF meanwhile proves nothing)
            logger.critical(
                "Staying in FAULT with the weight counted as possibly on; enables are refused. "
                "WEIGHT OFF retries the disengage; Switch to Custom Mode checks again."
            )
            raise DisengageNotConfirmedError(
                "Motor board did not confirm resistance off: %s" % disengage_error
            ) from disengage_error
        self.state = "IDLE_WEIGHT_OFF"
        if possibly_on:
            self._mark_disengaged(by_write=checked)
            if checked:
                logger.warning("Motor bring-up from %s: board reports resistance off.", was_state)
            else:
                logger.warning(
                    "Motor bring-up from %s (read-only: no disengage sent; the board's latch "
                    "reads off).",
                    was_state,
                )

    @staticmethod
    def _is_link_bring_up_error(exc: BaseException) -> bool:
        """An error that says the motor link couldn't be brought up: the port couldn't be opened
        or used (pyserial's SerialException and a handshake TimeoutError are OSErrors), or swolectl
        gave up on the board (its ControllerError family, e.g. BringUpError; matched by class
        name to avoid importing swolectl). Anything else (a firmware mismatch, a programming or
        configuration error) is not something a reconnect can fix."""
        return isinstance(exc, OSError) or any(
            cls.__name__ == "ControllerError" for cls in type(exc).__mro__
        )

    async def _hand_failed_startup_to_reconnect(
        self, detail: str, when: str = "at daemon startup"
    ) -> None:
        """The daemon's first bring-up, or a wake from Deep sleep, failed before its link came up: no disengage has been
        confirmed, and the board may still hold the resistance a previous daemon left on, so the
        weight counts as possibly on (weight_enabled True) until the reconnect confirms it off.

        Close the half-open controller (swolectl's bring_up() opens the port and starts its
        reader), mark the link lost and start the telemetry loop. Its reconnect then retries
        every LINK_RECONNECT_INTERVAL_SEC (new link, disengage first and confirmed), as after any
        link loss. Caller holds _cmd_lock."""
        self.weight_enabled = True
        failed, self._controller = self._controller, None
        if failed is not None and hasattr(failed, "close"):
            try:
                # In a worker thread: if cancelled (shutdown), keep the lock until it returns.
                await _finish_even_if_cancelled(_invoke_controller(failed.close))
            except Exception as close_exc:
                logger.warning(
                    "Closing the motor link that failed to come up failed (ignored): %s", close_exc
                )
        await self._on_link_lost("bring-up %s failed: %s" % (when, detail))
        self._ensure_hardware_loop()

    def _ensure_hardware_loop(self) -> None:
        """Start the hardware telemetry loop unless it is already running."""
        if self._loop_task is None or self._loop_task.done():
            self._loop_task = asyncio.create_task(self._hardware_telemetry_loop())

    def _detect_port(self) -> str:
        """Configured serial port, else the first /dev/ttyACM* (the board re-enumerates on reset)."""
        if not os.path.exists(self._configured_port):
            candidates = sorted(glob.glob("/dev/ttyACM*"))
            if candidates:
                logger.warning(
                    "Configured port %s missing; using %s", self._configured_port, candidates[0]
                )
                return candidates[0]
        return self._configured_port

    def _make_controller(self, port: str) -> Any:
        ctrl = self._build_controller(port)
        # A new controller is a new link: the old one's profile writes and echoes say nothing of
        # it, and only its own echoes count from now on (see _ProfileEchoTracker).
        self._profile_echo.reset(owner=ctrl)
        return ctrl

    def _build_controller(self, port: str) -> Any:
        if self._controller_factory is not None:
            return self._controller_factory(port)
        # Native swolectl integration boundary (guarded so mock/test runs without hardware pkg)
        from swolectl import Controller, SafetyPolicy

        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")
        safety_kwargs: dict[str, Any] = {
            "allow_motor_commands": bool(
                self.config.get("safety", {}).get("allow_motor_commands", True)
            ),
            "minimum_resistance_lb": self.min_weight,
            "maximum_resistance_lb": self.max_weight,
        }
        sig_params = inspect.signature(SafetyPolicy).parameters
        if "compatible_firmware_versions" in sig_params:
            safety_kwargs["compatible_firmware_versions"] = frozenset({expected_fw})
        if "allow_unverified_firmware" in sig_params:
            # The daemon checks the firmware itself (see _verify_link_firmware()): swolectl's own
            # check would refuse every motor command on a warm link (the board doesn't announce
            # its version again), WEIGHT OFF aside, with no way to verify it there.
            safety_kwargs["allow_unverified_firmware"] = True
        safety = SafetyPolicy(**safety_kwargs)
        from swolectl.transport import SerialTransport

        # Every read goes through _RxCountingTransport, and every frame through rx.on_frame
        # (registered first, so it has placed a frame before any other callback sees it): the
        # disengage confirmation counts only samples provably sent after the write (_RxOrder).
        rx = _RxOrder()

        def open_locked(path: str) -> Any:
            _lock_motor_port(path)
            return SerialTransport(path)

        ctrl = _stall_gated(Controller)(
            port=port, safety=safety, transport_factory=_rx_transport_factory(rx, open_locked)
        )
        rx.controller = ctrl
        ctrl.add_frame_callback(rx.on_frame)
        ctrl.swonal_rx_order = rx
        return ctrl

    async def bring_up(self, disable_first: bool = False) -> bool:
        """Verify board/firmware revision and start hardware telemetry polling.

        With disable_first, returns whether the board confirmed resistance off (False only for a
        read-only daemon, which can't send the disengage); otherwise True.
        """
        if self.mock_mode:
            self.state = "IDLE_WEIGHT_OFF"
            return True
        await self._bring_up_handshake()
        confirmed = True
        if disable_first:
            # Reconnect after a link loss, or after a link that didn't come up at daemon startup:
            # the board may still hold resistance (never assume it dropped it). The first motor
            # command on a new link is a disengage.
            confirmed = await self._send_disengage_after_reconnect()
        # A reconnect publishes IDLE_WEIGHT_OFF itself, once its commit check after the arm-sensor
        # queries passes (see _try_reconnect()).
        await self._bring_up_finish(publish_idle=not disable_first)
        return confirmed

    async def _bring_up_handshake(self) -> None:
        """Board/firmware check and swolectl's bring-up (no motor command)."""
        # Nothing verified on this link yet (see firmware_status()): until _verify_link_firmware()
        # says otherwise, loads are refused (see _check_firmware_verified_for_load()).
        self._set_firmware_status(FIRMWARE_VERIFIED_BY_NONE, None, FIRMWARE_NOT_CHECKED_PROBLEM)
        self._timed_off_pending = True  # unknown on this link until the board reads it off
        expected_board = self.config.get("serial", {}).get(
            "expected_board", "501-0100_rev004"
        )
        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")

        # Both wait for the board's replies in a worker thread. If the bring-up is cancelled,
        # wait for that thread before the lock is released: a later bring-up on the same
        # controller must not interleave its handshake with this one (bounded by swolectl's
        # per-step timeouts).
        if hasattr(self._controller, "get_board_info") and callable(self._controller.get_board_info):
            board_info = await _finish_even_if_cancelled(
                _invoke_controller(self._controller.get_board_info)
            )
            if board_info.board != expected_board or board_info.firmware != expected_fw:
                self.state = "FAULT"
                self._refuse_detected_firmware(
                    "the board reports %s %s, expected %s %s"
                    % (board_info.board, board_info.firmware, expected_board, expected_fw)
                )
                raise RuntimeError(
                    f"Firmware mismatch: Detected {board_info.board} {board_info.firmware}"
                )

        # swolectl keeps a cold board's version announcement as it arrives, before the rest of the
        # handshake: one naming other firmware, or none readable, starts the record's deletion as
        # soon as the handshake ends, so no failure or cancellation of the handshake or of what
        # follows it can leave the record for a later warm link to the same board (see
        # _verify_link_firmware(), which then refuses the link). A matching one neither saves nor
        # deletes the record here. A handshake failure is still raised.
        try:
            await _finish_even_if_cancelled(_invoke_controller(self._controller.bring_up))
        finally:
            problem = self._contradicting_announcement_problem(expected_fw)
            if problem is not None:
                # Not waited for (see _refuse_detected_firmware()): the bring-up's disengage
                # comes next. _bring_up_finish() (or _verify_link_firmware()) refuses the link
                # after it, with the final reason.
                self._refuse_detected_firmware(problem)

    def _contradicting_announcement_problem(self, expected_fw: str) -> Optional[str]:
        """The firmware problem of a cold-start announcement on this link that names other
        firmware or no readable version, or None (no announcement, or a matching one)."""
        announcement = getattr(self._controller, "last_announcement", None)
        if announcement is None:
            return None
        announced = getattr(announcement, "firmware_version", None)
        if announced == expected_fw:
            return None
        if isinstance(announced, str) and announced:
            what = "announced firmware %s, expected %s" % (announced, expected_fw)
        else:
            what = "started cold without a readable firmware version"
        return "Motor firmware not verified: the board %s; %s" % (what, FIRMWARE_POWER_CYCLE_HINT)

    async def _bring_up_finish(self, publish_idle: bool = True, write_profile: bool = True) -> None:
        """Frame callbacks, arm-sensor queries, firmware check (the board's announcement, or the
        record of an earlier cold start on a warm link: see _verify_link_firmware()),
        minimum-weight profile (see _write_bring_up_profile()), telemetry loop.

        With publish_idle False the state is left to the caller, which publishes IDLE_WEIGHT_OFF
        only once the whole bring-up has succeeded. With write_profile False (the caller's
        disengage wasn't confirmed, so the weight may be on) no profile is written.

        An announced firmware mismatch raises RuntimeError, as before, and forgets the record.
        Otherwise the telemetry loop is always started (telemetry, the watchdog, the
        uncommanded-engage guard and WEIGHT OFF keep working); if the firmware isn't verified or
        the profile isn't written, the bridge is then left in FAULT with weight_enabled True and
        MotorFirmwareNotVerifiedError or BringUpProfileNotWrittenError is raised (the firmware
        first: only a power cycle clears it). If the latch read on again, or the latest disengage
        write was unconfirmed, before or after the profile write and a re-sent disengage wasn't
        confirmed, that DisengageNotConfirmedError is raised instead."""
        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")
        if (
            self._frame_callback_ctrl is not self._controller
            and hasattr(self._controller, "add_frame_callback")
            and callable(self._controller.add_frame_callback)
        ):
            # Once per controller: re-init on the same live controller must not add them again.
            self._controller.add_frame_callback(self._on_swolectl_frame)
            self._controller.add_frame_callback(
                functools.partial(self._on_profile_echo_frame, self._controller)
            )
            self._frame_callback_ctrl = self._controller
            self._timed_off_owed_until = 0.0  # a new link: nothing is on its way
        await self.poll_arm_sensors()

        announcement = getattr(self._controller, "last_announcement", None)
        self._refuse_announced_mismatch(announcement, expected_fw)
        firmware_problem = await self._verify_link_firmware(announcement, expected_fw)
        profile_error: Optional[Exception] = None
        redisengage_error: Optional[DisengageNotConfirmedError] = None
        if write_profile:
            # Also when the firmware isn't verified (a warm link with no usable record): the
            # disengage already went to that firmware, and the stale profile the board may hold
            # is what a handle button would engage. An announced mismatch was refused above.
            try:
                await self._write_bring_up_profile()
            except DisengageNotConfirmedError as exc:
                redisengage_error = exc
            except Exception as exc:
                profile_error = exc
        late = getattr(self._controller, "last_announcement", None)
        if late is not None and late is not announcement:
            # The board started cold (reset) after its announcement was read above, e.g. while
            # the profile was written, also when that first announcement matched: the newer
            # announcement decides, not the earlier one or the record of an earlier cold start.
            self._refuse_announced_mismatch(late, expected_fw)
            firmware_problem = await self._verify_link_firmware(late, expected_fw)
        failed = (
            firmware_problem is not None or profile_error is not None or redisengage_error is not None
        )
        if write_profile and not failed:
            # Only with the weight confirmed off: while it may be on, a feature left on is what
            # takes it off. So not in a bring-up that ends in FAULT either (possibly on), and never
            # to firmware that isn't verified: swolectl doesn't check a raw message for that. The
            # setting outlives the daemon and the port, so every bring-up that succeeds does it.
            await self._switch_timed_off_off(self._controller, self._timed_off_must_wait)
        if publish_idle and not failed:
            self.state = "IDLE_WEIGHT_OFF"
        self._ensure_hardware_loop()
        if not failed:
            return
        self.state = "FAULT"
        self.weight_enabled = True  # counts as possibly on (a stale profile, or not confirmed off)
        if redisengage_error is not None:
            logger.critical(
                "Motor bring-up: the latch read on again, or the latest disengage write was "
                "unconfirmed (before or after the minimum-weight profile), and the re-sent "
                "disengage was NOT confirmed (%s). Staying in FAULT; enables are refused.",
                redisengage_error,
            )
            if firmware_problem is not None:
                # The weight may be on: say that first, and keep the firmware reason (its
                # power-cycle hint) in the same error.
                raise DisengageNotConfirmedError(
                    "%s (and %s)" % (redisengage_error, firmware_problem)
                ) from redisengage_error
            raise redisengage_error
        if profile_error is not None:
            logger.critical(
                "Motor bring-up: minimum-weight profile NOT written (%s). Staying in FAULT; "
                "enables are refused. The next bring-up (Switch to Custom Mode, or the reconnect "
                "after a later link loss) tries again.",
                profile_error,
            )
            if firmware_problem is None:
                raise BringUpProfileNotWrittenError(
                    "Motor board did not take the bring-up's minimum-weight profile: %s"
                    % profile_error
                ) from profile_error
            raise MotorFirmwareNotVerifiedError(
                "%s (and the minimum-weight profile was not written: %s)"
                % (firmware_problem, profile_error)
            ) from profile_error
        raise MotorFirmwareNotVerifiedError(firmware_problem)

    def _refuse_announced_mismatch(self, announcement: Any, expected_fw: str) -> None:
        """Raise RuntimeError, in FAULT and with the record distrusted, if ``announcement`` names
        firmware other than ``expected_fw``: nothing is written to that firmware."""
        if announcement is None:
            return
        detected_fw = getattr(announcement, "firmware_version", None)
        if isinstance(detected_fw, str) and detected_fw and detected_fw != expected_fw:
            self.state = "FAULT"
            self._refuse_detected_firmware(
                "the board announced firmware %s, expected %s" % (detected_fw, expected_fw)
            )
            raise RuntimeError(
                f"Firmware mismatch: Detected {detected_fw} (expected {expected_fw})"
            )

    async def _verify_link_firmware(self, announcement: Any, expected_fw: str) -> Optional[str]:
        """Check the motor firmware on this link. Returns None if verified, else the reason, which
        tells the lifter to power-cycle the Tonal (fail closed).

        A board that starts cold announces its firmware (0x1000) when the port opens; a matching
        announcement (a mismatch was refused before this) verifies the link, and is kept in the
        firmware record (see _start_saving_firmware_record()). A board that was already running
        (a daemon restart, Stock -> Custom, a link reconnect without a board reset) streams telemetry
        without announcing, and swolectl offers no version query. Such a warm link is accepted
        only when the record exists, can be read and names expected_firmware. The record is kept
        across a hand-off to Stock: if the Stock app reflashed the board meanwhile, that isn't
        caught until the next cold start (power cycle). An announcement without a readable
        version is refused too, and deletes the record as one naming other firmware does: the
        board just started cold, so the record describes an earlier start, not the firmware now
        running, and a later warm link to it must not be accepted from it.
        """
        detected = getattr(announcement, "firmware_version", None)
        if isinstance(detected, str) and detected:
            self._set_firmware_status(FIRMWARE_VERIFIED_BY_ANNOUNCEMENT, detected, None)
            logger.info("Motor firmware %s verified from the board's version announcement", detected)
            self._firmware_record_distrusted = None  # the board runs the expected firmware again
            # Not waited for: the save runs after any deletion still running from an earlier
            # bring-up (see _chain_record_io()), so that can't remove it.
            self._start_saving_firmware_record(announcement)
            return None
        if announcement is not None:
            problem = (
                "Motor firmware not verified: the board's version announcement carried no "
                "readable firmware version; %s" % FIRMWARE_POWER_CYCLE_HINT
            )
            self._refuse_detected_firmware(problem)
            logger.critical("%s. Staying in FAULT; enables are refused.", problem)
            return problem
        try:
            if self._firmware_record_distrusted is not None:
                raise ValueError(
                    "the firmware record isn't trusted: %s" % self._firmware_record_distrusted
                )
            record = self._firmware_record()
            recorded = record["firmware_version"]
            if recorded != expected_fw:
                raise ValueError(
                    "the firmware record names %s, expected %s" % (recorded, expected_fw)
                )
        except ValueError as exc:
            problem = (
                "Motor firmware not verified: the board was already running, so it sent no "
                "version announcement, and %s; %s" % (exc, FIRMWARE_POWER_CYCLE_HINT)
            )
            self._set_firmware_status(FIRMWARE_VERIFIED_BY_NONE, None, problem)
            logger.critical("%s. Staying in FAULT; enables are refused.", problem)
            return problem
        self._set_firmware_status(FIRMWARE_VERIFIED_BY_LAST_COLD_START, recorded, None)
        logger.warning(
            "Motor firmware not announced on this link (the board was already running); "
            "accepting %s from the record of an earlier cold start (verified at %s)",
            recorded,
            record.get("verified_at"),
        )
        return None

    def _set_firmware_status(
        self, verified_by: str, version: Optional[str], problem: Optional[str]
    ) -> None:
        self._firmware_verified_by = verified_by
        self._firmware_version = version
        self._firmware_problem = problem

    def _chain_record_io(self, fn: Callable[[], Any]) -> "asyncio.Future":
        """Run the blocking record write ``fn`` in a worker thread once every write started
        before it has ended (so a save can't land before an earlier deletion, nor a deletion
        before an earlier save). Never awaited under _cmd_lock: a write runs to its end, and logs
        its outcome, even if the bring-up that started it is cancelled. Returns its future."""
        previous = self._record_io

        async def run() -> Any:
            if previous is not None and not previous.done():
                await asyncio.wait([previous])  # its outcome is its own (logged there)
            return await _in_daemon_thread(fn)

        future = asyncio.ensure_future(run())
        future.add_done_callback(_log_record_write_failure)
        self._record_io = future
        return future

    async def finish_record_writes(self, timeout: float = FIRMWARE_RECORD_SHUTDOWN_WAIT_SEC) -> bool:
        """Wait (at most ``timeout``) for the firmware-record writes still queued, for a daemon
        shutdown: a write still waiting its turn in the chain would otherwise be dropped when
        the event loop ends, and one in its thread abandoned when the process exits (see
        _in_daemon_thread()). Never called under _cmd_lock. Returns whether they all finished;
        if not, logs it as critical."""
        tail = self._record_io
        if tail is None or tail.done():
            return True
        done, _ = await asyncio.wait([tail], timeout=timeout)
        if tail in done:
            return True
        logger.critical(
            "Motor firmware record writes did not finish within %.1f s of shutdown (storage "
            "did not answer): the record may not reflect the last cold start; power-cycle the "
            "Tonal before the next daemon start if the board's firmware changed",
            timeout,
        )
        return False

    def _set_record_copy(self, value: Optional[Dict[str, Any]], problem: Optional[str]) -> None:
        self._record_known = True
        self._record_value = value
        self._record_problem = problem

    def _start_loading_firmware_record(self) -> None:
        """Start reading the firmware record into this process's copy, unless the copy is known
        or a read is already running; never waits for it. Every bring-up calls this before it
        takes _cmd_lock (initialize(), _try_reconnect()), so the read runs alongside the
        handshake and the disengage, which never wait on storage (on a warm restart with the
        weight on, that disengage is the bring-up's first write). Its firmware check then only
        looks at the copy (see _firmware_record()): a read that hasn't ended by then fails that
        bring-up closed, and once it ends it fills in the copy (unless a write was started
        meanwhile) for the next bring-up. A read that storage failed (see _RecordStorageError)
        is started again here."""
        if self._record_known:
            return
        read = self._record_read
        if read is not None and read.done():
            self._note_record_read(read)  # in case its done callback hasn't run yet
            if self._record_known:
                return
        if read is None or read.done():
            self._start_record_read()

    def _start_record_read(self) -> "asyncio.Future":
        read = asyncio.ensure_future(_in_daemon_thread(self._read_firmware_record))
        read.add_done_callback(self._note_record_read)
        self._record_read = read
        return read

    def _firmware_record(self) -> Dict[str, Any]:
        """The firmware record, for a warm link: this process's copy, so only the first read in
        a process that gets an answer touches storage (see _start_loading_firmware_record()).
        Never waits: the caller holds _cmd_lock. Raises ValueError saying why there is no usable
        record, a read that hasn't ended or that storage failed included (the next bring-up
        uses the read once it has ended, or reads again)."""
        if self._record_known:
            if self._record_value is None:
                raise ValueError(self._record_problem or "there is no usable firmware record")
            return self._record_value
        read = self._record_read
        if read is None:
            self._start_record_read()  # for the next bring-up
            raise ValueError("the firmware record has not been read yet")
        if not read.done():
            raise ValueError(
                "the firmware record was not read in time (storage had not answered by the "
                "firmware check; Switch to Custom Mode checks again once it has been read)"
            )
        if read.cancelled():
            raise ValueError("the firmware record read was cancelled")
        exc = read.exception()
        if isinstance(exc, ValueError):
            raise ValueError(str(exc))
        if exc is not None:
            raise ValueError("the firmware record can't be read (%s)" % exc)
        return read.result()

    def _note_record_read(self, read: "asyncio.Future") -> None:
        """Fill in the record copy from a finished read, unless a write was started meanwhile
        (that write set the copy already). A read that storage failed leaves no copy, so the
        next bring-up reads again."""
        if read.cancelled():
            return
        exc = read.exception()  # retrieved even when unused, so it isn't logged as unhandled
        if self._record_known:
            return
        if exc is None:
            self._set_record_copy(read.result(), None)
        elif isinstance(exc, ValueError) and not isinstance(exc, _RecordStorageError):
            self._set_record_copy(None, str(exc))

    def _refuse_detected_firmware(self, problem: str) -> "Optional[asyncio.Future]":
        """The board reported firmware (or a board) other than the one expected, or started cold
        without a readable version. Report it, distrust the firmware record at once, and start
        deleting it in a worker thread: it describes an earlier cold start, so a later warm link
        to this board must not be accepted from it. Returns the deletion's future (None without
        a record path).

        Not waited for by the bring-up that refuses the link: a reconnect holds _cmd_lock while
        its link is still marked lost, so WEIGHT OFF waits for that lock and must not wait on
        this deletion too. The deletion completes, and logs its outcome, even if the bring-up is
        cancelled. Nothing waits for it under the lock: a fresh record that a later matching
        cold announcement saves is written after it (see _chain_record_io()).

        On hardware only the cold-start announcement gets here (from _bring_up_handshake() as
        soon as swolectl's handshake ends, and again from _bring_up_finish(),
        _verify_link_firmware() or _write_bring_up_profile(), which set the final reason): the board-info check in
        _bring_up_handshake() needs a controller get_board_info(), which swolectl's Controller
        doesn't have."""
        self._set_firmware_status(FIRMWARE_VERIFIED_BY_NONE, None, problem)
        # Until this daemon sees a matching cold announcement, no warm link is accepted from the
        # record (see _verify_link_firmware()), whether or not the deletion completes: set
        # before anything is awaited, so a cancelled bring-up can't skip it.
        self._firmware_record_distrusted = "a later cold start of the board didn't confirm it"
        path = self._firmware_record_path
        if path is None:
            self._set_record_copy(None, _NO_RECORD_PATH)
            return None
        self._set_record_copy(None, "it was deleted: a later cold start didn't confirm it")
        pending = self._record_io
        if pending is not None and not pending.done() and pending is self._record_deletion:
            return pending  # the last queued write already deletes it

        def delete_record() -> Optional[BaseException]:
            # Logged here, so a failure is reported even if the bring-up is cancelled meanwhile.
            try:
                sync_error = _remove_file_if_present(path)
            except FileNotFoundError:
                return None  # e.g. already deleted earlier in this bring-up
            except Exception as exc:
                # A restart wouldn't know the record is distrusted: overwrite it in place with a
                # body _read_firmware_record() refuses, so a restart on a warm board fails closed.
                try:
                    _invalidate_file_in_place(path, {"invalid": "distrusted: %s" % problem})
                except FileNotFoundError:
                    return None  # gone meanwhile
                except Exception as overwrite_exc:
                    logger.critical(
                        "Could not delete the motor firmware record %s after %s (%s), nor "
                        "overwrite it as invalid (%s): it isn't trusted until a power cycle "
                        "verifies the board; delete it by hand before restarting the daemon "
                        "without a power cycle",
                        path,
                        problem,
                        exc,
                        overwrite_exc,
                    )
                    return OSError(
                        "%s; overwriting it as invalid failed too: %s" % (exc, overwrite_exc)
                    )
                logger.critical(
                    "Could not delete the motor firmware record %s after %s (%s); overwrote it "
                    "in place as invalid instead, so no warm link is accepted from it until a "
                    "power cycle verifies the board",
                    path,
                    problem,
                    exc,
                )
                return None
            if sync_error is not None:
                logger.critical(
                    "Motor firmware record %s deleted after %s, but the deletion could not be "
                    "synced to storage (%s): if the Tonal loses power before it is written out, "
                    "the record may come back; check it is gone after a power loss",
                    path,
                    problem,
                    sync_error,
                )
            else:
                logger.warning("Motor firmware record %s deleted: %s", path, problem)
            return None

        def note_failed_delete(future: "asyncio.Future") -> None:
            if future.cancelled() or future.exception() is not None:
                return
            if future is not self._record_io or self._firmware_record_distrusted is None:
                return  # superseded: a later write, e.g. a cold start that verified the board
            if future.result() is not None:
                self._firmware_record_distrusted = (
                    "a later cold start of the board didn't confirm it, and it couldn't be "
                    "deleted (%s)" % future.result()
                )

        deletion = self._chain_record_io(delete_record)
        deletion.add_done_callback(note_failed_delete)
        self._record_deletion = deletion
        return deletion

    def firmware_status(self) -> dict:
        """How the firmware on the current motor link was verified, for /health and calibration
        status: "announcement" (this link's cold-start announcement), "last_cold_start" (a warm
        link checked against the record of an earlier cold start) or "none". With no live hardware
        link (mock, Stock mode, link lost) it is "none"."""
        live = (
            not self.mock_mode
            and self._controller is not None
            and not self._link_lost
            and self.state != "STOCK_MODE"
        )
        if not live:
            return {
                "firmware_verified_by": FIRMWARE_VERIFIED_BY_NONE,
                "firmware_version": None,
                "firmware_problem": None,
            }
        return {
            "firmware_verified_by": self._firmware_verified_by,
            "firmware_version": self._firmware_version,
            "firmware_problem": self._firmware_problem,
        }

    def _read_firmware_record(self) -> dict:
        """The kept firmware record (blocking: run it in a worker thread). Raises ValueError
        saying why there is none that can be used."""
        path = self._firmware_record_path
        if path is None:
            raise ValueError(_NO_RECORD_PATH)
        try:
            text = path.read_text(encoding="utf-8")
        except FileNotFoundError:
            raise ValueError("there is no record of an earlier cold start") from None
        except OSError as exc:
            raise _RecordStorageError(
                "the firmware record %s can't be read (%s)" % (path, exc)
            ) from exc
        except ValueError as exc:  # not UTF-8
            raise ValueError("the firmware record %s can't be read (%s)" % (path, exc)) from exc
        try:
            raw = json.loads(text)
        except ValueError as exc:
            raise ValueError("the firmware record %s can't be read (%s)" % (path, exc)) from exc
        if isinstance(raw, dict) and "invalid" in raw:
            # Overwritten as invalid when it couldn't be deleted (see _refuse_detected_firmware()).
            raise ValueError("the firmware record %s was invalidated (%s)" % (path, raw["invalid"]))
        version = raw.get("firmware_version") if isinstance(raw, dict) else None
        if not isinstance(version, str) or not version:
            raise ValueError("the firmware record %s is malformed" % path)
        return raw

    def _start_saving_firmware_record(self, announcement: Any) -> None:
        """Keep a verified cold-start announcement for later warm links: its firmware version and
        whatever else it identifies (part number, serial number, build date, revision). Only
        called for an announcement that matched expected_firmware. The copy this process keeps
        (see _firmware_record()) takes it at once; the file is written in a worker after any
        earlier record write (see _chain_record_io()), not waited for. A failed save is logged,
        not raised: this link is verified, and so are this process's later warm links to the
        board; a warm link after a restart would then ask for a power cycle."""
        path = self._firmware_record_path
        record: Dict[str, Any] = {
            "firmware_version": announcement.firmware_version,
            "verified_at": time.time(),
        }
        for field in ("part_number", "serial_number", "build_date", "revision"):
            value = getattr(announcement, field, None)
            if isinstance(value, str) and value:
                record[field] = value
        if path is None:
            self._set_record_copy(None, _NO_RECORD_PATH)  # nothing is kept, so no copy either
            return
        pending = self._record_save
        if (
            pending is not None
            and pending is self._record_io
            and not self._record_save_started.is_set()
            and _same_observation(self._record_save_value, record)
        ):
            # A re-init on the same controller sees the same announcement again: the save still
            # queued, with no write after it, keeps it. (One that has started may yet fail: a
            # fresh save is queued after it.)
            self._set_record_copy(self._record_save_value, None)
            return
        self._set_record_copy(record, None)
        started = threading.Event()

        def save_record() -> None:
            started.set()
            try:
                _write_json_atomically(path, record)
            except Exception as exc:
                logger.warning(
                    "Could not save the motor firmware record to %s (%s): a warm restart will "
                    "ask for a power cycle",
                    path,
                    exc,
                )

        self._record_save = self._chain_record_io(save_record)
        self._record_save_value = record
        self._record_save_started = started

    async def _write_bring_up_profile(self) -> bool:
        """Write a standard profile at the configured minimum weight, and report it as the target.
        Returns whether it was written (False: mock, no controller, read-only, a controller
        that takes no profile, or a board that has announced other firmware by this check just
        before the write, e.g. after a reset during the re-sent disengage: refused here). One
        announced after this check, while the write goes out, is refused by the bring-up's
        check before the link is reported ready, after the minimum was sent.

        The board keeps the last profile it was sent (by a daemon that crashed or was restarted,
        or by the Stock app) and a handle button it handles in firmware engages with it until the
        uncommanded-engage guard disengages it (UNCOMMANDED_LATCH_GRACE_SEC at the earliest). The
        daemon's own enable writes its target first only when swolectl has no profile on record
        (configured_profile None), which doesn't cover such a press. So every bring-up writes the
        minimum, the weight the daemon reports at startup, once the weight is off.

        Caller holds _cmd_lock; the board confirmed the weight off, or its latch read off and no
        disengage was needed. The profile is not written while the latest latch sample reads on,
        or while the shared record doesn't confirm the latest disengage write (e.g. a WEIGHT OFF
        past the lock failed): if it reads on again (e.g. a handle press during the bring-up's
        arm-sensor queries) or the latest write is unconfirmed, the disengage is sent again and
        the board must confirm it first; a disengage write failure seen by then raises
        DisengageNotConfirmedError, as does an unconfirmed re-send. The latch is known only from
        samples, as for every load change (see _check_disengaged_for_load()), and swolectl has no
        write that applies only while the board is off: a press after the last sample can engage
        the board before the write lands.
        The write then changes that engaged load to the configured minimum, which is no more
        than any load the daemon itself sends (only a profile left by another writer, e.g. Stock,
        below a raised minimum, is raised by it). Once the write has returned, the latch is
        checked again the same way: a press that a sample shows by then is disengaged and must be
        confirmed before the caller releases the lock (else DisengageNotConfirmedError). A press
        after that last check is left, as on main, to a WEIGHT OFF waiting for the lock and to
        the uncommanded-engage guard. On a read-only link (allow_motor_commands False) swolectl refuses the write, as it
        refuses the daemon's enables there, so it is skipped and logged.
        """
        ctrl = self._controller
        if self.mock_mode or ctrl is None:
            return False
        if not self._motor_commands_allowed():
            logger.warning(
                "Read-only: no minimum-weight profile written at bring-up; the board keeps the "
                "profile it holds"
            )
            return False
        configure = getattr(ctrl, "configure_resistance", None)
        set_profile = getattr(ctrl, "set_profile", None)
        if not callable(configure) and not callable(set_profile):
            logger.warning(
                "Motor controller %s takes no resistance profile: none written at bring-up",
                type(ctrl).__name__,
            )
            return False
        await self._disengage_if_latched_on("before the minimum-weight profile")
        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")
        detected_fw = getattr(getattr(ctrl, "last_announcement", None), "firmware_version", None)
        if isinstance(detected_fw, str) and detected_fw and detected_fw != expected_fw:
            # The board announced other firmware after the caller's firmware check (it reset,
            # e.g. during the re-sent disengage above): nothing is written to it, and it is
            # refused here for every caller (the record distrusted and deleted); a bring-up then
            # also raises for it (see _bring_up_finish()).
            logger.warning(
                "Motor board announced firmware %s (expected %s) before the minimum-weight "
                "profile: none written",
                detected_fw,
                expected_fw,
            )
            self._refuse_detected_firmware(
                "the board announced firmware %s, expected %s" % (detected_fw, expected_fw)
            )
            return False
        await self._send_minimum_profile_unlocked(ctrl)
        # A press the firmware handles can land while the write goes out (the check above reads
        # the newest sample before it): turn that off too before the caller releases the lock,
        # instead of leaving it to a queued WEIGHT OFF or the uncommanded-engage guard.
        await self._disengage_if_latched_on("after the minimum-weight profile")
        return True

    async def _send_minimum_profile_unlocked(self, ctrl: Any) -> float:
        """Write the configured minimum to ``ctrl`` as the "standard" profile set_weight sends,
        and make it the target the daemon reports (caller holds _cmd_lock and has checked that
        ``ctrl`` takes a profile: configure_resistance or set_profile). Returns the weight
        written. Raises what the write raises, with the target left as it was; a cancelled caller
        still waits for the write to return (the CancelledError follows). For a bring-up
        (_write_bring_up_profile()) and a mode switch's opening disengage
        (_write_switch_minimum_profile())."""
        configure = getattr(ctrl, "configure_resistance", None)
        set_profile = getattr(ctrl, "set_profile", None)
        # The minimum to one decimal, rounded up so it never falls below a configured minimum
        # with more decimals (swolectl and set_weight refuse a weight under it).
        weight_lb = math.ceil(float(self.min_weight) * 10 - 1e-9) / 10.0
        # Not _set_target_weight_unlocked(): a reconnect runs this before it clears _link_lost,
        # which that refuses. The profile is the one set_weight sends for "standard".
        full_profile = True
        if callable(configure):
            try:
                from swolectl.messages import ResistanceMode, ResistanceProfile
            except ImportError:
                # As set_weight does: a controller without swolectl's messages takes the weight.
                self._note_profile_sent(weight_lb)
                await _finish_even_if_cancelled(_invoke_controller(configure, weight_lb))
                full_profile = False  # a weight only, no mode: the board's profile stays
            else:
                profile = ResistanceProfile.for_mode(weight_lb, ResistanceMode.BASIC)
                self._note_profile_sent(profile)
                await _finish_even_if_cancelled(_invoke_controller(configure, profile))
        else:
            self._note_profile_sent(None)
            await _finish_even_if_cancelled(
                _invoke_controller(set_profile, weight_lb=weight_lb, mode="standard", modifier_pct=0)
            )
        self.target_weight_lb = weight_lb
        self.profile_mode = "standard"
        self.modifier_pct = 0
        if full_profile:
            # A full standard profile replaces any experimental one an earlier revert still
            # owed (as any supported profile written in full does, see
            # _set_target_weight_unlocked()). A weight alone doesn't, so the revert stays owed.
            self._pending_experimental_revert = False
        return weight_lb

    async def _write_switch_minimum_profile(self, ctrl: Any) -> None:
        """Right after a mode switch's opening disengage write (disengage_and_confirm() with
        minimum_profile, caller holds _cmd_lock): write the minimum-weight profile, so that a
        handle press the board's firmware latches on by itself anywhere in the switch window
        engages at the minimum, not at the lifter's weight the board still holds.

        Build 18 on a Tonal V1 (12-18, tonal-dsx.146): during a Switch to Custom with 15 lb on, a
        press the daemon didn't answer latched the board on at 15 lb for ~0.5 s. The switch
        used to write its minimum only at the bring-up, seconds later (and not at all on a
        Switch to Stock). Every refused press is answered with a disengage now; this is the
        second layer, for a press nothing answers in time (e.g. one the board relays late).

        Written without waiting for the board to confirm the disengage: the latch may still read
        on, but a profile write only changes the load, to the minimum, which is no more than any
        load the daemon sends (as for the bring-up's write, see _write_bring_up_profile()), and
        the disengage already went out before it. Like the bring-up's write it becomes the
        target the daemon reports (target_weight_lb, standard, no modifier), so the record
        matches the board: after a switch that ends before its bring-up (a refused Switch to
        Stock, say) the next engage, including a handle press, is at the minimum and reported
        so. The Stock app sends its own profile for its moves, and the port is released only
        after the switch's later confirmations, so at a handoff the board holds the minimum,
        not the last Custom weight.

        Best effort: skipped (and logged) on a read-only link, a lost or replaced link, a
        controller that takes no profile, or a board that has announced other firmware (the
        bring-up deals with that). A failed write is logged CRITICAL and the switch goes on, as
        before this layer (the disengage confirmation follows; a switch to Custom's bring-up
        writes the minimum again). If it is cancelled, the bridge stays in FAULT with the weight
        counted possibly on, as for a cancelled disengage."""
        if not self._motor_commands_allowed():
            logger.info("Mode switch: read-only motor link, no minimum-weight profile written")
            return
        if ctrl is None or self._link_lost or self._controller is not ctrl:
            return
        if not callable(getattr(ctrl, "configure_resistance", None)) and not callable(
            getattr(ctrl, "set_profile", None)
        ):
            logger.warning(
                "Motor controller %s takes no resistance profile: no minimum written at the "
                "switch start",
                type(ctrl).__name__,
            )
            return
        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")
        detected_fw = getattr(getattr(ctrl, "last_announcement", None), "firmware_version", None)
        if isinstance(detected_fw, str) and detected_fw and detected_fw != expected_fw:
            logger.warning(
                "Mode switch: the motor board announced firmware %s (expected %s): no "
                "minimum-weight profile written at the switch start",
                detected_fw,
                expected_fw,
            )
            return
        try:
            weight_lb = await self._send_minimum_profile_unlocked(ctrl)
        except asyncio.CancelledError:
            if self._controller is ctrl:
                self.state = "FAULT"
                self.weight_enabled = True
            raise
        except Exception as exc:
            logger.critical(
                "Mode switch: the minimum-weight profile could not be written after the "
                "disengage (%s); a press the board's firmware latches during the switch engages "
                "at the profile it still holds",
                exc,
            )
            return
        logger.info(
            "Mode switch: minimum-weight profile %.1f lb written after the disengage", weight_lb
        )

    async def _disengage_if_latched_on(self, when: str) -> None:
        """If the newest latch sample reads on (e.g. a handle button the firmware handles), or
        the shared record doesn't confirm the latest disengage write (see below), disengage and
        wait for the board to confirm it, for _write_bring_up_profile() (caller holds _cmd_lock). Raises DisengageNotConfirmedError if the disengage isn't confirmed or
        the latch still reads on after it.

        Like a bring-up that starts with the weight possibly on, it bumps _off_epoch, before the
        disengage and again once the board's confirmation has ended, so an enable (or a button
        press read as one: the weight is still recorded off) asked for before or during it is
        refused once it gets the lock, even when the caller started with the weight known off (an
        idle re-init, whose own disengage bumps nothing). One asked for after it is not. If it is
        cancelled before the board confirms the disengage, the bridge stays in FAULT with the
        weight counted as possibly on: the latch read on, or the latest disengage write was
        unconfirmed, and nothing has confirmed it off since.
        A WEIGHT OFF that returns during the caller's cleanup clears weight_enabled, but the
        caller's cancel handler checks _disengage_unconfirmed_since() after it: the weight counts
        as possibly on again unless the latest disengage write, from any writer, is confirmed by a
        sample the board provably sent after it that reads the latch off (#240's standard).

        The latch reading off is not enough on its own: the shared disengage record must also
        confirm the latest disengage write (see _latest_disengage_write_confirmed()). A WEIGHT OFF
        sent past the lock during the bring-up (e.g. during its arm-sensor queries) that failed,
        is still in flight, or has no sample after it yet leaves the weight unconfirmed off: the
        bring-up's disengage is sent again and the board must confirm it first, as for a latch
        that reads on, and a disengage write failure seen by then raises. A write still in flight
        once the re-send is confirmed doesn't hold up the profile: the board confirmed off after
        the re-send. That WEIGHT OFF's own failure still faults the bring-up
        (_end_bring_up_offs()); its path is not changed or delayed here."""
        engaged = self._hardware_reports_engaged()
        if not engaged and self._latest_disengage_write_confirmed():
            return
        if engaged:
            logger.warning(
                "Motor board latched on after the bring-up confirmed it off (e.g. a handle "
                "button the firmware handles): disengaging again %s",
                when,
            )
        else:
            logger.warning(
                "The latest disengage write is not confirmed (a WEIGHT OFF during the bring-up "
                "failed, or no sample has confirmed it yet): disengaging again %s",
                when,
            )
        self._off_epoch += 1
        try:
            await self._send_disengage_after_reconnect()
        except asyncio.CancelledError:
            self.state = "FAULT"
            self.weight_enabled = True
            raise
        except Exception as exc:
            raise DisengageNotConfirmedError(
                "Motor board latched on again, or the latest disengage write was unconfirmed, "
                "during the bring-up (%s) and the re-sent disengage was not confirmed: %s"
                % (when, exc)
            ) from exc
        finally:
            self._off_epoch += 1  # also refuse what was asked for during the confirmation
        if self._hardware_reports_engaged():
            raise DisengageNotConfirmedError(
                "Motor board latched on again during the bring-up (%s) and its latch still reads "
                "on after the disengage: it may be engaged" % when
            )
        if self._off_write_failed:
            # A disengage write (e.g. a WEIGHT OFF past the lock) failed after this one was
            # confirmed: nothing has confirmed the weight off since.
            raise DisengageNotConfirmedError(
                "A disengage write failed during the bring-up (%s) after the board confirmed the "
                "weight off: it may be engaged" % when
            )

    async def poll_arm_sensors(self) -> None:
        """Query router component 9 (0x1005 / 0x1026) and component 1 so static arm height/rotation/angle sensors report immediately."""
        if self.mock_mode or self._controller is None:
            return
        if hasattr(self._controller, "send_raw") and callable(self._controller.send_raw):
            send_raw = self._controller.send_raw

            async def send(*args: Any, **kwargs: Any) -> None:
                # Each write runs in a worker thread. If the caller (a bring-up holding
                # _cmd_lock) is cancelled, wait for the write in flight to return, then stop:
                # CancelledError ends the sequence, so no further query is sent.
                await _finish_even_if_cancelled(_invoke_controller(send_raw, *args, **kwargs))

            try:
                msg_1005 = bytes.fromhex("a5 3a 00 00 66 00 01 00 02 00 01 00")
                await send(0x0000, b"", destination=1)
                await send(0x1005, msg_1005, destination=9)
                await send(0x0001, b"", destination=1)
                await asyncio.sleep(0.05)
                await send(0x0001, b"", destination=1)
                await asyncio.sleep(0.05)
                await send(0x0002, b"", destination=1)
                await send(0x0002, b"", destination=1)
                await send(0x1026, struct.pack("<H", 9), destination=9)
                await send(0x1026, struct.pack("<H", 2), destination=2)
                # Enable automatic Smart Handle / Bar discovery & link on nRF52 Bobble hub (router src=2 & dest=9)
                for ble_dest in (2, 9):
                    await send(MSG_BLE_CONTROL, bytes([1, 1, 1, 1, 1, 1]), destination=ble_dest)
            except Exception as exc:
                logger.debug("Arm sensor query skipped: %s", exc)

    def update_heartbeat(self) -> None:
        """Refresh watchdog heartbeat timestamp (monotonic clock, immune to NTP jumps)."""
        now = time.monotonic()
        self.last_heartbeat = now
        self.last_interaction = now

    async def _set_target_weight_unlocked(
        self, weight_lb: float, profile: str = "standard", modifier_pct: int = 0
    ) -> None:
        if self._link_lost and not self.mock_mode:
            # ValueError so the WebSocket/REST handlers report it instead of dropping the client.
            raise ValueError("Cannot change resistance: motor board link lost (reconnecting)")
        if profile not in VALID_PROFILES:
            raise ValueError(f"Unsupported resistance profile: {profile}")
        if profile in EXPERIMENTAL_PROFILES and not self.experimental_modes_enabled:
            raise ValueError(
                f"Experimental resistance mode '{profile}' is disabled; opt in from Admin & System settings first"
            )
        if modifier_pct < 0 or modifier_pct > 100:
            raise ValueError(f"Modifier percentage out of bounds: {modifier_pct}")
        if not math.isfinite(weight_lb):
            raise ValueError(f"Non-finite resistance requested: {weight_lb}")

        weight_mode, assist = profile_parts(profile)
        if (
            assist is not None
            and self._controller
            and not self.mock_mode
            and not callable(getattr(self._controller, "configure_resistance", None))
        ):
            # Only swolectl's configure_resistance profile carries the assist; any other controller
            # (a mode-name set_profile one, or one with neither) would not get the assist.
            raise ValueError(f"Unsupported resistance profile: {profile}")
        effective_mod = (
            min(60, modifier_pct)
            if (weight_mode in ("eccentric", "smart_flex") or profile in EXPERIMENTAL_PROFILES)
            else modifier_pct
        )
        multiplier = 1.0 + (
            effective_mod / 100.0 if profile in MODIFIER_PROFILES else 0.0
        )
        total_load = weight_lb * multiplier
        if not math.isfinite(total_load) or total_load > self.max_weight or weight_lb < self.min_weight:
            raise ValueError(
                f"Requested resistance {total_load:.1f}lb exceeds safety bounds "
                f"({self.min_weight}-{self.max_weight}lb)"
            )
        # The same cap on the profile swolectl will build (0.1 lb steps), so the daemon refuses
        # here, before any state changes, rather than swolectl's SafetyPolicy refusing the write.
        peak_lb = _profile_peak_lb(weight_lb, profile, effective_mod)
        if peak_lb > self.max_weight:
            raise ValueError(
                f"Requested resistance {peak_lb:.1f}lb (in the motor's 0.1 lb steps) exceeds "
                f"safety bounds ({self.min_weight}-{self.max_weight}lb)"
            )

        previous_state = (self.target_weight_lb, self.profile_mode, self.modifier_pct)
        self.target_weight_lb = round(float(weight_lb), 1)
        self.profile_mode = profile
        self.modifier_pct = int(effective_mod if profile in MODIFIER_PROFILES else modifier_pct)
        self.last_interaction = time.monotonic()

        written = self.mock_mode
        if self._controller and not self.mock_mode:
            try:
                if hasattr(self._controller, "configure_resistance") and callable(
                    self._controller.configure_resistance
                ):
                    try:
                        from swolectl.messages import ResistanceMode, ResistanceProfile

                        mode_map = {
                            "standard": ResistanceMode.BASIC,
                            "eccentric": ResistanceMode.ECCENTRIC,
                            "chains": ResistanceMode.CHAINS,
                            "spotter": ResistanceMode.SPOTTER,
                            "burnout": ResistanceMode.DROP_SET,
                            "smart_flex": ResistanceMode.SMART_FLEX,
                            "bell_eccentric": ResistanceMode.BELL_ECCENTRIC,
                            "reverse_chains_eccentric": ResistanceMode.REVERSE_CHAINS_ECCENTRIC,
                            "chains_eccentric": ResistanceMode.CHAINS_ECCENTRIC,
                            "quadratic_eccentric": ResistanceMode.QUADRATIC_ECCENTRIC,
                            "perturbation": ResistanceMode.PERTURBATION,
                            "reverse_chains": ResistanceMode.REVERSE_CHAINS,
                            "eccentric_reduction": ResistanceMode.ECCENTRIC_REDUCTION,
                        }
                        sw_mode = mode_map.get(weight_mode, ResistanceMode.BASIC)
                        intensity = float(self.modifier_pct)
                        if sw_mode is not ResistanceMode.CHAINS:
                            intensity = min(60.0, intensity)
                        # assist only for a combined mode, so a single mode's call is as before.
                        assist_kwargs = {} if assist is None else {"assist": mode_map[assist]}
                        profile_obj = ResistanceProfile.for_mode(
                            self.target_weight_lb,
                            sw_mode,
                            intensity_percent=intensity,
                            allow_experimental=self.experimental_modes_enabled,
                            **assist_kwargs,
                        )
                        self._note_profile_sent(profile_obj)
                        await _finish_even_if_cancelled(
                            _invoke_controller(self._controller.configure_resistance, profile_obj)
                        )
                        written = True
                    except ImportError:
                        if assist is not None:  # never half a combined mode
                            raise ValueError(f"Unsupported resistance profile: {profile}") from None
                        # A weight only, no mode: it doesn't replace the board's profile.
                        self._note_profile_sent(self.target_weight_lb)
                        await _finish_even_if_cancelled(
                            _invoke_controller(
                                self._controller.configure_resistance, self.target_weight_lb
                            )
                        )
                elif hasattr(self._controller, "set_profile") and callable(self._controller.set_profile):
                    self._note_profile_sent(None)
                    await _finish_even_if_cancelled(
                        _invoke_controller(
                            self._controller.set_profile,
                            weight_lb=self.target_weight_lb,
                            mode=self.profile_mode,
                            modifier_pct=self.modifier_pct,
                        )
                    )
                    written = True
            except Exception:
                self.target_weight_lb, self.profile_mode, self.modifier_pct = previous_state
                raise
        if written:
            # The motor now holds the profile just chosen (mock: models it). With experimental
            # modes off that is a supported one (experimental profiles are refused above), so a
            # pending revert to standard is done: the next enable must not overwrite it.
            self._pending_experimental_revert = False

    def _check_disengaged_for_load(self) -> None:
        """Raise MotorLoadRefused unless a ``require_disengaged`` load may go to the motor now."""
        if self._link_lost:
            raise MotorLoadRefused("LINK_LOST", "Refused: motor board link lost (reconnecting)")
        if self.state == "SLEEPING" or self._waking:
            # Not now, as in Stock mode: owed until the motor is awake.
            raise MotorLoadRefused("ENGAGED", "Refused: the motor is asleep")
        if self.weight_enabled or self._hardware_reports_engaged():
            raise MotorLoadRefused("ENGAGED", "Refused: weight is engaged")
        if not self.mock_mode and self._controller is None:
            # No controller to write to: a set_weight would change only the daemon's own state, and
            # its load_applied would say it reached the motor. Stock mode owns the motor after its
            # handoff released the port: not now, owed until Custom mode is back. Otherwise the
            # link never came up (or is being brought up again): nothing is known of the motor.
            if self.state == "STOCK_MODE":
                raise MotorLoadRefused("ENGAGED", "Refused: Stock mode owns the motor")
            raise MotorLoadRefused("LINK_LOST", "Refused: no motor board link")

    def _hardware_reports_engaged(self) -> bool:
        """The motor board's own enable latch (device_enabled) is on.

        It can be on while ``weight_enabled`` is False: the board engages by itself on a handle
        button it handles in firmware, until _check_uncommanded_engage disengages it after its
        grace period. A flagged load must not land on the motor in that window either.
        """
        if self.mock_mode or self._controller is None:
            return False
        telemetry = getattr(self._controller, "telemetry", None)
        return bool(getattr(telemetry, "device_enabled", False))

    async def set_target_weight(
        self,
        weight_lb: float,
        profile: str = "standard",
        modifier_pct: int = 0,
        require_disengaged: bool = False,
    ) -> None:
        """Validate safety bounds and configure target resistance profile.

        With ``require_disengaged`` the change is refused (MotorLoadRefused) if the weight is
        engaged or the motor board link is lost when it runs under the command lock, so an app
        load queued behind an enable can never change the lift in hand. Without it (the lifter's
        own adjustments) it behaves as before.

        While the motor firmware on the live link isn't verified, every change (weight, mode or
        modifier) is refused with ValueError (see _check_firmware_verified_for_load()), before the
        ``require_disengaged`` check: that refusal is coded, so its load would be owed and re-sent.
        A change sent during a bring-up waits for its firmware check (under the command lock)
        instead of being refused by the bring-up's "not checked yet". A ``require_disengaged``
        one is still refused at once if the weight counts as on: /ws handles a connection's
        messages one at a time, so a load waiting on the lock would hold up that client's WEIGHT
        OFF.
        """
        if not self._bring_up_active:
            self._check_firmware_verified_for_load()
        if require_disengaged:  # refuse now, don't queue behind a reconnect
            self._check_disengaged_for_load()
        if self._link_lost and not self.mock_mode:  # refuse now, don't queue behind a reconnect
            raise ValueError("Cannot change resistance: motor board link lost (reconnecting)")
        self._check_awake_for_load()
        async with self._cmd_lock:
            self._check_awake_for_load()
            self._check_firmware_verified_for_load()
            if require_disengaged:
                self._check_disengaged_for_load()
            await self._set_target_weight_unlocked(weight_lb, profile, modifier_pct)

    def _check_awake_for_load(self) -> None:
        """Raise ValueError for a load in Deep sleep. Storing it instead would acknowledge a weight
        that the wake's bring-up then replaces with the minimum, as every bring-up does."""
        if self.state == "SLEEPING":
            raise ValueError("Cannot change resistance: Tonal is asleep; tap its screen")

    def _check_firmware_verified_for_load(self) -> None:
        """Raise ValueError while the motor firmware on the live link isn't verified (/health
        firmware_problem: see _verify_link_firmware(); set from the start of every bring-up, so a
        bring-up that fails before its check leaves it set too). The bring-up wrote the minimum
        to that board, and no load may replace it there: a handle button the firmware handles
        would engage it. WEIGHT OFF, telemetry and the bring-up's own write are not affected.
        Checked again under _cmd_lock.

        ValueError, not MotorLoadRefused: its reply has no code, so no client owes the load or
        re-sends it (a coded refusal, ENGAGED or LINK_LOST, is re-sent once the weight is off or
        the link is back; this one clears only with a power cycle or a passing bring-up). The
        kiosk shows the message; the web UI shows no code-less error, except that a step load
        it owed and re-sent is then reported not loaded (never re-sent)."""
        problem = self.firmware_status()["firmware_problem"]
        if problem is None:
            return
        if FIRMWARE_POWER_CYCLE_HINT not in problem:
            problem = "%s; %s" % (problem, FIRMWARE_POWER_CYCLE_HINT)
        raise ValueError("Cannot change resistance: %s" % problem)

    def _latest_disengage_write_confirmed(self) -> bool:
        """The board-side half of _board_disengage_confirmed(), read from the one record all
        disengage writers update (see _write_disengage()): no write in flight, none failed since
        the last one returned, no write whose caller was cancelled still running on this
        controller, and the newest sample reads the latch off and was provably sent by the board
        after the latest write's completion (the boundary, a receive-stream mark: see _RxOrder).
        One snapshot of the sample decides."""
        if (
            self._off_writes_in_flight
            or self._off_write_failed
            or self._off_writes_running_on(self._controller)
        ):
            return False
        sample = getattr(self._controller, "telemetry", None)
        if getattr(sample, "device_enabled", None) is not False:
            return False
        boundary = self._off_write_boundary
        if boundary is None:
            return True  # no write on record: the latch reading is all there is
        # Not merely a newer object: a frame the board sent before the write can be decoded
        # after it returned (it waited in the receive buffer). Only one provably sent after the
        # write's return counts (see _RxOrder).
        rx = _rx_order_of(self._controller)
        return rx is not None and rx.after(sample, boundary)

    def _disengage_unconfirmed_since(self, off_writes: int) -> bool:
        """The off verdict of a bring-up, re-init or reconnect that fails or is cancelled, the
        same as its commit's: if a disengage write started since the write count was
        `off_writes` (any writer: its own, a WEIGHT OFF past a bring-up's lock, the fail-safe) on
        a link that can send one, its own disengage must have completed its settle window
        (LINK_DISENGAGE_SETTLE_SAMPLES samples reading the latch off over
        LINK_DISENGAGE_SETTLE_SEC, see _send_disengage_after_reconnect()) and the shared record
        must still confirm the latest write (see _latest_disengage_write_confirmed()). One off
        sample placed after its own write, without the completed window, is not enough. If not,
        this returns True and the weight counts as possibly on. No write since: the verdict it
        started with stands."""
        return (
            self._off_write_gen != off_writes
            and not self._read_only_link()
            and not (
                self._off_write_settled_gen > off_writes
                and self._latest_disengage_write_confirmed()
            )
        )

    def _off_writes_running_on(self, ctrl: Any) -> bool:
        """A disengage write to `ctrl` is still running: in flight, or in a worker thread whose
        caller was cancelled (it counts as unconfirmed until that thread returns, see
        _off_write_thread_done())."""
        return ctrl is not None and any(c is ctrl for c in self._off_write_ctrl.values())

    def _board_disengage_confirmed(self) -> bool:
        """True only when resistance is confirmed disengaged: weight_enabled is False and the
        board's latch reads off in a sample the board sent after the latest disengage write
        completion, across all writers (see _latest_disengage_write_confirmed()). Not while a
        write is in flight (a cancelled caller's included, until its thread returns) or after one
        failed, and not on a sample decoded after the write returned but sent before it (it waited
        in the receive buffer), nor on the one current when it returned (swolectl keeps its last
        sample when frames stop). Every caller reads this one check: the experimental-profile
        reset, and the telemetry-loop fail-safe, for its log line only (it sends its disengage
        whatever this says)."""
        if self.weight_enabled:
            return False
        if self.mock_mode or self._controller is None:
            return True
        if self._link_lost:
            return False
        return self._latest_disengage_write_confirmed()

    async def _write_disengage(
        self, ctrl: Any, keep_lock_if_cancelled: bool = False, held: bool = False
    ) -> Any:
        """Send one disengage write to `ctrl` and record it as the latest one, the record
        _board_disengage_confirmed() reads. Every disengage write goes through here but two whose
        record would never be read: the loop-stall watchdog's last-resort one (the process exits
        next) and the one swolectl's close() sends to a controller being discarded.

        Returns the receive-stream mark taken when the write returned (see _RxOrder): only a
        sample the board provably sent after it confirms anything. While it runs it counts as in
        flight. When it returns, the boundary moves to that mark, whichever write it is: writes
        that overlap (two WEIGHT OFFs past a bring-up's lock) are confirmed only by a sample
        after the LAST one to complete. A write
        that raised (or was cancelled) marks the record failed, which no sample confirms until a
        later write returns; the boundary moves only on a write that returns. With
        keep_lock_if_cancelled, a cancelled caller still waits for the write to finish (see
        _finish_even_if_cancelled()).

        A write records the link it was sent on (_link_gen). If that link was retired while it
        ran (link loss, release_port()), it counts as failed whatever its outcome, and one that
        returns raises DisengageOnRetiredLinkError: its caller must not count the weight off
        (e.g. a shielded write past a bring-up's lock whose stop was cancelled on link loss)."""
        if hasattr(ctrl, "disable_resistance") and callable(ctrl.disable_resistance):
            write: Any = ctrl.disable_resistance
        elif hasattr(ctrl, "disable_power") and callable(ctrl.disable_power):
            write = ctrl.disable_power
        else:
            write = None
        if not held:
            # Any disengage but a held cutoff's (see _run_loop_stop()): a new attempt, so the
            # cutoffs held quiet after a stuck stop may each act once more.
            self._rearm_held_cutoffs()
        self._off_write_gen += 1
        token = self._off_write_gen
        link_gen = self._link_gen
        self._off_writes_in_flight += 1
        self._off_write_started[token] = time.monotonic()
        self._off_write_last_start = self._off_write_started[token]
        self._off_write_ctrl[token] = ctrl
        in_thread = write is not None and not inspect.iscoroutinefunction(write)
        returned = False
        retired = False
        try:
            if in_thread:
                # Cancelling the caller can't stop a worker thread's write: it stays on record
                # (its start time, for _supervise_loop_stop()'s hang check) until it returns.
                fut = asyncio.ensure_future(_invoke_controller(write))
                fut.add_done_callback(
                    lambda f: self._off_write_thread_done(token, f, ctrl, link_gen)
                )
                await (
                    _finish_even_if_cancelled(fut)
                    if keep_lock_if_cancelled
                    else asyncio.shield(fut)
                )
            elif write is not None:
                call = _invoke_controller(write)
                await (_finish_even_if_cancelled(call) if keep_lock_if_cancelled else call)
            returned = True
        finally:
            mark = _rx_mark(ctrl)
            self._off_writes_in_flight -= 1
            if not in_thread:
                self._off_write_started.pop(token, None)
                self._off_write_ctrl.pop(token, None)
            elif token in self._off_write_started:
                # The caller was cancelled while the thread runs on: keep supervising it.
                self._orphaned_off_writes[token] = link_gen
            retired = link_gen != self._link_gen
            if retired:
                # A retired link's write says nothing about the current one: count it as failed
                # (fail closed) until a write on the current link returns.
                self._off_write_failed = True
                self._rearm_held_cutoffs()
            elif returned:
                self._off_write_failed = False
                self._off_write_boundary = mark
                self._loop_stop_failures = 0  # the write path works again
            else:
                self._off_write_failed = True
                self._rearm_held_cutoffs()  # failed: the held cutoffs may send it again
        if retired:
            raise DisengageOnRetiredLinkError(
                "disengage write returned after its link was retired (link lost or released); "
                "not counted as off"
            )
        return mark

    def _off_write_thread_done(self, token: int, fut: Any, ctrl: Any, link_gen: int) -> None:
        """A disengage write's worker thread has returned (see _write_disengage()).

        For a write whose caller was cancelled (an orphan), nothing awaited it, so its outcome is
        recorded here, on the link it was sent on only. It was counted as failed when its caller
        was cancelled, and its late return confirms nothing: if it raised, the record is marked
        failed again (even if a later write returned meanwhile) until a later write returns; if
        it returned, only a sample sent after now confirms (the boundary moves to a mark taken
        now), even if a later write returned meanwhile."""
        self._off_write_started.pop(token, None)
        self._off_write_ctrl.pop(token, None)
        orphan = self._orphaned_off_writes.pop(token, None) is not None
        error = None if fut.cancelled() else fut.exception()  # retrieved either way
        if orphan and link_gen == self._link_gen and ctrl is self._controller:
            if fut.cancelled() or error is not None:
                self._off_write_failed = True
                self._rearm_held_cutoffs()
            else:
                self._off_write_boundary = _rx_mark(ctrl)

    async def _enable_resistance_unlocked(self, from_button: bool = False) -> None:
        """``from_button``: a Smart Handle / Bar press asked for it, so the app holds
        (_check_button_engage_allowed()) are checked again right before the enable is sent."""
        if self._link_lost and not self.mock_mode:
            raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
        self._refuse_engage_while_lock_unread()
        if self._maintenance_lock_active():
            raise RuntimeError("Cannot enable resistance: system update maintenance lock active")
        self._check_engage_block()
        if self.state == "FAULT":
            raise RuntimeError("Cannot enable resistance: Motor controller in FAULT state")
        if self.state == "STOCK_MODE":
            raise RuntimeError("Cannot enable resistance while in STOCK_MODE")
        # Where nothing can be asked (_can_ask_timed_off()) there is nothing to hold an engage for.
        if self._timed_off_pending and self._can_ask_timed_off(self._controller):
            # Never for a handle press: the board latches on by itself for it, which the telemetry
            # may not show yet.
            off = (
                not from_button
                and await self._weight_reads_off()
                and await self._switch_timed_off_off(self._controller, self._timed_off_must_wait)
            )
            if self._weight_off_waits():
                raise RuntimeError("Cannot enable resistance: WEIGHT OFF was asked for")
            if from_button or (
                not off and (self.weight_enabled or self._hardware_reports_engaged())
            ):
                # The press's answer turns its latch off (disengage_after_refused_press()), else
                # the uncommanded-engage guard does; then the feature goes off, for the next one.
                self._start_clearing_timed_off()
                raise RuntimeError(
                    "Cannot enable resistance: the motor board's Deep sleep auto weight-off is "
                    "still on, and it is only switched off with the weight off. Try again in a "
                    "moment"
                )
            if not off:
                raise RuntimeError(
                    "Cannot enable resistance: the motor board has not confirmed that its Deep "
                    "sleep auto weight-off is off, so it could drop the weight during a set. Try "
                    "again, or power-cycle the Tonal"
                )
            # State may have changed during the wait.
            if self._link_lost:
                raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
            if self.state == "FAULT":
                raise RuntimeError("Cannot enable resistance: Motor controller in FAULT state")
            self._check_engage_block()
        # If experimental modes were disabled while a lift was in progress (or an earlier revert
        # write failed), ensure the motor never re-engages with a stale experimental profile.
        # Never mutate the profile if weight is already engaged (e.g., repeated enable_weight).
        if (not self.experimental_modes_enabled and self.profile_mode in EXPERIMENTAL_PROFILES) or (
            self._pending_experimental_revert
        ):
            if self.weight_enabled or self._hardware_reports_engaged():
                return
            if not self._board_disengage_confirmed():
                raise RuntimeError("Cannot reset experimental profile before board disengagement is confirmed")
            await self._set_target_weight_unlocked(self.target_weight_lb, "standard", 0)
            self._pending_experimental_revert = False
        self._last_enable_cmd_ts = time.monotonic()
        if self._controller and not self.mock_mode:
            if getattr(self._controller, "configured_profile", None) is None:
                await self._set_target_weight_unlocked(
                    self.target_weight_lb, self.profile_mode, self.modifier_pct
                )
            # The telemetry loop declares link loss without _cmd_lock, so it can happen while the
            # profile write above runs in a worker thread. Don't send the enable after that.
            if self._link_lost:
                raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
            # The telemetry loop's fail-safe (_telemetry_loop_failsafe()) enters FAULT without
            # _cmd_lock too.
            if self.state == "FAULT":
                raise RuntimeError("Cannot enable resistance: Motor controller in FAULT state")
            # A mode switch's hold can begin while that write runs (it doesn't need _cmd_lock to
            # begin): check it again, so an enable that passed the first check isn't sent into a
            # switch.
            self._check_engage_block()
            # Nor does an app's hold (an off-Tonal step shown meanwhile): a button press it holds
            # now isn't engaged either. An app's own enable is never held.
            if from_button:
                self._check_button_engage_allowed()
            if self._profile_echo.state == PROFILE_ECHO_MISMATCH:
                # Report only (see _ProfileEchoTracker): the engage goes ahead.
                logger.warning(
                    "Engaging while the motor board's last profile echo (0x1023) does not match "
                    "the profile sent (see /health profile_echo)"
                )
            try:
                if hasattr(self._controller, "enable_resistance") and callable(
                    self._controller.enable_resistance
                ):
                    await _invoke_controller(self._controller.enable_resistance)
                elif hasattr(self._controller, "enable_power") and callable(
                    self._controller.enable_power
                ):
                    await _invoke_controller(self._controller.enable_power)
            except Exception as exc:
                if self._link_lost or self._is_link_error(exc) or self._is_short_write(exc):
                    # The write failed mid-way or the link dropped under it, so the enable may
                    # still have reached the board. Treat the weight as possibly engaged and
                    # enter FAULT, as for a failed disengage.
                    logger.critical("Hardware enable_resistance FAILED (weight may be on): %s", exc)
                    self.weight_enabled = True
                    self.state = "FAULT"
                    if not self._link_lost:
                        # The link may still work (the reader is alive): send a disengage now
                        # instead of leaving a possible engagement to the watchdog or inactivity
                        # cutoff, which fresh heartbeats and moving cables can hold off, and which
                        # the uncommanded-engage guard skips while weight_enabled is True. FAULT
                        # stays either way; weight_enabled is only cleared if the write succeeds.
                        # A lost link is left to the reconnect, which disengages first.
                        try:
                            await self._disable_resistance_unlocked()
                        except Exception as off_exc:
                            logger.critical(
                                "Fail-safe disengage after the failed enable also failed: %s",
                                off_exc,
                            )
                raise
            if self._link_lost:
                # Lost during the enable write. It may have reached the board, so count the weight
                # as possibly engaged (like a loss with weight on), but keep FAULT: the reconnect
                # disengages first and clears weight_enabled.
                self.weight_enabled = True
                raise RuntimeError(
                    "Motor board link lost during enable (reconnecting; the reconnect disengages first)"
                )
            if self.state == "FAULT":
                # The telemetry loop's fail-safe entered FAULT during the enable write: its safety
                # checks may not be running, and FAULT stays until a re-init, so don't publish
                # ACTIVE_WEIGHT_ON. The enable may have reached the board: count the weight as
                # possibly on and disengage now.
                logger.critical(
                    "Enable write finished after the telemetry-loop fail-safe entered FAULT; "
                    "disengaging (the weight may be on)."
                )
                self.weight_enabled = True
                try:
                    # As the fail-safe's own disengage: possibly on (weight_enabled True, FAULT)
                    # until a re-init confirms it off, not reported off when the write returns.
                    await self._disable_resistance_unlocked(report_off=False)
                except Exception as off_exc:
                    logger.critical(
                        "Disengage after an enable that ended in FAULT failed: %s", off_exc
                    )
                    raise RuntimeError(
                        "Cannot enable resistance: Motor controller entered FAULT during the "
                        "enable, and the disengage failed: the weight may be on"
                    ) from off_exc
                raise RuntimeError(
                    "Cannot enable resistance: Motor controller entered FAULT during the enable"
                )
        self.weight_enabled = True
        self.state = "ACTIVE_WEIGHT_ON"
        self._last_cable_activity_ts = time.monotonic()
        self._last_activity_cable_pos = None
        self.update_heartbeat()

    async def enable_resistance(self) -> None:
        """Engage motor resistance (serialized under command lock)."""
        if self._link_lost and not self.mock_mode:  # refuse now, don't queue behind a reconnect
            raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
        self._refuse_engage_while_lock_unread()  # at once, not after waiting for the lock
        self._check_engage_block()
        epoch = self._off_epoch
        async with self._cmd_lock:
            self._refuse_enable_after_weight_off(epoch)
            await self._enable_resistance_unlocked()

    async def _disable_resistance_unlocked(
        self,
        report_off: bool = True,
        hold_on: Optional[bool] = False,
        abandons: Optional[int] = None,
    ) -> None:
        """Send the disengage. With report_off False (the telemetry-loop fail-safe, and its cleanup
        of an enable that ended in its FAULT), only the write: weight_enabled and the state stay
        as they were if it returns (a failure still sets FAULT). hold_on (a cutoff's stop after a stuck stop's FAULT, see _run_loop_stop())
        does the same, without the fail-safe's own bookkeeping; None (an automatic disengage, see
        disengage_automatically()) decides it here: under the command lock, or at once when it goes
        past a bring-up's lock. Either way the board
        is confirmed off only by a sample sent after the write returned (see _write_disengage()
        and _board_disengage_confirmed())."""
        if hold_on is None:
            hold_on = self._cutoff_stop_held()
        if abandons is None:
            # Loop stops cancelled so far; a caller that creates this as a task passes the count
            # it read when it decided (see _disengage_during_bring_up()).
            abandons = self._loop_stop_abandons
        if not self._held_press_confirming:
            # While a refused button press confirms its disengage, a WEIGHT OFF sent past the lock
            # leaves the bar-tilt dwell running: the weight still counts as possibly on, and if
            # the press ends in FAULT a tilt that came due must fire on the next tick, not start a
            # new dwell (see HELD_PRESS_CONFIRM_CAP_SEC).
            self._bar_tilt_start_time = None
        self._mock_sim.clear_bar_tilt()
        self.last_interaction = time.monotonic()
        if self._link_lost and not self.mock_mode:
            # Writes to the dead link only fail with EIO. The board may keep its last resistance
            # meanwhile; the reconnect sends a disengage before anything else.
            raise RuntimeError(
                "Motor board link lost: cannot send disengage until it reconnects "
                "(the reconnect disengages first; use the power switch if in doubt)"
            )
        if self.state == "SLEEPING":
            raise MotorAsleepError(
                "The motor is in Deep sleep: WEIGHT OFF can't be sent until it is awake"
            )
        if (
            self._controller is None
            and not self.mock_mode
            and self.state == "STOCK_MODE"
            and self.weight_enabled
        ):
            # The port is released to the Stock app: nothing can be written here, so this WEIGHT
            # OFF is not acknowledged (a caller that retries until acknowledged keeps retrying),
            # and nothing is reported off. A weight the release counted as possibly on stays so
            # until the next Custom bring-up disengages and confirms (it always does from Stock).
            raise MotorPortReleasedError(
                "Motor port is released to Stock mode: WEIGHT OFF cannot be sent, and the weight "
                "is counted as possibly on until Switch to Custom Mode confirms it off (use the "
                "power switch if in doubt)"
            )
        if self._controller and not self.mock_mode:
            if not report_off:
                # A fault event: a bring-up running now must not clear FAULT on its own settle
                # window while this write may still be pending.
                self._fault_events += 1
                if self._loop_errors_since is not None:
                    # The fail-safe's retry interval counts from here, not from when it was
                    # queued for _cmd_lock (see _telemetry_loop_failsafe()).
                    self._loop_fault_disengage_at = time.monotonic()
            try:
                await self._write_disengage(self._controller, held=hold_on)
            except Exception as exc:
                # FAULT. A WEIGHT OFF that would have reported the weight off (a client's, a
                # cutoff's, an automatic one, also sent with the weight recorded off) leaves it
                # possibly on instead on a link that can send one, so /health doesn't report it
                # off and the watchdogs keep retrying the disengage. A read-only link can't send
                # one: its record is left as it was. The fail-safe's own write (report_off False)
                # leaves weight_enabled as it was (a failure still sets FAULT): it retries at its
                # own rate whatever the record says.
                logger.critical("Hardware disable_resistance FAILED: %s", exc)
                self.state = "FAULT"
                if report_off and not self._read_only_link():
                    self.weight_enabled = True
                raise
            except asyncio.CancelledError:
                # Cancelled after the write started (its request or task was cancelled, e.g. a
                # maintenance acquire or a WEIGHT OFF at shutdown): its outcome is unknown and the
                # record counts it failed, so the same rule as a failure. (CancelledError is a
                # BaseException in Python 3.8: the branch above doesn't see it.)
                logger.critical("Hardware disable_resistance cancelled before it returned")
                self.state = "FAULT"
                if report_off and not self._read_only_link():
                    self.weight_enabled = True
                raise
        if not report_off or hold_on:
            return
        if self._loop_stop_abandons != abandons and self._cutoff_stop_held():
            # A stuck loop stop was cancelled into this FAULT while this write ran (e.g. this
            # write was that stop's, sent past a bring-up's lock as a shielded task the bring-up
            # still waits for): its possibly-on verdict and hold stand. A returned write that was
            # decided before them doesn't undo them. (A cutoff's stop decided after them is held
            # anyway; a client's WEIGHT OFF sent after them reports off, D2.)
            return
        # While a refused button press or mode-switch disengage waits for the board to confirm its
        # disengage, a WEIGHT OFF that went past the lock leaves the weight counted possibly on: its
        # write returning is no latch reading, and that confirmation clears it.
        if not self._held_press_confirming and (
            self._switch_confirming_ctrl is None
            or self._switch_confirming_ctrl is not self._controller
        ):
            self.weight_enabled = False
        if self.state not in ("FAULT", "STOCK_MODE"):
            self.state = "IDLE_WEIGHT_OFF"

    def automatic_disengage_wanted(self) -> bool:
        """Whether the WEIGHT OFF on the kiosk's (or last client's) WebSocket going away, and the
        one a maintenance-lock acquire sends, go out: while the weight counts as on, and
        otherwise whenever one can be sent on a live link (not Stock mode, not read-only, not
        lost: a reconnect disengages first anyway). Not only when weight_enabled: a confirmation
        can't prove the board's newest state (see _RxOrder), and a redundant disengage is
        harmless. (During a bring-up, see disengage_automatically().)"""
        if self.weight_enabled:
            return True
        return (
            # Asleep: the kiosk is expected to go quiet, and nothing was left on. A maintenance
            # lock does wake the motor (set_maintenance_lock()).
            self.state not in ("STOCK_MODE", "SLEEPING")
            and not self._read_only_link()
            and (self.mock_mode or not self._link_lost)
        )

    async def disengage_automatically(self) -> None:
        """An automatic disengage (e.g. the kiosk's WebSocket went away, see
        automatic_disengage_wanted()):
        a WEIGHT OFF, except that after a stuck stop's FAULT it reports nothing off, like the
        cutoffs (see _run_loop_stop()). That is decided once it holds the command lock (a stop
        cancelled into that FAULT while it waited counts), or at once when it goes past a
        bring-up's lock.

        During a bring-up it goes past the bring-up's lock at once, as any WEIGHT OFF does, even
        with the weight recorded off and the latch reading off: that reading may be stale (see
        _RxOrder), and the bring-up's own disengage only follows its handshake, which can wait
        several seconds per step on a quiet link. Sent during the handshake, its write usually
        returns before the bring-up's own disengage, which then stays the write its commit
        confirms; one that returns later (or is sent later) can leave the commit unconfirmed
        (FAULT, failing closed)."""
        await self.disable_resistance(hold_on=None, by_daemon=True)

    async def disable_resistance(
        self,
        report_off: bool = True,
        hold_on: Optional[bool] = False,
        by_daemon: bool = False,
    ) -> None:
        """Zero and disengage motor resistance (serialized under command lock).

        Used by WEIGHT OFF (REST, WebSocket, the emergency_stop button) and by every cutoff:
        heartbeat watchdog, bar tilt, inactivity, uncommanded engage. report_off=False is for the
        telemetry-loop fail-safe only: the same write, but no state change (see
        _disable_resistance_unlocked()). hold_on: a cutoff's stop that must not report the weight
        off either (see _run_loop_stop()); None: decided under the lock (an automatic disengage).

        by_daemon: nobody asked for this one (a cutoff, the fail-safe, an automatic disengage). An
        engage already waiting for the lock when it ends was asked for without knowing of it, so
        it is refused instead of turning the weight on again right after the cutoff (_off_epoch,
        see _refuse_enable_after_weight_off()); one asked for afterwards engages. A WEIGHT OFF
        someone asked for doesn't do that: a newer engage queued behind it stands.

        In Deep sleep it wakes the motor first, whose bring-up disengages and waits for the board
        to confirm; it raises if that fails. The board may have engaged by itself on a handle press
        meanwhile, so it is never answered from the daemon's own record.

        While the motor is going to sleep it stops that, at whatever point the sleep is (the entry's
        own disengage is disengage_and_confirm(), not this).
        """
        self.cancel_sleep_entry()
        self._weight_offs_running += 1
        try:
            await self._disable_resistance_or_wake(report_off, hold_on, by_daemon)
        finally:
            self._weight_offs_running -= 1

    async def _disable_resistance_or_wake(
        self, report_off: bool, hold_on: Optional[bool], by_daemon: bool
    ) -> None:
        """disable_resistance()'s disengage, waking the motor first if it sleeps."""
        if self.state != "SLEEPING" and not self._waking:
            try:
                await self._disable_resistance_awake(report_off, hold_on, by_daemon)
                return
            except MotorAsleepError:
                pass  # the motor went to sleep while this waited for the lock
        elif self._can_preempt_bring_up():
            # Waking, and the link already takes writes: at once, as during any bring-up.
            await self._disable_resistance_awake(report_off, hold_on, by_daemon)
            return
        off_writes = self._off_write_gen
        await self.wake_from_sleep("WEIGHT OFF")
        if (
            # No disengage has gone out since this was asked for: it joined a wake that had sent its
            # own already, and a handle press may have latched the board on since, unread as yet.
            self._off_write_gen == off_writes
            or self.state != "IDLE_WEIGHT_OFF"
            or self.weight_enabled
            or (not self.mock_mode and self._hardware_reports_engaged())
        ):
            # E.g. the wake this joined ended before this ran and something changed since: send it.
            await self._disable_resistance_awake(report_off, hold_on, by_daemon)

    async def _disable_resistance_awake(
        self, report_off: bool, hold_on: Optional[bool], by_daemon: bool
    ) -> None:
        """disable_resistance() on a motor that isn't asleep."""
        if self._can_preempt_bring_up():
            # A bring-up (startup, Stock -> Custom, re-init), or a refused button press confirming
            # its disengage, holds _cmd_lock on a link that can still take writes. Its handshake
            # can wait seconds for a frame, then up to LINK_DISENGAGE_CONFIRM_SEC for the board to
            # report off: don't queue behind it.
            await self._disengage_during_bring_up(report_off, hold_on, by_daemon)
            return
        # Otherwise wait for the lock. Unlike enable/toggle/set_target, this deliberately does NOT
        # fail fast on _link_lost first. If a reconnect holds the lock, waiting lets it finish
        # (bounded by bring_up()'s per-step timeouts, 3 s each, plus LINK_DISENGAGE_CONFIRM_SEC
        # while it waits for the board to report resistance off, plus the minimum-profile write
        # and any re-sent disengage around it: see DECISIONS.md §3), so a disengage during an outage
        # is then sent on the new link and confirmed instead of refused: the old link is dead, and
        # the board may keep its last resistance until a disengage reaches it. If the link is
        # still down once we hold the lock, _disable_resistance_unlocked() raises.
        off_writes = self._off_write_gen
        async with self._cmd_lock_or_weight_off_bypass(
            None if report_off else self._failsafe_may_pass_bring_up
        ) as bypass:
            if bypass:
                # The bypass opened while this waited for the lock (a refused button press
                # confirming its disengage, or a bring-up, took it): don't wait behind it.
                await self._disengage_during_bring_up(report_off, hold_on, by_daemon)
                return
            last_start = self._off_write_last_start
            if (
                not report_off
                and self._off_write_gen != off_writes
                and not self._off_writes_in_flight
                and not self._off_write_failed
                and last_start is not None
                and time.monotonic() - last_start < TELEMETRY_LOOP_FAULT_RETRY_SEC
            ):
                # Another disengage write started after this one was queued, less than the retry
                # interval ago, and returned (e.g. the cleanup of an enable that ended in this
                # FAULT, or a WEIGHT OFF): the same write again right after it would only bypass
                # the fail-safe's retry interval. The next failed tick sends it once the interval
                # has passed. If that write failed, none
                # started, or it started at least the retry interval ago (this stop is overdue,
                # e.g. it waited behind other commands), this one is sent now.
                logger.info(
                    "Telemetry-loop fail-safe disengage not sent: another disengage write went "
                    "out %.1f s ago while it waited for the command lock; the next one follows "
                    "the retry interval.",
                    time.monotonic() - last_start,
                )
                # The next one is spaced from that write, as if this stop had sent it.
                prev = self._loop_fault_disengage_at
                if prev is None or last_start > prev:
                    self._loop_fault_disengage_at = last_start
                if by_daemon:
                    self._off_epoch += 1  # as below: the write before it stands for this one
                return
            try:
                await self._disable_resistance_unlocked(report_off, hold_on)
            finally:
                if by_daemon:
                    # After the write (also a failed one): what was asked for during it is refused.
                    self._off_epoch += 1

    @property
    def _bring_up_active(self) -> bool:
        return self._bring_up_active_value

    @_bring_up_active.setter
    def _bring_up_active(self, active: bool) -> None:
        self._bring_up_active_value = active
        if active:
            # The WEIGHT OFF bypass opened: a WEIGHT OFF already waiting for _cmd_lock checks it
            # again (_cmd_lock_or_weight_off_bypass()).
            self._wake_weight_off_waiters()

    def _wake_weight_off_waiters(self) -> None:
        """Make every WEIGHT OFF parked in _cmd_lock_or_weight_off_bypass() check the bypass
        again now."""
        waiters, self._weight_off_bypass_waiters = self._weight_off_bypass_waiters, []
        for waiter in waiters:
            if not waiter.done():
                waiter.set_result(None)

    @contextlib.asynccontextmanager
    async def _cmd_lock_or_weight_off_bypass(self, may_pass: Optional[Callable[[], bool]] = None):
        """Hold _cmd_lock for a WEIGHT OFF, or yield True instead once the WEIGHT OFF bypass is
        usable (_can_preempt_bring_up()) while it waits for the lock. ``may_pass``, if given,
        must also hold then: a toggle takes the bypass only while it turns the weight off
        (_toggle_turns_off()), the fail-safe's stop only a refused button press's
        (_failsafe_may_pass_bring_up()).

        It checks the bypass again each time one opens, so behind refused button presses queued
        for the lock, each holding it while it confirms its own disengage (up to
        HELD_PRESS_CONFIRM_CAP_SEC each), it goes out as soon as the first of them takes the lock,
        and one parked before a bring-up goes past that bring-up's lock too. Yields False while
        holding the lock (released on exit).

        It takes its place in the lock's queue (_CommandLock.reserve()) before its first await,
        so a command that asks for the lock after it still runs after it, and an uncontended
        WEIGHT OFF takes the free lock with no trip through the event loop (a closing WebSocket's
        cleanup relies on that). Leaving for the bypass gives up that place (withdraw()) with no
        await between the last bypass check and the caller's write
        (_disengage_during_bring_up() appends it to _bring_up_offs at once), so the lock holder
        still waits for that write."""

        def bypass_usable() -> bool:
            return self._can_preempt_bring_up() and (may_pass is None or may_pass())

        lock = self._cmd_lock
        place = lock.reserve()
        bypass = False
        try:
            while not place.done():
                waiter = asyncio.get_event_loop().create_future()
                self._weight_off_bypass_waiters.append(waiter)
                try:
                    # While the bypass is open but not yet usable, check it again every
                    # WEIGHT_OFF_BYPASS_RECHECK_SEC: what it waits for can change without an event
                    # on the loop. Above all, swolectl opens the port in its own worker thread
                    # during a bring-up's handshake (Controller.bring_up()), so a WEIGHT OFF parked
                    # before that would otherwise wait out the whole handshake, while one asked
                    # for after it goes past at once.
                    await asyncio.wait(
                        {place, waiter},
                        timeout=WEIGHT_OFF_BYPASS_RECHECK_SEC if self._bring_up_active else None,
                        return_when=asyncio.FIRST_COMPLETED,
                    )
                finally:
                    if waiter in self._weight_off_bypass_waiters:
                        self._weight_off_bypass_waiters.remove(waiter)
                if not place.done() and bypass_usable():
                    lock.withdraw(place)  # out of the queue, synchronously
                    bypass = True
                    break
        except BaseException:
            # Cancelled while waiting: give up the place (or the lock, if just handed over).
            lock.withdraw(place)
            raise
        if bypass:
            yield True
            return
        try:
            yield False
        finally:
            lock.release()

    def _failsafe_may_pass_bring_up(self) -> bool:
        """Whether the telemetry-loop fail-safe's stop (report_off False), parked on _cmd_lock, may
        take a WEIGHT OFF bypass that opens: only a refused button press's, never a bring-up's. A
        stop queued before a bring-up (a re-init, say) waits it out, as on main (DECISIONS.md
        section 9): the bring-up sends its own disengage, and a fail-safe write meanwhile would be a
        fault event that ends it in FAULT. One dispatched while a bring-up already holds the lock
        goes past at once, as on main (disable_resistance()'s first check;
        _telemetry_loop_failsafe() sends none while a bring-up that owns the disengage runs). A
        press doesn't hold the fail-safe back: its write goes out and keeps the press in FAULT (see
        _disengage_after_held_press_unlocked())."""
        return self._held_press_confirming

    def _can_preempt_bring_up(self) -> bool:
        """True while _bring_up_link_unlocked() (or a refused button press confirming its
        disengage, see _disengage_after_held_press_unlocked()) holds _cmd_lock and the controller
        can be written to (open, link not lost). Before swolectl has opened a fresh port there is
        nothing to send on: a WEIGHT OFF then waits for the lock, and one parked on it checks again
        every WEIGHT_OFF_BYPASS_RECHECK_SEC (see _cmd_lock_or_weight_off_bypass())."""
        ctrl = self._controller
        return (
            self._bring_up_active
            and not self.mock_mode
            and not self._link_lost
            and ctrl is not None
            and bool(getattr(ctrl, "is_open", True))
        )

    async def _disengage_during_bring_up(
        self,
        report_off: bool = True,
        hold_on: Optional[bool] = False,
        by_daemon: bool = False,
    ) -> None:
        """Send the disengage now, without _cmd_lock (see _can_preempt_bring_up()).

        Safe without the lock because the bring-up (or a held press's confirmation) holds it: no
        enable and no controller replacement (reconnect, release_port) can run meanwhile; swolectl
        serializes the bytes of concurrent writes (its _write_lock), and a disengage waits for no
        reply, so it doesn't disturb the handshake. The lock holder waits for this write before
        releasing the lock, and a failure keeps it in FAULT. Bumping _off_epoch refuses enables
        queued before this; with by_daemon (see disable_resistance()) also those asked for until
        the write is over.

        It also ends a commanded engagement that the bring-up was going to disengage itself: the
        weight was asked off, so a latch that still reads on after this is the guard's again
        (as outside a bring-up), not left to the bring-up's own disengage after the handshake.
        """
        self._off_epoch += 1
        self._bring_up_disengaging = False
        off = self._held_press_off_to_join()
        if off is None:
            # The task's coroutine starts a loop pass later: count the cancelled loop stops now, so
            # a cancellation in between still keeps it from reporting off.
            off = asyncio.ensure_future(
                self._disable_resistance_unlocked(report_off, hold_on, self._loop_stop_abandons)
            )
            if by_daemon and not self._held_press_confirming:
                # First in line when the write ends, so before the bring-up goes on to release the
                # lock. Not during a refused press's confirmation: it takes a bump for one more
                # WEIGHT OFF to confirm, and refuses every enable that waited for it anyway.
                off.add_done_callback(self._note_off_by_daemon_done)
            self._bring_up_offs.append(off)
        elif not report_off:
            # The telemetry-loop fail-safe's write, sharing a held press's follow-up write:
            # still a fault event and the start of its retry interval, as when it is sent on
            # its own (see _disable_resistance_unlocked()), so the press stays in FAULT.
            self._fault_events += 1
            if self._loop_errors_since is not None:
                self._loop_fault_disengage_at = time.monotonic()
        # Shielded: if the caller gives up (e.g. a closed request), the write still completes
        # and the bring-up still waits for it and sees its result.
        await asyncio.shield(off)

    def _note_off_by_daemon_done(self, off: asyncio.Future) -> None:
        """A disengage nobody asked for, sent past a bring-up's lock, is over: refuse the enables
        asked for during it (see disable_resistance(), by_daemon)."""
        self._off_epoch += 1

    def _held_press_off_to_join(self) -> Optional[asyncio.Future]:
        """While a refused button press confirms its disengage (only then), at most one WEIGHT OFF
        write sent past the lock is in flight and at most one waits to follow it, so the press's
        drain of those writes, and so a WEIGHT OFF queued for the lock behind it, waits for at
        most two writes however many arrive (swolectl sends them one at a time, each up to its
        write timeout on a stalled port). Returns the write a WEIGHT OFF arriving now shares, or
        None to send one now.

        A WEIGHT OFF arriving while one is in flight shares the follow-up write, which starts
        once that one has returned, so every WEIGHT OFF is still covered by a write that starts
        after it arrived. No await here: the caller appends a new write before anything else
        runs."""
        if not self._held_press_confirming:
            return None
        follow_up = self._held_press_follow_up
        if follow_up is not None and not follow_up.done():
            return follow_up  # its write hasn't started yet
        in_flight = [off for off in self._bring_up_offs if not off.done()]
        if not in_flight:
            return None
        follow_up = asyncio.ensure_future(self._held_press_follow_up_off(in_flight))
        self._held_press_follow_up = follow_up
        self._bring_up_offs.append(follow_up)
        return follow_up

    async def _held_press_follow_up_off(self, in_flight: list) -> None:
        """The follow-up WEIGHT OFF write (_held_press_off_to_join()): sent once the writes in
        flight have returned (their failures are reported by their own tasks)."""
        await asyncio.gather(*in_flight, return_exceptions=True)
        self._held_press_follow_up = None  # from now on a WEIGHT OFF queues the next follow-up
        await self._disable_resistance_unlocked()

    async def _end_bring_up_offs(self) -> Optional[BaseException]:
        """Stop letting WEIGHT OFF past the lock and wait for those already sent. Returns the
        first failure, if any. No await between the last check and clearing the flag, so none
        can slip in after it.

        If the bring-up is cancelled meanwhile (e.g. daemon shutdown), the writes still finish
        and are still waited for, so the caller keeps _cmd_lock until they have; then
        CancelledError is raised."""
        error: Optional[BaseException] = None
        cancelled = False
        try:
            while self._bring_up_offs:
                offs, self._bring_up_offs = self._bring_up_offs, []
                # Shielded: cancelling a plain gather would cancel the off tasks, whose executor
                # writes run on without their bookkeeping.
                gathered = asyncio.gather(*offs, return_exceptions=True)
                while True:
                    try:
                        results = await asyncio.shield(gathered)
                        break
                    except asyncio.CancelledError:
                        if gathered.cancelled():
                            raise
                        cancelled = True  # wait on; the next pass returns once they are done
                for result in results:
                    if isinstance(result, BaseException) and error is None:
                        error = result
        finally:
            self._bring_up_active = False
        if cancelled:
            if error is not None:
                self.weight_enabled = True  # a failed WEIGHT OFF: possibly on (as below)
            raise asyncio.CancelledError()
        return error

    def _refuse_engage_while_lock_unread(self) -> None:
        """Raise while the daemon's startup read of the kept maintenance lock hasn't answered
        (see _restore_maintenance_lock()): a retryable refusal, before the engage waits for
        _cmd_lock and again under it. Never waited for: a waiting engage could undo a WEIGHT OFF
        asked for meanwhile."""
        if self._maintenance_lock_restoring:
            raise RuntimeError(
                "Cannot enable resistance: daemon starting, maintenance lock not read yet; ask again"
            )

    def _refuse_enable_after_weight_off(self, epoch: int) -> None:
        """Raise if the weight was turned off after this enable was asked for, by a WEIGHT OFF
        that went past the lock during a bring-up, by the bring-up's own disengage, or by a
        cutoff or automatic disengage that had the lock first (disable_resistance(), by_daemon):
        the enable was waiting for that lock, and engaging now would undo the off."""
        if self._off_epoch != epoch:
            if self.state == "FAULT":  # asking again would not help
                raise RuntimeError("Cannot enable resistance: Motor controller in FAULT state")
            raise RuntimeError(
                "Cannot enable resistance: the weight was turned off (WEIGHT OFF, a safety cutoff "
                "or the motor bring-up's disengage) while this enable waited; ask again"
            )

    async def set_maintenance_lock(self, locked: bool) -> dict:
        """Engage/release maintenance lock (immediately disengages weight and blocks all engagement paths).

        Kept on disk while held, so a restarted daemon comes up locked (see
        _load_maintenance_lock()). The lock and the WEIGHT OFF take effect under _cmd_lock; the
        file is written after, outside it and off the event loop, so it never delays a WEIGHT OFF
        or a telemetry tick (see _persist_maintenance_lock()). The reply's "persisted" says
        whether the file write worked (None with no file configured, as in mock mode); an acquire
        whose file could not be written is not acknowledged (MaintenanceLockNotKeptError, REST
        503): it holds in this daemon, but a restart would lose it. Nor is an acquire whose lock
        was released (or lapsed) before it is answered, even if another acquire then took it
        again: its reply would describe a lock and a weight that no longer hold."""
        persist = None
        if locked and (self.state == "SLEEPING" or self._waking or self._sleep_entry is not None):
            # The acquire promises that the weight is off, which only the board can say. If the
            # wake fails, the WEIGHT OFF below fails too: locked, but not acknowledged.
            try:
                await self.wake_from_sleep("maintenance lock")
            except Exception as exc:
                logger.error("Maintenance lock: the motor did not wake up: %s", exc)
        try:
            async with self._cmd_lock:
                self.maintenance_locked = bool(locked)
                self._maintenance_lock_restoring = False  # a client's lock replaces the kept one
                if not locked:
                    self._lock_releases += 1
                releases = self._lock_releases
                # An acquire or a release replaces a lock kept from before a restart.
                self._maintenance_lock_until = None
                try:
                    # Sent whenever one can be, not only while weight_enabled: no reading proves
                    # the board's newest state (see automatic_disengage_wanted()).
                    # (Asleep only if it fell asleep since the wake above: the write then raises.)
                    if self.maintenance_locked and (
                        self.state == "SLEEPING" or self.automatic_disengage_wanted()
                    ):
                        try:
                            # hold_on None: after a stuck stop's FAULT it reports nothing off,
                            # like the cutoffs and the other automatic disengages (see
                            # _run_loop_stop()).
                            await self._disable_resistance_unlocked(hold_on=None)
                        except MotorPortReleasedError as exc:
                            # Stock mode: nothing can be sent. The lock still holds (it blocks
                            # the next engage), and the weight stays counted as possibly on, but
                            # the acquire is not acknowledged (REST 503): a caller (the kiosk's
                            # app updater) takes any success for "the weight is off and stays
                            # off".
                            logger.warning("Maintenance lock set without a WEIGHT OFF: %s", exc)
                            raise
                finally:
                    # After the WEIGHT OFF (never ahead of it), and even when it failed, as the
                    # lock still holds. Only queued here: the write runs once _cmd_lock is free.
                    persist = self._schedule_maintenance_lock_persist()
                reply = {
                    "maintenance_locked": self.maintenance_locked,
                    "weight_enabled": self.weight_enabled,
                    "state": self.state,
                }
        except Exception:
            if persist is not None:
                # Not acknowledged either way; the write still finishes before the error is
                # answered, so a caller that asks again finds it done.
                await asyncio.shield(persist)
            raise
        assert persist is not None  # a coroutine: always on a running loop
        written, persisted = await asyncio.shield(persist)
        reply["persisted"] = persisted
        if not locked and written:
            # An acquire came after this release, before its answer: the file holds that lock.
            reply["maintenance_locked"] = True
            reply["superseded"] = True
        if locked and (
            not written or not self.maintenance_locked or self._lock_releases != releases
        ):
            # A release came after this acquire, before its answer: the file write this acquire
            # waited for removed the lock (it writes the lock as it stands then), or the lock is
            # no longer held. Not acknowledged: the caller must not take the motor for locked.
            raise MaintenanceLockNotKeptError(
                "Maintenance lock released before it was saved: not acknowledged"
            )
        if locked and (
            persisted is False or (persisted is None and self._maintenance_lock_file_required)
        ):
            raise MaintenanceLockNotKeptError(
                "Maintenance lock set, but it could not be kept for a daemon restart (lock file "
                "not written): not acknowledged"
            )
        return reply

    def _maintenance_lock_active(self) -> bool:
        """The maintenance lock blocks engages: held, and if kept from before a restart, not
        lapsed (see _load_maintenance_lock()). A lapsed kept lock is released here."""
        if not self.maintenance_locked:
            return False
        until = self._maintenance_lock_until
        if until is None or time.monotonic() < until:
            return True
        logger.warning(
            "The maintenance lock kept from before the daemon restart lapsed with no client "
            "releasing it: engages are allowed again."
        )
        self.maintenance_locked = False
        self._maintenance_lock_until = None
        self._lock_releases += 1
        self._schedule_maintenance_lock_persist()
        return False

    def _load_maintenance_lock(self, now: float) -> Tuple[bool, Optional[float]]:
        """Whether a maintenance lock kept from before a daemon restart still holds (the kiosk's
        app updater takes it once, so a daemon that restarts mid-update must not come up
        unlocked). It holds until a client releases or acquires it, or until it lapses: at most
        MAINTENANCE_LOCK_KEEP_SEC after the last acquire, and never past a reboot. A file that
        can't be read could only have been written while locked, so it holds for a full
        MAINTENANCE_LOCK_KEEP_SEC from now. Returns whether it holds, with the time.monotonic()
        at which it lapses; changes nothing itself (it may run in a worker thread)."""
        path = self._maintenance_lock_path
        if path is None:
            return False, None
        try:
            # No exists() check first: on Python 3.8 it raises (PermissionError) for a parent
            # directory the daemon can't enter, which would abort construction.
            kept = json.loads(path.read_text(encoding="utf-8"))
            kept_boot = kept.get("boot_id")
            until = float(kept["until_monotonic"])
            if not math.isfinite(until):
                raise ValueError("deadline %r" % until)
        except FileNotFoundError:
            return False, None
        except Exception as exc:
            logger.warning(
                "Unreadable kept maintenance lock %s (%s): engages stay refused for %.0f s, "
                "until a client releases it",
                path,
                exc,
                MAINTENANCE_LOCK_KEEP_SEC,
            )
            return True, now + MAINTENANCE_LOCK_KEEP_SEC
        boot = _boot_id()
        if (kept_boot and boot and kept_boot != boot) or until <= now:
            # Taken before a reboot, or lapsed: drop it.
            try:
                path.unlink()
            except Exception as exc:
                logger.warning("Could not remove the lapsed maintenance lock %s: %s", path, exc)
            return False, None
        # Same boot, or the boot can't be told: time.monotonic() counts from boot, so a deadline
        # from an earlier boot can lie far ahead; never more than a full keep period from now.
        until = min(until, now + MAINTENANCE_LOCK_KEEP_SEC)
        logger.warning(
            "Maintenance lock kept from before the daemon restart: engages stay refused until a "
            "client releases it, or for at most %.0f s",
            until - now,
        )
        return True, until

    async def _restore_maintenance_lock(self) -> None:
        """Read the kept maintenance lock at startup, in a worker thread, ahead of any lock-file
        write (_lock_persist_lock): the daemon starts locked and the motor is brought up and
        disengaged meanwhile. A read that fails or doesn't answer within
        MAINTENANCE_LOCK_RESTORE_TIMEOUT_SEC leaves the lock held, as for an unreadable file; a
        client's acquire or release before the answer replaces it."""
        async with self._lock_persist_lock:
            loop = asyncio.get_running_loop()
            read = loop.run_in_executor(None, self._load_maintenance_lock, time.monotonic())
            try:
                kept = await asyncio.wait_for(
                    asyncio.shield(read), MAINTENANCE_LOCK_RESTORE_TIMEOUT_SEC
                )
            except asyncio.CancelledError:
                # Shutdown: stays locked, and later writes still wait for the read.
                self._maintenance_lock_restored.set()
                await _finish_even_if_cancelled(asyncio.wait([read]))
                raise
            except Exception as exc:
                logger.warning(
                    "Kept maintenance lock not read (%s): engages stay refused for %.0f s, until "
                    "a client releases it",
                    str(exc) or type(exc).__name__,
                    MAINTENANCE_LOCK_KEEP_SEC,
                )
                kept = (True, time.monotonic() + MAINTENANCE_LOCK_KEEP_SEC)
            if self._maintenance_lock_restoring:
                self._maintenance_lock_restoring = False
                self.maintenance_locked, self._maintenance_lock_until = kept
            self._maintenance_lock_restored.set()
            # A read still running may yet remove a lapsed file: later writes wait for it.
            await _finish_even_if_cancelled(asyncio.wait([read]))

    def _schedule_maintenance_lock_persist(self) -> Optional[asyncio.Task]:
        """Queue a lock-file write for the lock as it stands when the write starts (see
        _persist_maintenance_lock()) and return its task. With no running event loop (only a
        synchronous caller outside the daemon), it is written here and None is returned."""
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            self._save_maintenance_lock(self.maintenance_locked)
            return None
        task = loop.create_task(self._persist_maintenance_lock())
        # Held until done: not cancelled with a caller that stops waiting (a closed request).
        self._lock_persist_tasks.add(task)
        task.add_done_callback(self._lock_persist_tasks.discard)
        return task

    async def _persist_maintenance_lock(self) -> Tuple[bool, Optional[bool]]:
        """One lock-file write, after any earlier one finished (_lock_persist_lock), for the lock
        as it stands when this write starts: a later acquire or release queues its own write
        behind this one, so a write that runs late can never bring back a released lock, and a
        release's removal always lands after an earlier acquire's write. The write runs in a
        worker thread, never on the event loop, and never under _cmd_lock. Returns the state it
        wrote (held or released) with _save_maintenance_lock()'s result, so the request that
        queued it can tell whether a later one superseded it."""
        async with self._lock_persist_lock:
            locked = self.maintenance_locked
            loop = asyncio.get_running_loop()
            # Even if this task is cancelled: the thread finishes its write anyway, and the next
            # write must not start beside it, so this one keeps _lock_persist_lock until it does.
            result = await _finish_even_if_cancelled(
                loop.run_in_executor(None, self._save_maintenance_lock, locked)
            )
            return locked, result

    def _save_maintenance_lock(self, locked: bool) -> Optional[bool]:
        """Keep the maintenance lock for after a restart, or remove the kept one once released:
        True if that worked, False if not, None when no file is configured (mock mode). Blocking
        file I/O: run in a worker thread (see _persist_maintenance_lock()). A failure leaves the
        lock in memory as it is: an acquire is then not acknowledged, and a failed removal leaves
        a restarted daemon locked until the kept lock lapses."""
        path = self._maintenance_lock_path
        if path is None:
            return None
        try:
            if not locked:
                try:
                    path.unlink()
                except FileNotFoundError:
                    pass
            else:
                path.parent.mkdir(parents=True, exist_ok=True)
                kept = {
                    "boot_id": _boot_id(),
                    "until_monotonic": time.monotonic() + MAINTENANCE_LOCK_KEEP_SEC,
                }
                tmp = path.with_name(path.name + ".tmp")
                with open(str(tmp), "w", encoding="utf-8") as f:
                    f.write(json.dumps(kept))
                    f.flush()
                    # On disk before the rename: a power cut must not leave an empty file, which
                    # would read as unreadable (held) at the next boot.
                    os.fsync(f.fileno())
                os.replace(str(tmp), str(path))
        except Exception as exc:
            # Once per run of failures: a kiosk keeper re-acquiring every second must not flood
            # the log of a full disk.
            log = logger.debug if self._lock_persist_failing else logger.warning
            log("Could not keep the maintenance lock in %s: %s", path, exc)
            self._lock_persist_failing = True
            return False
        self._lock_persist_failing = False
        return True

    def weight_possibly_on(self) -> bool:
        """The weight may be on: weight_enabled, or the board's newest sample reads its latch on,
        whatever the state. In FAULT a disengage write that returned (WEIGHT OFF, a press, a
        cutoff, the guard's retry) clears weight_enabled, but that is no latch reading; outside
        FAULT the board can latch on by itself (a handle button the firmware handles) before the
        guard's grace ends. Used by the mode switches: before the motor is handed to Stock, which
        can't be undone from here, and to tell whether a failed WEIGHT OFF may matter.

        No sample at all (the board sent none) is not counted as on here, as before this check
        existed: refusing then could leave no way to Stock but the power switch."""
        return self.weight_enabled or self._hardware_reports_engaged()

    def _toggle_turns_off(self) -> bool:
        """A toggle turns the weight off while it is on, and in FAULT (where enables are refused
        anyway) while the board reads its latch on: a WEIGHT OFF whose write returned clears
        weight_enabled, but that is no latch reading, so a second press must not be taken for an
        engage request."""
        return self.weight_enabled or (self.state == "FAULT" and self._hardware_reports_engaged())

    async def set_experimental_modes_enabled(self, enabled: bool) -> dict:
        """Enable or disable experimental unverified Tonal V1 firmware ROM curve modes.

        When disabling while an experimental mode is selected, marks
        ``_pending_experimental_revert`` so the next enable must successfully configure
        ``standard`` before engaging. With the weight confirmed off, the selected profile shows
        ``standard`` at once, but nothing is written to the motor now: a confirmation can rest on
        a stale off frame (see _RxOrder), and a profile write to a board that is still on changes
        the curve mid-lift. The write comes right before the lifter's next enable.
        """
        async with self._cmd_lock:
            self.experimental_modes_enabled = bool(enabled)
            if self.experimental_modes_enabled:
                if self.profile_mode in EXPERIMENTAL_PROFILES:
                    self._pending_experimental_revert = False
            else:
                configured = getattr(self._controller, "configured_profile", None)
                configured_is_exp = bool(
                    configured is not None and (getattr(configured, "flags", 0) & 0x1F) in {1, 2, 3, 5, 6, 7, 8}
                )
                if self.profile_mode in EXPERIMENTAL_PROFILES or configured_is_exp:
                    self._pending_experimental_revert = True
                    if self._board_disengage_confirmed():
                        self.profile_mode, self.modifier_pct = "standard", 0
            return {
                "status": "ok",
                "experimental_modes_enabled": self.experimental_modes_enabled,
                "profile_mode": self.profile_mode,
            }

    async def toggle_resistance(self, from_button: bool = False) -> bool:
        """Toggle weight ON/OFF and return resulting enabled state.

        ``from_button`` marks a Smart Handle / Bar button press. Such a press is refused
        (ButtonEngageHeld) if it would engage while an app shows an off-Tonal step
        (OffTonalStepRefused), holds button engages for a pending step load
        (StepLoadPendingRefused) or an app's declared expected attachment differs from the active
        one (ButtonEngageRefused); checked again under the command lock, so a
        declaration or hold that lands while the press waits for the lock still holds it. A
        refused press also sends a disengage, under the lock, so a latch the board set on by
        itself for that press doesn't stay on. Turning the weight off is never refused. Without
        a declaration or hold (or without ``from_button``) it behaves as before. A mode switch's
        hold (ModeSwitchEngageRefused, any engage) is checked before the app holds, also under
        the lock: its refused press is answered by the caller (disengage_after_refused_press()).

        The direction is decided when the press arrives: one made while the weight is on is a
        WEIGHT OFF and never engages, even if a cutoff that held the command lock turned the
        weight off while it waited (it then sends one more disengage, as WEIGHT OFF would).
        """
        if from_button or self.weight_enabled:
            self.cancel_sleep_entry()  # a press, or a WEIGHT OFF
        if self._link_lost and not self.mock_mode:  # refuse now, don't queue behind a reconnect
            raise RuntimeError("Cannot toggle resistance: motor board link lost (reconnecting)")
        turns_off = self._toggle_turns_off()
        if turns_off and self._can_preempt_bring_up():
            # A toggle that turns the weight off is a WEIGHT OFF: don't queue it behind the
            # bring-up, where it would find the weight already off and engage it instead.
            await self._disengage_during_bring_up()
            return self.weight_enabled
        if not turns_off:
            # A mode switch's refusal first: its reason is the one that holds the engage.
            self._check_engage_block()
            if from_button:
                try:
                    self._check_button_engage_allowed()
                except ButtonEngageHeld as held:
                    async with self._cmd_lock:
                        # A mode switch that began while this press waited for the lock comes
                        # first here too: its refusal, answered by the caller's
                        # disengage_after_refused_press(), not the held-press confirmation (which
                        # would hold the lock for the switch's bring-up, or, once the port is
                        # released to Stock, send nothing and report a cutout).
                        self._check_engage_block()
                        # Then the app hold that applies now, in the same order as a press that
                        # finds them set (an off-Tonal hold set while this press waited outranks
                        # the step load it first met). One that has cleared meanwhile keeps the
                        # refusal the press first met: it is answered as refused, never as a new
                        # engage.
                        held = self._button_engage_held_now() or held
                        held.off_not_confirmed = await self._disengage_after_held_press_unlocked()
                    raise held
            self._refuse_engage_while_lock_unread()  # an engage; turning off is never refused
        epoch = self._off_epoch
        # A press meant as WEIGHT OFF stays one: it may take the bypass even if a cutoff turned the
        # weight off while it waited (one more disengage, as WEIGHT OFF would send).
        async with self._cmd_lock_or_weight_off_bypass(
            lambda: turns_off or self._toggle_turns_off()
        ) as bypass:
            if bypass:
                # It turns the weight off and the bypass opened while it waited for the lock (a
                # refused button press confirming its disengage took it): a WEIGHT OFF, as above.
                await self._disengage_during_bring_up()
                return self.weight_enabled
            if turns_off or self._toggle_turns_off():
                await self._disable_resistance_unlocked()
            else:
                if from_button:
                    self._check_engage_block()
                    try:
                        self._check_button_engage_allowed()
                    except ButtonEngageHeld as held:
                        held.off_not_confirmed = await self._disengage_after_held_press_unlocked()
                        raise
                self._refuse_enable_after_weight_off(epoch)
                try:
                    await self._enable_resistance_unlocked(from_button)
                except ButtonEngageHeld as held:
                    # Held while the enable's profile write ran: nothing was engaged.
                    held.off_not_confirmed = await self._disengage_after_held_press_unlocked()
                    raise
            return self.weight_enabled

    async def answer_debounced_press(self) -> None:
        """A Smart Handle / Bar press inside the debounce window (MCB_BUTTON_DEBOUNCE_SEC) with no
        mode switch holding engages: never a toggle, and it never engages. While an app holds
        button engages (_button_engage_held_now()) and the weight is off, the board may have
        latched on by itself for it, so it is answered as any held press: the disengage is sent and
        confirmed under the lock, then the hold is raised (ButtonEngageHeld, off_not_confirmed as
        in toggle_resistance()). One that comes while an earlier held press still confirms its
        disengage joins that confirmation with one more WEIGHT OFF, as a press outside the window
        does, and raises nothing: the earlier press reports the outcome. Otherwise (no hold, or the
        weight on) nothing is sent, as before the holds.
        """
        if self._link_lost and not self.mock_mode:
            return  # the reconnect disengages first
        # First, whatever the holds say now: the hold may have cleared while the earlier press still
        # confirms, and this one's latch would fail that confirmation.
        if self._held_press_confirming and self._can_preempt_bring_up():
            await self._disengage_during_bring_up()
            return
        held = self._button_engage_held_now()
        if held is None:
            return
        # Whether the weight is on is read under the lock only: a WEIGHT OFF still being written reads
        # on until its write returns, and the board can latch on for this press after it.
        async with self._cmd_lock:
            # As in toggle_resistance(): a switch that began meanwhile answers it, and the hold
            # that applies now is reported (the one it met if that has cleared since).
            self._check_engage_block()
            if self.weight_enabled and self.state != "FAULT":
                return  # turned on while this waited: never undone here
            held = self._button_engage_held_now() or held
            held.off_not_confirmed = await self._disengage_after_held_press_unlocked()
        raise held

    async def disengage_after_refused_press(self) -> bool:
        """Answer a Smart Handle / Bar press whose engage was refused with a disengage.

        The motor board toggles its latch by itself on a handle button-2 press (see
        _is_accessory_button_press), whatever the daemon decides. An accepted press is answered
        with the daemon's own toggle, so the two agree; a refused one (a mode switch's hold,
        FAULT, the maintenance lock) used to send nothing, and the firmware's
        own engage then stood until the uncommanded-engage guard's grace period ended (~0.5 s,
        felt on a Tonal V1 at the end of a switch to Custom). A refused press leaves the weight
        off (or, after a failed write, in FAULT as possibly on) as far as the daemon is
        concerned, so a disengage only makes the board agree. It changes nothing the daemon has
        recorded (hold_on, as a held cutoff's stop): in FAULT the weight stays counted as possibly
        on (the telemetry fail-safe's, or an unconfirmed switch disengage's), until a disengage
        that is confirmed, or a client's own WEIGHT OFF, clears it. A press held by an app
        (ButtonEngageHeld: an off-Tonal step, an owed attachment or step load) is not answered here:
        toggle_resistance() has already tried to send and confirm its disengage
        (_disengage_after_held_press_unlocked()). Known race (errs safe): an
        explicit enable that takes the command lock between the refusal and this disengage is
        turned off at the board while the record still reads it on; the next toggle is a WEIGHT
        OFF.

        Best effort and never raises: the caller is the button handler, which still has to tell
        the clients. Sends nothing where a write can't help: a lost link (the reconnect
        disengages first; waiting for the lock behind that reconnect would only delay the
        broadcast) and a read-only link
        (swolectl refuses disable too, which would put an idle bridge in FAULT). During a
        bring-up on a usable link the disengage goes past the lock (disable_resistance()), and
        a mode switch never holds disengages, so this can't wait on the switch. Nor is one
        queued behind a release of the port (release_port(), Stock handoff or shutdown, from
        the call on): the release sends its own disengage under the lock and then closes the
        port, so a disengage queued behind it (the lock is first come, first served) would
        normally find no port to write to, and would only hold back the broadcast until the
        release ends (the close can wait behind a running write). While the release holds the
        lock no loop stop starts (_loop_stops_blocked), so the uncommanded-engage guard doesn't
        act either: a latch the board sets on a press after the release's write is left to the
        Stock app, as it was when the queued disengage found the port closed. Where the release
        keeps the port: if it is cancelled while it waits for the lock, the uncommanded-engage
        guard turns off a latch the press set (if the telemetry loop is running); if it stops for
        a telemetry-loop stall exit, the process exits within LOOP_STALL_EXIT_GRACE_SEC and the
        restart disengages first. The bring-up bypass, if usable when the press comes, still goes
        first; it is not checked again later (a bring-up holding the lock sends and confirms its
        own disengage, and the release follows it).

        Refused presses share writes (tonal-dsx.146): every refused press must be answered, however
        close together they come, but a burst of them (or a button the board relays over and
        over) must not queue a burst of writes ahead of a switch's own commands, and each new
        disengage write moves the point a switch's commit needs a newer off sample after. A
        press's latch is turned off by any disengage write that starts after the press came. So a
        press that comes while an earlier refused press's disengage is not yet done waits for it.
        If a disengage write (that one, or any other) started after this press and none is still
        in flight, that write answered the press, and its outcome is the press's one try (as each
        press used to have one: a failed write set FAULT and was logged, and is not retried here,
        so presses never retry one after another on a failing link). The same for an attempt
        begun after the press that sent nothing (the link was lost, say). Otherwise the press
        sends its own, which the presses arriving meanwhile share in turn. So at most one refused
        press's write is in flight and one waits behind it, and each press is answered by an
        attempt made after it. (A press arriving while a write past a bring-up's lock is in flight
        waits for that write to return before sending its own; it used to go out at once. An
        attempt parked on the lock still goes past a bring-up's lock once the bypass opens, see
        _cmd_lock_or_weight_off_bypass().)

        Returns True if a disengage was sent (or one sent after the press answered it).
        """
        # Also where another write answers this press below: a sleep being entered stops.
        self.cancel_sleep_entry()
        if self._refused_press_off_skipped():
            return False
        press_gen = self._off_write_gen  # disengage writes started before this press
        press_seq = self._refused_press_off_seq  # attempts created before this press
        while True:
            earlier, earlier_seq = self._refused_press_off, self._refused_press_off_seq
            if earlier is None or earlier.done():
                break
            # Waits without cancelling it if this press's handler is cancelled.
            await asyncio.wait({earlier})
            if self._off_write_gen != press_gen and not self._off_writes_in_flight:
                # A disengage write started after this press, and none is still going out: it
                # answered this press, and its outcome is this press's one try (a failed one is
                # not retried here: it set FAULT and was logged).
                return not self._off_write_failed
            if earlier_seq > press_seq and not earlier.cancelled():
                # Begun after this press came, so its write (if any) went out after it: this
                # press's one try, whatever its outcome (it logged why it failed or sent nothing).
                return earlier.result()
        off = asyncio.ensure_future(self._send_refused_press_off())
        self._refused_press_off = off
        self._refused_press_off_seq += 1
        return await asyncio.shield(off)

    def _refused_press_off_skipped(self) -> bool:
        """Where a refused press's disengage can't help, log why and return True (see
        disengage_after_refused_press())."""
        if self._link_lost and not self.mock_mode:
            logger.warning("Refused press: motor board link lost, no disengage sent")
            return True
        if self._read_only_link():
            logger.info("Refused press: read-only motor link, no disengage sent")
            return True
        if self._port_releases and not self._can_preempt_bring_up():
            logger.info(
                "Refused press: the motor port is being released (it sends its own disengage), "
                "no disengage queued behind it"
            )
            return True
        return False

    async def _send_refused_press_off(self) -> bool:
        """One refused press's disengage, shared by the presses that wait for it (see
        disengage_after_refused_press()). Checked again here: the link or the port may have
        changed while it waited for an earlier one. Never raises."""
        if self._refused_press_off_skipped():
            return False
        try:
            await self.disable_resistance(hold_on=True)
        except Exception as exc:
            logger.critical("Disengage after a refused button press FAILED: %s", exc)
            return False
        return True

    async def _disengage_after_held_press_unlocked(self) -> bool:
        """Disengage after a refused button engage (caller holds _cmd_lock). Returns False only if
        the board confirmed the weight off (or, without a motor board, the disengage returned); True
        if it is not confirmed off: a disengage sent but not confirmed (the weight is possibly on, in
        FAULT), or none sent (skipped, below), where the board's own latch from the press may be on.

        The motor board latches resistance on by itself on a button-2 press (see
        _is_accessory_button_press), before the daemon decides. Without this, a refused press
        would leave that latch on (at the old step's weight, or on the old attachment) until the
        uncommanded-engage guard clears it after its grace period. Like any button press, the
        refusal waits for the lock (and so for a bring-up in progress) before it is reported.

        Sent in FAULT too, where weight_enabled True only means "possibly on". Skipped when the
        weight was commanded on while the refused press waited for the lock (an app's own engage
        is never undone), in STOCK_MODE or DISCONNECTED (the daemon doesn't drive the motor
        then), and on a read-only link (_read_only_link: like the automatic cutoffs, it would
        only fail and put the bridge in FAULT).

        On the motor board the latch may be on although weight_enabled reads False (the press came
        while the weight was off), and a returned write is no latch reading. So, as in a bring-up,
        the weight counts as possibly on until the board's own telemetry confirms it off: FAULT with
        weight_enabled True from before the write (FAULT, so the uncommanded-engage guard still
        treats a latch that reads on as uncommanded), then the bring-up's
        _send_disengage_after_reconnect(), which waits for fresh samples reading off (up to
        LINK_DISENGAGE_CONFIRM_SEC). Meanwhile WEIGHT OFF, a toggle that turns the weight off, the
        uncommanded-engage guard and the telemetry-loop fail-safe don't wait for the lock
        (_bring_up_active, as during a bring-up); the heartbeat watchdog, bar-tilt and inactivity
        cutoffs hold their disengage, with their timers running, and fire on the next tick if this
        ends in FAULT (see HELD_PRESS_CONFIRM_CAP_SEC). Their writes returning leave weight_enabled
        set (_held_press_confirming): only this confirmation clears it, and after any of them it
        waits for their writes and confirms again from samples received after them (a newer one
        cuts a pass short: see _send_and_confirm_held_press_off()). Those arriving while one of their writes is in flight share the one write that follows it
        (_held_press_off_to_join). All of it, each pass included, must finish within
        HELD_PRESS_CONFIRM_CAP_SEC of the write, and a sample reading the latch on while it drains
        their writes afterwards fails it. As after a bring-up, an enable or toggle that waited for
        the lock meanwhile is refused (_off_epoch). Once confirmed, the bridge is back in
        IDLE_WEIGHT_OFF with the weight off (or stays in FAULT, with the weight off, if it was in
        FAULT before). If the write fails, the board doesn't confirm off in time, a WEIGHT OFF sent
        meanwhile fails or comes after the last confirmation, the telemetry-loop fail-safe enters
        FAULT (even with its stop still waiting for the lock) or sends a disengage meanwhile
        (_fault_events), the latch reads on after it, the shared write record doesn't
        confirm the latest disengage write (_latest_disengage_write_confirmed()), the cap runs out,
        the link is lost meanwhile, or it is cancelled, it stays in FAULT with weight_enabled True:
        /health and the apps report the weight possibly on, and the heartbeat watchdog keeps
        retrying. That lasts until a later WEIGHT OFF's write returns: as for any failed disengage,
        that clears weight_enabled without waiting for telemetry, so /health then reports the weight
        off (how a client's or cutoff's returned WEIGHT OFF reports, on every FAULT path). FAULT
        stays, and in FAULT the uncommanded-engage guard still disengages a latch that reads on. The
        failure is logged and returned (True): the press is then broadcast as
        HELD_PRESS_NOT_CONFIRMED_OFF, never as the hold's own reason, which the apps take to mean
        nothing engaged. A skipped disengage returns True as well (nothing confirmed the latch off;
        on a read-only link the board may have latched on by itself and nothing can turn it off),
        without sending anything or changing the state; except without a motor board (--mock),
        where nothing can latch. Without a motor board (--mock) nothing can latch, so it is a plain
        disengage (a failure of it is returned the same way).
        """
        if self.state in ("STOCK_MODE", "DISCONNECTED") or self._read_only_link():
            # Nothing sent. Without a motor board (--mock) nothing can latch, so the weight is off;
            # on the board the press's own latch may be on and nothing confirmed it off.
            return not self.mock_mode
        if self.weight_enabled and self.state != "FAULT":
            return True  # an app turned the weight on meanwhile: on, and never undone here
        was_state = self.state
        on_board = not self.mock_mode and self._controller is not None
        try:
            if not on_board:
                await self._disable_resistance_unlocked()
                # Without a motor board (--mock) nothing can latch: a returned disengage is off. On
                # hardware with no controller (a bring-up that failed before it made one), nothing
                # reached the board and nothing confirmed its own latch off.
                return not self.mock_mode
            self.state = "FAULT"
            self.weight_enabled = True
            self.last_interaction = time.monotonic()
            # Fault events from here on (a telemetry-loop fail-safe disengage sent meanwhile, see
            # _telemetry_loop_failsafe()) keep FAULT, as after a bring-up.
            fault_events = self._fault_events
            deadline = time.monotonic() + HELD_PRESS_CONFIRM_CAP_SEC
            epoch = self._off_epoch
            self._held_press_confirming = True  # only this confirmation clears weight_enabled
            self._held_press_fault_provisional = was_state != "FAULT"
            self._held_press_display_until = deadline
            self._held_press_follow_up = None
            self._bring_up_offs = []
            # Unlike a bring-up that owns the disengage, this press doesn't silence the
            # telemetry-loop fail-safe: its disengage still goes out, past the lock, and keeps the
            # press in FAULT. (The flag is read only while a bypass is open; a bring-up sets it.)
            self._bring_up_sends_disengage = False
            self._bring_up_active = True  # WEIGHT OFF bypasses _cmd_lock once the link is usable
            watches: list = []  # the latch watch, started before the press's write
            confirmed = False
            try:
                try:
                    if self._link_lost:
                        raise RuntimeError(
                            "Motor board link lost: cannot send disengage until it reconnects "
                            "(the reconnect disengages first)"
                        )
                    # The cap bounds the whole confirmation, each pass included, so none can finish
                    # after it.
                    confirming = asyncio.ensure_future(
                        self._send_and_confirm_held_press_off(epoch, watches)
                    )
                    try:
                        await asyncio.wait(
                            {confirming}, timeout=max(0.0, deadline - time.monotonic())
                        )
                    finally:
                        if not confirming.done():
                            # Past the cap, or this press was cancelled. Its own write runs in a
                            # worker thread (_send_disengage_after_reconnect() finishes it even
                            # when cancelled): keep the lock until that has returned, however
                            # often this is cancelled meanwhile.
                            confirming.cancel()
                            await _finish_even_if_cancelled(
                                asyncio.gather(confirming, return_exceptions=True)
                            )
                    if confirming.cancelled():
                        raise RuntimeError(
                            "disengage not confirmed within "
                            f"{HELD_PRESS_CONFIRM_CAP_SEC:.1f} s of the press"
                        )
                    epoch = confirming.result()  # raises what the confirmation raised
                    confirmed = True
                finally:
                    if not confirmed:
                        # Past the cap, failed or cancelled: the frames stop marking this FAULT as
                        # only the press's own now, not after the drain below (which can outlast
                        # the cap), so the kiosk shows the fault and Recover Motor at once.
                        self._held_press_display_until = 0.0
                    # Close the bypass first: a WEIGHT OFF from here on waits for the lock and runs
                    # right after this press, so the drain below waits only for the writes already
                    # sent; new ones arriving faster than they finish can't keep it going past the
                    # cap. Every WEIGHT OFF sent past the lock meanwhile has finished before this
                    # returns.
                    self._bring_up_active = False
                    try:
                        off_error = await self._end_bring_up_offs()
                    finally:
                        arrived_late = self._off_epoch != epoch
                        # This press turned the weight off (or left it possibly on, in FAULT). An
                        # enable, or a toggle sent while the weight still read possibly on, that
                        # has waited for the lock since must not engage it now, as after a
                        # bring-up.
                        self._off_epoch += 1
            finally:
                self._held_press_confirming = False
                self._held_press_fault_provisional = False
                self._held_press_display_until = 0.0
                latch_on = [self._end_latch_watch(watch) for watch in watches]  # end each one
            latch_seen_on = any(latch_on)
            if off_error is not None:
                raise off_error
            if arrived_late:
                # One went past the lock while the drain above waited for the writes: no samples
                # after its write were checked, so this press can't report off.
                raise RuntimeError("a WEIGHT OFF arrived after the last confirmation")
            if latch_seen_on:
                raise RuntimeError("the board reported its latch on after the last confirmation")
            if time.monotonic() > deadline:  # the drain above can outlast the cap
                raise RuntimeError(
                    "disengage not confirmed within "
                    f"{HELD_PRESS_CONFIRM_CAP_SEC:.1f} s of the press"
                )
            if self._link_lost or self._controller_link_dead():
                # Lost while it waited (the telemetry loop declares it without the lock): the
                # board's last samples prove nothing now. Stay in FAULT for the reconnect, which
                # disengages first, as a bring-up does.
                raise RuntimeError("motor board link lost while confirming the disengage")
            if self._fault_events != fault_events:
                # As after a bring-up (_bring_up_link_unlocked()): the telemetry-loop fail-safe
                # entered FAULT or sent a disengage meanwhile (its stop may still wait for the
                # lock), so FAULT stays until a re-init.
                raise RuntimeError(
                    "the telemetry-loop fail-safe entered FAULT or sent a disengage meanwhile"
                )
            if not self._latest_disengage_write_confirmed():
                # The shared write record, as a bring-up's commit checks it: every disengage
                # write has returned (a cancelled caller's included), none failed since, and the
                # newest sample reads the latch off and was provably sent after the latest one.
                raise RuntimeError("the latest disengage write is not confirmed by a newer sample")
        except BaseException as exc:
            self.weight_enabled = True
            self.state = "FAULT"
            if not isinstance(exc, Exception):
                raise  # cancelled: still not confirmed off
            logger.critical("Disengage after a refused button engage NOT confirmed: %s", exc)
            return True
        self._mark_disengaged()
        if was_state != "FAULT":
            self.state = "IDLE_WEIGHT_OFF"
        return False

    async def _send_and_confirm_held_press_off(self, epoch: int, watches: list) -> int:
        """Send the held press's disengage and wait for the board to confirm it; then, while a
        WEIGHT OFF (or cutoff) has gone past the lock meanwhile (each bumps _off_epoch), wait for
        those writes and confirm again from samples received after them: such a write may still
        be in flight, or land after the samples that confirmed this one, and the latch may have
        been set again since. Returns the _off_epoch the last confirmation covers. The caller
        bounds the whole of it (HELD_PRESS_CONFIRM_CAP_SEC).

        Before its write it starts a latch watch, appended to `watches` at once (the caller ends
        it, however this ends), which records every frame continuously, across the
        confirmations' own captures. Right after the last confirmation, with no await in between,
        it marks the watch with the tap's drained_seq(): every frame recorded after the
        confirmation's last look counts. The caller still drains the writes sent past the lock,
        which can yield to the event loop, and a frame reading the latch on from that look on,
        even one that reads off again before the watch ends, must fail the press.

        A pass stops early (_OffConfirmationSuperseded) as soon as a WEIGHT OFF goes past the
        lock while it waits, and the loop confirms again from that write: on a held step, the next
        press on the handles comes as such a WEIGHT OFF (the weight reads possibly on meanwhile),
        and the board latches that press on by itself, so the latch can read on again before the
        WEIGHT OFF's write lands. Without this, the pass would count that latch against its own,
        older write and run out its window (LINK_DISENGAGE_CONFIRM_SEC from that write), failing
        the press into FAULT although the newer write then turns the board off. The newer write is
        confirmed the same way, from samples received after it; the cap still bounds the whole
        confirmation, and a latch that stays on still fails it."""
        watch = self._start_latch_watch()
        watches.append(watch)

        def superseded() -> bool:
            return self._off_epoch != epoch  # the epoch of the pass now running

        try:
            if not await self._send_disengage_after_reconnect(superseded):
                raise RuntimeError("no disengage could be sent, so none was confirmed")
        except _OffConfirmationSuperseded:
            pass  # confirmed below, from the newer write
        while self._off_epoch != epoch:
            epoch = self._off_epoch
            await self._wait_for_offs_past_the_lock()
            try:
                await self._confirm_board_off_from_now(superseded)
            except _OffConfirmationSuperseded:
                pass  # another one went past the lock meanwhile: confirm from it
        # Close the bypass in the same step as the last check (the caller's finally closes it
        # too): a WEIGHT OFF handled before the caller resumes waits for the lock and runs right
        # after this press, rather than going past it and failing it as arriving late.
        self._bring_up_active = False
        tap = watch[1]
        watch[2] = tap.drained_seq() if tap is not None else 0
        return epoch

    def _start_latch_watch(self) -> list:
        """Start recording the board's latch from every frame received from now on, in the tap's
        watch buffer (see _end_latch_watch). Returns [controller, tap, cutoff]: the cutoff, set
        once the press's last confirmation has finished, is the tap's drained_seq() then (None
        while unconfirmed)."""
        ctrl = self._controller
        tap = self._latch_tap_for(ctrl)
        if tap is not None:
            tap.watch_start()
        return [ctrl, tap, None]

    def _end_latch_watch(self, watch: list) -> bool:
        """Stop a _start_latch_watch() watch. True unless every frame it recorded after its cutoff
        (after the last confirmation's last look), and the newest sample now, read the latch off;
        also True while it has no cutoff (never confirmed). The newest sample counts even if it
        came before the cutoff: a latch that read on stays on until a disengage."""
        ctrl, tap, cutoff = watch
        if tap is None:
            newest = getattr(ctrl, "telemetry", None)
            latches = []
        else:
            # One step: the watched frames, the newest sample and the stop, so a frame can't be
            # recorded after the read and then dropped.
            samples, newest = tap.watch_finish()
            latches = [latch for seq, latch, _s in samples if cutoff is None or seq > cutoff]
        if cutoff is None:
            return True
        latches.append(getattr(newest, "device_enabled", None))
        return any(latch is not False for latch in latches)

    async def _wait_for_offs_past_the_lock(self) -> None:
        """Wait for the WEIGHT OFF writes sent past the lock so far, without ending that bypass
        (_end_bring_up_offs() does, and reports their failures). Shielded: if the caller is
        cancelled, the writes run on and _end_bring_up_offs() still waits for them."""
        offs = list(self._bring_up_offs)
        if offs:
            await asyncio.shield(asyncio.gather(*offs, return_exceptions=True))

    async def _confirm_board_off_from_now(
        self, superseded: Optional[Callable[[], bool]] = None
    ) -> None:
        """Wait for the board to report its latch off in samples received from now on (no write
        is sent); raises as _wait_for_board_resistance_off() does if it doesn't (``superseded``
        as there)."""
        ctrl = self._controller
        tap = self._latch_tap_for(ctrl)
        # Taken after the writes it follows have returned (_wait_for_offs_past_the_lock()): only
        # samples the board provably sent after now count (see _RxOrder).
        mark = _rx_mark(ctrl)
        if tap is not None:
            tap.start()
        try:
            await self._wait_for_board_resistance_off(ctrl, mark, tap, superseded)
        finally:
            if tap is not None:
                tap.stop()

    async def set_accessory(self, accessory: str, require_disengaged: bool = False) -> None:
        """Set the selected accessory (HANDLES, BAR, ROPE, ANKLE_STRAPS, BODYWEIGHT).

        Changing the attachment while resistance is on turns resistance off first, so a switch
        away from BAR can't drop the bar-tilt cutout mid-set. If that WEIGHT OFF returns without
        reporting the weight off (a stuck loop stop was cancelled into FAULT while it ran), the
        change is refused (MotorLoadRefused "ENGAGED"): the weight may still be on, so the
        attachment stays. Re-selecting the current attachment changes nothing.

        With ``require_disengaged`` it is instead refused (MotorLoadRefused) while the weight is
        engaged or the motor board link is lost, checked under the command lock: an app load
        neither changes the attachment nor ends the lifter's set.
        """
        normalized = accessory.upper().strip()
        if normalized not in VALID_ACCESSORIES:
            raise ValueError(f"Unsupported accessory: {accessory}")
        if require_disengaged:  # refuse now, don't queue behind a reconnect
            self._check_disengaged_for_load()
        async with self._cmd_lock:
            if require_disengaged:
                self._check_disengaged_for_load()
            if normalized != self.active_accessory and self.weight_enabled:
                logger.info(
                    "Accessory change %s -> %s: disengaging resistance first",
                    self.active_accessory,
                    normalized,
                )
                await self._disable_resistance_unlocked()
                if self.weight_enabled:
                    # Its write returned without reporting the weight off (a stuck loop stop was
                    # cancelled into FAULT while it ran): the weight is still possibly on, so the
                    # attachment stays, and with it the bar-tilt cutout. The WEIGHT OFF was sent.
                    raise MotorLoadRefused(
                        "ENGAGED",
                        "Refused: the weight may still be on (FAULT) after the WEIGHT OFF sent "
                        "for the attachment change; the attachment is unchanged",
                    )
            self.active_accessory = normalized
            if normalized != "BAR":
                self._bar_tilt_start_time = None

    def _check_button_engage_allowed(self) -> None:
        """Raise OffTonalStepRefused while an app shows an off-Tonal step, else
        StepLoadPendingRefused while an app holds button engages for a pending step load, else
        ButtonEngageRefused while a declared expected attachment isn't the active one.

        toggle_resistance() checks a mode switch's hold (_check_engage_block(),
        ModeSwitchEngageRefused) before this, so a press during a switch is reported as
        MODE_SWITCH_IN_PROGRESS and answered by disengage_after_refused_press(), never by the
        held-press confirmation under the lock (which would queue behind a release of the port).
        Order (DECISIONS.md section 8): MODE_SWITCH_IN_PROGRESS, OFF_TONAL_STEP,
        STEP_LOAD_PENDING, ACCESSORY_PENDING.

        The off-Tonal hold is checked first of the app holds: no step load or attachment landing would make an
        engage right on a step done off the Tonal, so that is what the lifter needs to hear about.
        The step-load hold comes before the attachment: the kiosk also declares the attachment of
        the step load it owes, and that attachment only lands with the load.
        """
        held = self._button_engage_held_now()
        if held is not None:
            raise held

    def _button_engage_held_now(self) -> Optional[ButtonEngageHeld]:
        """The refusal _check_button_engage_allowed() raises now (the first app hold that applies,
        in its order), or None while no app holds button engages."""
        if self.off_tonal_step_held:
            return OffTonalStepRefused()
        if self.step_load_hold:
            return StepLoadPendingRefused()
        expected = self.expected_accessory
        if expected is not None and expected != self.active_accessory:
            return ButtonEngageRefused(expected, self.active_accessory)
        return None

    def set_button_engage_hold(self, held: object) -> None:
        """Hold (True) or release (False) handle / bar button engages while an app owes a step load.

        Opt-in: without a hold (or a declared attachment, see set_expected_accessory) button
        presses engage as before. Applied at once, so a press already waiting for the command
        lock is held by it too (it checks again under the lock). Changes no weight, mode or
        attachment: a press that turns the weight off, and an app's own ``toggle_weight`` /
        ``enable_weight``, are never held. In memory only. Anything but a bool raises ValueError
        and leaves the hold unchanged.
        """
        if not isinstance(held, bool):
            raise ValueError("held must be true or false")
        if held != self.step_load_hold:
            logger.info(
                "Button engage hold %s -> %s (weight %s)",
                self.step_load_hold,
                held,
                "on" if self.weight_enabled else "off",
            )
        self.step_load_hold = held

    def _check_engage_block(self) -> None:
        """Raise ModeSwitchEngageRefused while begin_engage_block() holds engages, or (its
        MotorAsleepEngageRefused) while the motor is asleep or waking."""
        if self.state == "SLEEPING" or self._waking:
            raise MotorAsleepEngageRefused(waking=self._waking)
        if self._engage_blocks:
            raise ModeSwitchEngageRefused(self._engage_blocks[-1])

    @property
    def engage_block_reason(self) -> Optional[str]:
        """Why engages are held right now (e.g. a mode switch, or a wake from sleep), or None."""
        if self._waking and not self._engage_blocks:
            return "wake from sleep"
        return self._engage_blocks[-1] if self._engage_blocks else None

    def begin_engage_block(self, reason: str) -> None:
        """Refuse every engage (ModeSwitchEngageRefused) until the matching end_engage_block().

        Checked in _enable_resistance_unlocked(), under the command lock, so it covers the
        WebSocket, REST and button paths, including an enable already waiting for the lock.
        Disengages are never held. Blocks nest: each begin needs its own end.
        """
        self._engage_blocks.append(reason)
        logger.warning("Engage held: %s", reason)

    def end_engage_block(self, reason: str) -> None:
        """Release one begin_engage_block(reason); engages work again once none are left."""
        try:
            self._engage_blocks.remove(reason)
        except ValueError:
            logger.error("end_engage_block(%r) without a matching begin", reason)
            return
        if not self._engage_blocks:
            logger.info("Engage hold released (%s)", reason)

    async def _stop_loop_and_close_port_unlocked(self, what: str) -> None:
        """Stop the telemetry loop and close the port, for a release to Stock mode or Deep sleep
        (caller holds _cmd_lock, has seen to the disengage, and got begin_release()'s yes)."""
        # Stopping the loop ends its ticks, but the watchdog stays armed until the port is
        # closed, paused like a reconnect: a close stuck behind a hung disengage write
        # still ends in the stall exit (see LoopStallWatchdog.begin_release()).
        with self._loop_stall.pause():
            if self._loop_task and not self._loop_task.done():
                self._loop_task.cancel()
                try:
                    await self._loop_task
                except asyncio.CancelledError:
                    pass
            self._loop_task = None

            if self._controller:
                await _invoke_controller(self._controller.close)
                self._controller = None
        if not self._loop_stall.disarm():
            # The watchdog committed to exit while the port was closing: the process exits
            # next, so the release must not count as done (no Stock launch).
            raise RuntimeError(
                "The daemon is restarting after a telemetry-loop stall during the motor "
                "%s (WEIGHT OFF attempted)" % what
            )
        # Link-loss state belonged to the controller just closed; the next initialize()
        # (switch_to_custom) opens a fresh link and must not start in recovery.
        self._link_lost = False
        self._link_io_errors = 0

    # ---- Deep sleep -------------------------------------------------------------------------

    @property
    def sleep_modes(self) -> list:
        """The sleep modes this daemon offers on this machine, for /health: ["deep"], or none on a
        Tonal other than the V1 (untested), a read-only link (it can't turn the weight off) or a
        board that has not answered about its Timed Weight Off."""
        if self.machine_limits.model != TONAL1 or self._read_only_link():
            return []
        if not self.mock_mode and not self._timed_off_supported:
            return []
        return ["deep"]

    @property
    def supervised(self) -> bool:
        """Whether this daemon is watching the motor board right now (/health)."""
        if self.state in ("SLEEPING", "STOCK_MODE", "DISCONNECTED") or self._link_lost:
            return False
        return self.mock_mode or self._controller is not None

    def _check_can_sleep(self) -> None:
        """Raise SleepRefused unless the motor is idle, live, verified and nobody else's."""
        why = None
        if not self.sleep_modes:
            why = "not supported on this Tonal"
        elif self._maintenance_lock_active() or self._maintenance_lock_restoring:
            why = "a system update holds the motor"
        elif self._port_releases:
            why = "the motor port is being released"
        elif self._waking:
            why = "the motor is waking up"
        elif self._sleep_entry_cancelled:
            why = "a wake was asked for meanwhile"
        elif self._weight_offs_running:
            why = "a WEIGHT OFF is in progress"
        elif self._link_lost or (not self.mock_mode and self._controller is None):
            why = "no motor board link"
        elif self.state != "IDLE_WEIGHT_OFF" or self.weight_enabled:
            why = "the weight is not known to be off (%s)" % self.state
        elif not self.mock_mode and self.firmware_status()["firmware_problem"] is not None:
            why = "the motor firmware is not verified"
        elif self._hardware_reports_engaged():
            why = "the motor board reads its weight on"
        if why is not None:
            raise SleepRefused("Sleep refused: %s" % why)

    async def enter_sleep(self) -> None:
        """Deep sleep: let go of the motor port, so the tablet can cut the board's USB power when
        its screen goes off and the board parks its power stage, as with the Stock app.

        Only once the board itself has confirmed resistance off, holds the minimum-weight profile
        and reads its Timed Weight Off on: from here until the wake the daemon watches nothing, and
        a handle press the board handles by itself engages the profile it holds. A press and a pull
        can still give that weight while the cable moves; the board is to take it off once the
        cable is still (not yet tried on a device). Anything short of all that raises SleepRefused
        and the motor stays awake and supervised, with the feature switched off again. The caller
        holds engages and mode switches meanwhile (ModeSwitcher.sleep_motor())."""
        if self.state == "SLEEPING" and not self._waking:
            return
        entry = self._sleep_entry = asyncio.get_running_loop().create_future()
        try:
            await self._enter_sleep()
        finally:
            self._sleep_entry = None
            self._sleep_entry_cancelled = False
            entry.set_result(None)

    async def _enter_sleep(self) -> None:
        self._check_can_sleep()
        self._sleep_screen_off_due = None
        if not self.mock_mode:
            try:
                confirmed = await self.disengage_and_confirm(minimum_profile=True)
            except Exception as exc:
                raise SleepRefused("Sleep refused: WEIGHT OFF failed (%s)" % exc) from exc
            if not confirmed:
                raise SleepRefused("Sleep refused: the board did not confirm the weight off")
        async with self._cmd_lock:
            self._check_can_sleep()
            try:
                if not self.mock_mode:
                    await self._prepare_board_for_sleep_unlocked()
                self._loop_stops_blocked = True
                self._retire_link_stops("motor going to sleep")
                try:
                    if not self._loop_stall.begin_release():
                        raise SleepRefused("Sleep refused: the daemon is restarting")
                    self._sleep_node = self._motor_port_node()
                    try:
                        await self._stop_loop_and_close_port_unlocked("sleep")
                    except BaseException as exc:
                        # No telemetry loop any more, and a port in an unknown state: take the link
                        # for lost, so the loop reconnects (disengage first) instead of sleeping.
                        self.weight_enabled = True
                        await self._on_link_lost("closing the port for sleep failed: %s" % exc)
                        self._ensure_hardware_loop()
                        raise
                    self.state = "SLEEPING"
                    # No telemetry any more: nothing can clear a start-point notice later.
                    self._forget_start_point()
                finally:
                    self._retire_link_stops("motor going to sleep")
                    self._loop_stops_blocked = False
                if self._sleep_entry_cancelled or self._weight_off_bypass_waiters:
                    # A wake, a mode switch or a WEIGHT OFF came while the port was closing. Wake now,
                    # even if whoever asked has given up, and say no: the caller of a refused sleep
                    # leaves the board its power.
                    self._start_wake("asked for while going to sleep")
                    raise SleepRefused("Sleep refused: a wake was asked for meanwhile")
                if not self.mock_mode:
                    # The caller turns the screen off when it hears "asleep".
                    self._sleep_screen_off_due = time.monotonic() + SLEEP_SCREEN_OFF_GRACE_SEC
                self._stop_sleep_watch()
                self._sleep_watch_task = asyncio.create_task(self._sleep_watch(self._sleep_node))
            except BaseException:
                # Refused or failed with the port still open: the feature off again now. Without a
                # port, the wake's or reconnect's bring-up does it, and no engage goes before.
                if self._timed_off_pending and self._controller and not self._link_lost:
                    await self._undo_timed_off_unlocked()
                raise
        logger.warning(
            "Motor asleep: weight confirmed off, %.1f lb profile confirmed, port released. The daemon "
            "watches nothing until it wakes; the board's Timed Weight Off is %s. A handle press and "
            "a pull can still give that weight while the cable moves.",
            self.target_weight_lb,
            "off (mock)" if self.mock_mode else "on (%d ms)" % TIMED_OFF_DELAY_MS,
        )
        self._emit_event({"type": "motor_sleep", "status": "asleep", "timestamp": time.time()})

    async def _prepare_board_for_sleep_unlocked(self) -> None:
        """The last steps before the port closes: the minimum profile written and echoed by the
        board (a write has no acknowledgement, and the board engages a handle press with the
        profile it holds), a sample the board sent after it that reads the latch off, and the
        board's Timed Weight Off switched on and read back."""
        ctrl = self._controller
        if not callable(getattr(ctrl, "configure_resistance", None)) and not callable(
            getattr(ctrl, "set_profile", None)
        ):
            raise SleepRefused("Sleep refused: the motor takes no resistance profile")
        while self._profile_echo.since_write < SLEEP_PROFILE_QUIET_SEC:
            if self._sleep_entry_must_stop():
                self._check_ready_to_sleep()
            await asyncio.sleep(0.01)
        await self._sample_sent_after(ctrl, _rx_mark(ctrl), "before")
        for _ in range(SLEEP_PROFILE_WRITES):
            # Right before each write, with no wait between: never to a board that reads on (a press
            # the waits above ended with), nor once something else stopped the sleep.
            self._check_ready_to_sleep()
            try:
                await self._send_minimum_profile_unlocked(ctrl)
            except Exception as exc:
                raise SleepRefused(
                    "Sleep refused: the minimum-weight profile was not written (%s)" % exc
                ) from exc
            after_write = _rx_mark(ctrl)
            if await self._sleep_profile_echoed():
                break
        self._check_sleep_profile()
        await self._sample_sent_after(ctrl, after_write, "after")
        self._check_ready_to_sleep()
        await self._switch_timed_off_on(ctrl)
        self._check_ready_to_sleep()
        self._check_sleep_profile()

    async def _sample_sent_after(self, ctrl: Any, mark: Any, when: str) -> None:
        """Waits for a motor sample the board sent after ``mark``. Raises SleepRefused without one,
        or as soon as something else stops the sleep."""
        rx = _rx_order_of(ctrl)
        deadline = time.monotonic() + SLEEP_FRESH_SAMPLE_WAIT_SEC
        while rx is None or not rx.after(getattr(ctrl, "telemetry", None), mark):
            if self._sleep_entry_must_stop():
                self._check_ready_to_sleep()
            if rx is None or time.monotonic() >= deadline:
                raise SleepRefused(
                    "Sleep refused: no motor telemetry %s the profile write" % when
                )
            await asyncio.sleep(0.01)

    async def _sleep_profile_echoed(self) -> bool:
        """Waits a moment for the board to echo the profile just written. Raises SleepRefused as
        soon as something else stops the sleep."""
        deadline = time.monotonic() + SLEEP_PROFILE_ECHO_WAIT_SEC
        while not self._profile_echo.held_confirmed:
            if self._sleep_entry_must_stop():
                self._check_ready_to_sleep()
            if time.monotonic() >= deadline:
                return False
            await asyncio.sleep(0.01)
        return True

    def _check_sleep_profile(self) -> None:
        """Raise SleepRefused unless the board's newest echo is the profile written last. Without
        one the board may still hold the lifter's last weight, for a press nobody watches. Asked
        again after the Timed Weight Off answers: every echo of an earlier write is in by then."""
        if not self._profile_echo.held_confirmed:
            raise SleepRefused(
                "Sleep refused: the board did not confirm the minimum-weight profile (%s)"
                % self._profile_echo.state
            )

    def _sleep_entry_must_stop(self) -> bool:
        """Something came up that ends a wait of sleep entry at once."""
        return (
            self._sleep_entry_cancelled
            or self._weight_off_waits()
            or self._hardware_reports_engaged()
            or self._controller_link_dead()
        )

    def _check_ready_to_sleep(self) -> None:
        """State, link and latch may have changed during sleep entry's awaits."""
        self._check_can_sleep()
        if self._weight_off_bypass_waiters:
            # Don't sleep over a WEIGHT OFF that waits for this lock (e.g. a handle press that was
            # just refused): it goes out next, on the live link.
            raise SleepRefused("Sleep refused: a WEIGHT OFF is waiting")
        if self._controller_link_dead() or not self._latest_disengage_write_confirmed():
            raise SleepRefused("Sleep refused: the board did not confirm the weight off")

    async def _undo_timed_off_unlocked(self) -> None:
        """A sleep that was armed and then refused: the feature off again, but only with the weight
        confirmed off. While it may be on (e.g. a handle press latched it) the feature stays on:
        it only takes weight off, and it stays pending."""
        if self._hardware_reports_engaged() or not self._latest_disengage_write_confirmed():
            return
        await self._switch_timed_off_off(self._controller, self._timed_off_must_wait)

    def _timed_off_must_wait(self) -> bool:
        """Ends switching Timed Weight Off off: a WEIGHT OFF or press goes first, and with the
        board's latch on (a handle press meanwhile) the feature stays on."""
        return self._weight_off_waits() or self._hardware_reports_engaged()

    async def _weight_reads_off(self) -> bool:
        """The weight is confirmed off, by a sample that came after this was asked: the last
        disengage may be long ago, and the board may have latched on since. Waits a moment for it,
        but not with the weight on or a WEIGHT OFF waiting."""
        before = getattr(self._controller, "telemetry", None)
        deadline = time.monotonic() + SLEEP_FRESH_SAMPLE_WAIT_SEC
        while not self.weight_enabled and not self._timed_off_must_wait():
            if (
                getattr(self._controller, "telemetry", None) is not before
                and self._latest_disengage_write_confirmed()
            ):
                return True
            if time.monotonic() >= deadline:
                break
            await asyncio.sleep(0.01)
        return False

    def _start_clearing_timed_off(self) -> None:
        """Caller holds _cmd_lock, so a task still running from an earlier press isn't writing: a
        new one takes over, with its own time and on this link."""
        if self._timed_off_clear_task is not None:
            self._timed_off_clear_task.cancel()
        self._timed_off_clear_task = asyncio.ensure_future(
            self._clear_timed_off_once_off(self._controller)
        )

    async def _clear_timed_off_once_off(self, ctrl: Any) -> None:
        """After an engage refused because the weight was on with Timed Weight Off still on: the
        feature off as soon as the board reads off. The board latches on by itself for every handle
        press, before the daemon hears of it, so without this every press would be refused."""
        deadline = time.monotonic() + TIMED_OFF_CLEAR_WAIT_SEC
        try:
            while (
                self._timed_off_pending
                and ctrl is self._controller
                and time.monotonic() < deadline
            ):
                await asyncio.sleep(0.05)  # first: the press's own disengage goes out now
                if self.state != "IDLE_WEIGHT_OFF" or not self._board_disengage_confirmed():
                    continue
                async with self._cmd_lock:
                    if (
                        ctrl is not self._controller
                        or self.state != "IDLE_WEIGHT_OFF"
                        or not self._timed_off_pending
                        or self._timed_off_must_wait()
                    ):
                        continue
                    await self._undo_timed_off_unlocked()
                    if not self._timed_off_must_wait():
                        return  # the board had its say: no more until the next engage
        except Exception as exc:  # still pending: the next engage tries again
            logger.warning("Could not switch the auto weight-off off after a press: %s", exc)

    def _weight_off_waits(self) -> bool:
        """A WEIGHT OFF or a press waits for _cmd_lock: no feature writes ahead of it, and no wait
        for the board's answer. One that goes past a bring-up's lock is not waiting."""
        return bool(self._weight_off_bypass_waiters) or (
            self._weight_offs_running > 0 and not self._can_preempt_bring_up()
        )

    def _note_timed_off_frame(self, payload: bytes) -> None:
        """Reader thread: an 0x102C frame. Only feature 6's state or error answers count, never its
        countdown events (second word 5, 6 or 2) or another feature's frames."""
        reply: Optional[Tuple[int, int]] = None
        words = struct.unpack_from("<4H", payload) if len(payload) >= 8 else ()
        if words[0::2] == (TIMED_OFF_FEATURE, 0x12):
            enabled, delay_ms = words[1::2]
            if enabled not in (0, 1):
                return
            self._timed_off_supported = True
            if enabled:
                self._timed_off_pending = True
            reply = (enabled, delay_ms)
        elif payload != struct.pack("<3H", TIMED_OFF_FEATURE, 3, 0):
            return
        self._timed_off_owed_until = 0.0
        replies = self._timed_off_replies
        if replies is not None:
            replies.append(reply)  # None: an error answer

    async def _timed_off_exchange(
        self, ctrl: Any, request: tuple, abort: Callable[[], bool]
    ) -> Optional[Tuple[int, int]]:
        """Send ``request`` and return the first answer received from then on, or None (an error
        answer, a failed write, no answer in time, or ``abort``: the caller checks it before the
        write). Caller holds _cmd_lock.

        The answer to a set and to a read look alike, so while an earlier request's answer is
        still owed, this one is not sent: it would be taken for this one's."""
        while time.monotonic() < self._timed_off_owed_until:
            if abort():
                return None
            await asyncio.sleep(0.01)
        replies: list = []
        self._timed_off_replies = replies
        try:
            message_type, payload = request
            self._timed_off_owed_until = time.monotonic() + TIMED_OFF_OWED_SEC
            await _finish_even_if_cancelled(
                _invoke_controller(ctrl.send_raw, message_type, payload, destination=1)
            )
            deadline = time.monotonic() + TIMED_OFF_REPLY_WAIT_SEC
            while not replies:
                if abort() or time.monotonic() >= deadline:
                    return None
                await asyncio.sleep(0.01)
            return replies[0]
        except Exception as exc:
            logger.warning("Motor board Timed Weight Off request failed: %s", exc)
            self._timed_off_write_failed = True
            return None
        finally:
            self._timed_off_replies = None

    def _can_ask_timed_off(self, ctrl: Any) -> bool:
        """``ctrl`` can send the request and hand us the answer, and motor commands are allowed."""
        return (
            not self.mock_mode
            and self._motor_commands_allowed()
            and callable(getattr(ctrl, "send_raw", None))
            and callable(getattr(ctrl, "add_frame_callback", None))
        )

    @staticmethod
    def _timed_off_set(enabled: bool) -> tuple:
        payload = struct.pack("<4H", TIMED_OFF_FEATURE, int(enabled), 2, TIMED_OFF_DELAY_MS)
        return MSG_TIMED_OFF_SET, payload

    async def _switch_timed_off_on(self, ctrl: Any) -> None:
        """For sleep entry: on, then read back. Raises SleepRefused unless the board reads it on
        with our delay; the caller switches it off again."""
        if not self._can_ask_timed_off(ctrl):
            raise SleepRefused("Sleep refused: the board's auto weight-off can't be set")

        abort = self._sleep_entry_must_stop
        self._timed_off_pending = True  # from before the write until the board reads it off
        # The set is answered too: taken first, so it isn't mistaken for the read's answer.
        reply = None
        if not abort():
            await self._timed_off_exchange(ctrl, self._timed_off_set(True), abort)
        if not abort():
            reply = await self._timed_off_exchange(ctrl, TIMED_OFF_READ, abort)
        self._check_ready_to_sleep()  # an aborted wait: say why
        if reply != (1, TIMED_OFF_DELAY_MS):
            raise SleepRefused("Sleep refused: the board did not confirm its auto weight-off")

    async def _switch_timed_off_off(self, ctrl: Any, abort: Callable[[], bool]) -> bool:
        """Switch the board's Timed Weight Off off and read it back (caller holds _cmd_lock, and
        the weight is confirmed off). True: it reads off, or a board whose verified firmware is not
        known to have it stayed silent through attempts nothing cut short, with every write gone
        out (other boards or firmware: nothing to hold
        engages for, and Deep sleep is not offered). Also True where nothing can be asked (mock,
        read-only, a controller without raw frames). False: still pending, so the next engage
        tries again; left on, it only ever takes weight off."""
        if not self._can_ask_timed_off(ctrl):
            return True
        self._timed_off_pending = True

        def absent() -> bool:
            # No version (not verified on this link) says nothing. No setup turns the weight on
            # like that: such a bring-up ends in FAULT.
            versions = (None,) + TIMED_OFF_FIRMWARE
            return not self._timed_off_supported and self._firmware_version not in versions

        self._timed_off_write_failed = False
        for _ in range(1 if absent() else TIMED_OFF_CLEAR_ATTEMPTS):
            if abort():
                return False
            answer = await self._timed_off_exchange(ctrl, self._timed_off_set(False), abort)
            if abort():
                return False
            if answer is None and absent():
                continue  # a board without the feature: no second wait for the read
            reply = await self._timed_off_exchange(ctrl, TIMED_OFF_READ, abort)
            if reply is not None and reply[0] == 0:
                self._timed_off_pending = False
                return True
        if abort():
            return False
        if absent() and not self._timed_off_write_failed:
            self._timed_off_pending = False
            logger.warning(
                "The motor board did not answer about Timed Weight Off: Deep sleep not offered"
            )
            return True
        logger.critical(
            "The motor board has NOT confirmed Timed Weight Off is off: it could drop the weight "
            "during a still hold, so engages are refused until it does"
        )
        return False

    def _motor_port_node(self) -> Optional[Tuple[str, int, int, int]]:
        """The motor port's device node (path, inode, owner, mode), or None while there is none.
        A stat only. A board that went away and came back between two looks has a new node."""
        candidates = [self._configured_port] + sorted(glob.glob("/dev/ttyACM*"))
        for path in candidates:
            try:
                st = os.stat(path)
            except OSError:
                continue
            return (path, st.st_ino, st.st_uid, st.st_mode)
        return None

    def _sleeping_frame(self) -> dict:
        """Tells clients the daemon is alive and the motor asleep. Marked as a snapshot, which
        clients never take for the motor's current state: nobody is reading the board."""
        frame = TelemetryFrame(
            target_weight_lb=self.target_weight_lb,
            profile_mode=self.profile_mode,
            modifier_pct=self.modifier_pct,
            rep_count=self.rep_count,
            accessory=self.active_accessory,
            arm_positions=self._hardware_arm_positions,
            motor_state="SLEEPING",
        )
        return dict(frame.model_dump(), snapshot=True)

    async def _sleep_watch(self, node: Optional[Tuple[str, int, int, int]]) -> None:
        """While asleep: wake the motor when its port comes back (the screen came on, whatever
        turned it on), or if the port never went away. ``node`` is the port as it was released."""
        gone = False
        since = time.monotonic()
        while self.state == "SLEEPING":
            self._emit_event(self._sleeping_frame())
            await asyncio.sleep(SLEEP_WATCH_INTERVAL_SEC)
            if self.mock_mode or self.state != "SLEEPING":
                continue
            now = self._motor_port_node()
            if now is None:
                if not gone:
                    logger.info("Asleep: the motor board's USB power is off")
                gone = True
                continue
            if gone or now != node:
                why = "the motor port came back"
            elif time.monotonic() - since >= SLEEP_POWER_OFF_WAIT_SEC:
                why = "the motor board never lost its USB power"
            else:
                continue
            try:
                await self.wake_from_sleep(why)
            except Exception as exc:
                logger.critical("Waking the motor failed: %s", exc)
            return

    def _stop_sleep_watch(self) -> None:
        task, self._sleep_watch_task = self._sleep_watch_task, None
        if task is not None:
            task.cancel()

    def cancel_sleep_entry(self) -> None:
        """Stop a sleep that is still being entered: enter_sleep() then raises SleepRefused, with
        the motor awake, or asleep if the port was closing already (the caller wakes it)."""
        if self._sleep_entry is not None:
            self._sleep_entry_cancelled = True

    async def wake_from_sleep(self, reason: str, screen_stays_on: bool = False) -> bool:
        """Bring the motor back from Deep sleep: a bring-up that disengages first, waits for the
        board to confirm off and checks its firmware, as after a link loss. Engages are refused
        until it is done. True if this call woke it (or joined a wake), False if it wasn't asleep.
        Raises if the bring-up failed: the bridge is then in FAULT, and reconnecting if there was
        no link. One wake at a time; it runs on if its caller is cancelled.

        While the motor is still going to sleep it stops that, or wakes it right after if the port
        is closing already: a wake is never answered "awake" just before the motor sleeps.

        Just after it went to sleep the app's screen-off may still be on its way, so the wake lets
        that happen first and then turns the screen on again. ``screen_stays_on``: the caller knows
        that no screen-off is coming (it never sent one), so there is nothing to wait for."""
        entry = self._sleep_entry
        if entry is not None:
            before = self._wake_task
            self.cancel_sleep_entry()
            await asyncio.shield(entry)
            woke = self._wake_task
            if woke is not None and woke is not before:
                # The entry woke it itself: its outcome is this caller's, also when already over.
                await asyncio.shield(woke)
                return True
        if screen_stays_on:
            self._sleep_screen_off_due = None  # also ends a wait already running
        task = self._wake_task
        if task is None or task.done():
            if self.state != "SLEEPING":
                return False
            task = self._start_wake(reason)
        await asyncio.shield(task)
        return True

    def _start_wake(self, reason: str) -> asyncio.Task:
        self._waking = True
        task = self._wake_task = asyncio.ensure_future(self._wake(reason))
        # A caller that was cancelled doesn't read the outcome; _wake() has logged it.
        task.add_done_callback(lambda t: t.cancelled() or t.exception())
        return task

    async def _wake(self, reason: str) -> None:
        logger.warning("Waking the motor: %s", reason)
        started = time.monotonic()
        # Before anything can fail: clients hear that the daemon is on the board again.
        self._emit_event({"type": "motor_sleep", "status": "waking", "timestamp": time.time()})
        screen_on_was_in_vain = False
        try:
            if not self.mock_mode:
                screen_on_was_in_vain = await self._wait_for_motor_port()
            await self.initialize(disable_first=True, startup=True)
            if self.state != "IDLE_WEIGHT_OFF":
                raise RuntimeError("the motor is in %s after waking" % self.state)
        except Exception as exc:
            if not self.mock_mode:
                # Whatever failed: FAULT, with telemetry running so clients see it.
                self.state = "FAULT"
                if not self._latest_disengage_write_confirmed():
                    self.weight_enabled = True  # nobody watched the board: possibly on
                if self._controller is None and not self._link_lost:
                    # It failed before there was a link: take it for lost, so the loop reconnects.
                    await self._on_link_lost("waking from sleep failed: %s" % exc)
                self._ensure_hardware_loop()
            logger.critical("Motor did not wake up (FAULT): %s", exc)
            self._emit_event(
                {
                    "type": "motor_sleep",
                    "status": "wake_failed",
                    "detail": str(exc),
                    "timestamp": time.time(),
                }
            )
            if not self.mock_mode and not screen_on_was_in_vain and self._motor_port_node() is None:
                # The screen went off under the wake: with it on again the reconnect above
                # recovers by itself. After the event, which a recovery must not overtake.
                await self._turn_screen_on()
            raise
        finally:
            self._waking = False
        logger.warning(
            "Motor awake after %.1f s: weight confirmed off", time.monotonic() - started
        )
        self._emit_event({"type": "motor_sleep", "status": "awake", "timestamp": time.time()})

    async def _wait_for_motor_port(self) -> bool:
        """Wait for the motor port to exist, turning the tablet's screen on if it doesn't: with
        the screen off the board has no USB power, and nothing could be sent to it. True if the
        screen was turned on and the port still did not come back."""
        await self._wait_for_screen_off()
        node = self._motor_port_node()
        if node is not None:
            if node != self._sleep_node:  # it just came back: Android may still be setting it up
                await asyncio.sleep(SLEEP_WAKE_PORT_SETTLE_SEC)
            return False
        await self._turn_screen_on()
        deadline = time.monotonic() + SLEEP_WAKE_PORT_WAIT_SEC
        while self._motor_port_node() is None:
            if time.monotonic() >= deadline:
                logger.critical(
                    "The motor port did not come back within %.0f s of waking",
                    SLEEP_WAKE_PORT_WAIT_SEC,
                )
                return True  # the bring-up fails to open it, and the reconnect keeps trying
            await asyncio.sleep(0.1)
        await asyncio.sleep(SLEEP_WAKE_PORT_SETTLE_SEC)
        return False

    async def _wait_for_screen_off(self) -> None:
        """While the app's screen-off may still be on its way: wait until the port has vanished (or
        been replaced), for at most the rest of the grace. A link opened before that is cut."""
        while (
            self._sleep_screen_off_due is not None
            and time.monotonic() < self._sleep_screen_off_due
            and self._motor_port_node() == self._sleep_node
        ):
            await asyncio.sleep(0.05)
        self._sleep_screen_off_due = None

    async def _turn_screen_on(self) -> None:
        """Best effort: a failure shows as a port that doesn't come back."""
        proc = None
        try:
            proc = await asyncio.create_subprocess_exec(
                *SCREEN_ON_COMMAND,
                stdout=asyncio.subprocess.DEVNULL,
                stderr=asyncio.subprocess.DEVNULL,
            )
            await asyncio.wait_for(proc.wait(), SCREEN_ON_TIMEOUT_SEC)
            if proc.returncode != 0:
                logger.warning("Could not turn the screen on: exit code %s", proc.returncode)
        except Exception as exc:
            logger.warning("Could not turn the screen on: %s", exc or type(exc).__name__)
        finally:
            if proc is not None and proc.returncode is None:  # timed out, or cancelled
                with contextlib.suppress(OSError):
                    proc.kill()
                with contextlib.suppress(Exception):
                    await asyncio.wait_for(proc.wait(), 1.0)  # reaped, not left a zombie

    async def disengage_and_confirm(
        self, timeout: Optional[float] = None, minimum_profile: bool = False
    ) -> bool:
        """Turn the weight off, then wait for the board to report it off, with the same settle
        window as a reconnect (_wait_for_board_resistance_off(): the latch off in every sample
        received after the write for LINK_DISENGAGE_SETTLE_SEC, in at least
        LINK_DISENGAGE_SETTLE_SAMPLES of them, within LINK_DISENGAGE_CONFIRM_SEC). One off
        sample is not enough: the latch can read off briefly and then on again.

        Returns True once the board confirmed it, or at once when there is no board link to ask
        (mock mode, or the port is released for Stock). Returns False if it didn't confirm in
        time, with the bridge in FAULT and weight_enabled True ("possibly on"); the caller decides
        what to do (a switch to Custom then disengages again in its bring-up). The same if a
        telemetry-loop fail-safe FAULT comes before the commit, or the board doesn't confirm a
        newer disengage write in time (LINK_DISENGAGE_CONFIRM_SEC again). Until the commit, a WEIGHT OFF meanwhile still goes out but
        leaves weight_enabled True (only this confirmation clears it). A failed disengage
        raises, as disable_resistance() does (weight_enabled stays True, state FAULT).
        ``timeout`` is ignored (kept for callers): the reconnect's deadline,
        LINK_DISENGAGE_CONFIRM_SEC, applies.

        ``minimum_profile`` (a mode switch's opening disengage): right after the disengage write,
        under the same lock, also write the minimum-weight profile
        (_write_switch_minimum_profile()), before the board's confirmation is waited for. A
        telemetry-loop fail-safe FAULT that begins during either write is not the switch's (see
        below).
        """
        async with self._cmd_lock:
            ctrl = None if self.mock_mode else self._controller
            if ctrl is None:
                await self._disable_resistance_unlocked()
                return True
            was_fault = self.state == "FAULT"
            fault_events_before_write = self._fault_events
            await self._disable_resistance_unlocked(hold_on=True)
            if minimum_profile:
                await self._write_switch_minimum_profile(ctrl)
            if self._fault_events != fault_events_before_write:
                # A FAULT that began while the writes ran (the telemetry-loop fail-safe enters it
                # without _cmd_lock) is not this switch's: kept, as if the switch began in FAULT.
                was_fault = True
            self.state = "FAULT"
            self.weight_enabled = True
            fault_events = self._fault_events
            tap = self._latch_tap_for(ctrl)
            # Only samples received after the write (and the profile write, if any) say anything
            # about it.
            after_write = _rx_mark(ctrl)
            if tap is not None:
                tap.start()
            # Set last (no await since the writes), so nothing above that raises can leave them
            # set without the finally below that clears them.
            # Until the commit below (lock reacquisition included): a WEIGHT OFF meanwhile, even
            # one queued for the lock ahead of the commit, leaves weight_enabled to it.
            self._switch_confirming_ctrl = ctrl
            # A FAULT begun here is provisional: the telemetry-loop fail-safe's own still counts
            # as a fault event (see _telemetry_loop_failsafe()).
            self._switch_fault_provisional = not was_fault
        try:
            try:
                await self._wait_for_board_resistance_off(ctrl, after_write, tap)
            except RuntimeError:
                # The write returned but the board didn't confirm: don't report the weight off. As
                # in a bring-up that can't confirm it, FAULT with the weight counted as possibly on,
                # so /health and the uncommanded-engage guard don't take it for idle while the
                # switch runs (the guard keeps retrying the disengage); the switch's bring-up
                # disengages again.
                logger.critical(
                    "Mode switch: the board did not confirm resistance off after the disengage; "
                    "FAULT with the weight counted as possibly on until the board confirms it off "
                    "(Switch to Custom re-checks it)."
                )
                if self._controller is ctrl:
                    self.state = "FAULT"
                    self.weight_enabled = True
                return False
            finally:
                if tap is not None:
                    tap.stop()
            # A WEIGHT OFF (or any other disengage) sent while this one waited has no sample after
            # it yet: wait for the board to confirm that one too, still FAULT and "possibly on"
            # meanwhile, instead of leaving a board that is off in FAULT.
            deadline = time.monotonic() + LINK_DISENGAGE_CONFIRM_SEC
            while True:
                async with self._cmd_lock:
                    # Not while the link is declared lost (the telemetry loop, or a handler's
                    # serial error, does that without _cmd_lock): the reconnect owns it now, and
                    # disengages first.
                    ours = (
                        self._controller is ctrl
                        and not self._link_lost
                        and self._fault_events == fault_events
                    )
                    if ours and self._latest_disengage_write_confirmed():
                        self.weight_enabled = False
                        if not was_fault and self.state not in ("STOCK_MODE", "DISCONNECTED"):
                            self.state = "IDLE_WEIGHT_OFF"
                        return True
                    if not ours or time.monotonic() >= deadline:
                        if self._controller is ctrl:
                            self.state = "FAULT"
                            self.weight_enabled = True
                        return False
                await asyncio.sleep(0.01)
        except asyncio.CancelledError:
            # Also while it waits to reacquire the lock for the commit.
            if self._controller is ctrl:
                self.state = "FAULT"
                self.weight_enabled = True
            raise
        finally:
            if self._switch_confirming_ctrl is ctrl:
                self._switch_confirming_ctrl = None
                self._switch_fault_provisional = False

    async def set_expected_accessory(
        self, accessory: Optional[str], owner: Optional[str] = None
    ) -> dict:
        """Declare the attachment of the step an app shows (None clears the declaration).

        Opt-in: without a declaration (or a hold, see set_button_engage_hold) button presses
        engage as before. Applied at once, before waiting for the command lock, so a button press
        that queued behind an in-flight command is held by it too. Changes no weight, mode or
        attachment, so it is never refused for an engaged weight. Returns, under the command lock
        (after any command that was already running, such as a button engage), the state the app
        needs to know whether its declaration came in time: if ``weight_enabled`` is True the
        weight went on before it.
        ``persisted`` says whether it was kept for after a daemon restart: True, False (the save
        failed; it still holds until the daemon restarts), or None when no file is configured.
        It describes the declaration the reply shows, which is the caller's own unless another
        declaration landed while this one waited for the lock: then ``superseded`` is True and
        ``expected_accessory`` / ``persisted`` describe the newer declaration.

        ``owner`` (optional) is the app's id for its declaration, kept with it (and on disk). A
        declaration always replaces the one held, owner included. A clear naming an owner clears
        only a declaration made under that owner (or none held): another app's, or one made with
        no owner (the kiosk's), stays, and the reply says so (``code`` NOT_OWNER, ``owner`` the
        clear's), so a clear left over from an older declaration can't remove a newer one. A clear
        naming no owner clears whatever is held, as before.
        """
        if owner is not None and (
            not isinstance(owner, str) or not owner or len(owner) > MAX_DECLARATION_OWNER_LEN
        ):
            raise ValueError(
                f"Invalid owner: expected a string of 1 to {MAX_DECLARATION_OWNER_LEN} characters"
            )
        if accessory is None:
            normalized: Optional[str] = None
        else:
            normalized = str(accessory).upper().strip()
            if normalized not in VALID_ACCESSORIES:
                raise ValueError(f"Unsupported accessory: {accessory}")
        # Checked with no await before the declaration is replaced below, so no other declaration
        # or clear can land between the check and the write.
        if (
            normalized is None
            and owner is not None
            and self.expected_accessory is not None
            and owner != self._expected_owner
        ):
            logger.info(
                "Refused clear of expected attachment %s: not declared by its owner %s",
                self.expected_accessory,
                owner,
            )
            async with self._cmd_lock:
                state = self.accessory_expectation_state()
                state["superseded"] = False
                state["code"] = "NOT_OWNER"
                state["owner"] = owner
            return state
        if normalized != self.expected_accessory:
            logger.info(
                "Expected attachment %s -> %s (active %s)",
                self.expected_accessory,
                normalized,
                self.active_accessory,
            )
        self._expected_seq += 1
        seq = self._expected_seq
        self.expected_accessory = normalized
        self._expected_owner = owner if normalized is not None else None
        # No await between setting the declaration and its save result, so they stay paired.
        self._expected_persisted = self._save_expected_accessory()
        async with self._cmd_lock:
            state = self.accessory_expectation_state()
            state["superseded"] = seq != self._expected_seq
        return state

    def set_off_tonal_step(self, held: object) -> None:
        """An app shows a step done off the Tonal (``held`` True), or no longer does (False).

        Opt-in: until an app sets it, button presses engage as before. While set, a Smart Handle /
        Bar press that would engage is refused (OffTonalStepRefused), with the disengage every
        held press sends; one that turns the weight off, ``emergency_stop`` and an app's own
        enable / toggle are not (the app refuses its own Weight On on such a step). Applied at
        once, so a press already waiting for the command lock is held too (it checks again under
        the lock). Changes no weight, mode or attachment, and leaves set_button_engage_hold's
        step-load hold alone. Kept in memory only: a daemon restart clears it, and the kiosk sends
        it again on every new connection. It survives a client disconnect, like the step-load
        hold. Anything but a bool raises ValueError and leaves it unchanged.
        """
        if not isinstance(held, bool):
            raise ValueError("held must be true or false")
        if held != self.off_tonal_step_held:
            logger.info(
                "Off-Tonal step %s: button engages %s",
                "shown" if held else "cleared",
                "held" if held else "no longer held for it",
            )
        self.off_tonal_step_held = held

    def _load_expected_accessory(self) -> Optional[str]:
        """The declaration kept from before a daemon restart, if any.

        After a restart active_accessory is a HANDLES guess, not what the app last sent. A kept
        declaration that differs keeps button engages held until the app's set_accessory confirms
        it. A file that can't be read or names no known attachment holds them too (as BAR's
        safety depends on it), until the app declares again.
        """
        path = self._expected_accessory_path
        if path is None:
            return None
        try:
            # No exists() check first: on Python 3.8 it raises (PermissionError) for a parent
            # directory the daemon can't enter, which would abort construction.
            kept = json.loads(path.read_text(encoding="utf-8"))
            raw = kept.get("expected_accessory")
            owner = kept.get("owner")
        except FileNotFoundError:
            return None
        except Exception as exc:
            logger.warning("Unreadable expected attachment %s (%s): holding button engages", path, exc)
            return UNKNOWN_ACCESSORY
        if raw is None:
            return None
        normalized = str(raw).upper().strip()
        if normalized not in VALID_ACCESSORIES:
            logger.warning("Unknown expected attachment %r in %s: holding button engages", raw, path)
            return UNKNOWN_ACCESSORY
        # A file from before owners were kept names none: then only a clear naming no owner (or a
        # new declaration) removes it.
        if isinstance(owner, str) and 0 < len(owner) <= MAX_DECLARATION_OWNER_LEN:
            self._expected_owner = owner
        logger.info("Kept expected attachment %s (active %s)", normalized, self.active_accessory)
        return normalized

    def _save_expected_accessory(self) -> Optional[bool]:
        """Keep the declaration for after a restart: True if kept (or the file removed on a
        clear), False if that failed, None when no file is configured (``--mock``)."""
        path = self._expected_accessory_path
        if path is None:
            return None
        try:
            if self.expected_accessory is None:
                try:
                    path.unlink()
                except FileNotFoundError:
                    pass
            else:
                path.parent.mkdir(parents=True, exist_ok=True)
                kept = {"expected_accessory": self.expected_accessory}
                if self._expected_owner is not None:
                    # Only with an owner, so one made with none is kept exactly as before.
                    kept["owner"] = self._expected_owner
                path.write_text(json.dumps(kept), encoding="utf-8")
        except Exception as exc:
            # The in-memory declaration still holds; only a daemon restart would lose it (or, for
            # a failed clear, keep holding the old one). The reply reports it (persisted: false).
            logger.warning("Could not save expected attachment to %s: %s", path, exc)
            return False
        return True

    def accessory_expectation_state(self) -> dict:
        expected = self.expected_accessory
        return {
            "expected_accessory": expected,
            "active_accessory": self.active_accessory,
            # Whether a button press would be held now, for either reason.
            "button_engage_held": (expected is not None and expected != self.active_accessory)
            or self.step_load_hold
            or self.off_tonal_step_held,
            "step_load_hold": self.step_load_hold,
            "off_tonal_step": self.off_tonal_step_held,
            "weight_enabled": self.weight_enabled,
            "persisted": self._expected_persisted,
        }

    def set_arm_positions(
        self,
        height_left: int,
        height_right: int,
        rot_left: int,
        rot_right: int,
        angle_left: int,
        angle_right: int,
    ) -> None:
        """Update simulated arm positions (0x1020, 0x1021, 0x1025) in mock mode."""
        self._mock_sim.set_arm_positions(
            height_left=height_left,
            height_right=height_right,
            rot_left=rot_left,
            rot_right=rot_right,
            angle_left=angle_left,
            angle_right=angle_right,
        )

    def reset_reps(self) -> None:
        """Reset current set rep counter to zero."""
        self.rep_count = 0
        self._mock_sim.reset_cycle()

    def get_calibration_status(self) -> dict:
        """Return cable zero-offset and hardware board calibration diagnostics."""
        return {
            "state": self.state,
            "mock_mode": self.mock_mode,
            "port": self.port,
            "expected_board": self.config.get("serial", {}).get("expected_board", "501-0100_rev004"),
            "expected_firmware": self.config.get("serial", {}).get("expected_firmware", "5.2.18.0"),
            **self.firmware_status(),
            "zero_offsets": dict(self.cable_zero_offsets),
            "last_calibrated_at": self.last_calibrated_at,
            "bar_tilt_threshold_delta": self.bar_tilt_threshold,
            "bar_tilt_dwell_ms": int(self.bar_tilt_dwell_ms),
            "raw_arm_sensors": self.get_raw_arm_sensors(),
        }

    def get_raw_arm_sensors(self) -> dict:
        """Return raw decoded 0x1020/0x1021/0x1025 sensor attributes from swolectl.Controller for diagnostics."""
        ctrl = self._controller
        if ctrl is None:
            return {"connected": False}
        cart = getattr(ctrl, "cart_position", None)
        col = getattr(ctrl, "column_rotation", None)
        arms = getattr(ctrl, "arm_positions", None) or {}
        return {
            "connected": True,
            "connected_ble_accessories": list(self._connected_ble_accessories.values()),
            "recent_aux_frames": list(self._recent_aux_frames),
            "raw_0x1021_hex": self._raw_column_rotation_bytes.hex() if self._raw_column_rotation_bytes else None,
            "cart_position": (
                {"left": int(cart.left), "right": int(cart.right)}
                if cart is not None
                else None
            ),
            "column_rotation": (
                {
                    "left_position": int(col.left_position),
                    "left_unlocked": bool(col.left_unlocked),
                    "right_position": int(col.right_position),
                    "right_unlocked": bool(col.right_unlocked),
                }
                if col is not None
                else None
            ),
            "arm_positions": {
                side: {
                    "telescope_position": int(getattr(arm, "telescope_position", 0)),
                    "rotation_position": int(getattr(arm, "rotation_position", 0)),
                    "side": int(getattr(arm, "side", 0)),
                    "is_rotation_locked": bool(getattr(arm, "is_rotation_locked", False)),
                    "is_rotation_and_telescope_locked": bool(
                        getattr(arm, "is_rotation_and_telescope_locked", False)
                    ),
                    "raw_flags": hex(int(getattr(arm, "raw_flags", 0))),
                }
                for side, arm in arms.items()
                if arm is not None
            },
        }

    def zero_cable_offsets(self) -> dict:
        """Capture current resting cable encoder positions as zero offsets (must be weight-off)."""
        if self.weight_enabled:
            raise RuntimeError("Cannot zero cable calibration while weight is engaged")
        motor_t = getattr(self._controller, "telemetry", None) if self._controller is not None else None
        if motor_t is not None and not self.mock_mode:
            self.cable_zero_offsets = {
                "left": round(float(getattr(motor_t, "left_cable_position", 0.0)), 1),
                "right": round(float(getattr(motor_t, "right_cable_position", 0.0)), 1),
            }
        else:
            self.cable_zero_offsets = {"left": 0.0, "right": 0.0}
        self.last_calibrated_at = time.time()
        self._mock_sim.reset_cycle()
        return self.get_calibration_status()

    def trigger_bar_tilt(self, delta: float = 45.0, duration_sec: float = 0.6) -> None:
        """Inject simulated bar tilt offset in mock mode."""
        self._mock_sim.inject_bar_tilt(delta=delta, duration_sec=duration_sec)

    def register_telemetry_callback(self, cb: Callable[[dict], Any]) -> None:
        """Register callback invoked on telemetry and safety events."""
        self._telemetry_callbacks.append(cb)

    def _emit_event(self, payload: dict) -> None:
        for cb in list(self._telemetry_callbacks):
            try:
                cb(payload)
            except Exception as exc:
                logger.error("Telemetry callback error: %s", exc)

    async def _check_bar_tilt_safety(self, left_pos: float, right_pos: float) -> bool:
        """Phase 1.5 Bar Tilt Safety Cutout ('Auto-Unrack').

        Disables resistance if left and right cables diverge beyond threshold
        for at least `bar_tilt_dwell_ms` while using the Smart Bar.
        Returns True if cutout triggered.
        """
        if (
            not self.bar_tilt_enabled
            or not self.weight_enabled
            or self.active_accessory != "BAR"
            or self._read_only_link()
        ):
            self._bar_tilt_start_time = None
            return False

        delta = abs(left_pos - right_pos)
        if delta > self.bar_tilt_threshold:
            now = time.monotonic()
            if self._bar_tilt_start_time is None:
                self._bar_tilt_start_time = now
            elif (now - self._bar_tilt_start_time) * 1000.0 >= self.bar_tilt_dwell_ms:
                # Not yet while a refused button press confirms its disengage
                # (_held_press_confirming): see HELD_PRESS_CONFIRM_CAP_SEC. The dwell keeps running,
                # so if the press ends in FAULT this fires on the next tick.
                if self._held_press_confirming:
                    return False
                if self._loop_stop_busy(now) or self._cutoff_already_stopped("Bar tilt cutout"):
                    return False  # not handled: decided again once that stop has ended
                logger.warning("Bar Tilt Cutout Triggered! Cable delta=%.1f", delta)
                event = {
                    "type": "safety_event",
                    "reason": "BAR_TILT_CUTOUT",
                    "delta": round(delta, 1),
                }

                def written() -> None:  # after the write returned, as before
                    self._bar_tilt_start_time = None
                    self._emit_event(dict(event, timestamp=time.time()))

                self._dispatch_loop_stop("Bar tilt cutout", now, on_written=written)
                return True
        else:
            self._bar_tilt_start_time = None
        return False

    async def _check_watchdog(self) -> bool:
        """Emergency disable resistance if client heartbeat expired (monotonic clock)."""
        now = time.monotonic()
        if now - self.last_heartbeat > self.watchdog_timeout_sec:
            # Not yet while a refused button press confirms its disengage
            # (_held_press_confirming): see HELD_PRESS_CONFIRM_CAP_SEC. If the press ends in FAULT,
            # this fires on the next tick.
            if (
                self.weight_enabled
                and not self._read_only_link()
                and not self._held_press_confirming
            ):
                if self._loop_stop_busy(now) or self._cutoff_already_stopped("Heartbeat watchdog"):
                    return False  # not handled: decided again once that stop has ended
                logger.warning("Heartbeat missed! Emergency disabling resistance.")

                def written() -> None:  # after the write returned, as before
                    self._emit_event(
                        {
                            "type": "safety_event",
                            "reason": "WATCHDOG_HEARTBEAT_TIMEOUT",
                            "timestamp": time.time(),
                        }
                    )

                self._dispatch_loop_stop("Heartbeat watchdog", now, on_written=written)
                return True
        return False

    async def _check_inactivity_safety(
        self, left_pos: float, right_pos: float, left_vel: float, right_vel: float
    ) -> bool:
        """Auto-disengage resistance if cables remain stationary for `inactivity_cutoff_sec` (default 45s)."""
        now = time.monotonic()
        if not self.weight_enabled or self.inactivity_cutoff_sec <= 0 or self._read_only_link():
            self._last_cable_activity_ts = now
            self._last_activity_cable_pos = None
            return False

        if self._last_activity_cable_pos is None:
            self._last_activity_cable_pos = (left_pos, right_pos)
            self._last_cable_activity_ts = now
            return False

        if self._start_point_springing(now, left_pos, right_pos):
            # The reference follows the new zero; the clock keeps running, and can still fire below.
            self._last_activity_cable_pos = (left_pos, right_pos)
            left_vel = right_vel = 0.0

        moved = (
            abs(left_pos - self._last_activity_cable_pos[0]) >= 2.0
            or abs(right_pos - self._last_activity_cable_pos[1]) >= 2.0
            or abs(left_vel) >= 2.0
            or abs(right_vel) >= 2.0
        )
        if moved:
            self._last_activity_cable_pos = (left_pos, right_pos)
            self._last_cable_activity_ts = now
            return False

        if now - self._last_cable_activity_ts >= self.inactivity_cutoff_sec:
            # Not yet while a refused button press confirms its disengage
            # (_held_press_confirming): see HELD_PRESS_CONFIRM_CAP_SEC. The timer keeps running, so
            # if the press ends in FAULT this fires on the next tick.
            if self._held_press_confirming:
                return False
            if self._loop_stop_busy(now) or self._cutoff_already_stopped("Inactivity cutoff"):
                return False  # not handled: decided again once that stop has ended
            logger.warning(
                "Inactivity Auto-Cutoff triggered after %.1fs with no cable movement!",
                self.inactivity_cutoff_sec,
            )
            timeout_sec = self.inactivity_cutoff_sec

            def written() -> None:  # after the write returned, as before
                self._last_activity_cable_pos = None
                self._emit_event(
                    {
                        "type": "safety_event",
                        "reason": "INACTIVITY_AUTO_CUTOFF",
                        "timeout_sec": timeout_sec,
                        "timestamp": time.time(),
                    }
                )

            self._dispatch_loop_stop("Inactivity cutoff", now, on_written=written)
            return True
        return False

    def _controller_link_dead(self) -> bool:
        """True when swolectl's serial reader thread has died (it exits on a read error, e.g. the
        board's USB link reset) while the port is still nominally open."""
        ctrl = self._controller
        if ctrl is None or self.mock_mode:
            return False
        thread = getattr(ctrl, "_thread", None)
        return (
            isinstance(thread, threading.Thread)
            and not thread.is_alive()
            and bool(getattr(ctrl, "is_open", False))
        )

    @staticmethod
    def _is_link_error(exc: BaseException) -> bool:
        # pyserial's SerialException subclasses OSError ("write failed: [Errno 5] I/O error").
        return isinstance(exc, OSError) and not isinstance(exc, TimeoutError)

    @staticmethod
    def _is_short_write(exc: BaseException) -> bool:
        # swolectl's _send() raises ControllerError("short write: n/m") after part of a frame was
        # written. Its other ControllerErrors (not open, SafetyError) are raised before any byte
        # is sent, so match this one by its message, by class name to avoid importing swolectl.
        return type(exc).__name__ == "ControllerError" and str(exc).startswith("short write")

    @staticmethod
    def is_refused_before_write(exc: BaseException) -> bool:
        """swolectl refused a profile or toggle write before sending any byte of it.

        That is a swolectl SafetyError (bounds, firmware, motor commands disabled) or a plain
        swolectl ControllerError other than a short write ("controller is not open"). A short
        write, swolectl's BringUpError (raised after bring-up frames went out), another
        backend's errors and serial errors (OSError) are not. Matched by class name and module,
        to avoid importing swolectl.
        """
        if str(exc).startswith("short write"):
            return False
        names = {
            cls.__name__ for cls in type(exc).__mro__ if cls.__module__.split(".")[0] == "swolectl"
        }
        return "ControllerError" in names and "BringUpError" not in names

    async def _on_link_lost(self, detail: str) -> None:
        if self._link_lost:
            return
        if self.state == "SLEEPING" and not self._waking:
            # The port was closed before the board lost its power: a late error from the old link.
            logger.info("Motor link error while asleep ignored (%s)", detail)
            return
        self._link_lost = True
        self._last_reconnect_attempt = 0.0
        self.state = "FAULT"
        # The reconnect takes over (it disengages first, under _cmd_lock): a loop stop still in
        # flight on the dead link is cancelled, so it no longer waits for or holds the lock, and
        # counts as failed. A disengage write already running in a worker thread is not stopped
        # by that (see _supervise_loop_stop() for the waits it can still cause).
        if self._retire_link_stops("link lost"):
            self.weight_enabled = True  # possibly on until the reconnect confirms off
        logger.critical(
            "Motor board serial link LOST (%s). Board telemetry is no longer live; reconnecting. "
            "The board may keep its last resistance meanwhile; the reconnect sends a disengage "
            "first and waits for the board to confirm it (a read-only link can't send one).",
            detail,
        )
        self._emit_event(
            {
                "type": "safety_event",
                "reason": "MOTOR_LINK_LOST",
                "detail": detail,
                "timestamp": time.time(),
            }
        )

    def _link_lost_frame(self) -> TelemetryFrame:
        """Telemetry while the link is down: never repeat the last (stale) weight-on/load values."""
        return TelemetryFrame(
            type="telemetry",
            mode="CUSTOM",
            weight_enabled=False,
            target_weight_lb=self.target_weight_lb,
            applied_resistance_lb=0.0,
            profile_mode=self.profile_mode,
            modifier_pct=self.modifier_pct,
            rep_count=self.rep_count,
            accessory=self.active_accessory,
            arm_positions=self._hardware_arm_positions,
            link_lost=True,
            motor_state=self.state,
        )

    def _latch_tap_for(self, ctrl: Any) -> Optional[_LatchSampleTap]:
        """The frame tap for this controller, registered once per controller. None if the
        controller can't call back per frame (then the confirmation polls `telemetry`)."""
        tap = self._latch_tap
        if tap is not None and tap._controller is ctrl:
            return tap
        add = getattr(ctrl, "add_frame_callback", None)
        if not callable(add):
            return None
        tap = _LatchSampleTap(ctrl)
        add(tap.on_frame)
        self._latch_tap = tap
        return tap

    async def _send_disengage_after_reconnect(
        self,
        superseded: Optional[Callable[[], bool]] = None,
        *,
        retry_on_timeout: bool = False,
    ) -> bool:
        """Send a disengage and wait for the board to confirm it (raises if it doesn't).

        Returns False, without raising, only for a read-only daemon whose disengage swolectl
        refused: nothing was sent and nothing was checked, which is not "confirmed off" (see
        _read_only_latch_off()). True when the board confirmed resistance off. ``superseded``
        is passed to _wait_for_board_resistance_off() (a held press's confirmation only).
        """
        ctrl = self._controller
        tap = self._latch_tap_for(ctrl)
        attempts = 2 if retry_on_timeout else 1
        for attempt in range(attempts):
            own = self._off_write_gen + 1  # _write_disengage() counts it before its first await
            try:
                # The write runs in a worker thread: if the caller is cancelled, keep its lock until
                # the write has returned. The confirmation wait below stays cancellable.
                after_write = await self._write_disengage(ctrl, keep_lock_if_cancelled=True)
            except Exception as exc:
                if self._motor_commands_allowed():
                    raise
                # Read-only daemon: swolectl's SafetyPolicy refuses disable too; nothing to send.
                logger.warning("Read-only: no disengage sent (%s)", exc)
                return False
            # A completed write is not proof the board applied it. Wait for its own feedback, from
            # samples the board provably sent after the write returned (after_write, the mark taken
            # then): one sent while it was pending, or before it, says nothing about it.
            if tap is not None:
                tap.start()
            try:
                await self._wait_for_board_resistance_off(ctrl, after_write, tap, superseded)
                self._off_write_settled_gen = own
                return True
            except RuntimeError as exc:
                if attempt + 1 < attempts and not self._controller_link_dead():
                    logger.warning(
                        "Startup disengage not confirmed on first attempt (%s); retrying once",
                        exc,
                    )
                    continue
                raise
            finally:
                if tap is not None:
                    tap.stop()
        return False

    def _motor_commands_allowed(self) -> bool:
        return bool(self.config.get("safety", {}).get("allow_motor_commands", True))

    def _read_only_link(self) -> bool:
        """A hardware link on which swolectl's SafetyPolicy refuses every motor command, disable
        included. The automatic cutoffs (watchdog, bar tilt, inactivity) send nothing there: their
        disable would only raise, every telemetry tick, and stop the frames from being published.
        FAULT and weight_enabled ("possibly on") are left as they are."""
        return not self.mock_mode and not self._motor_commands_allowed()

    def _read_only_latch_off(self) -> bool:
        """True only if the board's own enable latch reads off in its newest telemetry sample. On,
        or no sample yet, is not reported as off. Used before a bring-up decides whether the
        weight counts as possibly on, at every bring-up's commit (read-only or writable), and after
        a read-only reconnect (no disengage could be sent)."""
        sample = getattr(self._controller, "telemetry", None)
        return getattr(sample, "device_enabled", None) is False

    def _mark_disengaged(self, by_write: bool = True) -> None:
        """After bring_up(disable_first=True) succeeded: weight off, safety timers restarted.

        by_write: the bring-up's own disengage write was confirmed by the board. That write (or a
        WEIGHT OFF sent past the lock after it) is the latest on record, and stays so: only a
        sample after it confirms (see _board_disengage_confirmed()). Without it (read-only: no
        disengage can be sent, and the one tried was refused), the board's own latch is the only
        reading: the record is cleared, and the caller keeps the weight counted on unless that
        latch reads off (_read_only_latch_off())."""
        self.weight_enabled = False
        if not by_write and not self._off_writes_in_flight:
            self._off_write_failed = False
            self._off_write_boundary = None
        self._bar_tilt_start_time = None
        self._last_cable_activity_ts = time.monotonic()
        self._last_activity_cable_pos = None
        self._prev_cable_pos = None
    async def _wait_for_board_resistance_off(
        self,
        ctrl: Any,
        mark: Optional[_RxMark],
        tap: Optional[_LatchSampleTap] = None,
        superseded: Optional[Callable[[], bool]] = None,
    ) -> None:
        """Wait until the board's enable latch (device_enabled, read from its 0x1024 status word)
        reads off in every telemetry sample sent after the disengage write returned for
        LINK_DISENGAGE_SETTLE_SEC, and in at least LINK_DISENGAGE_SETTLE_SAMPLES of them. A sample
        with the latch on (or unknown) restarts the window. Gives up after
        LINK_DISENGAGE_CONFIRM_SEC.

        With a frame tap, every motor telemetry frame is seen, including the ones decoded together
        from one read. Until the tap delivers a frame (or without one), `ctrl.telemetry` is polled
        (swolectl decodes a new MotorTelemetry object per frame, so a different object is another
        frame); either way only the frames placed after the mark count.

        Only samples the board provably sent after the write returned count (`mark`, see
        _RxOrder): a frame sent before it can be decoded after it, from the receive buffer, and
        is skipped (neither off nor on). Without a receive-order record nothing counts, and the
        deadline is reached (fail closed).

        The window is only accepted on a fresh off sample, and it is measured between the receipt
        times of the samples themselves (the tap stamps each frame as it arrives), so off samples
        drained late after an event-loop stall cannot stretch it. If telemetry stops, the deadline
        is reached and the reconnect retries: silence is no proof the latch stayed off.

        ``superseded`` (a held press's confirmation only): checked on every poll that hasn't
        confirmed; once it returns True this raises _OffConfirmationSuperseded instead of waiting
        on (a newer WEIGHT OFF's write is the one to confirm, see
        _send_and_confirm_held_press_off()). It never makes this return as confirmed."""
        deadline = time.monotonic() + LINK_DISENGAGE_CONFIRM_SEC
        rx = _rx_order_of(ctrl)

        def sent_after(sample: Any) -> bool:
            return rx is not None and rx.after(sample, mark)

        last = None
        off_since = None  # receipt time of the first sample in the current run of off samples
        off_samples = 0
        tap_live = False  # the tap has delivered a frame: from then on it is the only source
        while True:
            now = time.monotonic()
            polled = []
            sample = getattr(ctrl, "telemetry", None)
            # A sample not (yet) placed after the mark is left for the next poll.
            if sample is not None and sample is not last and sent_after(sample):
                last = sample
                # No receipt time without the tap: the poll time is the closest bound we have.
                polled = [(now, getattr(sample, "device_enabled", None))]
            # Frames sent before the write (e.g. decoded late from the receive buffer, or the
            # baseline's own callback arriving after the capture started) say nothing about it.
            tapped = (
                [(t, latch) for t, latch, s in tap.drain() if sent_after(s)]
                if tap is not None
                else []
            )
            if tapped and not tap_live:
                tap_live = True
                # The frames polled so far can come again in this first tapped batch (swolectl
                # stores a frame in `telemetry` before it calls the tap). Start the run over from
                # the tap's frames so no frame is counted twice.
                off_since = None
                off_samples = 0
            # swolectl calls the tap right after storing the frame in `telemetry`, so on real
            # hardware the tap delivers the same frames polling sees, and more. A controller that
            # offers add_frame_callback but never calls it still gets the polled samples.
            latches = tapped if tap_live else polled
            for received_at, latch in latches:
                if latch is False:
                    if off_since is None:
                        off_since = received_at
                    off_samples += 1
                else:
                    off_since = None
                    off_samples = 0
            if (
                latches
                and off_since is not None
                and off_samples >= LINK_DISENGAGE_SETTLE_SAMPLES
                and latches[-1][0] - off_since >= LINK_DISENGAGE_SETTLE_SEC
            ):
                return
            if superseded is not None and superseded():
                raise _OffConfirmationSuperseded()
            if now >= deadline:
                raise DisengageNotConfirmedError(
                    "motor board did not report resistance off within %.1f s of the disengage"
                    % LINK_DISENGAGE_CONFIRM_SEC
                )
            await asyncio.sleep(0.02)

    @_pauses_loop_stall_watchdog
    async def _try_reconnect(self) -> bool:
        """Close the dead controller, reopen the (re-enumerated) port, disengage first."""
        # Started, not awaited: the reconnect's disengage and firmware check never wait on storage
        # (see _start_loading_firmware_record()).
        self._start_loading_firmware_record()
        async with self._cmd_lock:
            if not self._link_lost:
                return True  # another caller (initialize() or the loop) reconnected while we waited
            old, self._controller = self._controller, None
            if old is not None and hasattr(old, "close"):
                try:
                    await _invoke_controller(old.close)
                except Exception as exc:
                    logger.warning("Closing dead motor link failed (ignored): %s", exc)
            port = self._detect_port()
            self._retained_link_fault = None
            self._last_reconnect_confirm_error = None
            off_writes = self._off_write_gen  # tells whether its own disengage was sent
            try:
                self._controller = self._make_controller(port)
                self.port = port
                confirmed = await self.bring_up(disable_first=True)
                if self._controller_link_dead():
                    # poll_arm_sensors() swallows write errors, so check the new reader directly.
                    raise RuntimeError("serial reader stopped during reconnect bring-up")
            except Exception as exc:
                if isinstance(
                    exc, (MotorFirmwareNotVerifiedError, BringUpProfileNotWrittenError)
                ) and not self._controller_link_dead():
                    # The new link works and the board confirmed the weight off, but its firmware
                    # can't be verified (only a power cycle changes that) or it didn't take the
                    # minimum-weight profile. Keep it, in FAULT, as at startup: closing it would
                    # stop telemetry, the watchdog and the uncommanded-engage guard, and leave
                    # WEIGHT OFF nothing to send on, until a reconnect succeeds. /health shows a
                    # firmware reason, the log a profile one; Switch to Custom Mode tries the
                    # bring-up again (a profile failure is no longer retried every interval). A
                    # link that fails later is caught by the telemetry loop, as any link is.
                    # _bring_up_finish() set FAULT and weight_enabled True and started the
                    # telemetry loop.
                    self._link_lost = False
                    self._link_io_errors = 0
                    self._retained_link_fault = exc
                    logger.critical(
                        "Motor board link restored on %s, but staying in FAULT: %s", port, exc
                    )
                    self._emit_event(
                        {
                            "type": "motor_link",
                            "status": "restored",
                            "port": port,
                            "disengaged": False,  # bring_up() raised before returning it
                            "timestamp": time.time(),
                        }
                    )
                    return True
                logger.warning("Motor link reconnect on %s failed: %s", port, exc)
                if isinstance(exc, DisengageNotConfirmedError) and not self._controller_link_dead():
                    self._last_reconnect_confirm_error = exc
                # Recorded before the close below (it awaits, and may be cancelled): its
                # disengage was sent and the reconnect failed after it (the write failed, it
                # wasn't confirmed, or a later step failed) with the latest write unconfirmed:
                # possibly on (as a cancelled reconnect, below). The link stays lost, so the next
                # one disengages first.
                self.state = "FAULT"
                if self._disengage_unconfirmed_since(off_writes):
                    self.weight_enabled = True
                failed, self._controller = self._controller, None
                if failed is not None and hasattr(failed, "close"):
                    try:
                        await _invoke_controller(failed.close)
                    except Exception:
                        pass
                return False
            except asyncio.CancelledError:
                # E.g. daemon shutdown during the reconnect. The link stays lost (the next start
                # disengages first). If its disengage was sent and the latest write isn't
                # confirmed, that is no proof the board is off: the weight counts as possibly on
                # (as a cancelled re-init's, see _bring_up_link_unlocked()).
                logger.error("Motor link reconnect on %s cancelled; staying in FAULT", port)
                self.state = "FAULT"
                if self._disengage_unconfirmed_since(off_writes):
                    self.weight_enabled = True
                raise
            self._link_lost = False
            self._link_io_errors = 0
            # The commit: no await from here on. Its disengage was confirmed before the arm-sensor
            # queries; the latest sample must still read off, with no disengage write since in
            # flight or failed (the same check as a re-init's commit, see
            # _bring_up_link_unlocked()). If not, the link is kept (it is alive, and the guard
            # watches the latch), but FAULT stays with the weight counted as possibly on.
            not_confirmed = confirmed and not self._latest_disengage_write_confirmed()
            if not_confirmed:
                self._mark_disengaged(by_write=True)  # safety timers restart on the new link
                self.weight_enabled = True  # ... but the weight counts as possibly on
                self.state = "FAULT"
            else:
                self.state = "IDLE_WEIGHT_OFF"
                self._mark_disengaged(by_write=confirmed)
                if not confirmed and not self._read_only_latch_off():
                    # Read-only: no disengage was sent, and the board's own latch doesn't read
                    # off. Keep the link (retrying it would change nothing) but don't report the
                    # weight off.
                    self.weight_enabled = True
                    self.state = "FAULT"
        # With motor commands allowed, bring_up(disable_first=True) only returns once the board
        # reported resistance off. A read-only daemon cannot send a disengage, so don't claim one.
        disengaged = confirmed and not not_confirmed
        if not_confirmed:
            logger.critical(
                "Motor board link restored on %s, but the board's latch is not confirmed off at "
                "the end of the bring-up (a sample after its disengage reads it on or unknown, or "
                "a later disengage write is unconfirmed); staying in FAULT with the weight "
                "counted as possibly on.",
                port,
            )
        elif disengaged:
            logger.warning("Motor board link restored on %s; board reports resistance off.", port)
        elif self.state == "FAULT":
            logger.critical(
                "Motor board link restored on %s (read-only: no disengage sent); the board's latch "
                "is on or unknown, so staying in FAULT.",
                port,
            )
        else:
            logger.warning("Motor board link restored on %s (read-only: no disengage sent).", port)
        self._emit_event(
            {
                "type": "motor_link",
                "status": "restored",
                "port": port,
                "disengaged": disengaged,
                "timestamp": time.time(),
            }
        )
        return True

    async def _link_recovery_step(self) -> None:
        self._emit_event(self._link_lost_frame().model_dump())
        now = time.monotonic()
        if now - self._last_reconnect_attempt >= LINK_RECONNECT_INTERVAL_SEC:
            self._last_reconnect_attempt = now
            await self._try_reconnect()

    UNCOMMANDED_LATCH_GRACE_SEC = 0.5
    ENABLE_CMD_SETTLE_SEC = 1.5

    async def _check_uncommanded_engage(self, hw_enabled: bool) -> bool:
        """Disengage if the motor board reports resistance on that the daemon did not command.

        weight_enabled only means a commanded engagement outside FAULT. In FAULT enables are
        refused, and weight_enabled True only means "possibly on" (a disengage or enable write
        failed, or a bring-up could not confirm off), so a latch that reads on there is not
        commanded either: the guard retries the disengage at its bounded rate. FAULT stays.
        """
        now = time.monotonic()
        commanded_on = self.weight_enabled and self.state != "FAULT"
        if (
            not hw_enabled
            or commanded_on
            or self.mock_mode
            or self.state == "STOCK_MODE"
            # A bring-up that ends a commanded engagement (a re-init from ACTIVE_WEIGHT_ON) reads
            # FAULT and sends its own disengage, which it confirms: until that is done, the latch
            # it is turning off is not uncommanded. Any other time, including the rest of that
            # bring-up and a bring-up that finds a latch on that nobody commanded, the guard
            # watches the latch.
            or self._bring_up_disengaging
        ):
            self._uncommanded_latch_since = None
            return False
        if now - self._last_enable_cmd_ts < self.ENABLE_CMD_SETTLE_SEC:
            return False
        if self._uncommanded_latch_since is None:
            self._uncommanded_latch_since = now
            return False
        if now - self._uncommanded_latch_since < self.UNCOMMANDED_LATCH_GRACE_SEC:
            return False
        if now - self._last_uncommanded_alert_ts < 2.0:
            return False
        if self._loop_stop_busy(now):
            # Not handled: the rate limit starts only on a disengage that is actually sent.
            return False
        self._last_uncommanded_alert_ts = now
        if self.state == "FAULT":
            logger.critical(
                "Motor board still reports resistance ENGAGED in FAULT. Retrying the disengage."
            )
        else:
            logger.critical(
                "Motor board reports resistance ENGAGED that the daemon did not command "
                "(e.g. a handle button handled by firmware). Disengaging."
            )
        self._emit_event(
            {
                "type": "safety_event",
                "reason": "UNCOMMANDED_HARDWARE_ENGAGE",
                "timestamp": time.time(),
            }
        )
        self._dispatch_loop_stop("Uncommanded-engage guard", now, escalates=False)
        return True

    def _loop_stop_busy(self, now: float) -> bool:
        """A telemetry-loop cutoff's disengage is in flight, or release_port() is running: the
        caller does nothing now (one at a time) and decides again on a later tick. A stop stuck
        past LOOP_STOP_STUCK_SEC is not this check's business: the loop cancels it and sends it
        afresh on every tick, whatever the cutoffs see (_supervise_loop_stop())."""
        if self._loop_stops_blocked:
            return True
        task = self._loop_stop_task
        return task is not None and not task.done()

    def _abandon_loop_stop(self) -> bool:
        """Cancel the loop stop in flight, if any. It never counts as off: its write is recorded
        as failed even if it never started (it may have been waiting for _cmd_lock). The caller
        sets the state. True if one was cancelled."""
        task = self._loop_stop_task
        self._loop_stop_task = None
        if task is None or task.done():
            return False
        if task is not asyncio.current_task():
            task.cancel()
        self._off_write_failed = True
        # A write of that stop sent past a bring-up's lock is a shielded task the bring-up still
        # waits for: if it returns later, it must not report off (see
        # _disable_resistance_unlocked()).
        self._loop_stop_abandons += 1
        return True

    def _retire_link_stops(self, why: str) -> bool:
        """The controller is being retired (link loss, release_port()): results of loop stops
        sent on it no longer count, and one still in flight is cancelled. True if one was."""
        self._link_gen += 1
        self._loop_stop_failures = 0
        cancelled = self._abandon_loop_stop()
        if cancelled:
            logger.warning("%s disengage cancelled: %s", self._loop_stop_kind, why)
        return cancelled

    def _note_loop_stop_failure(self, link_gen: int, kind: str, detail: str) -> None:
        """A loop stop failed (or was cancelled as stuck). Counted only on the link it ran on."""
        if link_gen != self._link_gen:
            logger.info("%s disengage on a retired link failed (ignored): %s", kind, detail)
            return
        self._loop_stop_failures += 1
        logger.critical(
            "%s disengage failed (%d in a row on this link): %s",
            kind,
            self._loop_stop_failures,
            detail,
        )

    async def _supervise_loop_stop(self, now: float) -> None:
        """Run on every telemetry-loop tick, before anything else (link loss and a dead reader
        included), whatever the cutoffs see:

        - A loop stop pending for LOOP_STOP_STUCK_SEC (every _cmd_lock holder and swolectl write
          is bounded, so this should not happen; the deadline counts from dispatch, the wait for
          _cmd_lock included) is cancelled with a CRITICAL line. It never counts as off: its
          write is recorded as failed, the bridge enters FAULT with weight_enabled True, and it
          counts as a failed stop. If, at that deadline, a disengage write (this stop's, or the
          one it waited behind) has been in flight for DISENGAGE_WRITE_STUCK_SEC (each write
          by its own start), the write path itself is hung: the link is declared lost at once
          (a fresh write would only block on the same hung path). Otherwise a watchdog,
          bar-tilt or inactivity stop is sent afresh at once, with its cutoff callback: its
          event and timer reset never ran, so they run once, when the fresh write returns (the
          kiosk's cutout banner and bookkeeping depend on that event); the guard and the
          fail-safe decide again on their own ticks, with their own checks.
        - Every disengage write in flight on the controller in use stays supervised until its
          worker thread returns, whoever waits for it: one whose caller was cancelled (e.g. the
          stop above, while its write was still young); one whose caller still waits for it,
          such as a loop stop's write sent past a bring-up's lock (the bring-up still waits for
          it after that stop was cancelled), a bring-up's own disengage (its caller keeps
          waiting even if cancelled), or a WEIGHT OFF's; and a release's own. If it is still in
          flight DISENGAGE_WRITE_STUCK_SEC after it started, the link is declared lost then,
          even if no stop is pending any more. While a loop stop is pending, a write whose
          caller still waits is left to that stop's deadline above (the first item), outside a
          release. It is judged by the controller it was sent to, not the link generation: a
          release_port() retires the generation before it writes, but the controller (and a
          write hung on it) is the same until the close. During a release, the link loss puts the reconnect, and
          with it the loop, behind _cmd_lock, which the release holds (see the next item).
        - After a link loss the reconnect takes _cmd_lock and closes the old port. Cancelling a
          loop stop doesn't stop a disengage write already running in a worker thread, so a
          stuck write can still hold the reconnect in either of two places: acquiring _cmd_lock
          (e.g. a bring-up whose lock a loop stop preempted waits for that stop's shielded write
          before it releases the lock), or closing the old port (a write stuck inside swolectl
          holds its write lock, and the close sends its own disable first). Only process exit
          releases a stuck port (neither wait is abandoned). The reconnect, and with it the
          telemetry loop, then stays blocked until the daemon exits: the loop-stall watchdog
          ends a supervised daemon once the reconnect's pause has run out (see
          LoopStallWatchdog), and an unsupervised one must be restarted by hand. Meanwhile the
          bridge stays in FAULT with weight_enabled True, enables are refused, and WEIGHT OFF
          waits for _cmd_lock. Before it blocks, the recovery step sends one link-lost frame
          (link_lost true; like every link-lost frame it shows weight_enabled false and 0 lb,
          which confirms nothing); then no frames are sent.
        - LINK_LOST_IO_ERRORS failed loop stops in a row on this link (counted apart from the
          frame-error streak) declare the link lost: the reconnect closes it, reopens it and
          disengages first. Counted: a watchdog, bar-tilt or inactivity stop whose write fails,
          and a stop of any kind (the guard's and the fail-safe's included) cancelled at its
          deadline above. A write failure of the guard's or the fail-safe's stop is logged, not
          counted (they decide again on their own ticks). A disengage write on the current link
          that returns successfully to a caller that wasn't cancelled (through
          _write_disengage()) resets the count, and so does retiring the link (_retire_link_stops()); a write whose caller was
          cancelled doesn't when its worker thread returns later (_off_write_thread_done()): its
          late return confirms nothing."""
        task = self._loop_stop_task
        if task is not None and not task.done():
            pending_for = now - self._loop_stop_started
            if pending_for >= LOOP_STOP_STUCK_SEC:
                kind = self._loop_stop_kind
                # Read before the cancel (the stop's own write, if it is in one, still counts), each
                # write by its own start: one started just now is not hung.
                write_hung = any(
                    now - started >= DISENGAGE_WRITE_STUCK_SEC
                    for token, started in self._off_write_started.items()
                    # an orphaned write left on a retired link says nothing about this one
                    if self._orphaned_off_writes.get(token, self._link_gen) == self._link_gen
                )
                logger.critical(
                    "%s disengage still pending after %.1f s; cancelling it. The weight is "
                    "counted as possibly on (FAULT).",
                    kind,
                    pending_for,
                )
                self._abandon_loop_stop()
                # Its write may still be running in a worker thread after the cancel releases
                # _cmd_lock: possibly on, so FAULT (enables refused) with weight_enabled True,
                # which no cutoff's returned write clears from here on (_stuck_stop_kinds).
                self.state = "FAULT"
                self.weight_enabled = True
                if self._stuck_stop_kinds is None:
                    self._stuck_stop_kinds = set()
                if not self.mock_mode:
                    self._note_loop_stop_failure(
                        self._link_gen, kind, "stuck for %.1f s" % pending_for
                    )
                report_off, on_written, escalates = self._loop_stop_args
                if write_hung and not self.mock_mode and not self._link_lost:
                    await self._on_link_lost(
                        "%s disengage write stuck for %.1f s" % (kind, pending_for)
                    )
                elif (
                    escalates
                    and self._loop_stop_failures < LINK_LOST_IO_ERRORS
                    and not self._link_lost
                ):
                    # Its cutoff callback (event, timer reset) never ran: it runs once, when the
                    # fresh write returns, so the kiosk still gets the cutout and its bookkeeping.
                    # It reports nothing off (see _run_loop_stop()): a returned write is no proof,
                    # so the weight stays counted as possibly on, in FAULT, until a re-init or
                    # reconnect confirms the board off.
                    self._dispatch_loop_stop(kind, now, report_off, on_written, escalates)
        if self._off_write_started and not self._link_lost and not self.mock_mode:
            # Every write in flight, whoever waits for it: a stop's deadline sees a write only
            # while that stop is pending, and a write past a bring-up's lock outlives its
            # cancelled stop without being orphaned, since the bring-up still waits for it.
            pending = self._loop_stop_task
            stop_pending = pending is not None and not pending.done()
            for token, started in list(self._off_write_started.items()):
                orphan = token in self._orphaned_off_writes
                if stop_pending and not (orphan or self._loop_stops_blocked):
                    continue  # its caller still waits, and the pending stop's deadline checks it
                # On the controller in use (a release has already retired the generation).
                on_current = self._off_write_ctrl.get(token) is self._controller
                if on_current and now - started >= DISENGAGE_WRITE_STUCK_SEC:
                    if orphan:
                        who = "whose caller was cancelled"
                    elif self._loop_stops_blocked:
                        who = "sent while the motor port is being released"
                    else:
                        who = "whose caller still waits for it"
                    logger.critical(
                        "A disengage write %s is still in flight after %.1f s: the write path "
                        "is hung. The weight is counted as possibly on (FAULT).",
                        who,
                        now - started,
                    )
                    self.state = "FAULT"
                    self.weight_enabled = True
                    await self._on_link_lost(
                        "disengage write %s stuck for %.1f s" % (who, now - started)
                    )
                    break
        if (
            self._loop_stop_failures >= LINK_LOST_IO_ERRORS
            and not self._link_lost
            and not self.mock_mode
        ):
            await self._on_link_lost(
                "%d telemetry-loop disengages failed in a row" % self._loop_stop_failures
            )

    def _dispatch_loop_stop(
        self,
        kind: str,
        now: float,
        report_off: bool = True,
        on_written: Optional[Callable[[], None]] = None,
        escalates: bool = True,
    ) -> None:
        """Start a telemetry-loop cutoff's disengage as the one loop-stop task (the caller checked
        _loop_stop_busy() first). It is not awaited: while it waits for _cmd_lock or the write,
        the loop keeps polling the reader and the heartbeat. The first write goes out at once
        (the task starts on the next event-loop pass). on_written runs once the write returned
        (the cutoff's own event and timer reset, as before). A failure is logged and, for the
        cutoffs whose failure used to raise out of the tick (`escalates`: the watchdog, bar tilt,
        inactivity), counted as a failed stop on the link it ran on (see
        _supervise_loop_stop()). Never left unretrieved on the task."""
        if self._loop_stops_blocked:
            return
        self._loop_stop_kind = kind
        self._loop_stop_started = now
        self._loop_stop_args = (report_off, on_written, escalates)
        if self._loop_errors_since is not None:
            # The fail-safe's retry interval counts from the latest loop stop of any kind.
            self._loop_fault_disengage_at = now
        self._loop_stop_task = asyncio.ensure_future(
            self._run_loop_stop(
                kind, report_off, on_written, escalates and not self.mock_mode, self._link_gen
            )
        )

    async def _run_loop_stop(
        self,
        kind: str,
        report_off: bool,
        on_written: Optional[Callable[[], None]],
        escalates: bool,
        link_gen: int,
    ) -> None:
        try:
            # After a stuck stop's FAULT (see _supervise_loop_stop()), a cutoff's returned write
            # reports nothing off: the weight stays counted as possibly on until a re-init or
            # reconnect confirms the board off (a WEIGHT OFF a client sends is unchanged).
            held = self._cutoff_stop_held()
            try:
                if held:
                    await self.disable_resistance(
                        report_off=report_off, hold_on=True, by_daemon=True
                    )
                else:
                    await self.disable_resistance(report_off=report_off, by_daemon=True)
            except Exception as exc:
                if escalates:
                    self._note_loop_stop_failure(link_gen, kind, str(exc))
                else:
                    logger.critical("%s disengage failed: %s", kind, exc)
                return
            kinds = self._stuck_stop_kinds
            if held and kinds is not None:
                kinds.add(kind)  # its event goes out once; the cutoff doesn't fire again
            if on_written is not None:
                on_written()
        except Exception as exc:  # never an unretrieved exception on the task
            logger.critical("%s disengage bookkeeping failed: %s", kind, exc)

    def _cutoff_stop_held(self) -> bool:
        """A stuck loop stop was cancelled into this FAULT (weight possibly on): cutoff stops
        report nothing off until the bridge leaves FAULT."""
        return self._stuck_stop_kinds is not None and self.state == "FAULT"

    def _rearm_held_cutoffs(self) -> None:
        """A disengage write failed (any, the fail-safe's included), or another disengager (a
        bring-up or reconnect, a client's WEIGHT OFF) started one: the cutoffs held quiet in this
        FAULT may fire again, still reporting nothing off."""
        if self._stuck_stop_kinds:
            self._stuck_stop_kinds = set()

    def _cutoff_already_stopped(self, kind: str) -> bool:
        """In that FAULT, this cutoff's stop has already returned: it doesn't fire again (its
        event went out; the weight stays possibly on whatever it wrote) until a disengage write
        fails or another disengager starts one (_rearm_held_cutoffs())."""
        return self._cutoff_stop_held() and kind in (self._stuck_stop_kinds or ())

    async def _settle_loop_stop(self) -> None:
        """Wait until the loop-stop task in flight, if any, has ended (tests, teardown)."""
        task = self._loop_stop_task
        if task is not None and not task.done():
            await asyncio.wait([task])

    def _end_loop_error_streak(self, recovered: bool) -> None:
        """The telemetry loop's error streak is over: a tick succeeded (`recovered`), the link
        was declared lost (its recovery takes over), or a new loop starts. The error-log throttle
        is kept across streaks, so errors that come and go aren't logged more often than errors
        that repeat."""
        if self._loop_errors_since is None:
            return
        if recovered and self._loop_fault_reported:
            logger.warning(
                "Hardware telemetry loop recovered after %d failed ticks over %.1f s%s",
                self._loop_errors,
                time.monotonic() - self._loop_errors_since,
                "; the motor stays in FAULT until it is re-initialized (Custom mode) or the "
                "daemon restarts"
                if self.state == "FAULT"
                else "",
            )
        self._loop_errors_since = None
        self._loop_errors = 0
        self._loop_fault_reported = False
        self._loop_fault_disengage_at = None

    async def _on_telemetry_loop_error(self, exc: Exception) -> None:
        """A telemetry-loop tick raised. Logs it with its traceback at most once per
        TELEMETRY_LOOP_ERROR_LOG_INTERVAL_SEC (counting the ones not logged), escalates link
        errors to link loss, and runs the fail-safe for the other errors."""
        now = time.monotonic()
        if self._loop_errors_since is None:
            self._loop_errors_since = now
        self._loop_errors += 1
        logged_at = self._loop_errors_logged_at
        if logged_at is None or now - logged_at >= TELEMETRY_LOOP_ERROR_LOG_INTERVAL_SEC:
            unlogged = self._loop_errors_unlogged
            logger.error(
                "Error in hardware telemetry loop: %s%s",
                exc,
                f" ({unlogged} more not logged in the last {now - logged_at:.0f} s)"
                if unlogged and logged_at is not None
                else "",
                exc_info=exc,
            )
            self._loop_errors_logged_at = now
            self._loop_errors_unlogged = 0
        else:
            self._loop_errors_unlogged += 1
        if self._is_link_error(exc):
            self._link_io_errors += 1
            if self._link_io_errors >= LINK_LOST_IO_ERRORS:
                await self._on_link_lost(str(exc))
            return
        await self._telemetry_loop_failsafe(exc, now)

    async def _telemetry_loop_failsafe(self, exc: Exception, now: float) -> None:
        """Ticks have kept failing for TELEMETRY_LOOP_FAULT_SEC and this one failed with an error
        that is not a link error. A failed tick skips the checks after the step that raised (the
        uncommanded-engage, bar-tilt and inactivity checks run after the frame is built), so it
        enters FAULT (enables refused; an enable whose write is already running when FAULT is set
        ends in FAULT too, see _enable_resistance_unlocked()) and SENDS a disengage, whatever the
        board's readings say: a redundant disengage is harmless, and no reading can prove that
        the board's newest state reached us (see _RxOrder), so _board_disengage_confirmed() only
        changes the log line, never whether it is sent. It is sent again at most every
        TELEMETRY_LOOP_FAULT_RETRY_SEC, counted from
        when the previous write started; after a re-init took the bridge out of FAULT, at once.
        Nothing is sent while a bring-up that owns the disengage runs (one that started with the
        weight possibly on; an idle re-init's own disengage is an extra one). The
        disengage is the one loop-stop task shared with the other cutoffs (see
        _dispatch_loop_stop()): the loop keeps polling meanwhile, nothing is sent while another
        loop stop is in flight, and one stuck for LOOP_STOP_STUCK_SEC is cancelled and sent afresh
        (_supervise_loop_stop()).

        The safety_event and the CRITICAL line go out once per FAULT. A good tick ends the error
        streak but not FAULT, so failures that resume afterwards are the same FAULT: they get a
        WARNING line, and the disengage retries, but no new event (no second banner or cutout
        cue on the kiosk). Only a re-init or reconnect that confirmed the board off, or
        release_port() to Stock mode, ends a FAULT (the state setter re-arms the alert), so a
        failed tick after it alerts again, whether or not a good tick came in between. A
        read-only link changes no state, so its alert is once per streak.

        The disengage is the write only (disable_resistance(report_off=False)): it changes no
        reported state. weight_enabled stays as it was, and FAULT is not cleared when ticks
        succeed again: like the daemon's other FAULTs it lasts until a re-init (Custom mode) or a
        reconnect after a link loss, both of which send a disengage and need the board to
        confirm resistance off, a release to Stock mode (release_port()), or a daemon restart.
        A bring-up during which a fault event happened (FAULT entered, or a fail-safe disengage
        write started) stays in FAULT; while a bring-up that owns the disengage runs, the
        fail-safe sends nothing. If a re-init clears FAULT while ticks still fail, the next
        failed tick enters it again. A read-only link sends nothing and keeps its state (see
        _read_only_link()): only the CRITICAL line and the safety_event."""
        since = self._loop_errors_since
        if since is None or now - since < TELEMETRY_LOOP_FAULT_SEC:
            return
        read_only = self._read_only_link()
        possibly_on = not self._board_disengage_confirmed()
        detail = f"{type(exc).__name__}: {exc}"
        first = not self._loop_fault_reported  # this streak's first tick past the threshold
        self._loop_fault_reported = True
        if read_only:
            action = "Read-only link: nothing can be sent."
            alert = first  # it changes no state: one alert per streak
        else:
            if possibly_on:
                action = "FAULT; sending WEIGHT OFF (disengagement unconfirmed)."
            else:
                action = "FAULT; sending WEIGHT OFF (the board reads off; sent anyway)."
            # One alert per FAULT (banner, cue, cutout bookkeeping on the kiosk), re-armed only
            # when the bridge leaves FAULT (the state setter), not by a good tick.
            alert = not self._fault_alerted
            self._fault_alerted = True
        if alert:
            if first:
                logger.critical(
                    "Hardware telemetry loop has failed for %.1f s (%s): its safety checks after "
                    "the failing step (uncommanded engage, bar tilt, inactivity) may not be "
                    "running. %s",
                    now - since,
                    detail,
                    action,
                )
            else:
                logger.critical(
                    "Hardware telemetry loop still failing (%s): a new FAULT since the last "
                    "re-init. %s",
                    detail,
                    action,
                )
            self._emit_event(
                {
                    "type": "safety_event",
                    "reason": "TELEMETRY_LOOP_FAULT",
                    "detail": detail,
                    "timestamp": time.time(),
                }
            )
        elif first:
            logger.warning(
                "Hardware telemetry loop failing again for %.1f s (%s), in the FAULT already "
                "reported. %s",
                now - since,
                detail,
                action,
            )
        if read_only:
            return
        if self.state != "FAULT":
            # Before the disengage: one that succeeds must not publish IDLE_WEIGHT_OFF.
            self.state = "FAULT"
            # Something took the bridge out of FAULT since the last disengage, so whatever is on
            # now is a new engagement, not a retry: don't wait out the retry interval.
            self._loop_fault_disengage_at = None
        elif self._held_press_fault_provisional:
            # This FAULT is only a refused button press's provisional one (the press began
            # outside FAULT, see _disengage_after_held_press_unlocked()), so the state setter
            # doesn't count this entry: count it here, when it is decided. The press must not
            # clear it when it confirms off, whether or not this stop's write has started by
            # then: the stop may still wait for _cmd_lock behind the press (its confirmation
            # closes the WEIGHT OFF bypass before the press commits), or not be sent on this
            # tick. As above, not a retry.
            self._held_press_fault_provisional = False
            self._fault_events += 1
            self._loop_fault_disengage_at = None
        elif self._switch_fault_provisional and self._switch_confirming_ctrl is self._controller:
            # The same for a mode switch's provisional FAULT (disengage_and_confirm()): counted
            # here whether or not this tick dispatches a stop (the retry interval or a stop in
            # flight may hold it back), so the switch doesn't clear the fail-safe's FAULT.
            self._switch_fault_provisional = False
            self._fault_events += 1
            self._loop_fault_disengage_at = None
        if self._bring_up_active and self._bring_up_sends_disengage:
            # A bring-up that sends its own disengage and waits for the board to confirm off
            # (e.g. a re-init from FAULT) owns the disengage: a fail-safe write meanwhile would
            # only be a fault event that ends it in FAULT, retry after retry, so it could never
            # finish while ticks fail. If it fails, the retries resume after it.
            return
        if self._loop_stop_busy(now):
            # One loop stop at a time (it may still wait for _cmd_lock, e.g. behind an enable
            # write); the next failed tick past the retry interval sends it.
            return
        last = self._loop_fault_disengage_at
        if last is not None and now - last < TELEMETRY_LOOP_FAULT_RETRY_SEC:
            return
        # The write only: weight_enabled and FAULT stay as they are (a returned write is no latch
        # reading). A failed or cancelled one is recorded as failed and changes no state: it never
        # counts as off, and the next failed tick past the retry interval sends it again. FAULT is
        # not set again after it: if the bridge left FAULT while it waited for _cmd_lock, a re-init
        # confirmed the board off meanwhile, and only a failed tick after it enters FAULT again.
        self._dispatch_loop_stop("Telemetry-loop fail-safe", now, report_off=False, escalates=False)

    def _note_start_point(self, frame: TelemetryFrame) -> None:
        """Report a start point the board moved by itself (see start_point.py): sets the frame's
        start_point_moved and emits a motor_notice when that changes. It never sends anything to the
        motor or touches the load, the latch or the state. Runs just before the inactivity cutoff,
        which must not take the jump for movement (see _start_point_springing()). An error in here
        ends the notice, not the telemetry tick (failing ticks end in FAULT); the cutoff then counts
        a jump as movement again."""
        watch = self._start_point
        if watch is None:
            return
        try:
            change = watch.update(
                time.monotonic(),
                self._frame_sample,
                bool(frame.weight_enabled),
                (
                    frame.left_cable.position + self.cable_zero_offsets["left"],
                    frame.right_cable.position + self.cable_zero_offsets["right"],
                ),
                (frame.target_weight_lb, frame.profile_mode, frame.modifier_pct),
                frame.rep_count,
            )
            self._remove_start_point_spike(frame, jumped=change == START_POINT_JUMPED)
            if change == START_POINT_JUMPED:
                self._start_point_spring_until = time.monotonic() + SPRING_SEC
            frame.start_point_moved = watch.moved
            if change not in (START_POINT_MOVED, START_POINT_CLEARED):
                return
            if watch.moved:
                logger.info(
                    "The motor board moved the load's start point to where the cables were held: "
                    "slack until they go in past it. The weight is still on."
                )
            else:
                logger.info("Start point notice cleared.")
            self._emit_start_point_notice(watch.moved)
        except Exception:
            self._start_point = None
            self._start_point_spring_until = 0.0
            logger.exception("Start point notice failed: off until the daemon restarts")

    def _emit_start_point_notice(self, active: bool) -> None:
        # Not a safety_event: apps show those as a cutout, with a banner and a beep.
        self._emit_event(
            {
                "type": "motor_notice",
                "notice": "START_POINT_MOVED",
                "active": active,
                "timestamp": time.time(),
            }
        )

    def _forget_start_point(self) -> None:
        """No live telemetry (the link is lost, or the loop starts): nothing seen before counts."""
        self._start_point_spike = (0.0, 0.0)
        self._start_point_spring_until = 0.0
        if self._start_point is not None and self._start_point.reset() == START_POINT_CLEARED:
            self._emit_start_point_notice(False)

    def _start_point_springing(self, now: float, left_pos: float, right_pos: float) -> bool:
        """The jump itself, or the hands springing out as the pull goes: no movement to the
        inactivity cutoff. Anything further than SPRING_BAND from the new zero ends it at once, and
        is movement however slowly it got there (the cutoff's reference followed it this far)."""
        if now >= self._start_point_spring_until:
            return False
        board = (
            left_pos + self.cable_zero_offsets["left"],
            right_pos + self.cable_zero_offsets["right"],
        )
        if any(abs(p) > SPRING_BAND for p in board):
            self._start_point_spring_until = 0.0
            self._last_cable_activity_ts = now
            return False
        return True

    def _remove_start_point_spike(self, frame: TelemetryFrame, jumped: bool) -> None:
        """Take a start-point jump out of the frame's velocity. The cables didn't move, but
        _build_frame_from_swolectl() derives velocity from the position change, so the jump reads
        as ~420, fading over ~1.3 s: it would stand as the set's peak velocity and restart the
        inactivity cutoff. Its smoothing is linear, so what the jump added can be subtracted, and
        real movement meanwhile stays. A speed the board measured itself has no jump in it and is
        left alone.

        Still reads as 0.1 meanwhile, not 0: at 0 the kiosk's VbtTracker derives a velocity of its
        own from the same position jump."""
        if jumped:
            self._start_point_spike = self._smoothed_cable_vel
            frame.left_cable.velocity = frame.right_cable.velocity = 0.1
            return
        if self._velocity_smoothed:  # fades with _smoothed_cable_vel, so only when that did
            left, right = (v * 0.82 if v >= 1.0 else 0.0 for v in self._start_point_spike)
            self._start_point_spike = (left, right)
        for cable, spike, board_speed in zip(
            (frame.left_cable, frame.right_cable), self._start_point_spike, self._board_speeds
        ):
            if spike > 0.0 and not board_speed:
                rest = round(cable.velocity - spike, 1)
                cable.velocity = rest if rest >= 1.5 else 0.1

    async def _hardware_telemetry_loop(self) -> None:
        self._end_loop_error_streak(recovered=False)
        self._forget_start_point()
        while True:
            self._loop_stall.tick()
            try:
                # First, on every tick: a stuck loop stop, or stops that keep failing, are dealt
                # with whatever the cutoffs, the heartbeat or the link do (see the method).
                await self._supervise_loop_stop(time.monotonic())
                if self._link_lost:
                    self._end_loop_error_streak(recovered=False)
                    self._forget_start_point()
                    await self._link_recovery_step()
                    await asyncio.sleep(0.2)
                    continue
                if self._controller_link_dead():
                    await self._on_link_lost("serial reader stopped (device disconnected?)")
                    continue

                await self._check_watchdog()

                if hasattr(self._controller, "read_telemetry_frame") and callable(
                    self._controller.read_telemetry_frame
                ):
                    raw = await _invoke_controller(self._controller.read_telemetry_frame)
                    frame = self._parse_hardware_frame(raw)
                else:
                    frame = self._build_frame_from_swolectl()

                await self._check_uncommanded_engage(bool(frame.weight_enabled))
                await self._check_bar_tilt_safety(
                    frame.left_cable.position, frame.right_cable.position
                )
                self._note_start_point(frame)
                await self._check_inactivity_safety(
                    frame.left_cable.position,
                    frame.right_cable.position,
                    frame.left_cable.velocity,
                    frame.right_cable.velocity,
                )
                self._emit_event(frame.model_dump())
                # A good frame ends the frame-error streak only; failed loop stops are counted
                # apart (_loop_stop_failures).
                self._link_io_errors = 0
                self._end_loop_error_streak(recovered=True)
                await asyncio.sleep(0.033)  # ~30Hz
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                try:
                    await self._on_telemetry_loop_error(exc)
                except Exception as handler_exc:
                    # Never let the error path end the loop: the watchdog runs here too.
                    logger.critical("Telemetry-loop error handling failed: %s", handler_exc)
                await asyncio.sleep(0.1)

    def _build_frame_from_swolectl(self) -> TelemetryFrame:
        """Build a unified 30Hz TelemetryFrame from live swolectl.Controller state."""
        ctrl = self._controller
        arm_positions = self._read_swolectl_arm_positions()
        motor_t = getattr(ctrl, "telemetry", None) if ctrl is not None else None
        self._frame_sample = motor_t
        self._velocity_smoothed = False
        if motor_t is not None:
            left_pos = round(
                float(getattr(motor_t, "left_cable_position", 0.0))
                - self.cable_zero_offsets["left"],
                1,
            )
            right_pos = round(
                float(getattr(motor_t, "right_cable_position", 0.0))
                - self.cable_zero_offsets["right"],
                1,
            )
            left_vel = round(float(getattr(motor_t, "left_cable_speed", 0.0)), 1)
            right_vel = round(float(getattr(motor_t, "right_cable_speed", 0.0)), 1)
            self._board_speeds = (abs(left_vel) >= 0.1, abs(right_vel) >= 0.1)
            now_mono = time.monotonic()
            if self._prev_cable_pos is not None and self._prev_cable_ts > 0.0:
                dt = now_mono - self._prev_cable_ts
                if 0.015 <= dt <= 0.5:
                    delta_l = abs(left_pos - self._prev_cable_pos[0])
                    delta_r = abs(right_pos - self._prev_cable_pos[1])
                    # Deadzone (>= 0.4) + conservative scale so micro-jitter never spikes VBT
                    raw_dl = (delta_l / dt) * 0.5 if delta_l >= 0.4 else 0.0
                    raw_dr = (delta_r / dt) * 0.5 if delta_r >= 0.4 else 0.0
                    sm_l = 0.18 * raw_dl + 0.82 * self._smoothed_cable_vel[0]
                    sm_r = 0.18 * raw_dr + 0.82 * self._smoothed_cable_vel[1]
                    if sm_l < 1.0:
                        sm_l = 0.0
                    if sm_r < 1.0:
                        sm_r = 0.0
                    self._smoothed_cable_vel = (sm_l, sm_r)
                    self._velocity_smoothed = True
                    if abs(left_vel) < 0.1 and sm_l >= 1.5:
                        left_vel = round(sm_l, 1)
                    if abs(right_vel) < 0.1 and sm_r >= 1.5:
                        right_vel = round(sm_r, 1)
            self._prev_cable_pos = (left_pos, right_pos)
            self._prev_cable_ts = now_mono
            applied = round(
                float(
                    getattr(
                        motor_t,
                        "applied_resistance_lb",
                        getattr(motor_t, "total_weight_lb", 0.0),
                    )
                ),
                1,
            )
            reps = int(getattr(motor_t, "rep_count", self.rep_count))
            self.rep_count = reps
            hw_enabled = bool(getattr(motor_t, "device_enabled", self.weight_enabled))
            return TelemetryFrame(
                type="telemetry",
                mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
                weight_enabled=hw_enabled,
                target_weight_lb=self.target_weight_lb,
                applied_resistance_lb=applied if hw_enabled else 0.0,
                profile_mode=self.profile_mode,
                modifier_pct=self.modifier_pct,
                rep_count=reps,
                accessory=self.active_accessory,
                left_cable=CableState(
                    position=left_pos,
                    velocity=left_vel,
                    load_lb=applied if hw_enabled else 0.0,
                ),
                right_cable=CableState(
                    position=right_pos,
                    velocity=right_vel,
                    load_lb=applied if hw_enabled else 0.0,
                ),
                arm_positions=arm_positions,
                motor_state=self.state,
                held_press_confirming=self._held_press_fault_only(),
                motor_base_weight_lb=_engaged_reading_lb(motor_t, "base_weight_lb", hw_enabled),
                spotted_weight_lb=_engaged_reading_lb(motor_t, "spotted_weight_lb", hw_enabled),
            )
        return TelemetryFrame(
            type="telemetry",
            mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
            weight_enabled=self.weight_enabled,
            target_weight_lb=self.target_weight_lb,
            profile_mode=self.profile_mode,
            modifier_pct=self.modifier_pct,
            rep_count=self.rep_count,
            accessory=self.active_accessory,
            arm_positions=arm_positions,
            motor_state=self.state,
            held_press_confirming=self._held_press_fault_only(),
        )

    def _held_press_fault_only(self) -> bool:
        """The FAULT reported now is only a refused button press's provisional one, while it confirms
        its disengage (TelemetryFrame.held_press_confirming): the press began outside FAULT and no
        fault has been decided since (the telemetry-loop fail-safe clears
        _held_press_fault_provisional when it enters FAULT meanwhile). Only until the press's cap
        (_held_press_display_until), and no longer once its confirmation failed: the drain after it
        can outlast the cap, and the fault must show then, not when the drain ends. Display only:
        fault accounting reads the flags themselves."""
        return (
            self.state == "FAULT"
            and self._held_press_confirming
            and self._held_press_fault_provisional
            and time.monotonic() < self._held_press_display_until
        )

    async def _mock_telemetry_loop(self) -> None:
        try:
            while True:
                await asyncio.sleep(0.033)
                await self._supervise_loop_stop(time.monotonic())
                await self._check_watchdog()

                (
                    left_pos,
                    right_pos,
                    left_vel,
                    right_vel,
                    applied,
                    rep_done,
                ) = self._mock_sim.step(
                    dt=0.033,
                    weight_enabled=self.weight_enabled,
                    target_weight_lb=self.target_weight_lb,
                    profile_mode=self.profile_mode,
                    modifier_pct=self.modifier_pct,
                    current_rep_count=self.rep_count,
                )
                if rep_done:
                    self.rep_count += 1

                await self._check_bar_tilt_safety(left_pos, right_pos)
                await self._check_inactivity_safety(left_pos, right_pos, left_vel, right_vel)

                frame = TelemetryFrame(
                    type="telemetry",
                    mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
                    weight_enabled=self.weight_enabled,
                    target_weight_lb=self.target_weight_lb,
                    applied_resistance_lb=applied if self.weight_enabled else 0.0,
                    profile_mode=self.profile_mode,
                    modifier_pct=self.modifier_pct,
                    rep_count=self.rep_count,
                    accessory=self.active_accessory,
                    left_cable=CableState(
                        position=left_pos,
                        velocity=left_vel,
                        load_lb=applied if self.weight_enabled else 0.0,
                    ),
                    right_cable=CableState(
                        position=right_pos,
                        velocity=right_vel,
                        load_lb=applied if self.weight_enabled else 0.0,
                    ),
                    arm_positions=ArmPositions(**self._mock_sim.arm_positions),
                    # Gated on weight_enabled at frame time, like applied, in case a check above
                    # ever yields (today a cutoff only schedules its WEIGHT OFF as a task).
                    motor_state=self.state,
                    motor_base_weight_lb=(
                        self._mock_sim.last_base_weight_lb if self.weight_enabled else None
                    ),
                    spotted_weight_lb=(
                        self._mock_sim.last_spotted_weight_lb if self.weight_enabled else None
                    ),
                )
                self._emit_event(frame.model_dump())
        except asyncio.CancelledError:
            logger.info("Mock telemetry loop stopped.")

    def _parse_hardware_frame(self, raw: Union[bytes, dict]) -> TelemetryFrame:
        """Decode raw 0x1024/0x1020/0x1021/0x1025 telemetry payload into TelemetryFrame."""
        if isinstance(raw, dict):
            return TelemetryFrame(**raw)
        if isinstance(raw, (bytes, bytearray)) and len(raw) >= 24:
            # Standard packed little-endian telemetry struct (left_pos, right_pos, left_vel, right_vel, load, reps)
            left_pos, right_pos, left_vel, right_vel, applied, reps = struct.unpack(
                "<fffffI", raw[:24]
            )
            return TelemetryFrame(
                type="telemetry",
                mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
                weight_enabled=self.weight_enabled,
                target_weight_lb=self.target_weight_lb,
                applied_resistance_lb=round(applied, 1),
                profile_mode=self.profile_mode,
                modifier_pct=self.modifier_pct,
                rep_count=int(reps),
                accessory=self.active_accessory,
                left_cable=CableState(
                    position=round(left_pos, 1),
                    velocity=round(left_vel, 1),
                    load_lb=round(applied, 1),
                ),
                right_cable=CableState(
                    position=round(right_pos, 1),
                    velocity=round(right_vel, 1),
                    load_lb=round(applied, 1),
                ),
                arm_positions=self._read_swolectl_arm_positions(),
                motor_state=self.state,
            )
        return TelemetryFrame(
            mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
            weight_enabled=self.weight_enabled,
            target_weight_lb=self.target_weight_lb,
            profile_mode=self.profile_mode,
            modifier_pct=self.modifier_pct,
            rep_count=self.rep_count,
            accessory=self.active_accessory,
            arm_positions=self._read_swolectl_arm_positions(),
            motor_state=self.state,
        )

    async def _release_timed_off_unlocked(self, ctrl: Any) -> None:
        """Not left on for Stock: one more try, sent without waiting for the answer. Only once the
        board has confirmed the release's disengage; a feature left on only takes weight off."""
        deadline = time.monotonic() + SLEEP_FRESH_SAMPLE_WAIT_SEC
        while not self._latest_disengage_write_confirmed():
            if self._weight_off_waits() or time.monotonic() >= deadline:
                return
            await asyncio.sleep(0.01)
        if not self._hardware_reports_engaged() and not self._weight_off_waits():
            self._timed_off_owed_until = 0.0  # nothing is read after this: send it regardless
            await self._timed_off_exchange(ctrl, self._timed_off_set(False), lambda: True)

    async def release_port(self) -> None:
        """Disengage motor power, stop telemetry loop, and release serial port for Stock mode / shutdown."""
        # Counted from here, with no await before the release takes its place in the _cmd_lock
        # queue: a refused button press's disengage asked for after this point would only queue
        # behind the release (see disengage_after_refused_press()).
        self._port_releases += 1
        try:
            await self._release_port()
        finally:
            self._port_releases -= 1

    async def _release_port(self) -> None:
        """release_port(), counted in _port_releases by its caller."""
        async with self._cmd_lock:
            # No loop stop is started while the release runs, and one waiting for the lock (none
            # is writing: this holds it) is cancelled, also one queued during the release's own
            # write, before the lock is released: the disengage below replaces it, and it must
            # not run after the release (its cutoff event would come with no write behind it).
            # The release's own disengage is not a loop stop: nothing here holds it up.
            if self.state == "SLEEPING":
                # Shutdown while asleep: the port is closed already and the board was confirmed off
                # before that, so nothing is sent. (A switch to Stock wakes the motor first.)
                self._stop_sleep_watch()
                if self._wake_task is not None:
                    self._wake_task.cancel()  # still waiting for the port or for this lock
                logger.info("Motor port already released for sleep: nothing to send")
                return
            self._loop_stops_blocked = True
            self._retire_link_stops("motor released to Stock mode")
            try:
                ctrl = self._controller
                release_off_failed = False
                if ctrl is None and not self.mock_mode and self.state == "STOCK_MODE":
                    # The port is already released (a second Switch to Stock, or shutdown in
                    # Stock mode): nothing to send, no command, and the record stays as it is.
                    # (With no controller on a lost link, between reconnect attempts, the
                    # disengage below raises, so the weight stays counted as possibly on.)
                    pass
                else:
                    try:
                        await self._disable_resistance_unlocked()
                    except Exception as exc:
                        release_off_failed = True
                        logger.error("Failed to disable resistance before port release: %s", exc)
                # This release's own disengage failed on a link that can send one (e.g. a lost
                # link, one declared lost while it waited behind a hung write, an I/O error or a
                # short write): nothing confirms the board is off, and the close below may wait
                # behind an earlier disengage write still running on this controller (a worker
                # thread whose stop was cancelled). Count the weight as possibly on (FAULT) and
                # keep it so after the close: the next Custom bring-up disengages and confirms
                # first. A read-only link can't send one at all: its record is left as it was.
                # (A failed write already counts so, see _disable_resistance_unlocked(); this also
                # covers a disengage refused before its write, e.g. on a lost link.) Set before
                # the stall check below, so a refused release leaves it the same way.
                possibly_on = release_off_failed and not self._read_only_link()
                if possibly_on:
                    self.weight_enabled = True
                    self.state = "FAULT"
                if (
                    self._timed_off_pending
                    and not release_off_failed
                    and self._can_ask_timed_off(ctrl)
                ):
                    await self._release_timed_off_unlocked(ctrl)
                if not self._loop_stall.begin_release():  # before the loop stops: no stall
                    # The watchdog has committed to exit (within LOOP_STALL_EXIT_GRACE_SEC): keep
                    # the port, and the weight as recorded above; a restart disengages first.
                    raise RuntimeError(
                        "The daemon is restarting after a telemetry-loop stall: the motor port is "
                        "not released (WEIGHT OFF attempted)"
                    )
                if possibly_on:
                    logger.critical(
                        "Releasing the motor port without a disengage that went out: the weight "
                        "is counted as possibly on (FAULT). The close may wait for a running "
                        "write; if it never returns, only a daemon restart releases the port (use "
                        "the power switch if in doubt)."
                    )
                elif release_off_failed:
                    pass  # read-only: nothing could be sent, nothing is reported off
                elif ctrl is None and not self.mock_mode:
                    pass  # no port open (e.g. a second release): nothing written, nothing reported
                else:
                    self.weight_enabled = False
                await self._stop_loop_and_close_port_unlocked("release")
                self.state = "STOCK_MODE"
            finally:
                self._retire_link_stops("motor released to Stock mode")
                self._loop_stops_blocked = False
