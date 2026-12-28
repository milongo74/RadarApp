package com.radarapp.engine

import com.radarapp.data.model.DirectionType
import com.radarapp.data.model.RadarPoint
import com.radarapp.data.model.RadarType
import com.radarapp.data.settings.RadarSettings
import com.radarapp.location.GpsFix
import kotlin.math.roundToInt

/**
 * Sound alert intensity level for approaching radars:
 * - NONE: clearly below limit (< 90% of speed limit in prudent mode) -> silent, still continuously monitored
 * - CAUTION: within 10% of limit (>= 90% and <= 100%) or speed-independent camera (SEATBELT_PHONE / unknown limit)
 * - OVERSPEED: exceeding speed limit -> higher intensity & faster beep cadence
 */
enum class AlertIntensity {
    NONE,
    CAUTION,
    OVERSPEED
}

data class ApproachingRadar(
    val radar: RadarPoint,
    val distanceMeters: Double,
    val isOverspeeding: Boolean,
    val alertIntensity: AlertIntensity = AlertIntensity.CAUTION
)

data class ActiveSectionInfo(
    val pairId: String,
    val speedLimitKmh: Int,
    val averageSpeedKmh: Float,
    val traveledMeters: Double,
    val remainingMeters: Double?,
    val roadName: String?,
    val isOverspeeding: Boolean,
    val alertIntensity: AlertIntensity = AlertIntensity.NONE
)

data class VoiceAnnouncement(
    val text: String,
    val isUrgent: Boolean = false
)

data class DetectionOutput(
    val primaryApproaching: ApproachingRadar?,
    /**
     * Non-null when a FIXED or SEATBELT_PHONE radar should emit discontinuous beeps right now
     * (never for section radars; in prudent mode only when alertIntensity != NONE).
     */
    val activeFixedBeepTarget: ApproachingRadar?,
    val activeSection: ActiveSectionInfo?,
    val announcements: List<VoiceAnnouncement>
)

/**
 * Pure Kotlin radar detection engine (fully unit-testable without Android dependencies).
 *
 * Prudent mode (default ON):
 * - Continuously tracks every approaching radar on every GPS tick until passed.
 * - For speed radars with a known limit L:
 *   - Clearly below limit (speed < 0.90 * L): silent (no voice, no beeps), still shown visually & monitored.
 *   - Within 10% of limit (0.90 * L <= speed <= L): triggers voice (at current distance if not yet spoken)
 *     and CAUTION discontinuous beeps (moderate cadence & volume) on FIXED radars.
 *   - Exceeding limit (speed > L): escalates to OVERSPEED (higher volume/pitch & faster cadence) + overspeed voice.
 *   - Slowing back down clearly below 87% of limit (hysteresis) silences beeps while keeping continuous monitoring.
 * - For SEATBELT_PHONE cameras (speed-independent) or unknown speed limit (L == 0): alerts at CAUTION level.
 */
class RadarDetectorEngine {

    private data class RadarTrack(
        val radarId: String,
        var alertedVoice: Boolean = false,
        var lastOverspeedAlertMs: Long = 0L,
        var lastBeepIntensity: AlertIntensity = AlertIntensity.NONE,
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
        var alertedCaution: Boolean = false,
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
        private const val PRUDENT_ENTER_RATIO = 0.90f
        private const val PRUDENT_EXIT_RATIO = 0.87f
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
            if (radar.type == RadarType.SECTION_END) continue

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
                track.lastBeepIntensity = AlertIntensity.NONE

                if (radar.type == RadarType.SECTION_START &&
                    activeSection?.pairId != (radar.sectionPairId ?: radar.externalId)
                ) {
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

            val intensity = computeAlertIntensity(
                radar = radar,
                speedKmh = fix.speedKmh,
                settings = settings,
                previousIntensity = activeTrack.lastBeepIntensity
            )
            activeTrack.lastBeepIntensity = intensity
            val isOverspeed = intensity == AlertIntensity.OVERSPEED

            // Continuous voice monitoring: in prudent mode stays silent while intensity == NONE,
            // and immediately triggers voice if speed rises into CAUTION or OVERSPEED at ANY point before passing!
            if (intensity != AlertIntensity.NONE) {
                if (!activeTrack.alertedVoice) {
                    activeTrack.alertedVoice = true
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
            }

            approachingCandidates.add(
                ApproachingRadar(
                    radar = radar,
                    distanceMeters = distM,
                    isOverspeeding = isOverspeed,
                    alertIntensity = intensity
                )
            )
        }

        val sorted = approachingCandidates.sortedBy { it.distanceMeters }
        val primary = sorted.firstOrNull()

        // Discontinuous beeps ONLY for FIXED and SEATBELT_PHONE radars, and ONLY when alertIntensity != NONE
        // (never for section radars; silent when clearly below 90% in prudent mode)
        val fixedBeepTarget = sorted.firstOrNull {
            (it.radar.type == RadarType.FIXED || it.radar.type == RadarType.SEATBELT_PHONE) &&
                it.alertIntensity != AlertIntensity.NONE
        }

        return DetectionOutput(
            primaryApproaching = primary,
            activeFixedBeepTarget = fixedBeepTarget,
            activeSection = sectionInfo,
            announcements = announcements
        )
    }

    fun computeAlertIntensity(
        radar: RadarPoint,
        speedKmh: Float,
        settings: RadarSettings,
        previousIntensity: AlertIntensity
    ): AlertIntensity {
        // Seatbelt/phone cameras don't depend on speed -> always alert at CAUTION
        if (radar.type == RadarType.SEATBELT_PHONE) {
            return AlertIntensity.CAUTION
        }

        val limit = radar.speedLimitKmh
        // Unknown speed limit -> alert prudently at CAUTION so radar isn't missed
        if (limit <= 0) {
            return AlertIntensity.CAUTION
        }

        if (settings.prudentModeEnabled) {
            // Exceeding speed limit -> OVERSPEED (stronger & faster beeps)
            if (speedKmh > limit.toFloat()) {
                return AlertIntensity.OVERSPEED
            }
            // Hysteresis around 90% threshold (enter at >= 90%, stay active down to 87%)
            val enterThreshold = limit * PRUDENT_ENTER_RATIO
            val exitThreshold = limit * PRUDENT_EXIT_RATIO
            return when {
                speedKmh >= enterThreshold -> AlertIntensity.CAUTION
                previousIntensity != AlertIntensity.NONE && speedKmh >= exitThreshold -> AlertIntensity.CAUTION
                else -> AlertIntensity.NONE
            }
        } else {
            // Classic always-alert mode
            return if (speedKmh > (limit + settings.overspeedMarginKmh)) {
                AlertIntensity.OVERSPEED
            } else {
                AlertIntensity.CAUTION
            }
        }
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
        val maxPlausibleStepM = maxOf(500.0, dtSec * 85.0)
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
            val shouldAnnounceEnd = !settings.prudentModeEnabled || session.alertedCaution || session.lastOverspeedAlertMs > 0L
            activeSection = null
            if (shouldAnnounceEnd) {
                announcements.add(VoiceAnnouncement("Fin de radar de tramo"))
            }
            return null
        }

        val avgSpeedKmh = if (elapsedMs >= 3_000L && session.traveledMeters >= 30.0) {
            ((session.traveledMeters / 1000.0) / (elapsedMs / 3_600_000.0)).toFloat().coerceIn(0f, 260f)
        } else {
            fix.speedKmh
        }

        val limit = session.speedLimitKmh
        val intensity = when {
            limit <= 0 -> AlertIntensity.NONE
            settings.prudentModeEnabled -> when {
                avgSpeedKmh > limit.toFloat() -> AlertIntensity.OVERSPEED
                avgSpeedKmh >= limit * PRUDENT_ENTER_RATIO -> AlertIntensity.CAUTION
                else -> AlertIntensity.NONE
            }
            else -> when {
                avgSpeedKmh > (limit + settings.overspeedMarginKmh) -> AlertIntensity.OVERSPEED
                else -> AlertIntensity.CAUTION
            }
        }
        val isOver = intensity == AlertIntensity.OVERSPEED

        if (isOver && elapsedMs >= 8_000L && fix.timestampMs - session.lastOverspeedAlertMs >= OVERSPEED_REPEAT_MS) {
            session.lastOverspeedAlertMs = fix.timestampMs
            session.alertedCaution = true
            announcements.add(
                VoiceAnnouncement(
                    text = "Atención, velocidad media superior a $limit",
                    isUrgent = true
                )
            )
        } else if (settings.prudentModeEnabled && intensity == AlertIntensity.CAUTION &&
            !session.alertedCaution && elapsedMs >= 8_000L
        ) {
            session.alertedCaution = true
            announcements.add(
                VoiceAnnouncement(
                    text = "Radar de tramo, velocidad media cerca de $limit",
                    isUrgent = false
                )
            )
        }

        return ActiveSectionInfo(
            pairId = session.pairId,
            speedLimitKmh = limit,
            averageSpeedKmh = avgSpeedKmh,
            traveledMeters = session.traveledMeters,
            remainingMeters = remainingM,
            roadName = session.roadName,
            isOverspeeding = isOver,
            alertIntensity = intensity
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
            if (along < -12.0 && track.minDistanceM < 120.0) return true
        }
        if (track.minDistanceM < 60.0 && distM > track.minDistanceM + 25.0) {
            return true
        }
        return false
    }

    private fun isAheadAndAligned(fix: GpsFix, radar: RadarPoint, distM: Double): Boolean {
        if (!fix.hasBearing || fix.speedKmh < 5f) {
            return distM <= 120.0
        }

        val bearingToRadar = GeoMath.bearingDegrees(fix.lat, fix.lon, radar.lat, radar.lon)
        val approachAngle = GeoMath.angleDiffDegrees(fix.bearingDeg, bearingToRadar)

        val maxApproachAngle = if (distM < 80.0) 75f else MAX_HEADING_TO_RADAR_DEG
        if (approachAngle > maxApproachAngle) return false

        val crossTrackM = GeoMath.crossTrackDistanceMeters(
            fix.lat, fix.lon, fix.bearingDeg, radar.lat, radar.lon
        )
        val allowedCorridorM = when {
            distM < 250.0 -> 42.0
            distM < 550.0 -> 65.0
            else -> 95.0
        }
        if (crossTrackM > allowedCorridorM) return false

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
