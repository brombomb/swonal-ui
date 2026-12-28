package com.swonal.kiosk.net

import com.swonal.kiosk.util.BoundedShell
import com.swonal.kiosk.util.BugReportSanitizer
import com.swonal.kiosk.util.RootShell
import com.swonal.kiosk.util.hasPosixSh
import com.swonal.kiosk.util.requireHostCapability
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class BugReportSenderTest {

    @Test
    fun `classifyRootCheck distinguishes granted, denied, timed out, and unavailable`() {
        val granted = RootShell.classifyRootCheck(RootShell.CommandResult(0, "0\n", ""))
        assertEquals(RootShell.RootAccessState.GRANTED, granted.state)
        assertTrue(granted.isGranted)
        assertEquals("Granted (uid=0)", granted.summaryLabel)

        val denied = RootShell.classifyRootCheck(RootShell.CommandResult(1, "", "Permission denied"))
        assertEquals(RootShell.RootAccessState.DENIED, denied.state)
        assertFalse(denied.isGranted)
        assertTrue(denied.summaryLabel.contains("Permission denied"))

        val nonZeroUid = RootShell.classifyRootCheck(RootShell.CommandResult(0, "10042", ""))
        assertEquals(RootShell.RootAccessState.DENIED, nonZeroUid.state)
        assertFalse(nonZeroUid.isGranted)

        val timedOut = RootShell.classifyRootCheck(null)
        assertEquals(RootShell.RootAccessState.TIMED_OUT, timedOut.state)
        assertTrue(timedOut.summaryLabel.contains("Timed out"))

        val unavailable = RootShell.classifyRootCheck(
            RootShell.CommandResult(RootShell.EXEC_FAILED, "", "Cannot run program \"su\"")
        )
        assertEquals(RootShell.RootAccessState.UNAVAILABLE, unavailable.state)
        assertTrue(unavailable.summaryLabel.contains("Unavailable"))
    }

    @Test
    fun `formatLastBootSummary combines outcome, daemon presence, and takeOver flag`() {
        assertEquals(
            "root_unavailable (daemon=unknown) · takeOver=true",
            BugReportSender.formatLastBootSummary("root_unavailable", "unknown", true)
        )
        assertEquals(
            "Not recorded · takeOver=false",
            BugReportSender.formatLastBootSummary(null, null, false)
        )
        assertEquals(
            "taken_over",
            BugReportSender.formatLastBootSummary("taken_over", null, null)
        )
    }

    @Test
    fun `buildEmbedPayloadJson includes root, last boot, daemon health, and attachment metadata`() {
        val ctx = BugReportContext(
            userNote = "Waiting for motor status",
            includeLogs = true,
            syncModeLabel = "Standalone (On-Device)",
            daemonConnected = false,
            daemonState = "UNKNOWN/STANDARD, weightOn=false",
            pendingSyncCount = 6,
            redactNames = listOf("Alice")
        )
        val jsonStr = BugReportSender.buildEmbedPayloadJson(
            versionDisplay = "v2.22.0 (code 22200)",
            deviceDisplay = "Tonal Trainer · Android 6.0 (API 23)",
            safeNote = "Waiting for motor status",
            ctx = ctx,
            rootStatusLabel = "Denied (Permission denied)",
            daemonHealthLabel = "ConnectException: Failed to connect to /127.0.0.1:8765",
            lastBootLabel = "root_unavailable (daemon=unknown) · takeOver=true",
            attachmentFileName = "swonal-bug-report-v2.22.0.txt",
            attachmentBytes = 4096
        )

        val root = Json.parseToJsonElement(jsonStr).jsonObject
        val embed = root["embeds"]!!.jsonArray.first().jsonObject
        val fields = embed["fields"]!!.jsonArray.associate {
            val obj = it.jsonObject
            obj["name"]!!.jsonPrimitive.content to obj["value"]!!.jsonPrimitive.content
        }

        assertEquals("Denied (Permission denied)", fields["Root / Magisk"])
        assertEquals("root_unavailable (daemon=unknown) · takeOver=true", fields["Last Boot"])
        assertTrue(fields["Daemon"]!!.contains("Disconnected"))
        assertTrue(fields["Daemon"]!!.contains("127.0.0.1:8765"))
        assertTrue(fields["Diagnostic Logs"]!!.contains("swonal-bug-report-v2.22.0.txt"))
        assertTrue(fields["Diagnostic Logs"]!!.contains("4.0 KB"))

        val attachments = root["attachments"]!!.jsonArray
        assertEquals(1, attachments.size)
        assertEquals("swonal-bug-report-v2.22.0.txt", attachments.first().jsonObject["filename"]!!.jsonPrimitive.content)
    }

    @Test
    fun `buildEmbedPayloadJson omits attachments array when logs unchecked`() {
        val ctx = BugReportContext(
            userNote = "No logs",
            includeLogs = false,
            syncModeLabel = "Standalone (On-Device)",
            daemonConnected = true,
            daemonState = "CUSTOM/STANDARD, weightOn=false",
            pendingSyncCount = 0,
            redactNames = emptyList()
        )
        val jsonStr = BugReportSender.buildEmbedPayloadJson(
            versionDisplay = "v2.22.0 (code 22200)",
            deviceDisplay = "Tonal Trainer · Android 6.0 (API 23)",
            safeNote = "No logs",
            ctx = ctx,
            rootStatusLabel = "Granted (uid=0)",
            daemonHealthLabel = "HTTP 200 OK",
            lastBootLabel = "taken_over (daemon=installed) · takeOver=true",
            attachmentFileName = null,
            attachmentBytes = 0
        )

        val root = Json.parseToJsonElement(jsonStr).jsonObject
        assertNull(root["attachments"])
        val embed = root["embeds"]!!.jsonArray.first().jsonObject
        val fields = embed["fields"]!!.jsonArray.associate {
            val obj = it.jsonObject
            obj["name"]!!.jsonPrimitive.content to obj["value"]!!.jsonPrimitive.content
        }
        assertEquals("Not attached (unchecked)", fields["Diagnostic Logs"])
    }

    @Test
    fun `collectDiagnosticsText preserves loopback and system snapshot while sanitizer scrubs PII`() {
        val ctx = BugReportContext(
            userNote = "Daemon disconnected",
            includeLogs = true,
            syncModeLabel = "Standalone (On-Device)",
            daemonConnected = false,
            daemonState = "UNKNOWN/STANDARD, weightOn=false",
            pendingSyncCount = 6,
            redactNames = listOf("Jordan")
        )
        val snapshot = BugReportDiagnosticsSnapshot(
            rootStatusLabel = "Granted (uid=0)",
            daemonHealthLabel = "ConnectException: /127.0.0.1:8765",
            lastBootLabel = "taken_over (daemon=installed) · takeOver=true",
            rootSystemSnapshot = "uid=0\nmarker=present:/data/adb/service.d/98-swonal-daemon.sh\nmcb_service=disabled",
            daemonLogTail = "ERROR failed to bind 192.168.1.50 for Jordan (jordan@example.com) token=supersecret123"
        )
        val raw = BugReportSender.collectDiagnosticsText(
            versionDisplay = "v2.22.0 (code 22200)",
            deviceDisplay = "Tonal Trainer · Android 6.0 (API 23)",
            ctx = ctx,
            snapshot = snapshot,
            logcatTail = "I/BootReceiver: Boot plan completed"
        )
        val sanitized = BugReportSanitizer.sanitize(raw, redactNames = ctx.redactNames)

        assertTrue(sanitized.contains("Root / Magisk: Granted (uid=0)"))
        assertTrue(sanitized.contains("127.0.0.1:8765"))
        assertTrue(sanitized.contains("marker=present:/data/adb/service.d/98-swonal-daemon.sh"))
        assertTrue(sanitized.contains("I/BootReceiver: Boot plan completed"))
        assertFalse(sanitized.contains("192.168.1.50"))
        assertFalse(sanitized.contains("Jordan"))
        assertFalse(sanitized.contains("jordan@example.com"))
        assertFalse(sanitized.contains("supersecret123"))
    }

    @Test
    fun `oversized logcat and daemon log never truncate diagnostic header or system snapshot`() {
        val ctx = BugReportContext(
            userNote = "Stock mode issue",
            includeLogs = true,
            syncModeLabel = "Standalone (On-Device)",
            daemonConnected = true,
            daemonState = "IDLE_WEIGHT_OFF",
            pendingSyncCount = 0,
            redactNames = emptyList()
        )
        val snapshot = BugReportDiagnosticsSnapshot(
            rootStatusLabel = "Granted (uid=0)",
            daemonHealthLabel = "HTTP 200 OK (state=IDLE_WEIGHT_OFF, mode=CUSTOM, weight=false)",
            lastBootLabel = "taken_over (daemon=installed) · takeOver=true",
            rootSystemSnapshot = "uid=0\nadbd_script=clean\nmcb_service=disabled",
            daemonLogTail = (1..800).joinToString("\n") { "2026-12-27 21:00:00 [INFO] daemon line $it " + "x".repeat(60) }
        )
        val hugeLogcat = (1..800).joinToString("\n") { "12-27 21:34:51.002 I/SwonalRepo( 2020): logcat line $it " + "y".repeat(60) }
        val raw = BugReportSender.collectDiagnosticsText(
            versionDisplay = "v2.55.0 (code 25500)",
            deviceDisplay = "Tonal Trainer · Android 6.0 (API 23)",
            ctx = ctx,
            snapshot = snapshot,
            logcatTail = hugeLogcat
        )
        val sanitized = BugReportSanitizer.sanitize(raw, maxChars = 55_000)

        assertTrue(sanitized.startsWith("=== Swonal Diagnostic Report ==="), sanitized.take(120))
        assertTrue(sanitized.contains("adbd_script=clean"))
        assertTrue(sanitized.contains("logcat line 800"))
        assertTrue(sanitized.contains("daemon line 800"))
        assertTrue(sanitized.length <= 55_000)
    }

    @Test
    fun `filterLogcatNoise removes MediaTek SurfaceView and CDS socket spam while keeping app logs`() {
        val noisy = """
            12-27 21:34:51.002 I/SurfaceView( 2020): updateWindow -- OnPreDrawListener, mHaveFrame = false
            12-27 21:34:51.010 I/System.out( 2020): [CDS][DNS] getAllByNameImpl netId = 0
            12-27 21:34:51.011 I/System.out( 2020): [socket][38] connection /127.0.0.1:8765
            12-27 21:34:51.012 D/AudioTrack( 2020): start(): 0x7f808d4b80
            12-27 21:34:51.015 W/SwonalRepo( 2020): Stock mode handoff refused
            12-27 21:34:51.020 E/AndroidRuntime( 2020): FATAL EXCEPTION: main
        """.trimIndent()

        val filtered = BugReportSender.filterLogcatNoise(noisy)

        assertFalse(filtered.contains("SurfaceView"))
        assertFalse(filtered.contains("[CDS]"))
        assertFalse(filtered.contains("[socket]"))
        assertFalse(filtered.contains("AudioTrack"))
        assertTrue(filtered.contains("Stock mode handoff refused"))
        assertTrue(filtered.contains("FATAL EXCEPTION: main"))
    }

    @Test
    fun `summarizeHealthJson extracts state mode weight and firmware verification`() {
        val json = """{"status":"ok","state":"FAULT","mode":"CUSTOM","weight_enabled":false,"firmware_verified_by":"none","mock_mode":false}"""
        assertEquals(
            "state=FAULT, mode=CUSTOM, weight=false, fw=none",
            BugReportSender.summarizeHealthJson(json)
        )
    }

    @Test
    fun `oversized logcat scrubs PII at truncation boundary`() {
        val ctx = BugReportContext(
            userNote = "Truncation PII check",
            includeLogs = true,
            syncModeLabel = "Standalone (On-Device)",
            daemonConnected = true,
            daemonState = "IDLE_WEIGHT_OFF",
            pendingSyncCount = 0,
            redactNames = emptyList()
        )
        val snapshot = BugReportDiagnosticsSnapshot(
            rootStatusLabel = "Granted (uid=0)",
            daemonHealthLabel = "HTTP 200 OK",
            lastBootLabel = "taken_over",
            rootSystemSnapshot = "uid=0",
            daemonLogTail = "ok"
        )
        val prefix = "12-27 21:34:51.000 I/SpotifyAuth: user=secretuser@example.com\n"
        val filler = (1..700).joinToString("\n") { "12-27 21:34:51.002 I/SwonalRepo( 2020): line $it " + "z".repeat(60) }
        val raw = BugReportSender.collectDiagnosticsText(
            versionDisplay = "v2.55.0 (code 25500)",
            deviceDisplay = "Tonal Trainer · Android 6.0 (API 23)",
            ctx = ctx,
            snapshot = snapshot,
            logcatTail = prefix + filler
        )
        val sanitized = BugReportSanitizer.sanitize(raw, maxChars = 55_000)

        assertFalse(sanitized.contains("secretuser@example.com"))
    }

    @Test
    fun `daemon log tail reads the rotated backup before the new log`(@TempDir dir: File) {
        val log = File(dir, "daemon.log").apply { writeText("new 1\nnew 2\nnew 3\n") }
        val backup = File(dir, "daemon.log.1").apply {
            writeText((1..200).joinToString("\n", postfix = "\n") { "old $it" })
        }

        val tail = readTail(log, backup)!!.lines()

        assertEquals(BugReportSender.DAEMON_LOG_TAIL_LINES, tail.size)
        assertEquals("old 84", tail.first())
        assertEquals(listOf("old 200", "new 1", "new 2", "new 3"), tail.takeLast(4))
    }

    @Test
    fun `daemon log tail without a backup is just the log`(@TempDir dir: File) {
        val log = File(dir, "daemon.log").apply { writeText("line 1\nline 2\n") }

        assertEquals("line 1\nline 2", readTail(log, File(dir, "daemon.log.1")))
    }

    @Test
    fun `daemon log tail leaves the backup out when the log alone fills it`(@TempDir dir: File) {
        val log = File(dir, "daemon.log").apply {
            writeText((1..150).joinToString("\n", postfix = "\n") { "new $it" })
        }
        val backup = File(dir, "daemon.log.1").apply { writeText("old\n") }

        val tail = readTail(log, backup)!!.lines()

        assertEquals((31..150).map { "new $it" }, tail)
    }

    @Test
    fun `daemon log tail falls back to the backup when the log is missing and is null with neither`(
        @TempDir dir: File
    ) {
        val log = File(dir, "daemon.log")
        val backup = File(dir, "daemon.log.1")
        assertNull(readTail(log, backup))

        backup.writeText("old 1\nold 2\n")
        assertEquals("old 1\nold 2", readTail(log, backup))
    }

    @Test
    fun `daemon log tail from the backup is still scrubbed`(@TempDir dir: File) {
        val log = File(dir, "daemon.log").apply { writeText("new 1\n") }
        val backup = File(dir, "daemon.log.1").apply {
            writeText("ERROR lifter Jordan jordan@example.com from 192.168.1.50\n")
        }
        val snapshot = BugReportDiagnosticsSnapshot(
            rootStatusLabel = "Granted (uid=0)",
            daemonHealthLabel = "HTTP 200 OK",
            lastBootLabel = "taken_over",
            rootSystemSnapshot = "uid=0",
            daemonLogTail = readTail(log, backup)!!
        )
        val raw = BugReportSender.collectDiagnosticsText(
            versionDisplay = "v2.31.0",
            deviceDisplay = "Tonal",
            ctx = BugReportContext(
                userNote = "",
                includeLogs = true,
                syncModeLabel = "Standalone (On-Device)",
                daemonConnected = true,
                daemonState = "IDLE_WEIGHT_OFF",
                pendingSyncCount = 0,
                redactNames = listOf("Jordan")
            ),
            snapshot = snapshot,
            logcatTail = ""
        )
        val sanitized = BugReportSanitizer.sanitize(raw, redactNames = listOf("Jordan"))

        assertTrue(raw.contains("ERROR lifter "), "the backup's lines are in the report")
        assertFalse(raw.contains("Jordan"), "raw report is already scrubbed before capping")
        assertTrue(sanitized.contains("new 1"))
        assertFalse(sanitized.contains("Jordan"))
        assertFalse(sanitized.contains("jordan@example.com"))
        assertFalse(sanitized.contains("192.168.1.50"))
    }

    private fun readTail(log: File, backup: File): String? =
        BugReportSender.readRotatedLogTail(log, backup, File(backup.path + ".prev"), source = JvmLogSource)

    private fun lines(prefix: String, count: Int) = (1..count).joinToString("\n", postfix = "\n") { "$prefix $it" }

    @Test
    fun `daemon log tail after a rotation stopped at the link reads the set-aside backup, not the log twice`(
        @TempDir dir: File
    ) {
        // A daemon killed between linking daemon.log as daemon.log.1 and renaming the new file over it: both names
        // are one file, and the real previous backup is daemon.log.1.prev.
        val log = File(dir, "daemon.log").apply { writeText(lines("cur", 3)) }
        val backup = File(dir, "daemon.log.1")
        Files.createLink(backup.toPath(), log.toPath())
        File(dir, "daemon.log.1.prev").writeText(lines("prev", 5))

        assertEquals((1..5).map { "prev $it" } + (1..3).map { "cur $it" }, readTail(log, backup)!!.lines())
    }

    @Test
    fun `daemon log tail with only a leftover link reads the log once`(@TempDir dir: File) {
        val log = File(dir, "daemon.log").apply { writeText(lines("cur", 3)) }
        val backup = File(dir, "daemon.log.1")
        Files.createLink(backup.toPath(), log.toPath())

        assertEquals((1..3).map { "cur $it" }, readTail(log, backup)!!.lines())
    }

    @Test
    fun `daemon log tail with the backup set aside and not yet linked reads the set-aside one`(@TempDir dir: File) {
        val log = File(dir, "daemon.log").apply { writeText(lines("cur", 2)) }
        File(dir, "daemon.log.1.prev").writeText(lines("prev", 2))

        assertEquals(
            listOf("prev 1", "prev 2", "cur 1", "cur 2"),
            readTail(log, File(dir, "daemon.log.1"))!!.lines()
        )
    }

    @Test
    fun `daemon log tail of a normal pair reads daemon log 1 even next to a kept older backup`(@TempDir dir: File) {
        // A rotation whose dup2 failed: daemon.log.1 is the file still being written, daemon.log.1.prev older still.
        val log = File(dir, "daemon.log").apply { writeText(lines("cur", 2)) }
        val backup = File(dir, "daemon.log.1").apply { writeText(lines("old", 2)) }
        File(dir, "daemon.log.1.prev").writeText(lines("prev", 2))

        assertEquals(listOf("old 1", "old 2", "cur 1", "cur 2"), readTail(log, backup)!!.lines())
    }

    @Test
    fun `daemon log tail from a link and a set-aside backup reads each file once`() {
        val dir = FakeLogDir()
        val current = dir.file("daemon.log", "cur", 3)
        dir.names["daemon.log.1"] = current
        dir.file("daemon.log.1.prev", "prev", 2)

        assertEquals(listOf("prev 1", "prev 2", "cur 1", "cur 2", "cur 3"), dir.read()!!.lines())
    }

    @Test
    fun `a rotation finishing before the backup is opened repeats no line and keeps the new log`() {
        // The review's case: daemon.log read, then the old daemon.log becomes daemon.log.1 before that is opened.
        val dir = FakeLogDir()
        dir.file("daemon.log", "cur", 3)
        dir.file("daemon.log.1", "old", 2)
        dir.beforeOpen = { name -> if (name == "daemon.log.1" && dir.rotations == 0) dir.rotate() }

        val tail = dir.read()!!.lines()

        assertEquals(listOf("cur 1", "cur 2", "cur 3", "new 1"), tail)
        assertEquals(tail.size, tail.toSet().size)
    }

    @Test
    fun `a rotation finishing after both files are read is caught and read again`() {
        val dir = FakeLogDir()
        dir.file("daemon.log", "cur", 3)
        dir.file("daemon.log.1", "old", 2)
        dir.afterOpen = { name -> if (name == "daemon.log.1" && dir.rotations == 0) dir.rotate() }

        // Without the re-check this would be old 1, old 2, cur 1..3: no new 1.
        assertEquals(listOf("cur 1", "cur 2", "cur 3", "new 1"), dir.read()!!.lines())
    }

    @Test
    fun `a log rotated during every try gives the current log alone, marked`() {
        val dir = FakeLogDir()
        dir.file("daemon.log", "cur", 3)
        dir.file("daemon.log.1", "old", 2)
        dir.afterOpen = { name -> if (name == "daemon.log.1") dir.rotate() }

        assertEquals(
            listOf(BugReportSender.DAEMON_LOG_ROTATED_MARKER, "new ${BugReportSender.DAEMON_LOG_READ_ATTEMPTS}"),
            dir.read()!!.lines()
        )
        assertEquals(BugReportSender.DAEMON_LOG_READ_ATTEMPTS, dir.rotations)
    }

        @Test
    fun `root fallback command picks the same files and reads again after a rotation`(@TempDir dir: File) {
        requireHostCapability(hasPosixSh() && File("/proc/self/fd").isDirectory, "needs a POSIX sh and /proc")
        val log = File(dir, "daemon.log")
        val backup = File(dir, "daemon.log.1")
        val previous = File(dir, "daemon.log.1.prev")
        // A tail that, reading the older log, first finishes a rotation: once, or every time with ALWAYS set.
        val fakes = File(dir, "fakes").apply { mkdirs() }
        File(fakes, "tail").apply {
            writeText(
                "#!/bin/sh\nfor last in \"\$@\"; do :; done\n" +
                    "case \$last in */fd/4) if [ -n \"\$ALWAYS\" ] || mkdir '${dir.path}/rotated' 2>/dev/null; then " +
                    "mv '${log.path}' '${backup.path}'; echo new > '${log.path}'; fi ;; esac\n" +
                    "PATH=\"\$REAL_PATH\" exec tail \"\$@\"\n"
            )
            setExecutable(true)
        }
        val realPath = System.getenv("PATH")
        fun run(vararg env: String) = BoundedShell.run(
            arrayOf("env", *env, "sh", "-c", BugReportSender.daemonLogTailCommand(log.path, 4)),
            10_000
        ).stdout.trim().lines()
        fun rotating(vararg env: String) = run("PATH=${fakes.path}:$realPath", "REAL_PATH=$realPath", *env)

        assertEquals(listOf("(daemon.log not found)"), run())

        log.writeText(lines("cur", 3))
        assertEquals((1..3).map { "cur $it" }, run(), "no backup")

        backup.writeText(lines("old", 3))
        assertEquals(listOf("old 3", "cur 1", "cur 2", "cur 3"), run(), "normal pair")

        backup.delete()
        Files.createLink(backup.toPath(), log.toPath())
        assertEquals((1..3).map { "cur $it" }, run(), "a leftover link is not read twice")

        previous.writeText(lines("prev", 3))
        assertEquals(listOf("prev 3", "cur 1", "cur 2", "cur 3"), run(), "the set-aside backup instead")

        previous.delete()
        backup.delete()
        backup.writeText(lines("old", 3))
        assertEquals(listOf("cur 1", "cur 2", "cur 3", "new"), rotating(), "read again after a rotation")
        assertEquals(listOf("cur 1", "cur 2", "cur 3", "new"), run(), "and the files are as the rotation left them")

        assertEquals(
            listOf(BugReportSender.DAEMON_LOG_ROTATED_MARKER, "new"),
            rotating("ALWAYS=1"),
            "rotated during every try"
        )
    }

    /** Real files on the JVM, where android.system.Os isn't available and Windows gives no inode: identities are
     * equal when [Files.isSameFile] says their names are one file, enough for files nothing renames mid-test. */
    private object JvmLogSource : BugReportSender.LogSource {
        private class SameFileKey(val path: Path) {
            override fun equals(other: Any?) =
                other is SameFileKey && runCatching { Files.isSameFile(path, other.path) }.getOrDefault(false)

            override fun hashCode() = 0
        }

        override fun open(file: File): BugReportSender.OpenLog? {
            if (!file.isFile) return null
            val reader = runCatching { file.bufferedReader() }.getOrNull() ?: return null
            return object : BugReportSender.OpenLog {
                override val identity: Any = SameFileKey(file.toPath())
                override fun lastLines(limit: Int) = reader.lineSequence().toList().takeLast(limit)
                override fun close() = reader.close()
            }
        }

        override fun identityOf(file: File): Any? = if (file.exists()) SameFileKey(file.toPath()) else null
    }

    /** A log directory in memory: names point at files, and an opened file stays that file after a rename. */
    private class FakeLogDir {
        class Inode(val lines: List<String>)

        val names = mutableMapOf<String, Inode>()
        var beforeOpen: (String) -> Unit = {}
        var afterOpen: (String) -> Unit = {}
        var rotations = 0

        fun file(name: String, prefix: String, count: Int) =
            Inode((1..count).map { "$prefix $it" }).also { names[name] = it }

        /** What the daemon's rotation leaves once it completes: the old log as daemon.log.1, a new daemon.log. */
        fun rotate() {
            rotations++
            names["daemon.log.1"] = names.getValue("daemon.log")
            names["daemon.log"] = Inode(listOf("new $rotations"))
        }

        private val source = object : BugReportSender.LogSource {
            override fun open(file: File): BugReportSender.OpenLog? {
                beforeOpen(file.name)
                val inode = names[file.name] ?: return null
                afterOpen(file.name)
                return object : BugReportSender.OpenLog {
                    override val identity: Any = inode
                    override fun lastLines(limit: Int) = inode.lines.takeLast(limit)
                    override fun close() = Unit
                }
            }

            override fun identityOf(file: File): Any? = names[file.name]
        }

        fun read() = BugReportSender.readRotatedLogTail(
            File("daemon.log"),
            File("daemon.log.1"),
            File("daemon.log.1.prev"),
            source = source
        )
    }

}
