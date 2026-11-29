package com.ts10.inspector.environment

import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

/**
 * Señales que OSM guarda como nodos sobre la vía. Los radares solo se conservan en los países de
 * [SPEED_CAMERA_WARNING_COUNTRIES]: en Alemania, Francia, Suiza y otros avisar de ellos es ilegal.
 */
internal enum class RoadFeatureKind {
    ROUNDABOUT,
    STOP,
    GIVE_WAY,
    TRAFFIC_SIGNALS,
    LEVEL_CROSSING,
    PEDESTRIAN_CROSSING,
    TRAFFIC_CALMING,
    SPEED_CAMERA,
}

/**
 * Países (ISO 3166-1) donde una app de navegación puede avisar de radares fijos. Lista cerrada a
 * propósito: un país desconocido o no incluido nunca los muestra.
 */
internal val SPEED_CAMERA_WARNING_COUNTRIES = setOf("ES", "PT", "IT", "NL", "PL", "GB", "IE")

internal fun speedCameraWarningsAllowed(countryCode: String?): Boolean =
    countryCode?.uppercase(Locale.ROOT) in SPEED_CAMERA_WARNING_COUNTRIES

/** Quita los radares si en [countryCode] no se puede avisar de ellos. */
internal fun List<OsmRoadNode>.forCountry(countryCode: String?): List<OsmRoadNode> =
    if (speedCameraWarningsAllowed(countryCode)) this else filter { it.kind != RoadFeatureKind.SPEED_CAMERA }

/** País de la respuesta de Overpass (`is_in` + `area[admin_level=2]`), si viene. */
internal fun parseOsmCountryCode(json: String): String? {
    val elements = JSONObject(json).optJSONArray("elements") ?: return null
    for (index in 0 until elements.length()) {
        val element = elements.optJSONObject(index) ?: continue
        if (element.optString("type") != "area") continue
        val code = element.optJSONObject("tags")?.optString("ISO3166-1")?.trim()?.uppercase(Locale.ROOT)
        if (code != null && code.length == 2) return code
    }
    return null
}

internal data class OsmRoadNode(
    val id: Long,
    val kind: RoadFeatureKind,
    val coordinate: OsmCoordinate,
    val tags: Map<String, String>,
)

internal data class UpcomingRoadFeature(
    val kind: RoadFeatureKind,
    val distanceMeters: Double,
    /** Distingue cada medición: la cuenta atrás de la pantalla empieza de nuevo con ella. */
    val measuredAtMs: Long = 0L,
)

internal const val ROAD_FEATURE_LOOKAHEAD_METERS = 300.0

/** Distancia a la que se empieza a mostrar cada señal; la rotonda se anuncia antes. */
internal fun roadFeatureNoticeMeters(kind: RoadFeatureKind): Double = when (kind) {
    RoadFeatureKind.ROUNDABOUT -> 250.0
    RoadFeatureKind.LEVEL_CROSSING -> 250.0
    RoadFeatureKind.STOP, RoadFeatureKind.GIVE_WAY, RoadFeatureKind.TRAFFIC_SIGNALS -> 180.0
    RoadFeatureKind.PEDESTRIAN_CROSSING, RoadFeatureKind.TRAFFIC_CALMING -> 120.0
    RoadFeatureKind.SPEED_CAMERA -> ROAD_FEATURE_LOOKAHEAD_METERS
}

internal fun roadFeatureKind(tags: Map<String, String>): RoadFeatureKind? {
    if (tags["railway"] == "level_crossing") return RoadFeatureKind.LEVEL_CROSSING
    when (tags["highway"]) {
        "mini_roundabout" -> return RoadFeatureKind.ROUNDABOUT
        "stop" -> return RoadFeatureKind.STOP
        "give_way" -> return RoadFeatureKind.GIVE_WAY
        "traffic_signals" -> return RoadFeatureKind.TRAFFIC_SIGNALS
        "speed_camera" -> return RoadFeatureKind.SPEED_CAMERA
        "crossing" -> {
            val crossing = tags["crossing"]?.lowercase(Locale.ROOT)
            if (crossing == "traffic_signals") return RoadFeatureKind.TRAFFIC_SIGNALS
            val markings = tags["crossing:markings"]?.lowercase(Locale.ROOT)
            // Los pasos sin marcar abundan en ciudad y no llevan señal: solo se avisa de los pintados.
            if (crossing in setOf("marked", "zebra", "uncontrolled") ||
                (tags["crossing_ref"] == "zebra") || (markings != null && markings != "no")
            ) {
                return RoadFeatureKind.PEDESTRIAN_CROSSING
            }
        }
    }
    if (tags["traffic_calming"]?.lowercase(Locale.ROOT) in setOf("bump", "hump", "table", "cushion", "yes")) {
        return RoadFeatureKind.TRAFFIC_CALMING
    }
    return null
}

internal fun parseOsmRoadNodes(json: String): List<OsmRoadNode> {
    val elements = JSONObject(json).optJSONArray("elements") ?: return emptyList()
    return buildList {
        for (index in 0 until elements.length()) {
            val element = elements.optJSONObject(index) ?: continue
            if (element.optString("type") != "node" || !element.has("lat") || !element.has("lon")) continue
            val tagsJson = element.optJSONObject("tags") ?: continue
            val tags = buildMap {
                val keys = tagsJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, tagsJson.optString(key))
                }
            }
            val kind = roadFeatureKind(tags) ?: continue
            add(OsmRoadNode(
                element.optLong("id"), kind,
                OsmCoordinate(element.optDouble("lat"), element.optDouble("lon")), tags,
            ))
        }
    }
}

/** Nodos con señal del XML de la API oficial de OSM (respaldo de Overpass). */
internal fun parseOsmMapNodes(xml: String): List<OsmRoadNode> {
    val result = ArrayList<OsmRoadNode>()
    var id: Long? = null
    var coordinate: OsmCoordinate? = null
    var tags = LinkedHashMap<String, String>()
    val handler = object : DefaultHandler() {
        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            when (qName) {
                "node" -> {
                    id = attributes.getValue("id")?.toLongOrNull()
                    val latitude = attributes.getValue("lat")?.toDoubleOrNull()
                    val longitude = attributes.getValue("lon")?.toDoubleOrNull()
                    coordinate = if (latitude != null && longitude != null) OsmCoordinate(latitude, longitude) else null
                    tags = LinkedHashMap()
                }
                "tag" -> if (id != null) {
                    val key = attributes.getValue("k")
                    val value = attributes.getValue("v")
                    if (key != null && value != null) tags[key] = value
                }
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            if (qName != "node") return
            val nodeId = id
            val point = coordinate
            if (nodeId != null && point != null) {
                roadFeatureKind(tags)?.let { result += OsmRoadNode(nodeId, it, point, tags.toMap()) }
            }
            id = null
        }
    }
    val factory = SAXParserFactory.newInstance().apply {
        isNamespaceAware = false
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    }
    factory.newSAXParser().xmlReader.apply { contentHandler = handler }
        .parse(InputSource(StringReader(xml)))
    return result
}

private const val NODE_ON_PATH_METERS = 4.0
/** OSM admite el radar en la vía o junto a ella, en el arcén. */
private const val CAMERA_BESIDE_PATH_METERS = 15.0
private const val JOIN_METERS = 3.0
private const val MAX_CONTINUATION_DEGREES = 50.0
private const val MAX_PATH_PIECES = 8
/** Un STOP o ceda sin `direction` solo vale si está justo antes del cruce al que se llega. */
private const val UNDIRECTED_YIELD_BEFORE_END_METERS = 30.0

private fun OsmRoadWay.isRoundaboutWay(): Boolean = tags["junction"] in setOf("roundabout", "circular")

/**
 * Recorre la geometría de OSM por delante del coche (la vía actual y las que la continúan casi
 * rectas) y devuelve la primera señal aplicable: la entrada a una rotonda o un nodo con señal.
 * Antes la rotonda solo se veía con la vía emparejada ya dentro de ella, es decir, tarde.
 */
internal fun findUpcomingRoadFeature(
    ways: List<OsmRoadWay>,
    nodes: List<OsmRoadNode>,
    way: OsmRoadWay,
    segmentIndex: Int,
    forward: Boolean,
    latitude: Double,
    longitude: Double,
    maxDistanceMeters: Double = ROAD_FEATURE_LOOKAHEAD_METERS,
): UpcomingRoadFeature? {
    // Dentro de la rotonda la salida es desconocida y ya se muestra su propia señal.
    if (way.isRoundaboutWay() || way.geometry.size < 2) return null
    val lastSegment = way.geometry.size - 2
    val index = segmentIndex.coerceIn(0, lastSegment)
    var points = buildList {
        add(OsmCoordinate(latitude, longitude))
        if (forward) addAll(way.geometry.subList(index + 1, way.geometry.size))
        else addAll(way.geometry.subList(0, index + 1).asReversed())
    }
    var current = way
    var currentForward = forward
    var travelled = 0.0
    val visited = hashSetOf(way.id)
    repeat(MAX_PATH_PIECES) {
        val pieceLength = points.zipWithNext().sumOf { (a, b) -> approximateMeters(a, b) }
        val pieceEnd = points.last()
        val roundaboutAtEnd = ways.any { it.id != current.id && it.isRoundaboutWay() &&
            it.geometry.any { point -> approximateMeters(point, pieceEnd) <= JOIN_METERS } }
        var along = 0.0
        for ((from, to) in points.zipWithNext()) {
            val segmentLength = approximateMeters(from, to)
            val hit = nodes
                .mapNotNull { node ->
                    val tolerance = if (node.kind == RoadFeatureKind.SPEED_CAMERA) CAMERA_BESIDE_PATH_METERS else NODE_ON_PATH_METERS
                    val offset = projectOnSegment(node.coordinate, from, to, tolerance) ?: return@mapNotNull null
                    val nodeAlong = along + offset * segmentLength
                    val toEnd = pieceLength - nodeAlong
                    // El ceda de la entrada a una rotonda no tapa la señal de la propia rotonda.
                    val entryYield = roundaboutAtEnd && toEnd <= UNDIRECTED_YIELD_BEFORE_END_METERS &&
                        node.kind in setOf(RoadFeatureKind.GIVE_WAY, RoadFeatureKind.STOP)
                    val distance = travelled + nodeAlong
                    // Una señal aún lejana para avisar no oculta otra más importante detrás.
                    node.takeIf {
                        !entryYield && distance <= roadFeatureNoticeMeters(it.kind) &&
                            appliesToTravel(it, currentForward, bearing(from, to), toEnd)
                    }?.let { it to distance }
                }
                .minByOrNull { it.second }
            if (hit != null) {
                val (node, distance) = hit
                return if (distance <= maxDistanceMeters) UpcomingRoadFeature(node.kind, distance) else null
            }
            along += segmentLength
            if (travelled + along > maxDistanceMeters) return null
        }
        travelled += pieceLength
        if (roundaboutAtEnd) {
            return UpcomingRoadFeature(RoadFeatureKind.ROUNDABOUT, travelled)
                .takeIf { travelled <= min(maxDistanceMeters, roadFeatureNoticeMeters(RoadFeatureKind.ROUNDABOUT)) }
        }
        val incoming = bearing(points[points.size - 2], pieceEnd)
        val next = continuation(ways, current, pieceEnd, incoming, visited) ?: return null
        visited += next.way.id
        current = next.way
        currentForward = next.forward
        points = next.points
    }
    return null
}

private data class Continuation(val way: OsmRoadWay, val forward: Boolean, val points: List<OsmCoordinate>)

private fun continuation(
    ways: List<OsmRoadWay>,
    current: OsmRoadWay,
    junction: OsmCoordinate,
    incomingBearing: Double,
    visited: Set<Long>,
): Continuation? {
    var best: Continuation? = null
    var bestScore = Double.MAX_VALUE
    for (candidate in ways) {
        if (candidate.id in visited || candidate.isRoundaboutWay()) continue
        val oneway = effectiveOneway(candidate.tags)
        val geometry = candidate.geometry
        geometry.forEachIndexed { index, point ->
            if (approximateMeters(point, junction) > JOIN_METERS) return@forEachIndexed
            for (forward in listOf(true, false)) {
                if ((forward && (index >= geometry.lastIndex || oneway < 0)) ||
                    (!forward && (index <= 0 || oneway > 0))) continue
                val nextPoint = geometry[if (forward) index + 1 else index - 1]
                val turn = angularDifferenceDegrees(incomingBearing, bearing(point, nextPoint))
                if (turn > MAX_CONTINUATION_DEGREES) continue
                val score = turn - if (samePhysicalRoad(current.tags, candidate.tags)) 15.0 else 0.0
                if (score < bestScore) {
                    bestScore = score
                    best = Continuation(
                        candidate, forward,
                        if (forward) geometry.subList(index, geometry.size)
                        else geometry.subList(0, index + 1).asReversed(),
                    )
                }
            }
        }
    }
    return best
}

private fun appliesToTravel(
    node: OsmRoadNode,
    forwardOnWay: Boolean,
    travelBearing: Double,
    metersToPieceEnd: Double,
): Boolean {
    val direction = (node.tags["direction"] ?: node.tags["traffic_signals:direction"] ?: node.tags["traffic_sign:direction"])
        ?.trim()?.lowercase(Locale.ROOT)
    when (direction) {
        "forward" -> return forwardOnWay
        "backward" -> return !forwardOnWay
        "both", "all" -> return true
    }
    direction?.toDoubleOrNull()?.let { degrees ->
        // El valor numérico es hacia donde mira la señal: de cara a quien circula hacia ella.
        return angularDifferenceDegrees(travelBearing, normalizeDegrees(degrees + 180.0)) <= 60.0
    }
    if (node.kind == RoadFeatureKind.STOP || node.kind == RoadFeatureKind.GIVE_WAY) {
        return metersToPieceEnd <= UNDIRECTED_YIELD_BEFORE_END_METERS
    }
    return true
}

/** Fracción 0..1 del segmento en la que cae [point] si está a menos de [toleranceMeters]. */
private fun projectOnSegment(
    point: OsmCoordinate,
    start: OsmCoordinate,
    end: OsmCoordinate,
    toleranceMeters: Double,
): Double? {
    val latitudeScale = 111_320.0
    val longitudeScale = latitudeScale * cos(Math.toRadians(point.latitude))
    val ax = (start.longitude - point.longitude) * longitudeScale
    val ay = (start.latitude - point.latitude) * latitudeScale
    val dx = (end.longitude - start.longitude) * longitudeScale
    val dy = (end.latitude - start.latitude) * latitudeScale
    val lengthSquared = dx * dx + dy * dy
    if (lengthSquared <= 0.001) return null
    val raw = (-ax * dx - ay * dy) / lengthSquared
    // El nodo justo en el inicio pertenece al tramo anterior (o ya se ha pasado).
    if (raw <= 0.0 || raw > 1.0) return null
    return raw.takeIf { hypot(ax + raw * dx, ay + raw * dy) <= toleranceMeters }
}

private fun bearing(start: OsmCoordinate, end: OsmCoordinate): Double {
    val meanLatitude = Math.toRadians((start.latitude + end.latitude) / 2.0)
    val dx = (end.longitude - start.longitude) * cos(meanLatitude)
    val dy = end.latitude - start.latitude
    return normalizeDegrees(Math.toDegrees(atan2(dx, dy)))
}

private fun normalizeDegrees(value: Double): Double = (value % 360.0 + 360.0) % 360.0

private fun angularDifferenceDegrees(first: Double, second: Double): Double {
    val difference = kotlin.math.abs(normalizeDegrees(first) - normalizeDegrees(second))
    return if (difference > 180.0) 360.0 - difference else difference
}
