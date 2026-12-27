package com.ts10.inspector.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelTravelTest {
    // Hacia el norte: 0,001 grados son 111 m. Acceso de 111 m, túnel de 1113 m y salida.
    private fun road(id: Long, from: Double, to: Double, vararg tags: Pair<String, String>) = OsmRoadWay(
        id, mapOf("highway" to "trunk", "ref" to "A-1", "oneway" to "yes", *tags),
        listOf(OsmCoordinate(from, -3.0), OsmCoordinate((from + to) / 2, -3.0), OsmCoordinate(to, -3.0)),
    )
    private val access = road(1, 40.0, 40.001, "maxspeed" to "100")
    private val tunnel = road(2, 40.001, 40.011, "tunnel" to "yes", "maxspeed" to "80", "lanes" to "3")
    private val exit = road(3, 40.011, 40.05)
    /** Sale del mismo nodo que el túnel, desviándose unos 20 grados. */
    private val ramp = OsmRoadWay(
        4, mapOf("highway" to "trunk_link", "oneway" to "yes"),
        listOf(OsmCoordinate(40.001, -3.0), OsmCoordinate(40.003, -2.999)),
    )
    private val ways = listOf(exit, ramp, tunnel, access)
    private val start = OsmCoordinate(40.0005, -3.0001)

    private fun travel(meters: Double, ways: List<OsmRoadWay> = this.ways) =
        travelAlongRoad(ways, access, start, 0f, meters)!!

    @Test
    fun `follows the same road into the tunnel and out of it`() {
        assertEquals(1L, travel(10.0).way.id)
        assertTrue(travel(10.0).nearTunnel)
        val inside = travel(500.0)
        assertEquals(2L, inside.way.id)
        assertEquals(40.0005 + 500 / 111_320.0, inside.position.latitude, 1e-5)
        assertTrue(inside.nearTunnel)
        assertEquals(3L, travel(1_300.0).way.id)
        assertTrue(travel(1_300.0).nearTunnel)
        assertFalse(travel(2_000.0).nearTunnel)
    }

    @Test
    fun `keeps limit and lanes of the tunnel`() {
        val inside = travel(500.0)
        val road = matchOsmRoad(
            ways, inside.position.latitude, inside.position.longitude, inside.bearing, inside.way.id, 65.0,
            speedKmh = 80f, lastWay = inside.way,
        )
        assertEquals(2L, road?.wayId)
        assertEquals(80, road?.maxSpeedKmh)
        assertEquals(3, road?.lanesInTravelDirection)
    }

    @Test
    fun `a tunnel whose end is not downloaded is kept`() {
        val inside = travel(1_500.0, listOf(access, tunnel))
        assertEquals(2L, inside.way.id)
        assertTrue(inside.nearTunnel)
    }

    @Test
    fun `losing gps on an open road is not a tunnel`() {
        val open = road(5, 40.001, 40.011)
        assertFalse(travel(300.0, listOf(access, open)).nearTunnel)
        assertFalse(isTunnel(mapOf("tunnel" to "building_passage")))
    }

    @Test
    fun `two way road is followed against its drawing direction`() {
        val twoWay = tunnel.copy(tags = tunnel.tags + ("oneway" to "no"))
        val south = travelAlongRoad(listOf(twoWay), twoWay, OsmCoordinate(40.01, -3.0), 180f, 300.0)!!
        assertEquals(40.01 - 300 / 111_320.0, south.position.latitude, 1e-5)
        assertEquals(180f, south.bearing, 0.5f)
    }
}
