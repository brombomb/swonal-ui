package com.swonal.kiosk.ui

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import com.swonal.kiosk.heartrate.BleHeartRateMonitor
import com.swonal.kiosk.heartrate.HeartRateConnection
import com.swonal.kiosk.heartrate.HeartRateDevice
import com.swonal.kiosk.heartrate.HeartRateStatus
import com.swonal.kiosk.heartrate.HeartRateZones
import com.swonal.kiosk.net.SwonalRepository

internal class HeartRateControls(
    private val activity: MainActivity,
    private val repo: SwonalRepository
) {
    private val preferences = activity.getSharedPreferences("workout_heart_rate", Context.MODE_PRIVATE)
    private var owner: String? = null
    private var zones: HeartRateZones? = null
    private var settings: AlertDialog? = null
    private var zoneEditor: AlertDialog? = null
    private var renderSettings: ((HeartRateStatus) -> Unit)? = null
    private val monitor = BleHeartRateMonitor(activity, ::record, repo::pauseHeartRate)
    val status = monitor.status

    private val permissions = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (settings?.isShowing != true || availableUser() != owner || owner == null) return@registerForActivityResult
        if (monitor.missingPermissions().isEmpty()) monitor.scan()
        else monitor.disconnect("Bluetooth scanning permission was denied")
    }

    private fun availableUser(): String? = repo.uiStateFlow.value
        .takeIf { it.isStandaloneMode && !it.authRequired && !it.sessionState.partnerModeEnabled }
        ?.activeUser?.id

    private fun readZones(userId: String): HeartRateZones? = runCatching {
        preferences.getString(userId, null)?.split(",")?.map(String::toInt)?.let(::HeartRateZones)
    }.getOrNull()

    fun refreshProfile() {
        if (owner != null && owner != availableUser()) stop()
    }

    fun stop() {
        settings?.dismiss()
        zoneEditor?.dismiss()
        monitor.disconnect()
        owner = null
        zones = null
    }

    fun display(status: HeartRateStatus): String {
        renderSettings?.invoke(status)
        val reading = reading()
        return when {
            reading != null -> "â™¥ $reading"
            status.connection == HeartRateConnection.CONNECTING -> "Heart rate Â· Connectingâ€¦"
            status.connection == HeartRateConnection.STREAMING -> "Heart rate Â· Waiting for signal"
            else -> "Heart rate"
        }
    }

    fun reading(): String? {
        if (owner == null || availableUser() != owner) return null
        val bpm = monitor.freshBpm() ?: return null
        return "$bpm BPM" + (zones?.let { " Â· Zone " + it.zone(bpm) } ?: "")
    }

    private fun record(bpm: Int, elapsedMs: Long) {
        val userId = owner ?: return
        if (availableUser() == userId) repo.recordHeartRate(userId, zones, bpm, elapsedMs)
    }

    fun show() {
        if (settings?.isShowing == true || zoneEditor?.isShowing == true) return
        val user = availableUser()
        if (user == null) {
            AlertDialog.Builder(activity).setTitle("Heart rate")
                .setMessage("Choose a profile and turn off Partner Work-In to use a heart rate sensor.")
                .setPositiveButton("Done", null).show()
            return
        }
        refreshProfile()
        owner = user
        zones = readZones(user)

        val statusLabel = TextView(activity).apply { textSize = 16f }
        val devices = ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1)
        var choices = emptyList<HeartRateDevice>()
        val list = ListView(activity).apply {
            visibility = View.GONE
            adapter = devices
            setOnItemClickListener { _, _, index, _ ->
                if (availableUser() == owner) choices.getOrNull(index)?.let(monitor::connect)
            }
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(statusLabel)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(180)))
        }
        val dialog = AlertDialog.Builder(activity).setTitle("Heart rate")
            .setView(body)
            .setPositiveButton("Scan", null)
            .setNeutralButton("Zones", null)
            .setNegativeButton("Done", null)
            .create()
        dialog.setOnDismissListener {
            settings = null
            renderSettings = null
            monitor.cancelScan()
        }
        dialog.show()
        settings = dialog
        val scan = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val editZones = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        scan.setOnClickListener {
            if (availableUser() != owner) return@setOnClickListener
            when (status.value.connection) {
                HeartRateConnection.CONNECTING, HeartRateConnection.STREAMING -> monitor.disconnect()
                HeartRateConnection.SCANNING -> Unit
                HeartRateConnection.IDLE -> {
                    val missing = monitor.missingPermissions()
                    if (missing.isEmpty()) monitor.scan() else permissions.launch(missing)
                }
            }
        }
        editZones.setOnClickListener {
            if (availableUser() != user || repo.uiStateFlow.value.sessionState.activeSessionId != null) {
                statusLabel.text = "Finish the workout before editing zones."
            } else {
                dialog.dismiss()
                showZoneEditor(user)
            }
        }
        renderSettings = { state ->
            val reading = reading()
            statusLabel.text = if (reading == null) state.message else state.sensor.orEmpty() + "\n" + reading
            val connected = state.connection == HeartRateConnection.CONNECTING ||
                state.connection == HeartRateConnection.STREAMING
            scan.text = if (connected) "Disconnect" else "Scan"
            scan.isEnabled = state.connection != HeartRateConnection.SCANNING
            if (choices != state.devices) {
                choices = state.devices
                devices.clear()
                devices.addAll(choices.map { it.name })
                list.visibility = if (choices.isEmpty()) View.GONE else View.VISIBLE
            }
        }
        renderSettings?.invoke(status.value)
    }

    private fun showZoneEditor(user: String) {
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        form.addView(TextView(activity).apply {
            text = "Enter the first BPM in each zone. Zone 1 covers readings below Zone 2."
        })
        val inputs = (2..5).map { zone ->
            EditText(activity).apply {
                hint = "Zone $zone starts at (BPM)"
                inputType = InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(InputFilter.LengthFilter(3))
                setText(zones?.lowerBounds?.get(zone - 2)?.toString().orEmpty())
                form.addView(this)
            }
        }
        fun save(value: HeartRateZones?) {
            if (availableUser() != user || repo.uiStateFlow.value.sessionState.activeSessionId != null) return
            zones = value
            preferences.edit().putString(user, value?.lowerBounds?.joinToString(",")).apply()
        }
        val dialog = AlertDialog.Builder(activity).setTitle("Heart rate zones").setView(form)
            .setPositiveButton("Save", null)
            .setNeutralButton("Clear") { _, _ -> save(null) }
            .setNegativeButton("Cancel", null).create()
        zoneEditor = dialog
        dialog.setOnDismissListener {
            zoneEditor = null
            activity.refreshHeartRateDisplay()
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val values = inputs.mapNotNull { it.text.toString().toIntOrNull() }
            val value = runCatching { HeartRateZones(values) }.getOrNull()
            if (value != null) {
                save(value)
                dialog.dismiss()
            } else {
                inputs.last().error = "Enter four increasing BPM values from 40 to 240"
            }
        }
    }

    private fun dp(value: Int): Int = (activity.resources.displayMetrics.density * value + 0.5f).toInt()
}
