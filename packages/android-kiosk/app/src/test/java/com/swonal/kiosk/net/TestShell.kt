package com.swonal.kiosk.net

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs shell fixtures for the tests without letting one that hangs block the test run. */
internal object TestShell {
    /**
     * Kills the process `$1` and everything it started that is still its descendant (found through
     * `/proc/<pid>/stat`, which Linux and Cygwin/MSYS both have), all at once with SIGKILL. If `$1`
     * leads its own process group, that whole group is killed first.
     */
    private const val KILL_TREE =
        // A shell that leads its own process group (Git Bash's, started from Java) is killed with its
        // group first: one read, while the /proc scan below can take a minute there. On Linux the
        // shell is in Java's group, so only the scan runs.
        "root=\$1; st=; { read -r st < \"/proc/\$root/stat\"; } 2>/dev/null; set -- \${st##*) }; " +
            "[ \"\${3:-}\" = \"\$root\" ] && kill -KILL -\"\$root\" 2>/dev/null; " +
            "all=\" \$root \"; changed=1; while [ \"\$changed\" = 1 ]; do changed=0; " +
            "for d in /proc/[0-9]*; do p=\${d#/proc/}; case \"\$all\" in *\" \$p \"*) continue;; esac; " +
            "st=; { read -r st < \"\$d/stat\"; } 2>/dev/null; [ -n \"\$st\" ] || continue; set -- \${st##*) }; " +
            "case \"\$all\" in *\" \$2 \"*) all=\"\$all\$p \"; changed=1;; esac; done; done; " +
            "kill -KILL \$all 2>/dev/null; exit 0"

    /**
     * Longest wait for the kill-tree process ([KILL_TREE]), which scans `/proc` (slow on Windows).
     * With two [REAP_WAIT_SEC] waits, cleanup stays under 60 s: the tests' `@Timeout`s leave that
     * much beyond the longest [run] wait they use.
     */
    private const val KILLER_WAIT_SEC = 45L

    /** Longest wait for a destroyed process (the killer, then the shell) to be reaped. */
    private const val REAP_WAIT_SEC = 5L

    /**
     * Runs [script] with `sh` from a file (on Windows, ProcessBuilder doesn't escape quotes inside an
     * argument), its output to a file, and waits up to [waitSec] for it. If it doesn't finish, or
     * the wait is interrupted (e.g. by a JUnit `@Timeout`), it and everything it started are killed
     * in a `finally` ([cleanUp], bounded by [KILLER_WAIT_SEC] + 2 × [REAP_WAIT_SEC]); a timeout then
     * fails the test with the output so far, read only once the shell has exited, and an interrupt
     * is rethrown. Returns its exit status and output.
     */
    fun run(dir: File, script: String, waitSec: Long, configure: (ProcessBuilder) -> Unit = {}): Pair<Int, String> {
        val base = File(dir, "shell-${System.nanoTime()}")
        val pidFile = File(base.path + ".pid")
        val out = File(base.path + ".out")
        val file = File(base.path + ".sh")
        file.writeText("echo \$\$ > '${unixPath(pidFile)}'\n$script\n")
        val builder = ProcessBuilder("sh", file.absolutePath).redirectErrorStream(true).redirectOutput(out)
        configure(builder)
        val process = start(builder)
        var finished = false
        try {
            finished = process.waitFor(waitSec, TimeUnit.SECONDS)
        } finally {
            if (!finished) cleanUp(base, pidFile, process)
        }
        if (!finished) throw AssertionError("shell command did not finish in $waitSec s: ${out.readText()}")
        return process.exitValue() to out.readText()
    }

    /**
     * Kills the shell of [process] and everything it started ([KILL_TREE] on the pid it wrote to
     * [pidFile]), then the shell itself. Every wait is bounded, and a killer that doesn't finish
     * in time is killed too. An interrupt (before or during cleanup) doesn't cut it short; the
     * thread's interrupt status is set again afterwards.
     */
    private fun cleanUp(base: File, pidFile: File, process: Process) {
        var interrupted = Thread.interrupted()

        /** [Process.waitFor] that treats an interrupt as "not finished" and remembers it. */
        fun waitQuietly(p: Process, sec: Long): Boolean = try {
            p.waitFor(sec, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            interrupted = true
            false
        }

        try {
            val pid = runCatching { pidFile.takeIf { it.isFile }?.readText()?.trim() }.getOrNull().orEmpty()
            if (pid.matches(Regex("[0-9]+"))) {
                val killerScript = File(base.path + "-kill.sh")
                val killerOut = File(base.path + "-kill.out")
                val killer = runCatching {
                    killerScript.writeText(KILL_TREE + "\n")
                    start(ProcessBuilder("sh", killerScript.absolutePath, pid).redirectErrorStream(true).redirectOutput(killerOut))
                }.getOrNull()
                if (killer != null && !waitQuietly(killer, KILLER_WAIT_SEC)) {
                    killer.destroyForcibly()
                    waitQuietly(killer, REAP_WAIT_SEC)
                }
            }
            process.destroyForcibly()
            waitQuietly(process, REAP_WAIT_SEC)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun unixPath(file: File) = file.absolutePath.replace('\\', '/')

    private fun start(builder: ProcessBuilder): Process = try {
        builder.start()
    } catch (e: IOException) {
        assumeTrue(false, "no POSIX sh on this machine: ${e.message}")
        throw e
    }
}
