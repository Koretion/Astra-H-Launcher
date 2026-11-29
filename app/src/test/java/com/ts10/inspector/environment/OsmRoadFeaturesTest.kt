package com.ts10.inspector.environment

import com.ts10.inspector.dashboard.upcomingDistanceText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OsmRoadFeaturesTest {
    private fun way(id: Long, vararg latitudes: Double, tags: Map<String, String> = mapOf("highway" to "primary")) =
        OsmRoadWay(id, tags, latitudes.map { OsmCoordinate(it, -3.0) })

    private val roundabout = OsmRoadWay(
        99,
        mapOf("highway" to "primary", "junction" to "roundabout"),
        listOf(
            OsmCoordinate(40.002, -3.0), OsmCoordinate(40.0025, -3.0006),
            OsmCoordinate(40.003, -3.0), OsmCoordinate(40.0025, -2.9994), OsmCoordinate(40.002, -3.0),
        ),
    )

    private fun node(latitude: Double, vararg tags: Pair<String, String>) =
        OsmRoadNode(latitude.toBits(), roadFeatureKind(tags.toMap())!!, OsmCoordinate(latitude, -3.0), tags.toMap())

    private fun upcoming(ways: List<OsmRoadWay>, nodes: List<OsmRoadNode>, latitude: Double, forward: Boolean = true) =
        findUpcomingRoadFeature(ways, nodes, ways.first(), 0, forward, latitude, -3.0)

    @Test
    fun announcesRoundaboutBeforeEnteringIt() {
        val road = way(1, 40.0, 40.002)
        val result = upcoming(listOf(road, roundabout), emptyList(), 40.0005)
        assertEquals(RoadFeatureKind.ROUNDABOUT, result?.kind)
        assertEquals(167.0, result!!.distanceMeters, 3.0)
    }

    @Test
    fun followsTheNextWayOfTheRoad() {
        val first = way(1, 40.0, 40.001)
        val second = way(2, 40.001, 40.002)
        val result = upcoming(listOf(first, second, roundabout), emptyList(), 40.0002)
        assertEquals(RoadFeatureKind.ROUNDABOUT, result?.kind)
        assertEquals(200.0, result!!.distanceMeters, 3.0)
    }

    @Test
    fun farRoundaboutIsNotShownYet() {
        val road = way(1, 40.0, 40.002)
        assertNull(findUpcomingRoadFeature(listOf(road, roundabout), emptyList(), road, 0, true, 39.9995, -3.0))
    }

    @Test
    fun giveWayAtRoundaboutEntryKeepsRoundaboutSign() {
        val road = way(1, 40.0, 40.002)
        val giveWay = node(40.00195, "highway" to "give_way")
        assertEquals(RoadFeatureKind.ROUNDABOUT, upcoming(listOf(road, roundabout), listOf(giveWay), 40.001)?.kind)
    }

    @Test
    fun findsTrafficSignalsOnTheRoad() {
        val road = way(1, 40.0, 40.001, 40.002)
        val signals = node(40.001, "highway" to "traffic_signals")
        val result = upcoming(listOf(road), listOf(signals), 40.0005)
        assertEquals(RoadFeatureKind.TRAFFIC_SIGNALS, result?.kind)
        assertEquals(55.7, result!!.distanceMeters, 2.0)
    }

    @Test
    fun ignoresSignsForTheOppositeDirection() {
        val road = way(1, 40.0, 40.002)
        val stop = node(40.001, "highway" to "stop", "direction" to "backward")
        assertNull(upcoming(listOf(road), listOf(stop), 40.0005))
        assertEquals(RoadFeatureKind.STOP, upcoming(listOf(road), listOf(stop), 40.0015, forward = false)?.kind)
    }

    @Test
    fun undirectedGiveWayLeavingAJunctionIsIgnored() {
        val road = way(1, 40.0, 40.002)
        val nearStart = node(40.0001, "highway" to "give_way")
        val nearEnd = node(40.0019, "highway" to "give_way")
        assertNull(upcoming(listOf(road), listOf(nearStart), 40.00005))
        assertEquals(RoadFeatureKind.GIVE_WAY, upcoming(listOf(road), listOf(nearEnd), 40.0005)?.kind)
    }

    @Test
    fun nothingIsAnnouncedInsideTheRoundabout() {
        assertNull(findUpcomingRoadFeature(listOf(roundabout), emptyList(), roundabout, 0, true, 40.002, -3.0))
    }

    @Test
    fun parsesOnlySignedNodes() {
        val json = """
            {"elements":[
              {"type":"node","id":1,"lat":40.0,"lon":-3.0,"tags":{"highway":"traffic_signals"}},
              {"type":"node","id":2,"lat":40.0,"lon":-3.0,"tags":{"highway":"crossing","crossing":"unmarked"}},
              {"type":"node","id":3,"lat":40.0,"lon":-3.0,"tags":{"highway":"speed_camera"}},
              {"type":"node","id":4,"lat":40.0,"lon":-3.0,"tags":{"highway":"crossing","crossing":"zebra"}},
              {"type":"node","id":5,"lat":40.0,"lon":-3.0,"tags":{"railway":"level_crossing"}}
            ]}
        """.trimIndent()
        assertEquals(
            listOf(
                RoadFeatureKind.TRAFFIC_SIGNALS, RoadFeatureKind.SPEED_CAMERA,
                RoadFeatureKind.PEDESTRIAN_CROSSING, RoadFeatureKind.LEVEL_CROSSING,
            ),
            parseOsmRoadNodes(json).map(OsmRoadNode::kind),
        )
    }

    @Test
    fun speedCamerasOnlyWhereWarningsAreLegal() {
        val nodes = listOf(node(40.001, "highway" to "speed_camera"), node(40.0015, "highway" to "stop"))
        assertEquals(2, nodes.forCountry("ES").size)
        assertEquals(listOf(RoadFeatureKind.STOP), nodes.forCountry("DE").map(OsmRoadNode::kind))
        assertEquals(listOf(RoadFeatureKind.STOP), nodes.forCountry("FR").map(OsmRoadNode::kind))
        assertEquals(listOf(RoadFeatureKind.STOP), nodes.forCountry(null).map(OsmRoadNode::kind))
    }

    @Test
    fun speedCameraBesideTheRoadIsFound() {
        val road = way(1, 40.0, 40.003)
        // A unos 9 m al este de la vía, en el arcén.
        val camera = OsmRoadNode(7, RoadFeatureKind.SPEED_CAMERA, OsmCoordinate(40.002, -2.9999), mapOf("highway" to "speed_camera"))
        val result = upcoming(listOf(road), listOf(camera), 40.0)
        assertEquals(RoadFeatureKind.SPEED_CAMERA, result?.kind)
        assertEquals(222.6, result!!.distanceMeters, 3.0)
    }

    @Test
    fun parsesCountryFromOverpassArea() {
        val json = """{"elements":[{"type":"area","id":3600001311,"tags":{"ISO3166-1":"ES","admin_level":"2"}}]}"""
        assertEquals("ES", parseOsmCountryCode(json))
        assertNull(parseOsmCountryCode("""{"elements":[]}"""))
    }

    @Test
    fun cachedFallbackKeepsNodes() {
        val nodes = listOf(node(40.001, "highway" to "stop"))
        val json = serializeOsmRoadWays(listOf(way(1, 40.0, 40.002)), nodes)
        assertEquals(nodes.map(OsmRoadNode::kind), parseOsmRoadNodes(json).map(OsmRoadNode::kind))
        assertEquals(1, parseOsmRoadResponse(json).size)
    }

    @Test
    fun distanceTextIsRounded() {
        assertEquals("170 m", upcomingDistanceText(167.0, imperial = false))
        assertEquals("15 m", upcomingDistanceText(16.0, imperial = false))
        assertEquals("5 m", upcomingDistanceText(2.0, imperial = false))
        assertNull(upcomingDistanceText(0.0, imperial = false))
        assertEquals("30 ft", upcomingDistanceText(10.0, imperial = true))
        assertEquals("550 ft", upcomingDistanceText(167.0, imperial = true))
    }
}
