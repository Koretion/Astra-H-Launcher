package com.ts10.inspector.vehicle.fuel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InjectedFuelMeterTest {
    private fun refuel(at: Long, price: Float?) =
        RefuelEntry(at, 40f, price, null, VehicleFuel.GASOLINE_98_E5, true)

    @Test fun `flow is the slope of the last two seconds`() {
        val meter = InjectedFuelMeter()
        assertNull(meter.litersPerHour(0))
        (0..10).forEach { meter.accept(it * 20, 0.03f, it * 500L) }
        // 40 counts/s * 0.03 ml * 3600 s
        assertEquals(4.32f, meter.litersPerHour(5_000)!!, 0.01f)
        assertEquals(0.006, meter.totalLiters!!, 1e-6)
        assertNull(meter.litersPerHour(9_000))
    }

    @Test fun `overflow continues and a new engine run does not subtract`() {
        val meter = InjectedFuelMeter()
        meter.accept(65_530, 1f, 0)
        meter.accept(14, 1f, 500)
        assertEquals(0.020, meter.totalLiters!!, 1e-9)
        meter.accept(30_000, 1f, 60_000)
        meter.accept(5, 1f, 60_500)
        meter.accept(15, 1f, 61_000)
        assertEquals(0.030, meter.totalLiters!!, 1e-9)
    }

    @Test fun `recent driving moves the range gradually`() {
        assertEquals(7f, blendedConsumption(null, 7f, 10f), 0f)
        assertEquals(11.2f, blendedConsumption(11.2f, 7f, 0f), 0f)
        assertEquals(8.4f, blendedConsumption(11.2f, 7f, 100f), 0.001f)
    }

    @Test fun `trip uses the price of the last refuel before it ended`() {
        val history = listOf(refuel(300, 1.689f), refuel(200, null), refuel(100, 1.5f))
        assertEquals(1.5f, tripCost(1f, 250, history)!!, 0f)
        assertEquals(1.689f, tripCost(1f, 400, history)!!, 0f)
        assertEquals(1.5f, tripCost(1f, 50, history)!!, 0f)
        assertNull(tripCost(1f, 400, emptyList()))
        assertNull(tripCost(null, 400, history))
    }

    @Test fun `a tank teaches the sender curve halfway and survives a restart`() {
        val curve = FuelCalibrationCurve.initial(52f)
        val before = curve.estimate(150)!!
        var learner = SenderCurveLearner()
        repeat(40) { learner.sample(148 + it % 5, 21f, it * 10_000L) }
        learner = SenderCurveLearner().also { it.restore(learner.encode()) }
        assertEquals(1, learner.teach(curve, burntLiters = 40f, tankLiters = 40f))
        assertEquals((before + 31f) / 2f, curve.estimate(150)!!, 0.01f)
        assertEquals(52f - 40.26f, curve.estimate(184)!!, 0.01f)
        assertTrue(curve.points.zipWithNext().all { (a, b) -> a.liters >= b.liters })
    }

    @Test fun `account far from the pump teaches nothing`() {
        val learner = SenderCurveLearner()
        repeat(40) { learner.sample(150, 21f, it * 10_000L) }
        assertEquals(0, learner.teach(FuelCalibrationCurve.initial(52f), burntLiters = 30f, tankLiters = 40f))
    }
}
