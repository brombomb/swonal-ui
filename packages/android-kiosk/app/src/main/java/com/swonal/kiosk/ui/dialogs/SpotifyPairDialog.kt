package com.swonal.kiosk.ui.dialogs

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native QR-code + Companion pairing dialog for Spotify Keymaster PKCE auth.
 *
 * Replaces on-device GeckoView login:
 * 1. Generates a fresh S256 PKCE authorization URL on [Dispatchers.IO] and renders a QR code.
 * 2. Guides the lifter to sign into Spotify on their phone and paste the
 *    `http://127.0.0.1:8898/login?code=...` redirect URL either in Phone Companion
 *    (Music -> Paste Code) or directly in the input box below.
 * 3. Auto-detects pairing completion from Phone Companion and dismisses with a success toast.
 * 4. Hardware safety invariant: checks [repo.isWeightCurrentlyEngaged] and observes both
 *    [repo.telemetryFlow] and [repo.localDaemon.localTelemetry] to auto-dismiss if weight engages.
 */
class SpotifyPairDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 520

    private var qrJob: Job? = null
    private var pairingCompleted = false
    private var submitting = false
    private var openedPairedAtMs = 0L
    private var initiallyConnected = false

    private lateinit var qrImage: ImageView
    private lateinit var step1Label: TextView
    private lateinit var statusLabel: TextView
    private lateinit var codeInput: EditText
    private lateinit var submitBtn: TextView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val d = resources.displayMetrics.density

        openedPairedAtMs = repo.localSpotify.lastSpeakerPairedAtMs.value
        initiallyConnected = repo.uiStateFlow.value.musicState.isConnected

        val root = createCardRoot(20)
        root.addView(createDialogHeader("Pair Tonal Speakers with Spotify"))

        val content = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
        }

        // QR Code Card
        val qrCard = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dpf(16f)
            }
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(dp(256), dp(256)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        }
        qrImage = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Spotify login QR code"
        }
        qrCard.addView(qrImage)
        content.addView(qrCard)

        // Step-by-step instructions
        val stepsCard = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            background = p.elevatedPillDrawable(d, 12f, interactive = false)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        step1Label = TextView(requireContext()).apply {
            text = "1. Scan the QR code with your phone (or open Swonal Companion on your phone) and sign into Spotify."
            textSize = 13f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        stepsCard.addView(step1Label)
        stepsCard.addView(TextView(requireContext()).apply {
            text = "2. Your phone browser will redirect to http://127.0.0.1:8898/login?code=... — copy that full URL from your phone's address bar and paste it into Companion (Music → Paste Code) or the box below to finish pairing."
            textSize = 12.5f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        content.addView(stepsCard)

        // Paste redirect URL input
        content.addView(makeSectionLabel("Or Paste Redirect URL Here"))
        codeInput = makeInput(
            hintText = "http://127.0.0.1:8898/login?code=...",
            inputTypeFlag = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        ).apply {
            minHeight = dp(48)
            typeface = SwonalFonts.monoBold(requireContext())
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        content.addView(codeInput)

        statusLabel = TextView(requireContext()).apply {
            text = "Waiting for Spotify authorization..."
            textSize = 12f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(p.textMuted)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        content.addView(statusLabel)

        submitBtn = makeAccentButton("Complete Pairing") {
            submitPairingCode()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            )
        }
        content.addView(submitBtn)

        root.addView(wrapScrollable(content, 600))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (dismissIfWeightEngaged()) return

        generatePkceQr()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Hardware safety invariant: observe BOTH UI telemetry and direct local daemon
                // telemetry so emergency WEIGHT OFF is never obstructed.
                launch {
                    repo.telemetryFlow.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissIfWeightEngaged(force = true)
                        }
                    }
                }
                launch {
                    repo.localDaemon.localTelemetry.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissIfWeightEngaged(force = true)
                        }
                    }
                }
                // Auto-detect pairing completed from Phone Companion (works for initial pair and re-pair)
                launch {
                    repo.localSpotify.lastSpeakerPairedAtMs.collect { pairedAtMs ->
                        if (pairedAtMs > openedPairedAtMs) {
                            onPairingSucceeded("Tonal Speakers paired with Spotify!")
                        }
                    }
                }
                // Also observe connection state transition in case pairing completed via remote sync server
                launch {
                    repo.uiStateFlow
                        .map { it.musicState.isConnected }
                        .distinctUntilChanged()
                        .collect { connected ->
                            if (!initiallyConnected && connected) {
                                onPairingSucceeded("Tonal Speakers paired with Spotify!")
                            }
                        }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dismissIfWeightEngaged()
    }

    private fun generatePkceQr() {
        val userId = arguments?.getString(ARG_USER_ID)?.takeIf { it.isNotBlank() }
            ?: repo.uiStateFlow.value.activeUser?.id.orEmpty()
        qrJob?.cancel()
        qrJob = viewLifecycleOwner.lifecycleScope.launch {
            val (authUrl, lanIp) = withContext(Dispatchers.IO) {
                val url = repo.buildSpeakerPairingUrl(userId)
                val ip = EmbeddedSwonalServer.discoverLanIpv4s()
                    .firstOrNull { it != "127.0.0.1" && it != "localhost" }
                url to ip
            }
            val bmp = withContext(Dispatchers.Default) {
                encodeQr(authUrl, 512)
            }
            if (isAdded) {
                qrImage.setImageBitmap(bmp)
                if (!lanIp.isNullOrBlank()) {
                    val effectivePort = repo.embeddedServerPort.takeIf { it > 0 } ?: 53013
                    step1Label.text =
                        "1. Scan the QR code with your phone (or open Swonal Companion at http://$lanIp:$effectivePort/companion) and sign into Spotify."
                }
            }
        }
    }

    private fun submitPairingCode() {
        if (submitting || pairingCompleted) return
        val raw = codeInput.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) {
            statusLabel.text = "Paste the full redirect URL (or authorization code) first."
            statusLabel.setTextColor(palette.criticalText)
            return
        }
        submitting = true
        submitBtn.isEnabled = false
        submitBtn.alpha = 0.6f
        submitBtn.text = "Pairing..."
        statusLabel.text = "Exchanging Spotify authorization code..."
        statusLabel.setTextColor(palette.textMuted)

        repo.completeSpotifySpeakerAuth(raw) { ok, msg ->
            activity?.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                if (ok) {
                    onPairingSucceeded(msg)
                } else {
                    submitting = false
                    submitBtn.isEnabled = true
                    submitBtn.alpha = 1f
                    submitBtn.text = "Complete Pairing"
                    statusLabel.text = msg
                    statusLabel.setTextColor(palette.criticalText)
                }
            }
        }
    }

    private fun onPairingSucceeded(message: String) {
        if (pairingCompleted || !isAdded) return
        pairingCompleted = true
        Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
        dismissAllowingStateLoss()
    }

    private fun dismissIfWeightEngaged(force: Boolean = false): Boolean {
        if (!force && !repo.isWeightCurrentlyEngaged()) return false
        if (isAdded) {
            dismissAllowingStateLoss()
        }
        return true
    }

    private fun encodeQr(text: String, dim: Int): Bitmap {
        val bitMatrix = QRCodeWriter().encode(
            text,
            BarcodeFormat.QR_CODE,
            dim,
            dim,
            mapOf(EncodeHintType.MARGIN to 2)
        )
        val pixels = IntArray(dim * dim)
        val dark = 0xFF07090E.toInt()
        for (y in 0 until dim) {
            val row = y * dim
            for (x in 0 until dim) {
                pixels[row + x] = if (bitMatrix[x, y]) dark else Color.WHITE
            }
        }
        return Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, dim, 0, 0, dim, dim)
        }
    }

    companion object {
        const val TAG = "spotify_pair"
        private const val ARG_USER_ID = "user_id"

        fun newInstance(userId: String?): SpotifyPairDialog {
            return SpotifyPairDialog().apply {
                arguments = Bundle().apply {
                    if (!userId.isNullOrBlank()) putString(ARG_USER_ID, userId)
                }
            }
        }
    }
}
