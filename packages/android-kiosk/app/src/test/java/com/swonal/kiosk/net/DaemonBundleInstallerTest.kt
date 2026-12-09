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

        val result = DaemonBundleInstaller.deployBundle(writeDaemonBundle(tmpDir), stageDir, host)

        assertEquals(DaemonBundleInstaller.DeployResult.StagedNeedsRestart, result)
        val commands = host.commands
        assertEquals(4, commands.size, "exists check, build, start check, swap: $commands")
        assertEquals("[ -d \"$DAEMON_DIR\" ]", commands[0])

        val build = commands[1]
        assertTrue(build.contains("cp -R \"${stageDir.absolutePath}/src/.\" \"$STAGING_DIR/src/\""), build)
        assertTrue(build.contains("chown -R 0:0 \"$STAGING_DIR\""), build)
        assertFalse(build.contains("mv "), "nothing is swapped before the start check: $build")
        assertFalse(build.contains(BACKUP_DIR), "previous backups are kept until the swap: $build")
        assertFalse(build.contains(BOOT_SCRIPT), build)

        assertEquals(DaemonBundleInstaller.START_CHECK_COMMAND, commands[2])
        assertEquals(
            listOf(
                DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC * 1000L +
                    DaemonBundleInstaller.START_CHECK_TIMEOUT_MARGIN_MS
            ),
            host.timeouts
        )

        val swap = commands[3]
        assertTrue(
            swap.startsWith(
                "rm -rf \"$BACKUP_DIR\" \"$BOOT_SCRIPT_BACKUP\" \"$LEGACY_BOOT_SCRIPT_BACKUP\" \"$BOOT_SCRIPT_STAGED\" && "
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
    fun `START_CHECK_COMMAND prefers the bundle's check and otherwise imports with start-daemon's environment`() {
        val cmd = DaemonBundleInstaller.START_CHECK_COMMAND
        val termux = "/data/data/com.termux/files/usr"
        assertTrue(cmd.contains("export HOME=\"/data/data/com.termux/files/home\";"), cmd)
        assertTrue(cmd.contains("export PREFIX=\"$termux\";"), cmd)
        assertTrue(cmd.contains("export LD_LIBRARY_PATH=\"$termux/lib:\${LD_LIBRARY_PATH:-}\";"), cmd)
        assertTrue(cmd.contains("export PATH=\"$termux/bin:/data/local/bin:\$PATH\";"), cmd)
        assertTrue(cmd.contains("export PYTHONHOME=\"$termux\";"), cmd)
        assertTrue(cmd.contains("export PYTHONDONTWRITEBYTECODE=1;"), cmd)
        assertTrue(
            cmd.startsWith("cd \"$STAGING_DIR\" || exit 1; if [ -f \"check-daemon.sh\" ]; then exec sh \"check-daemon.sh\"; fi; "),
            "runs the bundle's own check from the staged tree when it has one: $cmd"
        )
        assertTrue(
            cmd.contains(
                "LIMIT=${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC}; KILL_AFTER=5; if command -v timeout >/dev/null 2>&1; then " +
                    "exec timeout -k \"\$KILL_AFTER\" \"\$LIMIT\" python3 -c '$IMPORTS'; fi; "
            ),
            cmd
        )
        // Without timeout(1), a watchdog applies the same limits.
        assertTrue(cmd.contains("python3 -c '$IMPORTS' & pid=\$!; "), cmd)
        assertFalse(cmd.contains("cd \"$DAEMON_DIR\""), cmd)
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
    fun `START_CHECK_COMMAND mirrors the environment start-daemon sh exports`() {
        val startDaemon = locateDaemonFile("start-daemon.sh").readText().replace("\r\n", "\n")
        val exports = startDaemon.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("export ") }
            .toList()
        assertEquals(5, exports.size, "start-daemon.sh exports: $exports")
        for (export in exports) {
            assertTrue(
                DaemonBundleInstaller.START_CHECK_COMMAND.contains("$export;"),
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

        val result = DaemonBundleInstaller.deployBundle(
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

        // The shell-level `timeout` stopped the import...
        val shellTimeout = RecordingDeployHost(checkResult = RootShell.CommandResult(124, "", ""))
        val first = DaemonBundleInstaller.deployBundle(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage1").toFile(),
            shellTimeout
        )
        assertEquals(expected, first)
        assertRefusedWithoutTouchingLiveDaemon(shellTimeout)

        // ...or su never returned and the kiosk gave up.
        val kioskTimeout = RecordingDeployHost(checkResult = null)
        val second = DaemonBundleInstaller.deployBundle(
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

        val result = DaemonBundleInstaller.deployBundle(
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

        val result = DaemonBundleInstaller.deployBundle(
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
        val first = DaemonBundleInstaller.deployBundle(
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
        val second = DaemonBundleInstaller.deployBundle(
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
                result = DaemonBundleInstaller.deployBundle(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)
            }
            job.join()
        }

        assertTrue(job.isCancelled)
        assertNull(result, "a cancel is not turned into a result")
        // The staged tree is removed although the job is cancelled.
        assertRefusedWithoutTouchingLiveDaemon(host)
    }

    @Test
    fun `a bundle without the daemon's sources is refused without retry and nothing is staged`(@TempDir tmpDir: Path) = runBlocking {
        val tarGz = File.createTempFile("swonal-tonal-daemon", ".tar.gz", tmpDir.toFile())
        writeSimpleTarGz(tarGz, listOf("src/main.py" to "print('ok')\n".toByteArray()))
        val host = RecordingDeployHost()

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed("Daemon bundle missing required source files", retryable = false),
            DaemonBundleInstaller.deployBundle(tarGz, tmpDir.resolve("stage").toFile(), host)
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
            DaemonBundleInstaller.deployBundle(writeDaemonBundle(tmpDir), tmpDir.resolve("stage1").toFile(), killed)
        )
        assertRefusedWithoutTouchingLiveDaemon(killed)

        val noSu = RecordingDeployHost(
            checkResult = RootShell.CommandResult(RootShell.EXEC_FAILED, "", "Cannot run program \"su\"")
        )
        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed(
                "could not run the start check as root (exit -1: Cannot run program \"su\"); the installed version was kept"
            ),
            DaemonBundleInstaller.deployBundle(writeDaemonBundle(tmpDir), tmpDir.resolve("stage2").toFile(), noSu)
        )
        assertRefusedWithoutTouchingLiveDaemon(noSu)
    }

    @Test
    fun `an update cancelled during the swap puts the previous daemon back`(@TempDir tmpDir: Path) {
        lateinit var job: Job
        val host = RecordingDeployHost(onSwap = { job.cancel() })

        runBlocking {
            job = launch {
                DaemonBundleInstaller.deployBundle(writeDaemonBundle(tmpDir), tmpDir.resolve("stage").toFile(), host)
            }
            job.join()
        }

        assertTrue(job.isCancelled)
        assertEquals(
            listOf(
                DaemonBundleInstaller.START_CHECK_COMMAND,
                DaemonBundleInstaller.buildSwapCommand(),
                DaemonBundleInstaller.ROLLBACK_COMMAND,
                "rm -rf \"$STAGING_DIR\""
            ),
            host.commands.drop(2),
            "the swap finishes, then is rolled back because the APK won't be installed"
        )
    }

    @Test
    fun `a failed swap is reported and the staged tree removed`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(swapResult = RootShell.CommandResult(1, "", "mv: Permission denied"))

        val result = DaemonBundleInstaller.deployBundle(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(DaemonBundleInstaller.DeployResult.Failed("Daemon deploy failed: mv: Permission denied"), result)
        assertEquals(5, host.commands.size, host.commands.toString())
        assertEquals(DaemonBundleInstaller.START_CHECK_COMMAND, host.commands[2])
        assertTrue(host.commands[3].contains("mv \"$DAEMON_DIR\" \"$BACKUP_DIR\""), host.commands[3])
        assertEquals("rm -rf \"$STAGING_DIR\"", host.commands[4])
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
    // A broken watchdog would otherwise hang on the endless import (a blocked read ignores interrupts).
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `the built-in fallback stops a hung import even without timeout`(@TempDir tmpDir: Path) {
        val dev = FakeDevice(tmpDir)
        val bin = tmpDir.resolve("bin").toFile().apply { mkdirs() }
        // Never finishes on its own, but ends on SIGTERM like Python does.
        File(bin, "python3").apply {
            writeText("#!/bin/sh\nwhile :; do sleep 1; done\n")
            setExecutable(true)
        }
        val limit = "LIMIT=${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC}; "
        val command = DaemonBundleInstaller.START_CHECK_COMMAND
        assertTrue(command.contains(limit) && command.contains("command -v timeout "), command)

        val run = dev.run(
            command.replace(limit, "LIMIT=1; ").replace("command -v timeout ", "command -v no-such-timeout "),
            pathFirst = bin
        )

        assertEquals(124, run.exitCode, "stopped by the watchdog, reported like timeout(1): ${run.output}")
    }

    @Test
    fun `the built-in fallback check matches the bundled check-daemon sh`() {
        val script = locateDaemonFile("check-daemon.sh").readText().replace("\r\n", "\n")
        val cmd = DaemonBundleInstaller.START_CHECK_COMMAND
        val scriptImports = Regex("(?m)^CHECK='([^']+)'$").find(script)?.groupValues?.get(1)
        val fallbackImports = Regex("python3 -c '([^']+)'").find(cmd)?.groupValues?.get(1)
        assertNotNull(scriptImports, "check-daemon.sh defines CHECK='...'")
        assertEquals(scriptImports, fallbackImports)

        // The same limits, applied by timeout(1) or, without it, by the same watchdog.
        assertTrue(script.contains("\nLIMIT=${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC}\nKILL_AFTER=5\n"), script)
        assertTrue(cmd.contains("LIMIT=${DaemonBundleInstaller.START_CHECK_TIMEOUT_SEC}; KILL_AFTER=5; "), cmd)
        for (text in listOf(
            "exec timeout -k \"\$KILL_AFTER\" \"\$LIMIT\" python3 -c ",
            "kill -TERM \"\$pid\" 2>/dev/null || exit 0",
            "kill -KILL \"\$pid\" 2>/dev/null",
            "[ \"\$status\" -ne 143 ] || status=124"
        )) {
            assertTrue(cmd.contains(text), "fallback is missing `$text`")
            assertTrue(script.contains(text), "check-daemon.sh is missing `$text`")
        }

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

    @Test
    fun `deployBundle does not run the start check when staging fails`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(buildResult = RootShell.CommandResult(1, "", "cp: No space left on device"))

        val result = DaemonBundleInstaller.deployBundle(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(
            DaemonBundleInstaller.DeployResult.Failed("Daemon deploy failed: cp: No space left on device"),
            result
        )
        assertEquals(3, host.commands.size, host.commands.toString())
        assertFalse(host.commands.contains(DaemonBundleInstaller.START_CHECK_COMMAND))
        assertEquals("rm -rf \"$STAGING_DIR\"", host.commands.last())
    }

    @Test
    fun `deployBundle skips a device without an installed daemon`(@TempDir tmpDir: Path) = runBlocking {
        val host = RecordingDeployHost(daemonInstalled = false)

        val result = DaemonBundleInstaller.deployBundle(
            writeDaemonBundle(tmpDir),
            tmpDir.resolve("stage").toFile(),
            host
        )

        assertEquals(DaemonBundleInstaller.DeployResult.SkippedNotInstalled, result)
        assertEquals(1, host.commands.size, host.commands.toString())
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
        assertEquals(4, host.commands.size, "exists check, build, start check, cleanup: ${host.commands}")
        assertEquals(DaemonBundleInstaller.START_CHECK_COMMAND, host.commands[2])
        assertEquals("rm -rf \"$STAGING_DIR\"", host.commands[3])
        for (cmd in host.commands) {
            assertFalse(cmd.contains("mv "), "no swap after a failed start check: $cmd")
            assertFalse(cmd.contains(BACKUP_DIR), "the previous rollback backup is kept: $cmd")
            assertFalse(cmd.contains(BOOT_SCRIPT), "the boot script is untouched: $cmd")
        }
    }

    /**
     * Answers the exists check, the staging build and the swap from [daemonInstalled], [buildResult]
     * and [swapResult] (calling [onSwap] first), the start check from [checkResult]
     * (calling [onCheck] first), and anything else with success. Cancellation behaves as with [RootShell].
     */
    private class RecordingDeployHost(
        private val daemonInstalled: Boolean = true,
        private val buildResult: RootShell.CommandResult = ok(),
        private val checkResult: RootShell.CommandResult? = ok(),
        private val swapResult: RootShell.CommandResult = ok(),
        private val onCheck: () -> Unit = {},
        private val onSwap: () -> Unit = {}
    ) : DaemonBundleInstaller.DeployHost {
        val commands = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()
        val errors = mutableListOf<String>()

        override suspend fun run(command: String): RootShell.CommandResult = likeRootShell {
            commands += command
            when {
                commands.size == 1 -> if (daemonInstalled) ok() else RootShell.CommandResult(1, "", "")
                command.contains("cp -R ") -> buildResult
                command == DaemonBundleInstaller.buildSwapCommand() -> {
                    onSwap()
                    swapResult
                }
                else -> ok()
            }
        }

        override suspend fun runWithTimeout(command: String, timeoutMs: Long): RootShell.CommandResult? = likeRootShell {
            commands += command
            timeouts += timeoutMs
            onCheck()
            checkResult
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

        private companion object {
            fun ok() = RootShell.CommandResult(0, "", "")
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

        /** Runs [command] in `sh` with the device paths mapped under the test's directory. */
        fun run(command: String, pathFirst: File? = null): ShellRun {
            // From a file, not `sh -c`: on Windows, ProcessBuilder doesn't escape quotes inside an argument.
            val script = File(rootPath, "command-${System.nanoTime()}.sh").apply { writeText(map(command) + "\n") }
            val builder = ProcessBuilder("sh", script.absolutePath).redirectErrorStream(true)
            if (pathFirst != null) {
                builder.environment()["PATH"] = pathFirst.absolutePath + File.pathSeparator + builder.environment()["PATH"].orEmpty()
            }
            val process = try {
                builder.start()
            } catch (e: java.io.IOException) {
                assumeTrue(false, "no POSIX sh on this machine: ${e.message}")
                throw e
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "shell command did not finish")
            return ShellRun(process.exitValue(), output)
        }

        private fun write(devicePath: String, child: String?, text: String) {
            val target = if (child == null) file(devicePath) else File(file(devicePath), child)
            target.parentFile.mkdirs()
            target.writeText(text)
        }

        private fun map(text: String): String =
            text.replace("/data/swonal/", "$rootPath/data/swonal/").replace("/data/adb", "$rootPath/data/adb")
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
