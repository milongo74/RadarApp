package com.radarapp.service

import com.radarapp.engine.ActiveSectionInfo
import com.radarapp.engine.ApproachingRadar
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class RadarMonitorState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val gpsLocked: Boolean = false,
    val gpsProvider: String = "Sin señal",
    val gpsAccuracyMeters: Float? = null,
    val speedKmh: Int = 0,
    val bearingDeg: Float? = null,
    val approachingRadar: ApproachingRadar? = null,
    val isBeepingFixedRadar: Boolean = false,
    val activeSection: ActiveSectionInfo? = null,
    val lastAnnouncement: String? = null,
    val lastError: String? = null
)

object RadarRuntimeState {
    private val _state = MutableStateFlow(RadarMonitorState())
    val state: StateFlow<RadarMonitorState> = _state.asStateFlow()

    fun update(transform: (RadarMonitorState) -> RadarMonitorState) {
        _state.update(transform)
    }

    fun resetStopped() {
        _state.value = RadarMonitorState(isRunning = false)
    }
}
