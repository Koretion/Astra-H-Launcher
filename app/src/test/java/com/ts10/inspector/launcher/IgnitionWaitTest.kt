package com.ts10.inspector.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IgnitionWaitTest {
    @Test
    fun `screen still on after switching off does not start the music`() {
        val wait = IgnitionWait()
        for (time in 0L..11_000L step 1_000L) assertFalse(wait.accept(time, screenOn = true, engineRunning = false))
    }

    @Test
    fun `waking up after the freeze starts it once the screen is on`() {
        val wait = IgnitionWait()
        assertFalse(wait.accept(0, screenOn = true, engineRunning = false))
        assertFalse(wait.accept(1_176_000, screenOn = false, engineRunning = false))
        assertTrue(wait.accept(1_177_000, screenOn = true, engineRunning = false))
    }

    @Test
    fun `engine must run for several seconds`() {
        val wait = IgnitionWait()
        for (time in 0L..3_000L step 1_000L) assertFalse(wait.accept(time, screenOn = true, engineRunning = true))
        assertFalse(wait.accept(4_000, screenOn = true, engineRunning = false))
        for (time in 5_000L..9_000L step 1_000L) assertFalse(wait.accept(time, screenOn = true, engineRunning = true))
        assertTrue(wait.accept(10_000, screenOn = true, engineRunning = true))
    }
}
