package com.ts10.inspector.launcher

/**
 * La ROM reinicia el launcher unos 14 s después de quitar el contacto, con la pantalla aún encendida,
 * y congela el equipo poco después. Decide cuándo ese proceso vuelve a tener el contacto dado si el
 * aviso ACC_ON se pierde: al despertar de la congelación con la pantalla encendida, o con el motor en
 * marcha varios segundos.
 */
internal class IgnitionWait {
    private var lastTickMs: Long? = null
    private var resumed = false
    private var engineSinceMs: Long? = null

    fun accept(nowElapsedMs: Long, screenOn: Boolean, engineRunning: Boolean): Boolean {
        if (lastTickMs?.let { nowElapsedMs - it >= FROZEN_GAP_MS } == true) {
            resumed = true
            engineSinceMs = null
        }
        lastTickMs = nowElapsedMs
        if (engineRunning) {
            val since = engineSinceMs ?: nowElapsedMs.also { engineSinceMs = it }
            if (nowElapsedMs - since >= ENGINE_CONFIRMATION_MS) return true
        } else {
            engineSinceMs = null
        }
        return resumed && screenOn
    }

    private companion object {
        const val FROZEN_GAP_MS = 10_000L
        /** El ESP32 repite al conectar las últimas tramas conocidas, con las rpm de antes de parar. */
        const val ENGINE_CONFIRMATION_MS = 5_000L
    }
}
