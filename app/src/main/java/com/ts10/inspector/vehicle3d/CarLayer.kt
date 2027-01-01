package com.ts10.inspector.vehicle3d

import kotlin.math.abs

/** Todo lo que cambia el aspecto del coche sin mover la cámara. */
internal data class CarAppearance(
    val paintArgb: Int,
    val dark: Boolean,
    val litLights: Set<String>,
    /** Puertas, capó, portón y lunas, de 0 a 1. */
    val parts: List<Float>,
    val viewportHeight: Int,
)

/** Desplazamiento de la capa en píxeles, o null si hay que volver a dibujar el coche. */
internal data class CarLayerShift(val x: Float, val y: Float)

/**
 * Decide cuándo vale la imagen guardada del coche. Son 81.000 triángulos, casi todo el coste de un
 * fotograma en la TS10, y visto desde atrás en marcha apenas cambia: la carretera se dibuja siempre
 * y el coche solo cuando se notaría.
 */
internal class CarLayerPolicy {
    private var appearance: CarAppearance? = null
    private var projected: FloatArray? = null
    private var roadWheelDegrees = 0f
    private var drawnAtMs = 0L

    fun invalidate() {
        appearance = null
    }

    /** [points] son las esquinas del coche ya proyectadas a píxeles (x, y), con el centro primero. */
    fun reuse(next: CarAppearance, points: FloatArray, wheelDegrees: Float, nowMs: Long): CarLayerShift? {
        val previous = projected
        if (previous == null || next != appearance) return null
        val shift = CarLayerShift(points[0] - previous[0], points[1] - previous[1])
        var distortion = 0f
        for (i in points.indices step 2) {
            distortion = maxOf(
                distortion,
                abs(points[i] - previous[i] - shift.x),
                abs(points[i + 1] - previous[i + 1] - shift.y),
            )
        }
        if (distortion > MAX_DISTORTION_PX) return null
        val changed = distortion > VISIBLE_PX || abs(shift.x) > VISIBLE_PX || abs(shift.y) > VISIBLE_PX ||
            abs(wheelDegrees - roadWheelDegrees) > WHEEL_STEP_DEGREES
        return shift.takeUnless { changed && nowMs - drawnAtMs >= REFRESH_MS }
    }

    fun drawn(next: CarAppearance, points: FloatArray, wheelDegrees: Float, nowMs: Long) {
        appearance = next
        projected = points
        roadWheelDegrees = wheelDegrees
        drawnAtMs = nowMs
    }

    private companion object {
        /** En una curva el coche se renueva a este ritmo; entre medias solo se desplaza. */
        const val REFRESH_MS = 100L
        const val VISIBLE_PX = 0.35f
        const val MAX_DISTORTION_PX = 2f
        const val WHEEL_STEP_DEGREES = 0.7f
    }
}

/** Proyecta puntos del mundo (x, y, z) a píxeles de la imagen. */
internal fun projectToPixels(viewProj: FloatArray, world: FloatArray, width: Int, height: Int): FloatArray {
    val out = FloatArray(world.size / 3 * 2)
    for (i in 0 until world.size / 3) {
        val x = world[i * 3]
        val y = world[i * 3 + 1]
        val z = world[i * 3 + 2]
        val w = viewProj[3] * x + viewProj[7] * y + viewProj[11] * z + viewProj[15]
        out[i * 2] = (viewProj[0] * x + viewProj[4] * y + viewProj[8] * z + viewProj[12]) / w * width / 2f
        out[i * 2 + 1] = (viewProj[1] * x + viewProj[5] * y + viewProj[9] * z + viewProj[13]) / w * height / 2f
    }
    return out
}

/**
 * Espera entre fotogramas. Se promedia lo que tardan los últimos para que uno caro (el coche
 * entero) entre varios baratos no provoque un parón, manteniendo el tope de ocupación de la GPU.
 */
internal class FramePacer(private val minIntervalMs: Long) {
    private var averageBusyMs = 0f

    fun delayAfter(busyMs: Long, maxDuty: Float): Long {
        averageBusyMs = if (averageBusyMs == 0f) busyMs.toFloat() else averageBusyMs + (busyMs - averageBusyMs) * SMOOTHING
        val interval = maxOf(minIntervalMs, (averageBusyMs / maxDuty).toLong())
        return (interval - busyMs).coerceAtLeast(MIN_IDLE_MS)
    }

    private companion object {
        const val SMOOTHING = 0.2f
        const val MIN_IDLE_MS = 4L
    }
}
