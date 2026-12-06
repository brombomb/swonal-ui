package com.swonal.wear.companion.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

private object SwonalMobileColors {
    val Canvas = Color(0xFF070A10)
    val CardTop = Color(0xFF141C2B)
    val CardBottom = Color(0xFF0B101A)
    val FieldBg = Color(0xFF0D1420)
    val Border = Color(0xFF253247)
    val Cyan = Color(0xFF00F0FF)
    val Magenta = Color(0xFFFF007F)
    val Emerald = Color(0xFF10B981)
    val Amber = Color(0xFFF59E0B)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextMuted = Color(0xFF94A3B8)
}

private val SwonalDarkScheme = darkColorScheme(
    primary = SwonalMobileColors.Cyan,
    onPrimary = Color(0xFF020617),
    secondary = SwonalMobileColors.Magenta,
    onSecondary = Color.White,
    background = SwonalMobileColors.Canvas,
    onBackground = SwonalMobileColors.TextPrimary,
    surface = SwonalMobileColors.CardBottom,
    onSurface = SwonalMobileColors.TextPrimary,
    surfaceVariant = SwonalMobileColors.FieldBg,
    onSurfaceVariant = SwonalMobileColors.TextMuted,
    outline = SwonalMobileColors.Border
)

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
            MaterialTheme(colorScheme = SwonalDarkScheme) {
                CompanionHomeScreen()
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
        var statusIsError by remember { mutableStateOf(false) }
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

        val fieldColors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = SwonalMobileColors.Cyan,
            unfocusedBorderColor = SwonalMobileColors.Border,
            focusedLabelColor = SwonalMobileColors.Cyan,
            unfocusedLabelColor = SwonalMobileColors.TextMuted,
            focusedContainerColor = SwonalMobileColors.FieldBg,
            unfocusedContainerColor = SwonalMobileColors.FieldBg,
            focusedTextColor = SwonalMobileColors.TextPrimary,
            unfocusedTextColor = SwonalMobileColors.TextPrimary,
            cursorColor = SwonalMobileColors.Cyan
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(SwonalMobileColors.Canvas)
        ) {
            // Signature Swonal Kiosk atmospheric magenta/cyan backdrop glow
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            SwonalMobileColors.Magenta.copy(alpha = 0.16f),
                            Color.Transparent
                        ),
                        center = Offset(size.width * 0.92f, size.height * 0.06f),
                        radius = size.width * 0.78f
                    )
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            SwonalMobileColors.Cyan.copy(alpha = 0.10f),
                            Color.Transparent
                        ),
                        center = Offset(size.width * 0.08f, size.height * 0.88f),
                        radius = size.width * 0.72f
                    )
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Header: Swonal Brand + Companion Subtitle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SwonalMobilePulseGlyph()
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "SWONAL",
                                color = SwonalMobileColors.TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 2.2.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Watch & Google Health Bridge",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    val (pillText, pillColor) = when {
                        hcAvailability != HealthConnectAvailability.AVAILABLE -> "HC OFFLINE" to SwonalMobileColors.Amber
                        hcGranted -> "SYNC READY" to SwonalMobileColors.Emerald
                        else -> "SETUP" to SwonalMobileColors.Cyan
                    }
                    StatusPill(text = pillText, color = pillColor)
                }

                // 1. Google Health Connect Card
                SwonalGlassCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "GOOGLE HEALTH CONNECT",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp
                        )
                        val dotColor = when {
                            hcAvailability == HealthConnectAvailability.AVAILABLE && hcGranted -> SwonalMobileColors.Emerald
                            hcAvailability == HealthConnectAvailability.AVAILABLE -> SwonalMobileColors.Cyan
                            else -> SwonalMobileColors.Amber
                        }
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    }
                    val hcText = when {
                        hcAvailability == HealthConnectAvailability.UNAVAILABLE ->
                            "Health Connect is unavailable on this Android device."
                        hcAvailability == HealthConnectAvailability.UPDATE_REQUIRED ->
                            "Update Google Health Connect from the Play Store to enable workout sync."
                        hcGranted ->
                            "Connected — Pixel Watch strength workouts, heart rate series, and calories sync automatically."
                        else ->
                            "Grant write-only Health Connect permissions to save Pixel Watch Swonal workouts."
                    }
                    Text(
                        text = hcText,
                        color = SwonalMobileColors.TextPrimary,
                        fontSize = 13.5.sp,
                        lineHeight = 19.sp
                    )
                    if (hcAvailability == HealthConnectAvailability.AVAILABLE && !hcGranted) {
                        Button(
                            onClick = {
                                requestHealthPermissions.launch(HealthConnectManager.REQUIRED_PERMISSIONS)
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SwonalMobileColors.Cyan,
                                contentColor = Color(0xFF020617)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Grant Health Connect Permissions", fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // 2. Kiosk Connection & Watch Config Push Card
                SwonalGlassCard {
                    Text(
                        text = "SWONAL KIOSK & PIXEL WATCH",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp
                    )
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Kiosk (:53013) or Server (:3000) URL") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = apiToken,
                        onValueChange = { apiToken = it },
                        label = { Text("API Token (optional, if passcode lock is on)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        shape = RoundedCornerShape(12.dp),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = maxHrText,
                        onValueChange = { maxHrText = it.filter { ch -> ch.isDigit() }.take(3) },
                        label = { Text("Max Heart Rate (BPM)") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(SwonalMobileColors.FieldBg)
                            .border(0.75.dp, SwonalMobileColors.Border, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Auto-start watch workout",
                                color = SwonalMobileColors.TextPrimary,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Syncs with active Kiosk sessions",
                                color = SwonalMobileColors.TextMuted,
                                fontSize = 11.sp
                            )
                        }
                        Switch(
                            checked = autoStart,
                            onCheckedChange = { autoStart = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color(0xFF020617),
                                checkedTrackColor = SwonalMobileColors.Cyan,
                                uncheckedThumbColor = SwonalMobileColors.TextMuted,
                                uncheckedTrackColor = SwonalMobileColors.CardTop
                            )
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val cfg = buildConfig(baseUrl, apiToken, maxHrText, autoStart)
                                scope.launch {
                                    withContext(Dispatchers.IO) { store.saveConfig(cfg) }
                                    statusIsError = false
                                    statusMessage = "Testing Kiosk connection…"
                                    networkClient.checkHealth(cfg.baseUrl, cfg.apiToken)
                                        .onSuccess { h ->
                                            statusIsError = false
                                            statusMessage = "Connected (status=${h.status}, daemon=${h.daemonConnected})"
                                        }
                                        .onFailure { err ->
                                            statusIsError = true
                                            statusMessage = "Connection failed: ${err.message}"
                                        }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Cyan.copy(alpha = 0.6f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.Cyan),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test Kiosk", fontWeight = FontWeight.Bold)
                        }
                        Button(
                            onClick = {
                                val cfg = buildConfig(baseUrl, apiToken, maxHrText, autoStart)
                                scope.launch {
                                    withContext(Dispatchers.IO) { store.saveConfig(cfg) }
                                    statusIsError = false
                                    statusMessage = "Pushing config to Pixel Watch…"
                                    configSync.pushConfigToWatch(cfg)
                                        .onSuccess { count ->
                                            statusIsError = false
                                            statusMessage = "Synced Kiosk config to $count Pixel Watch device(s)"
                                        }
                                        .onFailure { err ->
                                            statusIsError = true
                                            statusMessage = "Watch push failed: ${err.message}"
                                        }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SwonalMobileColors.Magenta,
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            modifier = Modifier.weight(1.3f)
                        ) {
                            Text("Push to Pixel Watch", fontWeight = FontWeight.ExtraBold)
                        }
                    }

                    statusMessage?.let { msg ->
                        val msgColor = if (statusIsError) SwonalMobileColors.Amber else SwonalMobileColors.Emerald
                        Text(
                            text = msg,
                            color = msgColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // 3. Recent Google Health Connect Sync Log
                SwonalGlassCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "RECENT SYNCED WORKOUTS",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp
                        )
                        StatusPill(text = "${syncHistory.size} SYNCED", color = SwonalMobileColors.Cyan)
                    }
                    if (syncHistory.isEmpty()) {
                        Text(
                            text = "Completed Pixel Watch workouts will appear here automatically once written to Google Health Connect.",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp
                        )
                    } else {
                        syncHistory.take(10).forEach { entry: SyncedWorkoutLogEntry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(SwonalMobileColors.FieldBg)
                                    .border(0.75.dp, SwonalMobileColors.Border, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.title,
                                        color = SwonalMobileColors.TextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${entry.totalCaloriesKcal.toInt()} kcal" +
                                            (entry.averageBpm?.let { " · ♥ Avg $it BPM" } ?: ""),
                                        color = SwonalMobileColors.Emerald,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                                Text(
                                    text = "${entry.recordCount} HC",
                                    color = SwonalMobileColors.Cyan,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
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

@Composable
private fun SwonalGlassCard(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(SwonalMobileColors.CardTop, SwonalMobileColors.CardBottom)
                )
            )
            .border(1.dp, SwonalMobileColors.Border, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
private fun StatusPill(text: String, color: Color) {
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(color.copy(alpha = 0.14f))
            .border(0.75.dp, color.copy(alpha = 0.45f), shape)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.8.sp
        )
    }
}

@Composable
private fun SwonalMobilePulseGlyph() {
    Canvas(modifier = Modifier.size(width = 24.dp, height = 14.dp)) {
        val w = size.width
        val h = size.height
        val midY = h * 0.55f
        val path = Path().apply {
            moveTo(0f, midY)
            lineTo(w * 0.25f, midY)
            lineTo(w * 0.38f, h * 0.14f)
            lineTo(w * 0.54f, h * 0.90f)
            lineTo(w * 0.68f, h * 0.35f)
            lineTo(w * 0.78f, midY)
            lineTo(w, midY)
        }
        drawPath(
            path = path,
            color = SwonalMobileColors.Cyan,
            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}
