package com.radarapp.data.model

enum class RadarType(val labelEs: String) {
    FIXED("Radar fijo"),
    SECTION_START("Inicio de radar de tramo"),
    SECTION_END("Fin de radar de tramo"),
    RED_LIGHT("Radar de semáforo"),
    MOBILE_ZONE("Posible radar móvil"),
    SEATBELT_PHONE("Cámara de cinturón y móvil");

    companion object {
        fun fromString(raw: String?): RadarType =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: FIXED
    }
}

enum class DirectionType {
    ALL,
    ONE_WAY,
    BI_DIRECTIONAL;

    companion object {
        fun fromString(raw: String?): DirectionType =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}

data class RadarPoint(
    val id: Long = 0L,
    val externalId: String,
    val country: String,
    val type: RadarType,
    val lat: Double,
    val lon: Double,
    val speedLimitKmh: Int,
    val directionType: DirectionType,
    val bearingDeg: Float?,
    val sectionPairId: String?,
    val roadName: String?,
    val kmPoint: String?,
    val source: String
)
