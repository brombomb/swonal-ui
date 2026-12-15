"""Supervises on-device librespot (--backend pipe) and relays 44.1kHz S16LE stereo PCM over TCP :41478 to Android AudioTrack."""
from __future__ import annotations

import asyncio
import contextlib
from collections import deque
import errno
import functools
import json
import logging
import os
from pathlib import Path
import subprocess
import time
import urllib.request
from typing import IO, Any, Callable, Optional

from src.log_rotation import interval as log_rotation_interval, max_bytes as log_max_bytes, rename_and_reopen

logger = logging.getLogger("tonal-daemon.librespot")

# The low-memory killer's default weight for a process. supervise-daemon.sh sets the daemon to -800
# so Android's low-memory killer leaves it alone (a daemon killed for memory leaves the motor board
# holding resistance until its restart), and librespot would inherit that. Music playback is not a
# safety function, so librespot goes back to the default and stays killable.
DEFAULT_OOM_SCORE_ADJ = 0


async def _to_thread(fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
    if hasattr(asyncio, "to_thread"):
        return await asyncio.to_thread(fn, *args, **kwargs)
    loop = asyncio.get_running_loop()
    return await loop.run_in_executor(None, functools.partial(fn, *args, **kwargs))


def _reset_oom_score_adj(pid: int, proc_root: str = "/proc") -> None:
    """Give process `pid` the default oom_score_adj (DEFAULT_OOM_SCORE_ADJ) instead of the daemon's.

    Best effort: a process that already exited or is exiting (or a kernel without the file) is logged at debug
    level, any other failure (a denied write) as a warning; neither raises. Older kernels answer EINVAL for a process
    that is exiting: the value written is always valid, so EINVAL means the same as gone.
    """
    path = os.path.join(proc_root, str(pid), "oom_score_adj")
    try:
        with open(path, "w", encoding="ascii") as f:
            f.write(f"{DEFAULT_OOM_SCORE_ADJ}\n")
    except OSError as exc:
        if isinstance(exc, (FileNotFoundError, ProcessLookupError)) or exc.errno == errno.EINVAL:
            logger.debug("Could not reset oom_score_adj of pid %s (gone): %s", pid, exc)
            return
        logger.warning("Could not reset oom_score_adj of pid %s to %s: %s", pid, DEFAULT_OOM_SCORE_ADJ, exc)


class LibrespotBridge:
    """Manages librespot process lifecycle and non-blocking PCM audio relay for Tonal Speakers."""

    def __init__(
        self,
        binary_path: str = "/data/local/bin/librespot",
        cache_dir: str = "/data/local/librespot-cache",
        log_path: str = "/data/local/swonal-librespot.log",
        device_name: str = "Tonal Speakers",
        zeroconf_port: int = 41477,
        pcm_port: int = 41478,
        mock_mode: bool = False,
    ) -> None:
        self.binary_path = binary_path
        self.cache_dir = cache_dir
        self.log_path = log_path
        # librespot's log is rotated once it reaches this size (see _write_log_line).
        self.log_max_bytes = log_max_bytes()
        # After a rotation that failed (a transient filesystem error), the next try waits this long, as daemon.log's
        # checks do; a failure streak is warned about once.
        self.log_rotation_retry_after = log_rotation_interval()
        self._log_rotation_retry_at = 0.0
        self._log_rotation_failing = False
        # A rotation runs in a worker thread (the event loop also sends WEIGHT OFF), which can't be stopped: the
        # pump that started it waits it out even when cancelled, and a new pump opens the log only once it's over.
        self._log_rotation: asyncio.Future | None = None
        # Once the log can't be opened (at the start of a pump, or again after that failed), it is opened
        # again on the first line after this time, not on every line. 0: the first launch opens it at once.
        self._log_reopen_at = 0.0
        self._log_unwritable = False
        self._clock = time.monotonic
        self.device_name = device_name
        self.zeroconf_port = zeroconf_port
        self.pcm_port = pcm_port
        self.mock_mode = mock_mode

        self.process: Optional[asyncio.subprocess.Process] = None
        self.pcm_server: Optional[asyncio.AbstractServer] = None
        self.clients: set[asyncio.StreamWriter] = set()
        self.authenticated_user: Optional[str] = None
        self.last_error: Optional[str] = None
        self.bytes_streamed: int = 0
        self.last_audio_ts: float = 0.0
        self.recent_logs: deque[str] = deque(maxlen=80)

        self._stdout_task: Optional[asyncio.Task] = None
        self._stderr_task: Optional[asyncio.Task] = None
        self._watchdog_task: Optional[asyncio.Task] = None
        self._restart_lock = asyncio.Lock()
        self._stopping = False
        self._auth_event = asyncio.Event()
        self._bound_wlan_ip: Optional[str] = None

    @property
    def credentials_path(self) -> Path:
        return Path(self.cache_dir) / "credentials.json"

    def has_cached_credentials(self) -> bool:
        try:
            return self.credentials_path.exists() and self.credentials_path.stat().st_size > 10
        except OSError:
            return False

    def get_cached_username(self) -> Optional[str]:
        if not self.has_cached_credentials():
            return None
        try:
            data = json.loads(self.credentials_path.read_text(encoding="utf-8"))
            return data.get("username")
        except Exception:
            return None

    @staticmethod
    def detect_wlan_ip() -> Optional[str]:
        try:
            out = subprocess.check_output(
                ["ip", "-4", "addr", "show", "wlan0"],
                stderr=subprocess.DEVNULL,
                timeout=2,
            ).decode("utf-8", errors="ignore")
            for line in out.splitlines():
                line = line.strip()
                if line.startswith("inet "):
                    return line.split()[1].split("/")[0]
        except Exception:
            pass
        return None

    def _configure_multicast_routing(self, wlan_ip: Optional[str]) -> None:
        if self.mock_mode or not wlan_ip:
            return
        try:
            subprocess.run(
                ["ip", "route", "replace", "224.0.0.0/4", "dev", "wlan0", "src", wlan_ip],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=2,
            )
            subprocess.run(
                ["ip", "rule", "del", "to", "224.0.0.0/4", "lookup", "main", "pref", "9000"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=2,
            )
            subprocess.run(
                ["ip", "rule", "add", "to", "224.0.0.0/4", "lookup", "main", "pref", "9000"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=2,
            )
        except Exception as exc:
            logger.debug("Multicast route setup skipped: %s", exc)

    async def start(self) -> None:
        """Start the local TCP PCM relay server and spawn librespot if binary is present."""
        self._stopping = False
        try:
            self.pcm_server = await asyncio.start_server(
                self._handle_pcm_client, host="127.0.0.1", port=self.pcm_port
            )
            logger.info("Librespot PCM audio relay listening on 127.0.0.1:%d", self.pcm_port)
        except Exception as exc:
            logger.warning("Could not bind PCM server on :%d: %s", self.pcm_port, exc)

        if self.mock_mode or not os.path.exists(self.binary_path):
            logger.info(
                "Librespot binary not at %s (mock_mode=%s); running in standby.",
                self.binary_path,
                self.mock_mode,
            )
            return

        await self.restart_process()
        self._watchdog_task = asyncio.create_task(self._watchdog_loop())

    async def stop(self) -> None:
        """Cleanly terminate librespot and close PCM client streams."""
        self._stopping = True
        if self._watchdog_task:
            self._watchdog_task.cancel()
            self._watchdog_task = None
        await self._kill_process()
        for writer in list(self.clients):
            try:
                writer.close()
            except Exception:
                pass
        self.clients.clear()
        if self.pcm_server:
            self.pcm_server.close()
            await self.pcm_server.wait_closed()
            self.pcm_server = None

    async def _handle_pcm_client(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        peer = writer.get_extra_info("peername")
        logger.info("Android AudioTrack client connected to PCM bridge: %s", peer)
        self.clients.add(writer)
        try:
            while not self._stopping:
                data = await reader.read(256)
                if not data:
                    break
        except Exception:
            pass
        finally:
            self.clients.discard(writer)
            try:
                writer.close()
            except Exception:
                pass
            logger.info("Android AudioTrack client disconnected: %s", peer)

    async def _kill_process(self) -> None:
        for task in (self._stdout_task, self._stderr_task):
            if task:
                task.cancel()
        self._stdout_task = None
        self._stderr_task = None

        if self.process is not None:
            try:
                self.process.kill()
                await asyncio.wait_for(self.process.wait(), timeout=2.0)
            except Exception:
                pass
            self.process = None

        if not self.mock_mode:
            try:
                proc = await asyncio.create_subprocess_exec(
                    "pkill",
                    "-9",
                    "librespot",
                    stdout=asyncio.subprocess.DEVNULL,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                await asyncio.wait_for(proc.wait(), timeout=2.0)
            except Exception:
                pass

    async def restart_process(
        self, access_token: Optional[str] = None, clear_credentials: bool = False
    ) -> dict:
        """Spawn or restart librespot with --backend pipe (serialized via lock)."""
        async with self._restart_lock:
            return await self._restart_process_unlocked(
                access_token=access_token, clear_credentials=clear_credentials
            )

    async def _restart_process_unlocked(
        self, access_token: Optional[str] = None, clear_credentials: bool = False
    ) -> dict:
        await self._kill_process()

        if clear_credentials:
            try:
                if self.credentials_path.exists():
                    self.credentials_path.unlink()
            except OSError:
                pass
            self.authenticated_user = None

        if self.mock_mode or not os.path.exists(self.binary_path):
            if access_token:
                self.authenticated_user = "mock-spotify-user"
            return await self.get_status_async()

        os.makedirs(self.cache_dir, exist_ok=True)
        wlan_ip = await _to_thread(self.detect_wlan_ip)
        self._bound_wlan_ip = wlan_ip
        await _to_thread(self._configure_multicast_routing, wlan_ip)

        cmd = [
            self.binary_path,
            "-v",
            "--name",
            self.device_name,
            "--device-type",
            "speaker",
            "--bitrate",
            "320",
            "--backend",
            "pipe",
            "--initial-volume",
            "90",
            "--zeroconf-port",
            str(self.zeroconf_port),
            "--cache",
            self.cache_dir,
            "--system-cache",
            self.cache_dir,
            "--cache-size-limit",
            "200M",
        ]
        if wlan_ip:
            cmd.extend(["--zeroconf-interface", wlan_ip])
        if access_token:
            cmd.extend(["-k", access_token])

        self._auth_event.clear()
        self.last_error = None

        env = os.environ.copy()
        env["PREFIX"] = "/data/data/com.termux/files/usr"
        env["LD_LIBRARY_PATH"] = "/data/data/com.termux/files/usr/lib"

        try:
            self.process = await asyncio.create_subprocess_exec(
                *cmd,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                env=env,
            )
            self._stdout_task = asyncio.create_task(self._pump_stdout())
            self._stderr_task = asyncio.create_task(self._pump_stderr())
            logger.info("Spawned librespot (pid=%s, wlan_ip=%s)", self.process.pid, wlan_ip)
        except Exception as exc:
            self.last_error = str(exc)
            logger.error("Failed to spawn librespot: %s", exc)
            return self.get_status()
        await _to_thread(_reset_oom_score_adj, self.process.pid)

        if access_token or self.has_cached_credentials():
            try:
                await asyncio.wait_for(self._auth_event.wait(), timeout=4.5)
            except asyncio.TimeoutError:
                pass

        return self.get_status()

    async def _pump_stdout(self) -> None:
        """Read raw 44.1kHz S16LE stereo PCM from librespot stdout and relay to AudioTrack clients."""
        proc = self.process
        if not proc or not proc.stdout:
            return
        try:
            while not self._stopping:
                chunk = await proc.stdout.read(4096)
                if not chunk:
                    break
                self.bytes_streamed += len(chunk)
                self.last_audio_ts = time.time()
                if not self.clients:
                    continue
                stale: list[asyncio.StreamWriter] = []
                for writer in list(self.clients):
                    try:
                        writer.write(chunk)
                        if writer.transport.get_write_buffer_size() > 65536:
                            await asyncio.wait_for(writer.drain(), timeout=0.15)
                    except Exception:
                        stale.append(writer)
                for writer in stale:
                    self.clients.discard(writer)
                    try:
                        writer.close()
                    except Exception:
                        pass
        except asyncio.CancelledError:
            pass
        except Exception as exc:
            logger.debug("PCM stdout pump ended: %s", exc)

    async def _pump_stderr(self) -> None:
        """Parse librespot stderr logs to detect authentication, playback events, and credential errors."""
        proc = self.process
        if not proc or not proc.stderr:
            return
        # Opened by _write_log_line on the first line (and again later if it can't be). The reopen
        # deadline is the bridge's, kept across librespot restarts: a restart doesn't cut a cooldown short.
        log_file = None

        try:
            while not self._stopping:
                raw_line = await proc.stderr.readline()
                if not raw_line:
                    break
                line = raw_line.decode("utf-8", errors="replace").rstrip()
                self.recent_logs.append(line)
                log_file = await self._write_log_line(log_file, line)

                if "Authenticated as '" in line:
                    try:
                        user = line.split("Authenticated as '", 1)[1].split("'", 1)[0]
                        self.authenticated_user = user
                        self.last_error = None
                        logger.info("Librespot AP session authenticated as Spotify user: %s", user)
                    except Exception:
                        pass
                elif "is handled by dealer" in line:
                    self.last_error = None
                    self._auth_event.set()
                elif "INVALID_CREDENTIALS" in line or "LoginFailed" in line or "could not initialize spirc" in line:
                    self.last_error = "INVALID_CREDENTIALS"
                    self.authenticated_user = None
                    self._auth_event.set()
                    logger.warning(
                        "Librespot reported credential/spirc error (%s); purging stale credentials.json",
                        line,
                    )
                    try:
                        if self.credentials_path.exists():
                            self.credentials_path.unlink()
                    except OSError:
                        pass
        except asyncio.CancelledError:
            pass
        except Exception as exc:
            logger.debug("Stderr pump ended: %s", exc)
        finally:
            if log_file:
                try:
                    log_file.close()
                except Exception:
                    pass

    async def _write_log_line(self, log_file: IO[str] | None, line: str) -> IO[str] | None:
        """Append `line` to librespot's log, and rotate the log once it has reached log_max_bytes.

        This bridge is the log's only writer, so it rotates it itself, by rename (see log_rotation): no line is lost and
        nothing outside this process takes part. Returns the file to write the next line to; None while none can be
        opened. Never raises.

        With no file (`log_file` None: at the start, or after the log couldn't be opened), the log is opened first; if
        that fails, the line is in recent_logs only and the next open is tried on the first line
        log_rotation_retry_after seconds later, not on every line. A rotation opens the new file before it closes the old
        one, so if it fails at any step (EMFILE, a full disk) the log goes on in the same, still open file and the next
        rotation is tried the same way. Each failure streak (a log that can't be renamed,
        one that can't be opened) is warned about once, when it starts, and logged when it ends.

        The rotation's file operations run in a worker thread (_rotate_log), not on the event loop, which also sends
        every WEIGHT OFF: creating, linking, renaming and removing files must not hold that up. Writing the line
        itself stays on the event loop, as on main.
        """
        if log_file is None:
            if self._clock() < self._log_reopen_at:
                return None
            if self._log_rotation is not None and not self._log_rotation.done():
                # A pump cancelled during its rotation (a librespot restart) is still waiting it out: open the log
                # only once the files are where that rotation leaves them.
                await asyncio.shield(self._log_rotation)
            try:
                log_file = open(self.log_path, "a", encoding="utf-8")  # noqa: SIM115, ASYNC230 - kept open; as on main
            except Exception as exc:
                self._log_reopen_at = self._clock() + self.log_rotation_retry_after
                if not self._log_unwritable:
                    self._log_unwritable = True
                    logger.warning("Could not open %s; trying again after %g s: %s",
                                   self.log_path, self.log_rotation_retry_after, exc)
                return None
        try:
            log_file.write(line + "\n")
            log_file.flush()
        except Exception as exc:
            # A file that opened but can't be written (a full disk): said once, until a line reaches it again.
            if not self._log_unwritable:
                self._log_unwritable = True
                logger.warning("Could not write %s: %s", self.log_path, exc)
        else:
            # Only once a line has reached the file (an open can work and the write still fail).
            if self._log_unwritable:
                self._log_unwritable = False
                logger.info("%s is written again", self.log_path)
        # Checked whether or not this line reached the file, so a log at its cap is still rotated while
        # writes to it fail.
        try:
            size = os.fstat(log_file.fileno()).st_size
        except (OSError, ValueError):
            return log_file  # nothing to measure: the next line checks again
        if size >= self.log_max_bytes and self._clock() >= self._log_rotation_retry_at:
            log_file, renamed, cancelled = await self._rotate_log(log_file, warn=not self._log_rotation_failing)
            if cancelled:
                # The pump is ending: close the file the rotation left open (the new one, or the old one if it failed;
                # the pump's own close of the old one is then a no-op), then end as cancelled.
                with contextlib.suppress(OSError, ValueError):
                    log_file.close()
                raise asyncio.CancelledError
            if not renamed:
                self._log_rotation_retry_at = self._clock() + self.log_rotation_retry_after
                if not self._log_rotation_failing:
                    self._log_rotation_failing = True
                    logger.warning("%s could not be rotated; trying again after %g s",
                                   self.log_path, self.log_rotation_retry_after)
            elif self._log_rotation_failing:
                self._log_rotation_failing = False
                logger.info("%s rotated again", self.log_path)
        return log_file

    async def _rotate_log(self, log_file: IO[str], warn: bool) -> tuple[IO[str], bool, bool]:
        """rename_and_reopen in a worker thread: (file to write to, rotated, whether the pump was cancelled meanwhile).

        The thread can't be stopped, so a cancellation of the pump is held until it has returned: only then is it known
        which file is open (the new one, or the old one if the rotation failed), and nothing else touches either file
        while the thread does. The executor's future is awaited directly, not through a task (as _to_thread would):
        the event loop's shutdown cancels every task, but a future only if someone cancels that future itself."""
        loop = asyncio.get_running_loop()
        rotation = loop.run_in_executor(None, functools.partial(rename_and_reopen, log_file, self.log_path, warn=warn))
        self._log_rotation = rotation
        cancelled = False
        while True:
            try:
                new_file, renamed = await asyncio.shield(rotation)
                return new_file, renamed, cancelled
            except asyncio.CancelledError:
                if rotation.cancelled():
                    raise  # the rotation's own future was cancelled: there is no result to wait for
                cancelled = True

    async def _watchdog_loop(self) -> None:
        """Ensure librespot stays running in Zeroconf/Connect mode and rebinds if wlan0 IP appears after boot."""
        try:
            while not self._stopping:
                await asyncio.sleep(5.0)
                if self._stopping or self.mock_mode or not os.path.exists(self.binary_path):
                    continue
                current_ip = await _to_thread(self.detect_wlan_ip)
                if self.process is None or self.process.returncode is not None:
                    logger.info("Librespot process exited; restarting in discovery/cached mode...")
                    await self.restart_process()
                elif current_ip and current_ip != self._bound_wlan_ip:
                    logger.info(
                        "WLAN IP changed (%s -> %s); restarting librespot to bind Zeroconf/mDNS...",
                        self._bound_wlan_ip,
                        current_ip,
                    )
                    await self.restart_process()
        except asyncio.CancelledError:
            pass

    def _query_zeroconf_info(self) -> Optional[dict]:
        if self.mock_mode:
            return {
                "status": 101,
                "remoteName": self.device_name,
                "activeUser": self.authenticated_user or "",
            }
        try:
            url = f"http://127.0.0.1:{self.zeroconf_port}/?action=getInfo"
            with urllib.request.urlopen(url, timeout=1.0) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except Exception:
            return None

    async def get_status_async(self) -> dict:
        """Non-blocking status query safe to call from the 30Hz motor safety event loop."""
        return await _to_thread(self.get_status)

    def get_status(self) -> dict:
        running = self.process is not None and self.process.returncode is None
        zc = self._query_zeroconf_info() if running or self.mock_mode else None
        active_user = (
            self.authenticated_user
            or (zc.get("activeUser") if isinstance(zc, dict) and zc.get("activeUser") else None)
            or self.get_cached_username()
        )
        return {
            "running": running or self.mock_mode,
            "pid": self.process.pid if running and self.process else None,
            "device_name": self.device_name,
            "has_cached_credentials": self.has_cached_credentials(),
            "authenticated_user": active_user,
            "last_error": self.last_error,
            "zeroconf_port": self.zeroconf_port,
            "pcm_stream_port": self.pcm_port,
            "active_audio_clients": len(self.clients),
            "bytes_streamed": self.bytes_streamed,
            "is_streaming_audio": (time.time() - self.last_audio_ts) < 2.0,
            "wlan_ip": self.detect_wlan_ip(),
            "zeroconf_info": zc,
        }
