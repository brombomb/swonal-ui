package com.swonal.kiosk.net

import com.swonal.kiosk.util.RootShell
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val INSTALL_CMD = "pm install -r \"/data/local/tmp/swonal-update.apk\""

@OptIn(ExperimentalCoroutinesApi::class) // TestCoroutineScheduler
class AppUpdateManagerTest {

    @Test
    fun `lockedUntilRebootMessage says to recover before restarting while a manual daemon restore is pending`() =
        withLockOrigin(update = false, restored = false) {
            AppUpdateManager.manualDaemonRestorePending.set(false)
            assertEquals(com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
            AppUpdateManager.manualDaemonRestorePending.set(true)
            val message = AppUpdateManager.lockedUntilRebootMessage()
            assertTrue(message.contains("don't restart it yet") && message.contains("tonal-daemon.bak (if it exists)"), message)
            assertFalse(message.contains("Tap Restart"), message)
        }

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
    fun `a failed pm install rolls the daemon back only if this update swapped it in`() = runVirtual {
        val calls = mutableListOf<String>()
        val failed = RootShell.CommandResult(1, "", "Failure")
        val rollback: suspend () -> Boolean = { calls += "rollback"; true }

        assertEquals(
            StagedInstallOutcome.Failed(failed, daemonRestored = true),
            AppUpdateManager.installStagedApk(INSTALL_CMD, daemonSwapped = false, { failed }, rollback)
        )
        assertEquals(emptyList<String>(), calls)

        assertEquals(
            StagedInstallOutcome.Failed(failed, daemonRestored = true),
            AppUpdateManager.installStagedApk(INSTALL_CMD, daemonSwapped = true, { failed }, rollback)
        )
        assertEquals(listOf("rollback"), calls)

        val notRestored = AppUpdateManager.installStagedApk(INSTALL_CMD, daemonSwapped = true, { failed }, { false })
        assertEquals(StagedInstallOutcome.Failed(failed, daemonRestored = false), notRestored, "a failed rollback is reported")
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
                        true
                    },
                    armRelaunch = { calls += "arm" }
                )
                calls += "returned"
            }
            job.join()
        }

        assertTrue(job.isCancelled)
        assertEquals(listOf("rollback"), calls, "no pm install, no relaunch alarm, and the new daemon is taken back out")
    }

    @Test
    fun `an update cancelled before pm install whose rollback fails refuses further updates`() {
        AppUpdateManager.clearUpdatesBlockedForTest()
        lateinit var job: Job
        val thrown = mutableListOf<Throwable>()
        try {
            runBlocking {
                job = launch {
                    job.cancel()
                    try {
                        AppUpdateManager.installStagedApk(INSTALL_CMD, daemonSwapped = true, runRoot = { null }, rollbackDaemon = { false })
                    } catch (e: Throwable) {
                        thrown += e
                        throw e
                    }
                }
                job.join()
            }

            assertTrue(job.isCancelled)
            assertNotNull(AppUpdateManager.updatesBlockedUntilRestart(), "another update's swap would delete the kept previous daemon")
            // The update reads this to keep the motor locked until reboot and keep the pending-install record.
            assertTrue(thrown.single() is DaemonBundleInstaller.RestoreFailedCancellation, thrown.toString())

            // A rollback that worked is a plain cancel: nothing needs restoring.
            thrown.clear()
            runBlocking {
                job = launch {
                    job.cancel()
                    try {
                        AppUpdateManager.installStagedApk(INSTALL_CMD, daemonSwapped = true, runRoot = { null }, rollbackDaemon = { true })
                    } catch (e: Throwable) {
                        thrown += e
                        throw e
                    }
                }
                job.join()
            }
            assertFalse(thrown.single() is DaemonBundleInstaller.RestoreFailedCancellation, thrown.toString())
        } finally {
            AppUpdateManager.clearUpdatesBlockedForTest()
        }
    }

    @Test
    fun `su that can't start pm install rolls back without waiting`() = runVirtual {
        val calls = mutableListOf<String>()
        val execFailed = RootShell.CommandResult(RootShell.EXEC_FAILED, "", "su: not found")

        val outcome = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { execFailed },
            rollbackDaemon = { calls += "rollback"; true },
            // Even a changed stamp (another install) isn't this one: su never started pm.
            installedApk = { calls += "pm?"; InstalledApk.NEW },
            installRunning = { calls += "running?"; true }
        )

        assertEquals(StagedInstallOutcome.Failed(execFailed, daemonRestored = true), outcome)
        assertEquals(listOf("rollback"), calls, "nothing ran, so there is nothing to wait for or look up")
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
    fun `apkInstallRefusal refuses another package, another signer and a lower versionCode`() {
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
    fun `the install command fails only when pm install does, relaunches after it succeeds, and not within a second of a failure`(@TempDir tmpDir: Path) {
        val built = AppUpdateManager.buildInstallCommand("/data/local/tmp/swonal-update.apk", restartDaemon = false)
        assertFalse(Regex("pm install[^;]* -d ").containsMatchIn(built), "no downgrades: apkInstallRefusal assumes pm's rule without -d")
        assertTrue(built.contains("; pm install -r \"/data/local/tmp/swonal-update.apk\"; st=\$?; "), built)

        val relaunched = tmpDir.resolve("relaunched").toFile()
        val once = tmpDir.resolve("relaunch.once").toFile().absolutePath.replace('\\', '/')
        // Run with a staged APK inside tmpDir: the fixture's rm is the real one.
        val apk = tmpDir.resolve("swonal-update.apk").toFile().absolutePath.replace('\\', '/')
        val command = built.replace(AppUpdateManager.RELAUNCH_ONCE_DIR, once).replace("/data/local/tmp/swonal-update.apk", apk)
        assertFalse(command.contains("/data/local/tmp"), command)
        val am = "am() { echo > \"${relaunched.absolutePath.replace('\\', '/')}\"; }; sleep() { :; }; "

        // The staged APK can't be removed after Android committed it: still a successful install.
        val cleanupFails = runSh(tmpDir, "pm() { echo \"pm \$*\"; return 0; }; rm() { [ \"\$1\" = -rf ] && command rm \"\$@\"; [ \"\$1\" = -rf ]; }; $am$command")
        assertEquals(0, cleanupFails.first, cleanupFails.second)
        assertTrue(cleanupFails.second.contains("pm install -r $apk"), cleanupFails.second)
        val waited = System.nanoTime()
        while (!relaunched.exists() && System.nanoTime() - waited < TimeUnit.SECONDS.toNanos(30)) Thread.sleep(100)
        assertTrue(relaunched.delete(), "the app is relaunched after a successful install")

        val pmFails = runSh(tmpDir, "pm() { return 7; }; rm() { command rm \"\$@\"; }; $am$command")
        assertEquals(7, pmFails.first, "pm's own status")
        // On a failed install the command never enters its relaunch branch; this checks only that no
        // relaunch shows up within a second.
        Thread.sleep(1000)
        assertFalse(relaunched.exists(), "no relaunch within a second of a failed install")

        val withRestart = AppUpdateManager.buildInstallCommand("/x.apk", restartDaemon = true)
        assertTrue(
            withRestart.contains("if [ \"\$st\" -eq 0 ]; then if mkdir ") &&
                withRestart.contains("then ( ${DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET}; sleep 1 && am start"),
            withRestart
        )
        assertFalse(withRestart.contains("(("), "must not emit adjacent '((' that mksh lexes as arithmetic eval: $withRestart")
        assertTrue(withRestart.contains(AppUpdateManager.buildRelaunchCommand(restartDaemon = true)), withRestart)
    }

    @Test
    fun `a failed pm install keeps the new daemon when PackageManager shows the new APK installed`() = runVirtual {
        val calls = mutableListOf<String>()
        val failed = RootShell.CommandResult(1, "Success", "rm: can't remove")
        val rollback: suspend () -> Boolean = { calls += "rollback"; true }

        val kept = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { command -> if (command == INSTALL_CMD) failed else RootShell.CommandResult(0, "", "").also { calls += "root $command" } },
            rollbackDaemon = rollback,
            installedApk = { InstalledApk.NEW },
            relaunchCmd = "relaunch",
            runRelaunch = { command -> RootShell.CommandResult(0, "", "").also { calls += command } }
        )
        assertEquals(StagedInstallOutcome.Installed, kept, "the APK is the new one, so the install is done")
        assertEquals(listOf("relaunch"), calls, "no rollback under the new APK; the skipped restart and relaunch are run")
        calls.clear()

        val pmFailed = RootShell.CommandResult(1, "", "Failure [INSTALL_FAILED_INTERNAL_ERROR]")
        val notInstalled = AppUpdateManager.installStagedApk(
            INSTALL_CMD, daemonSwapped = true, { pmFailed }, rollback, installedApk = { InstalledApk.OLD }, installRunning = { false }
        )
        assertEquals(StagedInstallOutcome.Failed(pmFailed, daemonRestored = true), notInstalled)
        assertEquals(listOf("rollback"), calls)
        assertEquals(0L, testScheduler.currentTime, "the old APK is confirmed, so nothing is waited for")
    }

    @Test
    fun `compareApkStamps tells the old, the new and an unreadable APK apart`() {
        assertEquals(InstalledApk.OLD, AppUpdateManager.compareApkStamps("10/1000", "10/1000"))
        assertEquals(InstalledApk.NEW, AppUpdateManager.compareApkStamps("10/1000", "11/2000"))
        assertEquals(InstalledApk.UNKNOWN, AppUpdateManager.compareApkStamps(null, "11/2000"), "no stamp before pm install")
        assertEquals(InstalledApk.UNKNOWN, AppUpdateManager.compareApkStamps("10/1000", null), "no stamp now")
        assertEquals(InstalledApk.UNKNOWN, AppUpdateManager.compareApkStamps(null, null))
    }

    @Test
    fun `a failed pm install whose APK can't be read is settled and never rolled back on unknown`() = runVirtual {
        val calls = mutableListOf<String>()
        val failed = RootShell.CommandResult(1, "", "Failure")
        val rollback: suspend () -> Boolean = { calls += "rollback"; true }
        val unreadable = listOf<() -> InstalledApk>({ InstalledApk.UNKNOWN }, { throw IllegalStateException("PackageManager died") })

        // Unreadable throughout (e.g. no stamp before pm install), with pm gone: kept, never rolled back.
        for (installedApk in unreadable) {
            val start = testScheduler.currentTime
            val outcome = AppUpdateManager.installStagedApk(
                INSTALL_CMD, daemonSwapped = true, { failed }, rollback,
                installedApk = installedApk, installRunning = { false }, disarmRelaunch = { calls += "disarm" }
            )
            assertEquals(StagedInstallOutcome.Unsettled("Failure"), outcome)
            assertEquals(AppUpdateManager.INSTALL_SETTLE_WINDOW_MS, testScheduler.currentTime - start, "waited the whole settle window")
        }
        assertEquals(emptyList<String>(), calls, "no rollback without knowing which APK is in, and the relaunch stays armed")
        calls.clear()

        // Unreadable, then the new APK shows up: Android committed it, so the new daemon stays.
        var reads = 0
        val committed = AppUpdateManager.installStagedApk(
            INSTALL_CMD, daemonSwapped = true, { failed }, rollback,
            installedApk = { if (++reads >= 3) InstalledApk.NEW else InstalledApk.UNKNOWN }, installRunning = { false }
        )
        assertEquals(StagedInstallOutcome.Installed, committed)
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `an unreadable APK stamp starts the grace period over and never counts toward a rollback`() = runVirtual {
        val calls = mutableListOf<String>()
        val lost = RootShell.CommandResult(RootShell.OUTCOME_UNKNOWN, "", "read failed")
        val poll = AppUpdateManager.INSTALL_SETTLE_POLL_MS
        val gracePolls = (AppUpdateManager.INSTALL_GONE_GRACE_MS / poll).toInt()
        // pm is gone throughout. The stamp reads old, then fails once just before the grace ends,
        // then reads old again: the rollback waits a full grace period after that failed read.
        val stamps = List(gracePolls) { InstalledApk.OLD } + InstalledApk.UNKNOWN
        var read = 0

        val outcome = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { lost },
            rollbackDaemon = { calls += "rollback"; true },
            installedApk = { calls += "stamp?"; stamps.getOrElse(read++) { InstalledApk.OLD } },
            installRunning = { false }
        )

        assertEquals(StagedInstallOutcome.Failed(lost, daemonRestored = true), outcome)
        assertEquals(List(stamps.size + 1 + gracePolls) { "stamp?" } + "rollback", calls)
        assertEquals((stamps.size + gracePolls) * poll, testScheduler.currentTime)
    }

    @Test
    fun `an installed APK whose root relaunch fails is reported and relaunched without root`() = runVirtual {
        val calls = mutableListOf<String>()
        val failed = RootShell.CommandResult(1, "", "Failure")
        val relaunchFails = RootShell.CommandResult(1, "", "su: denied")

        for ((relaunch, detail) in listOf(relaunchFails to "su: denied", null to "su did not answer")) {
            calls.clear()
            val outcome = AppUpdateManager.installStagedApk(
                INSTALL_CMD,
                daemonSwapped = true,
                runRoot = { failed },
                rollbackDaemon = { calls += "rollback"; true },
                installedApk = { InstalledApk.NEW },
                relaunchCmd = "relaunch",
                runRelaunch = { relaunch },
                armRelaunch = { calls += "arm $it" },
                disarmRelaunch = { calls += "disarm" }
            )

            assertEquals(StagedInstallOutcome.InstalledNotRelaunched(detail), outcome)
            assertEquals(
                listOf("arm ${AppUpdateManager.RELAUNCH_FALLBACK_LEAD_MS}", "arm ${AppUpdateManager.RELAUNCH_FALLBACK_SOON_MS}"),
                calls,
                "armed before pm install, brought forward once the root relaunch failed, and no rollback under the new APK"
            )
        }
    }

    @Test
    fun `the relaunch without root is armed before pm install and kept ahead until the outcome is settled`() = runVirtual {
        val calls = mutableListOf<String>()
        val rearm = AppUpdateManager.RELAUNCH_FALLBACK_REARM_MS
        // Ends between the third and fourth re-arm.
        val installTakes = 3 * rearm + rearm / 3

        val installed = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { calls += "pm install"; delay(installTakes); RootShell.CommandResult(0, "Success", "") },
            rollbackDaemon = { calls += "rollback"; true },
            armRelaunch = { calls += "arm $it" },
            disarmRelaunch = { calls += "disarm" }
        )

        assertEquals(StagedInstallOutcome.Installed, installed)
        val arm = "arm ${AppUpdateManager.RELAUNCH_FALLBACK_LEAD_MS}"
        // Armed at 0, then every rearm while pm install runs; left armed for the relaunched app to remove.
        assertEquals(listOf(arm, "pm install", arm, arm, arm), calls)
        assertEquals(installTakes, testScheduler.currentTime)

        calls.clear()
        val failed = RootShell.CommandResult(1, "", "Failure")
        AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { failed },
            rollbackDaemon = { calls += "rollback"; true },
            armRelaunch = { calls += "arm $it" },
            disarmRelaunch = { calls += "disarm" }
        )
        assertEquals(listOf(arm, "rollback", "disarm"), calls, "the old APK stays, so nothing is to be relaunched")
    }

    @Test
    fun `a lost install result that commits late keeps the new daemon`() = runVirtual {
        val calls = mutableListOf<String>()
        val lost = RootShell.CommandResult(RootShell.OUTCOME_UNKNOWN, "", "read failed")
        var checks = 0

        val outcome = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { lost },
            rollbackDaemon = { calls += "rollback"; true },
            // pm is still running; Android commits the APK on the fourth check.
            installedApk = { if (++checks >= 4) InstalledApk.NEW else InstalledApk.OLD },
            installRunning = { true },
            relaunchCmd = "relaunch",
            runRelaunch = { command -> RootShell.CommandResult(0, "", "").also { calls += command } }
        )

        assertEquals(StagedInstallOutcome.Installed, outcome)
        assertEquals(listOf("relaunch"), calls, "no rollback on the first unchanged stamp")
        assertEquals(3 * AppUpdateManager.INSTALL_SETTLE_POLL_MS, testScheduler.currentTime)
    }

    @Test
    fun `a lost install result rolls back only once pm is gone and the APK stayed the old one for the grace period`() = runVirtual {
        val calls = mutableListOf<String>()
        val lost = RootShell.CommandResult(RootShell.OUTCOME_UNKNOWN, "", "read failed")
        val poll = AppUpdateManager.INSTALL_SETTLE_POLL_MS
        val gracePolls = (AppUpdateManager.INSTALL_GONE_GRACE_MS / poll).toInt()
        // Running for three checks, gone for a while, then a check that can't tell and one that finds
        // pm (or dex2oat) running again: each starts the grace over. Gone from the tenth check on.
        val answers = listOf<Boolean?>(true, true, true, false, false, null, false, false, true)
        var check = 0

        val outcome = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { lost },
            rollbackDaemon = { calls += "rollback"; true },
            installedApk = { InstalledApk.OLD },
            installRunning = { calls += "running?"; answers.getOrElse(check++) { false } }
        )

        assertEquals(StagedInstallOutcome.Failed(lost, daemonRestored = true), outcome)
        assertEquals(List(answers.size + 1 + gracePolls) { "running?" } + "rollback", calls, "pm is checked on every poll")
        assertEquals((answers.size + gracePolls) * poll, testScheduler.currentTime)
    }

    @Test
    fun `an install that commits after pm is gone keeps the new daemon`() = runVirtual {
        val calls = mutableListOf<String>()
        val lost = RootShell.CommandResult(RootShell.OUTCOME_UNKNOWN, "", "su killed")
        var checks = 0

        // Android commits the APK a few polls after the killed pm client is gone (API 23 installs asynchronously).
        val late = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { lost },
            rollbackDaemon = { calls += "rollback"; true },
            installedApk = { if (++checks >= 5) InstalledApk.NEW else InstalledApk.OLD },
            installRunning = { false }
        )
        assertEquals(StagedInstallOutcome.Installed, late)

        // pm is seen gone and the new APK is in on the same poll.
        val samePoll = AppUpdateManager.installStagedApk(
            INSTALL_CMD,
            daemonSwapped = true,
            runRoot = { lost },
            rollbackDaemon = { calls += "rollback"; true },
            installedApk = { InstalledApk.NEW },
            installRunning = { false },
            goneGraceMs = 0L
        )
        assertEquals(StagedInstallOutcome.Installed, samePoll)
        assertEquals(emptyList<String>(), calls, "no rollback under the new APK")
    }

    @Test
    fun `an install result other than pm's failure report under the old APK is settled, never rolled back at once`() = runVirtual {
        val calls = mutableListOf<String>()
        val poll = AppUpdateManager.INSTALL_SETTLE_POLL_MS
        val gracePolls = AppUpdateManager.INSTALL_GONE_GRACE_MS / poll
        // 137 and 143: the pm client killed by SIGKILL or SIGTERM; 9, 15 and 1: su killed by SIGKILL,
        // SIGTERM or SIGHUP as Android 6 may report it (1 with no "Failure" report); 2: any other status.
        for (exit in listOf(137, 143, 9, 15, 1, 2)) {
            val killed = RootShell.CommandResult(exit, "", "Killed")

            // pm stays gone and the APK the old one: put back only after the whole grace period.
            calls.clear()
            val start = testScheduler.currentTime
            val rolledBack = AppUpdateManager.installStagedApk(
                INSTALL_CMD, daemonSwapped = true, runRoot = { killed }, rollbackDaemon = { calls += "rollback"; true },
                installedApk = { InstalledApk.OLD }, installRunning = { calls += "running?"; false }
            )
            assertEquals(StagedInstallOutcome.Failed(killed, daemonRestored = true), rolledBack, "exit $exit")
            assertEquals(List(gracePolls.toInt() + 1) { "running?" } + "rollback", calls, "exit $exit: settled first")
            assertEquals(gracePolls * poll, testScheduler.currentTime - start, "exit $exit")

            // Android commits the APK a few polls later: the new daemon stays.
            calls.clear()
            var checks = 0
            val late = AppUpdateManager.installStagedApk(
                INSTALL_CMD, daemonSwapped = true, runRoot = { killed }, rollbackDaemon = { calls += "rollback"; true },
                installedApk = { if (++checks >= 4) InstalledApk.NEW else InstalledApk.OLD }, installRunning = { false }
            )
            assertEquals(StagedInstallOutcome.Installed, late, "exit $exit")
            assertEquals(emptyList<String>(), calls, "exit $exit: no rollback")
        }

        // pm's own failure report under the old APK is final: put back at once.
        assertTrue(AppUpdateManager.pmReportedFailure(RootShell.CommandResult(1, "Failure [INSTALL_FAILED_INVALID_APK]", "")))
        assertFalse(AppUpdateManager.pmReportedFailure(RootShell.CommandResult(1, "", "")))
        assertFalse(AppUpdateManager.pmReportedFailure(RootShell.CommandResult(9, "", "Failure")))
        calls.clear()
        val failed = RootShell.CommandResult(AppUpdateManager.PM_FAILED_EXIT, "", "Failure [INSTALL_FAILED_INVALID_APK]")
        val start = testScheduler.currentTime
        val outcome = AppUpdateManager.installStagedApk(
            INSTALL_CMD, daemonSwapped = true, runRoot = { failed }, rollbackDaemon = { calls += "rollback"; true },
            installedApk = { InstalledApk.OLD }, installRunning = { calls += "running?"; false }
        )
        assertEquals(StagedInstallOutcome.Failed(failed, daemonRestored = true), outcome)
        assertEquals(listOf("rollback"), calls)
        assertEquals(start, testScheduler.currentTime)
    }

    /** Runs [block] with the lock-origin flags and the tree check as given, restoring them after. */
    private fun withLockOrigin(update: Boolean, restored: Boolean, block: () -> Unit) {
        val install = PendingInstall.installRebootLock
        val restore = com.swonal.kiosk.util.DevicePower.lockRestoredAtStartup
        val wasInstall = install.get()
        val wasRestored = restore.get()
        AppUpdateManager.resetDaemonTreeCheckForTest()
        AppUpdateManager.manualDaemonRestorePending.set(false)
        install.set(update)
        restore.set(restored)
        try {
            block()
        } finally {
            runBlocking { AppUpdateManager.treeCheckJob?.join() }
            install.set(wasInstall)
            restore.set(wasRestored)
            AppUpdateManager.manualDaemonRestorePending.set(false)
            AppUpdateManager.resetDaemonTreeCheckForTest()
        }
    }

    @Test
    fun `the tree probe's answer is read strictly`() {
        fun probe(code: Int, out: String) = RootShell.CommandResult(code, out, "")
        assertEquals(PendingInstall.TreeProbe.PRESENT, PendingInstall.treeProbeAnswer(probe(0, "present\n")))
        assertEquals(PendingInstall.TreeProbe.MISSING, PendingInstall.treeProbeAnswer(probe(0, "missing")))
        for (unclear in listOf(null, probe(0, "none"), probe(0, ""), probe(1, "present"), probe(RootShell.EXEC_FAILED, ""), probe(RootShell.OUTCOME_UNKNOWN, ""))) {
            assertEquals(PendingInstall.TreeProbe.UNKNOWN, PendingInstall.treeProbeAnswer(unclear), "$unclear")
        }
        // The command checks the live tree first, then its backup.
        val command = PendingInstall.buildDaemonTreeProbeCommand()
        val live = command.indexOf("[ -d \"${DaemonBundleInstaller.DAEMON_DIR}\" ]")
        val backup = command.indexOf("[ -d \"${DaemonBundleInstaller.DAEMON_BACKUP_DIR}\" ]")
        assertTrue(live in 0 until backup, command)
    }

    @Test
    fun `a Restart or Shut Down lock of this process keeps its message and checks no tree`() =
        withLockOrigin(update = false, restored = false) {
            var probes = 0
            AppUpdateManager.daemonTreeProbe = { probes++; RootShell.CommandResult(0, "missing", "") }
            assertEquals(com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
            assertNull(AppUpdateManager.treeCheckJob)
            assertEquals(0, probes)
        }

    @Test
    fun `an update's lock says to check the tree before, while and unless a check finds it in place`() {
        val unchecked = AppUpdateManager.UNCHECKED_TREE_LOCKED_MESSAGE
        val tapRestart = com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE
        assertTrue(unchecked.contains("Before restarting, check that /data/swonal/packages/tonal-daemon is there"), unchecked)
        // The path is the one the update and the boot deploy install to.
        assertTrue(unchecked.contains("check that ${DaemonBundleInstaller.DAEMON_DIR} is there"), unchecked)
        assertEquals(DaemonBundleInstaller.DAEMON_DIR, com.swonal.kiosk.receiver.DaemonDeployer.INSTALL_DIR)
        assertTrue(unchecked.contains("if only tonal-daemon.bak is, copy it and every config.yaml aside"), unchecked)
        // An update's lock of this process, and one restored at startup (origin unknown), alike.
        for ((update, restored) in listOf(true to false, false to true)) {
            for ((answer, after) in listOf<Pair<() -> RootShell.CommandResult?, String>>(
                { RootShell.CommandResult(0, "present", "") } to tapRestart,
                { RootShell.CommandResult(0, "missing", "") } to AppUpdateManager.MANUAL_RESTORE_LOCKED_MESSAGE,
                { RootShell.CommandResult(0, "none", "") } to unchecked,
                { null } to unchecked,
                { throw IllegalStateException("su crashed") } to unchecked
            )) withLockOrigin(update, restored) {
                val asked = kotlinx.coroutines.CompletableDeferred<Unit>()
                val reply = kotlinx.coroutines.CompletableDeferred<Unit>()
                var probes = 0
                AppUpdateManager.daemonTreeProbe = { probes++; asked.complete(Unit); reply.await(); answer() }
                // Before any check ran.
                assertNull(AppUpdateManager.treeCheckJob)
                assertEquals(unchecked, AppUpdateManager.lockedUntilRebootMessage(), "before the check")
                assertNotNull(
                    runBlocking { kotlinx.coroutines.withTimeoutOrNull(10_000L) { asked.await() } },
                    "the tree probe didn't start"
                )
                // While it runs: the same, and no second check starts.
                assertEquals(unchecked, AppUpdateManager.lockedUntilRebootMessage(), "while it runs")
                reply.complete(Unit)
                runBlocking { AppUpdateManager.treeCheckJob!!.join() }
                assertEquals(1, probes)
                assertEquals(after, AppUpdateManager.lockedUntilRebootMessage(), "update=$update restored=$restored")
            }
        }
    }

    @Test
    fun `a tree check never clears a manual restore flagged elsewhere, and a timed-out probe counts as no answer`() =
        withLockOrigin(update = true, restored = false) {
            AppUpdateManager.manualDaemonRestorePending.set(true)
            AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "present", "") }
            runBlocking { AppUpdateManager.checkDaemonTree() }
            assertEquals(AppUpdateManager.MANUAL_RESTORE_LOCKED_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
            AppUpdateManager.manualDaemonRestorePending.set(false)
            assertEquals(com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())

            // A probe that never answers is cut off and changes nothing (and the next check waits).
            AppUpdateManager.resetDaemonTreeCheckForTest()
            AppUpdateManager.daemonTreeProbe = { kotlinx.coroutines.awaitCancellation() }
            runVirtual { AppUpdateManager.checkDaemonTree() }
            assertEquals(AppUpdateManager.UNCHECKED_TREE_LOCKED_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
            assertNull(AppUpdateManager.treeCheckJob)
        }

    @Test
    fun `after a check with no clear answer the next one waits 30 seconds`() =
        withLockOrigin(update = false, restored = true) {
            var now = 1_000_000L
            AppUpdateManager.treeCheckClockMs = { now }
            var probes = 0
            AppUpdateManager.daemonTreeProbe = { probes++; RootShell.CommandResult(0, "none", "") }
            runBlocking { AppUpdateManager.checkDaemonTree() }
            assertEquals(1, probes)
            for (later in listOf(0L, 1L, AppUpdateManager.TREE_CHECK_RETRY_MS - 1)) {
                now = 1_000_000L + later
                assertEquals(AppUpdateManager.UNCHECKED_TREE_LOCKED_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
                assertNull(AppUpdateManager.treeCheckJob, "no check $later ms after an unclear one")
            }
            assertEquals(1, probes)
            // 30 s on, the next refusal checks again; a check that fails (no answer) waits too.
            now = 1_000_000L + AppUpdateManager.TREE_CHECK_RETRY_MS
            AppUpdateManager.daemonTreeProbe = { probes++; null }
            assertEquals(AppUpdateManager.UNCHECKED_TREE_LOCKED_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
            runBlocking { AppUpdateManager.treeCheckJob!!.join() }
            assertEquals(2, probes)
            assertEquals(AppUpdateManager.UNCHECKED_TREE_LOCKED_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
            assertEquals(AppUpdateManager.DAEMON_SYNC_UNCHECKED_MESSAGE, AppUpdateManager.beginDaemonSync())
            runBlocking { AppUpdateManager.treeCheckJob!!.join() }
            assertEquals(2, probes)
            // A clear answer is acted on as soon as a later check gets one.
            now += AppUpdateManager.TREE_CHECK_RETRY_MS
            AppUpdateManager.daemonTreeProbe = { probes++; RootShell.CommandResult(0, "present", "") }
            AppUpdateManager.lockedUntilRebootMessage()
            runBlocking { AppUpdateManager.treeCheckJob!!.join() }
            assertEquals(3, probes)
            assertEquals(com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
        }

    @Test
    fun `the unreadable power record's notice says to check the daemon tree unless its lock can't be an update's or the tree is in place`() {
        val power = com.swonal.kiosk.util.DevicePower
        // Read on its own, the record's lock may be an update's: unchecked, it says to check the tree.
        withLockOrigin(update = false, restored = true) {
            AppUpdateManager.daemonTreeProbe = { null }
            val unchecked = AppUpdateManager.recordUnreadableMessage()
            assertTrue(unchecked.startsWith("Swonal couldn't read its power-action record from storage, so weight stays locked until Swonal can read it again. "), unchecked)
            assertTrue(unchecked.endsWith(AppUpdateManager.UNCHECKED_TREE_LOCKED_MESSAGE), unchecked)
            assertFalse(unchecked.contains("Tap Restart in Settings, or use the power switch"), unchecked)
            AppUpdateManager.manualDaemonRestorePending.set(true)
            assertTrue(AppUpdateManager.recordUnreadableMessage().endsWith(AppUpdateManager.MANUAL_RESTORE_LOCKED_MESSAGE))
            AppUpdateManager.manualDaemonRestorePending.set(false)
            runBlocking { AppUpdateManager.treeCheckJob?.join() }
            AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "present", "") }
            runBlocking { AppUpdateManager.checkDaemonTree() }
            assertEquals(power.RECORD_UNREADABLE_MESSAGE, AppUpdateManager.recordUnreadableMessage())
        }
        withLockOrigin(update = false, restored = false) {
            assertEquals(power.RECORD_UNREADABLE_MESSAGE, AppUpdateManager.recordUnreadableMessage())
        }
        val activity = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(activity.contains("Toast.makeText(applicationContext, com.swonal.kiosk.net.AppUpdateManager.recordUnreadableMessage(), Toast.LENGTH_LONG).show()"))
        assertFalse(activity.contains("DevicePower.RECORD_UNREADABLE_MESSAGE, Toast"))
    }

    @Test
    fun `Sync Local Daemon is refused while the previous daemon may need recovering or an update runs, and allowed otherwise`() {
        val running = AppUpdateManager.isUpdateInProgress
        val handoff = AppUpdateManager.daemonHandoffInProgress
        val wasRunning = running.get()
        val wasHandoff = handoff.get()
        try {
            // A Restart / Shut Down lock of this process (or no lock): main's behaviour, it syncs.
            withLockOrigin(update = false, restored = false) {
                assertNull(AppUpdateManager.beginDaemonSync())
                // One sync at a time.
                assertEquals("The motor daemon is already syncing.", AppUpdateManager.beginDaemonSync())
                AppUpdateManager.endDaemonSync()
                assertNull(AppUpdateManager.beginDaemonSync())
                AppUpdateManager.endDaemonSync()
            }
            for ((update, restored) in listOf(true to false, false to true, true to true)) {
                withLockOrigin(update, restored) {
                    // A lock that may be an update's, unchecked: refused, and a check starts.
                    var probes = 0
                    AppUpdateManager.daemonTreeProbe = { probes++; null }
                    assertEquals(AppUpdateManager.DAEMON_SYNC_UNCHECKED_MESSAGE, AppUpdateManager.beginDaemonSync())
                    runBlocking { AppUpdateManager.treeCheckJob!!.join() }
                    assertEquals(1, probes)
                    // Missing tree: recover first.
                    AppUpdateManager.resetDaemonTreeCheckForTest()
                    AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "missing", "") }
                    runBlocking { AppUpdateManager.checkDaemonTree() }
                    assertEquals(AppUpdateManager.DAEMON_SYNC_RECOVER_FIRST_MESSAGE, AppUpdateManager.beginDaemonSync())
                    // Confirmed in place: it syncs.
                    AppUpdateManager.manualDaemonRestorePending.set(false)
                    AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "present", "") }
                    runBlocking { AppUpdateManager.checkDaemonTree() }
                    assertNull(AppUpdateManager.beginDaemonSync(), "update=$update restored=$restored")
                    AppUpdateManager.endDaemonSync()
                }
            }
            withLockOrigin(update = false, restored = false) {
                // A manual restore flagged by a failed update, whatever the lock: recover first.
                AppUpdateManager.manualDaemonRestorePending.set(true)
                assertEquals(AppUpdateManager.DAEMON_SYNC_RECOVER_FIRST_MESSAGE, AppUpdateManager.beginDaemonSync())
                AppUpdateManager.manualDaemonRestorePending.set(false)
                // An update or its handoff runs: refused, so two deploys never race.
                running.set(true)
                assertEquals(AppUpdateManager.DAEMON_SYNC_UPDATE_RUNNING_MESSAGE, AppUpdateManager.beginDaemonSync())
                running.set(false)
                handoff.set(true)
                assertEquals(AppUpdateManager.DAEMON_SYNC_STARTUP_CHECK_MESSAGE, AppUpdateManager.beginDaemonSync())
                handoff.set(false)
                assertNull(AppUpdateManager.beginDaemonSync())
                AppUpdateManager.endDaemonSync()
            }
        } finally {
            running.set(wasRunning)
            handoff.set(wasHandoff)
            AppUpdateManager.endDaemonSync()
        }
        // The settings buttons claim the sync before the forced deploy and release it once it has ended;
        // an update isn't admitted while a sync runs; the startup settling of an earlier install refuses it.
        val settings = File("src/main/java/com/swonal/kiosk/ui/dialogs/AppSettingsDialog.kt").readText().replace("\r\n", "\n")
        val sync = settings.substringAfter("private fun triggerBundledDaemonSync(button: TextView) {").substringBefore("\n    private fun ")
        val claim = sync.indexOf("com.swonal.kiosk.net.AppUpdateManager.beginDaemonSync()?.let { refusal ->")
        val deploy = sync.indexOf("BootReceiver.deployBundledDaemonRun(\n                        appContext,\n                        force = true,\n                        stageName = com.swonal.kiosk.receiver.BootReceiver.SYNC_STAGE_NAME\n                    )")
        val release = sync.indexOf("com.swonal.kiosk.net.AppUpdateManager.endDaemonSync(timedOut)")
        // Claimed after everything that could throw, right before the undispatched launch.
        val lastThrowing = sync.indexOf("val scope = viewLifecycleOwner.lifecycleScope")
        val launch = sync.indexOf("scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {\n            val outcome = try {")
        assertTrue(lastThrowing in 0 until claim && claim < launch && launch < deploy && deploy < release, sync)
        assertTrue(sync.substring(deploy, release).contains("timedOut = run.timedOut"), sync)
        assertTrue(sync.substring(deploy, release).contains("} finally {"), sync)
        assertEquals(2, Regex("triggerBundledDaemonSync\\((syncDaemonBtn|manualSyncBtn)\\)").findAll(settings).count())
        // The boot receiver's deploy reports a timed-out root command.
        val boot = File("src/main/java/com/swonal/kiosk/receiver/BootReceiver.kt").readText().replace("\r\n", "\n")
        assertTrue(boot.contains("DeployRun(outcome, result.timedOut)"), boot)
    }

    @Test
    fun `an update isn't admitted while a sync runs, and a sync isn't claimed while an update runs`() {
        val running = AppUpdateManager.isUpdateInProgress
        val wasRunning = running.get()
        running.set(false)
        try {
            withLockOrigin(update = false, restored = false) {
                assertNull(AppUpdateManager.beginDaemonSync())
                assertEquals(AppUpdateManager.DAEMON_SYNC_RUNNING_UPDATE_MESSAGE, AppUpdateManager.claimUpdateUnlessSyncing())
                assertFalse(running.get(), "a refused update claims nothing")
                AppUpdateManager.endDaemonSync()
                assertNull(AppUpdateManager.claimUpdateUnlessSyncing())
                assertTrue(running.get())
                assertEquals("An update is already in progress", AppUpdateManager.claimUpdateUnlessSyncing())
                assertEquals(AppUpdateManager.DAEMON_SYNC_UPDATE_RUNNING_MESSAGE, AppUpdateManager.beginDaemonSync())
            }
        } finally {
            running.set(wasRunning)
        }
        // The update's admission claims through it, under the reboot-lock gate, and says why it refused.
        val manager = File("src/main/java/com/swonal/kiosk/net/AppUpdateManager.kt").readText().replace("\r\n", "\n")
        assertTrue(manager.contains("admissionRefusal = claimUpdateUnlessSyncing()\n                admissionRefusal == null"))
        assertTrue(manager.contains("UpdateInstallResult.Failed(admissionRefusal ?: \"An update is already in progress\")"))
    }

    @Test
    fun `a sync is refused while the startup update check runs`() = withLockOrigin(update = false, restored = false) {
        val recovery = kotlinx.coroutines.Job()
        AppUpdateManager.pendingInstallRecovery.start { recovery }
        try {
            assertEquals(AppUpdateManager.DAEMON_SYNC_STARTUP_CHECK_MESSAGE, AppUpdateManager.beginDaemonSync())
        } finally {
            recovery.cancel()
        }
        assertNull(AppUpdateManager.beginDaemonSync())
        AppUpdateManager.endDaemonSync()
    }

    @Test
    fun `a sync that timed out forgets the confirmed tree and refuses syncs and updates with the careful text until restart`() {
        try {
            withLockOrigin(update = false, restored = true) {
                AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "present", "") }
                runBlocking { AppUpdateManager.checkDaemonTree() }
                assertEquals(com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
                assertNull(AppUpdateManager.beginDaemonSync())
                AppUpdateManager.daemonTreeProbe = { null }
                AppUpdateManager.endDaemonSync(timedOut = true)
                // The trees are unknown again.
                assertEquals(AppUpdateManager.UNCHECKED_TREE_LOCKED_MESSAGE, AppUpdateManager.lockedUntilRebootMessage())
                val text = AppUpdateManager.DAEMON_SYNC_TIMED_OUT_MESSAGE
                assertTrue(text.startsWith("A motor daemon sync didn't finish and may still be running. Wait a minute, then before restarting check that ${DaemonBundleInstaller.DAEMON_DIR} is there"), text)
                assertTrue(text.contains("copy it and every config.yaml aside and recover first"), text)
                assertTrue(text.endsWith("Then restart the Tonal before updating."), text)
                assertEquals(text, AppUpdateManager.updatesBlockedUntilRestart())
                assertEquals(text, AppUpdateManager.updateBlockedMessage(text))
                // Even once a later check finds the tree, a sync stays refused until restart.
                AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "present", "") }
                runBlocking { AppUpdateManager.treeCheckJob?.join(); AppUpdateManager.checkDaemonTree() }
                assertEquals(text, AppUpdateManager.beginDaemonSync())
            }
            AppUpdateManager.clearUpdatesBlockedForTest()
            // With no lock at all, a timed-out sync still blocks; a finished one doesn't.
            withLockOrigin(update = false, restored = false) {
                assertNull(AppUpdateManager.beginDaemonSync())
                AppUpdateManager.endDaemonSync(timedOut = false)
                assertNull(AppUpdateManager.updatesBlockedUntilRestart())
                assertNull(AppUpdateManager.beginDaemonSync())
                AppUpdateManager.endDaemonSync(timedOut = true)
                assertEquals(AppUpdateManager.DAEMON_SYNC_TIMED_OUT_MESSAGE, AppUpdateManager.beginDaemonSync())
            }
            AppUpdateManager.clearUpdatesBlockedForTest()
            // Another reason updates wait for a restart (an unsettled install keeps the original tree in .bak) refuses a sync too.
            withLockOrigin(update = false, restored = false) {
                AppUpdateManager.blockUpdatesUntilRestart("the install couldn't be confirmed")
                assertEquals("Daemon sync is off until the Tonal restarts: the install couldn't be confirmed.", AppUpdateManager.beginDaemonSync())
                assertEquals("Restart the Tonal before updating again: the install couldn't be confirmed.", AppUpdateManager.updateBlockedMessage("the install couldn't be confirmed"))
            }
        } finally {
            AppUpdateManager.clearUpdatesBlockedForTest()
        }
        val manager = File("src/main/java/com/swonal/kiosk/net/AppUpdateManager.kt").readText().replace("\r\n", "\n")
        assertTrue(manager.contains("UpdateInstallResult.Failed(updateBlockedMessage(reason), retryable = false)"))
    }

    @Test
    fun `syncs and updates are refused from the boot broadcast until the boot deploy has ended, then admitted`() {
        val running = AppUpdateManager.isUpdateInProgress
        val wasRunning = running.get()
        running.set(false)
        try {
            withLockOrigin(update = false, restored = false) {
                AppUpdateManager.clearUpdatesBlockedForTest()
                // Set by the broadcast itself, before the background work starts.
                AppUpdateManager.beginBootDeploy()
                assertEquals(AppUpdateManager.DAEMON_SYNC_BOOT_DEPLOY_MESSAGE, AppUpdateManager.beginDaemonSync())
                assertEquals(AppUpdateManager.BOOT_DEPLOY_RUNNING_UPDATE_MESSAGE, AppUpdateManager.claimUpdateUnlessSyncing())
                assertFalse(running.get(), "a refused update claims nothing")
                var ran = false
                assertTrue(AppUpdateManager.runBootDeploy {
                    ran = true
                    assertEquals(AppUpdateManager.DAEMON_SYNC_BOOT_DEPLOY_MESSAGE, AppUpdateManager.beginDaemonSync())
                    assertEquals(AppUpdateManager.BOOT_DEPLOY_RUNNING_UPDATE_MESSAGE, AppUpdateManager.claimUpdateUnlessSyncing())
                    false
                })
                assertTrue(ran)
                assertNull(AppUpdateManager.updatesBlockedUntilRestart())
                assertNull(AppUpdateManager.beginDaemonSync())
                AppUpdateManager.endDaemonSync()
                assertNull(AppUpdateManager.claimUpdateUnlessSyncing())
                assertTrue(running.get())
            }
        } finally {
            running.set(wasRunning)
            AppUpdateManager.endBootDeploy()
            AppUpdateManager.clearUpdatesBlockedForTest()
        }
        // The receiver sets it synchronously, before handing off to the background, clears it in a
        // finally around all of its boot work, and passes the deploy's timeout on. It runs in the
        // kiosk's own process (no android:process).
        val boot = File("src/main/java/com/swonal/kiosk/receiver/BootReceiver.kt").readText().replace("\r\n", "\n")
        val receive = boot.substringAfter("override fun onReceive(").substringBefore("/** The real [BootSequence.Host]")
        val begin = receive.indexOf("com.swonal.kiosk.net.AppUpdateManager.beginBootDeploy()")
        val launch = receive.indexOf("CoroutineScope(Dispatchers.IO).launch {")
        val run = receive.indexOf("com.swonal.kiosk.net.AppUpdateManager.runBootDeploy { deployBundledDaemonRun(appContext).timedOut }")
        val end = receive.indexOf("} finally {\n                    com.swonal.kiosk.net.AppUpdateManager.endBootDeploy()")
        assertTrue(begin in 0 until launch && launch < run && run < end, receive)
        assertTrue(receive.substring(launch, run).contains("try {\n                    BootMotorGate.shared.runBootWork {"), receive)
        assertFalse(File("src/main/AndroidManifest.xml").readText().contains("android:process"))
    }

    @Test
    fun `a boot deploy is skipped while a sync or an update already runs, and the skip still ends its refusals`() {
        val running = AppUpdateManager.isUpdateInProgress
        val wasRunning = running.get()
        running.set(false)
        try {
            withLockOrigin(update = false, restored = false) {
                AppUpdateManager.clearUpdatesBlockedForTest()
                // A sync claimed before the boot broadcast.
                assertNull(AppUpdateManager.beginDaemonSync())
                AppUpdateManager.beginBootDeploy()
                assertFalse(AppUpdateManager.runBootDeploy { error("must not deploy while a sync runs") })
                AppUpdateManager.endDaemonSync()
                assertNull(AppUpdateManager.beginDaemonSync(), "the skip ended the boot deploy's refusal")
                AppUpdateManager.endDaemonSync()
                // An update claimed before it.
                assertNull(AppUpdateManager.claimUpdateUnlessSyncing())
                AppUpdateManager.beginBootDeploy()
                assertFalse(AppUpdateManager.runBootDeploy { error("must not deploy while an update runs") })
                running.set(false)
                assertNull(AppUpdateManager.claimUpdateUnlessSyncing(), "the skip ended the boot deploy's refusal")
            }
        } finally {
            running.set(wasRunning)
            AppUpdateManager.endBootDeploy()
            AppUpdateManager.clearUpdatesBlockedForTest()
        }
    }

    @Test
    fun `a boot deploy or a sync forgets the confirmed tree however it ends, and only a timed-out sync blocks`() {
        val running = AppUpdateManager.isUpdateInProgress
        val wasRunning = running.get()
        running.set(false)
        try {
            for (ending in listOf("boot finished", "boot timed out", "boot threw", "sync finished", "sync timed out")) {
                withLockOrigin(update = false, restored = true) {
                    AppUpdateManager.clearUpdatesBlockedForTest()
                    AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "present", "") }
                    runBlocking { AppUpdateManager.checkDaemonTree() }
                    assertEquals(com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE, AppUpdateManager.lockedUntilRebootMessage(), ending)
                    AppUpdateManager.daemonTreeProbe = { null }
                    when (ending) {
                        "boot finished" -> { AppUpdateManager.beginBootDeploy(); assertTrue(AppUpdateManager.runBootDeploy { false }) }
                        "boot timed out" -> { AppUpdateManager.beginBootDeploy(); assertTrue(AppUpdateManager.runBootDeploy { true }) }
                        "boot threw" -> {
                            AppUpdateManager.beginBootDeploy()
                            assertThrows(IllegalStateException::class.java) {
                                AppUpdateManager.runBootDeploy { throw IllegalStateException("deploy") }
                            }
                        }
                        "sync finished" -> { assertNull(AppUpdateManager.beginDaemonSync()); AppUpdateManager.endDaemonSync() }
                        else -> { assertNull(AppUpdateManager.beginDaemonSync()); AppUpdateManager.endDaemonSync(timedOut = true) }
                    }
                    // The deploy may have moved the trees: the lock says to check them again.
                    assertEquals(AppUpdateManager.UNCHECKED_TREE_LOCKED_MESSAGE, AppUpdateManager.lockedUntilRebootMessage(), ending)
                    runBlocking { AppUpdateManager.treeCheckJob?.join() }
                    if (ending == "sync timed out") {
                        assertEquals(AppUpdateManager.DAEMON_SYNC_TIMED_OUT_MESSAGE, AppUpdateManager.updatesBlockedUntilRestart(), ending)
                    } else {
                        // Nothing is blocked, and the boot deploy's refusal has ended.
                        assertNull(AppUpdateManager.updatesBlockedUntilRestart(), ending)
                        AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "present", "") }
                        runBlocking { AppUpdateManager.checkDaemonTree() }
                        assertNull(AppUpdateManager.beginDaemonSync(), ending)
                        AppUpdateManager.endDaemonSync()
                    }
                }
            }
        } finally {
            AppUpdateManager.endBootDeploy()
            AppUpdateManager.clearUpdatesBlockedForTest()
            running.set(wasRunning)
        }
    }

    @Test
    fun `Sync Local Daemon is refused while an install of this boot is unsettled or its record can't be read, whatever the tree check says`() {
        class Store(val value: String?, val fails: Boolean = false) : PendingInstall.Store {
            override fun read(): String? = if (fails) throw IllegalStateException("prefs") else value
            override fun write(value: String): Boolean = false
            override fun clear(): Boolean = false
        }
        val unsettled = PendingInstall.encode(PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true, handedOver = true))
        val refusal = AppUpdateManager.DAEMON_SYNC_INSTALL_UNSETTLED_MESSAGE
        // An install whose pm result was lost: locked until reboot by the update, the tree check answers
        // "present" (the new tree is live, the original only in tonal-daemon.bak). The claim is admitted,
        // and the record then refuses the sync.
        withLockOrigin(update = true, restored = false) {
            AppUpdateManager.daemonTreeProbe = { RootShell.CommandResult(0, "present", "") }
            runBlocking { AppUpdateManager.checkDaemonTree() }
            assertNull(AppUpdateManager.beginDaemonSync())
            assertEquals(refusal, AppUpdateManager.installRecordSyncRefusal(Store(unsettled), "boot-a", 9_000L))
            AppUpdateManager.endDaemonSync()
        }
        // This boot by uptime when no boot id is known.
        assertEquals(refusal, AppUpdateManager.installRecordSyncRefusal(Store(unsettled), null, 9_000L))
        // A record that can't be read, the startup reader's UNREADABLE, or a malformed one: refused.
        assertEquals(refusal, AppUpdateManager.installRecordSyncRefusal(Store(null, fails = true), "boot-a", 9_000L))
        assertEquals(refusal, AppUpdateManager.installRecordSyncRefusal(Store(PendingInstall.UNREADABLE), "boot-a", 9_000L))
        assertEquals(refusal, AppUpdateManager.installRecordSyncRefusal(Store("garbage"), "boot-a", 9_000L))
        // No record: admitted. An earlier boot's record: admitted (the reboot ended that install; startup clears it).
        assertNull(AppUpdateManager.installRecordSyncRefusal(Store(null), "boot-a", 9_000L))
        assertNull(AppUpdateManager.installRecordSyncRefusal(Store(unsettled), "boot-b", 1_000L))
        assertNull(AppUpdateManager.installRecordSyncRefusal(Store(unsettled), null, 1_000L))
        // The refusal says to check and recover before restarting.
        assertTrue(refusal.contains("tonal-daemon.bak") && refusal.contains("Before restarting") && refusal.contains("recover first"), refusal)
        // Both Settings buttons read the record on IO under the claim, before the forced deploy, and show its refusal.
        val settings = File("src/main/java/com/swonal/kiosk/ui/dialogs/AppSettingsDialog.kt").readText().replace("\r\n", "\n")
        val sync = settings.substringAfter("private fun triggerBundledDaemonSync(button: TextView) {").substringBefore("\n    private fun ")
        val claim = sync.indexOf("AppUpdateManager.beginDaemonSync()?.let")
        val io = sync.indexOf("withContext(kotlinx.coroutines.Dispatchers.IO) {")
        val read = sync.indexOf("recordRefusal = com.swonal.kiosk.net.AppUpdateManager.installRecordSyncRefusal(")
        val skip = sync.indexOf("if (recordRefusal != null) return@withContext null")
        val deploy = sync.indexOf("BootReceiver.deployBundledDaemonRun(")
        val release = sync.indexOf("AppUpdateManager.endDaemonSync(timedOut)")
        assertTrue(claim in 0 until io && io < read && read < skip && skip < deploy && deploy < release, sync)
        assertTrue(sync.contains("val msg = recordRefusal ?: when (outcome) {"), sync)
    }

    @Test
    fun `Settings sync stages apart from the boot deploy`() {
        val receiver = com.swonal.kiosk.receiver.BootReceiver.Companion
        assertEquals("daemon-stage", receiver.BOOT_STAGE_NAME)
        assertEquals("daemon-stage-sync", receiver.SYNC_STAGE_NAME)
        val boot = File("src/main/java/com/swonal/kiosk/receiver/BootReceiver.kt").readText().replace("\r\n", "\n")
        assertTrue(boot.contains("stageName: String = BOOT_STAGE_NAME"), boot)
        assertTrue(boot.contains("val stage = java.io.File(context.filesDir, stageName)"), boot)
        assertFalse(boot.contains("java.io.File(context.filesDir, \"daemon-stage\")"), boot)
        val settings = File("src/main/java/com/swonal/kiosk/ui/dialogs/AppSettingsDialog.kt").readText().replace("\r\n", "\n")
        assertTrue(settings.contains("stageName = com.swonal.kiosk.receiver.BootReceiver.SYNC_STAGE_NAME"), settings)
    }

    @Test
    fun `a deploy that throws once its root command was started reports it as timed out`() {
        val receiver = com.swonal.kiosk.receiver.BootReceiver.Companion
        val done = com.swonal.kiosk.receiver.BootReceiver.Companion.DeployRun(com.swonal.kiosk.receiver.DaemonDeployer.Outcome.DEPLOYED, timedOut = false)
        assertEquals(done, receiver.reportingUnfinishedRoot { suCalled -> suCalled(); done })
        assertEquals(
            com.swonal.kiosk.receiver.BootReceiver.Companion.DeployRun(com.swonal.kiosk.receiver.DaemonDeployer.Outcome.FAILED, timedOut = false),
            receiver.reportingUnfinishedRoot { throw java.io.IOException("no assets") }
        )
        assertEquals(
            com.swonal.kiosk.receiver.BootReceiver.Companion.DeployRun(com.swonal.kiosk.receiver.DaemonDeployer.Outcome.FAILED, timedOut = true),
            receiver.reportingUnfinishedRoot { suCalled -> suCalled(); throw InterruptedException("join") }
        )
        // The deploy marks the root command started right before it.
        val boot = File("src/main/java/com/swonal/kiosk/receiver/BootReceiver.kt").readText().replace("\r\n", "\n")
        assertTrue(boot.contains("            suCalled()\n            val result = BoundedShell.su(\n                command,"), boot)
    }

    @Test
    fun `the startup lock until reboot is in place before the tree check, which runs off the main thread`() {
        val manager = File("src/main/java/com/swonal/kiosk/net/AppUpdateManager.kt").readText().replace("\r\n", "\n")
        val branch = manager.substringAfter("PendingInstall.Startup.LOCK_UNTIL_REBOOT -> {", "")
            .substringBefore("PendingInstall.Startup.HANDOFF ->", "")
        assertTrue(branch.isNotEmpty())
        val check = branch.indexOf("startDaemonTreeCheck()")
        assertTrue(check >= 0, branch)
        for (lockStep in listOf(
            "power.actionInProgress.set(true)",
            "repository?.holdEngageBlockForPowerAction()",
            "power.lockedUntilReboot.set(true)",
            "power.keepLockedUntilReboot(daemonUrl)",
            "PendingInstall.handOverToRebootLock(store)"
        )) {
            val at = branch.indexOf(lockStep)
            assertTrue(at in 0 until check, "$lockStep comes before the check: $branch")
        }
        // The check runs on its own IO scope, within its timeout; an admitted update forgets a confirmed tree.
        assertTrue(manager.contains("private val treeCheckScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)"))
        assertTrue(manager.contains("treeCheckJob = treeCheckScope.launch {"))
        assertTrue(manager.contains("RootShell.runWithTimeout(PendingInstall.buildDaemonTreeProbeCommand(), PendingInstall.DAEMON_TREE_PROBE_TIMEOUT_MS)"))
        // An update forgets a confirmed tree right before its daemon deploy.
        assertTrue(manager.contains("daemonTreeConfirmed.set(false)\n                        when (val deployRes = DaemonBundleInstaller.deployBundle(daemonTarFile, daemonStageDir)) {"))
        // The startup restore marks the lock it holds as of unknown origin.
        val power = File("src/main/java/com/swonal/kiosk/util/DevicePower.kt").readText().replace("\r\n", "\n")
        val restore = power.substringAfter("private fun restoreOnce(", "").substringBefore("\n    }\n", "")
        assertTrue(restore.contains("if (!holds) return false\n        lockRestoredAtStartup.set(true)"), restore)
    }

    @Test
    fun `every deploy failure that needs a restore says to recover before restarting`() {
        val restoreMessages = listOf(DaemonBundleInstaller.NEEDS_RESTORE_MESSAGE, DaemonBundleInstaller.SWAP_UNKNOWN_MESSAGE)
        for (message in restoreMessages) {
            val text = AppUpdateManager.deployFailureMessage(
                DaemonBundleInstaller.DeployResult.Failed(message, retryable = false, needsRestore = true)
            )
            assertTrue(text.startsWith("Could not update tonal-daemon: $message. "), text)
            assertTrue(text.endsWith(AppUpdateManager.MANUAL_RESTORE_LOCKED_MESSAGE), text)
            assertTrue(text.contains("don't restart it yet"), text)
            assertTrue(text.contains("copy tonal-daemon.bak (if it exists) and every config.yaml aside"), text)
            assertEquals(1, Regex("until the Tonal restarts").findAll(text).count(), text)
            assertFalse(text.contains("Tap Restart"), text)
            assertFalse(text.contains("Please retry"), text)
        }
        // Other deploy failures say nothing about a restore.
        val retryable = AppUpdateManager.deployFailureMessage(DaemonBundleInstaller.DeployResult.Failed("timed out", retryable = true))
        assertEquals("Could not update tonal-daemon: timed out. Please retry.", retryable)
        val final = AppUpdateManager.deployFailureMessage(DaemonBundleInstaller.DeployResult.Failed("bad bundle", retryable = false))
        assertEquals("Could not update tonal-daemon: bad bundle.", final)

        // Every needs-restore result the installer returns carries one of those messages, and the
        // update screen's text comes from deployFailureMessage.
        val installer = File("src/main/java/com/swonal/kiosk/net/DaemonBundleInstaller.kt").readText().replace("\r\n", "\n")
        val restoreResults = installer.lines().filter { it.contains("needsRestore = true") }
        assertEquals(2, restoreResults.size, restoreResults.joinToString("\n"))
        assertTrue(restoreResults.any { it.contains("Failed(NEEDS_RESTORE_MESSAGE, retryable = false, needsRestore = true)") }, restoreResults.joinToString("\n"))
        assertTrue(restoreResults.any { it.contains("Failed(message, retryable = false, needsRestore = true)") }, restoreResults.joinToString("\n"))
        assertTrue(installer.contains("val message = if (restoreFailed) NEEDS_RESTORE_MESSAGE else SWAP_UNKNOWN_MESSAGE"))
        val manager = File("src/main/java/com/swonal/kiosk/net/AppUpdateManager.kt").readText().replace("\r\n", "\n")
        assertTrue(manager.contains("UpdateInstallResult.Failed(\n                                    deployFailureMessage(deployRes),"))
        assertFalse(manager.contains("\"Could not update tonal-daemon: \${deployRes.message}"))
    }

    @Test
    fun `a lost install result that doesn't settle in time keeps the new daemon`() = runVirtual {
        val calls = mutableListOf<String>()
        val lostResults = listOf<suspend (String) -> RootShell.CommandResult?>(
            { RootShell.CommandResult(RootShell.OUTCOME_UNKNOWN, "", "read failed") },
            { null }, // no answer within the install timeout
            { throw IllegalStateException("su died") }
        )

        for (runRoot in lostResults) {
            val start = testScheduler.currentTime
            val outcome = AppUpdateManager.installStagedApk(
                INSTALL_CMD,
                daemonSwapped = true,
                runRoot = runRoot,
                rollbackDaemon = { calls += "rollback"; true },
                installedApk = { InstalledApk.OLD },
                installRunning = { null }, // root can't tell
                armRelaunch = { calls += "arm $it" },
                disarmRelaunch = { calls += "disarm" },
                settleWindowMs = 10_000L,
                pollMs = 2_000L
            )

            assertTrue(outcome is StagedInstallOutcome.Unsettled, outcome.toString())
            assertEquals(10_000L, testScheduler.currentTime - start, "waited the whole settle window")
        }
        val arm = "arm ${AppUpdateManager.RELAUNCH_FALLBACK_LEAD_MS}"
        assertEquals(
            List(3) { listOf(arm, arm) }.flatten(),
            calls,
            "no rollback, and the relaunch alarm is left armed a full lead ahead (never removed): the install may " +
                "still commit and stop this kiosk"
        )
    }

    @Test
    fun `the install-running check finds only a pm install of the staged APK`(@TempDir tmpDir: Path) {
        val dir = tmpDir.toFile().absolutePath.replace('\\', '/')
        val staged = "$dir/swonal-update.apk"
        val check = AppUpdateManager.buildInstallRunningCommand(staged, waitSec = 0)
        assertFalse(check.contains(staged), "the check's own arguments never hold the whole path")
        val pidFile = "$dir/pm.pid"
        val noGrep = File(tmpDir.toFile(), "nogrep").apply { mkdirs() }
        File(noGrep, "grep").apply { writeText("#!/bin/sh\nexit 1\n"); setExecutable(true) }

        // A fake pm process (its arguments as pm's) that writes "<its pid> <its child's pid>" once it runs.
        fun fakePm(apk: String) =
            "sh -c 'sleep 30 & echo \"\$\$ \$!\" > \"$pidFile\"; wait' com.android.commands.pm.Pm install -r '$apk' >/dev/null 2>&1 & " +
                "i=0; while [ ! -s '$pidFile' ] && [ \$i -lt 300 ]; do sleep 0.1; i=\$((i + 1)); done\n"

        fun runCheck(setup: String, pathFirst: String = ""): String {
            val (status, out) = runSh(
                tmpDir,
                "rm -f '$pidFile'\n$setup" +
                    // Through sh -c, so the check's own command line (like su's) is scanned too.
                    "r=\$(${pathFirst}sh -c '${check.replace("'", "'\\''")}')\n" +
                    // Stop the fake pm and wait until it is gone, so the next case can't see it.
                    "if [ -s '$pidFile' ]; then read sp cp < '$pidFile'; kill \"\$cp\" 2>/dev/null; " +
                    "i=0; while kill -0 \"\$sp\" 2>/dev/null && [ \$i -lt 300 ]; do sleep 0.1; i=\$((i + 1)); done; fi\n" +
                    "echo \"\$r\"",
                // Each case starts several shells; Git Bash can be slow to start them under load.
                waitSec = 60
            )
            assertEquals(0, status, out)
            return out.trim().lines().last()
        }

        assertEquals("running", runCheck(fakePm(staged)))
        assertEquals("idle", runCheck(fakePm("$dir/other.apk")), "a pm install of another APK")
        assertEquals("idle", runCheck(""), "no pm running; the check's own greps never match themselves")
        assertEquals(
            "running",
            runCheck(
                "sh -c 'sleep 30 & echo \"\$\$ \$!\" > \"$pidFile\"; wait' /system/bin/dex2oat --zip-location=/data/app/x.apk >/dev/null 2>&1 & " +
                    "i=0; while [ ! -s '$pidFile' ] && [ \$i -lt 300 ]; do sleep 0.1; i=\$((i + 1)); done\n"
            ),
            "dex2oat compiling (pm's client may be gone while Android still commits)"
        )
        assertEquals(
            "unknown",
            // The directory through cd/pwd: a Windows path's drive colon would split PATH.
            runCheck(fakePm(staged), pathFirst = "PATH=\"\$(cd '${noGrep.absolutePath.replace('\\', '/')}' && pwd):\$PATH\" "),
            "a grep that finds nothing at all (not even the check's own command class) can't tell"
        )
    }

    @Test
    fun `a cancelled update before pm install bounds a hung daemon rollback and blocks updates`() = runVirtual {
        try {
            val thrown = mutableListOf<Throwable>()
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext() + kotlinx.coroutines.SupervisorJob())
            lateinit var job: Job
            job = scope.launch {
                job.cancel()
                try {
                    AppUpdateManager.installStagedApk(
                        INSTALL_CMD,
                        daemonSwapped = true,
                        rollbackDaemon = {
                            delay(60_000L)
                            true
                        },
                        rollbackTimeoutMs = 500L
                    )
                } catch (e: Throwable) {
                    thrown += e
                    throw e
                }
            }
            testScheduler.advanceTimeBy(500L)
            testScheduler.runCurrent()
            job.join()
            assertTrue(thrown.single() is DaemonBundleInstaller.RestoreFailedCancellation, thrown.toString())
            assertNotNull(AppUpdateManager.updatesBlockedUntilRestart())
        } finally {
            AppUpdateManager.clearUpdatesBlockedForTest()
        }
    }

    @Test
    fun `the install-running check keeps waiting while pm runs`(@TempDir tmpDir: Path) {
        val dir = tmpDir.toFile().absolutePath.replace('\\', '/')
        val staged = "$dir/swonal-update.apk"
        val check = AppUpdateManager.buildInstallRunningCommand(staged, waitSec = 30)

        val started = "$dir/pm.started"
        val release = "$dir/pm.release"
        // Hold the fake pm alive until the probe has observed it once (via a separate watcher),
        // then release it and verify the same probe returns "idle" without relying on shell timing.
        val (status, out) = runSh(
            tmpDir,
            "sh -c 'echo > \"$started\"; i=0; while [ ! -f \"$release\" ] && [ \$i -lt 300 ]; do sleep 0.1; i=\$((i + 1)); done' com.android.commands.pm.Pm install -r '$staged' >/dev/null 2>&1 &\n" +
                "i=0; while [ ! -f '$started' ] && [ \$i -lt 300 ]; do sleep 0.1; i=\$((i + 1)); done\n" +
                "(sleep 0.5; echo > '$release') &\n" +
                "r=\$(sh -c '${check.replace("'", "'\\''")}'); " +
                "echo \"\$r\"; wait",
            waitSec = 60
        )

        assertEquals(0, status, out)
        val result = out.trim().lines().last()
        assertEquals("idle", result)
    }

    @Test
    fun `a second relaunch call adds no dispatch seen within half a second of the first`(@TempDir tmpDir: Path) {
        val dir = tmpDir.toFile().absolutePath.replace('\\', '/')
        val once = "$dir/relaunch.once"
        val count = "$dir/relaunched"
        val relaunch = AppUpdateManager.buildRelaunchCommand(restartDaemon = false).replace(AppUpdateManager.RELAUNCH_ONCE_DIR, once)
        val am = "am() { echo x >> '$count'; }; sleep() { :; }; "

        val first = runSh(tmpDir, "$am$relaunch; $relaunch; wait")
        assertEquals(0, first.first, first.second)
        val waited = System.nanoTime()
        while (!File(count).exists() && System.nanoTime() - waited < TimeUnit.SECONDS.toNanos(30)) Thread.sleep(100)
        // The dispatches run in background subshells that aren't joined: a second one arriving later
        // than this half second would be missed.
        Thread.sleep(500)
        assertEquals(1, File(count).readLines().size, "a second relaunch (installStagedApk's) adds no dispatch seen within 0.5 s")

        // Each install removes the marker first, so the next install relaunches again.
        val install = AppUpdateManager.buildInstallCommand("$dir/x.apk", restartDaemon = false).replace(AppUpdateManager.RELAUNCH_ONCE_DIR, once)
        assertTrue(install.startsWith("rm -rf \"$once\"; pm install -r "), install)
    }

    private fun runSh(tmpDir: Path, script: String, waitSec: Long = 30): Pair<Int, String> =
        TestShell.run(tmpDir.toFile(), script, waitSec)

    /** What a [runVirtual] body sees: its virtual clock. */
    private class VirtualTime(val testScheduler: TestCoroutineScheduler)

    /**
     * Runs [block] in virtual time, like `runTest`, but without `runTest`'s capture of uncaught
     * coroutine exceptions for the whole JVM: once any `runTest` has run, an exception another test
     * class leaks (StepChangeWeightOffTest's, pre-existing) fails whichever `runTest` comes next.
     */
    private fun runVirtual(block: suspend VirtualTime.() -> Unit) {
        val scheduler = TestCoroutineScheduler()
        runBlocking {
            val body = async(StandardTestDispatcher(scheduler)) { VirtualTime(scheduler).block() }
            scheduler.advanceUntilIdle()
            assertTrue(body.isCompleted, "the test body waits on something outside virtual time")
            body.await()
        }
    }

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
                        true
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
