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
    private val ran = mutableListOf<String>()
    private var configOutput = configDump("daemon:\n  host: 0.0.0.0\n  port: 8765\n")
    private val originalUncertainty = StockTonalControl.ownershipUncertainty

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
                DaemonEndpoint.configCommand() -> FakeSu(configOutput)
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

    private fun configDump(configYaml: String?, exampleYaml: String? = null, dir: String = "/data/swonal/packages/tonal-daemon"): String =
        buildString {
            append("swonal-daemon-config:dir=$dir\n")
            if (configYaml != null) append("swonal-daemon-config:file=$dir/config.yaml\n").append(configYaml).append('\n')
            if (exampleYaml != null) append("swonal-daemon-config:file=$dir/config.example.yaml\n").append(exampleYaml).append('\n')
            append("swonal-daemon-config:done\n")
        }

    @Test
    fun `the silence path is allowed on the default endpoint with the default port deployed`() {
        assertTrue(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) })
        assertTrue(DaemonEndpoint.configCommand() in ran)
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
    fun `a deployed config binding another port refuses the silence path`() {
        configOutput = configDump("daemon:\n  host: 127.0.0.1\n  port: 9000\n")
        assertFalse(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) })
    }

    @Test
    fun `a port that can't be established refuses the silence path`() {
        configOutput = "swonal-daemon-config:dir=/data/swonal/packages/tonal-daemon\n"
        assertFalse(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) }, "cut short")
        for (yaml in listOf("daemon: {port: 8765}\n", "daemon:\n  port: *p\n", "daemon:\n  <<: *base\n", "daemon:\n  port: \"87x\"\n")) {
            assertFalse(DaemonEndpoint.configBindsDefaultPort(0, configDump(yaml)), yaml)
        }
        assertFalse(DaemonEndpoint.configBindsDefaultPort(0, "swonal-daemon-config:done\n"), "no installed daemon")
        assertFalse(DaemonEndpoint.configBindsDefaultPort(2, configDump("daemon:\n  port: 8765\n")), "not root")
        assertFalse(DaemonEndpoint.configBindsDefaultPort(0, configDump("daemon:\n  port: 8765\n"), timedOut = true))
    }

    @Test
    fun `config files are read the way the daemon reads its port`() {
        // No config: the daemon's built-in default.
        assertTrue(DaemonEndpoint.configBindsDefaultPort(0, configDump(null)))
        // No daemon.port: the default. A serial port elsewhere doesn't count.
        assertTrue(DaemonEndpoint.configBindsDefaultPort(0, configDump("daemon:\n  host: 0.0.0.0\nserial:\n  port: \"/dev/ttyACM0\"\n")))
        // Comments, quotes and CRLF.
        assertTrue(DaemonEndpoint.configBindsDefaultPort(0, configDump("# deployed\r\ndaemon:\r\n  port: '8765'  # default\r\n")))
        // Either file binding another port refuses (an unparseable config.yaml falls back to the example).
        assertFalse(DaemonEndpoint.configBindsDefaultPort(0, configDump("daemon:\n  port: 8765\n", "daemon:\n  port: 9000\n")))
        // A second install directory counts too.
        val both = configDump("daemon:\n  port: 8765\n").removeSuffix("swonal-daemon-config:done\n") +
            configDump("daemon:\n  port: 9100\n", dir = "/data/local/swonal-daemon")
        assertFalse(DaemonEndpoint.configBindsDefaultPort(0, both))
    }
}
