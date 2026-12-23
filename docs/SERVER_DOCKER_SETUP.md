# Server-Only Docker Setup Guide (`server-app`)

`swonal-ui` runs **100% standalone** on your rooted Tonal V1 tablet by default. Deploying `server-app` on an always-on home server, NAS, Raspberry Pi, or VPS is **optional**, and gives you:

- **24/7 MCP Agent Endpoints** (`/mcp/sse` and `/mcp`) so AI assistants (Claude Desktop, Cursor, etc.) can inspect your strength history and queue workouts even while the Tonal is asleep.
- **Bidirectional Kiosk Sync** (`/api/sync/*` and `/ws/sync`) for multi-device web access (`http://<SERVER_IP>:3000`) and live telemetry relay.
- **Persistent SQLite Storage + Automatic Rotating Backups** in `/data/backups`.
- **Centralized Home Assistant MQTT Auto-Discovery** and webhooks.

> **Hardware safety note:** `docker-compose.server.yml` runs **only `server-app`** with zero `tonal-daemon` or motor hardware dependencies. Motor control and `<5ms` emergency `WEIGHT OFF` always remain local on the Tonal V1 tablet, and the Kiosk continues working offline if this server restarts or goes unreachable.

## Web UI Preview (`SWONAL_SERVER_MODE=sync-hub`)

The Docker image runs in **`sync-hub` mode** by default (`SWONAL_SERVER_MODE=sync-hub`), presenting a focused, always-on **Sync & MCP Hub** on port `3000` with **no local motor/kiosk controls**:

- **Sync & MCP Hub (`/`)** — Always-available synced **History & PRs**, per-user **Workouts / Routines** (with Queue for Kiosk), and **Swocial** feed, even while the Tonal is turned off.
- **History & PRs (`/history`)** — Full-width progression analytics, personal records, and session history per lifter.
- **Server Settings (`/settings`)** — Synced household profiles & routines, Swocial friends, **MCP Server** endpoints/snippets, Network/HA event bus, and Security/Backups (kiosk-only controls like live weight, music, calibration, and AI Voice Coach are hidden).

| Sync & MCP Hub (`/`) | History & PRs (`/history`) | Server Settings (`/settings`) |
| :---: | :---: | :---: |
| <img src="screenshots/server_docker_companion.png" alt="Swonal Sync & MCP Hub Web UI" width="220" /> | <img src="screenshots/server_docker_history.png" alt="Swonal Server History & PRs Web UI" width="360" /> | <img src="screenshots/server_docker_settings.png" alt="Swonal Server Settings Web UI" width="360" /> |

---

## 1. Start the Server with Docker Compose

From the repository root (or any folder containing [`docker-compose.server.yml`](../docker-compose.server.yml)):

```bash
# Optional: copy .env.example to .env if you want to set a passcode, API token, or MQTT broker
cp .env.example .env

# Pull the pre-built image and start server-app in the background
docker compose -f docker-compose.server.yml up -d
```

Verify the container is healthy and responding:

```bash
docker compose -f docker-compose.server.yml ps
curl -s http://localhost:3000/api/health
```

You should see a JSON response with `"status":"ok"` (it is normal for `"daemonConnected":false` in server-only mode — your Tonal Kiosk connects to the server over `/ws/sync`).

### Published Container Images & Architectures

Multi-architecture images (`linux/amd64` and `linux/arm64` for x86 servers, Raspberry Pi, Apple Silicon, and ARM NAS hosts) are automatically built and published to GitHub Container Registry (GHCR) by [`.github/workflows/release.yml`](../.github/workflows/release.yml):

| Tag | Description |
| --- | --- |
| `ghcr.io/brombomb/swonal-ui:latest` | Newest stable release (or updated explicitly via manual `workflow_dispatch` with `publish_latest=true`) |
| `ghcr.io/brombomb/swonal-ui:X.Y.Z` | Pinned semantic version (e.g. `2.20.0`) |
| `ghcr.io/brombomb/swonal-ui:X.Y` / `:X` | Rolling minor / major version tags |
| `ghcr.io/brombomb/swonal-ui:sha-<commit>` | Immutable commit-SHA tag |

### Updating the Container

```bash
docker compose -f docker-compose.server.yml pull
docker compose -f docker-compose.server.yml up -d
```

### Data Persistence & Backups

The `swonal-data` volume is mounted at `/data` inside the container and stores:

- `/data/swonal.db` — SQLite database (auto-migrated and seeded on first boot)
- `/data/backups/` — Automated daily rotating SQLite backups (`SWONAL_BACKUP_DIR`)
- `/data/media/` — Optional self-hosted exercise form media (`MEDIA_DIR`)

If you prefer a host directory instead of a Docker named volume, replace `swonal-data:/data` in `docker-compose.server.yml` with a bind mount such as `./swonal-data:/data`.

### Migrating / Restoring a Backup from the Android Kiosk APK

> **Important (SQLite schema difference):** Do **not** replace `/data/swonal.db` directly with a `swonal-backup.db` downloaded from the Android APK (`:53013`). The Android APK stores data in `snake_case` tables (`users`, `workout_sessions`, `set_logs`, etc.), whereas `server-app` uses Prisma `PascalCase` tables (`User`, `WorkoutSession`, `SetLog`, etc.), so dropping an APK `.db` file into `/data/swonal.db` causes `prisma db push` on startup to abort with a data-loss warning.

Instead, merge portable workout data into a running `server-app` instance using either built-in admin restore endpoint. Both endpoints upsert the 7 portable workout collections (`users`, `exercises`, `templates`, `sessions`, `setLogs`, `personalRecords`, and `friends`), skip prepared/unadmitted kiosk sessions, and intentionally leave out integration credentials and server configuration (`music_integrations`, Nostr private keys, `.env`, and runtime settings). For full server disaster recovery (including integration tokens and settings), back up and restore the entire `/data` volume directly.

> **Transport security:** When `SWONAL_AUTH_PASSCODE` / `SWONAL_API_TOKEN` is enabled, include `-H "Authorization: Bearer <YOUR_SWONAL_API_TOKEN>"` only over **HTTPS** (`https://<YOUR_SWONAL_DOMAIN>`), loopback (`http://127.0.0.1:3000`), or an encrypted tunnel (WireGuard / Tailscale / SSH) so the bearer token is never sent in cleartext.

1. **Recommended — Portable JSON Restore Bundle (`POST /api/admin/restore/json`, up to 10 MB):**
   ```bash
   # Export swonal-restore-bundle.json from the Android Kiosk (:53013 on local LAN)
   curl -fsSL http://<TONAL_IP>:53013/api/admin/restore/json -o swonal-restore-bundle.json

   # Upsert portable workout data into server-app (use https:// when sending a bearer token remotely)
   curl -fsSL -X POST https://<YOUR_SWONAL_DOMAIN>/api/admin/restore/json \
     -H "Authorization: Bearer <YOUR_SWONAL_API_TOKEN>" \
     -H "Content-Type: application/json" \
     --data-binary @swonal-restore-bundle.json
   ```
   `server-app` also exposes `GET /api/admin/restore/json` to export a matching `swonal-restore-bundle.json` (which can be restored back to an Android Kiosk via `POST http://<TONAL_IP>:53013/api/admin/restore/json`). Bundles larger than 10 MiB are rejected with HTTP `413` so exports stay restorable; use the SQLite backup import below (up to 50 MiB) or full `/data/swonal.db` volume backup/restore if the SQLite database also exceeds 50 MiB.

2. **Direct SQLite Backup Import (`POST /api/admin/restore/db`, up to 50 MB):**
   If you already have an Android APK `swonal-backup.db` (from `GET /api/admin/backup`) or a Prisma `swonal-backup-*.db` snapshot (from `GET /api/admin/backup/db`), upload it directly to `server-app` to auto-detect the schema and merge the 7 portable workout collections into Prisma:
   ```bash
   curl -fsSL -X POST https://<YOUR_SWONAL_DOMAIN>/api/admin/restore/db \
     -H "Authorization: Bearer <YOUR_SWONAL_API_TOKEN>" \
     -H "Content-Type: application/octet-stream" \
     --data-binary @swonal-backup.db
   ```

### Building from Local Source (Optional)

By default, `docker-compose.server.yml` pulls `ghcr.io/brombomb/swonal-ui:latest`. To build locally from a git checkout instead, comment out `image:` and uncomment the `build:` block in `docker-compose.server.yml` (requires Docker Compose v2.17+ for `additional_contexts`), then run:

```bash
docker compose -f docker-compose.server.yml up -d --build
```

---

## 2. Pair the Tonal Kiosk

Once `http://<SERVER_IP>:3000` is reachable on your network:

1. On the Tonal wall display, open **Application Settings → Cloud & Home Server Sync** *(also accessible via **Menu → Standalone & Home Server Sync**)*.
2. Switch the mode from **Standalone (Offline-First)** to **Home / Cloud Server Sync**.
3. Enter your server URL:
   ```text
   http://<SERVER_IP>:3000
   ```
   *(Or your HTTPS reverse-proxy URL if exposing remotely.)*
4. If you configured `SWONAL_AUTH_PASSCODE` and `SWONAL_API_TOKEN` in `.env`, enter the matching **API Token** in the Kiosk sync settings.
5. Save and trigger a sync. Your Kiosk will now sync lifters, routines, completed sessions, PRs, and queued MCP workouts over `/api/sync/*` and `/ws/sync` — and seamlessly continue offline if the server is temporarily unavailable.

---

## 3. Attach MCP Clients (Claude Desktop, Cursor, etc.)

`server-app` exposes two built-in HTTP MCP endpoints:

- **Streamable HTTP endpoint (2025-03-26 spec, recommended):** `http://<SERVER_IP>:3000/mcp`
- **Legacy SSE endpoint (2024-11-05 spec):** `http://<SERVER_IP>:3000/mcp/sse`

Workouts queued via `queue_workout_for_session` while your Tonal is asleep are stored on the server and automatically pushed to the Kiosk the next time it wakes.

### Cursor (`~/.cursor/mcp.json` or `.cursor/mcp.json`)

```json
{
  "mcpServers": {
    "swonal": {
      "url": "http://<SERVER_IP>:3000/mcp"
    }
  }
}
```

If you enabled passcode authentication (`SWONAL_AUTH_PASSCODE` + `SWONAL_API_TOKEN`), pass the token in an HTTP header:

```json
{
  "mcpServers": {
    "swonal": {
      "url": "http://<SERVER_IP>:3000/mcp",
      "headers": {
        "Authorization": "Bearer <YOUR_SWONAL_API_TOKEN>"
      }
    }
  }
}
```

### Claude Desktop (`claude_desktop_config.json`)

Use `mcp-remote` (via `npx`) to bridge Claude Desktop to the server's MCP endpoint (pass `--allow-http` only when connecting over plain `http://` on a trusted private LAN; omit it for `https://` or `localhost`):

```json
{
  "mcpServers": {
    "swonal": {
      "command": "npx",
      "args": [
        "-y",
        "mcp-remote",
        "http://<SERVER_IP>:3000/mcp",
        "--allow-http"
      ]
    }
  }
}
```

If authentication is enabled, pass the bearer header via `mcp-remote` (use `https://` when connecting remotely, or `--allow-http` only on a trusted private LAN / encrypted tunnel):

```json
{
  "mcpServers": {
    "swonal": {
      "command": "npx",
      "args": [
        "-y",
        "mcp-remote",
        "http://<SERVER_IP>:3000/mcp",
        "--allow-http",
        "--header",
        "Authorization: Bearer <YOUR_SWONAL_API_TOKEN>"
      ]
    }
  }
}
```

---

## 4. Optional Environment Variables

Set any of these in a `.env` file next to `docker-compose.server.yml` before running `docker compose -f docker-compose.server.yml up -d`:

| Variable | Default | Purpose |
| --- | --- | --- |
| `SWONAL_PORT` | `3000` | Host port mapped to container port `3000`. |
| `PUBLIC_URL` | *(empty)* | External base URL (e.g. `https://swonal.example.com`) for CORS allowlisting, Companion QR codes, and OAuth callbacks. |
| `SWONAL_AUTH_PASSCODE` | *(empty)* | Locks the web UI, REST API, and MCP endpoints behind a passcode. |
| `SWONAL_API_TOKEN` | *(empty)* | Bearer token (`Authorization: Bearer <token>`) for Kiosk Sync and MCP clients when passcode lock is enabled. |
| `SWONAL_SESSION_SECRET` | *(empty)* | Secret used to sign browser session cookies (recommended when `SWONAL_AUTH_PASSCODE` is set). |
| `MQTT_BROKER_URL` | *(empty)* | Home Assistant MQTT broker URL (e.g. `mqtt://192.168.1.50:1883`) for auto-discovery sensors. |
| `MQTT_TOPIC_PREFIX` | `swonal` | Base MQTT topic prefix. |
| `MQTT_USERNAME` / `MQTT_PASSWORD` | *(empty)* | Optional MQTT broker credentials. |
| `HA_WEBHOOK_URL` / `HA_WEBHOOK_TOKEN` | *(empty)* | Optional Home Assistant outbound webhook endpoint and token. |
| `HA_URL` / `HA_TOKEN` | *(empty)* | Optional Home Assistant Core REST API URL and long-lived access token. |
