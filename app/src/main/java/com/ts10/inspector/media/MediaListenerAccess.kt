package com.ts10.inspector.media

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.ts10.inspector.diagnostics.TelemetryLog
import com.ts10.inspector.panel.openExclusiveSystemScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Estado del acceso a notificaciones. Sin él Android no conecta [MediaSessionMonitorService]: no
 * hay título ni estado de Spotify y las teclas del volante le llegan sin corregir, al revés.
 */
internal object MediaListenerAccess {
    private const val MAX_EVENTS = 30
    private const val REBIND_INTERVAL_MS = 30_000L

    private val mutableConnected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = mutableConnected.asStateFlow()

    private val mutableMissing = MutableStateFlow(false)
    /** Falta el permiso: el panel multimedia lo pide. Se revisa al volver al launcher. */
    val missing: StateFlow<Boolean> = mutableMissing.asStateFlow()

    private val events = ArrayDeque<String>()
    private var lastRebindElapsedMs = -REBIND_INTERVAL_MS

    fun isGranted(context: Context): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(component(context))
    }.getOrDefault(false)

    /**
     * Una aplicación normal no puede concederse este acceso (hace falta ADB, root o ser del
     * sistema): solo se puede abrir la pantalla de Android donde se activa.
     */
    fun openSettings(context: Context): Boolean =
        openExclusiveSystemScreen(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))

    /** Con permiso pero sin conexión (p. ej. tras actualizar el APK) pide a Android que reconecte. */
    @Synchronized
    fun ensureConnected(context: Context) {
        val granted = isGranted(context)
        mutableMissing.value = !granted
        if (mutableConnected.value) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRebindElapsedMs < REBIND_INTERVAL_MS) return
        lastRebindElapsedMs = now
        if (!granted) {
            event("listener not connected: notification access missing")
            return
        }
        val result = runCatching { NotificationListenerService.requestRebind(component(context)) }
        event("listener rebind requested error=${result.exceptionOrNull()?.javaClass?.simpleName ?: "none"}")
    }

    fun setConnected(connected: Boolean) {
        mutableConnected.value = connected
        if (connected) mutableMissing.value = false
        event("listener connected=$connected")
    }

    /** Se guarda aparte porque la telemetría de visión desplaza enseguida los eventos del volante. */
    @Synchronized
    fun event(message: String) {
        if (events.size == MAX_EVENTS) events.removeFirst()
        events.addLast("uptimeMs=${SystemClock.elapsedRealtime()} $message")
        TelemetryLog.event("MEDIA_KEY", message)
    }

    @Synchronized
    fun snapshot(context: Context): List<String> = buildList {
        add("Notification access granted: ${isGranted(context)}")
        add("Listener connected: ${mutableConnected.value}")
        add("Low RAM device: ${context.getSystemService(ActivityManager::class.java).isLowRamDevice}")
        addAll(events)
    }

    private fun component(context: Context) = ComponentName(context, MediaSessionMonitorService::class.java)
}
