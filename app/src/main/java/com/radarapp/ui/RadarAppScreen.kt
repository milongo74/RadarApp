package com.radarapp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GpsFixed
import androidx.compose.material.icons.filled.GpsNotFixed
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.radarapp.data.local.DatabaseStats
import com.radarapp.data.settings.RadarSettings
import com.radarapp.service.RadarMonitorState
import com.radarapp.ui.theme.AccentAmber
import com.radarapp.ui.theme.AccentBlue
import com.radarapp.ui.theme.AccentEmerald
import com.radarapp.ui.theme.AccentRed
import com.radarapp.ui.theme.BgDark
import com.radarapp.ui.theme.SurfaceCard
import com.radarapp.ui.theme.SurfaceElevated
import com.radarapp.ui.theme.TextPrimary
import com.radarapp.ui.theme.TextSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private enum class MainTab(val title: String, val icon: ImageVector) {
    DASHBOARD("Radar", Icons.Default.Radar),
    SETTINGS("Ajustes", Icons.Default.Settings),
    DATABASE("Base datos", Icons.Default.Storage)
}

@Composable
fun RadarAppScreen(
    viewModel: RadarViewModel,
    hasFineLocation: Boolean,
    hasBackgroundLocation: Boolean,
    hasNotifications: Boolean,
    isIgnoringBatteryOptimizations: Boolean,
    canDrawOverlays: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestBackgroundLocation: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onPickImportFile: (replacePrevious: Boolean) -> Unit
) {
    val monitorState by viewModel.monitorState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val stats by viewModel.dbStats.collectAsState()
    val lastSync by viewModel.lastSyncEpochMs.collectAsState()
    val dbOp by viewModel.dbOpState.collectAsState()

    var selectedTab by remember { mutableStateOf(MainTab.DASHBOARD) }

    Scaffold(
        containerColor = BgDark,
        topBar = {
            CarTopTabBar(
                selectedTab = selectedTab,
                isRunning = monitorState.isRunning,
                isPaused = monitorState.isPaused,
                onSelect = { selectedTab = it }
            )
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            when (selectedTab) {
                MainTab.DASHBOARD -> DashboardTab(
                    state = monitorState,
                    stats = stats,
                    hasFineLocation = hasFineLocation,
                    hasBackgroundLocation = hasBackgroundLocation,
                    hasNotifications = hasNotifications,
                    isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
                    onRequestPermissions = onRequestPermissions,
                    onRequestBackgroundLocation = onRequestBackgroundLocation,
                    onRequestBatteryExemption = onRequestBatteryExemption,
                    onStart = {
                        if (hasFineLocation) viewModel.startService() else onRequestPermissions()
                    },
                    onStop = { viewModel.stopService() },
                    onTogglePause = { viewModel.togglePause() },
                    onTestAudio = { viewModel.testAudio() }
                )

                MainTab.SETTINGS -> SettingsTab(
                    settings = settings,
                    isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
                    canDrawOverlays = canDrawOverlays,
                    onUpdate = { viewModel.updateSettings(it) },
                    onRequestBatteryExemption = onRequestBatteryExemption,
                    onRequestOverlayPermission = onRequestOverlayPermission,
                    onTestAudio = { viewModel.testAudio() }
                )

                MainTab.DATABASE -> DatabaseTab(
                    stats = stats,
                    settings = settings,
                    lastSyncEpochMs = lastSync,
                    opState = dbOp,
                    onUpdateSettings = { viewModel.updateSettings(it) },
                    onUpdateOnline = { viewModel.updateDatabaseOnline() },
                    onPickImportFile = onPickImportFile,
                    onClearUserImports = { viewModel.clearUserImports() }
                )
            }
        }
    }
}

@Composable
private fun CarTopTabBar(
    selectedTab: MainTab,
    isRunning: Boolean,
    isPaused: Boolean,
    onSelect: (MainTab) -> Unit
) {
    Surface(color = SurfaceCard, tonalElevation = 4.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // App status indicator
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(end = 4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                !isRunning -> TextSecondary
                                isPaused -> AccentAmber
                                else -> AccentEmerald
                            }
                        )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "RadarApp",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
            }

            MainTab.entries.forEach { tab ->
                val active = tab == selectedTab
                Button(
                    onClick = { onSelect(tab) },
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) AccentBlue else SurfaceElevated,
                        contentColor = if (active) Color.White else TextSecondary
                    )
                ) {
                    Icon(tab.icon, contentDescription = tab.title, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = tab.title,
                        fontSize = 15.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun DashboardTab(
    state: RadarMonitorState,
    stats: DatabaseStats,
    hasFineLocation: Boolean,
    hasBackgroundLocation: Boolean,
    hasNotifications: Boolean,
    isIgnoringBatteryOptimizations: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestBackgroundLocation: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onTogglePause: () -> Unit,
    onTestAudio: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!hasFineLocation || !hasNotifications) {
            PermissionBanner(
                text = "Se necesitan permisos de ubicación GPS y notificaciones para avisar en segundo plano.",
                buttonText = "Conceder permisos",
                onClick = onRequestPermissions
            )
        } else if (!hasBackgroundLocation) {
            PermissionBanner(
                text = "Para que los avisos funcionen al usar otra app o al arrancar la radio, permite ubicación 'Todo el tiempo'.",
                buttonText = "Permitir en 2º plano",
                onClick = onRequestBackgroundLocation
            )
        } else if (!isIgnoringBatteryOptimizations) {
            PermissionBanner(
                text = "Recomendado en radios Android: excluye RadarApp del ahorro de batería para que no se cierre al entrar en reposo.",
                buttonText = "Excluir batería",
                onClick = onRequestBatteryExemption
            )
        }

        // Top row: Speedometer + Primary Control Buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Speed + GPS Card
            Card(
                modifier = Modifier.weight(1f),
                colors = CardDefaults.cardColors(containerColor = SurfaceCard),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (state.gpsLocked) Icons.Default.GpsFixed else Icons.Default.GpsNotFixed,
                            contentDescription = null,
                            tint = if (state.gpsLocked) AccentEmerald else AccentAmber,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (state.gpsLocked) {
                                val acc = state.gpsAccuracyMeters?.roundToInt()?.let { " (±${it}m)" } ?: ""
                                "${state.gpsProvider}$acc"
                            } else if (state.isRunning) {
                                "Buscando señal GPS..."
                            } else {
                                "GPS en espera"
                            },
                            color = if (state.gpsLocked) AccentEmerald else TextSecondary,
                            fontSize = 14.sp
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "${state.speedKmh}",
                        fontSize = 64.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = if (state.approachingRadar?.isOverspeeding == true || state.activeSection?.isOverspeeding == true) {
                            AccentRed
                        } else {
                            TextPrimary
                        }
                    )
                    Text(
                        text = "km/h",
                        fontSize = 16.sp,
                        color = TextSecondary
                    )
                }
            }

            // Big Car Controls Card
            Card(
                modifier = Modifier.weight(1f),
                colors = CardDefaults.cardColors(containerColor = SurfaceCard),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (!state.isRunning) {
                        Button(
                            onClick = onStart,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(72.dp),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentEmerald)
                        ) {
                            Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(30.dp), tint = Color.Black)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "ACTIVAR RADARES",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.Black
                            )
                        }
                    } else {
                        Button(
                            onClick = onStop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(64.dp),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentRed)
                        ) {
                            Icon(Icons.Default.Stop, null, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("DETENER SERVICIO", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = onTogglePause,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, if (state.isPaused) AccentEmerald else AccentAmber)
                        ) {
                            Icon(
                                imageVector = if (state.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                contentDescription = null,
                                tint = if (state.isPaused) AccentEmerald else AccentAmber
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (state.isPaused) "REANUDAR AVISOS" else "PAUSAR AVISOS",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (state.isPaused) AccentEmerald else AccentAmber
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onTestAudio,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, AccentBlue)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("PROBAR VOZ Y TONOS", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AccentBlue)
                    }
                }
            }
        }

        // Active Radar / Section Card
        val approaching = state.approachingRadar
        val section = state.activeSection

        if (approaching != null) {
            val borderColor = if (approaching.isOverspeeding) AccentRed else AccentAmber
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (approaching.isOverspeeding) Color(0xFF3A1216) else SurfaceCard
                ),
                border = BorderStroke(2.dp, borderColor),
                shape = RoundedCornerShape(18.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = approaching.radar.type.labelEs.uppercase(Locale.getDefault()),
                            color = borderColor,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Text(
                            text = "A ${approaching.distanceMeters.roundToInt()} metros" +
                                (approaching.radar.roadName?.let { " · $it" } ?: ""),
                            color = TextPrimary,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold
                        )
                        if (state.isBeepingFixedRadar) {
                            Text(
                                text = "Tonos discontinuos activos hasta superar el radar",
                                color = AccentAmber,
                                fontSize = 13.sp
                            )
                        }
                    }
                    if (approaching.radar.speedLimitKmh > 0) {
                        SpeedLimitSign(limitKmh = approaching.radar.speedLimitKmh)
                    }
                }
            }
        }

        if (section != null) {
            val borderColor = if (section.isOverspeeding) AccentRed else AccentBlue
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = SurfaceCard),
                border = BorderStroke(2.dp, borderColor),
                shape = RoundedCornerShape(18.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "RADAR DE TRAMO ACTIVO",
                            color = borderColor,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Text(
                            text = "Media actual: ${section.averageSpeedKmh.roundToInt()} km/h",
                            color = if (section.isOverspeeding) AccentRed else TextPrimary,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold
                        )
                        val rem = section.remainingMeters?.let { "Restan ${it.roundToInt()} m" } ?: "Recorridos ${section.traveledMeters.roundToInt()} m"
                        Text(text = rem, color = TextSecondary, fontSize = 14.sp)
                    }
                    if (section.speedLimitKmh > 0) {
                        SpeedLimitSign(limitKmh = section.speedLimitKmh)
                    }
                }
            }
        }

        // Status footer card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Base local offline (ES + PT)",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                    Text(
                        text = "${stats.totalCount} radares cargados (${stats.spainCount} ES · ${stats.portugalCount} PT)",
                        color = TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    state.lastError?.let { err ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Aviso técnico: $err",
                            color = AccentRed,
                            fontSize = 13.sp
                        )
                    }
                    state.lastAnnouncement?.let { last ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Último aviso: \"$last\"",
                            color = AccentBlue,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeedLimitSign(limitKmh: Int) {
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(CircleShape)
            .background(AccentRed)
            .padding(7.dp)
            .clip(CircleShape)
            .background(Color.White),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "$limitKmh",
            color = Color.Black,
            fontSize = 24.sp,
            fontWeight = FontWeight.Black
        )
    }
}

@Composable
private fun PermissionBanner(
    text: String,
    buttonText: String,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF2D1F0B)),
        border = BorderStroke(1.dp, AccentAmber),
        shape = RoundedCornerShape(16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(Icons.Default.Warning, null, tint = AccentAmber, modifier = Modifier.size(28.dp))
            Text(text = text, color = TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Button(
                onClick = onClick,
                colors = ButtonDefaults.buttonColors(containerColor = AccentAmber, contentColor = Color.Black),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(buttonText, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun SettingsTab(
    settings: RadarSettings,
    isIgnoringBatteryOptimizations: Boolean,
    canDrawOverlays: Boolean,
    onUpdate: ((RadarSettings) -> RadarSettings) -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onTestAudio: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Quick audio test card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = SurfaceCard),
            shape = RoundedCornerShape(16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Prueba de audio y ducking", color = TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "Comprueba la voz offline y los tonos discontinuos con tu app de radio/música sonando.",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                }
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = onTestAudio,
                    modifier = Modifier.height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue)
                ) {
                    Icon(Icons.AutoMirrored.Filled.VolumeUp, null)
                    Spacer(Modifier.width(6.dp))
                    Text("Probar ahora", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
            }
        }

        SectionCard("Sistema y audio") {
            SettingToggleRow(
                title = "Modo prudente (umbral 90 % del límite)",
                subtitle = "Silencioso si vas por debajo del 90 % del límite. Monitoriza continuamente hasta superar el radar: avisa al llegar al 90 % y aumenta intensidad y frecuencia si lo superas.",
                checked = settings.prudentModeEnabled,
                onCheckedChange = { v -> onUpdate { it.copy(prudentModeEnabled = v) } }
            )
            SettingToggleRow(
                title = "Ventana flotante sobre otras apps",
                subtitle = if (canDrawOverlays) {
                    "Muestra señal, metros y velocidad media sobre Maps / Mi radio solo al acercarte a un radar."
                } else {
                    "Requiere permiso 'Mostrar sobre otras apps' para mostrarse encima del navegador o la radio."
                },
                checked = settings.overlayEnabled,
                onCheckedChange = { v -> onUpdate { it.copy(overlayEnabled = v) } }
            )
            if (settings.overlayEnabled && !canDrawOverlays) {
                OutlinedButton(
                    onClick = onRequestOverlayPermission,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, AccentAmber)
                ) {
                    Text("CONCEDER PERMISO DE VENTANA FLOTANTE", color = AccentAmber, fontWeight = FontWeight.Bold)
                }
            }
            SettingToggleRow(
                title = "Arranque automático al encender la radio",
                subtitle = "Inicia en segundo plano al arrancar o despertar del reposo ACC (BOOT / POWER_CONNECTED)",
                checked = settings.autoStartOnBoot,
                onCheckedChange = { v -> onUpdate { it.copy(autoStartOnBoot = v) } }
            )
            if (!isIgnoringBatteryOptimizations) {
                OutlinedButton(
                    onClick = onRequestBatteryExemption,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, AccentBlue)
                ) {
                    Text("EXCLUIR DE AHORRO DE BATERÍA (EVITAR CIERRE EN REPOSO)", color = AccentBlue, fontWeight = FontWeight.Bold)
                }
            }
            SettingToggleRow(
                title = "Avisos por voz (español offline)",
                subtitle = "Usa AudioFocus MAY_DUCK para bajar suavemente la música sin pausarla",
                checked = settings.voiceEnabled,
                onCheckedChange = { v -> onUpdate { it.copy(voiceEnabled = v) } }
            )
            SettingToggleRow(
                title = "Tonos discontinuos en fijos y cinturón/móvil",
                subtitle = "Suenan hasta superar el punto del radar fijo o cámara de cinturón/móvil (desactivados en radares de tramo)",
                checked = settings.fixedBeepsEnabled,
                onCheckedChange = { v -> onUpdate { it.copy(fixedBeepsEnabled = v) } }
            )
            StepperRow(
                title = "Velocidad de locución TTS",
                valueLabel = String.format(Locale.ROOT, "%.2fx", settings.ttsSpeechRate),
                onMinus = { onUpdate { it.copy(ttsSpeechRate = (it.ttsSpeechRate - 0.05f).coerceAtLeast(0.85f)) } },
                onPlus = { onUpdate { it.copy(ttsSpeechRate = (it.ttsSpeechRate + 0.05f).coerceAtMost(1.35f)) } }
            )
        }

        SectionCard("Tipos de radar activos") {
            SettingToggleRow("Radares fijos", "Cabinas fijas DGT, SCT, urbanos y Portugal", settings.alertFixed) { v ->
                onUpdate { it.copy(alertFixed = v) }
            }
            SettingToggleRow("Radares de tramo", "Inicio, fin y control de velocidad media", settings.alertSection) { v ->
                onUpdate { it.copy(alertSection = v) }
            }
            SettingToggleRow("Cámaras de cinturón y móvil", "Control de cinturón de seguridad y uso de teléfono móvil", settings.alertSeatbeltPhone) { v ->
                onUpdate { it.copy(alertSeatbeltPhone = v) }
            }
            SettingToggleRow("Radares de semáforo / foto-rojo", "Intersecciones con control de luz roja", settings.alertRedLight) { v ->
                onUpdate { it.copy(alertRedLight = v) }
            }
            SettingToggleRow("Zonas habituales de radar móvil", "Puntos de control móvil importados o abiertos", settings.alertMobileZone) { v ->
                onUpdate { it.copy(alertMobileZone = v) }
            }
        }

        SectionCard("Distancias de aviso y exceso de velocidad") {
            StepperRow(
                title = "Ciudad (≤ 60 km/h)",
                valueLabel = "${settings.cityAlertDistanceM} m",
                onMinus = { onUpdate { it.copy(cityAlertDistanceM = (it.cityAlertDistanceM - 50).coerceAtLeast(200)) } },
                onPlus = { onUpdate { it.copy(cityAlertDistanceM = (it.cityAlertDistanceM + 50).coerceAtMost(800)) } }
            )
            StepperRow(
                title = "Carretera (61–95 km/h)",
                valueLabel = "${settings.roadAlertDistanceM} m",
                onMinus = { onUpdate { it.copy(roadAlertDistanceM = (it.roadAlertDistanceM - 50).coerceAtLeast(350)) } },
                onPlus = { onUpdate { it.copy(roadAlertDistanceM = (it.roadAlertDistanceM + 50).coerceAtMost(1200)) } }
            )
            StepperRow(
                title = "Autovía (> 95 km/h)",
                valueLabel = "${settings.highwayAlertDistanceM} m",
                onMinus = { onUpdate { it.copy(highwayAlertDistanceM = (it.highwayAlertDistanceM - 100).coerceAtLeast(500)) } },
                onPlus = { onUpdate { it.copy(highwayAlertDistanceM = (it.highwayAlertDistanceM + 100).coerceAtMost(1600)) } }
            )
            StepperRow(
                title = "Margen aviso exceso de velocidad",
                valueLabel = "+${settings.overspeedMarginKmh} km/h",
                onMinus = { onUpdate { it.copy(overspeedMarginKmh = (it.overspeedMarginKmh - 5).coerceAtLeast(0)) } },
                onPlus = { onUpdate { it.copy(overspeedMarginKmh = (it.overspeedMarginKmh + 5).coerceAtMost(20)) } }
            )
        }
    }
}

@Composable
private fun DatabaseTab(
    stats: DatabaseStats,
    settings: RadarSettings,
    lastSyncEpochMs: String?,
    opState: DbOperationUiState,
    onUpdateSettings: ((RadarSettings) -> RadarSettings) -> Unit,
    onUpdateOnline: () -> Unit,
    onPickImportFile: (replacePrevious: Boolean) -> Unit,
    onClearUserImports: () -> Unit
) {
    var replaceUserImports by remember { mutableStateOf(false) }
    val intervalOptions = listOf(1, 3, 7, 14, 30)

    val formattedSync = remember(lastSyncEpochMs) {
        val ms = lastSyncEpochMs?.toLongOrNull() ?: return@remember "Base inicial precargada"
        SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(ms))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SectionCard("Resumen de base local SQLite") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                StatChip("Total", "${stats.totalCount}", AccentBlue, Modifier.weight(1f))
                StatChip("España", "${stats.spainCount}", AccentEmerald, Modifier.weight(1f))
                StatChip("Portugal", "${stats.portugalCount}", AccentAmber, Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                StatChip("Fijos", "${stats.fixedCount}", TextPrimary, Modifier.weight(1f))
                StatChip("Tramo", "${stats.sectionCount}", TextPrimary, Modifier.weight(1f))
                StatChip("Semáforo", "${stats.redLightCount}", TextPrimary, Modifier.weight(1f))
                StatChip("Cint./Móvil", "${stats.seatbeltPhoneCount}", TextPrimary, Modifier.weight(1f))
                StatChip("Móvil/USB", "${stats.mobileZoneCount}/${stats.userImportedCount}", TextPrimary, Modifier.weight(1f))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Última actualización: $formattedSync",
                color = TextSecondary,
                fontSize = 13.sp
            )
        }

        if (opState.isBusy || opState.statusMessage != null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (opState.isError) Color(0xFF3A1216) else SurfaceElevated
                ),
                shape = RoundedCornerShape(14.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (opState.isBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
                    }
                    Text(
                        text = opState.statusMessage ?: "",
                        color = if (opState.isError) AccentRed else TextPrimary,
                        fontSize = 14.sp
                    )
                }
            }
        }

        SectionCard("Actualización automática en segundo plano") {
            SettingToggleRow(
                title = "Actualizar base de datos automáticamente",
                subtitle = if (settings.autoUpdateEnabled) {
                    val net = if (settings.autoUpdateWifiOnly) "con Wi-Fi" else "en cuanto haya conexión"
                    "Activa · se actualiza sola cada ${settings.autoUpdateIntervalDays} días $net (sin cortar avisos)."
                } else {
                    "Desactivada · solo actualización manual."
                },
                checked = settings.autoUpdateEnabled,
                onCheckedChange = { v -> onUpdateSettings { it.copy(autoUpdateEnabled = v) } }
            )
            if (settings.autoUpdateEnabled) {
                StepperRow(
                    title = "Frecuencia automática",
                    valueLabel = if (settings.autoUpdateIntervalDays == 1) "Cada día" else "Cada ${settings.autoUpdateIntervalDays} d",
                    onMinus = {
                        val idx = intervalOptions.indexOf(settings.autoUpdateIntervalDays).let { if (it < 0) 2 else it }
                        val next = intervalOptions[(idx - 1).coerceAtLeast(0)]
                        onUpdateSettings { it.copy(autoUpdateIntervalDays = next) }
                    },
                    onPlus = {
                        val idx = intervalOptions.indexOf(settings.autoUpdateIntervalDays).let { if (it < 0) 2 else it }
                        val next = intervalOptions[(idx + 1).coerceAtMost(intervalOptions.lastIndex)]
                        onUpdateSettings { it.copy(autoUpdateIntervalDays = next) }
                    }
                )
                SettingToggleRow(
                    title = "Solo con Wi-Fi",
                    subtitle = "Desactívalo para actualizar también con datos móviles o punto de acceso del móvil",
                    checked = settings.autoUpdateWifiOnly,
                    onCheckedChange = { v -> onUpdateSettings { it.copy(autoUpdateWifiOnly = v) } }
                )
            }
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = onUpdateOnline,
                enabled = !opState.isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue)
            ) {
                Icon(Icons.Default.CloudDownload, null)
                Spacer(Modifier.width(8.dp))
                Text("FORZAR ACTUALIZACIÓN AHORA", fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }

        SectionCard("Importación manual desde USB / almacenamiento") {
            Text(
                "Compatible con archivos SpeedCam estándar (.txt: X,Y,TYPE,SPEED,DIRTYPE,DIRECTION) y .csv (incluyendo zonas de radar móvil).",
                color = TextSecondary,
                fontSize = 14.sp
            )
            SettingToggleRow(
                title = "Reemplazar importaciones manuales anteriores",
                subtitle = "No afecta a los radares base de DGT/SCT/OSM",
                checked = replaceUserImports,
                onCheckedChange = { replaceUserImports = it }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { onPickImportFile(replaceUserImports) },
                    enabled = !opState.isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentEmerald, contentColor = Color.Black)
                ) {
                    Icon(Icons.Default.FolderOpen, null)
                    Spacer(Modifier.width(8.dp))
                    Text("IMPORTAR .TXT / .CSV", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                if (stats.userImportedCount > 0) {
                    OutlinedButton(
                        onClick = onClearUserImports,
                        enabled = !opState.isBusy,
                        modifier = Modifier.height(54.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, AccentRed)
                    ) {
                        Icon(Icons.Default.DeleteOutline, null, tint = AccentRed)
                        Spacer(Modifier.width(4.dp))
                        Text("Limpiar USB", color = AccentRed)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatChip(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = SurfaceElevated,
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(value, color = color, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
            Text(label, color = TextSecondary, fontSize = 12.sp, maxLines = 1)
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, color = AccentBlue, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TextSecondary, fontSize = 13.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = AccentEmerald
            )
        )
    }
}

@Composable
private fun StepperRow(
    title: String,
    valueLabel: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(title, color = TextPrimary, fontSize = 16.sp, modifier = Modifier.weight(1f))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onMinus,
                modifier = Modifier.size(width = 52.dp, height = 44.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = SurfaceElevated)
            ) {
                Text("-", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
            }
            Text(
                text = valueLabel,
                color = AccentBlue,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.width(84.dp),
                maxLines = 1
            )
            Button(
                onClick = onPlus,
                modifier = Modifier.size(width = 52.dp, height = 44.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = SurfaceElevated)
            ) {
                Text("+", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
            }
        }
    }
}
