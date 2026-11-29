package com.ts10.inspector.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoadPositioningTest {
    private val origin = OsmCoordinate(36.7, -4.4)

    @Test
    fun projectsAlongTheBearingForTheFixAgeAndFilterDelay() {
        val east = projectRoadPosition(origin, 90f, 10f, 500L)
        assertEquals(10.0, approximateMeters(origin, east), 0.2)
        assertEquals(origin.latitude, east.latitude, 1e-7)
    }

    @Test
    fun oldFixesAndStoppedCarsAreBounded() {
        assertEquals(20.0, approximateMeters(origin, projectRoadPosition(origin, 0f, 10f, 12_000L)), 0.2)
        assertEquals(origin, projectRoadPosition(origin, null, 10f, 500L))
        assertEquals(origin, projectRoadPosition(origin, 0f, 0f, 500L))
    }

    @Test
    fun bearingIsHeldWhileStoppedAndDroppedAfterMovingAway() {
        val held = HeldBearing()
        assertNull(held.resolve(null, origin))
        assertEquals(200f, held.resolve(200f, origin))
        assertEquals(200f, held.resolve(null, OsmCoordinate(origin.latitude + 0.00005, origin.longitude)))
        assertNull(held.resolve(null, OsmCoordinate(origin.latitude + 0.0003, origin.longitude)))
    }
}
