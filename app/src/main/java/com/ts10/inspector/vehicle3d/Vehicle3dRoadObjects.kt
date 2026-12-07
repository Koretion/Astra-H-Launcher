package com.ts10.inspector.vehicle3d

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Same lane width as the road shader (`W`). */
internal const val LANE_WIDTH_METERS = 3.5f
/** Lateral metres per (metre ahead)^2 for a road curve of 1. */
internal const val ROAD_CURVE_METERS = 0.03f
internal const val CUBE_STRIDE_BYTES = 6 * 4
internal const val OBJECT_ALPHA = 0.94f
/** How much of the lane colour (red ahead in the car's lane, blue elsewhere) tints the body. */
internal const val OBJECT_TINT = 0.45f
/** Opacidad relativa de un vehículo parado: se ve, pero no compite con el tráfico. */
internal const val STATIONARY_OBJECT_ALPHA = 0.38f
/** Rojo intenso de riesgo de choque, por encima del tinte del carril propio. */
internal val DANGER_OBJECT = floatArrayOf(1f, 0.08f, 0.1f)
/** Faros de un vehículo que viene de frente (las piezas de piloto quedan delante al girarlo). */
internal val OBJECT_HEADLAMP = floatArrayOf(1f, 0.96f, 0.85f)
internal val EGO_LANE_OBJECT = floatArrayOf(1f, 0.35f, 0.39f)
internal val OTHER_LANE_OBJECT = floatArrayOf(0.32f, 0.78f, 1f)
internal val DARK_OBJECT_BODY = floatArrayOf(0.62f, 0.66f, 0.70f)
internal val LIGHT_OBJECT_BODY = floatArrayOf(0.34f, 0.38f, 0.42f)
internal val OBJECT_GLASS = floatArrayOf(0.07f, 0.09f, 0.12f)
internal val OBJECT_TYRE = floatArrayOf(0.03f, 0.035f, 0.04f)
internal val OBJECT_TAIL = floatArrayOf(1f, 0.12f, 0.08f)

internal enum class PartRole { BODY, GLASS, TYRE, TAIL }

/**
 * Triángulos de una pieza en el marco del objeto: x a la derecha, y hacia arriba desde el suelo,
 * +z hacia su trasera. Intercalados posición (3) y normal (3), con sombreado plano.
 */
internal class RoadObjectMesh(val role: PartRole, val vertices: FloatArray) {
    val vertexCount: Int get() = vertices.size / 6
}

/**
 * Sección transversal de un volumen en z: trapecio con la base a [bottom] y [bottomHalf] de
 * semiancho y la parte alta a [top] y [topHalf]. Encadenando secciones salen el morro, el
 * parabrisas inclinado o la caída del portón sin cargar modelos.
 */
private class Section(val z: Float, val bottom: Float, val top: Float, val bottomHalf: Float, val topHalf: Float = bottomHalf)

private class MeshBuilder {
    private val values = ArrayList<Float>(1024)

    fun build(role: PartRole) = RoadObjectMesh(role, values.toFloatArray())

    /** Cuadrilátero plano con la normal hacia fuera respecto a [inside]. */
    fun quad(a: FloatArray, b: FloatArray, c: FloatArray, d: FloatArray, inside: FloatArray) {
        val normal = faceNormal(a, b, c, d) ?: return
        val center = FloatArray(3) { (a[it] + b[it] + c[it] + d[it]) / 4f }
        val outward = (0 until 3).sumOf { ((center[it] - inside[it]) * normal[it]).toDouble() }
        if (outward < 0.0) for (axis in 0 until 3) normal[axis] = -normal[axis]
        listOf(a, b, c, a, c, d).forEach { point ->
            point.forEach { values += it }
            normal.forEach { values += it }
        }
    }

    fun loft(x: Float, sections: List<Section>) {
        val inside = floatArrayOf(
            x,
            sections.map { (it.bottom + it.top) / 2f }.average().toFloat(),
            sections.map { it.z }.average().toFloat(),
        )
        fun corners(section: Section) = listOf(
            floatArrayOf(x - section.bottomHalf, section.bottom, section.z),
            floatArrayOf(x - section.topHalf, section.top, section.z),
            floatArrayOf(x + section.topHalf, section.top, section.z),
            floatArrayOf(x + section.bottomHalf, section.bottom, section.z),
        )
        sections.zipWithNext().forEach { (near, far) ->
            val a = corners(near)
            val b = corners(far)
            for (edge in 0 until 4) {
                val next = (edge + 1) % 4
                quad(a[edge], a[next], b[next], b[edge], inside)
            }
        }
        corners(sections.first()).let { quad(it[0], it[1], it[2], it[3], inside) }
        corners(sections.last()).let { quad(it[0], it[1], it[2], it[3], inside) }
    }

    /** Rueda: cilindro con el eje en x. */
    fun wheel(x: Float, z: Float, radius: Float, width: Float, segments: Int = WHEEL_SEGMENTS) {
        val inside = floatArrayOf(x, radius, z)
        val half = width / 2f
        for (step in 0 until segments) {
            val a0 = 2.0 * PI * step / segments
            val a1 = 2.0 * PI * (step + 1) / segments
            fun rim(angle: Double, side: Float) =
                floatArrayOf(x + side, radius + (radius * sin(angle)).toFloat(), z + (radius * cos(angle)).toFloat())
            quad(rim(a0, -half), rim(a1, -half), rim(a1, half), rim(a0, half), inside)
            for (side in listOf(-half, half)) {
                val hub = floatArrayOf(x + side, radius, z)
                // Triángulo de la tapa como cuadrilátero degenerado: misma normal, sin código aparte.
                quad(hub, rim(a0, side), rim(a1, side), hub.copyOf(), floatArrayOf(x, radius, z))
            }
        }
    }

    private fun faceNormal(a: FloatArray, b: FloatArray, c: FloatArray, d: FloatArray): FloatArray? {
        // Diagonales: válido también si dos vértices coinciden (triángulo).
        val u = FloatArray(3) { c[it] - a[it] }
        val v = FloatArray(3) { d[it] - b[it] }
        val n = floatArrayOf(u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0])
        val length = sqrt(n.sumOf { (it * it).toDouble() }).toFloat()
        if (length < 1e-5f) return null
        return FloatArray(3) { n[it] / length }
    }
}

private fun meshes(block: (Map<PartRole, MeshBuilder>) -> Unit): List<RoadObjectMesh> {
    val builders = PartRole.entries.associateWith { MeshBuilder() }
    block(builders)
    return builders.map { (role, builder) -> builder.build(role) }.filter { it.vertexCount > 0 }
}

/** Pilotos que asoman [LAMP_PROUD_METERS] por detrás de la trasera [rearZ] de la carrocería. */
private fun Map<PartRole, MeshBuilder>.lamps(halfSpacing: Float, y: Float, rearZ: Float, width: Float, height: Float) {
    for (side in listOf(-1f, 1f)) {
        getValue(PartRole.TAIL).loft(
            side * halfSpacing,
            listOf(
                Section(rearZ - LAMP_DEPTH_METERS, y, y + height, width / 2f),
                Section(rearZ + LAMP_PROUD_METERS, y, y + height, width / 2f),
            ),
        )
    }
}

internal val ROAD_OBJECT_LENGTH: Map<Vehicle3dRoadObjectKind, Float> = mapOf(
    Vehicle3dRoadObjectKind.CAR to 4.3f,
    Vehicle3dRoadObjectKind.LARGE_VEHICLE to 10f,
    Vehicle3dRoadObjectKind.TWO_WHEELER to 1.9f,
    Vehicle3dRoadObjectKind.PERSON to 0.35f,
)

/** Turismo compacto: morro bajo, capó, parabrisas inclinado, techo y caída del portón. */
private val CAR_MESHES = meshes { parts ->
    parts.getValue(PartRole.BODY).loft(
        0f,
        listOf(
            Section(-2.15f, 0.34f, 0.62f, 0.80f, 0.78f),
            Section(-2.02f, 0.24f, 0.75f, 0.88f, 0.86f),
            Section(-1.20f, 0.22f, 0.86f, 0.90f, 0.88f),
            Section(-0.55f, 0.22f, 0.93f, 0.90f, 0.88f),
            Section(1.60f, 0.22f, 0.98f, 0.90f, 0.88f),
            Section(2.05f, 0.27f, 0.96f, 0.88f, 0.85f),
            Section(2.15f, 0.36f, 0.88f, 0.84f, 0.82f),
        ),
    )
    parts.getValue(PartRole.GLASS).loft(
        0f,
        listOf(
            Section(-0.55f, 0.92f, 0.93f, 0.86f, 0.85f),
            Section(0.20f, 0.93f, 1.40f, 0.86f, 0.66f),
            Section(1.40f, 0.96f, 1.38f, 0.86f, 0.66f),
            Section(2.00f, 0.97f, 1.00f, 0.85f, 0.80f),
        ),
    )
    // Techo del color de la carrocería sobre el cristal.
    parts.getValue(PartRole.BODY).loft(
        0f,
        listOf(Section(0.24f, 1.39f, 1.44f, 0.66f, 0.62f), Section(1.38f, 1.37f, 1.42f, 0.66f, 0.62f)),
    )
    for (side in listOf(-1f, 1f)) {
        for (axle in listOf(-1.32f, 1.38f)) parts.getValue(PartRole.TYRE).wheel(side * 0.80f, axle, 0.31f, 0.22f)
    }
    // A la altura de los pilotos la trasera está entre z 2,05 (arriba) y 2,15 (abajo).
    parts.lamps(halfSpacing = 0.64f, y = 0.74f, rearZ = 2.13f, width = 0.30f, height = 0.13f)
}

/** Camión o autobús: caja alta con frontal casi vertical, ventanas laterales y tres ejes. */
private val LARGE_VEHICLE_MESHES = meshes { parts ->
    parts.getValue(PartRole.BODY).loft(
        0f,
        listOf(
            Section(-5.00f, 0.50f, 2.70f, 1.18f, 1.10f),
            Section(-4.80f, 0.42f, 3.05f, 1.25f, 1.20f),
            Section(4.90f, 0.42f, 3.05f, 1.25f, 1.20f),
            Section(5.00f, 0.48f, 2.95f, 1.22f, 1.16f),
        ),
    )
    parts.getValue(PartRole.GLASS).loft(
        0f,
        listOf(Section(-5.04f, 1.45f, 2.55f, 1.06f, 1.02f), Section(-4.90f, 1.45f, 2.65f, 1.12f, 1.08f)),
    )
    parts.getValue(PartRole.GLASS).loft(
        0f,
        listOf(Section(-4.40f, 1.75f, 2.55f, 1.27f, 1.23f), Section(4.20f, 1.75f, 2.55f, 1.27f, 1.23f)),
    )
    for (side in listOf(-1f, 1f)) {
        for (axle in listOf(-3.40f, 2.40f, 3.70f)) parts.getValue(PartRole.TYRE).wheel(side * 1.05f, axle, 0.48f, 0.34f)
    }
    parts.lamps(halfSpacing = 0.98f, y = 0.70f, rearZ = 5.00f, width = 0.30f, height = 0.22f)
}

/** Moto o bici con su conductor. */
private val TWO_WHEELER_MESHES = meshes { parts ->
    parts.getValue(PartRole.TYRE).wheel(0f, -0.68f, 0.31f, 0.12f)
    parts.getValue(PartRole.TYRE).wheel(0f, 0.68f, 0.31f, 0.12f)
    parts.getValue(PartRole.BODY).loft(
        0f,
        listOf(
            Section(-0.62f, 0.50f, 0.80f, 0.12f, 0.10f),
            Section(-0.15f, 0.40f, 0.92f, 0.18f, 0.16f),
            Section(0.45f, 0.45f, 0.86f, 0.16f, 0.12f),
            Section(0.72f, 0.60f, 0.82f, 0.10f, 0.08f),
        ),
    )
    // Conductor inclinado hacia delante y casco.
    parts.getValue(PartRole.BODY).loft(
        0f,
        listOf(Section(0.30f, 0.88f, 1.30f, 0.20f, 0.18f), Section(0.05f, 0.92f, 1.48f, 0.20f, 0.17f)),
    )
    parts.getValue(PartRole.GLASS).loft(
        0f,
        listOf(Section(-0.02f, 1.50f, 1.72f, 0.12f, 0.10f), Section(0.22f, 1.50f, 1.70f, 0.12f, 0.10f)),
    )
    parts.getValue(PartRole.TAIL).loft(
        0f,
        listOf(Section(0.72f - LAMP_DEPTH_METERS, 0.70f, 0.78f, 0.06f), Section(0.72f + LAMP_PROUD_METERS, 0.70f, 0.78f, 0.06f)),
    )
}

/** Peatón: piernas, tronco y cabeza, algo más estrecho de lado que de frente. */
private val PERSON_MESHES = meshes { parts ->
    val body = parts.getValue(PartRole.BODY)
    for (side in listOf(-1f, 1f)) {
        body.loft(side * 0.10f, listOf(Section(-0.08f, 0f, 0.86f, 0.07f, 0.09f), Section(0.08f, 0f, 0.86f, 0.07f, 0.09f)))
    }
    body.loft(0f, listOf(Section(-0.12f, 0.84f, 1.46f, 0.20f, 0.23f), Section(0.12f, 0.84f, 1.46f, 0.20f, 0.23f)))
    body.loft(0f, listOf(Section(-0.10f, 1.50f, 1.74f, 0.09f, 0.09f), Section(0.10f, 1.50f, 1.74f, 0.09f, 0.09f)))
}

internal val ROAD_OBJECT_MESHES: Map<Vehicle3dRoadObjectKind, List<RoadObjectMesh>> = mapOf(
    Vehicle3dRoadObjectKind.CAR to CAR_MESHES,
    Vehicle3dRoadObjectKind.LARGE_VEHICLE to LARGE_VEHICLE_MESHES,
    Vehicle3dRoadObjectKind.TWO_WHEELER to TWO_WHEELER_MESHES,
    Vehicle3dRoadObjectKind.PERSON to PERSON_MESHES,
)

private const val WHEEL_SEGMENTS = 12
private const val LAMP_DEPTH_METERS = 0.04f
private const val LAMP_PROUD_METERS = 0.03f

/** 36 vertices of a unit cube centred at the origin, interleaved position (3) and normal (3). */
internal fun unitCubeVertices(): FloatArray {
    val faces = arrayOf(
        floatArrayOf(1f, 0f, 0f), floatArrayOf(-1f, 0f, 0f),
        floatArrayOf(0f, 1f, 0f), floatArrayOf(0f, -1f, 0f),
        floatArrayOf(0f, 0f, 1f), floatArrayOf(0f, 0f, -1f),
    )
    val out = ArrayList<Float>(36 * 6)
    faces.forEach { n ->
        // Two axes spanning the face, then the four corners as two triangles.
        val axisU = if (n[0] != 0f) floatArrayOf(0f, 1f, 0f) else floatArrayOf(1f, 0f, 0f)
        val axisV = floatArrayOf(
            n[1] * axisU[2] - n[2] * axisU[1],
            n[2] * axisU[0] - n[0] * axisU[2],
            n[0] * axisU[1] - n[1] * axisU[0],
        )
        val corners = listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to -1f, 1f to 1f, -1f to 1f)
        corners.forEach { (u, v) ->
            for (axis in 0 until 3) out += 0.5f * (n[axis] + u * axisU[axis] + v * axisV[axis])
            for (axis in 0 until 3) out += n[axis]
        }
    }
    return out.toFloatArray()
}
