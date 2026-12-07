package com.ts10.inspector.vehicle3d

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class RoadObjectMeshTest {
    @Test
    fun everyKindHasALightMeshWithUnitNormals() {
        Vehicle3dRoadObjectKind.entries.forEach { kind ->
            val meshes = ROAD_OBJECT_MESHES.getValue(kind)
            val vertices = meshes.sumOf { it.vertexCount }
            // Ligero frente al coche propio: unos cientos de triángulos por objeto.
            assertTrue("$kind: $vertices", vertices in 36..3_000)
            meshes.forEach { mesh ->
                for (index in 0 until mesh.vertexCount) {
                    val n = (3 until 6).map { mesh.vertices[index * 6 + it] }
                    assertEquals(1f, sqrt(n.sumOf { (it * it).toDouble() }).toFloat(), 0.001f)
                }
            }
        }
    }

    @Test
    fun carFitsItsLengthAndStandsOnTheGround() {
        val all = ROAD_OBJECT_MESHES.getValue(Vehicle3dRoadObjectKind.CAR).flatMap { mesh ->
            (0 until mesh.vertexCount).map { floatArrayOf(mesh.vertices[it * 6], mesh.vertices[it * 6 + 1], mesh.vertices[it * 6 + 2]) }
        }
        val length = ROAD_OBJECT_LENGTH.getValue(Vehicle3dRoadObjectKind.CAR)
        // Los pilotos asoman unos centímetros por detrás.
        assertTrue(all.all { abs(it[2]) <= length / 2f + 0.05f })
        assertEquals(0f, all.minOf { it[1] }, 0.01f)
    }
}
