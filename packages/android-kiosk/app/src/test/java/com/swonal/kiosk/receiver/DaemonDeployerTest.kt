package com.swonal.kiosk.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DaemonDeployerTest {
    private val hash = "a".repeat(64)
    private val stage = "/data/data/com.swonal.kiosk/files/daemon-stage"

    @Test
    fun commandChecksHashPythonAndDepsBeforeCopying() {
        val cmd = DaemonDeployer.deployCommand(stage, hash, restartDaemon = false)
        val upToDate = cmd.indexOf("up-to-date")
        val noPython = cmd.indexOf("no-python")
        val deps = cmd.indexOf("missing-deps")
        val copy = cmd.indexOf("cp -R")
        assertTrue(upToDate in 0 until noPython)
        assertTrue(noPython < deps && deps < copy)
        assertFalse(cmd.contains("98-swonal-daemon.sh >/dev/null"))
        assertTrue(cmd.contains("127.0.0.1"))
        assertFalse(cmd.contains("pm disable"))
    }

    @Test
    fun restartOnlyWhenRequested() {
        assertTrue(DaemonDeployer.deployCommand(stage, hash, true).contains("nohup sh ${DaemonDeployer.BOOT_SCRIPT}"))
        assertFalse(DaemonDeployer.deployCommand(stage, hash, false).contains("nohup"))
    }

    @Test
    fun rejectsUnsafeInput() {
        for (bad in listOf("/tmp/x; rm -rf /", "/tmp/../x", "relative")) {
            try {
                DaemonDeployer.deployCommand(bad, hash, false)
                fail("accepted $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            DaemonDeployer.deployCommand(stage, "abc'; reboot", false)
            fail("accepted bad hash")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun parsesOutcomes() {
        fun p(code: Int, out: String, t: Boolean = false) = DaemonDeployer.parseOutcome(code, out, t)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, p(0, "swonal-daemon-deploy:deployed\n"))
        assertEquals(DaemonDeployer.Outcome.UP_TO_DATE, p(0, "swonal-daemon-deploy:up-to-date"))
        assertEquals(DaemonDeployer.Outcome.NO_PYTHON, p(0, "swonal-daemon-deploy:no-python"))
        assertEquals(DaemonDeployer.Outcome.MISSING_DEPENDENCIES, p(0, "swonal-daemon-deploy:missing-deps"))
        assertEquals(DaemonDeployer.Outcome.FAILED, p(1, "swonal-daemon-deploy:failed:copy"))
        assertEquals(DaemonDeployer.Outcome.FAILED, p(2, "swonal-daemon-deploy:not-root"))
        assertEquals(DaemonDeployer.Outcome.FAILED, p(0, "", true))
        assertEquals(DaemonDeployer.Outcome.FAILED, p(0, "garbage"))
    }
}
