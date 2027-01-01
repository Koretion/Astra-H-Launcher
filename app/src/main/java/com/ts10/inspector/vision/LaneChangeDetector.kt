package com.ts10.inspector.vision

import com.ts10.inspector.vehicle.WheelYawReading
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.tan

/** One 10 Hz observation of everything that can reveal a lane change. */
internal data class LaneChangeSample(
    val nowMs: Long,
    val speedKmh: Float,
    /** Steering-wheel angle, left-positive as decoded from the Astra CAN; null without CAN. */
    val steeringDeg: Float?,
    val leftIndicator: Boolean,
    val rightIndicator: Boolean,
    /** Stable camera lane, only while the forward camera is the vision source. */
    val lane: RoadLaneGeometry?,
    /** OSM lanes in the travel direction; null when the road is unknown. */
    val lanesInTravelDirection: Int?,
    /** Curvatura OSM en la posición del coche (rad/m, izquierda positiva); null si no es fiable. */
    val roadCurvaturePerM: Float? = null,
    /** Giro medido con las ruedas traseras desde la muestra anterior; null sin HS-CAN. */
    val wheelYaw: WheelYawReading? = null,
)

/**
 * Keeps the OSM lane index (counted from the right) across lane changes.
 *
 * Replay of real TS10 captures (2026-11-15/23) showed that:
 * - the camera lane detector alone is too weak (confidence 0.15-0.38, gaps during the manoeuvre);
 * - the steering angle cannot measure metres (1.5 deg resolution and a +3..+4.5 deg straight-ahead
 *   offset: one step of bias error flips the integrated lateral displacement), but its *shape* is
 *   reliable: a lane change first steers towards the indicated side and then counter-steers,
 *   measured against the steering held just before the indicator;
 * - junction turns are excluded by the steering already being turned or exceeding 30 deg.
 * - (2026-11-28) at city speed a lane change needs far more wheel (30-60 deg at 20-30 km/h), and
 *   roundabouts and junction exits also opened windows; the camera even committed one of them.
 *   The heading integrated from steering and speed separates both: a lane change returns to the
 *   original heading after peaking below ~20 deg, a turn rotates 30-90 deg.
 *
 * Decision: an indicator opens the window; the steering S-shape or the camera (line crossing, or
 * excursion and recentring towards that side) confirms it; OSM bounds the index.
 * (2026-12-13) In a bend the wheel already holds the curve, so a change to the outside never
 * counter-steers past the straight-ahead baseline and the heading looks like a turn. The steering
 * the OSM curvature demands is subtracted first: both the S-shape and the heading are measured
 * against the road, not against a straight line.
 * (2027-01-01) At road speed a change needs barely 2-4 deg of wheel and the 1.5 deg steps often hid
 * it: [LaneOffsetTracker] confirms it from the lateral offset given by the rear wheels. Every window ends
 * in one `LANE_CHANGE` log line with all the evidence, so real drives can tune the thresholds.
 */
internal class LaneChangeDetector(private val log: (String) -> Unit = {}) {
    var laneFromRight = 0
        private set
    private var laneCount = 1
    private var pendingCount: Int? = null
    private var pendingSinceMs = 0L

    private class SteeringPoint(val atMs: Long, val deg: Float)
    private val steeringHistory = ArrayDeque<SteeringPoint>()

    private class Episode(val side: Int, val startMs: Long, var baselineDeg: Float?, val startKmh: Float) {
        /** El volante aún vuelve de un giro (salida de rotonda): la línea base espera a la recta. */
        var settling = false
        var lastIndicatorMs = startMs
        var towardMs: Long? = null
        var counterMs: Long? = null
        var maxSteerDeltaDeg = 0f
        var minKmh = startKmh
        var steeringSeen = false
        var cameraExcursionFrames = 0
        var cameraExcursion = false
        var cameraRecentred = false
        var cameraCrossing = false
        var cameraFrames = 0
        var headingRad = 0.0
        var maxAbsHeadingDeg = 0f
        var maxAbsRoadSteerDeg = 0f
        var lastHeadingMs = startMs
        var offset: LaneOffset? = null
        /** La maniobra medida por las ruedas no puede empezar antes. */
        var offsetFromMs = startMs - OFFSET_PRE_START_MS
        val turn: Boolean get() = maxAbsHeadingDeg > MAX_LANE_CHANGE_HEADING_DEG
    }
    private var episode: Episode? = null
    private val offsetTracker = LaneOffsetTracker()
    private var lastCameraOffset: Float? = null
    private var lastCameraMs = 0L
    /** Lectura del volante en recta, aprendida a velocidad de carretera (sensor del Astra: ~+4.5). */
    private var straightOffsetDeg = DEFAULT_STRAIGHT_OFFSET_DEG
    /** Volante que pide la curva de OSM, suavizado: OSM cambia a saltos con cada fix GPS. */
    private var roadSteerDeg = 0f

    fun reset() {
        laneFromRight = 0
        laneCount = 1
        pendingCount = null
        roadSteerDeg = 0f
        steeringHistory.clear()
        episode = null
        lastCameraOffset = null
        offsetTracker.reset()
    }

    fun update(sample: LaneChangeSample): Int {
        updateLaneCount(sample)
        roadSteerDeg += (curveSteeringDeg(sample.roadCurvaturePerM) - roadSteerDeg) * ROAD_STEER_SMOOTHING
        // Volante relativo a la vía: en recta coincide con la lectura del CAN.
        val steering = sample.steeringDeg?.minus(roadSteerDeg)
        steering?.let { steeringHistory.addLast(SteeringPoint(sample.nowMs, it)) }
        learnStraightOffset(sample)
        while (steeringHistory.isNotEmpty() && sample.nowMs - steeringHistory.first().atMs > HISTORY_MS) {
            steeringHistory.removeFirst()
        }
        val cameraOffset = cameraOffset(sample)
        sample.wheelYaw?.let { offsetTracker.add(sample.nowMs, it.speedKmh, it.yawRateRadS) }

        val side = when {
            sample.leftIndicator && sample.rightIndicator -> 0 // Hazard lights never imply a change.
            sample.leftIndicator -> LEFT
            sample.rightIndicator -> RIGHT
            else -> null
        }
        var current = episode
        if (side == 0 && current != null) {
            close(current, sample, "hazard")
            current = null
        }
        if (side != null && side != 0) {
            if (current != null && current.side != side) {
                close(current, sample, "side-changed")
                current = null
            }
            if (current == null) current = open(side, sample)
            current.lastIndicatorMs = sample.nowMs
        }
        current ?: run {
            lastCameraOffset = cameraOffset
            return laneFromRight
        }

        current.maxAbsRoadSteerDeg = maxOf(current.maxAbsRoadSteerDeg, abs(roadSteerDeg))
        observeSteering(current, steering, sample)
        observeCamera(current, cameraOffset, sample.nowMs)
        lastCameraOffset = cameraOffset
        if (cameraOffset != null) lastCameraMs = sample.nowMs

        val steeringS = current.towardMs != null && current.counterMs != null
        val camera = current.cameraCrossing || (current.cameraExcursion && current.cameraRecentred)
        if (!current.turn && sample.wheelYaw != null) {
            current.offset = offsetTracker.detect(current.side, current.offsetFromMs)
        }
        if ((steeringS || camera || current.offset != null) && !current.turn) {
            close(current, sample, null)
            // A held indicator may cross several lanes: watch for the next one from here, against
            // the same straight-ahead steering and without replaying the manoeuvre just counted.
            if (side != null && side != 0) episode = open(side, sample, carriedBaseline = current.baselineDeg).also {
                it.offsetFromMs = sample.nowMs
            }
        } else if (sample.nowMs - current.lastIndicatorMs > CLOSE_AFTER_INDICATOR_MS) {
            close(current, sample, if (current.turn) "turn" else "no-confirmation")
        }
        return laneFromRight
    }

    /**
     * Más carriles se aplican al momento; menos (o vía desconocida) solo si se mantiene
     * [LANE_DROP_HOLD_MS]. En la TS10 OSM saltaba unos segundos a un ramal de un carril y eso
     * devolvía el coche al carril derecho, y el siguiente cambio real a la derecha se rechazaba.
     */
    private fun updateLaneCount(sample: LaneChangeSample) {
        val observed = sample.lanesInTravelDirection?.coerceIn(1, MAX_LANES)
        when {
            observed == null || observed == laneCount -> pendingCount = null
            observed > laneCount -> {
                laneCount = observed
                pendingCount = null
            }
            pendingCount != observed -> {
                pendingCount = observed
                pendingSinceMs = sample.nowMs
            }
            sample.nowMs - pendingSinceMs >= LANE_DROP_HOLD_MS -> {
                laneCount = observed
                laneFromRight = laneFromRight.coerceIn(0, observed - 1)
                pendingCount = null
            }
        }
    }

    private fun open(side: Int, sample: LaneChangeSample, carriedBaseline: Float? = null): Episode {
        val window = steeringHistory
            .filter { sample.nowMs - it.atMs in BASELINE_FROM_MS..BASELINE_TO_MS }
            .map { it.deg }
            .sorted()
        // Captura del 2026-12-13: cambios a la izquierda justo al salir de una rotonda. La mediana
        // recogía el volante deshaciendo la salida (-60 / +28 grados) y los rechazaba como giro.
        val unwinding = carriedBaseline == null && window.isNotEmpty() &&
            window.last() - window.first() > MAX_STEADY_SPAN_DEG
        val replay = carriedBaseline == null && !unwinding
        val baseline = when {
            carriedBaseline != null -> carriedBaseline
            unwinding -> null
            else -> window.let { if (it.isEmpty()) null else it[it.size / 2] }
        }
        return Episode(side, sample.nowMs, baseline, sample.speedKmh).also {
            it.settling = unwinding
            episode = it
            // The driver often starts steering just before the first flash reaches the CAN.
            if (replay) steeringHistory.filter { point -> sample.nowMs - point.atMs <= PRE_START_MS }
                .forEach { point -> observeSteeringValue(it, point.deg, point.atMs, sample.speedKmh) }
        }
    }

    private fun observeSteering(episode: Episode, steering: Float?, sample: LaneChangeSample) {
        episode.minKmh = minOf(episode.minKmh, sample.speedKmh)
        val deg = steering ?: return
        integrateHeading(episode, deg, sample)
        if (episode.settling) {
            if (abs(deg - straightOffsetDeg) > SETTLED_DEG) return
            episode.settling = false
            episode.baselineDeg = straightOffsetDeg
        }
        observeSteeringValue(episode, deg, sample.nowMs, sample.speedKmh)
    }

    private fun observeSteeringValue(episode: Episode, deg: Float, atMs: Long, kmh: Float) {
        val baseline = episode.baselineDeg ?: return
        episode.steeringSeen = true
        val delta = deg - baseline
        episode.maxSteerDeltaDeg = maxOf(episode.maxSteerDeltaDeg, abs(delta))
        val towards = episode.side * delta
        val towardThreshold = if (kmh >= HIGH_SPEED_KMH) TOWARD_HIGH_SPEED_DEG else TOWARD_DEG
        if (!steeringGatesOk(episode)) return
        val toward = episode.towardMs
        if (toward == null) {
            if (towards >= towardThreshold) episode.towardMs = atMs
        } else if (episode.counterMs == null && atMs > toward && towards <= -COUNTER_DEG) {
            if (atMs - toward <= MAX_COUNTER_DELAY_MS) episode.counterMs = atMs else episode.towardMs = null
        }
    }

    private fun steeringGatesOk(episode: Episode): Boolean {
        val baseline = episode.baselineDeg ?: return false
        return abs(baseline) <= MAX_BASELINE_DEG &&
            episode.maxSteerDeltaDeg <= maxSteerDeltaDeg(episode.minKmh) &&
            episode.minKmh >= MIN_SPEED_KMH &&
            !episode.turn
    }

    private fun learnStraightOffset(sample: LaneChangeSample) {
        val deg = sample.steeringDeg ?: return
        if (sample.speedKmh < OFFSET_LEARN_MIN_KMH || abs(deg - straightOffsetDeg) > OFFSET_LEARN_WINDOW_DEG) return
        straightOffsetDeg += (deg - straightOffsetDeg) * OFFSET_LEARN_RATE
    }

    /** Modelo de bicicleta: rumbo girado desde que se abrió la ventana del intermitente. */
    private fun integrateHeading(episode: Episode, deg: Float, sample: LaneChangeSample) {
        val dtS = (sample.nowMs - episode.lastHeadingMs).coerceIn(0L, MAX_HEADING_STEP_MS) / 1_000.0
        episode.lastHeadingMs = sample.nowMs
        val wheelRad = Math.toRadians(((deg - straightOffsetDeg) / STEERING_RATIO).toDouble())
        episode.headingRad += sample.speedKmh / 3.6 * tan(wheelRad) / WHEELBASE_M * dtS
        episode.maxAbsHeadingDeg = maxOf(episode.maxAbsHeadingDeg, abs(Math.toDegrees(episode.headingRad)).toFloat())
    }

    /** Lane corridor centre minus image centre: positive when the car drifts to the left. */
    private fun cameraOffset(sample: LaneChangeSample): Float? {
        val geometry = sample.lane?.takeIf { it.confidence >= MIN_CAMERA_CONFIDENCE } ?: return null
        val center = (geometry.left.xAt(CAMERA_SAMPLE_Y) + geometry.right.xAt(CAMERA_SAMPLE_Y)) / 2f
        return center - 0.5f
    }

    private fun observeCamera(episode: Episode, offset: Float?, nowMs: Long) {
        offset ?: return
        episode.cameraFrames++
        val previous = lastCameraOffset?.takeIf { nowMs - lastCameraMs <= CAMERA_GAP_MS }
        // The detector jumps to the new lane when the car crosses the line: the corridor that was
        // shifted towards one side reappears shifted towards the other.
        if (previous != null && episode.side * previous >= DEPARTURE_OFFSET &&
            episode.side * offset <= -DEPARTURE_OFFSET / 2f && abs(offset - previous) >= CROSSING_JUMP
        ) {
            episode.cameraCrossing = true
        }
        if (episode.side * offset >= DEPARTURE_OFFSET) {
            episode.cameraExcursionFrames++
            if (episode.cameraExcursionFrames >= REQUIRED_EXCURSION_FRAMES) episode.cameraExcursion = true
        } else if (abs(offset) < DEPARTURE_OFFSET / 2f && episode.cameraExcursion) {
            episode.cameraRecentred = true
        } else if (episode.side * offset < 0f) {
            episode.cameraExcursionFrames = 0
        }
    }

    /** [rejection] null commits the change. */
    private fun close(episode: Episode, sample: LaneChangeSample, rejection: String?) {
        if (this.episode === episode) this.episode = null
        val before = laneFromRight
        val reason = rejection ?: when {
            laneCount <= 1 -> "osm-single-lane"
            laneFromRight + episode.side !in 0 until laneCount -> "osm-edge"
            else -> null
        }
        if (reason == null) laneFromRight += episode.side
        log(
            String.format(
                Locale.US,
                "decision=%s side=%s durationMs=%d speedKmh=%.0f minKmh=%.0f steering=%s baseline=%s " +
                    "maxSteerDelta=%.1f maxHeading=%.0f roadSteer=%.1f toward=%s counter=%s offset=%s camera=%s cameraFrames=%d lanes=%d fromRight=%d->%d",
                if (reason == null) "commit" else "reject:$reason",
                if (episode.side == LEFT) "left" else "right",
                sample.nowMs - episode.startMs,
                episode.startKmh,
                episode.minKmh,
                when {
                    !episode.steeringSeen -> "none"
                    episode.towardMs != null && episode.counterMs != null -> "s-shape"
                    !steeringGatesOk(episode) -> "turn-or-slow"
                    episode.towardMs != null -> "toward-only"
                    else -> "flat"
                },
                episode.baselineDeg?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
                episode.maxSteerDeltaDeg,
                episode.maxAbsHeadingDeg,
                episode.maxAbsRoadSteerDeg,
                episode.towardMs?.let { "+${it - episode.startMs}ms" } ?: "--",
                episode.counterMs?.let { "+${it - episode.startMs}ms" } ?: "--",
                episode.offset?.let { String.format(Locale.US, "%.1fm/%.1fdeg/%dms", it.meters, it.peakHeadingDeg, it.durationMs) } ?: "--",
                when {
                    episode.cameraCrossing -> "crossing"
                    episode.cameraExcursion && episode.cameraRecentred -> "excursion-recentred"
                    episode.cameraExcursion -> "excursion"
                    else -> "none"
                },
                episode.cameraFrames,
                laneCount,
                before,
                laneFromRight,
            ),
        )
    }

    private companion object {
        const val LEFT = 1
        const val RIGHT = -1
        const val MAX_LANES = 6
        const val LANE_DROP_HOLD_MS = 10_000L
        const val HISTORY_MS = 4_000L
        const val BASELINE_FROM_MS = 300L
        const val BASELINE_TO_MS = 2_500L
        const val PRE_START_MS = 1_000L
        const val OFFSET_PRE_START_MS = 1_200L
        const val CLOSE_AFTER_INDICATOR_MS = 4_000L
        /** Más recorrido en la ventana de la línea base indica que el volante aún se movía. */
        const val MAX_STEADY_SPAN_DEG = 10f
        /** Distancia a la lectura en recta a partir de la cual el volante se da por enderezado. */
        const val SETTLED_DEG = 6f
        /** Por debajo, el volante ya no sigue la trayectoria (maniobras de aparcamiento). */
        const val MIN_SPEED_KMH = 10f
        const val HIGH_SPEED_KMH = 60f
        /** Lane changes in the captures steered 4.5-6 deg at 40-50 km/h; above 60 km/h far less. */
        const val TOWARD_DEG = 3f
        const val TOWARD_HIGH_SPEED_DEG = 1.5f
        const val COUNTER_DEG = 1.5f
        const val MAX_COUNTER_DELAY_MS = 6_000L
        /** Junction turns start with the wheel already turned or exceed this deflection. */
        const val MAX_BASELINE_DEG = 20f
        const val MAX_STEER_DELTA_DEG = 30f
        const val MAX_LOW_SPEED_STEER_DELTA_DEG = 120f
        const val STEER_DELTA_REFERENCE_KMH = 40f
        /** Pico de rumbo de un cambio de carril urbano (~13 deg a 30 km/h); un giro pasa de 30. */
        const val MAX_LANE_CHANGE_HEADING_DEG = 25f
        const val STEERING_RATIO = 16f
        const val WHEELBASE_M = 2.61
        const val MAX_HEADING_STEP_MS = 300L
        const val DEFAULT_STRAIGHT_OFFSET_DEG = 4.5f
        const val OFFSET_LEARN_MIN_KMH = 50f
        const val OFFSET_LEARN_WINDOW_DEG = 6f
        const val OFFSET_LEARN_RATE = 0.01f
        /** Fracción por muestra de 100 ms (~0,5 s de constante de tiempo). */
        const val ROAD_STEER_SMOOTHING = 0.2f
        /** Curvas más cerradas (radio < 120 m) son cruces o ramales: no se compensan. */
        const val MAX_COMPENSATED_CURVATURE = 1f / 120f

        /** Ángulo de volante (izquierda positiva) que pide una curva de [curvature] rad/m. */
        fun curveSteeringDeg(curvature: Float?): Float {
            val k = curvature?.takeIf { abs(it) <= MAX_COMPENSATED_CURVATURE } ?: return 0f
            return Math.toDegrees(atan(WHEELBASE_M * k)).toFloat() * STEERING_RATIO
        }

        /** El volante necesario para el mismo desplazamiento crece con 1/v². */
        fun maxSteerDeltaDeg(kmh: Float): Float {
            if (kmh >= STEER_DELTA_REFERENCE_KMH) return MAX_STEER_DELTA_DEG
            val ratio = STEER_DELTA_REFERENCE_KMH / kmh.coerceAtLeast(1f)
            return (MAX_STEER_DELTA_DEG * ratio * ratio).coerceAtMost(MAX_LOW_SPEED_STEER_DELTA_DEG)
        }
        const val MIN_CAMERA_CONFIDENCE = 0.11f
        const val CAMERA_SAMPLE_Y = 0.78f
        const val DEPARTURE_OFFSET = 0.09f
        const val CROSSING_JUMP = 0.15f
        const val CAMERA_GAP_MS = 800L
        const val REQUIRED_EXCURSION_FRAMES = 3
    }
}
