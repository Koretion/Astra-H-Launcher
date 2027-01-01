package com.ts10.inspector.vehicle

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverheatChimeTest {
    @Test fun `sounds on entry and every thirty seconds only while overheating`() {
        val schedule = OverheatChimeSchedule()
        val chimes = (0L..100L).filter { second ->
            schedule.due(second * 1_000, if (second in 10..75) CoolingStatus.OVERHEATING else CoolingStatus.NORMAL)
        }
        assertEquals(listOf(10L, 40L, 70L), chimes)
    }

    @Test fun `cold engine stays silent and a quick relapse does not chime again`() {
        val schedule = OverheatChimeSchedule()
        assertFalse(schedule.due(0, CoolingStatus.RUNS_COLD))
        assertTrue(schedule.due(1_000, CoolingStatus.OVERHEATING))
        assertFalse(schedule.due(5_000, CoolingStatus.NORMAL))
        assertFalse(schedule.due(9_000, CoolingStatus.OVERHEATING))
    }

    @Test fun `waveform is audible short and has no clicks at its ends`() {
        val samples = OverheatChime.samples()
        assertEquals(1.6, samples.size / OverheatChime.SAMPLE_RATE.toDouble(), 0.01)
        assertTrue(samples.maxOf { abs(it.toInt()) } in 15_000..30_000)
        assertTrue(abs(samples.first().toInt()) < 100 && abs(samples.last().toInt()) < 100)
    }
}
