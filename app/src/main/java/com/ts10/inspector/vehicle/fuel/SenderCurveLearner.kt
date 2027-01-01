package com.ts10.inspector.vehicle.fuel

/**
 * Pairs the sender level with the fuel burnt along a tank. When the next full tank tells how much
 * was really burnt, the pairs become points of the calibration curve.
 */
internal class SenderCurveLearner {
    private class Bin(var levels: Double = 0.0, var burnt: Double = 0.0, var samples: Int = 0)

    private val bins = sortedMapOf<Int, Bin>()
    private var lastSampleMs: Long? = null

    /** Returns true when a sample was taken: one every ten seconds is enough against slosh. */
    fun sample(senderLevel: Int, burntLiters: Float, nowMs: Long): Boolean {
        if (lastSampleMs?.let { nowMs - it in 0 until SAMPLE_INTERVAL_MS } == true) return false
        lastSampleMs = nowMs
        val bin = bins.getOrPut((burntLiters / BIN_LITERS).toInt()) { Bin() }
        bin.levels += senderLevel
        bin.burnt += burntLiters
        bin.samples++
        return true
    }

    /**
     * Teaches [curve] with the tank just closed. [burntLiters] is what the account says and
     * [tankLiters] what the pump says; nothing is learnt when they disagree too much.
     */
    fun teach(curve: FuelCalibrationCurve, burntLiters: Float, tankLiters: Float): Int {
        val factor = if (burntLiters > 0f) tankLiters / burntLiters else 0f
        if (tankLiters < MIN_TANK_LITERS || factor !in MIN_FACTOR..MAX_FACTOR) return 0
        var learnt = 0
        bins.values.filter { it.samples >= MIN_SAMPLES }.forEach { bin ->
            val level = Math.round(bin.levels / bin.samples).toInt()
            val measured = FUEL_TANK_CAPACITY_LITERS - (bin.burnt / bin.samples * factor).toFloat()
            // Both ends of the curve are known from the fills themselves.
            if (measured !in MIN_LEARNT_LITERS..MAX_LEARNT_LITERS) return@forEach
            val known = curve.estimate(level) ?: return@forEach
            curve.add(level, (known + measured) / 2f, FUEL_TANK_CAPACITY_LITERS, replacedLevels = REPLACED_LEVELS)
            learnt++
        }
        return learnt
    }

    fun reset() {
        bins.clear()
        lastSampleMs = null
    }

    fun encode(): String = bins.entries.joinToString(";") { (key, bin) ->
        "$key:${bin.levels}:${bin.burnt}:${bin.samples}"
    }

    fun restore(encoded: String?) {
        reset()
        encoded?.split(';')?.forEach { item ->
            val fields = item.split(':')
            val key = fields.getOrNull(0)?.toIntOrNull() ?: return@forEach
            val levels = fields.getOrNull(1)?.toDoubleOrNull() ?: return@forEach
            val burnt = fields.getOrNull(2)?.toDoubleOrNull() ?: return@forEach
            val samples = fields.getOrNull(3)?.toIntOrNull()?.takeIf { it > 0 } ?: return@forEach
            bins[key] = Bin(levels, burnt, samples)
        }
    }

    private companion object {
        const val SAMPLE_INTERVAL_MS = 10_000L
        const val BIN_LITERS = 4f
        const val MIN_SAMPLES = 30
        const val MIN_TANK_LITERS = 20f
        const val MIN_FACTOR = 0.85f
        const val MAX_FACTOR = 1.15f
        const val MIN_LEARNT_LITERS = 14f
        const val MAX_LEARNT_LITERS = 50f
        const val REPLACED_LEVELS = 4
    }
}
