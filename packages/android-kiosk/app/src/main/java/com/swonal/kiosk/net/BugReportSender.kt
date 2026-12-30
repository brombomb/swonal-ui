package com.swonal.kiosk.net

import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.swonal.kiosk.BuildConfig
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.util.BugReportSanitizer
import com.swonal.kiosk.util.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.TimeUnit

data class BugReportContext(
    val userNote: String,
    val includeLogs: Boolean,
    val syncModeLabel: String,
    val daemonConnected: Boolean,
    val daemonState: String,
    val pendingSyncCount: Int,
    val redactNames: List<String>,
    val localDaemonUrl: String = SwonalPreferences.DEFAULT_DAEMON_URL,
    val localDaemonConnected: Boolean = daemonConnected,
    val lastBootMotorOutcome: String? = null,
    val lastBootDaemonPresence: String? = null,
    val takeOverMotorOnBoot: Boolean? = null
)

internal data class BugReportDiagnosticsSnapshot(
    val rootStatusLabel: String,
    val daemonHealthLabel: String,
    val lastBootLabel: String,
    val rootSystemSnapshot: String,
    val daemonLogTail: String
)

/**
 * Collects PII-scrubbed diagnostic logs and posts a structured bug report embed + log attachment
 * to a configured Discord webhook. Uses [SwonalTlsConfig] for Android 6.0 (API 23) TLS 1.2 + modern CA trust.
 */
object BugReportSender {

    private const val ROOT_CHECK_TIMEOUT_MS = 3_000L
    private const val ROOT_DIAG_TIMEOUT_MS = 3_500L
    private const val DAEMON_LOG_PATH = "/data/swonal/daemon.log"
    // Where the daemon's log rotation keeps the previous log (tonal-daemon/src/log_rotation.py), and where a rotation
    // sets the one before it aside until it completes.
    private const val DAEMON_LOG_BACKUP_PATH = "$DAEMON_LOG_PATH.1"
    private const val DAEMON_LOG_PREVIOUS_PATH = "$DAEMON_LOG_PATH.1.prev"
    internal const val DAEMON_LOG_TAIL_LINES = 120
    internal const val LOGCAT_TAIL_LINES = 250
    internal const val DAEMON_LOG_READ_ATTEMPTS = 3
    internal const val DAEMON_LOG_ROTATED_MARKER = "(daemon.log rotated while it was read; older lines left out)"
    private const val MAX_SNAPSHOT_CHARS = 8_000
    private const val MAX_LOGCAT_CHARS = 20_000
    private const val MAX_DAEMON_LOG_CHARS = 22_000
    private val NOISY_LOGCAT_LINE_REGEX = Regex(
        """(?:\b[VDI]/(?:SurfaceView|OpenGLRenderer|AudioSystem|AudioTrack|AudioTrackCenter|libc-netbsd|Posix)\s*\()|(?:\bI/System\.out\s*\(\s*\d+\):\s*\[(?:CDS|socket)\])"""
    )

    private val daemonProbeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun resolveWebhookUrl(prefs: SwonalPreferences): String {
        val override = prefs.bugReportWebhookUrl?.trim().orEmpty()
        if (override.isNotEmpty()) return override
        return BuildConfig.BUG_REPORT_WEBHOOK_URL.trim()
    }

    suspend fun sendReport(
        webhookUrl: String,
        ctx: BugReportContext,
        tlsConfig: SwonalTlsConfig?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanWebhook = webhookUrl.trim().removeSuffix("/github")
            if (!BugReportSanitizer.isValidDiscordWebhookUrl(cleanWebhook)) {
                throw IllegalArgumentException(
                    "Invalid Discord webhook URL (must start with https://discord.com/api/webhooks/)"
                )
            }

            val versionDisplay = "v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})"
            val deviceDisplay = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
            val safeNote = BugReportSanitizer.sanitize(
                ctx.userNote.trim().ifEmpty { "(No description provided)" },
                redactNames = ctx.redactNames,
                maxChars = 1500
            )

            val rootStatus = RootShell.checkRootAccess(timeoutMs = ROOT_CHECK_TIMEOUT_MS)
            val daemonHealth = probeLocalDaemonHealth(ctx.localDaemonUrl, ctx.redactNames)
            val lastBootLabel = formatLastBootSummary(
                outcome = ctx.lastBootMotorOutcome,
                daemonPresence = ctx.lastBootDaemonPresence,
                takeOverOnBoot = ctx.takeOverMotorOnBoot
            )

            val fileName = "swonal-bug-report-v${BuildConfig.VERSION_NAME.replace(Regex("[^A-Za-z0-9._-]"), "_")}.txt"
            val sanitizedLogs: String? = if (ctx.includeLogs) {
                val rootSystemSnapshot = if (rootStatus.isGranted) {
                    collectRootSystemSnapshot()
                } else {
                    "(skipped — root ${rootStatus.summaryLabel})"
                }
                val daemonLogTail = readDaemonLogTail(rootStatus)
                val snapshot = BugReportDiagnosticsSnapshot(
                    rootStatusLabel = rootStatus.summaryLabel,
                    daemonHealthLabel = daemonHealth,
                    lastBootLabel = lastBootLabel,
                    rootSystemSnapshot = rootSystemSnapshot,
                    daemonLogTail = daemonLogTail
                )
                val rawLogs = collectDiagnosticsText(
                    versionDisplay = versionDisplay,
                    deviceDisplay = deviceDisplay,
                    ctx = ctx,
                    snapshot = snapshot,
                    logcatTail = readLogcatTail()
                )
                BugReportSanitizer.sanitize(
                    rawLogs,
                    redactNames = ctx.redactNames,
                    maxChars = 55_000
                )
            } else {
                null
            }

            val payloadJson = buildEmbedPayloadJson(
                versionDisplay = versionDisplay,
                deviceDisplay = deviceDisplay,
                safeNote = safeNote,
                ctx = ctx,
                rootStatusLabel = BugReportSanitizer.sanitize(
                    rootStatus.summaryLabel,
                    redactNames = ctx.redactNames,
                    maxChars = 200
                ),
                daemonHealthLabel = daemonHealth,
                lastBootLabel = lastBootLabel,
                attachmentFileName = if (sanitizedLogs != null) fileName else null,
                attachmentBytes = sanitizedLogs?.toByteArray(Charsets.UTF_8)?.size ?: 0
            )

            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("payload_json", payloadJson)

            if (sanitizedLogs != null) {
                multipart.addFormDataPart(
                    "files[0]",
                    fileName,
                    sanitizedLogs.toRequestBody("text/plain; charset=utf-8".toMediaType())
                )
            }

            val client = OkHttpClient.Builder().apply {
                connectTimeout(10, TimeUnit.SECONDS)
                readTimeout(20, TimeUnit.SECONDS)
                writeTimeout(20, TimeUnit.SECONDS)
                if (tlsConfig != null) {
                    sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
                }
            }.build()

            val req = Request.Builder()
                .url(cleanWebhook)
                .header("User-Agent", "SwonalKiosk/${BuildConfig.VERSION_NAME}")
                .post(multipart.build())
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty().take(200)
                    throw IOException("Discord returned HTTP ${resp.code}: $body")
                }
            }
        }
    }

    internal fun formatLastBootSummary(
        outcome: String?,
        daemonPresence: String?,
        takeOverOnBoot: Boolean?
    ): String {
        val base = when {
            !outcome.isNullOrBlank() && !daemonPresence.isNullOrBlank() ->
                "$outcome (daemon=$daemonPresence)"
            !outcome.isNullOrBlank() -> outcome
            else -> "Not recorded"
        }
        return if (takeOverOnBoot != null) {
            "$base · takeOver=$takeOverOnBoot"
        } else {
            base
        }
    }

    internal fun buildEmbedPayloadJson(
        versionDisplay: String,
        deviceDisplay: String,
        safeNote: String,
        ctx: BugReportContext,
        rootStatusLabel: String,
        daemonHealthLabel: String,
        lastBootLabel: String,
        attachmentFileName: String?,
        attachmentBytes: Int
    ): String {
        val daemonFieldValue = if (ctx.daemonConnected) {
            "Connected (${ctx.daemonState}) · $daemonHealthLabel"
        } else {
            "Disconnected · $daemonHealthLabel"
        }.take(1000)

        val logsFieldValue = if (attachmentFileName != null) {
            val kb = attachmentBytes / 1024.0
            String.format(Locale.US, "Attached (`%s`, %.1f KB, anonymized)", attachmentFileName, kb)
        } else {
            "Not attached (unchecked)"
        }

        return buildJsonObject {
            put("username", "Swonal Bug Reports")
            put("embeds", buildJsonArray {
                add(buildJsonObject {
                    put("title", "Swonal Kiosk Bug Report — $versionDisplay")
                    put("description", safeNote)
                    put("color", 0xEF4444)
                    put("fields", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "App Version")
                            put("value", versionDisplay)
                            put("inline", true)
                        })
                        add(buildJsonObject {
                            put("name", "Sync Mode")
                            put("value", "${ctx.syncModeLabel} (${ctx.pendingSyncCount} pending)")
                            put("inline", true)
                        })
                        add(buildJsonObject {
                            put("name", "Daemon")
                            put("value", daemonFieldValue)
                            put("inline", true)
                        })
                        add(buildJsonObject {
                            put("name", "Root / Magisk")
                            put("value", rootStatusLabel.ifBlank { "Unknown" }.take(256))
                            put("inline", true)
                        })
                        add(buildJsonObject {
                            put("name", "Last Boot")
                            put("value", lastBootLabel.ifBlank { "Not recorded" }.take(256))
                            put("inline", true)
                        })
                        add(buildJsonObject {
                            put("name", "Diagnostic Logs")
                            put("value", logsFieldValue)
                            put("inline", true)
                        })
                        add(buildJsonObject {
                            put("name", "Device / OS")
                            put("value", deviceDisplay)
                            put("inline", false)
                        })
                    })
                })
            })
            if (attachmentFileName != null) {
                put("attachments", buildJsonArray {
                    add(buildJsonObject {
                        put("id", 0)
                        put("filename", attachmentFileName)
                        put("description", "Anonymized Swonal Kiosk diagnostic logs")
                    })
                })
            }
        }.toString()
    }

    internal fun collectDiagnosticsText(
        versionDisplay: String,
        deviceDisplay: String,
        ctx: BugReportContext,
        snapshot: BugReportDiagnosticsSnapshot,
        logcatTail: String
    ): String {
        fun capTail(text: String, maxChars: Int): String {
            if (text.length <= maxChars) return text
            // Drop any incomplete first retained line so truncation never separates a secret value
            // from the label BugReportSanitizer uses to redact it (e.g. Spotify user prefix).
            val sliced = text.takeLast(maxChars)
            val nl = sliced.indexOf('\n')
            val clean = if (nl in 0 until sliced.length - 1) sliced.substring(nl + 1) else sliced
            return "... [truncated ${text.length - clean.length} older chars] ...\n$clean"
        }

        fun scrubAndCap(text: String, maxChars: Int): String =
            capTail(BugReportSanitizer.sanitize(text, redactNames = ctx.redactNames, maxChars = Int.MAX_VALUE), maxChars)

        val sb = StringBuilder()
        sb.appendLine("=== Swonal Diagnostic Report ===")
        sb.appendLine("App Version: $versionDisplay")
        sb.appendLine("Device: $deviceDisplay")
        sb.appendLine("Sync Mode: ${ctx.syncModeLabel} (pending=${ctx.pendingSyncCount})")
        sb.appendLine(
            "Daemon: connected=${ctx.daemonConnected}, localConnected=${ctx.localDaemonConnected}, " +
                "state=${ctx.daemonState}"
        )
        sb.appendLine("Daemon /health: ${snapshot.daemonHealthLabel}")
        sb.appendLine("Root / Magisk: ${snapshot.rootStatusLabel}")
        sb.appendLine("Last Boot: ${snapshot.lastBootLabel}")
        sb.appendLine()
        sb.appendLine("--- System & Daemon Snapshot ---")
        sb.appendLine(scrubAndCap(snapshot.rootSystemSnapshot, MAX_SNAPSHOT_CHARS))
        sb.appendLine()
        sb.appendLine("--- App Logcat (last $LOGCAT_TAIL_LINES filtered lines) ---")
        sb.appendLine(scrubAndCap(logcatTail, MAX_LOGCAT_CHARS))
        sb.appendLine()
        sb.appendLine("--- tonal-daemon.log (last $DAEMON_LOG_TAIL_LINES lines, daemon.log.1 then daemon.log) ---")
        sb.appendLine(scrubAndCap(snapshot.daemonLogTail, MAX_DAEMON_LOG_CHARS))
        return sb.toString()
    }

    internal fun filterLogcatNoise(raw: String, maxLines: Int = LOGCAT_TAIL_LINES): String {
        val kept = raw.lineSequence()
            .filter { line -> line.isNotBlank() && !NOISY_LOGCAT_LINE_REGEX.containsMatchIn(line) }
            .toList()
        if (kept.isEmpty()) return raw.lineSequence().toList().takeLast(maxLines).joinToString("\n")
        return kept.takeLast(maxLines).joinToString("\n")
    }

    private fun probeLocalDaemonHealth(localDaemonUrl: String, redactNames: List<String>): String {
        val base = SwonalPreferences.normalizeLoopbackDaemonUrl(localDaemonUrl).trimEnd('/')
        return try {
            val req = Request.Builder()
                .url("$base/health")
                .get()
                .build()
            daemonProbeClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val summary = summarizeHealthJson(body)
                    if (summary.isNotEmpty()) "HTTP ${resp.code} OK ($summary)" else "HTTP ${resp.code} OK"
                } else {
                    "HTTP ${resp.code}"
                }
            }
        } catch (e: Exception) {
            val raw = "${e.javaClass.simpleName}: ${e.message ?: "unreachable"}"
            BugReportSanitizer.sanitize(raw, redactNames = redactNames, maxChars = 140)
        }
    }

    internal fun summarizeHealthJson(body: String): String {
        val obj = runCatching { SwonalJson.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject }.getOrNull()
            ?: return ""
        fun str(key: String): String? =
            (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        val parts = mutableListOf<String>()
        str("state")?.let { parts += "state=$it" }
        str("mode")?.let { parts += "mode=$it" }
        str("weight_enabled")?.let { parts += "weight=$it" }
        str("firmware_verified_by")?.let { parts += "fw=$it" }
        str("mock_mode")?.takeIf { it == "true" }?.let { parts += "mock=true" }
        return parts.joinToString(", ").take(120)
    }

    private suspend fun collectRootSystemSnapshot(): String {
        val markers = BootPlanner.DAEMON_INSTALL_MARKERS.joinToString(" ") { "'$it'" }
        val pkg = "'package:${BootPlanner.MCB_SERVICE_PACKAGE}'"
        val cmd =
            "echo 'uid='\"\$(id -u)\"; " +
                "for f in $markers; do if [ -e \"\$f\" ]; then echo \"marker=present:\$f\"; else echo \"marker=missing:\$f\"; fi; done; " +
                "if [ -f /data/adb/service.d/00-swonal-adbd.sh ]; then " +
                "if grep -q 'Continuous hardware serial shield' /data/adb/service.d/00-swonal-adbd.sh 2>/dev/null; then " +
                "echo 'adbd_script=legacy_watchdog_loop'; else echo 'adbd_script=clean'; fi; " +
                "else echo 'adbd_script=missing'; fi; " +
                "if [ -f /data/local/swonal-motor-firmware.json ]; then echo 'fw_record=present'; else echo 'fw_record=missing'; fi; " +
                "found_port=0; for p in /dev/ttyACM*; do if [ -c \"\$p\" ]; then echo \"port=\$(ls -l \"\$p\")\"; found_port=1; fi; done; " +
                "if [ \"\$found_port\" -eq 0 ]; then echo 'port=missing'; fi; " +
                "if pm list packages -d 2>/dev/null | grep -qx $pkg; then echo 'mcb_service=disabled'; " +
                "elif pm list packages -e 2>/dev/null | grep -qx $pkg; then echo 'mcb_service=enabled'; " +
                "else echo 'mcb_service=unknown'; fi; " +
                "echo 'procs:'; " +
                "(ps 2>/dev/null || ps -A 2>/dev/null) | grep -E 'python|supervise-daemon|tonal-daemon|00-swonal-adbd' | grep -v grep || echo '(none)'; " +
                "echo 'sys_events:'; " +
                "logcat -d -v time -t 300 ActivityManager:I AndroidRuntime:E BootReceiver:I *:S 2>/dev/null | grep -E 'mcb\\.service|machineclient|Swonal|BootReceiver|FATAL EXCEPTION|AndroidRuntime' | tail -n 40 || echo '(none)'"
        val res = RootShell.runWithTimeout(cmd, ROOT_DIAG_TIMEOUT_MS)
            ?: return "(root snapshot timed out after ${ROOT_DIAG_TIMEOUT_MS}ms)"
        return if (res.isSuccess && res.stdout.isNotBlank()) {
            res.stdout
        } else {
            "(root snapshot exit=${res.exitCode}: ${res.stderr.ifBlank { res.stdout }.take(200)})"
        }
    }

    private fun readLogcatTail(): String {
        val pid = Process.myPid().toString()
        val filterSpecs = arrayOf(
            "SurfaceView:S",
            "OpenGLRenderer:S",
            "AudioSystem:S",
            "AudioTrack:S",
            "AudioTrackCenter:S",
            "libc-netbsd:S",
            "Posix:S",
            "*:I"
        )
        val attempts = listOf(
            arrayOf("logcat", "-d", "-v", "time", "-t", "600", "--pid=$pid", *filterSpecs),
            arrayOf("logcat", "-d", "-v", "time", "-t", "600", *filterSpecs),
            arrayOf("logcat", "-d", "-v", "time", "-t", "600", "--pid=$pid"),
            arrayOf("logcat", "-d", "-v", "time", "-t", "600")
        )
        for (cmd in attempts) {
            val out = runCatching {
                val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor()
                if (proc.exitValue() == 0 && text.isNotBlank()) text else null
            }.getOrNull()
            if (!out.isNullOrBlank()) return filterLogcatNoise(out, LOGCAT_TAIL_LINES)
        }
        return "(logcat unavailable)"
    }

    private suspend fun readDaemonLogTail(rootStatus: RootShell.RootAccessStatus): String {
        val direct = readRotatedLogTail(
            File(DAEMON_LOG_PATH),
            File(DAEMON_LOG_BACKUP_PATH),
            File(DAEMON_LOG_PREVIOUS_PATH)
        ).orEmpty()
        if (direct.isNotBlank()) return direct

        if (rootStatus.isGranted) {
            val rootRes = RootShell.runWithTimeout(daemonLogTailCommand(), ROOT_CHECK_TIMEOUT_MS)
            if (rootRes != null && rootRes.isSuccess && rootRes.stdout.isNotBlank()) {
                return rootRes.stdout
            }
        }
        return "(unreadable or missing; root=${rootStatus.summaryLabel})"
    }

    /** A log opened for reading: [identity] is the opened file's (st_dev, st_ino), whatever its name is by then. */
    internal interface OpenLog : Closeable {
        val identity: Any

        /** The last [limit] lines read through this open file; null if reading fails. */
        fun lastLines(limit: Int): List<String>?
    }

    /** How [readRotatedLogTail] reaches the files; tests replace it to rotate the log between reads. */
    internal interface LogSource {
        /** [file] opened for reading, or null if it is missing, not a regular file, or unreadable. */
        fun open(file: File): OpenLog?

        /** The identity of the file [file] names now, comparable with [OpenLog.identity]; null if missing. */
        fun identityOf(file: File): Any?
    }

    private data class FileIdentity(val dev: Long, val ino: Long)

    /** The device's files: identity from `fstat` on the descriptor actually read, `stat` for a name. */
    private object DeviceLogSource : LogSource {
        override fun open(file: File): OpenLog? {
            // A FIFO or device would block or never end; checked again on the descriptor below.
            if (!file.isFile) return null
            val stream = try {
                FileInputStream(file)
            } catch (e: IOException) {
                return null
            } catch (e: SecurityException) {
                return null
            }
            val st = try {
                Os.fstat(stream.fd)
            } catch (e: ErrnoException) {
                null
            }
            if (st == null || !OsConstants.S_ISREG(st.st_mode)) {
                stream.close()
                return null
            }
            return StreamLog(stream, FileIdentity(st.st_dev, st.st_ino))
        }

        override fun identityOf(file: File): Any? = try {
            val st = Os.stat(file.path)
            FileIdentity(st.st_dev, st.st_ino)
        } catch (e: ErrnoException) {
            null
        }
    }

    private class StreamLog(private val stream: FileInputStream, override val identity: Any) : OpenLog {
        override fun lastLines(limit: Int): List<String>? =
            lastLinesOf(BufferedReader(InputStreamReader(stream, Charsets.UTF_8)), limit)

        override fun close() = stream.close()
    }

    /**
     * The last [limit] lines of the daemon's log across a rotation: the older log, then [current] (daemon.log). The
     * daemon renames its log to daemon.log.1 once it reaches 2.5 MiB, so right after a rotation daemon.log holds only a
     * few lines and what led up to the report is in the older log. That is read only when [current] has fewer than
     * [limit] lines, and a missing one is normal (no rotation yet).
     *
     * The older log is [backup] (daemon.log.1), or [previous] (daemon.log.1.prev) when a rotation stopped midway left
     * daemon.log.1 missing or as a hard link to daemon.log. Each file is read through the descriptor its identity came
     * from, and an older log that is the same file as the opened [current] is never read, so no line appears twice.
     * If daemon.log names a different file once both are read, a rotation finished in between and the newest lines
     * may be missing: it tries again, up to [attempts] times, then gives the current log alone under
     * [DAEMON_LOG_ROTATED_MARKER]. Null if nothing can be read. Scrubbing is left to the caller (the whole report goes
     * through [BugReportSanitizer]).
     */
    internal fun readRotatedLogTail(
        current: File,
        backup: File,
        previous: File,
        limit: Int = DAEMON_LOG_TAIL_LINES,
        source: LogSource = DeviceLogSource,
        attempts: Int = DAEMON_LOG_READ_ATTEMPTS
    ): String? {
        repeat(attempts) {
            val read = readRotatedLogTailOnce(current, backup, previous, limit, source)
            if (read.stable) return read.lines?.joinToString("\n")
        }
        val currentOnly = source.open(current)?.use { it.lastLines(limit - 1) } ?: return null
        return (listOf(DAEMON_LOG_ROTATED_MARKER) + currentOnly).joinToString("\n")
    }

    private class TailRead(val lines: List<String>?, val stable: Boolean)

    private fun readRotatedLogTailOnce(
        current: File,
        backup: File,
        previous: File,
        limit: Int,
        source: LogSource
    ): TailRead {
        val opened = source.open(current)
        try {
            val currentLines = opened?.lastLines(limit)
            var olderLines: List<String>? = null
            if (currentLines == null || currentLines.size < limit) {
                for (candidate in listOf(backup, previous)) {
                    val older = source.open(candidate) ?: continue
                    val lines = older.use { if (it.identity == opened?.identity) null else it.lastLines(limit) }
                    if (lines != null) {
                        olderLines = lines
                        break
                    }
                }
            }
            val stable = opened == null || source.identityOf(current) == opened.identity
            if (currentLines == null && olderLines == null) return TailRead(null, stable)
            return TailRead((olderLines.orEmpty() + currentLines.orEmpty()).takeLast(limit), stable)
        } finally {
            opened?.close()
        }
    }

    /**
     * The root fallback of [readDaemonLogTail], as a shell command doing what [readRotatedLogTail] does: it holds
     * daemon.log open on fd 3 and the older log on fd 4, compares them with `-ef` through `/proc/$$/fd` (mksh,
     * Android's `sh`, BusyBox and toybox all have `-ef`), reads both through those descriptors, and tries again when
     * daemon.log names another file afterwards. Prints `(daemon.log not found)` only when neither exists.
     */
    internal fun daemonLogTailCommand(
        log: String = DAEMON_LOG_PATH,
        lines: Int = DAEMON_LOG_TAIL_LINES,
        attempts: Int = DAEMON_LOG_READ_ATTEMPTS
    ): String {
        require('\'' !in log) { "log path must not contain a quote" }
        return listOf(
            "L='$log'; n=$lines; i=0",
            "while [ \$i -lt $attempts ]; do i=\$((i + 1)); c=''; b=''; exec 3<&- 4<&-",
            "if [ -f \"\$L\" ] && command exec 3<\"\$L\"; then c=/proc/\$\$/fd/3; fi",
            "for f in \"\$L.1\" \"\$L.1.prev\"; do " +
                "if [ -f \"\$f\" ] && command exec 4<\"\$f\" && " +
                "{ [ -z \"\$c\" ] || [ ! /proc/\$\$/fd/4 -ef \"\$c\" ]; }; then b=/proc/\$\$/fd/4; break; fi; done",
            "if [ -z \"\$c\" ] && [ -z \"\$b\" ]; then echo '(daemon.log not found)'; exit 0; fi",
            "out=\$( { if [ -n \"\$b\" ]; then tail -n \$n \"\$b\"; fi; " +
                "if [ -n \"\$c\" ]; then tail -n \$n \"\$c\"; fi; } | tail -n \$n )",
            "if [ -z \"\$c\" ] || [ \"\$c\" -ef \"\$L\" ]; then printf '%s\\n' \"\$out\"; exit 0; fi",
            "done",
            "echo '$DAEMON_LOG_ROTATED_MARKER'",
            "tail -n \$((n - 1)) \"\$c\""
        ).joinToString("; ")
    }

    /** The last [limit] lines from [reader], holding no more than that many at a time; null if reading fails. */
    private fun lastLinesOf(reader: BufferedReader, limit: Int): List<String>? = try {
        val tail = ArrayDeque<String>(limit)
        reader.lineSequence().forEach { line ->
            if (tail.size == limit) tail.removeFirst()
            tail.addLast(line)
        }
        tail.toList()
    } catch (e: IOException) {
        null
    }
}
