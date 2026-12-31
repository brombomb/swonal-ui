"""Which rep-detection preset the motor board gets for an exercise (opt-in, off by default).

Stock Tonal sends the board a rep-detection parameter set (message 0x0014) whenever the movement
changes. Every movement gets the normal preset except three short-range ones (Resisted Calf
Raise, Barbell Calf Raise, Shoulder Shrug), which stock's app picks by hard-coded movement id.
This module does the same for swonal: the swonal catalog's equivalents by id or key, and an
exercise without a key by its name. Nothing here talks to the board; MotorBridge sends
the result only when ``daemon.rep_detection_config`` is on and the weight is off.

The preset also says where a rep starts (the start word): at the cable's minimum (-1, the cable
retracted, the first motion pulls it out) or at its maximum (+1, the cable pulled out, the first
motion lets it in). Stock fills it per movement from its own cloud catalog and treats "not known"
(0) as degraded rep detection. swonal has no such data and doesn't copy stock's, so
``rep_start_for()`` derives it from the movement's mechanics, using swonal's own catalog keys
(or the exercise name): see the comments there. An app can override it with ``rep_start``.
"""

from __future__ import annotations

import re
from typing import Optional

from swolectl.messages import RepDetectionConfig

PROFILE_NORMAL = "normal"
PROFILE_SHORT = "short"
VALID_REP_PROFILES = (PROFILE_NORMAL, PROFILE_SHORT)

START_AT_MIN = -1  # the rep starts with the cable retracted (its minimum length)
START_AT_MAX = 1  # the rep starts with the cable pulled out (its maximum length)
VALID_REP_STARTS = {"min": START_AT_MIN, "max": START_AT_MAX}

# swonal catalog keys of the short-range moves (packages/catalog/exercises.json).
SHORT_RANGE_CATALOG_KEYS = frozenset(
    {
        "resisted-calf-raise",
        "standing-calf-raise",  # the bar calf raise: stock's Barbell Calf Raise
        "cable-shrug",  # stock's Shoulder Shrug
    }
)

SHORT_RANGE_EXERCISE_IDS = frozenset(
    {
        # swonal catalog ids: uuidv5(SWONAL_CATALOG_NAMESPACE, key) of the keys above.
        "f69bdb16-e82d-5020-876e-c4421e5d8f20",  # resisted-calf-raise
        "60d3a246-5902-58e7-bcdf-4da679855cd6",  # standing-calf-raise
        "bc9f3133-d6c1-5de7-bc1f-da7d42f24334",  # cable-shrug
    }
)

# An exercise without a catalog key (the lifter's own, or an imported one) goes by its whole name.
SHORT_RANGE_NAMES = SHORT_RANGE_CATALOG_KEYS | {"barbell-calf-raise", "shoulder-shrug"}

# swonal catalog "sides" -> the board's single/dual word (stock: trainerArmsPulledAtSameTime
# true -> 2, false -> 1, not known -> 0).
_SIDES_TO_SINGLE_OR_DUAL = {"together": 2, "alternating": 1, "one-side": 1}

# --- where a rep starts (mechanics, by name words; matched as whole hyphen-separated words) ------
#
# Default: the cable's minimum. Most cable moves start with the handles near the arm (cable
# retracted) and the working phase pulls the cable out: rows, pulldowns, curls, raises, overhead
# presses, triceps extensions, chops, kickbacks, calf raises, shrugs, deadlifts from the floor,
# hip thrusts and bridges (from the bottom), step-ups.
#
# The cable's maximum, for moves that are set up at full extension and lower first:
_CHEST_LOCKOUT = (
    # Chest presses and flies start at lockout, arms extended in front (like a bench press
    # unracked at the top), and the first motion brings the handles back toward the arms.
    "bench-press",
    "chest-press",
    "floor-press",
    "chest-fly",
    "cable-fly",
)
_STANDING_DESCENT = (
    # Squats, lunges and split squats with the handles or bar held at the shoulders or hips,
    # and hip hinges from standing (Romanian deadlift, good morning): the lifter stands tall
    # with the cable long, and the first motion descends, letting the cable in.
    "squat",
    "lunge",
    "romanian-deadlift",
    "rdl",
    "good-morning",
)
_LYING_OVERHEAD = (
    # Lying moves that start with the arms extended over the chest and lower toward the
    # arms first.
    "skull-crusher",
    "pullover",
)
# ... except when the pullover is part of a combined move (a pullover crunch, a pullover with a
# hip thrust), where the other part starts from the bottom.
_COMBINED = ("crunch", "with")
# A held position (isometric split squat ...) followed by the move that works the cable: the
# second move decides, which is the default here (presses, lifts, chops from the hold).
_HOLD_PREFIXES = ("isometric-", "iso-")


def _slug(text: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")


def _has_word(padded_slug: str, words: tuple) -> bool:
    return any(f"-{word}-" in padded_slug for word in words)


def rep_start_for(text: Optional[str]) -> int:
    """Where a rep starts for a catalog key or exercise name: START_AT_MIN or START_AT_MAX.

    Unknown or empty text gets the default (the cable's minimum).
    """
    slug = _slug(text or "")
    if not slug or slug.startswith(_HOLD_PREFIXES):
        return START_AT_MIN
    padded = f"-{slug}-"
    if _has_word(padded, _CHEST_LOCKOUT) or _has_word(padded, _STANDING_DESCENT):
        return START_AT_MAX
    if _has_word(padded, _LYING_OVERHEAD) and not _has_word(padded, _COMBINED):
        return START_AT_MAX
    return START_AT_MIN


def resolve_rep_start(
    catalog_key: Optional[str] = None,
    name: Optional[str] = None,
    rep_start: Optional[str] = None,
) -> int:
    """The start word for the normal preset: an explicit ``rep_start`` ("min" / "max") wins,
    then the catalog key, then the exercise name (a user-made exercise has no key)."""
    if rep_start is not None:
        normalized = str(rep_start).strip().lower()
        if normalized not in VALID_REP_STARTS:
            raise ValueError(f"Unsupported rep_start: {rep_start}")
        return VALID_REP_STARTS[normalized]
    if catalog_key:
        return rep_start_for(catalog_key)
    return rep_start_for(name)


def resolve_rep_profile(
    exercise_id: Optional[str] = None,
    catalog_key: Optional[str] = None,
    rep_profile: Optional[str] = None,
    name: Optional[str] = None,
) -> str:
    """The preset for an exercise: an explicit ``rep_profile`` wins, then the short-range list
    (by id, by catalog key, or without a key by ``name``).

    An unknown or user-made exercise gets the normal preset, as in stock.
    """
    if rep_profile is not None:
        normalized = str(rep_profile).strip().lower()
        if normalized not in VALID_REP_PROFILES:
            raise ValueError(f"Unsupported rep_profile: {rep_profile}")
        return normalized
    if exercise_id is not None and str(exercise_id).strip().lower() in SHORT_RANGE_EXERCISE_IDS:
        return PROFILE_SHORT
    if catalog_key is not None and str(catalog_key).strip().lower() in SHORT_RANGE_CATALOG_KEYS:
        return PROFILE_SHORT
    if not catalog_key and name and _slug(name) in SHORT_RANGE_NAMES:
        return PROFILE_SHORT
    return PROFILE_NORMAL


def build_rep_detection_config(
    profile: str, sides: Optional[str] = None, start_at: int = START_AT_MIN
) -> RepDetectionConfig:
    """The parameter set for a preset.

    Short range is exactly what stock sends for its three short-range moves (rep starts at the
    cable's minimum, arms together): one fixed byte string. Normal has stock's normal thresholds
    and two per-movement words: the start (``start_at``, -1 or +1, see rep_start_for()) and the
    single/dual word from the catalog's ``sides``. Both words are swonal's own inference, not
    stock's per-movement data. Nothing else ever varies.
    """
    if profile == PROFILE_SHORT:
        return RepDetectionConfig.short_range()
    if profile == PROFILE_NORMAL:
        if start_at not in (START_AT_MIN, START_AT_MAX):
            raise ValueError("start_at must be -1 (cable minimum) or +1 (cable maximum)")
        single_or_dual = _SIDES_TO_SINGLE_OR_DUAL.get(str(sides).strip().lower(), 0) if sides else 0
        return RepDetectionConfig.normal(start_at=start_at, single_or_dual=single_or_dual)
    raise ValueError(f"Unsupported rep_profile: {profile}")
