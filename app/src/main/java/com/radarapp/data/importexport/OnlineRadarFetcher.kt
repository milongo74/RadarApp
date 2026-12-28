package com.radarapp.data.importexport

import com.radarapp.data.model.DirectionType
import com.radarapp.data.model.RadarPoint
import com.radarapp.data.model.RadarType
import com.radarapp.engine.GeoMath
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round

/**
 * Downloads live open radar datasets directly on-device when Wi-Fi/mobile data is available:
 * 1) DGT NAP XML (Spain national network)
 * 2) SCT Catalunya radars.txt (Cataluña, ETRS89 UTM31N -> WGS84)
 * 3) OpenStreetMap via Overpass API (Spain incl. País Vasco/urban/red-light + Portugal incl. ANSR/SINCRO)
 */
object OnlineRadarFetcher {

    private const val GITHUB_FAST_FEED_URL =
        "https://raw.githubusercontent.com/milongo74/RadarApp/main/app/src/main/assets/radars_seed.csv.gz"
    private const val DGT_XML_URL =
        "https://nap.dgt.es/datex2/dgt/PredefinedLocationsPublication/radares/content.xml"
    private const val DGT_INVIVE_XML_URL =
        "https://nap.dgt.es/datex2/dgt/PredefinedLocationsPublication/tramos_invive/content.xml"
    private const val SCT_TXT_URL =
        "https://transit.gencat.cat/web/.content/documents/seguretat_viaria/radars.txt"
    private val OVERPASS_URLS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    )
    private const val USER_AGENT = "RadarAppAndroid/1.0 (+offline-car-navigation)"

    suspend fun fetchAllOpenSources(
        onProgress: (String) -> Unit
    ): List<RadarPoint> {
        // 1) Try fast pre-built weekly feed (~65 KB) first so brief car Wi-Fi/hotspot sessions always succeed
        onProgress("Comprobando base actualizada ES/PT...")
        val fastFeed = runCatching { fetchGitHubFastFeed() }.getOrNull()
        if (fastFeed != null && fastFeed.size >= 500) {
            return fastFeed
        }

        // 2) Fallback: fetch directly from official DGT, SCT and OpenStreetMap Overpass APIs
        val official = mutableListOf<RadarPoint>()
        val osm = mutableListOf<RadarPoint>()

        onProgress("Descargando DGT (España)...")
        runCatching { fetchDgt() }
            .onSuccess { official.addAll(it) }

        onProgress("Descargando DGT Tramos INVIVE (móviles)...")
        runCatching { fetchDgtInvive() }
            .onSuccess { official.addAll(it) }

        onProgress("Descargando SCT (Cataluña)...")
        runCatching { fetchSctCatalunya() }
            .onSuccess { official.addAll(it) }

        onProgress("Descargando OpenStreetMap (España)...")
        osm.addAll(fetchOsmCountry("ES"))

        onProgress("Descargando OpenStreetMap (Portugal)...")
        osm.addAll(fetchOsmCountry("PT"))

        onProgress("Fusionando y deduplicando radares...")
        return mergeAndDeduplicate(official, osm)
    }

    private fun fetchGitHubFastFeed(): List<RadarPoint> {
        val conn = (URL(GITHUB_FAST_FEED_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 20_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
        }
        return try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            conn.inputStream.use { stream ->
                RadarFileParser.parseStream(stream, isGzip = true, defaultSource = "OPEN_FEED")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGet(url: String, postBody: String? = null, timeoutMs: Int = 45_000): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", USER_AGENT)
            if (postBody != null) {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            } else {
                requestMethod = "GET"
            }
        }
        try {
            if (postBody != null) {
                conn.outputStream.use { it.write(postBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code en $url")
            }
            val charset = if (url.contains("gencat.cat")) Charsets.ISO_8859_1 else Charsets.UTF_8
            BufferedReader(InputStreamReader(conn.inputStream, charset)).use {
                return it.readText()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchDgt(): List<RadarPoint> {
        val xml = httpGet(DGT_XML_URL, timeoutMs = 30_000)
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser().apply { setInput(xml.reader()) }

        val out = mutableListOf<RadarPoint>()
        var isSectionSet = false
        var insideLoc = false
        var locDepth = 0
        var locCode = ""
        var currentSectionPoint = "" // "from" or "to"
        var fromLat: Double? = null
        var fromLon: Double? = null
        var toLat: Double? = null
        var toLon: Double? = null
        var singleLat: Double? = null
        var singleLon: Double? = null
        var roadName = ""
        var pendingDescriptorValue = ""
        var currentTag = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name
                    when (currentTag) {
                        "predefinedLocationSet" -> {
                            val id = parser.getAttributeValue(null, "id") ?: ""
                            isSectionSet = id.contains("VelocidadMedia", ignoreCase = true)
                        }
                        "predefinedLocation" -> {
                            if (!insideLoc) {
                                insideLoc = true
                                locDepth = parser.depth
                                locCode = parser.getAttributeValue(null, "id") ?: ""
                                currentSectionPoint = ""
                                fromLat = null; fromLon = null; toLat = null; toLon = null
                                singleLat = null; singleLon = null
                                roadName = ""
                            }
                        }
                        "from" -> if (insideLoc) currentSectionPoint = "from"
                        "to" -> if (insideLoc) currentSectionPoint = "to"
                    }
                }
                XmlPullParser.TEXT -> {
                    val txt = parser.text?.trim().orEmpty()
                    if (insideLoc && txt.isNotEmpty()) {
                        when (currentTag) {
                            "latitude" -> {
                                val v = txt.toDoubleOrNull()
                                if (v != null) {
                                    when (currentSectionPoint) {
                                        "from" -> fromLat = v
                                        "to" -> toLat = v
                                        else -> singleLat = v
                                    }
                                }
                            }
                            "longitude" -> {
                                val v = txt.toDoubleOrNull()
                                if (v != null) {
                                    when (currentSectionPoint) {
                                        "from" -> fromLon = v
                                        "to" -> toLon = v
                                        else -> singleLon = v
                                    }
                                }
                            }
                            "value" -> {
                                if (locCode.startsWith("GUID_") && txt.length <= 40) {
                                    locCode = txt
                                } else {
                                    pendingDescriptorValue = txt
                                }
                            }
                            "tpegDescriptorType" -> {
                                if (txt == "linkName" && roadName.isEmpty() && pendingDescriptorValue.isNotEmpty()) {
                                    roadName = pendingDescriptorValue
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name
                    if (tag == "from" || tag == "to") currentSectionPoint = ""
                    if (tag == "predefinedLocation" && insideLoc && parser.depth == locDepth) {
                        if (isSectionSet && fromLat != null && fromLon != null && toLat != null && toLon != null) {
                            if (isValidIberia(fromLat!!, fromLon!!) && isValidIberia(toLat!!, toLon!!)) {
                                val brg = round1(GeoMath.bearingDegrees(fromLat!!, fromLon!!, toLat!!, toLon!!))
                                val pairId = "dgt_sec_$locCode"
                                out.add(
                                    RadarPoint(
                                        externalId = "dgt:sec_start:$locCode",
                                        country = "ES",
                                        type = RadarType.SECTION_START,
                                        lat = fromLat!!,
                                        lon = fromLon!!,
                                        speedLimitKmh = 0,
                                        directionType = DirectionType.ONE_WAY,
                                        bearingDeg = brg,
                                        sectionPairId = pairId,
                                        roadName = roadName.ifBlank { null },
                                        kmPoint = null,
                                        source = "DGT"
                                    )
                                )
                                out.add(
                                    RadarPoint(
                                        externalId = "dgt:sec_end:$locCode",
                                        country = "ES",
                                        type = RadarType.SECTION_END,
                                        lat = toLat!!,
                                        lon = toLon!!,
                                        speedLimitKmh = 0,
                                        directionType = DirectionType.ONE_WAY,
                                        bearingDeg = brg,
                                        sectionPairId = pairId,
                                        roadName = roadName.ifBlank { null },
                                        kmPoint = null,
                                        source = "DGT"
                                    )
                                )
                            }
                        } else if (!isSectionSet && singleLat != null && singleLon != null && isValidIberia(singleLat!!, singleLon!!)) {
                            out.add(
                                RadarPoint(
                                    externalId = "dgt:fixed:$locCode",
                                    country = "ES",
                                    type = RadarType.FIXED,
                                    lat = singleLat!!,
                                    lon = singleLon!!,
                                    speedLimitKmh = 0,
                                    directionType = DirectionType.ALL,
                                    bearingDeg = null,
                                    sectionPairId = null,
                                    roadName = roadName.ifBlank { null },
                                    kmPoint = null,
                                    source = "DGT"
                                )
                            )
                        }
                        insideLoc = false
                    }
                    currentTag = ""
                }
            }
            event = parser.next()
        }
        return out
    }

    private fun fetchDgtInvive(): List<RadarPoint> {
        val xml = httpGet(DGT_INVIVE_XML_URL, timeoutMs = 45_000)
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser().apply { setInput(xml.reader()) }

        val out = mutableListOf<RadarPoint>()
        var insideLoc = false
        var locDepth = 0
        var locId = ""
        var directionRaw = "bothways"
        var currentPoint = ""
        var fromLat: Double? = null
        var fromLon: Double? = null
        var toLat: Double? = null
        var toLon: Double? = null
        var roadName = ""
        var pendingDescriptorValue = ""
        var currentTag = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name
                    when (currentTag) {
                        "predefinedLocation" -> {
                            if (!insideLoc) {
                                insideLoc = true
                                locDepth = parser.depth
                                locId = parser.getAttributeValue(null, "id") ?: ""
                                directionRaw = "bothways"
                                currentPoint = ""
                                fromLat = null; fromLon = null; toLat = null; toLon = null
                                roadName = ""
                            }
                        }
                        "from" -> if (insideLoc) currentPoint = "from"
                        "to" -> if (insideLoc) currentPoint = "to"
                    }
                }
                XmlPullParser.TEXT -> {
                    val txt = parser.text?.trim().orEmpty()
                    if (insideLoc && txt.isNotEmpty()) {
                        when (currentTag) {
                            "tpegDirection" -> directionRaw = txt.lowercase()
                            "latitude" -> {
                                val v = txt.toDoubleOrNull()
                                if (v != null) {
                                    if (currentPoint == "from") fromLat = v
                                    else if (currentPoint == "to") toLat = v
                                }
                            }
                            "longitude" -> {
                                val v = txt.toDoubleOrNull()
                                if (v != null) {
                                    if (currentPoint == "from") fromLon = v
                                    else if (currentPoint == "to") toLon = v
                                }
                            }
                            "value" -> pendingDescriptorValue = txt
                            "tpegDescriptorType" -> {
                                if (txt == "linkName" && roadName.isEmpty() && pendingDescriptorValue.isNotEmpty()) {
                                    roadName = pendingDescriptorValue
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name
                    if (tag == "from" || tag == "to") currentPoint = ""
                    if (tag == "predefinedLocation" && insideLoc && parser.depth == locDepth) {
                        if (fromLat != null && fromLon != null && toLat != null && toLon != null &&
                            isValidIberia(fromLat!!, fromLon!!) && isValidIberia(toLat!!, toLon!!)
                        ) {
                            val segLen = GeoMath.distanceMeters(fromLat!!, fromLon!!, toLat!!, toLon!!)
                            val brgFwd = round1(GeoMath.bearingDegrees(fromLat!!, fromLon!!, toLat!!, toLon!!))
                            out.add(
                                RadarPoint(
                                    externalId = "dgt:invive:$locId:a",
                                    country = "ES",
                                    type = RadarType.MOBILE_ZONE,
                                    lat = fromLat!!,
                                    lon = fromLon!!,
                                    speedLimitKmh = 0,
                                    directionType = DirectionType.ONE_WAY,
                                    bearingDeg = brgFwd,
                                    sectionPairId = null,
                                    roadName = roadName.ifBlank { null },
                                    kmPoint = null,
                                    source = "DGT"
                                )
                            )
                            val isBoth = directionRaw.contains("both") || directionRaw == "unknown"
                            if (isBoth && segLen >= 1500.0) {
                                val brgRev = round1(GeoMath.bearingDegrees(toLat!!, toLon!!, fromLat!!, fromLon!!))
                                out.add(
                                    RadarPoint(
                                        externalId = "dgt:invive:$locId:b",
                                        country = "ES",
                                        type = RadarType.MOBILE_ZONE,
                                        lat = toLat!!,
                                        lon = toLon!!,
                                        speedLimitKmh = 0,
                                        directionType = DirectionType.ONE_WAY,
                                        bearingDeg = brgRev,
                                        sectionPairId = null,
                                        roadName = roadName.ifBlank { null },
                                        kmPoint = null,
                                        source = "DGT"
                                    )
                                )
                            }
                        }
                        insideLoc = false
                    }
                    currentTag = ""
                }
            }
            event = parser.next()
        }
        return out
    }

    private fun fetchSctCatalunya(): List<RadarPoint> {
        val text = httpGet(SCT_TXT_URL, timeoutMs = 20_000)
        val out = mutableListOf<RadarPoint>()
        var idx = 0
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("(") || line.startsWith("Via", ignoreCase = true)) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 5) continue
            val road = parts[0]
            val pk = parts[1].replace(',', '.')
            val speed = parseSpeed(parts[2])
            val x = parts[3].replace(',', '.').toDoubleOrNull() ?: continue
            val y = parts[4].replace(',', '.').toDoubleOrNull() ?: continue
            if (x !in 250000.0..550000.0 || y !in 4450000.0..4780000.0) continue
            val (lat, lon) = GeoMath.utm31nToWgs84(x, y)
            if (!isValidIberia(lat, lon)) continue
            idx++
            out.add(
                RadarPoint(
                    externalId = "sct:$road:$pk:$idx",
                    country = "ES",
                    type = RadarType.FIXED,
                    lat = lat,
                    lon = lon,
                    speedLimitKmh = speed,
                    directionType = DirectionType.ALL,
                    bearingDeg = null,
                    sectionPairId = null,
                    roadName = road,
                    kmPoint = pk,
                    source = "SCT"
                )
            )
        }
        return out
    }

    private fun fetchOsmCountry(isoCode: String): List<RadarPoint> {
        val ql = """
            [out:json][timeout:60];
            area["ISO3166-1"="$isoCode"]["admin_level"="2"]->.a;
            (
              node["highway"="speed_camera"](area.a);
              node["enforcement"~"traffic_signals|red_light|seatbelt|seat_belt|mobile_phone|phone"](area.a);
              node["highway"="traffic_signals"]["enforcement"="yes"](area.a);
              node["man_made"="surveillance"]["surveillance:zone"="traffic"]["description"~"cintur|seatbelt|seat_belt|teléfono|telefono",i](area.a);
              node["man_made"="surveillance"]["surveillance:zone"="traffic"]["surveillance:type"="ALPR"]["operator"~"DGT|Dirección General de Tráfico",i](area.a);
              relation["type"="enforcement"]["enforcement"~"maxspeed|average_speed|traffic_signals|red_light|seatbelt|seat_belt|mobile_phone|phone"](area.a);
            );
            out body;
            >;
            out skel qt;
        """.trimIndent()
        val body = "data=" + URLEncoder.encode(ql, "UTF-8")

        var jsonText: String? = null
        var lastError: Exception? = null
        for (url in OVERPASS_URLS) {
            try {
                jsonText = httpGet(url, postBody = body, timeoutMs = 90_000)
                break
            } catch (e: Exception) {
                lastError = e
            }
        }
        val rawJson = jsonText ?: throw (lastError ?: IllegalStateException("Overpass falló"))
        val root = JSONObject(rawJson)
        val elements = root.optJSONArray("elements") ?: return emptyList()

        val nodes = HashMap<Long, JSONObject>(elements.length())
        val relations = mutableListOf<JSONObject>()
        for (i in 0 until elements.length()) {
            val el = elements.getJSONObject(i)
            when (el.optString("type")) {
                "node" -> nodes[el.getLong("id")] = el
                "relation" -> relations.add(el)
            }
        }

        val out = mutableListOf<RadarPoint>()
        val consumedDevices = HashSet<Long>()

        for (rel in relations) {
            val relId = rel.getLong("id")
            val tags = rel.optJSONObject("tags") ?: JSONObject()
            val enf = tags.optString("enforcement")
            var speed = parseSpeed(tags.optString("maxspeed"))
            val members = rel.optJSONArray("members") ?: continue

            val fromNodes = mutableListOf<JSONObject>()
            val toNodes = mutableListOf<JSONObject>()
            val deviceNodes = mutableListOf<JSONObject>()

            for (i in 0 until members.length()) {
                val m = members.getJSONObject(i)
                if (m.optString("type") != "node") continue
                val n = nodes[m.optLong("ref")] ?: continue
                when (m.optString("role")) {
                    "from" -> fromNodes.add(n)
                    "to" -> toNodes.add(n)
                    "device" -> deviceNodes.add(n)
                }
            }

            if (enf == "average_speed") {
                val startNode = fromNodes.firstOrNull() ?: deviceNodes.firstOrNull()
                val endNode = toNodes.firstOrNull() ?: deviceNodes.lastOrNull()
                if (startNode != null && endNode != null && startNode.getLong("id") != endNode.getLong("id")) {
                    deviceNodes.forEach { consumedDevices.add(it.getLong("id")) }
                    val sLat = startNode.getDouble("lat")
                    val sLon = startNode.getDouble("lon")
                    val eLat = endNode.getDouble("lat")
                    val eLon = endNode.getDouble("lon")
                    if (!isValidIberia(sLat, sLon) || !isValidIberia(eLat, eLon)) continue
                    if (speed == 0) speed = parseSpeed(startNode.optJSONObject("tags")?.optString("maxspeed"))
                    val brg = round1(GeoMath.bearingDegrees(sLat, sLon, eLat, eLon))
                    val pairId = "osm_sec_$relId"
                    val road = (tags.optString("ref").ifBlank { tags.optString("name") }).ifBlank { null }
                    out.add(
                        RadarPoint(
                            externalId = "osm:rel_start:$relId",
                            country = isoCode,
                            type = RadarType.SECTION_START,
                            lat = sLat,
                            lon = sLon,
                            speedLimitKmh = speed,
                            directionType = DirectionType.ONE_WAY,
                            bearingDeg = brg,
                            sectionPairId = pairId,
                            roadName = road,
                            kmPoint = null,
                            source = "OSM"
                        )
                    )
                    out.add(
                        RadarPoint(
                            externalId = "osm:rel_end:$relId",
                            country = isoCode,
                            type = RadarType.SECTION_END,
                            lat = eLat,
                            lon = eLon,
                            speedLimitKmh = speed,
                            directionType = DirectionType.ONE_WAY,
                            bearingDeg = brg,
                            sectionPairId = pairId,
                            roadName = road,
                            kmPoint = null,
                            source = "OSM"
                        )
                    )
                }
                continue
            }

            val target = deviceNodes.firstOrNull() ?: fromNodes.firstOrNull() ?: continue
            val tLat = target.getDouble("lat")
            val tLon = target.getDouble("lon")
            if (!isValidIberia(tLat, tLon)) continue
            consumedDevices.add(target.getLong("id"))

            val nodeTags = target.optJSONObject("tags") ?: JSONObject()
            if (speed == 0) speed = parseSpeed(nodeTags.optString("maxspeed"))

            var dirType = DirectionType.ALL
            var brg: Float? = null
            if (fromNodes.isNotEmpty() && toNodes.isNotEmpty()) {
                val f = fromNodes.first()
                val t = toNodes.first()
                if (GeoMath.distanceMeters(f.getDouble("lat"), f.getDouble("lon"), t.getDouble("lat"), t.getDouble("lon")) > 3.0) {
                    dirType = DirectionType.ONE_WAY
                    brg = round1(GeoMath.bearingDegrees(f.getDouble("lat"), f.getDouble("lon"), t.getDouble("lat"), t.getDouble("lon")))
                }
            } else if (fromNodes.isNotEmpty() && deviceNodes.isNotEmpty() && fromNodes.first().getLong("id") != deviceNodes.first().getLong("id")) {
                val f = fromNodes.first()
                val d = deviceNodes.first()
                if (GeoMath.distanceMeters(f.getDouble("lat"), f.getDouble("lon"), d.getDouble("lat"), d.getDouble("lon")) > 3.0) {
                    dirType = DirectionType.ONE_WAY
                    brg = round1(GeoMath.bearingDegrees(f.getDouble("lat"), f.getDouble("lon"), d.getDouble("lat"), d.getDouble("lon")))
                }
            }
            if (brg == null) {
                val parsed = parseOsmDirection(tags.optString("direction").ifBlank { nodeTags.optString("direction") })
                dirType = parsed.first
                brg = parsed.second
            }
            val enfLower = enf.lowercase()
            val type = when {
                enfLower.contains("seatbelt") || enfLower.contains("seat_belt") || enfLower.contains("phone") -> RadarType.SEATBELT_PHONE
                enfLower.contains("traffic_signals") || enfLower.contains("red_light") -> RadarType.RED_LIGHT
                else -> RadarType.FIXED
            }
            val road = listOf(tags.optString("ref"), nodeTags.optString("ref"), tags.optString("name"), nodeTags.optString("name"))
                .firstOrNull { it.isNotBlank() }
            out.add(
                RadarPoint(
                    externalId = "osm:rel:$relId",
                    country = isoCode,
                    type = type,
                    lat = tLat,
                    lon = tLon,
                    speedLimitKmh = speed,
                    directionType = dirType,
                    bearingDeg = brg,
                    sectionPairId = null,
                    roadName = road,
                    kmPoint = null,
                    source = "OSM"
                )
            )
        }

        for ((nid, node) in nodes) {
            if (nid in consumedDevices) continue
            val tags = node.optJSONObject("tags") ?: continue
            val isCam = tags.optString("highway") == "speed_camera"
            val enf = tags.optString("enforcement").lowercase()
            val descAll = "${tags.optString("description")} ${tags.optString("name")} ${tags.optString("note")}".lowercase()
            val op = tags.optString("operator").lowercase()
            val isRed = enf.contains("traffic_signals") || enf.contains("red_light") ||
                (tags.optString("highway") == "traffic_signals" && enf == "yes")
            val isSeatbelt = enf.contains("seatbelt") || enf.contains("seat_belt") || enf.contains("phone") ||
                (tags.optString("man_made") == "surveillance" &&
                    tags.optString("surveillance:zone") == "traffic" &&
                    (descAll.contains("cintur") || descAll.contains("seatbelt") || descAll.contains("seat_belt") ||
                        descAll.contains("teléfono") || descAll.contains("telefono") ||
                        (tags.optString("surveillance:type") == "ALPR" &&
                            (op.contains("dgt") || op.contains("tráfico") || op.contains("trafico")))))
            if (!isCam && !isRed && !isSeatbelt) continue
            val lat = node.getDouble("lat")
            val lon = node.getDouble("lon")
            if (!isValidIberia(lat, lon)) continue
            val type = when {
                isSeatbelt -> RadarType.SEATBELT_PHONE
                isRed && !isCam -> RadarType.RED_LIGHT
                else -> RadarType.FIXED
            }
            val speed = parseSpeed(tags.optString("maxspeed"))
            val (dirType, brg) = parseOsmDirection(tags.optString("direction"))
            val road = listOf(tags.optString("ref"), tags.optString("name"), tags.optString("addr:street"))
                .firstOrNull { it.isNotBlank() }
            out.add(
                RadarPoint(
                    externalId = "osm:node:$nid",
                    country = isoCode,
                    type = type,
                    lat = lat,
                    lon = lon,
                    speedLimitKmh = speed,
                    directionType = dirType,
                    bearingDeg = brg,
                    sectionPairId = null,
                    roadName = road,
                    kmPoint = null,
                    source = "OSM"
                )
            )
        }
        return out
    }

    private fun mergeAndDeduplicate(
        official: List<RadarPoint>,
        osm: List<RadarPoint>
    ): List<RadarPoint> {
        val cellSize = 0.002
        val grid = HashMap<Pair<Int, Int>, MutableList<MutableRadar>>()
        val kept = ArrayList<MutableRadar>(official.size + osm.size)

        fun key(lat: Double, lon: Double) = Pair(floor(lat / cellSize).toInt(), floor(lon / cellSize).toInt())
        fun nearby(lat: Double, lon: Double): List<MutableRadar> {
            val (cx, cy) = key(lat, lon)
            val res = mutableListOf<MutableRadar>()
            for (dx in -1..1) for (dy in -1..1) {
                grid[Pair(cx + dx, cy + dy)]?.let { res.addAll(it) }
            }
            return res
        }

        fun add(r: RadarPoint) {
            val m = MutableRadar(r)
            kept.add(m)
            grid.getOrPut(key(r.lat, r.lon)) { mutableListOf() }.add(m)
        }

        for (r in official) {
            var dup = false
            for (ex in nearby(r.lat, r.lon)) {
                if (ex.point.type != r.type) continue
                val maxDup = if (r.type == RadarType.MOBILE_ZONE) 250.0 else 50.0
                if (GeoMath.distanceMeters(ex.point.lat, ex.point.lon, r.lat, r.lon) <= maxDup) {
                    val exBrg = ex.point.bearingDeg
                    val rBrg = r.bearingDeg
                    if (exBrg != null && rBrg != null && GeoMath.angleDiffDegrees(exBrg, rBrg) > 90f) {
                        continue
                    }
                    ex.point = ex.point.copy(
                        speedLimitKmh = if (ex.point.speedLimitKmh == 0) r.speedLimitKmh else ex.point.speedLimitKmh,
                        roadName = ex.point.roadName ?: r.roadName,
                        kmPoint = ex.point.kmPoint ?: r.kmPoint
                    )
                    dup = true
                    break
                }
            }
            if (!dup) add(r)
        }

        val skippedPairs = HashSet<String>()
        for (r in osm) {
            if (r.type == RadarType.SECTION_START && r.sectionPairId != null) {
                for (ex in nearby(r.lat, r.lon)) {
                    if (ex.point.type == RadarType.SECTION_START &&
                        GeoMath.distanceMeters(ex.point.lat, ex.point.lon, r.lat, r.lon) <= 120.0
                    ) {
                        if (ex.point.speedLimitKmh == 0 && r.speedLimitKmh > 0) {
                            ex.point = ex.point.copy(speedLimitKmh = r.speedLimitKmh)
                        }
                        skippedPairs.add(r.sectionPairId)
                        break
                    }
                }
            }
        }

        for (r in osm) {
            if (r.sectionPairId != null && r.sectionPairId in skippedPairs) continue
            var matched = false
            for (ex in nearby(r.lat, r.lon)) {
                if (ex.point.type != r.type) continue
                val dist = GeoMath.distanceMeters(ex.point.lat, ex.point.lon, r.lat, r.lon)
                val threshold = if (ex.point.source == "DGT" || ex.point.source == "SCT") 75.0 else 45.0
                if (dist <= threshold) {
                    val exBrg = ex.point.bearingDeg
                    val rBrg = r.bearingDeg
                    if (exBrg != null && rBrg != null && GeoMath.angleDiffDegrees(exBrg, rBrg) > 100f) {
                        continue
                    }
                    ex.point = ex.point.copy(
                        speedLimitKmh = if (ex.point.speedLimitKmh == 0) r.speedLimitKmh else ex.point.speedLimitKmh,
                        directionType = if (ex.point.bearingDeg == null && r.bearingDeg != null) r.directionType else ex.point.directionType,
                        bearingDeg = ex.point.bearingDeg ?: r.bearingDeg,
                        roadName = ex.point.roadName ?: r.roadName
                    )
                    matched = true
                    break
                }
            }
            if (!matched) add(r)
        }

        val pairSpeeds = HashMap<String, Int>()
        for (m in kept) {
            val pid = m.point.sectionPairId
            if (pid != null && m.point.speedLimitKmh > 0) pairSpeeds[pid] = m.point.speedLimitKmh
        }
        return kept.map { m ->
            val pid = m.point.sectionPairId
            if (pid != null && m.point.speedLimitKmh == 0 && pairSpeeds.containsKey(pid)) {
                m.point.copy(speedLimitKmh = pairSpeeds[pid]!!)
            } else {
                m.point
            }
        }
    }

    private data class MutableRadar(var point: RadarPoint)

    private fun parseSpeed(raw: String?): Int {
        if (raw.isNullOrBlank()) return 0
        val m = Regex("\\d+").find(raw) ?: return 0
        val v = m.value.toIntOrNull() ?: return 0
        return if (v in 10..150) v else 0
    }

    private fun parseOsmDirection(raw: String?): Pair<DirectionType, Float?> {
        if (raw.isNullOrBlank()) return Pair(DirectionType.ALL, null)
        val cardinals = mapOf(
            "N" to 0f, "NNE" to 22.5f, "NE" to 45f, "ENE" to 67.5f,
            "E" to 90f, "ESE" to 112.5f, "SE" to 135f, "SSE" to 157.5f,
            "S" to 180f, "SSW" to 202.5f, "SW" to 225f, "WSW" to 247.5f,
            "W" to 270f, "WNW" to 292.5f, "NW" to 315f, "NNW" to 337.5f
        )
        val angles = raw.uppercase().split(';', ',').mapNotNull { part ->
            val p = part.trim()
            cardinals[p] ?: p.toFloatOrNull()?.let { ((it % 360f) + 360f) % 360f }
        }
        if (angles.isEmpty()) return Pair(DirectionType.ALL, null)
        if (angles.size >= 2 && abs(GeoMath.angleDiffDegrees(angles[0], angles[1]) - 180f) <= 30f) {
            return Pair(DirectionType.BI_DIRECTIONAL, round1(angles[0]))
        }
        return Pair(DirectionType.ONE_WAY, round1(angles[0]))
    }

    private fun isValidIberia(lat: Double, lon: Double): Boolean {
        val mainland = lat in 35.0..44.5 && lon in -10.5..5.0
        val islands = lat in 27.0..40.5 && lon in -32.0..-13.0
        return mainland || islands
    }

    private fun round1(v: Float): Float = (round(v * 10f) / 10f)
}
