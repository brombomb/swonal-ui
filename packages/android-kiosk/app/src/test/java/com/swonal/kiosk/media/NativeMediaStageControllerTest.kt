package com.swonal.kiosk.media

import androidx.media3.ui.PlayerView
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.SecretCipher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.coroutines.CoroutineContext

class NativeMediaStageControllerTest {

    private val immediateDispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            block.run()
        }
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }
        fun runCurrent() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private lateinit var db: SwonalDatabase
    private lateinit var store: MediaSourceConfigStore

    private class FakeBackend : MediaPlayerBackend {
        var activeListener: MediaPlayerBackend.Listener? = null
        var preparedStreams = mutableListOf<ResolvedMediaStream>()
        var isPlaying = false
        var stoppedCount = 0
        var releasedCount = 0
        var lastVolume = 1.0f
        var positionMs = 0L
        var durationMs = 120_000L
        var throwOnPrepare: RuntimeException? = null

        override fun setListener(listener: MediaPlayerBackend.Listener?) {
            this.activeListener = listener
        }

        override fun prepareAndPlay(stream: ResolvedMediaStream) {
            throwOnPrepare?.let { throw it }
            preparedStreams.add(stream)
            isPlaying = true
            positionMs = 0L
            activeListener?.onPlaybackStateChanged(
                isPlaying = true,
                isBuffering = false,
                hasVideo = !stream.audioOnly && stream.kind == MediaKind.VIDEO,
                durationMs = durationMs
            )
        }

        override fun play() {
            isPlaying = true
            activeListener?.onPlaybackStateChanged(true, false, false, durationMs)
        }

        override fun pause() {
            isPlaying = false
            activeListener?.onPlaybackStateChanged(false, false, false, durationMs)
        }

        override fun stop() {
            isPlaying = false
            stoppedCount++
        }

        override fun seekTo(positionMs: Long) {
            this.positionMs = positionMs
        }

        override fun setVolume(volume: Float) {
            lastVolume = volume
        }

        override fun currentPositionMs(): Long = positionMs

        override fun durationMs(): Long = durationMs

        override fun attachView(view: PlayerView) = Unit

        override fun detachView(view: PlayerView) = Unit

        override fun release() {
            isPlaying = false
            releasedCount++
        }
    }

    private val testCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String = plaintext
        override fun decrypt(stored: String): String? = stored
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
    fun `video expands when weight is off and minimizes immediately for safety when weight engages`() = runBlocking {
        val backend = FakeBackend()
        var weightEngaged = false
        val registry = MediaSourceRegistry(listOf(DirectStreamMediaSource(store)))
        val controller = NativeMediaStageController(
            registry = registry,
            configStore = store,
            backend = backend,
            isWeightEngaged = { weightEngaged },
            mainDispatcher = immediateDispatcher,
            ioDispatcher = immediateDispatcher
        )

        val videoItem = MediaCatalogItem(
            id = "v1",
            sourceId = DirectStreamMediaSource.SOURCE_ID,
            title = "Workout Video",
            kind = MediaKind.VIDEO,
            playableUrl = "https://cdn.example.com/workout.mp4"
        )
        controller.playItem(videoItem, allowExpand = true)

        assertTrue(controller.stateFlow.value.isActive)
        assertTrue(controller.stateFlow.value.isPlaying)
        assertTrue(controller.stateFlow.value.isExpanded)
        assertTrue(controller.stateFlow.value.hasVideo)

        // Motor weight engages -> stage must collapse while audio keeps playing
        weightEngaged = true
        controller.minimizeForSafety()
        assertFalse(controller.stateFlow.value.isExpanded)
        assertTrue(controller.stateFlow.value.isPlaying)

        // Attempting to re-expand while weight is engaged must be refused
        assertFalse(controller.expand(allowExpand = true))
        assertFalse(controller.stateFlow.value.isExpanded)

        // Stopping releases the backend completely
        controller.stopAndRelease()
        assertFalse(controller.stateFlow.value.isActive)
        assertEquals(1, backend.releasedCount)
    }

    @Test
    fun `queue advances on next, previous, and track end, and respects ducking`() = runBlocking {
        val backend = FakeBackend()
        val registry = MediaSourceRegistry(listOf(DirectStreamMediaSource(store)))
        val controller = NativeMediaStageController(
            registry = registry,
            configStore = store,
            backend = backend,
            mainDispatcher = immediateDispatcher,
            ioDispatcher = immediateDispatcher
        )

        val track1 = MediaCatalogItem(
            id = "a1",
            sourceId = DirectStreamMediaSource.SOURCE_ID,
            title = "Track 1",
            kind = MediaKind.AUDIO,
            playableUrl = "https://cdn.example.com/1.mp3"
        )
        val track2 = MediaCatalogItem(
            id = "a2",
            sourceId = DirectStreamMediaSource.SOURCE_ID,
            title = "Track 2",
            kind = MediaKind.AUDIO,
            playableUrl = "https://cdn.example.com/2.mp3"
        )

        controller.playItem(track1, queue = listOf(track1, track2))
        assertEquals("a1", controller.stateFlow.value.currentItem?.id)
        assertFalse(controller.stateFlow.value.isExpanded)

        // Ducking lowers volume; unducking restores it
        controller.setDucked(true)
        assertEquals(0.25f, backend.lastVolume)
        controller.setDucked(false)
        assertEquals(1.0f, backend.lastVolume)

        // Track ends -> auto-advances to track 2
        backend.activeListener?.onEnded()
        assertEquals("a2", controller.stateFlow.value.currentItem?.id)
        assertEquals(1, controller.stateFlow.value.queueIndex)

        // Previous goes back to track 1 when position <= 3s
        backend.positionMs = 1_000L
        controller.previous()
        assertEquals("a1", controller.stateFlow.value.currentItem?.id)

        // Clear error works cleanly
        backend.activeListener?.onError("Network hiccup")
        assertEquals("Network hiccup", controller.stateFlow.value.error)
        controller.clearError()
        assertNull(controller.stateFlow.value.error)

        controller.stopAndRelease()
    }

    @Test
    fun `retires previous stream before publishing replacement queue and catches prepareAndPlay errors`() = runBlocking {
        val dispatcher = ManualDispatcher()
        val backend = FakeBackend()
        val registry = MediaSourceRegistry(listOf(DirectStreamMediaSource(store)))
        val controller = NativeMediaStageController(
            registry = registry,
            configStore = store,
            backend = backend,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher
        )

        val itemA = MediaCatalogItem(
            id = "a",
            sourceId = DirectStreamMediaSource.SOURCE_ID,
            title = "A",
            kind = MediaKind.AUDIO,
            playableUrl = "https://cdn.example.com/a.mp3"
        )
        val itemB1 = MediaCatalogItem(
            id = "b1",
            sourceId = DirectStreamMediaSource.SOURCE_ID,
            title = "B1",
            kind = MediaKind.VIDEO,
            playableUrl = "https://cdn.example.com/b1.mpd"
        )
        val itemB2 = MediaCatalogItem(
            id = "b2",
            sourceId = DirectStreamMediaSource.SOURCE_ID,
            title = "B2",
            kind = MediaKind.AUDIO,
            playableUrl = "https://cdn.example.com/b2.mp3"
        )

        controller.playItem(itemA)
        dispatcher.runCurrent()
        assertEquals("a", controller.stateFlow.value.currentItem?.id)

        // Start loading B1 (before dispatcher.runCurrent() completes, A is stopped and stale onEnded must be ignored)
        backend.throwOnPrepare = IllegalStateException("DASH module not installed")
        controller.playItem(itemB1, queue = listOf(itemB1, itemB2))
        assertTrue(backend.stoppedCount >= 2)
        backend.activeListener?.onEnded() // stale callback from A
        assertEquals("b1", controller.stateFlow.value.currentItem?.id)

        // Completing load surfaces prepareAndPlay error cleanly without crashing
        dispatcher.runCurrent()
        assertFalse(controller.stateFlow.value.isPlaying)
        assertFalse(controller.stateFlow.value.isExpanded)
        assertEquals("DASH module not installed", controller.stateFlow.value.error)

        controller.stopAndRelease()
    }
}
