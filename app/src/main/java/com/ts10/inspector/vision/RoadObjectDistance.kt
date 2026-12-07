package com.ts10.inspector.vision

import java.util.Locale
import kotlin.math.abs

/**
 * Distancia monocular desde la cámara a un objeto seguido, por dos vías independientes:
 * - suelo: la fila donde la caja toca la carretera respecto al horizonte (cámara a altura fija
 *   sobre carretera plana). Precisa cerca; lejos, un píxel es mucha distancia y las cuestas o el
 *   cabeceo del coche la desvían;
 * - anchura: el ancho de la caja frente al ancho típico del vehículo. No depende del horizonte ni
 *   de la pendiente y su error relativo no crece con la distancia, pero falla de lado (se ve también
 *   el costado) o cortado por el borde de la imagen.
 * Se combinan pesando cada una según dónde es fiable. Los valores de cámara son supuestos y se
 * ajustarán con las muestras que guarda el detector ([logLine]).
 */
internal data class RoadObjectDistance(
    val groundMeters: Float?,
    val widthMeters: Float?,
    val meters: Float,
)

internal fun estimateRoadObjectDistance(
    track: TrackedRoadObject,
    horizonFraction: Float = DEFAULT_HORIZON_FRACTION,
    /** Ancho entre alto del fotograma analizado. */
    frameAspect: Float = DEFAULT_FRAME_ASPECT,
): RoadObjectDistance {
    val box = track.box
    val cutAtBottom = box.bottom >= ROAD_NEAR_ROW
    val belowHorizon = box.bottom.coerceAtMost(ROAD_NEAR_ROW) - horizonFraction
    val ground = if (belowHorizon > MIN_BELOW_HORIZON) {
        (CAMERA_HEIGHT_METERS * FOCAL_IMAGE_HEIGHTS / belowHorizon).coerceIn(MIN_METERS, MAX_METERS)
    } else {
        null
    }
    val boxWidth = box.right - box.left
    val realWidth = TYPICAL_WIDTH_METERS[track.kind]
    val width = if (
        realWidth != null && boxWidth > MIN_BOX_WIDTH && frameAspect > 0f &&
        box.left > EDGE_MARGIN && box.right < 1f - EDGE_MARGIN
    ) {
        (FOCAL_IMAGE_HEIGHTS * realWidth / (boxWidth * frameAspect)).coerceIn(MIN_METERS, MAX_METERS)
    } else {
        null
    }
    val meters = when {
        ground != null && width != null -> {
            // El suelo pesa más cerca; con la caja cortada por abajo solo da una cota.
            val groundWeight = if (cutAtBottom) CUT_GROUND_WEIGHT else {
                (NEAR_GROUND_WEIGHT - ground / GROUND_WEIGHT_FALLOFF_METERS).coerceIn(MIN_GROUND_WEIGHT, MAX_GROUND_WEIGHT)
            }
            // De lado la caja incluye el costado y la anchura acerca el objeto de más.
            val obliquity = (abs((box.left + box.right) / 2f - 0.5f) * 2f).coerceIn(0f, 1f)
            val widthWeight = (1f - groundWeight) * (1f - OBLIQUE_WIDTH_PENALTY * obliquity)
            (ground * groundWeight + width * widthWeight) / (groundWeight + widthWeight)
        }
        ground != null -> ground
        width != null -> width
        else -> MAX_METERS
    }
    return RoadObjectDistance(ground, width, meters)
}

/**
 * Posición lateral en anchos de carril desde el centro de nuestro carril, positiva a la derecha.
 * Con líneas de carril fiables se mide contra ellas a la altura del objeto, de modo que en una
 * curva un coche de nuestro carril sigue en él. Sin ellas se usa el eje de la cámara y la
 * distancia ([fromLaneLines] falso): entonces es respecto a nuestra dirección, no a la carretera.
 */
internal data class RoadObjectLateral(val lanes: Float, val fromLaneLines: Boolean)

internal fun estimateRoadObjectLateral(
    track: TrackedRoadObject,
    distanceMeters: Float,
    lane: RoadLaneGeometry?,
    horizonFraction: Float = DEFAULT_HORIZON_FRACTION,
    frameAspect: Float = DEFAULT_FRAME_ASPECT,
): RoadObjectLateral {
    val centerX = (track.box.left + track.box.right) / 2f
    val groundY = track.box.bottom.coerceAtMost(ROAD_NEAR_ROW)
    if (lane != null && laneReliableForRoadRendering(lane) && groundY > horizonFraction + MIN_BELOW_HORIZON) {
        // Las líneas de carril son rectas hacia el punto de fuga: se prolongan más allá del tramo
        // detectado en vez de cortarlas en sus extremos.
        val leftX = lane.left.extendedXAt(groundY)
        val rightX = lane.right.extendedXAt(groundY)
        val laneWidth = rightX - leftX
        if (laneWidth > MIN_LANE_IMAGE_WIDTH) {
            val lanes = (centerX - (leftX + rightX) / 2f) / laneWidth
            return RoadObjectLateral(lanes.coerceIn(-MAX_LATERAL_LANES, MAX_LATERAL_LANES), fromLaneLines = true)
        }
    }
    val meters = (centerX - 0.5f) * frameAspect * distanceMeters / FOCAL_IMAGE_HEIGHTS
    return RoadObjectLateral((meters / LANE_WIDTH_METERS).coerceIn(-MAX_LATERAL_LANES, MAX_LATERAL_LANES), fromLaneLines = false)
}

private fun RoadLaneBoundary.extendedXAt(y: Float): Float {
    val span = nearY - farY
    if (abs(span) < 0.001f) return nearX
    return farX + (nearX - farX) * (y - farY) / span
}

internal fun RoadObjectDistance.logLine(track: TrackedRoadObject, egoSpeedKmh: Int): String = String.format(
    Locale.US,
    "#%d %s ego=%dkm/h bottom=%.3f width=%.3f center=%.3f ground=%s byWidth=%s fused=%.1fm",
    track.id,
    track.kind.label,
    egoSpeedKmh,
    track.box.bottom,
    track.box.right - track.box.left,
    (track.box.left + track.box.right) / 2f,
    groundMeters?.let { "%.1fm".format(Locale.US, it) } ?: "--",
    widthMeters?.let { "%.1fm".format(Locale.US, it) } ?: "--",
    meters,
)

/** Horizonte supuesto mientras la cámara no está calibrada. */
internal const val DEFAULT_HORIZON_FRACTION = 0.40f
internal const val DEFAULT_FRAME_ASPECT = 16f / 9f
/** Fila de suelo más cercana visible por delante del capó. */
private const val ROAD_NEAR_ROW = 0.96f
/** Altura de la cámara en el parabrisas. */
private const val CAMERA_HEIGHT_METERS = 1.25f
/** Focal en alturas de imagen de una cámara gran angular (unos 112° en horizontal a 16:9). */
private const val FOCAL_IMAGE_HEIGHTS = 0.6f
private val TYPICAL_WIDTH_METERS = mapOf(
    RoadObjectKind.CAR to 1.8f,
    RoadObjectKind.BUS to 2.5f,
    RoadObjectKind.TRUCK to 2.5f,
)
private const val MIN_BELOW_HORIZON = 0.004f
private const val MIN_BOX_WIDTH = 0.01f
private const val EDGE_MARGIN = 0.01f
private const val MIN_METERS = 0.5f
private const val MAX_METERS = 120f
private const val CUT_GROUND_WEIGHT = 0.2f
private const val NEAR_GROUND_WEIGHT = 1.2f
private const val GROUND_WEIGHT_FALLOFF_METERS = 25f
private const val MIN_GROUND_WEIGHT = 0.25f
private const val MAX_GROUND_WEIGHT = 0.85f
private const val OBLIQUE_WIDTH_PENALTY = 0.6f
private const val LANE_WIDTH_METERS = 3.5f
private const val MIN_LANE_IMAGE_WIDTH = 0.02f
private const val MAX_LATERAL_LANES = 3f
