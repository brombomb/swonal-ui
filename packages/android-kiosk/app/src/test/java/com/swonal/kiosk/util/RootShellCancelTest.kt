package com.swonal.kiosk.util

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

class RootShellCancelTest {

    private val defaultStartProcess = RootShell.startProcess

    @AfterEach
    fun restoreStartProcess() {
        RootShell.startProcess = defaultStartProcess
    }

    @Test
    @Timeout(30)
    fun `a cancelled runWithTimeout destroys the su process and stays cancelled`() {
        val process = HangingProcess()
        val started = mutableListOf<List<String>>()
        RootShell.startProcess = { argv ->
            started += argv.toList()
            process
        }
        try {
            var finished = false
            runBlocking {
                val job = launch(Dispatchers.Default) {
                    RootShell.runWithTimeout("sh check-daemon.sh", timeoutMs = 60_000)
                    finished = true
                }
                assertTrue(process.reading.await(10, TimeUnit.SECONDS), "the command was started")
                job.cancel()
                job.join()
                assertTrue(job.isCancelled)
            }

            assertEquals(listOf(listOf("su", "-c", "sh check-daemon.sh")), started)
            assertTrue(process.destroyed.count == 0L, "cancelling the caller destroys su")
            assertTrue(!finished, "the cancellation is rethrown, not turned into a result")
        } finally {
            process.destroy()
        }
    }

    @Test
    @Timeout(30)
    fun `a runWithTimeout cancelled while su is starting still destroys it`() {
        val process = HangingProcess()
        lateinit var job: Job
        RootShell.startProcess = {
            // The caller is cancelled before the started process gets back to it.
            job.cancel()
            process
        }
        try {
            runBlocking {
                job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                    RootShell.runWithTimeout("sh check-daemon.sh", timeoutMs = 60_000)
                }
                job.start()
                job.join()
                assertTrue(job.isCancelled)
            }

            assertTrue(process.destroyed.count == 0L, "the su whose handle was dropped is destroyed")
        } finally {
            process.destroy()
        }
    }

    /** A `su` that never finishes on its own; its output ends once it is destroyed. */
    private class HangingProcess : Process() {
        val reading = CountDownLatch(1)
        val destroyed = CountDownLatch(1)

        private val output = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                destroyed.await()
                return -1
            }
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = output
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            destroyed.await()
            return 143
        }
        override fun exitValue(): Int = if (destroyed.count == 0L) 143 else throw IllegalThreadStateException()
        override fun destroy() = destroyed.countDown()
    }
}
