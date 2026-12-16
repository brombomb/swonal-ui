package com.swonal.kiosk.media

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.SecretCipher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class MediaSourceConfigStoreTest {

    private lateinit var db: SwonalDatabase
    private lateinit var store: MediaSourceConfigStore

    private val testCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String = "ENC::$plaintext"
        override fun decrypt(stored: String): String? =
            if (stored.startsWith("ENC::")) stored.removePrefix("ENC::") else stored
    }

    @BeforeEach
    fun setUp() {
        db = SwonalDatabase(dbPath = ":memory:")
        store = MediaSourceConfigStore(db, testCipher)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    @Test
    fun `encrypts tokens at rest and redacts them from view`() = runBlocking {
        store.updatePlex("https://plex.local:32400/", newToken = "plex-secret-123")
        store.updateJellyfin("https://jellyfin.local:8920/", userId = "u1", newApiKey = "jf-secret-456")
        store.updateYouTube("https://piped.example.com/", audioOnly = false, newToken = "yt-secret-789")

        val rawJson = db.getSetting(MediaSourceConfigStore.SETTING_MEDIA_STAGE_CONFIG).orEmpty()
        assertTrue(rawJson.contains("ENC::plex-secret-123"))
        assertTrue(rawJson.contains("ENC::jf-secret-456"))
        assertTrue(rawJson.contains("ENC::yt-secret-789"))

        val view = store.loadView()
        assertEquals("https://plex.local:32400", view.plexUrl)
        assertTrue(view.hasPlexToken)
        assertEquals("https://jellyfin.local:8920", view.jellyfinUrl)
        assertEquals("u1", view.jellyfinUserId)
        assertTrue(view.hasJellyfinApiKey)
        assertEquals("https://piped.example.com", view.youtubeExtractorUrl)
        assertTrue(view.hasYoutubeExtractorToken)
        assertFalse(view.youtubeAudioOnly)

        assertEquals("plex-secret-123", store.decryptPlexToken())
        assertEquals("jf-secret-456", store.decryptJellyfinApiKey())
        assertEquals("yt-secret-789", store.decryptYoutubeExtractorToken())

        store.updatePlex("https://plex.local:32400", clearToken = true)
        assertNull(store.decryptPlexToken())
        assertFalse(store.loadView().hasPlexToken)
    }

    @Test
    fun `requires HTTPS for credentialed sources and allows unauthenticated HTTP`() = runBlocking {
        // Unauthenticated HTTP is permitted
        store.updatePlex("http://192.168.1.20:32400")
        assertEquals("http://192.168.1.20:32400", store.loadView().plexUrl)

        // Credentialed HTTP is rejected
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.updatePlex("http://192.168.1.20:32400", newToken = "secret")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.updateJellyfin("http://192.168.1.20:8096", newApiKey = "secret")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.updateYouTube("http://192.168.1.20:8080", audioOnly = true, newToken = "secret")
            }
        }
    }

    @Test
    fun `refuses carrying saved credential to a different origin without replacement or clear`() = runBlocking {
        store.updatePlex("https://plex-a.example.com:32400", newToken = "tok-a")

        // Changing origin while leaving token blank must fail
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.updatePlex("https://plex-b.example.com:32400")
            }
        }
        assertEquals("https://plex-a.example.com:32400", store.loadView().plexUrl)
        assertEquals("tok-a", store.decryptPlexToken())

        // Changing origin WITH a replacement token succeeds
        store.updatePlex("https://plex-b.example.com:32400", newToken = "tok-b")
        assertEquals("https://plex-b.example.com:32400", store.loadView().plexUrl)
        assertEquals("tok-b", store.decryptPlexToken())
    }

    @Test
    fun `updateAll saves atomically and leaves all settings untouched on validation failure`() = runBlocking {
        store.updateYouTube("https://piped.example.com", audioOnly = true, newToken = "yt-keep-me")
        store.updatePlex("https://plex.example.com:32400", newToken = "plex-keep-me")

        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.updateAll(
                    youtubeUrl = "https://piped.example.com",
                    youtubeAudioOnly = false,
                    clearYoutubeToken = true,
                    plexUrl = "http://127.0.0.1:32400", // invalid loopback URL
                    jellyfinUrl = ""
                )
            }
        }

        // YouTube token must NOT have been deleted
        assertEquals("yt-keep-me", store.decryptYoutubeExtractorToken())
        assertTrue(store.loadView().youtubeAudioOnly)
        assertEquals("plex-keep-me", store.decryptPlexToken())
    }

    @Test
    fun `rejects loopback and metadata URLs for SSRF safety and artwork`() = runBlocking {
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.updatePlex("https://127.0.0.1:32400")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.updateJellyfin("http://169.254.169.254/latest/meta-data")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.addDirectBookmark("Local", "http://localhost:8765/status")
            }
        }

        assertNull(MediaSourceConfigStore.sanitizeArtworkUrl("http://127.0.0.1:8765/health"))
        assertEquals(
            "https://img.example.com/art.jpg",
            MediaSourceConfigStore.sanitizeArtworkUrl("https://img.example.com/art.jpg")
        )
    }

    @Test
    fun `manages direct stream bookmarks with deduplication`() = runBlocking {
        val first = store.addDirectBookmark("Lo-Fi Radio", "https://stream.example.com/lofi.m3u8", MediaKind.AUDIO)
        val second = store.addDirectBookmark("Gym TV", "https://tv.example.com/live.m3u8", MediaKind.VIDEO)
        val updatedFirst = store.addDirectBookmark("Lo-Fi HD", "https://stream.example.com/lofi.m3u8", MediaKind.AUDIO)

        val list = store.loadView().directBookmarks
        assertEquals(2, list.size)
        assertEquals("Lo-Fi HD", list[0].title)
        assertEquals(second.id, list[1].id)
        assertFalse(list.any { it.id == first.id })

        store.removeDirectBookmark(updatedFirst.id)
        val afterRemove = store.loadView().directBookmarks
        assertEquals(1, afterRemove.size)
        assertEquals(second.id, afterRemove[0].id)
    }
}
