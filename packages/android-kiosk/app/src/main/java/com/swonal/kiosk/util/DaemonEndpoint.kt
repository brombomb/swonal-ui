package com.swonal.kiosk.util

import com.swonal.kiosk.net.SwonalPreferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Whether the daemon endpoint the kiosk talks to is the one that controls the motor. The
 * silence-based Restart reads "no answer" as "the motor daemon isn't running", which only holds
 * for the authoritative endpoint: the built-in default ([SwonalPreferences.DEFAULT_DAEMON_URL],
 * the port the daemon binds unless its deployed config says otherwise). A Diagnostics override, or
 * a deployed config that binds another port, could give silence from a stale port while the real
 * daemon runs elsewhere.
 *
 * Not covered: a `DAEMON_PORT` environment variable on the daemon process (no bundled start or
 * supervisor script sets one).
 */
object DaemonEndpoint {
    /** Install directories with a daemon of their own (see `BootPlanner.DAEMON_INSTALL_MARKERS`). */
    val DAEMON_DIRS = listOf("/data/swonal/packages/tonal-daemon", "/data/local/swonal-daemon")

    /** The daemon's built-in port (`src/main.py`: `daemon.port`, default 8765). */
    private val defaultUrl = SwonalPreferences.DEFAULT_DAEMON_URL.toHttpUrlOrNull()
        ?: error("bad DEFAULT_DAEMON_URL")

    private const val PREFIX = "swonal-daemon-config:"
    private const val DIR = "${PREFIX}dir="
    private const val FILE = "${PREFIX}file="
    private const val DONE = "${PREFIX}done"

    /** The kiosk's endpoint is exactly the built-in default host and port (no override active). */
    fun isAuthoritative(daemonUrl: String): Boolean {
        val url = daemonUrl.trim().toHttpUrlOrNull() ?: return false
        return url.scheme == defaultUrl.scheme && url.host == defaultUrl.host && url.port == defaultUrl.port
    }

    /**
     * Read-only root command printing each installed daemon's config files (the ones its
     * `load_config` reads: `config.yaml`, then `config.example.yaml`). Constants only.
     */
    fun configCommand(): String {
        val dirs = DAEMON_DIRS.joinToString(" ") { "'$it'" }
        return "if [ \"\$(id -u)\" != \"0\" ]; then echo '${PREFIX}not-root'; exit 2; fi; " +
            "for d in $dirs; do if [ -e \"\$d/src/main.py\" ]; then echo \"$DIR\$d\"; " +
            "for f in \"\$d/config.yaml\" \"\$d/config.example.yaml\"; do if [ -e \"\$f\" ]; then " +
            "echo \"$FILE\$f\"; cat \"\$f\" || exit 3; echo; fi; done; fi; done; " +
            "echo '$DONE'"
    }

    /**
     * True only when the check ran to the end as root, found an installed daemon, and every
     * `daemon.port` in its config files is the default port (a file without one uses the default).
     * Anything it can't read or parse means the port can't be established: false.
     */
    fun configBindsDefaultPort(exitCode: Int, stdout: String, timedOut: Boolean = false): Boolean {
        if (timedOut || exitCode != 0) return false
        val lines = stdout.lines()
        if (lines.none { it.trim() == DONE }) return false
        if (lines.none { it.startsWith(DIR) }) return false
        val files = mutableListOf<MutableList<String>>()
        for (line in lines) {
            when {
                line.trim() == DONE -> break
                line.startsWith(DIR) -> Unit
                line.startsWith(FILE) -> files.add(mutableListOf())
                else -> files.lastOrNull()?.add(line)
            }
        }
        return files.all { daemonPorts(it)?.all { port -> port == defaultUrl.port } == true }
    }

    /**
     * Every `port:` value inside the top-level `daemon:` block of a config file, or null when it
     * can't be read that way (a flow-style `daemon: {...}`, a value that isn't a plain integer).
     */
    private fun daemonPorts(lines: List<String>): List<Int>? {
        val ports = mutableListOf<Int>()
        var inDaemon = false
        for (raw in lines) {
            val line = raw.removePrefix("﻿").substringBefore(" #").trimEnd()
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            if (!line[0].isWhitespace()) {
                val key = line.substringBefore(':').trim().trim('"', '\'')
                inDaemon = key == "daemon"
                if (inDaemon && line.substringAfter(':', "").isNotBlank()) return null
                continue
            }
            if (!inDaemon) continue
            val entry = line.trim()
            val key = entry.substringBefore(':').trim().trim('"', '\'')
            // A merge key can bring in a port from elsewhere in the file.
            if (key == "<<") return null
            if (key != "port") continue
            val value = entry.substringAfter(':', "").trim().trim('"', '\'')
            ports.add(value.toIntOrNull() ?: return null)
        }
        return ports
    }
}
