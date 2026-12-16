package com.swonal.kiosk.media

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.SecretCipher
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.util.UUID

/**
 * Encrypted settings store for [MediaSource] adapters backed by [SwonalDatabase] settings table.
 * All tokens/API keys are encrypted via [SecretCipher] (Android Keystore AES-256-GCM with local
 * fallback) and all server/stream URLs are validated with [UrlSecurity.sanitizeExternalUrl].
 */
class MediaSourceConfigStore(
    private val db: SwonalDatabase,
    private val cipher: SecretCipher
) {
    private val mutex = Mutex()

    suspend fun loadRaw(): StoredMediaStageConfig = withContext(Dispatchers.IO) {
        val raw = db.getSetting(SETTING_MEDIA_STAGE_CONFIG) ?: return@withContext StoredMediaStageConfig()
        runCatching { SwonalJson.decodeFromString<StoredMediaStageConfig>(raw) }
            .getOrDefault(StoredMediaStageConfig())
    }

    suspend fun loadView(): MediaStageConfigView {
        val cfg = loadRaw()
        return MediaStageConfigView(
            plexUrl = cfg.plexUrl,
            hasPlexToken = !cfg.plexTokenEnc.isNullOrBlank(),
            jellyfinUrl = cfg.jellyfinUrl,
            hasJellyfinApiKey = !cfg.jellyfinApiKeyEnc.isNullOrBlank(),
            jellyfinUserId = cfg.jellyfinUserId,
            youtubeExtractorUrl = cfg.youtubeExtractorUrl,
            hasYoutubeExtractorToken = !cfg.youtubeExtractorTokenEnc.isNullOrBlank(),
            youtubeAudioOnly = cfg.youtubeAudioOnly,
            directBookmarks = cfg.directBookmarks
        )
    }

    suspend fun decryptPlexToken(cfg: StoredMediaStageConfig? = null): String? {
        val enc = (cfg ?: loadRaw()).plexTokenEnc?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { cipher.decrypt(enc) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    suspend fun decryptJellyfinApiKey(cfg: StoredMediaStageConfig? = null): String? {
        val enc = (cfg ?: loadRaw()).jellyfinApiKeyEnc?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { cipher.decrypt(enc) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    suspend fun decryptYoutubeExtractorToken(cfg: StoredMediaStageConfig? = null): String? {
        val enc = (cfg ?: loadRaw()).youtubeExtractorTokenEnc?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { cipher.decrypt(enc) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    suspend fun updatePlex(
        url: String,
        newToken: String? = null,
        clearToken: Boolean = false
    ): MediaStageConfigView = update { cur ->
        val cleanUrl = sanitizeOptionalUrl(url)
        val encToken = when {
            clearToken -> null
            !newToken.isNullOrBlank() -> cipher.encrypt(newToken.trim())
            else -> cur.plexTokenEnc
        }
        cur.copy(plexUrl = cleanUrl, plexTokenEnc = encToken)
    }

    suspend fun updateJellyfin(
        url: String,
        userId: String = "",
        newApiKey: String? = null,
        clearApiKey: Boolean = false
    ): MediaStageConfigView = update { cur ->
        val cleanUrl = sanitizeOptionalUrl(url)
        val encKey = when {
            clearApiKey -> null
            !newApiKey.isNullOrBlank() -> cipher.encrypt(newApiKey.trim())
            else -> cur.jellyfinApiKeyEnc
        }
        cur.copy(
            jellyfinUrl = cleanUrl,
            jellyfinUserId = userId.trim(),
            jellyfinApiKeyEnc = encKey
        )
    }

    suspend fun updateYouTube(
        extractorUrl: String,
        audioOnly: Boolean,
        newToken: String? = null,
        clearToken: Boolean = false
    ): MediaStageConfigView = update { cur ->
        val cleanUrl = sanitizeOptionalUrl(extractorUrl)
        val encToken = when {
            clearToken -> null
            !newToken.isNullOrBlank() -> cipher.encrypt(newToken.trim())
            else -> cur.youtubeExtractorTokenEnc
        }
        cur.copy(
            youtubeExtractorUrl = cleanUrl,
            youtubeExtractorTokenEnc = encToken,
            youtubeAudioOnly = audioOnly
        )
    }

    suspend fun addDirectBookmark(
        title: String,
        url: String,
        kind: MediaKind = MediaKind.AUDIO,
        subtitle: String = ""
    ): DirectStreamBookmark {
        val cleanUrl = UrlSecurity.sanitizeExternalUrl(url, allowLoopback = false)
        require(cleanUrl.isNotBlank()) { "Stream URL is required" }
        val cleanTitle = title.trim().ifBlank { cleanUrl.substringAfterLast('/').ifBlank { cleanUrl } }
        val bookmark = DirectStreamBookmark(
            id = "bm_${UUID.randomUUID().toString().take(8)}",
            title = cleanTitle,
            url = cleanUrl,
            kind = kind,
            subtitle = subtitle.trim()
        )
        update { cur ->
            val withoutDup = cur.directBookmarks.filterNot { it.url.equals(cleanUrl, ignoreCase = true) }
            cur.copy(directBookmarks = (listOf(bookmark) + withoutDup).take(MAX_BOOKMARKS))
        }
        return bookmark
    }

    suspend fun removeDirectBookmark(bookmarkId: String): MediaStageConfigView = update { cur ->
        cur.copy(directBookmarks = cur.directBookmarks.filterNot { it.id == bookmarkId })
    }

    private suspend fun update(transform: (StoredMediaStageConfig) -> StoredMediaStageConfig): MediaStageConfigView =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val cur = loadRaw()
                val next = transform(cur)
                db.setSetting(SETTING_MEDIA_STAGE_CONFIG, SwonalJson.encodeToString(next))
                MediaStageConfigView(
                    plexUrl = next.plexUrl,
                    hasPlexToken = !next.plexTokenEnc.isNullOrBlank(),
                    jellyfinUrl = next.jellyfinUrl,
                    hasJellyfinApiKey = !next.jellyfinApiKeyEnc.isNullOrBlank(),
                    jellyfinUserId = next.jellyfinUserId,
                    youtubeExtractorUrl = next.youtubeExtractorUrl,
                    hasYoutubeExtractorToken = !next.youtubeExtractorTokenEnc.isNullOrBlank(),
                    youtubeAudioOnly = next.youtubeAudioOnly,
                    directBookmarks = next.directBookmarks
                )
            }
        }

    private fun sanitizeOptionalUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return UrlSecurity.sanitizeExternalUrl(trimmed, allowLoopback = false)
    }

    companion object {
        const val SETTING_MEDIA_STAGE_CONFIG = "media_stage_config_json"
        private const val MAX_BOOKMARKS = 64
    }
}
