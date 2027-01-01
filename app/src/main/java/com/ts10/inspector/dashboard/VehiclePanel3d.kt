package com.ts10.inspector.dashboard

import kotlin.math.roundToInt
import com.ts10.inspector.vehicle3d.Vehicle3dFrame
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.State
import androidx.compose.foundation.Canvas
import com.ts10.inspector.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import android.os.SystemClock
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.platform.LocalContext
import com.ts10.inspector.BuildConfig
import kotlinx.coroutines.delay
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ts10.inspector.environment.OsmRoadContextProvider
import com.ts10.inspector.environment.RoadLineStyle
import com.ts10.inspector.launcher.LauncherRuntime
import com.ts10.inspector.launcher.LauncherState
import com.ts10.inspector.settings.DashboardDrivingZoomMode
import com.ts10.inspector.ui.LauncherLayout
import com.ts10.inspector.vehicle.VehicleSignalHub
import com.ts10.inspector.vehicle.VehicleSignals
import com.ts10.inspector.vehicle.can.SwWindowAction
import com.ts10.inspector.vehicle3d.ParkedViewState
import com.ts10.inspector.vehicle3d.arrangeRoadObjects
import com.ts10.inspector.vehicle3d.nearestAhead
import com.ts10.inspector.vehicle3d.Vehicle3dFocus
import com.ts10.inspector.vehicle3d.Vehicle3dOffscreenEngine
import com.ts10.inspector.vehicle3d.Vehicle3dRoadObject
import com.ts10.inspector.vehicle3d.Vehicle3dRoadObjectKind
import com.ts10.inspector.vehicle3d.Vehicle3dSceneInput
import com.ts10.inspector.camera.GrabadoraHdAdasClient
import com.ts10.inspector.camera.GrabadoraHdCameraClient
import com.ts10.inspector.vehicle3d.RoadObjectMotionEstimator
import com.ts10.inspector.vision.LaneChangeEstimator
import com.ts10.inspector.vision.LocalVisionObjectDetector
import com.ts10.inspector.vision.LocalVisionPipeline
import com.ts10.inspector.vision.RoadLaneRelation
import com.ts10.inspector.vision.RoadObjectKind
import com.ts10.inspector.vision.TrackedRoadObject
import com.ts10.inspector.vision.DEFAULT_FRAME_ASPECT
import com.ts10.inspector.vision.DEFAULT_HORIZON_FRACTION
import com.ts10.inspector.vision.estimateRoadObjectDistance
import com.ts10.inspector.vision.RoadLaneGeometry
import com.ts10.inspector.vision.estimateRoadObjectLateral
import com.ts10.inspector.vehicle3d.LANE_WIDTH_METERS
import com.ts10.inspector.vehicle3d.ROAD_CURVE_METERS
import com.ts10.inspector.vision.resolveRenderedRoadCurve
import com.ts10.inspector.vision.roadCurveFromSteering

@Composable
internal fun Vehicle3dDashboardView(
    layout: LauncherLayout,
    darkTheme: Boolean,
) {
    Box(
        modifier = Modifier
            .offset(y = layout.dp(RoadSceneTop))
            .size(layout.dp(VehicleSceneWidth), layout.dp(VehiclePageHeight))
            .background(if (darkTheme) Color(0xFF050607) else Color(0xFFF4F2EF)),
        contentAlignment = Alignment.Center,
    ) {
        Vehicle3dFrameImage(stringResource(R.string.vehicle_3d_view), Modifier.fillMaxSize())
    }
}

/**
 * Último fotograma del motor 3D. Se lee al dibujar, no al componer: a 30 fps recomponer el panel
 * con cada imagen costaría más que la propia imagen.
 */
@Composable
internal fun Vehicle3dFrameImage(
    description: String,
    modifier: Modifier = Modifier,
    /** Filas inferiores de la imagen que se muestran. */
    visibleRows: Int = Vehicle3dFrame.HEIGHT,
) {
    val frame = Vehicle3dOffscreenEngine.state.collectAsStateWithLifecycle()
    Canvas(modifier.semantics { contentDescription = description; role = Role.Image }) {
        val image = frame.value.bitmap?.asImageBitmap() ?: return@Canvas
        val rows = image.height * visibleRows / Vehicle3dFrame.HEIGHT
        val scale = minOf(size.width / image.width, size.height / rows)
        val target = IntSize((image.width * scale).roundToInt(), (rows * scale).roundToInt())
        drawImage(
            image = image,
            srcOffset = IntOffset(0, image.height - rows),
            srcSize = IntSize(image.width, rows),
            dstOffset = IntOffset(
                ((size.width - target.width) / 2f).roundToInt(),
                ((size.height - target.height) / 2f).roundToInt(),
            ),
            dstSize = target,
        )
    }
}

/** Hay imagen 3D; solo cambia al cargar o fallar el motor, no con cada fotograma. */
@Composable
internal fun rememberVehicle3dReady(): State<Boolean> {
    val frame = Vehicle3dOffscreenEngine.state.collectAsStateWithLifecycle()
    return remember { derivedStateOf { frame.value.bitmap != null } }
}

/**
 * Feeds the OpenGL vehicle from confirmed launcher and CAN state. Kept in its own composable so the
 * frequent CAN/launcher updates only recompose this tiny scope, not the whole vehicle panel.
 */
@Composable
internal fun Vehicle3dSceneFeeder(
    paintArgb: Int,
    floorArgb: Int?,
    dark: Boolean,
    topView: Boolean,
    focus: VehicleSceneFocus,
    drivingZoomMode: DashboardDrivingZoomMode,
    trafficDetection: Boolean,
) {
    val launcherState by LauncherRuntime.state.collectAsStateWithLifecycle()
    val signals by VehicleSignalHub.state.collectAsStateWithLifecycle()
    val osmRoad by OsmRoadContextProvider.state.collectAsStateWithLifecycle()
    val activeLane by LaneChangeEstimator.laneFromRight.collectAsStateWithLifecycle()
    val cameraState by GrabadoraHdCameraClient.state.collectAsStateWithLifecycle()
    val localVision by LocalVisionObjectDetector.state.collectAsStateWithLifecycle()
    val adas by GrabadoraHdAdasClient.state.collectAsStateWithLifecycle()
    val road = osmRoad.road
    val roadCurve = resolveRenderedRoadCurve(
        cameraCurve = 0f,
        osmCurve = road?.curvature ?: 0f,
        steeringCurve = roadCurveFromSteering(signals.steeringAngleDegrees?.value, launcherState.speedKmh),
    )
    val motionEstimator = remember { RoadObjectMotionEstimator() }
    val objectsEnabled = isForwardCameraPosition(cameraState.selectedPosition) && LocalVisionPipeline.objectsWanted()
    // Solo con cada resultado nuevo del detector: las recomposiciones por CAN no son muestras.
    val roadObjects = remember(localVision.lastResultElapsedRealtime, objectsEnabled) {
        if (!objectsEnabled) return@remember emptyList()
        motionEstimator.update(
            localVision.lastResultElapsedRealtime,
            launcherState.speedKmh.toFloat(),
            vehicle3dRoadObjects(
                localVision.trackedObjects,
                adas.horizonFraction ?: DEFAULT_HORIZON_FRACTION,
                localVision.frameAspect,
                null,
                roadCurve,
            ),
            staleIds = localVision.trackedObjects.filter { it.missedInferences > 0 }.mapTo(HashSet()) { it.id },
        )
    }
    val realParked by ParkedViewState.parked.collectAsStateWithLifecycle()
    // Tráfico simulado de depuración: circula sin cámara para ver la escena en el emulador.
    val context = LocalContext.current
    if (BuildConfig.DEBUG) {
        DisposableEffect(context) {
            val receiver = RoadObjectsDemo.register(context)
            onDispose { context.unregisterReceiver(receiver) }
        }
    }
    val demo by RoadObjectsDemo.active.collectAsStateWithLifecycle()
    var demoNow by remember { mutableLongStateOf(0L) }
    LaunchedEffect(demo) {
        while (demo) {
            demoNow = SystemClock.elapsedRealtime()
            delay(DEMO_TICK_MS)
        }
    }
    val parked = realParked && !demo
    val sceneObjects = if (demo) RoadObjectsDemo.objects(demoNow) else roadObjects
    val roadLanes = if (demo) RoadObjectsDemo.ROAD_LANES else road?.lanesInTravelDirection ?: 0
    val twoWay = if (demo) true else road?.oneway == false
    val focus3d = when (focus) {
        VehicleSceneFocus.ENGINE -> Vehicle3dFocus.ENGINE
        VehicleSceneFocus.CABIN -> Vehicle3dFocus.CABIN
        VehicleSceneFocus.FUEL -> Vehicle3dFocus.FUEL
        else -> Vehicle3dFocus.NONE
    }.takeIf { parked } ?: Vehicle3dFocus.NONE
    val base = vehicle3dSceneInput(launcherState, signals, paintArgb, dark)
        .let { if (demo) it.copy(speedKmh = RoadObjectsDemo.SPEED_KMH.toFloat()) else it }
    val input = base.copy(
        drivingView = !parked,
        floorArgb = floorArgb,
        topView = topView,
        focus = focus3d,
        drivingZoom = drivingZoomMode.sceneScaleForSpeed(if (demo) RoadObjectsDemo.SPEED_KMH else launcherState.speedKmh),
        // The engine close-up opens the bonnet; the real bonnet state still wins when it is open.
        hoodOpen = base.hoodOpen || focus3d == Vehicle3dFocus.ENGINE,
        roadLanes = roadLanes,
        activeLaneFromRight = if (demo) 0 else activeLane,
        roadCurve = roadCurve,
        roadOneway = !twoWay && (road?.oneway ?: true),
        roadCenterLine = road?.centerLineStyle ?: RoadLineStyle.SOLID,
        roadLaneLines = road?.laneLineStyles.orEmpty(),
        roadObjects = arrangeRoadObjects(
            sceneObjects,
            roadLanes,
            if (demo) 0 else activeLane,
            twoWay = twoWay,
        ).let { if (demo) it else nearestAhead(it) },
        // Ajuste configurado, no la velocidad: el encuadre no debe saltar al cruzar 10 km/h.
        trafficDetection = demo || (trafficDetection && isForwardCameraPosition(cameraState.selectedPosition)),
    )
    val visible = LocalDashboardVisible.current
    // Con el panel oculto no se renderiza; al mostrarlo se envia el estado actual.
    LaunchedEffect(input, visible) { if (visible) Vehicle3dOffscreenEngine.update(input) }
}

/**
 * Places confirmed tracks on the 3D road. Traffic lights and signs keep their fixed indicators.
 * La distancia combina la fila de suelo y el ancho de la caja ([estimateRoadObjectDistance]).
 */
internal fun vehicle3dRoadObjects(
    tracks: List<TrackedRoadObject>,
    /** Fila del horizonte en la imagen (0 arriba); la calibración de la cámara la mide. */
    horizonFraction: Float = DEFAULT_HORIZON_FRACTION,
    frameAspect: Float = DEFAULT_FRAME_ASPECT,
    /** Líneas de carril detectadas por la cámara; sitúan cada objeto en su carril. */
    lane: RoadLaneGeometry? = null,
    /** Curva con la que se dibuja la carretera (la misma de [Vehicle3dSceneInput.roadCurve]). */
    roadCurve: Float = 0f,
): List<Vehicle3dRoadObject> =
    tracks.mapNotNull { track ->
        val kind = when (track.kind) {
            RoadObjectKind.CAR -> Vehicle3dRoadObjectKind.CAR
            RoadObjectKind.BUS, RoadObjectKind.TRUCK -> Vehicle3dRoadObjectKind.LARGE_VEHICLE
            RoadObjectKind.BICYCLE, RoadObjectKind.MOTORCYCLE -> Vehicle3dRoadObjectKind.TWO_WHEELER
            RoadObjectKind.PERSON -> Vehicle3dRoadObjectKind.PERSON
            RoadObjectKind.TRAFFIC_LIGHT, RoadObjectKind.STOP_SIGN -> return@mapNotNull null
        }
        val distance = estimateRoadObjectDistance(track, horizonFraction, frameAspect)
        val ahead = (distance.meters - CAMERA_TO_BUMPER_METERS).coerceIn(MIN_OBJECT_GAP_METERS, MAX_OBJECT_AHEAD_METERS)
        val lateral = estimateRoadObjectLateral(track, distance.meters, lane, horizonFraction, frameAspect)
        // La escena dobla cada objeto con la curva de la carretera. Medido contra el eje de la
        // cámara ya lleva esa curva dentro: se descuenta para no aplicarla dos veces.
        val curveLanes = if (lateral.fromLaneLines) 0f else roadCurve * ROAD_CURVE_METERS * ahead * ahead / LANE_WIDTH_METERS
        Vehicle3dRoadObject(
            id = track.id,
            kind = kind,
            lateralLanes = lateral.lanes - curveLanes,
            aheadMeters = ahead,
            egoLane = track.laneRelation == RoadLaneRelation.EGO,
        )
    }
        .sortedBy { it.aheadMeters }
        .take(MAX_3D_ROAD_OBJECTS)

private const val CAMERA_TO_BUMPER_METERS = 1.6f
private const val DEMO_TICK_MS = 250L
private const val MIN_OBJECT_GAP_METERS = 2.5f
private const val MAX_OBJECT_AHEAD_METERS = 44f
private const val MAX_3D_ROAD_OBJECTS = 6

/** Falso mientras el servicio mantiene el panel oculto tras una app a pantalla completa. */
internal val LocalDashboardVisible = compositionLocalOf { true }

internal fun vehicle3dSceneInput(
    state: LauncherState,
    signals: VehicleSignals,
    paintArgb: Int,
    dark: Boolean,
) = Vehicle3dSceneInput(
    paintArgb = paintArgb,
    dark = dark,
    speedKmh = state.speedKmh.toFloat(),
    steeringWheelDegrees = signals.steeringAngleDegrees?.value ?: 0f,
    // Only the front doors exist on the GTC; rear-door flags are ignored on purpose.
    doorLeftOpen = state.frontLeftDoorOpen,
    doorRightOpen = state.frontRightDoorOpen,
    hoodOpen = state.bonnetOpen,
    tailgateOpen = state.trunkOpen,
    // 0x160 carries no side and no position: the last order moves the driver's window fully.
    windowLeftDown = signals.windowAction == SwWindowAction.OPENING,
    positionLights = state.positionLights,
    // MS 0x450 solo dice "luces encendidas": sin dato de cruce explícito se dibuja el haz de cruce.
    dippedBeam = state.dippedBeam || state.headlights,
    highBeam = state.highBeam,
    brake = signals.serviceBrakePressed == true,
    reverse = signals.reverse == true,
    leftIndicator = state.leftBlinker || state.hazard,
    rightIndicator = state.rightBlinker || state.hazard,
    frontFog = signals.frontFogOn == true,
    rearFog = signals.rearFogOn == true,
)
