package com.swonal.kiosk.util

import com.swonal.kiosk.net.SwonalPreferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Whether the daemon endpoint the kiosk talks to is the one that controls the motor. The
 * silence-based Restart reads "no answer" as "the motor daemon isn't running", which only holds
 * for the authoritative endpoint: the built-in default ([SwonalPreferences.DEFAULT_DAEMON_URL]),
 * and only if a running daemon really listens there. A Diagnostics override, a daemon bound to
 * another port, or one listening on IPv6 only (Uvicorn on Python 3.8 makes `::` IPv6-only, so
 * 127.0.0.1 gets no answer while it runs) gives silence while the real daemon runs.
 *
 * The check reads what the running daemon has open, not its config files, and fails closed:
 * anything it can't read or parse refuses.
 */
object DaemonEndpoint {
    private val defaultUrl = SwonalPreferences.DEFAULT_DAEMON_URL.toHttpUrlOrNull()
        ?: error("bad DEFAULT_DAEMON_URL")

    private val endpointGeneration = java.util.concurrent.atomic.AtomicLong()

    /**
     * Changes whenever the saved daemon URL changes (SwonalPreferences.localDaemonUrl). A Restart /
     * Shut Down reads it when it starts and refuses right before the command if it moved: its lock
     * answers, ownership check and telemetry may not all be about the same daemon then.
     */
    fun generation(): Long = endpointGeneration.get()

    /** Called when the saved daemon URL changes; see [generation]. */
    fun endpointChanged() {
        endpointGeneration.incrementAndGet()
    }

    /** The port the kiosk polls when its endpoint is the authoritative one. */
    val authoritativePort: Int get() = defaultUrl.port

    /** `/proc/net/tcp` local addresses (little-endian hex) that 127.0.0.1 reaches: loopback, any. */
    private val LOOPBACK_REACHABLE = setOf("0100007F", "00000000")

    /** `/proc/net/tcp` state of a listening socket. */
    private const val TCP_LISTEN = "0A"

    private const val PREFIX = "swonal-daemon-listen:"
    private const val PID = "${PREFIX}pid="
    private const val FD_END = "${PREFIX}fd-end"
    private const val TCP = "${PREFIX}tcp"
    private const val TCP_END = "${PREFIX}tcp-end"
    private const val DONE = "${PREFIX}done"

    /**
     * The kiosk's endpoint is exactly the built-in default base URL (no override active): scheme,
     * host and port, and the same request target, so a path, query, fragment or credentials that
     * would change where the lock requests go don't count. A trailing slash does.
     */
    fun isAuthoritative(daemonUrl: String): Boolean {
        val url = daemonUrl.trim().toHttpUrlOrNull() ?: return false
        return url.scheme == defaultUrl.scheme && url.host == defaultUrl.host && url.port == defaultUrl.port &&
            url.encodedPath.trimEnd('/') == defaultUrl.encodedPath.trimEnd('/') &&
            url.encodedQuery == null && url.encodedFragment == null &&
            url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty()
    }

    /**
     * Read-only root command listing the open file descriptors of every running daemon process
     * (`python3 -m src.main`, or the `tonal-daemon` console script), then the IPv4 sockets in
     * `/proc/net/tcp`. Constants only. A daemon supervisor (`supervise-daemon.sh`) started with a
     * `SWONAL_DAEMON_CMD` override refuses (exit 8): the daemon it runs may match neither form.
     */
    fun listenerCommand(): String = listenerScript(procRoot = "/proc", requireRoot = true)

    /**
     * [listenerCommand] over [procRoot] (tests run it under `sh` against a fake tree). Nothing in
     * the script's own text matches the process pattern (`[s]rc[.]main` only matches `src.main`,
     * and the `grep` self-test spells it in two pieces), so neither the shell running it nor the
     * `su` that started it is taken for a daemon; its own pid is skipped as well. A command line it
     * can't read refuses while that process still exists, and is skipped once it's gone. The self-test
     * first proves `grep` can match, so a `grep` that can't would not read as "no daemon running".
     */
    internal fun listenerScript(procRoot: String, requireRoot: Boolean): String {
        val root = "'$procRoot'"
        val rootCheck = if (requireRoot) {
            "if [ \"\$(id -u)\" != \"0\" ]; then echo '${PREFIX}not-root'; exit 2; fi; "
        } else {
            ""
        }
        return rootCheck +
            // The self-test uses the same two-pattern form as the scan below.
            "echo 'python3 -m sr''c.main' | grep -q -e '$DAEMON_PATTERN' -e '$CONSOLE_SCRIPT_PATTERN' || exit 5; " +
            "for d in $root/[0-9]*; do p=\"\${d##*/}\"; [ \"\$p\" = \"\$\$\" ] && continue; " +
            // grep: 0 a match, 1 none, anything else couldn't read it. Unreadable while the
            // process still exists refuses (exit 7); a process that is gone is skipped.
            "grep -q -e '$DAEMON_PATTERN' -e '$CONSOLE_SCRIPT_PATTERN' \"\$d/cmdline\" 2>/dev/null; r=\$?; " +
            "if [ \"\$r\" = 0 ]; then " +
            "echo \"$PID\$p\"; ls -l \"\$d/fd\" || exit 4; echo '$FD_END'; " +
            "elif [ \"\$r\" != 1 ] && [ -d \"\$d\" ]; then echo '${PREFIX}cmdline-unreadable'; exit 7; " +
            // A supervisor: the daemon it runs must be the built-in command (no override in its
            // environment), or "no daemon found" can't be trusted. Unreadable while it exists: exit 9.
            "elif grep -q '$SUPERVISOR_PATTERN' \"\$d/cmdline\" 2>/dev/null; then " +
            "grep -q '$OVERRIDE_PATTERN' \"\$d/environ\" 2>/dev/null; e=\$?; " +
            "if [ \"\$e\" = 0 ]; then echo '${PREFIX}daemon-cmd-override'; exit 8; " +
            "elif [ \"\$e\" != 1 ] && [ -d \"\$d\" ]; then echo '${PREFIX}environ-unreadable'; exit 9; fi; fi; done; " +
            "echo '$TCP'; cat $root/net/tcp || exit 6; echo '$TCP_END'; " +
            "echo '$DONE'"
    }

    /** Matches `src.main` and nothing in [listenerScript]'s own text. */
    private const val DAEMON_PATTERN = "[s]rc[.]main"

    /**
     * Matches the `tonal-daemon` console script's path (pip installs it into a `bin` directory; run
     * through its shebang or by `python3`, that path is one of the arguments) and nothing in the
     * script's own text. Not the supervisor's path (`.../packages/tonal-daemon/supervise-daemon.sh`).
     */
    private const val CONSOLE_SCRIPT_PATTERN = "/bin/[t]onal-daemon"

    /** Matches the daemon supervisor's command line and nothing in the script's own text. */
    private const val SUPERVISOR_PATTERN = "[s]upervise-daemon[.]sh"

    /** A `SWONAL_DAEMON_CMD` override in a supervisor's environment. */
    private const val OVERRIDE_PATTERN = "[S]WONAL_DAEMON_CMD="

    /**
     * True when no daemon process is running, or every running one has an IPv4 socket listening
     * on [port] that 127.0.0.1 reaches (bound to 127.0.0.1 or 0.0.0.0). An IPv6 listener doesn't
     * count. False if the check failed, was cut short, or printed anything it can't parse.
     */
    fun listenerAllowsPort(exitCode: Int, stdout: String, port: Int, timedOut: Boolean = false): Boolean {
        if (timedOut || exitCode != 0) return false
        val daemons = mutableListOf<MutableSet<Long>>()
        val tcpLines = mutableListOf<String>()
        var section: String? = null
        var done = false
        for (raw in stdout.lines()) {
            val line = raw.trim()
            if (done) {
                if (line.isNotEmpty()) return false
                continue
            }
            when (section) {
                null -> when {
                    line.startsWith(PID) -> {
                        line.removePrefix(PID).toLongOrNull() ?: return false
                        daemons.add(mutableSetOf())
                        section = PID
                    }
                    line == TCP -> section = TCP
                    line == DONE -> done = true
                    line.isEmpty() -> Unit
                    else -> return false
                }
                PID -> when (line) {
                    FD_END -> section = null
                    else -> socketInode(line)?.let { daemons.last().add(it) }
                }
                TCP -> when (line) {
                    TCP_END -> section = null
                    else -> tcpLines.add(line)
                }
            }
        }
        if (!done || section != null) return false
        if (daemons.isEmpty()) return true
        val listeners = loopbackListeners(tcpLines, port) ?: return false
        return daemons.all { inodes -> inodes.any { it in listeners } }
    }

    /** The inode of an `ls -l` fd line `... -> socket:[12345]`, or null for any other fd. */
    private fun socketInode(lsLine: String): Long? {
        val start = lsLine.indexOf("-> socket:[")
        if (start < 0) return null
        val from = start + "-> socket:[".length
        val end = lsLine.indexOf(']', from)
        if (end < 0) return null
        return lsLine.substring(from, end).toLongOrNull()
    }

    /**
     * Inodes of the `/proc/net/tcp` sockets listening on [port] at an address 127.0.0.1 reaches.
     * Null when the table isn't the expected shape (no header, or a row it can't parse).
     */
    private fun loopbackListeners(lines: List<String>, port: Int): Set<Long>? {
        val rows = lines.filter { it.isNotEmpty() }
        if (rows.isEmpty() || !rows[0].startsWith("sl ")) return null
        val inodes = mutableSetOf<Long>()
        for (row in rows.drop(1)) {
            val fields = row.split(' ').filter { it.isNotEmpty() }
            if (fields.size < 10 || !fields[0].endsWith(":")) return null
            val local = fields[1].split(':')
            if (local.size != 2 || local[0].length != 8 || local[1].length != 4) return null
            val localPort = local[1].toIntOrNull(16) ?: return null
            val state = fields[3]
            val inode = fields[9].toLongOrNull() ?: return null
            if (state == TCP_LISTEN && localPort == port && local[0].uppercase() in LOOPBACK_REACHABLE) inodes.add(inode)
        }
        return inodes
    }
}
