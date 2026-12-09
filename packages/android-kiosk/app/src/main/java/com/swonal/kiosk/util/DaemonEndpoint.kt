package com.swonal.kiosk.util

import com.swonal.kiosk.net.SwonalPreferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Whether the daemon endpoint the kiosk talks to is the one that controls the motor. The
 * silence-based Restart reads "no answer" as "the motor daemon isn't running", which only holds
 * for the authoritative endpoint: the built-in default ([SwonalPreferences.DEFAULT_DAEMON_URL]),
 * which the daemon must also be configured to bind. A Diagnostics override, a deployed config that
 * binds another port, or a `DAEMON_PORT` override could give silence from a stale port while the
 * real daemon runs elsewhere.
 *
 * Fail closed: anything that can't be established with certainty refuses. The config check
 * accepts only a conservative YAML subset and never tries to read the rest.
 */
object DaemonEndpoint {
    /** Install directories with a daemon of their own (see `BootPlanner.DAEMON_INSTALL_MARKERS`). */
    val DAEMON_DIRS = listOf("/data/swonal/packages/tonal-daemon", "/data/local/swonal-daemon")

    /** The bundled supervisor's default daemon command (`supervise-daemon.sh`: `DAEMON_CMD`). */
    private const val DEFAULT_DAEMON_CMD = "python3 -m src.main"

    /** Hosts whose binding includes loopback. */
    private val LOOPBACK_BIND_HOSTS = setOf("127.0.0.1", "localhost", "0.0.0.0", "::")

    private val defaultUrl = SwonalPreferences.DEFAULT_DAEMON_URL.toHttpUrlOrNull()
        ?: error("bad DEFAULT_DAEMON_URL")

    /** The port the kiosk polls when its endpoint is the authoritative one. */
    val authoritativePort: Int get() = defaultUrl.port

    private val BOM = 0xFEFF.toChar().toString()
    private val NUL = 0.toChar()

    private const val PREFIX = "swonal-daemon-config:"
    private const val DIR = "${PREFIX}dir="
    private const val FILE = "${PREFIX}file="
    private const val DONE = "${PREFIX}done"

    private const val ENV_PREFIX = "swonal-daemon-env:"
    private const val ENV_PID = "${ENV_PREFIX}pid="
    private const val ENV_END = "${ENV_PREFIX}end"
    private const val ENV_DONE = "${ENV_PREFIX}done"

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
     * True only when the check ran to the end as root, found an installed daemon with at least one
     * config file, and every config file is accepted by [configFileBindsPort] for [port].
     */
    fun configBindsPort(exitCode: Int, stdout: String, port: Int, timedOut: Boolean = false): Boolean {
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
                else -> {
                    val file = files.lastOrNull()
                    if (file != null) file.add(line) else if (line.isNotBlank()) return false
                }
            }
        }
        return files.isNotEmpty() && files.all { configFileBindsPort(it, port) }
    }

    /**
     * Accepts only a conservative YAML subset: one document of plain block-mapping keys, with no
     * anchors, aliases, tags, merge keys or directives anywhere, and one top-level `daemon:` block
     * mapping of plain one-line scalars. Its `port` must be a decimal int literal equal to [port],
     * and its `host`, if present, must bind loopback. Anything else is refused.
     */
    internal fun configFileBindsPort(lines: List<String>, port: Int): Boolean {
        var daemonSeen = false
        var inDaemon = false
        var childIndent = -1
        var portSeen = false
        var hostSeen = false
        for ((index, raw) in lines.withIndex()) {
            val line = (if (index == 0) raw.removePrefix(BOM) else raw).trimEnd()
            if (line.isBlank()) continue
            val indent = line.takeWhile { it == ' ' || it == '\t' }
            if ('\t' in indent) return false
            val content = line.substring(indent.length)
            if (content.startsWith("#")) continue
            // Directives and document markers (a second document could replace the first).
            if (indent.isEmpty() && (content.startsWith("%") || content.startsWith("---") || content.startsWith("..."))) return false
            val code = content.substringBefore(" #").trimEnd()
            if (hasAnchorAliasOrTag(code)) return false
            val key = code.substringBefore(':')
            if (key.trim() == "<<") return false
            val hasColon = code.contains(':')
            val value = if (hasColon) code.substringAfter(':') else ""
            if (indent.isEmpty()) {
                // Top level: plain `key:` lines only (no quoted or complex keys, no lists).
                if (!hasColon || !isPlainKey(key) || (value.isNotEmpty() && !value[0].isWhitespace())) return false
                val trimmed = value.trim()
                if (key == "daemon") {
                    if (daemonSeen || trimmed.isNotEmpty()) return false
                    daemonSeen = true
                    inDaemon = true
                } else {
                    inDaemon = false
                    // A flow collection can span lines and hide keys from this line-based reading.
                    if (trimmed.startsWith("{") || trimmed.startsWith("[")) return false
                }
                continue
            }
            if (!inDaemon) continue
            // Inside `daemon:`: one level of `key: scalar` lines only.
            if (childIndent < 0) childIndent = indent.length
            if (indent.length != childIndent) return false
            if (!hasColon || !isPlainKey(key) || (value.isNotEmpty() && !value[0].isWhitespace())) return false
            val scalar = value.trim()
            if (scalar.isEmpty() || scalar[0] in "{[|>") return false
            when (key) {
                "port" -> {
                    if (portSeen) return false
                    portSeen = true
                    if (!isDecimalPort(scalar) || scalar.toInt() != port) return false
                }
                "host" -> {
                    if (hostSeen) return false
                    hostSeen = true
                    if (unquote(scalar) !in LOOPBACK_BIND_HOSTS) return false
                }
            }
        }
        return daemonSeen && portSeen
    }

    /**
     * Read-only root command printing the environment of every running daemon (`src.main`) and
     * bundled supervisor process. The patterns are bracketed so this command's own shell, whose
     * command line contains them, doesn't match itself. Constants only.
     */
    fun environCommand(): String =
        "if [ \"\$(id -u)\" != \"0\" ]; then echo '${ENV_PREFIX}not-root'; exit 2; fi; " +
            // A grep that can't match would read as "no daemon running": prove it works first.
            "echo 'python3 src.main' | grep -q -e 'src[.]main' -e 'supervise[-]daemon' || exit 5; " +
            "for d in /proc/[0-9]*; do " +
            "if grep -q -e 'src[.]main' -e 'supervise[-]daemon' \"\$d/cmdline\" 2>/dev/null; then " +
            "echo \"$ENV_PID\${d#/proc/}\"; cat \"\$d/environ\" || exit 4; echo; echo '$ENV_END'; fi; done; " +
            "echo '$ENV_DONE'"

    /**
     * True only when the check ran to the end as root and no daemon or supervisor environment
     * moves the daemon off [port]: `DAEMON_PORT` absent or equal to it, and the supervisor's
     * `SWONAL_DAEMON_DIR` / `SWONAL_DAEMON_CMD` absent or the bundled defaults. No such process
     * running passes. An environment it can't read refuses.
     */
    fun environAllowsPort(exitCode: Int, stdout: String, port: Int, timedOut: Boolean = false): Boolean {
        if (timedOut || exitCode != 0) return false
        val lines = stdout.split('\n')
        if (lines.none { it.trim() == ENV_DONE }) return false
        var block: StringBuilder? = null
        for (line in lines) {
            val open = block
            when {
                open == null && line.trim() == ENV_DONE -> return true
                open == null && line.startsWith(ENV_PID) -> block = StringBuilder()
                open == null -> if (line.isNotBlank()) return false
                line.trim() == ENV_END -> {
                    if (!environmentAllowsPort(open.toString(), port)) return false
                    block = null
                }
                else -> open.append(line).append('\n')
            }
        }
        return false
    }

    private fun environmentAllowsPort(environ: String, port: Int): Boolean {
        val entries = environ.split(NUL, '\n').filter { it.isNotEmpty() }
        for (entry in entries) {
            val name = entry.substringBefore('=')
            val value = entry.substringAfter('=', "")
            when (name) {
                "DAEMON_PORT" -> if (!isDecimalPort(value) || value.toInt() != port) return false
                "SWONAL_DAEMON_DIR" -> if (value !in DAEMON_DIRS) return false
                "SWONAL_DAEMON_CMD" -> if (value != DEFAULT_DAEMON_CMD) return false
            }
        }
        return true
    }

    /** An anchor (`&x`), alias (`*x`) or tag (`!x`) starting a token. */
    private fun hasAnchorAliasOrTag(code: String): Boolean {
        for (i in code.indices) {
            val c = code[i]
            if (c != '&' && c != '*' && c != '!') continue
            val startsToken = i == 0 || code[i - 1] == ' ' || code[i - 1] in ":-[{,"
            if (startsToken && i + 1 < code.length && !code[i + 1].isWhitespace()) return true
        }
        return false
    }

    private fun isPlainKey(key: String): Boolean =
        key.isNotEmpty() && (key[0].isLetter() || key[0] == '_') && key.all { it.isLetterOrDigit() || it == '_' }

    /** A YAML 1.1 decimal int with no sign, underscores or leading zero (`010` would be octal). */
    private fun isDecimalPort(value: String): Boolean =
        value.isNotEmpty() && value.length <= 5 && value[0] in '1'..'9' && value.all { it in '0'..'9' }

    private fun unquote(value: String): String =
        if (value.length >= 2 && (value[0] == '"' || value[0] == '\'') && value.last() == value[0]) {
            value.substring(1, value.length - 1)
        } else {
            value
        }
}
