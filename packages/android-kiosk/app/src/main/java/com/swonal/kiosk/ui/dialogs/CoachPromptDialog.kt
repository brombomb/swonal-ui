package com.swonal.kiosk.ui.dialogs

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.engine.LocalAiCoachEngine
import com.swonal.kiosk.model.CoachSuggestedAction
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Native Voice & Text AI Coach Dialog:
 * - Uses `ActivityResultContracts.RequestPermission()` so voice capture starts immediately after grant
 * - Uses `repeatOnLifecycle(STARTED)` so TTS never speaks while backgrounded
 * - Queues TTS until `OnInitListener(SUCCESS)` completes (and avoids replaying stale replies on reopen)
 */
class CoachPromptDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 500

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private var lastSpokenReply: String? = null
    /** The suggestion the Apply button shows, which a tap applies. */
    private var shownAction: CoachSuggestedAction? = null
    private var listening = false
    private var promptInputRef: EditText? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val input = promptInputRef ?: return@registerForActivityResult
        if (granted) {
            startVoiceListening(input)
        } else {
            input.hint = "Microphone permission denied"
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val d = resources.displayMetrics.density
        val root = createCardRoot(20)
        val initialState = repo.uiStateFlow.value
        val providerName = (initialState.coachConfig?.provider ?: "LOCAL").uppercase()
        root.addView(createDialogHeader("AI Voice Coach ($providerName)"))

        // Don't replay an old reply automatically when reopening the dialog
        lastSpokenReply = initialState.coachReply

        tts = TextToSpeech(requireContext()) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                tts?.language = Locale.US
                tts?.setSpeechRate(1.04f)
                // Always route AI Coach speech directly to the Tonal's internal speaker amp (USAGE_MEDIA / STREAM_MUSIC)
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        runCatching { app.librespotAudioBridge.setCoachTtsDucked(true) }
                    }
                    override fun onDone(utteranceId: String?) {
                        runCatching { app.librespotAudioBridge.setCoachTtsDucked(false) }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        runCatching { app.librespotAudioBridge.setCoachTtsDucked(false) }
                    }
                })
                val queued = pendingSpeech
                pendingSpeech = null
                // Only the answer still shown, and not once Sound Mute is on: one withdrawn meanwhile (another
                // lifter now) is never spoken.
                val shown = if (isAdded) repo.uiStateFlow.value else null
                if (!queued.isNullOrBlank() && shown != null && shown.coachReply == queued && !shown.soundMuted) {
                    speakOnTonalSpeaker(queued)
                }
            }
        }

        val replyBox = TextView(requireContext()).apply {
            text = initialState.coachReply ?: EMPTY_PROMPT
            textSize = 14f
            setTextColor(p.textPrimary)
            background = p.elevatedPillDrawable(d, 14f, interactive = false)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(replyBox)

        val actionBtn = makeAccentButton("") {
            val act = shownAction ?: return@makeAccentButton
            repo.executeCoachAction(act)
            dismiss()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(actionBtn)

        val quickRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        listOf("Add 5 lbs", "Form cue?", "My PR?").forEachIndexed { idx, promptText ->
            quickRow.addView(makePillButton(promptText) {
                repo.askCoach(promptText)
            }.apply {
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                    if (idx < 2) marginEnd = dp(6)
                }
            })
        }
        root.addView(quickRow)

        val inputRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val promptInput = makeInput("Ask Coach...").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) }
        }
        promptInputRef = promptInput

        val micBtn = makePillButton("Voice") {
            toggleVoiceInput(promptInput)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                marginEnd = dp(8)
            }
        }
        val sendBtn = makeAccentButton("Send") {
            val txt = promptInput.text.toString().trim()
            if (txt.isNotEmpty()) {
                repo.askCoach(txt)
                promptInput.setText("")
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44))
        }
        inputRow.addView(promptInput)
        inputRow.addView(micBtn)
        inputRow.addView(sendBtn)
        root.addView(inputRow)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repo.uiStateFlow.collect { st ->
                    val reply = st.coachReply
                    if (reply.isNullOrBlank()) {
                        // The answer was withdrawn (another lifter now), also while a newer question still
                        // loads: an answer waiting for text-to-speech is dropped, and one being read is stopped
                        // (stop() reports no onDone, so the music comes back up here). The next lifter never
                        // hears the previous one's answer, such as a dial instruction to engage.
                        pendingSpeech = null
                        if (lastSpokenReply != null) {
                            tts?.stop()
                            runCatching { app.librespotAudioBridge.setCoachTtsDucked(false) }
                        }
                        lastSpokenReply = null
                    }
                    if (st.coachLoading) {
                        replyBox.text = "Thinking..."
                    } else if (!reply.isNullOrBlank()) {
                        replyBox.text = reply
                        if (reply != lastSpokenReply && !st.soundMuted) {
                            lastSpokenReply = reply
                            if (ttsReady) {
                                speakOnTonalSpeaker(reply)
                            } else {
                                pendingSpeech = reply
                            }
                        }
                    } else {
                        // Withdrawn (another lifter now): the prompt again.
                        replyBox.text = EMPTY_PROMPT
                    }
                    // Display ONLY repository-sanitized action label (never raw untrusted LLM label)
                    val act = st.coachAction
                    if (act != null && act.label.isNotBlank()) {
                        actionBtn.text = "Apply: ${act.label}"
                        actionBtn.visibility = View.VISIBLE
                        shownAction = act
                    } else {
                        actionBtn.visibility = View.GONE
                        shownAction = null
                    }
                }
            }
        }

        return root
    }

    private fun toggleVoiceInput(targetInput: EditText) {
        if (!SpeechRecognizer.isRecognitionAvailable(requireContext())) {
            targetInput.hint = "Voice recognition unavailable on device"
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (listening) {
            speechRecognizer?.stopListening()
            listening = false
            return
        }
        startVoiceListening(targetInput)
    }

    private fun startVoiceListening(targetInput: EditText) {
        val ctx = context ?: return
        try {
            val sr = speechRecognizer ?: SpeechRecognizer.createSpeechRecognizer(ctx).also {
                speechRecognizer = it
            }
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true
                    targetInput.hint = "Listening..."
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() { listening = false }
                override fun onError(error: Int) {
                    listening = false
                    targetInput.hint = "Ask Coach..."
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!spoken.isNullOrBlank()) {
                        targetInput.setText(spoken)
                        repo.askCoach(spoken)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US)
            }
            sr.startListening(intent)
        } catch (se: SecurityException) {
            listening = false
            Toast.makeText(
                ctx,
                "Voice recognition service on this Tonal ROM cannot be bound (${se.javaClass.simpleName}). Type a command or use Phone Companion.",
                Toast.LENGTH_LONG
            ).show()
        } catch (ex: Exception) {
            listening = false
            Toast.makeText(
                ctx,
                "Voice recognition unavailable: ${ex.message ?: ex.javaClass.simpleName}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun speakOnTonalSpeaker(text: String) {
        val ctx = context ?: return
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                if (am.isBluetoothScoOn) {
                    am.stopBluetoothSco()
                    am.isBluetoothScoOn = false
                }
                am.mode = AudioManager.MODE_NORMAL
            }
        }
        // Silent Mode per the kiosk state, which can be a moment ahead of the controller's hold: no reply. A hold
        // already applied gets its 0 put back, as the speech check below would.
        if (repo.uiStateFlow.value.silentModeActive) {
            app.deviceVolume.reapplySilentHold()
            return
        }
        // Make the Tonal's speaker audible (an unmuted 0 rises to 60%), unless the lifter muted it with
        // the speaker icon or Silent Mode is on: then the reply isn't played (it still shows on screen).
        if (!app.deviceVolume.ensureAudibleForSpeech()) return
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        // Speak no weight-off phrase: the kiosk's Voice may be listening and would turn it into a weight off.
        tts?.speak(LocalAiCoachEngine.spokenCoachText(text), TextToSpeech.QUEUE_FLUSH, params, "swonal_coach")
    }

    override fun onDestroyView() {
        super.onDestroyView()
        promptInputRef = null
        speechRecognizer?.destroy()
        speechRecognizer = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        ttsReady = false
        runCatching { app.librespotAudioBridge.setCoachTtsDucked(false) }
    }

    private companion object {
        /** What the reply box shows with no answer: on opening, and once an answer is withdrawn. */
        const val EMPTY_PROMPT = "Ask about your PRs, form cues, fatigue drop, or say 'Add 5 lbs'."
    }
}
