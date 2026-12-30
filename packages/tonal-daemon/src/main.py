"""FastAPI entry point and WebSocket telemetry/command hub (:8765) for tonal-daemon."""
from __future__ import annotations

import argparse
import asyncio
from contextlib import asynccontextmanager
import hmac
import json
import logging
import os
from pathlib import Path
import time
from typing import Optional

from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from pydantic import BaseModel

try:
    import yaml
except ImportError:
    yaml = None

from src.ble_handles import BLEHandleManager
from src.motor_bridge import ModeSwitchEngageRefused
from src.librespot_bridge import LibrespotBridge
from src.mode_switcher import ModeSwitcher
from src.motor_bridge import (
    ButtonEngageHeld,
    DisengageNotConfirmedError,
    HELD_PRESS_NOT_CONFIRMED_OFF,
    LinkLostDuringBringUpError,
    MAX_DECLARATION_OWNER_LEN,
    MotorAsleepEngageRefused,
    MotorBridge,
    MotorLoadRefused,
    MotorPortReleasedError,
    SleepRefused,
)

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
logger = logging.getLogger("tonal-daemon")

BASE_DIR = Path(__file__).resolve().parent.parent

active_websockets: list[WebSocket] = []
motor: Optional[MotorBridge] = None
ble: Optional[BLEHandleManager] = None
switcher: Optional[ModeSwitcher] = None
librespot: Optional[LibrespotBridge] = None
_cli_mock_override: Optional[bool] = None


class SpotifyAuthRequest(BaseModel):
    access_token: Optional[str] = None
    reset: bool = False


class MaintenanceLockRequest(BaseModel):
    locked: bool


class ExperimentalModesRequest(BaseModel):
    enabled: bool


class MockBleEventRequest(BaseModel):
    action: str = "toggle_weight"


class MockBarTiltRequest(BaseModel):
    delta: float = 45.0
    duration_sec: float = 0.6
    auto_enable: bool = False


class MockArmPositionsRequest(BaseModel):
    accessory: Optional[str] = None
    height_left: int = 4
    height_right: int = 4
    rot_left: int = 2
    rot_right: int = 2
    angle_left: int = 1
    angle_right: int = 1


def load_config(path: Optional[str] = None) -> dict:
    """Load daemon configuration from config.yaml or fallback to config.example.yaml."""
    candidates = []
    if path:
        candidates.append(Path(path))
    candidates.extend([BASE_DIR / "config.yaml", BASE_DIR / "config.example.yaml"])

    cfg: Optional[dict] = None
    for candidate in candidates:
        if not candidate.exists():
            continue
        if yaml is None:
            # Without PyYAML every config file is silently skipped and the safety-relevant
            # built-in defaults below apply instead (e.g. on Termux Python 3.8 installs).
            logger.error(
                "Config file %s exists but PyYAML is not installed: it is IGNORED and "
                "built-in defaults are used. Install it with: pip install pyyaml",
                candidate,
            )
            break
        try:
            with open(candidate, "r", encoding="utf-8") as handle:
                cfg = yaml.safe_load(handle) or {}
            logger.info("Loaded daemon config from %s", candidate)
            break
        except Exception as e:
            logger.error("Failed to parse config %s: %s", candidate, e)
    if cfg is None:
        logger.warning("No daemon config loaded; using built-in defaults")
        cfg = {
            "daemon": {"host": "0.0.0.0", "port": 8765, "mock_mode": False, "watchdog_timeout_sec": 5.0},
            "serial": {"port": "/dev/ttyACM0", "baudrate": 115200, "expected_board": "501-0100_rev004", "expected_firmware": "5.2.18.0"},
            "safety": {"allow_motor_commands": True, "minimum_resistance_lb": 5.0, "maximum_resistance_lb": 125.0, "machine_model": "auto", "bar_tilt_cutoff_enabled": True, "bar_tilt_threshold_delta": 35.0, "bar_tilt_dwell_ms": 250},
            "bluetooth": {},
        }

    if _cli_mock_override is True:
        cfg.setdefault("daemon", {})["mock_mode"] = True
    elif os.getenv("MOCK_TONAL", "").strip().lower() in {"1", "true", "yes"}:
        cfg.setdefault("daemon", {})["mock_mode"] = True
    return cfg


def _lan_exposure_warning(config: dict, mock_mode: bool) -> Optional[str]:
    """Return a warning when real motor hardware is reachable from the LAN without a token."""
    if mock_mode:
        return None
    daemon_cfg = config.get("daemon", {}) or {}
    host = str(daemon_cfg.get("host", "0.0.0.0")).strip()
    if host in LOOPBACK_HOSTS:
        return None
    token = os.getenv("DAEMON_API_TOKEN", "").strip() or str(daemon_cfg.get("api_token", "") or "").strip()
    if token:
        return None
    return (
        f"Motor daemon listens on {host} with no api_token: any device on the network can "
        "command resistance. Set daemon.api_token (or DAEMON_API_TOKEN), or set "
        "daemon.host to 127.0.0.1 if only the on-device kiosk needs it."
    )


async def _broadcast_payload(payload: str) -> None:
    stale: list[WebSocket] = []
    for ws in list(active_websockets):
        try:
            await ws.send_text(payload)
        except Exception:
            stale.append(ws)
    for ws in stale:
        if ws in active_websockets:
            active_websockets.remove(ws)


async def _refuse_press_during_engage_hold(exc: ModeSwitchEngageRefused, note: str = "") -> None:
    """A press while a mode switch (or Recover Motor) holds engages: the motor is being handed
    over, so nothing may engage until it finishes. The board may have engaged by itself on the
    press: turn it off first, then tell every client why the press did nothing. (Never queued
    behind a release of the port to Stock mode, which sends its own disengage: see
    disengage_after_refused_press().)"""
    logger.warning("Button engage refused: %s%s", exc, note)
    await motor.disengage_after_refused_press()
    event = {
        "type": "safety_event",
        "reason": exc.code,
        "source": "button",
        "message": str(exc),
        "timestamp": time.time(),
    }
    if exc.code == MotorAsleepEngageRefused.code and motor.state == "FAULT" and motor.weight_enabled:
        # The wake for that disengage failed: "asleep" would hide that the weight may be on.
        logger.critical("Press while asleep: the weight is NOT confirmed off%s", note)
        event["reason"] = HELD_PRESS_NOT_CONFIRMED_OFF
        event["held_reason"] = exc.code
        event["message"] = (
            "A handle button press was refused while the motor slept, but the motor board has "
            "not confirmed the weight off: it may still be on."
        )
    await _broadcast_payload(json.dumps(event))


async def _report_held_press(exc: ButtonEngageHeld, note: str = "") -> None:
    """Tell every client why a press an app holds engaged nothing (after its disengage)."""
    # ACCESSORY_PENDING: an app declared (expect_accessory) the attachment of the step it
    # shows and its set_accessory hasn't landed: engaging now would use the old one (on a
    # HANDLES -> BAR step, with the bar-tilt cutout disarmed). STEP_LOAD_PENDING: an app
    # holds the next step's load (hold_button_engage): engaging now would lift the old
    # step's weight. OFF_TONAL_STEP: an app shows a step done off the Tonal
    # (off_tonal_step): nothing should engage. toggle_resistance has already tried to send
    # a disengage (the board latches a button-2 press on by itself). Tell every client why
    # nothing engaged. If the weight isn't confirmed off (the disengage failed or wasn't
    # confirmed, or none could be sent: a read-only link), it may be on:
    # that is what every client is told instead (HELD_PRESS_NOT_CONFIRMED_OFF, which no app
    # takes for a held press, so each shows a cutout), with the hold's reason in held_reason.
    if exc.off_not_confirmed:
        logger.critical("Button engage refused, but the weight is NOT confirmed off: %s%s", exc, note)
        refusal = {
            "type": "safety_event",
            "reason": HELD_PRESS_NOT_CONFIRMED_OFF,
            "source": "button",
            "held_reason": exc.code,
        }
        refusal.update(exc.safety_event_fields())
        refusal["message"] = (
            "A handle button press was refused (%s), but the motor board has not "
            "confirmed the weight off: it may still be on." % exc
        )
    else:
        logger.warning("Button engage refused: %s%s", exc, note)
        refusal = {"type": "safety_event", "reason": exc.code, "source": "button"}
        refusal.update(exc.safety_event_fields())
        refusal["message"] = str(exc)
    refusal["timestamp"] = time.time()
    await _broadcast_payload(json.dumps(refusal))


async def handle_ble_event(event: dict) -> None:
    """Smart Handle / Bar button (or MCB BLE relay) event: act on the motor, then broadcast it."""
    if event.get("debounced"):
        # A press the board relayed within the debounce window of the last accepted one (see
        # MotorBridge._on_swolectl_frame()): never a toggle. Ignored, as before, unless engages
        # are held right now: then the board's firmware may have latched on for it, and it gets
        # the same refusal and disengage as any press during a switch (build 18, 12-18: a press
        # 0.32 s after a refused one was dropped, and the latch stood ~0.56 s at the lifter's
        # weight until the uncommanded-engage guard). Decided here, on the event loop, so a hold
        # that ended after the board relayed it can't make it engage.
        event = {k: v for k, v in event.items() if k != "debounced"}  # the wire format stays
        if motor is None or event.get("action") != "toggle_weight":
            return
        reason = getattr(motor, "engage_block_reason", None)
        if reason is None:
            # An app's hold (an off-Tonal step, an owed step load or attachment) gets the same: the
            # press is answered with a confirmed disengage, and reported as a held one.
            try:
                await motor.answer_debounced_press()
                return
            except ModeSwitchEngageRefused as exc:  # a switch began while it waited
                await _refuse_press_during_engage_hold(exc, " (a press inside the debounce window)")
            except ButtonEngageHeld as exc:
                await _report_held_press(exc, " (a press inside the debounce window)")
            except Exception as exc:
                logger.critical("A press inside the debounce window could not be answered: %s", exc)
                return
            await _broadcast_payload(json.dumps(event))
            return
        refusal = ModeSwitchEngageRefused(reason)
        try:
            motor._check_engage_block()
        except ModeSwitchEngageRefused as exc:
            refusal = exc  # the typed one: SLEEPING while waking
        await _refuse_press_during_engage_hold(refusal, " (a press inside the debounce window)")
        await _broadcast_payload(json.dumps(event))
        return
    if motor is not None:
        action = event.get("action")
        try:
            if action == "toggle_weight":
                await motor.toggle_resistance(from_button=True)
            elif action == "emergency_stop":
                await motor.disable_resistance()
        except ModeSwitchEngageRefused as exc:
            await _refuse_press_during_engage_hold(exc)
        except ButtonEngageHeld as exc:
            await _report_held_press(exc)
        except Exception as exc:  # e.g. motor board link lost: refused, weight_enabled unchanged
            # Still broadcast below so the kiosk sees the button press. While the link is down the
            # board may keep its last resistance (it does not reliably drop it when it stops
            # hearing the host), so the reconnect sends a disengage before anything else.
            logger.critical("BLE %s could not be applied to the motor: %s", action, exc)
            if action == "toggle_weight":
                # Any other refused press (FAULT, the maintenance lock, a WEIGHT OFF that came
                # first) or a failed toggle: the board may have engaged by itself on it, so answer
                # it with a disengage too. Sends nothing while the link is lost or read-only, or
                # while the port is being released to Stock mode (the release sends its own).
                await motor.disengage_after_refused_press()
    await _broadcast_payload(json.dumps(event))


async def _disengage_after_ws_loss(client_host: str) -> None:
    """Kiosk / last WebSocket client went away: disengage (see
    MotorBridge.automatic_disengage_wanted())."""
    try:
        await motor.disengage_automatically()
    except Exception as exc:
        # Nothing to report to: the client is gone. A failed disengage leaves weight_enabled True
        # and the state FAULT, so nothing believes the weight is off. If the board link is down,
        # the board may keep its last resistance (it does not reliably drop it when it stops
        # hearing the host), so the reconnect disengages before anything else.
        logger.critical(
            "Safety disengage after WebSocket client (%s) loss FAILED: %s", client_host, exc
        )


@asynccontextmanager
async def lifespan(_: FastAPI):
    """Initialize and cleanly tear down MotorBridge, BLEHandleManager, ModeSwitcher, and LibrespotBridge."""
    global motor, ble, switcher  # librespot is set in _start_services()
    config = load_config()
    motor = MotorBridge(config)
    exposure_warning = _lan_exposure_warning(config, motor.mock_mode)
    if exposure_warning:
        logger.warning(exposure_warning)

    ble = BLEHandleManager(config, handle_ble_event, mock_mode=motor.mock_mode)
    server_url = config.get("daemon", {}).get(
        "server_url", config.get("server_url", "http://192.168.1.100:3000")
    )
    switcher = ModeSwitcher(motor, ble, server_url)

    def broadcast_telemetry(data: dict) -> None:
        if not active_websockets:
            return
        if data.get("type") == "telemetry":
            # Says this daemon answers a flagged load with load_applied once its write returned (see
            # _load_applied_reply), so an app knows to wait for that rather than take a frame for it.
            data = dict(data, load_acks=True)
        payload = json.dumps(data)
        try:
            loop = asyncio.get_running_loop()
            loop.create_task(_broadcast_payload(payload))
        except RuntimeError:
            pass

    main_loop = asyncio.get_running_loop()

    def on_mcb_ble_button(event: dict) -> None:
        main_loop.call_soon_threadsafe(
            lambda: main_loop.create_task(handle_ble_event(event))
        )

    motor.register_telemetry_callback(broadcast_telemetry)
    motor.register_ble_button_callback(on_mcb_ble_button)
    try:
        await _start_services()
    except BaseException:
        # The startup failed (e.g. a cold start announcing other firmware, or BLE or librespot
        # failing after the motor came up): release the motor port first, with its disengage,
        # so a press the firmware handled meanwhile isn't left on at exit. (BLE and librespot
        # aren't stopped here; the process is ending, and the released motor refuses enables.)
        # Whatever the release raises, a cancellation included, is logged, and the startup's
        # own error is what propagates (the bare raise below): the startup always ends here.
        try:
            await motor.release_port()
        except BaseException:
            logger.critical(
                "Releasing the motor port after the failed startup raised; the disengage may "
                "not have gone out",
                exc_info=True,
            )
        finally:
            # The record deletion a firmware refusal queued must reach storage before the
            # process exits, or a supervised restart on the still-warm board could accept the
            # old record. A cancelled drain is logged too, so the startup's error propagates.
            try:
                await motor.finish_record_writes()
            except BaseException:
                logger.critical(
                    "Draining the firmware-record writes after the failed startup raised",
                    exc_info=True,
                )
        raise

    try:
        yield
    finally:
        # Each step runs even if the one before it raised or was cancelled: the BLE teardown, then
        # the motor's release (its disengage), then the record drain.
        try:
            if librespot is not None:
                await librespot.stop()
        finally:
            try:
                if ble is not None:
                    await ble.disconnect_all()
            finally:
                if motor is not None:
                    try:
                        await motor.release_port()
                    finally:
                        # A firmware-record write still queued would be dropped when the loop
                        # ends, also when the release failed (its error still propagates).
                        await motor.finish_record_writes()


async def _start_services() -> None:
    """Bring up the motor, then BLE handles and librespot (see lifespan())."""
    global librespot
    try:
        await motor.initialize(startup=True)
    except DisengageNotConfirmedError as exc:
        # Link is up but the board didn't confirm resistance off, or (subclasses) the bring-up
        # couldn't write its minimum-weight profile or verify the motor firmware: keep the daemon
        # running in FAULT (enables refused; /health, telemetry, the watchdog and WEIGHT OFF work)
        # so it can be cleared the safe way with Switch to Custom Mode (a firmware refusal needs a
        # power cycle first), instead of exiting with the weight unknown.
        logger.critical("Daemon starting with the motor in FAULT: %s", exc)
    except LinkLostDuringBringUpError as exc:
        # The link dropped during the first bring-up, or never came up (port open error, swolectl
        # BringUpError, handshake timeout): the telemetry loop is already reconnecting (disengage
        # first), as after any link loss. Stay up in FAULT rather than exit.
        logger.critical("Daemon starting with the motor link lost: %s", exc)
    await ble.start()
    librespot = LibrespotBridge(mock_mode=motor.mock_mode)
    await librespot.start()


app = FastAPI(title="Swonal Tonal Hardware Daemon", lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origins=[
        "http://127.0.0.1:3000",
        "http://localhost:3000",
        "http://127.0.0.1:8765",
        "http://localhost:8765",
    ],
    allow_credentials=False,
    allow_methods=["GET", "POST", "OPTIONS"],
    allow_headers=["Authorization", "Content-Type"],
)

LOOPBACK_HOSTS = {"127.0.0.1", "::1", "localhost", "testclient"}


def _configured_daemon_token() -> str:
    env_tok = os.getenv("DAEMON_API_TOKEN", "").strip()
    if env_tok:
        return env_tok
    if motor is not None:
        return str(motor.config.get("daemon", {}).get("api_token", "")).strip()
    return ""


def _is_authorized_request(client_host: str, auth_header: Optional[str], query_token: Optional[str] = None) -> bool:
    if client_host in LOOPBACK_HOSTS:
        return True
    expected = _configured_daemon_token()
    if not expected:
        return True
    provided = ""
    if auth_header and auth_header.lower().startswith("bearer "):
        provided = auth_header[7:].strip()
    elif query_token:
        provided = query_token.strip()
    return bool(provided) and hmac.compare_digest(provided, expected)


@app.middleware("http")
async def daemon_auth_middleware(request: Request, call_next):
    if request.url.path == "/health":
        return await call_next(request)
    client_host = getattr(request.client, "host", "") if request.client else ""
    if not _is_authorized_request(
        client_host,
        request.headers.get("authorization"),
        request.query_params.get("token"),
    ):
        return JSONResponse(status_code=401, content={"detail": "Unauthorized daemon request"})
    return await call_next(request)


@app.get("/health")
async def get_health():
    if motor is None:
        raise HTTPException(status_code=503, detail="Daemon not initialized")
    return {
        "status": "ok",
        "state": motor.state,
        "mode": "STOCK" if motor.state == "STOCK_MODE" else "CUSTOM",
        "weight_enabled": motor.weight_enabled,
        "target_weight_lb": motor.target_weight_lb,
        "profile_mode": motor.profile_mode,
        "modifier_pct": motor.modifier_pct,
        "accessory": motor.active_accessory,
        "expected_accessory": motor.expected_accessory,
        "step_load_hold": motor.step_load_hold,
        # An app shows an off-Tonal step: button engages are held (off_tonal_step).
        "off_tonal_step": motor.off_tonal_step_held,
        "rep_count": motor.rep_count,
        "mock_mode": motor.mock_mode,
        # Read-only copy of the safety range the daemon enforces on set_weight, so clients can show
        # and clamp the same one. Per cable: the maximum is the lower of
        # safety.maximum_resistance_lb and the model's own limit (machine_model.py), and a mode's
        # extra load counts toward it.
        "minimum_resistance_lb": motor.min_weight,
        "maximum_resistance_lb": motor.max_weight,
        "weight_is_per_cable": True,
        # Which Tonal (tonal1 / tonal2), where that came from (serial / config / default: not
        # recognised, Tonal 1 limits), and that model's own per-cable limit.
        "machine_model": motor.machine_limits.model,
        "machine_model_source": motor.machine_limits.source,
        "model_max_per_cable_lb": motor.machine_limits.model_max_lb,
        "experimental_modes_enabled": motor.experimental_modes_enabled,
        # How the motor firmware on the current link was verified (announcement, last_cold_start
        # or none), its version, and why it couldn't be (the bridge is then in FAULT).
        **motor.firmware_status(),
        # The board's last resistance-profile echo (0x1023) against the latest profile write on
        # this link: state confirmed, mismatch or unknown. Report only: no state refuses an engage.
        "profile_echo": motor.profile_echo_status(),
        # set_weight takes Spotter or Burnout on Eccentric, Chains or Smart Flex ("chains+burnout").
        "composite_modes": True,
        # Answers a flagged set_weight / set_accessory with load_applied once it went to the motor.
        "load_acks": True,
        # Sleep modes POST /api/motor/sleep offers here: ["deep"], or none.
        "sleep_modes": motor.sleep_modes,
        # Whether this daemon is watching the motor board now: not in Deep sleep or Stock mode, or
        # while the link is down.
        "supervised": motor.supervised,
        # Latest motor board thermal sample per location (0x1018: temperatures, fan duty and rpm,
        # read only), each with its age in seconds; null until the board sends one.
        "thermal": motor.get_thermal_status(),
    }


def _requires_disengaged(data: dict) -> bool:
    """Opt-in flag on set_weight / set_accessory: refuse unless the weight is off (app-initiated loads).

    Only a JSON ``true`` counts, so older clients (no flag) keep today's behavior.
    """
    return data.get("require_disengaged") is True


def _load_refused_reply(command: str, exc: MotorLoadRefused) -> str:
    return json.dumps(
        {"type": "error", "code": exc.code, "command": command, "message": str(exc)}
    )


def _engage_error_reply(command, exc):
    """A failed toggle_weight / enable_weight / disable_weight, naming its command, so no app
    takes it for an error answering a load of its own (one naming no command)."""
    return json.dumps({"type": "error", "command": command, "message": str(exc)})


def _load_applied_reply(command: str, data: dict) -> str:
    """The answer to a flagged set_weight / set_accessory that went to the motor.

    Sent only after the command returned: for set_weight, after the controller write returned, so
    never for one whose write failed and put the previous target back (that one raises instead).
    Telemetry shows a set_weight's target while its write is still in flight, so an app that must
    know a load landed waits for this, not for a frame. Names the request it answers (None when the
    message named none or an invalid one), as an accessory_expectation reply does.
    """
    request = data.get("request")
    return json.dumps(
        {
            "type": "load_applied",
            "command": command,
            "request": (
                request
                if isinstance(request, str) and 0 < len(request) <= MAX_DECLARATION_OWNER_LEN
                else None
            ),
        }
    )


def _engage_refused_reply(command: str, exc: ModeSwitchEngageRefused) -> str:
    return json.dumps(
        {"type": "error", "code": exc.code, "command": command, "message": str(exc)}
    )


@app.websocket("/ws")
async def websocket_endpoint(websocket: WebSocket):
    client_host = getattr(getattr(websocket, "client", None), "host", "")
    if not _is_authorized_request(
        client_host,
        websocket.headers.get("authorization"),
        websocket.query_params.get("token"),
    ):
        await websocket.close(code=4401)
        return
    await websocket.accept()
    active_websockets.append(websocket)
    try:
        while True:
            msg = await websocket.receive_text()
            data = json.loads(msg)
            msg_type = data.get("type")

            if msg_type == "ping":
                if motor is not None:
                    motor.update_heartbeat()
                await websocket.send_text(json.dumps({"type": "pong"}))
            elif msg_type == "set_weight":
                try:
                    await motor.set_target_weight(
                        weight_lb=float(data["weight_lb"]),
                        profile=data.get("profile", "standard"),
                        modifier_pct=int(data.get("modifier_pct", 0)),
                        require_disengaged=_requires_disengaged(data),
                    )
                except MotorLoadRefused as exc:
                    await websocket.send_text(_load_refused_reply(msg_type, exc))
                except (ValueError, KeyError) as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": str(exc)})
                    )
                except RuntimeError as exc:
                    # swolectl refused the profile before writing it (e.g. its SafetyPolicy): the
                    # bridge put its weight state back and the board's load is unchanged, so
                    # answer it like a refused value. A short write (part of the frame may have
                    # reached the board) is re-raised and a serial error (OSError) isn't caught
                    # here: both still end this connection in the handler below, as before.
                    if not MotorBridge.is_refused_before_write(exc):
                        raise
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": str(exc)})
                    )
                else:
                    # Not once the board link was declared lost during the write (the telemetry
                    # loop does that without the command lock): it may not have reached the board.
                    if _requires_disengaged(data) and not getattr(motor, "_link_lost", False):
                        await websocket.send_text(_load_applied_reply(msg_type, data))
            elif msg_type == "toggle_weight":
                try:
                    await motor.toggle_resistance()
                except ModeSwitchEngageRefused as exc:
                    logger.warning("WebSocket %s refused: %s", msg_type, exc)
                    await websocket.send_text(_engage_refused_reply(msg_type, exc))
                except (RuntimeError, OSError) as exc:
                    if isinstance(exc, OSError) and motor._is_link_error(exc):
                        await motor._on_link_lost("WS toggle_weight: %s" % exc)
                    await websocket.send_text(_engage_error_reply(msg_type, exc))
            elif msg_type == "enable_weight":
                try:
                    await motor.enable_resistance()
                except ModeSwitchEngageRefused as exc:
                    logger.warning("WebSocket %s refused: %s", msg_type, exc)
                    await websocket.send_text(_engage_refused_reply(msg_type, exc))
                except (RuntimeError, OSError) as exc:
                    if isinstance(exc, OSError) and motor._is_link_error(exc):
                        await motor._on_link_lost("WS enable_weight: %s" % exc)
                    await websocket.send_text(_engage_error_reply(msg_type, exc))
            elif msg_type == "disable_weight":
                try:
                    await motor.disable_resistance()
                except (RuntimeError, OSError) as exc:  # e.g. motor board link lost / serial I/O error
                    if isinstance(exc, OSError) and motor._is_link_error(exc):
                        await motor._on_link_lost("WS disable_weight: %s" % exc)
                    await websocket.send_text(_engage_error_reply(msg_type, exc))
            elif msg_type == "set_accessory":
                try:
                    await motor.set_accessory(
                        str(data["accessory"]),
                        require_disengaged=_requires_disengaged(data),
                    )
                except MotorLoadRefused as exc:
                    await websocket.send_text(_load_refused_reply(msg_type, exc))
                except (ValueError, KeyError) as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": str(exc)})
                    )
                else:
                    if _requires_disengaged(data):
                        await websocket.send_text(_load_applied_reply(msg_type, data))
            elif msg_type == "expect_accessory":
                # Opt-in: the attachment of the step this app shows (null clears it). While it
                # differs from the active one, handle / bar button presses can't engage.
                try:
                    raw = data["accessory"]
                    state = await motor.set_expected_accessory(
                        None if raw is None else str(raw), data.get("owner")
                    )
                except (ValueError, KeyError) as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "command": msg_type, "message": str(exc)})
                    )
                else:
                    reply = dict(state, type="accessory_expectation")
                    # Every reply names the request it answers (a clear's id; None when the message
                    # named none or an invalid one), so an app settles a clear only on that clear's
                    # own reply (a refusal, a success or a failed save), not on an earlier one's.
                    # Always present, so an app can tell this daemon from one that names none.
                    request = data.get("request")
                    reply["request"] = (
                        request
                        if isinstance(request, str) and 0 < len(request) <= MAX_DECLARATION_OWNER_LEN
                        else None
                    )
                    if state.get("persisted") is False and "code" not in state:
                        # Holds now, but a daemon restart would not keep it: flag it, so the
                        # kiosk doesn't count on it surviving one (it re-declares on reconnect).
                        reply["code"] = "NOT_PERSISTED"
                        reply["message"] = (
                            "Declared, but not saved: a daemon restart will not keep it"
                        )
                    await websocket.send_text(json.dumps(reply))
            elif msg_type == "hold_button_engage":
                # Opt-in: while held, handle / bar button presses can't engage (the app owes the
                # next step's load). Weight-off presses and app engages are never held. In memory
                # only; the kiosk sends its current value again after every (re)connect.
                try:
                    motor.set_button_engage_hold(data.get("held"))
                except ValueError as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "command": msg_type, "message": str(exc)})
                    )
            elif msg_type == "off_tonal_step":
                # Opt-in: the step this app shows is done off the Tonal (dumbbells, bodyweight).
                # While held, a handle / bar button press can't engage. A separate hold from
                # hold_button_engage (each is set and cleared on its own). No reply unless invalid.
                try:
                    motor.set_off_tonal_step(data.get("held"))
                except ValueError as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "command": msg_type, "message": str(exc)})
                    )
            elif msg_type == "set_arm_positions":
                if not motor.mock_mode:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": "Simulated arm overrides are disabled on live hardware"})
                    )
                else:
                    motor.set_arm_positions(
                        height_left=int(data.get("height_left", 4)),
                        height_right=int(data.get("height_right", 4)),
                        rot_left=int(data.get("rot_left", 2)),
                        rot_right=int(data.get("rot_right", 2)),
                        angle_left=int(data.get("angle_left", 1)),
                        angle_right=int(data.get("angle_right", 1)),
                    )
            elif msg_type == "reset_reps":
                motor.reset_reps()
            elif msg_type == "simulate_ble":
                if not motor.mock_mode:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": "Mock BLE simulation is disabled on live hardware"})
                    )
                else:
                    try:
                        await ble.simulate_action(str(data["action"]))
                    except (ValueError, KeyError) as exc:
                        await websocket.send_text(
                            json.dumps({"type": "error", "message": str(exc)})
                        )
            elif msg_type == "simulate_bar_tilt":
                if not motor.mock_mode:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": "Mock bar tilt simulation is disabled on live hardware"})
                    )
                else:
                    motor.trigger_bar_tilt(
                        delta=float(data.get("delta", 45.0)),
                        duration_sec=float(data.get("duration_sec", 0.6)),
                    )
    except WebSocketDisconnect:
        if websocket in active_websockets:
            active_websockets.remove(websocket)
        client_host = getattr(getattr(websocket, "client", None), "host", "")
        if motor is not None and motor.automatic_disengage_wanted() and (
            client_host in ("127.0.0.1", "::1", "localhost") or not active_websockets
        ):
            logger.log(
                logging.WARNING if motor.weight_enabled else logging.INFO,
                "Safety disengage: kiosk/last WebSocket client (%s) disconnected (weight %s).",
                client_host,
                "engaged" if motor.weight_enabled else "recorded off; sent anyway",
            )
            await _disengage_after_ws_loss(client_host)
    except Exception as exc:
        logger.error("WebSocket processing error: %s", exc)
        if websocket in active_websockets:
            active_websockets.remove(websocket)
        client_host = getattr(getattr(websocket, "client", None), "host", "")
        if motor is not None and motor.automatic_disengage_wanted() and (
            client_host in ("127.0.0.1", "::1", "localhost") or not active_websockets
        ):
            await _disengage_after_ws_loss(client_host)


@app.post("/api/mode/stock")
async def route_mode_stock():
    res = await switcher.switch_to_stock()
    if res["status"] == "error":
        raise HTTPException(status_code=500, detail=res["message"])
    return res


@app.post("/api/mode/custom")
async def route_mode_custom():
    res = await switcher.switch_to_custom()
    if res["status"] == "error":
        raise HTTPException(status_code=500, detail=res["message"])
    return res


def _require_mock_mode() -> None:
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    if not motor.mock_mode:
        raise HTTPException(
            status_code=403,
            detail="Mock simulation endpoints are disabled on live hardware",
        )


@app.post("/api/motor/disable")
async def route_motor_disable():
    """Dedicated safety-critical disengage endpoint (works in both live hardware and mock mode)."""
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    try:
        await motor.disable_resistance()
    except (RuntimeError, OSError) as exc:  # e.g. motor board link lost / serial I/O error
        if isinstance(exc, OSError) and motor._is_link_error(exc):
            await motor._on_link_lost("HTTP /api/motor/disable: %s" % exc)
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    return {
        "status": "ok",
        "weight_enabled": motor.weight_enabled,
        "state": motor.state,
    }


@app.post("/api/motor/sleep")
async def route_motor_sleep():
    """Deep sleep: release the motor port once the board has confirmed the weight off, so its USB
    power can go with the screen. 409 with the reason if the motor stays awake."""
    if motor is None or switcher is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    try:
        await switcher.sleep_motor()
    except SleepRefused as exc:
        logger.warning("%s", exc)
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    except (RuntimeError, OSError) as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    return {"status": "ok", "weight_enabled": motor.weight_enabled, "state": motor.state}


class MotorWakeRequest(BaseModel):
    # The caller never sent the screen-off that follows a sleep: nothing to wait for.
    screen_stays_on: bool = False


@app.post("/api/motor/wake")
async def route_motor_wake(request: Optional[MotorWakeRequest] = None):
    """Wake the motor from Deep sleep and answer once the board has confirmed the weight off.
    Does nothing on a motor that isn't asleep: the reply's state says how it is."""
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    try:
        woke = await motor.wake_from_sleep(
            "asked by an app",
            screen_stays_on=request is not None and request.screen_stays_on,
        )
    except (RuntimeError, OSError) as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    return {
        "status": "ok",
        "woke": woke,
        "weight_enabled": motor.weight_enabled,
        "state": motor.state,
    }


@app.post("/api/motor/clear-fault")
async def route_motor_clear_fault():
    """Attempt safe recovery from motor FAULT state (disengages & confirms off before clearing)."""
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    try:
        if switcher is not None:
            return await switcher.clear_motor_fault()
        return await motor.clear_fault()
    except DisengageNotConfirmedError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    except (RuntimeError, OSError) as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc


@app.post("/api/mock/ble-event")
async def route_mock_ble_event(req: MockBleEventRequest):
    _require_mock_mode()
    if ble is None:
        raise HTTPException(status_code=503, detail="BLE manager unavailable")
    try:
        event = await ble.simulate_action(req.action)
        return {"status": "ok", "event": event}
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@app.post("/api/mock/bar-tilt")
async def route_mock_bar_tilt(req: MockBarTiltRequest):
    _require_mock_mode()
    if req.auto_enable:
        await motor.set_accessory("BAR")
        if not motor.weight_enabled:
            await motor.enable_resistance()
    motor.trigger_bar_tilt(delta=req.delta, duration_sec=req.duration_sec)
    return {
        "status": "ok",
        "delta": req.delta,
        "duration_sec": req.duration_sec,
        "accessory": motor.active_accessory,
        "weight_enabled": motor.weight_enabled,
    }


@app.post("/api/mock/arm-positions")
async def route_mock_arm_positions(req: MockArmPositionsRequest):
    _require_mock_mode()
    if req.accessory:
        try:
            await motor.set_accessory(req.accessory)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
    motor.set_arm_positions(
        height_left=req.height_left,
        height_right=req.height_right,
        rot_left=req.rot_left,
        rot_right=req.rot_right,
        angle_left=req.angle_left,
        angle_right=req.angle_right,
    )
    return {"status": "ok", "accessory": motor.active_accessory}


@app.get("/api/calibration")
async def route_get_calibration():
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    return motor.get_calibration_status()


@app.post("/api/calibration/zero")
async def route_zero_calibration():
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    try:
        return {"status": "calibrated", **motor.zero_cable_offsets()}
    except RuntimeError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc


@app.get("/api/spotify/status")
async def route_spotify_status():
    if librespot is None:
        raise HTTPException(status_code=503, detail="Librespot bridge unavailable")
    return await librespot.get_status_async()


@app.post("/api/spotify/auth")
async def route_spotify_auth(req: SpotifyAuthRequest):
    if librespot is None:
        raise HTTPException(status_code=503, detail="Librespot bridge unavailable")
    return await librespot.restart_process(
        access_token=req.access_token, clear_credentials=req.reset
    )


@app.post("/api/spotify/wake")
async def route_spotify_wake():
    if librespot is None:
        raise HTTPException(status_code=503, detail="Librespot bridge unavailable")
    st = await librespot.get_status_async()
    if not st["running"]:
        return await librespot.restart_process()
    return st


@app.post("/api/motor/maintenance")
async def route_motor_maintenance(req: MaintenanceLockRequest):
    """Acquire/release motor maintenance lock (e.g., during kiosk APK updates)."""
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    try:
        return await motor.set_maintenance_lock(req.locked)
    except MotorPortReleasedError as exc:
        # The lock is set, but no WEIGHT OFF could be sent (Stock mode, weight possibly on):
        # not acknowledged, so an updater doesn't take it for a safe, locked motor.
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except Exception as exc:
        # E.g. the acquire's WEIGHT OFF failed (link lost, I/O error): the lock is set, the
        # weight counts as possibly on (FAULT), and nothing is acknowledged.
        logger.error("Maintenance lock change failed: %s", exc)
        raise HTTPException(status_code=503, detail=str(exc)) from exc


@app.post("/api/motor/experimental-modes")
async def route_motor_experimental_modes(req: ExperimentalModesRequest):
    """Enable/disable experimental unverified Tonal V1 firmware ROM curve modes."""
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    return await motor.set_experimental_modes_enabled(req.enabled)


@app.post("/api/adb/reset")
async def route_adb_reset(request: Request):
    """Restart on-device adbd over TCP :5555 if a stale half-open socket wedges Wi-Fi ADB."""
    client_host = getattr(request.client, "host", "") if request.client else ""
    if client_host not in LOOPBACK_HOSTS and not _configured_daemon_token():
        logger.warning("ADB reset requested from %s (set DAEMON_API_TOKEN to enforce auth)", client_host)
    if motor is not None and motor.mock_mode:
        return {"status": "ok", "mock_mode": True}
    proc = await asyncio.create_subprocess_exec(
        "sh",
        "-c",
        "setprop service.adb.tcp.port 5555 && stop adbd && start adbd",
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    await asyncio.wait_for(proc.communicate(), timeout=5.0)
    return {"status": "ok", "restarted": True}


def entry_point() -> None:
    global _cli_mock_override
    parser = argparse.ArgumentParser(description="swonal-ui Hardware Daemon")
    parser.add_argument(
        "--mock", action="store_true", help="Enable mock hardware loop"
    )
    args = parser.parse_args()
    if args.mock:
        _cli_mock_override = True

    config = load_config()
    host = config.get("daemon", {}).get("host", "0.0.0.0")
    port = int(os.getenv("DAEMON_PORT", config.get("daemon", {}).get("port", 8765)))

    import uvicorn

    from src.log_rotation import start_log_rotation

    # daemon.log (this process's stdout and stderr) stays bounded while the daemon runs.
    start_log_rotation()
    uvicorn.run(app, host=host, port=port, log_level="info")


if __name__ == "__main__":
    entry_point()
