package com.ts10.inspector.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LaneChangeDetectorTest {
    private val logs = mutableListOf<String>()
    private val detector = LaneChangeDetector { logs += it }
    private var now = 0L

    /** Feeds [durationMs] of 10 Hz samples. */
    private fun drive(
        durationMs: Long,
        steering: Float?,
        speed: Float = 45f,
        left: Boolean = false,
        right: Boolean = false,
        lane: RoadLaneGeometry? = null,
        lanes: Int? = 2,
        curvature: Float? = null,
    ): Int {
        var result = detector.laneFromRight
        val end = now + durationMs
        while (now < end) {
            result = detector.update(LaneChangeSample(now, speed, steering, left, right, lane, lanes, curvature))
            now += 100
        }
        return result
    }

    @Test
    fun `steering S shape confirms an indicated change to the left lane`() {
        // Straight-ahead reading of the real Astra sensor is about +4.5 deg.
        drive(3_000, steering = 4.5f)
        drive(1_000, steering = 4.5f + 6f, left = true)
        val lane = drive(1_500, steering = 4.5f - 3f, left = true)
        assertEquals(1, lane)
        assertTrue(logs.toString(), logs.last().contains("decision=commit") && logs.last().contains("steering=s-shape"))
    }

    @Test
    fun `real right lane change shape is recognised and bounded by the OSM edge`() {
        drive(3_000, steering = 4.5f, lanes = 3)
        // Capture of 2026-11-23 at 42 km/h: the wheel moves right (-6 deg) just before the first
        // flash reaches the CAN, then counter-steers.
        drive(800, steering = -1.5f, lanes = 3)
        drive(200, steering = -1.5f, right = true, lanes = 3)
        val lane = drive(2_000, steering = 7.5f, right = true, lanes = 3)
        // Index 0 is the rightmost lane: the change is rejected at the OSM edge from lane 0.
        assertEquals(0, lane)
        assertTrue(logs.last().contains("reject:osm-edge"))
    }

    @Test
    fun `junction turn with the indicator never moves the lane`() {
        drive(3_000, steering = 4.5f, speed = 30f, lanes = 3)
        drive(1_000, steering = 4.5f + 20f, speed = 18f, left = true, lanes = 3)
        drive(2_000, steering = 4.5f + 150f, speed = 15f, left = true, lanes = 3)
        val lane = drive(6_000, steering = 4.5f - 10f, speed = 22f, lanes = 3)
        assertEquals(0, lane)
        assertTrue(logs.last().contains("reject"))
    }

    @Test
    fun `city lane change with large steering at low speed is confirmed`() {
        drive(3_000, steering = 4.5f, speed = 22f)
        drive(1_500, steering = 4.5f + 40f, speed = 22f, left = true)
        val lane = drive(1_500, steering = 4.5f - 40f, speed = 22f, left = true)
        assertEquals(1, lane)
        assertTrue(logs.toString(), logs.last().contains("decision=commit") && logs.last().contains("steering=s-shape"))
    }

    /** Feeds real 5 Hz CAN steering readings, holding each one for 200 ms. */
    private fun replay(
        steering: List<Float>,
        speed: Float,
        left: Boolean = false,
        right: Boolean = false,
        curvature: Float? = null,
    ): Int {
        var result = detector.laneFromRight
        steering.forEach {
            result = drive(200, steering = it, speed = speed, left = left, right = right, curvature = curvature)
        }
        return result
    }

    @Test
    fun `return to the right lane inside a right bend is confirmed with the OSM curvature`() {
        // Capture of 2026-12-13 at 43 km/h: left change, straight, then back to the right while the
        // road bends right (~290 m radius, which the steady -7.5 deg wheel afterwards implies).
        drive(3_000, steering = 3f, speed = 42f)
        replay(listOf(3f, 4.5f, 9f, 10.5f, 13.5f, 15f, 18f, 21f, 24f, 24f, 22.5f, 18f, 12f, 9f, 4.5f, 1.5f, 0f, 0f),
            speed = 43f, left = true)
        assertEquals(1, detector.laneFromRight)
        replay(listOf(0f, 1.5f, 1.5f, 1.5f, 1.5f, 1.5f, 1.5f, 1.5f, 0f, 0f, 0f, -1.5f, -1.5f, 0f, 0f, 0f, 0f, 1.5f,
            1.5f, 3f, 3f, 3f, 1.5f, 0f), speed = 43f)
        val bend = -1f / 290f
        replay(listOf(-4.5f, -6f, -7.5f, -9f, -7.5f, -6f, -3f, -3f, -3f, -6f, -6f), speed = 44f, right = true,
            curvature = bend)
        val lane = replay(listOf(-7.5f, -9f, -10.5f, -10.5f, -9f, -9f, -7.5f, -7.5f, -7.5f, -7.5f, -7.5f),
            speed = 45f, curvature = bend)
        assertEquals(0, lane)
        assertTrue(logs.toString(), logs.last().contains("decision=commit") && logs.last().contains("side=right"))
    }

    @Test
    fun `same right bend without OSM curvature stays a rejected turn`() {
        drive(3_000, steering = 1.5f, speed = 44f, lanes = 2)
        replay(listOf(-4.5f, -6f, -7.5f, -9f, -7.5f, -6f, -3f, -3f, -3f, -6f, -6f), speed = 44f, right = true)
        val lane = replay(listOf(-7.5f, -9f, -10.5f, -10.5f, -9f, -9f, -7.5f, -7.5f, -7.5f, -10.5f, -13.5f, -18f,
            -21f, -21f, -19.5f, -18f, -18f, -15f, -9f), speed = 45f)
        assertEquals(0, lane)
        assertTrue(logs.toString(), logs.none { it.contains("decision=commit") })
    }

    @Test
    fun `following a bend with the indicator on never counts`() {
        val bend = -1f / 250f
        drive(3_000, steering = 1.5f, speed = 45f, curvature = 0f)
        // The wheel follows the road exactly: no S-shape relative to the bend.
        val roadSteer = 1.5f - Math.toDegrees(kotlin.math.atan(2.61 / 250.0)).toFloat() * 16f
        drive(1_000, steering = (1.5f + roadSteer) / 2f, speed = 45f, right = true, curvature = bend)
        drive(5_000, steering = roadSteer, speed = 45f, right = true, curvature = bend)
        val lane = drive(5_000, steering = roadSteer, speed = 45f, curvature = bend)
        assertEquals(0, lane)
        assertTrue(logs.toString(), logs.none { it.contains("decision=commit") })
    }

    @Test
    fun `left change right after a roundabout exit is confirmed`() {
        // Capture of 2026-12-13 at 42 km/h: the median baseline was -60 deg (exit still unwinding).
        drive(3_000, steering = 96f, speed = 30f)
        replay(listOf(93f, 91.5f, 87f, 84f, 79.5f, 69f, 54f, 30f, 1.5f, -24f, -45f, -61.5f, -75f, -79.5f,
            -82.5f, -84f, -79.5f, -72f, -66f, -60f, -45f, -24f), speed = 33f, right = true)
        replay(listOf(-12f, -3f, 3f, 4.5f), speed = 41f)
        val lane = replay(listOf(3f, 4.5f, 9f, 10.5f, 13.5f, 15f, 18f, 21f, 24f, 24f, 22.5f, 18f, 12f, 9f,
            4.5f, 1.5f, 0f, 0f), speed = 43f, left = true)
        assertEquals(1, lane)
        assertTrue(logs.toString(), logs.last().contains("decision=commit") && logs.last().contains("steering=s-shape"))
    }

    @Test
    fun `left change while the roundabout exit still unwinds is confirmed`() {
        // Capture of 2026-12-13: the indicator switches from right to left with the wheel at -58 deg.
        drive(3_000, steering = 117f, speed = 26f)
        replay(listOf(120f, 124.5f, 126f, 121.5f, 106.5f, 78f, 55.5f, 19.5f, -3f, -25.5f, -46.5f, -70.5f, -69f),
            speed = 30f, right = true)
        val lane = replay(listOf(-58.5f, -46.5f, -34.5f, -30f, -25.5f, -18f, -7.5f, 1.5f, 6f, 7.5f, 12f, 16.5f,
            18f, 15f, 10.5f, 6f, 4.5f, 4.5f, 0f, -7.5f, -10.5f, -15f, -13.5f), speed = 40f, left = true)
        assertEquals(1, lane)
        assertTrue(logs.toString(), logs.any { it.contains("decision=commit") && it.contains("side=left") })
        assertTrue(logs.toString(), logs.none { it.contains("decision=commit") && it.contains("side=right") })
    }

    @Test
    fun `roundabout exit unwinding into straight with the indicator never counts`() {
        drive(3_000, steering = 96f, speed = 25f)
        replay(listOf(60f, 20f, -20f, -60f, -84f, -60f, -30f, -10f), speed = 25f, right = true)
        drive(3_000, steering = 4.5f, speed = 30f, right = true)
        val lane = drive(5_000, steering = 4.5f, speed = 30f)
        assertEquals(0, lane)
        assertTrue(logs.toString(), logs.none { it.contains("decision=commit") })
    }

    @Test
    fun `camera excursion during a junction turn never moves the lane`() {
        drive(3_000, steering = 4.5f, speed = 20f, lane = lane(0f))
        drive(3_000, steering = 4.5f + 150f, speed = 20f, left = true, lane = lane(0.12f))
        drive(1_000, steering = 4.5f, speed = 20f, left = true, lane = lane(0f))
        val lane = drive(6_000, steering = 4.5f, speed = 25f, lane = lane(0f))
        assertEquals(0, lane)
        assertTrue(logs.toString(), logs.last().contains("reject:turn"))
    }

    @Test
    fun `indicator without steering or camera confirmation is rejected`() {
        drive(3_000, steering = 4.5f)
        drive(3_000, steering = 4.5f, left = true)
        val lane = drive(5_000, steering = 4.5f)
        assertEquals(0, lane)
        assertTrue(logs.last().contains("reject:no-confirmation"))
    }

    @Test
    fun `camera line crossing confirms the change without steering data`() {
        drive(1_000, steering = null, left = true, lane = lane(0f))
        drive(500, steering = null, left = true, lane = lane(0.12f))
        val lane = drive(300, steering = null, left = true, lane = lane(-0.10f))
        assertEquals(1, lane)
        assertTrue(logs.last().contains("camera=crossing"))
    }

    @Test
    fun `hazard lights and a single OSM lane never count`() {
        drive(3_000, steering = 4.5f)
        drive(2_000, steering = 10.5f, left = true, right = true)
        assertEquals(0, drive(2_000, steering = 1.5f, left = true, right = true))

        // Una vía de un carril sostenida (más que la espera de caída de carriles).
        drive(11_000, steering = 4.5f, lanes = 1)
        drive(1_000, steering = 10.5f, left = true, lanes = 1)
        assertEquals(0, drive(1_500, steering = 1.5f, left = true, lanes = 1))
        assertTrue(logs.last().contains("reject:osm-single-lane"))
    }

    @Test
    fun `brief OSM drop to one lane keeps the lane position`() {
        drive(3_000, steering = 4.5f, lanes = 3)
        drive(800, steering = 4.5f, left = true, lanes = 3)
        drive(1_000, steering = 10.5f, left = true, lanes = 3)
        assertEquals(1, drive(2_000, steering = 1.5f, left = true, lanes = 3))
        // OSM salta unos segundos a un ramal de un carril y vuelve.
        assertEquals(1, drive(5_000, steering = 4.5f, lanes = 1))
        assertEquals(1, drive(2_000, steering = 4.5f, lanes = 3))
    }

    private fun lane(offset: Float) = RoadLaneGeometry(
        left = RoadLaneBoundary(0.45f + offset, 0.43f, 0.15f + offset, 0.94f, 0.3f),
        right = RoadLaneBoundary(0.55f + offset, 0.43f, 0.85f + offset, 0.94f, 0.3f),
        confidence = 0.3f,
    )
}
