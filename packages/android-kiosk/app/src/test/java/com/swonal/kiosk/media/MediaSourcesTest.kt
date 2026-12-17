package com.swonal.kiosk.media

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.SecretCipher
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class MediaSourcesTest {

    private lateinit var db: SwonalDatabase
    private lateinit var store: MediaSourceConfigStore

    private val testCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String = "ENC::$plaintext"
        override fun decrypt(stored: String): String? = stored.removePrefix("ENC::")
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

    private fun stubClient(handler: (okhttp3.Request) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val (code, body) = handler(req)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "ERR")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

    @Test
    fun `direct stream source infers HLS and MP4 metadata cleanly`() = runBlocking {
        val source = DirectStreamMediaSource(store)
        assertTrue(source.isConfigured())
        assertTrue(source.canHandleUrl("https://cdn.example.com/live/master.m3u8"))
        assertFalse(source.canHandleUrl("file:///etc/passwd"))

        val resolved = source.resolveDirectUrl("https://cdn.example.com/live/master.m3u8")
        assertEquals(DirectStreamMediaSource.MIME_HLS, resolved.mimeType)
        assertEquals(MediaKind.VIDEO, resolved.kind)
        assertTrue(resolved.isLive)

        val mp3 = source.resolveDirectUrl("https://radio.example.com/workout.mp3")
        assertEquals("audio/mpeg", mp3.mimeType)
        assertEquals(MediaKind.AUDIO, mp3.kind)
    }

    @Test
    fun `youtube source parses piped search and resolves highest bitrate audio stream`() = runBlocking {
        store.updateYouTube("https://piped.example.com", audioOnly = true, newToken = "tok-yt")
        var seenAuthHeader: String? = null
        val client = stubClient { req ->
            seenAuthHeader = req.header("Authorization")
            when {
                req.url.encodedPath == "/search" -> 200 to """
                    {
                      "items": [
                        {
                          "type": "stream",
                          "url": "/watch?v=dQw4w9WgXcQ",
                          "title": "Workout Track",
                          "uploaderName": "Gym Artist",
                          "thumbnail": "http://127.0.0.1:8765/ssrf.png",
                          "duration": 212
                        }
                      ]
                    }
                """.trimIndent()
                req.url.encodedPath == "/streams/dQw4w9WgXcQ" -> 200 to """
                    {
                      "title": "Workout Track",
                      "uploader": "Gym Artist",
                      "duration": 212,
                      "hls": "https://cdn.example.com/hls/master.m3u8",
                      "audioStreams": [
                        {"url": "https://cdn.example.com/low.m4a", "mimeType": "audio/mp4", "bitrate": 64000},
                        {"url": "https://cdn.example.com/high.webm", "mimeType": "audio/webm", "bitrate": 160000}
                      ]
                    }
                """.trimIndent()
                else -> 404 to "{}"
            }
        }

        val yt = YouTubeMediaSource(store, httpClientOverride = client)
        assertTrue(yt.canHandleUrl("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(yt.canHandleUrl("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeMediaSource.extractVideoId("https://youtu.be/dQw4w9WgXcQ?t=10"))

        val results = yt.search("workout")
        assertEquals(1, results.size)
        assertEquals("dQw4w9WgXcQ", results[0].id)
        assertNull(results[0].artworkUrl) // loopback thumbnail rejected
        assertEquals("Bearer tok-yt", seenAuthHeader)

        val stream = yt.resolveStream(results[0])
        assertEquals("https://cdn.example.com/high.webm", stream.streamUrl)
        assertEquals(MediaKind.AUDIO, stream.kind)
        assertTrue(stream.audioOnly)
        assertEquals("audio/webm", stream.mimeType)
    }

    @Test
    fun `youtube source enforces audioOnly even when bridge returns VIDEO kind`() = runBlocking {
        store.updateYouTube("https://bridge.example.com", audioOnly = true)
        val client = stubClient { req ->
            if (req.url.encodedPath == "/streams/dQw4w9WgXcQ") {
                200 to """{"title":"Track","streamUrl":"https://cdn.example.com/master.m3u8","kind":"VIDEO"}"""
            } else 404 to "{}"
        }
        val yt = YouTubeMediaSource(store, httpClientOverride = client)
        val item = MediaCatalogItem(id = "dQw4w9WgXcQ", sourceId = YouTubeMediaSource.SOURCE_ID, title = "Track")
        val resolved = yt.resolveStream(item)
        assertEquals(MediaKind.AUDIO, resolved.kind)
        assertTrue(resolved.audioOnly)
    }

    @Test
    fun `plex source sends X-Plex-Token in header, never in artwork URL, and rejects cross-origin queued items`() = runBlocking {
        store.updatePlex("https://plex-a.example.com:32400", newToken = "plex-tok-xyz")
        var seenPlexHeader: String? = null
        val client = stubClient { req ->
            seenPlexHeader = req.header("X-Plex-Token")
            when {
                req.url.encodedPath == "/library/sections" -> 200 to """
                    {
                      "MediaContainer": {
                        "Directory": [
                          {"key": "1", "title": "Workout Music", "type": "artist"}
                        ]
                      }
                    }
                """.trimIndent()
                req.url.encodedPath == "/library/sections/1/all" -> 200 to """
                    {
                      "MediaContainer": {
                        "Metadata": [
                          {
                            "ratingKey": "42",
                            "title": "PR Song",
                            "type": "track",
                            "grandparentTitle": "Lift Band",
                            "thumb": "/library/metadata/42/thumb/1",
                            "duration": 180000,
                            "Media": [{"Part": [{"key": "/library/parts/99/file.mp3"}]}]
                          }
                        ]
                      }
                    }
                """.trimIndent()
                else -> 404 to "{}"
            }
        }

        val plex = PlexMediaSource(store, httpClientOverride = client)
        val root = plex.browse(null)
        assertTrue(root.any { it.id == "section:1" && it.title == "Workout Music" })
        assertEquals("plex-tok-xyz", seenPlexHeader)

        val tracks = plex.browse("section:1")
        assertEquals(1, tracks.size)
        assertFalse(tracks[0].artworkUrl.orEmpty().contains("plex-tok-xyz"))
        assertEquals("plex-tok-xyz", tracks[0].headers["X-Plex-Token"])

        val stream = plex.resolveStream(tracks[0])
        assertEquals("https://plex-a.example.com:32400/library/parts/99/file.mp3", stream.streamUrl)
        assertEquals("plex-tok-xyz", stream.headers["X-Plex-Token"])

        // Switching Plex server must refuse sending the new token to an item queued from the old server
        store.updatePlex("https://plex-b.example.com:32400", newToken = "plex-tok-new")
        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking {
                plex.resolveStream(tracks[0])
            }
        }
    }

    @Test
    fun `jellyfin source sends X-Emby-Token in header and resolves audio and video streams`() = runBlocking {
        store.updateJellyfin("https://jellyfin.example.com:8920", userId = "user-1", newApiKey = "jf-key-999")
        var seenEmbyHeader: String? = null
        val client = stubClient { req ->
            seenEmbyHeader = req.header("X-Emby-Token")
            when {
                req.url.encodedPath == "/Users/user-1/Views" -> 200 to """
                    {
                      "Items": [
                        {"Id": "lib-1", "Name": "Movies", "Type": "CollectionFolder", "IsFolder": true, "CollectionType": "movies"}
                      ]
                    }
                """.trimIndent()
                req.url.encodedPath == "/Users/user-1/Items" -> 200 to """
                    {
                      "Items": [
                        {"Id": "vid-7", "Name": "Lifting Documentary", "Type": "Movie", "MediaType": "Video", "RunTimeTicks": 36000000000}
                      ]
                    }
                """.trimIndent()
                else -> 404 to "{}"
            }
        }

        val jellyfin = JellyfinMediaSource(store, httpClientOverride = client)
        val views = jellyfin.browse(null)
        assertEquals(1, views.size)
        assertTrue(views[0].isContainer)
        assertEquals("jf-key-999", seenEmbyHeader)

        val movies = jellyfin.browse("lib-1")
        assertEquals(1, movies.size)
        assertEquals(MediaKind.VIDEO, movies[0].kind)
        assertEquals(3_600_000L, movies[0].durationMs)

        val resolved = jellyfin.resolveStream(movies[0])
        assertEquals("https://jellyfin.example.com:8920/Videos/vid-7/stream?static=true", resolved.streamUrl)
        assertEquals("jf-key-999", resolved.headers["X-Emby-Token"])
    }

    @Test
    fun `credentialed playback interceptor blocks HTTP and cross-origin HLS subrequests while allowing HTTPS same-origin`() {
        var networkCalls = 0
        val baseClient = OkHttpClient.Builder()
            .addInterceptor(
                CredentialedPlaybackInterceptor(
                    allowedOriginUrl = "https://plex.example.com:32400/video/:/transcode/universal/start.m3u8",
                    credentialHeaderNames = setOf("X-Plex-Token")
                )
            )
            .addInterceptor(Interceptor { chain ->
                networkCalls++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("segment-bytes".toResponseBody("video/MP2T".toMediaType()))
                    .build()
            })
            .build()

        // 1. Cleartext HTTP HLS segment subrequest carrying X-Plex-Token MUST be rejected before hitting network
        assertThrows(java.io.IOException::class.java) {
            val httpSeg = okhttp3.Request.Builder()
                .url("http://plex.example.com:32400/video/seg0.ts")
                .header("X-Plex-Token", "plex-secret")
                .get()
                .build()
            baseClient.newCall(httpSeg).execute().close()
        }
        assertEquals(0, networkCalls)

        // 2. Cross-origin HTTPS HLS segment subrequest carrying X-Plex-Token MUST be rejected
        assertThrows(java.io.IOException::class.java) {
            val crossOriginSeg = okhttp3.Request.Builder()
                .url("https://other-host.example.com/video/seg0.ts")
                .header("X-Plex-Token", "plex-secret")
                .get()
                .build()
            baseClient.newCall(crossOriginSeg).execute().close()
        }
        assertEquals(0, networkCalls)

        // 3. Same-origin HTTPS HLS segment subrequest carrying X-Plex-Token succeeds
        val safeSeg = okhttp3.Request.Builder()
            .url("https://plex.example.com:32400/video/seg0.ts")
            .header("X-Plex-Token", "plex-secret")
            .get()
            .build()
        baseClient.newCall(safeSeg).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals(1, networkCalls)

        // 4. Unauthenticated HTTP segment (no credential header) remains permitted
        val unauthHttp = okhttp3.Request.Builder()
            .url("http://cdn.example.com/public/seg0.ts")
            .get()
            .build()
        baseClient.newCall(unauthHttp).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals(2, networkCalls)
    }
}
