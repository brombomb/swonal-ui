package com.swonal.kiosk.receiver

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import com.swonal.kiosk.util.BoundedShell
import com.swonal.kiosk.util.hasPosixSh
import com.swonal.kiosk.util.requireHostCapability
import java.io.File

class DaemonDeployerTest {
    private val hash = "a".repeat(64)
    private val stage = "/data/data/com.swonal.kiosk/files/daemon-stage"

    /**
     * A Tonal's file system under a temporary [root], for running the real deploy command in host `sh`:
     * stand-ins for `id` (root) and `chown` on PATH, a Termux python3 that can or can't import the
     * daemon's dependencies, and a staged bundle whose start-daemon.sh only records that it ran.
     * Skipped where there is no POSIX `sh` or temp paths aren't POSIX paths (Windows); CI runs it on Linux.
     */
    private class FakeTonal(val root: File) {
        val bin = File(root, "fakebin")
        val stage = File(root, "stage")
        val daemonDir = File(root, "data/swonal/packages/tonal-daemon")
        val bootScript = File(root, DaemonDeployer.BOOT_SCRIPT.removePrefix("/"))
        val marker = File(root, DaemonDeployer.HASH_MARKER.removePrefix("/"))
        private val started = File(root, "started.log")

        init {
            requireHostCapability(hasPosixSh(), "needs a POSIX /bin/sh")
            // deployCommand accepts only POSIX absolute paths for the stage dir and root.
            requireHostCapability(root.absolutePath.startsWith("/"), "needs POSIX temp paths")
            script(File(bin, "id"), "echo 0")
            script(File(bin, "chown"), "exit 0")
            python(importsOk = true)
            stageBundle("1")
        }

        fun script(file: File, body: String) {
            file.parentFile.mkdirs()
            file.writeText("#!/bin/sh\n$body\n")
            file.setExecutable(true)
        }

        fun python(importsOk: Boolean) =
            script(File(root, "data/data/com.termux/files/usr/bin/python3"), if (importsOk) "exit 0" else "exit 1")

        fun stageBundle(version: String, extraFile: String? = null) {
            stage.deleteRecursively()
            fun put(rel: String, text: String) = File(stage, rel).apply { parentFile.mkdirs(); writeText(text) }
            put("src/main.py", "# daemon $version\n")
            put("swolectl/__init__.py", "# swolectl $version\n")
            if (extraFile != null) put(extraFile, "# $version\n")
            put("pyproject.toml", "[project]\n")
            put("requirements-termux-py38.txt", "fastapi\n")
            put("supervise-daemon.sh", "#!/system/bin/sh\n")
            put("config.example.yaml", "server:\n  host: \"0.0.0.0\"\n  port: 8765\n")
            put("start-daemon.sh", "#!/system/bin/sh\n# boot script $version\necho started >> '${started.absolutePath}'\n")
        }

        fun deploy(takeOver: Boolean, bundleHash: String, path: String = bin.absolutePath): DaemonDeployer.Outcome {
            val cmd = DaemonDeployer.deployCommand(stage.absolutePath, bundleHash, takeOver, root.absolutePath)
            val result = BoundedShell.run(arrayOf("env", "PATH=$path:${System.getenv("PATH")}", "sh", "-c", cmd), 10_000)
            return DaemonDeployer.parseOutcome(result.exitCode, result.stdout, result.timedOut)
        }

        /** How many times start-daemon.sh ran (it is started in the background, so give it a moment). */
        fun starts(expected: Int): Int {
            val deadline = System.currentTimeMillis() + if (expected > 0) 3_000 else 500
            var n = 0
            while (System.currentTimeMillis() < deadline) {
                n = if (started.exists()) started.readLines().size else 0
                if (expected in 1..n) break
                Thread.sleep(50)
            }
            return n
        }
    }

    @Test
    fun commandChecksHashPythonAndDepsBeforeCopying() {
        val cmd = DaemonDeployer.deployCommand(stage, hash, takeOverMotor = false)
        val upToDate = cmd.indexOf("up-to-date")
        val noPython = cmd.indexOf("no-python")
        val deps = cmd.indexOf("missing-deps")
        val copy = cmd.indexOf("cp -R")
        assertTrue(upToDate in 0 until noPython)
        assertTrue(noPython < deps && deps < copy)
        assertFalse(cmd.contains("98-swonal-daemon.sh >/dev/null"))
        assertTrue(cmd.contains("127.0.0.1"))
        assertFalse(cmd.contains("pm disable"))
    }

    @Test
    fun restartOnlyWhenRequested() {
        assertTrue(DaemonDeployer.deployCommand(stage, hash, true).contains("nohup sh ${DaemonDeployer.BOOT_SCRIPT}"))
        assertFalse(DaemonDeployer.deployCommand(stage, hash, false).contains("nohup"))
    }

    @Test
    fun rejectsUnsafeInput() {
        for (bad in listOf("/tmp/x; rm -rf /", "/tmp/../x", "relative")) {
            assertThrows(IllegalArgumentException::class.java, { DaemonDeployer.deployCommand(bad, hash, false) }, "accepted $bad")
        }
        assertThrows(IllegalArgumentException::class.java) { DaemonDeployer.deployCommand(stage, "abc'; reboot", false) }
    }

    @Test
    fun parsesOutcomes() {
        fun p(code: Int, out: String, t: Boolean = false) = DaemonDeployer.parseOutcome(code, out, t)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, p(0, "swonal-daemon-deploy:deployed\n"))
        assertEquals(DaemonDeployer.Outcome.UP_TO_DATE, p(0, "swonal-daemon-deploy:up-to-date"))
        assertEquals(DaemonDeployer.Outcome.NO_PYTHON, p(0, "swonal-daemon-deploy:no-python"))
        assertEquals(DaemonDeployer.Outcome.MISSING_DEPENDENCIES, p(0, "swonal-daemon-deploy:missing-deps"))
        assertEquals(DaemonDeployer.Outcome.FOREIGN_INSTALL, p(0, "swonal-daemon-deploy:foreign-install"))
        assertEquals(DaemonDeployer.Outcome.BOOT_SCRIPT_INSTALLED, p(0, "swonal-daemon-deploy:boot-script-installed"))
        assertEquals(DaemonDeployer.Outcome.FAILED, p(1, "swonal-daemon-deploy:failed:copy"))
        assertEquals(DaemonDeployer.Outcome.FAILED, p(2, "swonal-daemon-deploy:not-root"))
        assertEquals(DaemonDeployer.Outcome.FAILED, p(0, "", true))
        assertEquals(DaemonDeployer.Outcome.FAILED, p(0, "garbage"))
    }

    @Test
    fun `take-over off deploys the code but never writes service d or starts the daemon`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))
        assertTrue(File(tonal.daemonDir, "src/main.py").isFile)
        assertFalse(tonal.bootScript.parentFile.exists(), "service.d written with take-over off")
        assertEquals(0, tonal.starts(expected = 0))
    }

    @Test
    fun `take-over on installs the boot script and starts the daemon from it`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = true, bundleHash = hash))
        assertEquals(File(tonal.stage, "start-daemon.sh").readText(), tonal.bootScript.readText())
        assertFalse(File(tonal.bootScript.path + ".new").exists())
        assertEquals(1, tonal.starts(expected = 1))
    }

    @Test
    fun `turning take-over on later installs the missing boot script for code that is already current`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))
        assertEquals(DaemonDeployer.Outcome.UP_TO_DATE, tonal.deploy(takeOver = false, bundleHash = hash))
        assertEquals(DaemonDeployer.Outcome.BOOT_SCRIPT_INSTALLED, tonal.deploy(takeOver = true, bundleHash = hash))
        assertTrue(tonal.bootScript.isFile)
        assertEquals(1, tonal.starts(expected = 1))
        // Nothing changed: Magisk already ran the boot script at this boot, so no second start.
        assertEquals(DaemonDeployer.Outcome.UP_TO_DATE, tonal.deploy(takeOver = true, bundleHash = hash))
        assertEquals(1, tonal.starts(expected = 2))
    }

    @Test
    fun `a different boot script is replaced only while take-over is on`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = true, bundleHash = hash))
        tonal.bootScript.writeText("#!/system/bin/sh\n# edited by hand\n")
        assertEquals(DaemonDeployer.Outcome.UP_TO_DATE, tonal.deploy(takeOver = false, bundleHash = hash))
        assertEquals("#!/system/bin/sh\n# edited by hand\n", tonal.bootScript.readText())
        assertEquals(DaemonDeployer.Outcome.BOOT_SCRIPT_INSTALLED, tonal.deploy(takeOver = true, bundleHash = hash))
        assertEquals(File(tonal.stage, "start-daemon.sh").readText(), tonal.bootScript.readText())
    }

    @Test
    fun `no boot script or code without the daemon's python dependencies`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        tonal.python(importsOk = false)
        assertEquals(DaemonDeployer.Outcome.MISSING_DEPENDENCIES, tonal.deploy(takeOver = true, bundleHash = hash))
        assertFalse(tonal.bootScript.exists())
        assertFalse(tonal.daemonDir.exists())
        assertEquals(0, tonal.starts(expected = 0))
    }

    @Test
    fun `a config write that fails records nothing and the next boot tries again`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        // sed that runs out of space part-way: some output, then an error
        val brokenSed = File(dir, "brokensed")
        tonal.script(File(brokenSed, "sed"), "printf 'server:\\n  ho'; exit 4")
        val outcome = tonal.deploy(takeOver = false, bundleHash = hash, path = "${brokenSed.absolutePath}:${tonal.bin.absolutePath}")
        assertEquals(DaemonDeployer.Outcome.FAILED, outcome)
        assertFalse(File(tonal.daemonDir, "config.yaml").exists(), "partial config left in place")
        assertFalse(File(tonal.daemonDir, "config.yaml.tmp").exists())
        assertFalse(tonal.marker.isFile && tonal.marker.readText().trim() == hash, "hash recorded after a failed deploy")

        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))
        assertEquals("server:\n  host: \"127.0.0.1\"\n  port: 8765\n", File(tonal.daemonDir, "config.yaml").readText())
    }

    @Test
    fun `a config the user already has is never overwritten`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))
        File(tonal.daemonDir, "config.yaml").writeText("server:\n  host: \"0.0.0.0\"\n# mine\n")
        tonal.stageBundle("2")
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = "b".repeat(64)))
        assertEquals("# daemon 2\n", File(tonal.daemonDir, "src/main.py").readText())
        assertEquals("server:\n  host: \"0.0.0.0\"\n# mine\n", File(tonal.daemonDir, "config.yaml").readText())
    }

    @Test
    fun `a daemon install this path didn't write is never touched`(@TempDir dir: File) {
        // install-device.sh, the RUNBOOK and the OTA daemon sync write no hash marker
        for ((i, installMarker) in BootPlanner.DAEMON_INSTALL_MARKERS.withIndex()) {
            val tonal = FakeTonal(File(dir, "t$i"))
            val existing = File(tonal.root, installMarker.removePrefix("/"))
            existing.parentFile.mkdirs()
            existing.writeText("# installed by hand\n")
            assertEquals(DaemonDeployer.Outcome.FOREIGN_INSTALL, tonal.deploy(takeOver = true, bundleHash = hash), installMarker)
            assertEquals("# installed by hand\n", existing.readText())
            assertFalse(tonal.marker.exists(), installMarker)
            if (existing != tonal.bootScript) assertFalse(tonal.bootScript.exists(), installMarker)
            if (existing != File(tonal.daemonDir, "src/main.py")) assertFalse(tonal.daemonDir.exists(), installMarker)
            assertEquals(0, tonal.starts(expected = 0), installMarker)
        }
    }

    @Test
    fun `force deploy upgrades a foreign install while preserving config`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        val existingMain = File(tonal.daemonDir, "src/main.py")
        existingMain.parentFile.mkdirs()
        existingMain.writeText("# installed by install-device.sh\n")
        File(tonal.daemonDir, "config.yaml").writeText("server:\n  host: \"127.0.0.1\"\n# keep-me\n")
        val cmd = DaemonDeployer.deployCommand(
            tonal.stage.absolutePath,
            hash,
            takeOverMotor = false,
            root = tonal.root.absolutePath,
            force = true
        )
        val proc = ProcessBuilder("/bin/sh", "-c", cmd).apply {
            environment()["PATH"] = "${tonal.bin.absolutePath}:/usr/bin:/bin"
        }.start()
        val stdout = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, DaemonDeployer.parseOutcome(exitCode, stdout))
        assertEquals("# daemon 1\n", File(tonal.daemonDir, "src/main.py").readText())
        assertEquals("server:\n  host: \"127.0.0.1\"\n# keep-me\n", File(tonal.daemonDir, "config.yaml").readText())
    }

    @Test
    fun `an install this path wrote is replaced whole when the bundle changes`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        tonal.stageBundle("1", extraFile = "src/dropped_module.py")
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))
        assertTrue(File(tonal.daemonDir, "src/dropped_module.py").isFile)

        val hash2 = "b".repeat(64)
        tonal.stageBundle("2")
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash2))
        assertEquals("# daemon 2\n", File(tonal.daemonDir, "src/main.py").readText())
        assertFalse(File(tonal.daemonDir, "src/dropped_module.py").exists(), "file the new bundle dropped is still there")
        assertEquals(hash2, tonal.marker.readText().trim())
        assertFalse(File(tonal.daemonDir.path + ".new").exists())
        assertEquals(DaemonDeployer.Outcome.UP_TO_DATE, tonal.deploy(takeOver = false, bundleHash = hash2))

        // Its own install with src/main.py gone (deleted by hand) is deployed again.
        File(tonal.daemonDir, "src/main.py").delete()
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash2))
        assertTrue(File(tonal.daemonDir, "src/main.py").isFile)
    }

    @Test
    fun `a copy cut short is never seen by the boot probe and the next boot tries again`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        // cp that fails on swolectl, after src/main.py has been copied
        val brokenCp = File(dir, "brokencp")
        tonal.script(File(brokenCp, "cp"), "case \"\$*\" in *swolectl*) exit 1 ;; esac; exec /bin/cp \"\$@\"")
        val broken = "${brokenCp.absolutePath}:${tonal.bin.absolutePath}"

        // First install: nothing the probe would take for an installed daemon.
        assertEquals(DaemonDeployer.Outcome.FAILED, tonal.deploy(takeOver = true, bundleHash = hash, path = broken))
        assertFalse(File(tonal.daemonDir, "src/main.py").exists(), "partial install visible to the boot probe")
        assertFalse(tonal.bootScript.exists())
        assertFalse(File(tonal.daemonDir.path + ".new").exists())
        assertEquals(0, tonal.starts(expected = 0))
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))

        // Update: the old install stays as it was.
        tonal.stageBundle("2")
        val hash2 = "b".repeat(64)
        assertEquals(DaemonDeployer.Outcome.FAILED, tonal.deploy(takeOver = false, bundleHash = hash2, path = broken))
        assertEquals("# daemon 1\n", File(tonal.daemonDir, "src/main.py").readText())
        assertTrue(File(tonal.daemonDir, "swolectl/__init__.py").isFile)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash2))
        assertEquals("# daemon 2\n", File(tonal.daemonDir, "src/main.py").readText())
    }

    /** The state a deploy cut off between its two renames leaves: marker "pending", old tree only in .bak. */
    private fun interruptSwap(tonal: FakeTonal) {
        tonal.marker.writeText("pending\n")
        assertTrue(tonal.daemonDir.renameTo(File(tonal.daemonDir.path + ".bak")))
        assertFalse(tonal.daemonDir.exists())
    }

    @Test
    fun `a swap cut off between its renames is recovered and the lifter's config kept`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))
        val mine = "server:\n  host: \"0.0.0.0\"\n# mine\n"
        File(tonal.daemonDir, "config.yaml").writeText(mine)
        interruptSwap(tonal)

        tonal.stageBundle("2")
        val hash2 = "b".repeat(64)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash2))
        assertEquals("# daemon 2\n", File(tonal.daemonDir, "src/main.py").readText())
        assertEquals(mine, File(tonal.daemonDir, "config.yaml").readText(), "config replaced by the default")
        assertEquals(hash2, tonal.marker.readText().trim())
    }

    @Test
    fun `a tree deleted by hand after a finished deploy is redeployed, not replaced by the older backup`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))
        tonal.stageBundle("2")
        val hash2 = "b".repeat(64)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash2))
        assertTrue(File(tonal.daemonDir.path + ".bak").isDirectory, "precondition: a finished deploy keeps .bak")
        assertTrue(tonal.daemonDir.deleteRecursively())

        tonal.stageBundle("2")
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash2))
        assertEquals("# daemon 2\n", File(tonal.daemonDir, "src/main.py").readText())
    }

    @Test
    fun `a swap cut off is recovered even when this boot can't deploy`(@TempDir dir: File) {
        val tonal = FakeTonal(dir)
        assertEquals(DaemonDeployer.Outcome.DEPLOYED, tonal.deploy(takeOver = false, bundleHash = hash))
        val mine = "server:\n  port: 9000\n# mine\n"
        File(tonal.daemonDir, "config.yaml").writeText(mine)
        interruptSwap(tonal)

        tonal.python(importsOk = false)
        tonal.stageBundle("2")
        assertEquals(DaemonDeployer.Outcome.MISSING_DEPENDENCIES, tonal.deploy(takeOver = false, bundleHash = "b".repeat(64)))
        // The tree that was live is back where the boot script and the probe look for it.
        assertEquals("# daemon 1\n", File(tonal.daemonDir, "src/main.py").readText())
        assertEquals(mine, File(tonal.daemonDir, "config.yaml").readText())
        assertFalse(File(tonal.daemonDir.path + ".bak").exists())
    }
}
