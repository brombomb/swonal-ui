package com.swonal.kiosk.media

import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide controller for the lightweight native Media3 ExoPlayer media stage.
 *
 * - Source-agnostic: resolves items and direct URLs through [MediaSourceRegistry].
 * - Lazy: allocates zero ExoPlayer resources until playback starts, and frees all resources
 *   immediately on [stopAndRelease].
 * - Hardware-safe: [minimizeForSafety] collapses the video stage immediately whenever motor weight
 *   engages while allowing background audio to keep playing unobstructed.
 */
class NativeMediaStageController(
    val registry: MediaSourceRegistry,
    val configStore: MediaSourceConfigStore,
    private val backend: MediaPlayerBackend,
    private val isWeightEngaged: () -> Boolean = { false },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val generation = AtomicLong(0L)
    private val acceptedBackendToken = AtomicLong(-1L)
    private val _stateFlow = MutableStateFlow(MediaPlaybackSnapshot())
    val stateFlow: StateFlow<MediaPlaybackSnapshot> = _stateFlow.asStateFlow()

    private var activeLoadJob: Job? = null
    private var progressJob: Job? = null
    private var ducked: Boolean = false

    init {
        backend.setListener(object : MediaPlayerBackend.Listener {
            override fun onPlaybackStateChanged(
                isPlaying: Boolean,
                isBuffering: Boolean,
                hasVideo: Boolean,
                durationMs: Long
            ) {
                if (generation.get() != acceptedBackendToken.get()) return
                val snap = _stateFlow.value
                if (!snap.isActive) return
                _stateFlow.update { cur ->
                    if (!cur.isActive) cur else cur.copy(
                        isPlaying = isPlaying,
                        isBuffering = isBuffering,
                        hasVideo = hasVideo || cur.currentItem?.kind == MediaKind.VIDEO,
                        durationMs = if (durationMs > 0L) durationMs else cur.durationMs,
                        positionMs = backend.currentPositionMs()
                    )
                }
                if (isPlaying) startProgressTicker() else stopProgressTicker()
            }

            override fun onEnded() {
                if (generation.get() != acceptedBackendToken.get()) return
                val cur = _stateFlow.value
                if (!cur.isActive) return
                if (cur.canSkipNext) {
                    next(allowExpand = cur.isExpanded)
                } else {
                    stopProgressTicker()
                    _stateFlow.update {
                        if (!it.isActive) it else it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            positionMs = it.durationMs
                        )
                    }
                }
            }

            override fun onError(message: String) {
                if (generation.get() != acceptedBackendToken.get()) return
                stopProgressTicker()
                _stateFlow.update { cur ->
                    cur.copy(
                        isPlaying = false,
                        isBuffering = false,
                        error = message
                    )
                }
            }
        })
    }

    fun playItem(
        item: MediaCatalogItem,
        queue: List<MediaCatalogItem> = listOf(item),
        expandIfVideo: Boolean = true,
        allowExpand: Boolean = true
    ) {
        val playableQueue = queue.filter { !it.isContainer }.ifEmpty { listOf(item) }
        val index = playableQueue.indexOfFirst { it.id == item.id && it.sourceId == item.sourceId }
            .let { if (it >= 0) it else 0 }
        val source = registry.get(item.sourceId)
        if (source == null) {
            _stateFlow.update { it.copy(error = "Unknown media source '${item.sourceId}'") }
            return
        }
        startLoad(
            source = source,
            initialItem = item,
            queue = playableQueue,
            queueIndex = index,
            expandIfVideo = expandIfVideo,
            allowExpand = allowExpand
        ) {
            source.resolveStream(item)
        }
    }

    fun playUrl(rawUrl: String, allowExpand: Boolean = true) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            _stateFlow.update { it.copy(error = "Enter a stream URL to play") }
            return
        }
        val source = registry.findForUrl(trimmed)
        if (source == null) {
            _stateFlow.update { it.copy(error = "Unsupported URL scheme (use http:// or https://)") }
            return
        }
        val placeholder = MediaCatalogItem(
            id = "url_${trimmed.hashCode()}",
            sourceId = source.descriptor.id,
            title = trimmed.substringAfterLast('/').substringBefore('?').ifBlank { trimmed },
            subtitle = source.descriptor.displayName,
            kind = DirectStreamMediaSource.inferMediaKind(trimmed),
            playableUrl = trimmed
        )
        startLoad(
            source = source,
            initialItem = placeholder,
            queue = listOf(placeholder),
            queueIndex = 0,
            expandIfVideo = true,
            allowExpand = allowExpand
        ) {
            source.resolveDirectUrl(trimmed)
                ?: throw IllegalStateException("${source.descriptor.displayName} could not resolve URL")
        }
    }

    fun togglePlayPause() {
        val cur = _stateFlow.value
        if (!cur.isActive) return
        if (cur.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun play() {
        if (!_stateFlow.value.isActive) return
        backend.play()
        _stateFlow.update { it.copy(isPlaying = true, error = null) }
        startProgressTicker()
    }

    fun pause() {
        if (!_stateFlow.value.isActive) return
        backend.pause()
        stopProgressTicker()
        _stateFlow.update { it.copy(isPlaying = false, positionMs = backend.currentPositionMs()) }
    }

    fun seekTo(positionMs: Long) {
        if (!_stateFlow.value.isActive) return
        val clamped = positionMs.coerceAtLeast(0L)
        backend.seekTo(clamped)
        _stateFlow.update { it.copy(positionMs = clamped) }
    }

    fun next(allowExpand: Boolean = false) {
        val cur = _stateFlow.value
        if (!cur.isActive || !cur.canSkipNext) return
        val nextIdx = cur.queueIndex + 1
        val nextItem = cur.queue.getOrNull(nextIdx) ?: return
        playItem(
            item = nextItem,
            queue = cur.queue,
            expandIfVideo = cur.isExpanded,
            allowExpand = allowExpand
        )
    }

    fun previous(allowExpand: Boolean = false) {
        val cur = _stateFlow.value
        if (!cur.isActive) return
        if (backend.currentPositionMs() > 3_000L || cur.queueIndex <= 0) {
            seekTo(0L)
            return
        }
        val prevIdx = cur.queueIndex - 1
        val prevItem = cur.queue.getOrNull(prevIdx) ?: return
        playItem(
            item = prevItem,
            queue = cur.queue,
            expandIfVideo = cur.isExpanded,
            allowExpand = allowExpand
        )
    }

    fun expand(allowExpand: Boolean = true): Boolean {
        val cur = _stateFlow.value
        if (!cur.isActive || !allowExpand || isWeightEngaged()) return false
        _stateFlow.update { it.copy(isExpanded = true) }
        return true
    }

    fun minimize() {
        _stateFlow.update { if (it.isExpanded) it.copy(isExpanded = false) else it }
    }

    /**
     * Hardware-safety guard: immediately collapses any expanded video overlay when motor weight
     * engages so the `WEIGHT OFF` load dial is never obstructed. Background audio keeps playing.
     */
    fun minimizeForSafety() {
        if (_stateFlow.value.isExpanded) {
            _stateFlow.update { it.copy(isExpanded = false) }
        }
    }

    fun stopAndRelease() {
        generation.incrementAndGet()
        acceptedBackendToken.set(-1L)
        activeLoadJob?.cancel()
        activeLoadJob = null
        stopProgressTicker()
        backend.release()
        _stateFlow.value = MediaPlaybackSnapshot()
    }

    fun clearError() {
        _stateFlow.update { if (it.error != null) it.copy(error = null) else it }
    }

    fun setDucked(isDucked: Boolean) {
        if (ducked == isDucked) return
        ducked = isDucked
        backend.setVolume(if (isDucked) DUCKED_VOLUME else FULL_VOLUME)
    }

    fun attachPlayerView(view: PlayerView) {
        backend.attachView(view)
    }

    fun detachPlayerView(view: PlayerView) {
        backend.detachView(view)
    }

    private fun startLoad(
        source: MediaSource,
        initialItem: MediaCatalogItem,
        queue: List<MediaCatalogItem>,
        queueIndex: Int,
        expandIfVideo: Boolean,
        allowExpand: Boolean,
        resolver: suspend () -> ResolvedMediaStream
    ) {
        val token = generation.incrementAndGet()
        // Isolate & retire any previously playing stream before publishing the replacement queue
        acceptedBackendToken.set(-1L)
        activeLoadJob?.cancel()
        stopProgressTicker()
        runCatching { backend.stop() }
        val canExpandNow = allowExpand && !isWeightEngaged()
        val willExpandInitially = initialItem.kind == MediaKind.VIDEO && expandIfVideo && canExpandNow
        _stateFlow.value = MediaPlaybackSnapshot(
            isActive = true,
            isPlaying = false,
            isBuffering = true,
            isExpanded = willExpandInitially,
            hasVideo = initialItem.kind == MediaKind.VIDEO,
            sourceId = source.descriptor.id,
            sourceName = source.descriptor.displayName,
            currentItem = initialItem,
            queue = queue,
            queueIndex = queueIndex,
            positionMs = 0L,
            durationMs = initialItem.durationMs,
            error = null
        )

        activeLoadJob = scope.launch {
            val result = runCatching {
                withContext(ioDispatcher) { resolver() }
            }
            if (generation.get() != token) return@launch
            result.onSuccess { resolved ->
                val updatedQueue = queue.toMutableList()
                if (queueIndex in updatedQueue.indices) {
                    updatedQueue[queueIndex] = resolved.item
                }
                val isVideo = !resolved.audioOnly && resolved.kind == MediaKind.VIDEO
                val safeToExpand = allowExpand && !isWeightEngaged()
                val shouldExpand = isVideo && expandIfVideo && safeToExpand
                _stateFlow.update { cur ->
                    cur.copy(
                        isActive = true,
                        isBuffering = true,
                        isExpanded = if (shouldExpand) true else (cur.isExpanded && safeToExpand),
                        hasVideo = isVideo,
                        currentItem = resolved.item,
                        queue = updatedQueue,
                        durationMs = resolved.item.durationMs.coerceAtLeast(cur.durationMs),
                        error = null
                    )
                }
                val prepErr = runCatching {
                    backend.setVolume(if (ducked) DUCKED_VOLUME else FULL_VOLUME)
                    acceptedBackendToken.set(token)
                    backend.prepareAndPlay(resolved)
                }.exceptionOrNull()
                if (prepErr != null) {
                    acceptedBackendToken.set(-1L)
                    stopProgressTicker()
                    val msg = prepErr.message?.takeIf { it.isNotBlank() }
                        ?: "Unsupported media stream format"
                    _stateFlow.update { cur ->
                        cur.copy(
                            isPlaying = false,
                            isBuffering = false,
                            isExpanded = false,
                            error = msg
                        )
                    }
                }
            }.onFailure { err ->
                acceptedBackendToken.set(-1L)
                val msg = err.message?.takeIf { it.isNotBlank() } ?: "Failed to load media stream"
                _stateFlow.update { cur ->
                    cur.copy(
                        isPlaying = false,
                        isBuffering = false,
                        isExpanded = false,
                        error = msg
                    )
                }
            }
        }
    }

    private fun startProgressTicker() {
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val snap = _stateFlow.value
                if (!snap.isActive || !snap.isPlaying) break
                val pos = backend.currentPositionMs()
                val dur = backend.durationMs()
                _stateFlow.update { cur ->
                    if (!cur.isActive) cur else cur.copy(
                        positionMs = pos,
                        durationMs = if (dur > 0L) dur else cur.durationMs
                    )
                }
            }
        }
    }

    private fun stopProgressTicker() {
        progressJob?.cancel()
        progressJob = null
    }

    companion object {
        private const val FULL_VOLUME = 1.0f
        private const val DUCKED_VOLUME = 0.25f
    }
}
