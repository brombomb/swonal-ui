package com.swonal.kiosk.net

import com.swonal.kiosk.util.RootShell
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val INSTALL_CMD = "pm install -r \"/data/local/tmp/swonal-update.apk\""

class AppUpdateManagerTest {

    @Test
    fun `an update cancelled during a failing pm install still puts the previous daemon back`() {
        val run = runInstallCancelledMidway(
            installResult = RootShell.CommandResult(1, "", "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]")
        )

        assertTrue(run.job.isCancelled, "the update was cancelled mid-install")
        assertEquals(listOf(INSTALL_CMD, "rollback"), run.calls)
    }

    @Test
    fun `an update cancelled during a successful pm install keeps the new daemon`() {
        val run = runInstallCancelledMidway(installResult = RootShell.CommandResult(0, "Success", ""))

        assertTrue(run.job.isCancelled)
        assertEquals(listOf(INSTALL_CMD), run.calls)
    }

    @Test
    fun `a failed pm install rolls the daemon back only if this update swapped it in`() = runBlocking {
        val calls = mutableListOf<String>()
        val failed = RootShell.CommandResult(1, "", "Failure")
        val rollback: suspend () -> Unit = { calls += "rollback" }

        assertEquals(failed, AppUpdateManager.installStagedApk(INSTALL_CMD, daemonSwapped = false, { failed }, rollback))
        assertEquals(emptyList<String>(), calls)

        assertEquals(failed, AppUpdateManager.installStagedApk(INSTALL_CMD, daemonSwapped = true, { failed }, rollback))
        assertEquals(listOf("rollback"), calls)
    }

    @Test
    fun `an update cancelled before pm install starts doesn't start it and undoes the daemon swap`() {
        val calls = mutableListOf<String>()
        lateinit var job: Job
        runBlocking {
            job = launch {
                job.cancel()
                AppUpdateManager.installStagedApk(
                    INSTALL_CMD,
                    daemonSwapped = true,
                    runRoot = { command ->
                        calls += command
                        RootShell.CommandResult(0, "Success", "")
                    },
                    rollbackDaemon = {
                        currentCoroutineContext().ensureActive()
                        calls += "rollback"
                    }
                )
                calls += "returned"
            }
            job.join()
        }

        assertTrue(job.isCancelled)
        assertEquals(listOf("rollback"), calls, "no pm install, and the new daemon is taken back out")
    }

    @Test
    fun `sameSigners accepts only the installed app's exact certificates`() {
        val release = byteArrayOf(1, 2, 3)
        val other = byteArrayOf(9, 9, 9)

        assertTrue(AppUpdateManager.sameSigners(listOf(release.copyOf()), listOf(release)))
        assertTrue(AppUpdateManager.sameSigners(listOf(other, release), listOf(release.copyOf(), other.copyOf())))
        assertFalse(AppUpdateManager.sameSigners(listOf(other), listOf(release)), "another signer")
        assertFalse(AppUpdateManager.sameSigners(listOf(release, other), listOf(release)), "an extra signer")
        assertFalse(AppUpdateManager.sameSigners(emptyList(), listOf(release)), "an unsigned APK")
        assertFalse(AppUpdateManager.sameSigners(null, listOf(release)), "unreadable signatures")
        assertFalse(AppUpdateManager.sameSigners(listOf(release), null))
    }

    @Test
    fun `an APK pm install would refuse is refused before anything of the release runs`() {
        val ours = listOf(byteArrayOf(1, 2, 3))
        fun refusal(pkg: String = "com.swonal.kiosk", signers: List<ByteArray> = ours, version: Int = 20_900) =
            AppUpdateManager.apkInstallRefusal(pkg, "com.swonal.kiosk", signers, ours, version, installedVersionCode = 20_900)

        assertNull(refusal(), "the same version reinstalls (pm install -r)")
        assertNull(refusal(version = 21_000))
        assertEquals("it is an older version (version code 20899, installed 20900)", refusal(version = 20_899))
        assertEquals("it is not signed like the installed Swonal Kiosk", refusal(signers = listOf(byteArrayOf(9))))
        assertEquals("it is not Swonal Kiosk", refusal(pkg = "com.example.other"))
    }

    @Test
    fun `the install command fails only when pm install does, and relaunches only after it succeeds`(@TempDir tmpDir: Path) {
        val command = AppUpdateManager.buildInstallCommand("/data/local/tmp/swonal-update.apk", restartDaemon = false)
        assertFalse(command.contains("-d "), "no downgrades: apkInstallRefusal assumes pm's rule without -d")
        assertTrue(command.startsWith("pm install -r \"/data/local/tmp/swonal-update.apk\"; st=\$?; "), command)

        val relaunched = tmpDir.resolve("relaunched").toFile()
        val am = "am() { echo > \"${relaunched.absolutePath.replace('\\', '/')}\"; }; sleep() { :; }; "

        // The staged APK can't be removed after Android committed it: still a successful install.
        val cleanupFails = runSh(tmpDir, "pm() { echo \"pm \$*\"; return 0; }; rm() { return 1; }; $am$command")
        assertEquals(0, cleanupFails.first, cleanupFails.second)
        assertTrue(cleanupFails.second.contains("pm install -r /data/local/tmp/swonal-update.apk"), cleanupFails.second)
        val waited = System.nanoTime()
        while (!relaunched.exists() && System.nanoTime() - waited < TimeUnit.SECONDS.toNanos(30)) Thread.sleep(100)
        assertTrue(relaunched.delete(), "the app is relaunched after a successful install")

        val pmFails = runSh(tmpDir, "pm() { return 7; }; rm() { :; }; $am$command")
        assertEquals(7, pmFails.first, "pm's own status")
        Thread.sleep(1000)
        assertFalse(relaunched.exists(), "nothing is relaunched after a failed install")

        val withRestart = AppUpdateManager.buildInstallCommand("/x.apk", restartDaemon = true)
        assertTrue(
            withRestart.contains("if [ \"\$st\" -eq 0 ]; then (${DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET}; sleep 1 && am start"),
            withRestart
        )
        assertTrue(withRestart.contains(AppUpdateManager.buildRelaunchCommand(restartDaemon = true)), withRestart)
    }

    @Test
    fun `a failed pm install keeps the new daemon when PackageManager shows the new APK installed`() = runBlocking {
        val calls = mutableListOf<String>()
        val failed = RootShell.CommandResult(1, "Success", "rm: can't remove")
        val rollback: suspend () -> Unit = { calls += "rollback" }

        val kept = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { command -> if (command == INSTALL_CMD) failed else RootShell.CommandResult(0, "", "").also { calls += command } },
            rollbackDaemon = rollback,
            newApkInstalled = { true },
            relaunchCmd = "relaunch"
        )
        assertTrue(kept.isSuccess, "the APK is the new one, so the install is done")
        assertEquals(listOf("relaunch"), calls, "no rollback under the new APK; the skipped restart and relaunch are run")
        calls.clear()

        val notInstalled = AppUpdateManager.installStagedApk(INSTALL_CMD, daemonSwapped = true, { failed }, rollback, newApkInstalled = { false })
        assertEquals(failed, notInstalled)
        assertEquals(listOf("rollback"), calls)

        val unknown = AppUpdateManager.installStagedApk(
            INSTALL_CMD, daemonSwapped = true, { failed }, rollback, newApkInstalled = { throw IllegalStateException() }
        )
        assertEquals(failed, unknown, "a PackageManager that can't be read counts as not installed")
        assertEquals(listOf("rollback", "rollback"), calls)
    }

    private fun runSh(tmpDir: Path, script: String): Pair<Int, String> = TestShell.run(tmpDir.toFile(), script, waitSec = 30)

    private class CancelledInstall(val job: Job, val calls: List<String>)

    /**
     * Runs [AppUpdateManager.installStagedApk] after a daemon swap with a root shell that, like
     * [RootShell]'s `withContext(Dispatchers.IO)`, refuses to start or return in a cancelled caller,
     * and cancels the update while `pm install` runs.
     */
    private fun runInstallCancelledMidway(installResult: RootShell.CommandResult): CancelledInstall {
        val calls = mutableListOf<String>()
        lateinit var job: Job
        runBlocking {
            job = launch {
                AppUpdateManager.installStagedApk(
                    INSTALL_CMD,
                    daemonSwapped = true,
                    runRoot = { command ->
                        currentCoroutineContext().ensureActive()
                        calls += command
                        job.cancel()
                        currentCoroutineContext().ensureActive()
                        installResult
                    },
                    rollbackDaemon = {
                        currentCoroutineContext().ensureActive()
                        calls += "rollback"
                    }
                )
            }
            job.join()
        }
        return CancelledInstall(job, calls)
    }

    @Test
    fun `isNewerVersion compares semantic versions accurately`() {
        assertTrue(AppUpdateManager.isNewerVersion("1.2.0", "1.1.1"))
        assertTrue(AppUpdateManager.isNewerVersion("v2.0.0", "1.9.9"))
        assertTrue(AppUpdateManager.isNewerVersion("v1.1.2", "1.1.1"))
        assertFalse(AppUpdateManager.isNewerVersion("1.1.1", "1.1.1"))
        assertFalse(AppUpdateManager.isNewerVersion("1.1.0", "1.1.1"))
        assertFalse(AppUpdateManager.isNewerVersion("0.9.5", "1.0.0"))
    }

    @Test
    fun `isAllowedDownloadUrl enforces strict HTTPS GitHub hosts`() {
        assertTrue(
            AppUpdateManager.isAllowedDownloadUrl(
                "https://github.com/brombomb/swonal-ui/releases/download/v1.2.0/swonal-kiosk-v1.2.0.apk"
            )
        )
        assertTrue(
            AppUpdateManager.isAllowedDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/12345"
            )
        )
        assertFalse(AppUpdateManager.isAllowedDownloadUrl("http://github.com/brombomb/swonal-ui/a.apk"))
        assertFalse(AppUpdateManager.isAllowedDownloadUrl("https://evil.example.com/swonal.apk"))
        assertFalse(AppUpdateManager.isAllowedDownloadUrl("file:///data/local/tmp/a.apk"))
    }

    @Test
    fun `formatChangelogBullets extracts clean human-readable items`() {
        val raw = """
            ## What's Changed
            - **Routine Schedules**: Assign days of the week to saved routines.
            - **Free Lift Randomizer**: Tap the `🎲` button for a random exercise by @brombomb in https://github.com/brombomb/swonal-ui/pull/12
            **Full Changelog**: https://github.com/brombomb/swonal-ui/compare/v1.1.0...v1.2.0
        """.trimIndent()

        val bullets = AppUpdateManager.formatChangelogBullets(raw)
        assertEquals(2, bullets.size)
        assertEquals("Routine Schedules: Assign days of the week to saved routines.", bullets[0])
        assertEquals("Free Lift Randomizer: Tap the 🎲 button for a random exercise", bullets[1])
    }
}
