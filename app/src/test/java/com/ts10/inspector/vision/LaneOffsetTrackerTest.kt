package com.ts10.inspector.vision

import com.ts10.inspector.vehicle.RearWheelYawAccumulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class LaneOffsetTrackerTest {
    private val tracker = LaneOffsetTracker()
    private var now = 0L

    /** Recorre [seconds] con la guiñada dada en grados/s y devuelve la primera detección. */
    private fun drive(seconds: Double, side: Int = 1, from: Long = 0L, kmh: Float = 80f, yaw: (Double) -> Double): LaneOffset? {
        var found: LaneOffset? = null
        repeat((seconds * 10).toInt()) {
            tracker.add(now, kmh, Math.toRadians(yaw(it / 10.0)).toFloat())
            if (found == null) found = tracker.detect(side, from)
            now += 100
        }
        return found
    }

    /** Doblete de 5 s que desplaza unos 3,3 m a 80 km/h. */
    private fun change(t: Double) = 2.1 * sin(2 * PI * t / 5.0)

    @Test
    fun `a lane change is measured in metres on a straight road`() {
        drive(3.0) { 0.0 }
        val offset = drive(5.0) { change(it) }
        assertNotNull(offset)
        assertTrue("$offset", offset!!.meters in 2f..4f)
    }

    @Test
    fun `it is recognised inside a steady bend and only towards the indicated side`() {
        drive(3.0) { -3.0 }
        val start = now
        assertNull(drive(5.0, side = -1, from = start - 1_200) { -3.0 + change(it) })
        now += 20_000
        drive(3.0) { -3.0 }
        assertNotNull(drive(5.0, side = 1) { -3.0 + change(it) })
    }

    @Test
    fun `entering a bend or driving straight is not a lane change`() {
        drive(3.0) { 0.0 }
        assertNull(drive(6.0) { minOf(it, 2.0) * 1.5 })
        now += 20_000
        assertNull(drive(12.0) { 0.1 * sin(it * 7) })
    }

    @Test
    fun `a manoeuvre before the indicator does not count`() {
        drive(3.0) { 0.0 }
        drive(5.0) { change(it) }
        assertNull(drive(4.0, from = now) { 0.0 })
    }

    @Test
    fun `rear wheels average gives a fine yaw rate`() {
        val wheels = RearWheelYawAccumulator()
        assertNull(wheels.take())
        // 0,22 km/h entre ruedas son 2,35 grados/s hacia la izquierda.
        repeat(9) { wheels.add(79.89f, 80.11f) }
        val reading = wheels.take()!!
        assertEquals(80f, reading.speedKmh, 0.01f)
        assertEquals(2.35f, Math.toDegrees(reading.yawRateRadS.toDouble()).toFloat(), 0.03f)
        assertNull(wheels.take())
    }
}
