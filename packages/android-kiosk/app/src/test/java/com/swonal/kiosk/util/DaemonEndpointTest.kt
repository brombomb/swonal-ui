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
        for (url in listOf("http://127.0.0.1:8766", "http://localhost:8765", "https://127.0.0.1:8765", "http://[::1]:8765", "not a url")) {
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
        assertFalse(DaemonEndpoint.listenerAllowsPort(0, listing(mapOf(1 to fdList(5)), listOf(tcpHeader, loopbackListener)), port, timedOut = true))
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
}
