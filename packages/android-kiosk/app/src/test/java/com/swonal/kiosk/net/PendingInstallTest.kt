package com.swonal.kiosk.net

import com.swonal.kiosk.util.MaintenanceLockKeeper
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class PendingInstallTest {

    private class MapStore : PendingInstall.Store {
        var value: String? = null
        override fun read(): String? = value
        override fun write(value: String): Boolean { this.value = value; return true }
        override fun clear(): Boolean { value = null; return true }
    }

    /** What a kiosk process starting after the update's process died does with [store]. */
    private fun startup(store: PendingInstall.Store, bootId: String?, elapsedMs: Long, stampNow: String?): PendingInstall.Startup {
        val record = PendingInstall.decode(store.read())
        val sameBoot = record != null && PendingInstall.sameBoot(record, bootId, elapsedMs)
        return PendingInstall.decideAtStartup(record, sameBoot, record?.let { AppUpdateManager.compareApkStamps(it.stampBefore, stampNow) } ?: InstalledApk.UNKNOWN)
    }

    @Test
    fun `a kiosk that dies before the record is written releases as before`() {
        val store = MapStore()
        // The update's process died before PendingInstall.write: nothing was swapped or installed yet.
        assertEquals(PendingInstall.Startup.NONE, startup(store, "boot-a", 10_000L, "10/1000"))
    }

    @Test
    fun `a kiosk that dies after the record is written never releases the lock on it`() {
        val store = MapStore()
        assertTrue(PendingInstall.write(store, "10/1000", restartDaemon = true, bootId = "boot-a", elapsedMs = 5_000L))

        // Same boot, the old APK still runs: pm install may still be running.
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 9_000L, "10/1000"))
        // Same boot, the APK can't be read.
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 9_000L, null))
        // Same boot, the new APK runs (it replaced the update's process): hand off to the new daemon.
        assertEquals(PendingInstall.Startup.HANDOFF, startup(store, "boot-a", 9_000L, "11/2000"))
        // After a reboot nothing is pending any more.
        assertEquals(PendingInstall.Startup.CLEAR, startup(store, "boot-b", 9_000L, "10/1000"))
        assertEquals(PendingInstall.Startup.CLEAR, startup(store, "boot-b", 9_000L, "11/2000"))
    }

    @Test
    fun `without a boot id the uptime decides, and an unsure or unreadable record stays locked`() {
        val store = MapStore()
        PendingInstall.write(store, "10/1000", restartDaemon = false, bootId = null, elapsedMs = 5_000L)
        assertEquals(PendingInstall.Record("", 5_000L, "10/1000", restartDaemon = false), PendingInstall.decode(store.read()))

        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, null, 6_000L, "10/1000"), "uptime grew: same boot")
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 6_000L, "10/1000"), "one boot id missing: uptime")
        assertEquals(PendingInstall.Startup.CLEAR, startup(store, null, 1_000L, "10/1000"), "uptime went back: rebooted")

        store.value = "garbage"
        assertEquals(PendingInstall.Startup.LOCK_UNTIL_REBOOT, startup(store, "boot-a", 6_000L, "10/1000"))
        assertNull(PendingInstall.decode(null))
    }

    @Test
    fun `a record round-trips, also without a stamp`() {
        val record = PendingInstall.Record("1b6f-9c", 123L, null, restartDaemon = true)
        assertEquals(record, PendingInstall.decode(PendingInstall.encode(record)))
        val withStamp = record.copy(stampBefore = "10/1700000000000", restartDaemon = false)
        assertEquals(withStamp, PendingInstall.decode(PendingInstall.encode(withStamp)))
    }

    @Test
    fun `the handoff requests the daemon restart and waits until the daemon runs from the new tree and is locked`() = runVirtual {
        val calls = mutableListOf<String>()
        val trees = listOf(DaemonTree.OTHER, DaemonTree.UNKNOWN, DaemonTree.CURRENT, DaemonTree.CURRENT)
        val locks = listOf(false, true)
        var tree = 0
        var lock = 0

        val confirmed = PendingInstall.confirmDaemonHandoff(
            restartDaemon = true,
            requestRestart = { calls += "restart" },
            daemonTree = { calls += "tree?"; trees[tree++] },
            daemonLocked = { calls += "lock"; locks[lock++] }
        )

        assertTrue(confirmed)
        assertEquals(listOf("restart", "tree?", "tree?", "tree?", "lock", "tree?", "lock"), calls)
        assertEquals(3 * PendingInstall.HANDOFF_POLL_MS, testScheduler.currentTime)
    }

    @Test
    fun `a daemon that never runs from the new tree isn't confirmed, and nothing to hand off is confirmed at once`() = runVirtual {
        var restarts = 0
        val notConfirmed = PendingInstall.confirmDaemonHandoff(
            restartDaemon = true,
            requestRestart = { restarts++; throw IllegalStateException("su died") },
            daemonTree = { DaemonTree.OTHER },
            daemonLocked = { true }
        )
        assertFalse(notConfirmed)
        assertEquals(1, restarts, "the restart is requested once")
        assertEquals(PendingInstall.HANDOFF_TIMEOUT_MS, testScheduler.currentTime)

        val start = testScheduler.currentTime
        val noDaemonUpdate = PendingInstall.confirmDaemonHandoff(
            restartDaemon = false,
            requestRestart = { restarts++ },
            daemonTree = { DaemonTree.OTHER },
            daemonLocked = { false }
        )
        assertTrue(noDaemonUpdate)
        assertEquals(1, restarts)
        assertEquals(start, testScheduler.currentTime)
    }

    @Test
    fun `a daemon that connects is locked at once, not at the next recheck`() = runVirtual {
        val connected = MutableStateFlow(true)
        val lockedAt = mutableListOf<Long>()
        coroutineScope {
            val keeper = launch {
                MaintenanceLockKeeper.keep(
                    active = { true },
                    lock = { lockedAt += testScheduler.currentTime; connected.value },
                    daemonConnected = connected
                )
            }
            delay(1_000)
            connected.value = false // the daemon goes away (e.g. restarted from the new tree)
            delay(1_500)
            connected.value = true // and comes back without the lock
            delay(1_000)
            keeper.cancel()
        }
        // 0: acknowledged. 1000: the link dropped (fails), retried at 2000. 2500: reconnected, locked at once.
        assertEquals(listOf(0L, 1_000L, 2_000L, 2_500L), lockedAt)
    }

    @Test
    fun `without connection events the lock is re-taken on the timer, and stops when no longer needed`() = runVirtual {
        val lockedAt = mutableListOf<Long>()
        var active = true
        MaintenanceLockKeeper.keep(
            active = { active },
            lock = { lockedAt += testScheduler.currentTime; if (testScheduler.currentTime >= 10_000L) active = false; true },
            daemonConnected = null
        )
        assertEquals(listOf(0L, MaintenanceLockKeeper.ACKED_RECHECK_MS, 2 * MaintenanceLockKeeper.ACKED_RECHECK_MS), lockedAt)
    }

    @Test
    fun `an unsettled install keeps the relaunch armed a lead ahead for its window`() = runVirtual {
        val armedAt = mutableListOf<Long>()
        AppUpdateManager.keepRelaunchArmed(AppUpdateManager.UNSETTLED_RELAUNCH_WINDOW_MS) {
            assertEquals(AppUpdateManager.RELAUNCH_FALLBACK_LEAD_MS, it)
            armedAt += testScheduler.currentTime
        }
        val rearm = AppUpdateManager.RELAUNCH_FALLBACK_REARM_MS
        val count = (AppUpdateManager.UNSETTLED_RELAUNCH_WINDOW_MS / rearm).toInt()
        assertEquals(List(count) { (it + 1) * rearm }, armedAt)
        assertEquals(AppUpdateManager.UNSETTLED_RELAUNCH_WINDOW_MS, testScheduler.currentTime)
    }

    @Test
    fun `the daemon restart runs once per install, whichever way the kiosk came back`(@TempDir tmpDir: Path) {
        val dir = tmpDir.toFile().absolutePath.replace('\\', '/')
        val once = "$dir/relaunch.once"
        val restarted = "$dir/restarted"
        val restart = PendingInstall.buildDaemonRestartOnceCommand()
            .replace(AppUpdateManager.RELAUNCH_ONCE_DIR, once)
            .replace(DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET, "echo x >> '$restarted'")
        assertTrue(PendingInstall.buildDaemonRestartOnceCommand().contains(DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET))

        val first = TestShell.run(tmpDir.toFile(), "$restart; $restart", waitSec = 30)
        assertEquals(0, first.first, first.second)
        assertEquals(1, File(restarted).readLines().size, "the second request (the other path's) does nothing")

        // The root relaunch already ran for this install: nothing more.
        File(restarted).delete()
        val afterRelaunch = TestShell.run(tmpDir.toFile(), restart, waitSec = 30)
        assertEquals(0, afterRelaunch.first, afterRelaunch.second)
        assertFalse(File(restarted).exists())
    }

    @Test
    fun `the daemon tree check tells a daemon on the current tree from one on another, and from none`(@TempDir tmpDir: Path) {
        val current = File(tmpDir.toFile(), "tonal-daemon").apply { mkdirs() }
        val other = File(tmpDir.toFile(), "tonal-daemon.bak").apply { mkdirs() }
        val started = File(tmpDir.toFile(), "started")
        val readlinkDir = TestShell.run(tmpDir.toFile(), "cd '${unix(current)}' && readlink \"/proc/\$\$/cwd\"", waitSec = 30).second.trim()
        assertTrue(readlinkDir.isNotEmpty(), "readlink of /proc/<pid>/cwd works here")
        val check = PendingInstall.buildDaemonTreeCommand(readlinkDir)
        assertFalse(check.contains("src.main"), "the check's own arguments never match")

        val stopFile = unix(File(tmpDir.toFile(), "stop"))
        // A stand-in daemon: a shell in [dir] whose arguments read like `python3 -m src.main`. It runs
        // until the stop file appears, with its output away from the test shell's output file.
        fun fakeDaemon(dir: File) =
            "(cd '${unix(dir)}' && exec sh -c 'echo > \"\$1\"; n=0; while [ ! -f \"\$2\" ] && [ \$n -lt 300 ]; do sleep 0.1; n=\$((n + 1)); done' " +
                "python3 '${unix(started)}' '$stopFile' -m src.main) >/dev/null 2>&1 & " +
                "n=0; while [ ! -f '${unix(started)}' ] && [ \$n -lt 100 ]; do sleep 0.1; n=\$((n + 1)); done; " +
                "rm -f '${unix(started)}'; "
        val stop = "; echo > '$stopFile'; wait; rm -f '$stopFile'"

        val none = TestShell.run(tmpDir.toFile(), check, waitSec = 60)
        assertEquals("unknown", none.second.trim(), "no daemon running")

        val onCurrent = TestShell.run(tmpDir.toFile(), fakeDaemon(current) + check + stop, waitSec = 60)
        assertEquals("current", onCurrent.second.trim(), onCurrent.second)

        val onBoth = TestShell.run(tmpDir.toFile(), fakeDaemon(current) + fakeDaemon(other) + check + stop, waitSec = 60)
        assertEquals("other", onBoth.second.trim(), onBoth.second)
        assertEquals(DaemonTree.OTHER, PendingInstall.parseDaemonTree(onBoth.second))
        assertEquals(DaemonTree.CURRENT, PendingInstall.parseDaemonTree("current\n"))
        assertEquals(DaemonTree.UNKNOWN, PendingInstall.parseDaemonTree(null))
    }

    private fun unix(file: File) = file.absolutePath.replace('\\', '/')

    /** What a [runVirtual] body sees: its virtual clock. */
    private class VirtualTime(val testScheduler: TestCoroutineScheduler)

    /** Virtual time without `runTest`'s JVM-wide capture of uncaught exceptions (see AppUpdateManagerTest.runVirtual). */
    private fun runVirtual(block: suspend VirtualTime.() -> Unit) {
        val scheduler = TestCoroutineScheduler()
        runBlocking {
            val body = async(StandardTestDispatcher(scheduler)) { VirtualTime(scheduler).block() }
            scheduler.advanceUntilIdle()
            assertTrue(body.isCompleted, "the test body waits on something outside virtual time")
            body.await()
        }
    }
}
