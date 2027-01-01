package com.ts10.inspector.vehicle

/** Media de las ruedas traseras entre dos lecturas. */
internal data class WheelYawReading(val speedKmh: Float, val yawRateRadS: Float)

/**
 * Giro real del coche por la diferencia entre las ruedas traseras (HS 0x280).
 *
 * Una trama suelta solo resuelve 0,03 km/h (~0,3 grados/s), pero llegan unas 90 por segundo: la
 * media de 100 ms baja el ruido a ~0,1 grados/s, mucho más fino que el volante (pasos de 1,5 grados).
 */
internal class RearWheelYawAccumulator {
    private var left = 0.0
    private var right = 0.0
    private var count = 0

    @Synchronized
    fun add(rearLeftKmh: Float, rearRightKmh: Float) {
        left += rearLeftKmh
        right += rearRightKmh
        count++
    }

    /** Media desde la lectura anterior, positiva hacia la izquierda; null sin tramas nuevas. */
    @Synchronized
    fun take(): WheelYawReading? {
        if (count == 0) return null
        val meanLeft = left / count
        val meanRight = right / count
        left = 0.0
        right = 0.0
        count = 0
        return WheelYawReading(
            speedKmh = ((meanLeft + meanRight) / 2).toFloat(),
            yawRateRadS = ((meanRight - meanLeft) / 3.6 / REAR_TRACK_M).toFloat(),
        )
    }

    private companion object {
        const val REAR_TRACK_M = 1.488
    }
}

internal object RearWheelYaw {
    private val accumulator = RearWheelYawAccumulator()
    fun add(rearLeftKmh: Float, rearRightKmh: Float) = accumulator.add(rearLeftKmh, rearRightKmh)
    fun take(): WheelYawReading? = accumulator.take()
}
