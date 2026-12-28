# Vendored `swolectl` (Python 3.8+ Compatible)

This directory contains a pure-Python vendored copy of [`d4l3k/swolectl`](https://github.com/d4l3k/swolectl) patched for **Python 3.8.0** compatibility so `tonal-daemon` can run directly on Tonal V1's Android 6.0 (API 23) tablet using the legacy Termux Android 5/6 Python 3.8 runtime:

- Added `from __future__ import annotations` for postponed type annotation evaluation.
- Removed `slots=True` from `@dataclass` decorators (Python 3.10+ only).
- Added a `StrEnum` compatibility fallback for Python < 3.11.

Because `tonal-daemon` executes from `packages/tonal-daemon` (`python3 -m src.main`), Python resolves `import swolectl` directly from this directory without requiring `git` or Python 3.11+ on the Tonal tablet.

## Upstream Sync Tracking

- `UPSTREAM_COMMIT` pins the exact `d4l3k/swolectl` commit SHA currently synced into this directory.
- `.github/workflows/watch-swolectl.yml` runs weekly (and on manual dispatch) to compare `UPSTREAM_COMMIT` against `d4l3k/swolectl:main` and opens/updates a tracking GitHub Issue whenever upstream commits are available to review and port.
- When porting upstream changes, preserve the Python 3.8 compatibility shims above and run `cd packages/tonal-daemon && ruff check src tests && pytest -q` before updating `UPSTREAM_COMMIT`.
- Also keep the local `assist` parameter of `ResistanceProfile.for_mode` (not upstream): it adds the Spotter or drop-set (the daemon's `burnout`) flags, and for drop set its `unknown_06`/`unknown_08` values, to a Basic, Chains, Eccentric or Smart Flex profile, for the daemon's combined modes such as `chains+burnout`.
- Naming: the daemon's `burnout` profile is the stock Tonal motor service's **drop set**, not stock's own Burnout. Per a maintainer's reading of the decompiled stock service, the flags field is `spotter << 5 | rom_weight_mode`: drop set is spotter value 4 (flag bits `0x0080`, with `unknown_06`/`unknown_08` = 8000/800) and stock's Burnout is spotter value 1 (`0x0020`). `burnout` sets those drop-set bits and values alone and in combined modes such as `chains+burnout`, alongside the weight mode's own bits.

## Local additions (not in upstream swolectl)

- `RepDetectionConfig` and `Controller.configure_rep_detection()`: message `0x0014`, the stock
  software's rep-detection ("insights") parameters, decoded offline from the stock Tonal software.
  The controller sends it only with motor commands allowed, the last toggle sent as DISABLED and
  the newest telemetry sample reporting the board's enable latch off, and only with every field in
  a sanity range (`RepDetectionConfig.check_ranges()`). `send_raw(0x0014, ...)` gets the same
  checks, and the payload must be 42 bytes that decode and re-encode to exactly the same bytes.
  Not yet seen on the wire from this library: the daemon keeps it off unless
  `daemon.rep_detection_config` is set.
