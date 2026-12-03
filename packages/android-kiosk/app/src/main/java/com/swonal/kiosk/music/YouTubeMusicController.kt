package com.swonal.kiosk.music

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.swonal.kiosk.ui.SwonalGeckoRuntime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession
import java.net.URI
import java.util.Locale

data class YouTubeMusicState(
    val isActive: Boolean = false,
    val isExpanded: Boolean = false,
    val isLoading: Boolean = false,
    val loadProgress: Int = 0,
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val currentUrl: String = "",
    val canGoBack: Boolean = false,
    val error: String? = null
)

object YouTubeMusicPolicy {
    const val HOME_URL = "https://music.youtube.com"
    private val ACCOUNTS_GOOGLE_COUNTRY = Regex("^accounts\\.google\\.[a-z]{2,3}(?:\\.[a-z]{2})?\$")

    fun isAllowedUri(uri: String?): Boolean {
        val raw = uri?.trim().orEmpty()
        if (raw.isEmpty()) return false
        if (raw.equals("about:blank", ignoreCase = true)) return true
        val parsed = runCatching { URI(raw) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "https") return false
        val host = parsed.host?.lowercase(Locale.US)?.trimEnd('.')?.removePrefix("[")?.removeSuffix("]").orEmpty()
        if (host.isEmpty()) return false
        return isAllowedMusicHost(host)
    }

    private fun isAllowedMusicHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".home.arpa")) {
            return false
        }
        // Reject raw IPv4 / IPv6 literals.
        if (host.all { it.isDigit() || it == '.' } || host.contains(':')) return false
        if (ACCOUNTS_GOOGLE_COUNTRY.matches(host)) return true
        return hostMatchesDomain(host, "youtube.com") ||
            hostMatchesDomain(host, "youtu.be") ||
            hostMatchesDomain(host, "youtube-nocookie.com") ||
            hostMatchesDomain(host, "google.com") ||
            hostMatchesDomain(host, "gstatic.com") ||
            hostMatchesDomain(host, "googleapis.com") ||
            hostMatchesDomain(host, "googleusercontent.com") ||
            hostMatchesDomain(host, "ggpht.com") ||
            hostMatchesDomain(host, "ytimg.com") ||
            hostMatchesDomain(host, "googlevideo.com")
    }

    private fun hostMatchesDomain(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    fun clampProgressPermille(positionMs: Long, durationMs: Long): Int {
        if (durationMs <= 0L || positionMs <= 0L) return 0
        return ((positionMs * 1000L) / durationMs).toInt().coerceIn(0, 1000)
    }

    fun secondsToMs(seconds: Double): Long {
        if (seconds.isNaN() || seconds.isInfinite() || seconds <= 0.0) return 0L
        return (seconds * 1000.0).toLong().coerceAtLeast(0L)
    }
}

/**
 * Manages an on-demand embedded Mozilla GeckoView session for `https://music.youtube.com`.
 *
 * - Lazy initialization: does not allocate GeckoRuntime until the user opens YT Music.
 * - Background playback: configures `suspendMediaWhenInactive = false` so audio keeps playing
 *   when the overlay is minimized back to the Kiosk workout screen.
 * - Native MediaSession bridge: syncs track title, artist, album, artwork bitmap, playback state,
 *   and progress to the Kiosk music dock, and routes Play/Pause/Prev/Next directly to GeckoView.
 */
class YouTubeMusicController(private val appContext: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val _stateFlow = MutableStateFlow(YouTubeMusicState())
    val stateFlow: StateFlow<YouTubeMusicState> = _stateFlow.asStateFlow()

    private val _artworkBitmapFlow = MutableStateFlow<Bitmap?>(null)
    val artworkBitmapFlow: StateFlow<Bitmap?> = _artworkBitmapFlow.asStateFlow()

    private var session: GeckoSession? = null
    private var activeMediaSession: MediaSession? = null
    private var attachedView: GeckoView? = null
    private var artworkToken: Long = 0L
    private val pendingCloseSessions = mutableListOf<GeckoSession>()

    fun openAndExpand(geckoView: GeckoView, isDark: Boolean) {
        runOnMain {
            val isFirstStart = session == null
            val s = ensureSessionLocked(isDark)
            attachViewLocked(geckoView, s)
            _stateFlow.update {
                it.copy(
                    isActive = true,
                    isExpanded = true,
                    isLoading = if (isFirstStart) true else it.isLoading,
                    error = null
                )
            }
            if (isFirstStart) {
                s.loadUri(YouTubeMusicPolicy.HOME_URL)
            }
        }
    }

    fun attachIfActive(geckoView: GeckoView) {
        runOnMain {
            val s = session ?: return@runOnMain
            attachViewLocked(geckoView, s)
        }
    }

    fun detachView(geckoView: GeckoView) {
        runOnMain {
            if (attachedView === geckoView) {
                runCatching { geckoView.releaseSession() }
                attachedView = null
            }
        }
    }

    fun expand() {
        if (session == null) return
        _stateFlow.update { it.copy(isExpanded = true) }
    }

    fun minimize() {
        _stateFlow.update { it.copy(isExpanded = false) }
    }

    fun clearError() {
        _stateFlow.update { it.copy(error = null) }
    }

    fun hasMediaSession(): Boolean = activeMediaSession != null

    fun playPause(allowExpand: Boolean = true): Boolean {
        var toggled = false
        runOnMain {
            val ms = activeMediaSession
            if (ms != null) {
                toggled = true
                if (_stateFlow.value.isPlaying) {
                    ms.pause()
                } else {
                    ms.play()
                }
            } else if (allowExpand) {
                // If user hasn't started a stream in the page yet, expand so they can pick a track.
                expand()
            }
        }
        return toggled
    }

    fun nextTrack() {
        runOnMain {
            activeMediaSession?.nextTrack()
        }
    }

    fun previousTrack() {
        runOnMain {
            activeMediaSession?.previousTrack()
        }
    }

    fun setMuted(muted: Boolean) {
        runOnMain {
            activeMediaSession?.muteAudio(muted)
            _stateFlow.update { it.copy(isMuted = muted) }
        }
    }

    fun reload() {
        runOnMain {
            session?.reload()
        }
    }

    fun goBack() {
        runOnMain {
            session?.goBack()
        }
    }

    fun navigateHome() {
        runOnMain {
            session?.loadUri(YouTubeMusicPolicy.HOME_URL)
        }
    }

    fun stopAndRelease(geckoView: GeckoView? = null) {
        runOnMain {
            runCatching { activeMediaSession?.stop() }
            activeMediaSession = null
            val targetView = geckoView ?: attachedView
            if (targetView != null) {
                runCatching { targetView.releaseSession() }
            }
            attachedView = null
            val currentSession = session
            session = null
            if (currentSession != null) {
                val closeResult = runCatching { currentSession.close() }
                if (closeResult.isFailure) {
                    Log.w(TAG, "Deferred GeckoSession close retry: ${closeResult.exceptionOrNull()?.message}")
                    pendingCloseSessions += currentSession
                }
            }
            retryPendingClosesLocked()
            artworkToken += 1L
            _artworkBitmapFlow.value = null
            _stateFlow.value = YouTubeMusicState()
        }
    }

    private fun retryPendingClosesLocked() {
        if (pendingCloseSessions.isEmpty()) return
        val iter = pendingCloseSessions.iterator()
        while (iter.hasNext()) {
            val stale = iter.next()
            if (runCatching { stale.close() }.isSuccess) {
                iter.remove()
            }
        }
    }

    private fun ensureSessionLocked(isDark: Boolean): GeckoSession {
        retryPendingClosesLocked()
        session?.let { return it }
        val runtime = SwonalGeckoRuntime.getOrCreate(appContext, isDark)
        val created = GeckoSession(
            GeckoSessionSettings.Builder()
                .useTrackingProtection(false)
                .suspendMediaWhenInactive(false)
                .allowJavascript(true)
                .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
                .displayMode(GeckoSessionSettings.DISPLAY_MODE_STANDALONE)
                .build()
        )
        wireDelegates(created)
        created.open(runtime)
        session = created
        return created
    }

    private fun attachViewLocked(geckoView: GeckoView, targetSession: GeckoSession) {
        if (attachedView === geckoView && geckoView.session === targetSession) return
        attachedView?.let { prev ->
            if (prev !== geckoView) {
                runCatching { prev.releaseSession() }
            }
        }
        geckoView.setSession(targetSession)
        attachedView = geckoView
    }

    private fun wireDelegates(target: GeckoSession) {
        target.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                if (this@YouTubeMusicController.session !== session) return
                _stateFlow.update { it.copy(canGoBack = canGoBack) }
            }

            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                if (this@YouTubeMusicController.session !== session) return
                if (!url.isNullOrBlank()) {
                    _stateFlow.update { it.copy(currentUrl = url) }
                }
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                if (this@YouTubeMusicController.session !== session) {
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                val allowed = YouTubeMusicPolicy.isAllowedUri(request.uri)
                if (!allowed) {
                    Log.w(TAG, "Blocked disallowed YTM URI: ${request.uri}")
                }
                return GeckoResult.fromValue(if (allowed) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
        }

        target.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                if (this@YouTubeMusicController.session !== session) return
                _stateFlow.update {
                    it.copy(isLoading = true, loadProgress = 10, currentUrl = url, error = null)
                }
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                if (this@YouTubeMusicController.session !== session) return
                _stateFlow.update {
                    it.copy(
                        loadProgress = progress.coerceIn(0, 100),
                        isLoading = progress in 0..94
                    )
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (this@YouTubeMusicController.session !== session) return
                _stateFlow.update {
                    it.copy(
                        isLoading = false,
                        loadProgress = if (success) 100 else it.loadProgress,
                        error = if (success) null else "Failed to load YouTube Music"
                    )
                }
            }
        }

        target.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int> {
                if (this@YouTubeMusicController.session !== session) {
                    return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                }
                val allow = perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE ||
                    perm.permission == GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS
                val decision = if (allow) {
                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                } else {
                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                }
                return GeckoResult.fromValue(decision)
            }
        }

        target.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onActivated(session: GeckoSession, mediaSession: MediaSession) {
                if (this@YouTubeMusicController.session !== session) return
                activeMediaSession = mediaSession
                if (_stateFlow.value.isMuted) {
                    runCatching { mediaSession.muteAudio(true) }
                }
            }

            override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) {
                if (this@YouTubeMusicController.session !== session) return
                if (activeMediaSession === mediaSession) {
                    activeMediaSession = null
                    _stateFlow.update { it.copy(isPlaying = false) }
                }
            }

            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                if (this@YouTubeMusicController.session !== session) return
                activeMediaSession = mediaSession
                _stateFlow.update { it.copy(isPlaying = true) }
            }

            override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                if (this@YouTubeMusicController.session !== session) return
                activeMediaSession = mediaSession
                _stateFlow.update { it.copy(isPlaying = false) }
            }

            override fun onStop(session: GeckoSession, mediaSession: MediaSession) {
                if (this@YouTubeMusicController.session !== session) return
                if (activeMediaSession === mediaSession) {
                    _stateFlow.update { it.copy(isPlaying = false, positionMs = 0L) }
                }
            }

            override fun onPositionState(
                session: GeckoSession,
                mediaSession: MediaSession,
                state: MediaSession.PositionState
            ) {
                if (this@YouTubeMusicController.session !== session) return
                _stateFlow.update {
                    it.copy(
                        durationMs = YouTubeMusicPolicy.secondsToMs(state.duration),
                        positionMs = YouTubeMusicPolicy.secondsToMs(state.position)
                    )
                }
            }

            override fun onMetadata(
                session: GeckoSession,
                mediaSession: MediaSession,
                meta: MediaSession.Metadata
            ) {
                if (this@YouTubeMusicController.session !== session) return
                activeMediaSession = mediaSession
                _stateFlow.update {
                    it.copy(
                        title = meta.title?.trim().orEmpty(),
                        artist = meta.artist?.trim().orEmpty(),
                        album = meta.album?.trim().orEmpty()
                    )
                }
                val token = ++artworkToken
                val artwork = meta.artwork
                if (artwork == null) {
                    _artworkBitmapFlow.value = null
                    return
                }
                artwork.getBitmap(160).accept({ bmp ->
                    if (this@YouTubeMusicController.session === session && token == artworkToken) {
                        _artworkBitmapFlow.value = bmp
                    }
                }, { err ->
                    Log.w(TAG, "YTM artwork decode ignored: ${err?.message}")
                })
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "YouTubeMusicCtrl"
    }
}
