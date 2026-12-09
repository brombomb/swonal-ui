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

    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `an interrupted wait kills the shell and what it started, and keeps the interrupt`(@TempDir tmpDir: Path) {
        val dir = tmpDir.toFile()
        val childPid = File(dir, "child.pid")
        val failure = AtomicReference<Throwable?>()
        val stillInterrupted = AtomicReference<Boolean?>()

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
        while (!(childPid.isFile && childPid.readText().isNotBlank()) && System.nanoTime() - waited < TimeUnit.SECONDS.toNanos(30)) {
            Thread.sleep(100)
        }
        val pid = childPid.readText().trim()
        assertTrue(isRunning(dir, pid), "the child runs before the interrupt")

        runner.interrupt()
        runner.join(TimeUnit.SECONDS.toMillis(60))

        assertFalse(runner.isAlive, "the cleanup is bounded")
        assertTrue(failure.get() is InterruptedException, failure.get().toString())
        assertEquals(false, stillInterrupted.get(), "the InterruptedException carries the interrupt")
        assertFalse(isRunning(dir, pid), "the shell's child was killed too")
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
        return TestShell.run(dir, "kill -0 $pid 2>/dev/null", waitSec = 30).first == 0
    }

    private fun unix(file: File) = file.absolutePath.replace('\\', '/')
}
