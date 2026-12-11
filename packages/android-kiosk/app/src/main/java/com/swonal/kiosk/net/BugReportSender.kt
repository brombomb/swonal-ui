package com.swonal.kiosk.net

import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import com.swonal.kiosk.BuildConfig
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
import java.io.File
import java.io.IOException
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
        sb.appendLine(snapshot.rootSystemSnapshot)
        sb.appendLine()
        sb.appendLine("--- App Logcat (last 250 lines) ---")
        sb.appendLine(logcatTail)
        sb.appendLine()
        sb.appendLine("--- tonal-daemon.log (last $DAEMON_LOG_TAIL_LINES lines, daemon.log.1 then daemon.log) ---")
        sb.appendLine(snapshot.daemonLogTail)
        return sb.toString()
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
                    "HTTP ${resp.code} OK"
                } else {
                    "HTTP ${resp.code}"
                }
            }
        } catch (e: Exception) {
            val raw = "${e.javaClass.simpleName}: ${e.message ?: "unreachable"}"
            BugReportSanitizer.sanitize(raw, redactNames = redactNames, maxChars = 140)
        }
    }

    private suspend fun collectRootSystemSnapshot(): String {
        val markers = BootPlanner.DAEMON_INSTALL_MARKERS.joinToString(" ") { "'$it'" }
        val pkg = "'package:${BootPlanner.MCB_SERVICE_PACKAGE}'"
        val cmd =
            "echo 'uid='\"\$(id -u)\"; " +
                "for f in $markers; do if [ -e \"\$f\" ]; then echo \"marker=present:\$f\"; else echo \"marker=missing:\$f\"; fi; done; " +
                "if [ -c ${BootPlanner.MOTOR_PORT} ]; then echo \"port=\$(ls -l ${BootPlanner.MOTOR_PORT})\"; else echo 'port=missing'; fi; " +
                "if pm list packages -d 2>/dev/null | grep -qx $pkg; then echo 'mcb_service=disabled'; " +
                "elif pm list packages -e 2>/dev/null | grep -qx $pkg; then echo 'mcb_service=enabled'; " +
                "else echo 'mcb_service=unknown'; fi; " +
                "echo 'procs:'; " +
                "(ps 2>/dev/null || ps -A 2>/dev/null) | grep -E 'python|supervise-daemon|tonal-daemon' | grep -v grep || echo '(none)'"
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
        val attempts = listOf(
            arrayOf("logcat", "-d", "-v", "time", "-t", "250", "--pid=$pid"),
            arrayOf("logcat", "-d", "-v", "time", "-t", "250")
        )
        for (cmd in attempts) {
            val out = runCatching {
                val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor()
                if (proc.exitValue() == 0 && text.isNotBlank()) text else null
            }.getOrNull()
            if (!out.isNullOrBlank()) return out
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

    /**
     * The last [limit] lines of the daemon's log across a rotation: the older log (see [olderDaemonLog]), then
     * [current] (daemon.log). The daemon renames its log to daemon.log.1 once it reaches 2.5 MiB, so right after a
     * rotation daemon.log holds only a few lines and what led up to the report is in the older log. That is read only
     * when [current] has fewer than [limit] lines, and a missing one is normal (no rotation yet). Null if neither can be
     * read. Scrubbing is left to the caller (the whole report goes through [BugReportSanitizer]).
     */
    internal fun readRotatedLogTail(
        current: File,
        backup: File,
        previous: File,
        limit: Int = DAEMON_LOG_TAIL_LINES,
        sameFile: (File, File) -> Boolean = { a, b -> isSameFileOnDevice(a, b) }
    ): String? {
        val currentLines = readLastLines(current, limit)
        val olderLines = if (currentLines != null && currentLines.size >= limit) {
            null
        } else {
            olderDaemonLog(current, backup, previous, sameFile)?.let { readLastLines(it, limit) }
        }
        if (currentLines == null && olderLines == null) return null
        return (olderLines.orEmpty() + currentLines.orEmpty()).takeLast(limit).joinToString("\n")
    }

    /**
     * The log holding the lines before [current]'s: [backup] (daemon.log.1), unless a rotation stopped midway left it
     * missing or as a hard link to [current] (the same file, so reading it would repeat [current]'s lines). Then it is
     * [previous] (daemon.log.1.prev), where that rotation set the real previous backup aside, if there is one.
     */
    internal fun olderDaemonLog(
        current: File,
        backup: File,
        previous: File,
        sameFile: (File, File) -> Boolean
    ): File? = when {
        backup.isFile && !(current.exists() && sameFile(backup, current)) -> backup
        previous.isFile -> previous
        else -> null
    }

    private fun isSameFileOnDevice(a: File, b: File): Boolean = try {
        val sa = Os.stat(a.path)
        val sb = Os.stat(b.path)
        sa.st_dev == sb.st_dev && sa.st_ino == sb.st_ino
    } catch (e: ErrnoException) {
        false
    }

    /**
     * The root fallback of [readDaemonLogTail], as a shell command: the same choice of older log as [olderDaemonLog]
     * (`-ef` is "same file" in mksh, Android's `sh`, and in BusyBox and toybox), then the last [lines] lines across it
     * and [log]. Prints `(daemon.log not found)` only when neither exists.
     */
    internal fun daemonLogTailCommand(log: String = DAEMON_LOG_PATH, lines: Int = DAEMON_LOG_TAIL_LINES): String {
        val backup = "$log.1"
        val previous = "$log.1.prev"
        return "b=''; " +
            "if [ -f '$backup' ] && [ ! '$backup' -ef '$log' ]; then b='$backup'; " +
            "elif [ -f '$previous' ]; then b='$previous'; fi; " +
            "if [ -f '$log' ] || [ -n \"\$b\" ]; then " +
            "{ if [ -n \"\$b\" ]; then tail -n $lines \"\$b\"; fi; if [ -f '$log' ]; then tail -n $lines '$log'; fi; } " +
            "| tail -n $lines; else echo '(daemon.log not found)'; fi"
    }

    /** The last [limit] lines of [file], holding no more than that many at a time; null if it can't be read. */
    private fun readLastLines(file: File, limit: Int): List<String>? = runCatching {
        if (!file.isFile || !file.canRead()) return@runCatching null
        val tail = ArrayDeque<String>(limit)
        file.useLines { lines ->
            lines.forEach { line ->
                if (tail.size == limit) tail.removeFirst()
                tail.addLast(line)
            }
        }
        tail.toList()
    }.getOrNull()
}
