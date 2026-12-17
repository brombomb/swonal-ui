package com.swonal.kiosk.media

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale

/**
 * Native **Jellyfin** [MediaSource] adapter.
 *
 * - Authenticates via `X-Emby-Token` HTTP header (encrypted at rest in [MediaSourceConfigStore]).
 * - Supports library browsing (`/Users/{userId}/Views` or `/Items`), folder/playlist drill-down,
 *   search (`/Items?searchTerm=...&Recursive=true`), and direct audio/video streaming into ExoPlayer.
 */
class JellyfinMediaSource(
    private val configStore: MediaSourceConfigStore,
    tlsConfig: SwonalTlsConfig? = null,
    httpClientOverride: OkHttpClient? = null
) : MediaSource {

    private val client: OkHttpClient = httpClientOverride ?: MediaHttpClientFactory.createApiClient(tlsConfig)

    override val descriptor: MediaSourceDescriptor = MediaSourceDescriptor(
        id = SOURCE_ID,
        displayName = "Jellyfin",
        subtitle = "Self-hosted Jellyfin music & hardware-decoded video",
        capabilities = setOf(
            MediaSourceCapability.BROWSE,
            MediaSourceCapability.SEARCH,
            MediaSourceCapability.AUDIO,
            MediaSourceCapability.VIDEO,
            MediaSourceCapability.CONFIGURABLE
        )
    )

    override suspend fun isConfigured(): Boolean =
        configStore.loadRaw().jellyfinUrl.isNotBlank()

    override suspend fun browse(containerId: String?): List<MediaCatalogItem> = withContext(Dispatchers.IO) {
        val cfg = configStore.loadRaw()
        val base = cfg.jellyfinUrl.trim().removeSuffix("/")
        if (base.isBlank()) return@withContext emptyList()
        val apiKey = configStore.decryptJellyfinApiKey(cfg)
        val userId = resolveUserId(base, cfg.jellyfinUserId, apiKey)

        val url = if (containerId.isNullOrBlank()) {
            if (!userId.isNullOrBlank()) "$base/Users/$userId/Views" else "$base/Items"
        } else {
            val baseItems = if (!userId.isNullOrBlank()) "$base/Users/$userId/Items" else "$base/Items"
            "$baseItems?ParentId=${URLEncoder.encode(containerId, "UTF-8")}&SortBy=SortName&Limit=100"
        }
        val root = fetchJsonObject(url, apiKey)
        val items = root["Items"] as? JsonArray ?: return@withContext emptyList()
        parseItems(items, base)
    }

    override suspend fun search(query: String): List<MediaCatalogItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val cfg = configStore.loadRaw()
        val base = cfg.jellyfinUrl.trim().removeSuffix("/")
        require(base.isNotBlank()) { "Configure Jellyfin server URL first" }
        val apiKey = configStore.decryptJellyfinApiKey(cfg)
        val userId = resolveUserId(base, cfg.jellyfinUserId, apiKey)
        val baseItems = if (!userId.isNullOrBlank()) "$base/Users/$userId/Items" else "$base/Items"
        val url = "$baseItems?searchTerm=${URLEncoder.encode(trimmed, "UTF-8")}&Recursive=true&IncludeItemTypes=Audio,Movie,Episode,MusicVideo,Playlist&Limit=50"
        val root = fetchJsonObject(url, apiKey)
        val items = root["Items"] as? JsonArray ?: return@withContext emptyList()
        parseItems(items, base)
    }

    override suspend fun resolveStream(item: MediaCatalogItem): ResolvedMediaStream = withContext(Dispatchers.IO) {
        val cfg = configStore.loadRaw()
        val base = cfg.jellyfinUrl.trim().removeSuffix("/")
        require(base.isNotBlank()) { "Configure Jellyfin server URL first" }
        val apiKey = configStore.decryptJellyfinApiKey(cfg)
        if (!apiKey.isNullOrBlank()) {
            MediaSourceConfigStore.requireHttpsForCredentials("Jellyfin", base)
        }
        val headers = if (!apiKey.isNullOrBlank()) mapOf("X-Emby-Token" to apiKey) else emptyMap()
        val streamUrl = if (item.kind == MediaKind.AUDIO) {
            "$base/Audio/${item.id}/universal?Container=mp3,aac,m4a,flac,ogg&AudioCodec=aac"
        } else {
            "$base/Videos/${item.id}/stream?static=true"
        }
        val clean = UrlSecurity.sanitizeExternalUrl(streamUrl, allowLoopback = false)
        ResolvedMediaStream(
            item = item.copy(playableUrl = clean),
            streamUrl = clean,
            mimeType = item.mimeType,
            headers = headers,
            kind = item.kind
        )
    }

    private fun resolveUserId(base: String, configuredUserId: String, apiKey: String?): String? {
        if (configuredUserId.isNotBlank()) return configuredUserId.trim()
        val users = runCatching { fetchJsonArray("$base/Users", apiKey) }.getOrNull() ?: return null
        return (users.firstOrNull() as? JsonObject)?.get("Id")?.jsonPrimitive?.contentOrNull
    }

    private fun parseItems(array: JsonArray, base: String): List<MediaCatalogItem> {
        val out = ArrayList<MediaCatalogItem>(array.size)
        for (el in array) {
            val obj = el as? JsonObject ?: continue
            val id = obj["Id"]?.jsonPrimitive?.contentOrNull ?: continue
            val name = obj["Name"]?.jsonPrimitive?.contentOrNull ?: continue
            val type = obj["Type"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
            val mediaType = obj["MediaType"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.US).orEmpty()
            val isFolder = obj["IsFolder"]?.jsonPrimitive?.contentOrNull == "true" ||
                type in setOf("collectionfolder", "folder", "musicartist", "musicalbum", "series", "season", "playlist")
            val kind = when {
                mediaType == "audio" || type in setOf("audio", "musicartist", "musicalbum") -> MediaKind.AUDIO
                else -> MediaKind.VIDEO
            }
            val artists = (obj["Artists"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.joinToString(", ")
                .orEmpty()
            val subtitle = artists.ifBlank {
                obj["Album"]?.jsonPrimitive?.contentOrNull
                    ?: obj["SeriesName"]?.jsonPrimitive?.contentOrNull
                    ?: obj["CollectionType"]?.jsonPrimitive?.contentOrNull?.replaceFirstChar { it.uppercase(Locale.US) }
                    ?: type.replaceFirstChar { it.uppercase(Locale.US) }
            }
            val runTimeTicks = obj["RunTimeTicks"]?.jsonPrimitive?.longOrNull ?: 0L
            val durationMs = if (runTimeTicks > 0L) runTimeTicks / 10_000L else 0L
            val hasPrimaryImg = (obj["ImageTags"] as? JsonObject)?.containsKey("Primary") == true
            val artUrl = if (hasPrimaryImg) {
                MediaSourceConfigStore.sanitizeArtworkUrl("$base/Items/$id/Images/Primary?maxHeight=240")
            } else null
            out.add(
                MediaCatalogItem(
                    id = id,
                    sourceId = SOURCE_ID,
                    title = name,
                    subtitle = subtitle,
                    artworkUrl = artUrl,
                    durationMs = durationMs,
                    kind = kind,
                    isContainer = isFolder
                )
            )
        }
        return out
    }

    private fun fetchJsonObject(url: String, apiKey: String?): JsonObject {
        val body = executeGet(url, apiKey)
        return SwonalJson.parseToJsonElement(body).jsonObject
    }

    private fun fetchJsonArray(url: String, apiKey: String?): JsonArray {
        val body = executeGet(url, apiKey)
        return SwonalJson.parseToJsonElement(body).jsonArray
    }

    private fun executeGet(url: String, apiKey: String?): String {
        val cleanUrl = UrlSecurity.sanitizeExternalUrl(url, allowLoopback = false)
        if (!apiKey.isNullOrBlank()) {
            MediaSourceConfigStore.requireHttpsForCredentials("Jellyfin", cleanUrl)
        }
        val req = Request.Builder()
            .url(cleanUrl)
            .header("Accept", "application/json")
            .apply {
                if (!apiKey.isNullOrBlank()) {
                    header("X-Emby-Token", apiKey)
                }
            }
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Jellyfin server HTTP ${resp.code}")
            }
            return resp.body?.string().orEmpty()
        }
    }

    companion object {
        const val SOURCE_ID = "jellyfin"
    }
}
