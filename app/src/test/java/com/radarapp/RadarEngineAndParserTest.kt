package com.radarapp

import com.radarapp.data.importexport.RadarFileParser
import com.radarapp.data.model.DirectionType
import com.radarapp.data.model.RadarPoint
import com.radarapp.data.model.RadarType
import com.radarapp.data.settings.RadarSettings
import com.radarapp.engine.AlertIntensity
import com.radarapp.engine.GeoMath
import com.radarapp.engine.RadarDetectorEngine
import com.radarapp.location.GpsFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadarEngineAndParserTest {

    @Test
    fun fixedRadarTriggersVoiceAndDiscontinuousBeepsUntilPassed() {
        val engine = RadarDetectorEngine()
        val settings = RadarSettings(highwayAlertDistanceM = 900, overspeedMarginKmh = 5)
        // Radar due North at lat 40.4050, lon -3.7000, heading North (0 deg), limit 100
        val fixedRadar = RadarPoint(
            externalId = "test:fixed:1",
            country = "ES",
            type = RadarType.FIXED,
            lat = 40.4050,
            lon = -3.7000,
            speedLimitKmh = 100,
            directionType = DirectionType.ONE_WAY,
            bearingDeg = 0f,
            sectionPairId = null,
            roadName = "A-1",
            kmPoint = null,
            source = "DGT"
        )

        // 1) Approaching from ~555m South at 110 km/h (overspeeding > 105)
        val fixApproach = GpsFix(
            lat = 40.4000, lon = -3.7000,
            speedKmh = 110f, bearingDeg = 0f, hasBearing = true,
            accuracyMeters = 5f, timestampMs = 1_000L, providerName = "GPS"
        )
        val out1 = engine.evaluate(fixApproach, listOf(fixedRadar), settings) { null }
        assertNotNull(out1.primaryApproaching)
        assertNotNull("Fixed radar must activate discontinuous beeps", out1.activeFixedBeepTarget)
        assertTrue(out1.activeFixedBeepTarget!!.isOverspeeding)
        assertEquals(1, out1.announcements.size)
        assertTrue(out1.announcements.first().text.contains("Radar fijo"))
        assertTrue(out1.announcements.first().text.contains("límite 100"))

        // 2) Closer (~55m before radar): still beeping, no duplicate approach voice
        val fixNear = fixApproach.copy(lat = 40.4045, timestampMs = 5_000L, speedKmh = 95f)
        val out2 = engine.evaluate(fixNear, listOf(fixedRadar), settings) { null }
        assertNotNull(out2.activeFixedBeepTarget)
        assertTrue(out2.announcements.isEmpty())

        // 3) Passed radar (~55m North past it): beeps MUST stop immediately
        val fixPassed = fixApproach.copy(lat = 40.4055, timestampMs = 8_000L, speedKmh = 95f)
        val out3 = engine.evaluate(fixPassed, listOf(fixedRadar), settings) { null }
        assertNull("Beeps must stop once fixed radar is passed", out3.activeFixedBeepTarget)
        assertNull(out3.primaryApproaching)
    }

    @Test
    fun oppositeDirectionRadarIsIgnored() {
        val engine = RadarDetectorEngine()
        val settings = RadarSettings()
        // Radar facing South (180 deg) on opposite carriageway
        val oppositeRadar = RadarPoint(
            externalId = "test:opp:1",
            country = "ES",
            type = RadarType.FIXED,
            lat = 40.4040,
            lon = -3.7000,
            speedLimitKmh = 120,
            directionType = DirectionType.ONE_WAY,
            bearingDeg = 180f,
            sectionPairId = null,
            roadName = "A-4",
            kmPoint = null,
            source = "OSM"
        )
        // Car driving North (0 deg)
        val fixNorth = GpsFix(
            lat = 40.4000, lon = -3.7000,
            speedKmh = 120f, bearingDeg = 0f, hasBearing = true,
            accuracyMeters = 5f, timestampMs = 1_000L, providerName = "GPS"
        )
        val out = engine.evaluate(fixNorth, listOf(oppositeRadar), settings) { null }
        assertNull("Opposite direction radar must be ignored", out.primaryApproaching)
        assertNull(out.activeFixedBeepTarget)
        assertTrue(out.announcements.isEmpty())
    }

    @Test
    fun parallelStreetRadarIsIgnored() {
        val engine = RadarDetectorEngine()
        val settings = RadarSettings()
        // Radar 100m to the East (parallel street), ~200m ahead
        val parallelRadar = RadarPoint(
            externalId = "test:par:1",
            country = "ES",
            type = RadarType.FIXED,
            lat = 40.4018,
            lon = -3.6987, // ~110m East
            speedLimitKmh = 50,
            directionType = DirectionType.ALL,
            bearingDeg = null,
            sectionPairId = null,
            roadName = "Calle Paralela",
            kmPoint = null,
            source = "OSM"
        )
        val fixNorth = GpsFix(
            lat = 40.4000, lon = -3.7000,
            speedKmh = 50f, bearingDeg = 0f, hasBearing = true,
            accuracyMeters = 5f, timestampMs = 1_000L, providerName = "GPS"
        )
        val out = engine.evaluate(fixNorth, listOf(parallelRadar), settings) { null }
        assertNull("Parallel street radar must be rejected by cross-track corridor", out.primaryApproaching)
    }

    @Test
    fun sectionRadarTracksAverageSpeedAndNeverActivatesFixedBeeps() {
        val engine = RadarDetectorEngine()
        val settings = RadarSettings(highwayAlertDistanceM = 900, overspeedMarginKmh = 5)
        val start = RadarPoint(
            externalId = "dgt:sec_start:1",
            country = "ES",
            type = RadarType.SECTION_START,
            lat = 40.4050,
            lon = -3.7000,
            speedLimitKmh = 100,
            directionType = DirectionType.ONE_WAY,
            bearingDeg = 0f,
            sectionPairId = "sec_1",
            roadName = "A-6",
            kmPoint = null,
            source = "DGT"
        )
        val end = RadarPoint(
            externalId = "dgt:sec_end:1",
            country = "ES",
            type = RadarType.SECTION_END,
            lat = 40.4250, // ~2.22 km North
            lon = -3.7000,
            speedLimitKmh = 100,
            directionType = DirectionType.ONE_WAY,
            bearingDeg = 0f,
            sectionPairId = "sec_1",
            roadName = "A-6",
            kmPoint = null,
            source = "DGT"
        )

        // Approach SECTION_START: voice alerts, NO discontinuous beeps!
        val fix1 = GpsFix(40.4010, -3.7000, 100f, 0f, true, 5f, 1_000L, "GPS")
        val out1 = engine.evaluate(fix1, listOf(start, end), settings) { end }
        assertNotNull(out1.primaryApproaching)
        assertNull("Section radar must NEVER trigger fixed-radar discontinuous beeps", out1.activeFixedBeepTarget)
        assertTrue(out1.announcements.first().text.contains("Inicio de radar de tramo"))

        // Enter SECTION_START
        val fix2 = GpsFix(40.4048, -3.7000, 100f, 0f, true, 5f, 15_000L, "GPS")
        engine.evaluate(fix2, listOf(start, end), settings) { end }

        // Mid-section after 20s traveling ~667m -> 120 km/h average (overspeeding > 105)
        val fix3 = GpsFix(40.4108, -3.7000, 120f, 0f, true, 5f, 35_000L, "GPS")
        val out3 = engine.evaluate(fix3, listOf(start, end), settings) { end }
        assertNotNull(out3.activeSection)
        assertNull(out3.activeFixedBeepTarget)
        assertTrue(out3.activeSection!!.isOverspeeding)
        assertTrue(out3.activeSection!!.averageSpeedKmh > 110f)

        // Reach SECTION_END
        val fix4 = GpsFix(40.4248, -3.7000, 95f, 0f, true, 5f, 95_000L, "GPS")
        val out4 = engine.evaluate(fix4, listOf(start, end), settings) { end }
        assertNull("Section should close at SECTION_END", out4.activeSection)
        assertTrue(out4.announcements.any { it.text.contains("Fin de radar de tramo") })
    }

    @Test
    fun prudentModeSilentBelow90PercentThenEscalatesContinuouslyUntilPassed() {
        val engine = RadarDetectorEngine()
        val settings = RadarSettings(
            prudentModeEnabled = true,
            highwayAlertDistanceM = 900,
            roadAlertDistanceM = 700
        )
        // 100 km/h fixed radar -> 90% threshold = 90 km/h, overspeed > 100 km/h
        val fixedRadar = RadarPoint(
            externalId = "test:prudent:1",
            country = "ES",
            type = RadarType.FIXED,
            lat = 40.4050,
            lon = -3.7000,
            speedLimitKmh = 100,
            directionType = DirectionType.ONE_WAY,
            bearingDeg = 0f,
            sectionPairId = null,
            roadName = "N-1",
            kmPoint = null,
            source = "DGT"
        )

        // 1) Enter alert range at 80 km/h (< 90% of 100): tracked visually, COMPLETELY SILENT
        val fixSlow = GpsFix(40.4000, -3.7000, 80f, 0f, true, 5f, 1_000L, "GPS")
        val out1 = engine.evaluate(fixSlow, listOf(fixedRadar), settings) { null }
        assertNotNull("Radar must still be tracked visually", out1.primaryApproaching)
        assertEquals(AlertIntensity.NONE, out1.primaryApproaching!!.alertIntensity)
        assertNull("No beeps when clearly below 90% of limit", out1.activeFixedBeepTarget)
        assertTrue("No voice when clearly below 90% of limit", out1.announcements.isEmpty())

        // 2) Halfway to radar (~220m away), driver accelerates to 92 km/h (>= 90%): MUST trigger voice + CAUTION beeps!
        val fixCaution = GpsFix(40.4030, -3.7000, 92f, 0f, true, 5f, 10_000L, "GPS")
        val out2 = engine.evaluate(fixCaution, listOf(fixedRadar), settings) { null }
        assertNotNull("Caution beeps must start immediately at >=90% limit", out2.activeFixedBeepTarget)
        assertEquals(AlertIntensity.CAUTION, out2.activeFixedBeepTarget!!.alertIntensity)
        assertEquals("Voice must trigger mid-approach when crossing 90%", 1, out2.announcements.size)
        assertTrue(out2.announcements.first().text.contains("Radar fijo"))

        // 3) Closer (~110m), driver exceeds limit at 106 km/h (> 100): MUST escalate to OVERSPEED!
        val fixOver = GpsFix(40.4040, -3.7000, 106f, 0f, true, 5f, 23_000L, "GPS")
        val out3 = engine.evaluate(fixOver, listOf(fixedRadar), settings) { null }
        assertNotNull(out3.activeFixedBeepTarget)
        assertEquals(AlertIntensity.OVERSPEED, out3.activeFixedBeepTarget!!.alertIntensity)
        assertTrue(out3.activeFixedBeepTarget!!.isOverspeeding)
        assertTrue(out3.announcements.any { it.text.contains("exceso de velocidad") })

        // 4) Driver slows down clearly below 87% (82 km/h) before passing: beeps silence again!
        val fixBraked = GpsFix(40.4046, -3.7000, 82f, 0f, true, 5f, 26_000L, "GPS")
        val out4 = engine.evaluate(fixBraked, listOf(fixedRadar), settings) { null }
        assertNotNull(out4.primaryApproaching)
        assertEquals(AlertIntensity.NONE, out4.primaryApproaching!!.alertIntensity)
        assertNull("Beeps must stop when slowing back below 87%", out4.activeFixedBeepTarget)

        // 5) Pass radar: tracking clears
        val fixPassed = GpsFix(40.4055, -3.7000, 95f, 0f, true, 5f, 30_000L, "GPS")
        val out5 = engine.evaluate(fixPassed, listOf(fixedRadar), settings) { null }
        assertNull(out5.activeFixedBeepTarget)
        assertNull(out5.primaryApproaching)
    }

    @Test
    fun seatbeltPhoneCameraAnnouncesSpecificallyAndBeepsUntilPassed() {
        val engine = RadarDetectorEngine()
        val settings = RadarSettings(highwayAlertDistanceM = 900)
        val camera = RadarPoint(
            externalId = "test:seatbelt:1",
            country = "ES",
            type = RadarType.SEATBELT_PHONE,
            lat = 40.4050,
            lon = -3.7000,
            speedLimitKmh = 0,
            directionType = DirectionType.ONE_WAY,
            bearingDeg = 0f,
            sectionPairId = null,
            roadName = "A-3",
            kmPoint = null,
            source = "OSM"
        )

        val fixApproach = GpsFix(
            lat = 40.4005, lon = -3.7000,
            speedKmh = 100f, bearingDeg = 0f, hasBearing = true,
            accuracyMeters = 5f, timestampMs = 1_000L, providerName = "GPS"
        )
        val out1 = engine.evaluate(fixApproach, listOf(camera), settings) { null }
        assertNotNull(out1.primaryApproaching)
        assertNotNull("Seatbelt/phone camera must activate discontinuous beeps", out1.activeFixedBeepTarget)
        assertEquals(1, out1.announcements.size)
        assertTrue(out1.announcements.first().text.contains("Cámara de cinturón y móvil"))

        val fixNear = fixApproach.copy(lat = 40.4046, timestampMs = 10_000L)
        val out2 = engine.evaluate(fixNear, listOf(camera), settings) { null }
        assertNotNull(out2.activeFixedBeepTarget)

        val fixPassed = fixApproach.copy(lat = 40.4056, timestampMs = 14_000L)
        val out3 = engine.evaluate(fixPassed, listOf(camera), settings) { null }
        assertNull("Discontinuous beeps must stop once seatbelt camera is passed", out3.activeFixedBeepTarget)
    }

    @Test
    fun speedCamAndCanonicalParsersWorkCorrectly() {
        val speedCamTxt = """
            X,Y,TYPE,SPEED,DIRTYPE,DIRECTION
            -3.70379,40.41678,1,90,1,45
            -9.13934,38.72225,5,120,0,0
            -0.37629,39.46991,3,50,2,180
            -3.50000,40.35000,15,0,1,90
        """.trimIndent().lineSequence()

        val parsed = RadarFileParser.parseLines(speedCamTxt, "USER_IMPORT")
        assertEquals(4, parsed.size)
        assertEquals(RadarType.FIXED, parsed[0].type)
        assertEquals("ES", parsed[0].country)
        assertEquals(90, parsed[0].speedLimitKmh)
        assertEquals(DirectionType.ONE_WAY, parsed[0].directionType)
        assertEquals(45f, parsed[0].bearingDeg)

        assertEquals(RadarType.MOBILE_ZONE, parsed[1].type)
        assertEquals("PT", parsed[1].country)
        assertEquals(DirectionType.ALL, parsed[1].directionType)

        assertEquals(RadarType.RED_LIGHT, parsed[2].type)
        assertEquals(DirectionType.BI_DIRECTIONAL, parsed[2].directionType)

        assertEquals(RadarType.SEATBELT_PHONE, parsed[3].type)
        assertEquals(90f, parsed[3].bearingDeg)
    }

    @Test
    fun utm31nConversionMatchesCatalunyaCoordinates() {
        // Barcelona A-2 approx UTM31N from SCT radars.txt
        val (lat, lon) = GeoMath.utm31nToWgs84(288075.4643, 4601625.063)
        assertTrue("Latitude should be in Catalunya (~41.5), got $lat", lat in 41.3..41.8)
        assertTrue("Longitude should be in Catalunya (~0.45), got $lon", lon in 0.2..0.8)
    }
}
