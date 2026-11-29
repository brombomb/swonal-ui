package com.swonal.kiosk.util

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Executes privileged system shell commands via root (su).
 */
object RootShell {
    private const val TAG = "RootShell"

    suspend fun run(command: String): CommandResult = withContext(Dispatchers.IO) {
        runSync(command)
    }

    /**
     * Like [run], but gives up after [timeoutMs]: the su process is destroyed (which also unblocks
     * the reads) and null is returned. API 23 has no `Process.waitFor(timeout)`, hence the coroutine.
     */
    /** Exit code when su couldn't even be started: nothing ran. */
    const val EXEC_FAILED = -1

    /** Exit code when su started but its outcome couldn't be read: the command may still be running. */
    const val OUTCOME_UNKNOWN = -2

    suspend fun runWithTimeout(command: String, timeoutMs: Long): CommandResult? {
        val process = try {
            withContext(Dispatchers.IO) { Runtime.getRuntime().exec(arrayOf("su", "-c", command)) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to run root command: $command", e)
            return CommandResult(EXEC_FAILED, "", e.message ?: "Unknown error")
        }
        // Not a child of the caller, so a timeout doesn't wait for the blocking reads to finish.
        val result = CoroutineScope(Dispatchers.IO).async {
            try {
                val stdout = process.inputStream.bufferedReader().use { it.readText() }
                val stderr = process.errorStream.bufferedReader().use { it.readText() }
                val code = process.waitFor()
                CommandResult(code, stdout.trim(), stderr.trim())
            } catch (e: Exception) {
                CommandResult(OUTCOME_UNKNOWN, "", e.message ?: "Unknown error")
            }
        }
        return withTimeoutOrNull(timeoutMs) { result.await() } ?: run {
            Log.w(TAG, "Root command timed out after ${timeoutMs}ms: $command")
            runCatching { process.destroy() }
            null
        }
    }

    fun runSync(command: String): CommandResult {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val stdout = process.inputStream.bufferedReader().use { it.readText() }
            val stderr = process.errorStream.bufferedReader().use { it.readText() }
            val code = process.waitFor()
            CommandResult(code, stdout.trim(), stderr.trim())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to run root command: $command", e)
            CommandResult(-1, "", e.message ?: "Unknown error")
        }
    }

    data class CommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    ) {
        val isSuccess: Boolean get() = exitCode == 0
    }
}
