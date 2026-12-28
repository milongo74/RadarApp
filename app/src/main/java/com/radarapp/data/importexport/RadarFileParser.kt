package com.radarapp.data.importexport

import com.radarapp.data.model.DirectionType
import com.radarapp.data.model.RadarPoint
import com.radarapp.data.model.RadarType
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * Parses:
 * 1) RadarApp canonical CSV (plain or .gz):
 *    external_id,country,type,lat,lon,speed_limit_kmh,direction_type,bearing_deg,section_pair_id,road_name,km_point,source
 * 2) Standard SpeedCam .txt/.csv (iGO / Primo / Radares BBS / Todo-POI):
 *    X,Y,TYPE,SPEED,DIRTYPE,DIRECTION
 * 3) Generic CSV with lat,lon[,type,speed,bearing,road] headers.
 */
object RadarFileParser {

    fun parseStream(
        inputStream: InputStream,
        isGzip: Boolean = false,
        defaultSource: String = "USER_IMPORT"
    ): List<RadarPoint> {
        val buffered = BufferedInputStream(inputStream)
        buffered.mark(2)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val detectedGzip = isGzip || (b0 == 0x1F && b1 == 0x8B)
        val stream = if (detectedGzip) GZIPInputStream(buffered) else buffered
        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            return parseLines(reader.lineSequence(), defaultSource)
        }
    }

    fun parseLines(
        lines: Sequence<String>,
        defaultSource: String = "USER_IMPORT"
    ): List<RadarPoint> {
        val iterator = lines.iterator()
        if (!iterator.hasNext()) return emptyList()

        // Find first non-empty, non-comment line
        var firstLine: String? = null
        while (iterator.hasNext()) {
            val candidate = iterator.next().trim().removePrefix("\uFEFF")
            if (candidate.isNotEmpty() && !candidate.startsWith("#") && !candidate.startsWith(";")) {
                firstLine = candidate
                break
            }
        }
        val headerOrFirst = firstLine ?: return emptyList()
        val delimiter = detectDelimiter(headerOrFirst)
        val firstCols = splitCsvLine(headerOrFirst, delimiter)
        val lowerCols = firstCols.map { it.trim().lowercase(Locale.ROOT) }

        val mode: ParseMode
        val dataLines = mutableListOf<String>()

        when {
            lowerCols.size >= 6 && lowerCols[0] == "external_id" && lowerCols[3] == "lat" -> {
                mode = ParseMode.CANONICAL_CSV
            }
            lowerCols.size >= 4 && lowerCols[0] == "x" && lowerCols[1] == "y" -> {
                mode = ParseMode.SPEEDCAM_TXT
            }
            lowerCols.contains("lat") && (lowerCols.contains("lon") || lowerCols.contains("lng")) -> {
                mode = ParseMode.GENERIC_CSV(lowerCols)
            }
            else -> {
                // Headerless SpeedCam .txt (X,Y,TYPE,SPEED,DIRTYPE,DIRECTION)
                mode = ParseMode.SPEEDCAM_TXT
                dataLines.add(headerOrFirst)
            }
        }

        while (iterator.hasNext()) {
            val l = iterator.next().trim()
            if (l.isNotEmpty() && !l.startsWith("#") && !l.startsWith(";")) {
                dataLines.add(l)
            }
        }

        val out = ArrayList<RadarPoint>(dataLines.size)
        var rowIndex = 0
        for (line in dataLines) {
            rowIndex++
            val cols = splitCsvLine(line, delimiter)
            val parsed = when (mode) {
                ParseMode.CANONICAL_CSV -> parseCanonicalRow(cols, defaultSource)
                ParseMode.SPEEDCAM_TXT -> parseSpeedCamRow(cols, rowIndex, defaultSource)
                is ParseMode.GENERIC_CSV -> parseGenericRow(cols, mode.headerMap, rowIndex, defaultSource)
            }
            if (parsed != null) out.add(parsed)
        }
        return out
    }

    private fun parseCanonicalRow(cols: List<String>, defaultSource: String): RadarPoint? {
        if (cols.size < 6) return null
        val lat = cols[3].toDoubleOrNull() ?: return null
        val lon = cols[4].toDoubleOrNull() ?: return null
        if (!isValidCoordinate(lat, lon)) return null

        val speed = cols[5].toIntOrNull()?.coerceIn(0, 150) ?: 0
        val dirType = DirectionType.fromString(cols.getOrNull(6))
        val bearing = cols.getOrNull(7)?.trim()?.takeIf { it.isNotEmpty() }?.toFloatOrNull()?.let { ((it % 360f) + 360f) % 360f }
        val pairId = cols.getOrNull(8)?.trim()?.ifBlank { null }
        val road = cols.getOrNull(9)?.trim()?.ifBlank { null }
        val km = cols.getOrNull(10)?.trim()?.ifBlank { null }
        val source = cols.getOrNull(11)?.trim()?.ifBlank { defaultSource } ?: defaultSource

        return RadarPoint(
            externalId = cols[0].trim(),
            country = cols[1].trim().ifBlank { inferCountry(lat, lon) },
            type = RadarType.fromString(cols[2]),
            lat = lat,
            lon = lon,
            speedLimitKmh = speed,
            directionType = if (bearing == null && dirType != DirectionType.ALL) DirectionType.ALL else dirType,
            bearingDeg = bearing,
            sectionPairId = pairId,
            roadName = road,
            kmPoint = km,
            source = source
        )
    }

    private fun parseSpeedCamRow(cols: List<String>, rowIndex: Int, defaultSource: String): RadarPoint? {
        if (cols.size < 4) return null
        // SpeedCam format: X (lon), Y (lat), TYPE, SPEED, DIRTYPE, DIRECTION
        val lon = cols[0].replace(',', '.').toDoubleOrNull() ?: return null
        val lat = cols[1].replace(',', '.').toDoubleOrNull() ?: return null
        if (!isValidCoordinate(lat, lon)) return null

        val type = mapSpeedCamType(cols[2].trim())
        val speed = cols[3].trim().toIntOrNull()?.coerceIn(0, 150) ?: 0
        val dirTypeRaw = cols.getOrNull(4)?.trim()?.toIntOrNull() ?: 0
        val dirAngleRaw = cols.getOrNull(5)?.trim()?.toFloatOrNull()

        val directionType = when (dirTypeRaw) {
            1 -> DirectionType.ONE_WAY
            2 -> DirectionType.BI_DIRECTIONAL
            else -> DirectionType.ALL
        }
        val bearing = if (directionType != DirectionType.ALL && dirAngleRaw != null) {
            ((dirAngleRaw % 360f) + 360f) % 360f
        } else {
            null
        }

        val extId = String.format(
            Locale.ROOT,
            "user:sc:%.5f:%.5f:%s:%d",
            lat,
            lon,
            type.name,
            rowIndex
        )
        return RadarPoint(
            externalId = extId,
            country = inferCountry(lat, lon),
            type = type,
            lat = lat,
            lon = lon,
            speedLimitKmh = speed,
            directionType = if (bearing == null) DirectionType.ALL else directionType,
            bearingDeg = bearing,
            sectionPairId = null,
            roadName = cols.getOrNull(6)?.trim()?.ifBlank { null },
            kmPoint = null,
            source = defaultSource
        )
    }

    private fun parseGenericRow(
        cols: List<String>,
        headers: List<String>,
        rowIndex: Int,
        defaultSource: String
    ): RadarPoint? {
        fun col(vararg names: String): String? {
            for (n in names) {
                val idx = headers.indexOf(n)
                if (idx in cols.indices) {
                    val v = cols[idx].trim()
                    if (v.isNotEmpty()) return v
                }
            }
            return null
        }

        val lat = col("lat", "latitude")?.replace(',', '.')?.toDoubleOrNull() ?: return null
        val lon = col("lon", "lng", "longitude")?.replace(',', '.')?.toDoubleOrNull() ?: return null
        if (!isValidCoordinate(lat, lon)) return null

        val type = mapSpeedCamType(col("type", "tipo") ?: "FIXED")
        val speed = col("speed", "speed_limit_kmh", "velocidad", "maxspeed")?.toIntOrNull()?.coerceIn(0, 150) ?: 0
        val bearing = col("bearing", "bearing_deg", "direction", "rumbo")?.toFloatOrNull()?.let { ((it % 360f) + 360f) % 360f }
        val dirType = col("direction_type")?.let { DirectionType.fromString(it) }
            ?: if (bearing != null) DirectionType.ONE_WAY else DirectionType.ALL

        val extId = col("external_id", "id") ?: String.format(
            Locale.ROOT,
            "user:csv:%.5f:%.5f:%d",
            lat,
            lon,
            rowIndex
        )
        return RadarPoint(
            externalId = extId,
            country = col("country", "pais") ?: inferCountry(lat, lon),
            type = type,
            lat = lat,
            lon = lon,
            speedLimitKmh = speed,
            directionType = if (bearing == null) DirectionType.ALL else dirType,
            bearingDeg = bearing,
            sectionPairId = col("section_pair_id"),
            roadName = col("road_name", "road", "via", "carretera"),
            kmPoint = col("km_point", "pk"),
            source = defaultSource
        )
    }

    private fun mapSpeedCamType(raw: String): RadarType {
        val upper = raw.uppercase(Locale.ROOT)
        return when (upper) {
            "1", "6", "7", "FIXED", "FIJO" -> RadarType.FIXED
            "2", "3", "11", "RED_LIGHT", "SEMAFORO", "FOTO_ROJO" -> RadarType.RED_LIGHT
            "4", "SECTION", "SECTION_START", "TRAMO", "TRAMO_INICIO" -> RadarType.SECTION_START
            "SECTION_END", "TRAMO_FIN" -> RadarType.SECTION_END
            "5", "12", "MOBILE", "MOBILE_ZONE", "MOVIL", "CAMUFLADO" -> RadarType.MOBILE_ZONE
            "14", "15", "16", "17", "22", "SEATBELT", "SEATBELT_PHONE", "CINTURON", "CINTURON_MOVIL", "PHONE" -> RadarType.SEATBELT_PHONE
            else -> RadarType.FIXED
        }
    }

    private fun inferCountry(lat: Double, lon: Double): String {
        // Approximate Portugal mainland + Madeira + Azores check
        val inPortugalMainland = lat in 36.9..42.16 && lon in -9.55..-6.19 && !(lat > 41.85 && lon > -8.2)
        val inMadeira = lat in 32.3..33.2 && lon in -17.4..-16.2
        val inAzores = lat in 36.8..39.8 && lon in -31.5..-24.8
        return if (inPortugalMainland || inMadeira || inAzores) "PT" else "ES"
    }

    private fun isValidCoordinate(lat: Double, lon: Double): Boolean =
        lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

    private fun detectDelimiter(line: String): Char {
        val commas = line.count { it == ',' }
        val semicolons = line.count { it == ';' }
        return if (semicolons > commas) ';' else ','
    }

    private fun splitCsvLine(line: String, delimiter: Char): List<String> {
        val result = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        for (ch in line) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == delimiter && !inQuotes -> {
                    result.add(sb.toString())
                    sb.clear()
                }
                else -> sb.append(ch)
            }
        }
        result.add(sb.toString())
        return result
    }

    private sealed class ParseMode {
        data object CANONICAL_CSV : ParseMode()
        data object SPEEDCAM_TXT : ParseMode()
        data class GENERIC_CSV(val headerMap: List<String>) : ParseMode()
    }
}
