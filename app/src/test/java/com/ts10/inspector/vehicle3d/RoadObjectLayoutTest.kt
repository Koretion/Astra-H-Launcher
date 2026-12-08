package com.ts10.inspector.vehicle3d

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadObjectLayoutTest {
    private fun car(id: Long, lateral: Float, ahead: Float, kind: Vehicle3dRoadObjectKind = Vehicle3dRoadObjectKind.CAR) =
        Vehicle3dRoadObject(id, kind, lateral, ahead, egoLane = false)

    @Test
    fun dropsVehiclesOffTheRoadAndCentresTheRest() {
        // Dos carriles y el coche en el derecho: solo existe el carril -1 a la izquierda.
        val result = arrangeRoadObjects(listOf(car(1, -0.8f, 10f), car(2, -2.3f, 12f), car(3, 0.2f, 20f)), 2, 0)
        assertEquals(listOf(1L, 3L), result.map { it.id }.sorted())
        assertEquals(-1f, result.first { it.id == 1L }.lateralLanes)
        assertTrue(result.first { it.id == 3L }.egoLane)
    }

    @Test
    fun vehiclesInTheSameLaneDoNotOverlap() {
        val result = arrangeRoadObjects(listOf(car(1, 0f, 2.5f), car(2, 0.1f, 2.5f + 3f)), 2, 0)
        val first = result.first { it.id == 1L }
        val second = result.first { it.id == 2L }
        assertTrue(second.aheadMeters >= first.aheadMeters + ROAD_OBJECT_LENGTH.getValue(Vehicle3dRoadObjectKind.CAR))
    }

    @Test
    fun duplicateTrackOfTheSameCarIsDropped() {
        val result = arrangeRoadObjects(listOf(car(1, 0f, 8f), car(2, 0.2f, 8.6f)), 2, 0)
        assertEquals(1, result.size)
    }

    @Test
    fun stationaryVehicleBesideTheRoadStaysDimmedOnTheShoulder() {
        val parked = car(1, 1.0f, 15f).copy(stationary = true)
        val result = arrangeRoadObjects(listOf(parked), 2, 0)
        assertEquals(0.85f, result.single().lateralLanes)
        assertTrue(result.single().stationary)
    }

    @Test
    fun stationaryVehicleInTheOwnLaneIsNotDimmed() {
        val result = arrangeRoadObjects(listOf(car(1, 0.1f, 15f).copy(stationary = true)), 2, 0)
        assertTrue(!result.single().stationary)
    }

    @Test
    fun parkedCarIsDetectedFromClosingAtTheOwnSpeed() {
        val estimator = RoadObjectMotionEstimator()
        // A 50 km/h (13,9 m/s) un coche parado se acerca 13,9 m cada segundo.
        estimator.update(0L, 50f, listOf(car(1, 1f, 30f), car(2, -1f, 30f)))
        val result = estimator.update(1_000L, 50f, listOf(car(1, 1f, 16.2f), car(2, -1f, 29f)))
        assertTrue(result.first { it.id == 1L }.stationary)
        assertTrue(!result.first { it.id == 2L }.stationary)
    }

    @Test
    fun closingFastInTheOwnLaneIsADanger() {
        val near = car(1, 0f, 15f).copy(closingMps = -10f)
        val far = car(2, 1f, 15f).copy(closingMps = -10f)
        val result = arrangeRoadObjects(listOf(near, far), 2, 1)
        assertTrue(result.first { it.id == 1L }.danger)
        assertTrue(!result.first { it.id == 2L }.danger)
        assertTrue(!arrangeRoadObjects(listOf(car(1, 0f, 30f).copy(closingMps = -10f)), 2, 0).single().danger)
    }

    @Test
    fun oncomingCarMayUseTheOppositeLaneOnATwoWayRoad() {
        val oncoming = car(1, -1f, 20f).copy(oncoming = true)
        assertEquals(-1f, arrangeRoadObjects(listOf(oncoming), 1, 0, twoWay = true).single().lateralLanes)
        assertTrue(arrangeRoadObjects(listOf(oncoming), 1, 0).isEmpty())
    }

    @Test
    fun onlyTheNearestObjectInOwnLaneIsKept() {
        val placed = listOf(
            car(1, 0f, 30f).copy(egoLane = true),
            car(2, 0f, 12f).copy(egoLane = true),
            car(3, -1f, 5f),
        )
        assertEquals(listOf(2L), nearestAhead(placed).map { it.id })
        assertTrue(nearestAhead(listOf(car(3, -1f, 5f))).isEmpty())
    }
}
