package com.swonal.kiosk

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
import com.swonal.kiosk.audio.LibrespotAudioBridge
import com.swonal.kiosk.audio.SwonalSoundEngine
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.net.SwonalTlsFactory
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

    override fun onCreate() {
        super.onCreate()
        if (!isMainProcess()) {
            // Child processes (e.g. GeckoView :gpu or :tab* services) must NOT run
            // app-level singletons, sounds, repository loops, or GeckoRuntime.
            return
        }
        prefs = SwonalPreferences(this)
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
        startEmbeddedCompanionServer()

        // Synchronize STREAM_SYSTEM to media volume so system UI doesn't blast deafening clicks
        runCatching {
            val audioMgr = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (audioMgr != null) {
                val musicMax = audioMgr.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val musicCur = audioMgr.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                val systemMax = audioMgr.getStreamMaxVolume(android.media.AudioManager.STREAM_SYSTEM).coerceAtLeast(1)
                val systemTarget = ((musicCur.toFloat() / musicMax.toFloat()) * systemMax.toFloat()).toInt()
                audioMgr.setStreamVolume(android.media.AudioManager.STREAM_SYSTEM, systemTarget, 0)
            }
        }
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

    private fun startEmbeddedCompanionServer() {
        val mediaDir = java.io.File(filesDir, "media").apply { mkdirs() }
        localTlsCertManager = com.swonal.kiosk.server.LocalTlsCertManager(java.io.File(filesDir, "tls"))
        val caProvider: () -> String = {
            localTlsCertManager.getCaCertificatePem(
                com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s()
            )
        }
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
    private var localHttpsWatcherStarted = false

    @Synchronized
    fun reconfigureLocalHttps(enabled: Boolean) {
        prefs.localHttpsEnabled = enabled
        restartLocalHttpsLocked(waitForReady = true)
    }

    /**
     * Stops the HTTPS listener and, if HTTPS is on, starts a new one off the main thread. The caller
     * holds the app lock. [waitForReady]: give the clock and Wi-Fi a short while first (boot, toggle).
     */
    private fun restartLocalHttpsLocked(waitForReady: Boolean) {
        val generation = ++localHttpsGeneration
        runCatching { embeddedHttpsServer?.stopServer() }
        embeddedHttpsServer = null
        localHttpsStarting = false
        if (!prefs.localHttpsEnabled) return
        startLocalHttpsWatcher()
        localHttpsStarting = true

        val mediaDir = java.io.File(filesDir, "media").apply { mkdirs() }
        val caProvider: () -> String = {
            localTlsCertManager.getCaCertificatePem(
                com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s()
            )
        }
        fun stillWanted() = synchronized(this@SwonalApp) {
            prefs.localHttpsEnabled && generation == localHttpsGeneration
        }
        Thread({
            runCatching {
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
                if (!stillWanted()) return@runCatching
                val tls = localTlsCertManager.createServerTls(
                    com.swonal.kiosk.server.EmbeddedSwonalServer.discoverLanIpv4s()
                )
                val httpsSrv = com.swonal.kiosk.server.EmbeddedSwonalServer(
                    repo = repository,
                    port = SwonalPreferences.DEFAULT_EMBEDDED_HTTPS_PORT,
                    mediaDir = mediaDir,
                    webAssetOpener = { relPath -> runCatching { assets.open("web/$relPath") }.getOrNull() },
                    mediaAssetOpener = { name -> runCatching { assets.open("media/$name") }.getOrNull() },
                    caCertPemProvider = caProvider
                )
                synchronized(this@SwonalApp) {
                    if (!stillWanted()) return@runCatching
                    httpsSrv.makeSecure(tls.socketFactory, null)
                    httpsSrv.startServer()
                    embeddedHttpsServer = httpsSrv
                    localTlsCertManager.noteServed(tls)
                }
            }.onFailure { android.util.Log.w("SwonalApp", "On-device HTTPS failed to start", it) }
            synchronized(this@SwonalApp) {
                if (generation == localHttpsGeneration) localHttpsStarting = false
            }
        }, "swonal-local-https-init").start()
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
