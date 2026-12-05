package com.ts10.inspector.dashboard

import android.os.SystemClock
import kotlin.math.sin
import kotlin.math.cos
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import com.ts10.inspector.environment.OsmRoadContextProvider
import com.ts10.inspector.environment.RoadFeatureKind
import com.ts10.inspector.environment.UpcomingRoadFeature
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.foundation.layout.fillMaxSize
import kotlin.math.roundToInt
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ts10.inspector.R
import com.ts10.inspector.launcher.LauncherRuntime
import com.ts10.inspector.launcher.SpeedUiState
import com.ts10.inspector.ui.DashboardColors
import com.ts10.inspector.ui.LauncherLayout
import com.ts10.inspector.vehicle.F1RpmBand
import com.ts10.inspector.vehicle.IDLE_RPM
import com.ts10.inspector.vehicle.TACHOMETER_MAX_RPM
import com.ts10.inspector.vehicle.VehicleSignalHub
import com.ts10.inspector.vehicle.estimateManualGear
import com.ts10.inspector.vehicle.f1RpmBand
import com.ts10.inspector.vehicle.f1RpmFill
import com.ts10.inspector.vehicle.shouldRecommendEconomicUpshift
import com.ts10.inspector.vehicle3d.ParkedViewState
import com.ts10.inspector.ui.DisplayFormats
import com.ts10.inspector.ui.rememberDisplayFormats
import kotlinx.coroutines.delay

@Composable
internal fun RuntimeSpeed(
    layout: LauncherLayout,
    foreground: Color,
    showSpeedLimit: Boolean,
    /** The parked 3D camera turns the car side-on; the road sign then has no road to stand on. */
    hideSpeedLimitWhenParked: Boolean = false,
) {
    val state by LauncherRuntime.speedState.collectAsStateWithLifecycle()
    val speedLimit = state.speedLimitKmh
    val speedColor = if (isAboveDetectedSpeedLimit(state.speedKmh, speedLimit)) {
        Color(0xFFD71920)
    } else {
        foreground
    }
    val formats = rememberDisplayFormats()
    Speed(state, formats, layout, speedColor)
    val parkedView by ParkedViewState.parked.collectAsStateWithLifecycle()
    val parked3d = hideSpeedLimitWhenParked && parkedView
    val showLimit = showSpeedLimit && speedLimit != null && !parked3d
    if (showLimit) SpeedLimitSign(formats.speedLimit(speedLimit!!), layout)
    // La próxima señal de OSM (o la de la rotonda en la que se está) va en el hueco del límite o
    // debajo de él si lo hay, en la misma columna que el volante. Las anticipadas llevan la
    // distancia debajo.
    val osmRoad by OsmRoadContextProvider.state.collectAsStateWithLifecycle()
    val road = osmRoad.road
    if (showSpeedLimit && !parked3d && road != null) {
        val y = if (showLimit) EXTRA_SIGN_BELOW_LIMIT_Y else SIGN_Y
        val upcoming = road.upcoming
        val distance = upcoming?.let { liveDistanceText(it, formats.imperial) }
        when {
            upcoming != null && distance != null ->
                UpcomingRoadSign(upcoming.kind, distance, layout, y, foreground)
            road.isRoundabout || upcoming?.kind == RoadFeatureKind.ROUNDABOUT -> RoundaboutSign(layout, y)
        }
    }
}

/**
 * Distancia que se descuenta con la velocidad del coche entre posiciones del GPS (una por segundo,
 * o ninguna si la vía se está manteniendo). Es null una vez alcanzada la señal.
 */
@Composable
private fun liveDistanceText(feature: UpcomingRoadFeature, imperial: Boolean): String? {
    var text by remember(feature, imperial) {
        mutableStateOf(upcomingDistanceText(feature.distanceMeters, imperial))
    }
    LaunchedEffect(feature, imperial) {
        var remaining = feature.distanceMeters
        var last = SystemClock.elapsedRealtime()
        while (remaining > 0.0) {
            delay(LIVE_DISTANCE_INTERVAL_MS)
            val now = SystemClock.elapsedRealtime()
            remaining -= LauncherRuntime.speedState.value.speedKmh / 3.6 * (now - last) / 1_000.0
            last = now
            text = upcomingDistanceText(remaining, imperial)
        }
    }
    return text
}

private const val LIVE_DISTANCE_INTERVAL_MS = 200L

// Columna de señales: límite arriba y la señal extra debajo (con su distancia), por encima del
// volante, que empieza en y = 300.
private const val SIGN_X = 18f
private const val SIGN_Y = 169f
private const val EXTRA_SIGN_BELOW_LIMIT_Y = 217f
private const val SIGN_SIZE = 43f

@Composable
private fun UpcomingRoadSign(
    kind: RoadFeatureKind,
    distance: String,
    layout: LauncherLayout,
    y: Float,
    foreground: Color,
) {
    val description = stringResource(roadFeatureDescription(kind))
    Box(
        Modifier.offset(layout.dp(SIGN_X), layout.dp(y)).size(layout.dp(SIGN_SIZE))
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) { drawRoadFeatureSign(kind) }
        if (kind == RoadFeatureKind.STOP) {
            Text("STOP", color = Color.White, fontSize = layout.sp(10), fontWeight = FontWeight.Bold)
        }
    }
    Text(
        text = distance,
        color = foreground,
        fontSize = layout.sp(9),
        lineHeight = layout.sp(11),
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.offset(layout.dp(SIGN_X - 6), layout.dp(y + SIGN_SIZE + 1)).size(layout.dp(55), layout.dp(12)),
    )
}

/**
 * Distancia en pasos de 10 m (50 ft), y de 5 m (10 ft) al final, para que el número no baile.
 * Es null cuando ya se ha llegado.
 */
internal fun upcomingDistanceText(meters: Double, imperial: Boolean): String? {
    if (meters <= 0.0) return null
    val value = if (imperial) meters * 3.28084 else meters
    val step = when {
        imperial -> if (value < 100.0) 10 else 50
        else -> if (value < 30.0) 5 else 10
    }
    return "${((value / step).roundToInt() * step).coerceAtLeast(step)} ${if (imperial) "ft" else "m"}"
}

private fun roadFeatureDescription(kind: RoadFeatureKind): Int = when (kind) {
    RoadFeatureKind.ROUNDABOUT -> R.string.road_roundabout
    RoadFeatureKind.STOP -> R.string.road_sign_stop
    RoadFeatureKind.GIVE_WAY -> R.string.road_sign_give_way
    RoadFeatureKind.TRAFFIC_SIGNALS -> R.string.road_sign_traffic_signals
    RoadFeatureKind.LEVEL_CROSSING -> R.string.road_sign_level_crossing
    RoadFeatureKind.PEDESTRIAN_CROSSING -> R.string.road_sign_pedestrian_crossing
    RoadFeatureKind.TRAFFIC_CALMING -> R.string.road_sign_traffic_calming
    RoadFeatureKind.SPEED_CAMERA -> R.string.road_sign_speed_camera
}

private val SignRed = Color(0xFFD71920)
private val SignInk = Color(0xFF171717)

private fun DrawScope.drawRoadFeatureSign(kind: RoadFeatureKind) {
    when (kind) {
        RoadFeatureKind.STOP -> {
            val radius = size.minDimension / 2f
            drawPath(regularPolygon(center, radius, 8, 22.5f), Color.White)
            drawPath(regularPolygon(center, radius * 0.88f, 8, 22.5f), SignRed)
        }
        RoadFeatureKind.GIVE_WAY -> {
            val w = size.width
            val h = size.height
            drawPath(trianglePath(Offset(w * .03f, h * .1f), Offset(w * .97f, h * .1f), Offset(w / 2f, h * .94f)), SignRed)
            drawPath(trianglePath(Offset(w * .24f, h * .23f), Offset(w * .76f, h * .23f), Offset(w / 2f, h * .7f)), Color.White)
        }
        RoadFeatureKind.SPEED_CAMERA -> drawSpeedCameraSign()
        else -> drawWarningTriangle { pictogramCenter, unit -> drawWarningPictogram(kind, pictogramCenter, unit) }
    }
}

/** Triángulo de peligro europeo: borde rojo, fondo blanco y pictograma negro. */
private fun DrawScope.drawWarningTriangle(pictogram: DrawScope.(Offset, Float) -> Unit) {
    val w = size.width
    val h = size.height
    drawPath(trianglePath(Offset(w / 2f, h * .05f), Offset(w * .02f, h * .9f), Offset(w * .98f, h * .9f)), SignRed)
    drawPath(trianglePath(Offset(w / 2f, h * .25f), Offset(w * .2f, h * .79f), Offset(w * .8f, h * .79f)), Color.White)
    pictogram(Offset(w / 2f, h * .6f), w * .16f)
}

private fun DrawScope.drawWarningPictogram(kind: RoadFeatureKind, c: Offset, u: Float) {
    when (kind) {
        RoadFeatureKind.ROUNDABOUT -> drawRoundaboutArrows(c, u * .85f, u * .3f, SignInk)
        RoadFeatureKind.TRAFFIC_SIGNALS -> {
            drawRoundRect(
                SignInk, Offset(c.x - u * .42f, c.y - u * 1.05f), Size(u * .84f, u * 2.1f), CornerRadius(u * .2f),
            )
            listOf(Color(0xFFE53935), Color(0xFFF4A900), Color(0xFF2E9D50)).forEachIndexed { index, color ->
                drawCircle(color, u * .25f, Offset(c.x, c.y - u * .66f + index * u * .66f))
            }
        }
        RoadFeatureKind.LEVEL_CROSSING -> {
            // Barrera: dos travesaños y postes.
            val stroke = u * .2f
            listOf(-.35f, .3f).forEach { dy ->
                drawLine(SignInk, Offset(c.x - u, c.y + dy * u), Offset(c.x + u, c.y + dy * u), stroke)
            }
            listOf(-.9f, -.3f, .3f, .9f).forEach { dx ->
                drawLine(SignInk, Offset(c.x + dx * u, c.y - .7f * u), Offset(c.x + dx * u, c.y + .75f * u), stroke)
            }
        }
        RoadFeatureKind.PEDESTRIAN_CROSSING -> {
            val stroke = u * .24f
            drawCircle(SignInk, u * .22f, Offset(c.x + u * .1f, c.y - u * .9f))
            drawLine(SignInk, Offset(c.x + u * .05f, c.y - u * .6f), Offset(c.x - u * .1f, c.y + u * .2f), stroke)
            drawLine(SignInk, Offset(c.x - u * .1f, c.y + u * .2f), Offset(c.x - u * .55f, c.y + u * .95f), stroke)
            drawLine(SignInk, Offset(c.x - u * .1f, c.y + u * .2f), Offset(c.x + u * .45f, c.y + u * .95f), stroke)
            drawLine(SignInk, Offset(c.x - u * .5f, c.y - u * .15f), Offset(c.x + u * .55f, c.y - u * .3f), stroke)
        }
        RoadFeatureKind.TRAFFIC_CALMING -> {
            // Perfil del resalto sobre la calzada.
            drawLine(SignInk, Offset(c.x - u * 1.1f, c.y + u * .6f), Offset(c.x + u * 1.1f, c.y + u * .6f), u * .22f)
            drawArc(
                SignInk, 180f, 180f, useCenter = true,
                topLeft = Offset(c.x - u * .65f, c.y - u * .1f), size = Size(u * 1.3f, u * 1.4f),
            )
        }
        RoadFeatureKind.STOP, RoadFeatureKind.GIVE_WAY, RoadFeatureKind.SPEED_CAMERA -> Unit
    }
}

/** Panel azul con una cámara blanca, como el aviso de control de velocidad. */
private fun DrawScope.drawSpeedCameraSign() {
    val w = size.width
    val h = size.height
    drawRoundRect(Color.White, Offset(w * .04f, h * .04f), Size(w * .92f, h * .92f), CornerRadius(w * .14f))
    drawRoundRect(Color(0xFF1F5FC7), Offset(w * .1f, h * .1f), Size(w * .8f, h * .8f), CornerRadius(w * .1f))
    val bodyTop = h * .36f
    drawRoundRect(Color.White, Offset(w * .22f, bodyTop), Size(w * .48f, h * .3f), CornerRadius(w * .05f))
    // Objetivo hacia la derecha y soporte.
    drawPath(trianglePath(Offset(w * .68f, bodyTop + h * .07f), Offset(w * .82f, bodyTop - h * .01f), Offset(w * .82f, bodyTop + h * .31f)), Color.White)
    drawCircle(Color(0xFF1F5FC7), w * .07f, Offset(w * .4f, bodyTop + h * .15f))
    drawLine(Color.White, Offset(w * .4f, bodyTop + h * .3f), Offset(w * .4f, h * .8f), w * .06f)
}

private fun trianglePath(a: Offset, b: Offset, c: Offset) = Path().apply {
    moveTo(a.x, a.y)
    lineTo(b.x, b.y)
    lineTo(c.x, c.y)
    close()
}

private fun regularPolygon(center: Offset, radius: Float, sides: Int, startDegrees: Float) = Path().apply {
    repeat(sides) { index ->
        val angle = Math.toRadians((startDegrees + index * 360f / sides).toDouble())
        val x = center.x + radius * cos(angle).toFloat()
        val y = center.y + radius * sin(angle).toFloat()
        if (index == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

/** Señal azul de rotonda (sentido antihorario, circulación por la derecha). */
@Composable
private fun RoundaboutSign(layout: LauncherLayout, y: Float) {
    val description = stringResource(R.string.road_roundabout)
    Canvas(
        Modifier.offset(layout.dp(SIGN_X), layout.dp(y)).size(layout.dp(SIGN_SIZE))
            .semantics { contentDescription = description },
    ) {
        val radius = size.minDimension / 2f
        drawCircle(Color.White, radius)
        drawCircle(Color(0xFF1F5FC7), radius * 0.9f)
        drawRoundaboutArrows(center, radius * 0.5f, radius * 0.17f, Color.White)
    }
}

/** Tres flechas en círculo en sentido antihorario (circulación por la derecha). */
private fun DrawScope.drawRoundaboutArrows(center: Offset, ring: Float, stroke: Float, color: Color) {
    run {
        repeat(3) { index ->
            // Cada flecha recorre 80° en sentido antihorario y termina en una punta.
            val start = -90f + index * 120f + 20f
            val sweep = -80f
            drawArc(
                color = color,
                startAngle = start,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = Offset(center.x - ring, center.y - ring),
                size = Size(ring * 2f, ring * 2f),
                style = Stroke(width = stroke),
            )
            val end = Math.toRadians((start + sweep).toDouble())
            val tip = Offset(center.x + ring * cos(end).toFloat(), center.y + ring * sin(end).toFloat())
            // Tangente en sentido antihorario en coordenadas de pantalla.
            val tangent = Offset(sin(end).toFloat(), -cos(end).toFloat())
            val normal = Offset(cos(end).toFloat(), sin(end).toFloat())
            val head = stroke * 1.5f
            drawPath(
                Path().apply {
                    moveTo(tip.x + tangent.x * head, tip.y + tangent.y * head)
                    lineTo(tip.x + normal.x * head * 0.9f, tip.y + normal.y * head * 0.9f)
                    lineTo(tip.x - normal.x * head * 0.9f, tip.y - normal.y * head * 0.9f)
                    close()
                },
                color,
            )
        }
    }
}

internal fun isAboveDetectedSpeedLimit(speedKmh: Int, speedLimitKmh: Int?): Boolean =
    speedLimitKmh != null && speedKmh > speedLimitKmh

@Composable
internal fun EconomicShiftIndicator(layout: LauncherLayout, colors: DashboardColors) {
    val signals by VehicleSignalHub.state.collectAsStateWithLifecycle()
    val engineRpm = signals.engineRpm?.value
    val gear = estimateManualGear(
        engineRpm = engineRpm,
        speedKmh = signals.busSpeedKmh?.value,
        clutchPressed = signals.clutchPressed,
        reverse = signals.reverse,
    )
    val fill = f1RpmFill(engineRpm)
    val recommendShift = shouldRecommendEconomicUpshift(engineRpm, gear)
    val segmentCount = 9

    Box(
        modifier = Modifier
            .offset(layout.dp(83), layout.dp(42))
            .size(layout.dp(15), layout.dp(65)),
        contentAlignment = Alignment.TopCenter,
    ) {
        Canvas(Modifier.size(layout.dp(10), layout.dp(52)).offset(y = layout.dp(7))) {
            val gap = layout.dp(1.2f).toPx()
            val segmentHeight = (size.height - gap * (segmentCount - 1)) / segmentCount
            repeat(segmentCount) { bottomIndex ->
                val top = size.height - (bottomIndex + 1) * segmentHeight - bottomIndex * gap
                val active = fill * segmentCount >= bottomIndex + 0.35f
                val segmentRpm = IDLE_RPM +
                    (bottomIndex + 1f) / segmentCount * (TACHOMETER_MAX_RPM - IDLE_RPM)
                val activeColor = when (f1RpmBand(segmentRpm)) {
                    F1RpmBand.BLUE -> Color(0xFF3182CE)
                    F1RpmBand.GREEN -> Color(0xFF2E9D50)
                    F1RpmBand.AMBER -> Color(0xFFF4A900)
                    F1RpmBand.RED -> Color(0xFFD71920)
                }
                drawRoundRect(
                    color = if (active) activeColor else colors.muted.copy(alpha = 0.17f),
                    topLeft = Offset(0f, top),
                    size = Size(size.width, segmentHeight),
                    cornerRadius = CornerRadius(size.width * .24f),
                )
            }
        }
        Text(
            text = if (recommendShift) "↑" else "ECO",
            color = if (recommendShift) Color(0xFFF4A900) else colors.muted,
            fontSize = layout.sp(if (recommendShift) 10 else 4.5f),
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = when (gear) { -1 -> "R"; null -> "–"; else -> gear.toString() },
            color = colors.primary,
            fontSize = layout.sp(7),
            fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun Speed(state: SpeedUiState, formats: DisplayFormats, layout: LauncherLayout, foreground: Color) {
    Text(
        text = formats.speed(state.speedKmh).toString(),
        color = foreground,
        fontSize = layout.sp(43),
        lineHeight = layout.sp(43),
        fontWeight = FontWeight.Light,
        textAlign = TextAlign.Center,
        modifier = Modifier.offset(layout.dp(8), layout.dp(45)).size(layout.dp(72), layout.dp(43)),
    )
    Text(
        text = formats.speedUnit.label,
        color = foreground,
        fontSize = layout.sp(14),
        textAlign = TextAlign.Center,
        modifier = Modifier.offset(layout.dp(8), layout.dp(87)).size(layout.dp(72), layout.dp(21)),
    )
}

@Composable
private fun SpeedLimitSign(limit: Int, layout: LauncherLayout) {
    Box(
        modifier = Modifier.offset(layout.dp(SIGN_X), layout.dp(SIGN_Y)).size(layout.dp(SIGN_SIZE))
            .background(Color.White, CircleShape).border(layout.dp(4), Color(0xFFD71920), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            limit.toString(),
            color = Color(0xFF171717),
            fontSize = layout.sp(speedLimitFontSizeDesignSp(limit)),
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
    }
}

internal fun speedLimitFontSizeDesignSp(limit: Int): Int = when {
    limit >= 100 -> 16
    limit >= 10 -> 18
    else -> 16
}
