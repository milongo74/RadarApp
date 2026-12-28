package com.radarapp.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.radarapp.RadarApplication
import com.radarapp.data.local.DatabaseStats
import com.radarapp.data.settings.RadarSettings
import com.radarapp.data.sync.RadarSyncScheduler
import com.radarapp.service.RadarMonitorService
import com.radarapp.service.RadarMonitorState
import com.radarapp.service.RadarRuntimeState
import com.radarapp.ui.overlay.RadarOverlayManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class DbOperationUiState(
    val isBusy: Boolean = false,
    val statusMessage: String? = null,
    val isError: Boolean = false
)

class RadarViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as RadarApplication
    private val previewOverlay = RadarOverlayManager(application)

    val monitorState: StateFlow<RadarMonitorState> = RadarRuntimeState.state

    val settings: StateFlow<RadarSettings> = app.settingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, RadarSettings())

    val dbStats: StateFlow<DatabaseStats> = app.radarRepository.observeStats()
        .stateIn(viewModelScope, SharingStarted.Eagerly, DatabaseStats())

    val lastSyncEpochMs: StateFlow<String?> = app.radarRepository.observeLastSyncEpochMs()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _dbOpState = MutableStateFlow(DbOperationUiState())
    val dbOpState: StateFlow<DbOperationUiState> = _dbOpState.asStateFlow()

    fun startService() {
        RadarMonitorService.start(app)
    }

    fun stopService() {
        RadarMonitorService.stop(app)
    }

    fun togglePause() {
        val intent = android.content.Intent(app, RadarMonitorService::class.java)
            .setAction(RadarMonitorService.ACTION_TOGGLE_PAUSE)
        app.startService(intent)
    }

    fun updateSettings(transform: (RadarSettings) -> RadarSettings) {
        viewModelScope.launch {
            app.settingsRepository.update(transform)
            runCatching { RadarSyncScheduler.configureAndCheckIfDue(app) }
        }
    }

    fun testAudio() {
        val s = settings.value
        app.audioManager.playTestAlert(
            speechRate = s.ttsSpeechRate,
            includeBeeps = s.fixedBeepsEnabled
        )
        if (s.overlayEnabled && previewOverlay.canDrawOverlays()) {
            previewOverlay.showTestPreview()
        }
    }

    fun updateDatabaseOnline() {
        if (_dbOpState.value.isBusy) return
        viewModelScope.launch {
            _dbOpState.value = DbOperationUiState(isBusy = true, statusMessage = "Conectando con fuentes abiertas...")
            val result = app.radarRepository.updateFromOnlineSources { msg ->
                _dbOpState.value = DbOperationUiState(isBusy = true, statusMessage = msg)
            }
            result.fold(
                onSuccess = { count ->
                    _dbOpState.value = DbOperationUiState(
                        isBusy = false,
                        statusMessage = "Actualización completada: $count radares activos (ES/PT).",
                        isError = false
                    )
                },
                onFailure = { err ->
                    _dbOpState.value = DbOperationUiState(
                        isBusy = false,
                        statusMessage = "Error al actualizar: ${err.message ?: "sin conexión"}",
                        isError = true
                    )
                }
            )
        }
    }

    fun importLocalFile(uri: Uri, replacePreviousUserImports: Boolean) {
        if (_dbOpState.value.isBusy) return
        viewModelScope.launch {
            _dbOpState.value = DbOperationUiState(isBusy = true, statusMessage = "Importando archivo local...")
            val result = app.radarRepository.importFromUri(uri, replacePreviousUserImports)
            result.fold(
                onSuccess = { count ->
                    _dbOpState.value = DbOperationUiState(
                        isBusy = false,
                        statusMessage = "Importados $count radares desde archivo local.",
                        isError = false
                    )
                },
                onFailure = { err ->
                    _dbOpState.value = DbOperationUiState(
                        isBusy = false,
                        statusMessage = "Error de importación: ${err.message ?: "formato no válido"}",
                        isError = true
                    )
                }
            )
        }
    }

    fun clearUserImports() {
        if (_dbOpState.value.isBusy) return
        viewModelScope.launch {
            app.radarRepository.clearUserImports()
            _dbOpState.value = DbOperationUiState(
                isBusy = false,
                statusMessage = "Radares importados manualmente eliminados.",
                isError = false
            )
        }
    }
}
