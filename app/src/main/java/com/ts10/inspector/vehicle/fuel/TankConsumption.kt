package com.ts10.inspector.vehicle.fuel

private const val MIN_TANK_KM = 50.0
private const val MIN_TANK_CONSUMPTION = 3f
private const val MAX_TANK_CONSUMPTION = 25f

/**
 * Consumption measured between two full tanks: the litres needed to fill it again are the litres
 * burnt, idling included.
 */
internal data class TankConsumption(
    /** Odometer at the last full tank. */
    val lastFullOdometerKm: Double? = null,
    /** Partial refuels since that full tank. */
    val partialLiters: Float = 0f,
    /** Litres and distance of the last closed full-to-full interval. */
    val tankLiters: Float? = null,
    val tankKm: Double? = null,
    val litersPer100Km: Float? = null,
) {
    fun afterRefuel(liters: Float, full: Boolean, odometerKm: Double?, enteredKm: Double?): TankConsumption {
        if (!full) return copy(partialLiters = partialLiters + liters)
        val km = enteredKm ?: odometerKm?.let { now -> lastFullOdometerKm?.let { now - it } }
        return copy(
            lastFullOdometerKm = odometerKm,
            partialLiters = 0f,
            tankLiters = partialLiters + liters,
            tankKm = km,
        ).measured()
    }

    fun afterCorrection(oldLiters: Float, newLiters: Float, full: Boolean, enteredKm: Double?): TankConsumption =
        if (full) {
            copy(
                tankLiters = tankLiters?.let { it + newLiters - oldLiters } ?: newLiters,
                tankKm = enteredKm ?: tankKm,
            ).measured()
        } else {
            copy(partialLiters = (partialLiters + newLiters - oldLiters).coerceAtLeast(0f))
        }

    private fun measured(): TankConsumption {
        val km = tankKm?.takeIf { it >= MIN_TANK_KM } ?: return this
        val value = (tankLiters ?: return this) * 100f / km.toFloat()
        return if (value in MIN_TANK_CONSUMPTION..MAX_TANK_CONSUMPTION) copy(litersPer100Km = value) else this
    }
}

/** Litres paid for, rounded like the receipt, or null while the data is incomplete. */
internal fun litersFromAmount(amountEuros: Float?, pricePerLiter: Float?): Float? {
    if (amountEuros == null || pricePerLiter == null || amountEuros <= 0f || pricePerLiter !in 0.1f..5f) return null
    return Math.round(amountEuros * 100f / pricePerLiter) / 100f
}
