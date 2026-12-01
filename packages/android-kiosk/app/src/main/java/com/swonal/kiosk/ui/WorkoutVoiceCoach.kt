package com.swonal.kiosk.ui

import android.Manifest
import android.content.pm.PackageManager
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import com.swonal.kiosk.net.KioskUiState
import org.json.JSONObject

internal class WorkoutVoiceCoach(
    private val activity: MainActivity,
    private val repo: com.swonal.kiosk.net.SwonalRepository,
    private val heartRate: (() -> JSONObject?)? = null,
    private val label: (String) -> Unit
) {
    private var call: NativeCoachCall? = null
    val active: Boolean get() = call != null
    private var owner: Pair<String, String>? = null
    private var seen: String? = null
    private var muted = false
    private var sharePulse = false
    private var dialog: AlertDialog? = null
    private var pending: Pair<String, String>? = null
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val from = pending
        pending = null
        if (allowed && from != null && from == scope(repo.uiStateFlow.value)) open()
    }

    private fun scope(state: KioskUiState): Pair<String, String>? {
        if (state.authRequired || state.sessionState.partnerModeEnabled) return null
        return (state.activeUser?.id ?: return null) to (state.sessionState.activeSessionId ?: return null)
    }

    private fun message(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var previousSnapshot: String? = null
    private val refresh = object : Runnable {
        override fun run() {
            if (call == null) return
            update(repo.uiStateFlow.value)
            if (call != null) handler.postDelayed(this, 400)
        }
    }

    private var lifting = false
    fun resistance(active: Boolean) {
        if (lifting == active) return
        lifting = active
        if (active) dialog?.dismiss()
        call?.let {
            it.setLifting(active)
            label(if (active) "Coach · paused for set" else if (muted) "Coach · muted" else "Coach · listening")
        }
    }

    fun open() {
        if (lifting) return message("Open Live Coach between sets.")
        if (dialog?.isShowing == true) return
        val identity = scope(repo.uiStateFlow.value) ?: return message("Start a solo workout to use Live Coach.")
        if (call != null) {
            dialog = AlertDialog.Builder(activity).setTitle("Live Coach")
                .setPositiveButton(if (muted) "Unmute mic" else "Mute mic") { _, _ ->
                    muted = !muted
                    call?.setMuted(muted)
                    label(if (muted) "Coach · muted" else "Coach · mic on")
                }.setNegativeButton("End call") { _, _ -> stop() }
                .setNeutralButton("Back to workout", null).show()
            return
        }
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pending = identity
            permission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val code = EditText(activity).apply {
            hint = "Eight-digit relay code"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            panel.addView(this)
        }
        val pulse = CheckBox(activity).apply {
            text = "Include fresh heart rate with each completed set"
            if (heartRate != null) panel.addView(this)
        }
        val setup = AlertDialog.Builder(activity).setTitle("Start Live Coach")
            .setMessage("Share microphone audio, current set readings, movement records and saved sets through the paired relay. Audio pauses during lifting and resumes at rest.")
            .setView(panel).setNegativeButton("Cancel", null).setPositiveButton("Start coach", null).show()
        dialog = setup
        setup.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val token = code.text.toString()
            if (!token.matches(Regex("[0-9]{8}"))) { code.error = "Enter eight digits"; return@setOnClickListener }
            if (scope(repo.uiStateFlow.value) != identity) { setup.dismiss(); return@setOnClickListener }
            setup.dismiss()
            owner = identity
            sharePulse = pulse.isChecked
            seen = null
            initialUpdate = true
            muted = false
            lateinit var active: NativeCoachCall
            active = NativeCoachCall(token, object : NativeCoachCall.Listener {
                override fun status(message: String) = activity.runOnUiThread {
                    if (call === active && !lifting) label(if (muted) "Coach · muted" else "Coach · $message")
                }
                override fun ended(message: String) = activity.runOnUiThread {
                    if (call === active) { stop(); this@WorkoutVoiceCoach.message(message) }
                }
            })
            call = active
            label("Coach · pairing")
            refresh.run()
            Thread(active::run, "workout-coach").start()
        }
    }

    fun update(state: KioskUiState) {
        if (owner != null && owner != scope(state)) { stop(); return }
        val active = call ?: return
        val (user, session) = owner ?: return
        val frame = repo.telemetryFlow.value
        val live = state.hardwareConnected && !frame.snapshot
        val step = state.currentStep
        val record = state.activeExercisePr?.takeIf { it.userId == user }
        val snapshot = JSONObject().put("type", "workout_state")
            .put("exercise", state.activeExercise?.name?.take(100))
            .put("workout", state.activeTemplateName?.take(100))
            .put("phase", if (lifting) "lifting" else if (state.restSecondsRemaining > 0) "between sets" else "weight off")
            .put("setNumber", step?.setNumber)
            .put("targetReps", step?.targetReps)
            .put("unit", state.activeUnit)
            .put("simulated", state.isMockMode)
            .put("heaviestLoggedLb", record?.maxWeightLb?.takeIf { it.isFinite() && it > 0 })
            .put("estimatedOneRepMaxLb", record?.oneRepMaxEst?.takeIf { it.isFinite() && it > 0 })
        if (live) {
            val reps = repo.setRepCountFlow.value
            snapshot.put("currentReps", reps)
            snapshot.put("repsRemaining", step?.let { (it.targetReps - reps).coerceAtLeast(0) })
            snapshot.put("selectedLoadLb", frame.targetWeightLb.takeIf { it.isFinite() && it >= 0 })
        }
        val encoded = snapshot.toString()
        if (encoded != previousSnapshot) {
            active.workoutState(snapshot)
            previousSnapshot = encoded
        }
        val logs = state.recentSessions.firstOrNull { it.id == session && it.userId == user }?.setLogs ?: return
        val last = logs.asSequence().filter {
            it.id.isNotBlank() && it.repsCompleted >= 0 && (it.userId.isEmpty() || it.userId == user) &&
                (it.sessionId.isEmpty() || it.sessionId == session)
        }.maxByOrNull { com.swonal.kiosk.util.IsoTime.parseUtcMs(it.timestamp.ifBlank { it.createdAt }) }
        if (last == null) { initialUpdate = false; return }
        if (last.id == seen) return
        seen = last.id
        val name = last.exercise?.name ?: state.exercises.firstOrNull { it.id == last.exerciseId }?.name
        val event = JSONObject().put("type", "completed_set").put("exercise", name.orEmpty().take(100))
            .put("set", last.setNumber).put("reps", last.repsCompleted).put("weightLb", last.weightLb)
        // A restored workout may already have saved sets. Only attach a pulse observed on a new completion.
        if (sharePulse && !initialUpdate) heartRate?.invoke()?.let { event.put("heartRate", it) }
        initialUpdate = false
        active.completedSet(event)
    }

    private var initialUpdate = false

    fun stop() {
        handler.removeCallbacks(refresh)
        previousSnapshot = null
        pending = null
        dialog?.dismiss()
        dialog = null
        val previous = call
        call = null
        owner = null
        seen = null
        initialUpdate = false
        sharePulse = false
        previous?.close()
        label("Live Coach")
    }
}
