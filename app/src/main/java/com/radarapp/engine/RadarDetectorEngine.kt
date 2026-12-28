package com.radarapp.engine

import com.radarapp.data.model.DirectionType
import com.radarapp.data.model.RadarPoint
import com.radarapp.data.model.RadarType
import com.radarapp.data.settings.RadarSettings
import com.radarapp.location.GpsFix
import kotlin.math.roundToInt

data class ApproachingRadar(
    val radar: RadarPoint,
    val distanceMeters: Double,
    val isOverspeeding: Boolean
)

data class ActiveSectionInfo(
    val pairId: String,
    val speedLimitKmh: Int,
    val averageSpeedKmh: Float,
    val traveledMeters: Double,
    val remainingMeters: Double?,
    val roadName: String?,
    val isOverspeeding: Boolean
)

data class VoiceAnnouncement(
    val text: String,
    val isUrgent: Boolean = false
)

data class DetectionOutput(
    val primaryApproaching: ApproachingRadar?,
    /** Non-null when approaching a FIXED or SEATBELT_PHONE radar until passed (never for section radars). */
    val activeFixedBeepTarget: ApproachingRadar?,
    val activeSection: ActiveSectionInfo?,
    val announcements: List<VoiceAnnouncement>
)

/**
 * Pure Kotlin radar detection engine (fully unit-testable without Android dependencies).
 *
 * Features:
 * - Directional bearing filter (avoids opposite carriageway and parallel streets)
 * - Speed-adaptive warning distances
 * - Hysteresis & cooldown per radar to avoid duplicate announcements
 * - Discontinuous beep tracking ONLY for FIXED radars until the radar point is passed
 * - Section radar (tramo) average speed tracking from SECTION_START to SECTION_END
 */
class RadarDetectorEngine {

    private data class RadarTrack(
        val radarId: String,
        var alertedPre: Boolean = false,
        var alertedFinal: Boolean = false,
        var lastOverspeedAlertMs: Long = 0L,
        var minDistanceM: Double = Double.MAX_VALUE,
        var passedAtMs: Long = 0L,
        var lastSeenMs: Long = 0L
    )

    private data class SectionSession(
        val pairId: String,
        val speedLimitKmh: Int,
        val roadName: String?,
        val startTimeMs: Long,
        val endPoint: RadarPoint?,
        var traveledMeters: Double = 0.0,
        var lastLat: Double,
        var lastLon: Double,
        var lastUpdateMs: Long,
        var lastOverspeedAlertMs: Long = 0L
    )

    private val tracks = HashMap<String, RadarTrack>()
    private var activeSection: SectionSession? = null

    companion object {
        private const val COOLDOWN_MS = 60_000L
        private const val TRACK_STALE_MS = 120_000L
        private const val OVERSPEED_REPEAT_MS = 12_000L
        private const val MAX_HEADING_TO_RADAR_DEG = 42f
        private const val MAX_RADAR_DIRECTION_DIFF_DEG = 52f
        private const val SECTION_MAX_DURATION_MS = 20 * 60_000L
        private const val SECTION_MAX_DISTANCE_M = 25_000.0
    }

    fun reset() {
        tracks.clear()
        activeSection = null
    }

    fun evaluate(
        fix: GpsFix,
        nearbyRadars: List<RadarPoint>,
        settings: RadarSettings,
        sectionEndLookup: (String) -> RadarPoint?
    ): DetectionOutput {
        val nowMs = fix.timestampMs
        val announcements = mutableListOf<VoiceAnnouncement>()

        // Prune stale tracks
        tracks.entries.removeAll { (_, tr) -> nowMs - tr.lastSeenMs > TRACK_STALE_MS }

        // 1. Update active section radar (tramo) if any
        val sectionInfo = updateActiveSection(fix, settings, announcements)

        val alertThresholdM = alertDistanceForSpeed(fix.speedKmh, settings).toDouble()
        val approachingCandidates = mutableListOf<ApproachingRadar>()

        for (radar in nearbyRadars) {
            if (!isTypeEnabled(radar.type, settings)) continue
            if (radar.type == RadarType.SECTION_END) {
                // Handled by active section session
                continue
            }

            val distM = GeoMath.distanceMeters(fix.lat, fix.lon, radar.lat, radar.lon)
            if (distM > alertThresholdM + 150.0) continue

            val track = tracks[radar.externalId]
            if (track != null && track.passedAtMs > 0L && nowMs - track.passedAtMs < COOLDOWN_MS) {
                continue
            }

            // Check if vehicle has passed a radar that was already being tracked
            if (track != null && hasPassedRadar(fix, radar, distM, track)) {
                track.passedAtMs = nowMs
                track.lastSeenMs = nowMs

                // If we just crossed a SECTION_START, start section session
                if (radar.type == RadarType.SECTION_START && activeSection?.pairId != (radar.sectionPairId ?: radar.externalId)) {
                    startSectionSession(fix, radar, sectionEndLookup)
                }
                continue
            }

            if (!isAheadAndAligned(fix, radar, distM)) {
                continue
            }

            if (distM > alertThresholdM) continue

            val activeTrack = tracks.getOrPut(radar.externalId) { RadarTrack(radar.externalId) }
            activeTrack.lastSeenMs = nowMs
            if (distM < activeTrack.minDistanceM) activeTrack.minDistanceM = distM

            // Start section tracking right as we enter within 55m of SECTION_START
            if (radar.type == RadarType.SECTION_START && distM <= 55.0) {
                val pairKey = radar.sectionPairId ?: radar.externalId
                if (activeSection?.pairId != pairKey) {
                    startSectionSession(fix, radar, sectionEndLookup)
                }
            }

            val isOverspeed = radar.speedLimitKmh > 0 &&
                fix.speedKmh > (radar.speedLimitKmh + settings.overspeedMarginKmh)

            // Voice announcements
            if (!activeTrack.alertedPre) {
                activeTrack.alertedPre = true
                announcements.add(
                    VoiceAnnouncement(
                        text = buildApproachPhrase(radar, distM),
                        isUrgent = isOverspeed
                    )
                )
                if (isOverspeed) {
                    activeTrack.lastOverspeedAlertMs = nowMs
                }
            } else if (isOverspeed && nowMs - activeTrack.lastOverspeedAlertMs >= OVERSPEED_REPEAT_MS) {
                activeTrack.lastOverspeedAlertMs = nowMs
                announcements.add(
                    VoiceAnnouncement(
                        text = buildOverspeedPhrase(radar.speedLimitKmh),
                        isUrgent = true
                    )
                )
            }

            approachingCandidates.add(
                ApproachingRadar(
                    radar = radar,
                    distanceMeters = distM,
                    isOverspeeding = isOverspeed
                )
            )
        }

        val sorted = approachingCandidates.sortedBy { it.distanceMeters }
        val primary = sorted.firstOrNull()
        // Discontinuous beeps for FIXED and SEATBELT_PHONE radars until passed (never for section radars)
        val fixedBeepTarget = sorted.firstOrNull {
            it.radar.type == RadarType.FIXED || it.radar.type == RadarType.SEATBELT_PHONE
        }

        return DetectionOutput(
            primaryApproaching = primary,
            activeFixedBeepTarget = fixedBeepTarget,
            activeSection = sectionInfo,
            announcements = announcements
        )
    }

    private fun startSectionSession(
        fix: GpsFix,
        startRadar: RadarPoint,
        sectionEndLookup: (String) -> RadarPoint?
    ) {
        val pairId = startRadar.sectionPairId ?: startRadar.externalId
        val endPoint = startRadar.sectionPairId?.let { sectionEndLookup(it) }
        activeSection = SectionSession(
            pairId = pairId,
            speedLimitKmh = startRadar.speedLimitKmh,
            roadName = startRadar.roadName,
            startTimeMs = fix.timestampMs,
            endPoint = endPoint,
            traveledMeters = 0.0,
            lastLat = fix.lat,
            lastLon = fix.lon,
            lastUpdateMs = fix.timestampMs
        )
    }

    private fun updateActiveSection(
        fix: GpsFix,
        settings: RadarSettings,
        announcements: MutableList<VoiceAnnouncement>
    ): ActiveSectionInfo? {
        val session = activeSection ?: return null
        val elapsedMs = fix.timestampMs - session.startTimeMs
        if (elapsedMs > SECTION_MAX_DURATION_MS || session.traveledMeters > SECTION_MAX_DISTANCE_M) {
            activeSection = null
            return null
        }

        val stepM = GeoMath.distanceMeters(session.lastLat, session.lastLon, fix.lat, fix.lon)
        val dtSec = ((fix.timestampMs - session.lastUpdateMs).coerceAtLeast(1_000L)) / 1000.0
        val maxPlausibleStepM = maxOf(500.0, dtSec * 85.0) // up to ~306 km/h across tunnel/GPS gaps
        if (stepM in 0.5..maxPlausibleStepM) {
            session.traveledMeters += stepM
            session.lastLat = fix.lat
            session.lastLon = fix.lon
            session.lastUpdateMs = fix.timestampMs
        }

        val remainingM = session.endPoint?.let { end ->
            GeoMath.distanceMeters(fix.lat, fix.lon, end.lat, end.lon)
        }

        // Check if we reached SECTION_END
        if (session.endPoint != null && remainingM != null && remainingM <= 75.0 && session.traveledMeters >= 150.0) {
            activeSection = null
            announcements.add(VoiceAnnouncement("Fin de radar de tramo"))
            return null
        }

        val avgSpeedKmh = if (elapsedMs >= 3_000L && session.traveledMeters >= 30.0) {
            ((session.traveledMeters / 1000.0) / (elapsedMs / 3_600_000.0)).toFloat().coerceIn(0f, 260f)
        } else {
            fix.speedKmh
        }

        val isOver = session.speedLimitKmh > 0 &&
            avgSpeedKmh > (session.speedLimitKmh + settings.overspeedMarginKmh)

        if (isOver && elapsedMs >= 8_000L && fix.timestampMs - session.lastOverspeedAlertMs >= OVERSPEED_REPEAT_MS) {
            session.lastOverspeedAlertMs = fix.timestampMs
            announcements.add(
                VoiceAnnouncement(
                    text = "Atención, velocidad media superior a ${session.speedLimitKmh}",
                    isUrgent = true
                )
            )
        }

        return ActiveSectionInfo(
            pairId = session.pairId,
            speedLimitKmh = session.speedLimitKmh,
            averageSpeedKmh = avgSpeedKmh,
            traveledMeters = session.traveledMeters,
            remainingMeters = remainingM,
            roadName = session.roadName,
            isOverspeeding = isOver
        )
    }

    private fun hasPassedRadar(
        fix: GpsFix,
        radar: RadarPoint,
        distM: Double,
        track: RadarTrack
    ): Boolean {
        if (fix.hasBearing && fix.speedKmh >= 5f) {
            val along = GeoMath.alongTrackDistanceMeters(
                fix.lat, fix.lon, fix.bearingDeg, radar.lat, radar.lon
            )
            // Radar is now behind the vehicle
            if (along < -12.0 && track.minDistanceM < 120.0) return true
        }
        // Fallback: got very close and now clearly moving away
        if (track.minDistanceM < 60.0 && distM > track.minDistanceM + 25.0) {
            return true
        }
        return false
    }

    private fun isAheadAndAligned(fix: GpsFix, radar: RadarPoint, distM: Double): Boolean {
        // When stationary or very slow without reliable bearing, only accept immediate vicinity
        if (!fix.hasBearing || fix.speedKmh < 5f) {
            return distM <= 120.0
        }

        val bearingToRadar = GeoMath.bearingDegrees(fix.lat, fix.lon, radar.lat, radar.lon)
        val approachAngle = GeoMath.angleDiffDegrees(fix.bearingDeg, bearingToRadar)

        // Must be in front of the car
        val maxApproachAngle = if (distM < 80.0) 75f else MAX_HEADING_TO_RADAR_DEG
        if (approachAngle > maxApproachAngle) return false

        // Reject parallel streets using perpendicular cross-track corridor
        val crossTrackM = GeoMath.crossTrackDistanceMeters(
            fix.lat, fix.lon, fix.bearingDeg, radar.lat, radar.lon
        )
        val allowedCorridorM = when {
            distM < 250.0 -> 42.0
            distM < 550.0 -> 65.0
            else -> 95.0
        }
        if (crossTrackM > allowedCorridorM) return false

        // Check radar enforcement direction (reject opposite carriageway)
        val radarBearing = radar.bearingDeg
        if (radarBearing != null) {
            when (radar.directionType) {
                DirectionType.ONE_WAY -> {
                    if (GeoMath.angleDiffDegrees(fix.bearingDeg, radarBearing) > MAX_RADAR_DIRECTION_DIFF_DEG) {
                        return false
                    }
                }
                DirectionType.BI_DIRECTIONAL -> {
                    val diff1 = GeoMath.angleDiffDegrees(fix.bearingDeg, radarBearing)
                    val diff2 = GeoMath.angleDiffDegrees(fix.bearingDeg, (radarBearing + 180f) % 360f)
                    if (diff1 > MAX_RADAR_DIRECTION_DIFF_DEG && diff2 > MAX_RADAR_DIRECTION_DIFF_DEG) {
                        return false
                    }
                }
                DirectionType.ALL -> Unit
            }
        }
        return true
    }

    fun alertDistanceForSpeed(speedKmh: Float, settings: RadarSettings): Int = when {
        speedKmh <= 60f -> settings.cityAlertDistanceM
        speedKmh <= 95f -> settings.roadAlertDistanceM
        else -> settings.highwayAlertDistanceM
    }

    private fun isTypeEnabled(type: RadarType, settings: RadarSettings): Boolean = when (type) {
        RadarType.FIXED -> settings.alertFixed
        RadarType.SECTION_START, RadarType.SECTION_END -> settings.alertSection
        RadarType.RED_LIGHT -> settings.alertRedLight
        RadarType.MOBILE_ZONE -> settings.alertMobileZone
        RadarType.SEATBELT_PHONE -> settings.alertSeatbeltPhone
    }

    fun buildApproachPhrase(radar: RadarPoint, distanceMeters: Double): String {
        val roundedDist = roundDistanceForSpeech(distanceMeters)
        val limitSuffix = if (radar.speedLimitKmh > 0) ", límite ${radar.speedLimitKmh}" else ""
        return when (radar.type) {
            RadarType.FIXED -> "Radar fijo a $roundedDist metros$limitSuffix"
            RadarType.SECTION_START -> "Inicio de radar de tramo$limitSuffix"
            RadarType.SECTION_END -> "Fin de radar de tramo"
            RadarType.RED_LIGHT -> "Radar de semáforo a $roundedDist metros$limitSuffix"
            RadarType.MOBILE_ZONE -> "Posible radar móvil a $roundedDist metros$limitSuffix"
            RadarType.SEATBELT_PHONE -> "Cámara de cinturón y móvil a $roundedDist metros$limitSuffix"
        }
    }

    private fun buildOverspeedPhrase(limitKmh: Int): String =
        "Atención, exceso de velocidad, límite $limitKmh"

    private fun roundDistanceForSpeech(distM: Double): Int {
        return when {
            distM < 150.0 -> ((distM / 25.0).roundToInt() * 25).coerceAtLeast(50)
            distM < 500.0 -> (distM / 50.0).roundToInt() * 50
            else -> (distM / 100.0).roundToInt() * 100
        }
    }
}
