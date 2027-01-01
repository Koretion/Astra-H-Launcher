package com.ts10.inspector.vehicle3d

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.ts10.inspector.diagnostics.TelemetryLog
import com.ts10.inspector.vehicle.TurnSignalFlash
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class Vehicle3dOffscreenState(
    val bitmap: Bitmap? = null,
    val status: String = "inactive",
    val frame: Long = 0,
    val renderMs: Long? = null,
    val error: String? = null,
    val stats: Vehicle3dRenderStats = Vehicle3dRenderStats(),
)

/** Rendimiento del último minuto de animación. */
internal data class Vehicle3dRenderStats(
    val frames: Int = 0,
    val fps: Float = 0f,
    val renderAvgMs: Float = 0f,
    val renderP95Ms: Float = 0f,
    val renderMaxMs: Float = 0f,
    val drawAvgMs: Float = 0f,
    val readbackAvgMs: Float = 0f,
    val convertAvgMs: Float = 0f,
    val intervalAvgMs: Float = 0f,
)

/**
 * OpenGL ES 2.0 renderer of the Astra V45 GLB for the launcher.
 *
 * It renders off screen and returns a Bitmap to Compose: preferably a hardware bitmap wrapping an
 * in-process ImageReader buffer (no pixel copy), otherwise an EGL pbuffer read with glReadPixels.
 * It deliberately never creates a SurfaceView or TextureView, the paths which conflicted with the
 * TS10 compositor during the Filament laboratory tests. Frames are produced only while
 * something moves (parts, camera, wheels, indicators); a settled scene costs nothing.
 */
/**
 * Tamaño de la imagen 3D. Cubre la página del coche en el carrusel, desde la línea de la fecha hasta
 * los puntos (308 x 237 unidades). Parado solo se dibujan las [PARKED_HEIGHT] filas inferiores, con
 * la proporción del hueco visible bajo los botones (308 x 179); la franja superior queda del color
 * del fondo. Al conducir se usa toda la altura y la carretera sube por debajo de los botones.
 */
internal object Vehicle3dFrame {
    const val WIDTH = 480
    const val HEIGHT = 369
    const val PARKED_HEIGHT = 279
}

internal object Vehicle3dOffscreenEngine {
    const val MODEL_ASSET = "vehicle3d/astra_h_gtc_v45.glb"
    private const val WIDTH = Vehicle3dFrame.WIDTH
    private const val HEIGHT = Vehicle3dFrame.HEIGHT
    /**
     * ~30 fps. Antes se limitaba a 12 porque cada fotograma dibujaba el coche entero (26 ms el
     * 31/12); en marcha ahora casi todos reutilizan su imagen ([CarLayerPolicy]).
     */
    private const val FRAME_INTERVAL_MS = 33L
    /**
     * Parte máxima del tiempo que el 3D puede tener ocupada la GPU. En la TS10 un fotograma tarda
     * 45-110 ms: con el 60 % Waze, Spotify y la barra de QF (SystemUI) seguían tardando en dibujar.
     */
    private const val MAX_GPU_DUTY = 0.4f
    /** Parado las animaciones son cortas (puertas, cambios de vista) y no compiten con la navegación. */
    private const val MAX_GPU_DUTY_PARKED = 0.6f
    /** Cadencia reducida mientras arranca una app en el panel derecho. */
    private const val YIELD_INTERVAL_MS = 250L
    private const val YIELD_DURATION_MS = 6_000L
    /** Caps how far ahead the indicator phase is judged when one frame was unusually slow. */
    private const val MAX_LAMP_LEAD_MS = 150L
    private const val STATS_WINDOW_MS = 60_000L
    // Un hueco mayor entre fotogramas se considera el comienzo de otra animación.
    private const val ANIMATION_GAP_MS = 500L
    private val mutableState = MutableStateFlow(Vehicle3dOffscreenState())
    val state = mutableState.asStateFlow()

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var renderer: OffscreenGlesRenderer? = null
    private var model: Vehicle3dGlbModel? = null
    private val animator = Vehicle3dSceneAnimator()
    @Volatile private var input = Vehicle3dSceneInput()
    private var renderedInput: Vehicle3dSceneInput? = null
    private var loopScheduled = false
    private val tickRunnable = Runnable(::tick)
    private val pacer = FramePacer(FRAME_INTERVAL_MS)
    /** Solo parpadea una luz: se espera a su próximo cambio sin dibujar. */
    private var waitingForLamp = false
    private var renderedLampOn = false
    private var lastTickMs = 0L
    private var frameNumber = 0L
    @Volatile private var yieldUntilMs = 0L

    /** Baja el 3D a ~4 fps unos segundos para que otra app pueda arrancar con la GPU libre. */
    fun yieldGpu(durationMs: Long = YIELD_DURATION_MS) {
        yieldUntilMs = SystemClock.uptimeMillis() + durationMs
        TelemetryLog.event("VEHICLE_3D_OFFSCREEN", "gpu yield ${durationMs}ms")
    }
    private var lastRenderMs = 0L
    private val samples = ArrayDeque<FrameSample>()
    private var lastFrameStartedMs = 0L
    private var animationStartedMs = 0L
    private var animationFrames = 0
    private var animationReusedFrames = 0
    private var animationRenderMs = 0L

    private class FrameSample(
        val atMs: Long,
        val renderMs: Float,
        val drawMs: Float,
        val readbackMs: Float,
        val convertMs: Float,
        val intervalMs: Float?,
    )
    private var users = 0

    @Synchronized
    fun start(context: Context) {
        users++
        if (thread != null) return
        val appContext = context.applicationContext
        val renderThread = HandlerThread("TS10-vehicle-3d-offscreen", Process.THREAD_PRIORITY_DISPLAY)
            .apply { start() }
        thread = renderThread
        handler = Handler(renderThread.looper).also { target ->
            target.post {
                val started = SystemClock.elapsedRealtime()
                runCatching {
                    val parsed = Vehicle3dGlbModel.parse(appContext.assets.open(MODEL_ASSET).use { it.readBytes() })
                    model = parsed
                    OffscreenGlesRenderer(WIDTH, HEIGHT, parsed).also { renderer = it }
                }.onSuccess {
                    val loadMs = SystemClock.elapsedRealtime() - started
                    TelemetryLog.event("VEHICLE_3D_OFFSCREEN", "model loaded ms=$loadMs msaa=${it.multisampled} output=${it.outputPath}")
                    mutableState.value = Vehicle3dOffscreenState(status = "ready")
                    renderedInput = null
                    scheduleLoop()
                }.onFailure { failure("init", it) }
            }
        }
    }

    /** Publishes the latest vehicle state; the render thread animates towards it. */
    fun update(next: Vehicle3dSceneInput) {
        if (next == input) return
        input = next
        handler?.post { scheduleLoop() }
    }

    @Synchronized
    fun stop() {
        // The launcher activity and the overlay panel each start the engine; keep it running
        // until the last one releases it.
        users = (users - 1).coerceAtLeast(0)
        if (users > 0) return
        val renderThread = thread ?: return
        handler?.post {
            runCatching { renderer?.close() }
            renderer = null
            loopScheduled = false
            mutableState.value = mutableState.value.copy(status = "stopped")
            renderThread.quitSafely()
        }
        handler = null
        thread = null
    }

    private fun recordFrame(startedMs: Long, renderNs: Long, renderer: OffscreenGlesRenderer): Vehicle3dRenderStats {
        val renderMs = renderNs / 1_000_000f
        val continuing = lastFrameStartedMs != 0L && startedMs - lastFrameStartedMs <= ANIMATION_GAP_MS
        if (!continuing) {
            animationStartedMs = startedMs
            animationFrames = 0
            animationReusedFrames = 0
            animationRenderMs = 0L
        }
        samples.addLast(
            FrameSample(
                atMs = startedMs,
                renderMs = renderMs,
                drawMs = renderer.lastDrawNs / 1_000_000f,
                readbackMs = renderer.lastReadbackNs / 1_000_000f,
                convertMs = renderer.lastConvertNs / 1_000_000f,
                intervalMs = if (continuing) (startedMs - lastFrameStartedMs).toFloat() else null,
            ),
        )
        lastFrameStartedMs = startedMs
        animationFrames++
        if (renderer.lastCarReused) animationReusedFrames++
        animationRenderMs += renderNs / 1_000_000L
        while (samples.isNotEmpty() && startedMs - samples.first().atMs > STATS_WINDOW_MS) samples.removeFirst()
        return computeStats()
    }

    private fun computeStats(): Vehicle3dRenderStats {
        if (samples.isEmpty()) return Vehicle3dRenderStats()
        val renders = samples.map { it.renderMs }.sorted()
        val intervals = samples.mapNotNull { it.intervalMs }
        val intervalAvg = if (intervals.isEmpty()) 0f else intervals.average().toFloat()
        return Vehicle3dRenderStats(
            frames = samples.size,
            fps = if (intervalAvg > 0f) 1000f / intervalAvg else 0f,
            renderAvgMs = renders.average().toFloat(),
            renderP95Ms = renders[((renders.size - 1) * 95) / 100],
            renderMaxMs = renders.last(),
            drawAvgMs = samples.map { it.drawMs }.average().toFloat(),
            readbackAvgMs = samples.map { it.readbackMs }.average().toFloat(),
            convertAvgMs = samples.map { it.convertMs }.average().toFloat(),
            intervalAvgMs = intervalAvg,
        )
    }

    /** Una línea por animación terminada, para comparar en los logs. */
    private fun finishAnimationSummary() {
        if (animationFrames < 2) {
            // Un destello suelto del intermitente no es una animación.
            animationFrames = 0
            lastFrameStartedMs = 0L
            return
        }
        val durationMs = (lastFrameStartedMs - animationStartedMs).coerceAtLeast(1L)
        val stats = mutableState.value.stats
        fun f(value: Float) = "%.1f".format(java.util.Locale.US, value)
        TelemetryLog.event(
            "VEHICLE_3D_OFFSCREEN",
            "animation frames=$animationFrames carReused=$animationReusedFrames durationMs=$durationMs " +
                "fps=${f((animationFrames - 1) * 1000f / durationMs)} " +
                "renderAvgMs=${animationRenderMs / animationFrames} windowP95Ms=${f(stats.renderP95Ms)} " +
                "drawMs=${f(stats.drawAvgMs)} readbackMs=${f(stats.readbackAvgMs)} convertMs=${f(stats.convertAvgMs)}",
        )
        animationFrames = 0
        lastFrameStartedMs = 0L
    }

    /** Runs on the render thread. */
    private fun scheduleLoop() {
        if (renderer == null || loopScheduled && !waitingForLamp) return
        loopScheduled = true
        waitingForLamp = false
        lastTickMs = SystemClock.uptimeMillis()
        handler?.removeCallbacks(tickRunnable)
        handler?.post(tickRunnable)
    }

    private fun tick() {
        waitingForLamp = false
        val activeRenderer = renderer
        if (activeRenderer == null) {
            loopScheduled = false
            return
        }
        val now = SystemClock.uptimeMillis()
        val current = input
        val animating = animator.step(current, (now - lastTickMs) / 1000f)
        lastTickMs = now
        val blinking = current.leftIndicator || current.rightIndicator
        // The lamp is judged for when this frame will be on screen, one render later.
        val lampOn = TurnSignalFlash.lampOn(blinking, SystemClock.elapsedRealtime() + lastRenderMs)
        if (animating || current != renderedInput || lampOn != renderedLampOn) {
            try {
                val started = SystemClock.elapsedRealtimeNanos()
                val bitmap = activeRenderer.render(current, animator, vehicle3dLitNodes(current, lampOn))
                val elapsedNs = SystemClock.elapsedRealtimeNanos() - started
                lastRenderMs = (elapsedNs / 1_000_000L).coerceAtMost(MAX_LAMP_LEAD_MS)
                frameNumber++
                renderedInput = current
                renderedLampOn = lampOn
                val stats = recordFrame(now, elapsedNs, activeRenderer)
                mutableState.value = Vehicle3dOffscreenState(
                    bitmap = bitmap,
                    status = if (animating) "rendering" else "idle",
                    frame = frameNumber,
                    renderMs = elapsedNs / 1_000_000L,
                    stats = stats,
                )
            } catch (error: Throwable) {
                if (activeRenderer.hardwareOutput && fallBackToReadback(activeRenderer, error)) {
                    handler?.post(tickRunnable)
                    return
                }
                loopScheduled = false
                failure("render", error)
                return
            }
        }
        if (animating) {
            // Cadencia fija contada desde el inicio de este fotograma, pero sin pasar de
            // MAX_GPU_DUTY: si el render es lento se espera lo necesario para dejar GPU libre.
            val busyMs = SystemClock.uptimeMillis() - now
            var delay = pacer.delayAfter(busyMs, if (current.drivingView) MAX_GPU_DUTY else MAX_GPU_DUTY_PARKED)
            val yielding = SystemClock.uptimeMillis() < yieldUntilMs
            if (yielding) {
                delay = maxOf(delay, YIELD_INTERVAL_MS - busyMs)
            } else if (blinking) {
                // With the indicators on, also wake right before the real lamps switch.
                val untilSwitch = TurnSignalFlash.msUntilChange(SystemClock.elapsedRealtime() + lastRenderMs)
                delay = minOf(delay, untilSwitch)
            }
            handler?.postDelayed(tickRunnable, delay)
        } else if (blinking) {
            finishAnimationSummary()
            waitingForLamp = true
            handler?.postDelayed(
                tickRunnable,
                TurnSignalFlash.msUntilChange(SystemClock.elapsedRealtime() + lastRenderMs),
            )
        } else {
            loopScheduled = false
            finishAnimationSummary()
        }
    }

    /** Output path of the running renderer, for the diagnostic report. */
    fun outputPath(): String = renderer?.outputPath ?: "--"

    /** A driver that accepts the ImageReader surface but fails on it keeps the 3D car via glReadPixels. */
    private fun fallBackToReadback(failed: OffscreenGlesRenderer, error: Throwable): Boolean {
        val parsed = model ?: return false
        TelemetryLog.event(
            "VEHICLE_3D_OFFSCREEN",
            "hardware output failed, using glReadPixels: ${error.javaClass.simpleName}: ${error.message.orEmpty()}",
        )
        runCatching { failed.close() }
        renderer = null
        return runCatching { OffscreenGlesRenderer(WIDTH, HEIGHT, parsed, preferHardwareOutput = false) }
            .onSuccess {
                renderer = it
                renderedInput = null
            }
            .isSuccess
    }

    private fun failure(stage: String, error: Throwable) {
        Log.e("Vehicle3dOffscreen", "$stage failed", error)
        TelemetryLog.event("VEHICLE_3D_OFFSCREEN", "$stage failed: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
        runCatching { renderer?.close() }
        renderer = null
        mutableState.value = Vehicle3dOffscreenState(
            status = "fallback",
            error = "$stage: ${error.message ?: error.javaClass.simpleName}",
        )
    }
}
