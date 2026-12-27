package com.ts10.inspector.launcher

import kotlin.math.roundToInt

/**
 * La sonda está tras el parachoques y con el coche parado mide el calor del motor (8/12: 23 °C al
 * arrancar con 18,5 °C reales, corregidos a los 100 s de marcha). Las bajadas se aceptan siempre;
 * las subidas, solo circulando y poco a poco.
 */
internal class OutdoorTemperatureFilter {
    private var shown: Float? = null
    private var updatedAtMs = 0L

    fun reset() {
        shown = null
    }

    fun resolve(measured: Float, speedKmh: Int, nowMs: Long): Float {
        val previous = shown
        val elapsedMinutes = (nowMs - updatedAtMs).coerceIn(0L, MAX_STEP_MS) / 60_000f
        updatedAtMs = nowMs
        val next = when {
            previous == null || measured <= previous -> measured
            speedKmh >= MIN_SPEED_KMH -> minOf(measured, previous + MAX_RISE_PER_MINUTE * elapsedMinutes)
            else -> previous
        }
        shown = next
        return (next * 2).roundToInt() / 2f
    }

    private companion object {
        const val MIN_SPEED_KMH = 25
        const val MAX_RISE_PER_MINUTE = 1f
        const val MAX_STEP_MS = 5_000L
    }
}
