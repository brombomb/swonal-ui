package com.swonal.wear.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.swonal.wear.R
import com.swonal.wear.net.WearSecureStore
import com.swonal.wear.service.SwonalWorkoutService
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.WearConnectionConfig
import com.swonal.wear.shared.WearDataPaths
import com.swonal.wear.shared.WorkoutSyncAck
import java.io.File

/**
 * Receives messages & file transfers pushed from the Android phone companion:
 * - `/swonal/config`: Updates Kiosk URL, API token, and Max HR securely on the watch.
 * - `/swonal/workout/ack`: Confirms a workout was written to Google Health Connect.
 * - `/swonal/apk/install` (ChannelClient): Uses Play Services' managed [ChannelClient.receiveFile]
 *   so the transfer survives [WearableListenerService] unbinding, then posts an install notification
 *   (complying with Wear OS 3+ Background Activity Launch restrictions) on [onInputClosed].
 */
class WearDataLayerListenerService : WearableListenerService() {

    override fun onMessageReceived(messageEvent: MessageEvent) {
        val store = WearSecureStore(this)
        val payload = String(messageEvent.data, Charsets.UTF_8)
        when (messageEvent.path) {
            WearDataPaths.CONFIG_PATH -> {
                val incoming = runCatching {
                    SwonalWearJson.decodeFromString(WearConnectionConfig.serializer(), payload)
                }.getOrNull() ?: return
                store.saveConfig(incoming)
                SwonalWorkoutService.notifyConfigUpdated(incoming)
                Log.i(TAG, "Updated Swonal Kiosk config from phone companion")
            }
            WearDataPaths.WORKOUT_ACK_PATH -> {
                val ack = runCatching {
                    SwonalWearJson.decodeFromString(WorkoutSyncAck.serializer(), payload)
                }.getOrNull() ?: return
                store.markWorkoutSynced(ack.workoutId)
                SwonalWorkoutService.notifyWorkoutSynced(ack.workoutId)
                Log.i(TAG, "Confirmed Health Connect sync for workout ${ack.workoutId}")
            }
        }
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != WearDataPaths.APK_INSTALL_CHANNEL_PATH) return
        val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
        val tmpFile = File(updatesDir, TMP_APK_NAME)
        val finalFile = File(updatesDir, FINAL_APK_NAME)
        runCatching { tmpFile.delete() }
        runCatching { finalFile.delete() }
        // Hand the stream off to Google Play Services' out-of-process receiver so the transfer
        // does not get aborted when WearableListenerService unbinds after onChannelOpened returns.
        Wearable.getChannelClient(applicationContext)
            .receiveFile(channel, Uri.fromFile(tmpFile), false)
            .addOnSuccessListener {
                Log.i(TAG, "Started receiving Wear APK update into ${tmpFile.name}")
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Failed to start receiveFile for Wear APK: ${e.message}")
                runCatching { tmpFile.delete() }
                Wearable.getChannelClient(applicationContext).close(channel)
            }
    }

    override fun onInputClosed(
        channel: ChannelClient.Channel,
        closeReason: Int,
        appSpecificErrorCode: Int
    ) {
        if (channel.path != WearDataPaths.APK_INSTALL_CHANNEL_PATH) return
        val channelClient = Wearable.getChannelClient(applicationContext)
        val updatesDir = File(cacheDir, "updates")
        val tmpFile = File(updatesDir, TMP_APK_NAME)
        val finalFile = File(updatesDir, FINAL_APK_NAME)

        try {
            if (closeReason != ChannelClient.ChannelCallback.CLOSE_REASON_NORMAL) {
                Log.w(TAG, "Wear APK transfer closed abnormally (reason=$closeReason, err=$appSpecificErrorCode)")
                runCatching { tmpFile.delete() }
                return
            }
            if (!tmpFile.exists() || tmpFile.length() > MAX_APK_BYTES || !isValidApkFile(tmpFile)) {
                Log.w(TAG, "Rejected invalid or oversized Wear APK from phone (${tmpFile.length()} bytes)")
                runCatching { tmpFile.delete() }
                return
            }
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                runCatching { tmpFile.delete() }
            }
            val contentUri = FileProvider.getUriForFile(
                applicationContext,
                "${applicationContext.packageName}.updateprovider",
                finalFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            postInstallNotification(installIntent)
            // Also attempt direct launch in case the watch app is currently foregrounded.
            runCatching { startActivity(installIntent) }
            Log.i(TAG, "Wear APK update ready (${finalFile.length()} bytes); posted install prompt")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to finalize received Wear APK: ${e.message}")
            runCatching { tmpFile.delete() }
        } finally {
            channelClient.close(channel)
        }
    }

    private fun postInstallNotification(installIntent: Intent) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            UPDATE_NOTIFICATION_CHANNEL_ID,
            "Swonal Updates",
            NotificationManager.IMPORTANCE_HIGH
        )
        nm.createNotificationChannel(channel)
        val pendingIntent = PendingIntent.getActivity(
            this,
            UPDATE_NOTIFICATION_ID,
            installIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, UPDATE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Swonal Wear Update Ready")
            .setContentText("Tap to install the update sent from your phone")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        runCatching { nm.notify(UPDATE_NOTIFICATION_ID, notification) }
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

    companion object {
        private const val TAG = "WearDataLayerListener"
        private const val MAX_APK_BYTES = 100L * 1024L * 1024L
        private const val TMP_APK_NAME = "swonal-wear-incoming.apk.tmp"
        private const val FINAL_APK_NAME = "swonal-wear-incoming.apk"
        private const val UPDATE_NOTIFICATION_CHANNEL_ID = "swonal_wear_updates"
        private const val UPDATE_NOTIFICATION_ID = 4201
    }
}
