package com.ts10.inspector.vehicle3d

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLayerTest {
    private val look = CarAppearance(0, true, emptySet(), listOf(0f, 0f), 369)
    private val points = floatArrayOf(0f, 0f, -100f, -50f, 100f, 50f)
    private val policy = CarLayerPolicy().apply { drawn(look, points, 0f, 1_000L) }

    private fun moved(dx: Float, stretch: Float = 1f) =
        FloatArray(points.size) { points[it] * stretch + if (it % 2 == 0) dx else 0f }

    @Test
    fun `a straight road keeps the same car image`() {
        assertEquals(CarLayerShift(0f, 0f), policy.reuse(look, points, 0.2f, 9_000L))
    }

    @Test
    fun `a light change or an opening door redraws the car at once`() {
        assertNull(policy.reuse(look.copy(litLights = setOf("LUZ_FRENO")), points, 0f, 1_001L))
        assertNull(policy.reuse(look.copy(parts = listOf(0.1f, 0f)), points, 0f, 1_001L))
    }

    @Test
    fun `in a bend the image slides with the camera and is refreshed ten times a second`() {
        assertEquals(CarLayerShift(3f, 0f), policy.reuse(look, moved(3f), 0f, 1_050L))
        assertNull(policy.reuse(look, moved(3f), 0f, 1_100L))
        assertNull(policy.reuse(look, points, 5f, 1_100L))
    }

    @Test
    fun `a view change that deforms the car is never reused`() {
        assertNotNull(policy.reuse(look, moved(0f, 1.01f), 0f, 1_010L))
        assertNull(policy.reuse(look, moved(0f, 1.05f), 0f, 1_010L))
    }

    @Test
    fun `cheap frames reach 30 fps with an expensive one in between and respect the GPU limit`() {
        val pacer = FramePacer(33)
        var total = 0L
        var busy = 0L
        repeat(120) {
            val cost = if (it % 3 == 0) 26L else 5L
            total += cost + pacer.delayAfter(cost, 0.4f)
            busy += cost
        }
        assertTrue("fps ${120_000 / total}", 120_000 / total in 27..30)
        assertTrue(busy.toFloat() / total <= 0.42f)
    }

    @Test
    fun `slow frames are spaced to leave the GPU free`() {
        val pacer = FramePacer(33)
        assertEquals(60L, pacer.delayAfter(40, 0.4f))
    }
}
