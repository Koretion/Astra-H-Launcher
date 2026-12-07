package com.ts10.inspector.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadObjectDistanceTest {
    private fun track(kind: RoadObjectKind, left: Float, top: Float, right: Float, bottom: Float) = TrackedRoadObject(
        id = 1,
        kind = kind,
        confidence = 0.8f,
        box = NormalizedDetectionBox(left, top, right, bottom),
        hits = 3,
        missedInferences = 0,
        ageMs = 1_000,
        lastSeenAgeMs = 0,
        horizontalMotion = HorizontalMotion.STABLE,
        relativeMotion = RelativeRoadMotion.STABLE,
        horizontalVelocity = 0f,
        areaVelocity = 0f,
        laneRelation = RoadLaneRelation.EGO,
    )

    @Test
    fun agreeingEstimatesGiveThatDistance() {
        // A 15 m: 0,75 / 15 = 0,05 bajo el horizonte; ancho 0,6 * 1,8 / (15 * 16/9) = 0,0405.
        val result = estimateRoadObjectDistance(track(RoadObjectKind.CAR, 0.48f, 0.38f, 0.5205f, 0.45f))
        assertEquals(15f, result.groundMeters!!, 0.01f)
        assertEquals(15f, result.widthMeters!!, 0.1f)
        assertEquals(15f, result.meters, 0.1f)
    }

    @Test
    fun farCarLeansOnItsWidth() {
        // El suelo dice 37,5 m (2 px de error ya son metros); la anchura dice 20 m.
        val result = estimateRoadObjectDistance(track(RoadObjectKind.CAR, 0.485f, 0.39f, 0.5154f, 0.42f))
        assertTrue(result.meters < 26f)
    }

    @Test
    fun carCutByTheImageEdgeUsesOnlyTheGround() {
        val result = estimateRoadObjectDistance(track(RoadObjectKind.CAR, 0f, 0.4f, 0.2f, 0.55f))
        assertNull(result.widthMeters)
        assertEquals(result.groundMeters!!, result.meters, 0.001f)
    }

    @Test
    fun laneLinesPlaceACarInItsLaneOnABend() {
        // Carril propio torcido a la derecha a lo lejos: un coche en x=0,62 sigue en él.
        val lane = RoadLaneGeometry(
            left = RoadLaneBoundary(0.55f, 0.45f, 0.30f, 0.90f, 0.8f),
            right = RoadLaneBoundary(0.65f, 0.45f, 0.70f, 0.90f, 0.8f),
            confidence = 0.8f,
        )
        val car = track(RoadObjectKind.CAR, 0.58f, 0.40f, 0.66f, 0.47f)
        val lateral = estimateRoadObjectLateral(car, 12f, lane)
        assertTrue(lateral.fromLaneLines)
        assertTrue(kotlin.math.abs(lateral.lanes) < 0.5f)
    }

    @Test
    fun withoutLaneLinesTheCameraAxisIsUsed() {
        // 3,5 m a la derecha a 15 m: (3,5 * 0,6) / (15 * 16/9) = 0,0788 del ancho desde el centro.
        val car = track(RoadObjectKind.CAR, 0.5588f, 0.40f, 0.5988f, 0.45f)
        val lateral = estimateRoadObjectLateral(car, 15f, null)
        assertEquals(1f, lateral.lanes, 0.02f)
    }
}
