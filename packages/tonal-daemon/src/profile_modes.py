"""Combined resistance profiles: Spotter or Burnout on a weight mode, as one string.

Weight mode first, then "+" and the assist: "chains+burnout". Only the six combinations of
ASSIST_WEIGHT_MODES and ASSIST_PROFILES exist; experimental modes never combine. The lone
"spotter" and "burnout" profiles keep their own names.
"""
from __future__ import annotations

from typing import Optional, Tuple

ASSIST_WEIGHT_MODES = ("eccentric", "chains", "smart_flex")
ASSIST_PROFILES = ("spotter", "burnout")
COMPOSITE_PROFILES = frozenset(
    weight + "+" + assist for weight in ASSIST_WEIGHT_MODES for assist in ASSIST_PROFILES
)


def profile_parts(profile: str) -> Tuple[str, Optional[str]]:
    """(weight mode, assist) of a profile: "chains+burnout" -> ("chains", "burnout").

    Any other profile, the lone "spotter" and "burnout" included, is returned whole with no
    assist.
    """
    if profile in COMPOSITE_PROFILES:
        weight, assist = profile.split("+", 1)
        return weight, assist
    return profile, None


def curve_parts(profile: str) -> Tuple[str, Optional[str]]:
    """profile_parts, but the lone "spotter" / "burnout" is ("standard", assist): the load
    curve and the assist on it, as the mock simulates them."""
    if profile in ASSIST_PROFILES:
        return "standard", profile
    return profile_parts(profile)
