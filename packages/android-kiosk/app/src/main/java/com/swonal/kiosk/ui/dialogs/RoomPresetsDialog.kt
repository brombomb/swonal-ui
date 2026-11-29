package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.integrations.RoomPresets
import com.swonal.kiosk.integrations.RoomPresetConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Native, opt-in room controls, independent of the music and motor paths. */
class RoomPresetsDialog : BaseSwonalDialog() {
    private lateinit var body: LinearLayout
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val root = createCardRoot()
        root.addView(createDialogHeader("Room styles"))
        body = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        root.addView(MaxHeightScrollView(requireContext(), dp(720)).apply { addView(body) })
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch { render(repo.localHaClient.loadRoomPresets()) }
    }

    private fun render(saved: RoomPresetConfig) {
        val client = repo.localHaClient
        var config = saved
        val status = TextView(requireContext()).apply {
            val last = config.presets.firstOrNull { it.entityId == config.selectedEntityId }?.label
            text = if (last == null) "Choose a style to run its Home Assistant action. Spotify stays on its current device."
                else "Last requested: $last. Choose another style, or stop and restore lights."
            setTextColor(palette.textMuted)
            textSize = 13f
            setPadding(0, dp(8), 0, dp(12))
        }
        body.addView(status)
        val actions = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        body.addView(actions)
        var busy = false
        fun send(entityId: String, label: String) {
            if (busy) return
            busy = true
            for (i in 0 until actions.childCount) actions.getChildAt(i).isEnabled = false
            status.text = "Sending $label…"
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    if (client.activateRoomPreset(entityId)) {
                        config = config.copy(selectedEntityId = if (entityId == config.stopEntityId) "" else entityId)
                        client.saveRoomPresets(config)
                        status.text = "Home Assistant accepted: $label. Check the room for the result."
                    } else {
                        status.text = "Home Assistant did not accept the request. Check its URL, token and entity; then retry."
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { status.text = "Could not send the room action. Check Home Assistant and retry." }
                finally {
                    busy = false
                    for (i in 0 until actions.childCount) actions.getChildAt(i).isEnabled = true
                }
            }
        }
        fun renderActions() {
            actions.removeAllViews()
            config.presets.forEach { preset ->
                actions.addView(makePillButton(preset.label) { send(preset.entityId, preset.label) })
            }
            if (config.stopEntityId.isNotBlank()) actions.addView(makePillButton("Stop & restore lights") { send(config.stopEntityId, "Stop & restore lights") })
        }
        renderActions()
        body.addView(makeDivider())
        body.addView(makeCardHeading("Configure styles", "Requires the Home Assistant URL and access token in Network settings. HA scripts handle the lights and any visualizer; this does not add a Spotify/Hue integration."))
        val presets = makeInput("Smooth = script.room_smooth").apply {
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 8
            setText(config.presets.joinToString("\n") { "${it.label} = ${it.entityId}" })
        }
        val stop = makeInput("Restore scene/script (optional)", config.stopEntityId)
        body.addView(presets)
        body.addView(stop)
        body.addView(makeAccentButton("Save styles") {
            if (!busy) {
                viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    RoomPresets.parse(presets.text.toString(), stop.text.toString(), config.selectedEntityId).also { client.saveRoomPresets(it) }
                }.onSuccess {
                    config = it
                    renderActions()
                    status.text = "Styles saved. Select one above to start or switch. Clear the list to hide the music-dock button."
                }.onFailure { status.text = it.message ?: "Invalid room styles." }
                }
            }
        })
    }
}
