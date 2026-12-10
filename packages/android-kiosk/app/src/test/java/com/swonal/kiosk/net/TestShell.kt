package com.swonal.kiosk.net

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs shell fixtures for the tests without letting one that hangs block the test run. */
internal object TestShell {
    /**
     * Kills the process `$1` and everything it started that is still its descendant (found through
     * `/proc/<pid>/stat`, which Linux and Cygwin/MSYS both have), all at once with SIGKILL, and its
     * process group if `$1` leads one. The descendants are collected first, while `$1` is still
     * alive (the fixtures' shells sit in `wait`): a child can't be reparented away from a parent
     * that hasn't exited, so one started in a session of its own (`setsid`) is still found. It then
     * waits until every one of them is gone (or a zombie), killing again meanwhile, and returns;
     * or, after about 10 s, it gives up with exit status 1.
     *
     * Nothing is stopped first (SIGSTOP): on Cygwin, killing a stopped group whose leader dies with
     * it left a stopped child behind for good in repeated runs (`ps` showed it in state `T`, its
     * parent gone), and others died only after `kill` returned. A process forked between the scan
     * and the kill is still killed with the group where `$1` leads one (Git Bash).
     */
    private const val KILL_TREE =
        // A shell that leads its own process group (Git Bash's, started from Java) has that group
        // killed with the rest. On Linux the shell is in Java's group.
        "root=\$1; grp=; st=; { read -r st < \"/proc/\$root/stat\"; } 2>/dev/null; set -- \${st##*) }; " +
            "[ \"\${3:-}\" = \"\$root\" ] && grp=1; " +
            "all=\" \$root \"; changed=1; while [ \"\$changed\" = 1 ]; do changed=0; " +
            "for d in /proc/[0-9]*; do p=\${d#/proc/}; case \"\$all\" in *\" \$p \"*) continue;; esac; " +
            "st=; { read -r st < \"\$d/stat\"; } 2>/dev/null; [ -n \"\$st\" ] || continue; set -- \${st##*) }; " +
            "case \"\$all\" in *\" \$2 \"*) all=\"\$all\$p \"; changed=1;; esac; done; done; " +
            "[ -z \"\$grp\" ] || kill -KILL -\"\$root\" 2>/dev/null; kill -KILL \$all 2>/dev/null; " +
            // On Cygwin a killed process can still be listed a moment after `kill` returns: wait
            // until each is gone or a zombie, killing again meanwhile. At most about 10 s.
            "n=0; while [ \$n -lt 100 ]; do left=; for p in \$all; do st=; " +
            "{ read -r st < \"/proc/\$p/stat\"; } 2>/dev/null; [ -n \"\$st\" ] || continue; set -- \${st##*) }; " +
            "[ \"\$1\" = Z ] || left=\"\$left \$p\"; done; [ -n \"\$left\" ] || exit 0; " +
            "kill -KILL \$left 2>/dev/null; " +
            "{ sleep 0.1 2>/dev/null || { sleep 1; n=\$((n + 9)); }; }; n=\$((n + 1)); done; " +
            "echo \"still running after SIGKILL:\$left\"; exit 1"

    /**
     * Kills `$1`'s process group (if it leads one) and `$1`, with no `/proc` scan: the fallback when
     * [KILL_TREE] didn't finish in time. Like [KILL_TREE], it then waits (here about 4 s at most)
     * until the group and `$1` are gone, killing again meanwhile.
     *
     * The group is always signalled, without checking that `$1` leads one: [KILL_TREE] may already
     * have killed `$1` (and been destroyed while waiting for the rest), so its `stat` can be gone
     * while its group's members are still there. Where `$1` leads no group (Linux), `kill -<pid>`
     * finds nothing; the pid can't belong to another group meanwhile, since `$1` is still unreaped.
     */
    private const val KILL_GROUP =
        "r=\$1; n=0; while :; do " +
            "kill -KILL -\"\$r\" 2>/dev/null; kill -KILL \"\$r\" 2>/dev/null; " +
            "[ \$n -lt 40 ] || { echo \"still running after SIGKILL: \$r\"; exit 1; }; " +
            "st=; { read -r st < \"/proc/\$r/stat\"; } 2>/dev/null; s=; [ -z \"\$st\" ] || { set -- \${st##*) }; s=\$1; }; " +
            "if kill -0 -\"\$r\" 2>/dev/null; then :; elif [ -n \"\$s\" ] && [ \"\$s\" != Z ]; then :; else exit 0; fi; " +
            "{ sleep 0.1 2>/dev/null || { sleep 1; n=\$((n + 9)); }; }; n=\$((n + 1)); done"

    /**
     * Longest wait for the kill-tree process ([KILL_TREE]), which scans `/proc` (slow on Windows)
     * and then waits up to about 10 s for what it killed to be gone. With three [REAP_WAIT_SEC]
     * waits, cleanup stays under 140 s: the tests' `@Timeout`s leave that much beyond the longest
     * [run] wait they use.
     *
     * Generous for slow hosts: on a loaded Windows machine, Git Bash took seconds to start each
     * process and one `/proc` scan ran past 40 s, so a 40 s killer and 5 s fallback were both cut
     * off before killing anything. Linux scans take milliseconds.
     */
    private const val KILLER_WAIT_SEC = 90L

    /** Longest wait for a destroyed process (the killer, then the shell) to be reaped, and for [KILL_GROUP]. */
    private const val REAP_WAIT_SEC = 15L

    /**
     * Runs [script] with `sh` from a file (on Windows, ProcessBuilder doesn't escape quotes inside an
     * argument), its output to a file, and waits up to [waitSec] for it. If it doesn't finish, or
     * the wait is interrupted (e.g. by a JUnit `@Timeout`), it and everything it started are killed
     * in a `finally` ([cleanUp], bounded by [KILLER_WAIT_SEC] + 3 × [REAP_WAIT_SEC], and not cut
     * short by further interrupts); a timeout then fails the test with the output so far, read only
     * once the shell has exited. An interrupt is rethrown as the [InterruptedException], with the
     * thread's interrupt status set again. Returns its exit status and output.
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
        var interrupt: InterruptedException? = null
        try {
            finished = try {
                process.waitFor(waitSec, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                // waitFor cleared the interrupt status: cleanUp sets it again once it is done.
                interrupt = e
                false
            }
        } finally {
            if (!finished) cleanUp(base, pidFile, process, interrupted = interrupt != null)
        }
        interrupt?.let { throw it }
        if (!finished) throw AssertionError("shell command did not finish in $waitSec s: ${out.readText()}")
        return process.exitValue() to out.readText()
    }

    /**
     * Kills the shell of [process] and everything it started ([KILL_TREE] on the pid it wrote to
     * [pidFile]), then the shell itself. Every wait runs to its deadline, and a killer that doesn't
     * finish in time is killed too. An interrupt (the one that stopped [run]'s wait, if
     * [interrupted], or one before or during cleanup) doesn't cut any wait short; the thread's
     * interrupt status is set again afterwards.
     */
    private fun cleanUp(base: File, pidFile: File, process: Process, interrupted: Boolean) {
        var wasInterrupted = Thread.interrupted() || interrupted

        /** Waits for [p] until [sec] from now, whatever interrupts arrive; true if it exited. */
        fun waitQuietly(p: Process, sec: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(sec)
            while (true) {
                val left = deadline - System.nanoTime()
                if (left <= 0) return !p.isAlive
                try {
                    return p.waitFor(left, TimeUnit.NANOSECONDS)
                } catch (e: InterruptedException) {
                    wasInterrupted = true
                }
            }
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
                    // It may have been destroyed mid-scan, or after killing the shell but before
                    // the rest was gone: kill the group at least.
                    val groupScript = File(base.path + "-killgroup.sh")
                    runCatching {
                        groupScript.writeText(KILL_GROUP + "\n")
                        start(ProcessBuilder("sh", groupScript.absolutePath, pid).redirectErrorStream(true).redirectOutput(killerOut))
                    }.getOrNull()?.let { if (!waitQuietly(it, REAP_WAIT_SEC)) it.destroyForcibly() }
                }
            }
            process.destroyForcibly()
            waitQuietly(process, REAP_WAIT_SEC)
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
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
