package com.ts10.inspector.vehicle.fuel

/** Everything needed to resume the account in another process. */
internal data class InjectedFuelState(
    val mlPerCount: Float = INITIAL_ML_PER_COUNT,
    /** Litres in the tank when [baseCounts] and [baseUncoveredKm] were read; null until known. */
    val baseLiters: Float? = null,
    val baseCounts: Long = 0L,
    val baseUncoveredKm: Double = 0.0,
    /** Since the last full tank, or since the account was opened. */
    val counts: Long = 0L,
    val uncoveredKm: Double = 0.0,
    val sinceFull: Boolean = false,
    val lastCounter: Int? = null,
    val lastOdometerKm: Double? = null,
    /** The tank closed by the last full fill, kept so that its litres can be corrected. */
    val closedCounts: Long = 0L,
    val closedUncoveredKm: Double = 0.0,
    val closedMlPerCount: Float = INITIAL_ML_PER_COUNT,
)

internal const val INITIAL_ML_PER_COUNT = 0.0305f

/**
 * Litres left = last known level minus the fuel injected since, read from the engine counter (SW-CAN
 * 0x130: 16 bits that restart with the engine). In 20 captures of 2026-11/12 one count equals
 * 0.030-0.034 ml by the air flow. Kilometres driven without the launcher listening are charged at
 * the average consumption, and every full tank adjusts the scale.
 */
internal class InjectedFuelLedger(var state: InjectedFuelState = InjectedFuelState()) {
    private var lastFrameMs: Long? = null
    private var resumedMs = 0L
    private var settled = false

    /** Returns true when the account changed. */
    fun accept(
        counter: Int,
        injectionCut: Boolean,
        odometerKm: Double?,
        litersPer100Km: Float,
        nowMs: Long,
    ): Boolean {
        if (counter !in 0 until COUNTER_RANGE) return false
        if (lastFrameMs?.let { nowMs - it in 0..MAX_FRAME_GAP_MS } != true) {
            resumedMs = nowMs
            settled = false
        }
        lastFrameMs = nowMs
        // El cuentakilómetros guardado es el del viaje anterior hasta que llega el del coche.
        if (nowMs - resumedMs < SETTLE_MS) return false

        val previous = state
        val delta = counterDelta(previous.lastCounter, counter, continuous = settled)
        val kmGap = odometerKm?.let { now -> previous.lastOdometerKm?.let { now - it } }
            ?.takeIf { it in 0.0..MAX_GAP_KM } ?: 0.0
        val minimumGapKm = if (settled) STUCK_COUNTER_KM else MISSED_TRIP_KM
        val missed = !injectionCut && kmGap >= minimumGapKm &&
            delta * previous.mlPerCount / 1_000f < kmGap * litersPer100Km / 100f / 2f
        settled = true
        state = previous.copy(
            counts = previous.counts + if (missed) 0 else delta,
            uncoveredKm = previous.uncoveredKm + if (missed) kmGap else 0.0,
            lastCounter = counter,
            // While the counter stands still the gap keeps growing until it is charged.
            lastOdometerKm = if (missed || delta > 0 || injectionCut || previous.lastOdometerKm == null) {
                odometerKm ?: previous.lastOdometerKm
            } else {
                previous.lastOdometerKm
            },
        )
        return state != previous
    }

    private fun counterDelta(last: Int?, counter: Int, continuous: Boolean): Int = when {
        last == null -> counter
        counter >= last -> (counter - last).takeIf { !continuous || it <= MAX_CONTINUOUS_STEP } ?: 0
        !continuous -> counter
        last - counter >= COUNTER_RANGE - MAX_CONTINUOUS_STEP -> counter + COUNTER_RANGE - last
        // The engine restarted without losing the stream; anything else is a corrupt reading.
        counter <= MAX_CONTINUOUS_STEP -> counter
        else -> 0
    }

    fun litersLeft(litersPer100Km: Float): Float? = state.run {
        val base = baseLiters ?: return null
        val burnt = (counts - baseCounts) * mlPerCount / 1_000f
        val unheard = ((uncoveredKm - baseUncoveredKm) * litersPer100Km / 100.0).toFloat()
        (base - burnt - unheard).coerceIn(0f, FUEL_TANK_CAPACITY_LITERS)
    }

    fun burntLiters(litersPer100Km: Float): Float =
        state.counts * state.mlPerCount / 1_000f + (state.uncoveredKm * litersPer100Km / 100.0).toFloat()

    /** Whether the counter, and not the average, explains most of the fuel of this tank. */
    fun mostlyHeard(litersPer100Km: Float): Boolean =
        state.uncoveredKm * litersPer100Km / 100.0 <= burntLiters(litersPer100Km) * MAX_UNHEARD_SHARE

    /** Trusts another source for the level; the account since the last full tank goes on. */
    fun rebase(liters: Float) {
        state = state.copy(
            baseLiters = liters.coerceIn(0f, FUEL_TANK_CAPACITY_LITERS),
            baseCounts = state.counts,
            baseUncoveredKm = state.uncoveredKm,
        )
    }

    /** [tankLiters] are the litres that fitted since the previous full tank, partial fills included. */
    fun onFullTank(tankLiters: Float?, litersPer100Km: Float, odometerKm: Double?) {
        val closed = state
        val scale = if (closed.sinceFull && tankLiters != null) {
            calibrated(closed.mlPerCount, closed.counts, closed.uncoveredKm, tankLiters, litersPer100Km)
        } else {
            closed.mlPerCount
        }
        state = InjectedFuelState(
            mlPerCount = scale,
            baseLiters = FUEL_TANK_CAPACITY_LITERS,
            sinceFull = true,
            lastCounter = closed.lastCounter,
            lastOdometerKm = odometerKm ?: closed.lastOdometerKm,
            closedCounts = if (closed.sinceFull) closed.counts else 0L,
            closedUncoveredKm = closed.uncoveredKm,
            closedMlPerCount = closed.mlPerCount,
        )
    }

    fun onFullTankCorrected(tankLiters: Float, litersPer100Km: Float) {
        state = state.run {
            copy(mlPerCount = calibrated(closedMlPerCount, closedCounts, closedUncoveredKm, tankLiters, litersPer100Km))
        }
    }

    private fun calibrated(
        current: Float,
        counts: Long,
        uncoveredKm: Double,
        tankLiters: Float,
        litersPer100Km: Float,
    ): Float {
        val unheard = (uncoveredKm * litersPer100Km / 100.0).toFloat()
        if (counts * current / 1_000f < MIN_CALIBRATION_LITERS || unheard > tankLiters * MAX_UNHEARD_SHARE) return current
        val measured = (tankLiters - unheard) * 1_000f / counts
        // The pump does not always stop at the same level: one fill only moves the scale halfway.
        return if (measured in MIN_ML_PER_COUNT..MAX_ML_PER_COUNT) (current + measured) / 2f else current
    }

    private companion object {
        const val COUNTER_RANGE = 0x10000
        /** One frame every 0.5 s adds at most 125 counts; a few may be lost. */
        const val MAX_CONTINUOUS_STEP = 1_500
        const val MAX_FRAME_GAP_MS = 5_000L
        const val SETTLE_MS = 10_000L
        const val MISSED_TRIP_KM = 2.0
        const val STUCK_COUNTER_KM = 3.0
        const val MAX_GAP_KM = 2_000.0
        const val MIN_CALIBRATION_LITERS = 10f
        const val MAX_UNHEARD_SHARE = 0.25f
        const val MIN_ML_PER_COUNT = 0.024f
        const val MAX_ML_PER_COUNT = 0.040f
    }
}

/**
 * The sender sloshes and its curve comes from a single tank, so it only overrules the account
 * when they disagree clearly for ten minutes in a row. Near empty the curve is well known.
 */
internal class SenderDisagreement {
    private var sinceMs: Long? = null
    private var lastMs: Long? = null

    fun accept(senderLiters: Float, accountLiters: Float, mayRaise: Boolean, nowMs: Long): Boolean {
        if (lastMs?.let { nowMs - it in 0..MAX_SAMPLE_GAP_MS } != true) sinceMs = null
        lastMs = nowMs
        val margin = if (senderLiters <= NEAR_EMPTY_LITERS) NEAR_EMPTY_MARGIN_LITERS else MARGIN_LITERS
        val difference = senderLiters - accountLiters
        if (difference > -margin && (difference < margin || !mayRaise)) {
            sinceMs = null
            return false
        }
        val since = sinceMs ?: nowMs.also { sinceMs = it }
        if (nowMs - since < CONFIRMATION_MS) return false
        sinceMs = null
        return true
    }

    private companion object {
        const val MAX_SAMPLE_GAP_MS = 5_000L
        const val CONFIRMATION_MS = 600_000L
        const val MARGIN_LITERS = 6f
        const val NEAR_EMPTY_LITERS = 16f
        const val NEAR_EMPTY_MARGIN_LITERS = 4f
    }
}
