package com.swonal.kiosk.media

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale

/**
 * Native **Plex Media Server** [MediaSource] adapter.
 *
 * - Authenticates via `X-Plex-Token` HTTP header (encrypted at rest in [MediaSourceConfigStore]).
 * - Supports browsing libraries (`/library/sections`), browsing folders/playlists, searching
 *   (`/search?query=...`), and resolving direct-play streams (with `X-Plex-Token` passed as an
 *   ExoPlayer HTTP request header rather than leaking credentials in logs).
 */
class PlexMediaSource(
    private val configStore: MediaSourceConfigStore,
    tlsConfig: SwonalTlsConfig? = null,
    httpClientOverride: OkHttpClient? = null
) : MediaSource {

    private val client: OkHttpClient = httpClientOverride ?: MediaHttpClientFactory.createApiClient(tlsConfig)

    override val descriptor: MediaSourceDescriptor = MediaSourceDescriptor(
        id = SOURCE_ID,
        displayName = "Plex",
        subtitle = "LAN or remote Plex music & hardware-decoded video",
        capabilities = setOf(
            MediaSourceCapability.BROWSE,
            MediaSourceCapability.SEARCH,
            MediaSourceCapability.AUDIO,
            MediaSourceCapability.VIDEO,
            MediaSourceCapability.CONFIGURABLE
        )
    )

    override suspend fun isConfigured(): Boolean =
        configStore.loadRaw().plexUrl.isNotBlank()

    override suspend fun browse(containerId: String?): List<MediaCatalogItem> = withContext(Dispatchers.IO) {
        val cfg = configStore.loadRaw()
        val base = cfg.plexUrl.trim().removeSuffix("/")
        if (base.isBlank()) return@withContext emptyList()
        val token = configStore.decryptPlexToken(cfg)

        if (containerId.isNullOrBlank()) {
            val out = mutableListOf<MediaCatalogItem>()
            // 1. Playlists shortcut
            out.add(
                MediaCatalogItem(
                    id = "playlists",
                    sourceId = SOURCE_ID,
                    title = "Playlists",
                    subtitle = "Audio & video playlists",
                    kind = MediaKind.AUDIO,
                    isContainer = true
                )
            )
            // 2. Library sections
            val root = fetchPlexContainer("$base/library/sections", token)
            val dirs = root["Directory"] as? JsonArray
            if (dirs != null) {
                for (el in dirs) {
                    val dir = el as? JsonObject ?: continue
                    val key = dir["key"]?.jsonPrimitive?.contentOrNull ?: continue
                    val title = dir["title"]?.jsonPrimitive?.contentOrNull ?: continue
                    val type = dir["type"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
                    val kind = if (type == "artist") MediaKind.AUDIO else MediaKind.VIDEO
                    out.add(
                        MediaCatalogItem(
                            id = "section:$key",
                            sourceId = SOURCE_ID,
                            title = title,
                            subtitle = type.replaceFirstChar { it.uppercase(Locale.US) },
                            kind = kind,
                            isContainer = true
                        )
                    )
                }
            }
            return@withContext out
        }

        val path = when {
            containerId == "playlists" -> "/playlists"
            containerId.startsWith("section:") -> "/library/sections/${containerId.removePrefix("section:")}/all"
            containerId.startsWith("key:") -> containerId.removePrefix("key:")
            else -> "/library/metadata/$containerId/children"
        }
        val container = fetchPlexContainer("$base$path", token)
        parseMetadataArray(container, base, token)
    }

    override suspend fun search(query: String): List<MediaCatalogItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val cfg = configStore.loadRaw()
        val base = cfg.plexUrl.trim().removeSuffix("/")
        require(base.isNotBlank()) { "Configure Plex server URL first" }
        val token = configStore.decryptPlexToken(cfg)
        val container = fetchPlexContainer("$base/search?query=${URLEncoder.encode(trimmed, "UTF-8")}", token)
        parseMetadataArray(container, base, token)
    }

    override suspend fun resolveStream(item: MediaCatalogItem): ResolvedMediaStream = withContext(Dispatchers.IO) {
        val cfg = configStore.loadRaw()
        val base = cfg.plexUrl.trim().removeSuffix("/")
        require(base.isNotBlank()) { "Configure Plex server URL first" }
        val token = configStore.decryptPlexToken(cfg)
        if (!token.isNullOrBlank()) {
            MediaSourceConfigStore.requireHttpsForCredentials("Plex", base)
        }
        val headers = if (!token.isNullOrBlank()) mapOf("X-Plex-Token" to token) else emptyMap()

        // If item already has a direct part URL, verify it belongs to the currently configured Plex origin
        val direct = item.playableUrl?.takeIf { it.isNotBlank() }
        if (direct != null) {
            val clean = UrlSecurity.sanitizeExternalUrl(direct, allowLoopback = false)
            if (!MediaSourceConfigStore.isSameOrigin(clean, base)) {
                throw IllegalStateException("Plex server changed; reload the library before playing")
            }
            return@withContext ResolvedMediaStream(
                item = item,
                streamUrl = clean,
                mimeType = item.mimeType ?: DirectStreamMediaSource.inferMimeType(clean),
                headers = headers,
                kind = item.kind
            )
        }

        // Otherwise fetch `/library/metadata/{ratingKey}` to extract the Media[0].Part[0].key
        val ratingKey = item.id.removePrefix("item:")
        val container = fetchPlexContainer("$base/library/metadata/$ratingKey", token)
        val meta = (container["Metadata"] as? JsonArray)?.firstOrNull() as? JsonObject
        val partKey = extractPartKey(meta)
            ?: throw IllegalStateException("Plex item '${item.title}' has no playable media part")
        val fullUrl = UrlSecurity.sanitizeExternalUrl("$base$partKey", allowLoopback = false)
        ResolvedMediaStream(
            item = item.copy(playableUrl = fullUrl),
            streamUrl = fullUrl,
            mimeType = DirectStreamMediaSource.inferMimeType(fullUrl),
            headers = headers,
            kind = item.kind
        )
    }

    private fun parseMetadataArray(
        container: JsonObject,
        base: String,
        token: String?
    ): List<MediaCatalogItem> {
        val arr = container["Metadata"] as? JsonArray ?: return emptyList()
        val out = ArrayList<MediaCatalogItem>(arr.size)
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val ratingKey = obj["ratingKey"]?.jsonPrimitive?.contentOrNull ?: continue
            val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: continue
            val type = obj["type"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
            val key = obj["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val isContainer = type in setOf("artist", "album", "show", "season", "playlist")
            val kind = when (type) {
                "track", "artist", "album" -> MediaKind.AUDIO
                "playlist" -> {
                    val pType = obj["playlistType"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US)
                    if (pType == "video") MediaKind.VIDEO else MediaKind.AUDIO
                }
                else -> MediaKind.VIDEO
            }
            val subtitle = listOfNotNull(
                obj["grandparentTitle"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                obj["parentTitle"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                obj["year"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ).joinToString(" • ").ifBlank { type.replaceFirstChar { it.uppercase(Locale.US) } }
            val thumbPath = obj["thumb"]?.jsonPrimitive?.contentOrNull
            val thumbUrl = if (!thumbPath.isNullOrBlank()) {
                MediaSourceConfigStore.sanitizeArtworkUrl("$base$thumbPath")
            } else null
            val itemHeaders = if (!token.isNullOrBlank()) mapOf("X-Plex-Token" to token) else emptyMap()
            val partKey = if (!isContainer) extractPartKey(obj) else null
            val playableUrl = partKey?.let { "$base$it" }
            out.add(
                MediaCatalogItem(
                    id = if (isContainer && key.isNotBlank()) "key:$key" else "item:$ratingKey",
                    sourceId = SOURCE_ID,
                    title = title,
                    subtitle = subtitle,
                    artworkUrl = thumbUrl,
                    durationMs = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L,
                    kind = kind,
                    isContainer = isContainer,
                    playableUrl = playableUrl,
                    mimeType = playableUrl?.let { DirectStreamMediaSource.inferMimeType(it) },
                    headers = itemHeaders
                )
            )
        }
        return out
    }

    private fun extractPartKey(meta: JsonObject?): String? {
        val mediaArr = meta?.get("Media") as? JsonArray ?: return null
        val firstMedia = mediaArr.firstOrNull() as? JsonObject ?: return null
        val parts = firstMedia["Part"] as? JsonArray ?: return null
        val firstPart = parts.firstOrNull() as? JsonObject ?: return null
        return firstPart["key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun fetchPlexContainer(url: String, token: String?): JsonObject {
        val cleanUrl = UrlSecurity.sanitizeExternalUrl(url, allowLoopback = false)
        if (!token.isNullOrBlank()) {
            MediaSourceConfigStore.requireHttpsForCredentials("Plex", cleanUrl)
        }
        val req = Request.Builder()
            .url(cleanUrl)
            .header("Accept", "application/json")
            .apply {
                if (!token.isNullOrBlank()) {
                    header("X-Plex-Token", token)
                }
            }
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Plex server HTTP ${resp.code}")
            }
            val parsed = SwonalJson.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            return parsed["MediaContainer"] as? JsonObject ?: parsed
        }
    }

    companion object {
        const val SOURCE_ID = "plex"
    }
}
