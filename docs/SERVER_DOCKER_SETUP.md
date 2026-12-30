# Server-Only Docker Setup Guide (`server-app`)

`swonal-ui` runs **100% standalone** on your rooted Tonal V1 tablet by default. Deploying `server-app` on an always-on home server, NAS, Raspberry Pi, or VPS is **optional**, and gives you:

- **24/7 MCP Agent Endpoints** (`/mcp/sse` and `/mcp`) so AI assistants (Claude Desktop, Cursor, etc.) can inspect your strength history and queue workouts even while the Tonal is asleep.
- **Bidirectional Kiosk Sync** (`/api/sync/*` and `/ws/sync`) for multi-device web access (`https://<YOUR_SWONAL_DOMAIN>`) and live telemetry relay.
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
# Preserve any existing configuration. Edit .env before starting.
test -e .env || cp .env.example .env
# Set SWONAL_AUTH_PASSCODE for web login and a separate, random
# SWONAL_API_TOKEN for remote kiosk sync and MCP.

# Pull the pre-built image and start server-app in the background
docker compose -f docker-compose.server.yml up -d
```

Remote access requires credentials even on a LAN. Without a passcode, a remote client must send the configured `SWONAL_API_TOKEN` as a bearer header. A token alone does not enable web login. Only a trusted direct loopback connection can bypass authentication. Docker port forwarding generally is not loopback inside the container. Use HTTPS and configure reverse proxies to forward the client address. The public health check does not grant data access.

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

Before upgrading, configure credentials as above and pair clients. Set a fresh `SWONAL_API_TOKEN` and `SWONAL_SESSION_SECRET`. Previously generated runtime tokens are no longer accepted because they could have been obtained while the server was unlocked. Re-pair kiosks and MCP clients with the new environment token, or sign in and obtain a new token from Settings if no environment token is configured. Without an explicit session secret, web users sign in again after a restart. Keep the previous image ID and a cold copy of the entire volume, including any separate media or catalog mounts. Stop other writers first. These commands assume the default container name and a single named volume mounted at `/data`. Keep the recovery directory private and outside the volume.

```bash
set -euo pipefail
umask 077
recovery=$(mktemp -d "$HOME/swonal-recovery.XXXXXXXX")
echo "Save this directory: $recovery"
docker inspect --format '{{.Image}}' swonal-server > "$recovery/previous-image"
volume=$(docker inspect --format '{{range .Mounts}}{{if and (eq .Destination "/data") (eq .Type "volume")}}{{.Name}}{{end}}{{end}}' swonal-server)
docker volume inspect "$volume" >/dev/null
echo "$volume" > "$recovery/data-volume"
docker compose -f docker-compose.server.yml stop server-app
docker run --rm --network none --mount "type=volume,src=$volume,dst=/data,readonly" alpine:3.24.2 tar -C /data -cf - . > "$recovery/before.tar"
tar -tf "$recovery/before.tar" | grep -Fx './swonal.db'
docker compose -f docker-compose.server.yml pull
docker compose -f docker-compose.server.yml up -d
```

### Rolling back across the program schema change

The preceding image runs `prisma db push` at startup. Its schema omits the program tables and `WorkoutSession.programClocks`. **Never start its default command on the upgraded volume or force a destructive schema push.** To recover service with the previous version, use the pre-upgrade snapshot on a separate volume. Preserve the upgraded state, including server-only writes, before switching. Keep trainers offline and pause integrations during recovery. In a new shell set `recovery` to the saved directory first.

The saved volume name lets you take the second snapshot even if container replacement removed `swonal-server`. If the volume check fails, stop and verify the Docker context and original volume name. Do not create a replacement volume under that name.

```bash
set -euo pipefail
umask 077
previous=$(cat "$recovery/previous-image")
docker image inspect "$previous" >/dev/null
volume=$(cat "$recovery/data-volume")
docker volume inspect "$volume" >/dev/null
# Stop before allocating another volume if recovery was interrupted.
if docker container inspect swonal-recovery >/dev/null 2>&1 || [ -e "$recovery/recovery-volume" ]; then
    echo "Recovery already attempted; follow the resume instructions below." >&2
    exit 1
fi
docker compose -f docker-compose.server.yml stop server-app
snapshot=$(mktemp "$recovery/after.XXXXXXXX")
docker run --rm --network none --mount "type=volume,src=$volume,dst=/data,readonly" alpine:3.24.2 tar -C /data -cf - . > "$snapshot"
tar -tf "$snapshot" | grep -Fx './swonal.db'
echo "$snapshot" > "$recovery/after-snapshot"
rollback=$(docker volume create)
echo "$rollback" > "$recovery/recovery-volume"
echo "Recovery volume: $rollback"
docker run --rm -i --network none -v "$rollback:/data" alpine:3.24.2 tar -C /data -xpf - < "$recovery/before.tar"
docker run -d --name swonal-recovery --network none -v "$rollback:/data" "$previous"
```

If recovery was interrupted, identify the recorded volume and compare it with the container mount, if the container exists:

```bash
if [ -f "$recovery/recovery-volume" ]; then
    docker volume inspect "$(cat "$recovery/recovery-volume")"
fi
if docker container inspect swonal-recovery >/dev/null 2>&1; then
    docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data"}}{{.Name}}{{end}}{{end}}' swonal-recovery
fi
```

- If the container owns the expected, fully restored volume, start it with `docker start swonal-recovery` if stopped, then continue with the checks below.
- Otherwise, retain the recovery volumes. Stop and remove only `swonal-recovery` if it exists. If the marker exists, archive it under a unique name before rerunning the rollback block (including when container creation failed):

  ```bash
  mv "$recovery/recovery-volume" "$(mktemp "$recovery/recovery-volume.retained.XXXXXXXX")"
  ```

Keep both copies until verification is complete. Never use the original upgraded volume for this procedure.

Wait up to 60 seconds for the server's health endpoint from inside the isolated container. A timeout exits with a failure status. Inspect the container logs before retrying this check.

```bash
docker exec swonal-recovery node -e '
const timeout = setTimeout(() => {
  console.error("Recovery server health check timed out");
  process.exit(1);
}, 60000);
(async () => {
  for (;;) {
    try {
      const response = await fetch("http://127.0.0.1:3000/api/health", {
        signal: AbortSignal.timeout(2000)
      });
      if (response.ok) {
        console.log(await response.text());
        clearTimeout(timeout);
        return;
      }
    } catch {}
    await new Promise(resolve => setTimeout(resolve, 1000));
  }
})();'
```

Inspect recovered workout records directly using the previous image's Prisma client inside the container. These queries only read the database and require no published ports or network access. Compare the counts, lifter names, dates, exercises, reps and weights with your expected pre-upgrade history.

```bash
docker exec swonal-recovery node -e '
const { PrismaClient } = require("@prisma/client");
const db = new PrismaClient();
const liveSession = { deletedAtMs: null };
const liveSet = { deletedAtMs: null, session: liveSession };
(async () => {
  console.log("Sessions:", await db.workoutSession.count({ where: liveSession }));
  console.log("Sets:", await db.setLog.count({ where: liveSet }));
  const sessions = await db.workoutSession.findMany({
    where: liveSession,
    orderBy: { startedAt: "desc" },
    take: 20,
    select: {
      id: true, startedAt: true, completedAt: true,
      user: { select: { name: true } },
      setLogs: { where: { deletedAtMs: null }, select: {
        setNumber: true, repsCompleted: true, weightLb: true,
        exercise: { select: { name: true } }
      } }
    }
  });
  console.log(JSON.stringify(sessions, null, 2));
})().catch(error => { console.error(error); process.exitCode = 1; })
  .finally(() => db.$disconnect());'
```

The query displays the latest 20 live sessions and excludes deleted sets, matching the history view. Replace `take: 20` with a larger limit or add an `id` condition alongside `deletedAtMs: null` to verify additional records. Treat the output as private workout data.

For inspection of **post-upgrade** workouts with the immediately preceding image, restore the verified post-upgrade archive into another fresh volume. The saved paths also work when resuming from a new shell. For snapshots created before the `after-snapshot` marker was introduced, set `snapshot` manually to the complete, verified `after.*` archive. On that disposable copy only, start Node directly, leaving the additive tables and nullable column in place:

```bash
set -euo pipefail
previous=$(cat "$recovery/previous-image")
if [ -f "$recovery/after-snapshot" ]; then
    snapshot=$(cat "$recovery/after-snapshot")
else
    : "${snapshot:?Set snapshot to the verified post-upgrade archive}"
fi
if docker container inspect swonal-inspect >/dev/null 2>&1; then
    echo "Inspection container already exists; verify it before creating another." >&2
    exit 1
fi
docker image inspect "$previous" >/dev/null
tar -tf "$snapshot" | grep -Fx './swonal.db'
inspect_volume=$(docker volume create)
echo "Inspection volume: $inspect_volume"
docker run --rm -i --network none -v "$inspect_volume:/data" alpine:3.24.2 tar -C /data -xpf - < "$snapshot"
docker run -d --name swonal-inspect --network none -v "$inspect_volume:/data" "$previous" node dist/server/index.js
```

Repeat the health and record checks with `swonal-inspect` as the container name. Never connect this copy to trainers or promote it to primary storage.

Verify the old records locally. Use recovery mode for inspection only. The previous version cannot display new programs. It operates on a separate timeline and writes will not merge automatically. To regain the post-upgrade records, stop `swonal-recovery`, start a compatible fixed image with the original Compose volume and verify the plans, preferences and session history before resuming sync. If there is no pre-upgrade snapshot, keep the upgraded data and recover with a compatible version.

### Data Persistence & Backups

The `swonal-data` volume is mounted at `/data` inside the container and stores:

- `/data/swonal.db` — SQLite database (auto-migrated and seeded on first boot)
- `/data/backups/` — Automated daily rotating SQLite backups (`SWONAL_BACKUP_DIR`)
- `/data/media/` — Optional self-hosted exercise form media (`MEDIA_DIR`)

If you prefer a host directory instead of a Docker named volume, replace `swonal-data:/data` in `docker-compose.server.yml` with a bind mount such as `./swonal-data:/data`.

### Sync and Backup Warnings

The dashboard shows a banner on the companion and settings pages when data is at risk: the Tonal saved a workout that has not arrived for 2 hours, its sync has been refused or failing for 2 hours, or the newest backup is over 48 hours old or missing. A Tonal that is switched off with nothing left to send raises nothing. Signed-in callers get the same list, with the last sync and backup times, from `GET /api/health`.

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

Use HTTPS or an encrypted tunnel for kiosk pairing and MCP, including on a private LAN. The examples assume an HTTPS reverse proxy that also forwards WebSocket connections.

1. On the Tonal wall display, open **Application Settings → Cloud & Home Server Sync** *(also accessible via **Menu → Standalone & Home Server Sync**)*.
2. Switch the mode from **Standalone (Offline-First)** to **Home / Cloud Server Sync**.
3. Enter your server URL:
   ```text
   https://<YOUR_SWONAL_DOMAIN>
   ```
4. Enter the matching `SWONAL_API_TOKEN` from `.env` as the **API Token** in the Kiosk sync settings.
5. Save and trigger a sync. Your Kiosk will now sync lifters, routines, completed sessions, PRs, and queued MCP workouts over `/api/sync/*` and `/ws/sync` — and seamlessly continue offline if the server is temporarily unavailable.

---

## 3. Attach MCP Clients (Claude Desktop, Cursor, etc.)

`server-app` exposes two built-in HTTP MCP endpoints:

- **Streamable HTTP endpoint (2025-03-26 spec, recommended):** `https://<YOUR_SWONAL_DOMAIN>/mcp`
- **Legacy SSE endpoint (2024-11-05 spec):** `https://<YOUR_SWONAL_DOMAIN>/mcp/sse`

Workouts queued via `queue_workout_for_session` while your Tonal is asleep are stored on the server and automatically pushed to the Kiosk the next time it wakes.

### Cursor (`~/.cursor/mcp.json` or `.cursor/mcp.json`)

For network access, pass the token in an HTTP header:

```json
{
  "mcpServers": {
    "swonal": {
      "url": "https://<YOUR_SWONAL_DOMAIN>/mcp",
      "headers": {
        "Authorization": "Bearer <YOUR_SWONAL_API_TOKEN>"
      }
    }
  }
}
```

### Claude Desktop (`claude_desktop_config.json`)

Use `mcp-remote` via `npx` to pass the bearer header over HTTPS.

```json
{
  "mcpServers": {
    "swonal": {
      "command": "npx",
      "args": [
        "-y",
        "mcp-remote",
        "https://<YOUR_SWONAL_DOMAIN>/mcp",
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
| `SWONAL_API_TOKEN` | *(empty)* | Bearer token (`Authorization: Bearer <token>`) for Kiosk Sync and MCP clients even without a web passcode. |
| `SWONAL_SESSION_SECRET` | *(empty)* | Secret used to sign browser session cookies (recommended when `SWONAL_AUTH_PASSCODE` is set). |
| `MQTT_BROKER_URL` | *(empty)* | Home Assistant MQTT broker URL (e.g. `mqtt://192.168.1.50:1883`) for auto-discovery sensors. |
| `MQTT_TOPIC_PREFIX` | `swonal` | Base MQTT topic prefix. |
| `MQTT_USERNAME` / `MQTT_PASSWORD` | *(empty)* | Optional MQTT broker credentials. |
| `HA_WEBHOOK_URL` / `HA_WEBHOOK_TOKEN` | *(empty)* | Optional Home Assistant outbound webhook endpoint and token. |
| `HA_URL` / `HA_TOKEN` | *(empty)* | Optional Home Assistant Core REST API URL and long-lived access token. |
