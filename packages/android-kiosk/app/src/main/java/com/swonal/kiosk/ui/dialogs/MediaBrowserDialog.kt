package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.load
import com.swonal.kiosk.R
import com.swonal.kiosk.media.DirectStreamMediaSource
import com.swonal.kiosk.media.MediaCatalogItem
import com.swonal.kiosk.media.MediaKind
import com.swonal.kiosk.media.MediaPlaybackSnapshot
import com.swonal.kiosk.media.MediaSource
import com.swonal.kiosk.media.MediaSourceCapability
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Native Kiosk media browser for the pluggable ExoPlayer stage.
 *
 * Lets lifters switch between registered [MediaSource] adapters (YouTube Music, Plex, Jellyfin,
 * Direct HLS/MP4 Streams), search or browse libraries/playlists, save direct stream bookmarks,
 * and start playback in one tap — without GeckoView.
 *
 * Hardware safety (`AGENTS.md` §2): refuses to stay open if motor weight engages on either
 * `telemetryFlow` or `localDaemon.localTelemetry`, and unwinds child settings dialogs too.
 */
class MediaBrowserDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 640

    private var selectedSourceId: String = DirectStreamMediaSource.SOURCE_ID
    private val breadcrumbStack = ArrayDeque<Pair<String?, String>>()
    private var currentItems: List<MediaCatalogItem> = emptyList()
    private var loadJob: Job? = null

    private lateinit var sourceTabsRow: LinearLayout
    private lateinit var inputRow: LinearLayout
    private lateinit var etQueryOrUrl: EditText
    private lateinit var btnPrimaryInputAction: TextView
    private lateinit var btnSaveBookmark: TextView
    private lateinit var breadcrumbRow: LinearLayout
    private lateinit var tvBreadcrumb: TextView
    private lateinit var btnBreadcrumbBack: TextView
    private lateinit var loadingBar: ProgressBar
    private lateinit var tvStatusBanner: TextView
    private lateinit var itemsContainer: LinearLayout
    private lateinit var nowPlayingBar: LinearLayout
    private lateinit var tvNowPlayingTitle: TextView
    private lateinit var btnExpandStage: TextView
    private lateinit var btnStopStage: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedSourceId = savedInstanceState?.getString(STATE_SOURCE_ID)
            ?: arguments?.getString(ARG_SOURCE_ID)
            ?: app.mediaStageController.stateFlow.value.sourceId
            ?: DirectStreamMediaSource.SOURCE_ID
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SOURCE_ID, selectedSourceId)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val d = resources.displayMetrics.density
        val root = createCardRoot(18)

        // Header with Sources config button
        val header = createDialogHeader("Media Stage", showClose = true)
        val btnConfigure = makePillButton("Sources") {
            if (repo.isWeightCurrentlyEngaged()) return@makePillButton
            if (parentFragmentManager.findFragmentByTag(MediaSourceSettingsDialog.TAG) == null && !parentFragmentManager.isStateSaved) {
                MediaSourceSettingsDialog().show(parentFragmentManager, MediaSourceSettingsDialog.TAG)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                marginEnd = dp(8)
            }
        }
        // Insert before close button
        val insertIdx = (header.childCount - 1).coerceAtLeast(0)
        header.addView(btnConfigure, insertIdx)
        root.addView(header)

        // Source Tabs
        sourceTabsRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tabScroll = HorizontalScrollView(requireContext()).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            addView(sourceTabsRow)
        }
        root.addView(tabScroll)

        // Search / Direct URL input row
        inputRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        etQueryOrUrl = makeInput("Search or paste stream URL...").apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                    handlePrimaryInputAction()
                    true
                } else false
            }
        }
        btnPrimaryInputAction = makeAccentButton("Play") { handlePrimaryInputAction() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
            minWidth = dp(84)
        }
        btnSaveBookmark = makePillButton("Save") { saveCurrentUrlBookmark() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                marginStart = dp(6)
            }
            visibility = View.GONE
        }
        inputRow.addView(etQueryOrUrl)
        inputRow.addView(btnPrimaryInputAction)
        inputRow.addView(btnSaveBookmark)
        root.addView(inputRow)

        // Breadcrumb row
        breadcrumbRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        btnBreadcrumbBack = makePillButton("← Back") { navigateUp() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                marginEnd = dp(10)
            }
        }
        tvBreadcrumb = TextView(requireContext()).apply {
            textSize = 13f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(p.textMuted)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        breadcrumbRow.addView(btnBreadcrumbBack)
        breadcrumbRow.addView(tvBreadcrumb)
        root.addView(breadcrumbRow)

        // Loading + status banner
        loadingBar = ProgressBar(requireContext(), null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply {
                bottomMargin = dp(6)
            }
        }
        root.addView(loadingBar)

        tvStatusBanner = TextView(requireContext()).apply {
            textSize = 12.5f
            setTextColor(p.textMuted)
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        root.addView(tvStatusBanner)

        // Scrollable catalog items list
        itemsContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(wrapScrollable(itemsContainer, 380))

        // Active playback mini-bar at bottom of dialog
        nowPlayingBar = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = p.elevatedPillDrawable(d, 12f, p.borderSubtle, interactive = false)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        tvNowPlayingTitle = TextView(requireContext()).apply {
            textSize = 13f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(p.textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        btnExpandStage = makeAccentButton("Stage") {
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(requireContext(), "Disengage weight before opening video stage", Toast.LENGTH_SHORT).show()
                return@makeAccentButton
            }
            app.mediaStageController.expand(allowExpand = true)
            dismissAllowingStateLoss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                marginEnd = dp(6)
            }
        }
        btnStopStage = makePillButton("Stop") {
            app.mediaStageController.stopAndRelease()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        }
        nowPlayingBar.addView(tvNowPlayingTitle)
        nowPlayingBar.addView(btnExpandStage)
        nowPlayingBar.addView(btnStopStage)
        root.addView(nowPlayingBar)

        parentFragmentManager.clearFragmentResult(MediaSourceSettingsDialog.RESULT_SAVED)
        parentFragmentManager.setFragmentResultListener(
            MediaSourceSettingsDialog.RESULT_SAVED,
            viewLifecycleOwner
        ) { _, _ ->
            loadCurrentSource(resetBreadcrumbs = true)
        }

        renderSourceTabs()
        updateInputControlsForSource()
        loadCurrentSource(resetBreadcrumbs = true)
        observeFlows()
        return root
    }

    private fun currentSource(): MediaSource? =
        app.mediaStageController.registry.get(selectedSourceId)
            ?: app.mediaStageController.registry.sources().firstOrNull()

    private fun renderSourceTabs() {
        sourceTabsRow.removeAllViews()
        val sources = app.mediaStageController.registry.sources()
        for (src in sources) {
            val active = src.descriptor.id == selectedSourceId
            val pill = makePillButton(src.descriptor.displayName, active = active) {
                if (selectedSourceId != src.descriptor.id) {
                    selectedSourceId = src.descriptor.id
                    etQueryOrUrl.setText("")
                    renderSourceTabs()
                    updateInputControlsForSource()
                    loadCurrentSource(resetBreadcrumbs = true)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(8)
                }
            }
            sourceTabsRow.addView(pill)
        }
    }

    private fun updateInputControlsForSource() {
        val src = currentSource() ?: return
        val caps = src.descriptor.capabilities
        val isDirect = src.descriptor.id == DirectStreamMediaSource.SOURCE_ID
        val canSearch = MediaSourceCapability.SEARCH in caps
        val canPlayUrl = MediaSourceCapability.PLAY_URL in caps
        inputRow.visibility = if (canSearch || canPlayUrl) View.VISIBLE else View.GONE
        etQueryOrUrl.hint = when {
            isDirect -> "Paste HLS (.m3u8), MP4, or radio stream URL"
            canSearch && canPlayUrl -> "Search ${src.descriptor.displayName} or paste URL"
            canSearch -> "Search ${src.descriptor.displayName}..."
            else -> "Paste URL..."
        }
        btnPrimaryInputAction.text = if (isDirect) "Play" else "Search"
        btnSaveBookmark.visibility = if (isDirect) View.VISIBLE else View.GONE
    }

    private fun handlePrimaryInputAction() {
        if (repo.uiStateFlow.value.authRequired) return
        val src = currentSource() ?: return
        val raw = etQueryOrUrl.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            loadCurrentSource(resetBreadcrumbs = true)
            return
        }
        if (src.descriptor.id == DirectStreamMediaSource.SOURCE_ID ||
            (MediaSourceCapability.PLAY_URL in src.descriptor.capabilities && src.canHandleUrl(raw))
        ) {
            val allowExpand = !repo.isWeightCurrentlyEngaged()
            app.mediaStageController.playUrl(raw, allowExpand = allowExpand)
            if (allowExpand && DirectStreamMediaSource.inferMediaKind(raw) == MediaKind.VIDEO) {
                dismissAllowingStateLoss()
            }
            return
        }
        if (MediaSourceCapability.SEARCH in src.descriptor.capabilities) {
            runCatalogLoad("Search: \"$raw\"") { src.search(raw) }
        }
    }

    private fun saveCurrentUrlBookmark() {
        if (repo.uiStateFlow.value.authRequired) return
        val raw = etQueryOrUrl.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            Toast.makeText(requireContext(), "Paste a stream URL first", Toast.LENGTH_SHORT).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val res = runCatching {
                val kind = DirectStreamMediaSource.inferMediaKind(raw)
                app.mediaStageController.configStore.addDirectBookmark(
                    title = raw.substringAfterLast('/').substringBefore('?').ifBlank { raw },
                    url = raw,
                    kind = kind
                )
            }
            if (!isAdded) return@launch
            res.onSuccess {
                Toast.makeText(requireContext(), "Saved stream bookmark", Toast.LENGTH_SHORT).show()
                etQueryOrUrl.setText("")
                loadCurrentSource(resetBreadcrumbs = true)
            }.onFailure { err ->
                Toast.makeText(requireContext(), err.message ?: "Invalid stream URL", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun loadCurrentSource(resetBreadcrumbs: Boolean) {
        val src = currentSource() ?: return
        if (resetBreadcrumbs) {
            breadcrumbStack.clear()
        }
        val containerId = breadcrumbStack.lastOrNull()?.first
        val label = breadcrumbStack.lastOrNull()?.second
        updateBreadcrumbUi(label)
        runCatalogLoad(label) {
            if (!src.isConfigured()) {
                throw NotConfiguredException("Tap 'Sources' above to configure ${src.descriptor.displayName}.")
            }
            src.browse(containerId)
        }
    }

    private fun navigateUp() {
        if (breadcrumbStack.isNotEmpty()) {
            breadcrumbStack.removeLast()
        }
        loadCurrentSource(resetBreadcrumbs = false)
    }

    private fun updateBreadcrumbUi(label: String?) {
        if (breadcrumbStack.isEmpty()) {
            breadcrumbRow.visibility = View.GONE
        } else {
            breadcrumbRow.visibility = View.VISIBLE
            tvBreadcrumb.text = label.orEmpty()
        }
    }

    private fun runCatalogLoad(headerHint: String?, block: suspend () -> List<MediaCatalogItem>) {
        loadJob?.cancel()
        loadingBar.visibility = View.VISIBLE
        tvStatusBanner.visibility = View.GONE
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching { block() }
            if (!isAdded) return@launch
            loadingBar.visibility = View.GONE
            result.onSuccess { items ->
                currentItems = items
                renderItems(items, headerHint)
            }.onFailure { err ->
                currentItems = emptyList()
                itemsContainer.removeAllViews()
                tvStatusBanner.visibility = View.VISIBLE
                tvStatusBanner.text = err.message ?: "Unable to load media items"
            }
        }
    }

    private fun renderItems(items: List<MediaCatalogItem>, headerHint: String?) {
        itemsContainer.removeAllViews()
        val src = currentSource()
        if (items.isEmpty()) {
            tvStatusBanner.visibility = View.VISIBLE
            tvStatusBanner.text = when {
                src?.descriptor?.id == DirectStreamMediaSource.SOURCE_ID ->
                    "Paste any HLS (.m3u8), MP4, or radio URL above and tap Play or Save."
                src?.descriptor?.id == "youtube_music" && headerHint == null ->
                    "Search for a song, artist, or video above — or paste any YouTube URL."
                else -> "No items found."
            }
            return
        }
        tvStatusBanner.visibility = View.GONE
        val p = palette
        val d = resources.displayMetrics.density
        val isDirect = src?.descriptor?.id == DirectStreamMediaSource.SOURCE_ID

        for (item in items) {
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = p.elevatedPillDrawable(d, 12f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                minimumHeight = dp(56)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener { onItemClicked(item) }
            }.also { PressFeedback.attachSingle(it) }

            val thumb = ImageView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                val fallbackRes = when {
                    item.isContainer -> R.drawable.ic_list_music
                    item.kind == MediaKind.VIDEO -> R.drawable.ic_play
                    else -> R.drawable.ic_music
                }
                val safeArtUrl = com.swonal.kiosk.media.MediaSourceConfigStore.sanitizeArtworkUrl(item.artworkUrl)
                if (safeArtUrl != null) {
                    load(safeArtUrl, app.mediaArtworkImageLoader) {
                        crossfade(true)
                        placeholder(fallbackRes)
                        error(fallbackRes)
                        for ((k, v) in item.headers) {
                            addHeader(k, v)
                        }
                    }
                } else {
                    setImageResource(fallbackRes)
                    setColorFilter(p.accentInk)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
            }
            row.addView(thumb)

            val textCol = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            textCol.addView(TextView(requireContext()).apply {
                text = item.title
                textSize = 14f
                typeface = SwonalFonts.interBold(requireContext())
                setTextColor(p.textPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (item.subtitle.isNotBlank()) {
                textCol.addView(TextView(requireContext()).apply {
                    text = item.subtitle
                    textSize = 11.5f
                    setTextColor(p.textMuted)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            row.addView(textCol)

            val badgeText = when {
                item.isContainer -> "OPEN ›"
                item.kind == MediaKind.VIDEO -> "VIDEO"
                else -> "AUDIO"
            }
            row.addView(TextView(requireContext()).apply {
                text = badgeText
                textSize = 10.5f
                typeface = SwonalFonts.monoBold(requireContext())
                setTextColor(if (item.isContainer) p.textMuted else p.accentInk)
            })

            if (isDirect && !item.isContainer) {
                val removeBtn = TextView(requireContext()).apply {
                    text = "✕"
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setTextColor(p.textMuted)
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        viewLifecycleOwner.lifecycleScope.launch {
                            app.mediaStageController.configStore.removeDirectBookmark(item.id)
                            if (isAdded) loadCurrentSource(resetBreadcrumbs = false)
                        }
                    }
                }
                row.addView(removeBtn)
            }

            itemsContainer.addView(row)
        }
    }

    private fun onItemClicked(item: MediaCatalogItem) {
        if (repo.uiStateFlow.value.authRequired) return
        if (item.isContainer) {
            breadcrumbStack.addLast(item.id to item.title)
            loadCurrentSource(resetBreadcrumbs = false)
            return
        }
        val allowExpand = !repo.isWeightCurrentlyEngaged()
        app.mediaStageController.playItem(
            item = item,
            queue = currentItems.filterNot { it.isContainer },
            expandIfVideo = true,
            allowExpand = allowExpand
        )
        if (item.kind == MediaKind.VIDEO && allowExpand) {
            dismissAllowingStateLoss()
        }
    }

    private fun renderNowPlaying(snap: MediaPlaybackSnapshot) {
        if (!snap.isActive) {
            nowPlayingBar.visibility = View.GONE
            return
        }
        nowPlayingBar.visibility = View.VISIBLE
        val title = snap.currentItem?.title.orEmpty().ifBlank { snap.sourceName }
        val stateWord = when {
            snap.isBuffering -> "Loading"
            snap.isPlaying -> "Playing"
            else -> "Paused"
        }
        tvNowPlayingTitle.text = "$stateWord • $title"
        btnExpandStage.text = if (snap.hasVideo) "Video" else "Stage"
    }

    private fun observeFlows() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (repo.isWeightCurrentlyEngaged()) {
                    dismissAllowingStateLoss()
                    return@repeatOnLifecycle
                }
                launch {
                    app.mediaStageController.stateFlow.collect { snap ->
                        renderNowPlaying(snap)
                    }
                }
                launch {
                    repo.telemetryFlow.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissWithChildrenForSafety()
                        }
                    }
                }
                launch {
                    repo.localDaemon.localTelemetry.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissWithChildrenForSafety()
                        }
                    }
                }
            }
        }
    }

    private fun dismissWithChildrenForSafety() {
        (parentFragmentManager.findFragmentByTag(MediaSourceSettingsDialog.TAG) as? MediaSourceSettingsDialog)
            ?.dismissAllowingStateLoss()
        dismissAllowingStateLoss()
    }

    private class NotConfiguredException(message: String) : Exception(message)

    companion object {
        const val TAG = "media_browser"
        private const val ARG_SOURCE_ID = "source_id"
        private const val STATE_SOURCE_ID = "state_source_id"

        fun newInstance(sourceId: String? = null): MediaBrowserDialog = MediaBrowserDialog().apply {
            if (!sourceId.isNullOrBlank()) {
                arguments = Bundle().apply { putString(ARG_SOURCE_ID, sourceId) }
            }
        }
    }
}
