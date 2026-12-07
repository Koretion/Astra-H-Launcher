package com.ts10.inspector.vehicle3d

import kotlin.math.abs
import kotlin.math.max

/**
 * Sigue cada vehículo entre resultados del detector (uno cada 0,65–1,5 s):
 * - mide cómo cambia su distancia, para que la escena lo mueva entre muestras en vez de a saltos;
 * - distingue los parados (aparcados, en el arcén): con el coche en marcha, un objeto quieto se
 *   acerca a la misma velocidad que vamos. La distancia monocular tiene error de escala, así que el
 *   umbral es relativo a la velocidad propia y lleva histéresis;
 * - reconoce los que vienen de frente: se acercan bastante más rápido de lo que vamos. El umbral
 *   deja margen para que un parado con la distancia sobrestimada no parezca venir de frente;
 * - mantiene un rato en su posición prevista los que el detector deja de ver una o dos veces, para
 *   que no parpadeen. Si reaparecen con otra pista cerca de esa posición, sustituyen a la prevista.
 */
internal class RoadObjectMotionEstimator {
    private class History(
        val samples: ArrayDeque<Pair<Long, Float>> = ArrayDeque(),
        var stationary: Boolean = false,
        var oncoming: Boolean = false,
        var closingMps: Float = 0f,
        var lastAhead: Float = 0f,
        var lastMeasuredMs: Long = 0L,
        var last: Vehicle3dRoadObject? = null,
    )

    private val histories = HashMap<Long, History>()

    fun update(
        nowMs: Long,
        egoSpeedKmh: Float,
        objects: List<Vehicle3dRoadObject>,
        /** Pistas que el detector no ha visto en este resultado: su caja está desfasada. */
        staleIds: Set<Long> = emptySet(),
    ): List<Vehicle3dRoadObject> {
        val egoMps = egoSpeedKmh.coerceAtLeast(0f) / 3.6f
        val live = objects.map { item ->
            val history = histories.getOrPut(item.id) { History() }
            val measured = item.id !in staleIds || history.last == null
            if (measured) measure(history, nowMs, egoSpeedKmh, egoMps, item)
            val ahead = if (measured) item.aheadMeters else predictAhead(history, nowMs)
            item.copy(
                aheadMeters = ahead,
                closingMps = history.closingMps,
                stationary = history.stationary && item.kind != Vehicle3dRoadObjectKind.PERSON,
                oncoming = history.oncoming && item.kind != Vehicle3dRoadObjectKind.PERSON,
            ).also { history.last = it }
        }
        val alive = objects.mapTo(HashSet()) { it.id }
        val coasting = histories.entries.mapNotNull { (id, history) ->
            if (id in alive) return@mapNotNull null
            val last = history.last ?: return@mapNotNull null
            if (nowMs - history.lastMeasuredMs > COAST_MS) return@mapNotNull null
            val ahead = predictAhead(history, nowMs)
            // Ya ha quedado a nuestra altura: la cámara no lo ve y no hay nada que mantener.
            if (ahead < MIN_COAST_AHEAD_METERS) return@mapNotNull null
            val replaced = live.any {
                it.kind == last.kind && abs(it.lateralLanes - last.lateralLanes) < SAME_PLACE_LANES &&
                    abs(it.aheadMeters - ahead) < SAME_PLACE_METERS
            }
            if (replaced) null else last.copy(aheadMeters = ahead).also { history.last = it }
        }
        val kept = alive + coasting.map { it.id }
        histories.keys.retainAll(kept)
        return live + coasting
    }

    private fun measure(history: History, nowMs: Long, egoSpeedKmh: Float, egoMps: Float, item: Vehicle3dRoadObject) {
        history.samples.addLast(nowMs to item.aheadMeters)
        while (history.samples.size > 2 && nowMs - history.samples.first().first > WINDOW_MS) {
            history.samples.removeFirst()
        }
        history.lastAhead = item.aheadMeters
        history.lastMeasuredMs = nowMs
        val (firstMs, firstAhead) = history.samples.first()
        val spanMs = nowMs - firstMs
        if (spanMs < MIN_SPAN_MS) return
        history.closingMps = ((item.aheadMeters - firstAhead) / (spanMs / 1_000f))
            .coerceIn(-MAX_CLOSING_MPS, MAX_CLOSING_MPS)
        // Velocidad del objeto respecto al suelo, positiva en nuestro sentido.
        val groundSpeed = egoMps + history.closingMps
        // Parado en el coche propio no se puede distinguir: se conserva lo último decidido.
        if (egoSpeedKmh >= MIN_EGO_SPEED_KMH) {
            history.stationary = if (history.stationary) {
                abs(groundSpeed) < max(MOVING_MIN_MPS, egoMps * MOVING_FRACTION)
            } else {
                abs(groundSpeed) < max(STATIONARY_MIN_MPS, egoMps * STATIONARY_FRACTION)
            }
        }
        history.oncoming = !history.stationary && if (history.oncoming) {
            groundSpeed < -ONCOMING_EXIT_MPS
        } else {
            groundSpeed < -max(ONCOMING_ENTER_MPS, egoMps * ONCOMING_FRACTION)
        }
    }

    private fun predictAhead(history: History, nowMs: Long): Float {
        val seconds = (nowMs - history.lastMeasuredMs).coerceIn(0L, COAST_MS) / 1_000f
        return history.lastAhead + history.closingMps * seconds
    }

    private companion object {
        const val WINDOW_MS = 3_000L
        const val MIN_SPAN_MS = 900L
        const val MIN_EGO_SPEED_KMH = 15f
        const val STATIONARY_MIN_MPS = 2.5f
        const val STATIONARY_FRACTION = 0.3f
        const val MOVING_MIN_MPS = 4f
        const val MOVING_FRACTION = 0.45f
        const val MAX_CLOSING_MPS = 45f
        const val ONCOMING_ENTER_MPS = 5f
        const val ONCOMING_FRACTION = 0.6f
        const val ONCOMING_EXIT_MPS = 2f
        /** Lo que se mantiene un vehículo que el detector ha dejado de ver. */
        const val COAST_MS = 2_000L
        const val MIN_COAST_AHEAD_METERS = 2.5f
        const val SAME_PLACE_LANES = 0.6f
        const val SAME_PLACE_METERS = 6f
    }
}
