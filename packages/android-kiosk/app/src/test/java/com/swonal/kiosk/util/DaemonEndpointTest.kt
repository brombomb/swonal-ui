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
    private val nul = 0.toChar()
    private var environOutput = environDump("PATH=/system/bin${nul}HOME=/data")
    private var environExit = 0
    private val port = DaemonEndpoint.authoritativePort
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
                DaemonEndpoint.environCommand() -> FakeSu(environOutput, exitCode = environExit)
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

    private fun environDump(vararg environs: String): String = buildString {
        environs.forEachIndexed { i, env ->
            append("swonal-daemon-env:pid=${100 + i}\n").append(env).append(nul).append("\n").append("swonal-daemon-env:end\n")
        }
        append("swonal-daemon-env:done\n")
    }

    private fun accepted(yaml: String) = DaemonEndpoint.configBindsPort(0, configDump(yaml), port)

    @Test
    fun `the silence path is allowed on the default endpoint with the plain default config`() {
        assertTrue(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) })
        assertTrue(DaemonEndpoint.configCommand() in ran)
        assertTrue(DaemonEndpoint.environCommand() in ran)
    }

    @Test
    fun `the bundled config example is accepted`() {
        val example = java.io.File("../../tonal-daemon/config.example.yaml")
        assertTrue(example.isFile, example.absolutePath)
        assertTrue(DaemonEndpoint.configFileBindsPort(example.readLines(), port))
    }

    @Test
    fun `a top-level merge key, anchor, alias, tag or second document refuses`() {
        configOutput = configDump("base: &b\n  port: 9000\n<<: *b\ndaemon:\n  port: 8765\n")
        assertFalse(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) })
        for (yaml in listOf(
            "<<: {port: 9000}\ndaemon:\n  port: 8765\n",
            "daemon:\n  <<: *base\n  port: 8765\n",
            "daemon: &d\n  port: 8765\n",
            "daemon:\n  port: !!int 8765\n",
            "daemon:\n  port: 8765\n---\ndaemon:\n  port: 9000\n",
            "%YAML 1.1\ndaemon:\n  port: 8765\n",
            "daemon: {port: 8765}\n",
            "safety: {\n  x: 1 }\ndaemon:\n  port: 8765\n"
        )) {
            assertFalse(accepted(yaml), yaml)
        }
    }

    @Test
    fun `a non-loopback host refuses`() {
        configOutput = configDump("daemon:\n  host: 192.168.1.20\n  port: 8765\n")
        assertFalse(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) })
        for (host in listOf("127.0.0.1", "\"localhost\"", "'0.0.0.0'", "\"::\"")) {
            assertTrue(accepted("daemon:\n  host: $host\n  port: 8765\n"), host)
        }
        for (host in listOf("10.0.0.2", "\"\"", "127.0.0.1 extra", "[::]")) {
            assertFalse(accepted("daemon:\n  host: $host\n  port: 8765\n"), host)
        }
    }

    @Test
    fun `a DAEMON_PORT or supervisor override refuses, and the default or no daemon running passes`() {
        environOutput = environDump("PATH=/system/bin${nul}DAEMON_PORT=9000")
        assertFalse(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) })
        for (env in listOf("DAEMON_PORT=", "DAEMON_PORT=08765", "SWONAL_DAEMON_DIR=/data/other", "SWONAL_DAEMON_CMD=python3 -m src.main --port 9000")) {
            assertFalse(DaemonEndpoint.environAllowsPort(0, environDump("HOME=/data", env), port), env)
        }
        assertTrue(DaemonEndpoint.environAllowsPort(0, environDump("DAEMON_PORT=8765${nul}SWONAL_DAEMON_DIR=/data/swonal/packages/tonal-daemon"), port))
        assertTrue(DaemonEndpoint.environAllowsPort(0, environDump(), port), "no daemon running")
    }

    @Test
    fun `an environ that can't be read refuses`() {
        environOutput = "swonal-daemon-env:pid=100\n"
        environExit = 4
        assertFalse(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) })
        assertFalse(DaemonEndpoint.environAllowsPort(0, "swonal-daemon-env:pid=100\nDAEMON_PORT=8765\n", port), "cut short")
        assertFalse(DaemonEndpoint.environAllowsPort(5, "", port), "grep doesn't work")
        assertFalse(DaemonEndpoint.environAllowsPort(0, environDump(), port, timedOut = true))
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
    fun `a config the strict reading can't establish refuses the silence path`() {
        configOutput = "swonal-daemon-config:dir=/data/swonal/packages/tonal-daemon\n"
        assertFalse(runBlocking { DevicePower.swonalOwnsMotorNow(defaultUrl) }, "cut short")
        for (yaml in listOf(
            "daemon:\n  port: *p\n", "daemon:\n  port: \"8765\"\n", "daemon:\n  port: 87x\n", "daemon:\n  port: 010\n",
            "daemon:\n  port: 8_765\n", "daemon:\n  port: 9000\n", "daemon:\n  host: 0.0.0.0\n", "serial:\n  port: 8765\n",
            "daemon:\n  port: 8765\n  port: 9000\n", "daemon:\n  port: 8765\ndaemon:\n  port: 9000\n",
            "daemon:\n  nested:\n    port: 9000\n  port: 8765\n", "daemon:\n  note: |\n    x\n  port: 8765\n",
            "\"daemon\":\n  port: 9000\n", "daemon:\n\t port: 8765\n", "  daemon:\n    port: 9000\n"
        )) {
            assertFalse(accepted(yaml), yaml)
        }
        assertFalse(DaemonEndpoint.configBindsPort(0, configDump(null), port), "no config file")
        assertFalse(DaemonEndpoint.configBindsPort(0, "swonal-daemon-config:done\n", port), "no installed daemon")
        assertFalse(DaemonEndpoint.configBindsPort(2, configDump("daemon:\n  port: 8765\n"), port), "not root")
        assertFalse(DaemonEndpoint.configBindsPort(0, configDump("daemon:\n  port: 8765\n"), port, timedOut = true))
    }

    @Test
    fun `config files are read the way the daemon reads its port`() {
        // A serial port elsewhere doesn't count; comments and CRLF are fine.
        assertTrue(accepted("# deployed\r\ndaemon:\r\n  # bind\r\n  host: \"0.0.0.0\"\r\n  port: 8765  # default\r\nserial:\r\n  port: \"/dev/ttyACM0\"\r\n"))
        // Either file binding another port refuses (an unparseable config.yaml falls back to the example).
        assertFalse(DaemonEndpoint.configBindsPort(0, configDump("daemon:\n  port: 8765\n", "daemon:\n  port: 9000\n"), port))
        // A second install directory counts too.
        val both = configDump("daemon:\n  port: 8765\n").removeSuffix("swonal-daemon-config:done\n") +
            configDump("daemon:\n  port: 9100\n", dir = "/data/local/swonal-daemon")
        assertFalse(DaemonEndpoint.configBindsPort(0, both, port))
    }
}
