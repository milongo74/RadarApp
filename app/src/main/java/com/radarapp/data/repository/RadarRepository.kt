package com.radarapp.data.repository

import android.content.Context
import android.net.Uri
import com.radarapp.data.importexport.OnlineRadarFetcher
import com.radarapp.data.importexport.RadarFileParser
import com.radarapp.data.local.DatabaseStats
import com.radarapp.data.local.DbMetadataEntity
import com.radarapp.data.local.RadarDao
import com.radarapp.data.local.RadarEntity
import com.radarapp.data.model.RadarPoint
import com.radarapp.engine.GeoMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RadarRepository(
    private val context: Context,
    private val dao: RadarDao
) {
    private val seedMutex = Mutex()

    companion object {
        private val SEED_ASSET_CANDIDATES = listOf("radars_seed.csv", "radars_seed.csv.gz")
        private const val CURRENT_SEED_VERSION = "2026.12.4"
        private const val KEY_SEED_VERSION = "seed_version"
        private const val KEY_LAST_SYNC = "last_sync_epoch_ms"
    }

    fun observeStats(): Flow<DatabaseStats> = dao.observeStats()

    fun observeLastSyncEpochMs(): Flow<String?> = dao.observeMetadata(KEY_LAST_SYNC)

    suspend fun getLastSyncEpochMs(): Long? = withContext(Dispatchers.IO) {
        dao.getMetadata(KEY_LAST_SYNC)?.toLongOrNull()
    }

    suspend fun ensureSeedLoaded() = seedMutex.withLock {
        withContext(Dispatchers.IO) {
            val installedVersion = dao.getMetadata(KEY_SEED_VERSION)
            val total = dao.countAll()
            if (installedVersion == CURRENT_SEED_VERSION && total > 0) return@withContext

            val nowSec = System.currentTimeMillis() / 1000L
            val assetStream = openSeedAsset()
            val points = assetStream.use { input ->
                RadarFileParser.parseStream(input, isGzip = false, defaultSource = "SEED")
            }
            val entities = points.map { RadarEntity.fromDomain(it, nowSec) }
            dao.replaceSystemRadars(entities)
            dao.putMetadata(DbMetadataEntity(KEY_SEED_VERSION, CURRENT_SEED_VERSION))
            if (dao.getMetadata(KEY_LAST_SYNC) == null) {
                dao.putMetadata(DbMetadataEntity(KEY_LAST_SYNC, System.currentTimeMillis().toString()))
            }
        }
    }

    private fun openSeedAsset(): java.io.InputStream {
        for (name in SEED_ASSET_CANDIDATES) {
            val stream = runCatching { context.assets.open(name) }.getOrNull()
            if (stream != null) return stream
        }
        throw java.io.FileNotFoundException("Seed asset not found: $SEED_ASSET_CANDIDATES")
    }

    suspend fun queryNearby(lat: Double, lon: Double, radiusMeters: Double): List<RadarPoint> =
        withContext(Dispatchers.IO) {
            val box = GeoMath.boundingBox(lat, lon, radiusMeters)
            dao.getInBoundingBox(box.minLat, box.maxLat, box.minLon, box.maxLon)
                .map { it.toDomain() }
        }

    suspend fun getSectionEnd(pairId: String): RadarPoint? =
        withContext(Dispatchers.IO) {
            dao.getSectionEnd(pairId)?.toDomain()
        }

    suspend fun updateFromOnlineSources(
        onProgress: (String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val fetched = OnlineRadarFetcher.fetchAllOpenSources(onProgress)
            if (fetched.size < 200) {
                throw IllegalStateException("Datos descargados insuficientes (${fetched.size}); se mantiene la base actual.")
            }
            onProgress("Guardando ${fetched.size} radares en SQLite...")
            val nowSec = System.currentTimeMillis() / 1000L
            val entities = fetched.map { RadarEntity.fromDomain(it, nowSec) }
            dao.replaceSystemRadars(entities)
            dao.putMetadata(DbMetadataEntity(KEY_LAST_SYNC, System.currentTimeMillis().toString()))
            fetched.size
        }
    }

    suspend fun importFromUri(
        uri: Uri,
        replacePreviousUserImports: Boolean
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val pathLower = uri.toString().lowercase()
            val isGz = pathLower.endsWith(".gz")
            val points = context.contentResolver.openInputStream(uri)?.use { stream ->
                RadarFileParser.parseStream(stream, isGzip = isGz, defaultSource = "USER_IMPORT")
            } ?: throw IllegalStateException("No se pudo abrir el archivo seleccionado")

            if (points.isEmpty()) {
                throw IllegalStateException("No se encontraron radares válidos en el archivo")
            }
            val nowSec = System.currentTimeMillis() / 1000L
            val entities = points.map { RadarEntity.fromDomain(it.copy(source = "USER_IMPORT"), nowSec) }
            if (replacePreviousUserImports) {
                dao.deleteUserImportedRadars()
            }
            dao.upsertChunked(entities)
            entities.size
        }
    }

    suspend fun clearUserImports() = withContext(Dispatchers.IO) {
        dao.deleteUserImportedRadars()
    }
}
