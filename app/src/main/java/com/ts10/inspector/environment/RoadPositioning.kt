package com.ts10.inspector.environment

import kotlin.math.cos
import kotlin.math.sin

/** Retraso propio del filtro del GPS, además de la antigüedad con la que llega cada posición. */
private const val GPS_FILTER_DELAY_MS = 500L
private const val MAX_PROJECTION_MS = 2_000L
/** De la antena al morro del coche. */
private const val ANTENNA_TO_FRONT_METERS = 2.0
private const val HELD_BEARING_MAX_METERS = 15.0

/** Avanza [position] por el rumbo lo que el coche ha recorrido desde que se midió. */
internal fun projectRoadPosition(
    position: OsmCoordinate,
    bearingDegrees: Float?,
    speedMetersPerSecond: Float,
    ageMs: Long,
): OsmCoordinate {
    if (bearingDegrees == null || speedMetersPerSecond <= 0f) return position
    val elapsedMs = (ageMs.coerceAtLeast(0L) + GPS_FILTER_DELAY_MS).coerceAtMost(MAX_PROJECTION_MS)
    val meters = speedMetersPerSecond * elapsedMs / 1_000.0
    return aheadOnRoad(position, bearingDegrees, meters.toFloat())
}

/** Punto a [meters] de [position] en el rumbo dado, o la misma posición si no hay rumbo. */
internal fun aheadOnRoad(position: OsmCoordinate, bearingDegrees: Float?, meters: Float): OsmCoordinate {
    if (bearingDegrees == null) return position
    val bearing = Math.toRadians(bearingDegrees.toDouble())
    return OsmCoordinate(
        position.latitude + meters * cos(bearing) / 111_320.0,
        position.longitude + meters * sin(bearing) / (111_320.0 * cos(Math.toRadians(position.latitude))),
    )
}

/**
 * Metros entre la antena y el nodo de OSM cuando el morro llega a la señal: el nodo de una rotonda
 * está en el eje del anillo y el de un paso de peatones o a nivel, en su centro.
 */
internal fun roadFeatureLeadMeters(kind: RoadFeatureKind): Double = ANTENNA_TO_FRONT_METERS + when (kind) {
    RoadFeatureKind.ROUNDABOUT -> 5.0
    RoadFeatureKind.PEDESTRIAN_CROSSING, RoadFeatureKind.LEVEL_CROSSING -> 3.0
    else -> 0.0
}

/**
 * Conserva el rumbo al detenerse. Sin él se suponía el sentido de dibujo de la vía y, en los
 * semáforos y cedas, la señal desaparecía o se buscaba hacia atrás.
 */
internal class HeldBearing {
    private var bearing: Float? = null
    private var position: OsmCoordinate? = null

    fun resolve(measured: Float?, current: OsmCoordinate): Float? {
        if (measured != null) {
            bearing = measured
            position = current
            return measured
        }
        if (position?.let { approximateMeters(it, current) > HELD_BEARING_MAX_METERS } == true) reset()
        return bearing
    }

    fun reset() {
        bearing = null
        position = null
    }
}
