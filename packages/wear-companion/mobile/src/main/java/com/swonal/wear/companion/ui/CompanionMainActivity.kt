package com.swonal.wear.companion.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.PermissionController
import com.swonal.wear.companion.health.HealthConnectAvailability
import com.swonal.wear.companion.health.HealthConnectManager
import com.swonal.wear.companion.sync.MobileSecureStore
import com.swonal.wear.companion.sync.PhoneConfigSync
import com.swonal.wear.companion.sync.SyncedWorkoutLogEntry
import com.swonal.wear.shared.DEFAULT_MAX_HR_BPM
import com.swonal.wear.shared.SwonalNetworkClient
import com.swonal.wear.shared.WearConnectionConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CompanionMainActivity : ComponentActivity() {

    private lateinit var healthConnect: HealthConnectManager
    private lateinit var store: MobileSecureStore
    private lateinit var configSync: PhoneConfigSync
    private val networkClient = SwonalNetworkClient()

    private var hcGrantedState = mutableStateOf(false)

    private val requestHealthPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        hcGrantedState.value = granted.containsAll(HealthConnectManager.REQUIRED_PERMISSIONS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        healthConnect = HealthConnectManager(this)
        store = MobileSecureStore(this)
        configSync = PhoneConfigSync(this)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    CompanionHomeScreen()
                }
            }
        }
    }

    override fun onDestroy() {
        networkClient.close()
        super.onDestroy()
    }

    @Composable
    private fun CompanionHomeScreen() {
        val scope = rememberCoroutineScope()
        var baseUrl by remember { mutableStateOf("") }
        var apiToken by remember { mutableStateOf("") }
        var maxHrText by remember { mutableStateOf(DEFAULT_MAX_HR_BPM.toString()) }
        var autoStart by remember { mutableStateOf(true) }
        var statusMessage by remember { mutableStateOf<String?>(null) }
        var syncHistory by remember { mutableStateOf<List<SyncedWorkoutLogEntry>>(emptyList()) }

        val hcAvailability = remember { healthConnect.availability() }
        val hcGranted by hcGrantedState

        LaunchedEffect(Unit) {
            val (loadedConfig, loadedHistory) = withContext(Dispatchers.IO) {
                store.loadConfig() to store.loadSyncHistory()
            }
            baseUrl = loadedConfig.baseUrl
            apiToken = loadedConfig.apiToken
            maxHrText = loadedConfig.maxHrBpm.toString()
            autoStart = loadedConfig.autoStartWithKiosk
            syncHistory = loadedHistory
            hcGrantedState.value = healthConnect.hasAllPermissions()
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Swonal Watch & Google Health",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )

            // 1. Google Health Connect Card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Google Health Connect",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    val hcText = when {
                        hcAvailability == HealthConnectAvailability.UNAVAILABLE ->
                            "Health Connect is unavailable on this Android device."
                        hcAvailability == HealthConnectAvailability.UPDATE_REQUIRED ->
                            "Update Google Health Connect from the Play Store to enable workout sync."
                        hcGranted ->
                            "Connected — Pixel Watch workouts, heart rate samples, and calories sync automatically."
                        else ->
                            "Grant Health Connect permissions to save Pixel Watch Swonal workouts."
                    }
                    Text(text = hcText, style = MaterialTheme.typography.bodyMedium)
                    if (hcAvailability == HealthConnectAvailability.AVAILABLE && !hcGranted) {
                        Button(
                            onClick = {
                                requestHealthPermissions.launch(HealthConnectManager.REQUIRED_PERMISSIONS)
                            }
                        ) {
                            Text("Grant Health Connect Permissions")
                        }
                    }
                }
            }

            // 2. Kiosk Connection & Watch Config Push Card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Swonal Kiosk Connection",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Kiosk (:53013) or Server (:3000) URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = apiToken,
                        onValueChange = { apiToken = it },
                        label = { Text("API Token (optional, if passcode lock is enabled)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = maxHrText,
                        onValueChange = { maxHrText = it.filter { ch -> ch.isDigit() }.take(3) },
                        label = { Text("Max Heart Rate (BPM)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Auto-start watch workout with Kiosk")
                        Switch(checked = autoStart, onCheckedChange = { autoStart = it })
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = {
                                val cfg = buildConfig(baseUrl, apiToken, maxHrText, autoStart)
                                scope.launch {
                                    withContext(Dispatchers.IO) { store.saveConfig(cfg) }
                                    statusMessage = "Testing Kiosk connection…"
                                    networkClient.checkHealth(cfg.baseUrl, cfg.apiToken)
                                        .onSuccess { h ->
                                            statusMessage = "Connected (status=${h.status}, daemon=${h.daemonConnected})"
                                        }
                                        .onFailure { err ->
                                            statusMessage = "Connection failed: ${err.message}"
                                        }
                                }
                            }
                        ) {
                            Text("Test Kiosk")
                        }
                        Button(
                            onClick = {
                                val cfg = buildConfig(baseUrl, apiToken, maxHrText, autoStart)
                                scope.launch {
                                    withContext(Dispatchers.IO) { store.saveConfig(cfg) }
                                    statusMessage = "Pushing config to Pixel Watch…"
                                    configSync.pushConfigToWatch(cfg)
                                        .onSuccess { count ->
                                            statusMessage = "Synced Kiosk config to $count Pixel Watch device(s)"
                                        }
                                        .onFailure { err ->
                                            statusMessage = "Watch push failed: ${err.message}"
                                        }
                                }
                            }
                        ) {
                            Text("Push to Pixel Watch")
                        }
                    }

                    statusMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // 3. Recent Google Health Connect Sync Log
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Recent Synced Workouts (${syncHistory.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (syncHistory.isEmpty()) {
                        Text(
                            text = "Completed Pixel Watch workouts will appear here once synced to Health Connect.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        syncHistory.take(10).forEach { entry: SyncedWorkoutLogEntry ->
                            Text(
                                text = "• ${entry.title} — ${entry.totalCaloriesKcal.toInt()} kcal" +
                                    (entry.averageBpm?.let { ", Avg $it BPM" } ?: "") +
                                    " (${entry.recordCount} HC records)",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }

    private fun buildConfig(
        baseUrl: String,
        apiToken: String,
        maxHrText: String,
        autoStart: Boolean
    ): WearConnectionConfig = WearConnectionConfig(
        baseUrl = baseUrl,
        apiToken = apiToken,
        maxHrBpm = (maxHrText.toIntOrNull() ?: DEFAULT_MAX_HR_BPM).coerceIn(110, 230),
        autoStartWithKiosk = autoStart
    )
}
