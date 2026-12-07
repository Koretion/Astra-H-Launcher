package com.ts10.inspector.dashboard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.ts10.inspector.vehicle3d.Vehicle3dRoadObject
import com.ts10.inspector.vehicle3d.Vehicle3dRoadObjectKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tráfico simulado para ver la escena 3D sin cámara (emulador). Solo en compilaciones de depuración:
 * `adb shell am broadcast -a com.ts10.inspector.DEMO_TRAFFIC --ez enabled true`
 * Simula ir a [SPEED_KMH] por una vía de doble sentido con dos carriles en el nuestro y repite un
 * recorrido de [LOOP_SECONDS]: coche delante que se acerca hasta el aviso de choque, aparcados en
 * el arcén, coches de frente, un camión, una moto y un peatón.
 */
internal object RoadObjectsDemo {
    const val ACTION = "com.ts10.inspector.DEMO_TRAFFIC"
    const val SPEED_KMH = 70
    const val ROAD_LANES = 2

    private val mutableActive = MutableStateFlow(false)
    val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    fun register(context: Context): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                mutableActive.value = intent.getBooleanExtra("enabled", true)
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
        return receiver
    }

    fun objects(elapsedMs: Long): List<Vehicle3dRoadObject> {
        val t = (elapsedMs % (LOOP_SECONDS * 1_000L)) / 1_000f
        val ego = SPEED_KMH / 3.6f
        return buildList {
            // Delante en nuestro carril: estable, se acerca rápido (aviso rojo) y se aleja.
            val (leadAhead, leadClosing) = when {
                t < 6f -> 15f to 0f
                t < 8.2f -> 15f - 5f * (t - 6f) to -5f
                else -> 4f + 1.2f * (t - 8.2f) to 1.2f
            }
            add(item(1, Vehicle3dRoadObjectKind.CAR, 0f, leadAhead, leadClosing))
            // Camión por el carril izquierdo de nuestro sentido, algo más lento.
            add(item(2, Vehicle3dRoadObjectKind.LARGE_VEHICLE, -1f, 9f + 4f * kotlin.math.sin(t / 3f), 4f * kotlin.math.cos(t / 3f) / 3f))
            // Aparcados en el arcén derecho: pasan a nuestra velocidad.
            cycle(elapsedMs, 3.2f) { index, phase ->
                add(item(100 + index, Vehicle3dRoadObjectKind.CAR, 1.1f, 30f - ego * phase, -ego, stationary = true))
            }
            // Coches de frente por el carril contrario.
            cycle(elapsedMs, 5f) { index, phase ->
                add(item(200 + index, Vehicle3dRoadObjectKind.CAR, -2f, 32f - 2f * ego * phase, -2f * ego, oncoming = true))
            }
            // Moto delante en el carril izquierdo y un peatón en el arcén.
            add(item(3, Vehicle3dRoadObjectKind.TWO_WHEELER, -1f, 20f + 3f * kotlin.math.sin(t / 2f), 1.5f * kotlin.math.cos(t / 2f)))
            cycle(elapsedMs, 9f) { index, phase ->
                add(item(300 + index, Vehicle3dRoadObjectKind.PERSON, 1.1f, 30f - ego * phase, -ego))
            }
        }.filter { it.aheadMeters in 2.5f..44f }
    }

    private inline fun cycle(elapsedMs: Long, periodSeconds: Float, block: (Long, Float) -> Unit) {
        val seconds = elapsedMs / 1_000f
        val index = (seconds / periodSeconds).toLong()
        block(index, seconds - index * periodSeconds)
    }

    private fun item(
        id: Long,
        kind: Vehicle3dRoadObjectKind,
        lateral: Float,
        ahead: Float,
        closing: Float,
        stationary: Boolean = false,
        oncoming: Boolean = false,
    ) = Vehicle3dRoadObject(
        id = id,
        kind = kind,
        lateralLanes = lateral,
        aheadMeters = ahead,
        egoLane = false,
        stationary = stationary,
        closingMps = closing,
        oncoming = oncoming,
    )

    private const val LOOP_SECONDS = 18L
}
