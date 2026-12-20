"""Which Tonal this is, and the most weight its motor may be asked for per cable.

The board's weight field is per cable. Tonal's own app caps it by model (decompiled stock app,
see DECISIONS.md section 14): a Tonal 2 at 125 lb per cable, every other model, the original
Tonal included, at 100 lb. It tells them apart by the tablet's serial number: one starting with
``0806`` is a Tonal 2. The daemon runs on that tablet, so it reads the same serial.

The serial itself is never logged or reported: only the model and where it came from.
"""

from __future__ import annotations

import logging
import math
import subprocess
from typing import Callable, Mapping, NamedTuple, Optional

logger = logging.getLogger("tonal-daemon")

TONAL1 = "tonal1"
TONAL2 = "tonal2"

# Most weight, in lb, one cable may be asked for, by model (Tonal's own app: 5-100 lb, and 5-125 lb on a Tonal 2).
MODEL_MAX_PER_CABLE_LB = {TONAL1: 100.0, TONAL2: 125.0}

# No model, configured or detected, ever gets more than this per cable.
ABSOLUTE_MAX_PER_CABLE_LB = 125.0

# Serial prefixes, as Tonal's app reads them (String.startsWith).
_TONAL2_SERIAL_PREFIXES = ("0806",)
_TONAL1_SERIAL_PREFIXES = ("0800", "0803")

# Where a model came from: the tablet serial, the owner's config, or neither (Tonal 1 limits).
SOURCE_SERIAL = "serial"
SOURCE_CONFIG = "config"
SOURCE_DEFAULT = "default"

_SERIAL_PROPS = ("ro.serialno", "ro.boot.serialno")


class MachineLimits(NamedTuple):
    """The model in effect, where it came from, and the per-cable caps."""

    model: str
    source: str
    model_max_lb: float
    configured_max_lb: float
    max_lb: float


def grid_max_lb(lb: float) -> float:
    """[lb] down to the motor's 0.1 lb steps (60.26 -> 60.2); a value within 1e-7 lb under a step is that step."""
    return math.floor(lb * 10.0 + 1e-6) / 10.0


def read_android_serial(timeout_sec: float = 2.0) -> Optional[str]:
    """The tablet's serial (``getprop``), or None when it can't be read (not Android, no getprop)."""
    for prop in _SERIAL_PROPS:
        try:
            out = subprocess.run(
                ["getprop", prop],
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                timeout=timeout_sec,
                check=False,
            ).stdout
        except (OSError, subprocess.SubprocessError, ValueError):
            return None
        value = (out or b"").decode("utf-8", "replace").strip()
        if value and value.lower() != "unknown":
            return value
    return None


def model_from_serial(serial: Optional[str]) -> Optional[str]:
    """``tonal2`` / ``tonal1`` for a serial Tonal's app tells apart this way, else None."""
    if not serial:
        return None
    s = serial.strip()
    if s.startswith(_TONAL2_SERIAL_PREFIXES):
        return TONAL2
    if s.startswith(_TONAL1_SERIAL_PREFIXES):
        return TONAL1
    return None


def resolve_machine_limits(
    safety_cfg: Mapping,
    read_serial: Callable[[], Optional[str]] = read_android_serial,
) -> MachineLimits:
    """The per-cable cap in effect: the lower of the configured maximum and the model's own.

    The model comes from ``safety.machine_model`` (``tonal1`` / ``tonal2``) when the owner set one,
    else from the tablet serial, else Tonal 1 limits. Logs which, and why, once.
    """
    raw_max = safety_cfg.get("maximum_resistance_lb")
    try:
        # Left out (or null): no cap of the owner's own, the model's limit applies.
        configured_max = ABSOLUTE_MAX_PER_CABLE_LB if raw_max is None else float(raw_max)
    except (TypeError, ValueError):
        configured_max = float("nan")
    if not math.isfinite(configured_max):
        # min() with a NaN keeps the NaN, and every "> max" check would then pass: never that.
        logger.warning("safety.maximum_resistance_lb is not a number; using the model limit")
        configured_max = ABSOLUTE_MAX_PER_CABLE_LB
    raw_override = safety_cfg.get("machine_model", "auto")
    override = str(raw_override).strip().lower() if raw_override is not None else "auto"

    detected = model_from_serial(read_serial())

    if override in MODEL_MAX_PER_CABLE_LB:
        model, source = override, SOURCE_CONFIG
        if detected is not None and detected != override:
            logger.warning(
                "safety.machine_model is %s but the tablet serial reads as %s; using %s as configured",
                override,
                detected,
                override,
            )
    else:
        if override not in ("", "auto"):
            logger.warning(
                "safety.machine_model %r is not auto, tonal1 or tonal2; ignoring it", raw_override
            )
        if detected is not None:
            model, source = detected, SOURCE_SERIAL
        else:
            model, source = TONAL1, SOURCE_DEFAULT

    model_max = min(MODEL_MAX_PER_CABLE_LB[model], ABSOLUTE_MAX_PER_CABLE_LB)
    raw_effective = min(configured_max, model_max)
    # On the motor's 0.1 lb steps: the bridge sends a weight rounded to 0.1 lb and refuses a peak over the max, so a
    # max between steps (60.26) is one no weight can reach exactly; it becomes its step down (60.2). A value within
    # float noise of a step (60.29999999) is that step. /health then reports a max every client can send as it is.
    effective = grid_max_lb(raw_effective)

    why = {
        SOURCE_SERIAL: "from the tablet serial",
        SOURCE_CONFIG: "from safety.machine_model",
        SOURCE_DEFAULT: "model not recognised, using Tonal 1 limits",
    }[source]
    logger.info(
        "Machine: %s (%s); weight limit %.1f lb per cable (model %.1f, configured %.1f)",
        model,
        why,
        effective,
        model_max,
        configured_max,
    )
    # Only a real step down (float noise snapped onto a step isn't one).
    if effective < raw_effective - 1e-7:
        logger.info(
            "Weight limit %.10g lb is not on the motor's 0.1 lb steps; using %.1f lb per cable",
            raw_effective,
            effective,
        )
    if configured_max > model_max:
        # Info, not a warning: the model's limit is applied, and 200 was the old default in every config.
        logger.info(
            "safety.maximum_resistance_lb %.1f is above the %s limit; using %.1f lb per cable",
            configured_max,
            model,
            model_max,
        )
    return MachineLimits(model, source, model_max, configured_max, effective)
