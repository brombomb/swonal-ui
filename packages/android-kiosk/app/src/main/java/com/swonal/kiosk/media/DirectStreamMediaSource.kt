package com.swonal.kiosk.media

import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.UrlSecurity
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit

internal object MediaHttpClientFactory {
    fun createApiClient(
        tlsConfig: SwonalTlsConfig? = null,
        followRedirects: Boolean = false
    ): OkHttpClient = OkHttpClient.Builder().apply {
        connectTimeout(5, TimeUnit.SECONDS)
        readTimeout(12, TimeUnit.SECONDS)
        writeTimeout(5, TimeUnit.SECONDS)
        dns(UrlSecurity.createSafeDns(allowLoopback = false))
        followRedirects(followRedirects)
        followSslRedirects(followRedirects)
        if (tlsConfig != null) {
            sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
        }
    }.build()
}

/**
 * Generic-first [MediaSource] for direct HTTP(S) audio & video URLs:
 * - HLS (`.m3u8`), MP4, WebM, MKV, MP3, AAC, OGG, FLAC, M4A, internet radio streams.
 * - Persists user bookmarks via [MediaSourceConfigStore].
 */
class DirectStreamMediaSource(
    private val configStore: MediaSourceConfigStore
) : MediaSource {

    override val descriptor: MediaSourceDescriptor = MediaSourceDescriptor(
        id = SOURCE_ID,
        displayName = "Direct Stream",
        subtitle = "HLS (.m3u8), MP4, WebM & internet radio URLs",
        capabilities = setOf(
            MediaSourceCapability.BROWSE,
            MediaSourceCapability.PLAY_URL,
            MediaSourceCapability.AUDIO,
            MediaSourceCapability.VIDEO
        )
    )

    override suspend fun isConfigured(): Boolean = true

    override suspend fun browse(containerId: String?): List<MediaCatalogItem> {
        val bookmarks = configStore.loadRaw().directBookmarks
        return bookmarks.map { bm ->
            MediaCatalogItem(
                id = bm.id,
                sourceId = SOURCE_ID,
                title = bm.title,
                subtitle = bm.subtitle.ifBlank { bm.url },
                kind = bm.kind,
                isContainer = false,
                playableUrl = bm.url,
                mimeType = inferMimeType(bm.url)
            )
        }
    }

    override suspend fun resolveStream(item: MediaCatalogItem): ResolvedMediaStream {
        val rawUrl = item.playableUrl?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Stream URL is missing for '${item.title}'")
        val cleanUrl = UrlSecurity.sanitizeExternalUrl(rawUrl, allowLoopback = false)
        val mime = item.mimeType ?: inferMimeType(cleanUrl)
        val isHls = mime == MIME_HLS || cleanUrl.lowercase(Locale.US).contains(".m3u8")
        return ResolvedMediaStream(
            item = item.copy(playableUrl = cleanUrl, mimeType = mime),
            streamUrl = cleanUrl,
            mimeType = mime,
            headers = item.headers,
            isLive = isHls,
            kind = item.kind
        )
    }

    override fun canHandleUrl(url: String): Boolean {
        val trimmed = url.trim().lowercase(Locale.US)
        return trimmed.startsWith("http://") || trimmed.startsWith("https://")
    }

    override suspend fun resolveDirectUrl(url: String): ResolvedMediaStream {
        val cleanUrl = UrlSecurity.sanitizeExternalUrl(url, allowLoopback = false)
        val kind = inferMediaKind(cleanUrl)
        val mime = inferMimeType(cleanUrl)
        val label = cleanUrl.substringAfterLast('/').substringBefore('?').ifBlank { cleanUrl }
        val item = MediaCatalogItem(
            id = "direct_${cleanUrl.hashCode()}",
            sourceId = SOURCE_ID,
            title = label,
            subtitle = cleanUrl,
            kind = kind,
            isContainer = false,
            playableUrl = cleanUrl,
            mimeType = mime
        )
        return resolveStream(item)
    }

    companion object {
        const val SOURCE_ID = "direct"
        const val MIME_HLS = "application/x-mpegURL"

        fun inferMimeType(url: String): String? {
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            return when {
                path.endsWith(".m3u8") -> MIME_HLS
                path.endsWith(".mp4") || path.endsWith(".m4v") -> "video/mp4"
                path.endsWith(".webm") -> "video/webm"
                path.endsWith(".mkv") -> "video/x-matroska"
                path.endsWith(".mp3") -> "audio/mpeg"
                path.endsWith(".aac") -> "audio/aac"
                path.endsWith(".m4a") -> "audio/mp4"
                path.endsWith(".ogg") || path.endsWith(".opus") -> "audio/ogg"
                path.endsWith(".flac") -> "audio/flac"
                else -> null
            }
        }

        fun inferMediaKind(url: String): MediaKind {
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            return when {
                path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".webm") ||
                    path.endsWith(".mkv") || path.endsWith(".m3u8") -> MediaKind.VIDEO
                else -> MediaKind.AUDIO
            }
        }
    }
}
