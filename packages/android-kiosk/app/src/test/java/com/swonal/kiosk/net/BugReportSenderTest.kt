package com.swonal.kiosk.net

import com.swonal.kiosk.util.BugReportSanitizer
import com.swonal.kiosk.util.RootShell
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import com.swonal.kiosk.util.BoundedShell
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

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

        assertTrue(raw.contains("ERROR lifter Jordan"), "the backup's lines are in the report")
        assertTrue(sanitized.contains("new 1"))
        assertFalse(sanitized.contains("Jordan"))
        assertFalse(sanitized.contains("jordan@example.com"))
        assertFalse(sanitized.contains("192.168.1.50"))
    }

    // android.system.Os isn't available to JVM unit tests; the device check compares st_dev and st_ino the same way.
    private val jvmSameFile: (File, File) -> Boolean = { a, b -> Files.isSameFile(a.toPath(), b.toPath()) }

    private fun readTail(log: File, backup: File): String? =
        BugReportSender.readRotatedLogTail(log, backup, File(backup.path + ".prev"), sameFile = jvmSameFile)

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
    fun `root fallback command picks the same files`(@TempDir dir: File) {
        assumeTrue(File("/bin/sh").canExecute(), "needs a POSIX sh")
        val log = File(dir, "daemon.log")
        val backup = File(dir, "daemon.log.1")
        val previous = File(dir, "daemon.log.1.prev")
        fun run() = BoundedShell.run(
            arrayOf("sh", "-c", BugReportSender.daemonLogTailCommand(log.path, 4)),
            10_000
        ).stdout.trim().lines()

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
    }
}
