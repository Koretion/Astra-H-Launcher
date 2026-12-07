package com.ts10.inspector.vehicle3d

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadObjectMotionEstimatorTest {
    private fun car(id: Long, lateral: Float, ahead: Float) =
        Vehicle3dRoadObject(id, Vehicle3dRoadObjectKind.CAR, lateral, ahead, egoLane = false)

    @Test
    fun measuresClosingSpeed() {
        val estimator = RoadObjectMotionEstimator()
        estimator.update(0L, 50f, listOf(car(1, 0f, 30f)))
        val result = estimator.update(1_000L, 50f, listOf(car(1, 0f, 25f)))
        assertEquals(-5f, result.single().closingMps, 0.01f)
    }

    @Test
    fun lostVehicleKeepsMovingAtItsSpeedForAWhile() {
        val estimator = RoadObjectMotionEstimator()
        estimator.update(0L, 50f, listOf(car(1, 0f, 30f)))
        estimator.update(1_000L, 50f, listOf(car(1, 0f, 25f)))
        val coasting = estimator.update(2_000L, 50f, emptyList())
        assertEquals(20f, coasting.single().aheadMeters, 0.01f)
        assertTrue(estimator.update(3_500L, 50f, emptyList()).isEmpty())
    }

    @Test
    fun staleTrackIsPredictedInsteadOfUsingItsOldBox() {
        val estimator = RoadObjectMotionEstimator()
        estimator.update(0L, 50f, listOf(car(1, 0f, 30f)))
        estimator.update(1_000L, 50f, listOf(car(1, 0f, 25f)))
        val result = estimator.update(2_000L, 50f, listOf(car(1, 0f, 25f)), staleIds = setOf(1L))
        assertEquals(20f, result.single().aheadMeters, 0.01f)
    }

    @Test
    fun reappearingVehicleReplacesItsPrediction() {
        val estimator = RoadObjectMotionEstimator()
        estimator.update(0L, 50f, listOf(car(1, 0f, 30f)))
        estimator.update(1_000L, 50f, listOf(car(1, 0f, 25f)))
        val result = estimator.update(2_000L, 50f, listOf(car(2, 0.1f, 21f)))
        assertEquals(listOf(2L), result.map { it.id })
    }

    @Test
    fun oncomingCarIsRecognisedButAParkedOneIsNot() {
        val estimator = RoadObjectMotionEstimator()
        // A 50 km/h (13,9 m/s): uno viene a 50 km/h de frente (cierra a 27,8 m/s); otro está aparcado.
        estimator.update(0L, 50f, listOf(car(1, -1f, 60f), car(2, 1f, 40f)))
        val result = estimator.update(1_000L, 50f, listOf(car(1, -1f, 32.2f), car(2, 1f, 26.1f)))
        assertTrue(result.first { it.id == 1L }.oncoming)
        assertTrue(!result.first { it.id == 2L }.oncoming)
    }
}
