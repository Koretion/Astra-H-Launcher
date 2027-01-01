package com.ts10.inspector.vehicle

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineCoolingDetectorTest {
    private fun EngineCoolingDetector.drive(seconds: LongRange, celsius: Int, speed: Int): CoolingStatus {
        for (second in seconds) accept(second * 1_000, celsius, speed)
        return status
    }

    @Test fun `cold motorway trip of 2026-12-25 warns`() {
        val detector = EngineCoolingDetector()
        assertEquals(CoolingStatus.NORMAL, detector.drive(0L..700L, 72, 85))
        assertEquals(CoolingStatus.RUNS_COLD, detector.drive(701L..730L, 72, 85))
    }

    @Test fun `healthy engine and its warm up do not warn`() {
        val detector = EngineCoolingDetector()
        detector.drive(0L..420L, 50, 85)
        assertEquals(CoolingStatus.NORMAL, detector.drive(421L..2_000L, 84, 85))
    }

    @Test fun `city traffic cannot prove a cold engine`() {
        assertEquals(CoolingStatus.NORMAL, EngineCoolingDetector().drive(0L..2_000L, 70, 30))
    }

    @Test fun `overheating warns within seconds even when stopped and clears with margin`() {
        val detector = EngineCoolingDetector()
        assertEquals(CoolingStatus.NORMAL, detector.drive(0L..3L, 110, 0))
        assertEquals(CoolingStatus.OVERHEATING, detector.drive(4L..6L, 111, 0))
        assertEquals(CoolingStatus.OVERHEATING, detector.drive(7L..20L, 107, 0))
        assertEquals(CoolingStatus.NORMAL, detector.drive(21L..30L, 104, 0))
    }

    @Test fun `normal fan temperature does not warn`() {
        assertEquals(CoolingStatus.NORMAL, EngineCoolingDetector().drive(0L..900L, 104, 0))
    }
}
