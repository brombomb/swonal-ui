package com.swonal.wear.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Receives messages & file streams pushed from the Android phone companion:
 * - `/swonal/config`: Updates Kiosk URL, API token, and Max HR securely on the watch.
 * - `/swonal/workout/ack`: Confirms a workout was written to Google Health Connect.
 * - `/swonal/apk/install` (ChannelClient): Receives a matching-version Wear OS APK streamed
 *   from the phone and launches the Wear OS package installer.
 */
class WearDataLayerListenerService : WearableListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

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
        serviceScope.launch {
            apkTransferMutex.withLock {
                val channelClient = Wearable.getChannelClient(applicationContext)
                val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
                val tmpFile = File(updatesDir, "swonal-wear-incoming-${UUID.randomUUID()}.apk.tmp")
                val finalFile = File(updatesDir, "swonal-wear-incoming.apk")
                try {
                    channelClient.getInputStream(channel).await().use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_APK_BYTES) {
                                    throw IllegalStateException("Incoming Wear APK exceeds safety size cap")
                                }
                                output.write(buf, 0, n)
                            }
                            output.flush()
                        }
                    }
                    if (!isValidApkFile(tmpFile)) {
                        Log.w(TAG, "Rejected invalid Wear APK stream from phone")
                        runCatching { tmpFile.delete() }
                        return@withLock
                    }
                    runCatching { finalFile.delete() }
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
                    // Always post a tappable high-priority notification so Android's background
                    // activity launch restriction on WearableListenerService never strands the user.
                    postInstallReadyNotification(installIntent)
                    val started = runCatching { startActivity(installIntent) }.isSuccess
                    Log.i(
                        TAG,
                        "Received Wear APK (${finalFile.length()} bytes); notification posted, direct launch=$started"
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to receive or launch pushed Wear APK: ${e.message}")
                    runCatching { tmpFile.delete() }
                } finally {
                    runCatching { channelClient.close(channel).await() }
                }
            }
        }
    }

    private fun postInstallReadyNotification(installIntent: Intent) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                UPDATE_NOTIFICATION_CHANNEL_ID,
                "Swonal App Updates",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(channel)
            val pi = PendingIntent.getActivity(
                applicationContext,
                UPDATE_NOTIFICATION_ID,
                installIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(applicationContext, UPDATE_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Swonal Update Ready")
                .setContentText("Tap to install the pushed Wear OS update")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(UPDATE_NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.w(TAG, "Could not post Wear update notification: ${err.message}")
        }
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

    private companion object {
        const val TAG = "WearDataLayerListener"
        const val MAX_APK_BYTES = 150L * 1024L * 1024L
        const val UPDATE_NOTIFICATION_CHANNEL_ID = "swonal_wear_updates"
        const val UPDATE_NOTIFICATION_ID = 4202
        val apkTransferMutex = Mutex()
    }
}
