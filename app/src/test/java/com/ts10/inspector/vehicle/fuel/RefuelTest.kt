package com.ts10.inspector.vehicle.fuel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefuelTest {
    @Test fun `refuel with the ignition off is confirmed after a minute`() {
        val detector = IgnitionOffRefuelDetector()
        detector.onStreamResumed(184, 0)
        for (time in 3_000L..62_000L step 1_000L) assertNull(detector.accept(85, time))
        assertTrue(detector.comparing)
        assertEquals(184, detector.accept(85, 63_000))
        assertFalse(detector.comparing)
        assertNull(detector.accept(85, 64_000))
    }

    @Test fun `slope or bend is not a refuel`() {
        val detector = IgnitionOffRefuelDetector()
        detector.onStreamResumed(161, 0)
        for (time in 3_000L..200_000L step 1_000L) assertNull(detector.accept(150, time))
        assertFalse(detector.comparing)
    }

    @Test fun `short jump is not a refuel`() {
        val detector = IgnitionOffRefuelDetector()
        detector.onStreamResumed(161, 0)
        for (time in 3_000L..40_000L step 1_000L) assertNull(detector.accept(140, time))
        for (time in 41_000L..200_000L step 1_000L) assertNull(detector.accept(160, time))
    }

    @Test fun `unknown previous level cannot prove a refuel`() {
        val detector = IgnitionOffRefuelDetector()
        detector.onStreamResumed(null, 0)
        for (time in 3_000L..200_000L step 1_000L) assertNull(detector.accept(85, time))
    }

    @Test fun `litres come from the receipt`() {
        assertEquals(40.26f, litersFromAmount(68f, 1.689f)!!, 0.001f)
        assertNull(litersFromAmount(68f, null))
        assertNull(litersFromAmount(68f, 0f))
    }

    @Test fun `correcting the fill of 2026-12-31 gives the real consumption`() {
        val recorded = TankConsumption(lastFullOdometerKm = 171_783.0)
        val corrected = recorded.afterCorrection(38f, 40.26f, full = true, enteredKm = 359.0)
        assertEquals(11.21f, corrected.litersPer100Km!!, 0.01f)
        assertEquals(171_783.0, corrected.lastFullOdometerKm!!, 0.0)
    }

    @Test fun `next full tank uses the odometer and the partial refuels`() {
        val tank = TankConsumption(lastFullOdometerKm = 171_783.0, litersPer100Km = 11.2f)
            .afterRefuel(10f, full = false, odometerKm = 171_900.0, enteredKm = null)
            .afterRefuel(30f, full = true, odometerKm = 172_183.0, enteredKm = null)
        assertEquals(10f, tank.litersPer100Km!!, 0.001f)
        assertEquals(0f, tank.partialLiters, 0f)
        assertEquals(40.0 / 400 * 100 + 1, tank.afterCorrection(30f, 34f, true, null).litersPer100Km!!.toDouble(), 0.001)
    }

    @Test fun `topping up after a few kilometres keeps the previous measure`() {
        val tank = TankConsumption(lastFullOdometerKm = 171_783.0, litersPer100Km = 11.2f)
            .afterRefuel(3f, full = true, odometerKm = 171_793.0, enteredKm = null)
        assertEquals(11.2f, tank.litersPer100Km!!, 0f)
    }
}
