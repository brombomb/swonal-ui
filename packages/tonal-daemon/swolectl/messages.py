"""Typed protocol payloads."""

from __future__ import annotations

import math
import struct
from dataclasses import dataclass, replace
from enum import Enum, IntEnum
try:
    from enum import StrEnum
except ImportError:
    class StrEnum(str, Enum):
        pass


class MessageType(IntEnum):
    BOOT_0 = 0x0000
    BOOT_1 = 0x0001
    BOOT_2 = 0x0002
    RESISTANCE_PROFILE = 0x0013
    # Rep-detection ("insights") parameters, stock name INSIGHTS_SET. Configures the board's rep
    # counter only; no resistance field. See RepDetectionConfig. (0x0015, HARDWARE_SET, is a
    # different message: never send that one.)
    REP_DETECTION_CONFIG = 0x0014
    DEVICE_ANNOUNCE = 0x1000
    STATUS = 0x1001
    BRINGUP_1005 = 0x1005
    TEXT_LOG = 0x1010
    SLOW_STATUS = 0x1018
    STATUS_1019 = 0x1019
    CART_POSITION = 0x1020
    COLUMN_ROTATION = 0x1021
    DEVICE_INFO = 0x1022
    PROFILE_ECHO = 0x1023
    MOTOR_TELEMETRY = 0x1024
    ARM_POSITION = 0x1025
    BRINGUP_1026 = 0x1026
    RESISTANCE_TOGGLE = 0x1028
    BRINGUP_102A = 0x102A
    BRINGUP_102C = 0x102C
    ELECTRICAL = 0x102E


class ResistanceState(IntEnum):
    ENABLED = 0
    DISABLED = 1


class ResistanceMode(StrEnum):
    BASIC = "basic"
    SPOTTER = "spotter"
    DROP_SET = "drop_set"
    CHAINS = "chains"
    ECCENTRIC = "eccentric"
    SMART_FLEX = "smart_flex"
    # Experimental unverified Tonal V1 firmware ROM curve modes (0x0013 flags bits 0-4)
    BELL_ECCENTRIC = "bell_eccentric"
    REVERSE_CHAINS_ECCENTRIC = "reverse_chains_eccentric"
    CHAINS_ECCENTRIC = "chains_eccentric"
    QUADRATIC_ECCENTRIC = "quadratic_eccentric"
    PERTURBATION = "perturbation"
    REVERSE_CHAINS = "reverse_chains"
    ECCENTRIC_REDUCTION = "eccentric_reduction"


_EXPERIMENTAL_ROM_FLAGS: dict[ResistanceMode, int] = {
    ResistanceMode.BELL_ECCENTRIC: 0x0001,
    ResistanceMode.REVERSE_CHAINS_ECCENTRIC: 0x0002,
    ResistanceMode.CHAINS_ECCENTRIC: 0x0003,
    ResistanceMode.QUADRATIC_ECCENTRIC: 0x0005,
    ResistanceMode.PERTURBATION: 0x0006,
    ResistanceMode.REVERSE_CHAINS: 0x0007,
    ResistanceMode.ECCENTRIC_REDUCTION: 0x0008,
}

EXPERIMENTAL_RESISTANCE_MODES: frozenset[ResistanceMode] = frozenset(_EXPERIMENTAL_ROM_FLAGS)

# Spotter and drop set (the daemon's `burnout`) as flags on top of a weight mode. The flags
# and drop-set fields are the ones for_mode writes for SPOTTER and DROP_SET alone.
_SPOTTER_FLAGS = 0x0040
_DROP_SET_FLAGS = 0x0080
_DROP_SET_UNKNOWN_06 = 8000
_DROP_SET_UNKNOWN_08 = 800
_ASSIST_MODES = frozenset({ResistanceMode.SPOTTER, ResistanceMode.DROP_SET})
_ASSIST_BASE_MODES = frozenset(
    {
        ResistanceMode.BASIC,
        ResistanceMode.CHAINS,
        ResistanceMode.ECCENTRIC,
        ResistanceMode.SMART_FLEX,
    }
)


@dataclass(frozen=True)
class ResistanceProfile:
    """Twenty-four-byte resistance profile.

    Only ``base_tenths_lb`` has fully proven units. Modifier fields and flags
    reproduce known profiles but should be changed only by informed users.
    """

    base_tenths_lb: int
    modifier_02: int = 0
    modifier_04: int = 0
    unknown_06: int = 0
    unknown_08: int = 0
    unknown_0a: int = 0
    constant_0c: int = 10
    flags: int = 0
    unknown_10: int = 0
    mode: int = 2
    constant_14: int = 20
    unknown_16: int = 0

    _STRUCT = struct.Struct("<12H")

    @classmethod
    def basic(cls, pounds: float) -> ResistanceProfile:
        if not math.isfinite(pounds):
            raise ValueError("pounds must be finite")
        return cls(base_tenths_lb=round(pounds * 10))

    @classmethod
    def for_mode(
        cls,
        pounds: float,
        mode: ResistanceMode,
        *,
        intensity_percent: float = 25.0,
        allow_experimental: bool = False,
        assist: ResistanceMode | None = None,
    ) -> ResistanceProfile:
        """Build one of the known advanced-mode profiles.

        ``intensity_percent`` is converted to an added load relative to the
        base resistance. Chains supports 0-100%; Eccentric, Smart Flex, and
        experimental ROM curve modes support 0-60%.

        ``assist`` (SPOTTER or DROP_SET) adds that mode's flags (and, for
        DROP_SET, its unknown_06/unknown_08 values) to the profile of ``mode``,
        which must then be BASIC, CHAINS, ECCENTRIC or SMART_FLEX. Base and
        modifiers, so the peak, stay the weight mode's. Any other combination
        raises ValueError.
        """
        if assist is not None:
            if not isinstance(assist, ResistanceMode) or assist not in _ASSIST_MODES:
                raise ValueError(f"unsupported assist mode: {assist!r}")
            if not isinstance(mode, ResistanceMode) or mode not in _ASSIST_BASE_MODES:
                raise ValueError(f"{assist.value} cannot be combined with {mode!r}")
            profile = cls.for_mode(pounds, mode, intensity_percent=intensity_percent)
            if assist is ResistanceMode.SPOTTER:
                return replace(profile, flags=profile.flags | _SPOTTER_FLAGS)
            return replace(
                profile,
                unknown_06=_DROP_SET_UNKNOWN_06,
                unknown_08=_DROP_SET_UNKNOWN_08,
                flags=profile.flags | _DROP_SET_FLAGS,
            )
        base = cls.basic(pounds).base_tenths_lb
        if mode is ResistanceMode.BASIC:
            return cls(base_tenths_lb=base)
        if mode is ResistanceMode.SPOTTER:
            return cls(base_tenths_lb=base, flags=_SPOTTER_FLAGS)
        if mode is ResistanceMode.DROP_SET:
            return cls(
                base_tenths_lb=base,
                unknown_06=_DROP_SET_UNKNOWN_06,
                unknown_08=_DROP_SET_UNKNOWN_08,
                flags=_DROP_SET_FLAGS,
            )
        if mode in EXPERIMENTAL_RESISTANCE_MODES and not allow_experimental:
            raise ValueError(
                f"{mode.value} is an experimental firmware mode and requires explicit opt-in"
            )
        if not math.isfinite(intensity_percent):
            raise ValueError("mode intensity must be finite")
        maximum = 100.0 if mode is ResistanceMode.CHAINS else 60.0
        if not 0.0 <= intensity_percent <= maximum:
            raise ValueError(f"{mode.value} intensity must be between 0 and {maximum:g}%")
        modifier = math.floor(base * intensity_percent / 100.0 + 0.5)
        if mode is ResistanceMode.CHAINS:
            return cls(base_tenths_lb=base, modifier_04=modifier)
        if mode is ResistanceMode.ECCENTRIC:
            return cls(base_tenths_lb=base, modifier_02=modifier)
        if mode is ResistanceMode.SMART_FLEX:
            return cls(base_tenths_lb=base, modifier_04=modifier, flags=0x0004)
        if mode in _EXPERIMENTAL_ROM_FLAGS:
            return cls(
                base_tenths_lb=base,
                modifier_04=modifier,
                flags=_EXPERIMENTAL_ROM_FLAGS[mode],
            )
        raise ValueError(f"unsupported resistance mode: {mode}")

    @property
    def peak_tenths_lb(self) -> int:
        """Maximum configured load implied by the base and modifier fields."""
        return self.base_tenths_lb + self.modifier_02 + self.modifier_04

    def encode(self) -> bytes:
        values = (
            self.base_tenths_lb,
            self.modifier_02,
            self.modifier_04,
            self.unknown_06,
            self.unknown_08,
            self.unknown_0a,
            self.constant_0c,
            self.flags,
            self.unknown_10,
            self.mode,
            self.constant_14,
            self.unknown_16,
        )
        if any(not 0 <= value <= 0xFFFF for value in values):
            raise ValueError("profile values must fit uint16")
        return self._STRUCT.pack(*values)

    @classmethod
    def decode(cls, payload: bytes) -> ResistanceProfile:
        if len(payload) != cls._STRUCT.size:
            raise ValueError("resistance profile must be 24 bytes")
        return cls(*cls._STRUCT.unpack(payload))


_F32 = struct.Struct("<f")


def _f32(value: float) -> float:
    """Round to IEEE single precision, like the stock service's float fields."""
    return _F32.unpack(_F32.pack(value))[0]


def _hundredths(value: float, name: str) -> int:
    """Stock conversion of a float field: float32(value) * 100.0f, truncated toward zero.

    The stock motor-board service (libmcb-service.so) reads each float as a C ``float``,
    multiplies by 100.0f and converts with a truncating float-to-int (``fcvtzs``). A product of
    two float32 values is exact in a double, so rounding it once to float32 gives the same
    result as the native single-precision multiply.
    """
    if not math.isfinite(value):
        raise ValueError(f"{name} must be finite")
    if abs(value) > 1000.0:  # far past the field; also keeps the float32 conversion from overflowing
        raise ValueError(f"{name} {value} does not fit the int16 field (x100)")
    product = _f32(_f32(value) * 100.0)
    scaled = int(product)  # int() truncates toward zero, like fcvtzs
    if not -0x8000 <= scaled <= 0x7FFF:
        raise ValueError(f"{name} {value} does not fit the int16 field (x100)")
    return scaled


def _from_hundredths(word: int) -> float:
    """The float a hundredths word decodes to, chosen so that encoding it gives the word back.

    ``word / 100`` is used when it re-encodes exactly (most words, e.g. 150 -> 1.5). For about
    7 % of words the float32 product truncates one below (2046 -> 20.46 -> 2045.99... -> 2045),
    so those decode half a hundredth further from zero (20.465), which encodes back to 2046.
    """
    value = word / 100.0
    if _hundredths(value, "word") == word:
        return value
    return (word + (0.5 if word >= 0 else -0.5)) / 100.0


@dataclass(frozen=True)
class RepDetectionConfig:
    """Forty-two-byte rep-detection parameter set, message 0x0014 (stock INSIGHTS_SET).

    Decoded offline from the stock Tonal software (no device capture yet, see
    docs/REP-DETECTION-CONFIG.md in the tonal project): the field names, order, scale and
    message type come from the stock service's JSON-to-frame converter. Twenty-one
    little-endian 16-bit words. Distances are inches, speeds inches per second, both sent as
    signed hundredths; the counts, the time and ``location`` are unsigned; the two mode words
    are signed. ``-1.0`` in a predicted field means "not set".

    It tunes how the board's firmware detects turning points and counts reps. It has no
    weight, mode, speed-limit or enable field.
    """

    ext_speed_smoothing_span_ips: float = 20.0
    ext_std_multiplier_top_ips: float = 0.5
    ext_std_multiplier_bottom_ips: float = 0.5
    ext_min_speed_for_top_ips: float = 9.0
    ext_max_speed_for_bottom_ips: float = -1.5
    ext_min_dist_bet_opposite_ext_in: float = 7.0
    # -1: a rep starts at the cable's minimum (stock repStartsOnMin true), +1: at its maximum,
    # 0: not known.
    mov_start_at_min_or_max: int = 0
    mov_concentric_min_rom_in: float = 0.6
    mov_eccentric_min_rom_in: float = 0.65
    mov_eccentric_over_rom_in: float = 1.35
    mov_eccentric_over_rep: int = 3
    mov_max_time_bet_oppos_ext_ms: int = 10000
    mov_max_rom_ratio_diff_in: float = 0.5
    mov_idle_max_speed_th_ips: float = 6.0
    mov_idle_min_speed_th_ips: float = -3.0
    mov_predicted_rom_low_in: float = -1.0
    mov_predicted_rom_high_in: float = -1.0
    mov_predicted_pos_low_in: float = -1.0
    mov_predicted_pos_high_in: float = -1.0
    # 2: both motors as one (virtual differential), the only value stock sends.
    location: int = 2
    # 0: unknown, 1: single (arms not pulled together), 2: dual (arms pulled together).
    mov_is_single_or_dual: int = 0

    # Word order on the wire (stock struct offsets 0x00-0x28).
    _STRUCT = struct.Struct("<7h3h2H7hHh")
    _FLOAT_FIELDS = (
        "ext_speed_smoothing_span_ips",
        "ext_std_multiplier_top_ips",
        "ext_std_multiplier_bottom_ips",
        "ext_min_speed_for_top_ips",
        "ext_max_speed_for_bottom_ips",
        "ext_min_dist_bet_opposite_ext_in",
        "mov_concentric_min_rom_in",
        "mov_eccentric_min_rom_in",
        "mov_eccentric_over_rom_in",
        "mov_max_rom_ratio_diff_in",
        "mov_idle_max_speed_th_ips",
        "mov_idle_min_speed_th_ips",
        "mov_predicted_rom_low_in",
        "mov_predicted_rom_high_in",
        "mov_predicted_pos_low_in",
        "mov_predicted_pos_high_in",
    )

    def encode(self) -> bytes:
        for name in ("mov_start_at_min_or_max", "mov_is_single_or_dual"):
            if type(getattr(self, name)) is not int:
                raise ValueError(f"{name} must be an integer")
        if self.mov_start_at_min_or_max not in (-1, 0, 1):
            raise ValueError("mov_start_at_min_or_max must be -1, 0 or 1")
        if self.mov_is_single_or_dual not in (0, 1, 2):
            raise ValueError("mov_is_single_or_dual must be 0, 1 or 2")
        for name in ("mov_eccentric_over_rep", "mov_max_time_bet_oppos_ext_ms", "location"):
            value = getattr(self, name)
            if not isinstance(value, int) or not 0 <= value <= 0xFFFF:
                raise ValueError(f"{name} must fit uint16")
        h = {name: _hundredths(getattr(self, name), name) for name in self._FLOAT_FIELDS}
        return self._STRUCT.pack(
            h["ext_speed_smoothing_span_ips"],
            h["ext_std_multiplier_top_ips"],
            h["ext_std_multiplier_bottom_ips"],
            h["ext_min_speed_for_top_ips"],
            h["ext_max_speed_for_bottom_ips"],
            h["ext_min_dist_bet_opposite_ext_in"],
            self.mov_start_at_min_or_max,
            h["mov_concentric_min_rom_in"],
            h["mov_eccentric_min_rom_in"],
            h["mov_eccentric_over_rom_in"],
            self.mov_eccentric_over_rep,
            self.mov_max_time_bet_oppos_ext_ms,
            h["mov_max_rom_ratio_diff_in"],
            h["mov_idle_max_speed_th_ips"],
            h["mov_idle_min_speed_th_ips"],
            h["mov_predicted_rom_low_in"],
            h["mov_predicted_rom_high_in"],
            h["mov_predicted_pos_low_in"],
            h["mov_predicted_pos_high_in"],
            self.location,
            self.mov_is_single_or_dual,
        )

    @classmethod
    def decode(cls, payload: bytes) -> RepDetectionConfig:
        """Read a payload back (e.g. from a capture). Floats come back as hundredths / 100.

        Every payload decodes to values that encode back to the same bytes (see
        _from_hundredths()), so ``decode(p).encode() == p`` holds for any 42-byte payload whose
        mode words are in range.
        """
        if len(payload) != cls._STRUCT.size:
            raise ValueError("rep detection config must be 42 bytes")
        w = cls._STRUCT.unpack(payload)
        h = _from_hundredths
        return cls(
            ext_speed_smoothing_span_ips=h(w[0]),
            ext_std_multiplier_top_ips=h(w[1]),
            ext_std_multiplier_bottom_ips=h(w[2]),
            ext_min_speed_for_top_ips=h(w[3]),
            ext_max_speed_for_bottom_ips=h(w[4]),
            ext_min_dist_bet_opposite_ext_in=h(w[5]),
            mov_start_at_min_or_max=w[6],
            mov_concentric_min_rom_in=h(w[7]),
            mov_eccentric_min_rom_in=h(w[8]),
            mov_eccentric_over_rom_in=h(w[9]),
            mov_eccentric_over_rep=w[10],
            mov_max_time_bet_oppos_ext_ms=w[11],
            mov_max_rom_ratio_diff_in=h(w[12]),
            mov_idle_max_speed_th_ips=h(w[13]),
            mov_idle_min_speed_th_ips=h(w[14]),
            mov_predicted_rom_low_in=h(w[15]),
            mov_predicted_rom_high_in=h(w[16]),
            mov_predicted_pos_low_in=h(w[17]),
            mov_predicted_pos_high_in=h(w[18]),
            location=w[19],
            mov_is_single_or_dual=w[20],
        )

    # Sanity bounds for anything sent to the board (inches, in/s, ms). Not stock limits (stock
    # validates nothing here): wide enough for both stock presets and plausible tuning, narrow
    # enough to refuse garbage, a sign flip or a field shifted by one word.
    _RANGES = {
        "ext_speed_smoothing_span_ips": (0.01, 100.0),
        "ext_std_multiplier_top_ips": (0.0, 10.0),
        "ext_std_multiplier_bottom_ips": (0.0, 10.0),
        "ext_min_speed_for_top_ips": (0.01, 100.0),
        "ext_max_speed_for_bottom_ips": (-100.0, -0.01),
        "ext_min_dist_bet_opposite_ext_in": (0.01, 100.0),
        "mov_concentric_min_rom_in": (0.0, 100.0),
        "mov_eccentric_min_rom_in": (0.0, 100.0),
        "mov_eccentric_over_rom_in": (0.0, 100.0),
        "mov_eccentric_over_rep": (0, 100),
        "mov_max_time_bet_oppos_ext_ms": (1000, 60000),
        "mov_max_rom_ratio_diff_in": (0.0, 100.0),
        "mov_idle_max_speed_th_ips": (0.01, 100.0),
        "mov_idle_min_speed_th_ips": (-100.0, -0.01),
    }
    _PREDICTED_FIELDS = (
        "mov_predicted_rom_low_in",
        "mov_predicted_rom_high_in",
        "mov_predicted_pos_low_in",
        "mov_predicted_pos_high_in",
    )

    def check_ranges(self) -> None:
        """Raise ValueError unless every field is in its sanity range (see _RANGES).

        The predicted fields must be -1 (unset) or 0..100 in; ``location`` must be 2 (the only
        value stock sends); the start and single/dual words must be -1/0/1 and 0/1/2.
        """
        self.encode()  # word-level checks (finite, int16 / uint16, the two mode words)
        for name, (low, high) in self._RANGES.items():
            value = getattr(self, name)
            if not low <= value <= high:
                raise ValueError(f"{name} {value} outside {low}..{high}")
        for name in self._PREDICTED_FIELDS:
            value = getattr(self, name)
            if value != -1.0 and not 0.0 <= value <= 100.0:
                raise ValueError(f"{name} {value} must be -1 (unset) or 0..100")
        if self.location != 2:
            raise ValueError("location must be 2 (both motors as one)")

    @classmethod
    def normal(cls, *, start_at: int = 0, single_or_dual: int = 0) -> RepDetectionConfig:
        """Stock's preset for most moves: 7.0 in between turning points, 9.0 in/s top speed."""
        return cls(mov_start_at_min_or_max=start_at, mov_is_single_or_dual=single_or_dual)

    @classmethod
    def short_range(cls, *, start_at: int = -1, single_or_dual: int = 2) -> RepDetectionConfig:
        """Stock's preset for Resisted / Barbell Calf Raise and Shoulder Shrug: 1.5 in, 3.0 in/s.

        The defaults (-1 start at minimum, 2 arms together) are what stock sends for all three.
        """
        return cls(
            ext_speed_smoothing_span_ips=15.0,
            ext_std_multiplier_top_ips=0.3,
            ext_std_multiplier_bottom_ips=0.3,
            ext_min_speed_for_top_ips=3.0,
            ext_max_speed_for_bottom_ips=-0.5,
            ext_min_dist_bet_opposite_ext_in=1.5,
            mov_start_at_min_or_max=start_at,
            mov_is_single_or_dual=single_or_dual,
        )


def encode_resistance_toggle(state: ResistanceState, mode: int = 2) -> bytes:
    if not 0 <= mode <= 0xFFFF:
        raise ValueError("mode must fit uint16")
    return struct.pack("<HH", state, mode)


@dataclass(frozen=True)
class MotorTelemetry:
    """Decoded 50-byte high-rate motor sample."""

    raw_words: tuple[int, ...]
    control_mode: int
    motor_tension_lb: float
    total_weight_lb: float
    base_weight_lb: float
    eccentric_weight_lb: float
    rom_weight_lb: float
    rom_weight_mode: int
    spotted_weight_lb: float
    ramp_weight_lb: float
    rack_weight_lb: float
    motor_position: float
    motor_speed: float
    left_cable_position: float
    left_cable_speed: float
    right_cable_position: float
    right_cable_speed: float
    status: int
    rep_count: int
    power_watts: float | None = None

    _STRUCT = struct.Struct("<25H")

    @property
    def applied_resistance_lb(self) -> float:
        return self.total_weight_lb

    @property
    def target_resistance_lb(self) -> float:
        """Compatibility alias; this field is actually applied base weight."""
        return self.base_weight_lb

    @property
    def active(self) -> bool:
        return self.device_enabled

    @property
    def device_enabled(self) -> bool:
        """Device-reported enable latch inferred from telemetry word 16."""
        return (self.status & 1) == 0

    @property
    def is_racked(self) -> bool:
        return bool(self.status & 1)

    @property
    def is_grounded(self) -> bool:
        return bool(self.status & 0x0C)

    @classmethod
    def decode(cls, payload: bytes) -> MotorTelemetry:
        if len(payload) != cls._STRUCT.size:
            raise ValueError("motor telemetry must be 50 bytes")
        words = cls._STRUCT.unpack(payload)
        signed = tuple(value - 0x10000 if value >= 0x8000 else value for value in words)
        return cls(
            raw_words=words,
            control_mode=words[0],
            motor_tension_lb=signed[1] / 10.0,
            total_weight_lb=signed[2] / 10.0,
            base_weight_lb=signed[3] / 10.0,
            eccentric_weight_lb=signed[4] / 10.0,
            rom_weight_lb=signed[5] / 10.0,
            rom_weight_mode=words[6],
            spotted_weight_lb=signed[7] / 10.0,
            ramp_weight_lb=signed[8] / 10.0,
            rack_weight_lb=signed[9] / 10.0,
            motor_position=signed[10] / 10.0,
            motor_speed=signed[11] / 10.0,
            left_cable_position=signed[12] / 10.0,
            left_cable_speed=signed[13] / 10.0,
            right_cable_position=signed[14] / 10.0,
            right_cable_speed=signed[15] / 10.0,
            status=words[16],
            rep_count=signed[17],
        )


@dataclass(frozen=True)
class ElectricalTelemetry:
    """Candidate power telemetry mapping for message 0x102e."""

    raw: bytes
    motor_mechanical_power_w: float
    motor_electrical_power_w: float
    motor_thermal_power_w: float
    supply_power_w: float
    phase_current_a: tuple[float, float, float]
    phase_voltage_v: tuple[float, float, float]
    dc_link_current_a: float
    dc_link_voltage_v: float

    @classmethod
    def decode(cls, payload: bytes) -> ElectricalTelemetry:
        if len(payload) < 56:
            raise ValueError("electrical telemetry must be at least 56 bytes")
        values = struct.unpack_from("<12i", payload, 8)
        return cls(
            raw=payload,
            motor_mechanical_power_w=values[0] / 1000.0,
            motor_electrical_power_w=values[1] / 1000.0,
            motor_thermal_power_w=values[2] / 1000.0,
            supply_power_w=values[3] / 1000.0,
            phase_current_a=(values[4] / 1000.0, values[5] / 1000.0, values[6] / 1000.0),
            phase_voltage_v=(values[7] / 1000.0, values[8] / 1000.0, values[9] / 1000.0),
            dc_link_current_a=values[10] / 1000.0,
            dc_link_voltage_v=values[11] / 1000.0,
        )


@dataclass(frozen=True)
class ArmPosition:
    """Four-byte arm-position event carried by message 0x1025."""

    telescope_position: int
    rotation_position: int
    side: int
    is_rotation_locked: bool
    is_rotation_and_telescope_locked: bool
    raw_flags: int

    @property
    def angle(self) -> int:
        """Physical arm angle reported in the second payload byte."""
        return self.rotation_position

    @property
    def telescope_setting(self) -> int:
        """Discrete telescope/arm-position setting in the first byte."""
        return self.telescope_position

    @property
    def side_name(self) -> str:
        return "left" if self.side == 0 else "right"

    @classmethod
    def decode(cls, payload: bytes) -> ArmPosition:
        if len(payload) != 4:
            raise ValueError("arm position must be 4 bytes")
        packed = int.from_bytes(payload, "little")
        return cls(
            telescope_position=packed & 0xFF,
            rotation_position=(packed >> 8) & 0xFF,
            side=(packed >> 16) & 0x0F,
            is_rotation_locked=bool(packed & (1 << 20)),
            is_rotation_and_telescope_locked=bool(packed & (1 << 21)),
            raw_flags=(packed >> 16) & 0xFFFF,
        )


@dataclass(frozen=True)
class CartPosition:
    """Left/right vertical cart positions from message 0x1020."""

    left: int
    right: int

    @classmethod
    def decode(cls, payload: bytes) -> CartPosition:
        if len(payload) != 2:
            raise ValueError("cart position must be 2 bytes")
        return cls(left=payload[0], right=payload[1])


@dataclass(frozen=True)
class ColumnRotation:
    """Left/right column rotation and unlock state from message 0x1021."""

    left_position: int
    left_unlocked: bool
    right_position: int
    right_unlocked: bool

    @classmethod
    def decode(cls, payload: bytes) -> ColumnRotation:
        if len(payload) != 4:
            raise ValueError("column rotation must be 4 bytes")
        return cls(
            left_position=payload[0],
            left_unlocked=bool(payload[1]),
            right_position=payload[2],
            right_unlocked=bool(payload[3]),
        )


@dataclass(frozen=True)
class DeviceAnnouncement:
    raw: bytes
    firmware_version: str | None
    part_number: str | None
    serial_number: str | None
    build_date: str | None
    revision: str | None

    @classmethod
    def decode(cls, payload: bytes) -> DeviceAnnouncement:
        firmware_version = (
            ".".join(str(component) for component in reversed(payload[:4]))
            if len(payload) >= 4
            else None
        )
        strings = [item.decode("ascii", "replace") for item in payload.split(b"\0") if item]
        recognizable = [
            value for value in strings if all(32 <= ord(char) < 127 for char in value)
        ]
        part = next((value for value in recognizable if value.startswith("500-")), None)
        serial = next(
            (value for value in recognizable if len(value) == 8 and value.isdigit()),
            None,
        )
        date = next(
            (value for value in recognizable if len(value) == 8 and value.startswith("20")),
            None,
        )
        revision = next(
            (value for value in recognizable if len(value) <= 3 and value.isdigit()),
            None,
        )
        return cls(payload, firmware_version, part, serial, date, revision)
