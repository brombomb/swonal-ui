package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TestShellTest {

    // The waits below are generous for slow hosts (a loaded Windows machine took seconds to start
    // each Git Bash process); they bound how long a shell may take to start, not what is checked.
    @Test
    @Timeout(value = 480, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `an interrupted wait kills the shell and what it started, and keeps the interrupt`(@TempDir tmpDir: Path) {
        val run = interruptRun(tmpDir.toFile(), keepInterrupting = false)

        assertTrue(run.failure is InterruptedException, run.failure.toString())
        assertEquals(true, run.stillInterrupted, "the interrupt status is set again after the cleanup")
        assertFalse(run.childRunning, "the shell's child was killed too")
    }

    @Test
    @Timeout(value = 480, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `interrupts during the cleanup don't cut it short`(@TempDir tmpDir: Path) {
        // The first interrupt stops the wait; the rest arrive while the cleanup waits for the killer
        // and the shell, and must not make it destroy the killer before its scan is done.
        val run = interruptRun(tmpDir.toFile(), keepInterrupting = true)

        assertTrue(run.failure is InterruptedException, run.failure.toString())
        assertFalse(run.childRunning, "the shell's child was killed too")
    }

    private class InterruptedRun(val failure: Throwable?, val stillInterrupted: Boolean?, val childRunning: Boolean)

    /** Runs a shell with a background child, interrupts the waiting thread once (or every 20 ms), and reports. */
    private fun interruptRun(dir: File, keepInterrupting: Boolean): InterruptedRun {
        val childPid = File(dir, "child.pid")
        val failure = AtomicReference<Throwable?>()
        val stillInterrupted = AtomicReference<Boolean?>()
        // On the test thread, so a missing `sh` skips the test (an assumption) instead of being
        // caught by the worker below.
        TestShell.run(dir, "true", waitSec = 60)

        val runner = Thread {
            try {
                TestShell.run(dir, "sleep 300 >/dev/null 2>&1 & echo \$! > '${unix(childPid)}'; wait", waitSec = 300)
            } catch (e: Throwable) {
                failure.set(e)
                stillInterrupted.set(Thread.currentThread().isInterrupted)
            }
        }
        runner.start()
        val waited = System.nanoTime()
        while (!(childPid.isFile && childPid.readText().isNotBlank()) && System.nanoTime() - waited < TimeUnit.SECONDS.toNanos(120)) {
            // A worker that failed to start the shell reports that, not a missing pid file.
            failure.get()?.let { throw AssertionError("the shell didn't start", it) }
            Thread.sleep(100)
        }
        val pid = childPid.readText().trim()
        assertTrue(isRunning(dir, pid), "the child runs before the interrupt")

        runner.interrupt()
        val interrupting = System.nanoTime()
        // TestShell's cleanup is bounded by about 135 s (its killer plus three reap waits).
        while (runner.isAlive && System.nanoTime() - interrupting < TimeUnit.SECONDS.toNanos(150)) {
            runner.join(20)
            if (keepInterrupting) runner.interrupt()
        }

        assertFalse(runner.isAlive, "the cleanup is bounded")
        return InterruptedRun(failure.get(), stillInterrupted.get(), isRunning(dir, pid))
    }

    @Test
    fun `a shell that outlives its wait fails the test and is killed`(@TempDir tmpDir: Path) {
        val dir = tmpDir.toFile()
        val childPid = File(dir, "child.pid")

        val error = assertThrows<AssertionError> {
            TestShell.run(dir, "sleep 300 >/dev/null 2>&1 & echo \$! > '${unix(childPid)}'; echo started; wait", waitSec = 3)
        }

        assertTrue(error.message!!.contains("did not finish in 3 s: started"), error.message)
        assertFalse(isRunning(dir, childPid.readText().trim()))
    }

    private fun isRunning(dir: File, pid: String): Boolean {
        assertTrue(pid.matches(Regex("[0-9]+")), "not a pid: `$pid`")
        return TestShell.run(dir, "kill -0 $pid 2>/dev/null", waitSec = 60).first == 0
    }

    private fun unix(file: File) = file.absolutePath.replace('\\', '/')
}
