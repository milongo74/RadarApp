package com.radarapp.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

object GeoMath {
    private const val EARTH_RADIUS_M = 6_371_000.0

    /**
     * Haversine great-circle distance in meters.
     */
    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dPhi = Math.toRadians(lat2 - lat1)
        val dLambda = Math.toRadians(lon2 - lon1)
        val sinDPhi = sin(dPhi / 2.0)
        val sinDLambda = sin(dLambda / 2.0)
        val a = sinDPhi * sinDPhi + cos(phi1) * cos(phi2) * sinDLambda * sinDLambda
        val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_M * c
    }

    /**
     * Initial bearing from point 1 to point 2 in degrees [0, 360).
     */
    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        val deg = (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
        return deg.toFloat()
    }

    /**
     * Smallest angular difference between two bearings in degrees [0, 180].
     */
    fun angleDiffDegrees(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    /**
     * Perpendicular (cross-track) distance in meters from the target point to the ray
     * starting at (originLat, originLon) with heading originBearingDeg.
     */
    fun crossTrackDistanceMeters(
        originLat: Double,
        originLon: Double,
        originBearingDeg: Float,
        targetLat: Double,
        targetLon: Double
    ): Double {
        val dist = distanceMeters(originLat, originLon, targetLat, targetLon)
        val bearingToTarget = bearingDegrees(originLat, originLon, targetLat, targetLon)
        val deltaAngleRad = Math.toRadians(angleDiffDegrees(originBearingDeg, bearingToTarget).toDouble())
        return abs(asin((sin(dist / EARTH_RADIUS_M) * sin(deltaAngleRad)).coerceIn(-1.0, 1.0)) * EARTH_RADIUS_M)
    }

    /**
     * Along-track projection (signed meters ahead along heading; positive = ahead, negative = behind).
     */
    fun alongTrackDistanceMeters(
        originLat: Double,
        originLon: Double,
        originBearingDeg: Float,
        targetLat: Double,
        targetLon: Double
    ): Double {
        val dist = distanceMeters(originLat, originLon, targetLat, targetLon)
        val bearingToTarget = bearingDegrees(originLat, originLon, targetLat, targetLon)
        val deltaAngleRad = Math.toRadians(angleDiffDegrees(originBearingDeg, bearingToTarget).toDouble())
        return dist * cos(deltaAngleRad)
    }

    /**
     * Bounding box around (lat, lon) with radius in meters.
     */
    fun boundingBox(lat: Double, lon: Double, radiusMeters: Double): BoundingBox {
        val latDelta = (radiusMeters / 111_320.0)
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.15)
        val lonDelta = (radiusMeters / (111_320.0 * cosLat))
        return BoundingBox(
            minLat = lat - latDelta,
            maxLat = lat + latDelta,
            minLon = lon - lonDelta,
            maxLon = lon + lonDelta
        )
    }

    /**
     * Convert ETRS89 / WGS84 UTM Zone 31N (used by SCT Cataluña) to (lat, lon) in degrees.
     */
    fun utm31nToWgs84(easting: Double, northing: Double): Pair<Double, Double> {
        val a = 6378137.0
        val f = 1.0 / 298.257223563
        val e2 = 2 * f - f * f
        val ePrime2 = e2 / (1.0 - e2)
        val k0 = 0.9996
        val lon0 = Math.toRadians(3.0)

        val x = easting - 500000.0
        val y = northing
        val m = y / k0
        val mu = m / (a * (1.0 - e2 / 4.0 - 3.0 * e2.pow(2) / 64.0 - 5.0 * e2.pow(3) / 256.0))

        val e1 = (1.0 - sqrt(1.0 - e2)) / (1.0 + sqrt(1.0 - e2))
        val j1 = 3.0 * e1 / 2.0 - 27.0 * e1.pow(3) / 32.0
        val j2 = 21.0 * e1.pow(2) / 16.0 - 55.0 * e1.pow(4) / 32.0
        val j3 = 151.0 * e1.pow(3) / 96.0
        val j4 = 1097.0 * e1.pow(4) / 512.0

        val fp = mu +
            j1 * sin(2.0 * mu) +
            j2 * sin(4.0 * mu) +
            j3 * sin(6.0 * mu) +
            j4 * sin(8.0 * mu)

        val sinFp = sin(fp)
        val cosFp = cos(fp)
        val tanFp = tan(fp)

        val c1 = ePrime2 * cosFp * cosFp
        val t1 = tanFp * tanFp
        val r1 = a * (1.0 - e2) / (1.0 - e2 * sinFp * sinFp).pow(1.5)
        val n1 = a / sqrt(1.0 - e2 * sinFp * sinFp)
        val d = x / (n1 * k0)

        val q1 = n1 * tanFp / r1
        val q2 = d * d / 2.0
        val q3 = (5.0 + 3.0 * t1 + 10.0 * c1 - 4.0 * c1 * c1 - 9.0 * ePrime2) * d.pow(4) / 24.0
        val q4 = (61.0 + 90.0 * t1 + 298.0 * c1 + 45.0 * t1 * t1 - 3.0 * c1 * c1 - 252.0 * ePrime2) * d.pow(6) / 720.0
        val latRad = fp - q1 * (q2 - q3 + q4)

        val q5 = d
        val q6 = (1.0 + 2.0 * t1 + c1) * d.pow(3) / 6.0
        val q7 = (5.0 - 2.0 * c1 + 28.0 * t1 - 3.0 * c1 * c1 + 8.0 * ePrime2 + 24.0 * t1 * t1) * d.pow(5) / 120.0
        val lonRad = lon0 + (q5 - q6 + q7) / cosFp

        return Pair(latRad * 180.0 / PI, lonRad * 180.0 / PI)
    }
}

data class BoundingBox(
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double
)
