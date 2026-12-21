package com.swonal.kiosk.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.ui.MainActivity
import com.swonal.kiosk.util.BoundedShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Ensures Swonal Kiosk takes priority on tablet boot: leaves Tonal's lock-task mode, optionally
 * keeps Wi-Fi ADB on, and hands the motor to the Swonal daemon only when it is installed and
 * "Take over motor on boot" is on. The decision itself lives in [BootPlanner], the step order in
 * [BootSequence].
 *
 * The broadcast is deliberately NOT held open (no goAsync) for the root work: on a Tonal V1 the
 * first `su` after BOOT_COMPLETED can block for over 60 s while Magisk finishes boot, which
 * exceeds the background broadcast timeout and gets the process killed (ANR) before the kiosk
 * opens. Instead the kiosk is launched first, which keeps the process in the foreground, and the
 * root commands run afterwards with a time limit each. [BootSequence] launches the kiosk again
 * when they are done, so Tonal's launcher can't leave Android's home screen in front. While they
 * run, [BootMotorGate] refuses any switch to Stock Tonal, so the boot takeover and a stock handoff
 * can't both take effect.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Log.i(TAG, "BOOT_COMPLETED received. Launching Swonal, then clearing the Kiosk lock in the background.")
            val appContext = context.applicationContext
            // Before the kiosk opens: no stock handoff may start until the boot motor work is done.
            BootMotorGate.shared.begin()
            launchKiosk(appContext)

            // Now, before the background work: Settings syncs and updates are refused (retry) until
            // the boot deploy has ended, and it is skipped if one already runs.
            com.swonal.kiosk.net.AppUpdateManager.beginBootDeploy()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    BootMotorGate.shared.runBootWork {
                        try {
                            com.swonal.kiosk.net.AppUpdateManager.runBootDeploy { deployBundledDaemonRun(appContext).timedOut }
                            BootSequence(AndroidHost(appContext)).run()
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to initialize Swonal on boot", e)
                        }
                    }
                } finally {
                    com.swonal.kiosk.net.AppUpdateManager.endBootDeploy()
                }
            }
        }
    }

    /** The real [BootSequence.Host]: preferences, `su`, the activity launch and logcat. */
    private class AndroidHost(private val context: Context) : BootSequence.Host {
        private val prefs = SwonalPreferences(context)

        override val takeOverMotor: Boolean get() = prefs.takeOverMotorOnBoot
        override val keepWifiAdb: Boolean get() = prefs.keepWifiAdbOnBoot
        override val stockTonalDisabled: Boolean get() = prefs.stockTonalDisabled

        override fun launchKiosk() = launchKiosk(context)

        override fun su(command: String): BoundedShell.Result =
            BoundedShell.su(command, BootPlanner.ROOT_COMMAND_TIMEOUT_MS)

        override fun pause(ms: Long) = Thread.sleep(ms)

        override fun clearBootMotorOutcome() = prefs.clearBootMotorOutcome()

        override fun recordBootMotorOutcome(outcome: MotorBootOutcome, daemon: DaemonPresence) =
            prefs.recordBootMotorOutcome(outcome, daemon)

        override fun info(message: String) {
            Log.i(TAG, message)
        }

        override fun warn(message: String) {
            Log.w(TAG, message)
        }

        override fun error(message: String) {
            Log.e(TAG, message)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"

        /**
         * Copies the daemon this APK ships (assets/daemon) to the Tonal when the installed copy is
         * missing or different, and installs its Magisk boot script only while "Take over motor on
         * boot" is on (see [DaemonDeployer.deployCommand]). Runs before [BootSequence], so its daemon
         * probe finds a fresh install. Never throws: a failed deploy must not stop the boot hook.
         */
        fun deployBundledDaemon(context: Context, force: Boolean = false): DaemonDeployer.Outcome =
            deployBundledDaemonRun(context, force).outcome

        /** A [deployBundledDaemonRun]: its [outcome], and whether its root command [timedOut] (Magisk may still run it). */
        data class DeployRun(val outcome: DaemonDeployer.Outcome, val timedOut: Boolean)

        /**
         * [deployBundledDaemon], also saying whether its root command timed out. Never throws: an
         * exception once `su` was called reports a timeout (Magisk may still run the command).
         */
        fun deployBundledDaemonRun(
            context: Context,
            force: Boolean = false,
            stageName: String = BOOT_STAGE_NAME
        ): DeployRun = reportingUnfinishedRoot { suCalled -> deploy(context, force, stageName, suCalled) }

        /** The boot deploy's stage under filesDir (a late run after a timeout copies from it). */
        const val BOOT_STAGE_NAME = "daemon-stage"

        /** Settings' Sync Local Daemon stages here, so it never rewrites a stage a late boot deploy copies from. */
        const val SYNC_STAGE_NAME = "daemon-stage-sync"

        /**
         * Runs [deploy], which calls its argument right before it starts its root command. An
         * exception after that reports a timeout, since the command may still run; before it, none.
         */
        internal fun reportingUnfinishedRoot(deploy: (suCalled: () -> Unit) -> DeployRun): DeployRun {
            var suCalled = false
            return try {
                deploy { suCalled = true }
            } catch (e: Exception) {
                runCatching { Log.e(TAG, "Bundled daemon deploy failed", e) }
                DeployRun(DaemonDeployer.Outcome.FAILED, timedOut = suCalled)
            }
        }

        private fun deploy(context: Context, force: Boolean, stageName: String, suCalled: () -> Unit): DeployRun {
            val assets = context.assets
            val hash = assets.open("${DaemonDeployer.ASSET_DIR}/${DaemonDeployer.BUNDLE_HASH_FILE}")
                .bufferedReader().use { it.readText().trim() }
            val stage = java.io.File(context.filesDir, stageName)
            stage.deleteRecursively()
            copyAssetDir(context, DaemonDeployer.ASSET_DIR, stage)
            val takeOver = SwonalPreferences(context).takeOverMotorOnBoot
            val command = DaemonDeployer.deployCommand(
                stage.absolutePath,
                hash,
                takeOverMotor = takeOver,
                force = force
            )
            suCalled()
            val result = BoundedShell.su(
                command,
                BootPlanner.ROOT_COMMAND_TIMEOUT_MS * 2
            )
            val outcome = DaemonDeployer.parseOutcome(result.exitCode, result.stdout, result.timedOut)
            Log.i(TAG, "Bundled daemon deploy (force=$force): $outcome (exit=${result.exitCode}, stdout='${result.stdout}', stderr='${result.stderr}')")
            // After a timeout Magisk may still run the command later: keep the stage it copies from
            // (the next boot replaces it), so it can't copy from a half-deleted one.
            if (!result.timedOut) stage.deleteRecursively()
            return DeployRun(outcome, result.timedOut)
        }

        private fun copyAssetDir(context: Context, assetPath: String, dest: java.io.File) {
            val children = context.assets.list(assetPath).orEmpty()
            if (children.isEmpty()) {
                dest.parentFile?.mkdirs()
                context.assets.open(assetPath).use { input -> dest.outputStream().use { input.copyTo(it) } }
                return
            }
            dest.mkdirs()
            for (child in children) copyAssetDir(context, "$assetPath/$child", java.io.File(dest, child))
        }

        private fun launchKiosk(context: Context) {
            try {
                val launchIntent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(launchIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch Swonal MainActivity on boot", e)
            }
        }
    }
}
