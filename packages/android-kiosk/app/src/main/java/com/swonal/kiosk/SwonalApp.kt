package com.swonal.kiosk

import android.app.Application
import android.util.Log
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.server.LocalHttpsListener
import com.swonal.kiosk.server.LocalTlsCertManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.SvgDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.swonal.kiosk.audio.LibrespotAudioBridge
import com.swonal.kiosk.audio.SwonalSoundEngine
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.net.SwonalTlsFactory
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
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
        fun createServer(
            port: Int,
            caProvider: () -> String?,
            https: Boolean = false,
            authSessions: ConcurrentHashMap<String, Long> = ConcurrentHashMap()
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
        fun createHttpServer(port: Int) = createServer(port, { localHttpsConnection.value?.caPem })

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

    fun reconfigureLocalHttps(enabled: Boolean) {
        prefs.localHttpsEnabled = enabled
        localHttpsWorker.execute(::refreshLocalHttps)
    }

    private fun refreshLocalHttps() {
        val enabled = prefs.localHttpsEnabled
        val ips = EmbeddedSwonalServer.discoverLanIpv4s()
        _localLanIp.value = ips.firstOrNull()
        try {
            localHttpsListener.refresh(enabled, ips.toSet())
        } catch (error: Exception) {
            Log.w("SwonalApp", "Could not refresh local Companion HTTPS", error)
        }
    }
}
