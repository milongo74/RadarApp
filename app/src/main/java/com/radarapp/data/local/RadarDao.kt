package com.radarapp.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class DatabaseStats(
    val totalCount: Int = 0,
    val spainCount: Int = 0,
    val portugalCount: Int = 0,
    val fixedCount: Int = 0,
    val sectionCount: Int = 0,
    val redLightCount: Int = 0,
    val mobileZoneCount: Int = 0,
    val seatbeltPhoneCount: Int = 0,
    val userImportedCount: Int = 0
)

@Dao
interface RadarDao {

    @Query(
        """
        SELECT * FROM radars
        WHERE lat BETWEEN :minLat AND :maxLat
          AND lon BETWEEN :minLon AND :maxLon
        """
    )
    suspend fun getInBoundingBox(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double
    ): List<RadarEntity>

    @Query("SELECT * FROM radars WHERE section_pair_id = :pairId AND type = 'SECTION_END' LIMIT 1")
    suspend fun getSectionEnd(pairId: String): RadarEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(radars: List<RadarEntity>)

    @Query("DELETE FROM radars WHERE source != 'USER_IMPORT'")
    suspend fun deleteSystemRadars()

    @Query("DELETE FROM radars WHERE source = 'USER_IMPORT'")
    suspend fun deleteUserImportedRadars()

    @Transaction
    suspend fun replaceSystemRadars(radars: List<RadarEntity>) {
        deleteSystemRadars()
        radars.chunked(500).forEach { upsertAll(it) }
    }

    @Transaction
    suspend fun upsertChunked(radars: List<RadarEntity>) {
        radars.chunked(500).forEach { upsertAll(it) }
    }

    @Query("SELECT COUNT(*) FROM radars")
    suspend fun countAll(): Int

    @Query(
        """
        SELECT
            COUNT(*) AS totalCount,
            COALESCE(SUM(CASE WHEN country = 'ES' THEN 1 ELSE 0 END), 0) AS spainCount,
            COALESCE(SUM(CASE WHEN country = 'PT' THEN 1 ELSE 0 END), 0) AS portugalCount,
            COALESCE(SUM(CASE WHEN type = 'FIXED' THEN 1 ELSE 0 END), 0) AS fixedCount,
            COALESCE(SUM(CASE WHEN type = 'SECTION_START' THEN 1 ELSE 0 END), 0) AS sectionCount,
            COALESCE(SUM(CASE WHEN type = 'RED_LIGHT' THEN 1 ELSE 0 END), 0) AS redLightCount,
            COALESCE(SUM(CASE WHEN type = 'MOBILE_ZONE' THEN 1 ELSE 0 END), 0) AS mobileZoneCount,
            COALESCE(SUM(CASE WHEN type = 'SEATBELT_PHONE' THEN 1 ELSE 0 END), 0) AS seatbeltPhoneCount,
            COALESCE(SUM(CASE WHEN source = 'USER_IMPORT' THEN 1 ELSE 0 END), 0) AS userImportedCount
        FROM radars
        """
    )
    fun observeStats(): Flow<DatabaseStats>

    @Query("SELECT value FROM db_metadata WHERE key = :key LIMIT 1")
    suspend fun getMetadata(key: String): String?

    @Query("SELECT value FROM db_metadata WHERE key = :key LIMIT 1")
    fun observeMetadata(key: String): Flow<String?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMetadata(entry: DbMetadataEntity)
}
