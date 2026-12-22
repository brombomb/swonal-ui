package com.swonal.kiosk.media

/**
 * Pluggable media source adapter for the native Media3 ExoPlayer stage.
 *
 * Generic-first contract: any audio or video backend (direct HLS/MP4 URLs, YouTube Music /
 * YouTube via Piped/Invidious/yt-dlp, Plex, Jellyfin, etc.) implements this interface so the
 * kiosk player, dock controls, queue, and hardware safety guards stay completely source-agnostic.
 */
interface MediaSource {
    val descriptor: MediaSourceDescriptor

    suspend fun isConfigured(): Boolean

    suspend fun browse(containerId: String? = null): List<MediaCatalogItem>

    suspend fun search(query: String): List<MediaCatalogItem> = emptyList()

    suspend fun resolveStream(item: MediaCatalogItem): ResolvedMediaStream

    fun canHandleUrl(url: String): Boolean = false

    suspend fun resolveDirectUrl(url: String): ResolvedMediaStream? = null
}

/**
 * Ordered registry of all installed [MediaSource] adapters.
 */
class MediaSourceRegistry(sources: List<MediaSource>) {
    private val orderedSources: List<MediaSource> = sources.toList()
    private val byId: Map<String, MediaSource> = orderedSources.associateBy { it.descriptor.id }

    fun sources(): List<MediaSource> = orderedSources

    fun get(sourceId: String): MediaSource? = byId[sourceId]

    fun findForUrl(url: String): MediaSource? =
        orderedSources.firstOrNull { it.canHandleUrl(url) }
}
