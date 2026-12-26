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
import java.net.URL
import java.util.Locale
import java.util.UUID

/**
 * Encrypted settings store for [MediaSource] adapters backed by [SwonalDatabase] settings table.
 * - All tokens/API keys are encrypted via [SecretCipher] (Android Keystore AES-256-GCM with local fallback).
 * - All server/stream URLs are validated with [UrlSecurity.sanitizeExternalUrl].
 * - Credentialed sources require `https://` to prevent cleartext credential transmission (CWE-319).
 * - Changing a source's origin (scheme, host, or effective port) never silently carries an old
 *   credential to the new origin (CWE-522).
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

    suspend fun loadView(): MediaStageConfigView = toView(loadRaw())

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
        val nextToken = resolveNextCredential(
            sourceLabel = "Plex",
            previousUrl = cur.plexUrl,
            nextUrl = cleanUrl,
            existingEnc = cur.plexTokenEnc,
            newPlaintext = newToken,
            clearExisting = clearToken
        )
        cur.copy(plexUrl = cleanUrl, plexTokenEnc = nextToken)
    }

    suspend fun updateJellyfin(
        url: String,
        userId: String = "",
        newApiKey: String? = null,
        clearApiKey: Boolean = false
    ): MediaStageConfigView = update { cur ->
        val cleanUrl = sanitizeOptionalUrl(url)
        val nextKey = resolveNextCredential(
            sourceLabel = "Jellyfin",
            previousUrl = cur.jellyfinUrl,
            nextUrl = cleanUrl,
            existingEnc = cur.jellyfinApiKeyEnc,
            newPlaintext = newApiKey,
            clearExisting = clearApiKey
        )
        cur.copy(
            jellyfinUrl = cleanUrl,
            jellyfinUserId = userId.trim(),
            jellyfinApiKeyEnc = nextKey
        )
    }

    suspend fun updateYouTube(
        extractorUrl: String,
        audioOnly: Boolean,
        newToken: String? = null,
        clearToken: Boolean = false
    ): MediaStageConfigView = update { cur ->
        val cleanUrl = sanitizeOptionalUrl(extractorUrl)
        val nextToken = resolveNextCredential(
            sourceLabel = "YouTube extractor",
            previousUrl = cur.youtubeExtractorUrl,
            nextUrl = cleanUrl,
            existingEnc = cur.youtubeExtractorTokenEnc,
            newPlaintext = newToken,
            clearExisting = clearToken
        )
        cur.copy(
            youtubeExtractorUrl = cleanUrl,
            youtubeExtractorTokenEnc = nextToken,
            youtubeAudioOnly = audioOnly
        )
    }

    /**
     * Atomically validates all three configurable media sources before encrypting or persisting
     * any change, so a validation error on one source never leaves another source half-mutated.
     */
    suspend fun updateAll(
        youtubeUrl: String,
        youtubeAudioOnly: Boolean,
        newYoutubeToken: String? = null,
        clearYoutubeToken: Boolean = false,
        plexUrl: String,
        newPlexToken: String? = null,
        clearPlexToken: Boolean = false,
        jellyfinUrl: String,
        jellyfinUserId: String = "",
        newJellyfinApiKey: String? = null,
        clearJellyfinApiKey: Boolean = false
    ): MediaStageConfigView = update { cur ->
        val cleanYtUrl = sanitizeOptionalUrl(youtubeUrl)
        val cleanPlexUrl = sanitizeOptionalUrl(plexUrl)
        val cleanJfUrl = sanitizeOptionalUrl(jellyfinUrl)

        // Validate all credential/origin/HTTPS rules BEFORE encrypting or mutating anything
        validateCredentialTransition(
            sourceLabel = "YouTube extractor",
            previousUrl = cur.youtubeExtractorUrl,
            nextUrl = cleanYtUrl,
            hasExisting = !cur.youtubeExtractorTokenEnc.isNullOrBlank(),
            hasNew = !newYoutubeToken.isNullOrBlank(),
            clearExisting = clearYoutubeToken
        )
        validateCredentialTransition(
            sourceLabel = "Plex",
            previousUrl = cur.plexUrl,
            nextUrl = cleanPlexUrl,
            hasExisting = !cur.plexTokenEnc.isNullOrBlank(),
            hasNew = !newPlexToken.isNullOrBlank(),
            clearExisting = clearPlexToken
        )
        validateCredentialTransition(
            sourceLabel = "Jellyfin",
            previousUrl = cur.jellyfinUrl,
            nextUrl = cleanJfUrl,
            hasExisting = !cur.jellyfinApiKeyEnc.isNullOrBlank(),
            hasNew = !newJellyfinApiKey.isNullOrBlank(),
            clearExisting = clearJellyfinApiKey
        )

        cur.copy(
            youtubeExtractorUrl = cleanYtUrl,
            youtubeExtractorTokenEnc = applyCredentialTransition(cur.youtubeExtractorTokenEnc, newYoutubeToken, clearYoutubeToken, cleanYtUrl),
            youtubeAudioOnly = youtubeAudioOnly,
            plexUrl = cleanPlexUrl,
            plexTokenEnc = applyCredentialTransition(cur.plexTokenEnc, newPlexToken, clearPlexToken, cleanPlexUrl),
            jellyfinUrl = cleanJfUrl,
            jellyfinUserId = jellyfinUserId.trim(),
            jellyfinApiKeyEnc = applyCredentialTransition(cur.jellyfinApiKeyEnc, newJellyfinApiKey, clearJellyfinApiKey, cleanJfUrl)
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

    private fun resolveNextCredential(
        sourceLabel: String,
        previousUrl: String,
        nextUrl: String,
        existingEnc: String?,
        newPlaintext: String?,
        clearExisting: Boolean
    ): String? {
        validateCredentialTransition(
            sourceLabel = sourceLabel,
            previousUrl = previousUrl,
            nextUrl = nextUrl,
            hasExisting = !existingEnc.isNullOrBlank(),
            hasNew = !newPlaintext.isNullOrBlank(),
            clearExisting = clearExisting
        )
        return applyCredentialTransition(existingEnc, newPlaintext, clearExisting, nextUrl)
    }

    private fun validateCredentialTransition(
        sourceLabel: String,
        previousUrl: String,
        nextUrl: String,
        hasExisting: Boolean,
        hasNew: Boolean,
        clearExisting: Boolean
    ) {
        if (nextUrl.isBlank()) return
        val originChanged = previousUrl.isNotBlank() && !isSameOrigin(previousUrl, nextUrl)
        if (originChanged && hasExisting && !hasNew && !clearExisting) {
            throw IllegalArgumentException(
                "$sourceLabel server changed; enter a new token or clear the existing token"
            )
        }
        val willHaveCredential = when {
            clearExisting -> false
            hasNew -> true
            else -> hasExisting
        }
        if (willHaveCredential) {
            requireHttpsForCredentials(sourceLabel, nextUrl)
        }
    }

    private fun applyCredentialTransition(
        existingEnc: String?,
        newPlaintext: String?,
        clearExisting: Boolean,
        nextUrl: String
    ): String? {
        if (nextUrl.isBlank() || clearExisting) return null
        if (!newPlaintext.isNullOrBlank()) return cipher.encrypt(newPlaintext.trim())
        return existingEnc
    }

    private suspend fun update(transform: (StoredMediaStageConfig) -> StoredMediaStageConfig): MediaStageConfigView =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val cur = loadRaw()
                val next = transform(cur)
                db.setSetting(SETTING_MEDIA_STAGE_CONFIG, SwonalJson.encodeToString(next))
                toView(next)
            }
        }

    private fun toView(cfg: StoredMediaStageConfig): MediaStageConfigView = MediaStageConfigView(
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

    private fun sanitizeOptionalUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return UrlSecurity.sanitizeExternalUrl(trimmed, allowLoopback = false)
    }

    companion object {
        const val SETTING_MEDIA_STAGE_CONFIG = "media_stage_config_json"
        private const val MAX_BOOKMARKS = 64

        fun isSameOrigin(urlA: String, urlB: String): Boolean {
            val a = runCatching { URL(urlA.trim()) }.getOrNull() ?: return false
            val b = runCatching { URL(urlB.trim()) }.getOrNull() ?: return false
            val protoA = a.protocol.lowercase(Locale.US)
            val protoB = b.protocol.lowercase(Locale.US)
            if (protoA != protoB) return false
            val hostA = a.host.orEmpty().lowercase(Locale.US).removePrefix("[").removeSuffix("]")
            val hostB = b.host.orEmpty().lowercase(Locale.US).removePrefix("[").removeSuffix("]")
            if (hostA != hostB) return false
            return effectivePort(a) == effectivePort(b)
        }

        fun requireHttpsForCredentials(sourceLabel: String, url: String) {
            val parsed = runCatching { URL(url.trim()) }.getOrNull()
                ?: throw IllegalArgumentException("$sourceLabel URL must be a valid https:// URL")
            require(parsed.protocol.equals("https", ignoreCase = true)) {
                "$sourceLabel requires https:// when using a token or API key"
            }
        }

        fun sanitizeArtworkUrl(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            return runCatching { UrlSecurity.sanitizeExternalUrl(trimmed, allowLoopback = false) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
        }

        private fun effectivePort(url: URL): Int =
            if (url.port != -1) url.port else url.defaultPort
    }
}
