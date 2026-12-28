package com.radarapp.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.radarapp.data.model.DirectionType
import com.radarapp.data.model.RadarPoint
import com.radarapp.data.model.RadarType

@Entity(
    tableName = "radars",
    indices = [
        Index(value = ["external_id"], unique = true),
        Index(value = ["lat", "lon"]),
        Index(value = ["lat"]),
        Index(value = ["lon"]),
        Index(value = ["country"]),
        Index(value = ["source"]),
        Index(value = ["section_pair_id"])
    ]
)
data class RadarEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "external_id") val externalId: String,
    @ColumnInfo(name = "country") val country: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "lat") val lat: Double,
    @ColumnInfo(name = "lon") val lon: Double,
    @ColumnInfo(name = "speed_limit_kmh") val speedLimitKmh: Int,
    @ColumnInfo(name = "direction_type") val directionType: String,
    @ColumnInfo(name = "bearing_deg") val bearingDeg: Float?,
    @ColumnInfo(name = "section_pair_id") val sectionPairId: String?,
    @ColumnInfo(name = "road_name") val roadName: String?,
    @ColumnInfo(name = "km_point") val kmPoint: String?,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long
) {
    fun toDomain(): RadarPoint = RadarPoint(
        id = id,
        externalId = externalId,
        country = country,
        type = RadarType.fromString(type),
        lat = lat,
        lon = lon,
        speedLimitKmh = speedLimitKmh,
        directionType = DirectionType.fromString(directionType),
        bearingDeg = bearingDeg,
        sectionPairId = sectionPairId,
        roadName = roadName,
        kmPoint = kmPoint,
        source = source
    )

    companion object {
        fun fromDomain(point: RadarPoint, updatedAtSec: Long): RadarEntity = RadarEntity(
            id = point.id,
            externalId = point.externalId,
            country = point.country,
            type = point.type.name,
            lat = point.lat,
            lon = point.lon,
            speedLimitKmh = point.speedLimitKmh,
            directionType = point.directionType.name,
            bearingDeg = point.bearingDeg,
            sectionPairId = point.sectionPairId?.ifBlank { null },
            roadName = point.roadName?.ifBlank { null },
            kmPoint = point.kmPoint?.ifBlank { null },
            source = point.source,
            updatedAt = updatedAtSec
        )
    }
}

@Entity(tableName = "db_metadata")
data class DbMetadataEntity(
    @PrimaryKey val key: String,
    val value: String
)
