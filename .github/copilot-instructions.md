# GitHub Copilot Instructions

Follow all architecture, hardware safety, compatibility, and verification guidelines defined in [AGENTS.md](../AGENTS.md).

Key highlights:
- **Generic-first + adapter pattern** for all hardware and external integrations (standard protocols first; vendor-specific support behind an optional adapter layer).
- **Hardware safety invariants** for 200 lb motorized Tonal V1 resistance (never obstruct emergency `WEIGHT OFF`; confirm disengage on fresh telemetry before clearing `FAULT`).
- **Strict runtime compatibility**: Android 6.0 (API 23) + R8 for `packages/android-kiosk`; Python 3.8 (Termux) for `packages/tonal-daemon`.
- **Dual-engine parity** between `packages/android-kiosk` and `packages/server-app`.
