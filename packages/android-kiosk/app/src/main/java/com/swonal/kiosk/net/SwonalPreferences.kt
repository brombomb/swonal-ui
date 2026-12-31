package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.swonal.kiosk.model.RoutineSort
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorBootOutcome
import com.swonal.kiosk.theme.ThemePacks
import com.swonal.kiosk.util.FallbackSecretCipher
import com.swonal.kiosk.util.LocalAesGcmCipher
import com.swonal.kiosk.util.ScreenSleepPolicy
import com.swonal.kiosk.util.SecretCipher
import com.swonal.kiosk.audio.CueVoice
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class SyncMode(val wireValue: String, val label: String) {
    STANDALONE("standalone", "Standalone (On-Device)"),
    SERVER_SYNC("server_sync", "Home / Cloud Server Sync");

    companion object {
        fun fromWire(value: String?): SyncMode =
            if (value == SERVER_SYNC.wireValue) SERVER_SYNC else STANDALONE
    }
}

enum class TelemetryDisplayMode(val wireValue: String, val label: String) {
    ALWAYS("always", "On"),
    OFF("off", "Off");

    fun next(): TelemetryDisplayMode = when (this) {
        ALWAYS -> OFF
        OFF -> ALWAYS
    }

    companion object {
        fun fromWire(value: String?): TelemetryDisplayMode =
            if (value == "off") OFF else ALWAYS
    }
}

/**
 * Preferences store using Android Keystore AES-256-GCM (natively supported from API 23) to encrypt
 * sensitive credentials (`apiToken`, `sessionCookie`, DB secrets) at rest.
 */
class SwonalPreferences(context: Context) {
    internal fun legacyShelf(user: String): com.swonal.kiosk.db.ProgramShelf {
        val prefs = appContext.getSharedPreferences("program_shelf", 0)
        return com.swonal.kiosk.db.ProgramShelf(user,
            prefs.getStringSet("stars_$user",emptySet()).orEmpty().toList(),
            prefs.getString("recent_$user","").orEmpty().split(",").filter { it.isNotEmpty() }.take(20),
            com.swonal.kiosk.db.shelfFilters(Array(8) { prefs.getString("filter_${user}_$it", "").orEmpty() }))
    }

    private val appContext: Context = context.applicationContext ?: context
    private val prefs: SharedPreferences =
        context.getSharedPreferences("swonal_kiosk_prefs", Context.MODE_PRIVATE)
    private val cryptoLock = Any()

    private val keystoreCipher: SecretCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String {
            if (plaintext.isBlank()) return ""
            return ENC_PREFIX + encryptForPref(plaintext)
        }

        override fun decrypt(stored: String): String? {
            if (stored.isBlank()) return null
            if (!stored.startsWith(ENC_PREFIX)) return stored
            return runCatching { decryptFromPref(stored.removePrefix(ENC_PREFIX)) }.getOrNull()
        }
    }

    private val fallbackCipher: SecretCipher by lazy {
        val dir = runCatching { appContext.noBackupFilesDir }.getOrNull() ?: appContext.filesDir
        LocalAesGcmCipher(File(dir, ".swonal_local_aes_key"))
    }

    val secretCipher: SecretCipher = FallbackSecretCipher(
        primary = keystoreCipher,
        fallback = fallbackCipher,
        primaryPrefix = ENC_PREFIX,
        fallbackPrefix = LocalAesGcmCipher.ENC_SW_PREFIX,
        onPrimaryError = { err ->
            Log.w(TAG, "AndroidKeyStore AES-GCM unavailable (${err.javaClass.simpleName}); using local AES-256-GCM fallback")
        }
    )

    init {
        // Seamless upgrade detection: if a pre-Standalone installation explicitly saved a server_url,
        // preserve Home/Cloud Server Sync mode automatically on upgrade; fresh installs boot Standalone.
        if (!prefs.contains(KEY_SYNC_MODE)) {
            val existingServer = prefs.getString(KEY_SERVER_URL, null)?.trim().orEmpty()
            val parsed = existingServer.toHttpUrlOrNull()
            val hasExplicitExternalServer = prefs.contains(KEY_SERVER_URL) &&
                existingServer.isNotEmpty() &&
                parsed != null &&
                !isLoopbackHost(parsed.host)
            val initialMode = if (hasExplicitExternalServer) SyncMode.SERVER_SYNC else SyncMode.STANDALONE
            prefs.edit().putString(KEY_SYNC_MODE, initialMode.wireValue).apply()
        }
    }

    // Snapshot readers hold this monitor while reading the URL and both
    // secrets. A change away and back must also invalidate in-flight calls.
    @Volatile internal var syncGeneration = 0L
        private set

    @set:Synchronized
    var syncMode: SyncMode
        get() = SyncMode.fromWire(prefs.getString(KEY_SYNC_MODE, SyncMode.STANDALONE.wireValue))
        set(value) {
            if (value != syncMode) syncGeneration++
            prefs.edit().putString(KEY_SYNC_MODE, value.wireValue).apply()
        }

    var embeddedPort: Int
        get() = prefs.getInt(KEY_EMBEDDED_PORT, DEFAULT_EMBEDDED_PORT).coerceIn(1024, 65535)
        set(value) {
            prefs.edit().putInt(KEY_EMBEDDED_PORT, value.coerceIn(1024, 65535)).apply()
        }

    /** External Home/Cloud Sync server URL when [syncMode] == [SyncMode.SERVER_SYNC]. */
    @set:Synchronized
    var syncServerUrl: String
        get() {
            val raw = prefs.getString(KEY_SERVER_URL, "")?.trim().orEmpty()
            return if (raw.isEmpty()) "" else normalizeBaseUrl(raw, "")
        }
        set(value) {
            val trimmed = value.trim()
            if (trimmed != syncServerUrl) syncGeneration++
            if (trimmed.isEmpty()) {
                prefs.edit().remove(KEY_SERVER_URL).apply()
            } else {
                prefs.edit().putString(KEY_SERVER_URL, normalizeBaseUrl(trimmed, "")).apply()
            }
        }

    fun hasPendingWorkInStop(server: String): Boolean = prefs.getBoolean("workInStop:$server", false)

    fun setPendingWorkInStop(server: String, pending: Boolean) {
        val editor = prefs.edit()
        if (pending) editor.putBoolean("workInStop:$server", true) else editor.remove("workInStop:$server")
        editor.apply()
    }

    /** Local web host URL for embedded Companion links. */
    val localWebBaseUrl: String
        get() = "http://127.0.0.1:$embeddedPort"

    var serverUrl: String
        get() {
            val configured = syncServerUrl
            return if (syncMode == SyncMode.SERVER_SYNC && configured.isNotBlank()) {
                configured
            } else {
                localWebBaseUrl
            }
        }
        set(value) {
            syncServerUrl = value
        }

    var localDaemonUrl: String
        get() = normalizeLoopbackDaemonUrl(
            prefs.getString(KEY_DAEMON_URL, DEFAULT_DAEMON_URL) ?: DEFAULT_DAEMON_URL
        )
        set(value) {
            val normalized = normalizeLoopbackDaemonUrl(value)
            // One writer at a time, so the comparison and the save can't interleave with another.
            synchronized(com.swonal.kiosk.util.DaemonEndpoint) {
                val changed = normalized != localDaemonUrl
                prefs.edit().putString(KEY_DAEMON_URL, normalized).apply()
                // After the save: a Restart / Shut Down that reads the generation after this uses the
                // new value throughout; one that read it before refuses (see DaemonEndpoint).
                if (changed) com.swonal.kiosk.util.DaemonEndpoint.endpointChanged()
            }
        }

    @set:Synchronized
    var apiToken: String?
        get() = readSecret(KEY_API_TOKEN)
        set(value) {
            if (value != apiToken) syncGeneration++
            writeSecret(KEY_API_TOKEN, value)
        }

    @set:Synchronized
    var sessionCookie: String?
        get() = readSecret(KEY_SESSION_COOKIE)
        set(value) {
            if (value != sessionCookie) syncGeneration++
            writeSecret(KEY_SESSION_COOKIE, value)
        }

    var bugReportWebhookUrl: String?
        get() = readSecret(KEY_BUG_REPORT_WEBHOOK_URL)
        set(value) = writeSecret(KEY_BUG_REPORT_WEBHOOK_URL, value)

    var localHttpsEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOCAL_HTTPS_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_LOCAL_HTTPS_ENABLED, value).apply()
        }

    var experimentalModesEnabled: Boolean
        get() = prefs.getBoolean(KEY_EXPERIMENTAL_MODES_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_EXPERIMENTAL_MODES_ENABLED, value).apply()
        }

    var experimentalModesSyncPending: Boolean
        get() = prefs.getBoolean(KEY_EXPERIMENTAL_MODES_SYNC_PENDING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_EXPERIMENTAL_MODES_SYNC_PENDING, value).apply()
        }

    var lastKnownAuthEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTH_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTH_ENABLED, value).apply()
        }

    var telemetryDisplayMode: TelemetryDisplayMode
        get() = TelemetryDisplayMode.fromWire(prefs.getString(KEY_TELEMETRY_MODE, TelemetryDisplayMode.ALWAYS.wireValue))
        set(value) {
            prefs.edit().putString(KEY_TELEMETRY_MODE, value.wireValue).apply()
        }

    var soundMuted: Boolean
        get() = prefs.getBoolean(KEY_SOUND_MUTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SOUND_MUTED, value).apply()
        }

    /**
     * The Tonal's DEVICE volume as the lifter set it, a `STREAM_MUSIC` index; -1 until the first start
     * saved one. Written through [saveDeviceVolume] by `DeviceVolumeController`, which puts it back
     * whenever Swonal starts or returns to the screen.
     */
    val deviceVolumeIndex: Int
        get() = prefs.getInt(KEY_DEVICE_VOLUME_INDEX, -1)

    /** The last DEVICE volume index above 0 (what unmuting a level of 0 goes back to); -1 = none yet. */
    val deviceVolumeLastAudibleIndex: Int
        get() = prefs.getInt(KEY_DEVICE_VOLUME_LAST_AUDIBLE_INDEX, -1)

    /** The speaker icon's mute: DEVICE volume held at 0 until the lifter taps it again. */
    val deviceVolumeMuted: Boolean
        get() = prefs.getBoolean(KEY_DEVICE_VOLUME_MUTED, false)

    /** Saves the three DEVICE volume values together, so a restart never sees half of a change. */
    fun saveDeviceVolume(index: Int, lastAudibleIndex: Int, muted: Boolean) {
        prefs.edit()
            .putInt(KEY_DEVICE_VOLUME_INDEX, index)
            .putInt(KEY_DEVICE_VOLUME_LAST_AUDIBLE_INDEX, lastAudibleIndex)
            .putBoolean(KEY_DEVICE_VOLUME_MUTED, muted)
            .apply()
    }

    /** The Workout Library's routine sort, remembered on this device (default Newest). */
    var routineSort: RoutineSort
        get() = RoutineSort.fromWire(prefs.getString(KEY_ROUTINE_SORT, null))
        set(value) {
            prefs.edit().putString(KEY_ROUTINE_SORT, value.wireValue).apply()
        }

    /** "Sleep screen after inactivity" in minutes; 0 = Off (default). See [ScreenSleepPolicy]. */
    var screenSleepTimeoutMinutes: Int
        get() = ScreenSleepPolicy.normalizeTimeout(prefs.getInt(KEY_SCREEN_SLEEP_TIMEOUT_MIN, 0))
        set(value) {
            prefs.edit().putInt(KEY_SCREEN_SLEEP_TIMEOUT_MIN, ScreenSleepPolicy.normalizeTimeout(value)).apply()
        }

    /** Preferred screen brightness percentage (5..100, default 85). */
    var screenBrightnessPct: Int
        get() = com.swonal.kiosk.util.ScreenBrightnessControl.clampPercent(
            prefs.getInt(KEY_SCREEN_BRIGHTNESS_PCT, com.swonal.kiosk.util.ScreenBrightnessControl.DEFAULT_PERCENT)
        )
        set(value) {
            prefs.edit()
                .putInt(KEY_SCREEN_BRIGHTNESS_PCT, com.swonal.kiosk.util.ScreenBrightnessControl.clampPercent(value))
                .apply()
        }

    /** Whether Stock Tonal UI & motor service are explicitly disabled system-wide via Admin & System. */
    var stockTonalDisabled: Boolean
        get() = prefs.getBoolean(KEY_STOCK_TONAL_DISABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_STOCK_TONAL_DISABLED, value).apply()
        }

    /**
     * "Turn the screen fully off while sleeping" (default on). Needs root: Sleep then writes 0 to
     * the backlight node instead of stopping at Android's minimum brightness. Without root it has
     * no effect. See [com.swonal.kiosk.util.BacklightOff].
     */
    var screenSleepBacklightOff: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_SLEEP_BACKLIGHT_OFF, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SCREEN_SLEEP_BACKLIGHT_OFF, value).apply()
        }

    /**
     * "Take over motor on boot" (default on). On: at boot, if the Swonal daemon is installed,
     * disable the stock motor service and make /dev/ttyACM0 root-only. Off: re-enable the stock
     * motor service at boot. Read by [com.swonal.kiosk.receiver.BootReceiver] before any UI.
     */
    var takeOverMotorOnBoot: Boolean
        get() = prefs.getBoolean(KEY_BOOT_TAKE_OVER_MOTOR, true)
        set(value) {
            prefs.edit().putBoolean(KEY_BOOT_TAKE_OVER_MOTOR, value).apply()
        }

    /** "Keep Wi-Fi ADB enabled on boot" (default on). Off: the boot hook leaves the adb props alone. */
    var keepWifiAdbOnBoot: Boolean
        get() = prefs.getBoolean(KEY_BOOT_KEEP_WIFI_ADB, true)
        set(value) {
            prefs.edit().putBoolean(KEY_BOOT_KEEP_WIFI_ADB, value).apply()
        }

    /** What the last boot did with the motor; null if the boot hook has not run since this was added. */
    val lastBootMotorOutcome: MotorBootOutcome?
        get() = MotorBootOutcome.fromWire(prefs.getString(KEY_LAST_BOOT_MOTOR_OUTCOME, null))

    val lastBootDaemonPresence: DaemonPresence?
        get() = DaemonPresence.fromWire(prefs.getString(KEY_LAST_BOOT_DAEMON_PRESENCE, null))

    var bootMotorNoticeDismissed: Boolean
        get() = prefs.getBoolean(KEY_BOOT_MOTOR_NOTICE_DISMISSED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BOOT_MOTOR_NOTICE_DISMISSED, value).apply()
        }

    /**
     * Records the boot hook's result and re-shows its notice. Uses commit() because it runs on the
     * boot receiver's background thread just before the receiver finishes.
     */
    fun recordBootMotorOutcome(outcome: MotorBootOutcome, daemon: DaemonPresence) {
        prefs.edit()
            .putString(KEY_LAST_BOOT_MOTOR_OUTCOME, outcome.wireValue)
            .putString(KEY_LAST_BOOT_DAEMON_PRESENCE, daemon.wireValue)
            .putBoolean(KEY_BOOT_MOTOR_NOTICE_DISMISSED, false)
            .commit()
    }

    /** Forgets the previous boot's result at the start of a boot, so a stale notice is never shown. */
    fun clearBootMotorOutcome() {
        prefs.edit()
            .remove(KEY_LAST_BOOT_MOTOR_OUTCOME)
            .remove(KEY_LAST_BOOT_DAEMON_PRESENCE)
            .commit()
    }

    /**
     * Calls [onChange] (on the main thread) whenever the boot hook records or clears its result.
     * Keep the returned listener referenced and pass it to [unregisterBootMotorOutcomeListener]:
     * SharedPreferences holds listeners weakly.
     */
    fun registerBootMotorOutcomeListener(onChange: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_LAST_BOOT_MOTOR_OUTCOME) onChange()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun unregisterBootMotorOutcomeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    var developerMode: Boolean
        get() = prefs.getBoolean(KEY_DEV_MODE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DEV_MODE, value).apply()
        }

    /** Version of the Safety & Liability Notice acknowledged by the user (0 = not yet accepted). */
    var safetyDisclaimerAcceptedVersion: Int
        get() = prefs.getInt(KEY_SAFETY_DISCLAIMER_VERSION, 0)
        set(value) {
            prefs.edit().putInt(KEY_SAFETY_DISCLAIMER_VERSION, value).apply()
        }

    val hasAcceptedSafetyDisclaimer: Boolean
        get() = safetyDisclaimerAcceptedVersion >= CURRENT_SAFETY_DISCLAIMER_VERSION

    var cachedUsersJson: String?
        get() = prefs.getString(KEY_CACHED_USERS, null)
        set(value) {
            prefs.edit().putString(KEY_CACHED_USERS, value).apply()
        }

    var cachedExercisesJson: String?
        get() = prefs.getString(KEY_CACHED_EXERCISES, null)
        set(value) {
            prefs.edit().putString(KEY_CACHED_EXERCISES, value).apply()
        }

    /**
     * Each lifter's workout-screen layout ([com.swonal.kiosk.model.WorkoutLayoutCodec] JSON) by user id,
     * as builds before the users table's `screen_prefs_json` kept it. Read only to move it there
     * ([com.swonal.kiosk.db.SwonalDatabase.importLegacyScreenPrefs]); each moved entry is removed.
     */
    fun workoutLayoutJsonByUser(): Map<String, String> =
        prefs.all.mapNotNull { (key, value) ->
            val userId = key.removePrefix(KEY_WORKOUT_LAYOUT_PREFIX)
            if (key.startsWith(KEY_WORKOUT_LAYOUT_PREFIX) && userId.isNotEmpty() && value is String) userId to value else null
        }.toMap()

    /** Saves a lifter's old-style layout JSON; null removes the entry (once moved to the database). */
    fun setWorkoutLayoutJson(userId: String, json: String?) {
        val key = KEY_WORKOUT_LAYOUT_PREFIX + userId
        prefs.edit().apply { if (json == null) remove(key) else putString(key, json) }.apply()
    }

    /** This kiosk's workout screen layout, by id ([com.swonal.kiosk.model.WorkoutScreenStyle]). Not synced. */
    var workoutScreenLayoutId: String
        get() = com.swonal.kiosk.model.WorkoutScreenStyle.of(prefs.getString(KEY_WORKOUT_SCREEN_LAYOUT, null)).id
        set(value) = prefs.edit().putString(KEY_WORKOUT_SCREEN_LAYOUT, value).apply()

    @Synchronized
    fun clearCredentials() {
        syncGeneration++
        prefs.edit()
            .remove(KEY_API_TOKEN)
            .remove(KEY_SESSION_COOKIE)
            .apply()
    }

    private fun readSecret(key: String): String? {
        val raw = prefs.getString(key, null)?.takeIf { it.isNotBlank() } ?: return null
        if (!raw.startsWith(ENC_PREFIX) && !raw.startsWith(LocalAesGcmCipher.ENC_SW_PREFIX)) {
            // Migrate legacy plaintext value transparently into encrypted storage
            writeSecret(key, raw)
            return raw
        }
        return secretCipher.decrypt(raw)
    }

    private fun writeSecret(key: String, value: String?) {
        val trimmed = value?.trim()
        if (trimmed.isNullOrEmpty()) {
            prefs.edit().remove(key).apply()
            return
        }
        val encoded = runCatching { secretCipher.encrypt(trimmed) }.getOrNull()
        if (encoded != null) {
            prefs.edit().putString(key, encoded).apply()
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = try {
            ks.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (_: UnrecoverableKeyException) {
            runCatching { ks.deleteEntry(KEY_ALIAS) }
            null
        } catch (_: KeyPermanentlyInvalidatedException) {
            runCatching { ks.deleteEntry(KEY_ALIAS) }
            null
        }
        if (existing != null) return existing
        return generateKeystoreKey(256) ?: generateKeystoreKey(128)
            ?: throw IllegalStateException("AndroidKeyStore failed to generate AES-GCM key")
    }

    private fun generateKeystoreKey(keySizeBits: Int): SecretKey? = runCatching {
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        keyGen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(keySizeBits)
                .build()
        )
        keyGen.generateKey()
    }.getOrNull()

    private fun encryptForPref(plaintext: String): String = synchronized(cryptoLock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptFromPref(b64: String): String = synchronized(cryptoLock) {
        val combined = Base64.decode(b64, Base64.NO_WRAP)
        if (combined.size <= 12) throw IllegalArgumentException("Corrupt secret blob")
        val iv = combined.copyOfRange(0, 12)
        val ct = combined.copyOfRange(12, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    // --- Auto-Adjust "First Set Only" (per profile, kiosk-only, Off by default) ---

    fun isAutoAdjustFirstSetOnly(userId: String): Boolean =
        prefs.getBoolean("$KEY_AUTO_ADJUST_FIRST_SET_ONLY_PREFIX$userId", false)

    fun setAutoAdjustFirstSetOnly(userId: String, enabled: Boolean) {
        prefs.edit().putBoolean("$KEY_AUTO_ADJUST_FIRST_SET_ONLY_PREFIX$userId", enabled).apply()
    }

    // --- "Keep Weight Changes" (per profile, kiosk-only, Off by default) ---

    fun isKeepWeightChanges(userId: String): Boolean =
        prefs.getBoolean("$KEY_KEEP_WEIGHT_CHANGES_PREFIX$userId", false)

    fun setKeepWeightChanges(userId: String, enabled: Boolean) {
        prefs.edit().putBoolean("$KEY_KEEP_WEIGHT_CHANGES_PREFIX$userId", enabled).apply()
    }

    // --- Smart Bar total notice (per profile, shown once: BarTotalNotice) ---

    fun isBarTotalNoticeSeen(userId: String): Boolean =
        prefs.getBoolean("$KEY_BAR_TOTAL_NOTICE_SEEN_PREFIX$userId", false)

    fun setBarTotalNoticeSeen(userId: String) {
        prefs.edit().putBoolean("$KEY_BAR_TOTAL_NOTICE_SEEN_PREFIX$userId", true).apply()
    }

    // --- Heart Rate Preferences (per profile + workout checkpoint) ---

    var heartRateDraft: String?
        get() = prefs.getString(KEY_HEART_RATE_DRAFT, null)
        set(value) {
            if (value.isNullOrBlank()) prefs.edit().remove(KEY_HEART_RATE_DRAFT).apply()
            else prefs.edit().putString(KEY_HEART_RATE_DRAFT, value).apply()
        }

    fun getHeartRateMaxHr(userId: String): Int =
        prefs.getInt("$KEY_HR_MAX_PREFIX$userId", 190).coerceIn(110, 230)

    fun setHeartRateMaxHr(userId: String, maxHr: Int) {
        prefs.edit().putInt("$KEY_HR_MAX_PREFIX$userId", maxHr.coerceIn(110, 230)).apply()
    }

    fun getHeartRateZonesCsv(userId: String): String? =
        prefs.getString("$KEY_HR_ZONES_PREFIX$userId", null)

    fun setHeartRateZonesCsv(userId: String, csv: String?) {
        val key = "$KEY_HR_ZONES_PREFIX$userId"
        if (csv.isNullOrBlank()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, csv).apply()
    }

    fun getHeartRateSensor(userId: String): Pair<String, String>? {
        val addr = prefs.getString("$KEY_HR_SENSOR_ADDR_PREFIX$userId", null)?.takeIf { it.isNotBlank() } ?: return null
        val name = prefs.getString("$KEY_HR_SENSOR_NAME_PREFIX$userId", null)?.takeIf { it.isNotBlank() } ?: "Heart rate sensor"
        return addr to name
    }

    fun setHeartRateSensor(userId: String, address: String, name: String) {
        prefs.edit()
            .putString("$KEY_HR_SENSOR_ADDR_PREFIX$userId", address)
            .putString("$KEY_HR_SENSOR_NAME_PREFIX$userId", name)
            .apply()
    }

    fun clearHeartRateSensor(userId: String) {
        prefs.edit()
            .remove("$KEY_HR_SENSOR_ADDR_PREFIX$userId")
            .remove("$KEY_HR_SENSOR_NAME_PREFIX$userId")
            .apply()
    }

    // --- Theme pack (per profile, kiosk only) ---

    /** [userId]'s theme pack id as stored (null = Classic). Unknown ids fall back to Classic where it's used. */
    fun getThemePackId(userId: String): String? =
        runCatching { prefs.getString("$KEY_THEME_PACK_PREFIX$userId", null) }.getOrNull()?.takeIf { it.isNotBlank() }

    /** Saves [userId]'s theme pack; null or Classic removes the key (Classic is the default). */
    fun setThemePackId(userId: String, packId: String?) {
        val key = "$KEY_THEME_PACK_PREFIX$userId"
        if (packId.isNullOrBlank() || packId == ThemePacks.CLASSIC_ID) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, packId).apply()
    }

    /** Every stored theme pack id by user id (values that aren't text are skipped). */
    fun themePackIdsByUser(): Map<String, String> =
        runCatching { prefs.all }.getOrNull().orEmpty().mapNotNull { (key, value) ->
            val userId = key.removePrefix(KEY_THEME_PACK_PREFIX)
            val id = value as? String
            if (key.startsWith(KEY_THEME_PACK_PREFIX) && userId.isNotEmpty() && !id.isNullOrBlank()) userId to id else null
        }.toMap()

    // --- "Spoken Cues" (per profile, kiosk-only, Off by default) ---

    fun isSpokenCues(userId: String): Boolean = prefs.getBoolean("$KEY_SPOKEN_CUES_PREFIX$userId", false)

    fun setSpokenCues(userId: String, enabled: Boolean) {
        prefs.edit().putBoolean("$KEY_SPOKEN_CUES_PREFIX$userId", enabled).apply()
    }

    /** The voice that reads [userId]'s "Spoken Cues". */
    fun cueVoice(userId: String): CueVoice = CueVoice.of(prefs.getString("$KEY_CUE_VOICE_PREFIX$userId", null))

    fun setCueVoice(userId: String, voice: CueVoice) {
        prefs.edit().putString("$KEY_CUE_VOICE_PREFIX$userId", voice.wire).apply()
    }

    /** Where cue voices are recorded: port 8880 of the sync server's machine. Null without a sync server. */
    val cueVoiceServer: HttpUrl?
        get() = cueVoiceServerOf(syncServerUrl)

    // --- Silent Mode (per profile, kiosk-only, never synced) ---

    /** Whether [userId] keeps the Tonal's device volume at 0 while active. Off unless turned on. */
    fun isSilentMode(userId: String): Boolean =
        prefs.getBoolean("$KEY_SILENT_MODE_PREFIX$userId", false)

    /** Stores [userId]'s Silent Mode choice; Off removes the key so the default applies. */
    fun setSilentMode(userId: String, enabled: Boolean) {
        val key = "$KEY_SILENT_MODE_PREFIX$userId"
        if (enabled) {
            prefs.edit().putBoolean(key, true).apply()
        } else {
            prefs.edit().remove(key).apply()
        }
    }
    companion object {
        const val DEFAULT_SERVER_URL = "http://127.0.0.1:3000"
        const val DEFAULT_DAEMON_URL = "http://127.0.0.1:8765"
        const val DEFAULT_EMBEDDED_PORT = 53013
        const val DEFAULT_EMBEDDED_HTTPS_PORT = 53443
        const val CURRENT_SAFETY_DISCLAIMER_VERSION = 1

        private const val TAG = "SwonalPreferences"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "swonal_kiosk_secret_key_v1"
        private const val ENC_PREFIX = "enc_v1:"

        private const val KEY_SYNC_MODE = "sync_mode"
        private const val KEY_EMBEDDED_PORT = "embedded_port"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DAEMON_URL = "local_daemon_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_SESSION_COOKIE = "session_cookie"
        private const val KEY_AUTH_ENABLED = "last_known_auth_enabled"
        private const val KEY_TELEMETRY_MODE = "telemetry_display_mode"
        private const val KEY_SOUND_MUTED = "sound_muted"
        private const val KEY_DEVICE_VOLUME_INDEX = "device_volume_index"
        private const val KEY_DEVICE_VOLUME_LAST_AUDIBLE_INDEX = "device_volume_last_audible_index"
        private const val KEY_DEVICE_VOLUME_MUTED = "device_volume_muted"
        private const val KEY_ROUTINE_SORT = "routine_sort"
        private const val KEY_DEV_MODE = "developer_mode"
        private const val KEY_CACHED_USERS = "cached_users_json"
        private const val KEY_CACHED_EXERCISES = "cached_exercises_json"
        private const val KEY_BUG_REPORT_WEBHOOK_URL = "bug_report_webhook_url"
        private const val KEY_LOCAL_HTTPS_ENABLED = "local_https_enabled"
        private const val KEY_SCREEN_SLEEP_TIMEOUT_MIN = "screen_sleep_timeout_min"
        private const val KEY_SCREEN_SLEEP_BACKLIGHT_OFF = "screen_sleep_backlight_off"
        private const val KEY_SCREEN_BRIGHTNESS_PCT = "screen_brightness_pct"
        private const val KEY_STOCK_TONAL_DISABLED = "stock_tonal_disabled"
        private const val KEY_BOOT_TAKE_OVER_MOTOR = "boot_take_over_motor"
        private const val KEY_BOOT_KEEP_WIFI_ADB = "boot_keep_wifi_adb"
        private const val KEY_LAST_BOOT_MOTOR_OUTCOME = "last_boot_motor_outcome"
        private const val KEY_LAST_BOOT_DAEMON_PRESENCE = "last_boot_daemon_presence"
        private const val KEY_BOOT_MOTOR_NOTICE_DISMISSED = "boot_motor_notice_dismissed"
        private const val KEY_SAFETY_DISCLAIMER_VERSION = "safety_disclaimer_accepted_version"
        private const val KEY_HEART_RATE_DRAFT = "heart_rate_draft_json"
        private const val KEY_AUTO_ADJUST_FIRST_SET_ONLY_PREFIX = "auto_adjust_first_set_only:"
        private const val KEY_KEEP_WEIGHT_CHANGES_PREFIX = "keep_weight_changes:"
        private const val KEY_BAR_TOTAL_NOTICE_SEEN_PREFIX = "bar_total_notice_seen:"
        private const val KEY_HR_MAX_PREFIX = "hr_max_"
        private const val KEY_HR_ZONES_PREFIX = "hr_zones_"
        private const val KEY_HR_SENSOR_ADDR_PREFIX = "hr_sensor_addr_"
        private const val KEY_HR_SENSOR_NAME_PREFIX = "hr_sensor_name_"
        private const val KEY_THEME_PACK_PREFIX = "theme_pack_"
        private const val KEY_SPOKEN_CUES_PREFIX = "spoken_cues:"
        private const val KEY_CUE_VOICE_PREFIX = "cue_voice:"
        private const val CUE_VOICE_PORT = 8880

        internal fun cueVoiceServerOf(syncServerUrl: String): HttpUrl? = syncServerUrl.toHttpUrlOrNull()
            ?.newBuilder()?.username("")?.password("")?.port(CUE_VOICE_PORT)?.encodedPath("/")?.query(null)?.fragment(null)?.build()

        private const val KEY_SILENT_MODE_PREFIX = "silent_mode:"
        private const val KEY_EXPERIMENTAL_MODES_ENABLED = "experimental_modes_enabled"
        private const val KEY_EXPERIMENTAL_MODES_SYNC_PENDING = "experimental_modes_sync_pending"
        private const val KEY_WORKOUT_LAYOUT_PREFIX = "workout_screen_prefs_"
        private const val KEY_WORKOUT_SCREEN_LAYOUT = "workout_screen_layout"

        fun normalizeBaseUrl(raw: String, fallback: String = DEFAULT_SERVER_URL): String {
            val trimmed = raw.trim().removeSuffix("/")
            if (trimmed.isEmpty()) return fallback
            val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                val hostPart = trimmed.substringBefore("/").substringBefore(":").lowercase()
                if (isLoopbackOrPrivateHost(hostPart)) "http://$trimmed" else "https://$trimmed"
            }
            val parsed = withScheme.toHttpUrlOrNull() ?: return fallback
            return parsed.toString().removeSuffix("/")
        }

        /** Enforces loopback-only host for the Phase 3 fail-safe daemon endpoint. */
        fun normalizeLoopbackDaemonUrl(raw: String): String {
            val normalized = normalizeBaseUrl(raw, DEFAULT_DAEMON_URL)
            val parsed = normalized.toHttpUrlOrNull() ?: return DEFAULT_DAEMON_URL
            return if (isLoopbackHost(parsed.host)) normalized else DEFAULT_DAEMON_URL
        }

        fun isLoopbackHost(host: String): Boolean {
            val h = host.lowercase().removePrefix("[").removeSuffix("]")
            return h == "127.0.0.1" || h == "localhost" || h == "::1"
        }

        fun isLoopbackOrPrivateHost(host: String): Boolean {
            val h = host.lowercase().removePrefix("[").removeSuffix("]")
            if (isLoopbackHost(h)) return true
            if (h.endsWith(".local")) return true
            // A hostname starting with a private address can still resolve publicly.
            val octets = h.split('.')
            if (octets.size != 4 || octets.any {
                    val n = it.toIntOrNull()
                    n == null || n !in 0..255 || n.toString() != it
                }) return false
            return octets[0] == "10" || (octets[0] == "192" && octets[1] == "168") ||
                (octets[0] == "172" && octets[1].toInt() in 16..31)
        }

        fun sameOrigin(urlA: String, urlB: String): Boolean {
            val a = urlA.toHttpUrlOrNull() ?: return false
            val b = urlB.toHttpUrlOrNull() ?: return false
            return a.scheme.equals(b.scheme, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                a.port == b.port
        }

        /** Authenticates WebSocket upgrades via headers only (never leaks apiToken in query strings). */
        fun toWebSocketUrl(httpBaseUrl: String): String {
            val normalized = normalizeBaseUrl(httpBaseUrl, DEFAULT_SERVER_URL)
            val wsBase = when {
                normalized.startsWith("https://", ignoreCase = true) ->
                    "wss://${normalized.substring(8)}"
                normalized.startsWith("http://", ignoreCase = true) ->
                    "ws://${normalized.substring(7)}"
                else -> "wss://$normalized"
            }
            return "$wsBase/ws"
        }
    }
}
