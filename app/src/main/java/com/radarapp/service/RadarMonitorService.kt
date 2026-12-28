package com.radarapp.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.radarapp.MainActivity
import com.radarapp.R
import com.radarapp.RadarApplication
import com.radarapp.data.model.RadarPoint
import com.radarapp.data.settings.RadarSettings
import com.radarapp.data.sync.RadarSyncScheduler
import com.radarapp.engine.AlertIntensity
import com.radarapp.engine.RadarDetectorEngine
import com.radarapp.location.HybridLocationProvider
import com.radarapp.ui.overlay.RadarOverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class RadarMonitorService : Service() {

    companion object {
        private const val CHANNEL_ID = "radar_monitor_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.radarapp.action.START"
        const val ACTION_STOP = "com.radarapp.action.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.radarapp.action.TOGGLE_PAUSE"

        fun start(context: Context) {
            val intent = Intent(context, RadarMonitorService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { err ->
                RadarRuntimeState.update { it.copy(lastError = "Error al iniciar servicio: ${err.message}") }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, RadarMonitorService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine = RadarDetectorEngine()
    private lateinit var locationProvider: HybridLocationProvider
    private lateinit var overlayManager: RadarOverlayManager
    private var monitorJob: Job? = null
    private var settingsJob: Job? = null

    @Volatile private var currentSettings = RadarSettings()
    @Volatile private var isPaused = false
    private val sectionEndCache = HashMap<String, RadarPoint?>()
    private var lastNotificationUpdateMs = 0L

    override fun onCreate() {
        super.onCreate()
        locationProvider = HybridLocationProvider(this)
        overlayManager = RadarOverlayManager(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMonitoring()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                isPaused = !isPaused
                if (isPaused) {
                    (application as RadarApplication).audioManager.stopFixedRadarBeeps()
                    overlayManager.hide()
                }
                RadarRuntimeState.update { it.copy(isPaused = isPaused) }
                updateNotification(force = true)
                return START_STICKY
            }
        }

        if (!hasLocationPermission()) {
            // Always satisfy startForeground contract before stopping if started via startForegroundService
            runCatching { startForegroundCompat() }
            RadarRuntimeState.update { it.copy(isRunning = false, lastError = "Falta permiso de ubicación GPS") }
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat()
        startMonitoring()
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification(RadarRuntimeState.state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val startedTyped = runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
                true
            }.getOrDefault(false)
            if (!startedTyped) {
                runCatching { startForeground(NOTIFICATION_ID, notification) }
            }
        } else {
            runCatching { startForeground(NOTIFICATION_ID, notification) }
        }
    }

    private fun startMonitoring() {
        if (monitorJob?.isActive == true) return

        val app = application as RadarApplication
        RadarRuntimeState.update { it.copy(isRunning = true, isPaused = isPaused) }

        settingsJob?.cancel()
        settingsJob = serviceScope.launch {
            app.settingsRepository.settingsFlow.collectLatest { settings ->
                currentSettings = settings
                if (!settings.fixedBeepsEnabled) {
                    app.audioManager.stopFixedRadarBeeps()
                }
                if (!settings.overlayEnabled) {
                    overlayManager.hide()
                }
            }
        }

        monitorJob = serviceScope.launch {
            try {
                app.radarRepository.ensureSeedLoaded()
                runCatching { RadarSyncScheduler.configureAndCheckIfDue(app) }
                RadarRuntimeState.update { it.copy(lastError = null) }

                locationProvider.locationUpdates(intervalMs = 1000L).collect { fix ->
                if (isPaused) {
                    RadarRuntimeState.update {
                        it.copy(
                            isRunning = true,
                            isPaused = true,
                            gpsLocked = true,
                            gpsProvider = fix.providerName,
                            gpsAccuracyMeters = fix.accuracyMeters,
                            speedKmh = fix.speedKmh.roundToInt(),
                            bearingDeg = if (fix.hasBearing) fix.bearingDeg else null,
                            approachingRadar = null,
                            isBeepingFixedRadar = false
                        )
                    }
                    updateNotification()
                    return@collect
                }

                val settings = currentSettings
                val queryRadiusM = (engine.alertDistanceForSpeed(fix.speedKmh, settings) + 350).toDouble()
                val nearby = app.radarRepository.queryNearby(fix.lat, fix.lon, queryRadiusM)

                // Pre-cache section end points for any nearby SECTION_START
                for (r in nearby) {
                    val pairId = r.sectionPairId
                    if (pairId != null && !sectionEndCache.containsKey(pairId)) {
                        sectionEndCache[pairId] = app.radarRepository.getSectionEnd(pairId)
                    }
                }

                val output = engine.evaluate(
                    fix = fix,
                    nearbyRadars = nearby,
                    settings = settings,
                    sectionEndLookup = { pairId -> sectionEndCache[pairId] }
                )

                // Voice announcements (offline Spanish TTS with AudioFocus MAY_DUCK)
                if (settings.voiceEnabled) {
                    for (ann in output.announcements) {
                        app.audioManager.speak(
                            text = ann.text,
                            speechRate = settings.ttsSpeechRate,
                            urgent = ann.isUrgent
                        )
                    }
                }

                // Discontinuous beeps for FIXED and SEATBELT_PHONE radars (2-level intensity in prudent mode)
                val fixedTarget = output.activeFixedBeepTarget
                val shouldBeep = settings.fixedBeepsEnabled && fixedTarget != null &&
                    fixedTarget.alertIntensity != AlertIntensity.NONE
                if (settings.fixedBeepsEnabled && fixedTarget != null &&
                    fixedTarget.alertIntensity != AlertIntensity.NONE
                ) {
                    app.audioManager.updateFixedRadarBeeps(
                        intensity = fixedTarget.alertIntensity,
                        distanceMeters = fixedTarget.distanceMeters
                    )
                } else {
                    app.audioManager.stopFixedRadarBeeps()
                }

                // Floating visual overlay over Maps / Mi radio (only when approaching radar or inside section)
                overlayManager.update(
                    enabled = settings.overlayEnabled,
                    approaching = output.primaryApproaching,
                    activeSection = output.activeSection
                )

                RadarRuntimeState.update { prev ->
                    prev.copy(
                        isRunning = true,
                        isPaused = false,
                        gpsLocked = true,
                        gpsProvider = fix.providerName,
                        gpsAccuracyMeters = fix.accuracyMeters,
                        speedKmh = fix.speedKmh.roundToInt(),
                        bearingDeg = if (fix.hasBearing) fix.bearingDeg else null,
                        approachingRadar = output.primaryApproaching,
                        isBeepingFixedRadar = shouldBeep,
                        activeSection = output.activeSection,
                        lastAnnouncement = output.announcements.lastOrNull()?.text ?: prev.lastAnnouncement
                    )
                }
                    updateNotification()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                RadarRuntimeState.update {
                    it.copy(lastError = "Error en monitor GPS: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    private fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
        settingsJob?.cancel()
        settingsJob = null
        engine.reset()
        (application as RadarApplication).audioManager.stopFixedRadarBeeps()
        if (::overlayManager.isInitialized) {
            overlayManager.hide()
        }
        RadarRuntimeState.resetStopped()
    }

    private fun updateNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotificationUpdateMs < 2000L) return
        lastNotificationUpdateMs = now
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(RadarRuntimeState.state.value))
    }

    private fun buildNotification(state: RadarMonitorState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pauseIntent = Intent(this, RadarMonitorService::class.java).setAction(ACTION_TOGGLE_PAUSE)
        val pausePending = PendingIntent.getService(
            this,
            1,
            pauseIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, RadarMonitorService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = when {
            state.isPaused -> "RadarApp en pausa"
            state.approachingRadar != null -> {
                val r = state.approachingRadar
                val lim = if (r.radar.speedLimitKmh > 0) " (${r.radar.speedLimitKmh} km/h)" else ""
                "${r.radar.type.labelEs} a ${r.distanceMeters.roundToInt()} m$lim"
            }
            state.activeSection != null -> {
                val s = state.activeSection
                "Tramo activo · Media ${s.averageSpeedKmh.roundToInt()} km/h"
            }
            state.gpsLocked -> "RadarApp activo · ${state.speedKmh} km/h"
            else -> "RadarApp activo · Buscando GPS..."
        }

        val subtitle = when {
            state.isPaused -> "Avisos silenciados temporalmente"
            state.gpsLocked -> "ES/PT offline · ${state.gpsProvider}"
            else -> "Esperando señal de satélites GPS"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_radar)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(openPending)
            .addAction(0, if (state.isPaused) "Reanudar" else "Pausar", pausePending)
            .addAction(0, "Detener", stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Detección de radares en segundo plano",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notificación persistente discreta mientras RadarApp monitoriza el GPS"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    override fun onDestroy() {
        stopMonitoring()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
