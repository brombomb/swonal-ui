package com.swonal.kiosk

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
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
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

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
    var embeddedHttpsServer: com.swonal.kiosk.server.EmbeddedSwonalServer? = null
        private set
    private var nsdAdvertiser: com.swonal.kiosk.server.SwonalNsdAdvertiser? = null
    lateinit var localTlsCertManager: com.swonal.kiosk.server.LocalTlsCertManager
        private set
    lateinit var bleHeartRateMonitor: com.swonal.kiosk.heartrate.BleHeartRateMonitor
        private set
    lateinit var mediaStageController: com.swonal.kiosk.media.NativeMediaStageController
        private set

    /**
     * Process-lifetime side effects on the main thread (main process only). Not bound to an activity's
     * lifecycle on purpose: see [followSilentMode].
     */
    private val appScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }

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
            // Demo profiles, routines and PRs; the built-in exercises come from the catalog.
            seedCatalogJson = readAsset("seed/seed_catalog.json"),
            exerciseCatalogJson = readAsset(com.swonal.kiosk.db.ExerciseCatalog.ASSET_PATH),
            exerciseLegacySeedJson = readAsset(com.swonal.kiosk.db.ExerciseCatalog.LEGACY_ASSET_PATH)
        )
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
        startEmbeddedCompanionServer()
    }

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
        localTlsCertManager = com.swonal.kiosk.server.LocalTlsCertManager(java.io.File(filesDir, "tls"))
        val caProvider = localTlsCaPemProvider
        fun createServer(port: Int) = com.swonal.kiosk.server.EmbeddedSwonalServer(
            repo = repository,
            port = port,
            mediaDir = mediaDir,
            webAssetOpener = { relPath -> runCatching { assets.open("web/$relPath") }.getOrNull() },
            mediaAssetOpener = { name -> runCatching { assets.open("media/$name") }.getOrNull() },
            caCertPemProvider = caProvider
        )

        val preferredPort = SwonalPreferences.DEFAULT_EMBEDDED_PORT
        val primary = runCatching {
            createServer(preferredPort).also { it.startServer() }
        }.getOrElse {
            runCatching { createServer(0).also { it.startServer() } }.getOrNull()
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
        if (prefs.localHttpsEnabled) {
            reconfigureLocalHttps(true)
        }
    }

    /** Bumped on every (re)start of the HTTPS listener; a start that is no longer the latest one gives up. */
    private var localHttpsGeneration = 0
    private var localHttpsStarting = false
    private var localHttpsLastStartFailed = false
    private var localHttpsWatcherStarted = false

    /**
     * Stops and starts the HTTPS listener one at a time, off the main thread and outside the app
     * lock: closing a Companion socket that stopped reading can block, and that must never hold up
     * the Settings toggle or the watcher.
     */
    private val localHttpsWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "swonal-local-https").apply { isDaemon = true }
    }

    enum class LocalHttpsStatus { OFF, STARTING, RUNNING, FAILED }

    /** What the HTTPS listener is doing now, for the Settings card. */
    @Synchronized
    fun localHttpsStatus(): LocalHttpsStatus = when {
        !prefs.localHttpsEnabled -> LocalHttpsStatus.OFF
        embeddedHttpsServer != null -> LocalHttpsStatus.RUNNING
        localHttpsStarting || !localHttpsLastStartFailed -> LocalHttpsStatus.STARTING
        else -> LocalHttpsStatus.FAILED
    }

    @Synchronized
    fun reconfigureLocalHttps(enabled: Boolean) {
        prefs.localHttpsEnabled = enabled
        restartLocalHttpsLocked(waitForReady = true)
    }

    /**
     * Retires the HTTPS listener and, if HTTPS is on, queues a new start. The caller holds the app
     * lock; the stop and start run on [localHttpsWorker]. [waitForReady]: give the clock and Wi-Fi a
     * short while first (boot, toggle).
     */
    private fun restartLocalHttpsLocked(waitForReady: Boolean) {
        val generation = ++localHttpsGeneration
        val retired = embeddedHttpsServer
        embeddedHttpsServer = null
        localHttpsStarting = prefs.localHttpsEnabled
        localHttpsLastStartFailed = false
        if (prefs.localHttpsEnabled) startLocalHttpsWatcher()

        fun stillWanted() = synchronized(this@SwonalApp) {
            prefs.localHttpsEnabled && generation == localHttpsGeneration
        }
        localHttpsWorker.execute {
            retired?.let {
                runCatching { it.stopServer() }
                localTlsCertManager.clearServed()
            }
            if (!stillWanted()) return@execute
            var candidate: com.swonal.kiosk.server.EmbeddedSwonalServer? = null
            val started = runCatching {
                // At boot the clock may still read ~2009 and Wi-Fi may have no address yet (#294).
                // Give both a short while; the certificate manager copes if they never arrive.
                val deadline = android.os.SystemClock.elapsedRealtime() + LOCAL_HTTPS_READY_WAIT_MS
                while (waitForReady && stillWanted() &&
                    android.os.SystemClock.elapsedRealtime() < deadline &&
                    !(localTlsCertManager.isClockSet() &&
                        com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s().isNotEmpty())
                ) {
                    Thread.sleep(2_000L)
                }
                if (!stillWanted()) return@runCatching false
                val tls = localTlsCertManager.createServerTls(
                    com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s()
                )
                // Turned off (or restarted) while the certificate was being made: don't bind.
                if (!stillWanted()) return@runCatching false
                val httpsSrv = com.swonal.kiosk.server.EmbeddedSwonalServer(
                    repo = repository,
                    port = SwonalPreferences.DEFAULT_EMBEDDED_HTTPS_PORT,
                    mediaDir = java.io.File(filesDir, "media").apply { mkdirs() },
                    webAssetOpener = { relPath -> runCatching { assets.open("web/$relPath") }.getOrNull() },
                    mediaAssetOpener = { name -> runCatching { assets.open("media/$name") }.getOrNull() },
                    caCertPemProvider = localTlsCaPemProvider
                )
                candidate = httpsSrv
                httpsSrv.makeSecure(tls.socketFactory, null)
                httpsSrv.startServer()
                synchronized(this@SwonalApp) {
                    if (!stillWanted()) return@runCatching false
                    embeddedHttpsServer = httpsSrv
                    localTlsCertManager.noteServed(tls)
                }
                true
            }.onFailure { android.util.Log.w("SwonalApp", "On-device HTTPS failed to start", it) }
            if (started.getOrNull() != true) {
                // A failed bind leaves NanoHTTPD's socket open, and an outdated start must not linger.
                candidate?.let { runCatching { it.stopServer() } }
            }
            synchronized(this@SwonalApp) {
                if (generation == localHttpsGeneration) {
                    localHttpsStarting = false
                    localHttpsLastStartFailed = started.isFailure
                }
            }
        }
    }

    /** `/api/tls/ca.crt`: the CA of the running HTTPS listener (see [LocalTlsCertManager.getCaCertificatePem]). */
    private val localTlsCaPemProvider: () -> String = {
        localTlsCertManager.getCaCertificatePem(
            com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s()
        )
    }

    /**
     * While on-device HTTPS is on, re-checks once a minute: restarts the listener when its
     * certificate no longer names the Tonal's LAN IP (DHCP change, or Wi-Fi came up after it
     * started) or was renewed, and retries a start that failed. The Root CA the phone trusts stays
     * the same. Never turns HTTPS on: a user who turns it off meanwhile wins.
     */
    @Synchronized
    private fun startLocalHttpsWatcher() {
        if (localHttpsWatcherStarted) return
        localHttpsWatcherStarted = true
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "swonal-local-https-watch").apply { isDaemon = true }
        }.scheduleWithFixedDelay({
            runCatching {
                val (generation, running, failed) = synchronized(this@SwonalApp) {
                    val on = prefs.localHttpsEnabled
                    Triple(
                        localHttpsGeneration,
                        on && embeddedHttpsServer != null,
                        on && embeddedHttpsServer == null && !localHttpsStarting
                    )
                }
                val restart = failed || (running && localTlsCertManager.listenerNeedsRefresh(
                    com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s()
                ))
                if (restart) {
                    synchronized(this@SwonalApp) {
                        // Only if nothing changed while the certificate was being checked or made.
                        if (prefs.localHttpsEnabled && generation == localHttpsGeneration) {
                            restartLocalHttpsLocked(waitForReady = false)
                        }
                    }
                }
            }
        }, LOCAL_HTTPS_WATCH_PERIOD_S, LOCAL_HTTPS_WATCH_PERIOD_S, TimeUnit.SECONDS)
    }

    private companion object {
        const val LOCAL_HTTPS_READY_WAIT_MS = 90_000L
        const val LOCAL_HTTPS_WATCH_PERIOD_S = 60L
    }
}
