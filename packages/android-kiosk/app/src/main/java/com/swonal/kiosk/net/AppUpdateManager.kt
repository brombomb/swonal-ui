package com.swonal.kiosk.net

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.swonal.kiosk.BuildConfig
import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import com.swonal.kiosk.util.RootShell
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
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
    /**
     * The update failed ([message]). [retryable] is false when retrying from this screen won't help
     * or could do harm: the daemon bundle was refused for a reason a retry doesn't change, the new
     * APK may be installed or still installing, or the previous tonal-daemon couldn't be put back
     * (a new deploy deletes the kept previous daemon before its swap). In the last two cases
     * [AppUpdateManager.downloadAndInstall] also refuses further updates until a restart.
     */
    data class Failed(val message: String, val retryable: Boolean = true) : UpdateInstallResult()
}

/** How [AppUpdateManager.installStagedApk] ended. */
internal sealed class StagedInstallOutcome {
    /** The new APK is installed and (when there is a relaunch command) the daemon restart and app relaunch were started. */
    data object Installed : StagedInstallOutcome()

    /**
     * The new APK is installed (the daemon that matches it was kept), but the daemon restart and
     * app relaunch couldn't be started ([detail]); a relaunch was scheduled without root instead.
     */
    data class InstalledNotRelaunched(val detail: String) : StagedInstallOutcome()

    /**
     * Whether the new APK went in couldn't be told in time ([detail]): the install's result was
     * lost (or `pm install` failed while PackageManager couldn't be read), and `pm install` may still
     * be running or PackageManager still unreadable. The new daemon was kept and the relaunch without
     * root removed: this process is still running, and if Android replaces it later, the install
     * command's own relaunch runs if its root shell is still alive; otherwise the restart the update
     * asks for brings the kiosk back.
     */
    data class Unsettled(val detail: String) : StagedInstallOutcome()

    /**
     * The new APK wasn't installed ([result]). The daemon swap was undone if there was one;
     * [daemonRestored] is false if that failed.
     */
    data class Failed(val result: RootShell.CommandResult, val daemonRestored: Boolean) : StagedInstallOutcome()
}

/** Which APK PackageManager shows installed, compared with the one before `pm install` ([AppUpdateManager.compareApkStamps]). */
internal enum class InstalledApk { OLD, NEW, UNKNOWN }

/**
 * Checks GitHub Releases for newer Swonal Kiosk APKs, parses human-readable changelog bullets,
 * downloads either an incremental BSDIFF40 delta patch (with SHA-256 verification and automatic
 * full-APK fallback) or the full APK over HTTPS (using bundled modern root CAs on Android 6.0),
 * acquires a daemon-enforced motor maintenance lock, and performs a verified root install.
 */
object AppUpdateManager {
    private const val TAG = "AppUpdateManager"

    /** Longest wait for the root `pm install` command before its result counts as lost. */
    private const val INSTALL_TIMEOUT_MS = 10 * 60_000L

    /** How long a lost install result is waited on (PackageManager and the running `pm`) before it counts as unsettled. */
    internal const val INSTALL_SETTLE_WINDOW_MS = 3 * 60_000L

    /** How often a lost install result is checked during [INSTALL_SETTLE_WINDOW_MS]. */
    internal const val INSTALL_SETTLE_POLL_MS = 2_000L

    /**
     * How long PackageManager must still show the old APK, with `pm install` and `dex2oat` seen
     * gone on every check, before a lost install counts as not committed: on API 23 Android can
     * still be committing an install whose `pm` client was killed.
     */
    internal const val INSTALL_GONE_GRACE_MS = 60_000L

    /** How long one root check ([buildInstallRunningCommand]) keeps re-checking a running `pm install`, so few `su` calls are made. */
    private const val INSTALL_RUNNING_WAIT_SEC = 20

    /** Longest wait for one root check of a still-running `pm install`, beyond [INSTALL_RUNNING_WAIT_SEC]. */
    private const val INSTALL_RUNNING_CHECK_SLACK_MS = 15_000L

    /** Longest wait for the root relaunch run after an install whose result said it failed but which committed. */
    private const val RELAUNCH_TIMEOUT_MS = 30_000L

    /**
     * Created by whichever relaunch runs first after an install ([buildRelaunchCommand]), so the
     * daemon is restarted and the app relaunched only once. Next to the staged APK, in a directory
     * that always exists; removed by each install.
     */
    internal const val RELAUNCH_ONCE_DIR = "/data/local/tmp/swonal-relaunch.once"

    /** How far ahead the relaunch without root ([armRelaunchWithoutRoot]) is kept while an install runs. */
    internal const val RELAUNCH_FALLBACK_LEAD_MS = 90_000L

    /** How often that relaunch is moved forward again while the install runs. */
    internal const val RELAUNCH_FALLBACK_REARM_MS = 30_000L

    /** When that relaunch fires once the root relaunch is known to have failed. */
    internal const val RELAUNCH_FALLBACK_SOON_MS = 5_000L

    /**
     * How long that relaunch keeps being moved forward after an install that couldn't be settled
     * ([StagedInstallOutcome.Unsettled]): it can still commit and stop this process. As long as
     * `pm install`'s own limit ([INSTALL_TIMEOUT_MS]); the last alarm then fires once (bringing the
     * kiosk forward if it still runs), and a kiosk that started fresh removes it.
     */
    internal const val UNSETTLED_RELAUNCH_WINDOW_MS = 10 * 60_000L

    /** How late AlarmManager may deliver that relaunch. */
    private const val RELAUNCH_FALLBACK_WINDOW_MS = 10_000L

    /** Request code of that relaunch's PendingIntent. */
    private const val RELAUNCH_FALLBACK_REQUEST_CODE = 0x5717

    /** The activity the relaunch starts (the same one [buildRelaunchCommand] starts as root). */
    private const val MAIN_ACTIVITY = "com.swonal.kiosk.ui.MainActivity"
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

    /**
     * True while this process finishes an install a new APK came back from ([startDaemonHandoff]):
     * it owns the motor maintenance lock until the daemon runs from the new tree and the lock's
     * release is settled (acknowledged, left to a Restart / Shut Down, or handed to the reboot
     * lock). Meanwhile an update is refused, and a Restart / Shut Down that ends doesn't release
     * the lock or kiosk engaging: the handoff does.
     */
    val daemonHandoffInProgress = AtomicBoolean(false)

    /** The handoff's release of the maintenance lock ([awaitDaemonHandoffRelease]). */
    private val handoffRelease = PendingInstall.ReleaseGate()

    /**
     * Waits for a handoff that is releasing the motor maintenance lock to finish. A Restart / Shut
     * Down calls it after claiming `DevicePower.actionInProgress` and before taking the lock: the
     * handoff checks that flag before it starts releasing (both on the main thread), so either it
     * leaves the lock to the power action, or the power action waits here, and the handoff's unlock
     * can never land after the power action's lock.
     */
    suspend fun awaitDaemonHandoffRelease() {
        handoffRelease.await()
    }

    /**
     * True once the handoff left the lock to a Restart / Shut Down that claimed it first: that power
     * action then releases the lock and kiosk engaging itself if it doesn't take the device down.
     */
    fun handoffLeftCleanupToPowerAction(): Boolean = handoffRelease.leftToPowerAction

    /** The startup recovery of a pending install, one per process at a time ([recoverPendingInstall]). */
    internal val pendingInstallRecovery = PendingInstall.SingleFlight()

    /** Orders the startup recovery's decision against an update's admission and final unlock. */
    private val rebootLockClaim = PendingInstall.RebootLockClaim()

    /** True until [recoverPendingInstall] has settled an earlier process's install. Main thread. */
    fun pendingInstallRecoveryRunning(): Boolean = pendingInstallRecovery.current?.isActive == true

    /** What an update says if a startup recovery started again while it waited ([PendingInstall.RebootLockClaim.admitUpdate]). */
    const val RECOVERY_RUNNING_UPDATE_MESSAGE = "Finishing the startup update check. Please retry in a moment."

    /** What a kiosk engage says while [pendingInstallRecoveryRunning]. */
    const val PENDING_INSTALL_RECOVERY_MESSAGE = "Finishing the startup update check, so weight stays off. Try again in a moment."

    /** Waits for [recoverPendingInstall]; an update waits for it before it starts. */
    suspend fun awaitPendingInstallRecovery() {
        pendingInstallRecovery.current?.join()
    }

    /**
     * Set once an install in this process couldn't be settled: it may still commit and stop this
     * process, so the relaunch without root stays armed ([UNSETTLED_RELAUNCH_WINDOW_MS]) and a
     * recreated MainActivity doesn't remove it. A new process starts with it cleared.
     */
    val unsettledInstallMayCommit = AtomicBoolean(false)

    /** Runs work that must outlive the update's caller (the relaunch re-arming, the daemon handoff). */
    private val backgroundScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Why updates are refused until the kiosk restarts, or null. Set when an update left the APK
     * possibly installed or the previous tonal-daemon not put back: another update would deploy
     * again, and its swap deletes the kept previous daemon (`tonal-daemon.bak`) first.
     */
    private val updatesBlockedReason = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /** Refuses further updates until the kiosk restarts ([updatesBlockedReason]); the first reason is kept. */
    internal fun blockUpdatesUntilRestart(reason: String) {
        updatesBlockedReason.compareAndSet(null, reason)
        logWarning("Updates blocked until restart: $reason")
    }

    /** What an update refused by [blockUpdatesUntilRestart] for [reason] says. */
    internal fun updateBlockedMessage(reason: String): String =
        // After a sync timed out the trees are unknown: check them before restarting.
        if (reason == DAEMON_SYNC_TIMED_OUT_MESSAGE) reason else "Restart the Tonal before updating again: $reason."

    /** The reason updates are refused ([blockUpdatesUntilRestart]), or null. */
    internal fun updatesBlockedUntilRestart(): String? = updatesBlockedReason.get()

    /** For tests: forgets [blockUpdatesUntilRestart]. */
    internal fun clearUpdatesBlockedForTest() {
        updatesBlockedReason.set(null)
    }

    /**
     * Set once an update keeps the motor locked because the previous tonal-daemon needs checking or
     * restoring by hand ([lockedUntilRebootMessage]). Kept in memory, like [updatesBlockedReason].
     */
    internal val manualDaemonRestorePending = AtomicBoolean(false)

    /**
     * Set only by a tree check ([checkDaemonTree]) that found `tonal-daemon` in place; forgotten when an
     * update starts its daemon deploy (its swap may change that).
     */
    private val daemonTreeConfirmed = AtomicBoolean(false)

    /** At most one tree check runs at a time in this process. */
    private val treeCheckRunning = AtomicBoolean(false)

    /** Tree checks run here, off the main thread and off every lock and WEIGHT OFF path. */
    private val treeCheckScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    private val defaultDaemonTreeProbe: suspend () -> RootShell.CommandResult? = {
        RootShell.runWithTimeout(PendingInstall.buildDaemonTreeProbeCommand(), PendingInstall.DAEMON_TREE_PROBE_TIMEOUT_MS)
    }

    /** The tree check's root probe ([PendingInstall.buildDaemonTreeProbeCommand]); tests replace it. */
    @Volatile
    internal var daemonTreeProbe: suspend () -> RootShell.CommandResult? = defaultDaemonTreeProbe

    /** The running tree check, for tests. */
    @Volatile
    internal var treeCheckJob: Job? = null
        private set

    /**
     * What a refusal under the lock until reboot says (a restart can run the boot deploy, which can
     * delete `tonal-daemon.bak`):
     * - a manual daemon restore is pending: [MANUAL_RESTORE_LOCKED_MESSAGE];
     * - the lock is an update's ([PendingInstall.installRebootLock]), or was restored at startup from
     *   the pending-power record, which an update and a Restart / Shut Down share
     *   ([com.swonal.kiosk.util.DevicePower.lockRestoredAtStartup]), and no tree check has found
     *   `tonal-daemon` in place yet: [UNCHECKED_TREE_LOCKED_MESSAGE], right whether or not it is, and a
     *   check starts ([startDaemonTreeCheck]) unless one ran without a clear answer in the last
     *   [TREE_CHECK_RETRY_MS];
     * - otherwise (a Restart / Shut Down of this process, or the tree is confirmed):
     *   [com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE].
     */
    fun lockedUntilRebootMessage(): String {
        val power = com.swonal.kiosk.util.DevicePower
        if (manualDaemonRestorePending.get()) return MANUAL_RESTORE_LOCKED_MESSAGE
        val mayBeAnUpdates = PendingInstall.installRebootLock.get() || power.lockRestoredAtStartup.get()
        if (!mayBeAnUpdates || daemonTreeConfirmed.get()) return power.LOCKED_UNTIL_REBOOT_MESSAGE
        startDaemonTreeCheck()
        return UNCHECKED_TREE_LOCKED_MESSAGE
    }

    /** How long after a check with no clear answer before another starts ([startDaemonTreeCheck]). */
    internal const val TREE_CHECK_RETRY_MS = 30_000L

    /** The tree check's clock (ms); tests replace it. */
    @Volatile
    internal var treeCheckClockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    /** When the last check ended with no clear answer ([PendingInstall.TreeProbe.UNKNOWN]); null if none did. */
    @Volatile
    private var lastUnclearTreeCheckMs: Long? = null

    /**
     * Starts a tree check ([checkDaemonTree]) on [treeCheckScope] unless one runs, or one ended with no
     * clear answer less than [TREE_CHECK_RETRY_MS] ago. Never blocks.
     */
    internal fun startDaemonTreeCheck() {
        val unclearAt = lastUnclearTreeCheckMs
        if (unclearAt != null && treeCheckClockMs() - unclearAt < TREE_CHECK_RETRY_MS) return
        if (!treeCheckRunning.compareAndSet(false, true)) return
        treeCheckJob = treeCheckScope.launch {
            try {
                checkDaemonTree()
            } finally {
                treeCheckRunning.set(false)
            }
        }
    }

    /**
     * Runs [daemonTreeProbe] (within [PendingInstall.DAEMON_TREE_PROBE_TIMEOUT_MS]) and acts on its
     * answer ([PendingInstall.treeProbeAnswer]): `tonal-daemon` in place confirms the tree; missing
     * with its backup there sets [manualDaemonRestorePending]; anything else (no answer, an error)
     * leaves the message [UNCHECKED_TREE_LOCKED_MESSAGE], and the next check starts no sooner than
     * [TREE_CHECK_RETRY_MS] later. Never clears [manualDaemonRestorePending].
     */
    internal suspend fun checkDaemonTree() {
        val answer = try {
            kotlinx.coroutines.withTimeoutOrNull(PendingInstall.DAEMON_TREE_PROBE_TIMEOUT_MS + 1_000L) { daemonTreeProbe() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logWarning("Couldn't check the daemon trees (${e.message})")
            null
        }
        when (PendingInstall.treeProbeAnswer(answer)) {
            PendingInstall.TreeProbe.PRESENT -> daemonTreeConfirmed.set(true)
            PendingInstall.TreeProbe.MISSING -> manualDaemonRestorePending.set(true)
            PendingInstall.TreeProbe.UNKNOWN -> lastUnclearTreeCheckMs = treeCheckClockMs()
        }
    }

    /**
     * The startup toast when the pending-power record can't be read
     * ([com.swonal.kiosk.util.DevicePower.RECORD_UNREADABLE_MESSAGE]). That lock may be an update's,
     * so unless [lockedUntilRebootMessage] says "Tap Restart", it says what that says instead.
     */
    fun recordUnreadableMessage(): String {
        val power = com.swonal.kiosk.util.DevicePower
        val locked = lockedUntilRebootMessage()
        return if (locked == power.LOCKED_UNTIL_REBOOT_MESSAGE) power.RECORD_UNREADABLE_MESSAGE
        else "$RECORD_UNREADABLE_PREFIX $locked"
    }

    /** How [recordUnreadableMessage] begins when the lock may be an update's. */
    internal const val RECORD_UNREADABLE_PREFIX =
        "Swonal couldn't read its power-action record from storage, so weight stays locked until Swonal can read it again."

    /** Serializes [beginDaemonSync] with an update's admission ([claimUpdateUnlessSyncing]). */
    private val daemonSyncLock = Any()

    /** Settings' Sync Local Daemon runs ([beginDaemonSync] .. [endDaemonSync]). Under [daemonSyncLock]. */
    private var daemonSyncRunning = false

    /**
     * Claims Settings' Sync Local Daemon (a forced boot deploy, which can delete `tonal-daemon.bak`),
     * or returns why it is refused now:
     * - an update runs, or the automatic boot deploy may still run ([beginBootDeploy]); a boot deploy
     *   is skipped while a sync or an update runs ([runBootDeploy]), so no two of them start together
     *   (a boot deploy whose `su` timed out may still run later: a known limit);
     * - its daemon handoff or the startup settling of an earlier install runs;
     * - a manual daemon restore is pending ([manualDaemonRestorePending]);
     * - updates are refused until the kiosk restarts ([updatesBlockedUntilRestart]): a new APK that
     *   didn't relaunch, a failed rollback or a deploy that needs a restore may still need the previous
     *   tree in `tonal-daemon.bak`, and a sync that timed out ([endDaemonSync]) may still be running;
     * - the lock until reboot may be an update's ([PendingInstall.installRebootLock] or
     *   [com.swonal.kiosk.util.DevicePower.lockRestoredAtStartup]) and no tree check has found
     *   `tonal-daemon` in place (a check starts, unless one ran without a clear answer in the last
     *   [TREE_CHECK_RETRY_MS]);
     * - another sync runs.
     * A Restart / Shut Down lock of this process, or a confirmed tree, doesn't refuse it. Null: claimed;
     * the caller must call [endDaemonSync] once the deploy has ended.
     */
    fun beginDaemonSync(): String? = synchronized(daemonSyncLock) {
        val blocked = updatesBlockedUntilRestart()
        val refusal = when {
            isUpdateInProgress.get() -> DAEMON_SYNC_UPDATE_RUNNING_MESSAGE
            bootDeployRunning -> DAEMON_SYNC_BOOT_DEPLOY_MESSAGE
            daemonHandoffInProgress.get() || pendingInstallRecoveryRunning() -> DAEMON_SYNC_STARTUP_CHECK_MESSAGE
            manualDaemonRestorePending.get() -> DAEMON_SYNC_RECOVER_FIRST_MESSAGE
            blocked != null ->
                if (blocked == DAEMON_SYNC_TIMED_OUT_MESSAGE) blocked
                else "Daemon sync is off until the Tonal restarts: $blocked."
            (PendingInstall.installRebootLock.get() || com.swonal.kiosk.util.DevicePower.lockRestoredAtStartup.get()) &&
                !daemonTreeConfirmed.get() -> {
                startDaemonTreeCheck()
                DAEMON_SYNC_UNCHECKED_MESSAGE
            }
            daemonSyncRunning -> "The motor daemon is already syncing."
            else -> null
        }
        if (refusal == null) daemonSyncRunning = true
        refusal
    }

    /**
     * Ends a sync claimed by [beginDaemonSync]. The tree is no longer known ([daemonTreeConfirmed] is
     * forgotten): the deploy may have moved it. [timedOut]: its root command was given up on, and
     * Magisk may still run it later, part-way through its `rm` and swap of the daemon trees; then
     * updates and syncs are refused with [DAEMON_SYNC_TIMED_OUT_MESSAGE] until the kiosk restarts.
     */
    fun endDaemonSync(timedOut: Boolean = false) {
        synchronized(daemonSyncLock) {
            // A deploy can end having moved the trees (even one that reports a failure), so the next
            // refusal that needs the tree checks it again.
            daemonTreeConfirmed.set(false)
            if (timedOut) blockUpdatesUntilRestart(DAEMON_SYNC_TIMED_OUT_MESSAGE)
            daemonSyncRunning = false
        }
    }

    /**
     * Run on [kotlinx.coroutines.Dispatchers.IO] once [beginDaemonSync] has claimed the sync (so no update
     * can write a record meanwhile): [DAEMON_SYNC_INSTALL_UNSETTLED_MESSAGE] if the pending-install record
     * in [store] refuses the sync ([PendingInstall.blocksDaemonSync]; a failed read refuses), else null.
     */
    internal fun installRecordSyncRefusal(
        store: PendingInstall.Store,
        bootId: String? = PendingInstall.currentBootId(),
        elapsedMs: Long = PendingInstall.currentElapsedMs()
    ): String? {
        val raw = try {
            store.read()
        } catch (e: Exception) {
            PendingInstall.UNREADABLE
        }
        return if (PendingInstall.blocksDaemonSync(raw, bootId, elapsedMs)) DAEMON_SYNC_INSTALL_UNSETTLED_MESSAGE else null
    }

    /** The automatic boot deploy may still run ([beginBootDeploy] .. [endBootDeploy]). Under [daemonSyncLock]. */
    private var bootDeployRunning = false

    /**
     * Called synchronously by [com.swonal.kiosk.receiver.BootReceiver] before it hands its boot work to
     * a background thread: from here until [endBootDeploy], Settings syncs and updates are refused
     * ([beginDaemonSync], [claimUpdateUnlessSyncing]), so none can start before the boot deploy does.
     */
    fun beginBootDeploy() {
        synchronized(daemonSyncLock) { bootDeployRunning = true }
    }

    /** Ends [beginBootDeploy]: syncs and updates are admitted again. Safe to call more than once. */
    fun endBootDeploy() {
        synchronized(daemonSyncLock) { bootDeployRunning = false }
    }

    /**
     * Runs the automatic boot deploy, [deploy], then ends [beginBootDeploy] (in a finally). [deploy]
     * returns whether its root command timed out; that result isn't used here, since every deploy that
     * ran forgets the tree (below). Skipped, and logged, when a Settings sync or an update already runs
     * (one started before [beginBootDeploy]). That sync or update may deploy a daemon itself: a sync
     * unless it is refused or fails, an update only when its release ships a daemon bundle (the
     * release's, not the one in this APK). Either way, the next boot runs its deploy again.
     * Returns whether it ran.
     *
     * Every boot deploy that ran forgets [daemonTreeConfirmed]: it may have moved the trees, and one whose
     * `su` timed out (Magisk can take over a minute to answer the first one after boot) may still run
     * later. Syncs and updates aren't blocked after a timeout, though: the boot deploy runs `su` on every boot, so a
     * block until restart would hit slow boots routinely, and its late run racing a sync or an update
     * is a known limit.
     */
    fun runBootDeploy(deploy: () -> Boolean): Boolean {
        try {
            val busy = synchronized(daemonSyncLock) { daemonSyncRunning || isUpdateInProgress.get() }
            if (busy) {
                logWarning("Skipped the boot daemon deploy: a daemon sync or an update is already running")
                return false
            }
            try {
                deploy()
            } finally {
                // Whether it finished, failed or timed out, it may have moved the trees: check them again.
                daemonTreeConfirmed.set(false)
            }
            return true
        } finally {
            endBootDeploy()
        }
    }

    internal const val DAEMON_SYNC_BOOT_DEPLOY_MESSAGE =
        "The kiosk is still deploying its motor daemon after boot. Please retry the daemon sync in a minute."

    internal const val BOOT_DEPLOY_RUNNING_UPDATE_MESSAGE =
        "The kiosk is still deploying its motor daemon after boot. Please retry in a minute."

    /**
     * Claims the update ([isUpdateInProgress]) unless a Settings sync or the boot deploy runs; called
     * under the reboot-lock gate ([PendingInstall.RebootLockClaim.admitUpdate]). Null: claimed;
     * otherwise why not.
     */
    internal fun claimUpdateUnlessSyncing(): String? = synchronized(daemonSyncLock) {
        when {
            daemonSyncRunning -> DAEMON_SYNC_RUNNING_UPDATE_MESSAGE
            bootDeployRunning -> BOOT_DEPLOY_RUNNING_UPDATE_MESSAGE
            !isUpdateInProgress.compareAndSet(false, true) -> "An update is already in progress"
            else -> null
        }
    }

    /** Why updates and syncs are refused after a sync timed out ([endDaemonSync]). */
    const val DAEMON_SYNC_TIMED_OUT_MESSAGE =
        "A motor daemon sync didn't finish and may still be running. Wait a minute, then before restarting check " +
            "that /data/swonal/packages/tonal-daemon is there: if only tonal-daemon.bak is, copy it and every " +
            "config.yaml aside and recover first (see \"Recovering tonal-daemon after a failed update\" in the " +
            "README). Then restart the Tonal before updating."

    internal const val DAEMON_SYNC_STARTUP_CHECK_MESSAGE =
        "Finishing the startup update check. Please retry the daemon sync in a moment."

    internal const val DAEMON_SYNC_UPDATE_RUNNING_MESSAGE =
        "An update is running; sync the motor daemon after it has finished."

    internal const val DAEMON_SYNC_RECOVER_FIRST_MESSAGE =
        "Daemon sync is off: it can delete tonal-daemon.bak. First copy tonal-daemon.bak (if it exists) and every " +
            "config.yaml aside, then check or recover the previous tonal-daemon (see \"Recovering tonal-daemon after a " +
            "failed update\" in the README)."

    internal const val DAEMON_SYNC_INSTALL_UNSETTLED_MESSAGE =
        "Daemon sync is off until the Tonal restarts: an update's install in this boot isn't settled (or its record " +
            "can't be read), and a sync can delete tonal-daemon.bak, which may hold the previous daemon. Before " +
            "restarting, check that /data/swonal/packages/tonal-daemon is there: if only tonal-daemon.bak is, copy it " +
            "and every config.yaml aside and recover first (see \"Recovering tonal-daemon after a failed update\" in the README)."

    internal const val DAEMON_SYNC_UNCHECKED_MESSAGE =
        "Daemon sync is off until the kiosk has checked that /data/swonal/packages/tonal-daemon is there (a sync can " +
            "delete tonal-daemon.bak); try again shortly. If only tonal-daemon.bak is there, copy it and every " +
            "config.yaml aside and recover first (see \"Recovering tonal-daemon after a failed update\" in the README)."

    /** What an update says while Settings' Sync Local Daemon runs ([beginDaemonSync]). */
    const val DAEMON_SYNC_RUNNING_UPDATE_MESSAGE = "The motor daemon is syncing. Please retry in a moment."

    /** For tests: forgets the tree check's and the sync's state and restores the probe and clock. */
    internal fun resetDaemonTreeCheckForTest() {
        treeCheckJob = null
        treeCheckRunning.set(false)
        daemonTreeConfirmed.set(false)
        lastUnclearTreeCheckMs = null
        daemonTreeProbe = defaultDaemonTreeProbe
        treeCheckClockMs = { System.nanoTime() / 1_000_000L }
        endDaemonSync()
    }

    /**
     * Under a lock until reboot that may be an update's, until a check confirms `tonal-daemon`:
     * right whether the tree is in place or only its backup is.
     */
    internal const val UNCHECKED_TREE_LOCKED_MESSAGE =
        "Weight is locked until Tonal restarts. Before restarting, check that /data/swonal/packages/tonal-daemon " +
            "is there: if only tonal-daemon.bak is, copy it and every config.yaml aside and recover first (see " +
            "\"Recovering tonal-daemon after a failed update\" in the README). Then tap Restart in Settings, or hold the power button."

    internal const val MANUAL_RESTORE_LOCKED_MESSAGE =
        "The motor stays locked until the Tonal restarts, but don't restart it yet: a restart can delete " +
            "tonal-daemon.bak. First copy tonal-daemon.bak (if it exists) and every config.yaml aside, then " +
            "check or recover the previous tonal-daemon (see \"Recovering tonal-daemon after a failed update\" in the README)."

    private const val ROLLBACK_FAILED_BLOCK_REASON =
        "an earlier update couldn't put the previous tonal-daemon back; its files are kept under /data/swonal/packages " +
            "and /data/adb for manual recovery (see the README)"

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
        locked: Boolean,
        callTimeoutMs: Long = maintenanceLockCallTimeoutMs,
        baseClient: OkHttpClient = getDaemonHttpClient()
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
        val client = baseClient.newBuilder()
            .socketFactory(sockets)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .readTimeout(maintenanceLockReadTimeoutMs, TimeUnit.MILLISECONDS)
            // One total deadline per request: a deadline after reply bytes is an error (it refuses a
            // Restart), one with nothing back is no answer, abandoned (see onFailure).
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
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

    /**
     * [setDaemonMaintenanceLock] with a call timeout of [budgetMs], routed through [maintenanceLockChannel]
     * so cancellation and timeout reconciliation cover requests that may have reached the daemon.
     * The call is closed when [budgetMs] runs out, and at once if the caller is cancelled. Waiting
     * for an earlier request on the wire, and the channel's reconciliation, aren't counted in
     * [budgetMs]: the caller's own deadline bounds those ([PendingInstall.confirmDaemonHandoff]). For the
     * daemon handoff, whose one deadline covers its lock requests
     * ([PendingInstall.confirmDaemonHandoff]). False if [budgetMs] is already spent, or on no
     * answer, an error answer, or a timeout.
     */
    internal suspend fun setDaemonMaintenanceLockWithin(
        localDaemonUrl: String,
        locked: Boolean,
        budgetMs: Long,
        client: OkHttpClient = getDaemonHttpClient()
    ): Boolean {
        if (budgetMs <= 0L) return false
        return maintenanceLockChannel.request(localDaemonUrl, locked) { url, wantLocked ->
            sendMaintenanceLockRequest(url, wantLocked, callTimeoutMs = budgetMs, baseClient = client)
        } == LockAnswer.ACKNOWLEDGED
    }

    /** The call timeout of one lock request of the handoff's lock keeper ([keeperLock]); its cancellation bounds the rest. */
    internal const val KEEPER_LOCK_CALL_TIMEOUT_MS = 10_000L

    /**
     * The daemon handoff's lock keeper's request: takes the maintenance lock within
     * [KEEPER_LOCK_CALL_TIMEOUT_MS], and is closed at once when the keeper is cancelled
     * ([setDaemonMaintenanceLockWithin]), so stopping the keeper at the handoff's deadline doesn't
     * wait for a request in flight.
     */
    internal suspend fun keeperLock(localDaemonUrl: String, client: OkHttpClient = getDaemonHttpClient()): Boolean =
        setDaemonMaintenanceLockWithin(localDaemonUrl, locked = true, budgetMs = KEEPER_LOCK_CALL_TIMEOUT_MS, client = client)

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
     * Which APK is installed, from its stamp before `pm install` ([before]) and now ([now]): unknown
     * if either couldn't be read, so an unreadable stamp never reads as "still the old APK".
     */
    internal fun compareApkStamps(before: String?, now: String?): InstalledApk = when {
        before == null || now == null -> InstalledApk.UNKNOWN
        now != before -> InstalledApk.NEW
        else -> InstalledApk.OLD
    }

    /**
     * Root command that installs the staged APK at [stagedPath] and then removes it. Its exit status
     * is `pm install`'s alone, so a cleanup failure after Android committed the APK doesn't read as a
     * failed install. Only after a successful install does it restart the daemon (if
     * [restartDaemon]) and relaunch the app ([buildRelaunchCommand]), in the background, since
     * replacing the APK stops this process.
     */
    internal fun buildInstallCommand(stagedPath: String, restartDaemon: Boolean): String =
        "rm -rf \"$RELAUNCH_ONCE_DIR\"; pm install -r \"$stagedPath\"; st=\$?; rm -f \"$stagedPath\"; " +
            "if [ \"\$st\" -eq 0 ]; then ${buildRelaunchCommand(restartDaemon)}; fi; " +
            "exit \"\$st\""

    /**
     * What follows an install, in the background: restarts the daemon (if [restartDaemon]) and
     * relaunches the app. Only the first run after an install does anything (it creates
     * [RELAUNCH_ONCE_DIR]), so the install command and [installStagedApk] (which also runs it when
     * the new APK is installed but the install's result was a failure or lost) never restart the
     * daemon twice (a `mkdir` that fails without the directory existing still relaunches). Exits 0
     * either way.
     */
    internal fun buildRelaunchCommand(restartDaemon: Boolean): String {
        val restartPrefix = if (restartDaemon) "${DaemonBundleInstaller.POST_INSTALL_RESTART_SNIPPET}; " else ""
        // Keep a space after '(' so Android 6.0's mksh doesn't lex "((" as arithmetic evaluation.
        return "if mkdir \"$RELAUNCH_ONCE_DIR\" 2>/dev/null || [ ! -d \"$RELAUNCH_ONCE_DIR\" ]; then " +
            "( ${restartPrefix}sleep 1 && am start -n com.swonal.kiosk/.ui.MainActivity >/dev/null 2>&1 &); fi"
    }

    /**
     * Root command that prints `running` while a `pm install` of [stagedPath] is still running (a
     * process whose arguments include both Package Manager's command class and the staged path) or
     * any `dex2oat` runs (on API 23 Android compiles the new APK inside the install's commit, even
     * after a killed `pm` client is gone), else `idle`. Each scan is one `grep -l` over every
     * `/proc/<pid>/cmdline`, plus one `grep` per match. While the result is `running`, it waits a
     * second and scans again, at most [waitSec] times, and prints the last result, so a long install
     * takes few `su` calls.
     *
     * The path is split in two shell words and `dex2oat` is matched as `dex2oa[t]`, so neither this
     * command's own arguments, `su`'s, nor those of a `grep` it runs ever match. They do hold the
     * command class, after a NUL in `/proc/<pid>/cmdline`, so a scan that finds no process with it
     * at all (no `grep`, or one that stops at a NUL) prints `unknown` instead of `idle`.
     */
    internal fun buildInstallRunningCommand(stagedPath: String, waitSec: Int = INSTALL_RUNNING_WAIT_SEC): String {
        val cut = stagedPath.lastIndexOf('/').coerceAtLeast(1)
        return "a=\"${stagedPath.substring(0, cut)}\"; b=\"${stagedPath.substring(cut)}\"; " +
            "command -v grep >/dev/null 2>&1 || { echo unknown; exit 0; }; n=0; " +
            "while :; do r=unknown; " +
            "for c in \$(grep -lF \"com.android.commands.pm.Pm\" /proc/[0-9]*/cmdline 2>/dev/null); do r=idle; " +
            "if grep -qF -- \"\$a\$b\" \"\$c\" 2>/dev/null; then r=running; break; fi; done; " +
            "if [ \"\$r\" = idle ] && [ -n \"\$(grep -l 'dex2oa[t]' /proc/[0-9]*/cmdline 2>/dev/null)\" ]; then r=running; fi; " +
            "if [ \"\$r\" != running ] || [ \"\$n\" -ge $waitSec ]; then break; fi; " +
            "n=\$((n + 1)); sleep 1; done; echo \"\$r\""
    }

    /** Whether a `pm install` of [stagedPath] is still running ([buildInstallRunningCommand]); null if root can't tell. */
    private suspend fun installStillRunning(stagedPath: String): Boolean? {
        val res = RootShell.runWithTimeout(
            buildInstallRunningCommand(stagedPath),
            INSTALL_RUNNING_WAIT_SEC * 1_000L + INSTALL_RUNNING_CHECK_SLACK_MS
        )
        return when {
            res == null || !res.isSuccess -> null
            res.stdout.trim() == "running" -> true
            res.stdout.trim() == "idle" -> false
            else -> null
        }
    }

    /** True when both sets of signing certificates are present and identical (order ignored). */
    internal fun sameSigners(apk: List<ByteArray>?, installed: List<ByteArray>?): Boolean {
        if (apk.isNullOrEmpty() || installed.isNullOrEmpty()) return false
        return apk.map { it.toList() }.toSet() == installed.map { it.toList() }.toSet()
    }

    /** The PendingIntent of [armRelaunchWithoutRoot] (null with [PendingIntent.FLAG_NO_CREATE] if there is none). */
    private fun relaunchPendingIntent(context: Context, flags: Int): PendingIntent? {
        val intent = Intent().setClassName(context, MAIN_ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(context, RELAUNCH_FALLBACK_REQUEST_CODE, intent, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * (Re)sets an AlarmManager alarm that starts the app [delayMs] from now, without root: the
     * relaunch for when the APK was replaced (which stops this process) but the root relaunch
     * didn't run. Android keeps an app's alarms while it is updated. Setting it again replaces the
     * previous one. If the app is still running, it only brings [MAIN_ACTIVITY] (`singleTask`) to
     * the front. [cancelRelaunchWithoutRoot] removes it.
     */
    private fun armRelaunchWithoutRoot(context: Context, delayMs: Long) {
        runCatching {
            val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarms.setWindow(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                RELAUNCH_FALLBACK_WINDOW_MS,
                relaunchPendingIntent(context, PendingIntent.FLAG_UPDATE_CURRENT) ?: error("no PendingIntent for the relaunch")
            )
        }.onFailure { Log.e(TAG, "Could not schedule the app's relaunch", it) }
    }

    /**
     * Removes the alarm of [armRelaunchWithoutRoot], if there is one: when the install failed or
     * couldn't be settled, and when the app starts fresh outside an update (MainActivity.onCreate),
     * since then it has relaunched.
     */
    fun cancelRelaunchWithoutRoot(context: Context) {
        runCatching {
            val pending = relaunchPendingIntent(context, PendingIntent.FLAG_NO_CREATE) ?: return
            val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarms.cancel(pending)
            pending.cancel()
        }.onFailure { Log.w(TAG, "Could not cancel the app's relaunch", it) }
    }

    /**
     * Runs [installCmd] ([buildInstallCommand]) as root and settles what it did:
     * - Success: [StagedInstallOutcome.Installed] (the command restarts the daemon and relaunches the app).
     * - `su` couldn't start it ([RootShell.EXEC_FAILED]): nothing ran, so the daemon swap is undone.
     * - `pm install` failed ([pmReportedFailure]: `pm`'s own failure status and report): if [installedApk]
     *   (PackageManager) shows the new APK, Android committed it anyway, so the matching new daemon
     *   is kept and [relaunchCmd] is run; if it shows the old one, the daemon swap is undone; if it
     *   can't tell, the outcome is settled as below.
     * - Any other result (e.g. 137 or 143: the `pm` client killed by a signal; 9, 15 or 1 with no
     *   `Failure` report: `su` killed, while Android may still be committing): a new APK counts as
     *   committed as above; otherwise it is settled as below, never undone at once.
     * - Its result was lost ([RootShell.OUTCOME_UNKNOWN], an exception, or no answer within
     *   [INSTALL_TIMEOUT_MS]): for up to [settleWindowMs] (counted both in polls and in real time),
     *   [installedApk] and [installRunning] (a `pm install` of the staged APK, or `dex2oat`, still
     *   running) are checked every [pollMs]. If the APK changes, it counts as committed. The daemon
     *   swap is undone only once every check for [goneGraceMs] found `pm` gone and the APK still the
     *   old one (Android may still be committing an install whose `pm` was killed); a check that
     *   finds `pm` running, or can't tell either, starts that over. If neither is clear in time, the
     *   new daemon is kept ([StagedInstallOutcome.Unsettled]).
     *
     * The relaunch without root ([armRelaunch], with a delay) is set before `pm install` starts
     * and kept [RELAUNCH_FALLBACK_LEAD_MS] ahead every [RELAUNCH_FALLBACK_REARM_MS] until the
     * outcome is settled: replacing the APK stops this process, so it can't be set afterwards. The
     * re-arming has stopped before the outcome is acted on. It is left armed for an installed APK
     * (the relaunched app removes it) and for an unsettled install (which may still commit; the
     * caller keeps it armed, [keepRelaunchArmed]), and removed only for a failed one
     * ([disarmRelaunch]). A committed install
     * whose [relaunchCmd] ([runRelaunch]) can't be started sets it to [RELAUNCH_FALLBACK_SOON_MS] and
     * returns [StagedInstallOutcome.InstalledNotRelaunched]. The daemon swap is undone only if
     * [daemonSwapped]; if undoing it fails before `pm install`, further updates are refused
     * ([blockUpdatesUntilRestart]).
     *
     * The cancellation check right before `pm install` is the commit point. An update cancelled
     * before it (e.g. WEIGHT OFF on the update screen) doesn't install: it throws
     * [CancellationException], after undoing the daemon swap. After it, the install and the steps
     * above run to the end under [NonCancellable], even if a cancel comes meanwhile: a cancel
     * doesn't stop the root `pm install` anyway, and only its settled result says whether the new
     * daemon may stay. The outcome is returned either way; the caller's own cancellation takes
     * effect at its next suspension point.
     */
    internal suspend fun installStagedApk(
        installCmd: String,
        daemonSwapped: Boolean,
        runRoot: suspend (String) -> RootShell.CommandResult? = { RootShell.runWithTimeout(it, INSTALL_TIMEOUT_MS) },
        rollbackDaemon: suspend () -> Boolean = DaemonBundleInstaller::rollbackBackup,
        rollbackTimeoutMs: Long = DaemonBundleInstaller.ROLLBACK_TIMEOUT_MS,
        installedApk: () -> InstalledApk = { InstalledApk.OLD },
        installRunning: suspend () -> Boolean? = { null },
        relaunchCmd: String? = null,
        runRelaunch: suspend (String) -> RootShell.CommandResult? = { RootShell.runWithTimeout(it, RELAUNCH_TIMEOUT_MS) },
        armRelaunch: (delayMs: Long) -> Unit = {},
        disarmRelaunch: () -> Unit = {},
        settleWindowMs: Long = INSTALL_SETTLE_WINDOW_MS,
        pollMs: Long = INSTALL_SETTLE_POLL_MS,
        goneGraceMs: Long = INSTALL_GONE_GRACE_MS
    ): StagedInstallOutcome {
        if (!currentCoroutineContext().isActive) {
            // The APK won't be installed, so the new daemon mustn't stay either. Bound the wait so
            // a hung rollback cannot hold update ownership indefinitely; a timeout counts as an
            // unconfirmed restore (not proof the shell stopped).
            val restored = !daemonSwapped || withContext(NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(rollbackTimeoutMs) {
                    runCatching { rollbackDaemon() }.getOrDefault(false)
                } == true
            }
            if (!restored) {
                blockUpdatesUntilRestart(ROLLBACK_FAILED_BLOCK_REASON)
                throw DaemonBundleInstaller.RestoreFailedCancellation("Update cancelled before pm install; putting the previous daemon back failed")
            }
            throw CancellationException("Update cancelled before pm install")
        }
        return withContext(NonCancellable) {
            // Undispatched: armed before pm install starts, even if runRoot never suspends.
            val keepArmed = launch(start = CoroutineStart.UNDISPATCHED) {
                while (true) {
                    runCatching { armRelaunch(RELAUNCH_FALLBACK_LEAD_MS) }
                    delay(RELAUNCH_FALLBACK_REARM_MS)
                }
            }
            val outcome = try {
                settleInstall(
                    installCmd, daemonSwapped, runRoot, rollbackDaemon, rollbackTimeoutMs, installedApk, installRunning, relaunchCmd,
                    runRelaunch, settleWindowMs, pollMs, goneGraceMs
                )
            } finally {
                // Joined, so an arm already under way can't land after the disarm or the 5 s arm below.
                keepArmed.cancelAndJoin()
            }
            when (outcome) {
                is StagedInstallOutcome.Failed -> runCatching(disarmRelaunch)
                // It may still commit and stop this process: armed a full lead ahead.
                is StagedInstallOutcome.Unsettled -> runCatching { armRelaunch(RELAUNCH_FALLBACK_LEAD_MS) }
                is StagedInstallOutcome.InstalledNotRelaunched -> runCatching { armRelaunch(RELAUNCH_FALLBACK_SOON_MS) }
                is StagedInstallOutcome.Installed -> Unit
            }
            outcome
        }
    }

    /**
     * Moves the relaunch without root ([arm], with a delay) [RELAUNCH_FALLBACK_LEAD_MS] ahead every
     * [RELAUNCH_FALLBACK_REARM_MS] for [windowMs], after an install that couldn't be settled.
     */
    internal suspend fun keepRelaunchArmed(windowMs: Long, arm: (delayMs: Long) -> Unit) {
        var left = windowMs
        while (left > 0) {
            val step = minOf(RELAUNCH_FALLBACK_REARM_MS, left)
            delay(step)
            left -= step
            runCatching { arm(RELAUNCH_FALLBACK_LEAD_MS) }
        }
    }

    /** The part of [installStagedApk] that runs `pm install` and settles its outcome. */
    private suspend fun settleInstall(
        installCmd: String,
        daemonSwapped: Boolean,
        runRoot: suspend (String) -> RootShell.CommandResult?,
        rollbackDaemon: suspend () -> Boolean,
        rollbackTimeoutMs: Long,
        installedApk: () -> InstalledApk,
        installRunning: suspend () -> Boolean?,
        relaunchCmd: String?,
        runRelaunch: suspend (String) -> RootShell.CommandResult?,
        settleWindowMs: Long,
        pollMs: Long,
        goneGraceMs: Long
    ): StagedInstallOutcome {
        val apk = { runCatching(installedApk).getOrDefault(InstalledApk.UNKNOWN) }

        suspend fun committed(res: RootShell.CommandResult): StagedInstallOutcome {
            // The APK is the new one, so the new daemon matches it: keep both.
            val reported = if (res.exitCode == RootShell.OUTCOME_UNKNOWN) "pm install's result was lost" else "pm install reported exit ${res.exitCode}"
            logWarning("$reported, but the new APK is installed")
            if (relaunchCmd == null) return StagedInstallOutcome.Installed
            val relaunch = runCatching { runRelaunch(relaunchCmd) }.getOrNull()
            if (relaunch?.isSuccess == true) return StagedInstallOutcome.Installed
            return StagedInstallOutcome.InstalledNotRelaunched(relaunch?.let { describeRootFailure(it) } ?: "su did not answer")
        }

        suspend fun notInstalled(res: RootShell.CommandResult) =
            StagedInstallOutcome.Failed(
                res,
                daemonRestored = !daemonSwapped || kotlinx.coroutines.withTimeoutOrNull(rollbackTimeoutMs) {
                    runCatching { rollbackDaemon() }.getOrDefault(false)
                } == true
            )

        val res = runCatching { runRoot(installCmd) }.getOrElse {
            RootShell.CommandResult(RootShell.OUTCOME_UNKNOWN, "", it.message ?: "Unknown error")
        }
        /** Waits for a result that can't be read off [unsure] (see [installStagedApk]). */
        suspend fun settle(unsure: RootShell.CommandResult): StagedInstallOutcome {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settleWindowMs)
            val poll = pollMs.coerceAtLeast(1)
            val maxPolls = settleWindowMs / poll
            val gracePolls = goneGraceMs / poll
            var polls = 0L
            // Polls in a row that found pm gone; -1 while it runs or root can't tell.
            var gonePolls = -1L
            var outcome: StagedInstallOutcome? = null
            while (outcome == null) {
                val gone = runCatching { installRunning() }.getOrNull() == false
                // Read after the running check, so a pm seen gone has already updated PackageManager.
                val installed = apk()
                // An unreadable stamp is never counted toward a rollback.
                gonePolls = if (!gone || installed == InstalledApk.UNKNOWN) -1L else if (gonePolls < 0) 0L else gonePolls
                outcome = when {
                    installed == InstalledApk.NEW -> committed(unsure)
                    gonePolls >= gracePolls -> notInstalled(unsure)
                    polls >= maxPolls || System.nanoTime() - deadline >= 0 -> {
                        logWarning("pm install's outcome couldn't be confirmed in time; keeping the new daemon")
                        StagedInstallOutcome.Unsettled(describeRootFailure(unsure))
                    }
                    else -> {
                        delay(poll)
                        polls++
                        if (gonePolls >= 0) gonePolls++
                        null
                    }
                }
            }
            return outcome
        }

        return when {
            res != null && res.isSuccess -> StagedInstallOutcome.Installed
            res != null && res.exitCode == RootShell.EXEC_FAILED -> notInstalled(res)
            res != null && res.exitCode != RootShell.OUTCOME_UNKNOWN -> when (apk()) {
                InstalledApk.NEW -> committed(res)
                // Only pm's own failure report proves nothing more will commit; anything else (a killed
                // client) waits for the same checks as a lost result.
                InstalledApk.OLD -> if (pmReportedFailure(res)) notInstalled(res) else settle(res)
                InstalledApk.UNKNOWN -> settle(res)
            }
            else -> settle(
                res ?: RootShell.CommandResult(
                    RootShell.OUTCOME_UNKNOWN,
                    "",
                    "pm install did not answer within ${TimeUnit.MILLISECONDS.toMinutes(INSTALL_TIMEOUT_MS)} min"
                )
            )
        }
    }

    /** `pm install`'s exit status when Android reported the install failed (API 23's `Pm.runInstall`). */
    internal const val PM_FAILED_EXIT = 1

    /**
     * Whether [res] is `pm`'s own report of a failed install: [PM_FAILED_EXIT] and its `Failure [...]`
     * line. Android 6 may report a `su` killed by a signal as that signal's number (SIGHUP is 1), so
     * the exit status alone doesn't prove it. `pm`'s other exit-1 errors (`Error: ...`, before any
     * install starts) aren't either: they wait out the settle checks before a rollback, which is slower but safe.
     */
    internal fun pmReportedFailure(res: RootShell.CommandResult): Boolean =
        res.exitCode == PM_FAILED_EXIT && (res.stdout.contains("Failure") || res.stderr.contains("Failure"))

    /**
     * What the update screen says when the daemon deploy failed ([DaemonBundleInstaller.DeployResult.Failed]).
     * One that needs the previous tree restored by hand ([DaemonBundleInstaller.DeployResult.Failed.needsRestore])
     * also says to recover before any restart ([MANUAL_RESTORE_LOCKED_MESSAGE]): a restart can run the
     * boot deploy, which can delete `tonal-daemon.bak`.
     */
    internal fun deployFailureMessage(failed: DaemonBundleInstaller.DeployResult.Failed): String =
        when {
            failed.needsRestore -> "Could not update tonal-daemon: ${failed.message}. $MANUAL_RESTORE_LOCKED_MESSAGE"
            failed.retryable -> "Could not update tonal-daemon: ${failed.message}. Please retry."
            else -> "Could not update tonal-daemon: ${failed.message}."
        }

    private fun describeRootFailure(res: RootShell.CommandResult): String =
        res.stderr.ifBlank { res.stdout }.ifBlank { "exit ${res.exitCode}" }

    /** [Log.w] that JVM unit tests (no Android logging) can call. */
    private fun logWarning(message: String) {
        runCatching { Log.w(TAG, message) }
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

        // Require the SHA-256 checksum manifest (uploaded last by release.yml) so the
        // kiosk never reports an update available while the APK, deltas, or daemon bundle
        // are still being published.
        val manifestAsset = assets.firstOrNull { asset ->
            val name = asset["name"].stringOrNull()?.lowercase(Locale.US).orEmpty()
            name == CHECKSUM_MANIFEST_ASSET
        } ?: return UpdateCheckResult.Error("Release $tag is still publishing (missing $CHECKSUM_MANIFEST_ASSET)")
        val manifestUrl = manifestAsset["browser_download_url"].stringOrNull()
            ?.takeIf { isAllowedDownloadUrl(it) }
            ?: return UpdateCheckResult.Error("Blocked untrusted checksum manifest host")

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
        // An earlier process's install must be settled first (its pm install may still be running).
        awaitPendingInstallRecovery()
        // Admitted under the gate the startup recovery decides under ([rebootLockClaim]): never while
        // the motor is locked until reboot by an install.
        // Never while Settings' Sync Local Daemon runs: an update and a sync never run together
        // ([beginDaemonSync]).
        var admissionRefusal: String? = null
        when (
            rebootLockClaim.admitUpdate(recoveryRunning = { pendingInstallRecovery.current?.isActive == true }) {
                admissionRefusal = claimUpdateUnlessSyncing()
                admissionRefusal == null
            }
        ) {
            PendingInstall.UpdateAdmission.ADMITTED -> Unit
            PendingInstall.UpdateAdmission.RECOVERY_RUNNING ->
                return@withContext UpdateInstallResult.Failed(RECOVERY_RUNNING_UPDATE_MESSAGE)
            PendingInstall.UpdateAdmission.ALREADY_RUNNING ->
                return@withContext UpdateInstallResult.Failed(admissionRefusal ?: "An update is already in progress")
            PendingInstall.UpdateAdmission.LOCKED_UNTIL_REBOOT -> return@withContext UpdateInstallResult.Failed(
                lockedUntilRebootMessage(), retryable = false
            )
        }
        // A Restart / Shut Down owns the motor maintenance lock while it runs, or may be pending until
        // the startup restore is applied. Each side sets its own flag before checking the other's, so
        // they can never both hold the lock.
        com.swonal.kiosk.util.MotorAdmission.updateRefusal()?.let { refusal ->
            isUpdateInProgress.set(false)
            return@withContext UpdateInstallResult.Failed(refusal, retryable = false)
        }
        updatesBlockedUntilRestart()?.let { reason ->
            isUpdateInProgress.set(false)
            return@withContext UpdateInstallResult.Failed(updateBlockedMessage(reason), retryable = false)
        }
        if (daemonHandoffInProgress.get()) {
            isUpdateInProgress.set(false)
            return@withContext UpdateInstallResult.Failed(
                "The last update is still starting the new tonal-daemon; try again in a few minutes.",
                retryable = false
            )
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
        val pendingStore = PendingInstall.store(context)
        var pendingRecorded = false
        // Leave the pending-install record for the kiosk that comes back from a committed APK.
        var keepPendingInstall = false
        // Keep the maintenance lock, but not the update's ownership: until the Tonal restarts, or, for a
        // committed install whose relaunch didn't run, until the handoff confirms the new daemon.
        var keepLockUntilRestart = false
        // The previous daemon tree couldn't be put back: the motor stays locked until reboot, and the
        // pending-install record stays too (marked handed over once the marker is on disk), so a kiosk
        // that starts again in this boot still locks it if the marker couldn't be saved.
        suspend fun keepLockedForManualRestore() {
            // Before the lock: the refusals under it (Weight On, an update, a failed Restart) then say to
            // recover before restarting ([lockedUntilRebootMessage]).
            manualDaemonRestorePending.set(true)
            keepLockUntilRestart = true
            keepPendingInstall = true
            withContext(NonCancellable) { keepMotorLockedUntilReboot(context, localDaemonUrl, pendingStore.takeIf { pendingRecorded }) }
        }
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

            // Durable before anything is swapped or installed, so a kiosk that starts after this one
            // dies (or after the new APK replaces it) knows an install may be under way. Daemon
            // restart is assumed until the deploy says otherwise.
            val stampBefore = installedApkStamp(context)
            pendingRecorded = PendingInstall.write(
                pendingStore, stampBefore, restartDaemon = true, PendingInstall.currentBootId(), PendingInstall.currentElapsedMs()
            )
            if (!pendingRecorded) {
                return@withContext UpdateInstallResult.Failed("Could not record the update before installing it; update aborted")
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
                        // No digest to check the bundle against: refused before it is downloaded (fail closed).
                        val expectedDaemonSha = checksums?.daemonSha256
                        DaemonBundleInstaller.missingDigestRefusal(expectedDaemonSha)?.let { refusal ->
                            runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                            return@withContext UpdateInstallResult.Failed(refusal, retryable = true)
                        }
                        downloadToFile(
                            url = daemonUrl,
                            destFile = daemonTarFile,
                            expectedSizeBytes = update.daemonSizeBytes,
                            onDownloadProgress = { _, _, _ -> }
                        )
                        val actualDaemonSha = ApkDeltaPatcher.computeSha256(daemonTarFile)
                        if (!actualDaemonSha.equals(expectedDaemonSha, ignoreCase = true)) {
                            runCatching { daemonTarFile.delete() }
                            runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                            return@withContext UpdateInstallResult.Failed(
                                "Downloaded tonal-daemon bundle failed SHA-256 verification"
                            )
                        }
                        // The swap may change the daemon trees: a later lock checks them again.
                        daemonTreeConfirmed.set(false)
                        when (val deployRes = DaemonBundleInstaller.deployBundle(daemonTarFile, daemonStageDir)) {
                            is DaemonBundleInstaller.DeployResult.StagedNeedsRestart -> {
                                shouldRestartDaemon = true
                            }
                            is DaemonBundleInstaller.DeployResult.SkippedNotInstalled -> Unit
                            is DaemonBundleInstaller.DeployResult.Failed -> {
                                runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                                if (deployRes.needsRestore) {
                                    // The previous daemon tree needs restoring by hand: no APK alone, no
                                    // other update in this process, and the motor locked until reboot.
                                    blockUpdatesUntilRestart("the previous tonal-daemon needs checking or restoring first (see the README)")
                                    keepLockedForManualRestore()
                                }
                                return@withContext UpdateInstallResult.Failed(
                                    deployFailureMessage(deployRes),
                                    retryable = deployRes.retryable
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

                if (!shouldRestartDaemon) {
                    // No new daemon tree: a kiosk that comes back has no daemon to restart. Require
                    // this correction to reach disk before pm install so the new process won't read
                    // the initial restartDaemon=true and restart an unchanged (or missing) daemon.
                    val clearedRestart = PendingInstall.write(
                        pendingStore, stampBefore, restartDaemon = false, PendingInstall.currentBootId(), PendingInstall.currentElapsedMs()
                    )
                    if (!clearedRestart) {
                        runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                        return@withContext UpdateInstallResult.Failed(
                            "Could not update the pending install record before installing; update aborted"
                        )
                    }
                }

                // The daemon may be swapped by now, and only installStagedApk undoes that: a progress
                // callback that throws (e.g. its screen just closed) mustn't skip it.
                runCatching { onProgress(100, "Installing Swonal v${update.versionName}...") }
                // Step 2: Run pm install synchronously so failures (e.g. signature mismatch) are surfaced;
                // only background the daemon restart + post-install relaunch after pm install succeeds.
                val installCmd = buildInstallCommand(stagedPath, restartDaemon = shouldRestartDaemon)
                val outcome = installStagedApk(
                    installCmd,
                    daemonSwapped = shouldRestartDaemon,
                    installedApk = { compareApkStamps(stampBefore, installedApkStamp(context)) },
                    installRunning = { installStillRunning(stagedPath) },
                    relaunchCmd = buildRelaunchCommand(restartDaemon = shouldRestartDaemon),
                    armRelaunch = { armRelaunchWithoutRoot(context, it) },
                    disarmRelaunch = { cancelRelaunchWithoutRoot(context) }
                )
                val daemonNote = if (shouldRestartDaemon) {
                    " Weight stays locked until the new tonal-daemon is running."
                } else {
                    ""
                }
                when (outcome) {
                    is StagedInstallOutcome.Installed -> {
                        // Keep the maintenance lock and the pending-install record: the relaunched
                        // kiosk confirms the new daemon runs before it releases the lock.
                        keepLockForRelaunch = true
                        keepPendingInstall = true
                        return@withContext UpdateInstallResult.InstalledAndRelaunching
                    }
                    is StagedInstallOutcome.InstalledNotRelaunched -> {
                        Log.e(TAG, "Installed, but the root relaunch failed: ${outcome.detail}")
                        blockUpdatesUntilRestart("Swonal v${update.versionName} was installed, but the kiosk hasn't restarted yet")
                        runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                        // The new APK is in. Hand off to the new daemon here too (the relaunched kiosk
                        // does the same, whichever comes first): restart it once, and keep the lock
                        // until it runs from the new tree.
                        keepLockUntilRestart = true
                        keepPendingInstall = true
                        startDaemonHandoff(context, localDaemonUrl, restartDaemon = shouldRestartDaemon)
                        return@withContext UpdateInstallResult.Failed(
                            "Swonal v${update.versionName} was installed, but the kiosk could not relaunch itself " +
                                "(${outcome.detail}); it reopens in a few seconds.$daemonNote",
                            retryable = false
                        )
                    }
                    is StagedInstallOutcome.Unsettled -> {
                        // pm may still be reading the staged APK: leave it. Android may still replace
                        // this app, so the motor stays locked until the Tonal restarts, as after a
                        // Restart that didn't take the device down: persisted, re-taken if the daemon
                        // restarts, restored by a recreated or restarted kiosk, and Restart can still
                        // be tapped. That state also refuses further updates.
                        Log.e(TAG, "pm install's result was lost: ${outcome.detail}")
                        keepLockUntilRestart = true
                        // The pending-install record stays (marked handed over once the reboot lock is on
                        // disk): a later kiosk process in this boot still finds it, keeps the motor locked
                        // and keeps the relaunch armed while this install may still commit.
                        keepPendingInstall = true
                        // One settlement the update screen's cancel can't cut short (see settleUnsettledInstall).
                        PendingInstall.settleUnsettledInstall(
                            handOver = { keepMotorLockedUntilReboot(context, localDaemonUrl, pendingStore.takeIf { pendingRecorded }) },
                            keepArmed = {
                                unsettledInstallMayCommit.set(true)
                                backgroundScope.launch {
                                    keepRelaunchArmed(UNSETTLED_RELAUNCH_WINDOW_MS) { armRelaunchWithoutRoot(context, it) }
                                }
                            }
                        )
                        return@withContext UpdateInstallResult.Failed(
                            "Could not confirm whether Swonal v${update.versionName} was installed (${outcome.detail}). " +
                                "${com.swonal.kiosk.util.DevicePower.LOCKED_UNTIL_REBOOT_MESSAGE} " +
                                "Then check the version in Settings." +
                                if (shouldRestartDaemon) {
                                    " The new tonal-daemon was kept; if Settings still shows v${BuildConfig.VERSION_NAME}, " +
                                        "copy /data/swonal/packages/tonal-daemon.bak and /data/adb/98-swonal-daemon.sh.bak aside " +
                                        "before restarting or installing the update again, since a retry replaces the backup."
                                } else {
                                    ""
                                },
                            retryable = false
                        )
                    }
                    is StagedInstallOutcome.Failed -> {
                        val errDetail = describeRootFailure(outcome.result)
                        Log.e(TAG, "Root pm install failed: $errDetail")
                        runCatching { RootShell.run("rm -f \"$stagedPath\"") }
                        val restoreNote = if (outcome.daemonRestored) {
                            ""
                        } else {
                            blockUpdatesUntilRestart(ROLLBACK_FAILED_BLOCK_REASON)
                            keepLockedForManualRestore()
                            // Recover first: a restart can run the boot deploy, which can delete tonal-daemon.bak.
                            " (putting the previous tonal-daemon back failed too; its files are kept under " +
                                "/data/swonal/packages and /data/adb). $MANUAL_RESTORE_LOCKED_MESSAGE"
                        }
                        return@withContext UpdateInstallResult.Failed(
                            "Install failed: $errDetail$restoreNote",
                            retryable = outcome.daemonRestored
                        )
                    }
                }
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
            // Cancelled, and undoing the daemon swap failed: locked as for a deploy that needs restoring.
            if (e is DaemonBundleInstaller.RestoreFailedCancellation) keepLockedForManualRestore()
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
            // Settled (failed, refused before pm install, or handed to the reboot lock): nothing pending.
            if (pendingRecorded && !keepPendingInstall) runCatching { pendingStore.clear() }
            if (!keepLockForRelaunch) {
                // Never while the motor is locked until reboot by an install ([rebootLockClaim]).
                withContext(NonCancellable) {
                    rebootLockClaim.finishUpdate(
                        unlock = {
                            if (maintenanceLockAttempted && !keepLockUntilRestart) {
                                setDaemonMaintenanceLock(localDaemonUrl, locked = false)
                            }
                        },
                        finished = { isUpdateInProgress.set(false) }
                    )
                }
            }
        }
    }

    /**
     * Keeps the motor maintenance lock (already held by this update) until the device reboots, the
     * same way a Restart that didn't take the device down does ([com.swonal.kiosk.util.DevicePower]):
     * a persisted marker that a recreated or restarted kiosk restores, the lock re-taken while it is
     * set, and kiosk engage requests refused. Restart can still be tapped in that state.
     * [pending]'s record is marked handed over once the marker is on disk, and kept
     * ([PendingInstall.handOverToRebootLock]): the install may still commit.
     */
    private suspend fun keepMotorLockedUntilReboot(context: Context, daemonUrl: String, pending: PendingInstall.Store?) {
        val power = com.swonal.kiosk.util.DevicePower
        PendingInstall.installRebootLock.set(true)
        power.actionInProgress.set(true)
        if (!PendingInstall.handOverToRebootLock(pending) { power.markLockedUntilReboot(context) }) {
            Log.e(TAG, "Couldn't save the locked-until-reboot marker; keeping the pending-install record")
        }
        val repository = (context.applicationContext as? com.swonal.kiosk.SwonalApp)?.repository
        repository?.holdEngageBlockForPowerAction()
        withContext(NonCancellable + Dispatchers.Main) { power.keepLockedUntilReboot(daemonUrl) }
    }

    /**
     * The fallback system installer's end, when the user came back without the install replacing
     * this process: unlocks the motor (unless it is locked until reboot by an install) and
     * clears update ownership, under the same gate as [downloadAndInstall]'s own end.
     */
    suspend fun finishFallbackInstall(localDaemonUrl: String) {
        withContext(NonCancellable) {
            rebootLockClaim.finishUpdate(
                unlock = { setDaemonMaintenanceLock(localDaemonUrl, locked = false) },
                finished = { isUpdateInProgress.set(false) }
            )
        }
    }

    /**
     * Call at startup on the main thread, before anything may release the motor maintenance lock.
     * Settles an install a previous process left pending ([PendingInstall]), reading and writing
     * its records on [Dispatchers.IO], then acting on the main thread:
     * - none, or one from an earlier boot (forgotten): nothing pending;
     * - the new APK runs: [startDaemonHandoff], which keeps the lock until the daemon runs from the
     *   new tree; or, if this boot's reboot marker is on disk (it keeps the motor locked), or the
     *   record was already handed over to the reboot lock and the marker reads as not marked for this
     *   boot (then nothing here locks the motor), the record is cleared: the install committed. A
     *   handed-over record whose marker can't be read is locked until reboot as below, which tries to
     *   write the marker again;
     * - the old APK (or an unreadable one) runs, in the same boot: `pm install` may still be
     *   running, so the motor is locked until reboot here (unless an update or handoff is
     *   already running when the recovery decides, under [rebootLockClaim]: then the record is
     *   left to it, unread), and the persisted marker that
     *   `restoreLockedUntilReboot` reads is saved; the record stays, marked handed over, as the
     *   evidence that the install may still commit. So the relaunch fallback alarm is kept armed,
     *   as for an unsettled install in this process, here and in any later process of this boot.
     * On a [freshStart] (no saved activity state), the relaunch alarm is cancelled once this shows no
     * install can still replace the process, and no update in this process may. Returns the job;
     * the startup release joins it, an update waits for it ([awaitPendingInstallRecovery]), and a
     * Restart / Shut Down is refused while it runs ([pendingInstallRecoveryRunning]). A recreated
     * activity that calls it while it runs gets the running job, not a second one.
     */
    fun recoverPendingInstall(context: Context, daemonUrl: String, freshStart: Boolean): Job {
        val appContext = context.applicationContext
        return pendingInstallRecovery.start {
            backgroundScope.launch { restorePendingInstall(appContext, daemonUrl, freshStart) }
        }
    }

    private suspend fun restorePendingInstall(context: Context, daemonUrl: String, freshStart: Boolean) {
        // After the Restart / Shut Down restore (one per process, shared with MainActivity): it reads
        // and may clear the record an install's reboot lock writes too, and sets `actionInProgress`
        // for a pending power action, which a handoff's release must see. If it fails, MainActivity
        // keeps its startup gate (weight, updates and power actions refused) and releases nothing:
        // this settles nothing either, and the next kiosk process tries again.
        try {
            com.swonal.kiosk.util.DevicePower.restoreAtStartup(context).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "The startup power-state restore failed; leaving the pending install for the next start", e)
            return
        }
        // Decided under the gate an update's admission and final unlock take ([rebootLockClaim]): no
        // update starts while the record is read, so it is never a running update's own, and none
        // runs or unlocks under a lock until reboot decided here. One running already gets the record.
        val (store, raw, decision) = rebootLockClaim.decide(
            busy = { isUpdateInProgress.get() || daemonHandoffInProgress.get() },
            locksUntilReboot = { decided: Triple<PendingInstall.Store, String?, PendingInstall.Startup> ->
                decided.third == PendingInstall.Startup.LOCK_UNTIL_REBOOT
            }
        ) { withContext(Dispatchers.IO) {
            val store = PendingInstall.store(context)
            // A read that keeps failing reads as an unreadable record (locked), never as no record. A
            // malformed record is re-stamped with this boot, so it locks this boot only.
            val raw = PendingInstall.restampMalformed(
                store, PendingInstall.readForStartup(store), PendingInstall.currentBootId(), PendingInstall.currentElapsedMs()
            )
            val record = PendingInstall.decode(raw)
            val sameBoot = record != null &&
                PendingInstall.sameBoot(record, PendingInstall.currentBootId(), PendingInstall.currentElapsedMs())
            val installed = record?.let { compareApkStamps(it.stampBefore, installedApkStamp(context)) } ?: InstalledApk.UNKNOWN
            // This boot's reboot marker as it is on disk (not the in-memory flag, set also when writing it failed).
            // One that can't be read never clears a committed install: it gets the handoff, or stays locked
            // until reboot if it was already handed over.
            val marker = com.swonal.kiosk.util.DevicePower.rebootMarker(context)
            Triple(
                store, raw,
                PendingInstall.decideAtStartup(
                    record, sameBoot, installed,
                    rebootLocked = marker == com.swonal.kiosk.util.DevicePower.RebootMarker.MARKED,
                    markerUnknown = marker == com.swonal.kiosk.util.DevicePower.RebootMarker.UNKNOWN
                )
            )
        } } ?: return
        val record = PendingInstall.decode(raw)
        if (freshStart &&
            PendingInstall.relaunchAlarmMayBeCancelled(decision, isUpdateInProgress.get(), unsettledInstallMayCommit.get())
        ) {
            // The app relaunched and no install can still replace it: the fallback alarm isn't needed.
            cancelRelaunchWithoutRoot(context)
        }
        when (decision) {
            PendingInstall.Startup.NONE -> Unit
            // Only the record inspected above: never a newer install's.
            PendingInstall.Startup.CLEAR -> withContext(Dispatchers.IO) { PendingInstall.clearIfUnchanged(store, raw) }
            PendingInstall.Startup.LOCK_UNTIL_REBOOT -> {
                // installRebootLock is already set ([rebootLockClaim]'s decide): no update starts or unlocks now.
                Log.e(TAG, "An earlier kiosk process didn't settle its update, or this boot's reboot marker can't be read; keeping the motor locked until reboot")
                val power = com.swonal.kiosk.util.DevicePower
                power.actionInProgress.set(true)
                // That install may still commit and replace this process: keep the relaunch armed
                // (once per process, also if a recreated activity finds the record again). Armed at
                // once: the alarm that opened this kiosk may be the one-shot fallback, already spent.
                // Armed also for a committed install whose marker couldn't be read, where it isn't
                // needed; harmless: it fires once, at most about UNSETTLED_RELAUNCH_WINDOW_MS +
                // RELAUNCH_FALLBACK_LEAD_MS later (RELAUNCH_FALLBACK_LEAD_MS after its last re-arm),
                // and only reopens or fronts the kiosk.
                if (unsettledInstallMayCommit.compareAndSet(false, true)) {
                    runCatching { armRelaunchWithoutRoot(context, RELAUNCH_FALLBACK_LEAD_MS) }
                    backgroundScope.launch {
                        keepRelaunchArmed(UNSETTLED_RELAUNCH_WINDOW_MS) { armRelaunchWithoutRoot(context, it) }
                    }
                }
                // Held in this process even if the marker doesn't reach the disk (then
                // restoreLockedUntilReboot finds nothing, and the record stays for the next process).
                val repository = (context.applicationContext as? com.swonal.kiosk.SwonalApp)?.repository
                repository?.holdEngageBlockForPowerAction()
                // Set before the keeper starts: it runs only while this is set (the marker sets it too).
                power.lockedUntilReboot.set(true)
                power.keepLockedUntilReboot(daemonUrl)
                val marked = withContext(Dispatchers.IO) {
                    PendingInstall.handOverToRebootLock(store) { power.markLockedUntilReboot(context) }
                }
                if (!marked) Log.e(TAG, "Couldn't save the locked-until-reboot marker; keeping the pending-install record")
                // After the lock, and off this path: an earlier process may have died while its swap or
                // rollback ran, leaving the previous tree to recover by hand. Until a check finds the tree,
                // the refusals say to check first ([lockedUntilRebootMessage]); this one starts it early.
                startDaemonTreeCheck()
            }
            PendingInstall.Startup.HANDOFF ->
                if (PendingInstall.runsHandoffAtStartup(com.swonal.kiosk.util.DevicePower.lockedUntilReboot.get())) {
                    startDaemonHandoff(context, daemonUrl, record?.restartDaemon ?: true)
                } else {
                    // This process holds a lock until reboot: no handoff, and the record is kept for a
                    // later process of this boot that doesn't hold it ([PendingInstall.runsHandoffAtStartup]).
                    Log.w(TAG, "The motor is locked until reboot; leaving the daemon handoff to a later kiosk start")
                }
        }
    }

    /**
     * After a committed install: keeps the motor maintenance lock (taken again at once whenever
     * the daemon reconnects) and kiosk engaging blocked, requests the daemon restart the root
     * relaunch would have made (once per install), and waits for the daemon to run from the new
     * tree ([PendingInstall.confirmDaemonHandoff], one 2-minute deadline). Runs once per process.
     * The lock is not held continuously on the daemon side: a daemon from before its lock file (#254)
     * keeps it in memory only, so the daemon it restarts may run without it until it is taken again. What holds throughout is kiosk
     * engaging blocked, plus taking the lock again as soon as the daemon answers.
     *
     * The handoff owns the lock ([daemonHandoffInProgress]) until its release is settled:
     * - not confirmed: the motor stays locked until reboot;
     * - confirmed, and a Restart / Shut Down claimed the lock first: the lock and the engage block
     *   are left to it;
     * - confirmed otherwise: the lock is released (retried), and only once
     *   the daemon acknowledges is kiosk engaging allowed again and the pending-install record
     *   cleared. If it never acknowledges, the motor stays locked until reboot (fail-closed: the
     *   kiosk never shows "ready" over a locked daemon), and engaging says to restart the Tonal.
     * A power action that claims the lock during the release waits for it ([awaitDaemonHandoffRelease]).
     */
    fun startDaemonHandoff(context: Context, daemonUrl: String, restartDaemon: Boolean) {
        if (!daemonHandoffInProgress.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val repository = (appContext as? com.swonal.kiosk.SwonalApp)?.repository
        repository?.holdEngageBlockForPowerAction()
        val connected = repository?.localDaemon?.connected
        backgroundScope.launch {
            val keeper = launch {
                com.swonal.kiosk.util.MaintenanceLockKeeper.keep(
                    active = { daemonHandoffInProgress.get() },
                    // Closed at once when the keeper is stopped, also at the handoff's deadline.
                    lock = { keeperLock(daemonUrl) },
                    daemonConnected = connected
                )
            }
            val confirmed = try {
                PendingInstall.confirmDaemonHandoff(
                    restartDaemon = restartDaemon,
                    requestRestart = { budgetMs ->
                        RootShell.runWithTimeout(
                            PendingInstall.buildDaemonRestartOnceCommand(),
                            minOf(budgetMs, PendingInstall.RESTART_REQUEST_TIMEOUT_MS)
                        )
                    },
                    daemonTree = { budgetMs ->
                        PendingInstall.parseDaemonTree(
                            RootShell.runWithTimeout(
                                PendingInstall.buildDaemonTreeCommand(),
                                minOf(budgetMs, PendingInstall.RESTART_REQUEST_TIMEOUT_MS)
                            )?.takeIf { it.isSuccess }?.stdout
                        )
                    },
                    // Closed when the budget left runs out, or when the deadline cancels it.
                    daemonLocked = { budgetMs -> setDaemonMaintenanceLockWithin(daemonUrl, locked = true, budgetMs = budgetMs) }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "The daemon handoff failed", e)
                false
            }
            val power = com.swonal.kiosk.util.DevicePower
            val store = PendingInstall.store(appContext)
            if (!confirmed) {
                Log.e(TAG, "The new tonal-daemon wasn't confirmed running; keeping the motor locked until reboot")
                val marked = PendingInstall.lockUntilRebootAfterHandoff(
                    holdLocked = {
                        power.actionInProgress.set(true)
                        power.lockedUntilReboot.set(true)
                        // Both keepers lock; the handoff's stops below.
                        power.keepLockedUntilReboot(daemonUrl)
                    },
                    // Marked handed over once the marker is on disk (a later process then clears it);
                    // left as it was otherwise, so a later process retries the handoff.
                    saveMarker = {
                        withContext(Dispatchers.IO) {
                            PendingInstall.handOverToRebootLock(store) { power.markLockedUntilReboot(appContext) }
                        }
                    },
                    stopKeeper = { keeper.cancelAndJoin() },
                    finished = { daemonHandoffInProgress.set(false) }
                )
                if (!marked) Log.e(TAG, "Couldn't save the locked-until-reboot marker; keeping the pending-install record")
                return@launch
            }
            // Confirmed: release the lock under the handoff's ownership ([PendingInstall.ReleaseGate]).
            handoffRelease.release(
                prepare = { keeper.cancelAndJoin() },
                powerActionOwns = { power.actionInProgress.get() },
                unlock = { setDaemonMaintenanceLock(daemonUrl, locked = false) },
                finished = { daemonHandoffInProgress.set(false) }
            ) { outcome ->
                when (outcome) {
                    // The power action takes the lock itself, and releases it and kiosk engaging.
                    PendingInstall.Release.LEFT_TO_POWER_ACTION -> withContext(Dispatchers.IO) { runCatching { store.clear() } }
                    PendingInstall.Release.RELEASED -> {
                        // A power action claimed during the release holds its own engage block.
                        if (!power.actionInProgress.get()) repository?.clearPowerActionEngageBlock()
                        withContext(Dispatchers.IO) { runCatching { store.clear() } }
                    }
                    PendingInstall.Release.NOT_ACKNOWLEDGED -> {
                        Log.e(TAG, "The daemon didn't acknowledge the maintenance unlock; keeping the motor locked until reboot")
                        power.actionInProgress.set(true)
                        repository?.holdEngageBlockForPowerAction()
                        power.lockedUntilReboot.set(true)
                        power.keepLockedUntilReboot(daemonUrl)
                        val marked = withContext(Dispatchers.IO) {
                            PendingInstall.handOverToRebootLock(store) { power.markLockedUntilReboot(appContext) }
                        }
                        if (!marked) Log.e(TAG, "Couldn't save the locked-until-reboot marker; keeping the pending-install record")
                    }
                }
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
