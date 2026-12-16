package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.launch

/**
 * Native configuration dialog for pluggable [com.swonal.kiosk.media.MediaSource] adapters
 * (YouTube Music / Video extractor API, Plex Media Server, and Jellyfin).
 *
 * All tokens/API keys are encrypted at rest via Keystore AES-256-GCM and never echoed back
 * in plaintext. Enforces hardware safety by refusing to stay open if motor weight engages.
 */
class MediaSourceSettingsDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 560

    private lateinit var etYoutubeUrl: EditText
    private lateinit var etYoutubeToken: EditText
    private lateinit var cbYoutubeAudioOnly: CheckBox
    private lateinit var tvYoutubeTokenStatus: TextView
    private var clearYoutubeToken = false

    private lateinit var etPlexUrl: EditText
    private lateinit var etPlexToken: EditText
    private lateinit var tvPlexTokenStatus: TextView
    private var clearPlexToken = false

    private lateinit var etJellyfinUrl: EditText
    private lateinit var etJellyfinApiKey: EditText
    private lateinit var etJellyfinUserId: EditText
    private lateinit var tvJellyfinKeyStatus: TextView
    private var clearJellyfinKey = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val root = createCardRoot(20)
        root.addView(createDialogHeader("Media Sources"))

        val body = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
        }

        // --- YouTube Music / Video ---
        body.addView(makeSectionLabel("YouTube Music / Video"))
        body.addView(TextView(requireContext()).apply {
            text = "Point to a self-hosted Piped, Invidious, or yt-dlp/ytmusicapi JSON bridge URL (https:// required when saving a token)."
            textSize = 12f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        })
        etYoutubeUrl = makeInput("Extractor URL (e.g. https://piped.local:8080)").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(8)
            }
        }
        body.addView(etYoutubeUrl)
        etYoutubeToken = makeInput(
            "Optional Bearer Token (leave blank to keep existing)",
            inputTypeFlag = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(6)
            }
        }
        body.addView(etYoutubeToken)
        tvYoutubeTokenStatus = makeTokenRow(body) {
            clearYoutubeToken = true
            etYoutubeToken.setText("")
            tvYoutubeTokenStatus.text = "Token will be cleared on Save"
        }
        cbYoutubeAudioOnly = CheckBox(requireContext()).apply {
            text = "Prefer audio-only streams (YouTube Music mode)"
            textSize = 13f
            setTextColor(p.textPrimary)
            isChecked = true
            minimumHeight = dp(48)
        }
        body.addView(cbYoutubeAudioOnly)

        body.addView(makeDivider())

        // --- Plex Media Server ---
        body.addView(makeSectionLabel("Plex Media Server"))
        etPlexUrl = makeInput("Plex URL (e.g. https://192-168-1-20.plex.direct:32400)").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(8)
            }
        }
        body.addView(etPlexUrl)
        etPlexToken = makeInput(
            "X-Plex-Token (leave blank to keep existing)",
            inputTypeFlag = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(6)
            }
        }
        body.addView(etPlexToken)
        tvPlexTokenStatus = makeTokenRow(body) {
            clearPlexToken = true
            etPlexToken.setText("")
            tvPlexTokenStatus.text = "Token will be cleared on Save"
        }

        body.addView(makeDivider())

        // --- Jellyfin ---
        body.addView(makeSectionLabel("Jellyfin"))
        etJellyfinUrl = makeInput("Jellyfin URL (e.g. https://jellyfin.local:8920)").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(8)
            }
        }
        body.addView(etJellyfinUrl)
        etJellyfinApiKey = makeInput(
            "API Key / Access Token (leave blank to keep existing)",
            inputTypeFlag = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(6)
            }
        }
        body.addView(etJellyfinApiKey)
        tvJellyfinKeyStatus = makeTokenRow(body) {
            clearJellyfinKey = true
            etJellyfinApiKey.setText("")
            tvJellyfinKeyStatus.text = "API key will be cleared on Save"
        }
        etJellyfinUserId = makeInput("Optional User ID (auto-detected if blank)").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(6)
                bottomMargin = dp(10)
            }
        }
        body.addView(etJellyfinUserId)

        root.addView(wrapScrollable(body, 480))

        // Action row (>= 48dp touch targets)
        val actions = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val btnCancel = makePillButton("Cancel") { dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                marginEnd = dp(10)
            }
            minWidth = dp(96)
        }
        val btnSave = makeAccentButton("Save Sources") { saveAll() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
            minWidth = dp(136)
        }
        actions.addView(btnCancel)
        actions.addView(btnSave)
        root.addView(actions)

        loadExisting()
        observeSafetyDismiss()
        return root
    }

    private fun makeTokenRow(parent: LinearLayout, onClear: () -> Unit): TextView {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val statusTv = TextView(requireContext()).apply {
            text = "No token saved"
            textSize = 11.5f
            typeface = SwonalFonts.interRegular(requireContext())
            setTextColor(palette.textMuted)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearBtn = makePillButton("Clear Token", onClick = onClear).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        }
        row.addView(statusTv)
        row.addView(clearBtn)
        parent.addView(row)
        return statusTv
    }

    private fun loadExisting() {
        viewLifecycleOwner.lifecycleScope.launch {
            val view = app.mediaStageController.configStore.loadView()
            if (!isAdded) return@launch
            etYoutubeUrl.setText(view.youtubeExtractorUrl)
            cbYoutubeAudioOnly.isChecked = view.youtubeAudioOnly
            tvYoutubeTokenStatus.text = if (view.hasYoutubeExtractorToken) "Encrypted token saved" else "No token saved"

            etPlexUrl.setText(view.plexUrl)
            tvPlexTokenStatus.text = if (view.hasPlexToken) "Encrypted X-Plex-Token saved" else "No token saved"

            etJellyfinUrl.setText(view.jellyfinUrl)
            etJellyfinUserId.setText(view.jellyfinUserId)
            tvJellyfinKeyStatus.text = if (view.hasJellyfinApiKey) "Encrypted API key saved" else "No API key saved"
        }
    }

    private fun saveAll() {
        if (repo.uiStateFlow.value.authRequired) return
        val ytUrl = etYoutubeUrl.text?.toString().orEmpty()
        val ytTok = etYoutubeToken.text?.toString()?.takeIf { it.isNotBlank() }
        val ytAudioOnly = cbYoutubeAudioOnly.isChecked

        val plexUrl = etPlexUrl.text?.toString().orEmpty()
        val plexTok = etPlexToken.text?.toString()?.takeIf { it.isNotBlank() }

        val jfUrl = etJellyfinUrl.text?.toString().orEmpty()
        val jfKey = etJellyfinApiKey.text?.toString()?.takeIf { it.isNotBlank() }
        val jfUser = etJellyfinUserId.text?.toString().orEmpty()

        viewLifecycleOwner.lifecycleScope.launch {
            val store = app.mediaStageController.configStore
            val err = runCatching {
                store.updateAll(
                    youtubeUrl = ytUrl,
                    youtubeAudioOnly = ytAudioOnly,
                    newYoutubeToken = ytTok,
                    clearYoutubeToken = clearYoutubeToken && ytTok == null,
                    plexUrl = plexUrl,
                    newPlexToken = plexTok,
                    clearPlexToken = clearPlexToken && plexTok == null,
                    jellyfinUrl = jfUrl,
                    jellyfinUserId = jfUser,
                    newJellyfinApiKey = jfKey,
                    clearJellyfinApiKey = clearJellyfinKey && jfKey == null
                )
            }.exceptionOrNull()
            if (!isAdded) return@launch
            if (err != null) {
                Toast.makeText(requireContext(), err.message ?: "Invalid media source URL", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(requireContext(), "Media sources saved", Toast.LENGTH_SHORT).show()
                parentFragmentManager.setFragmentResult(RESULT_SAVED, Bundle())
                dismissAllowingStateLoss()
            }
        }
    }

    private fun observeSafetyDismiss() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (repo.isWeightCurrentlyEngaged()) {
                    dismissAllowingStateLoss()
                    return@repeatOnLifecycle
                }
                launch {
                    repo.telemetryFlow.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissAllowingStateLoss()
                        }
                    }
                }
                launch {
                    repo.localDaemon.localTelemetry.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissAllowingStateLoss()
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "media_source_settings"
        const val RESULT_SAVED = "media_source_settings_saved"
    }
}
