package com.ts10.inspector.vehicle3d

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Coloca los objetos detectados sobre la carretera dibujada. En la TS10 los coches se veían fuera
 * de los carriles, pegados y unos encima de otros: la distancia sale de una estimación monocular
 * (todos los cercanos caían en la distancia mínima) y el tracker a veces da dos pistas al mismo
 * coche. Aquí:
 * - lo que queda más de medio carril fuera de la calzada (vía paralela, aparcados, acera) no se
 *   dibuja; los peatones sí pueden estar en el arcén;
 * - los vehículos se centran en su carril, como circulan de verdad;
 * - los parados (aparcados, en el arcén) se admiten algo más fuera y, si lo están, se dejan en el
 *   arcén; en el carril propio no se apagan, porque son un obstáculo;
 * - los que vienen de frente pueden ocupar el carril contrario, a la izquierda de los nuestros;
 * - lo que está en nuestro carril y llegaría en menos de [DANGER_TTC_SECONDS] se marca como riesgo;
 * - en cada carril, de cerca a lejos, se descartan duplicados y se deja un hueco mínimo detrás
 *   del vehículo anterior para que no se solapen.
 */
internal fun arrangeRoadObjects(
    objects: List<Vehicle3dRoadObject>,
    /** Carriles OSM en el sentido de la marcha; 0 si no se conocen. */
    roadLanes: Int,
    /** Carril del coche contado desde la derecha. */
    laneFromRight: Int,
    /** La vía tiene sentido contrario a la izquierda. */
    twoWay: Boolean = false,
): List<Vehicle3dRoadObject> {
    val (leftmost, rightmost) = if (roadLanes > 0) {
        val own = laneFromRight.coerceIn(0, roadLanes - 1)
        -(roadLanes - 1 - own) to own
    } else {
        -UNKNOWN_ROAD_SIDE_LANES to UNKNOWN_ROAD_SIDE_LANES
    }
    val placed = objects.mapNotNull { item ->
        val person = item.kind == Vehicle3dRoadObjectKind.PERSON
        val margin = if (person || item.stationary) PERSON_SHOULDER_LANES else OFF_ROAD_LANES
        val leftmostOf = if (item.oncoming && twoWay && roadLanes > 0) leftmost - 1 else leftmost
        if (item.lateralLanes < leftmostOf - margin || item.lateralLanes > rightmost + margin) return@mapNotNull null
        if (person) return@mapNotNull item
        if (item.stationary && item.lateralLanes > rightmost + SHOULDER_THRESHOLD_LANES) {
            return@mapNotNull item.copy(lateralLanes = rightmost + SHOULDER_LANES, egoLane = false)
        }
        if (item.stationary && item.lateralLanes < leftmost - SHOULDER_THRESHOLD_LANES) {
            return@mapNotNull item.copy(lateralLanes = leftmost - SHOULDER_LANES, egoLane = false)
        }
        val lane = item.lateralLanes.roundToInt().coerceIn(leftmostOf, rightmost)
        item.copy(lateralLanes = lane.toFloat(), egoLane = lane == 0, stationary = item.stationary && lane != 0)
    }
    return placed.groupBy { it.lateralLanes.roundToInt() }.flatMap { (_, inLane) ->
        var previous: Vehicle3dRoadObject? = null
        var previousRawAhead = 0f
        inLane.sortedBy { it.aheadMeters }.mapNotNull { item ->
            val last = previous
            if (last == null) {
                previous = item
                previousRawAhead = item.aheadMeters
                return@mapNotNull item
            }
            // Dos pistas casi en el mismo punto son el mismo vehículo visto dos veces.
            if (abs(item.aheadMeters - previousRawAhead) < DUPLICATE_METERS && item.kind == last.kind) {
                return@mapNotNull null
            }
            previousRawAhead = item.aheadMeters
            // aheadMeters mide hasta la cara cercana: el siguiente empieza tras la cola del anterior.
            val minAhead = last.aheadMeters + lengthOf(last) + GAP_METERS
            val moved = if (item.aheadMeters < minAhead) item.copy(aheadMeters = minAhead) else item
            previous = moved
            moved
        }
    }.map { item -> if (item.egoLane && collisionRisk(item)) item.copy(danger = true) else item }
}

/**
 * Deja solo el obstáculo más cercano del carril propio. Con ~1 detección por segundo en la TS10,
 * los demás coches se pintaban saltando o desplazados; el de delante es el único útil y el que
 * lleva el aviso de riesgo.
 */
internal fun nearestAhead(objects: List<Vehicle3dRoadObject>): List<Vehicle3dRoadObject> =
    listOfNotNull(objects.filter { it.egoLane }.minByOrNull { it.aheadMeters })

/** Tiempo hasta alcanzarlo al ritmo de acercamiento medido, sin depender de los avisos de la cámara. */
internal fun collisionRisk(item: Vehicle3dRoadObject): Boolean {
    if (item.kind == Vehicle3dRoadObjectKind.PERSON && item.aheadMeters > DANGER_PERSON_METERS) return false
    if (item.closingMps > -DANGER_MIN_CLOSING_MPS) return false
    return item.aheadMeters / -item.closingMps < DANGER_TTC_SECONDS
}

private fun lengthOf(item: Vehicle3dRoadObject): Float = ROAD_OBJECT_LENGTH[item.kind] ?: 4.3f

private const val UNKNOWN_ROAD_SIDE_LANES = 2
private const val OFF_ROAD_LANES = 0.6f
private const val PERSON_SHOULDER_LANES = 1.2f
private const val SHOULDER_THRESHOLD_LANES = 0.5f
/** Centro de un coche aparcado junto al borde, en anchos de carril desde el último carril. */
private const val SHOULDER_LANES = 0.85f
private const val DUPLICATE_METERS = 1.5f
internal const val DANGER_TTC_SECONDS = 2f
/** Por debajo, el ruido de la distancia daría falsos avisos. */
private const val DANGER_MIN_CLOSING_MPS = 1.5f
private const val DANGER_PERSON_METERS = 25f
private const val GAP_METERS = 1.5f
