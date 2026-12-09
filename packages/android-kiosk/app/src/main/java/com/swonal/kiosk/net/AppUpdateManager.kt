package com.swonal.kiosk.net

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.swonal.kiosk.BuildConfig
import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import com.swonal.kiosk.util.RootShell
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ProtocolException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class AppUpdateInfo(
    val versionName: String,
    val tagName: String,
    val title: String,
    val changelogBullets: List<String>,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val publishedAt: String,
    val deltaDownloadUrl: String? = null,
    val deltaSizeBytes: Long = 0L,
    val deltaFromVersion: String? = null,
    val deltaAssetName: String? = null,
    val checksumManifestUrl: String? = null,
    val daemonDownloadUrl: String? = null,
    val daemonSizeBytes: Long = 0L
) {
    /** True when a smaller BSDIFF40 delta patch matching the currently installed version is available. */
    val hasDeltaForCurrentVersion: Boolean
        get() = !deltaDownloadUrl.isNullOrBlank() &&
            deltaSizeBytes > 0L &&
            (apkSizeBytes <= 0L || deltaSizeBytes < apkSizeBytes)
}

data class DeltaChecksumEntry(
    val fromVersion: String? = null,
    val fromTag: String? = null,
    val fromSha256: String,
    val assetName: String,
    val sha256: String,
    val sizeBytes: Long = 0L
)

data class UpdateChecksums(
    val fullSha256: String? = null,
    val fullSizeBytes: Long = 0L,
    val patchFromVersion: String? = null,
    val patchFromSha256: String? = null,
    val patchAssetName: String? = null,
    val patchSha256: String? = null,
    val patchSizeBytes: Long = 0L,
    val deltas: List<DeltaChecksumEntry> = emptyList(),
    val daemonSha256: String? = null,
    val daemonSizeBytes: Long = 0L
) {
    /**
     * Finds the verified delta checksum entry matching [assetName], checking the multi-release
     * [deltas] list first and falling back to the legacy single-delta top-level fields.
     */
    fun findDeltaForAsset(assetName: String?): DeltaChecksumEntry? {
        val target = assetName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        deltas.firstOrNull { it.assetName.equals(target, ignoreCase = true) }?.let { return it }
        if (!patchAssetName.isNullOrBlank() &&
            patchAssetName.equals(target, ignoreCase = true) &&
            !patchFromSha256.isNullOrBlank() &&
            !patchSha256.isNullOrBlank()
        ) {
            return DeltaChecksumEntry(
                fromVersion = patchFromVersion,
                fromSha256 = patchFromSha256,
                assetName = patchAssetName,
                sha256 = patchSha256,
                sizeBytes = patchSizeBytes
            )
        }
        return null
    }
}

sealed class UpdateCheckResult {
    data class UpdateAvailable(val info: AppUpdateInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

sealed class UpdateInstallResult {
    data object InstalledAndRelaunching : UpdateInstallResult()
    data class FallbackInstallerLaunched(val file: File) : UpdateInstallResult()
    data class Failed(val message: String) : UpdateInstallResult()
}

/**
 * Checks GitHub Releases for newer Swonal Kiosk APKs, parses human-readable changelog bullets,
 * downloads either an incremental BSDIFF40 delta patch (with SHA-256 verification and automatic
 * full-APK fallback) or the full APK over HTTPS (using bundled modern root CAs on Android 6.0),
 * acquires a daemon-enforced motor maintenance lock, and performs a verified root install.
 */
object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    private const val DEFAULT_LATEST_RELEASE_URL =
        "https://api.github.com/repos/brombomb/swonal-ui/releases/latest"
    private const val CHECKSUM_MANIFEST_ASSET = "swonal-kiosk-checksums.json"
    private const val MAX_CHECKSUM_MANIFEST_BYTES = 64 * 1024L
    private const val MAX_REDIRECTS = 5

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var tlsConfigRef: SwonalTlsConfig? = null

    /** True while an update download/staging/install transaction owns the motor maintenance lock. */
    val isUpdateInProgress = AtomicBoolean(false)

    /** True while awaiting completion/cancellation of the system fallback package installer UI. */
    val pendingFallbackInstall = AtomicBoolean(false)

    @Volatile
    private var cachedExternalClient: OkHttpClient? = null

    @Volatile
    private var cachedDaemonClient: OkHttpClient? = null

    /**
     * Wire the app's bundled modern CA trust configuration into this isolated, cookie-less
     * update client so Android 6.0 (API 23) devices trust GitHub's modern TLS certificates.
     */
    fun configureTls(config: SwonalTlsConfig) {
        tlsConfigRef = config
        cachedExternalClient = null
    }

    /**
     * Hardened external HTTP client for GitHub API, checksum manifests, and release asset downloads:
     * resolves hosts via [UrlSecurity.createSafeDns] (blocking loopback/link-local/unspecified IPs)
     * and disables automatic redirects so every redirect hop is allowlist-checked before connecting.
     */
    private fun getExternalHttpClient(): OkHttpClient {
        cachedExternalClient?.let { return it }
        val builder = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .dns(UrlSecurity.createSafeDns(allowLoopback = false))
            .followRedirects(false)
            .followSslRedirects(false)
        tlsConfigRef?.let { tls ->
            builder.sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
        }
        return builder.build().also { cachedExternalClient = it }
    }

    /** Loopback-only HTTP client for local `tonal-daemon` maintenance lock calls. */
    private fun getDaemonHttpClient(): OkHttpClient {
        cachedDaemonClient?.let { return it }
        return OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .dns(UrlSecurity.createSafeDns(allowLoopback = true))
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
            .also { cachedDaemonClient = it }
    }

    /**
     * Execute a GET request while manually following up to [MAX_REDIRECTS] redirects,
     * validating both the initial URL and every `Location` target via [isUrlAllowed]
     * BEFORE connecting to the next hop. Cancels the active HTTP call if [job] is canceled.
     */
    @Throws(IOException::class)
    internal fun executeWithValidatedRedirects(
        initialUrl: String,
        userAgent: String,
        acceptHeader: String? = null,
        client: OkHttpClient = getExternalHttpClient(),
        job: Job? = null,
        isUrlAllowed: (String) -> Boolean
    ): Response {
        var currentUrl = initialUrl.trim()
        if (!isUrlAllowed(currentUrl)) {
            throw IOException("Blocked untrusted URL")
        }

        for (hop in 0..MAX_REDIRECTS) {
            job?.ensureActive()
            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", userAgent)
                .get()
            if (!acceptHeader.isNullOrBlank()) {
                reqBuilder.header("Accept", acceptHeader)
            }
            val call = client.newCall(reqBuilder.build())
            val cancelHandle = job?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            val resp = try {
                call.execute()
            } catch (e: IOException) {
                job?.ensureActive()
                throw e
            } finally {
                cancelHandle?.dispose()
            }
            val code = resp.code
            val isRedirect = code == 301 || code == 302 || code == 303 || code == 307 || code == 308
            if (!isRedirect) {
                return resp
            }

            val location = resp.header("Location")?.trim()
            val resolved = if (!location.isNullOrBlank()) {
                resp.request.url.resolve(location)?.toString()
            } else {
                null
            }
            resp.close()

            if (resolved.isNullOrBlank()) {
                throw IOException("Redirect response (HTTP $code) missing valid Location header")
            }
            if (!isUrlAllowed(resolved)) {
                throw IOException("Blocked redirect to untrusted host")
            }
            if (hop == MAX_REDIRECTS) {
                throw IOException("Too many redirects (>$MAX_REDIRECTS)")
            }
            currentUrl = resolved
        }

        throw IOException("Too many redirects (>$MAX_REDIRECTS)")
    }

    @Volatile
    var latestAvailableUpdate: AppUpdateInfo? = null
        private set

    @Volatile
    var dismissedVersionInSession: String? = null

    /**
     * Acquire or release the local daemon's motor maintenance lock (`POST /api/motor/maintenance`).
     * While locked, the daemon immediately disengages weight and rejects all engagement paths
     * (BLE handle buttons, WebSocket, and HTTP) until the updated kiosk releases the lock.
     */
    suspend fun setDaemonMaintenanceLock(
        localDaemonUrl: String,
        locked: Boolean
    ): Boolean = requestDaemonMaintenanceLock(localDaemonUrl, locked) == LockAnswer.ACKNOWLEDGED

    /**
     * [setDaemonMaintenanceLock], but tells an error answer from no answer at all (connection
     * refused, timed out, or dropped before a single byte came back), which Restart handles
     * differently ([com.swonal.kiosk.util.PowerActionLockPolicy]). [LockAnswer.ACKNOWLEDGED] only
     * from a complete 2xx status line; a reply cut short after its first byte (e.g. half a status
     * line) is an answer, but an error.
     *
     * Goes through [maintenanceLockChannel]: one request on the wire at a time, each closed after
     * the daemon client's 10 s read timeout or a 15 s total deadline, whichever comes first, and the
     * newest state asked for wins (a superseded
     * caller gets [LockAnswer.NO_ANSWER] without sending).
     */
    suspend fun requestDaemonMaintenanceLock(
        localDaemonUrl: String,
        locked: Boolean
    ): LockAnswer = maintenanceLockChannel.request(localDaemonUrl, locked)

    /** The one channel to the daemon's maintenance lock (see [com.swonal.kiosk.util.LockChannel]). */
    val maintenanceLockChannel = com.swonal.kiosk.util.LockChannel { url, locked -> sendMaintenanceLockRequest(url, locked) }

    /** The read timeout of each maintenance-lock request (the daemon client's). Tests shorten it. */
    @Volatile
    internal var maintenanceLockReadTimeoutMs = 10_000L

    /**
     * The total deadline of each maintenance-lock request, connect to last header byte: a read
     * timeout bounds each read only, so a reply trickling in a byte at a time could otherwise hold
     * the channel indefinitely. The connect timeout (5 s) plus the read timeout, so a silent daemon
     * still gives up on the read timeout first. Tests shorten it.
     */
    @Volatile
    internal var maintenanceLockCallTimeoutMs = 15_000L

    /** The call on the wire, so a Restart taking the channel can close it. */
    @Volatile
    private var lockCallOnTheWire: Call? = null

    /**
     * Takes [maintenanceLockChannel] for a Restart / Shut Down, closing the request on the wire
     * (its connection too, so no stale reply byte can be read after this).
     */
    suspend fun takeMaintenanceLockChannel(): com.swonal.kiosk.util.LockChannel.Owner =
        maintenanceLockChannel.takeOwnership { lockCallOnTheWire?.cancel() }

    private suspend fun sendMaintenanceLockRequest(
        localDaemonUrl: String,
        locked: Boolean
    ): com.swonal.kiosk.util.LockChannel.Sent {
        val base = SwonalPreferences.normalizeLoopbackDaemonUrl(localDaemonUrl).trimEnd('/')
        val body = """{"locked":$locked}""".toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url("$base/api/motor/maintenance")
            .post(body)
            .build()
        // A socket factory of its own also means a fresh connection: never a pooled one the
        // daemon may have dropped since. No pool either: the connection could never be reused.
        // No silent retry: it could send the request twice.
        val sockets = ReadDetectingSocketFactory()
        val client = getDaemonHttpClient().newBuilder()
            .socketFactory(sockets)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .readTimeout(maintenanceLockReadTimeoutMs, TimeUnit.MILLISECONDS)
            // One total deadline per request: a deadline after reply bytes is an error (it refuses a
            // Restart), one with nothing back is no answer, abandoned (see onFailure).
            .callTimeout(maintenanceLockCallTimeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
        val call = client.newCall(req)
        lockCallOnTheWire = call
        try {
            return suspendCancellableCoroutine { cont ->
                // Cancelling the caller closes the connection at once.
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onResponse(call: Call, response: Response) {
                        val answer = response.use { if (it.isSuccessful) LockAnswer.ACKNOWLEDGED else LockAnswer.ERROR }
                        cont.resume(com.swonal.kiosk.util.LockChannel.Sent(answer, abandoned = false))
                    }

                    override fun onFailure(call: Call, e: IOException) {
                        val sent = when {
                            // Something answered, just not with valid HTTP: not a silent daemon.
                            e is ProtocolException || sockets.anyByteRead ->
                                com.swonal.kiosk.util.LockChannel.Sent(LockAnswer.ERROR, abandoned = false)
                            // Never reached the daemon.
                            e is java.net.ConnectException ->
                                com.swonal.kiosk.util.LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = false)
                            // Timed out (the read timeout or the total deadline) or closed with nothing
                            // back: it may still be applied later.
                            else -> com.swonal.kiosk.util.LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true)
                        }
                        cont.resume(sent)
                    }
                })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return com.swonal.kiosk.util.LockChannel.Sent(LockAnswer.ERROR, abandoned = false)
        } finally {
            if (lockCallOnTheWire === call) lockCallOnTheWire = null
        }
    }

    suspend fun checkForUpdate(
        currentVersion: String = BuildConfig.VERSION_NAME,
        releaseApiUrl: String = DEFAULT_LATEST_RELEASE_URL
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            executeWithValidatedRedirects(
                initialUrl = releaseApiUrl,
                userAgent = "SwonalKiosk/$currentVersion",
                acceptHeader = "application/vnd.github+json",
                job = coroutineContext[Job],
                isUrlAllowed = ::isAllowedReleaseApiUrl
            ).use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext UpdateCheckResult.Error("Update server returned HTTP ${resp.code}")
                }
                val raw = resp.body?.string().orEmpty()
                val parsed = parseReleaseUpdate(raw, currentVersion)
                when (parsed) {
                    is UpdateCheckResult.UpdateAvailable -> latestAvailableUpdate = parsed.info
                    is UpdateCheckResult.UpToDate -> latestAvailableUpdate = null
                    is UpdateCheckResult.Error -> Unit
                }
                parsed
            }
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed: ${e.message}")
            UpdateCheckResult.Error(e.message ?: "Unable to check for updates")
        }
    }

    private fun JsonElement?.stringOrNull(): String? =
        (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.longOrNullSafe(): Long? =
        (this as? JsonPrimitive)?.longOrNull

    /**
     * Why `pm install -r` (as [buildInstallCommand] runs it: no `-d`) would refuse [apk] over the
     * installed app, or null if it would accept it: it must be this app (same package name), signed
     * with exactly the installed app's certificates, and not a downgrade. API 23 reads v1 (JAR)
     * signatures with [PackageManager.GET_SIGNATURES]; anything unreadable counts as refused. This
     * only refuses releases whose APK isn't ours: it doesn't authenticate the release's other assets.
     */
    // All certificates are compared as a set, as pm install does, not just the first one.
    @SuppressLint("PackageManagerGetSignatures")
    @Suppress("DEPRECATION")
    private fun installRefusal(context: Context, apk: File): String? {
        val pm = context.packageManager
        val archive = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES) }
            .getOrNull() ?: return "its package can't be read"
        val installed = runCatching { pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES) }
            .getOrNull() ?: return "the installed app's package can't be read"
        return apkInstallRefusal(
            apkPackage = archive.packageName,
            ourPackage = context.packageName,
            apkSigners = archive.signatures?.map { it.toByteArray() },
            installedSigners = installed.signatures?.map { it.toByteArray() },
            apkVersionCode = archive.versionCode,
            installedVersionCode = installed.versionCode
        )
    }

    /**
     * The rule `pm install -r` without `-d` applies on API 23 ([installRefusal]): the same package,
     * the same signers, and a version code no lower than the installed one (an equal one reinstalls).
     * Returns why it would refuse, or null.
     */
    internal fun apkInstallRefusal(
        apkPackage: String?,
        ourPackage: String,
        apkSigners: List<ByteArray>?,
        installedSigners: List<ByteArray>?,
        apkVersionCode: Int,
        installedVersionCode: Int
    ): String? = when {
        apkPackage != ourPackage -> "it is not Swonal Kiosk"
        !sameSigners(apkSigners, installedSigners) -> "it is not signed like the installed Swonal Kiosk"
        apkVersionCode < installedVersionCode ->
            "it is an older version (version code $apkVersionCode, installed $installedVersionCode)"
        else -> null
    }

    /**
     * What identifies the installed APK (version code and last update time), to tell whether a
     * `pm install` changed it; null if it can't be read.
     */
    @Suppress("DEPRECATION")
    private fun installedApkStamp(context: Context): String? =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }
            .getOrNull()
            ?.let { "${it.versionCode}/${it.lastUpdateTime}" }

    /**
     * Root command that installs the staged APK at [stagedPath] and then removes it. Its exit status
     * is `pm install`'s alone, so a cleanup failure after Android committed the APK doesn't read as a
     * failed install. Only after a successful install does it restart the daemon (if
     * [restartDaemon]) and relaunch the app, in the background, since replacing the APK stops this
     * process.
     */
    internal fun buildInstallCommand(stagedPath: String, restartDaemon: Boolean): String =
        "pm install -r \"$stagedPath\"; st=\$?; rm -f \"$stagedPath\"; " +
            "if [ \"\$st\" -eq 0 ]; then ${buildRelaunchCommand(restartDaemon)}; fi; " +
            "exit \"\$st\""

    /**
     * What follows a successful install, in the background: restarts the daemon (if
     * [restartDaemon]) and relaunches the app. [installStagedApk] also runs it when `pm install`
     * reported a failure but the new APK is installed.
     */
    internal fun buildRelaunchCommand(restartDaemon: Boolean): String {
        val restartPrefix = if (restartDaemon) "${DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET}; " else ""
        return "(${restartPrefix}sleep 1 && am start -n com.swonal.kiosk/.ui.MainActivity >/dev/null 2>&1 &)"
    }

    /** True when both sets of signing certificates are present and identical (order ignored). */
    internal fun sameSigners(apk: List<ByteArray>?, installed: List<ByteArray>?): Boolean {
        if (apk.isNullOrEmpty() || installed.isNullOrEmpty()) return false
        return apk.map { it.toList() }.toSet() == installed.map { it.toList() }.toSet()
    }

    /**
     * Runs [installCmd] ([buildInstallCommand]) as root and, if it fails after
     * [DaemonBundleInstaller.deployBundle] swapped in the new daemon ([daemonSwapped]), puts the
     * previous daemon back, unless [newApkInstalled] (checked with PackageManager) says Android
     * committed the new APK anyway: then the new daemon is kept, since it matches the installed APK,
     * [relaunchCmd] (the daemon restart and app relaunch the install command skipped) is run, and
     * the install counts as done. Both run to the end even if the update is cancelled meanwhile
     * (e.g. WEIGHT OFF on the update screen): a cancel doesn't stop the root `pm install` anyway, and
     * losing its result would skip the rollback and leave the new daemon installed under the old APK
     * (it would start at the next boot). The result is returned either way, so the caller can still
     * handle it; the caller's own cancellation takes effect at its next suspension point. An update
     * cancelled before `pm install` starts doesn't start it: it throws [CancellationException], and
     * the daemon swap is undone if [daemonSwapped].
     */
    internal suspend fun installStagedApk(
        installCmd: String,
        daemonSwapped: Boolean,
        runRoot: suspend (String) -> RootShell.CommandResult = RootShell::run,
        rollbackDaemon: suspend () -> Unit = DaemonBundleInstaller::rollbackBackup,
        newApkInstalled: () -> Boolean = { false },
        relaunchCmd: String? = null
    ): RootShell.CommandResult {
        if (!currentCoroutineContext().isActive) {
            // The APK won't be installed, so the new daemon mustn't stay either.
            if (daemonSwapped) withContext(NonCancellable) { rollbackDaemon() }
            throw CancellationException("Update cancelled before pm install")
        }
        return withContext(NonCancellable) {
            val res = runRoot(installCmd)
            when {
                res.isSuccess -> res
                runCatching(newApkInstalled).getOrDefault(false) -> {
                    // The APK is the new one, so the new daemon matches it: keep both.
                    runCatching { Log.w(TAG, "pm install reported a failure (exit ${res.exitCode}) but the new APK is installed") }
                    if (relaunchCmd != null) runRoot(relaunchCmd)
                    RootShell.CommandResult(0, res.stdout, res.stderr)
                }
                else -> {
                    if (daemonSwapped) rollbackDaemon()
                    res
                }
            }
        }
    }

    /**
     * Parse a GitHub Release JSON payload and select the full APK plus an optional matching
     * `BSDIFF40` delta asset (`swonal-kiosk-delta-from-v<currentVersion>.bsdiff`) and checksum manifest.
     */
    internal fun parseReleaseUpdate(rawJson: String, currentVersion: String): UpdateCheckResult {
        val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return UpdateCheckResult.Error("Invalid release response payload")
        val tag = obj["tag_name"].stringOrNull()?.trim().orEmpty()
        if (tag.isBlank()) {
            return UpdateCheckResult.Error("Release response missing tag_name")
        }
        val cleanVersion = normalizeVersion(tag)
        if (!isNewerVersion(cleanVersion, currentVersion)) {
            return UpdateCheckResult.UpToDate(currentVersion)
        }

        val assets = (obj["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val apkAsset = assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name.startsWith("swonal-kiosk-") && name.endsWith(".apk")
        } ?: assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name.endsWith(".apk") && !name.contains("wear") && !name.contains("mobile")
        } ?: return UpdateCheckResult.Error("Release $tag has no APK asset yet")

        val downloadUrl = apkAsset["browser_download_url"].stringOrNull().orEmpty()
        if (!isAllowedDownloadUrl(downloadUrl)) {
            return UpdateCheckResult.Error("Blocked untrusted APK download host")
        }

        val sizeBytes = apkAsset["size"].longOrNullSafe() ?: 0L
        val title = obj["name"].stringOrNull()?.takeIf { it.isNotBlank() } ?: "Swonal $tag"
        val body = obj["body"].stringOrNull().orEmpty()
        val publishedAt = obj["published_at"].stringOrNull().orEmpty()

        // Look for an incremental BSDIFF40 delta patch built from the currently installed version
        val normalizedCurrent = normalizeVersion(currentVersion)
        val expectedDeltaNames = setOf(
            "swonal-kiosk-delta-from-v$normalizedCurrent.bsdiff".lowercase(Locale.US),
            "swonal-kiosk-delta-from-$normalizedCurrent.bsdiff".lowercase(Locale.US)
        )
        val deltaAsset = assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name in expectedDeltaNames
        }
        val candidateDeltaUrl = deltaAsset?.get("browser_download_url").stringOrNull().orEmpty()
        val candidateDeltaSize = deltaAsset?.get("size").longOrNullSafe() ?: 0L
        val candidateDeltaName = deltaAsset?.get("name").stringOrNull()
        val useDelta = candidateDeltaUrl.isNotBlank() &&
            isAllowedDownloadUrl(candidateDeltaUrl) &&
            candidateDeltaSize > 0L &&
            (sizeBytes <= 0L || candidateDeltaSize < sizeBytes)

        // Look for optional SHA-256 checksum manifest
        val manifestAsset = assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name == CHECKSUM_MANIFEST_ASSET
        }
        val manifestUrl = manifestAsset?.get("browser_download_url").stringOrNull()
            ?.takeIf { isAllowedDownloadUrl(it) }

        // Look for optional tonal-daemon bundle so OTA updates keep the motor daemon in sync
        val daemonAsset = assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name == "swonal-tonal-daemon.tar.gz" ||
                (name.startsWith("swonal-tonal-daemon-") && name.endsWith(".tar.gz"))
        }
        val daemonUrl = daemonAsset?.get("browser_download_url").stringOrNull()
            ?.takeIf { isAllowedDownloadUrl(it) }
        val daemonSize = daemonAsset?.get("size").longOrNullSafe() ?: 0L

        val info = AppUpdateInfo(
            versionName = cleanVersion,
            tagName = tag,
            title = title,
            changelogBullets = formatChangelogBullets(body),
            apkDownloadUrl = downloadUrl,
            apkSizeBytes = sizeBytes,
            publishedAt = publishedAt,
            deltaDownloadUrl = if (useDelta) candidateDeltaUrl else null,
            deltaSizeBytes = if (useDelta) candidateDeltaSize else 0L,
            deltaFromVersion = if (useDelta) normalizedCurrent else null,
            deltaAssetName = if (useDelta) candidateDeltaName else null,
            checksumManifestUrl = manifestUrl,
            daemonDownloadUrl = daemonUrl,
            daemonSizeBytes = if (daemonUrl != null) daemonSize else 0L
        )
        return UpdateCheckResult.UpdateAvailable(info)
    }

    internal fun parseChecksumManifest(rawJson: String): UpdateChecksums? {
        return runCatching {
            val obj = json.parseToJsonElement(rawJson) as? JsonObject ?: return null
            val deltas = (obj["deltas"] as? JsonArray).orEmpty().mapNotNull { elem ->
                val d = elem as? JsonObject ?: return@mapNotNull null
                val fromSha = d["fromSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val assetName = d["assetName"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val sha = d["sha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                DeltaChecksumEntry(
                    fromVersion = d["fromVersion"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                    fromTag = d["fromTag"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                    fromSha256 = fromSha,
                    assetName = assetName,
                    sha256 = sha,
                    sizeBytes = d["sizeBytes"].longOrNullSafe() ?: 0L
                )
            }
            UpdateChecksums(
                fullSha256 = obj["fullSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                fullSizeBytes = obj["fullSizeBytes"].longOrNullSafe() ?: 0L,
                patchFromVersion = obj["patchFromVersion"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                patchFromSha256 = obj["patchFromSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                patchAssetName = obj["patchAssetName"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                patchSha256 = obj["patchSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                patchSizeBytes = obj["patchSizeBytes"].longOrNullSafe() ?: 0L,
                deltas = deltas,
                daemonSha256 = obj["daemonSha256"].stringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                daemonSizeBytes = obj["daemonSizeBytes"].longOrNullSafe() ?: 0L
            )
        }.getOrNull()
    }

    internal fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Long): String? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private suspend fun fetchChecksumManifest(manifestUrl: String): UpdateChecksums? {
        if (!isAllowedDownloadUrl(manifestUrl)) return null
        val activeJob = coroutineContext[Job]
        return runCatching {
            executeWithValidatedRedirects(
                initialUrl = manifestUrl,
                userAgent = "SwonalKiosk/${BuildConfig.VERSION_NAME}",
                job = activeJob,
                isUrlAllowed = ::isAllowedDownloadUrl
            ).use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                val contentLength = body.contentLength()
                if (contentLength > MAX_CHECKSUM_MANIFEST_BYTES) {
                    Log.w(TAG, "Ignoring oversized checksum manifest ($contentLength bytes)")
                    return@use null
                }
                val raw = body.byteStream().use { stream ->
                    readBoundedUtf8(stream, MAX_CHECKSUM_MANIFEST_BYTES)
                }
                if (raw.isNullOrBlank()) {
                    Log.w(TAG, "Ignoring empty or oversized checksum manifest")
                    return@use null
                }
                parseChecksumManifest(raw)
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            Log.w(TAG, "Optional checksum manifest fetch failed: ${err.message}")
        }.getOrNull()
    }

    private suspend fun downloadToFile(
        url: String,
        expectedSizeBytes: Long,
        destFile: File,
        onDownloadProgress: (downloaded: Long, total: Long, pct: Int) -> Unit
    ) {
        if (!isAllowedDownloadUrl(url)) {
            throw IOException("Untrusted download URL")
        }
        val activeJob = coroutineContext[Job]
        coroutineContext.ensureActive()

        executeWithValidatedRedirects(
            initialUrl = url,
            userAgent = "SwonalKiosk/${BuildConfig.VERSION_NAME}",
            job = activeJob,
            isUrlAllowed = ::isAllowedDownloadUrl
        ).use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Download failed (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IOException("Empty download body")
            val totalBytes = body.contentLength().takeIf { it > 0L } ?: expectedSizeBytes

            var downloaded = 0L
            var lastReportedPct = -1
            val cancelHandle = activeJob?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { resp.close() }
            }
            try {
                body.byteStream().use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onDownloadProgress(downloaded, totalBytes, pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                throw e
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    suspend fun downloadAndInstall(
        context: Context,
        update: AppUpdateInfo,
        localDaemonUrl: String = SwonalPreferences.DEFAULT_DAEMON_URL,
        isWeightEngaged: () -> Boolean,
        onProgress: (percent: Int, status: String) -> Unit
    ): UpdateInstallResult = withContext(Dispatchers.IO) {
        if (isWeightEngaged()) {
            return@withContext UpdateInstallResult.Failed("Disengage weight before installing updates")
        }
        if (!isAllowedDownloadUrl(update.apkDownloadUrl)) {
            return@withContext UpdateInstallResult.Failed("Untrusted download URL")
        }
        if (!isUpdateInProgress.compareAndSet(false, true)) {
            return@withContext UpdateInstallResult.Failed("An update is already in progress")
        }
        // A Restart / Shut Down owns the motor maintenance lock while it runs, or may be pending until
        // the startup restore is applied. Each side sets its own flag before checking the other's, so
        // they can never both hold the lock.
        com.swonal.kiosk.util.MotorAdmission.updateRefusal()?.let { refusal ->
            isUpdateInProgress.set(false)
            return@withContext UpdateInstallResult.Failed(refusal)
        }

        val patchFile = File(context.cacheDir, "swonal-update.bsdiff.tmp")
        val tmpFile = File(context.cacheDir, "swonal-update.apk.tmp")
        val finalFile = File(context.cacheDir, "swonal-update.apk")
        val daemonTarFile = File(context.cacheDir, "swonal-daemon.tar.gz.tmp")
        val daemonStageDir = File(context.cacheDir, "swonal-daemon-stage")
        runCatching { patchFile.delete() }
        runCatching { tmpFile.delete() }
        runCatching { finalFile.delete() }
        runCatching { daemonTarFile.delete() }
        runCatching { daemonStageDir.deleteRecursively() }

        var maintenanceLockAttempted = false
        var keepLockForRelaunch = false
        try {
            onProgress(0, "Connecting to GitHub Releases...")
            val checksums = update.checksumManifestUrl?.let { fetchChecksumManifest(it) }
            val matchedDelta = checksums?.findDeltaForAsset(update.deltaAssetName)
            val deltaInputsVerifiable = matchedDelta != null &&
                !checksums.fullSha256.isNullOrBlank()

            var deltaSucceeded = false
            val deltaUrl = update.deltaDownloadUrl
            if (update.hasDeltaForCurrentVersion &&
                deltaUrl != null &&
                isAllowedDownloadUrl(deltaUrl) &&
                deltaInputsVerifiable
            ) {
                val baseApk = context.applicationInfo.sourceDir
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::File)

                if (baseApk != null && baseApk.isFile && baseApk.canRead()) {
                    try {
                        val expectedBaseSha = matchedDelta?.fromSha256
                        if (!expectedBaseSha.isNullOrBlank()) {
                            onProgress(0, "Verifying installed APK for delta patch...")
                            val actualBaseSha = ApkDeltaPatcher.computeSha256(baseApk)
                            if (!actualBaseSha.equals(expectedBaseSha, ignoreCase = true)) {
                                throw IOException("Installed APK checksum does not match delta base")
                            }
                        }

                        val deltaMbTotal = update.deltaSizeBytes / (1024.0 * 1024.0)
                        onProgress(0, String.format(Locale.US, "Downloading delta patch (%.1f MB)...", deltaMbTotal))
                        downloadToFile(
                            url = deltaUrl,
                            expectedSizeBytes = update.deltaSizeBytes,
                            destFile = patchFile
                        ) { downloaded, total, pct ->
                            val mbDone = downloaded / (1024.0 * 1024.0)
                            val mbTotal = total / (1024.0 * 1024.0)
                            val scaledPct = (pct * 60) / 100
                            onProgress(
                                scaledPct,
                                String.format(Locale.US, "Downloading delta patch (%.1f / %.1f MB)...", mbDone, mbTotal)
                            )
                        }

                        val expectedPatchSha = matchedDelta?.sha256
                        if (!expectedPatchSha.isNullOrBlank()) {
                            val actualPatchSha = ApkDeltaPatcher.computeSha256(patchFile)
                            if (!actualPatchSha.equals(expectedPatchSha, ignoreCase = true)) {
                                throw IOException("Delta patch SHA-256 mismatch")
                            }
                        }

                        if (isWeightEngaged()) {
                            return@withContext UpdateInstallResult.Failed("Weight engaged — cancelled install for safety")
                        }

                        onProgress(60, "Applying delta patch (0%)...")
                        val reconstructedSha = ApkDeltaPatcher.applyPatch(
                            baseFile = baseApk,
                            patchFile = patchFile,
                            outputFile = tmpFile
                        ) { patchPct ->
                            val scaledPct = 60 + ((patchPct * 39) / 100)
                            onProgress(scaledPct, "Applying delta patch ($patchPct%)...")
                        }

                        if (!isValidApkFile(tmpFile)) {
                            throw IOException("Patched APK failed ZIP header check")
                        }
                        val expectedFullSha = checksums?.fullSha256
                        if (!expectedFullSha.isNullOrBlank() &&
                            !reconstructedSha.equals(expectedFullSha, ignoreCase = true)
                        ) {
                            throw IOException("Reconstructed APK SHA-256 mismatch")
                        }

                        deltaSucceeded = true
                        Log.i(TAG, "Successfully applied delta patch (${update.deltaSizeBytes} bytes) -> ${tmpFile.length()} byte APK")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        coroutineContext.ensureActive()
                        Log.w(TAG, "Delta update failed (${e.message}); falling back to full APK download")
                        runCatching { patchFile.delete() }
                        runCatching { tmpFile.delete() }
                        onProgress(0, "Delta patch unavailable — downloading full APK...")
                    } catch (e: LinkageError) {
                        coroutineContext.ensureActive()
                        Log.w(TAG, "Delta update linkage error (${e.message}); falling back to full APK download")
                        runCatching { patchFile.delete() }
                        runCatching { tmpFile.delete() }
                        onProgress(0, "Delta patch unavailable — downloading full APK...")
                    } finally {
                        runCatching { patchFile.delete() }
                    }
                } else {
                    Log.w(TAG, "Base APK sourceDir unreadable; falling back to full APK download")
                }
            }

            coroutineContext.ensureActive()
            if (isWeightEngaged()) {
                return@withContext UpdateInstallResult.Failed("Weight engaged — cancelled install for safety")
            }

            if (!deltaSucceeded) {
                downloadToFile(
                    url = update.apkDownloadUrl,
                    expectedSizeBytes = update.apkSizeBytes,
                    destFile = tmpFile
                ) { downloaded, total, pct ->
                    val mbDone = downloaded / (1024.0 * 1024.0)
                    val mbTotal = total / (1024.0 * 1024.0)
                    onProgress(
                        pct,
                        String.format(Locale.US, "Downloading full APK (%.1f / %.1f MB)...", mbDone, mbTotal)
                    )
                }

                // Verify APK ZIP magic header (PK\x03\x04)
                if (!isValidApkFile(tmpFile)) {
                    runCatching { tmpFile.delete() }
                    return@withContext UpdateInstallResult.Failed("Downloaded file is not a valid APK")
                }

                val expectedFullSha = checksums?.fullSha256
                if (!expectedFullSha.isNullOrBlank()) {
                    onProgress(100, "Verifying APK checksum...")
                    val actualFullSha = ApkDeltaPatcher.computeSha256(tmpFile)
                    if (!actualFullSha.equals(expectedFullSha, ignoreCase = true)) {
                        runCatching { tmpFile.delete() }
                        return@withContext UpdateInstallResult.Failed("Downloaded APK failed SHA-256 verification")
                    }
                }
            }

            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                runCatching { tmpFile.delete() }
            }

            // Refuse a release whose APK pm install would refuse anyway (another app or signer, or a
            // downgrade) before anything of it runs: the daemon bundle's start check below runs its
            // code as root.
            onProgress(100, "Verifying APK signature...")
            val refusal = installRefusal(context, finalFile)
            if (refusal != null) {
                return@withContext UpdateInstallResult.Failed("The downloaded APK can't be installed: $refusal; update refused")
            }

            if (isWeightEngaged()) {
                return@withContext UpdateInstallResult.Failed("Weight engaged — cancelled install for safety")
            }

            // Acquire daemon-enforced maintenance lock so BLE buttons or other clients cannot
            // energize the motor while the kiosk APK is being replaced.
            onProgress(100, "Locking motor safety for update...")
            maintenanceLockAttempted = true
            val lockAcquired = setDaemonMaintenanceLock(localDaemonUrl, locked = true)
            if (!lockAcquired) {
                return@withContext UpdateInstallResult.Failed(
                    "Could not acquire motor safety lock from daemon — update aborted"
                )
            }
            if (isWeightEngaged()) {
                return@withContext UpdateInstallResult.Failed("Weight engaged — cancelled install for safety")
            }

            onProgress(100, "Staging Swonal v${update.versionName}...")
            val stagedPath = "/data/local/tmp/swonal-update.apk"
            val srcPath = finalFile.absolutePath

            // Step 1: Synchronously stage APK and verify exit status
            val stageRes = RootShell.run("cp \"$srcPath\" \"$stagedPath\" && chmod 644 \"$stagedPath\"")
            if (stageRes.isSuccess) {
                // Step 1b: If the release includes a tonal-daemon bundle, update /data/swonal/packages/tonal-daemon
                // while the motor maintenance lock is still held; restart it right after pm install succeeds.
                var shouldRestartDaemon = false
                val daemonUrl = update.daemonDownloadUrl
                if (!daemonUrl.isNullOrBlank() && isAllowedDownloadUrl(daemonUrl)) {
                    onProgress(100, "Updating tonal-daemon motor service...")
                    try {
                        downloadToFile(
                            url = daemonUrl,
                            destFile = daemonTarFile,
                            expectedSizeBytes = update.daemonSizeBytes,
                            onDownloadProgress = { _, _, _ -> }
                        )
                        val expectedDaemonSha = checksums?.daemonSha256
                        if (!expectedDaemonSha.isNullOrBlank()) {
                            val actualDaemonSha = ApkDeltaPatcher.computeSha256(daemonTarFile)
                            if (!actualDaemonSha.equals(expectedDaemonSha, ignoreCase = true)) {
                                runCatching { daemonTarFile.delete() }
                                runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                                return@withContext UpdateInstallResult.Failed(
                                    "Downloaded tonal-daemon bundle failed SHA-256 verification"
                                )
                            }
                        }
                        when (val deployRes = DaemonBundleInstaller.deployBundle(daemonTarFile, daemonStageDir)) {
                            is DaemonBundleInstaller.DeployResult.StagedNeedsRestart -> {
                                shouldRestartDaemon = true
                            }
                            is DaemonBundleInstaller.DeployResult.SkippedNotInstalled -> Unit
                            is DaemonBundleInstaller.DeployResult.Failed -> {
                                runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                                val retry = if (deployRes.retryable) " Please retry." else ""
                                return@withContext UpdateInstallResult.Failed(
                                    "Could not update tonal-daemon: ${deployRes.message}.$retry"
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                        return@withContext UpdateInstallResult.Failed(
                            "Could not download tonal-daemon bundle: ${e.message ?: "network error"}. Please retry."
                        )
                    } finally {
                        runCatching { daemonTarFile.delete() }
                        runCatching { daemonStageDir.deleteRecursively() }
                    }
                }

                onProgress(100, "Installing Swonal v${update.versionName}...")
                // Step 2: Run pm install synchronously so failures (e.g. signature mismatch) are surfaced;
                // only background the daemon restart + post-install relaunch after pm install succeeds.
                val installCmd = buildInstallCommand(stagedPath, restartDaemon = shouldRestartDaemon)
                val stampBefore = installedApkStamp(context)
                val installRes = installStagedApk(
                    installCmd,
                    daemonSwapped = shouldRestartDaemon,
                    newApkInstalled = { stampBefore != null && installedApkStamp(context).let { it != null && it != stampBefore } },
                    relaunchCmd = buildRelaunchCommand(restartDaemon = shouldRestartDaemon)
                )
                if (installRes.isSuccess) {
                    // Keep maintenance lock until the newly launched MainActivity clears it in onCreate
                    keepLockForRelaunch = true
                    return@withContext UpdateInstallResult.InstalledAndRelaunching
                }
                val errDetail = installRes.stderr.ifBlank { installRes.stdout }.ifBlank { "pm install exited ${installRes.exitCode}" }
                Log.e(TAG, "Root pm install failed: $errDetail")
                runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                return@withContext UpdateInstallResult.Failed("Install failed: $errDetail")
            }

            Log.w(TAG, "Root staging unavailable (${stageRes.exitCode}); trying FileProvider system installer")
            // Android 6.0 (API 23) PackageInstaller does not support content:// FileProvider URIs —
            // launching ACTION_VIEW gets hijacked by apps like Termux's file saver instead of installing.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                return@withContext UpdateInstallResult.Failed(
                    "Root access denied — grant Superuser permission to Swonal Kiosk in Magisk Manager, then retry"
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settingsIntent)
                return@withContext UpdateInstallResult.Failed("Enable 'Install unknown apps' permission, then retry")
            }

            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.updateprovider",
                finalFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            // Keep the maintenance lock active while the system installer UI is open.
            // If the user cancels and returns to MainActivity, onResume() clears pendingFallbackInstall
            // and releases the lock; if installation succeeds, the new MainActivity.onCreate() releases it.
            pendingFallbackInstall.set(true)
            keepLockForRelaunch = true
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                pendingFallbackInstall.set(false)
                keepLockForRelaunch = false
                throw e
            }
            UpdateInstallResult.FallbackInstallerLaunched(finalFile)
        } catch (e: CancellationException) {
            runCatching { patchFile.delete() }
            runCatching { tmpFile.delete() }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Update download/install failed", e)
            runCatching { patchFile.delete() }
            runCatching { tmpFile.delete() }
            UpdateInstallResult.Failed(e.message ?: "Update failed")
        } finally {
            runCatching { patchFile.delete() }
            runCatching { daemonTarFile.delete() }
            runCatching { daemonStageDir.deleteRecursively() }
            if (!keepLockForRelaunch) {
                if (maintenanceLockAttempted) {
                    withContext(NonCancellable) {
                        setDaemonMaintenanceLock(localDaemonUrl, locked = false)
                    }
                }
                isUpdateInProgress.set(false)
            }
        }
    }

    private fun normalizeVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V")
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 1024L) return false
        return runCatching {
            val header = ByteArray(4)
            file.inputStream().use { it.read(header) == 4 } &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
        }.getOrDefault(false)
    }

    /**
     * Strict allowlist for APK downloads: sanitized external HTTPS URL on github.com or *.githubusercontent.com.
     */
    fun isAllowedDownloadUrl(url: String): Boolean {
        val sanitized = runCatching { UrlSecurity.sanitizeExternalUrl(url, allowLoopback = false) }
            .getOrNull() ?: return false
        val parsed = runCatching { URI(sanitized) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase(Locale.US).orEmpty()
        return host == "github.com" ||
            host == "objects.githubusercontent.com" ||
            host == "release-assets.githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
    }

    /**
     * Strict allowlist for GitHub Releases API metadata requests.
     */
    fun isAllowedReleaseApiUrl(url: String): Boolean {
        val sanitized = runCatching { UrlSecurity.sanitizeExternalUrl(url, allowLoopback = false) }
            .getOrNull() ?: return false
        val parsed = runCatching { URI(sanitized) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase(Locale.US).orEmpty()
        return host == "api.github.com" || isAllowedDownloadUrl(sanitized)
    }

    /**
     * Compare two semver strings (e.g., "v1.2.0" > "1.1.1").
     */
    fun isNewerVersion(remote: String, current: String): Boolean {
        val r = parseSemVer(remote) ?: return false
        val c = parseSemVer(current) ?: return false
        for (i in 0..2) {
            if (r[i] != c[i]) return r[i] > c[i]
        }
        return false
    }

    private fun parseSemVer(raw: String): IntArray? {
        val cleaned = normalizeVersion(raw).substringBefore('-')
        val parts = cleaned.split('.')
        if (parts.isEmpty()) return null
        val nums = IntArray(3)
        for (i in 0..2) {
            nums[i] = parts.getOrNull(i)?.toIntOrNull() ?: 0
        }
        return nums
    }

    /**
     * Convert raw GitHub Release / CHANGELOG.md markdown into short, human-readable bullet strings.
     */
    fun formatChangelogBullets(rawMarkdown: String): List<String> {
        if (rawMarkdown.isBlank()) {
            return listOf("Bug fixes, performance improvements, and stability updates.")
        }
        val bullets = mutableListOf<String>()
        rawMarkdown.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) return@forEach
            if (trimmed.startsWith("#")) return@forEach
            if (trimmed.startsWith("**Full Changelog**", ignoreCase = true)) return@forEach
            if (trimmed.startsWith("Full Changelog:", ignoreCase = true)) return@forEach

            var cleaned = trimmed
                .removePrefix("- ")
                .removePrefix("* ")
                .removePrefix("• ")
                .trim()

            // Strip markdown bold/code formatting and trailing GitHub PR/commit links
            cleaned = cleaned
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .replace("`", "")
                .replace(Regex("\\s+by\\s+@[A-Za-z0-9_-]+\\s+in\\s+https?://\\S+"), "")
                .replace(Regex("\\s*\\(https?://\\S+\\)"), "")
                .trim()

            if (cleaned.length >= 4 && bullets.size < 10) {
                bullets += cleaned
            }
        }
        return bullets.ifEmpty {
            listOf("Bug fixes, performance improvements, and stability updates.")
        }
    }
}
