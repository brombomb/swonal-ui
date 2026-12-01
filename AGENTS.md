# Swonal — AI Agent & Contributor Engineering Guide

This repository (`swonal-ui`) is an offline-first, open-source control stack for rooted **Tonal V1** motorized resistance hardware (up to **200 lb** digital weight). All AI coding agents (Codex, Claude Code, Copilot, Cursor, Windsurf, Gemini/Antigravity, Aider, etc.) must follow these rules.

---

## 1. Architecture Principles

### Generic-First + Adapter Pattern (Hardware & External Integrations)
- **Implement features against standard protocols and generic interfaces first** so they work across devices out of the box (e.g., standard Bluetooth SIG Heart Rate Service `0x180D` / `0x2A37`, generic media/audio/camera/smart-home interfaces).
- **Support vendor- or ecosystem-specific devices via an optional adapter layer on top** (e.g., Polar/Garmin extensions, Home Assistant, Spotify, BYOK AI providers). Never hardcode vendor-specific UUIDs, APIs, or UI assumptions into core workout or kiosk flows.
- **Keep third-party integrations strictly opt-in and non-blocking.** Core lifting, telemetry, and workout logging must continue working 100% offline in standalone mode with zero external network dependencies.

### Dual-Engine & Schema Parity
Swonal runs two synchronized engines:
- `packages/android-kiosk` — On-device Kotlin standalone engine (`SwonalDatabase`, `LocalWorkoutEngine`, `EmbeddedApiRouter`).
- `packages/server-app` — Optional Home/Cloud sync server + web SPA (TypeScript, Express, Prisma SQLite, React).

When changing shared models (exercises, profiles, routines, sessions, sets, sync payloads):
- Update **both** engines and keep REST/sync payloads backward-compatible.
- Add idempotent migrations for existing SQLite databases (`SwonalDatabase` on Kiosk, `schemaUpgrade.ts` + Prisma schema on `server-app`), including any new columns and indexes.
- Update relevant documentation (`README.md`, `docs/`, API/catalog docs) in the same PR.

---

## 2. Hardware Safety Invariants (Non-Negotiable)

This software drives real motorized cables capable of **200 lb** of resistance. Every PR touching `packages/android-kiosk` or `packages/tonal-daemon` must uphold these invariants:

1. **Emergency `WEIGHT OFF` must never be obstructed:**
   - Any modal, overlay, or custom workout layout must keep `WEIGHT OFF` immediately reachable while weight is engaged (pin/reveal the load dial in custom layouts; auto-dismiss modals if weight engages).
   - Check **`repo.isWeightCurrentlyEngaged()`** (which covers BOTH `telemetryFlow` and direct local daemon telemetry `localDaemon.localTelemetry`) and observe **both** streams while a modal is open.
   - If a modal is opened from a full-screen dialog (e.g., `AppSettingsDialog`), safety-dismissing the child modal must also unwind the parent dialog so the main `WEIGHT OFF` dial is exposed.
   - Non-cancelable dialogs (e.g., first-launch notices) must include an always-reachable **`WEIGHT OFF`** action that calls `repo.disableWeight()` unconditionally, even when telemetry is stale, disconnected, or unknown.
2. **Never treat unknown/stale telemetry or an unconfirmed write as "weight is off":**
   - A completed `disable_resistance` write is **not** proof the motor board disengaged. Wait for fresh board telemetry confirming `device_enabled == False` before clearing `FAULT` or advancing a step/attachment.
   - Never mutate motor weight or attachment while weight is engaged; flag automatic kiosk load changes with `require_disengaged` where applicable.
   - Enforce resistance bounds (`5.0..200.0 lb`), heartbeat watchdog, `BAR` tilt-cutout, and fail-safe `disable_resistance()` on errors, disconnects, and state transitions.
   - Arm buttons must never toggle weight.
3. **Loopback-only local motor daemon:** `tonal-daemon` binds locally and is accessed via loopback (`127.0.0.1`).

---

## 3. Recurring CodeRabbit & Review Pitfalls (Check Before Pushing)

These issues repeatedly show up in PR reviews — verify each one before opening a PR:

### Android Kiosk (`packages/android-kiosk`)
- **Strict Android 6.0 (API 23) compatibility (`minSdk = 23`):**
  - Never use API 24+ APIs: `java.time.*`, `java.util.Base64`, `List.of`, `Map.of`, `Collection.removeIf`, `String.repeat`, `Optional`, etc. Use `IsoTime` and `Base64Compat`.
- **`BaseSwonalDialog` cancelability:**
  - `BaseSwonalDialog.onCreateDialog()` overwrites `isCancelable` with `cancelableOnOutside` (default `true`). To make a dialog non-cancelable, **override `override val cancelableOnOutside: Boolean`**, not just `isCancelable` in `onCreate()`.
- **`FragmentManager` retained results:**
  - `parentFragmentManager.setFragmentResult()` retains undelivered bundles until a listener registers later. Only emit results when a parent listener is expected, or clear stale results before registering, so a future dialog isn't unexpectedly closed.
- **Re-check deferred prompts on live state transitions:**
  - Don't check eligibility only in `onResume()`. If a dialog or update prompt is skipped due to `weightEnabled` or `authRequired`, re-evaluate when those conditions clear in `observeStateFlows()`.
- **Socket & coroutine lifecycle races:**
  - Guard WebSocket assignment vs. fast-fail `onFailure` callbacks under a lock (`socketLock`).
  - Before committing a delayed user prompt (e.g., rep confirmation), verify the active session/set hasn't already changed or ended.
- **R8 / ProGuard safety:**
  - Keep all `kotlinx.serialization` `@Serializable` models in `com.swonal.kiosk.*` packages covered by `proguard-rules.pro`, and always test `:app:assembleRelease`.

### Tonal Daemon (`packages/tonal-daemon`)
- **Strict Python 3.8 compatibility (Termux on Tonal V1):**
  - No `X | Y` unions without `from __future__ import annotations`, no `match`/`case`, and no runtime builtin generic subscripts (`list[int]`, `dict[str, Any]`).
- **Async lock & cancellation safety:**
  - Never let an in-flight `WEIGHT OFF` or `asyncio.CancelledError` leave the bridge reporting `IDLE_WEIGHT_OFF` when disengage wasn't confirmed; stay in `FAULT` with `weight_enabled = True`.
  - Avoid duplicate BLE/telemetry listeners across reconnects or overlapping `disconnect_all()` / `start()` calls.
  - On read-only hardware links (`allow_motor_commands = False`), automatic cutoffs must not raise out of the telemetry loop on every tick.

### Server App (`packages/server-app`) & Scripts (`scripts/`)
- Validate inputs and handle errors cleanly on REST/WebSocket routes; keep Prisma SQLite queries safe.
- Tests must use isolated temporary SQLite databases — **never** modify `.env`, `packages/server-app/.env`, or `packages/server-app/prisma/data/swonal.db`.
- Shell scripts must be Bash/Termux-portable (`bash -n` and `shellcheck` clean), quote variables properly, and never destructively overwrite user `.env` or `swonal.db`.

---

## 4. Verification Commands (Run Locally Before Opening a PR)

Run the checks for every package you touched:

- **Android Kiosk:**
  ```bash
  cd packages/android-kiosk && ./gradlew :app:testDebugUnitTest :app:assembleRelease --console=plain
  ```
- **Tonal Daemon:**
  ```bash
  cd packages/tonal-daemon && ruff check src tests && pytest -q
  ```
- **Server App:**
  ```bash
  cd packages/server-app && npm test && npm run build
  ```
- **Scripts:**
  ```bash
  bash -n scripts/*.sh
  ```

Use **Conventional Commits** (`feat(...)`, `fix(...)`, `docs(...)`, `chore(...)`, `test(...)`) so Release Please generates accurate changelogs and version bumps.
