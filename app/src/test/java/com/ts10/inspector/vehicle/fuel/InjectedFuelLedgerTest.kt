package com.ts10.inspector.vehicle.fuel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InjectedFuelLedgerTest {
    private var now = 0L

    /** One frame every 0.5 s, like the car. */
    private fun InjectedFuelLedger.drive(from: Int, to: Int, step: Int, km: Double) {
        var counter = from
        while (true) {
            accept(counter % 0x10000, false, km, 10f, now)
            now += 500
            if (counter >= to) break
            counter = (counter + step).coerceAtMost(to)
        }
    }

    private fun InjectedFuelLedger.ignitionOn(counter: Int, km: Double) {
        now += 3_600_000
        repeat(22) { accept(counter, false, km, 10f, now); now += 500 }
    }

    private fun full(counter: Int? = 0) = InjectedFuelLedger(
        InjectedFuelState(baseLiters = 52f, sinceFull = true, lastCounter = counter, lastOdometerKm = 1_000.0),
    )

    @Test fun `injected fuel is subtracted from the full tank`() {
        val ledger = full()
        ledger.ignitionOn(0, 1_000.0)
        ledger.drive(0, 32_787, 20, 1_000.0)
        assertEquals(51f, ledger.litersLeft(10f)!!, 0.01f)
    }

    @Test fun `counter restarts with the engine and keeps what was burnt before listening`() {
        val ledger = full(counter = 30_000)
        ledger.ignitionOn(900, 1_001.0)
        assertEquals(900, ledger.state.counts)
    }

    @Test fun `long trip overflows sixteen bits without losing fuel`() {
        val ledger = full()
        ledger.ignitionOn(0, 1_000.0)
        ledger.drive(0, 80_000, 50, 1_000.0)
        assertEquals(80_000, ledger.state.counts)
    }

    @Test fun `corrupt reading does not burn fuel`() {
        val ledger = full()
        ledger.ignitionOn(20_000, 1_000.0)
        val before = ledger.state.counts
        listOf(20_010, 60_000, 20_020).forEach { ledger.accept(it, false, 1_000.0, 10f, now); now += 500 }
        assertEquals(before + 10, ledger.state.counts)
    }

    @Test fun `kilometres driven without the launcher are charged on average`() {
        val ledger = full()
        ledger.ignitionOn(500, 1_050.0)
        assertEquals(47f, ledger.litersLeft(10f)!!, 0.01f)
        assertEquals(50.0, ledger.state.uncoveredKm, 0.0)
    }

    @Test fun `stuck counter falls back to distance but a long descent does not`() {
        val stuck = full()
        stuck.ignitionOn(65_535, 1_000.0)
        val before = stuck.litersLeft(10f)!!
        (1..10).forEach { stuck.accept(65_535, false, 1_000.0 + it, 10f, now); now += 500 }
        assertEquals(before - 0.9f, stuck.litersLeft(10f)!!, 0.01f)

        val descent = full()
        descent.ignitionOn(5_000, 1_000.0)
        (1..10).forEach { descent.accept(5_000, true, 1_000.0 + it, 10f, now); now += 500 }
        assertEquals(0.0, descent.state.uncoveredKm, 0.0)
    }

    @Test fun `full tank moves the scale halfway and a correction replaces it`() {
        val ledger = InjectedFuelLedger(
            InjectedFuelState(mlPerCount = 0.030f, baseLiters = 52f, counts = 1_000_000, sinceFull = true),
        )
        ledger.onFullTank(34f, 10f, 1_300.0)
        assertEquals(0.032f, ledger.state.mlPerCount, 0.00001f)
        assertEquals(52f, ledger.litersLeft(10f)!!, 0f)
        ledger.onFullTankCorrected(36f, 10f)
        assertEquals(0.033f, ledger.state.mlPerCount, 0.00001f)
    }

    @Test fun `mostly unheard tank does not calibrate`() {
        val ledger = InjectedFuelLedger(
            InjectedFuelState(baseLiters = 52f, counts = 500_000, uncoveredKm = 200.0, sinceFull = true),
        )
        ledger.onFullTank(40f, 10f, 1_400.0)
        assertEquals(INITIAL_ML_PER_COUNT, ledger.state.mlPerCount, 0f)
    }

    @Test fun `sender overrules only a clear and lasting disagreement`() {
        val check = SenderDisagreement()
        assertFalse((0..1_200).any { check.accept(35f, 40f, true, it * 1_000L) })
        assertTrue((2_000..2_600).any { check.accept(30f, 40f, true, it * 1_000L) })
        assertFalse((3_000..4_000).any { check.accept(50f, 40f, false, it * 1_000L) })
    }
}
