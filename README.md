<div align="center">
  <img src="docs/swonal-logo.png" alt="swonal-ui Logo" width="112" />
  <h1>swonal-ui</h1>
  <p><strong>Open-Source Workout Controller, Hardware Motor Bridge, Decentralized P2P Social Feed, &amp; AI Addons for Rooted Tonal V1</strong></p>

  [![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](https://opensource.org/licenses/MIT)
  [![Node.js: 22+](https://img.shields.io/badge/Node.js-22+-green.svg)](https://nodejs.org/)
  [![Python: 3.8+](https://img.shields.io/badge/Python-3.8+-yellow.svg)](https://www.python.org/)
  [![Android: 6.0+ (API 23)](https://img.shields.io/badge/Android-6.0+_API_23-brightgreen.svg)](https://developer.android.com)
  [![GitHub Release](https://img.shields.io/github/v/release/brombomb/swonal-ui?include_prereleases&color=orange)](https://github.com/brombomb/swonal-ui/releases)
  [![CI](https://github.com/brombomb/swonal-ui/actions/workflows/ci.yml/badge.svg)](https://github.com/brombomb/swonal-ui/actions/workflows/ci.yml)
  [![Discord](https://img.shields.io/badge/Discord-Join%20Community-5865F2?logo=discord&logoColor=white)](https://discord.gg/hApx3nkryr)

  <br />
  <br />

  <img src="docs/screenshots/kiosk_live.png" alt="swonal-ui Live 60fps Kiosk on Rooted Tonal V1" width="380" />
  <br />
  <em>Native 60fps portrait workout controller running directly on rooted Tonal V1 hardware — zero cloud lock-in, zero subscription.</em>
</div>

---

`swonal-ui` frees and modernizes the rooted **Tonal 1 (V1)** digital-weight home gym. It replaces proprietary cloud lock-in with a **Standalone-First, Offline-Resilient** architecture running natively on the Tonal tablet — with an **optional Home / Cloud Sync Server** for power users:

> [!CAUTION]
> **Safety, Bricking & Liability Disclaimer (Use at Your Own Risk):** `swonal-ui` is unofficial, experimental open-source software that directly controls physical motorized resistance up to 200 lb and requires rooting/modifying third-party hardware. It is provided **AS IS** with no warranty ([MIT License](LICENSE)). Rooting or flashing partitions can **permanently brick your device** and void manufacturer warranty/support. Always start with light weight (5–15 lb), verify your physical handle buttons and on-screen **WEIGHT OFF** fail-safe before lifting heavy, and never leave weight engaged unattended. `swonal-ui` is **not affiliated with or endorsed by Tonal Systems, Inc.** By installing or using this software, you assume all risk of personal injury, hardware damage, or data loss — see [DISCLAIMER.md](DISCLAIMER.md) for full details.

- **100% Standalone On-Device Kiosk (`:53013` Embedded LAN Server)**: Runs directly on the 1080x1920 portrait wall display with zero external server required. Backed by an on-device bundled SQLite database (146 core exercises plus imported program movements + SVG form diagrams), native **Routine Builder**, local progressive overload, CSV/JSON/SQLite backups, and an embedded `:53013` Companion Web & WebSocket server right on the Tonal tablet.
- **Native 60fps Android Kiosk + In-App Auto-Updater**: Hardware-accelerated Canvas views rendered at 60fps, with automatic GitHub Releases update checks, human-readable **What's New** changelogs ([`CHANGELOG.md`](CHANGELOG.md)), and 1-tap silent root installation (blocked while weight is engaged for safety).
- **Bi-Directional 30Hz Motor Bridge**: Real-time strain-gauge load sensing, automatic rep counting, velocity-based training (VBT), live Tonal V1 arm orientation decoding (`H 1–12`, `R 1–3`, `A 1–5` with per-axis color coding and moving/locked detection), and Smart Handle / Bar Control Module (`0x2003`) button toggle support.
- **Routine Schedules & Free Lift Randomizer**: Assign weekdays (`S M T W T F S`) to any saved routine for 1-click **"Today's Routine"** loading right from the main screen, or tap the **`🎲`** dice button in the Free Lift Catalog to roll a random exercise.
- **Multi-Layer Motor Safety & Fail-Safe Fast Path**: Instant `<5ms` emergency motor disengage (`WEIGHT OFF`) over local loopback, automatic weight shutoff on workout/exercise switch, 45-second cable inactivity auto-cutoff (`INACTIVITY_AUTO_CUTOFF`), when its telemetry loop keeps failing for 2 s on errors other than a lost motor link, the daemon enters `FAULT` and sends WEIGHT OFF at its retry rate whether or not the weight is recorded on (`TELEMETRY_LOOP_FAULT`; a read-only link only reports it; its disengage changes no reported state, and `FAULT` stays until a re-init or reconnect confirms the board off, or the motor is released to Stock mode), instant disengage on kiosk disconnect or daemon shutdown, serialized async motor command lock, and monotonic watchdog protection.
- **On-Device Native Media Stage (ExoPlayer), Music, Offline Vosk Voice Control & Decentralized Swocial**: Stream audio and hardware-decoded video directly on Tonal via a lightweight **Media3 ExoPlayer** media stage behind a pluggable `MediaSource` interface (**YouTube Music / YouTube** via Piped/Invidious/`yt-dlp` API, **Plex**, **Jellyfin**, and **Direct HLS/MP4/Radio** URLs — auto-minimizes whenever weight engages so `WEIGHT OFF` is never obstructed), alongside Spotify Connect (`librespot`), LAN speakers, **Offline Vosk Voice Control**, BYOK LLM coaching, Home Assistant webhooks, and Nostr Swocial.
- **Mobile Companion Web App (`http://<TONAL_IP>:53013/companion` & optional `https://<TONAL_IP>:53443/companion`)**: Remote control, [program catalog import and standalone workouts](docs/COMPANION_PROGRAMS.md#import-from-a-phone), routine builder, workout history, and friends feed from any phone on your Wi-Fi network — served directly by the Tonal itself (no extra server needed!). Enable optional on-device HTTPS (`:53443`) in Kiosk **Application Settings** and download the local Root CA at `/api/tls/ca.crt` for mobile microphone access without a reverse proxy.
- **Optional Power-User Home / Cloud Sync Server (`server-app`)**: Optionally pair an always-on Docker / Node.js `server-app` in **Settings → Application Settings → Admin & System → Cloud & Home Server Sync** for 24/7 MCP agent workout queuing (even while Tonal sleeps), centralized Home Assistant MQTT autodiscovery, automated daily rotating off-device SQLite backups, and seamless offline fallback whenever unreachable.

---

## Visual Tour

*All screenshots captured at 1080x1920 portrait resolution on physical Tonal V1 hardware, highlighting multi-user personal accent themes.*

| **Live Workout Stage** *(Electric Lime)* | **Movement Catalog & Exercises** *(Vibrant Violet)* |
|:---:|:---:|
| <img src="docs/screenshots/kiosk_live.png" alt="Live Workout Stage" width="420" /> | <img src="docs/screenshots/kiosk_exercise_library.png" alt="Exercise Catalog" width="420" /> |
| *Real-time 30Hz load dial, symmetrical cable travel pucks, VBT velocity meter, rep counter, rest countdown, and quick weight steppers.* | *50+ built-in movements, target muscle groups, required accessories (Handles, Bar, Rope), and arm position presets.* |

| **Arm Alignment & Sensor Sync** *(Neon Cyan)* | **Form Demo & Biomechanics** *(Hot Coral)* |
|:---:|:---:|
| <img src="docs/screenshots/kiosk_arm_guide.png" alt="Arm Alignment Guide" width="420" /> | <img src="docs/screenshots/kiosk_form_demo.png" alt="Form Demo Preview" width="420" /> |
| *Live arm height, rotation, and angle position indicators matching the target exercise configuration.* | *Picture-in-Picture (PiP) animated form loop demonstrating proper lifting technique and primary muscle activation.* |

Optional [exercise video packs](docs/EXERCISE_VIDEO_IMPORT.md) can be imported from Settings → Exercises for offline demonstrations.

| **AI Voice Coach & MCP Agent** *(Solar Amber)* | **Swocial Network & Feed** *(Emerald)* |
|:---:|:---:|
| <img src="docs/screenshots/kiosk_ai_coach.png" alt="AI Voice Coach & MCP Dialog" width="420" /> | <img src="docs/screenshots/kiosk_friends_feed.png" alt="Swocial Feed" width="420" /> |
| *Bring-Your-Own-Key AI Voice Coach (OpenAI, Anthropic, Gemini, Ollama) and live MCP server integration for autonomous workout programming.* | *Peer-to-peer fitness network: tap "Swocial" in the header or phone companion to share your Swocial QR code, celebrate friend PRs, send reactions (`💪`, `🔥`, `🏆`), and 1-tap import routines.* |

---

## Pre-Built Releases & Distribution

Because Tonal V1 is a **single, standardized, fixed hardware platform** (MediaTek MT8163/MT8173, portrait 1080x1920, Android 6.0 Marshmallow with Magisk root), pre-built binaries are distributed directly — **no Android build tools or complex toolchains required**:

### 1. Pre-Built Android Kiosk APK (100% Standalone Default)
Download the latest `swonal-kiosk.apk` from [GitHub Releases](https://github.com/brombomb/swonal-ui/releases) and install via Wi-Fi ADB (or deploy all-in-one with `./scripts/install-device.sh --target <TONAL_IP>:5555`):

```bash
adb connect <TONAL_IP>:5555
adb install -r swonal-kiosk.apk
```

**Downgrading the kiosk:** Android refuses an older version unless the install allows a downgrade, and older builds can't safely start in the same boot as a pending Restart or Shut Down. So:
1. Fully reboot Tonal (or power-cycle it with the switch on the back), and don't tap Restart or Shut Down after that reboot.
2. Install the older APK with the downgrade flag, either `adb install -r -d /path/to/older-swonal-kiosk.apk` or `./scripts/install-device.sh --allow-downgrade --kiosk-apk /path/to/older-swonal-kiosk.apk`, adding your usual options such as `--target <TONAL_IP>:5555`. The installer doesn't look in the current directory: without `--kiosk-apk` it uses `packages/device-assets/swonal-kiosk.apk` or this checkout's release build. Without `-d` / `--allow-downgrade`, Android refuses the older version.
3. Check that the older version is the one installed: `adb shell dumpsys package com.swonal.kiosk | grep version`. Its `versionName` / `versionCode` must match the older APK. If they don't, the install failed (`adb install` fails outright; the installer only warns and carries on), so the current kiosk is still installed: repeat step 2.
4. Reboot Tonal again.

Why the reboot first: older builds don't read the newer pending-power record, so if they start in the same boot as a Restart or Shut Down that may still be pending, they could release the motor lock that command relies on. A fresh boot has no pending same-boot power command. A reboot only after installing isn't enough, because `scripts/install-device.sh` launches the kiosk at its last step (it has no option to skip that), and the kiosk can also start as the home app as soon as it is installed.

Everything works locally on the Tonal tablet with zero external server required — on-device SQLite DB (146 core exercises plus imported movements + SVG diagrams), native Routine Builder, Spotify Keymaster PKCE speaker pairing, offline/BYOK AI Voice Coach, Home Assistant webhooks, Nostr Swocial, and the embedded `:53013` Companion Web UI (`http://<TONAL_IP>:53013/companion`).

**Incremental In-App Delta Updates:** After initial installation, Swonal Kiosk checks GitHub Releases and downloads compact `BSDIFF40` binary delta patches (`swonal-kiosk-delta-from-<prevTag>.bsdiff`) when upgrading from the previous release, reconstructing the exact signed `arm64-v8a` APK locally in bounded memory and verifying SHA-256 against `swonal-kiosk-checksums.json` before root installation. If no matching delta is available or verification fails, the updater automatically falls back to downloading the full APK.

### 2. Optional Pre-Built Sync Server Container (Power Users)
Run `server-app` optionally on your home server, NAS, or VPS if you want **24/7 always-on MCP workout queuing** (delivering routines even when the Tonal was asleep), centralized Home Assistant MQTT discovery, multi-device web access, and daily rotating SQLite backups.

> 📖 **Full Server-Only Docker Guide:** See [`docs/SERVER_DOCKER_SETUP.md`](docs/SERVER_DOCKER_SETUP.md) for [`docker-compose.server.yml`](docker-compose.server.yml), Tonal Kiosk pairing, and MCP client setup (Claude Desktop / Cursor).

```bash
# Set SWONAL_AUTH_PASSCODE and SWONAL_API_TOKEN in .env first.
docker compose -f docker-compose.server.yml up -d
```

Or export `SWONAL_AUTH_PASSCODE` and `SWONAL_API_TOKEN` in your shell and run directly with `docker run`:

```bash
docker run -d \
  -e SWONAL_AUTH_PASSCODE -e SWONAL_API_TOKEN \
  --name swonal-server \
  --restart unless-stopped \
  -p 3000:3000 \
  -v swonal-data:/data \
  ghcr.io/brombomb/swonal-ui:latest
```

Before pairing, put the server behind an HTTPS reverse proxy that supports WebSocket upgrades and forwards the client IP, or use an encrypted tunnel. Enter the protected URL (for example, `https://swonal.example.com`) and the matching API token under **Settings → Application Settings → Admin & System → Cloud & Home Server Sync** on your Tonal (paired tablets sync idempotently via `/api/sync/*` and `/ws/sync`). Fresh Docker Sync Hub containers boot with only the built-in exercise catalog (no default demo profiles that could overwrite your Tonal's real users), serve a responsive Desktop and Mobile web workspace, and show live Tonal connection status in the header **Sync Hub** indicator. Automated builds and releases are produced continuously by [.github/workflows/release.yml](.github/workflows/release.yml) whenever a release tag is pushed.

### Standalone (Serverless) vs. Optional Sync Server

| Capability | Standalone (Serverless — Default) | + Optional Home / Cloud Server (`server-app`) |
| --- | --- | --- |
| **Hardware Needed** | Just the rooted Tonal V1 tablet (zero external server) | Tonal V1 + any always-on Docker host, NAS, Raspberry Pi, or VPS |
| **Workouts, PRs & Analytics** | 100% local on-device SQLite (`BundledSQLiteDriver`, 146 core exercises plus imported movements + 9 SVGs, full offline resilience) | Same on-device SQLite + bidirectional background sync (`/api/sync/*`, `/ws/sync`) |
| **Motor Control & Safety** | Direct local loopback (`127.0.0.1:8765`, `<5ms` `WEIGHT OFF` & dead-man's switch) | Identical local `<5ms` safety on Tonal (server never sits in the safety loop) |
| **Wearable Heart Rate & Wear OS** | Native BLE `0x180D` (chest straps, Pixel Watch, Apple Watch broadcasters) + dedicated **Pixel Watch 5 Wear OS Companion & Google Health Connect bridge** (`packages/wear-companion`, LAN `_swonal._tcp.` auto-discovery, live BPM/5-zone HUD, workout tracking, emergency `WEIGHT OFF` — [docs/HEART_RATE_WEARABLES.md](docs/HEART_RATE_WEARABLES.md)) | Synced per-session HR summaries + live Companion BPM/zone display & `POST /api/heart-rate` ingest |
| **Phone Companion & Web UI** | Served directly from Tonal's embedded `:53013` LAN server (`http://<TONAL_IP>:53013/companion`, `/history`, `/settings`) while Tonal is awake | Always-on web dashboard (`http://<SERVER_IP>:3000`) accessible even when Tonal is asleep, plus live telemetry relay |
| **Themes** | Per-profile theme packs (four built-ins plus your own: colors, a bundled font and a corner style), checked, previewed and loaded through the Companion's Settings → Profiles → Themes; an AI chat can make one for you ([docs/THEMES.md](docs/THEMES.md)) | A household theme library on the server, synced to every kiosk |
| **Routine Builder** | Native Kiosk dialog + embedded `/settings` web UI | Native Kiosk + always-on web UI + remote creation via MCP |
| **AI Voice Coach** | Offline local heuristic coach + direct BYOK (OpenAI, Anthropic, Gemini, Ollama) from the tablet | Same on-device coach + server-side coach endpoint |
| **MCP (Claude / ChatGPT)** | Not always-on (tablet sleeps between workouts) | **24/7 always-on MCP server** (SSE & stdio) — LLMs inspect history/PRs and queue workouts anytime; routines auto-deliver when Tonal wakes |
| **Media Stage & Music** | Native **Media3 ExoPlayer** stage behind pluggable `MediaSource` adapters (**YouTube Music / Video** via Piped/Invidious/`yt-dlp`, **Plex**, **Jellyfin**, **Direct HLS/MP4**), plus Spotify (`librespot`), Plexamp, YTM Desktop & HA speakers | Same on-device playback + server-side provider management |
| **Home Assistant** | Direct outbound LAN/HTTPS webhooks & REST service calls from the tablet | Full centralized **MQTT Discovery** (live sensors/entities) + webhooks |
| **Nostr Swocial** | On-device secp256k1/Schnorr signing & relay feed | Synced friends/profiles + server-side relay access |
| **Backups & Recovery** | Manual JSON/CSV export & restore via embedded `:53013` | **Automated daily rotating SQLite backups** (`VACUUM INTO`, 7-day retention) + 1-tap full restore to a replacement tablet |

---

## Training programs

Tap **Choose a Program** below the trainer profiles. Browse the optional V1 library and start a program directly. Arrange saved routines by week, repeat weeks and resume the next workout for the active lifter. Choose preferred weekdays, move individual workouts, swap exercises and review results for each run. See [Training programs](docs/TRAINING_PROGRAMS.md) for progress rules.

## AI Addons for MCP & Voice

Swonal includes first-class AI extensibility designed for modern LLMs and agentic workflows:

### Model Context Protocol (MCP) Server (Optional Always-On Sync Server)
When running the optional `server-app` sync server, the built-in MCP server exposes live Tonal hardware telemetry, exercise catalogs, and lifter PRs directly to AI tools like **Claude Desktop**, **Cursor**, **Gemini CLI**, or custom Python agents — including **24/7 offline-Tonal queueing** (routines queued via MCP while the Tonal is asleep persist in `AppSetting.pending_queued_workout` and automatically appear on screen when Tonal wakes):

- **Transports**:
  - Streamable HTTP (`2025-03-26`, recommended): `http://<SERVER_IP>:3000/mcp`
  - Legacy HTTP Server-Sent Events (SSE): `http://<SERVER_IP>:3000/mcp/sse`
  - Local Stdio: `node packages/server-app/dist/server/mcp/stdio.js` (set `SWONAL_SERVER_URL` if the running HTTP server isn't on `http://127.0.0.1:${PORT:-3000}` so exercise edits refresh connected clients immediately)
- **Resources**:
  - `swonal://exercises/catalog`: Complete library of movements, mechanics, and recommended arm positions.
  - `swonal://users/{userId}/profile-and-prs`: Lifter strength profiles, estimated 1RMs, and weight unit preferences.
  - `swonal://session/active`: Live in-progress workout session telemetry.
- **Tools**:
  - `create_custom_workout` builds a personalized multi-block routine.
  - `get_coach_script_guide` explains how to write what the spoken coach says during a routine, [with a full example](docs/COACH_SCRIPT_GUIDE.md).
  - `browse_program_library` searches the optional offline Tonal catalog and returns days or sets with matched Swonal exercise IDs.
  - `enroll_library_program` prepares a V1 program for a lifter and returns their next position without starting a session.
  - `create_library_program` [publishes a shared V1 program](docs/SERVER_PROGRAMS.md#create-a-shared-library-program) with new or existing workouts without enrolling a lifter.
  - `create_training_program` [saves ordered weeks](docs/SERVER_PROGRAMS.md) of routine IDs. `list_training_programs` returns the lifter’s plans and progress.
  - `manage_training_program` lets you pause, resume, leave or repeat a run, change training days, skip or add workouts, replace exercises and toggle reminders or favorites.
  - `queue_workout_for_session`: Queue an AI-programmed routine directly onto the Tonal screen (even offline, synced via `/ws/sync` & `/api/sync/pull`).
  - `list_workout_templates`, `archive_workout`, `unarchive_workout`: List saved routines (archived ones hidden unless asked; sort newest, recently done or A-Z) and archive one-off routines once done. Archived routines keep their history, can still be started or queued, and can be restored; the kiosk and web lists have the same Archive/Unarchive buttons and sort choices (REST: `GET /api/templates?archived=exclude|only|include&sort=newest|recent|name`, `POST /api/templates/:id/archive` and `/unarchive`).
  - Routine weights: `list_workout_templates` (with `includeBlocks`), `queue_workout_for_session` and `swonal://users/{userId}/workouts` return every routine block's `targetWeightLb` in pounds, marked `"unit": "LB"`. `get_user_strength_history`'s `unit` is the unit of its `display*` fields only; its `*Lb` fields are pounds. The workout tools read weights in their `unit` argument, and a left-out `unit` means the lifter's own setting (KG for a KG lifter), so send `"unit": "LB"` with blocks you read back.
  - `update_weight`: Set precise target digital weight and training mode.
  - `log_set`: Automatically record completed sets with RPE and volume tracking.

### Real-Time Voice Coach, Offline Vosk STT & On-Device HTTPS (`:53443`)
> 📖 **Full Setup Guide:** See [`docs/HTTPS_AND_VOICE.md`](docs/HTTPS_AND_VOICE.md) for step-by-step instructions on **Offline Kiosk Voice (Vosk)**, enabling **On-Device HTTPS (`:53443`)**, and trusting the local Root CA (`/api/tls/ca.crt`) on iOS/Android for Phone Companion mic support.

**Live camera** in Companion → Lift shows a live movement overlay throughout a workout. Tonal rep events provide rep timing and align the camera’s movement comparisons. The phone processes video locally and can share the annotated preview and rep feedback with a floating panel on the trainer. [Live camera setup](docs/LIVE_REP_ANALYSIS.md).

- **On-Device Offline Voice (Vosk over `AudioRecord`)**: Tap the **Voice** pill beside the **Device Volume** bar on the Tonal screen. Works 100% natively on stock AOSP 6.0 Tonal V1 tablets with zero Google Play Services and no HTTPS required (the English model ships inside the APK; it runs offline). Weight-off phrases act at once; other commands show a button to tap, or the built-in coach's reply names the control to tap, in the coach row; that row shows only after an AI Coach provider other than the built-in local coach, an API key or a base URL is saved (see the guide).
- **Phone Companion Voice over On-Device HTTPS (`:53443`)**: Enable opt-in on-device HTTPS in Kiosk **Settings → Application Settings**, download and trust `http://<TONAL_IP>:53013/api/tls/ca.crt` on your phone, and open `https://<TONAL_IP>:53443/companion` to use AirPods/phone mic voice commands without a reverse proxy:
  - **Weight Deltas & Targets**: *"Add 5 pounds"*, *"Increase weight by ten"*, *"Drop 5 pounds"*, *"Set weight to 50 pounds"* (supports both digits and spoken number words).
  - **Weight Engage / Disengage**: *"Weight off"*, *"Rack weight"* (*"Weight on"* and *"Engage weight"* only get a reply naming the weight button).
  - **Dynamic Training Modes**: *"Switch to chains mode"*, *"Eccentric mode"*, *"Spotter mode"*, *"Burnout mode"*, *"Standard mode"* (where the daemon and the page's server support combined modes, or the daemon already reports a combined mode such as `chains+spotter`, a weight mode, Standard included, keeps Spotter or Burnout on, so tap its button to turn it off; otherwise every mode command works as before, see [HTTPS & voice](docs/HTTPS_AND_VOICE.md)).
  - **Workouts & Exercises**: *"Next exercise"*, *"Previous exercise"*, *"Switch to Barbell Bicep Curl"*, *"Skip rest"*, *"Complete set"*.
  - **Tap to apply**: a weight-off phrase, even inside a longer phrase, sends a weight off as soon as you pause; *"weight on"* is not offered (hold or double-tap the weight button); every other command shows an **Apply** button under Voice Control and changes nothing until you tap it, because the phone may also hear the Tonal's own speech.
- **Live Audio Encouragement & VBT Coaching**: Speaks real-time coaching cues directly into your AirPods on weight engage, rep milestones (first rep, halfway, final 2 reps, target reached), PR celebrations (*"Boom! New personal record!"*), and >=25% velocity drop fatigue alerts.
- **Built-In Offline Coach + BYOK LLM Support**: Works 100% offline out-of-the-box on the Tonal, or connect OpenAI, Anthropic, Google Gemini, or local Ollama directly from the tablet (API keys encrypted at rest with **Android Keystore AES-256-GCM** via `SecretCipher`, and `0600` encrypted storage if using the optional server).

### Experimental Resistance Modes (Explicit Admin Opt-In)
- **Disabled by default** across `tonal-daemon`, Android Kiosk, and the Web Companion / Server App.
- Opting in from **Settings → Admin & System → Experimental Resistance Modes** (on Kiosk) or **`/admin`** (in the Web UI) requires acknowledging an explicit experimental warning before unlocking 7 additional Tonal V1 motor-controller ROM curves (`0x0013` flags `1–3`, `5–8`): **Bell + Eccentric**, **Reverse Chains + Eccentric**, **Chains + Eccentric**, **Quadratic + Eccentric**, **Perturbation**, **Reverse Chains**, and **Eccentric Reduction**.
- All experimental modes are conservatively capped at **0–60% modifier** (default 25%) and remain strictly bounded by the configured maximum resistance limit; disabling the opt-in while disengaged automatically reverts the active mode to `standard` (written to the motor right before the next engage).
- Routines can hold experimental steps when built in the Web Companion a Kiosk serves (opted in). The optional server-app's routine create/update (web and MCP) accepts the six standard modes and the six combined ones (Eccentric, Chains or Smart Flex with Spotter or Burnout, such as `chains+burnout`) but no experimental ones, so its Companion routine builder doesn't offer experimental ones. A routine synced from a Kiosk keeps its experimental steps there, but server-app refuses to save it again until those steps use a mode it accepts. Each server lists the modes its routine create/update accepts in `GET /api/state` (`routineModes`).

---

## Getting Started

### Prerequisites

1. **Rooted Tonal V1 Tablet**: Running Android 6.0 Marshmallow with Magisk v27+ installed and active.
   - *If your device is not yet rooted, follow the step-by-step guide in [RUNBOOK-Tonal V1 Rooting & On-Device Setup Guide.md](RUNBOOK-Tonal%20V1%20Rooting%20&%20On-Device%20Setup%20Guide.md) using `mtkclient`.*
2. **Wi-Fi Connection**: Connected to your home network (for Phone Companion at `http://<TONAL_IP>:53013/companion`, Nostr relays, Spotify, and ADB install).
3. **Host Tools**: Android platform-tools (`adb`) for Standalone installation; `docker` or Node.js 22+ only needed if running the optional Sync Server or building from source.

---

### Step 1: Automated On-Device Installation (One Command — Standalone Default)

Swonal Kiosk runs **100% standalone** directly on the Tonal tablet with zero separate server required. Run [`scripts/install-device.sh`](scripts/install-device.sh) over Wi-Fi ADB:

```bash
./scripts/install-device.sh \
  --target <TONAL_IP>:5555 \
  --allow-debug
```

*(Optionally pass `--server-url https://swonal.example.com` if you also run the optional Home Sync Server below, or pair it anytime from the Kiosk UI under **Settings → Application Settings → Admin & System → Cloud & Home Server Sync**.)*

#### What the Automated Installer Configures:
- **Native Fullscreen Kiosk (`:53013` Embedded LAN Server)**: Deploys Swonal Kiosk with on-device SQLite persistence, built-in Web SPA (`http://<TONAL_IP>:53013/companion`), Nostr Swocial, QR-code Spotify Keymaster PKCE pairing, and 100% native Android screens for Workout, History, Settings, Admin, and Routine Builder (zero embedded browser overhead).
- **Hardware Motor Bridge**: Configures the high-speed background service (`:8765`) that controls motor resistance and streams real-time 30Hz cable telemetry.
- **Daemon Ships Inside the APK**: Every kiosk build bundles the matching `tonal-daemon` (`assets/daemon`). At boot, if no daemon is installed, or the one the kiosk itself installed differs from the bundled one, the kiosk deploys it (root; config is never overwritten; a daemon installed by `install-device.sh`, or by an update on a Tonal where the kiosk never deployed one, is left alone while the kiosk's marker `/data/swonal/.daemon-bundle.sha256` doesn't exist; where it exists, the next boot that can deploy (Termux Python and its packages present) after an APK with a different bundle goes in puts the APK's bundled daemon back, and each release bumps the daemon's version, so its bundle differs). Only when **Take over motor on boot** is on does it install the daemon's Magisk boot script and start the daemon; with it off, stock Tonal keeps the motor. It skips the deploy, and logs why, if Termux Python or its packages are missing; run the installer once for those.
- **Stock Tonal UI Fallback**: *Switch to Stock Tonal UI* still works when the daemon isn't running: the kiosk re-enables the stock motor service and app with root.
- **Persistent Wireless ADB**: Keeps wireless access active across reboots so you can manage and update your Tonal without cables (kiosk setting **Keep Wi-Fi ADB enabled on boot**; see [SECURITY.md](SECURITY.md#kiosk-boot-hook-wi-fi-adb--motor-handoff)).
- **Automatic Storage Maintenance**: Cleans temporary installation files, caches, and logs automatically so your Tonal never runs low on disk space.
- **Fast Incremental Updates (`--sync`)**: Pushes only changed files in seconds when deploying updates:
  ```bash
  ./scripts/install-device.sh --target <TONAL_IP>:5555 --sync
  ```

---

### Step 2 (Optional Power Users): Deploy `server-app` Home / Cloud Sync Server

Only needed if you want **24/7 always-on MCP agent access**, centralized Home Assistant MQTT autodiscovery, automated daily rotating SQLite backups, or multi-device sync. See [`docs/SERVER_DOCKER_SETUP.md`](docs/SERVER_DOCKER_SETUP.md) for the complete walkthrough.

#### Option A: Server-Only Docker Compose (Recommended)

```bash
git clone https://github.com/brombomb/swonal-ui.git
cd swonal-ui

# Keep an existing .env. Set SWONAL_AUTH_PASSCODE for the dashboard and
# SWONAL_API_TOKEN for remote kiosk sync and MCP before starting.
test -e .env || cp .env.example .env

# Pull pre-built image and launch server-app only (no mock daemon) with persistent /data volume
docker compose -f docker-compose.server.yml up -d
```

To build locally from source instead of pulling `ghcr.io/brombomb/swonal-ui:latest`, uncomment the `build:` block in `docker-compose.server.yml` (or use `docker compose up -d --build server-app` with `docker-compose.yml`). Building from source needs Docker Compose v2.17+ (it passes `packages/catalog` as a second build context); with plain Docker (BuildKit), from the repo root: `docker build --build-context catalog=packages/catalog packages/server-app`.

#### Option B: Bare-Metal Node.js

```bash
cd packages/server-app
npm install
test -e .env || cp ../../.env.example .env
# Set SWONAL_AUTH_PASSCODE and SWONAL_API_TOKEN in .env before starting.
npx prisma db push
npx tsx prisma/seed.ts
npm run build
npm start
```

Use an HTTPS reverse proxy with WebSocket support and client IP forwarding, or an encrypted tunnel, before sending credentials. Verify the dashboard at the protected URL (for example, `https://swonal.example.com`), then enter that URL and the server’s `SWONAL_API_TOKEN` under **Settings → Application Settings → Admin & System → Cloud & Home Server Sync** on your Tonal. Once paired, `server-app` automatically syncs sessions, PRs, routines, and MCP queued workouts (`/api/sync/*` and `/ws/sync`), while Tonal seamlessly continues offline if your server reboots.

---

### Step 3: Everyday Use

Once installed, Swonal Kiosk automatically boots on the Tonal wall display:

- **Switching Between Swonal & Stock Tonal**: Tap the gear icon at the top right of the screen and choose **"Stock Tonal UI"**. A floating button allows you to return to Swonal at any time without rebooting. If you prefer Swonal-only operation, toggle **Disable Stock Tonal (System)** under **Settings → Application Settings → Admin & System → Boot & Motor Handoff** to disable the stock Tonal packages and the stock motor service (`pm disable`) persistently across reboots and hide the Quick Preferences shortcut. Setting it back to **Enabled** re-enables the stock Tonal apps and launcher. If the Swonal daemon is installed (or root can't check), the stock motor service (`com.riptlabs.mcb.service`) stays disabled so the daemon keeps the motor and its supervisor (`supervise-daemon.sh`, which does not restart the daemon while that service is enabled) keeps restarting it; choosing **"Stock Tonal UI"** enables it, through the daemon, when Stock Tonal takes the motor (if the daemon isn't running, turn the Tonal off and on first so it starts again). When the kiosk confirms no daemon is installed, the motor service is re-enabled too. The daemon's boot scripts may disable Stock Tonal again at the next boot.
- **Screen Brightness**: Drag the **Brightness** slider (5%–100%) in the top-right gear popup or under **Settings → Application Settings → Admin & System → Display & Screen Sleep** to adjust screen brightness live and persist it system-wide.
- **Phone Companion & Swocial**: Open `http://<TONAL_IP>:53013/companion` on your smartphone (or scan the on-screen **Companion QR** modal) to queue exercises, adjust weight, build routines, view friends' workouts, and share routines directly over local Wi-Fi.
- **Hardware Safety**: Pressing **WEIGHT OFF** immediately cuts cable tension locally (`<5ms`). Weights also automatically disengage when switching workouts/exercises, when the kiosk app disconnects (or the `tonal-daemon` watchdog triggers — while remote `/companion` phone disconnects leave active Kiosk resistance untouched), or after 45 seconds of cable inactivity. Optional `DAEMON_API_TOKEN` authentication protects `:8765` across the LAN.
- **Resistance Modes**: On the Tonal screen, Spotter or Burnout turns on alongside Chains, Eccentric or Smart Flex (tap the lit one again to turn it off) with a `tonal-daemon` from the same release; experimental modes never combine.
- **Remote Screen View**: View and control the Tonal display remotely from your computer using:
  ```bash
  ./scripts/scrcpy.sh
  ```
- **Application Settings**: Tap the gear icon to manage lifters and their saved workout programs, customize AI voice coach settings (BYOK & MCP server), check for in-app OTA updates (which update both the Kiosk APK and the local `tonal-daemon` motor service together; nothing from a release runs unless its APK first passes three checks: the same package name as the installed kiosk, the same signing certificates, and a versionCode no lower than the installed one (`pm install` can still refuse it; the kiosk then puts the previous daemon back when it can, and otherwise stops, keeps every tree, and refuses further updates until it restarts: see [Recovering tonal-daemon after a failed update](#recovering-tonal-daemon-after-a-failed-update)). If the install's result is lost, `pm install` doesn't answer within 10 minutes, it ends with anything but its own failure report (exit 1 with `Failure [...]`; e.g. its client was killed, while Android may still be installing), or it fails while Android can't say which APK is installed, the kiosk keeps checking for about 3 more minutes. A new APK showing up means it went in. The previous daemon is put back only after 60 s of checks that all find `pm install` and `dex2oat` gone and the old APK still in place (a check that can't read the installed APK starts the 60 s over). If neither happens, the kiosk keeps the new daemon, keeps the motor locked until the Tonal restarts, and asks for a restart. If the old APK is still there after that restart and you install the update again, that retry's swap replaces the kept backup with the first attempt's daemon. To keep the original as a rollback point, copy `/data/swonal/packages/tonal-daemon.bak` and `/data/adb/98-swonal-daemon.sh.bak` aside before that restart (or, if you already restarted, before retrying). If there is `/data/adb/98-swonal-daemon.sh.created` and no `.sh.bak`, the Tonal had no boot script before that first attempt, so the original state is no boot script. The kiosk records the install before it swaps anything, so a kiosk that comes back from the new APK keeps the motor locked until the new daemon runs. Locked here means the kiosk refuses Weight On throughout and keeps taking the daemon's maintenance lock again: during the update's daemon handoff, at once whenever the daemon (re)connects; while the motor is locked until the Tonal restarts, 1 s after a request that wasn't acknowledged, or 5 s after one that was. A daemon that restarts reloads that lock from `/data/local/swonal-maintenance-lock.json`, where it holds for up to 15 minutes after the kiosk last took it, and not past a reboot unless the daemon can't read the boot ID or the file (then up to 15 minutes after it starts) (a daemon from before that file keeps the lock in memory only, and runs without it after a restart until the kiosk takes it again). The kiosk takes it again at once (restarting the daemon if the install's own relaunch didn't; if it isn't running within 2 minutes, the motor stays locked until the Tonal restarts; if the daemon doesn't acknowledge the lock's release, the kiosk locks the motor again and keeps it locked until the Tonal restarts, but the daemon may already have applied the release, so until the kiosk's lock lands another authorized client could engage; if the new APK only went in after the kiosk had already locked the motor until the Tonal restarts, because it couldn't settle the install, the returning kiosk keeps that lock and doesn't restart the daemon, so restart the Tonal), and one whose update was cut short keeps it locked until the Tonal restarts; a release with a daemon bundle must list the bundle's SHA-256 (`daemonSha256`) in its checksum manifest (`swonal-kiosk-checksums.json`), otherwise the update is refused before the bundle is downloaded (retrying helps only if the manifest's download failed). A self-built or fork release must ship that manifest, as `release.yml` does; a new `tonal-daemon` must pass its start check (`packages/tonal-daemon/check-daemon.sh`: its scripts parse and its Python code imports with the Tonal's Termux Python; the kiosk runs it in a session of its own under one 60 s deadline and stops that whole session before it touches the staged copy again) before it replaces the running one, otherwise the whole update is refused and the running versions are kept (the kiosk already on the Tonal runs the update, so the three APK checks, the required `daemonSha256` and the start check apply to updates started from a kiosk that has them: the first update to a release with them is run by the older kiosk, which has no APK checks or start check, checks `daemonSha256` only if it is listed, and keeps none of the backups below); after an update the previous daemon stays in `/data/swonal/packages/tonal-daemon.bak` and, if the update replaced the boot script, the previous one in `/data/adb/98-swonal-daemon.sh.bak`, for a manual rollback; on a Tonal whose daemon the kiosk's boot deploy installed, the next boot that can deploy after an update whose APK went in deploys the APK's daemon again (each release changes its hash) and replaces `tonal-daemon.bak` with the update's tree (the boot script's backup stays): see the start of [Recovering tonal-daemon after a failed update](#recovering-tonal-daemon-after-a-failed-update)), and configure network preferences.
- **Silent Mode (per lifter)**: **Application Settings → Profiles → Personal Preferences → Silent Mode** keeps the Tonal silent while that lifter is active: the device volume stays at 0 and the volume controls are locked, so beeps, music and the coach's voice make no sound. The safety-cutout alarm still sounds. In Work-In, the Tonal stays silent if any partner has it on. Kiosk-only (not synced); Off by default.
- **Spoken Cues (per lifter)**: **Application Settings → Profiles → Personal Preferences → Spoken Cues** (Off by default, this kiosk only) reads cues aloud in a routine. As the routine and each of its blocks start, it says how they are done (attachments, order, sets or rounds, rest), taken from the routine itself. When an exercise's first set comes up, it reads the routine step's own note, else the exercise's cue. It keeps talking when the weight is turned on; the speaker button on the form demo stops it, or plays it again (also for the exercise shown in Free Lift), and a safety cutout silences it. It uses Android's own speech engine, so it works offline. **Cue Voice** (Built-in, Female or Male) can use more natural voices instead, recorded ahead of time by an optional service on your home server ([packages/cue-voice](packages/cue-voice/README.md)), for every profile that picked one, whoever is logged in. A routine can also carry a full coach script, with setup time before each block ([docs/COACH_SCRIPT.md](docs/COACH_SCRIPT.md)).
- **Setup time and measured sets**: a routine block can have its own **Setup** time (routine builder, Companion or MCP `setupSeconds`), counted down before its first set in place of the rest after the block before, for changing the attachment or moving the arms: a superset can rest 30 seconds between its sets and allow 90 to get to the next one. It has no beeps, and it is shown as SETUP. A rest or setup still running ends as the next set's first rep counts, and nothing beeps while the weight is on. Each set lifted on the machine also saves how long it took and the real break before it, next to the break the routine gave. AI trainers read both through `get_workout_history` (`timing`). Older sets, and sets done off the machine, have none.
- **Workout Screen (per lifter)**: **Application Settings → Profiles → Workout Screen** shows, shrinks or hides the optional cards for the active lifter: form demo video, the "Last time" line, the PR line, form symmetry, velocity (VBT), Up Next (Shown / Compact / Hidden), routine progress (Shown / Compact / Hidden: the block, round, each move's sets and the step while a routine runs; Compact is one line with the whole-workout bar; it is the first thing to give up its space when the screen is full), the AI coach bar, and the audio bar (Shown / Speaker button / Hidden; "Speaker button" puts the DEVICE volume, Voice and Call Agent in a small popup under the top bar, opened while the weight is off). Defaults are the standard screen. WEIGHT OFF, the cable bars, the ±weight buttons, the rest timer (its On/Off is in Personal Preferences), safety banners, Complete & Log Set and the mode buttons have no setting here, the screen never scrolls, and a change made while the weight is on waits until it is off. Saved with the lifter's profile: it syncs to the optional home server (the latest layout change wins, by its own timestamp, so an unrelated profile edit never undoes it; older kiosks and servers leave it alone) and can be edited from the Companion (**Settings → Profiles → Workout Screen**, or `GET`/`PATCH /api/users/:id/screen-prefs` on the server and the kiosk's embedded server). The kiosk applies a change from the phone or a sync the same way: once live telemetry confirms the weight is off, never mid-set.
- **Workout screen layout**: the first row of that card, **Layout: Standard / Flow**, picks the arrangement for everyone on this Tonal (default Standard). Flow has the routine progress on top, the exercise beside the arm setup and attachment, the six modes in one row, the rest of the controls under the dial, and the form demo video in the arm setup's place once the arms read right (tap it to get the arm setup back). It holds the same controls and card settings, and changes once Settings is closed, the weight is off and no set is in progress (or when the app next starts). See [docs/LAYOUTS.md](docs/LAYOUTS.md). Kiosk screen only; the web kiosk keeps the standard arrangement.

#### Recovering tonal-daemon after a failed update

If the kiosk reports that it couldn't put the previous `tonal-daemon` back, or can't tell whether it is in place, it has stopped. It deletes nothing you need to recover: at most the update's own tree, once the previous one is back in place. The kiosk also keeps the motor locked until the Tonal restarts. This applies whenever the previous tree couldn't be put back, or the kiosk can't tell whether it is in place (a swap cut off, for example when root is killed): after a failed swap, a cancelled update, or an install that failed. While `tonal-daemon` is missing and `tonal-daemon.bak` exists, it refuses every update that brings a daemon bundle, and such an update that finds them so also keeps the motor locked until the Tonal restarts. Recover by hand before you try another update. Turn the weight off first, and keep every file listed below until the Tonal works again. Run these as root (`su`) on the Tonal, over `adb shell` or Termux.

**Before anything else, copy aside, and don't restart until you have recovered.** A restart can run the kiosk's boot deploy (see **Daemon Ships Inside the APK**), which can delete `tonal-daemon.bak` and `tonal-daemon.new` and replace `tonal-daemon`, writing a new loopback-only `config.yaml` when `tonal-daemon` has none. With **Take over motor on boot** on, it can also replace the live boot script, `/data/adb/service.d/98-swonal-daemon.sh`, without a backup. Copy `tonal-daemon.bak` (if it exists), every `config.yaml` in `tonal-daemon`, `tonal-daemon.bak` and `tonal-daemon.new`, the live boot script (if it exists), and `/data/adb/98-swonal-daemon.sh.bak` and `/data/adb/98-swonal-daemon.sh.created` (if they exist) to new paths in `/data/swonal` that don't exist yet (not in `/data/adb`, where recovery and the next update reuse these names, and never in Magisk's boot folders such as `/data/adb/service.d`, where Magisk runs every executable file at boot), for example `cp -Rp /data/swonal/packages/tonal-daemon.bak /data/swonal/tonal-daemon.keep`, `cp -p /data/swonal/packages/tonal-daemon.new/config.yaml /data/swonal/config.new.keep`, `cp -p /data/adb/service.d/98-swonal-daemon.sh /data/swonal/98-swonal-daemon.sh.keep` and `cp -p /data/adb/98-swonal-daemon.sh.bak /data/swonal/98-swonal-daemon.sh.bak.keep`. If a kiosk message says to restart (Tap Restart in Settings), copy aside and recover first. The update's failure message says to recover first, and so do Weight On, another update and a failed Restart while the motor is locked for this, until the kiosk app restarts. After that (and whenever a lock until the Tonal restarts may be an update's), Weight On, a failed Restart, the startup notice about an unreadable power record, **Sync Local Daemon** and (while the lock is an update's own) another update say to check that `tonal-daemon` is there before restarting until the kiosk has checked itself; if it finds `tonal-daemon` missing with `tonal-daemon.bak` there, they say to recover first. Don't use **Sync Local Daemon** in Settings until you have recovered either: it runs the boot deploy, which can delete `tonal-daemon.bak`. The kiosk refuses it in those states, while an update runs, while updates wait for a restart, and until the Tonal restarts after an update whose install in that boot hasn't settled (or whose record can't be read). While the kiosk's own daemon deploy at boot may still run, syncs and updates are refused (retry in a minute); a boot deploy whose `su` timed out may still run later, so if you can, wait a few minutes after a slow boot before syncing or updating. If a sync doesn't finish, the kiosk refuses syncs and updates until it restarts and says to check the same way before restarting. The steps below assume the Tonal hasn't restarted since the failure. If it has, the names below may no longer mean what they say: still copy aside as above (copying moves nothing), then, if the kiosk connects to the daemon, leave the files where they are, and otherwise ask (open an issue) before you move anything.
1. **See what is there:**
   ```sh
   ls -ld /data/swonal/packages/tonal-daemon /data/swonal/packages/tonal-daemon.bak /data/swonal/packages/tonal-daemon.new
   ls -l /data/adb/service.d/98-swonal-daemon.sh /data/adb/98-swonal-daemon.sh.bak /data/adb/98-swonal-daemon.sh.created
   ```
   `tonal-daemon.bak` is the previous daemon and `tonal-daemon.new` is the update's. `98-swonal-daemon.sh.bak` is the previous boot script, copied there by the update; if the update was killed during that copy it can be cut short, so Step 3 checks it before using it. `98-swonal-daemon.sh.created` means the update installed a boot script on a Tonal that had none.
2. **Put the previous daemon tree back:**
   - If `tonal-daemon`, `tonal-daemon.bak` and `tonal-daemon.new` all exist, the swap didn't replace anything (it stopped early, for example when root was killed, or undid its moves). `tonal-daemon` is still the previous daemon: leave it. `tonal-daemon.bak` is from an earlier update and may be incomplete. Skip Step 3: the boot script wasn't replaced, and any `98-swonal-daemon.sh.bak` or `.created` is from an earlier update. Go on to Step 4.
   - If `tonal-daemon` and `tonal-daemon.bak` both exist, and `tonal-daemon.new` doesn't (the rollback stopped before moving anything, or a failed swap couldn't move the update's tree aside), move the update's tree aside: `cd /data/swonal/packages && mv tonal-daemon tonal-daemon.failed && mv tonal-daemon.bak tonal-daemon`.
   - If `tonal-daemon` is missing and `tonal-daemon.bak` exists (a rollback stopped halfway, or a failed swap couldn't put the previous tree back): `cd /data/swonal/packages && mv tonal-daemon.bak tonal-daemon`. If `tonal-daemon.new` is there too, leave it where it is.
   - If `tonal-daemon` exists and there is no `tonal-daemon.bak`, leave `tonal-daemon` where it is. Whether to do Step 3 depends on what the kiosk said when the update failed:
     - That putting the previous daemon back failed, or that an update couldn't put the previous `tonal-daemon` back: a rollback put the previous daemon back, but not its boot script. Go on to Step 3.
     - That it can't tell whether the previous `tonal-daemon` is in place: the swap didn't replace the boot script (it stopped early, or undid its moves). Skip Step 3, and leave any `98-swonal-daemon.sh.bak` or `.created` as they are.
     - Anything else (for example "Weight is locked until Tonal restarts", or that the previous `tonal-daemon` needs checking or restoring first), or you don't remember: ask before Step 3.
   - With neither `tonal-daemon` nor `tonal-daemon.bak`, there is no previous daemon to restore. Put the update's tree back with `cd /data/swonal/packages && mv tonal-daemon.new tonal-daemon`, or reinstall with the installer (**Step 1: Automated On-Device Installation**). Then skip Step 3 (don't use its boot-script check here) and ask before Step 4: `tonal-daemon` is now the update's or a reinstalled daemon, and the boot script may not match it.
3. **Put the previous boot script back:**
   - If `/data/adb/service.d/98-swonal-daemon.sh` doesn't exist, there is no boot script to undo: run `rm -f /data/adb/98-swonal-daemon.sh.created` and skip the rest of this step. A `98-swonal-daemon.sh.bak` is then from an earlier update; leave it.
   - If `/data/adb/98-swonal-daemon.sh.bak` exists, first check that it is complete. Install paths copy the daemon's own `start-daemon.sh` as the boot script, so compare the backup with the previous daemon's copy, at `tonal-daemon` after Step 2: `[ -s /data/adb/98-swonal-daemon.sh.bak ] && cmp -s /data/adb/98-swonal-daemon.sh.bak /data/swonal/packages/tonal-daemon/start-daemon.sh && echo complete`. Only if it prints `complete` (the backup isn't empty and is byte for byte the same as that copy, which a copy cut off part-way isn't): `mv /data/adb/98-swonal-daemon.sh.bak /data/adb/service.d/98-swonal-daemon.sh && chmod 0700 /data/adb/service.d/98-swonal-daemon.sh`. If it prints anything else (nothing, or an error), don't restore it: leave the live boot script as it is, ask, and don't restart the Tonal (Step 4) until that is answered. Other differences end up here too: the kiosk's boot deploy with **Take over motor on boot** off updates the daemon but not the boot script, and the installer may not replace the daemon's copy.
   - If instead `/data/adb/98-swonal-daemon.sh.created` exists, there was no boot script before the update. Move the update's out of `service.d` (Magisk runs every executable file there at boot): `mv /data/adb/service.d/98-swonal-daemon.sh /data/adb/98-swonal-daemon.sh.update && rm /data/adb/98-swonal-daemon.sh.created`.
4. **Restart the Tonal**, and check that the kiosk connects to the daemon before you update again. On a Tonal where the kiosk deployed the daemon (`/data/swonal/.daemon-bundle.sha256` exists), this restart or a later one can replace the daemon you restored with the installed APK's bundled one; your copies stay where you put them. Ask before trying to keep a restored daemon there. Once it works, you can delete `tonal-daemon.failed`, `tonal-daemon.new` and `98-swonal-daemon.sh.update`.

---

## Local Development (Without Hardware)

You can run and test the complete ecosystem on any macOS, Linux, or Windows (WSL2) laptop:

```bash
# 1. Start the 30Hz Mock Hardware Simulator
cd packages/tonal-daemon
source .venv/bin/activate
pip install -e .
pytest -v
python3 -m src.main --mock

# 2. In another terminal, start the Server App
cd packages/server-app
npm install
npx prisma db push && npx tsx prisma/seed.ts
npm test
npm run dev

# 3. Verify Android Kiosk (JUnit 5 tests, embedded :53013 server, and release APK)
cd ../android-kiosk
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

---

## Community & Contributing

Join the community on Discord to share setups, workouts, and feedback: **[Join the Swonal Discord](https://discord.gg/hApx3nkryr)**

Contributions are warmly welcomed! See [`CONTRIBUTING.md`](CONTRIBUTING.md) for package structure, safety invariants (Android API 23 & Termux Python 3.8), and PR guidelines, and use [Conventional Commits](https://www.conventionalcommits.org/) (`feat:`, `fix:`, `perf:`) so Release Please automatically bumps versions, updates `CHANGELOG.md`, and builds signed APK releases when merged to `main`.

Run the clean-room local CI script before pushing to verify all three suites and workflow files without touching your local `.env` or `swonal.db`:

```bash
./scripts/ci-local.sh
```

## License

This project is licensed under the [MIT License](LICENSE).  
*Tonal is a registered trademark of Tonal Systems, Inc. This independent open-source project is not affiliated with, sponsored by, or endorsed by Tonal Systems, Inc.*
