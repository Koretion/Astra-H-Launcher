package com.ts10.inspector.media

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.ts10.inspector.diagnostics.TelemetryLog
import com.ts10.inspector.launcher.LauncherRuntime
import com.ts10.inspector.panel.openExclusiveSystemScreen
import com.ts10.inspector.settings.DashboardPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Estado del acceso a notificaciones. Sin él Android no conecta [MediaSessionMonitorService]: no
 * hay título ni estado de Spotify y las teclas del volante le llegan sin corregir, al revés.
 */
internal object MediaListenerAccess {
    private const val MAX_EVENTS = 30
    private const val REBIND_INTERVAL_MS = 30_000L
    private const val WATCH_INTERVAL_MS = 2_000L
    /** Tras requestRebind la conexión normal llega en 1-10 s. */
    private const val COMPONENT_RESTART_AFTER_MS = 20_000L
    private const val COMPONENT_RESTART_INTERVAL_MS = 120_000L
    private const val MAX_COMPONENT_RESTARTS = 3
    private const val COMPONENT_DISABLED_MS = 1_500L

    private val mutableConnected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = mutableConnected.asStateFlow()

    private val mutableMissing = MutableStateFlow(false)
    /** Falta el permiso: el panel multimedia lo pide. Se revisa al volver al launcher. */
    val missing: StateFlow<Boolean> = mutableMissing.asStateFlow()

    private val events = ArrayDeque<String>()
    private var lastRebindElapsedMs = -REBIND_INTERVAL_MS

    private var watching = false
    private var componentRestarts = 0

    /**
     * En el arranque en frío de la TS10 Android puede no conectar nunca el servicio y
     * `requestRebind` no lo arregla (31/12: 26 minutos). Mientras falte, las sesiones se consultan
     * directamente, que solo exige el permiso, y se reinicia el componente para forzar la conexión.
     */
    fun watch(context: Context, scope: CoroutineScope) {
        if (watching) return
        watching = true
        val app = context.applicationContext
        scope.launch(Dispatchers.Main) {
            // Por si el proceso murió con el componente desactivado.
            setComponentEnabled(app, true)
            var missingSinceMs: Long? = null
            var polling = false
            while (true) {
                delay(WATCH_INTERVAL_MS)
                if (mutableConnected.value || !isGranted(app)) {
                    missingSinceMs = null
                    polling = false
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                val since = missingSinceMs ?: now.also { missingSinceMs = it }
                runCatching { publishSessions(app) }
                    .onSuccess { packages ->
                        if (!polling) event("listener missing; reading sessions directly: $packages")
                        polling = true
                    }
                    .onFailure { error ->
                        if (!polling) event("direct session read failed: ${error.javaClass.simpleName}")
                        polling = true
                    }
                if (componentRestarts < MAX_COMPONENT_RESTARTS && now - since >= COMPONENT_RESTART_AFTER_MS +
                    componentRestarts * COMPONENT_RESTART_INTERVAL_MS
                ) {
                    componentRestarts++
                    setComponentEnabled(app, false)
                    delay(COMPONENT_DISABLED_MS)
                    setComponentEnabled(app, true)
                    event("listener component restarted attempt=$componentRestarts granted=${isGranted(app)}")
                }
            }
        }
    }

    private fun publishSessions(context: Context): List<String> {
        val controllers = context.getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(component(context))
            .filterNot { it.packageName == context.packageName }
        val selected = selectMediaSessionIndex(
            candidates = controllers.map {
                MediaSessionCandidate(
                    packageName = it.packageName,
                    playbackState = it.playbackState?.state ?: PlaybackState.STATE_NONE,
                    lastPositionUpdateTime = it.playbackState?.lastPositionUpdateTime ?: 0L,
                )
            },
            preferredPackage = DashboardPreferences.current(context).mediaPackage,
        )?.let(controllers::get)
        LauncherRuntime.setMediaControllers(controllers, selected)
        return controllers.map { it.packageName }
    }

    private fun setComponentEnabled(context: Context, enabled: Boolean) {
        val wanted = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        runCatching {
            val packages = context.packageManager
            if (packages.getComponentEnabledSetting(component(context)) != wanted) {
                packages.setComponentEnabledSetting(component(context), wanted, PackageManager.DONT_KILL_APP)
            }
        }.onFailure { event("listener component change failed: ${it.javaClass.simpleName}") }
    }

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
