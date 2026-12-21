package com.swonal.kiosk.media

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale

/**
 * Native YouTube Music & YouTube Video [MediaSource] adapter.
 *
 * Works against any user-configured extractor API without bundling GeckoView or Google Play Services:
 * - **Piped API** (`/search?q=...&filter=music_songs`, `/streams/{videoId}`, `/playlists/{id}`)
 * - **Invidious API** (`/api/v1/search?q=...`, `/api/v1/videos/{videoId}`)
 * - **Custom `yt-dlp` / `ytmusicapi` JSON bridge** returning `{ "streamUrl": "...", "title": "...", ... }`
 *   on `/streams/{videoId}` (or `/resolve?url=...`).
 */
class YouTubeMediaSource(
    private val configStore: MediaSourceConfigStore,
    tlsConfig: SwonalTlsConfig? = null,
    httpClientOverride: OkHttpClient? = null
) : MediaSource {

    private val client: OkHttpClient = httpClientOverride ?: MediaHttpClientFactory.createApiClient(tlsConfig)

    override val descriptor: MediaSourceDescriptor = MediaSourceDescriptor(
        id = SOURCE_ID,
        displayName = "YouTube Music",
        subtitle = "Native audio & video via Piped / Invidious / yt-dlp API",
        capabilities = setOf(
            MediaSourceCapability.SEARCH,
            MediaSourceCapability.PLAY_URL,
            MediaSourceCapability.AUDIO,
            MediaSourceCapability.VIDEO,
            MediaSourceCapability.CONFIGURABLE
        )
    )

    override suspend fun isConfigured(): Boolean =
        configStore.loadRaw().youtubeExtractorUrl.isNotBlank()

    override suspend fun browse(containerId: String?): List<MediaCatalogItem> {
        if (containerId.isNullOrBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            val cfg = configStore.loadRaw()
            val base = cfg.youtubeExtractorUrl.trim().removeSuffix("/")
            if (base.isBlank()) return@withContext emptyList()
            val token = configStore.decryptYoutubeExtractorToken(cfg)
            val playlistId = containerId.removePrefix("playlist:")
            val url = "$base/playlists/${encodeQuery(playlistId)}"
            val json = fetchJson(url, token) as? JsonObject ?: return@withContext emptyList()
            val items = json["relatedStreams"] as? JsonArray ?: return@withContext emptyList()
            parsePipedItems(items, audioOnly = cfg.youtubeAudioOnly)
        }
    }

    override suspend fun search(query: String): List<MediaCatalogItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val cfg = configStore.loadRaw()
        val base = cfg.youtubeExtractorUrl.trim().removeSuffix("/")
        require(base.isNotBlank()) { "Configure a YouTube extractor URL (Piped, Invidious, or yt-dlp bridge) first" }
        val token = configStore.decryptYoutubeExtractorToken(cfg)
        val filter = if (cfg.youtubeAudioOnly) "music_songs" else "all"

        // 1. Try Piped / custom bridge `/search?q=...&filter=...`
        val pipedUrl = "$base/search?q=${encodeQuery(trimmed)}&filter=$filter"
        val pipedResp = runCatching { fetchJson(pipedUrl, token) }.getOrNull()
        if (pipedResp is JsonObject) {
            val arr = pipedResp["items"] as? JsonArray
            if (arr != null) {
                return@withContext parsePipedItems(arr, audioOnly = cfg.youtubeAudioOnly)
            }
        } else if (pipedResp is JsonArray) {
            return@withContext parseInvidiousSearchItems(pipedResp, audioOnly = cfg.youtubeAudioOnly)
        }

        // 2. Fallback to Invidious `/api/v1/search?q=...&type=video`
        val invidiousUrl = "$base/api/v1/search?q=${encodeQuery(trimmed)}&type=video"
        val invResp = fetchJson(invidiousUrl, token) as? JsonArray
            ?: throw IllegalStateException("YouTube extractor returned an unrecognized search response")
        parseInvidiousSearchItems(invResp, audioOnly = cfg.youtubeAudioOnly)
    }

    override suspend fun resolveStream(item: MediaCatalogItem): ResolvedMediaStream = withContext(Dispatchers.IO) {
        val cfg = configStore.loadRaw()
        val base = cfg.youtubeExtractorUrl.trim().removeSuffix("/")
        require(base.isNotBlank()) { "Configure a YouTube extractor URL first" }
        val token = configStore.decryptYoutubeExtractorToken(cfg)
        val videoId = extractVideoId(item.id) ?: extractVideoId(item.playableUrl.orEmpty())
            ?: throw IllegalArgumentException("Invalid YouTube video ID: ${item.id}")

        // 1. Try Piped / custom bridge `/streams/{videoId}`
        val pipedResp = runCatching { fetchJson("$base/streams/$videoId", token) as? JsonObject }.getOrNull()
        if (pipedResp != null) {
            resolveFromStreamJson(item, pipedResp, audioOnly = cfg.youtubeAudioOnly)?.let { return@withContext it }
        }

        // 2. Fallback to Invidious `/api/v1/videos/{videoId}`
        val invResp = fetchJson("$base/api/v1/videos/$videoId", token) as? JsonObject
            ?: throw IllegalStateException("Could not resolve stream for '$videoId'")
        resolveFromStreamJson(item, invResp, audioOnly = cfg.youtubeAudioOnly)
            ?: throw IllegalStateException("No compatible ExoPlayer stream found for '${item.title}'")
    }

    override fun canHandleUrl(url: String): Boolean {
        val host = url.trim().toHttpUrlOrNull()?.host?.lowercase(Locale.US) ?: return false
        return host == "youtu.be" ||
            host == "youtube.com" ||
            host.endsWith(".youtube.com")
    }

    override suspend fun resolveDirectUrl(url: String): ResolvedMediaStream? {
        val videoId = extractVideoId(url) ?: return null
        val cfg = configStore.loadRaw()
        val placeholder = MediaCatalogItem(
            id = videoId,
            sourceId = SOURCE_ID,
            title = "YouTube ($videoId)",
            subtitle = url.trim(),
            kind = if (cfg.youtubeAudioOnly) MediaKind.AUDIO else MediaKind.VIDEO,
            playableUrl = url.trim()
        )
        return resolveStream(placeholder)
    }

    private fun resolveFromStreamJson(
        item: MediaCatalogItem,
        obj: JsonObject,
        audioOnly: Boolean
    ): ResolvedMediaStream? {
        val resolvedTitle = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: item.title
        val resolvedArtist = obj["uploader"]?.jsonPrimitive?.contentOrNull
            ?: obj["author"]?.jsonPrimitive?.contentOrNull
            ?: item.subtitle
        val resolvedThumb = MediaSourceConfigStore.sanitizeArtworkUrl(
            obj["thumbnailUrl"]?.jsonPrimitive?.contentOrNull
        ) ?: MediaSourceConfigStore.sanitizeArtworkUrl(item.artworkUrl)
        val resolvedDurationMs = (obj["duration"]?.jsonPrimitive?.longOrNull
            ?: obj["lengthSeconds"]?.jsonPrimitive?.longOrNull
            ?: 0L) * 1000L
        val isLive = obj["livestream"]?.jsonPrimitive?.booleanOrNull == true ||
            obj["liveNow"]?.jsonPrimitive?.booleanOrNull == true

        // Custom yt-dlp / ytmusicapi bridge shorthand: { "streamUrl": "https://...", "mimeType": "...", "kind": "AUDIO" }
        val directStreamUrl = obj["streamUrl"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (directStreamUrl != null) {
            val clean = UrlSecurity.sanitizeExternalUrl(directStreamUrl, allowLoopback = false)
            val kind = if (audioOnly) {
                MediaKind.AUDIO
            } else {
                when (obj["kind"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US)) {
                    "VIDEO" -> MediaKind.VIDEO
                    "AUDIO" -> MediaKind.AUDIO
                    else -> MediaKind.VIDEO
                }
            }
            val updated = item.copy(
                title = resolvedTitle,
                subtitle = resolvedArtist,
                artworkUrl = resolvedThumb,
                durationMs = if (resolvedDurationMs > 0L) resolvedDurationMs else item.durationMs,
                kind = kind
            )
            return ResolvedMediaStream(
                item = updated,
                streamUrl = clean,
                mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull ?: DirectStreamMediaSource.inferMimeType(clean),
                isLive = isLive,
                kind = kind,
                audioOnly = audioOnly
            )
        }

        // Video mode: prefer HLS manifest (adaptive + hardware decoded), then progressive video stream
        if (!audioOnly) {
            val hls = obj["hls"]?.jsonPrimitive?.contentOrNull
                ?: obj["hlsUrl"]?.jsonPrimitive?.contentOrNull
            if (!hls.isNullOrBlank()) {
                val clean = UrlSecurity.sanitizeExternalUrl(hls, allowLoopback = false)
                val updated = item.copy(
                    title = resolvedTitle,
                    subtitle = resolvedArtist,
                    artworkUrl = resolvedThumb,
                    durationMs = if (resolvedDurationMs > 0L) resolvedDurationMs else item.durationMs,
                    kind = MediaKind.VIDEO
                )
                return ResolvedMediaStream(
                    item = updated,
                    streamUrl = clean,
                    mimeType = DirectStreamMediaSource.MIME_HLS,
                    isLive = isLive,
                    kind = MediaKind.VIDEO
                )
            }
            val videoStreams = (obj["videoStreams"] as? JsonArray) ?: (obj["formatStreams"] as? JsonArray)
            val bestVideo = pickBestVideoStream(videoStreams)
            if (bestVideo != null) {
                val clean = UrlSecurity.sanitizeExternalUrl(bestVideo.first, allowLoopback = false)
                val updated = item.copy(
                    title = resolvedTitle,
                    subtitle = resolvedArtist,
                    artworkUrl = resolvedThumb,
                    durationMs = if (resolvedDurationMs > 0L) resolvedDurationMs else item.durationMs,
                    kind = MediaKind.VIDEO
                )
                return ResolvedMediaStream(
                    item = updated,
                    streamUrl = clean,
                    mimeType = bestVideo.second,
                    isLive = isLive,
                    kind = MediaKind.VIDEO
                )
            }
        }

        // Audio mode (or fallback): pick highest-bitrate audio stream from Piped `audioStreams` or Invidious `adaptiveFormats`
        val audioStreams = (obj["audioStreams"] as? JsonArray) ?: (obj["adaptiveFormats"] as? JsonArray)
        val bestAudio = pickBestAudioStream(audioStreams)
        if (bestAudio != null) {
            val clean = UrlSecurity.sanitizeExternalUrl(bestAudio.first, allowLoopback = false)
            val updated = item.copy(
                title = resolvedTitle,
                subtitle = resolvedArtist,
                artworkUrl = resolvedThumb,
                durationMs = if (resolvedDurationMs > 0L) resolvedDurationMs else item.durationMs,
                kind = MediaKind.AUDIO
            )
            return ResolvedMediaStream(
                item = updated,
                streamUrl = clean,
                mimeType = bestAudio.second,
                isLive = isLive,
                kind = MediaKind.AUDIO,
                audioOnly = audioOnly
            )
        }

        // Final fallback: HLS even in audioOnly mode (e.g. live radio stream)
        val hls = obj["hls"]?.jsonPrimitive?.contentOrNull ?: obj["hlsUrl"]?.jsonPrimitive?.contentOrNull
        if (!hls.isNullOrBlank()) {
            val clean = UrlSecurity.sanitizeExternalUrl(hls, allowLoopback = false)
            val updated = item.copy(
                title = resolvedTitle,
                subtitle = resolvedArtist,
                artworkUrl = resolvedThumb,
                durationMs = if (resolvedDurationMs > 0L) resolvedDurationMs else item.durationMs,
                kind = MediaKind.AUDIO
            )
            return ResolvedMediaStream(
                item = updated,
                streamUrl = clean,
                mimeType = DirectStreamMediaSource.MIME_HLS,
                isLive = isLive,
                kind = MediaKind.AUDIO,
                audioOnly = audioOnly
            )
        }
        return null
    }

    private fun pickBestAudioStream(streams: JsonArray?): Pair<String, String?>? {
        if (streams == null) return null
        var bestUrl: String? = null
        var bestMime: String? = null
        var bestBitrate = -1
        for (el in streams) {
            val s = el as? JsonObject ?: continue
            val url = s["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val mimeRaw = s["mimeType"]?.jsonPrimitive?.contentOrNull
                ?: s["type"]?.jsonPrimitive?.contentOrNull
                ?: ""
            if (mimeRaw.isNotBlank() && !mimeRaw.lowercase(Locale.US).startsWith("audio/")) continue
            val bitrate = s["bitrate"]?.jsonPrimitive?.intOrNull
                ?: s["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                ?: 0
            if (bitrate >= bestBitrate) {
                bestBitrate = bitrate
                bestUrl = url
                bestMime = mimeRaw.substringBefore(';').trim().takeIf { it.isNotBlank() }
            }
        }
        return bestUrl?.let { it to bestMime }
    }

    private fun pickBestVideoStream(streams: JsonArray?): Pair<String, String?>? {
        if (streams == null) return null
        var bestUrl: String? = null
        var bestMime: String? = null
        var bestScore = -1
        for (el in streams) {
            val s = el as? JsonObject ?: continue
            val url = s["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            // Skip video-only adaptive tracks (no audio muxed)
            if (s["videoOnly"]?.jsonPrimitive?.booleanOrNull == true) continue
            val mimeRaw = s["mimeType"]?.jsonPrimitive?.contentOrNull
                ?: s["type"]?.jsonPrimitive?.contentOrNull
                ?: ""
            if (mimeRaw.isNotBlank() && !mimeRaw.lowercase(Locale.US).startsWith("video/")) continue
            val height = s["height"]?.jsonPrimitive?.intOrNull
                ?: Regex("(\\d+)p").find(s["quality"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: 360
            // Prefer 720p/1080p for MT8173 hardware decode sweet spot
            val score = if (height <= 1080) height else 1080 - (height - 1080) / 4
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
                bestMime = mimeRaw.substringBefore(';').trim().takeIf { it.isNotBlank() }
            }
        }
        return bestUrl?.let { it to bestMime }
    }

    private fun parsePipedItems(array: JsonArray, audioOnly: Boolean): List<MediaCatalogItem> {
        val out = ArrayList<MediaCatalogItem>(array.size)
        for (el in array) {
            val obj = el as? JsonObject ?: continue
            val type = obj["type"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
            val rawUrl = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val title = obj["title"]?.jsonPrimitive?.contentOrNull
                ?: obj["name"]?.jsonPrimitive?.contentOrNull
                ?: continue
            val subtitle = obj["uploaderName"]?.jsonPrimitive?.contentOrNull
                ?: obj["uploader"]?.jsonPrimitive?.contentOrNull
                ?: ""
            val thumb = MediaSourceConfigStore.sanitizeArtworkUrl(obj["thumbnail"]?.jsonPrimitive?.contentOrNull)
            val durationSec = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
            if (type == "playlist" || rawUrl.contains("list=")) {
                val listId = Regex("[?&]list=([A-Za-z0-9_-]+)").find(rawUrl)?.groupValues?.getOrNull(1)
                    ?: continue
                out.add(
                    MediaCatalogItem(
                        id = "playlist:$listId",
                        sourceId = SOURCE_ID,
                        title = title,
                        subtitle = subtitle.ifBlank { "Playlist" },
                        artworkUrl = thumb,
                        kind = if (audioOnly) MediaKind.AUDIO else MediaKind.VIDEO,
                        isContainer = true
                    )
                )
            } else {
                val videoId = extractVideoId(rawUrl) ?: obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
                out.add(
                    MediaCatalogItem(
                        id = videoId,
                        sourceId = SOURCE_ID,
                        title = title,
                        subtitle = subtitle,
                        artworkUrl = thumb,
                        durationMs = if (durationSec > 0L) durationSec * 1000L else 0L,
                        kind = if (audioOnly) MediaKind.AUDIO else MediaKind.VIDEO,
                        isContainer = false
                    )
                )
            }
        }
        return out
    }

    private fun parseInvidiousSearchItems(array: JsonArray, audioOnly: Boolean): List<MediaCatalogItem> {
        val out = ArrayList<MediaCatalogItem>(array.size)
        for (el in array) {
            val obj = el as? JsonObject ?: continue
            val videoId = obj["videoId"]?.jsonPrimitive?.contentOrNull ?: continue
            val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: continue
            val author = obj["author"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val lenSec = obj["lengthSeconds"]?.jsonPrimitive?.longOrNull ?: 0L
            val thumbs = obj["videoThumbnails"] as? JsonArray
            val thumbUrl = MediaSourceConfigStore.sanitizeArtworkUrl(
                (thumbs?.firstOrNull() as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull
            )
            out.add(
                MediaCatalogItem(
                    id = videoId,
                    sourceId = SOURCE_ID,
                    title = title,
                    subtitle = author,
                    artworkUrl = thumbUrl,
                    durationMs = if (lenSec > 0L) lenSec * 1000L else 0L,
                    kind = if (audioOnly) MediaKind.AUDIO else MediaKind.VIDEO,
                    isContainer = false
                )
            )
        }
        return out
    }

    private fun fetchJson(url: String, bearerToken: String?): JsonElement {
        val cleanUrl = UrlSecurity.sanitizeExternalUrl(url, allowLoopback = false)
        if (!bearerToken.isNullOrBlank()) {
            MediaSourceConfigStore.requireHttpsForCredentials("YouTube extractor", cleanUrl)
        }
        val req = Request.Builder()
            .url(cleanUrl)
            .header("Accept", "application/json")
            .apply {
                if (!bearerToken.isNullOrBlank()) {
                    header("Authorization", "Bearer $bearerToken")
                }
            }
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("YouTube extractor HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty()
            return SwonalJson.parseToJsonElement(body)
        }
    }

    private fun encodeQuery(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    companion object {
        const val SOURCE_ID = "youtube_music"
        private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
        private val WATCH_PARAM_REGEX = Regex("[?&]v=([A-Za-z0-9_-]{11})")
        private val SHORT_PATH_REGEX = Regex("(?:youtu\\.be/|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})")

        fun extractVideoId(input: String): String? {
            val trimmed = input.trim()
            if (VIDEO_ID_REGEX.matches(trimmed)) return trimmed
            WATCH_PARAM_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
            SHORT_PATH_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
            return null
        }
    }
}
