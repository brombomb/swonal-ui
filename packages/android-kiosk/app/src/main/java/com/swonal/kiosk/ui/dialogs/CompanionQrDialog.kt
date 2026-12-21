package com.swonal.kiosk.ui.dialogs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.server.LocalHttpsListener
import com.swonal.kiosk.SwonalApp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native ZXing Companion QR Modal:
 * - Scrollable URL chips supporting unlimited LAN/Public IPs
 * - Background-thread QR generation (Dispatchers.Default)
 * - Tap-to-copy URL + Direct Open button
 */
class CompanionQrDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 430

    private var selectedUrl: String = ""
    private var preferTrainerHttps = false
    private var qrJob: Job? = null
    private lateinit var qrImage: ImageView
    private lateinit var urlLabel: TextView
    private lateinit var chipsContainer: LinearLayout
    private lateinit var caFingerprint: TextView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val d = resources.displayMetrics.density

        val root = createCardRoot(20)
        root.addView(createDialogHeader("Companion Remote"))

        root.addView(TextView(requireContext()).apply {
            text = "Scan with your phone to control weights, build workouts, and view progress."
            textSize = 12.5f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        })

        val qrCard = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dpf(16f)
            }
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(dp(232), dp(232)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        }
        qrImage = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        qrCard.addView(qrImage)
        root.addView(qrCard)

        val chipsScroll = HorizontalScrollView(requireContext()).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        chipsContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipsScroll.addView(chipsContainer)
        root.addView(chipsScroll)

        urlLabel = TextView(requireContext()).apply {
            textSize = 11.5f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.accentInk)
            gravity = Gravity.CENTER
            background = p.elevatedPillDrawable(d, 10f)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Swonal Companion URL", selectedUrl))
                Toast.makeText(requireContext(), "Copied URL to clipboard", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(urlLabel)

        root.addView(makeAccentButton("Open /companion Directly") {
            if (selectedUrl.isBlank()) {
                Toast.makeText(requireContext(), "Connect Tonal to Wi-Fi to access Phone Companion", Toast.LENGTH_SHORT).show()
            } else {
                openSafeHttpUrl(selectedUrl)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(42)
            ).apply { topMargin = dp(10) }
        })

        caFingerprint = TextView(requireContext()).apply {
            visibility = View.GONE
            textSize = 12f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textPrimary)
            setTextIsSelectable(true)
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(caFingerprint)
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val app = requireContext().applicationContext as SwonalApp
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.localHttpsConnection.collectLatest { https ->
                    val discoveredIps = withContext(Dispatchers.IO) { EmbeddedSwonalServer.discoverLanIpv4s() }
                    if (isAdded) renderConnections(discoveredIps, https)
                }
            }
        }
    }

    private fun renderConnections(ips: List<String>, https: LocalHttpsListener.Connection?) {
        val ui = repo.uiStateFlow.value
        val candidates = buildCandidateUrls(
            publicUrl = ui.networkInfo?.publicUrl.takeIf { ui.syncMode == com.swonal.kiosk.net.SyncMode.STANDALONE },
            ips = ips,
            port = repo.embeddedServerPort.takeIf { it > 0 } ?: 53013,
            https = https,
            activeSessionId = ui.sessionState.activeSessionId
        )
        selectedUrl = selectedUrl.takeIf { selected -> candidates.any { it.second == selected } }
            ?: candidates.firstOrNull { !preferTrainerHttps || it.first.startsWith(HTTPS_LABEL_PREFIX) }?.second.orEmpty()
        renderCandidates(candidates)
        if (selectedUrl.isNotBlank()) {
            qrImage.alpha = 1f
            updateQr(selectedUrl)
        } else {
            qrJob?.cancel()
            qrImage.setImageDrawable(null)
            urlLabel.text = if (preferTrainerHttps) "Waiting for the trainer’s HTTPS address"
                else "Connect Tonal to Wi-Fi for Phone Companion"
        }
        caFingerprint.visibility = if (https == null) View.GONE else View.VISIBLE
        caFingerprint.text = https?.let {
            "Root CA file SHA-256\n${it.caFileSha256.chunked(32).joinToString("\n")}\nMatch this before installing the CA."
        }.orEmpty()
    }

    private fun buildCandidateUrls(
        publicUrl: String?,
        ips: List<String>,
        port: Int,
        https: LocalHttpsListener.Connection?,
        activeSessionId: String?
    ): List<Pair<String, String>> {
        val suffix = if (!activeSessionId.isNullOrBlank()) {
            "/companion?session=$activeSessionId"
        } else {
            "/companion"
        }
        val list = mutableListOf<Pair<String, String>>()
        if (!publicUrl.isNullOrBlank()) {
            list += "Public URL" to "${publicUrl.trimEnd('/')}$suffix"
        }
        ips.filter { it != "127.0.0.1" && it != "localhost" }.forEach { ip ->
            list += "LAN $ip" to "http://$ip:$port$suffix"
            if (https != null && ip in https.lanIps) {
                list += "$HTTPS_LABEL_PREFIX$ip" to "https://$ip:${https.port}$suffix"
            }
        }
        return list.distinctBy { it.second }
    }

    private fun renderCandidates(candidates: List<Pair<String, String>>) {
        chipsContainer.removeAllViews()
        candidates.forEach { (label, url) ->
            chipsContainer.addView(makePillButton(label, active = url == selectedUrl) {
                selectedUrl = url
                preferTrainerHttps = label.startsWith(HTTPS_LABEL_PREFIX)
                renderCandidates(candidates)
                updateQr(url)
            }.apply {
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply { marginEnd = dp(6) }
            })
        }
    }

    private fun updateQr(url: String) {
        urlLabel.text = "$url  (tap to copy)"
        qrJob?.cancel()
        qrImage.setImageDrawable(null)
        qrJob = viewLifecycleOwner.lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { encodeQr(url, 512) }
            if (isAdded) {
                qrImage.setImageBitmap(bmp)
            }
        }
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
    private companion object {
        const val HTTPS_LABEL_PREFIX = "HTTPS · "
    }

}
