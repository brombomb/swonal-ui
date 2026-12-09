package com.swonal.kiosk.net

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs shell fixtures for the tests without letting one that hangs block the test run. */
internal object TestShell {
    /**
     * Kills the process `$1` and everything it started that is still its descendant (found through
     * `/proc/<pid>/stat`, which Linux and Cygwin/MSYS both have), all at once with SIGKILL.
     */
    private const val KILL_TREE =
        "all=\" \$1 \"; changed=1; while [ \"\$changed\" = 1 ]; do changed=0; " +
            "for d in /proc/[0-9]*; do p=\${d#/proc/}; case \"\$all\" in *\" \$p \"*) continue;; esac; " +
            "st=; { read -r st < \"\$d/stat\"; } 2>/dev/null; [ -n \"\$st\" ] || continue; set -- \${st##*) }; " +
            "case \"\$all\" in *\" \$2 \"*) all=\"\$all\$p \"; changed=1;; esac; done; done; " +
            "kill -KILL \$all 2>/dev/null; exit 0"

    /**
     * Runs [script] with `sh` from a file (on Windows, ProcessBuilder doesn't escape quotes inside an
     * argument), its output to a file, and waits up to [waitSec] for it. If it doesn't finish, it
     * and everything it started are killed and the test fails with the output so far; the output
     * is read only once the shell has exited. Returns its exit status and output.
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
        if (!process.waitFor(waitSec, TimeUnit.SECONDS)) {
            val pid = pidFile.takeIf { it.isFile }?.readText()?.trim().orEmpty()
            if (pid.matches(Regex("[0-9]+"))) {
                val killer = File(base.path + "-kill.sh").apply { writeText(KILL_TREE + "\n") }
                start(ProcessBuilder("sh", killer.absolutePath, pid).redirectErrorStream(true)).waitFor(60, TimeUnit.SECONDS)
            }
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
            throw AssertionError("shell command did not finish in $waitSec s: ${out.readText()}")
        }
        return process.exitValue() to out.readText()
    }

    private fun unixPath(file: File) = file.absolutePath.replace('\\', '/')

    private fun start(builder: ProcessBuilder): Process = try {
        builder.start()
    } catch (e: IOException) {
        assumeTrue(false, "no POSIX sh on this machine: ${e.message}")
        throw e
    }
}
