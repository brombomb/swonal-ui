"""Motor controller abstraction, safety watchdog, and Phase 1.5 Bar Tilt Cutout."""
from __future__ import annotations

import asyncio
import glob
import inspect
import json
import logging
import math
import os
from pathlib import Path
import struct
import threading
import time
from typing import Any, Callable, Dict, Optional, Union

from pydantic import BaseModel, Field

if not hasattr(BaseModel, "model_dump"):
    BaseModel.model_dump = BaseModel.dict  # type: ignore[attr-defined]

from src.mock_motor import MockMotorSimulator

logger = logging.getLogger("tonal-daemon.motor")

# What the kiosk/companion says is attached; the Tonal does not detect attachments. It only
# changes behaviour in one place: the bar-tilt cutout runs with BAR and nothing else.
VALID_ACCESSORIES = {"HANDLES", "BAR", "ROPE", "ANKLE_STRAPS", "BODYWEIGHT"}
STANDARD_PROFILES = {"standard", "eccentric", "chains", "spotter", "burnout", "smart_flex"}
EXPERIMENTAL_PROFILES = {
    "bell_eccentric",
    "reverse_chains_eccentric",
    "chains_eccentric",
    "quadratic_eccentric",
    "perturbation",
    "reverse_chains",
    "eccentric_reduction",
}
MODIFIER_PROFILES = {"eccentric", "chains", "smart_flex"} | EXPERIMENTAL_PROFILES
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
# After the reconnect disengage, how long to wait for the board's own enable latch to read off.
# Without that the outage continues and the link is retried.
LINK_DISENGAGE_CONFIRM_SEC = 1.0
# The latch must read off in every new sample seen for this long (and in at least
# LINK_DISENGAGE_SETTLE_SAMPLES of them). swolectl's reader does read(512) with a 0.1 s timeout,
# so frames arrive in batches up to ~100 ms old: the first sample after the write can predate the
# board applying the disengage. The window spans more than two such batches.
LINK_DISENGAGE_SETTLE_SEC = 0.25
LINK_DISENGAGE_SETTLE_SAMPLES = 3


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

    ``code`` is ``"ENGAGED"`` (the weight is on) or ``"LINK_LOST"`` (the motor board link is down,
    so the weight state isn't known). A ValueError, so callers that only catch ValueError still
    report it instead of dropping the client.
    """

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


class CableState(BaseModel):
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


# expected_accessory after a daemon restart when the kept declaration can't be read: matches no
# attachment, so button engages stay held until an app declares (or clears) one again.
UNKNOWN_ACCESSORY = "UNKNOWN"
# The longest owner an expect_accessory may name (an app's id for its declaration; see
# MotorBridge.set_expected_accessory).
MAX_DECLARATION_OWNER_LEN = 64

# Where the motor firmware verified from the board's cold-start version announcement (0x1000) is
# kept, so a warm link (the board already streaming, which never announces) can be checked against
# it. Next to the arm-position and expected-accessory files. See _verify_link_firmware().
DEFAULT_FIRMWARE_RECORD_PATH = "/data/local/swonal-motor-firmware.json"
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


class ButtonEngageRefused(RuntimeError):
    """A Smart Handle / Bar button press asked to engage while the app still owes an attachment.

    Raised by ``toggle_resistance(from_button=True)`` when an app has declared, with
    ``set_expected_accessory``, the attachment of the step it shows and the daemon's
    ``active_accessory`` is still another one (the app's ``set_accessory`` hasn't landed yet).
    Turning the weight off is never refused. A RuntimeError, so callers that already catch
    RuntimeError from toggle_resistance keep working.
    """

    code = "ACCESSORY_PENDING"

    def __init__(self, expected_accessory: str, active_accessory: str) -> None:
        super().__init__(
            "Refused: the attachment for this step (%s) has not reached the daemon yet "
            "(active: %s)" % (expected_accessory, active_accessory)
        )
        self.expected_accessory = expected_accessory
        self.active_accessory = active_accessory


class DisengageNotConfirmedError(RuntimeError):
    """The link came up, but the board did not confirm resistance off after the disengage.

    The bridge is left in FAULT with weight_enabled True; telemetry, the watchdog and
    disable_resistance() keep working, and a later initialize() tries again.
    """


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
    """

    def __init__(self, controller: Any):
        self._controller = controller
        self._lock = threading.Lock()
        self._capturing = False
        self._samples: list = []

    def on_frame(self, frame: Any) -> None:
        if getattr(frame, "message_type", None) != MSG_MOTOR_TELEMETRY:
            return
        with self._lock:
            if not self._capturing:
                return
            sample = getattr(self._controller, "telemetry", None)
            self._samples.append(
                (time.monotonic(), getattr(sample, "device_enabled", None), sample)
            )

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
        return samples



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

class MotorBridge:
    """Manages communication with Tonal V1 Luminary Micro controller or offline mock."""

    def __init__(
        self,
        config: dict,
        controller: Any = None,
        controller_factory: Optional[Callable[[str], Any]] = None,
    ):
        self.config = config
        env_mock = os.getenv("MOCK_TONAL", "").strip().lower() in {"1", "true", "yes"}
        self.mock_mode = env_mock or bool(config.get("daemon", {}).get("mock_mode", False))
        self.port = config.get("serial", {}).get("port", "/dev/ttyACM0")
        self._configured_port = self.port
        self._controller_factory = controller_factory
        self._link_lost = False
        self._link_io_errors = 0
        self._last_reconnect_attempt = 0.0

        safety_cfg = config.get("safety", {})
        self.max_weight = float(safety_cfg.get("maximum_resistance_lb", 200.0))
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

        self.state = "DISCONNECTED"
        self.weight_enabled = False
        self.maintenance_locked = False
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
            expected_path = "/data/local/swonal-expected-accessory.json"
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
        # The link's latest bring-up got past its firmware refusal (no other firmware announced),
        # so it writes the minimum profile there itself: see set_experimental_modes_enabled().
        self._link_takes_minimum_profile = False
        # Why the last reconnect kept its link in FAULT (see _try_reconnect()), for initialize().
        self._retained_link_fault: Optional[DisengageNotConfirmedError] = None
        self.cable_zero_offsets = {"left": 0.0, "right": 0.0}
        self.last_calibrated_at: Optional[float] = None

        self.last_heartbeat = time.monotonic()
        self.last_interaction = time.monotonic()
        self._cmd_lock = asyncio.Lock()
        # WEIGHT OFF during a bring-up on a usable link (see disable_resistance()): while
        # _bring_up_link_unlocked() holds _cmd_lock, disable_resistance() (and a toggle that turns
        # the weight off) sends its disengage without waiting for the lock. The bring-up waits for
        # those writes before it releases the lock. Each one bumps _off_epoch, and so does a
        # bring-up that disengaged, so an enable that was already waiting for the lock is refused
        # when it gets it instead of undoing the off.
        self._bring_up_active = False
        # True from the start of a bring-up that will send its own disengage to end an engagement
        # the daemon commanded (e.g. a re-init from ACTIVE_WEIGHT_ON) until that disengage has
        # been confirmed or has failed, or a WEIGHT OFF has been sent meanwhile: until then the
        # uncommanded-engage guard leaves the latch to it.
        self._bring_up_disengaging = False
        self._bring_up_offs: list = []
        self._off_epoch = 0
        self._telemetry_callbacks: list[Callable[[dict], Any]] = []
        self._loop_task: Optional[asyncio.Task] = None
        self._controller = controller
        self._frame_callback_ctrl: Any = None  # the controller _on_swolectl_frame is registered on
        self._arm_cache_path = Path(
            config.get("daemon", {}).get(
                "arm_cache_path", "/data/local/swonal-arm-positions.json"
            )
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
        self._last_disable_telemetry_obj: Any = None
        self._disengage_needs_confirmation: bool = False
        self._uncommanded_latch_since: Optional[float] = None
        self._last_uncommanded_alert_ts: float = 0.0
        self._connected_ble_accessories: dict[int, dict[str, Any]] = {}
        self._recent_aux_frames: list[dict[str, Any]] = []
        self._raw_column_rotation_bytes: Optional[bytes] = None
        self._prev_cable_pos: Optional[tuple[float, float]] = None
        self._prev_cable_ts: float = 0.0
        self._smoothed_cable_vel: tuple[float, float] = (0.0, 0.0)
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

        # Record non-periodic/auxiliary protocol frames (BLE, device announcements, etc.) for diagnostics
        if msg_type not in (0x1024, 0x102E, 0x1020, 0x1021, 0x1025, 0x1001, 0x1018, 0x1019, 0x1010):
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
            if now - self._last_mcb_button_ts < 0.40:
                return
            self._last_mcb_button_ts = now
            event = {
                "type": "handle_event",
                "action": "toggle_weight",
                "source": "mcb_ble",
                "accessory_source": source,
                "payload_hex": payload.hex(),
                "timestamp": time.time(),
            }
            for cb in list(self._ble_button_callbacks):
                try:
                    cb(event)
                except Exception as exc:
                    logger.error("BLE button callback error: %s", exc)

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

    async def initialize(self, *, startup: bool = False) -> None:
        """Start hardware or mock motor loop.

        ``startup`` marks the daemon's first bring-up (lifespan). If its link never comes up
        (see _bring_up_link_unlocked()), the bridge is left in FAULT with the telemetry loop
        reconnecting and LinkLostDuringBringUpError is raised, which lifespan logs and stays up.
        Stock -> Custom and re-init leave it False and get the failure raised as before.
        """
        self.update_heartbeat()
        self._link_io_errors = 0
        if self.mock_mode:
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
                if not self._link_lost:
                    await self._bring_up_link_unlocked(startup=startup)
                    return
            # The telemetry loop declared link loss while we waited for _cmd_lock: reconnect.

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
        raise RuntimeError("Motor board link lost: reconnect failed (see log)")

    async def _bring_up_link_unlocked(self, *, startup: bool = False) -> None:
        """Open the controller if needed and bring it up (caller holds _cmd_lock, link not lost).

        Runs at daemon startup, on Stock -> Custom, and on re-init (/api/mode/custom while already
        in custom mode, on the live link). Unless the daemon already knows the weight is off (an
        idle link with weight_enabled False), the weight may be on: at startup or after the Stock
        app drove the motor nobody knows, and FAULT means a disengage or enable write failed. So
        send a disengage first and wait for the board to report resistance off, as the reconnect
        does, before saying IDLE_WEIGHT_OFF. If that fails, the link is still brought up (so
        telemetry, the watchdog and WEIGHT OFF keep working) but the bridge ends in FAULT with
        weight_enabled True and raises DisengageNotConfirmedError. A later initialize() retries.

        With ``startup`` (the daemon's first bring-up), a link failure before the link has come up
        (creating the controller or the handshake raised one, see _is_link_bring_up_error()) is
        handed to the reconnect loop (see _hand_failed_startup_to_reconnect()) and raised as
        LinkLostDuringBringUpError, so the daemon stays up instead of exiting with no disengage
        sent. Without it, for other errors (e.g. a firmware mismatch: the board answered) and for
        failures after the handshake, the error is raised as before.
        """
        was_state = self.state
        # IDLE_WEIGHT_OFF with weight_enabled False is only the daemon's record: on a live link
        # the board's own latch must read off in its newest sample too (it can latch on by
        # itself, e.g. a handle button the firmware handles). Otherwise the weight may be on.
        possibly_on = (
            self.weight_enabled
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
        was_commanded_on = self.weight_enabled and was_state != "FAULT"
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
        self._bring_up_offs = []
        self._bring_up_active = True  # from here WEIGHT OFF doesn't wait for _cmd_lock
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
                if possibly_on:
                    try:
                        checked = await self._send_disengage_after_reconnect()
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
                    # This bring-up turned the weight off. An enable (or a toggle, pressed while
                    # the weight still read on) that has waited for the lock since must not
                    # engage it now.
                    self._off_epoch += 1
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
            if off_error is not None or disengage_error is not None or (
                possibly_on
                and ((counted_on and not confirmed_off) or self._hardware_reports_engaged())
            ):
                # Possibly on: a WEIGHT OFF sent meanwhile failed; or the weight counted as on
                # when this bring-up started and it didn't confirm it off (a WEIGHT OFF whose
                # write returned meanwhile cleared weight_enabled, but a returned write is no
                # latch reading); or the board reads the latch on. A bring-up that started with
                # the weight recorded off (e.g. from Stock) and found no latch on keeps it off,
                # as before.
                self.weight_enabled = True
            if startup and not link_up and self._is_link_bring_up_error(exc):
                detail = "%s: %s" % (type(exc).__name__, exc)
                await self._hand_failed_startup_to_reconnect(detail)
                raise LinkLostDuringBringUpError(
                    "Motor board link did not come up at daemon startup (%s); reconnecting, and "
                    "the reconnect disengages first" % detail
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
            if possibly_on:
                self.weight_enabled = True
            raise
        if off_error is not None and disengage_error is None:
            # A WEIGHT OFF sent during the bring-up failed. It may have been asked for because the
            # board latched on after any confirmation above, so don't report the weight off.
            logger.critical("Motor bring-up from %s: WEIGHT OFF sent meanwhile FAILED: %s", was_state, off_error)
            disengage_error = off_error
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
        if possibly_on and not checked and not self._read_only_latch_off():
            # Read-only: nothing was sent or checked, and the board's own latch doesn't read off.
            self.state = "FAULT"
            self.weight_enabled = True
            logger.critical(
                "Motor bring-up from %s (read-only: no disengage sent): the board's latch is on "
                "or unknown, so staying in FAULT with the weight counted as possibly on.",
                was_state,
            )
            raise DisengageNotConfirmedError(
                "Motor board latch not reported off (read-only: no disengage can be sent)"
            )
        self.state = "IDLE_WEIGHT_OFF"
        if possibly_on:
            self._mark_disengaged()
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

    async def _hand_failed_startup_to_reconnect(self, detail: str) -> None:
        """The daemon's first bring-up failed before its link came up: no disengage has been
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
        await self._on_link_lost("bring-up at daemon startup failed: %s" % detail)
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
        return Controller(port=port, safety=safety)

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
        await self._bring_up_finish()
        return confirmed

    async def _bring_up_handshake(self) -> None:
        """Board/firmware check and swolectl's bring-up (no motor command)."""
        # Nothing verified on this link yet (see firmware_status()): until _verify_link_firmware()
        # says otherwise, loads are refused (see _check_firmware_verified_for_load()).
        self._set_firmware_status(FIRMWARE_VERIFIED_BY_NONE, None, FIRMWARE_NOT_CHECKED_PROBLEM)
        self._link_takes_minimum_profile = False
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
        """Frame callback, arm-sensor queries, firmware check (the board's announcement, or the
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
        first: only a power cycle clears it). If the latch read on again before or after the profile
        write and a re-sent disengage wasn't confirmed, that DisengageNotConfirmedError is raised
        instead."""
        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")
        if (
            self._frame_callback_ctrl is not self._controller
            and hasattr(self._controller, "add_frame_callback")
            and callable(self._controller.add_frame_callback)
        ):
            # Once per controller: re-init on the same live controller must not add it again.
            self._controller.add_frame_callback(self._on_swolectl_frame)
            self._frame_callback_ctrl = self._controller
        await self.poll_arm_sensors()

        announcement = getattr(self._controller, "last_announcement", None)
        self._refuse_announced_mismatch(announcement, expected_fw)
        firmware_problem = await self._verify_link_firmware(announcement, expected_fw)
        # No other firmware version announced on this link (none, the expected one, or one
        # without a readable version): the bring-up writes the minimum here itself.
        self._link_takes_minimum_profile = True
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
            if getattr(late, "firmware_version", None) != expected_fw:
                self._link_takes_minimum_profile = False
            self._refuse_announced_mismatch(late, expected_fw)
            firmware_problem = await self._verify_link_firmware(late, expected_fw)
        failed = (
            firmware_problem is not None or profile_error is not None or redisengage_error is not None
        )
        if publish_idle and not failed:
            self.state = "IDLE_WEIGHT_OFF"
        self._ensure_hardware_loop()
        if not failed:
            return
        self.state = "FAULT"
        self.weight_enabled = True  # counts as possibly on (a stale profile, or not confirmed off)
        if redisengage_error is not None:
            logger.critical(
                "Motor bring-up: the latch read on again (before or after the minimum-weight "
                "profile) and the disengage was NOT confirmed (%s). Staying in FAULT; enables are "
                "refused.",
                redisengage_error,
            )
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
        disengage was needed. The profile is not written while the latest latch sample reads on:
        if it reads on again (e.g. a handle press during the bring-up's arm-sensor queries), the
        disengage is sent again and must be confirmed first, else DisengageNotConfirmedError is
        raised. The latch is known only from samples, as for every load change (see
        _check_disengaged_for_load()), and swolectl has no write that applies only while the
        board is off: a press after the last sample can engage the board before the write lands.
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
            self._link_takes_minimum_profile = False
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
        # The minimum to one decimal, rounded up so it never falls below a configured minimum
        # with more decimals (swolectl and set_weight refuse a weight under it).
        weight_lb = math.ceil(float(self.min_weight) * 10 - 1e-9) / 10.0
        # Not _set_target_weight_unlocked(): a reconnect runs this before it clears _link_lost,
        # which that refuses. The profile is the one set_weight sends for "standard".
        if callable(configure):
            try:
                from swolectl.messages import ResistanceMode, ResistanceProfile
            except ImportError:
                # As set_weight does: a controller without swolectl's messages takes the weight.
                await _finish_even_if_cancelled(_invoke_controller(configure, weight_lb))
            else:
                profile = ResistanceProfile.for_mode(weight_lb, ResistanceMode.BASIC)
                await _finish_even_if_cancelled(_invoke_controller(configure, profile))
        else:
            await _finish_even_if_cancelled(
                _invoke_controller(set_profile, weight_lb=weight_lb, mode="standard", modifier_pct=0)
            )
        self.target_weight_lb = weight_lb
        self.profile_mode = "standard"
        self.modifier_pct = 0
        # The standard profile replaces any experimental one an earlier revert still owed.
        self._pending_experimental_revert = False
        # A press the firmware handles can land while the write goes out (the check above reads
        # the newest sample before it): turn that off too before the caller releases the lock,
        # instead of leaving it to a queued WEIGHT OFF or the uncommanded-engage guard.
        await self._disengage_if_latched_on("after the minimum-weight profile")
        return True

    async def _disengage_if_latched_on(self, when: str) -> None:
        """If the newest latch sample reads on (e.g. a handle button the firmware handles),
        disengage and wait for the board to confirm it, for _write_bring_up_profile() (caller
        holds _cmd_lock). Raises DisengageNotConfirmedError if the disengage isn't confirmed or
        the latch still reads on after it.

        Like any bring-up that disengages, it bumps _off_epoch, before the disengage and again
        once the board's confirmation has ended, so an enable (or a button press read as one:
        the weight is still recorded off) asked for before or during it is refused once it gets
        the lock, even when the caller started with the weight known off (an idle re-init, which
        bumps nothing itself). One asked for after it is not. If it is cancelled before the board confirms the
        disengage, the bridge stays in FAULT with the weight counted as possibly on: the latch
        read on, and nothing has confirmed it off since."""
        if not self._hardware_reports_engaged():
            return
        logger.warning(
            "Motor board latched on after the bring-up confirmed it off (e.g. a handle button "
            "the firmware handles): disengaging again %s",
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
                "Motor board latched on again during the bring-up (%s) and the disengage was not "
                "confirmed: %s" % (when, exc)
            ) from exc
        finally:
            self._off_epoch += 1  # also refuse what was asked for during the confirmation
        if self._hardware_reports_engaged():
            raise DisengageNotConfirmedError(
                "Motor board latched on again during the bring-up (%s) and its latch still reads "
                "on after the disengage: it may be engaged" % when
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

        effective_mod = (
            min(60, modifier_pct)
            if (profile in ("eccentric", "smart_flex") or profile in EXPERIMENTAL_PROFILES)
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
                        sw_mode = mode_map.get(self.profile_mode, ResistanceMode.BASIC)
                        intensity = float(self.modifier_pct)
                        if sw_mode is not ResistanceMode.CHAINS:
                            intensity = min(60.0, intensity)
                        profile_obj = ResistanceProfile.for_mode(
                            self.target_weight_lb,
                            sw_mode,
                            intensity_percent=intensity,
                            allow_experimental=self.experimental_modes_enabled,
                        )
                        await _finish_even_if_cancelled(
                            _invoke_controller(self._controller.configure_resistance, profile_obj)
                        )
                    except ImportError:
                        await _finish_even_if_cancelled(
                            _invoke_controller(
                                self._controller.configure_resistance, self.target_weight_lb
                            )
                        )
                elif hasattr(self._controller, "set_profile") and callable(self._controller.set_profile):
                    await _finish_even_if_cancelled(
                        _invoke_controller(
                            self._controller.set_profile,
                            weight_lb=self.target_weight_lb,
                            mode=self.profile_mode,
                            modifier_pct=self.modifier_pct,
                        )
                    )
            except Exception:
                self.target_weight_lb, self.profile_mode, self.modifier_pct = previous_state
                raise

    def _check_disengaged_for_load(self) -> None:
        """Raise MotorLoadRefused unless a ``require_disengaged`` load may go to the motor now."""
        if self._link_lost:
            raise MotorLoadRefused("LINK_LOST", "Refused: motor board link lost (reconnecting)")
        if self.weight_enabled or self._hardware_reports_engaged():
            raise MotorLoadRefused("ENGAGED", "Refused: weight is engaged")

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
        async with self._cmd_lock:
            self._check_firmware_verified_for_load()
            if require_disengaged:
                self._check_disengaged_for_load()
            await self._set_target_weight_unlocked(weight_lb, profile, modifier_pct)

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
        kiosk shows the message; the web UI shows no code-less error."""
        problem = self.firmware_status()["firmware_problem"]
        if problem is None:
            return
        if FIRMWARE_POWER_CYCLE_HINT not in problem:
            problem = "%s; %s" % (problem, FIRMWARE_POWER_CYCLE_HINT)
        raise ValueError("Cannot change resistance: %s" % problem)

    def _board_disengage_confirmed(self) -> bool:
        """True only when resistance is confirmed disengaged (including a fresh board frame after disable)."""
        if self.weight_enabled:
            return False
        if self.mock_mode or self._controller is None:
            return True
        if self._link_lost:
            return False
        sample = getattr(self._controller, "telemetry", None)
        if getattr(sample, "device_enabled", None) is not False:
            return False
        if self._disengage_needs_confirmation:
            if sample is self._last_disable_telemetry_obj:
                return False
            self._disengage_needs_confirmation = False
        return True

    async def _enable_resistance_unlocked(self) -> None:
        if self._link_lost and not self.mock_mode:
            raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
        if self.maintenance_locked:
            raise RuntimeError("Cannot enable resistance: system update maintenance lock active")
        if self.state == "FAULT":
            raise RuntimeError("Cannot enable resistance: Motor controller in FAULT state")
        if self.state == "STOCK_MODE":
            raise RuntimeError("Cannot enable resistance while in STOCK_MODE")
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
        self.weight_enabled = True
        self.state = "ACTIVE_WEIGHT_ON"
        self._last_cable_activity_ts = time.monotonic()
        self._last_activity_cable_pos = None
        self.update_heartbeat()

    async def enable_resistance(self) -> None:
        """Engage motor resistance (serialized under command lock)."""
        if self._link_lost and not self.mock_mode:  # refuse now, don't queue behind a reconnect
            raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
        epoch = self._off_epoch
        async with self._cmd_lock:
            self._refuse_enable_after_weight_off(epoch)
            await self._enable_resistance_unlocked()

    async def _disable_resistance_unlocked(self) -> None:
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
        if self._controller and not self.mock_mode:
            self._last_disable_telemetry_obj = getattr(self._controller, "telemetry", None)
            self._disengage_needs_confirmation = True
            try:
                if hasattr(self._controller, "disable_resistance") and callable(
                    self._controller.disable_resistance
                ):
                    await _invoke_controller(self._controller.disable_resistance)
                elif hasattr(self._controller, "disable_power") and callable(
                    self._controller.disable_power
                ):
                    await _invoke_controller(self._controller.disable_power)
            except Exception as exc:
                # Keep weight_enabled=True and enter FAULT so watchdogs keep retrying disengage
                logger.critical("Hardware disable_resistance FAILED: %s", exc)
                self.state = "FAULT"
                raise
        self.weight_enabled = False
        if self.state not in ("FAULT", "STOCK_MODE"):
            self.state = "IDLE_WEIGHT_OFF"

    async def disable_resistance(self) -> None:
        """Zero and disengage motor resistance (serialized under command lock).

        Used by WEIGHT OFF (REST, WebSocket, the emergency_stop button) and by every cutoff:
        heartbeat watchdog, bar tilt, inactivity, uncommanded engage.
        """
        if self._can_preempt_bring_up():
            # A bring-up (startup, Stock -> Custom, re-init) holds _cmd_lock on a link that can
            # still take writes. Its handshake can wait seconds for a frame, then up to
            # LINK_DISENGAGE_CONFIRM_SEC for the board to report off: don't queue behind it.
            await self._disengage_during_bring_up()
            return
        # Otherwise wait for the lock. Unlike enable/toggle/set_target, this deliberately does NOT
        # fail fast on _link_lost first. If a reconnect holds the lock, waiting lets it finish
        # (bounded by bring_up()'s per-step timeouts, 3 s each, plus LINK_DISENGAGE_CONFIRM_SEC
        # while it waits for the board to report resistance off, plus the minimum-profile write
        # and any re-sent disengage around it: see DECISIONS.md §3), so a disengage during an outage
        # is then sent on the new link and confirmed instead of refused: the old link is dead, and
        # the board may keep its last resistance until a disengage reaches it. If the link is
        # still down once we hold the lock, _disable_resistance_unlocked() raises.
        async with self._cmd_lock:
            await self._disable_resistance_unlocked()

    def _can_preempt_bring_up(self) -> bool:
        """True while _bring_up_link_unlocked() holds _cmd_lock and the controller can be written
        to (open, link not lost). Before swolectl has opened a fresh port there is nothing to send
        on, so WEIGHT OFF waits for the lock as before."""
        ctrl = self._controller
        return (
            self._bring_up_active
            and not self.mock_mode
            and not self._link_lost
            and ctrl is not None
            and bool(getattr(ctrl, "is_open", True))
        )

    async def _disengage_during_bring_up(self) -> None:
        """Send the disengage now, without _cmd_lock (see _can_preempt_bring_up()).

        Safe without the lock because the bring-up holds it: no enable and no controller
        replacement (reconnect, release_port) can run meanwhile; swolectl serializes the bytes of
        concurrent writes (its _write_lock), and a disengage waits for no reply, so it doesn't
        disturb the handshake. The bring-up waits for this write before releasing the lock, and
        a failure keeps it in FAULT. Bumping _off_epoch refuses enables queued before this.

        It also ends a commanded engagement that the bring-up was going to disengage itself: the
        weight was asked off, so a latch that still reads on after this is the guard's again
        (as outside a bring-up), not left to the bring-up's own disengage after the handshake.
        """
        self._off_epoch += 1
        self._bring_up_disengaging = False
        off = asyncio.ensure_future(self._disable_resistance_unlocked())
        self._bring_up_offs.append(off)
        # Shielded: if the caller gives up (e.g. a closed request), the write still completes
        # and the bring-up still waits for it and sees its result.
        await asyncio.shield(off)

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

    def _refuse_enable_after_weight_off(self, epoch: int) -> None:
        """Raise if the weight was turned off after this enable was asked for, by a WEIGHT OFF
        that went past the lock during a bring-up or by the bring-up's own disengage: the enable
        was waiting for that lock, and engaging now would undo the off."""
        if self._off_epoch != epoch:
            raise RuntimeError(
                "Cannot enable resistance: the weight was turned off (WEIGHT OFF or the motor "
                "bring-up's disengage) while this enable waited; ask again"
            )

    async def set_maintenance_lock(self, locked: bool) -> dict:
        """Engage/release maintenance lock (immediately disengages weight and blocks all engagement paths)."""
        async with self._cmd_lock:
            self.maintenance_locked = bool(locked)
            if self.maintenance_locked and self.weight_enabled:
                await self._disable_resistance_unlocked()
            return {
                "maintenance_locked": self.maintenance_locked,
                "weight_enabled": self.weight_enabled,
                "state": self.state,
            }

    def _toggle_turns_off(self) -> bool:
        """A toggle turns the weight off while it is on, and in FAULT (where enables are refused
        anyway) while the board reads its latch on: a WEIGHT OFF whose write returned clears
        weight_enabled, but that is no latch reading, so a second press must not be taken for an
        engage request."""
        return self.weight_enabled or (self.state == "FAULT" and self._hardware_reports_engaged())

    async def set_experimental_modes_enabled(self, enabled: bool) -> dict:
        """Enable or disable experimental unverified Tonal V1 firmware ROM curve modes.

        When disabling while an experimental mode is selected and weight is disengaged,
        automatically reverts the active profile back to ``standard``. If weight is engaged
        or the revert write fails, marks ``_pending_experimental_revert`` so the next enable
        must successfully configure ``standard`` before engaging.

        While the link's motor firmware isn't verified (firmware_problem set; see
        _check_firmware_verified_for_load()) the revert never sends the retained target, which
        after a Stock hand-off can be more than the profile the board holds, and nothing more
        than the configured minimum. On a link the bring-up itself writes to (no other firmware
        announced: a warm board without a usable record) it makes the bring-up's own
        minimum-profile write (_write_bring_up_profile(), on the same terms: disengage confirmed,
        motor commands allowed), so the board doesn't keep an experimental curve that a press the
        firmware handles would engage. On a link refused for other firmware it writes nothing,
        as the bring-up didn't. If nothing was written, the setting still applies and the revert
        stays owed: enables stay refused in FAULT, and the next bring-up that passes with motor
        commands allowed writes the minimum standard profile, which settles it. The reply says
        so in ``revert_deferred``, with HTTP 200, so the clients' sync of the setting (which only
        looks at the status code) doesn't keep failing until a power cycle.
        """
        async with self._cmd_lock:
            deferred: Optional[str] = None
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
                    problem = self.firmware_status()["firmware_problem"]
                    if problem is not None:
                        deferred = problem
                        if (
                            self._link_takes_minimum_profile
                            and self._motor_commands_allowed()
                            and self._board_disengage_confirmed()
                        ):
                            try:
                                if await self._write_bring_up_profile():
                                    deferred = None  # settled at the minimum (see the docstring)
                            except DisengageNotConfirmedError as exc:
                                # The latch read on again (before or after the write) and its
                                # disengage wasn't confirmed: count the weight as possibly on, as
                                # the bring-up does, and keep the revert owed (the next bring-up
                                # writes the minimum again).
                                self.weight_enabled = True
                                self._pending_experimental_revert = True
                                deferred = (
                                    "the minimum-weight standard profile was not settled (%s); %s"
                                    % (exc, problem)
                                )
                            except Exception as exc:
                                deferred = (
                                    "the minimum-weight standard profile was not written (%s); %s"
                                    % (exc, problem)
                                )
                    if deferred is not None and FIRMWARE_POWER_CYCLE_HINT not in deferred:
                        deferred = "%s; %s" % (deferred, FIRMWARE_POWER_CYCLE_HINT)
                    if deferred is not None:
                        logger.warning(
                            "Experimental modes disabled; the revert to standard was not written "
                            "and stays owed (%s)",
                            deferred,
                        )
                    elif problem is not None:
                        logger.warning(
                            "Experimental modes disabled; the motor firmware isn't verified, so "
                            "the revert wrote the minimum-weight standard profile (%s lb), not the "
                            "retained target",
                            self.target_weight_lb,
                        )
                    elif self._board_disengage_confirmed():
                        await self._set_target_weight_unlocked(self.target_weight_lb, "standard", 0)
                        self._pending_experimental_revert = False
            reply: Dict[str, Any] = {
                "status": "ok",
                "experimental_modes_enabled": self.experimental_modes_enabled,
                "profile_mode": self.profile_mode,
            }
            if deferred is not None:
                reply["revert_deferred"] = deferred
            return reply

    async def toggle_resistance(self, from_button: bool = False) -> bool:
        """Toggle weight ON/OFF and return resulting enabled state.

        ``from_button`` marks a Smart Handle / Bar button press. Such a press is refused
        (ButtonEngageRefused) if it would engage while an app's declared expected attachment
        differs from the active one; checked again under the command lock, so a declaration that
        lands while the press waits for the lock still holds it. Turning the weight off is never
        refused. Without a declaration (or without ``from_button``) it behaves as before.
        """
        if self._link_lost and not self.mock_mode:  # refuse now, don't queue behind a reconnect
            raise RuntimeError("Cannot toggle resistance: motor board link lost (reconnecting)")
        if self._toggle_turns_off() and self._can_preempt_bring_up():
            # A toggle that turns the weight off is a WEIGHT OFF: don't queue it behind the
            # bring-up, where it would find the weight already off and engage it instead.
            await self._disengage_during_bring_up()
            return self.weight_enabled
        if from_button and not self._toggle_turns_off():
            self._check_button_engage_allowed()
        epoch = self._off_epoch
        async with self._cmd_lock:
            if self._toggle_turns_off():
                await self._disable_resistance_unlocked()
            else:
                if from_button:
                    self._check_button_engage_allowed()
                self._refuse_enable_after_weight_off(epoch)
                await self._enable_resistance_unlocked()
            return self.weight_enabled

    async def set_accessory(self, accessory: str, require_disengaged: bool = False) -> None:
        """Set the selected accessory (HANDLES, BAR, ROPE, ANKLE_STRAPS, BODYWEIGHT).

        Changing the attachment while resistance is on turns resistance off first, so a switch
        away from BAR can't drop the bar-tilt cutout mid-set. Re-selecting the current
        attachment changes nothing.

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
            self.active_accessory = normalized
            if normalized != "BAR":
                self._bar_tilt_start_time = None

    def _check_button_engage_allowed(self) -> None:
        """Raise ButtonEngageRefused while a declared expected attachment isn't the active one."""
        expected = self.expected_accessory
        if expected is not None and expected != self.active_accessory:
            raise ButtonEngageRefused(expected, self.active_accessory)

    async def set_expected_accessory(
        self, accessory: Optional[str], owner: Optional[str] = None
    ) -> dict:
        """Declare the attachment of the step an app shows (None clears the declaration).

        Opt-in: until an app declares one, button presses engage as before. Applied at once,
        before waiting for the command lock, so a button press that queued behind an in-flight
        command is held by it too. Changes no weight, mode or attachment, so it is never refused
        for an engaged weight. Returns, under the command lock (after any command that was
        already running, such as a button engage), the state the app needs to know whether its
        declaration came in time: if ``weight_enabled`` is True the weight went on before it.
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
            "button_engage_held": expected is not None and expected != self.active_accessory,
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
                logger.warning("Bar Tilt Cutout Triggered! Cable delta=%.1f", delta)
                await self.disable_resistance()
                self._bar_tilt_start_time = None
                event = {
                    "type": "safety_event",
                    "reason": "BAR_TILT_CUTOUT",
                    "delta": round(delta, 1),
                    "timestamp": time.time(),
                }
                self._emit_event(event)
                return True
        else:
            self._bar_tilt_start_time = None
        return False

    async def _check_watchdog(self) -> bool:
        """Emergency disable resistance if client heartbeat expired (monotonic clock)."""
        now = time.monotonic()
        if now - self.last_heartbeat > self.watchdog_timeout_sec:
            if self.weight_enabled and not self._read_only_link():
                logger.warning("Heartbeat missed! Emergency disabling resistance.")
                await self.disable_resistance()
                self._emit_event(
                    {
                        "type": "safety_event",
                        "reason": "WATCHDOG_HEARTBEAT_TIMEOUT",
                        "timestamp": time.time(),
                    }
                )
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
            logger.warning(
                "Inactivity Auto-Cutoff triggered after %.1fs with no cable movement!",
                self.inactivity_cutoff_sec,
            )
            await self.disable_resistance()
            self._last_activity_cable_pos = None
            self._emit_event(
                {
                    "type": "safety_event",
                    "reason": "INACTIVITY_AUTO_CUTOFF",
                    "timeout_sec": self.inactivity_cutoff_sec,
                    "timestamp": time.time(),
                }
            )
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
        self._link_lost = True
        self._last_reconnect_attempt = 0.0
        self.state = "FAULT"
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

    async def _send_disengage_after_reconnect(self) -> bool:
        """Send a disengage and wait for the board to confirm it (raises if it doesn't).

        Returns False, without raising, only for a read-only daemon whose disengage swolectl
        refused: nothing was sent and nothing was checked, which is not "confirmed off" (see
        _read_only_latch_off()). True when the board confirmed resistance off.
        """
        ctrl = self._controller
        tap = self._latch_tap_for(ctrl)
        try:
            # The write runs in a worker thread: if the caller is cancelled, keep its lock until
            # the write has returned. The confirmation wait below stays cancellable.
            if hasattr(ctrl, "disable_resistance") and callable(ctrl.disable_resistance):
                await _finish_even_if_cancelled(_invoke_controller(ctrl.disable_resistance))
            elif hasattr(ctrl, "disable_power") and callable(ctrl.disable_power):
                await _finish_even_if_cancelled(_invoke_controller(ctrl.disable_power))
        except Exception as exc:
            if self._motor_commands_allowed():
                raise
            # Read-only daemon: swolectl's SafetyPolicy refuses disable too; nothing to send.
            logger.warning("Read-only: no disengage sent (%s)", exc)
            return False
        # A completed write is not proof the board applied it. Wait for its own feedback, from
        # samples received after the write returned: one that arrived while it was pending
        # says nothing about it.
        after_write = getattr(ctrl, "telemetry", None)
        if tap is not None:
            tap.start()
        try:
            await self._wait_for_board_resistance_off(ctrl, after_write, tap)
        finally:
            if tap is not None:
                tap.stop()
        return True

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
        or no sample yet, is not reported as off. Used after a read-only bring-up or reconnect (no
        disengage could be sent), and before a bring-up decides it needn't send one."""
        sample = getattr(self._controller, "telemetry", None)
        return getattr(sample, "device_enabled", None) is False

    def _mark_disengaged(self) -> None:
        """After bring_up(disable_first=True) succeeded: weight off, safety timers restarted."""
        self.weight_enabled = False
        self._disengage_needs_confirmation = False
        self._bar_tilt_start_time = None
        self._last_cable_activity_ts = time.monotonic()
        self._last_activity_cable_pos = None
        self._prev_cable_pos = None
    async def _wait_for_board_resistance_off(
        self, ctrl: Any, before: Any, tap: Optional[_LatchSampleTap] = None
    ) -> None:
        """Wait until the board's enable latch (device_enabled, read from its 0x1024 status word)
        reads off in every telemetry sample received after the disengage write for
        LINK_DISENGAGE_SETTLE_SEC, and in at least LINK_DISENGAGE_SETTLE_SAMPLES of them. A sample
        with the latch on (or unknown) restarts the window. Gives up after
        LINK_DISENGAGE_CONFIRM_SEC.

        With a frame tap, every motor telemetry frame is seen, including the ones decoded together
        from one read. Until the tap delivers a frame (or without one), `ctrl.telemetry` is polled:
        swolectl decodes a new MotorTelemetry object per frame, so a different object means a newer
        frame.

        The window is only accepted on a fresh off sample, and it is measured between the receipt
        times of the samples themselves (the tap stamps each frame as it arrives), so off samples
        drained late after an event-loop stall cannot stretch it. If telemetry stops, the deadline
        is reached and the reconnect retries: silence is no proof the latch stayed off."""
        deadline = time.monotonic() + LINK_DISENGAGE_CONFIRM_SEC
        last = before
        off_since = None  # receipt time of the first sample in the current run of off samples
        off_samples = 0
        tap_live = False  # the tap has delivered a frame: from then on it is the only source
        while True:
            now = time.monotonic()
            polled = []
            sample = getattr(ctrl, "telemetry", None)
            if sample is not None and sample is not last:
                last = sample
                # No receipt time without the tap: the poll time is the closest bound we have.
                polled = [(now, getattr(sample, "device_enabled", None))]
            # The baseline (`before`, read right after the write) says nothing about the write.
            # swolectl stores a frame before it calls the tap, so the baseline's own callback can
            # still arrive after the capture started: drop it.
            tapped = (
                [(t, latch) for t, latch, s in tap.drain() if before is None or s is not before]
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
            if now >= deadline:
                raise RuntimeError(
                    "motor board did not report resistance off within %.1f s of the disengage"
                    % LINK_DISENGAGE_CONFIRM_SEC
                )
            await asyncio.sleep(0.02)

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
                failed, self._controller = self._controller, None
                if failed is not None and hasattr(failed, "close"):
                    try:
                        await _invoke_controller(failed.close)
                    except Exception:
                        pass
                self.state = "FAULT"
                return False
            self._link_lost = False
            self._link_io_errors = 0
            self._mark_disengaged()
            if not confirmed and not self._read_only_latch_off():
                # Read-only: no disengage was sent, and the board's own latch doesn't read off.
                # Keep the link (retrying it would change nothing) but don't report the weight off.
                self.weight_enabled = True
                self.state = "FAULT"
        # With motor commands allowed, bring_up(disable_first=True) only returns once the board
        # reported resistance off. A read-only daemon cannot send a disengage, so don't claim one.
        disengaged = confirmed
        if disengaged:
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
        try:
            await self.disable_resistance()
        except Exception as exc:
            logger.critical("Could not disengage uncommanded resistance: %s", exc)
        return True

    async def _hardware_telemetry_loop(self) -> None:
        while True:
            try:
                if self._link_lost:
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
                await self._check_inactivity_safety(
                    frame.left_cable.position,
                    frame.right_cable.position,
                    frame.left_cable.velocity,
                    frame.right_cable.velocity,
                )
                self._emit_event(frame.model_dump())
                self._link_io_errors = 0
                await asyncio.sleep(0.033)  # ~30Hz
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.error("Error in hardware telemetry loop: %s", exc)
                if self._is_link_error(exc):
                    self._link_io_errors += 1
                    if self._link_io_errors >= LINK_LOST_IO_ERRORS:
                        await self._on_link_lost(str(exc))
                await asyncio.sleep(0.1)

    def _build_frame_from_swolectl(self) -> TelemetryFrame:
        """Build a unified 30Hz TelemetryFrame from live swolectl.Controller state."""
        ctrl = self._controller
        arm_positions = self._read_swolectl_arm_positions()
        motor_t = getattr(ctrl, "telemetry", None) if ctrl is not None else None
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
                    load_lb=round(applied / 2.0, 1) if hw_enabled else 0.0,
                ),
                right_cable=CableState(
                    position=right_pos,
                    velocity=right_vel,
                    load_lb=round(applied / 2.0, 1) if hw_enabled else 0.0,
                ),
                arm_positions=arm_positions,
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
        )

    async def _mock_telemetry_loop(self) -> None:
        try:
            while True:
                await asyncio.sleep(0.033)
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
                        load_lb=round(applied / 2.0, 1) if self.weight_enabled else 0.0,
                    ),
                    right_cable=CableState(
                        position=right_pos,
                        velocity=right_vel,
                        load_lb=round(applied / 2.0, 1) if self.weight_enabled else 0.0,
                    ),
                    arm_positions=ArmPositions(**self._mock_sim.arm_positions),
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
                    load_lb=round(applied / 2.0, 1),
                ),
                right_cable=CableState(
                    position=round(right_pos, 1),
                    velocity=round(right_vel, 1),
                    load_lb=round(applied / 2.0, 1),
                ),
                arm_positions=self._read_swolectl_arm_positions(),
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
        )

    async def release_port(self) -> None:
        """Disengage motor power, stop telemetry loop, and release serial port for Stock mode / shutdown."""
        async with self._cmd_lock:
            try:
                await self._disable_resistance_unlocked()
            except Exception as exc:
                logger.error("Failed to disable resistance before port release: %s", exc)
            self.weight_enabled = False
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
            # Link-loss state belonged to the controller just closed; the next initialize()
            # (switch_to_custom) opens a fresh link and must not start in recovery.
            self._link_lost = False
            self._link_io_errors = 0
            self.state = "STOCK_MODE"
