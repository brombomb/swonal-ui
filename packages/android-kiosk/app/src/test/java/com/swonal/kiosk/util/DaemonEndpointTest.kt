package com.swonal.kiosk.util

import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.receiver.BootPlanner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class DaemonEndpointTest {
    private val defaultUrl = SwonalPreferences.DEFAULT_DAEMON_URL
    private val port = DaemonEndpoint.authoritativePort
    private val ran = mutableListOf<String>()
    private val originalUncertainty = StockTonalControl.ownershipUncertainty

    /** `/proc/net/tcp` rows: local address (hex ip:port), state, inode. */
    private fun tcpRow(sl: Int, local: String, state: String, inode: Long) =
        "  $sl: $local 00000000:0000 $state 00000000:00000000 00:00000000 00000000     0        0 $inode 1 0000000000000000 100 0 0 10 0"

    private val tcpHeader = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"

    /** IPv4 127.0.0.1:8765 listening, inode 4242. */
    private val loopbackListener = tcpRow(0, "0100007F:223D", "0A", 4242)

    private fun fdList(vararg inodes: Long) = buildString {
        append("lrwx------ root root 2026-12-09 10:00 0 -> /dev/null\n")
        inodes.forEachIndexed { i, inode -> append("lrwx------ root root 2026-12-09 10:00 ${i + 3} -> socket:[$inode]\n") }
        append("lr-x------ root root 2026-12-09 10:00 9 -> pipe:[777]\n")
    }

    private fun listing(daemons: Map<Int, String>, tcp: List<String>?) = buildString {
        for ((pid, fds) in daemons) {
            append("swonal-daemon-listen:pid=$pid\n").append(fds).append("swonal-daemon-listen:fd-end\n")
        }
        if (tcp != null) {
            append("swonal-daemon-listen:tcp\n")
            tcp.forEach { append(it).append('\n') }
            append("swonal-daemon-listen:tcp-end\n")
            append("swonal-daemon-listen:done\n")
        }
    }

    private var listenerOutput = listing(mapOf(1234 to fdList(4242)), listOf(tcpHeader, loopbackListener))
    private var listenerExit = 0

    @BeforeEach
    fun setUp() {
        StockTonalControl.ownershipUncertainty = OwnershipUncertainty(OwnershipUncertainty.InMemoryStore()).apply { load() }
        RootShell.startProcess = { argv ->
            val command = argv.last()
            ran.add(command)
            when (command) {
                BootPlanner.daemonProbeCommand() -> FakeSu("swonal-daemon-probe:found:/data/swonal/packages/tonal-daemon/src/main.py")
                BootPlanner.motorStateCheckCommand() -> FakeSu(
                    "swonal-motor-check:stock=disabled\n" +
                        "swonal-motor-check:port=crw------- root root 166, 0 2026-01-01 00:00 ttyACM0\n" +
                        "swonal-motor-check:done"
                )
                DaemonEndpoint.listenerCommand() -> FakeSu(listenerOutput, exitCode = listenerExit)
                else -> FakeSu("", exitCode = 1)
            }
        }
    }

    @AfterEach
    fun tearDown() {
        RootShell.startProcess = { Runtime.getRuntime().exec(it) }
        StockTonalControl.ownershipUncertainty = originalUncertainty
    }

    private class FakeSu(stdout: String, private val exitCode: Int = 0) : Process() {
        private val out = ByteArrayInputStream(stdout.toByteArray())
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = out
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitCode
        override fun exitValue(): Int = exitCode
        override fun destroy() = Unit
    }

    private fun owns() = runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) }

    private fun allows(output: String) = DaemonEndpoint.listenerAllowsPort(0, output, port)

    @Test
    fun `a daemon listening on IPv4 loopback at the endpoint port allows the silence path`() {
        assertTrue(owns())
        assertTrue(DaemonEndpoint.listenerCommand() in ran)
        // 0.0.0.0 is reachable from 127.0.0.1 too.
        assertTrue(allows(listing(mapOf(1 to fdList(5)), listOf(tcpHeader, tcpRow(0, "00000000:223D", "0A", 5)))))
    }

    @Test
    fun `an endpoint override refuses the silence path before any root command`() {
        for (url in listOf(
            "http://127.0.0.1:8766", "http://localhost:8765", "https://127.0.0.1:8765", "http://[::1]:8765", "not a url",
            // Same host and port, but another request target: lock requests would go to /diagnostic/api/...
            "http://127.0.0.1:8765/diagnostic", "http://127.0.0.1:8765/?x=1", "http://user:pw@127.0.0.1:8765"
        )) {
            assertFalse(DaemonEndpoint.isAuthoritative(url), url)
            assertFalse(runBlocking { DevicePower.swonalOwnsMotorNow(url) }, url)
        }
        assertEquals(emptyList<String>(), ran)
        assertTrue(DaemonEndpoint.isAuthoritative(defaultUrl))
        assertTrue(DaemonEndpoint.isAuthoritative("http://127.0.0.1:8765/"))
    }

    @Test
    fun `an IPv6-only listener refuses`() {
        // A "::" listener shows in /proc/net/tcp6, not /proc/net/tcp: the daemon's socket isn't in the IPv4 table.
        listenerOutput = listing(mapOf(1234 to fdList(4300)), listOf(tcpHeader))
        assertFalse(owns())
    }

    @Test
    fun `a listener on another port or address, or not listening, refuses`() {
        listenerOutput = listing(mapOf(1234 to fdList(4242)), listOf(tcpHeader, tcpRow(0, "0100007F:2328", "0A", 4242)))
        assertFalse(owns(), "port 9000")
        // Bound to a LAN address only: 127.0.0.1 doesn't reach it.
        assertFalse(allows(listing(mapOf(1 to fdList(5)), listOf(tcpHeader, tcpRow(0, "1401A8C0:223D", "0A", 5)))))
        // An established connection on the port, not a listener.
        assertFalse(allows(listing(mapOf(1 to fdList(5)), listOf(tcpHeader, tcpRow(0, "0100007F:223D", "01", 5)))))
        // The listener belongs to another process.
        assertFalse(allows(listing(mapOf(1 to fdList(6)), listOf(tcpHeader, tcpRow(0, "0100007F:223D", "0A", 5)))))
        // Two daemon processes, only one listening.
        assertFalse(allows(listing(mapOf(1 to fdList(5), 2 to fdList(6)), listOf(tcpHeader, tcpRow(0, "0100007F:223D", "0A", 5)))))
    }

    @Test
    fun `no daemon process running allows the silence path`() {
        listenerOutput = listing(emptyMap(), listOf(tcpHeader))
        assertTrue(owns())
    }

    @Test
    fun `an unreadable fd list or tcp table refuses`() {
        // ls of the daemon's fd directory failed.
        listenerOutput = "swonal-daemon-listen:pid=1234\n"
        listenerExit = 4
        assertFalse(owns(), "fd unreadable")
        // cat /proc/net/tcp failed.
        assertFalse(DaemonEndpoint.listenerAllowsPort(6, listing(mapOf(1 to fdList(5)), null) + "swonal-daemon-listen:tcp\n", port))
        // Cut short, not root, grep not working, timed out.
        assertFalse(allows(listing(mapOf(1 to fdList(5)), null)))
        assertFalse(DaemonEndpoint.listenerAllowsPort(2, "swonal-daemon-listen:not-root", port))
        assertFalse(DaemonEndpoint.listenerAllowsPort(5, "", port))
        // A listing that passes on its own (the PID holds the listener's inode) fails once timed out.
        val valid = listing(mapOf(1 to fdList(4242)), listOf(tcpHeader, loopbackListener))
        assertTrue(DaemonEndpoint.listenerAllowsPort(0, valid, port, timedOut = false))
        assertFalse(DaemonEndpoint.listenerAllowsPort(0, valid, port, timedOut = true))
    }

    /**
     * Runs the real probe script under `sh` over a fake proc tree holding [processes] (pid to
     * command line, with NUL-separated arguments, and socket inodes) and a `net/tcp` table. Skipped
     * where there is no POSIX `sh` or symlinks can't be made (Windows); CI runs it on Linux.
     */
    private fun runRealProbe(
        processes: Map<Int, Pair<String, List<Long>>>,
        tcp: List<String>,
        unreadableCmdlinePid: Int? = null,
        gonePid: Int? = null,
        environs: Map<Int, String> = emptyMap(),
        expectExit: Int = 0
    ): String {
        val sh = java.io.File("/bin/sh")
        // On CI (Linux) this must run, never skip: a skip there fails instead.
        val onCi = System.getenv("CI") == "true"
        fun require(condition: Boolean, what: String) {
            if (onCi) assertTrue(condition, "CI must run the real probe test: $what") else org.junit.jupiter.api.Assumptions.assumeTrue(condition, what)
        }
        require(sh.canExecute(), "needs a POSIX /bin/sh")
        val root = java.nio.file.Files.createTempDirectory("fake-proc")
        try {
            for ((pid, process) in processes) {
                val dir = root.resolve(pid.toString())
                val fd = java.nio.file.Files.createDirectories(dir.resolve("fd"))
                java.nio.file.Files.write(dir.resolve("cmdline"), process.first.toByteArray())
                java.nio.file.Files.write(fd.resolve("0"), ByteArray(0))
                process.second.forEachIndexed { i, inode ->
                    val link = runCatching {
                        java.nio.file.Files.createSymbolicLink(fd.resolve((i + 3).toString()), java.nio.file.Paths.get("socket:[$inode]"))
                    }
                    require(link.isSuccess, "needs symlinks")
                }
            }
            // Environments (NUL-separated NAME=value), for supervisors.
            for ((pid, environ) in environs) {
                val dir = java.nio.file.Files.createDirectories(root.resolve(pid.toString()))
                java.nio.file.Files.write(dir.resolve("environ"), environ.toByteArray())
            }
            java.nio.file.Files.createDirectories(root.resolve("net"))
            java.nio.file.Files.write(root.resolve("net").resolve("tcp"), tcp.joinToString(newline, postfix = newline).toByteArray())
            val script = DaemonEndpoint.listenerScript(procRoot = root.toString(), requireRoot = false)
            // The inspection shell and the su that started it carry the script on their command lines.
            for ((pid, argv0) in listOf(9001 to "sh", 9002 to "su")) {
                val dir = java.nio.file.Files.createDirectories(root.resolve(pid.toString()).resolve("fd")).parent
                java.nio.file.Files.write(dir.resolve("cmdline"), "$argv0${nul}-c$nul$script$nul".toByteArray())
            }
            // A cmdline that can't be read (a directory: read fails even as root) while the process exists.
            if (unreadableCmdlinePid != null) {
                java.nio.file.Files.createDirectories(root.resolve(unreadableCmdlinePid.toString()).resolve("cmdline"))
            }
            // A pid the glob lists but that is gone by the time it is read.
            if (gonePid != null) {
                val link = runCatching { java.nio.file.Files.createSymbolicLink(root.resolve(gonePid.toString()), root.resolve("no-such-process")) }
                require(link.isSuccess, "needs symlinks")
            }
            val process = ProcessBuilder(sh.path, "-c", script).redirectErrorStream(false).start()
            val out = process.inputStream.bufferedReader().readText()
            assertEquals(expectExit, process.waitFor(), out)
            return out.trim()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private val nul = 0.toChar()
    private val newline = 10.toChar().toString()
    private fun daemonCmdline() = "python3${nul}-m${nul}src.main$nul"

    @Test
    fun `the real probe script refuses a command line it can't read, and skips a process that is gone`() {
        val unreadable = runRealProbe(emptyMap(), listOf(tcpHeader), unreadableCmdlinePid = 777, expectExit = 7)
        assertFalse(DaemonEndpoint.listenerAllowsPort(7, unreadable, port), unreadable)
        val gone = runRealProbe(mapOf(1234 to (daemonCmdline() to listOf(4242L))), listOf(tcpHeader, loopbackListener), gonePid = 778)
        assertFalse(gone.contains("pid=778"), gone)
        assertTrue(allows(gone), gone)
    }

    @Test
    fun `the real probe script doesn't take the inspection shell or su for a daemon`() {
        // No daemon running: only the shell running the probe and su, whose command lines hold the script.
        val none = runRealProbe(emptyMap(), listOf(tcpHeader))
        assertFalse(none.contains("swonal-daemon-listen:pid="), none)
        assertTrue(allows(none), none)
        // A daemon listening on IPv4 loopback: found, and allowed.
        val listening = runRealProbe(mapOf(1234 to (daemonCmdline() to listOf(4242L))), listOf(tcpHeader, loopbackListener))
        assertTrue(listening.contains("swonal-daemon-listen:pid=1234"), listening)
        assertEquals(1, Regex("swonal-daemon-listen:pid=").findAll(listening).count(), listening)
        assertTrue(allows(listening), listening)
        // A daemon whose only listener is IPv6 (not in net/tcp): refused.
        val ipv6 = runRealProbe(mapOf(1234 to (daemonCmdline() to listOf(4300L))), listOf(tcpHeader, loopbackListener))
        assertFalse(allows(ipv6), ipv6)
    }

    @Test
    fun `output it can't parse refuses`() {
        // No header, a malformed row, a bad pid, stray lines.
        assertFalse(allows(listing(mapOf(1 to fdList(4242)), listOf(loopbackListener))))
        assertFalse(allows(listing(mapOf(1 to fdList(4242)), listOf(tcpHeader, loopbackListener, "  1: garbage"))))
        assertFalse(allows("swonal-daemon-listen:pid=x\nswonal-daemon-listen:fd-end\n" + listing(emptyMap(), listOf(tcpHeader))))
        assertFalse(allows("something else\n" + listing(emptyMap(), listOf(tcpHeader))))
        assertFalse(allows(listing(emptyMap(), listOf(tcpHeader)) + "after the end\n"))
    }

    private fun consoleScriptCmdline() = "python3$nul/data/data/com.termux/files/usr/bin/tonal-daemon$nul"
    private fun supervisorCmdline() = "sh$nul/data/swonal/packages/tonal-daemon/supervise-daemon.sh$nul"

    @Test
    fun `the real probe script finds a daemon run as the tonal-daemon console script`() {
        // Not listening on the loopback port: refuses (an empty match would have allowed it).
        val silent = runRealProbe(mapOf(1234 to (consoleScriptCmdline() to listOf(4300L))), listOf(tcpHeader, loopbackListener))
        assertTrue(silent.contains("swonal-daemon-listen:pid=1234"), silent)
        assertFalse(DaemonEndpoint.listenerAllowsPort(0, silent, port))
        // Listening there: allowed.
        val listening = runRealProbe(mapOf(1234 to (consoleScriptCmdline() to listOf(4242L))), listOf(tcpHeader, loopbackListener))
        assertTrue(DaemonEndpoint.listenerAllowsPort(0, listening, port), listening)
    }

    @Test
    fun `the real probe script refuses a supervisor running an overridden daemon command, and not one without`() {
        val supervisor = mapOf(555 to (supervisorCmdline() to emptyList<Long>()))
        // The supervisor itself isn't taken for a daemon, and without an override nothing changes.
        val plain = runRealProbe(supervisor, listOf(tcpHeader), environs = mapOf(555 to "PATH=/system/bin${nul}HOME=/${nul}"))
        assertFalse(plain.contains("pid=555"), plain)
        assertTrue(DaemonEndpoint.listenerAllowsPort(0, plain, port), plain)
        // An override: whatever it runs may match neither form, so no daemon found can't be trusted.
        val overridden = runRealProbe(
            supervisor,
            listOf(tcpHeader),
            environs = mapOf(555 to "PATH=/system/bin${nul}SWONAL_DAEMON_CMD=python3 run.py$nul"),
            expectExit = 8
        )
        assertTrue(overridden.contains("swonal-daemon-listen:daemon-cmd-override"), overridden)
        assertFalse(DaemonEndpoint.listenerAllowsPort(8, overridden, port))
    }

    @Test
    fun `the real probe script refuses a supervisor whose environment it can't read`() {
        val supervisor = mapOf(555 to (supervisorCmdline() to emptyList<Long>()))
        // No environ file to read (a read error) while the process still exists.
        val unreadable = runRealProbe(supervisor, listOf(tcpHeader), expectExit = 9)
        assertTrue(unreadable.contains("swonal-daemon-listen:environ-unreadable"), unreadable)
        assertFalse(DaemonEndpoint.listenerAllowsPort(9, unreadable, port))
    }
}
