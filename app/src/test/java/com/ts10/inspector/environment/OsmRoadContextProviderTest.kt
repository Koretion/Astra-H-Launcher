package com.ts10.inspector.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OsmRoadContextProviderTest {
    @Test
    fun `downloads one compact road envelope including its speed tags`() {
        val query = buildOsmRoadQuery(40.12345678, -3.87654321, 900)

        assertTrue("around:900,40.1234568,-3.8765432" in query)
        assertEquals(1, Regex("way\\(around:").findAll(query).count())
        assertTrue("out tags geom" in query)
    }

    @Test
    fun `at road speed the query also asks for the motorway well ahead`() {
        val query = buildOsmRoadQuery(40.0, -3.0, 300, 2_000)

        assertTrue("way(around:2000,40.0000000,-3.0000000)[\"highway\"~\"^(motorway|trunk)(_link)?$\"];" in query)
    }

    @Test
    fun `a small fallback reply keeps the motorway ahead but not old streets or far roads`() {
        fun way(id: Long, highway: String, latitude: Double) = OsmRoadWay(
            id, mapOf("highway" to highway, "maxspeed" to "100"),
            listOf(OsmCoordinate(latitude, -4.0), OsmCoordinate(latitude + 0.002, -4.0)),
        )
        val known = listOf(
            way(1, "motorway", 36.700), way(2, "motorway", 36.706), way(3, "residential", 36.706), way(4, "motorway", 36.9),
        )
        val merged = mergeMotorwayAhead(listOf(way(1, "motorway", 36.700)), known, OsmCoordinate(36.7, -4.0))

        assertEquals(listOf(1L, 2L), merged.map { it.id })
    }

    @Test
    fun `parses drivable ways from official OSM map fallback`() {
        val xml = """
            <osm version="0.6">
              <node id="1" lat="40.0" lon="-3.0" />
              <node id="2" lat="40.001" lon="-3.0" />
              <node id="3" lat="40.0" lon="-3.001" />
              <way id="42">
                <nd ref="1"/><nd ref="2"/>
                <tag k="highway" v="primary"/><tag k="maxspeed" v="80"/>
                <tag k="lanes" v="2"/>
              </way>
              <way id="43">
                <nd ref="1"/><nd ref="3"/><tag k="highway" v="footway"/>
              </way>
            </osm>
        """.trimIndent()

        val ways = parseOsmMapResponse(xml)

        assertEquals(1, ways.size)
        assertEquals(42L, ways.single().id)
        assertEquals("80", ways.single().tags["maxspeed"])
        assertEquals(2, ways.single().geometry.size)
    }

    @Test
    fun `fallback ways survive cache serialization`() {
        val original = listOf(
            OsmRoadWay(
                9L,
                mapOf("highway" to "secondary", "maxspeed" to "50", "lanes" to "2"),
                listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.001, -3.0)),
            ),
        )

        val restored = parseOsmRoadResponse(serializeOsmRoadWays(original))

        assertEquals(original, restored)
    }

    @Test
    fun `parses metric mph and unsupported speed values`() {
        assertEquals(30, parseMaxSpeedKmh("30"))
        assertEquals(80, parseMaxSpeedKmh("50 mph"))
        assertEquals(18, parseMaxSpeedKmh("10 knots"))
        assertNull(parseMaxSpeedKmh("ES:urban"))
        assertNull(parseMaxSpeedKmh("signals"))
    }

    @Test
    fun `uses directional lane count before estimated total`() {
        assertEquals(2 to false, resolveDirectionalLanes(mapOf("lanes:forward" to "2", "lanes" to "5"), true, false))
        assertEquals(3 to true, resolveDirectionalLanes(mapOf("lanes" to "5"), true, false))
        assertEquals(3 to false, resolveDirectionalLanes(mapOf("lanes" to "3"), true, true))
    }

    @Test
    fun `derives solid boundary from lane change restriction`() {
        val styles = resolveLaneLineStyles(3, "yes|not_left|no", "yes")

        assertEquals(listOf(RoadLineStyle.SOLID, RoadLineStyle.SOLID), styles)
        assertEquals(listOf(RoadLineStyle.NONE, RoadLineStyle.NONE), resolveLaneLineStyles(3, null, "no"))
    }

    @Test
    fun `matches nearby aligned road and applies directional tags`() {
        val road = OsmRoadWay(
            id = 42L,
            tags = mapOf(
                "highway" to "primary",
                "name" to "Avenida de prueba",
                "maxspeed:forward" to "70",
                "maxspeed:backward" to "50",
                "lanes:forward" to "2",
                "lanes:backward" to "1",
                "divider" to "solid_line",
            ),
            geometry = listOf(
                OsmCoordinate(40.0000, -3.0000),
                OsmCoordinate(40.0100, -3.0000),
            ),
        )

        val match = matchOsmRoad(
            ways = listOf(road),
            latitude = 40.005,
            longitude = -3.00005,
            bearingDegrees = 2f,
            previousWayId = null,
            maxDistanceMeters = 40.0,
        )

        assertNotNull(match)
        assertEquals(70, match?.maxSpeedKmh)
        assertEquals(2, match?.lanesInTravelDirection)
        assertFalse(match?.lanesEstimated ?: true)
        assertEquals(RoadLineStyle.SOLID, match?.centerLineStyle)
        assertTrue((match?.distanceMeters ?: 100.0) < 10.0)
    }

    @Test
    fun `rejects road outside matching radius`() {
        val road = OsmRoadWay(
            id = 1,
            tags = mapOf("highway" to "residential", "maxspeed" to "30"),
            geometry = listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.01, -3.0)),
        )

        val match = matchOsmRoad(listOf(road), 40.005, -3.002, 0f, null, 40.0)

        assertNull(match)
    }

    @Test
    fun `rejects travel against a one way road`() {
        val road = OsmRoadWay(
            id = 2,
            tags = mapOf("highway" to "primary", "oneway" to "yes", "maxspeed" to "50"),
            geometry = listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.01, -3.0)),
        )

        assertNull(matchOsmRoad(listOf(road), 40.005, -3.0, 180f, null, 40.0))
        assertNotNull(matchOsmRoad(listOf(road), 40.005, -3.0, 0f, null, 40.0))
    }

    @Test
    fun `nearby road without speed does not hide selected known limit`() {
        val selected = OsmRoadWay(
            id = 10,
            tags = mapOf("highway" to "primary", "maxspeed" to "80"),
            geometry = listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.01, -3.0)),
        )
        val untaggedParallel = OsmRoadWay(
            id = 11,
            tags = mapOf("highway" to "residential"),
            geometry = listOf(OsmCoordinate(40.0, -2.99996), OsmCoordinate(40.01, -2.99996)),
        )

        val match = matchOsmRoad(
            listOf(selected, untaggedParallel),
            40.005,
            -3.00001,
            0f,
            null,
            40.0,
        )

        assertEquals(80, match?.maxSpeedKmh)
    }

    @Test
    fun `motorway does not jump to a nearby street it does not touch`() {
        val motorway = OsmRoadWay(
            id = 30,
            tags = mapOf("highway" to "motorway", "ref" to "MA-20", "maxspeed" to "120", "oneway" to "yes"),
            geometry = listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.01, -3.0)),
        )
        // Unos 25 m al este, pegada a la posición medida.
        val street = OsmRoadWay(
            id = 31,
            tags = mapOf("highway" to "residential", "name" to "Calle paralela", "maxspeed" to "30"),
            geometry = listOf(OsmCoordinate(40.002, -2.9997), OsmCoordinate(40.008, -2.9997)),
        )
        val ways = listOf(motorway, street)

        assertEquals(30L, matchOsmRoad(ways, 40.005, -2.9997, 0f, 30L, 65.0)?.wayId)
        assertEquals(31L, matchOsmRoad(ways, 40.005, -2.9997, 0f, null, 65.0)?.wayId)
    }

    @Test
    fun `at motorway speed a street is never matched even as the only candidate`() {
        val motorway = OsmRoadWay(
            id = 30,
            tags = mapOf("highway" to "motorway", "ref" to "MA-20", "maxspeed" to "100", "oneway" to "yes"),
            geometry = listOf(OsmCoordinate(39.99, -3.0), OsmCoordinate(40.0, -3.0)),
        )
        fun parallel(highway: String) = OsmRoadWay(
            id = 31,
            tags = mapOf("highway" to highway, "name" to "Calle paralela", "maxspeed" to "50"),
            geometry = listOf(OsmCoordinate(40.002, -2.9997), OsmCoordinate(40.008, -2.9997)),
        )
        fun match(way: OsmRoadWay, previous: OsmRoadWay?, speedKmh: Float) =
            matchOsmRoad(listOf(way), 40.005, -2.9997, 0f, previous?.id, 65.0, speedKmh = speedKmh, lastWay = previous)?.wayId

        assertNull(match(parallel("residential"), null, 85f))
        // La autovía ya no está en la caché nueva: se compara con la copia de la última vía.
        assertNull(match(parallel("secondary"), motorway, 85f))
        assertEquals(31L, match(parallel("secondary"), null, 85f))
        assertEquals(31L, match(parallel("residential"), motorway, 40f))
    }

    @Test
    fun `at speed the motorway still continues into a road it touches`() {
        val motorway = OsmRoadWay(
            id = 30,
            tags = mapOf("highway" to "motorway", "oneway" to "yes"),
            geometry = listOf(OsmCoordinate(39.99, -3.0), OsmCoordinate(40.0, -3.0)),
        )
        val trunk = OsmRoadWay(
            id = 32,
            tags = mapOf("highway" to "trunk", "maxspeed" to "80"),
            geometry = listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.01, -3.0)),
        )
        assertEquals(
            32L,
            matchOsmRoad(listOf(trunk), 40.005, -3.0, 0f, 30L, 65.0, speedKmh = 90f, lastWay = motorway)?.wayId,
        )
    }

    @Test
    fun `inherits a unique speed from an adjacent segment of the same named road`() {
        val selected = OsmRoadWay(
            id = 20,
            tags = mapOf("highway" to "primary", "name" to "Avenida continua"),
            geometry = listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.01, -3.0)),
        )
        val taggedContinuation = OsmRoadWay(
            id = 21,
            tags = mapOf("highway" to "primary", "name" to "Avenida continua", "maxspeed" to "50"),
            geometry = listOf(OsmCoordinate(40.0, -2.9999), OsmCoordinate(40.01, -2.9999)),
        )

        val match = matchOsmRoad(listOf(selected, taggedContinuation), 40.005, -3.0, 0f, null, 40.0)

        assertEquals(50, match?.maxSpeedKmh)
    }

    @Test
    fun `curvature at the car matches a right bend radius and flips with direction`() {
        // Arc of radius 200 m turning right (clockwise) from north, nodes every 10 m.
        val radius = 200.0
        val geometry = (0..12).map { i ->
            val angle = i * 10.0 / radius
            val east = radius * (1 - kotlin.math.cos(angle))
            val north = radius * kotlin.math.sin(angle)
            OsmCoordinate(40.0 + north / 111_320.0, -3.0 + east / (111_320.0 * kotlin.math.cos(Math.toRadians(40.0))))
        }
        val car = geometry[6]
        val forward = roadCurvatureAtPosition(geometry, 6, forward = true, car.latitude, car.longitude)
        val backward = roadCurvatureAtPosition(geometry, 6, forward = false, car.latitude, car.longitude)
        assertEquals(-1.0 / radius, forward!!.toDouble(), 0.0008)
        assertEquals(1.0 / radius, backward!!.toDouble(), 0.0008)
    }

    @Test
    fun `curvature at the car is zero on a straight road and unknown on a short stub`() {
        val straight = listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.0002, -3.0), OsmCoordinate(40.0004, -3.0),
            OsmCoordinate(40.0006, -3.0))
        assertEquals(0f, roadCurvatureAtPosition(straight, 1, true, 40.0003, -3.0)!!, 1e-5f)
        val stub = listOf(OsmCoordinate(40.0, -3.0), OsmCoordinate(40.00005, -3.0))
        assertEquals(null, roadCurvatureAtPosition(stub, 0, true, 40.00002, -3.0))
    }

    @Test
    fun `derives a right bend from road geometry ahead`() {
        val geometry = listOf(
            OsmCoordinate(40.0000, -3.0000),
            OsmCoordinate(40.0010, -3.0000),
            OsmCoordinate(40.0020, -2.9998),
            OsmCoordinate(40.0028, -2.9992),
            OsmCoordinate(40.0032, -2.9982),
        )

        assertTrue(roadCurvatureAhead(geometry, segmentIndex = 0, forward = true) > 0f)
        assertTrue(roadCurvatureAhead(geometry, segmentIndex = 3, forward = false) < 0f)
    }

    @Test
    fun `exposes an OSM roundabout to the road renderer`() {
        val road = OsmRoadWay(
            id = 3,
            tags = mapOf(
                "highway" to "secondary",
                "junction" to "roundabout",
                "lanes" to "2",
            ),
            geometry = listOf(
                OsmCoordinate(40.0000, -3.0000),
                OsmCoordinate(40.0005, -2.9999),
                OsmCoordinate(40.0008, -2.9995),
            ),
        )

        val match = matchOsmRoad(listOf(road), 40.0004, -2.9999, 10f, null, 40.0)

        assertTrue(match?.isRoundabout == true)
        assertTrue(match?.oneway == true)
    }
}
