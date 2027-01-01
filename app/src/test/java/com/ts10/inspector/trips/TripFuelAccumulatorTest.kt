package com.ts10.inspector.trips

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TripFuelAccumulatorTest {
    @Test fun `integrates litres per hour between fixes`() {
        val fuel = TripFuelAccumulator()
        fuel.sample(1_000L, 3.6f)
        repeat(10) { fuel.sample(2_000L + it * 1_000L, 3.6f) }
        val (liters, coverage) = fuel.drain()
        assertEquals(0.01, liters, 1e-9)
        assertEquals(1.0, coverage, 1e-9)
    }

    @Test fun `gaps without flow lower coverage and long gaps are clamped`() {
        val fuel = TripFuelAccumulator(maxStepMs = 5_000L)
        fuel.sample(1_000L, 3.6f)
        fuel.sample(2_000L, null)
        fuel.sample(62_000L, 3.6f)
        val (liters, coverage) = fuel.drain()
        assertEquals(0.005, liters, 1e-9)
        assertEquals(5.0 / 6.0, coverage, 1e-9)
    }

    @Test fun `injection counter replaces the flow whatever the fix rate`() {
        val fuel = TripFuelAccumulator()
        fuel.sample(1_000L, 3.6f, 10.0)
        fuel.sample(31_000L, 3.6f, 10.25)
        val (liters, coverage) = fuel.drain()
        assertEquals(0.25, liters, 1e-9)
        assertEquals(1.0, coverage, 1e-9)
    }

    @Test fun `consumption needs enough covered distance`() {
        assertNull(tripConsumptionLitersPer100Km(fuelLiters = 0.02, fuelDistanceKm = 0.2))
        assertEquals(6.5f, tripConsumptionLitersPer100Km(fuelLiters = 0.65, fuelDistanceKm = 10.0)!!, 1e-4f)
    }
}
