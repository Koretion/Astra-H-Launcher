package com.ts10.inspector.vehicle.fuel

/** Flow and litres injected while this process listens, from the 16-bit engine counter. */
internal class InjectedFuelMeter {
    private class Sample(val atMs: Long, val liters: Double)

    private val window = ArrayDeque<Sample>()
    private var lastCounter = 0

    /** Only grows; fuel burnt during a gap of the stream is left out. Null before the first frame. */
    var totalLiters: Double? = null
        private set

    fun accept(counter: Int, mlPerCount: Float, nowMs: Long) {
        val previous = window.lastOrNull()
        if (previous != null && nowMs == previous.atMs) return
        val total = totalLiters ?: 0.0
        if (previous == null || nowMs - previous.atMs !in 1..MAX_GAP_MS) {
            window.clear()
            totalLiters = total
        } else {
            var step = counter - lastCounter
            if (step < -COUNTER_RANGE / 2) step += COUNTER_RANGE
            if (step in 0..MAX_STEP) totalLiters = total + step * mlPerCount / 1_000.0 else window.clear()
        }
        lastCounter = counter
        window.addLast(Sample(nowMs, totalLiters ?: 0.0))
        while (nowMs - window.first().atMs > WINDOW_MS) window.removeFirst()
    }

    /** Average of the last two seconds, or null without recent frames. */
    fun litersPerHour(nowMs: Long): Float? {
        val first = window.firstOrNull() ?: return null
        val last = window.last()
        if (nowMs - last.atMs > MAX_GAP_MS || last.atMs - first.atMs < MIN_SPAN_MS) return null
        return ((last.liters - first.liters) * 3_600_000.0 / (last.atMs - first.atMs)).toFloat()
    }

    fun reset() = window.clear()

    private companion object {
        const val COUNTER_RANGE = 0x10000
        const val MAX_STEP = 1_500
        const val MAX_GAP_MS = 3_000L
        const val WINDOW_MS = 2_100L
        const val MIN_SPAN_MS = 900L
    }
}

/** Recent driving weighs more as it accumulates: after 100 km it counts two thirds. */
internal fun blendedConsumption(tankLitersPer100Km: Float?, recentLitersPer100Km: Float, recentKm: Float): Float {
    val tank = tankLitersPer100Km ?: return recentLitersPer100Km
    return (tank * TANK_WEIGHT_KM + recentLitersPer100Km * recentKm) / (TANK_WEIGHT_KM + recentKm)
}

private const val TANK_WEIGHT_KM = 50f

/** What a trip cost with the price known when it ended; the oldest price serves earlier trips. */
internal fun tripCost(liters: Float?, endMillis: Long, history: List<RefuelEntry>): Float? {
    val priced = history.filter { it.pricePerLiter != null }
    val entry = priced.filter { it.timestampMillis <= endMillis }.maxByOrNull { it.timestampMillis }
        ?: priced.minByOrNull { it.timestampMillis }
    return entry?.pricePerLiter?.let { price -> liters?.times(price) }
}
