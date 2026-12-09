package com.swonal.kiosk.net

import android.util.Log
import com.swonal.kiosk.util.RootShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Safely extracts a release `swonal-tonal-daemon.tar.gz` bundle and deploys its code files into
 * `/data/swonal/packages/tonal-daemon/` without touching the user's `config.yaml`.
 *
 * Pure Java/Kotlin (Android 6.0 / API 23 compatible) so we do not depend on toybox `tar -z`.
 */
object DaemonBundleInstaller {
    private const val TAG = "DaemonBundleInstaller"
    private const val TAR_BLOCK_SIZE = 512
    private const val MAX_EXTRACTED_BYTES = 16L * 1024L * 1024L
    internal const val DAEMON_DIR = "/data/swonal/packages/tonal-daemon"
    internal const val DAEMON_STAGING_DIR = "/data/swonal/packages/tonal-daemon.new"
    internal const val DAEMON_BACKUP_DIR = "/data/swonal/packages/tonal-daemon.bak"
    internal const val BOOT_SCRIPT = "/data/adb/service.d/98-swonal-daemon.sh"

    /**
     * Previous boot script, kept after an update for [rollbackBackup] and manual rollback. Outside
     * `service.d` on purpose: Magisk runs every executable file there at boot, so a copy kept there
     * would start a second, older daemon launcher next to [BOOT_SCRIPT].
     */
    internal const val BOOT_SCRIPT_BACKUP = "/data/adb/98-swonal-daemon.sh.bak"

    /** The bundle's boot script while it is being prepared; renamed onto [BOOT_SCRIPT] in one step. */
    internal const val BOOT_SCRIPT_STAGED = "/data/adb/98-swonal-daemon.sh.new"

    /** Where releases before the start check kept [BOOT_SCRIPT_BACKUP]; removed so Magisk can't run a leftover. */
    internal const val LEGACY_BOOT_SCRIPT_BACKUP = "/data/adb/service.d/98-swonal-daemon.sh.bak"

    /** Magisk's BusyBox; Magisk runs [BOOT_SCRIPT] with its `sh`. */
    private const val MAGISK_BUSYBOX = "/data/adb/magisk/busybox"

    /** Termux install that `start-daemon.sh` runs the daemon's Python from. */
    private const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"
    private const val TERMUX_HOME = "/data/data/com.termux/files/home"

    /**
     * The bundle's own start check (`packages/tonal-daemon/check-daemon.sh`). It ships with the code it
     * checks, so a release that changes the entry module, the Python dependencies or the daemon's
     * environment updates its own check instead of being judged by this (older) kiosk's idea of them.
     */
    internal const val BUNDLE_CHECK_SCRIPT = "check-daemon.sh"

    /**
     * How long the start check may take before the deploy is refused (the bundled script uses the
     * same limit). Importing FastAPI/Pydantic on the Tonal's Python 3.8 takes a few seconds; this
     * leaves plenty of room.
     */
    internal const val START_CHECK_TIMEOUT_SEC = 60L

    /** How long `timeout` waits after its SIGTERM before it sends SIGKILL to a stuck import. */
    private const val START_CHECK_KILL_AFTER_SEC = 5L

    /**
     * Extra time the kiosk waits for `su` to return after the shell-level `timeout` should have
     * stopped the import (including [START_CHECK_KILL_AFTER_SEC]).
     */
    internal const val START_CHECK_TIMEOUT_MARGIN_MS = 15_000L

    /** Exit status of the start check when `timeout` or its watchdog had to stop the import. */
    private const val TIMEOUT_EXIT_STATUS = 124

    /**
     * Exit status of a command killed by SIGKILL: by `timeout -k` or the watchdog after the grace
     * period, or by the low-memory killer.
     */
    private const val KILLED_EXIT_STATUS = 137

    /** Exit status of a Python script that ended with an uncaught exception (SyntaxError, ImportError, …). */
    private const val PYTHON_ERROR_EXIT_STATUS = 1

    /** Longest failure detail passed on to the update screen. */
    private const val MAX_FAILURE_DETAIL_CHARS = 200

    /**
     * What the daemon needs to start: `src.main` (the FastAPI app and everything it imports),
     * `uvicorn` (imported only by the entry point) and the motor link classes `motor_bridge` imports
     * from `swolectl` only when the port opens (named, so an empty `swolectl` directory, which Python
     * imports as a namespace package, doesn't pass). Importing them only sets up logging and builds
     * the FastAPI app: no motor port, no network, no file writes.
     */
    private const val START_CHECK_IMPORTS = "import src.main, uvicorn; from swolectl import Controller, SafetyPolicy"

    /**
     * Checks the staged daemon as root, from the staging directory, before it replaces the running
     * one, so a bundle with a syntax error or a missing Python dependency is refused. Runs the
     * bundle's [BUNDLE_CHECK_SCRIPT] with `sh` when it has one; otherwise (bundles from before it
     * existed) the same check built in: the bundle's `start-daemon.sh` (the next boot script) and
     * `supervise-daemon.sh` must pass `sh -n` with the system shell and, when it is there, with
     * [MAGISK_BUSYBOX]'s `sh`, and [START_CHECK_IMPORTS] must import with `start-daemon.sh`'s
     * environment. The import is stopped after [START_CHECK_TIMEOUT_SEC], with SIGKILL
     * [START_CHECK_KILL_AFTER_SEC] later if needed: by `timeout` (Termux coreutils, or toybox's), or
     * by a shell watchdog when there is none (exit 124 either way, 137 after a SIGKILL). The check bounds itself because
     * Magisk runs the command from its daemon, so destroying `su` (a cancelled update, or the kiosk
     * giving up after [START_CHECK_TIMEOUT_SEC] plus [START_CHECK_TIMEOUT_MARGIN_MS]) may not stop it.
     * Bytecode writes are off so the checked tree stays exactly what was copied.
     */
    internal const val START_CHECK_COMMAND: String =
        "cd \"$DAEMON_STAGING_DIR\" || exit 1; " +
            "if [ -f \"$BUNDLE_CHECK_SCRIPT\" ]; then exec sh \"$BUNDLE_CHECK_SCRIPT\"; fi; " +
            "for f in start-daemon.sh supervise-daemon.sh; do " +
            "[ -f \"\$f\" ] || continue; " +
            "if ! sh -n \"\$f\"; then echo \"\$f: shell syntax check failed\" >&2; exit 1; fi; " +
            "if [ -x \"$MAGISK_BUSYBOX\" ] && ! \"$MAGISK_BUSYBOX\" sh -n \"\$f\"; then " +
            "echo \"\$f: shell syntax check failed (Magisk BusyBox sh)\" >&2; exit 1; fi; " +
            "done; " +
            "export HOME=\"$TERMUX_HOME\"; " +
            "export PREFIX=\"$TERMUX_PREFIX\"; " +
            "export LD_LIBRARY_PATH=\"$TERMUX_PREFIX/lib:\${LD_LIBRARY_PATH:-}\"; " +
            "export PATH=\"$TERMUX_PREFIX/bin:/data/local/bin:\$PATH\"; " +
            "export PYTHONHOME=\"$TERMUX_PREFIX\"; " +
            "export PYTHONDONTWRITEBYTECODE=1; " +
            "LIMIT=$START_CHECK_TIMEOUT_SEC; KILL_AFTER=$START_CHECK_KILL_AFTER_SEC; " +
            "if command -v timeout >/dev/null 2>&1; then " +
            "exec timeout -k \"\$KILL_AFTER\" \"\$LIMIT\" python3 -c '$START_CHECK_IMPORTS'; fi; " +
            "python3 -c '$START_CHECK_IMPORTS' & pid=\$!; " +
            "(sleep \"\$LIMIT\"; kill -TERM \"\$pid\" 2>/dev/null || exit 0; " +
            "sleep \"\$KILL_AFTER\"; kill -KILL \"\$pid\" 2>/dev/null) >/dev/null 2>&1 & watchdog=\$!; " +
            "wait \"\$pid\"; status=\$?; kill \"\$watchdog\" 2>/dev/null; " +
            "[ \"\$status\" -ne 143 ] || status=124; exit \"\$status\""

    private val ALLOWED_ROOT_FILES = setOf(
        "pyproject.toml",
        "requirements-termux-py38.txt",
        BUNDLE_CHECK_SCRIPT,
        "start-daemon.sh",
        "supervise-daemon.sh"
    )
    private val ALLOWED_PREFIXES = listOf("src/", "swolectl/")

    sealed class DeployResult {
        data object StagedNeedsRestart : DeployResult()
        data object SkippedNotInstalled : DeployResult()
        /**
         * [retryable] is false when the bundle itself failed its start check: trying the same update
         * again can't help.
         */
        data class Failed(val message: String, val retryable: Boolean = true) : DeployResult()
    }

    /**
     * Validates a tar entry path against the strict `tonal-daemon` allowlist.
     * Returns the normalized relative path, or `null` if rejected.
     */
    internal fun normalizeAllowedEntryPath(rawPath: String): String? {
        if (rawPath.isBlank() || rawPath.contains('\u0000') || rawPath.contains('\\')) return null
        var path = rawPath.trim()
        while (path.startsWith("./")) {
            path = path.substring(2)
        }
        path = path.trimEnd('/')
        if (path.isEmpty() || path.startsWith("/")) return null
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (path == "src" || path == "swolectl") return path
        if (path in ALLOWED_ROOT_FILES) return path
        if (ALLOWED_PREFIXES.any { path.startsWith(it) }) return path
        return null
    }

    /**
     * Extracts allowed regular files from a `.tar.gz` archive into [destDir].
     * Returns the number of regular files extracted.
     */
    @Throws(IOException::class)
    internal fun extractTarGz(tarGzFile: File, destDir: File): Int {
        if (destDir.exists()) {
            destDir.deleteRecursively()
        }
        if (!destDir.mkdirs()) {
            throw IOException("Could not create daemon staging directory")
        }
        val canonicalDest = destDir.canonicalFile
        var extractedFiles = 0
        var totalBytes = 0L

        GZIPInputStream(BufferedInputStream(FileInputStream(tarGzFile))).use { gzip ->
            val header = ByteArray(TAR_BLOCK_SIZE)
            while (true) {
                val read = readFully(gzip, header)
                if (read == 0) break
                if (read < TAR_BLOCK_SIZE) {
                    throw IOException("Truncated tar header in daemon bundle")
                }
                if (isZeroBlock(header)) break

                val name = readCString(header, 0, 100)
                val prefix = readCString(header, 345, 155)
                val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name
                val size = parseOctal(header, 124, 12)
                if (size < 0L || size > MAX_EXTRACTED_BYTES) {
                    throw IOException("Invalid entry size in daemon bundle: $size")
                }
                val typeFlag = header[156].toInt().toChar()

                val isRegular = typeFlag == '\u0000' || typeFlag == '0'
                val isDir = typeFlag == '5'
                val normalized = if (isRegular || isDir) normalizeAllowedEntryPath(fullName) else null

                if (isDir && normalized != null) {
                    val dir = File(canonicalDest, normalized).canonicalFile
                    if (isWithinDir(dir, canonicalDest)) {
                        dir.mkdirs()
                    }
                    skipEntryData(gzip, size)
                    continue
                }

                if (isRegular && normalized != null) {
                    totalBytes += size
                    if (totalBytes > MAX_EXTRACTED_BYTES) {
                        throw IOException("Daemon bundle exceeds maximum extracted size")
                    }
                    val outFile = File(canonicalDest, normalized).canonicalFile
                    if (!isWithinDir(outFile, canonicalDest)) {
                        throw IOException("Blocked path traversal in daemon bundle: $fullName")
                    }
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        copyExact(gzip, out, size)
                    }
                    skipPadding(gzip, size)
                    extractedFiles++
                } else {
                    skipEntryData(gzip, size)
                }
            }
        }
        return extractedFiles
    }

    /** Root shell and logging [deployBundle] uses; unit tests replace it to script and record the commands. */
    internal interface DeployHost {
        suspend fun run(command: String): RootShell.CommandResult

        /** Returns null when [timeoutMs] passed without a result. */
        suspend fun runWithTimeout(command: String, timeoutMs: Long): RootShell.CommandResult?

        fun logError(message: String, error: Throwable? = null)
    }

    private object DeviceDeployHost : DeployHost {
        override suspend fun run(command: String): RootShell.CommandResult = RootShell.run(command)

        override suspend fun runWithTimeout(command: String, timeoutMs: Long): RootShell.CommandResult? =
            RootShell.runWithTimeout(command, timeoutMs)

        override fun logError(message: String, error: Throwable?) {
            if (error != null) Log.e(TAG, message, error) else Log.e(TAG, message)
        }
    }

    /**
     * Extracts [tarGzFile] into [stageDir] and deploys it to `/data/swonal/packages/tonal-daemon`
     * via root while preserving `config.yaml`. The staged tree must pass [START_CHECK_COMMAND] before
     * it replaces the live daemon; if it doesn't, the live daemon is left untouched and
     * [DeployResult.Failed] is returned. Does NOT restart the daemon yet so the caller can keep the
     * motor maintenance lock active until `pm install -r` completes. If the update is cancelled, the
     * staged tree is removed and the [CancellationException] rethrown; a cancel that arrives while
     * the swap runs lets it finish and then puts the previous daemon back with [rollbackBackup].
     */
    suspend fun deployBundle(tarGzFile: File, stageDir: File): DeployResult =
        deployBundle(tarGzFile, stageDir, DeviceDeployHost)

    internal suspend fun deployBundle(tarGzFile: File, stageDir: File, host: DeployHost): DeployResult {
        val existsRes = host.run("[ -d \"$DAEMON_DIR\" ]")
        if (!existsRes.isSuccess) {
            return DeployResult.SkippedNotInstalled
        }

        return try {
            val count = extractTarGz(tarGzFile, stageDir)
            val mainPy = File(stageDir, "src/main.py")
            val bridgePy = File(stageDir, "src/motor_bridge.py")
            if (count == 0 || !mainPy.isFile || !bridgePy.isFile) {
                return DeployResult.Failed("Daemon bundle missing required source files", retryable = false)
            }

            // 1. Build the replacement tree next to the live one, preserving the existing config.yaml.
            val buildRes = host.run(buildStagingCommand(stageDir.absolutePath))
            if (!buildRes.isSuccess) {
                return failDeploy(host, "Daemon deploy failed: ${describeFailure(buildRes)}")
            }

            // 2. Refuse a tree that can't even be imported: swapping it in would leave no motor control.
            val checkRes = host.runWithTimeout(
                START_CHECK_COMMAND,
                START_CHECK_TIMEOUT_SEC * 1000L + START_CHECK_TIMEOUT_MARGIN_MS
            )
            if (checkRes == null || !checkRes.isSuccess) {
                return failStartCheck(host, checkRes)
            }

            // 3. Swap it in, keeping the previous tree and boot script as rollback backups. Not
            // cancellable half-way: the root command runs to the end either way, and a swap that
            // completed is rolled back below if the update was cancelled meanwhile.
            val swapRes = withContext(NonCancellable) { host.run(buildSwapCommand()) }
            if (!swapRes.isSuccess) {
                return failDeploy(host, "Daemon deploy failed: ${describeFailure(swapRes)}")
            }
            if (!currentCoroutineContext().isActive) {
                // The update was cancelled, so the matching APK won't be installed: put the previous daemon back.
                rollbackBackup(host)
                throw CancellationException("Daemon deploy cancelled; the previous daemon was restored")
            }
            DeployResult.StagedNeedsRestart
        } catch (e: CancellationException) {
            // The update was cancelled (e.g. WEIGHT OFF on the update screen): don't leave a staged tree behind.
            removeStagingTree(host)
            throw e
        } catch (e: Exception) {
            removeStagingTree(host)
            host.logError("Failed to extract/deploy daemon bundle", e)
            DeployResult.Failed(e.message ?: "Failed to extract daemon bundle")
        } finally {
            runCatching { stageDir.deleteRecursively() }
        }
    }

    /**
     * Copies the extracted bundle at [stagePath] into [DAEMON_STAGING_DIR] with the live
     * `config.yaml`, owned by root. Leaves the live daemon and the previous rollback backups alone.
     */
    internal fun buildStagingCommand(stagePath: String): String = buildString {
        append("rm -rf \"$DAEMON_STAGING_DIR\" && ")
        append("mkdir -p \"$DAEMON_STAGING_DIR/src\" \"$DAEMON_STAGING_DIR/swolectl\" && ")
        append("cp -R \"$stagePath/src/.\" \"$DAEMON_STAGING_DIR/src/\" && ")
        append("([ ! -d \"$stagePath/swolectl\" ] || cp -R \"$stagePath/swolectl/.\" \"$DAEMON_STAGING_DIR/swolectl/\") && ")
        for (f in ALLOWED_ROOT_FILES) {
            append("([ ! -f \"$stagePath/$f\" ] || cp \"$stagePath/$f\" \"$DAEMON_STAGING_DIR/$f\") && ")
        }
        append("([ ! -f \"$DAEMON_DIR/config.yaml\" ] || cp \"$DAEMON_DIR/config.yaml\" \"$DAEMON_STAGING_DIR/config.yaml\") && ")
        append("chown -R 0:0 \"$DAEMON_STAGING_DIR\" && ")
        append("chmod -R go-w \"$DAEMON_STAGING_DIR\" && ")
        append("([ ! -f \"$DAEMON_STAGING_DIR/config.yaml\" ] || chmod 0600 \"$DAEMON_STAGING_DIR/config.yaml\")")
    }

    /**
     * Replaces the live daemon with the checked [DAEMON_STAGING_DIR] (the old tree becomes
     * [DAEMON_BACKUP_DIR]) and, if the new tree has a `start-daemon.sh`, installs that checked,
     * root-owned copy as the boot script (an existing boot script becomes [BOOT_SCRIPT_BACKUP]). The
     * backups of the deploy before are deleted first (also when this swap then fails), so
     * [rollbackBackup] only ever restores what this deploy replaced.
     *
     * The boot script is prepared as [BOOT_SCRIPT_STAGED] and renamed onto [BOOT_SCRIPT] last, so
     * [BOOT_SCRIPT] is either the old or the complete new one. If preparing it fails, the daemon tree
     * swap is undone too, so a failed swap leaves the old tree live (unless a rename in that undo
     * fails as well, which the command can't recover from).
     */
    internal fun buildSwapCommand(): String = buildString {
        append("rm -rf \"$DAEMON_BACKUP_DIR\" \"$BOOT_SCRIPT_BACKUP\" \"$LEGACY_BOOT_SCRIPT_BACKUP\" \"$BOOT_SCRIPT_STAGED\" && ")
        append("mkdir -p /data/adb/service.d && ")
        append("mv \"$DAEMON_DIR\" \"$DAEMON_BACKUP_DIR\" && ")
        append("(mv \"$DAEMON_STAGING_DIR\" \"$DAEMON_DIR\" || (mv \"$DAEMON_BACKUP_DIR\" \"$DAEMON_DIR\"; exit 1)) && ")
        append("([ ! -f \"$DAEMON_DIR/start-daemon.sh\" ] || ")
        append("(cp \"$DAEMON_DIR/start-daemon.sh\" \"$BOOT_SCRIPT_STAGED\" && chown 0:0 \"$BOOT_SCRIPT_STAGED\" && ")
        append("chmod 0700 \"$BOOT_SCRIPT_STAGED\" && ([ ! -f \"$BOOT_SCRIPT\" ] || cp \"$BOOT_SCRIPT\" \"$BOOT_SCRIPT_BACKUP\") && ")
        append("mv \"$BOOT_SCRIPT_STAGED\" \"$BOOT_SCRIPT\") || ")
        append("(rm -f \"$BOOT_SCRIPT_STAGED\" \"$BOOT_SCRIPT_BACKUP\"; ")
        append("mv \"$DAEMON_DIR\" \"$DAEMON_STAGING_DIR\" && mv \"$DAEMON_BACKUP_DIR\" \"$DAEMON_DIR\"; exit 1))")
    }

    /**
     * Refuses the deploy after a failed or timed-out start check ([checkRes] null: the kiosk stopped
     * waiting). Only a check that ran and failed on the bundle itself is not retryable.
     */
    private suspend fun failStartCheck(host: DeployHost, checkRes: RootShell.CommandResult?): DeployResult {
        val output = checkRes?.let { describeFailure(it) }.orEmpty()
        val kept = "the installed version was kept"
        val (message, retryable) = when {
            checkRes == null || checkRes.exitCode == TIMEOUT_EXIT_STATUS ->
                "the new version failed its start check (it did not finish loading within " +
                    "$START_CHECK_TIMEOUT_SEC s); $kept" to true
            checkRes.exitCode == KILLED_EXIT_STATUS ->
                "the new version's start check was killed (exit $KILLED_EXIT_STATUS: out of time or memory); $kept" to true
            checkRes.exitCode < 0 ->
                "could not run the start check as root (${describeCheckFailure(checkRes)}); $kept" to true
            else ->
                "the new version failed its start check (${describeCheckFailure(checkRes)}); $kept" to false
        }
        return failDeploy(host, message, logDetail = output, retryable = retryable)
    }

    /**
     * Removes the root staging tree, logs [message] (plus [logDetail], e.g. a full traceback, when
     * given) and returns [message] as [DeployResult.Failed] with [retryable].
     */
    private suspend fun failDeploy(
        host: DeployHost,
        message: String,
        logDetail: String = "",
        retryable: Boolean = true
    ): DeployResult {
        removeStagingTree(host)
        val logged = if (logDetail.isBlank()) message else "$message\n$logDetail"
        host.logError("Root deploy of tonal-daemon failed: $logged")
        return DeployResult.Failed(message, retryable)
    }

    /** Best-effort removal of [DAEMON_STAGING_DIR]; finishes even if the caller is being cancelled. */
    private suspend fun removeStagingTree(host: DeployHost) {
        withContext(NonCancellable) {
            try {
                host.run("rm -rf \"$DAEMON_STAGING_DIR\"")
            } catch (e: Exception) {
                host.logError("Could not remove $DAEMON_STAGING_DIR", e)
            }
        }
    }

    /** stderr, else stdout, else the exit status of a failed root command. */
    private fun describeFailure(res: RootShell.CommandResult): String =
        res.stderr.ifBlank { res.stdout }.ifBlank { "exit ${res.exitCode}" }

    /**
     * Short reason a start check failed, for the update screen: the last non-blank output line (for
     * a Python traceback it names the error, e.g. "SyntaxError: invalid syntax"), prefixed with the
     * exit status unless it is Python's usual [PYTHON_ERROR_EXIT_STATUS] (a crash or a missing
     * `python3` would otherwise show only an unrelated last line).
     */
    private fun describeCheckFailure(res: RootShell.CommandResult): String {
        val lastLine = res.stderr.ifBlank { res.stdout }
            .lineSequence()
            .lastOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()
        val detail = when {
            lastLine.isEmpty() -> "exit ${res.exitCode}"
            res.exitCode == PYTHON_ERROR_EXIT_STATUS -> lastLine
            else -> "exit ${res.exitCode}: $lastLine"
        }
        return detail.take(MAX_FAILURE_DETAIL_CHARS)
    }

    /**
     * Restores the previous daemon tree (and boot script) if APK installation fails after staging the
     * daemon. Call it only after this update's [deployBundle] returned [DeployResult.StagedNeedsRestart]:
     * the backups now outlive an update, so at any other time they hold an older update's tree.
     */
    suspend fun rollbackBackup() = rollbackBackup(DeviceDeployHost)

    internal suspend fun rollbackBackup(host: DeployHost) {
        // Runs to the end even if the caller is being cancelled: a half-done rollback is worse than none.
        withContext(NonCancellable) {
            try {
                val res = host.run(ROLLBACK_COMMAND)
                if (!res.isSuccess) host.logError("Rollback of tonal-daemon failed: ${describeFailure(res)}")
            } catch (e: Exception) {
                host.logError("Rollback of tonal-daemon failed", e)
            }
        }
    }

    /** Puts [DAEMON_BACKUP_DIR] and [BOOT_SCRIPT_BACKUP] back in place; see [rollbackBackup]. */
    internal const val ROLLBACK_COMMAND: String =
        "if [ -d \"$DAEMON_BACKUP_DIR\" ]; then " +
            "rm -rf \"$DAEMON_STAGING_DIR\" && " +
            "mv \"$DAEMON_DIR\" \"$DAEMON_STAGING_DIR\" 2>/dev/null || true; " +
            "mv \"$DAEMON_BACKUP_DIR\" \"$DAEMON_DIR\" && rm -rf \"$DAEMON_STAGING_DIR\"; " +
            "fi; " +
            "if [ -f \"$BOOT_SCRIPT_BACKUP\" ]; then mv \"$BOOT_SCRIPT_BACKUP\" \"$BOOT_SCRIPT\" && chmod 0700 \"$BOOT_SCRIPT\"; fi"

    /**
     * Shell snippet appended after `pm install -r` succeeds to restart the updated daemon. It keeps
     * [DAEMON_BACKUP_DIR] and [BOOT_SCRIPT_BACKUP], so the previous daemon can still be restored by hand
     * if the new one won't run; the next deploy's [buildSwapCommand] replaces them.
     */
    const val POST_INSTALL_RESTART_SNIPPET: String =
        "([ ! -f \"$BOOT_SCRIPT\" ] || nohup sh \"$BOOT_SCRIPT\" >/dev/null 2>&1 &)"

    private fun isWithinDir(target: File, root: File): Boolean {
        val rootPath = root.path
        val targetPath = target.path
        return targetPath == rootPath || targetPath.startsWith("$rootPath${File.separator}")
    }

    private fun isZeroBlock(block: ByteArray): Boolean {
        for (b in block) {
            if (b.toInt() != 0) return false
        }
        return true
    }

    private fun readCString(buf: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        val limit = (offset + maxLen).coerceAtMost(buf.size)
        while (end < limit && buf[end].toInt() != 0) {
            end++
        }
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long {
        var result = 0L
        val limit = (offset + length).coerceAtMost(buf.size)
        var i = offset
        while (i < limit && (buf[i].toInt() == ' '.code || buf[i].toInt() == 0)) {
            i++
        }
        while (i < limit) {
            val b = buf[i].toInt()
            if (b == 0 || b == ' '.code) break
            if (b < '0'.code || b > '7'.code) return -1L
            result = (result shl 3) + (b - '0'.code)
            i++
        }
        return result
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun copyExact(input: InputStream, out: FileOutputStream, size: Long) {
        val buf = ByteArray(8192)
        var remaining = size
        while (remaining > 0L) {
            val toRead = if (remaining < buf.size) remaining.toInt() else buf.size
            val n = input.read(buf, 0, toRead)
            if (n <= 0) throw IOException("Unexpected EOF while extracting daemon bundle")
            out.write(buf, 0, n)
            remaining -= n
        }
    }

    private fun skipEntryData(input: InputStream, size: Long) {
        val pad = paddingBytes(size)
        skipExact(input, size + pad)
    }

    private fun skipPadding(input: InputStream, size: Long) {
        skipExact(input, paddingBytes(size))
    }

    private fun paddingBytes(size: Long): Long {
        val rem = size % TAR_BLOCK_SIZE
        return if (rem == 0L) 0L else (TAR_BLOCK_SIZE - rem)
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        val scratch = ByteArray(4096)
        var remaining = bytes
        while (remaining > 0L) {
            val toRead = if (remaining < scratch.size) remaining.toInt() else scratch.size
            val n = input.read(scratch, 0, toRead)
            if (n <= 0) break
            remaining -= n
        }
    }
}
