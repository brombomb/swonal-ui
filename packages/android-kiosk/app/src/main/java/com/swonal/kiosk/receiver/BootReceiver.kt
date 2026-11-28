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
 * "Take over motor on boot" is on. The decision itself lives in [BootPlanner].
 *
 * The broadcast is deliberately NOT held open (no goAsync) for the root work: on a Tonal V1 the
 * first `su` after BOOT_COMPLETED can block for over 60 s while Magisk finishes boot, which
 * exceeds the background broadcast timeout and gets the process killed (ANR) before the kiosk
 * opens. Instead the kiosk is launched first, which keeps the process in the foreground, and the
 * root commands run afterwards with a time limit each. While they run, [BootMotorGate] refuses
 * any switch to Stock Tonal, so the boot takeover and a stock handoff can't both take effect.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Log.i(TAG, "BOOT_COMPLETED received. Launching Swonal, then clearing the Kiosk lock in the background.")
            val appContext = context.applicationContext
            // Before the kiosk opens: no stock handoff may start until the boot motor work is done.
            BootMotorGate.shared.begin()
            launchKiosk(appContext)

            CoroutineScope(Dispatchers.IO).launch {
                BootMotorGate.shared.runBootWork {
                    try {
                        runBootSequence(appContext)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to initialize Swonal on boot", e)
                    }
                }
            }
        }
    }

    private fun runBootSequence(context: Context) {
        val prefs = SwonalPreferences(context)
        prefs.clearBootMotorOutcome()
        val takeOverMotor = prefs.takeOverMotorOnBoot
        val keepWifiAdb = prefs.keepWifiAdbOnBoot

        // Release any leftover LockTaskMode from TonalLauncher, then launch again in case
        // Tonal's lock-task mode blocked the first launch.
        val exitKiosk = runRoot(BootPlanner.EXIT_TONAL_KIOSK)
        if (exitKiosk.isSuccess) launchKiosk(context)

        val probe = BoundedShell.su(BootPlanner.daemonProbeCommand(), BootPlanner.ROOT_COMMAND_TIMEOUT_MS)
        val daemon = BootPlanner.parseDaemonProbe(probe.exitCode, probe.stdout, probe.timedOut)
        if (daemon == DaemonPresence.UNKNOWN) {
            Log.e(
                TAG,
                "Root shell probe for the Swonal daemon failed (timedOut=${probe.timedOut} after " +
                    "${BootPlanner.ROOT_COMMAND_TIMEOUT_MS} ms limit, exit=${probe.exitCode}, " +
                    "stdout='${probe.stdout}', stderr='${probe.stderr}'). " +
                    if (takeOverMotor) "Not taking over the motor." else "Take over is off: still re-enabling stock."
            )
        } else {
            Log.i(TAG, "Swonal daemon probe: $daemon (${probe.stdout})")
        }

        val plan = BootPlanner.plan(daemon, takeOverMotor, keepWifiAdb)
        Log.i(
            TAG,
            "Boot plan: takeOverMotor=$takeOverMotor keepWifiAdb=$keepWifiAdb daemon=$daemon " +
                "-> motor ${plan.motorOutcome}"
        )
        for (command in plan.afterKioskExit) {
            runRoot(command)
        }
        val outcome = if (plan.motorCommand == null) plan.motorOutcome else confirmMotorState(plan.motorOutcome)
        prefs.recordBootMotorOutcome(outcome, daemon)
    }

    /** Records what the motor state is after the motor command, not what the plan intended. */
    private fun confirmMotorState(planned: MotorBootOutcome): MotorBootOutcome {
        val result = BoundedShell.su(BootPlanner.motorStateCheckCommand(), BootPlanner.ROOT_COMMAND_TIMEOUT_MS)
        val check = BootPlanner.parseMotorStateCheck(result.exitCode, result.stdout, result.timedOut)
        val confirmed = BootPlanner.confirmOutcome(planned, check)
        val detail = "planned=$planned check=$check (timedOut=${result.timedOut}, exit=${result.exitCode}, " +
            "stdout='${result.stdout}', stderr='${result.stderr}') -> motor $confirmed"
        if (confirmed == planned) Log.i(TAG, "Motor state confirmed: $detail") else Log.e(TAG, "Motor state NOT confirmed: $detail")
        return confirmed
    }

    private fun runRoot(command: String): BoundedShell.Result {
        val result = BoundedShell.su(command, BootPlanner.ROOT_COMMAND_TIMEOUT_MS)
        when {
            result.timedOut -> Log.w(
                TAG,
                "Boot command timed out after ${BootPlanner.ROOT_COMMAND_TIMEOUT_MS} ms (Magisk may still run it): $command"
            )
            !result.isSuccess -> Log.w(TAG, "Boot command exited ${result.exitCode}: $command (${result.stderr})")
        }
        return result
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

    companion object {
        private const val TAG = "BootReceiver"
    }
}
