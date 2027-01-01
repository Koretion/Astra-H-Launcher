package com.ts10.inspector.vision

import kotlin.math.PI

/** Maniobra reconocida: metros desplazados hacia el lado pedido, pico de rumbo y duración. */
internal data class LaneOffset(val meters: Float, val peakHeadingDeg: Float, val durationMs: Long)

/**
 * Reconoce un cambio de carril por su desplazamiento lateral, con la guiñada de las ruedas traseras.
 *
 * El rumbo, medido contra la curva que el coche ya llevaba, se va hacia el lado del intermitente,
 * vuelve y deja al coche a un carril de distancia. En los recorridos del 19 al 25/12/2026, tomando
 * tramos sin intermitente como si lo llevaran, esto confirmaba por error el 5 % y el volante el 23 %.
 */
internal class LaneOffsetTracker {
    private class Point(val atMs: Long, val speedMps: Float, val yaw: Float)
    private val points = ArrayDeque<Point>()

    fun reset() = points.clear()

    fun add(nowMs: Long, speedKmh: Float, yawRateRadS: Float) {
        // Un hueco rompería la integración del rumbo.
        if (points.isNotEmpty() && nowMs - points.last().atMs > MAX_GAP_MS) points.clear()
        points.addLast(Point(nowMs, speedKmh / 3.6f, yawRateRadS))
        while (nowMs - points.first().atMs > HISTORY_MS) points.removeFirst()
    }

    /** [side] 1 izquierda, -1 derecha. La maniobra no puede empezar antes de [notBeforeMs]. */
    fun detect(side: Int, notBeforeMs: Long): LaneOffset? {
        val last = points.lastOrNull() ?: return null
        if (last.speedMps * 3.6f < MIN_SPEED_KMH) return null
        var start = BASELINE_POINTS
        while (start < points.size) {
            val from = points[start]
            val duration = last.atMs - from.atMs
            if (duration < MIN_DURATION_MS) break
            if (from.atMs >= notBeforeMs && duration <= MAX_DURATION_MS) {
                measure(start, side, duration)?.let { return it }
            }
            start += START_STEP
        }
        return null
    }

    private fun measure(start: Int, side: Int, durationMs: Long): LaneOffset? {
        val before = FloatArray(BASELINE_POINTS) { points[start - BASELINE_POINTS + it].yaw }.also { it.sort() }
        val baseline = (before[BASELINE_POINTS / 2 - 1] + before[BASELINE_POINTS / 2]) / 2f
        var heading = 0f
        var peak = 0f
        var lowest = 0f
        var meters = 0f
        for (index in start until points.size) {
            val point = points[index]
            val dt = (point.atMs - points[index - 1].atMs) / 1_000f
            heading += side * (point.yaw - baseline) * dt
            meters += heading * point.speedMps * dt
            peak = maxOf(peak, heading)
            lowest = minOf(lowest, heading)
        }
        val recognised = peak in MIN_PEAK_RAD..MAX_PEAK_RAD && heading <= peak * RETURNED_FRACTION &&
            lowest >= -peak * OPPOSITE_FRACTION && meters in MIN_OFFSET_M..MAX_OFFSET_M
        return if (recognised) LaneOffset(meters, peak * DEGREES, durationMs) else null
    }

    private companion object {
        const val DEGREES = (180 / PI).toFloat()
        const val HISTORY_MS = 10_500L
        const val MAX_GAP_MS = 500L
        const val MIN_SPEED_KMH = 40f
        const val BASELINE_POINTS = 8
        const val START_STEP = 3
        const val MIN_DURATION_MS = 1_500L
        const val MAX_DURATION_MS = 8_500L
        const val MIN_PEAK_RAD = 1f / DEGREES
        const val MAX_PEAK_RAD = 20f / DEGREES
        /** El rumbo ya ha vuelto al menos a la mitad del pico: se está enderezando. */
        const val RETURNED_FRACTION = 0.5f
        const val OPPOSITE_FRACTION = 0.3f
        const val MIN_OFFSET_M = 2f
        const val MAX_OFFSET_M = 5.5f
    }
}
