package com.swonal.kiosk.media

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.swonal.kiosk.net.SwonalTlsConfig
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.Locale

/**
 * Per-stream OkHttp interceptor that enforces HTTPS and origin pinning on every credential-bearing
 * playback request (including HLS child playlists, media segments, and encryption keys).
 */
internal class CredentialedPlaybackInterceptor(
    private val allowedOriginUrl: String,
    credentialHeaderNames: Set<String>
) : Interceptor {
    private val watchedHeaders: Set<String> =
        (credentialHeaderNames.map { it.lowercase(Locale.US) } + STANDARD_CREDENTIAL_HEADERS).toSet()

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val hasCredential = req.headers.names().any { it.lowercase(Locale.US) in watchedHeaders }
        if (hasCredential) {
            if (!req.url.isHttps) {
                throw IOException("Refusing to send media credentials over cleartext HTTP")
            }
            if (!MediaSourceConfigStore.isSameOrigin(req.url.toString(), allowedOriginUrl)) {
                throw IOException("Refusing to send media credentials to a different origin")
            }
        }
        return chain.proceed(req)
    }

    companion object {
        private val STANDARD_CREDENTIAL_HEADERS = setOf(
            "authorization",
            "x-plex-token",
            "x-emby-token",
            "cookie"
        )
    }
}

/**
 * Abstraction over Media3 [ExoPlayer] so [NativeMediaStageController] can be unit-tested
 * deterministically on the host JVM without Android runtime dependencies.
 */
interface MediaPlayerBackend {
    interface Listener {
        fun onPlaybackStateChanged(
            isPlaying: Boolean,
            isBuffering: Boolean,
            hasVideo: Boolean,
            durationMs: Long
        )
        fun onEnded()
        fun onError(message: String)
    }

    fun setListener(listener: Listener?)
    fun prepareAndPlay(stream: ResolvedMediaStream)
    fun play()
    fun pause()
    fun stop()
    fun seekTo(positionMs: Long)
    fun setVolume(volume: Float)
    fun currentPositionMs(): Long
    fun durationMs(): Long
    fun attachView(view: PlayerView)
    fun detachView(view: PlayerView)
    fun release()
}

/**
 * Lightweight, lazily allocated Media3 [ExoPlayer] backend:
 * - Allocates zero RAM until the user actually plays media.
 * - Uses hardware MediaCodec video decoding on Tonal V1 (MT8173) and native HLS/progressive playback.
 * - Routes all HTTP requests through our SSRF-safe [OkHttpClient] with redirects disabled so
 *   credential headers (`X-Plex-Token`, `X-Emby-Token`, `Authorization`) can never be forwarded
 *   cross-origin or downgraded to cleartext HTTP.
 * - Scopes request headers to a fresh per-stream [OkHttpDataSource.Factory] so concurrent or
 *   retiring loaders for a previous stream can never receive the next stream's credentials.
 */
@OptIn(UnstableApi::class)
class ExoPlayerMediaBackend(
    private val appContext: Context,
    tlsConfig: SwonalTlsConfig? = null
) : MediaPlayerBackend {

    private val okHttpClient: OkHttpClient = MediaHttpClientFactory.createApiClient(
        tlsConfig = tlsConfig,
        followRedirects = false
    )
    private var player: ExoPlayer? = null
    private var attachedView: PlayerView? = null
    private var listener: MediaPlayerBackend.Listener? = null
    private var currentVolume: Float = 1.0f
    private var lastHasVideo: Boolean = false
    private var currentAudioOnly: Boolean = false

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            emitState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                listener?.onEnded()
            } else {
                emitState()
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            lastHasVideo = !currentAudioOnly && tracks.containsType(C.TRACK_TYPE_VIDEO)
            emitState()
        }

        override fun onPlayerError(error: PlaybackException) {
            val detail = error.cause?.message?.takeIf { it.isNotBlank() }
                ?: error.errorCodeName
            listener?.onError("Playback error: $detail")
        }
    }

    override fun setListener(listener: MediaPlayerBackend.Listener?) {
        this.listener = listener
    }

    override fun prepareAndPlay(stream: ResolvedMediaStream) {
        val exo = ensurePlayer()
        currentAudioOnly = stream.audioOnly
        lastHasVideo = !stream.audioOnly && stream.kind == MediaKind.VIDEO

        // Enforce audio-only at Media3 track selection so mixed HLS manifests never decode video
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, stream.audioOnly)
            .build()

        // Scope request headers per stream (never mutate a shared factory read by previous loaders),
        // and enforce HTTPS + same-origin on every credential-bearing request including HLS subrequests.
        val perStreamClient = if (stream.headers.isNotEmpty()) {
            okHttpClient.newBuilder()
                .addInterceptor(CredentialedPlaybackInterceptor(stream.streamUrl, stream.headers.keys))
                .build()
        } else {
            okHttpClient
        }
        val perStreamDataSourceFactory = OkHttpDataSource.Factory(perStreamClient).apply {
            if (stream.headers.isNotEmpty()) {
                setDefaultRequestProperties(stream.headers)
            }
        }
        val itemBuilder = MediaItem.Builder().setUri(stream.streamUrl)
        if (!stream.mimeType.isNullOrBlank()) {
            itemBuilder.setMimeType(stream.mimeType)
        }
        val mediaSource = DefaultMediaSourceFactory(appContext)
            .setDataSourceFactory(perStreamDataSourceFactory)
            .createMediaSource(itemBuilder.build())

        exo.setMediaSource(mediaSource)
        exo.volume = currentVolume
        exo.prepare()
        exo.playWhenReady = true
        emitState()
    }

    override fun play() {
        player?.play()
    }

    override fun pause() {
        player?.pause()
    }

    override fun stop() {
        player?.stop()
        player?.clearMediaItems()
        lastHasVideo = false
        currentAudioOnly = false
    }

    override fun seekTo(positionMs: Long) {
        player?.seekTo(positionMs.coerceAtLeast(0L))
    }

    override fun setVolume(volume: Float) {
        currentVolume = volume.coerceIn(0f, 1f)
        player?.volume = currentVolume
    }

    override fun currentPositionMs(): Long =
        player?.currentPosition?.coerceAtLeast(0L) ?: 0L

    override fun durationMs(): Long {
        val raw = player?.duration ?: C.TIME_UNSET
        return if (raw == C.TIME_UNSET || raw < 0L) 0L else raw
    }

    override fun attachView(view: PlayerView) {
        attachedView = view
        val exo = player
        if (exo != null && view.player !== exo) {
            view.player = exo
        }
    }

    override fun detachView(view: PlayerView) {
        if (view.player === player) {
            view.player = null
        }
        if (attachedView === view) {
            attachedView = null
        }
    }

    override fun release() {
        attachedView?.player = null
        player?.removeListener(playerListener)
        player?.release()
        player = null
        lastHasVideo = false
        currentAudioOnly = false
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val created = ExoPlayer.Builder(appContext)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        created.volume = currentVolume
        created.addListener(playerListener)
        player = created
        attachedView?.let { view ->
            if (view.player !== created) {
                view.player = created
            }
        }
        return created
    }

    private fun emitState() {
        val exo = player ?: return
        val buffering = exo.playbackState == Player.STATE_BUFFERING
        val dur = exo.duration.let { if (it == C.TIME_UNSET || it < 0L) 0L else it }
        listener?.onPlaybackStateChanged(
            isPlaying = exo.isPlaying,
            isBuffering = buffering,
            hasVideo = !currentAudioOnly && lastHasVideo,
            durationMs = dur
        )
    }
}
