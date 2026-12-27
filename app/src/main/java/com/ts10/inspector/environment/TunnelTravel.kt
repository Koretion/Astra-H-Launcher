package com.ts10.inspector.environment

import kotlin.math.atan2
import kotlin.math.cos

/** El GPS suele perderse un poco antes de la boca, según los metros que ya había recorrido. */
private const val TUNNEL_AHEAD_METERS = 150.0
/** Al salir, el receptor tarda unos segundos en volver a dar posición. */
private const val TUNNEL_EXIT_METERS = 400.0
/** Túnel cuyo final no está en los datos descargados. */
private const val TUNNEL_UNKNOWN_END_METERS = 3_000.0
private const val SHARED_NODE_METERS = 1.0
private const val MAX_JUNCTION_ANGLE = 60.0

internal data class RoadTravel(
    val position: OsmCoordinate,
    val bearing: Float,
    val way: OsmRoadWay,
    /** Hay un túnel en este punto del recorrido o muy cerca. */
    val nearTunnel: Boolean,
)

internal fun isTunnel(tags: Map<String, String>): Boolean =
    tags["tunnel"]?.let { it != "no" && it != "building_passage" } == true || tags["covered"] == "yes"

private class Leg(
    val from: OsmCoordinate,
    val to: OsmCoordinate,
    val way: OsmRoadWay,
    val start: Double,
) {
    val length = approximateMeters(from, to)
    val end get() = start + length
}

/**
 * Dónde está el coche tras recorrer [meters] desde [position] siguiendo la carretera, para cuando no
 * hay GPS. En los empalmes continúa por la misma vía o, si no, por la más recta. Null si [startWay]
 * no sirve de partida.
 */
internal fun travelAlongRoad(
    ways: List<OsmRoadWay>,
    startWay: OsmRoadWay,
    position: OsmCoordinate,
    bearingDegrees: Float,
    meters: Double,
): RoadTravel? {
    val legs = ArrayList<Leg>()
    val wanted = meters + TUNNEL_AHEAD_METERS
    val visited = hashSetOf(startWay.id)
    val nearest = nearestSegment(startWay.geometry, position.latitude, position.longitude) ?: return null
    val oneway = effectiveOneway(startWay.tags)
    val forward = if (oneway != 0) oneway > 0 else angularDifference(bearingDegrees.toDouble(), nearest.bearingDegrees) <= 90.0
    val index = nearest.segmentIndex
    var from = projectOnSegment(startWay.geometry[index], startWay.geometry[index + 1], position)
    var way = startWay
    var points = if (forward) startWay.geometry.drop(index + 1) else startWay.geometry.take(index + 1).reversed()
    var total = 0.0
    while (true) {
        for (point in points) {
            val leg = Leg(from, point, way, total)
            if (leg.length > 0.0) legs += leg
            total = leg.end
            from = point
            if (total >= wanted) break
        }
        if (total >= wanted || legs.isEmpty()) break
        val next = nextWay(ways, way, from, bearingBetween(legs.last().from, legs.last().to), visited) ?: break
        way = next.first
        points = next.second
        visited += way.id
    }
    val last = legs.lastOrNull() ?: return null
    val current = legs.firstOrNull { it.end >= meters } ?: last
    val fraction = ((meters - current.start) / current.length).coerceIn(0.0, 1.0)
    val beyondKnown = meters - last.end
    return RoadTravel(
        position = OsmCoordinate(
            current.from.latitude + (current.to.latitude - current.from.latitude) * fraction,
            current.from.longitude + (current.to.longitude - current.from.longitude) * fraction,
        ),
        bearing = bearingBetween(current.from, current.to).toFloat(),
        way = current.way,
        nearTunnel = if (beyondKnown > 0.0 && isTunnel(last.way.tags)) {
            beyondKnown <= TUNNEL_UNKNOWN_END_METERS
        } else {
            legs.any {
                isTunnel(it.way.tags) && it.start <= meters + TUNNEL_AHEAD_METERS && it.end >= meters - TUNNEL_EXIT_METERS
            }
        },
    )
}

/** La vía que continúa en [node] y sus puntos siguientes en el sentido de la marcha. */
private fun nextWay(
    ways: List<OsmRoadWay>,
    current: OsmRoadWay,
    node: OsmCoordinate,
    bearing: Double,
    visited: Set<Long>,
): Pair<OsmRoadWay, List<OsmCoordinate>>? = ways.asSequence()
    .filter { it.id !in visited }
    .flatMap { way ->
        val at = way.geometry.indexOfFirst { approximateMeters(it, node) <= SHARED_NODE_METERS }
        val oneway = effectiveOneway(way.tags)
        sequence {
            if (at < 0) return@sequence
            if (oneway >= 0) yield(way to way.geometry.drop(at + 1))
            if (oneway <= 0) yield(way to way.geometry.take(at).reversed())
        }
    }
    .filter { (_, points) -> points.isNotEmpty() }
    .map { option -> option to angularDifference(bearing, bearingBetween(node, option.second.first())) }
    .filter { (_, angle) -> angle <= MAX_JUNCTION_ANGLE }
    .minByOrNull { (option, angle) ->
        angle + (if (samePhysicalRoad(current.tags, option.first.tags)) 0.0 else 25.0) +
            (if (current.tags["highway"] == option.first.tags["highway"]) 0.0 else 15.0)
    }
    ?.first

private fun projectOnSegment(start: OsmCoordinate, end: OsmCoordinate, point: OsmCoordinate): OsmCoordinate {
    val scale = cos(Math.toRadians(start.latitude))
    val dx = (end.longitude - start.longitude) * scale
    val dy = end.latitude - start.latitude
    val lengthSquared = dx * dx + dy * dy
    if (lengthSquared == 0.0) return start
    val t = (((point.longitude - start.longitude) * scale * dx + (point.latitude - start.latitude) * dy) / lengthSquared)
        .coerceIn(0.0, 1.0)
    return OsmCoordinate(
        start.latitude + (end.latitude - start.latitude) * t,
        start.longitude + (end.longitude - start.longitude) * t,
    )
}

private fun bearingBetween(from: OsmCoordinate, to: OsmCoordinate): Double {
    val dx = (to.longitude - from.longitude) * cos(Math.toRadians(from.latitude))
    return (Math.toDegrees(atan2(dx, to.latitude - from.latitude)) + 360.0) % 360.0
}

/**
 * Túneles de los alrededores y las vías que empalman con ellos. Se piden aparte y con antelación:
 * dentro no hay posición con la que consultar y a menudo tampoco datos.
 */
internal fun buildOsmTunnelQuery(latitude: Double, longitude: Double, radiusMeters: Int): String {
    val around = "around:$radiusMeters,${formatCoordinate(latitude)},${formatCoordinate(longitude)}"
    val roads = "[\"highway\"~\"^(motorway|trunk|primary|secondary|tertiary|unclassified|residential)(_link)?$\"]"
    return """
        [out:json][timeout:8][maxsize:8388608];
        way($around)$roads["tunnel"]["tunnel"!~"^(no|building_passage)$"];
        node(w);
        way(bn)$roads;
        out tags geom;
    """.trimIndent()
}
