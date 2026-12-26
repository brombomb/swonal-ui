package com.swonal.kiosk.net

import com.swonal.kiosk.util.RootShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

class DaemonBundleInstallerTest {
    private companion object {
        const val DAEMON_DIR = DaemonBundleInstaller.DAEMON_DIR
        const val STAGING_DIR = DaemonBundleInstaller.DAEMON_STAGING_DIR
        const val BACKUP_DIR = DaemonBundleInstaller.DAEMON_BACKUP_DIR
        const val BOOT_SCRIPT = DaemonBundleInstaller.BOOT_SCRIPT
        const val BOOT_SCRIPT_BACKUP = DaemonBundleInstaller.BOOT_SCRIPT_BACKUP
        const val BOOT_SCRIPT_STAGED = DaemonBundleInstaller.BOOT_SCRIPT_STAGED
        const val LEGACY_BOOT_SCRIPT_BACKUP = DaemonBundleInstaller.LEGACY_BOOT_SCRIPT_BACKUP
        const val IMPORTS = "import src.main, uvicorn; from swolectl import Controller, SafetyPolicy"
        const val STATE_DIR = DaemonBundleInstaller.START_CHECK_STATE_DIR
        const val BOOT_ID = "/proc/sys/kernel/random/boot_id"
        const val TOKEN = "100x0xtest"
        val PREPARE = DaemonBundleInstaller.buildPrepareCheckCommand(TOKEN)
        val CHECK = DaemonBundleInstaller.buildStartCheckCommand(TOKEN)
        val STOP = DaemonBundleInstaller.buildStopCheckCommand(TOKEN)

        /** An attempt before [TOKEN]'s (as Magisk might still run its commands late). */
        const val OLDER_TOKEN = "99x999xolder"

        /** An attempt after [TOKEN]'s. */
        const val NEWER_TOKEN = "100x1xnewer"
        const val CHECK_TIMEOUT_MS =
            DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC * 1000L + DaemonBundleInstaller.START_CHECK_TIMEOUT_MARGIN_MS
        const val STOP_TIMEOUT_MS = DaemonBundleInstaller.START_CHECK_STOP_TIMEOUT_MS

        fun ok() = RootShell.CommandResult(0, "", "")
    }

    /** [DaemonBundleInstaller.deployBundle] with a known start check token. */
    private suspend fun deploy(tarGz: File, stageDir: File, host: DaemonBundleInstaller.DeployHost) =
        DaemonBundleInstaller.deployBundle(tarGz, stageDir, host, TOKEN)

    @Test
    fun `a release whose daemon bundle has no digest is refused before anything is downloaded`() {
        // Fail closed: no checksum manifest, or one without daemonSha256, means the bundle can't be verified.
        for (missing in listOf(null, "", "   ")) {
            val refusal = DaemonBundleInstaller.missingDigestRefusal(missing)
            assertEquals(DaemonBundleInstaller.MISSING_DIGEST_MESSAGE, refusal, "digest ${'$'}missing")
        }
        assertTrue(DaemonBundleInstaller.MISSING_DIGEST_MESSAGE.contains("checksum manifest"))
        assertTrue(DaemonBundleInstaller.MISSING_DIGEST_MESSAGE.contains("daemonSha256"))
        assertTrue(DaemonBundleInstaller.MISSING_DIGEST_MESSAGE.contains("retry"))
        assertNull(DaemonBundleInstaller.missingDigestRefusal("0f".repeat(32)))
    }

    @Test
    fun `normalizeAllowedEntryPath accepts daemon code files and rejects traversal or config`() {
        assertEquals("src/main.py", DaemonBundleInstaller.normalizeAllowedEntryPath("./src/main.py"))
        assertEquals("src/motor_bridge.py", DaemonBundleInstaller.normalizeAllowedEntryPath("src/motor_bridge.py"))
        assertEquals("swolectl/messages.py", DaemonBundleInstaller.normalizeAllowedEntryPath("swolectl/messages.py"))
        assertEquals("start-daemon.sh", DaemonBundleInstaller.normalizeAllowedEntryPath("./start-daemon.sh"))
        assertEquals("supervise-daemon.sh", DaemonBundleInstaller.normalizeAllowedEntryPath("supervise-daemon.sh"))
        assertEquals("check-daemon.sh", DaemonBundleInstaller.normalizeAllowedEntryPath("./check-daemon.sh"))

        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("config.yaml"))
        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("../etc/passwd"))
        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("/etc/passwd"))
        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("src/../../evil.py"))
        assertNull(DaemonBundleInstaller.normalizeAllowedEntryPath("random.txt"))
    }

    @Test
    fun `extractTarGz extracts only allowed daemon files and skips disallowed entries`(@TempDir tmpDir: Path) {
        val tarGz = tmpDir.resolve("swonal-tonal-daemon.tar.gz").toFile()
        val stageDir = tmpDir.resolve("stage").toFile()

        writeSimpleTarGz(
            tarGz,
            listOf(
                "src/main.py" to "print('ok')\n".toByteArray(),
                "src/motor_bridge.py" to "VALID_PROFILES = {'bell_eccentric'}\n".toByteArray(),
                "config.yaml" to "secret: should-not-extract\n".toByteArray(),
                "../escape.txt" to "nope".toByteArray()
            )
        )

        val count = DaemonBundleInstaller.extractTarGz(tarGz, stageDir)
        assertEquals(2, count)
        assertTrue(File(stageDir, "src/main.py").isFile)
        assertTrue(File(stageDir, "src/motor_bridge.py").isFile)
        assertFalse(File(stageDir, "config.yaml").exists())
        assertFalse(File(tmpDir.toFile(), "escape.txt").exists())
    }

    @Test
    fun `parseReleaseUpdate detects tonal-daemon bundle asset alongside APK`() {
        val raw = """
            {
              "tag_name": "v2.28.0",
              "name": "v2.28.0",
              "body": "- Syncs tonal-daemon",
              "published_at": "2026-12-08T00:00:00Z",
              "assets": [
                {
                  "name": "swonal-kiosk-v2.28.0.apk",
                  "size": 200000000,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.28.0/swonal-kiosk-v2.28.0.apk"
                },
                {
                  "name": "swonal-tonal-daemon.tar.gz",
                  "size": 98304,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.28.0/swonal-tonal-daemon.tar.gz"
                },
                {
                  "name": "swonal-kiosk-checksums.json",
                  "size": 512,
                  "browser_download_url": "https://github.com/brombomb/swonal-ui/releases/download/v2.28.0/swonal-kiosk-checksums.json"
                }
              ]
            }
        """.trimIndent()

        val result = AppUpdateManager.parseReleaseUpdate(raw, "2.27.0")
        assertTrue(result is UpdateCheckResult.UpdateAvailable)
        val info = (result as UpdateCheckResult.UpdateAvailable).info
        assertNotNull(info.daemonDownloadUrl)
        assertTrue(info.daemonDownloadUrl!!.endsWith("/swonal-tonal-daemon.tar.gz"))
        assertEquals(98304L, info.daemonSizeBytes)
    }

    @Test
    fun `deployBundle runs the start check on the staged tree before swapping it in`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost()
        val stageDir = tmpDir.resolve("stage dir").toFile()

        val result = deploy(writeDaemonBundle(tmpDir), stageDir, host)

        assertEquals(DaemonBundleInstaller.DeployResult.StagedNeedsRestart, result)
        val commands = host.commands
        assertEquals(6, commands.size, "exists check, stop old checks, build, start check, stop it, swap: $commands")
        assertEquals("[ -d \"$DAEMON_DIR\" ]", commands[0])
        assertEquals(PREPARE, commands[1], "any earlier check is stopped before the staging tree is touched")

        val build = commands[2]
        assertTrue(build.contains("cp -R \"${stageDir.absolutePath}/src/.\" \"$STAGING_DIR/src/\""), build)
        assertTrue(build.contains("chown -R 0:0 \"$STAGING_DIR\""), build)
        assertFalse(build.contains("mv "), "nothing is swapped before the start check: $build")
        assertFalse(build.contains(BACKUP_DIR), "previous backups are kept until the swap: $build")
        assertFalse(build.contains(BOOT_SCRIPT), build)

        assertEquals(CHECK, commands[3])
        assertEquals(STOP, commands[4], "the check is confirmed stopped before the swap")
        assertEquals(listOf(STOP_TIMEOUT_MS, CHECK_TIMEOUT_MS, STOP_TIMEOUT_MS), host.timeouts)

        val swap = commands[5]
        assertTrue(
            swap.startsWith(
                "rm -rf \"$BACKUP_DIR\" \"$BOOT_SCRIPT_BACKUP\" \"${DaemonBundleInstaller.BOOT_SCRIPT_CREATED}\" " +
                    "\"$LEGACY_BOOT_SCRIPT_BACKUP\" \"$BOOT_SCRIPT_STAGED\" && "
            ),
            "only the previous deploy's backups are cleared, right before the swap: $swap"
        )
        assertTrue(swap.contains("mv \"$DAEMON_DIR\" \"$BACKUP_DIR\""), swap)
        assertTrue(swap.contains("mv \"$STAGING_DIR\" \"$DAEMON_DIR\""), swap)
        assertTrue(
            swap.contains("cp \"$DAEMON_DIR/start-daemon.sh\" \"$BOOT_SCRIPT_STAGED\""),
            "the boot script comes from the checked, root-owned tree, not the app's cache: $swap"
        )
        assertTrue(swap.contains("mv \"$BOOT_SCRIPT_STAGED\" \"$BOOT_SCRIPT\""), swap)
        assertFalse(stageDir.exists(), "the kiosk-side extraction dir is cleaned up")
    }

    @Test
    fun `the start check runs the bundle's check, else the built-in one, as the leader of its own session`() {
        assertTrue(CHECK.contains("cd \"$STAGING_DIR\" || exit 1; "), CHECK)
        assertFalse(CHECK.contains("cd \"$DAEMON_DIR\""), CHECK)
        // setsid from the PATH (toybox, BusyBox), else Magisk's BusyBox; without one the check isn't run.
        assertTrue(
            CHECK.contains(
                "if command -v setsid >/dev/null 2>&1; then set -- setsid; " +
                    "elif [ -x \"/data/adb/magisk/busybox\" ] && \"/data/adb/magisk/busybox\" setsid true >/dev/null 2>&1; then " +
                    "set -- \"/data/adb/magisk/busybox\" setsid; " +
                    "else echo \"start check: no setsid (toybox, BusyBox or Magisk's BusyBox) to run it in a session of its own\" >&2; " +
                    "exit ${DaemonBundleInstaller.NO_SESSION_EXIT_STATUS}; fi; "
            ),
            CHECK
        )
        assertTrue(CHECK.contains("\"\$@\" sh -c '"), CHECK)
        assertTrue(CHECK.contains(" sh \"\$S\" \"$TOKEN\" \"\$boot\" </dev/null & starter=\$!; "), CHECK)
        // The leader needs a boot id, records its session (its own start time, the boot id and the
        // token, in one rename, so a reader never sees half a record), and only then checks that its
        // attempt is recorded, not stopped, and not followed by a newer one.
        val leaderParts = listOf(
            "d=\$1; t=\$2; b=\$3; [ -n \"\$b\" ] || { echo \"start check: no boot id\" >&2; exit ${DaemonBundleInstaller.NO_RECORD_EXIT_STATUS}; }; ",
            "{ [ -n \"\${20}\" ] && echo \"\${20} \$b \$t\" > \"\$d/.new.\$\$\" && mv -f \"\$d/.new.\$\$\" \"\$d/session.\$\$\"; } || ",
            "{ [ -f \"\$d/attempt.\$t\" ] && [ ! -e \"\$d/stopped.\$t\" ]; } || " +
                "{ echo \"start check: stopped before it began\" >&2; exit ${DaemonBundleInstaller.STOPPED_EXIT_STATUS}; }; ",
            "if newer \"\$x\" \"\$t\"; then echo \"start check: a newer update attempt has started\" >&2; " +
                "exit ${DaemonBundleInstaller.STOPPED_EXIT_STATUS}; fi; done; ",
            "if [ -f \"check-daemon.sh\" ]; then sh \"check-daemon.sh\"; " +
                "else ( ${DaemonBundleInstaller.START_CHECK_FALLBACK} ); fi; exit \$?"
        )
        var at = CHECK.indexOf("sh -c '")
        for (part in leaderParts) {
            val next = CHECK.indexOf(part.replace("'", "'\\''"), at)
            assertTrue(next > at, "leader in order, missing: $part\n$CHECK")
            at = next
        }
        assertTrue(CHECK.contains("exit \$?' sh \"\$S\" \"$TOKEN\" \"\$boot\""), CHECK)
        // One deadline for the whole session, and whatever is left of it is stopped at the end.
        assertTrue(CHECK.contains("(sleep ${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC}; "), CHECK)
        // Only its own session: others are the kiosk's stops' to stop.
        assertTrue(
            CHECK.endsWith(
                "[ ! -f \"\$S/session.\$starter\" ] || stop_session \"\$S/session.\$starter\" own || " +
                    "status=${DaemonBundleInstaller.NOT_STOPPED_EXIT_STATUS}; exit \"\$status\""
            ),
            CHECK
        )
        assertFalse(CHECK.contains("stop_sessions ||"), CHECK)
        // `kill -SIG -- -PGID` is a usage error in dash (and BusyBox ash parses it differently): no `--`.
        assertFalse(CHECK.contains("kill -KILL --") || CHECK.contains("kill -0 --") || CHECK.contains("\" -- \"-"), CHECK)
        assertThrows(IllegalArgumentException::class.java) { DaemonBundleInstaller.buildStartCheckCommand("x; reboot") }
        assertThrows(IllegalArgumentException::class.java) { DaemonBundleInstaller.buildStartCheckCommand("testtoken") }
        assertThrows(IllegalArgumentException::class.java) { DaemonBundleInstaller.buildStopCheckCommand("\$(id)") }
        assertThrows(IllegalArgumentException::class.java) { DaemonBundleInstaller.buildPrepareCheckCommand("1x2x3; reboot") }
        // A deploy's token is its time since boot, so a later deploy's is newer.
        assertTrue(DaemonBundleInstaller.newCheckToken(123_456L).startsWith("123x456x"))
    }

    @Test
    fun `the built-in check imports with start-daemon's environment`() {
        val cmd = DaemonBundleInstaller.START_CHECK_FALLBACK
        val termux = "/data/data/com.termux/files/usr"
        assertTrue(cmd.contains("export HOME=\"/data/data/com.termux/files/home\";"), cmd)
        assertTrue(cmd.contains("export PREFIX=\"$termux\";"), cmd)
        assertTrue(cmd.contains("export LD_LIBRARY_PATH=\"$termux/lib:\${LD_LIBRARY_PATH:-}\";"), cmd)
        assertTrue(cmd.contains("export PATH=\"$termux/bin:/data/local/bin:\$PATH\";"), cmd)
        assertTrue(cmd.contains("export PYTHONHOME=\"$termux\";"), cmd)
        assertTrue(cmd.contains("export PYTHONDONTWRITEBYTECODE=1;"), cmd)
        // No limit of its own: the start check's session deadline covers it.
        assertTrue(cmd.endsWith("export PYTHONDONTWRITEBYTECODE=1; exec python3 -c '$IMPORTS'"), cmd)
        // The shell scripts are syntax-checked with the system shell, before Termux's PATH is exported.
        // Also with Magisk's BusyBox sh, which Magisk runs the boot script with, when it is there.
        val shellCheck = "for f in start-daemon.sh supervise-daemon.sh; do [ -f \"\$f\" ] || continue; " +
            "if ! sh -n \"\$f\"; then echo \"\$f: shell syntax check failed\" >&2; exit 1; fi; " +
            "if [ -x \"/data/adb/magisk/busybox\" ] && ! \"/data/adb/magisk/busybox\" sh -n \"\$f\"; then " +
            "echo \"\$f: shell syntax check failed (Magisk BusyBox sh)\" >&2; exit 1; fi; done; "
        assertTrue(cmd.contains(shellCheck), cmd)
        assertTrue(cmd.indexOf(shellCheck) < cmd.indexOf("export PATH="), cmd)
    }

    @Test
    fun `the built-in check mirrors the environment start-daemon sh exports`() {
        val startDaemon = locateDaemonFile("start-daemon.sh").readText().replace("\r\n", "\n")
        val exports = startDaemon.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("export ") }
            .toList()
        assertEquals(5, exports.size, "start-daemon.sh exports: $exports")
        for (export in exports) {
            assertTrue(
                DaemonBundleInstaller.START_CHECK_FALLBACK.contains("$export;"),
                "start check is missing `$export`"
            )
        }
        assertTrue(startDaemon.contains("python3 -m src.main"), "the daemon still starts as src.main")
    }

    @Test
    fun `deployBundle refuses a bundle that fails the start check and keeps the live daemon`(@TempDir tmpDir: Path) = runBlocking {
        val traceback = """
            Traceback (most recent call last):
              File "<string>", line 1, in <module>
              File "/data/swonal/packages/tonal-daemon.new/src/main.py", line 3
                def broken(
                          ^
            SyntaxError: invalid syntax
        """.trimIndent()
        val host = RecordingDeployHost(checkResult = RootShell.CommandResult(1, "", traceback))

        val result = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "the new version failed its start check (SyntaxError: invalid syntax); the installed version was kept",
                retryable = false
            ),
            result
        )
        assertRefusedWithoutTouchingLiveDaemon(host)
        assertTrue(host.errors.single().contains(traceback), "the full traceback is logged: ${host.errors}")
    }

    @Test
    fun `deployBundle refuses a bundle whose start check times out`(@TempDir tmpDir: Path) = runBlocking {
        val expected = DaemonBundleInstaller.DeployResult.Failed(
            "the new version failed its start check (it did not finish loading within " +
                "${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC} s); the installed version was kept"
        )

        // The check's deadline stopped its session...
        val shellTimeout = RecordingDeployHost(checkResult = RootShell.CommandResult(124, "", ""))
        val first = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage1").toFile(),
            shellTimeout
        )
        assertEquals(expected, first)
        assertRefusedWithoutTouchingLiveDaemon(shellTimeout)

        // ...or su never returned and the kiosk gave up.
        val kioskTimeout = RecordingDeployHost(checkResult = null)
        val second = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage2").toFile(),
            kioskTimeout
        )
        assertEquals(expected, second)
        assertRefusedWithoutTouchingLiveDaemon(kioskTimeout)
    }

    @Test
    fun `deployBundle reports the exit status when a failed start check prints nothing`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(checkResult = RootShell.CommandResult(127, "", ""))

        val result = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "the new version failed its start check (exit 127); the installed version was kept",
                retryable = false
            ),
            result
        )
        assertRefusedWithoutTouchingLiveDaemon(host)
    }

    @Test
    fun `a start check failure that is not a Python error names its exit status`(@TempDir tmpDir: Path) = runBlocking {
        // A crash or a missing python3 leaves an unrelated last line (here a Termux linker warning).
        val host = RecordingDeployHost(
            checkResult = RootShell.CommandResult(139, "", "WARNING: linker: libpython3.8.so: unused DT entry")
        )

        val result = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "the new version failed its start check (exit 139: WARNING: linker: libpython3.8.so: unused DT entry); " +
                    "the installed version was kept",
                retryable = false
            ),
            result
        )
        assertRefusedWithoutTouchingLiveDaemon(host)
    }

    @Test
    fun `a failed shell syntax check is named and long details are shortened`(@TempDir tmpDir: Path) = runBlocking {
        val shellCheck = RecordingDeployHost(
            checkResult = RootShell.CommandResult(
                1,
                "",
                "start-daemon.sh[12]: syntax error: 'fi' unexpected\nstart-daemon.sh: shell syntax check failed"
            )
        )
        val first = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage1").toFile(),
            shellCheck
        )
        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "the new version failed its start check (start-daemon.sh: shell syntax check failed); " +
                    "the installed version was kept",
                retryable = false
            ),
            first
        )
        assertRefusedWithoutTouchingLiveDaemon(shellCheck)

        // Only stdout, and far too long for the update screen.
        val longLine = "ModuleNotFoundError: " + String(CharArray(500) { 'x' })
        val stdoutOnly = RecordingDeployHost(checkResult = RootShell.CommandResult(1, longLine, ""))
        val second = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage2").toFile(),
            stdoutOnly
        )
        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "the new version failed its start check (${longLine.take(200)}); the installed version was kept",
                retryable = false
            ),
            second
        )
    }

    @Test
    fun `a cancelled deploy removes the staged tree and stays cancelled`(@TempDir tmpDir: Path) {
        lateinit var job: Job
        var result: DaemonBundleInstaller.DeployResult? = null
        val host = RecordingDeployHost(onCheck = { job.cancel() })

        runBlocking {
            job = launch {
                result = deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)
            }
            job.join()
        }

        assertTrue(job.isCancelled)
        assertNull(result, "a cancel is not turned into a result")
        // The check is stopped, and only then the staged tree removed, although the job is cancelled.
        assertRefusedWithoutTouchingLiveDaemon(host)
    }

    @Test
    fun `a cancelled deploy whose check can't be confirmed stopped leaves the staged tree alone`(@TempDir tmpDir: Path) {
        lateinit var job: Job
        val host = RecordingDeployHost(
            onCheck = { job.cancel() },
            stopResult = { n -> if (n == 2) RootShell.CommandResult(1, "", "start check session 4242 is still running after SIGKILL") else ok() }
        )

        runBlocking {
            job = launch { deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host) }
            job.join()
        }

        assertTrue(job.isCancelled)
        assertEquals(listOf(CHECK, STOP), host.commands.drop(3), "no cleanup while the check may still run")
        assertTrue(host.errors.any { it.contains("still running after SIGKILL") }, host.errors.toString())
        assertTrue(host.errors.any { it.contains("Left $STAGING_DIR in place") }, host.errors.toString())
    }

    @Test
    fun `a check the kiosk stopped waiting for is stopped before the staged tree is removed`(@TempDir tmpDir: Path) = runBlocking {
        val stopped = RecordingDeployHost(checkResult = null)
        deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage1").toFile(), stopped)
        assertRefusedWithoutTouchingLiveDaemon(stopped)

        // If it can't be confirmed stopped, nothing touches the staged tree; the next deploy stops it first.
        val stuck = RecordingDeployHost(checkResult = null, stopResult = { n -> if (n == 2) null else ok() })
        val result = deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage2").toFile(), stuck)

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "the new version's start check could not be stopped; the installed version was kept, " +
                    "and the next update stops it first (restarting the Tonal stops it)"
            ),
            result
        )
        assertEquals(listOf(CHECK, STOP), stuck.commands.drop(3))
        assertEquals(listOf(STOP_TIMEOUT_MS, CHECK_TIMEOUT_MS, STOP_TIMEOUT_MS), stuck.timeouts)
    }

    @Test
    fun `a deploy doesn't touch the staging tree while an earlier check can't be stopped`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(stopResult = { RootShell.CommandResult(1, "", "start check session 77 is still running after SIGKILL") })

        val result = deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "a start check from an earlier update could not be stopped; the installed version was kept " +
                    "(restarting the Tonal stops it)"
            ),
            result
        )
        assertEquals(listOf("[ -d \"$DAEMON_DIR\" ]", PREPARE), host.commands, "no build, check or cleanup")
    }

    @Test
    fun `a check that can't get a session of its own is refused without retry`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(
            checkResult = RootShell.CommandResult(
                DaemonBundleInstaller.NO_SESSION_EXIT_STATUS,
                "",
                "start check: no setsid (toybox, BusyBox or Magisk's BusyBox) to run it in a session of its own"
            )
        )

        val result = deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "could not run the start check in a session of its own (exit 120: start check: no setsid " +
                    "(toybox, BusyBox or Magisk's BusyBox) to run it in a session of its own); the installed version was kept",
                retryable = false
            ),
            result
        )
        assertRefusedWithoutTouchingLiveDaemon(host)
    }

    @Test
    fun `a bundle without the daemon's sources is refused without retry and nothing is staged`(@TempDir tmpDir: Path) = runBlocking {
        val tarGz = File.createTempFile("swonal-tonal-daemon", ".tar.gz", tmpDir.toFile())
        writeSimpleTarGz(tarGz, listOf("src/main.py" to "print('ok')\n".toByteArray()))
        val host = RecordingDeployHost()

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed("Daemon bundle missing required source files", retryable = false),
            deploy(tarGz, tmpDir.resolve("stage").toFile(), host)
        )
        assertEquals(listOf("[ -d \"$DAEMON_DIR\" ]"), host.commands)
    }

    @Test
    fun `a killed or unrunnable start check is reported as such and can be retried`(@TempDir tmpDir: Path) = runBlocking {
        val killed = RecordingDeployHost(checkResult = RootShell.CommandResult(137, "", "Killed"))
        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "the new version's start check was killed (exit 137: out of time or memory); the installed version was kept"
            ),
            deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage1").toFile(), killed)
        )
        assertRefusedWithoutTouchingLiveDaemon(killed)

        val noSu = RecordingDeployHost(
            checkResult = RootShell.CommandResult(RootShell.EXEC_FAILED, "", "Cannot run program \"su\"")
        )
        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "could not run the start check as root (exit -1: Cannot run program \"su\"); the installed version was kept"
            ),
            deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage2").toFile(), noSu)
        )
        assertRefusedWithoutTouchingLiveDaemon(noSu)
    }

    @Test
    fun `a start check that was stopped, couldn't record its session or ran out of time can be retried`(@TempDir tmpDir: Path) = runBlocking {
        val interrupted = listOf(
            DaemonBundleInstaller.NOT_STOPPED_EXIT_STATUS to "start check session 4242 is still running after SIGKILL",
            DaemonBundleInstaller.STOPPED_EXIT_STATUS to "start check: stopped before it began",
            DaemonBundleInstaller.NO_RECORD_EXIT_STATUS to "start check: could not record its session"
        )
        for ((index, case) in interrupted.withIndex()) {
            val (status, stderr) = case
            val host = RecordingDeployHost(checkResult = RootShell.CommandResult(status, "", stderr))

            val result = deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage$index").toFile(), host)

            assertTrue(result is DaemonBundleInstaller.DeployResult.Failed, "$status: $result")
            result as DaemonBundleInstaller.DeployResult.Failed
            assertTrue(result.message.startsWith("the start check did not run to the end ("), "$status: ${result.message}")
            assertTrue(result.message.contains(stderr), "$status: ${result.message}")
            assertTrue(result.retryable, "$status is the update's problem, not the release's")
            assertRefusedWithoutTouchingLiveDaemon(host)
        }

        // SIGTERM from the deadline whose marker could not be written is still the deadline.
        val terminated = RecordingDeployHost(checkResult = RootShell.CommandResult(143, "", "Terminated"))
        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "the new version failed its start check (it did not finish loading within " +
                    "${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC} s); the installed version was kept"
            ),
            deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage-term").toFile(), terminated)
        )
        assertRefusedWithoutTouchingLiveDaemon(terminated)
    }

    @Test
    fun `an update cancelled during the swap puts the previous daemon back`(@TempDir tmpDir: Path) {
        lateinit var job: Job
        val host = RecordingDeployHost(onSwap = { job.cancel() })

        runBlocking {
            job = launch {
                deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)
            }
            job.join()
        }

        assertTrue(job.isCancelled)
        assertEquals(
            listOf(
                CHECK,
                STOP,
                DaemonBundleInstaller.buildSwapCommand(),
                DaemonBundleInstaller.ROLLBACK_COMMAND,
                "rm -rf \"$STAGING_DIR\""
            ),
            host.commands.drop(3),
            "the swap finishes, then is rolled back because the APK won't be installed"
        )
    }

    @Test
    fun `a cancel during the swap whose rollback fails keeps every tree and doesn't claim a restore`(@TempDir tmpDir: Path) {
        lateinit var job: Job
        var cancelMessage: String? = null
        var cancel: CancellationException? = null
        val host = RecordingDeployHost(
            onSwap = { job.cancel() },
            rollbackResult = RootShell.CommandResult(1, "", "rollback: could not put the previous daemon tree back")
        )

        runBlocking {
            job = launch {
                try {
                    deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)
                } catch (e: CancellationException) {
                    cancelMessage = e.message
                    cancel = e
                    throw e
                }
            }
            job.join()
        }

        assertTrue(job.isCancelled)
        assertEquals(
            listOf(CHECK, STOP, DaemonBundleInstaller.buildSwapCommand(), DaemonBundleInstaller.ROLLBACK_COMMAND),
            host.commands.drop(3),
            "nothing is removed after a failed rollback: the trees left are needed for manual recovery"
        )
        assertEquals("Daemon deploy cancelled; putting the previous daemon back failed", cancelMessage)
        // The update reads this to keep the motor locked until reboot and keep the pending-install record.
        assertTrue(cancel is DaemonBundleInstaller.RestoreFailedCancellation, cancel.toString())
        assertTrue(host.errors.any { it.contains("could not put the previous daemon tree back") }, host.errors.toString())
        assertNotNull(AppUpdateManager.updatesBlockedUntilRestart(), "another update's swap would delete the kept backup")
        AppUpdateManager.clearUpdatesBlockedForTest()
    }

    @Test
    fun `rollbackBackup times out via runWithTimeout and reports unconfirmed restore`() = runBlocking {
        val host = RecordingDeployHost(rollbackResult = null)

        val restored = DaemonBundleInstaller.rollbackBackup(host, timeoutMs = 12_000L)

        assertFalse(restored)
        assertEquals(listOf(DaemonBundleInstaller.ROLLBACK_COMMAND), host.commands)
        assertEquals(listOf(12_000L), host.timeouts)
        assertTrue(host.errors.any { it.contains("timed out") && it.contains("unconfirmed") }, host.errors.toString())
    }

    @Test
    fun `a failed swap is reported and the staged tree removed`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(swapResult = RootShell.CommandResult(1, "", "mv: Permission denied"))

        val result = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(DaemonBundleInstaller.DeployResult.Failed("Daemon deploy failed: mv: Permission denied"), result)
        assertEquals(7, host.commands.size, host.commands.toString())
        assertEquals(listOf(CHECK, STOP), host.commands.subList(3, 5))
        assertTrue(host.commands[5].contains("mv \"$DAEMON_DIR\" \"$BACKUP_DIR\""), host.commands[5])
        assertEquals("rm -rf \"$STAGING_DIR\"", host.commands[6])
    }

    @Test
    fun `a failed swap that couldn't put the previous tree back stops the update and keeps every tree`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(
            swapResult = RootShell.CommandResult(DaemonBundleInstaller.RESTORE_FAILED_EXIT_STATUS, "", "mv: cannot move")
        )

        val result = deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(DaemonBundleInstaller.NEEDS_RESTORE_MESSAGE, retryable = false, needsRestore = true),
            result
        )
        assertTrue(host.commands.last().contains("mv \"$DAEMON_DIR\" \"$BACKUP_DIR\""), "nothing runs after the swap: ${host.commands}")
        assertTrue(host.commands.none { it == "rm -rf \"$STAGING_DIR\"" }, "the staged tree is kept: ${host.commands}")
    }

    @Test
    fun `a swap that ends any other way than exit 1 is not taken as clean, and keeps every tree`(@TempDir tmpDir: Path) = runBlocking {
        // Only exit 1 proves the previous tree is in place: -1 (su not started, or its result not read),
        // 137 / 143 (su killed, maybe between the two moves), or any other code leaves it unknown.
        for (exit in listOf(-1, 2, 126, 127, 137, 143, 255)) {
            val host = RecordingDeployHost(swapResult = RootShell.CommandResult(exit, "", "killed"))

            val result = deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage$exit").toFile(), host)

            assertEquals(
                DaemonBundleInstaller.DeployResult.Failed(DaemonBundleInstaller.SWAP_UNKNOWN_MESSAGE, retryable = false, needsRestore = true),
                result,
                "exit $exit"
            )
            assertTrue(host.commands.last().contains("mv \"$DAEMON_DIR\" \"$BACKUP_DIR\""), "exit $exit: nothing runs after the swap: ${host.commands}")
            assertTrue(host.commands.none { it == "rm -rf \"$STAGING_DIR\"" }, "exit $exit: the staged tree is kept: ${host.commands}")
        }
    }

    @Test
    fun `swap command exits RESTORE_FAILED when it can't put the previous tree back, and deletes nothing`(@TempDir tmpDir: Path) {
        val chown = "chown 0:0 \"$BOOT_SCRIPT_STAGED\""
        val swap = DaemonBundleInstaller.buildSwapCommand()

        // The new tree can't be moved in, and the previous one can't be moved back.
        val noMoveIn = FakeDevice(tmpDir.resolve("a"))
        val first = noMoveIn.run(failMv("*/tonal-daemon.new", "*/tonal-daemon.bak") + swap.replace(chown, "true"))
        assertEquals(DaemonBundleInstaller.RESTORE_FAILED_EXIT_STATUS, first.exitCode, first.output)
        assertFalse(noMoveIn.file(DAEMON_DIR).exists())
        assertEquals("old", noMoveIn.read(BACKUP_DIR, "marker"))
        assertEquals("new", noMoveIn.read(STAGING_DIR, "marker"))
        assertEquals("old boot", noMoveIn.read(BOOT_SCRIPT))

        // The boot script can't be prepared, and the previous tree can't be moved back.
        val noBootScript = FakeDevice(tmpDir.resolve("b"))
        val second = noBootScript.run(failMv("*/tonal-daemon.bak") + swap.replace(chown, "false"))
        assertEquals(DaemonBundleInstaller.RESTORE_FAILED_EXIT_STATUS, second.exitCode, second.output)
        assertFalse(noBootScript.file(DAEMON_DIR).exists())
        assertEquals("old", noBootScript.read(BACKUP_DIR, "marker"))
        assertEquals("new", noBootScript.read(STAGING_DIR, "marker"))
        assertEquals("old boot", noBootScript.read(BOOT_SCRIPT))

        // A failure whose undo worked is the usual retryable failure.
        val undone = FakeDevice(tmpDir.resolve("c"))
        val third = undone.runSwap(failBootScriptPrep = true)
        assertEquals(1, third.exitCode, third.output)
        assertEquals("old", undone.read(DAEMON_DIR, "marker"))
    }

    @Test
    fun `the staged tree includes the bundle's check script`() {
        val build = DaemonBundleInstaller.buildStagingCommand("/stage")
        assertTrue(
            build.contains("([ ! -f \"/stage/check-daemon.sh\" ] || cp \"/stage/check-daemon.sh\" \"$STAGING_DIR/check-daemon.sh\")"),
            build
        )
    }

    @Test
    fun `swap command installs the new tree and boot script and keeps both backups`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)

        val run = dev.runSwap(failBootScriptPrep = false)

        assertEquals(0, run.exitCode, run.output)
        assertEquals("new", dev.read(DAEMON_DIR, "marker"))
        assertEquals("old", dev.read(BACKUP_DIR, "marker"))
        assertFalse(dev.file(STAGING_DIR).exists())
        assertEquals("new boot", dev.read(BOOT_SCRIPT))
        assertEquals("old boot", dev.read(BOOT_SCRIPT_BACKUP))
        assertFalse(dev.file(BOOT_SCRIPT_STAGED).exists())
        assertFalse(dev.file(LEGACY_BOOT_SCRIPT_BACKUP).exists(), "a leftover backup Magisk would run at boot is removed")
        assertEquals(listOf("98-swonal-daemon.sh"), dev.file("/data/adb/service.d").list()!!.toList())
    }

    @Test
    fun `swap command undoes the tree swap when the boot script can't be prepared`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)

        val run = dev.runSwap(failBootScriptPrep = true)

        assertTrue(run.exitCode != 0, run.output)
        assertEquals("old", dev.read(DAEMON_DIR, "marker"), "the old tree is live again")
        assertEquals("new", dev.read(STAGING_DIR, "marker"), "the new tree is back in staging for cleanup")
        assertFalse(dev.file(BACKUP_DIR).exists())
        assertEquals("old boot", dev.read(BOOT_SCRIPT), "the boot script is untouched")
        assertFalse(dev.file(BOOT_SCRIPT_BACKUP).exists())
        assertFalse(dev.file(BOOT_SCRIPT_STAGED).exists())
        assertFalse(dev.file(DaemonBundleInstaller.BOOT_SCRIPT_CREATED).exists())
    }

    @Test
    fun `swap command leaves the boot script alone when the new tree has none`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir, newBootScript = false)

        val run = dev.runSwap(failBootScriptPrep = false)

        assertEquals(0, run.exitCode, run.output)
        assertEquals("new", dev.read(DAEMON_DIR, "marker"))
        assertEquals("old boot", dev.read(BOOT_SCRIPT))
        assertFalse(dev.file(BOOT_SCRIPT_BACKUP).exists(), "nothing to roll back for the boot script")
    }

    @Test
    fun `swap command installs a boot script on a device that had none`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir, oldBootScript = false)

        val run = dev.runSwap(failBootScriptPrep = false)

        assertEquals(0, run.exitCode, run.output)
        assertEquals("new boot", dev.read(BOOT_SCRIPT))
        assertFalse(dev.file(BOOT_SCRIPT_BACKUP).exists())
        assertTrue(dev.file(DaemonBundleInstaller.BOOT_SCRIPT_CREATED).exists(), "the swap records that it created it")
    }

    @Test
    fun `rollback removes a boot script the swap created on a device that had none`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir, oldBootScript = false)
        assertEquals(0, dev.runSwap(failBootScriptPrep = false).exitCode)

        val run = dev.run(DaemonBundleInstaller.ROLLBACK_COMMAND.replace("chmod 0700", "true"))

        assertEquals(0, run.exitCode, run.output)
        assertEquals("old", dev.read(DAEMON_DIR, "marker"))
        assertFalse(dev.file(BOOT_SCRIPT).exists(), "the previous daemon had no boot script, so it has none again")
        assertFalse(dev.file(DaemonBundleInstaller.BOOT_SCRIPT_CREATED).exists())
    }

    @Test
    fun `rollback leaves a boot script the swap didn't replace alone`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir, newBootScript = false)
        assertEquals(0, dev.runSwap(failBootScriptPrep = false).exitCode)
        assertFalse(dev.file(DaemonBundleInstaller.BOOT_SCRIPT_CREATED).exists())

        val run = dev.run(DaemonBundleInstaller.ROLLBACK_COMMAND.replace("chmod 0700", "true"))

        assertEquals(0, run.exitCode, run.output)
        assertEquals("old", dev.read(DAEMON_DIR, "marker"))
        assertEquals("old boot", dev.read(BOOT_SCRIPT))
    }

    @Test
    fun `rollback after a swap restores the previous tree and boot script`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        assertEquals(0, dev.runSwap(failBootScriptPrep = false).exitCode)

        val run = dev.run(DaemonBundleInstaller.ROLLBACK_COMMAND.replace("chmod 0700", "true"))

        assertEquals(0, run.exitCode, run.output)
        assertEquals("old", dev.read(DAEMON_DIR, "marker"))
        assertFalse(dev.file(BACKUP_DIR).exists())
        assertFalse(dev.file(STAGING_DIR).exists())
        assertEquals("old boot", dev.read(BOOT_SCRIPT))
        assertFalse(dev.file(BOOT_SCRIPT_BACKUP).exists())
    }

    @Test
    fun `a rollback that can't restore the previous tree puts the new one back and stops before the boot script`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        assertEquals(0, dev.runSwap(failBootScriptPrep = false).exitCode)

        val run = dev.run(failMv("*/tonal-daemon.bak") + DaemonBundleInstaller.ROLLBACK_COMMAND.replace("chmod 0700", "true"))

        assertTrue(run.exitCode != 0, run.output)
        assertTrue(run.output.contains("could not put the previous daemon tree back"), run.output)
        assertEquals("new", dev.read(DAEMON_DIR, "marker"), "the new tree is live again, not a missing daemon")
        assertEquals("old", dev.read(BACKUP_DIR, "marker"), "the previous tree is kept for manual recovery")
        assertFalse(dev.file(STAGING_DIR).exists())
        assertEquals("new boot", dev.read(BOOT_SCRIPT), "the boot script still matches the live tree")
        assertEquals("old boot", dev.read(BOOT_SCRIPT_BACKUP))
    }

    @Test
    fun `a rollback that can restore neither tree deletes neither`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        assertEquals(0, dev.runSwap(failBootScriptPrep = false).exitCode)

        val run = dev.run(failMv("*/tonal-daemon.bak", "*/tonal-daemon.new") + DaemonBundleInstaller.ROLLBACK_COMMAND.replace("chmod 0700", "true"))

        assertTrue(run.exitCode != 0, run.output)
        assertFalse(dev.file(DAEMON_DIR).exists())
        assertEquals("new", dev.read(STAGING_DIR, "marker"), "the new tree is kept where the rollback moved it")
        assertEquals("old", dev.read(BACKUP_DIR, "marker"))
        assertEquals("new boot", dev.read(BOOT_SCRIPT))
        assertEquals("old boot", dev.read(BOOT_SCRIPT_BACKUP))
    }

    @Test
    fun `a rollback fails without changing anything when it has no previous tree or can't move the new one aside`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        assertEquals(0, dev.runSwap(failBootScriptPrep = false).exitCode)

        val stuck = dev.run(failMv("*/tonal-daemon") + DaemonBundleInstaller.ROLLBACK_COMMAND.replace("chmod 0700", "true"))
        assertTrue(stuck.exitCode != 0, stuck.output)
        assertEquals("new", dev.read(DAEMON_DIR, "marker"))
        assertEquals("old", dev.read(BACKUP_DIR, "marker"))
        assertEquals("new boot", dev.read(BOOT_SCRIPT))

        assertTrue(dev.file(BACKUP_DIR).deleteRecursively())
        val noBackup = dev.run(DaemonBundleInstaller.ROLLBACK_COMMAND.replace("chmod 0700", "true"))
        assertTrue(noBackup.exitCode != 0, noBackup.output)
        assertEquals("new", dev.read(DAEMON_DIR, "marker"))
        assertEquals("new boot", dev.read(BOOT_SCRIPT))
        assertEquals("old boot", dev.read(BOOT_SCRIPT_BACKUP))
    }

    /** A shell `mv` that fails when its source matches one of [patterns] (`case` patterns). */
    private fun failMv(vararg patterns: String): String =
        "mv() { case \"\$1\" in ${patterns.joinToString("|")}) echo \"mv: cannot move \$1\" >&2; return 1;; esac; command mv \"\$@\"; }; "

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a hanging check and its child are stopped at the deadline`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "sleep 300 &\necho \$! > child.pid\nwait\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)
        val deadline = "(sleep ${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC}; "
        assertTrue(CHECK.contains(deadline), CHECK)

        val run = dev.run(CHECK.replace(deadline, "(sleep 20; "), bin, waitSec = 180)

        assertEquals(124, run.exitCode, "the deadline stopped the check: ${run.output}")
        assertFalse(dev.isRunning(dev.read(STAGING_DIR, "child.pid")), "the check's child is gone too")
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `stopping a running check kills its whole session and returns once it is gone`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "sleep 300 &\necho \$! > child.pid\nwait\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)
        val check = dev.start(CHECK, bin)
        try {
            val childPid = dev.file(STAGING_DIR).resolve("child.pid")
            val started = System.nanoTime()
            while (!(childPid.isFile && childPid.readText().isNotBlank() && dev.sessions().isNotEmpty())) {
                assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 120, "the check didn't start")
                Thread.sleep(200)
            }

            // What the kiosk runs when the update is cancelled or it stops waiting, before it removes the tree.
            val stop = dev.run(STOP, bin, waitSec = 120)

            assertEquals(0, stop.exitCode, stop.output)
            assertFalse(dev.isRunning(childPid.readText()), "the check's child is gone when the stop returns")
            assertEquals(emptyList<String>(), dev.sessions())
            assertTrue(check.waitFor(60, TimeUnit.SECONDS), "the start check command ends too")
            assertTrue(check.exitValue() != 0, "a stopped check doesn't pass")
        } finally {
            check.destroy()
        }
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `whatever a passing check leaves running is stopped before it returns`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "sleep 300 &\necho \$! > child.pid\nexit 0\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)

        val run = dev.run(CHECK, bin, waitSec = 180)

        assertEquals(0, run.exitCode, run.output)
        assertFalse(dev.isRunning(dev.read(STAGING_DIR, "child.pid")))
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a check that a stop came before doesn't start`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "echo ran > ran.txt\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)
        assertEquals(0, dev.run(STOP, bin).exitCode)

        val run = dev.run(CHECK, bin, waitSec = 180)

        assertEquals(DaemonBundleInstaller.STOPPED_EXIT_STATUS, run.exitCode, run.output)
        assertTrue(run.output.contains("start check: stopped before it began"), run.output)
        assertFalse(File(dev.file(STAGING_DIR), "ran.txt").exists(), "nothing of the bundle ran")
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `an older attempt's check doesn't start once a newer attempt is prepared`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "echo ran > ran.txt\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)
        assertEquals(0, dev.run(DaemonBundleInstaller.buildPrepareCheckCommand(NEWER_TOKEN), bin).exitCode)

        val run = dev.run(CHECK, bin, waitSec = 180)

        assertEquals(DaemonBundleInstaller.STOPPED_EXIT_STATUS, run.exitCode, run.output)
        assertFalse(File(dev.file(STAGING_DIR), "ran.txt").exists(), "nothing of the bundle ran")
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a check doesn't start while a newer attempt is recorded, even with its own attempt still recorded`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "echo ran > ran.txt\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)
        // As if the newer attempt's prepare had recorded it but not yet cleaned up older attempts.
        File(dev.file(STATE_DIR), "attempt.$NEWER_TOKEN").writeText(dev.read(BOOT_ID) + "\n")

        val run = dev.run(CHECK, bin, waitSec = 180)

        assertEquals(DaemonBundleInstaller.STOPPED_EXIT_STATUS, run.exitCode, run.output)
        assertTrue(run.output.contains("start check: a newer update attempt has started"), run.output)
        assertFalse(File(dev.file(STAGING_DIR), "ran.txt").exists(), "nothing of the bundle ran")
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    fun `a prepare keeps the markers of newer attempts and markers it can't read`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val state = dev.file(STATE_DIR).apply { mkdirs() }
        // A newer attempt's stop that is still writing its marker, and an older attempt's markers.
        File(state, "stopped.$NEWER_TOKEN").writeText("")
        File(state, "attempt.$OLDER_TOKEN").writeText(dev.read(BOOT_ID) + "\n")
        File(state, "stopped.$OLDER_TOKEN").writeText(dev.read(BOOT_ID) + "\n")

        val run = dev.run(PREPARE)

        assertEquals(0, run.exitCode, run.output)
        assertTrue(File(state, "stopped.$NEWER_TOKEN").exists(), "never removed while it can't be read")
        assertFalse(File(state, "attempt.$OLDER_TOKEN").exists())
        assertFalse(File(state, "stopped.$OLDER_TOKEN").exists())
        assertTrue(File(state, "attempt.$TOKEN").exists())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a late prepare from an older attempt changes nothing for the newer one`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "echo ran > ran.txt\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)

        val stale = dev.run(DaemonBundleInstaller.buildPrepareCheckCommand(OLDER_TOKEN), bin)

        assertEquals(1, stale.exitCode, stale.output)
        assertTrue(stale.output.contains("a newer update attempt has started"), stale.output)
        assertFalse(File(dev.file(STATE_DIR), "attempt.$OLDER_TOKEN").exists(), "it records nothing")
        val run = dev.run(CHECK, bin, waitSec = 180)
        assertEquals(0, run.exitCode, "the newer attempt's check still runs: ${run.output}")
        assertTrue(File(dev.file(STAGING_DIR), "ran.txt").exists())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a late prepare or stop from an older attempt leaves the newer attempt's running check alone`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "sleep 300 &\necho \$! > child.pid\nwait\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)
        val check = dev.start(CHECK, bin)
        try {
            val childPid = dev.file(STAGING_DIR).resolve("child.pid")
            val started = System.nanoTime()
            while (!(childPid.isFile && childPid.readText().isNotBlank() && dev.sessions().isNotEmpty())) {
                assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 120, "the check didn't start")
                Thread.sleep(200)
            }

            val stalePrepare = dev.run(DaemonBundleInstaller.buildPrepareCheckCommand(OLDER_TOKEN), bin, waitSec = 120)
            val staleStop = dev.run(DaemonBundleInstaller.buildStopCheckCommand(OLDER_TOKEN), bin, waitSec = 120)

            assertEquals(1, stalePrepare.exitCode, stalePrepare.output)
            assertEquals(0, staleStop.exitCode, "nothing of its own to stop: ${staleStop.output}")
            assertTrue(dev.isRunning(childPid.readText()), "the newer check is still running")
            assertEquals(1, dev.sessions().size, dev.sessions().toString())
            assertFalse(check.waitFor(1, TimeUnit.SECONDS), "the newer check is still running")

            // Also when the older prepare doesn't see the newer attempt's marker (as when both
            // prepares run at once): it records itself, but skips the newer attempt's session.
            assertTrue(File(dev.file(STATE_DIR), "attempt.$TOKEN").delete())
            val racingPrepare = dev.run(DaemonBundleInstaller.buildPrepareCheckCommand(OLDER_TOKEN), bin, waitSec = 120)
            assertEquals(0, racingPrepare.exitCode, racingPrepare.output)
            assertTrue(dev.isRunning(childPid.readText()), "a prepare never signals a newer attempt's session")
            assertEquals(1, dev.sessions().size, dev.sessions().toString())

            // The control: its own attempt's stop does stop it.
            val stop = dev.run(STOP, bin, waitSec = 120)
            assertEquals(0, stop.exitCode, stop.output)
            assertFalse(dev.isRunning(childPid.readText()))
            assertEquals(emptyList<String>(), dev.sessions())
            assertTrue(check.waitFor(60, TimeUnit.SECONDS), "the start check command ends too")
        } finally {
            check.destroy()
        }
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `without a boot id nothing is prepared, started or stopped`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "echo ran > ran.txt\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)
        assertTrue(dev.file(BOOT_ID).delete())

        val prepare = dev.run(PREPARE, bin)
        val run = dev.run(CHECK, bin, waitSec = 180)
        val stop = dev.run(STOP, bin)

        assertEquals(1, prepare.exitCode, prepare.output)
        assertTrue(prepare.output.contains("start check: no boot id"), prepare.output)
        assertEquals(DaemonBundleInstaller.NO_RECORD_EXIT_STATUS, run.exitCode, run.output)
        assertFalse(File(dev.file(STAGING_DIR), "ran.txt").exists(), "nothing of the bundle ran")
        assertEquals(1, stop.exitCode, "a stop can't tell this boot's records from others': ${stop.output}")
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `without setsid the check isn't run, and Magisk's BusyBox setsid is used when there is one`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "echo ran > ran.txt\n")
        val ran = File(dev.file(STAGING_DIR), "ran.txt")
        val noSetsid = CHECK.replace("command -v setsid ", "command -v no-such-setsid ")
        assertTrue(noSetsid != CHECK, CHECK)
        assertEquals(0, dev.run(PREPARE, bin).exitCode)

        val refused = dev.run(noSetsid, bin, waitSec = 120)

        assertEquals(DaemonBundleInstaller.NO_SESSION_EXIT_STATUS, refused.exitCode, refused.output)
        assertTrue(refused.output.contains("no setsid (toybox, BusyBox or Magisk's BusyBox)"), refused.output)
        assertFalse(ran.exists(), "not run without a session of its own")

        // A BusyBox that only knows setsid (handing over to this machine's).
        dev.file("/data/adb/magisk/busybox").apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\n[ \"\$1\" = setsid ] || exit 127\nshift\nexec setsid \"\$@\"\n")
            setExecutable(true)
        }
        val viaBusyBox = dev.run(noSetsid, bin, waitSec = 180)

        assertEquals(0, viaBusyBox.exitCode, viaBusyBox.output)
        assertTrue(ran.exists(), "run in a session from Magisk's BusyBox")
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    fun `a stop that can't confirm a session is gone fails and keeps its record`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        assertEquals(
            0,
            dev.run(
                "mkdir -p \"$STATE_DIR\" && echo \"1 \$(cat /proc/sys/kernel/random/boot_id 2>/dev/null) $TOKEN\" > \"$STATE_DIR/session.4194305\""
            ).exitCode
        )
        // As if the session survived SIGKILL (and without signalling anything on this machine).
        val kill = "kill -KILL \"-\$g\" 2>/dev/null;"
        val wait = "while kill -0 \"-\$g\" 2>/dev/null && [ \"\$i\" -lt 10 ]"
        val confirm = "if kill -0 \"-\$g\" 2>/dev/null; then"
        // (An id no process can have: above Linux's highest pid_max, so its leader is "gone" too.)
        val leaderless = "elif [ -z \"\$own\" ]; then"
        assertTrue(STOP.contains(kill) && STOP.contains(wait) && STOP.contains(confirm) && STOP.contains(leaderless), STOP)

        val run = dev.run(
            STOP.replace(kill, "true;").replace(wait, "while [ \"\$i\" -lt 1 ]").replace(confirm, "if true; then")
                .replace(leaderless, "elif false; then")
        )

        assertEquals(1, run.exitCode, run.output)
        assertTrue(run.output.contains("start check session 4194305 is still running after SIGKILL"), run.output)
        assertEquals(listOf("session.4194305"), dev.sessions(), "kept, so the next deploy stops it first")
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a session whose leader is gone is only signalled by the check that reaped it`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        val sessions = STOP.substringBefore("failed=0; ")
        assertTrue(sessions.contains("stop_session() {"), sessions)
        val r = "/data/swonal/packages/leader-ready"

        val run = dev.run(
            "rm -f \"$r\"; boot=\$(cat /proc/sys/kernel/random/boot_id 2>/dev/null); " +
                // A group whose leader has exited, leaving a member behind.
                "setsid sh -c 'sleep 300 </dev/null >/dev/null 2>&1 & echo \"\$!\" > \"\$1\"' sh \"$r\" </dev/null >/dev/null 2>&1 & p=\$!; " +
                "wait \"\$p\"; i=0; while [ ! -s \"$r\" ] && [ \"\$i\" -lt 300 ]; do sleep 0.2; i=\$((i+1)); done; read -r child < \"$r\"; " +
                "mkdir -p \"$STATE_DIR\"; echo \"1 \$boot $TOKEN\" > \"$STATE_DIR/session.\$p\"; " +
                "($STOP); echo \"stop=\$?\"; if kill -0 \"\$child\" 2>/dev/null; then echo child-alive; fi; " +
                "[ -f \"$STATE_DIR/session.\$p\" ] && echo record-kept; " +
                "(${sessions}stop_session \"$STATE_DIR/session.\$p\" own); echo \"own=\$?\"; " +
                "if kill -0 \"\$child\" 2>/dev/null; then echo child-still-alive; kill -KILL \"-\$p\"; fi",
            bin,
            waitSec = 180
        )

        assertTrue(run.output.contains("stop=1"), "a later stop can't tell the group is the check's: ${run.output}")
        assertTrue(run.output.contains("has outlived its leader; not signalling it"), run.output)
        assertTrue(run.output.contains("child-alive") && run.output.contains("record-kept"), run.output)
        assertTrue(run.output.contains("own=0"), "the start command that reaped the leader stops it: ${run.output}")
        assertFalse(run.output.contains("child-still-alive"), run.output)
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `the deadline still stops the check when its marker can't be written`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        dev.writeStaged("check-daemon.sh", "sleep 300 &\necho \$! > child.pid\nwait\n")
        assertEquals(0, dev.run(PREPARE, bin).exitCode)
        val deadline = "(sleep ${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC}; echo > \"\$S/timedout.\$starter\"; "
        assertTrue(CHECK.contains(deadline), CHECK)

        val run = dev.run(
            CHECK.replace(deadline, "(sleep 20; echo > \"/data/swonal/no-such-dir/timedout.\$starter\"; "),
            bin,
            waitSec = 180
        )

        assertEquals(143, run.exitCode, "SIGTERM from the deadline, without its marker: ${run.output}")
        assertFalse(dev.isRunning(dev.read(STAGING_DIR, "child.pid")), "the check's child is gone too")
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a session recorded in an earlier boot is forgotten without signalling it`(@TempDir tmpDir: Path) {
        assertStaleRecordLeavesGroupAlone(tmpDir) { "\$start earlier-boot $TOKEN" }
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a session id now used by a process started at another time is forgotten without signalling it`(@TempDir tmpDir: Path) {
        assertStaleRecordLeavesGroupAlone(tmpDir) { "\$((start + 1)) \$boot $TOKEN" }
    }

    @Test
    @Timeout(value = 360, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a record without a boot id is judged by its process, not taken for an earlier boot`(@TempDir tmpDir: Path) {
        // Records without a boot id (or token) are an older attempt's to the prepare: it stops the
        // group the record names, and forgets the record only if that id is now someone else's.
        assertStaleRecordLeavesGroupAlone(tmpDir, stop = PREPARE, control = "\$start") { "\$((start + 1))" }
    }

    /**
     * A real session (its own process group) whose id a record names, with the record's text from
     * [record] (shell words; `boot` and `start`, the group's real start time, are set): the stop
     * ([stop]) forgets the record and leaves the group alone. The control: with the record
     * [control] (by default its real start time, boot and token), the same stop kills the group.
     */
    private fun assertStaleRecordLeavesGroupAlone(
        tmpDir: Path,
        stop: String = STOP,
        control: String = "\$start \$boot $TOKEN",
        record: () -> String
    ) {
        val dev = FakeDevice(tmpDir)
        val bin = sessionTools(tmpDir)
        fun runWith(recordText: String) = dev.run(
            "boot=\$(cat /proc/sys/kernel/random/boot_id 2>/dev/null); r=/data/swonal/packages/leader-ready; rm -f \"\$r\"; " +
                // A session leader that stays itself (`; :`, so the shell doesn't exec sleep), and is
                // done starting once it has written the file.
                "setsid sh -c 'echo > \"\$1\"; sleep 300; :' sh \"\$r\" </dev/null >/dev/null 2>&1 & p=\$!; i=0; " +
                "while [ ! -f \"\$r\" ] && [ \"\$i\" -lt 300 ]; do sleep 0.2; i=\$((i+1)); done; " +
                "read -r st < \"/proc/\$p/stat\"; set -- \${st##*) }; start=\${20}; " +
                "mkdir -p \"$STATE_DIR\"; echo \"$recordText\" > \"$STATE_DIR/session.\$p\"; " +
                "($stop); echo \"stop=\$?\"; sleep 1; " +
                "if kill -0 \"-\$p\" 2>/dev/null; then echo still-running; kill -KILL \"-\$p\"; fi",
            bin,
            waitSec = 180
        )

        val stale = runWith(record())

        assertTrue(stale.output.contains("stop=0"), stale.output)
        assertTrue(stale.output.contains("still-running"), "a group the record no longer names is left alone: ${stale.output}")
        assertEquals(emptyList<String>(), dev.sessions())

        val current = runWith(control)

        assertTrue(current.output.contains("stop=0"), current.output)
        assertFalse(current.output.contains("still-running"), "the control: a current record's group is killed: ${current.output}")
        assertEquals(emptyList<String>(), dev.sessions())
    }

    @Test
    fun `the built-in fallback check matches the bundled check-daemon sh`() {
        val script = locateDaemonFile("check-daemon.sh").readText().replace("\r\n", "\n")
        val cmd = DaemonBundleInstaller.START_CHECK_FALLBACK
        val scriptImports = Regex("(?m)^CHECK='([^']+)'$").find(script)?.groupValues?.get(1)
        val fallbackImports = Regex("python3 -c '([^']+)'").find(cmd)?.groupValues?.get(1)
        assertNotNull(scriptImports, "check-daemon.sh defines CHECK='...'")
        assertEquals(scriptImports, fallbackImports)

        // Both hand over to Python with no limit of their own: the session deadline covers them.
        assertTrue(script.trimEnd().endsWith("\nexec python3 -c \"\$CHECK\""), script)
        assertTrue(cmd.endsWith("; exec python3 -c '$IMPORTS'"), cmd)

        assertTrue(script.contains("MAGISK_BUSYBOX=/data/adb/magisk/busybox\n"), "check-daemon.sh checks with Magisk's BusyBox")
        for (text in listOf("/data/adb/magisk/busybox", "shell syntax check failed (Magisk BusyBox sh)")) {
            assertTrue(cmd.contains(text), "fallback is missing `$text`")
            assertTrue(script.contains(text), "check-daemon.sh is missing `$text`")
        }

        val scriptExports = script.lineSequence().map { it.trim() }.filter { it.startsWith("export ") }.toList()
        assertEquals(6, scriptExports.size, scriptExports.toString())
        for (export in scriptExports) {
            assertTrue(cmd.contains("$export;"), "fallback is missing `$export`")
        }
    }

    /**
     * A directory to put first on the PATH for the session tests: with a `setsid` made with Perl when
     * this machine has none (Git Bash on Windows), else empty.
     */
    private fun sessionTools(tmpDir: Path): File {
        assumeTrue(shellSucceeds("[ -r \"/proc/\$\$/stat\" ]"), "no /proc/<pid>/stat on this host")
        val bin = tmpDir.resolve("session-bin").toFile().apply { mkdirs() }
        if (shellSucceeds("command -v setsid")) return bin
        assumeTrue(shellSucceeds("command -v perl"), "no setsid, and no perl to make one")
        File(bin, "setsid").apply {
            writeText(
                "#!/bin/sh\nexec perl -MPOSIX -e 'POSIX::setsid() >= 0 or die \"setsid: \$!\"; " +
                    "exec { \$ARGV[0] } @ARGV or die \"exec: \$!\"' \"\$@\"\n"
            )
            setExecutable(true)
        }
        return bin
    }

    private fun shellSucceeds(command: String): Boolean {
        val process = try {
            ProcessBuilder("sh", "-c", "$command >/dev/null 2>&1").start()
        } catch (e: java.io.IOException) {
            assumeTrue(false, "no POSIX sh on this machine: ${e.message}")
            throw e
        }
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "`$command` did not finish")
        return process.exitValue() == 0
    }

    @Test
    fun `deployBundle does not run the start check when staging fails`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(buildResult = RootShell.CommandResult(1, "", "cp: No space left on device"))

        val result = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed("Daemon deploy failed: cp: No space left on device"),
            result
        )
        assertEquals(4, host.commands.size, host.commands.toString())
        assertEquals(PREPARE, host.commands[1])
        assertFalse(host.commands.contains(CHECK))
        assertEquals("rm -rf \"$STAGING_DIR\"", host.commands.last())
    }

    @Test
    fun `a bundle that fails to extract leaves the root staging tree alone`(@TempDir tmpDir: Path) = runBlocking {
        val bundle = writeDaemonBundle(tmpDir)
        val truncated = File(tmpDir.toFile(), "truncated.tar.gz").apply { writeBytes(bundle.readBytes().copyOf(40)) }
        val stageDir = tmpDir.resolve("stage").toFile()
        val host = RecordingDeployHost()

        val result = deploy(truncated, stageDir, host)

        assertTrue(result is DaemonBundleInstaller.DeployResult.Failed, result.toString())
        // Before its prepare, this deploy doesn't own the root staging tree (an earlier check may run there).
        assertEquals(listOf("[ -d \"$DAEMON_DIR\" ]"), host.commands)
        assertFalse(stageDir.exists(), "the app-side copy is cleaned up")
    }

    @Test
    fun `deployBundle skips a device without an installed daemon`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(daemonInstalled = false)

        val result = deploy(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(DaemonBundleInstaller.DeployResult.SkippedNotInstalled, result)
        assertEquals(listOf("[ -d \"$DAEMON_DIR\" ]", "[ -d \"$BACKUP_DIR\" ]"), host.commands)
    }

    @Test
    fun `deployBundle refuses while the live tree is missing and its backup is there`(@TempDir tmpDir: Path) = runBlocking {
        // An earlier swap couldn't put the previous tree back: installing the APK alone would leave no daemon.
        val host = RecordingDeployHost(daemonInstalled = false, backupPresent = true)

        val result = deploy(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(DaemonBundleInstaller.NEEDS_RESTORE_MESSAGE, retryable = false, needsRestore = true),
            result
        )
        assertEquals(2, host.commands.size, "nothing is touched: ${host.commands}")
    }

    @Test
    fun `POST_INSTALL_RESTART_SNIPPET restarts the daemon and keeps the rollback backups`() {
        val snippet = DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET
        assertEquals("([ ! -f \"$BOOT_SCRIPT\" ] || nohup sh \"$BOOT_SCRIPT\" >/dev/null 2>&1 &)", snippet)
        assertFalse(snippet.contains("rm "), snippet)
        assertFalse(snippet.contains(BACKUP_DIR), snippet)
        assertFalse(snippet.contains(BOOT_SCRIPT_BACKUP), snippet)
    }

    private fun assertRefusedWithoutTouchingLiveDaemon(host: RecordingDeployHost) {
        assertEquals(6, host.commands.size, "exists check, stop old checks, build, start check, stop it, cleanup: ${host.commands}")
        assertEquals(PREPARE, host.commands[1])
        assertEquals(listOf(CHECK, STOP), host.commands.subList(3, 5), "the check is confirmed stopped first")
        assertEquals("rm -rf \"$STAGING_DIR\"", host.commands[5])
        for (cmd in host.commands) {
            // (The prepare's, the check's and the stop's only `mv` rename their own records into place.)
            assertFalse(cmd !in listOf(PREPARE, CHECK, STOP) && cmd.contains("mv "), "no swap after a failed start check: $cmd")
            assertFalse(cmd.contains(BACKUP_DIR), "the previous rollback backup is kept: $cmd")
            assertFalse(cmd.contains(BOOT_SCRIPT), "the boot script is untouched: $cmd")
        }
    }

    /**
     * Answers the exists check, the staging build and the swap from [daemonInstalled], [buildResult]
     * and [swapResult] (calling [onSwap] first), the start check from [checkResult]
     * (calling [onCheck] first), the n-th stop of start checks (1 = before staging) from
     * [stopResult], and anything else with success. Cancellation behaves as with [RootShell].
     */
    private class RecordingDeployHost(
        private val daemonInstalled: Boolean = true,
        private val backupPresent: Boolean = false,
        private val buildResult: RootShell.CommandResult = ok(),
        private val checkResult: RootShell.CommandResult? = ok(),
        private val swapResult: RootShell.CommandResult = ok(),
        private val onCheck: () -> Unit = {},
        private val onSwap: () -> Unit = {},
        private val rollbackResult: RootShell.CommandResult? = ok(),
        private val stopResult: (Int) -> RootShell.CommandResult? = { ok() }
    ) : DaemonBundleInstaller.DeployHost {
        private var stops = 0
        val commands = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()
        val errors = mutableListOf<String>()

        override suspend fun run(command: String): RootShell.CommandResult = likeRootShell {
            commands += command
            when {
                commands.size == 1 -> if (daemonInstalled) ok() else RootShell.CommandResult(1, "", "")
                command == "[ -d \"$BACKUP_DIR\" ]" -> if (backupPresent) ok() else RootShell.CommandResult(1, "", "")
                command.contains("cp -R ") -> buildResult
                command == DaemonBundleInstaller.buildSwapCommand() -> {
                    onSwap()
                    swapResult
                }
                command == DaemonBundleInstaller.ROLLBACK_COMMAND -> rollbackResult ?: ok()
                else -> ok()
            }
        }

        override suspend fun runWithTimeout(command: String, timeoutMs: Long): RootShell.CommandResult? = likeRootShell {
            commands += command
            timeouts += timeoutMs
            when {
                command == DaemonBundleInstaller.ROLLBACK_COMMAND -> rollbackResult
                command.contains("command -v setsid ") -> {
                    onCheck()
                    checkResult
                }
                else -> stopResult(++stops)
            }
        }

        /**
         * Like [RootShell]'s `withContext(Dispatchers.IO)`: a cancelled caller gets a
         * [CancellationException] instead of running the command, and instead of its result.
         */
        private suspend fun <T> likeRootShell(block: () -> T): T {
            currentCoroutineContext().ensureActive()
            val result = block()
            currentCoroutineContext().ensureActive()
            return result
        }

        override fun logError(message: String, error: Throwable?) {
            errors += message
        }
    }

    /**
     * The device paths the swap and rollback commands use, mapped under [root] so the real commands
     * can run in a POSIX shell: an old live tree, a checked new one in staging (with its own
     * `start-daemon.sh` if [newBootScript]), an older backup, the old boot script (if [oldBootScript])
     * and a legacy backup inside `service.d`.
     */
    private class FakeDevice(root: Path, newBootScript: Boolean = true, oldBootScript: Boolean = true) {
        private val rootPath = root.toAbsolutePath().toString().replace('\\', '/')

        init {
            write(DAEMON_DIR, "marker", "old")
            write(STAGING_DIR, "marker", "new")
            if (newBootScript) write(STAGING_DIR, "start-daemon.sh", "new boot")
            write(BACKUP_DIR, "marker", "older")
            if (oldBootScript) write(BOOT_SCRIPT, null, "old boot")
            write(LEGACY_BOOT_SCRIPT_BACKUP, null, "older boot")
            // This "boot"'s id, the same on every machine (Git Bash has none of its own).
            write(BOOT_ID, null, "test-boot-1")
        }

        fun file(devicePath: String): File = File(map(devicePath))

        fun read(devicePath: String, child: String? = null): String =
            (if (child == null) file(devicePath) else File(file(devicePath), child)).readText()

        /** Runs [DaemonBundleInstaller.buildSwapCommand]; `chown` (root only) succeeds, or fails to simulate a failed boot-script step. */
        fun runSwap(failBootScriptPrep: Boolean): ShellRun {
            val chown = "chown 0:0 \"$BOOT_SCRIPT_STAGED\""
            val command = DaemonBundleInstaller.buildSwapCommand()
            assertTrue(command.contains(chown), command)
            return run(command.replace(chown, if (failBootScriptPrep) "false" else "true"))
        }

        /**
         * Runs [command] in `sh` with the device paths mapped under the test's directory, waits up to
         * [waitSec] for it (its output goes to a file, so a child holding the output open can't block
         * the wait), and kills it and everything it started if it doesn't finish ([TestShell]).
         */
        fun run(command: String, pathFirst: File? = null, waitSec: Long = 30): ShellRun {
            val (status, output) = TestShell.run(File(rootPath), map(command), waitSec) { builder ->
                if (pathFirst != null) withPathFirst(builder, pathFirst)
            }
            return ShellRun(status, output)
        }

        /** Starts [command] like [run] without waiting for it; its output goes to a file. */
        fun start(command: String, pathFirst: File? = null): Process =
            start(shell(command, pathFirst).redirectErrorStream(true).redirectOutput(File(rootPath, "background-${System.nanoTime()}.out")))

        fun writeStaged(child: String, text: String) = write(STAGING_DIR, child, text)

        /**
         * Whether the process [pid] (as the shell names it) is still running: there and not a zombie
         * (a zombie has terminated and only waits to be reaped, which the host may do late).
         */
        fun isRunning(pid: String): Boolean {
            val id = pid.trim()
            assertTrue(id.matches(Regex("[0-9]+")), "not a pid: `$pid`")
            return run(
                "st=; { read -r st < /proc/$id/stat; } 2>/dev/null; " +
                    "if [ -n \"\$st\" ]; then set -- \${st##*) }; [ \"\$1\" != Z ]; else kill -0 $id 2>/dev/null; fi"
            ).exitCode == 0
        }

        /** The start check sessions recorded in the state directory. */
        fun sessions(): List<String> =
            file(STATE_DIR).listFiles().orEmpty().map { it.name }.filter { it.startsWith("session.") }.sorted()

        private fun shell(command: String, pathFirst: File?): ProcessBuilder {
            // From a file, not `sh -c`: on Windows, ProcessBuilder doesn't escape quotes inside an argument.
            val script = File(rootPath, "command-${System.nanoTime()}.sh").apply { writeText(map(command) + "\n") }
            val builder = ProcessBuilder("sh", script.absolutePath)
            if (pathFirst != null) withPathFirst(builder, pathFirst)
            return builder
        }

        private fun withPathFirst(builder: ProcessBuilder, pathFirst: File) {
            builder.environment()["PATH"] = pathFirst.absolutePath + File.pathSeparator + builder.environment()["PATH"].orEmpty()
        }

        private fun start(builder: ProcessBuilder): Process = try {
            builder.start()
        } catch (e: java.io.IOException) {
            assumeTrue(false, "no POSIX sh on this machine: ${e.message}")
            throw e
        }

        private fun write(devicePath: String, child: String?, text: String) {
            val target = if (child == null) file(devicePath) else File(file(devicePath), child)
            target.parentFile.mkdirs()
            target.writeText(text)
        }

        private fun map(text: String): String =
            text.replace("/data/swonal/", "$rootPath/data/swonal/").replace("/data/adb", "$rootPath/data/adb")
                .replace(BOOT_ID, "$rootPath$BOOT_ID")
    }

    private data class ShellRun(val exitCode: Int, val output: String)

    private fun writeDaemonBundle(tmpDir: Path): File {
        val tarGz = File.createTempFile("swonal-tonal-daemon", ".tar.gz", tmpDir.toFile())
        writeSimpleTarGz(
            tarGz,
            listOf(
                "src/main.py" to "print('ok')\n".toByteArray(),
                "src/motor_bridge.py" to "X = 1\n".toByteArray(),
                "start-daemon.sh" to "#!/system/bin/sh\n".toByteArray()
            )
        )
        return tarGz
    }

    /** Finds [name] in `packages/tonal-daemon`, whichever directory Gradle runs the tests from. */
    private fun locateDaemonFile(name: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "packages/tonal-daemon/$name")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        throw AssertionError("packages/tonal-daemon/$name not found above ${File("").absolutePath}")
    }

    private fun writeSimpleTarGz(dest: File, entries: List<Pair<String, ByteArray>>) {
        val tarBytes = ByteArrayOutputStream()
        for ((name, data) in entries) {
            val header = ByteArray(512)
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
            writeOctal(header, 100, 8, 0b110100100L) // 0644
            writeOctal(header, 108, 8, 0L)
            writeOctal(header, 116, 8, 0L)
            writeOctal(header, 124, 12, data.size.toLong())
            writeOctal(header, 136, 12, 0L)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = '0'.code.toByte()
            val ustar = "ustar\u000000".toByteArray(Charsets.US_ASCII)
            System.arraycopy(ustar, 0, header, 257, ustar.size)
            var sum = 0
            for (b in header) sum += (b.toInt() and 0xFF)
            writeOctal(header, 148, 7, sum.toLong())
            header[155] = ' '.code.toByte()

            tarBytes.write(header)
            tarBytes.write(data)
            val pad = (512 - (data.size % 512)) % 512
            if (pad > 0) tarBytes.write(ByteArray(pad))
        }
        tarBytes.write(ByteArray(1024)) // EOF blocks
        GZIPOutputStream(FileOutputStream(dest)).use { gz ->
            gz.write(tarBytes.toByteArray())
        }
    }

    private fun writeOctal(buf: ByteArray, offset: Int, len: Int, value: Long) {
        val oct = java.lang.Long.toOctalString(value).padStart(len - 1, '0')
        val bytes = oct.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, buf, offset, bytes.size.coerceAtMost(len - 1))
        buf[offset + len - 1] = 0
    }
}
