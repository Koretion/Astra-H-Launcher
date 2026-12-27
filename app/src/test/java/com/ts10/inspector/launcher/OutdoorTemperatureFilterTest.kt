package com.ts10.inspector.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

class OutdoorTemperatureFilterTest {
    private val filter = OutdoorTemperatureFilter()

    @Test
    fun `drops at once and does not rise with the engine heat while stopped`() {
        assertEquals(23f, filter.resolve(23f, 0, 0L), 0f)
        assertEquals(18.5f, filter.resolve(18.5f, 40, 1_000L), 0f)
        assertEquals(18.5f, filter.resolve(24f, 0, 600_000L), 0f)
    }

    @Test
    fun `rises slowly while driving and starts over after reset`() {
        filter.resolve(18f, 50, 0L)
        var shown = 0f
        for (second in 1..60) shown = filter.resolve(25f, 50, second * 1_000L)
        assertEquals(19f, shown, 0f)
        filter.reset()
        assertEquals(25f, filter.resolve(25f, 0, 61_000L), 0f)
    }
}
