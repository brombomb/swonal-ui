package com.swonal.kiosk.media

import kotlinx.serialization.Serializable

/**
 * Broad media type rendered by [NativeMediaStageController].
 * - [AUDIO]: plays in background even when the stage is minimized, showing metadata in the dock.
 * - [VIDEO]: hardware-decoded via Media3 ExoPlayer onto the native video stage (and continues
 *   audio playback cleanly when minimized, e.g., when weight engages).
 */
@Serializable
enum class MediaKind {
    AUDIO,
    VIDEO
}

enum class MediaSourceCapability {
    BROWSE,
    SEARCH,
    PLAY_URL,
    AUDIO,
    VIDEO,
    CONFIGURABLE
}

data class MediaSourceDescriptor(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val capabilities: Set<MediaSourceCapability>
)

data class MediaCatalogItem(
    val id: String,
    val sourceId: String,
    val title: String,
    val subtitle: String = "",
    val artworkUrl: String? = null,
    val durationMs: Long = 0L,
    val kind: MediaKind = MediaKind.AUDIO,
    val isContainer: Boolean = false,
    val playableUrl: String? = null,
    val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap()
)

data class ResolvedMediaStream(
    val item: MediaCatalogItem,
    val streamUrl: String,
    val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val isLive: Boolean = false,
    val kind: MediaKind = item.kind,
    val audioOnly: Boolean = false
)

data class MediaPlaybackSnapshot(
    val isActive: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isExpanded: Boolean = false,
    val hasVideo: Boolean = false,
    val sourceId: String? = null,
    val sourceName: String = "",
    val currentItem: MediaCatalogItem? = null,
    val queue: List<MediaCatalogItem> = emptyList(),
    val queueIndex: Int = -1,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val error: String? = null
) {
    val canSkipPrevious: Boolean
        get() = queueIndex > 0 || positionMs > 3_000L

    val canSkipNext: Boolean
        get() = queue.isNotEmpty() && queueIndex in 0 until (queue.size - 1)
}

@Serializable
data class DirectStreamBookmark(
    val id: String,
    val title: String,
    val url: String,
    val kind: MediaKind = MediaKind.AUDIO,
    val subtitle: String = ""
)

@Serializable
data class StoredMediaStageConfig(
    val plexUrl: String = "",
    val plexTokenEnc: String? = null,
    val jellyfinUrl: String = "",
    val jellyfinApiKeyEnc: String? = null,
    val jellyfinUserId: String = "",
    val youtubeExtractorUrl: String = "",
    val youtubeExtractorTokenEnc: String? = null,
    val youtubeAudioOnly: Boolean = true,
    val directBookmarks: List<DirectStreamBookmark> = emptyList()
)

/**
 * Redacted view of [StoredMediaStageConfig] for UI forms and diagnostics (never exposes raw secrets).
 */
data class MediaStageConfigView(
    val plexUrl: String = "",
    val hasPlexToken: Boolean = false,
    val jellyfinUrl: String = "",
    val hasJellyfinApiKey: Boolean = false,
    val jellyfinUserId: String = "",
    val youtubeExtractorUrl: String = "",
    val hasYoutubeExtractorToken: Boolean = false,
    val youtubeAudioOnly: Boolean = true,
    val directBookmarks: List<DirectStreamBookmark> = emptyList()
)
