package com.swonal.kiosk

import android.app.Application
import android.util.Log
import com.swonal.kiosk.db.recoverExerciseVideoImports
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.server.LocalHttpsListener
import com.swonal.kiosk.server.LocalTlsCertManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.swonal.kiosk.audio.AndroidStreamVolumes
import com.swonal.kiosk.audio.DeviceVolumeController
import com.swonal.kiosk.audio.LibrespotAudioBridge
import com.swonal.kiosk.audio.SwonalSoundEngine
import com.swonal.kiosk.audio.followSilentMode
import com.swonal.kiosk.audio.undoVolumeRaisesWhileHeld
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.net.SwonalTlsFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class SwonalApp : Application(), ImageLoaderFactory {
    lateinit var prefs: SwonalPreferences
        private set
    lateinit var tlsConfig: SwonalTlsConfig
        private set
    lateinit var repository: SwonalRepository
        private set
    lateinit var soundEngine: SwonalSoundEngine
        private set
    lateinit var deviceVolume: DeviceVolumeController
        private set
    lateinit var librespotAudioBridge: LibrespotAudioBridge
        private set
    var embeddedServer: com.swonal.kiosk.server.EmbeddedSwonalServer? = null
        private set
    private lateinit var localHttpsListener: LocalHttpsListener
    private val localHttpsWorker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "swonal-local-https").apply { isDaemon = true }
    }
    val localHttpsConnection get() = localHttpsListener.connection
    private val _localLanIp = MutableStateFlow<String?>(null)
    val localLanIp = _localLanIp.asStateFlow()
    private var nsdAdvertiser: com.swonal.kiosk.server.SwonalNsdAdvertiser? = null
    lateinit var bleHeartRateMonitor: com.swonal.kiosk.heartrate.BleHeartRateMonitor
        private set
    lateinit var mediaStageController: com.swonal.kiosk.media.NativeMediaStageController
        private set
    lateinit var heartRateAutoReconnect: com.swonal.kiosk.heartrate.HeartRateAutoReconnect
        private set

    /**
     * Process-lifetime side effects on the main thread (main process only). Not bound to an activity's
     * lifecycle on purpose: see [followSilentMode]. Immediate, like MainActivity's lifecycleScope, so a state
     * change made on the main thread reaches Silent Mode's hold before a cue sent through the repository's
     * effects (KioskEffect.PlayCue) after it plays.
     */
    private val appScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    override fun onCreate() {
        super.onCreate()
        if (!isMainProcess()) {
            // Non-main helper processes must NOT initialize app-level singletons,
            // sounds, or repository loops.
            return
        }
        // Before anything can take input (the embedded API included): a Restart / Shut Down from an
        // earlier kiosk process may be pending until MainActivity applies the startup restore.
        com.swonal.kiosk.util.MotorAdmission.installStartupGate()
        // Before anything can change who owns the motor (the boot hook runs in this process too).
        val ownership = com.swonal.kiosk.util.OwnershipUncertainty(
            com.swonal.kiosk.util.OwnershipUncertainty.BootScopedPrefsStore(this),
            onMarkerNotSaved = {
                android.util.Log.e("SwonalApp", "Couldn't save a motor ownership record to storage")
            }
        )
        com.swonal.kiosk.util.StockTonalControl.ownershipUncertainty = ownership
        // Read the persisted record off the main thread; until it is read, a Restart without the
        // daemon's answer counts ownership as uncertain, and later checks use memory only.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { ownership.load() }
        prefs = SwonalPreferences(this)
        // Put back the DEVICE volume (and speaker-icon mute) the lifter set; also keeps STREAM_SYSTEM
        // in step with it so system clicks follow the music level.
        deviceVolume = DeviceVolumeController(
            AndroidStreamVolumes(getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager),
            prefs
        ).apply { restore() }
        tlsConfig = SwonalTlsFactory.create(this)
        com.swonal.kiosk.net.AppUpdateManager.configureTls(tlsConfig)
        soundEngine = SwonalSoundEngine(this).apply {
            muted = prefs.soundMuted
        }
        librespotAudioBridge = LibrespotAudioBridge().apply {
            start()
        }
        val localDbFile = getDatabasePath("swonal_local.db")
        fun readAsset(path: String): String? = runCatching {
            assets.open(path).bufferedReader().use { it.readText() }
        }.getOrNull()
        repository = SwonalRepository(
            prefs = prefs,
            tlsConfig = tlsConfig,
            localDbPath = localDbFile.absolutePath,
            mediaRootDir = filesDir,
            // Built-in exercises come from ExerciseCatalog; do not auto-seed demo profiles or routines.
            seedCatalogJson = null,
            exerciseCatalogJson = readAsset(com.swonal.kiosk.db.ExerciseCatalog.ASSET_PATH),
            exerciseLegacySeedJson = readAsset(com.swonal.kiosk.db.ExerciseCatalog.LEGACY_ASSET_PATH)
        )
        repository.localDb.programLibrary.mediaDir = java.io.File(filesDir, "media")
        // UI text follows the theme pack font the screens show: the active lifter's, once the weight
        // is confirmed off (ThemeStyleGate). The safety spine uses fixed Inter.
        com.swonal.kiosk.theme.SwonalFonts.activeFamily = { com.swonal.kiosk.theme.ThemeStyleGate.shown.fontFamily }
        // Silent Mode: hold the DEVICE volume at 0 while the active lifter (or a Work-In partner) has it on;
        // a lifter without it gets the saved level back. After restore() above, so the hold starts from it.
        appScope.followSilentMode(repository.uiStateFlow) { deviceVolume.setSilentHold(it) }
        // ...and keep it there: a raise by a volume key in a window that doesn't consume it, or by another app,
        // is undone as soon as Android reports it.
        undoVolumeRaisesWhileHeld(deviceVolume)
        bleHeartRateMonitor = com.swonal.kiosk.heartrate.BleHeartRateMonitor(
            context = this,
            onSample = { bpm, elapsedMs, sensorName, ownerUserId ->
                repository.recordHeartRateSample(
                    bpm = bpm,
                    elapsedMs = elapsedMs,
                    source = "ble",
                    sensorName = sensorName,
                    explicitUserId = ownerUserId
                )
            },
            onGap = { repository.clearLiveHeartRate(sourceFilter = "ble") },
            onConnected = { address, name, ownerUserId ->
                val uid = ownerUserId?.takeIf { it.isNotBlank() }
                    ?: repository.uiStateFlow.value.activeUser?.id
                    ?: repository.localEngine.getSessionState().activeUserId
                if (!uid.isNullOrBlank()) {
                    prefs.setHeartRateSensor(uid, address, name)
                }
            },
            // A pairing prompt may cover the kiosk only while a fresh frame reads the weight off (unknown
            // or old isn't off) and the screen is awake.
            pairingPromptAllowed = {
                repository.workoutScreenMayChange() && !repository.asleepFlow.value && isScreenOn()
            },
            bringKioskToFront = {
                runCatching {
                    startActivity(
                        android.content.Intent(this, com.swonal.kiosk.ui.MainActivity::class.java).addFlags(
                            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        )
                    )
                }
            },
            nameIsShared = { owner, name ->
                com.swonal.kiosk.heartrate.HrDeviceMatcher.nameShared(
                    owner,
                    name,
                    repository.uiStateFlow.value.users.mapNotNull { user ->
                        prefs.getHeartRateSensor(user.id)?.let { user.id to it.second }
                    }
                )
            }
        )
        val mediaConfigStore = com.swonal.kiosk.media.MediaSourceConfigStore(
            db = repository.localDb,
            cipher = prefs.secretCipher
        )
        val mediaRegistry = com.swonal.kiosk.media.MediaSourceRegistry(
            listOf(
                com.swonal.kiosk.media.YouTubeMediaSource(mediaConfigStore, tlsConfig),
                com.swonal.kiosk.media.PlexMediaSource(mediaConfigStore, tlsConfig),
                com.swonal.kiosk.media.JellyfinMediaSource(mediaConfigStore, tlsConfig),
                com.swonal.kiosk.media.DirectStreamMediaSource(mediaConfigStore)
            )
        )
        mediaStageController = com.swonal.kiosk.media.NativeMediaStageController(
            registry = mediaRegistry,
            configStore = mediaConfigStore,
            backend = com.swonal.kiosk.media.ExoPlayerMediaBackend(this, tlsConfig),
            isWeightEngaged = { repository.isWeightCurrentlyEngaged() }
        )
        heartRateAutoReconnect = com.swonal.kiosk.heartrate.HeartRateAutoReconnect(
            monitor = bleHeartRateMonitor,
            activeUserIdFlow = repository.uiStateFlow.map { it.activeUser?.id },
            activeUserId = { repository.uiStateFlow.value.activeUser?.id },
            asleepFlow = repository.asleepFlow,
            screenOn = ::isScreenOn,
            rememberedSensor = { uid -> prefs.getHeartRateSensor(uid) },
            userDisconnected = prefs::isHeartRateDisconnectedByUser,
            setUserDisconnected = prefs::setHeartRateDisconnectedByUser,
            weightEngaged = { repository.isWeightCurrentlyEngaged() }
        ).also { it.start() }
        startEmbeddedCompanionServer()
    }

    private fun isScreenOn(): Boolean =
        (getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).isInteractive

    private fun isMainProcess(): Boolean {
        val cmdlineName = runCatching {
            java.io.File("/proc/self/cmdline").readText().replace("\u0000", "").trim()
        }.getOrNull()
        if (!cmdlineName.isNullOrEmpty()) {
            return cmdlineName == packageName
        }
        val pid = android.os.Process.myPid()
        val am = getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val proc = am?.runningAppProcesses?.firstOrNull { it.pid == pid }
        return proc?.processName == null || proc.processName == packageName
    }

    /**
     * Isolated, cookie-less OkHttpClient for Coil so external artwork/media fetches
     * (e.g. Spotify CDN i.scdn.co) NEVER receive Swonal auth cookies or Bearer tokens,
     * while still trusting our bundled modern root CAs on Android 6.0 (API 23).
     */
    override fun newImageLoader(): ImageLoader {
        val mediaClient = OkHttpClient.Builder()
            .sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
        return ImageLoader.Builder(this)
            .okHttpClient(mediaClient)
            .components {
                add(SvgDecoder.Factory())
            }
            .crossfade(150)
            .build()
    }

    /**
     * Hardened, cookie-less Coil [ImageLoader] for untrusted external media artwork URLs
     * (YouTube extractors, Plex, Jellyfin): enforces [com.swonal.kiosk.util.UrlSecurity.createSafeDns]
     * (`allowLoopback = false`, permitting RFC1918 LAN) and disables HTTP redirects so crafted
     * extractor thumbnails can never probe loopback services like `:8765`.
     */
    val mediaArtworkImageLoader: ImageLoader by lazy {
        val safeClient = OkHttpClient.Builder()
            .sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
            .dns(com.swonal.kiosk.util.UrlSecurity.createSafeDns(allowLoopback = false))
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        ImageLoader.Builder(this)
            .okHttpClient(safeClient)
            .crossfade(150)
            .build()
    }

    private fun startEmbeddedCompanionServer() {
        val mediaDir = java.io.File(filesDir, "media").apply { mkdirs() }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { repository.localDb.recoverExerciseVideoImports(mediaDir, deleteOrphans = true) }
                .onFailure { Log.w("SwonalApp", "Could not recover exercise video imports", it) }
        }
        fun createServer(
            port: Int,
            caProvider: () -> String?,
            https: Boolean = false,
            authSessions: ConcurrentHashMap<String, EmbeddedSwonalServer.AuthSession> = ConcurrentHashMap()
        ) = EmbeddedSwonalServer(
            repo = repository,
            port = port,
            mediaDir = mediaDir,
            webAssetOpener = { relPath -> runCatching { assets.open("web/$relPath") }.getOrNull() },
            mediaAssetOpener = { name -> runCatching { assets.open("media/$name") }.getOrNull() },
            caCertPemProvider = caProvider,
            secureCompanion = https,
            authSessions = authSessions
        )
        localHttpsListener = LocalHttpsListener(LocalTlsCertManager(java.io.File(filesDir, "tls"))) { material, sessions ->
            createServer(SwonalPreferences.DEFAULT_EMBEDDED_HTTPS_PORT, { material.caPem }, https = true, authSessions = sessions)
        }
        fun createHttpServer(port: Int) = createServer(port, {
            localHttpsConnection.value?.caPem.takeIf { prefs.localHttpsEnabled }
        })

        val preferredPort = SwonalPreferences.DEFAULT_EMBEDDED_PORT
        val primary = runCatching {
            createHttpServer(preferredPort).also { it.startServer() }
        }.getOrElse {
            runCatching { createHttpServer(0).also { it.startServer() } }.getOrNull()
        }
        if (primary != null) {
            embeddedServer = primary
            prefs.embeddedPort = primary.listeningPort
            repository.attachEmbeddedServer(
                primary.listeningPort,
                com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s()
            )
            nsdAdvertiser?.stop()
            nsdAdvertiser = com.swonal.kiosk.server.SwonalNsdAdvertiser(this).also {
                it.start(primary.listeningPort)
            }
        }
        // Observe the same set of interface addresses used by the QR dialog, including
        // secondary LAN interfaces and DHCP renewals on an already connected interface.
        localHttpsWorker.scheduleWithFixedDelay(::refreshLocalHttps, 0, 5, TimeUnit.SECONDS)
    }

    private val httpsGeneration = AtomicLong()
    private var httpsReadyDeadline = 0L
    private val _localHttpsFailed = MutableStateFlow(false)
    val localHttpsFailed = _localHttpsFailed.asStateFlow()

    fun reconfigureLocalHttps(enabled: Boolean) {
        prefs.localHttpsEnabled = enabled
        httpsGeneration.incrementAndGet()
        localHttpsWorker.execute {
            httpsReadyDeadline = 0L
            if (!enabled) localHttpsListener.refresh(false, emptySet())
            refreshLocalHttps()
        }
    }

    private fun refreshLocalHttps() {
        val generation = httpsGeneration.get()
        val enabled = prefs.localHttpsEnabled
        val ips = EmbeddedSwonalServer.discoverLanIpv4s()
        _localLanIp.value = ips.firstOrNull()
        try {
            if (!enabled) {
                httpsReadyDeadline = 0L
            } else if (localHttpsConnection.value == null) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (httpsReadyDeadline == 0L) httpsReadyDeadline = now + 90_000L
                if (now < httpsReadyDeadline && (!localHttpsListener.isClockSet() || ips.isEmpty())) return
            }
            localHttpsListener.refresh(enabled, ips.toSet()) {
                prefs.localHttpsEnabled && httpsGeneration.get() == generation
            }
            _localHttpsFailed.value = false
        } catch (error: Exception) {
            _localHttpsFailed.value = true
            Log.w("SwonalApp", "Could not refresh local Companion HTTPS", error)
        }
    }
}
