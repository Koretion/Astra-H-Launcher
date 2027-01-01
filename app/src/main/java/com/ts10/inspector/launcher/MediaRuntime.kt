package com.ts10.inspector.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import com.ts10.inspector.diagnostics.TelemetryLog
import com.ts10.inspector.media.QfRadioStationNameFilter
import com.ts10.inspector.media.mediaControllerIndexForPackage
import com.ts10.inspector.media.normalizeQfMetadata
import com.ts10.inspector.panel.PanelApplicationSession
import com.ts10.inspector.panel.launchApplicationInContentArea
import com.ts10.inspector.panel.panelAutomaticRestoreBlockReason
import com.ts10.inspector.settings.DashboardPreferences
import com.ts10.inspector.vehicle.can.Esp32CanClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private data class MediaNotificationSnapshot(
    val packageName: String,
    val title: String,
    val artist: String?,
    val playing: Boolean,
)

internal enum class PlaybackStep { WAIT, PLAY, MEDIA_BUTTON, OPEN_IN_PANEL }

/**
 * Siguiente paso para que una app empiece a sonar. Tener MediaSession no basta: Spotify recién
 * despertado la publica sin cola e ignora play(), así que pasado [openAttempt] se abre igualmente.
 */
internal fun nextPlaybackStep(
    hasSession: Boolean,
    buffering: Boolean,
    mediaButtonSent: Boolean,
    openedInPanel: Boolean,
    attempt: Int,
    /** Null si no se debe abrir la app en el panel. */
    openAttempt: Int?,
): PlaybackStep = when {
    buffering -> PlaybackStep.WAIT
    !openedInPanel && openAttempt != null && attempt >= openAttempt -> PlaybackStep.OPEN_IN_PANEL
    hasSession -> PlaybackStep.PLAY
    // Sin MediaSession la app no está en marcha: su receptor de botones multimedia la arranca y
    // reanuda la última cola sin abrirla en el panel.
    !mediaButtonSent -> PlaybackStep.MEDIA_BUTTON
    else -> PlaybackStep.WAIT
}

/** Media sources: Android MediaSessions, notifications and the QF radio, USB and Bluetooth players. */
internal object MediaRuntime {
    var mediaController: MediaController? = null
        private set
    private var mediaControllers: List<MediaController> = emptyList()
    private var mediaNotification: MediaNotificationSnapshot? = null
    private var qfRadioActive = false
    private var qfBluetoothActive = false
    private val qfRadioStationNameFilter = QfRadioStationNameFilter()
    private var selectedExternalMediaPackage: String? = null
    // The factory Bluetooth app is the AVRCP bridge for the phone. Spotify on the phone does not
    // always publish an Android MediaSession visible to the head unit, but this broadcast still
    // contains its title and artist.
    private var bluetoothRelayMetadata: MediaNotificationSnapshot? = null
    private var heldMediaFocusRequest: AudioFocusRequest? = null
    private var mediaPlaybackResumeJob: Job? = null
    private var playbackStartJob: Job? = null
    private var ignitionWaitJob: Job? = null
    private var playbackStartedByButton = false
    private var lastPlayingPackage: String? = null
    private var lastSessionLostElapsedMs = 0L
    private var lastStartupAutoPlayElapsedMs = 0L

    fun setMediaController(controller: MediaController?) {
        mediaController = controller
        updateMediaState(controller)
    }

    fun setMediaControllers(controllers: List<MediaController>, selected: MediaController?) {
        mediaControllers = controllers.distinctBy { it.sessionToken }
        setMediaController(selected)
        resumeAfterSessionLost()
    }

    fun updateMediaState(controller: MediaController? = mediaController) {
        if (controller == null) {
            mediaNotification?.let { notification ->
                publishMediaNotification(notification)
                return
            }
            bluetoothRelayMetadata
                ?.takeIf { selectedExternalMediaPackage != null }
                ?.let { relay ->
                    val packageName = selectedExternalMediaPackage ?: return@let
                    LauncherStore.state.update {
                        it.copy(
                            mediaPlaying = true,
                            mediaProgress = 0f,
                            mediaTitle = relay.title,
                            mediaArtist = relay.artist,
                            mediaSourceLabel = mediaSourceLabel(packageName),
                            mediaPackage = packageName,
                        )
                    }
                    return
                }
            if (!qfRadioActive && !qfBluetoothActive) {
                LauncherStore.state.update {
                    it.copy(
                        mediaPlaying = false,
                        mediaProgress = 0f,
                        mediaTitle = null,
                        mediaArtist = null,
                        mediaSourceLabel = null,
                        // Keep the selected external source visible while Spotify/YouTube is
                        // launching and has not created its MediaSession yet.
                        mediaPackage = selectedExternalMediaPackage,
                    )
                }
            }
            return
        }
        val playback = controller.playbackState
        val metadata = controller.metadata
        val packageName = controller.packageName
        val activelyPlaying = playback?.state == PlaybackState.STATE_PLAYING ||
            playback?.state == PlaybackState.STATE_BUFFERING
        // Sin estado no se sabe nada: es lo que devuelve la sesión de una app que acaba de morir.
        if (activelyPlaying) lastPlayingPackage = packageName
        else if (playback != null && lastPlayingPackage == packageName) lastPlayingPackage = null
        if (qfRadioActive && packageName !in QF_RADIO_PACKAGES && !activelyPlaying) return
        if (qfBluetoothActive && packageName != QF_BLUETOOTH_PACKAGE && !activelyPlaying) return
        if (activelyPlaying && packageName !in QF_RADIO_PACKAGES) {
            qfRadioActive = false
            qfBluetoothActive = packageName == QF_BLUETOOTH_PACKAGE
            if (selectedExternalMediaPackage == packageName) {
                selectedExternalMediaPackage = null
                releaseTemporaryMediaFocus()
            }
        }
        val duration = metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val position = playback?.position ?: 0L
        val progress = if (duration > 0) position.toFloat() / duration else 0f
        val notification = mediaNotification?.takeIf { it.packageName == packageName }
        val title = listOf(
            android.media.MediaMetadata.METADATA_KEY_TITLE,
            android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
            android.media.MediaMetadata.METADATA_KEY_ALBUM,
        ).firstNotNullOfOrNull { key ->
            metadata?.getText(key)?.toString()?.trim()?.takeIf(String::isNotBlank)
        } ?: notification?.title
        val artist = listOf(
            android.media.MediaMetadata.METADATA_KEY_ARTIST,
            android.media.MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            android.media.MediaMetadata.METADATA_KEY_AUTHOR,
            android.media.MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
        ).firstNotNullOfOrNull { key ->
            metadata?.getText(key)?.toString()?.trim()?.takeIf(String::isNotBlank)
        } ?: notification?.artist
        LauncherStore.state.update {
            it.copy(
                mediaPlaying = playback?.state == PlaybackState.STATE_PLAYING ||
                    (notification?.playing == true && !title.isNullOrBlank()),
                mediaProgress = progress.coerceIn(0f, 1f),
                mediaTitle = title,
                mediaArtist = artist,
                mediaSourceLabel = mediaSourceLabel(packageName),
                mediaPackage = packageName,
            )
        }
    }

    fun updateMediaNotification(
        packageName: String,
        title: String,
        artist: String?,
        playing: Boolean,
    ) {
        val notification = MediaNotificationSnapshot(packageName, title, artist, playing)
        mediaNotification = notification
        val controller = mediaControllerForPackage(packageName)
        if (controller != null) {
            updateMediaState(controller)
        } else if (mediaController == null || playing) {
            publishMediaNotification(notification)
        }
    }

    fun clearMediaNotification(packageName: String) {
        if (mediaNotification?.packageName != packageName) return
        mediaNotification = null
        updateMediaState(mediaController)
    }

    private fun publishMediaNotification(notification: MediaNotificationSnapshot) {
        if (qfRadioActive && !notification.playing) return
        if (notification.playing) {
            qfRadioActive = false
            qfBluetoothActive = false
        }
        LauncherStore.state.update {
            it.copy(
                mediaPlaying = notification.playing,
                mediaProgress = 0f,
                mediaTitle = notification.title,
                mediaArtist = notification.artist,
                mediaSourceLabel = mediaSourceLabel(notification.packageName),
                mediaPackage = notification.packageName,
            )
        }
    }

    fun updateQfRadio(intent: Intent) {
        // The TS10 radio keeps broadcasting its last station after another source is chosen.
        // Do not let those stale updates replace the selected app icon before that app creates
        // or starts its MediaSession.
        if (selectedExternalMediaPackage != null && !qfRadioActive) return
        val frequency = intent.getStringExtra(EXTRA_QF_RADIO_FREQUENCY).orEmpty()
        val rawStation = intent.getStringExtra(EXTRA_QF_RADIO_NAME).orEmpty()
        val band = intent.getIntExtra(EXTRA_QF_RADIO_BAND, 0)
        val bandLabel = if (band in 0..2) "FM${band + 1}" else "AM${band % 3 + 1}"
        val station = qfRadioStationNameFilter.update(band, frequency, rawStation)
        val title = station.ifBlank {
            listOf(bandLabel, frequency).filter(String::isNotBlank).joinToString(" ")
        }
        qfRadioActive = true
        qfBluetoothActive = false
        LauncherStore.state.update {
            it.copy(
                mediaPlaying = true,
                mediaProgress = 0f,
                mediaTitle = title.ifBlank { "Radio" },
                mediaArtist = null,
                mediaSourceLabel = "RADIO",
                mediaPackage = QF_RADIO_PACKAGE,
            )
        }
        val discardedStation = normalizeQfMetadata(rawStation)
            ?.takeIf { it != station }
            ?.let { " (RDS pending/discarded: $it)" }
            .orEmpty()
        QfDiagnosticsRecorder.addDiagnosticLog("QF radio: ${title.ifBlank { "no station" }}$discardedStation")
    }

    fun updateQfBluetoothMusic(context: Context, intent: Intent) {
        val title = normalizeQfMetadata(intent.getStringExtra(EXTRA_QF_BLUETOOTH_TITLE)).orEmpty()
        val artist = normalizeQfMetadata(intent.getStringExtra(EXTRA_QF_BLUETOOTH_ARTIST)).orEmpty()
        // Al conectar el teléfono, QF emite este aviso sin canción aunque no suene nada. No es una
        // elección del usuario: sin título no puede quitar la fuente que dejó puesta.
        if (title.isBlank() && artist.isBlank() && !qfBluetoothActive &&
            DashboardPreferences.current(context).mediaPackage != QF_BLUETOOTH_PACKAGE
        ) {
            return
        }
        bluetoothRelayMetadata = MediaNotificationSnapshot(
            packageName = QF_BLUETOOTH_PACKAGE,
            title = title.ifBlank { "Musica Bluetooth" },
            artist = artist.takeIf(String::isNotBlank),
            playing = true,
        )
        val externalPackage = selectedExternalMediaPackage
        if (externalPackage != null) {
            qfRadioActive = false
            qfBluetoothActive = false
            LauncherStore.state.update {
                it.copy(
                    mediaPlaying = true,
                    mediaProgress = 0f,
                    mediaTitle = title.ifBlank { "Musica Bluetooth" },
                    mediaArtist = artist.takeIf(String::isNotBlank),
                    mediaSourceLabel = mediaSourceLabel(externalPackage),
                    mediaPackage = externalPackage,
                )
            }
            QfDiagnosticsRecorder.addDiagnosticLog("Bluetooth A2DP for $externalPackage: ${title.ifBlank { "no title" }}")
            return
        }
        qfRadioActive = false
        qfBluetoothActive = true
        LauncherStore.state.update {
            it.copy(
                mediaPlaying = true,
                mediaProgress = 0f,
                mediaTitle = title.ifBlank { "Musica Bluetooth" },
                mediaArtist = artist.takeIf(String::isNotBlank),
                mediaSourceLabel = "BLUETOOTH",
                mediaPackage = QF_BLUETOOTH_PACKAGE,
            )
        }
        QfDiagnosticsRecorder.addDiagnosticLog("Bluetooth A2DP: ${title.ifBlank { "sin titulo" }}")
    }

    fun previousMedia(context: Context) {
        val packageName = activeMediaPackage(context)
        val controller = mediaControllerForPackage(packageName)
        when {
            packageName == QF_BLUETOOTH_PACKAGE -> sendQfBluetoothMusicCommand(context, QF_BT_MUSIC_PREVIOUS)
            packageName in QF_RADIO_PACKAGES -> {
                if (qfRadioActive) sendQfCommand(context, QF_RADIO_PREVIOUS)
                else launchApplicationInContentArea(context, packageName!!)
            }
            packageName == QF_MUSIC_PACKAGE -> sendQfMusicCommand(context, switch = -1)
            controller != null -> controller.transportControls.skipToPrevious()
            else -> dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
    }

    fun toggleMedia(context: Context) {
        val packageName = activeMediaPackage(context)
        val controller = mediaControllerForPackage(packageName)
        when {
            packageName == QF_BLUETOOTH_PACKAGE -> {
                val play = !LauncherStore.state.value.mediaPlaying
                sendQfBluetoothMusicCommand(
                    context,
                    if (play) QF_BT_MUSIC_PLAY else QF_BT_MUSIC_PAUSE,
                )
                LauncherStore.state.update { it.copy(mediaPlaying = play) }
            }
            packageName in QF_RADIO_PACKAGES -> launchApplicationInContentArea(context, packageName!!)
            packageName == QF_MUSIC_PACKAGE -> {
                sendQfMusicCommand(
                    context,
                    switch = 0,
                    play = !LauncherStore.state.value.mediaPlaying,
                )
            }
            controller != null -> {
                if (controller.playbackState?.state == PlaybackState.STATE_PLAYING) {
                    cancelPlaybackStart(context)
                    controller.transportControls.pause()
                } else {
                    startPlayback(context, controller.packageName)
                }
            }
            // La tecla global va a la última app que sonó, que puede no ser la elegida.
            packageName != null && !LauncherStore.state.value.mediaPlaying -> startPlayback(context, packageName)
            else -> dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }
    }

    fun nextMedia(context: Context) {
        val packageName = activeMediaPackage(context)
        val controller = mediaControllerForPackage(packageName)
        when {
            packageName == QF_BLUETOOTH_PACKAGE -> sendQfBluetoothMusicCommand(context, QF_BT_MUSIC_NEXT)
            packageName in QF_RADIO_PACKAGES -> {
                if (qfRadioActive) sendQfCommand(context, QF_RADIO_NEXT)
                else launchApplicationInContentArea(context, packageName!!)
            }
            packageName == QF_MUSIC_PACKAGE -> sendQfMusicCommand(context, switch = 1)
            controller != null -> controller.transportControls.skipToNext()
            else -> dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
        }
    }

    fun stopMedia(context: Context) {
        cancelPlaybackStart(context)
        val packageName = activeMediaPackage(context)
        val controller = mediaControllerForPackage(packageName)
        when {
            packageName == QF_BLUETOOTH_PACKAGE -> {
                sendQfBluetoothMusicCommand(context, QF_BT_MUSIC_PAUSE)
                LauncherStore.state.update { it.copy(mediaPlaying = false) }
            }
            packageName in QF_RADIO_PACKAGES -> launchApplicationInContentArea(context, packageName!!)
            packageName == QF_MUSIC_PACKAGE -> sendQfMusicCommand(context, switch = 0, play = false)
            controller != null -> controller.transportControls.stop()
            else -> dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_STOP)
        }
    }

    private fun activeMediaPackage(context: Context): String? = LauncherStore.state.value.mediaPackage
        ?: mediaController?.packageName
        ?: DashboardPreferences.current(context).mediaPackage

    private fun mediaControllerForPackage(packageName: String?): MediaController? {
        val selectedIndex = mediaController?.let { selected ->
            mediaControllers.indexOfFirst { it.sessionToken == selected.sessionToken }
                .takeIf { it >= 0 }
        }
        val index = mediaControllerIndexForPackage(
            controllerPackages = mediaControllers.map { it.packageName },
            panelPackage = packageName,
            selectedControllerIndex = selectedIndex,
        )
        return index?.let(mediaControllers::get)
            ?: mediaController?.takeIf { packageName == null || it.packageName == packageName }
    }

    fun selectMediaSource(context: Context, packageName: String) {
        mediaPlaybackResumeJob?.cancel()
        cancelPlaybackStart(context)
        val preferences = DashboardPreferences.get(context)
        val currentPackage = activeMediaPackage(context)
        selectedExternalMediaPackage = packageName.takeUnless {
            it == QF_BLUETOOTH_PACKAGE ||
                it == QF_MUSIC_PACKAGE ||
                it in QF_RADIO_PACKAGES
        }
        if (currentPackage != null && currentPackage != packageName) {
            pauseCurrentMedia(context, currentPackage)
        }
        preferences.setMedia(packageName)
        qfBluetoothActive = packageName == QF_BLUETOOTH_PACKAGE
        LauncherStore.state.update {
            it.copy(
                mediaPackage = packageName,
                mediaSourceLabel = mediaSourceLabel(packageName),
            )
        }
        when {
            packageName == QF_BLUETOOTH_PACKAGE -> {
                releaseTemporaryMediaFocus()
                launchMediaApplication(context, packageName)
                sendQfBluetoothMusicCommand(context, QF_BT_MUSIC_PLAY)
                LauncherStore.state.update { it.copy(mediaPlaying = true) }
            }
            packageName in QF_RADIO_PACKAGES -> {
                selectedExternalMediaPackage = null
                releaseTemporaryMediaFocus()
                qfRadioActive = true
                launchApplicationInContentArea(context, packageName)
            }
            packageName == QF_MUSIC_PACKAGE -> {
                releaseTemporaryMediaFocus()
                launchApplicationInContentArea(context, packageName)
                sendQfMusicCommand(context, switch = 0, play = true)
            }
            else -> {
                launchApplicationInContentArea(context, packageName)
                val controller = mediaControllerForPackage(packageName)
                if (controller != null &&
                    controller.playbackState?.state != PlaybackState.STATE_PLAYING
                ) {
                    controller.transportControls.play()
                }
            }
        }
    }

    /**
     * Some TS10 builds pause YouTube when a different task takes the right panel even though its
     * MediaSession remains active. Reassert PLAY once after the target activity has settled.
     * Apps configured as media sources are excluded because opening one of those is an intentional
     * source change.
     */
    internal fun preserveActiveMediaPlayback(context: Context, targetPackage: String) {
        mediaPlaybackResumeJob?.cancel()
        val controller = mediaController ?: return
        val playbackState = controller.playbackState?.state
        if (
            controller.packageName == targetPackage ||
            playbackState !in setOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING)
        ) {
            return
        }
        val settings = DashboardPreferences.current(context)
        if (targetPackage == settings.mediaPackage || targetPackage in settings.mediaPackages) return

        mediaPlaybackResumeJob = LauncherStore.scope.launch {
            delay(MEDIA_RESUME_AFTER_APP_LAUNCH_MS)
            val currentState = controller.playbackState?.state
            if (currentState != PlaybackState.STATE_PLAYING &&
                currentState != PlaybackState.STATE_BUFFERING
            ) {
                runCatching { controller.transportControls.play() }
                    .onSuccess {
                        QfDiagnosticsRecorder.addDiagnosticLog(
                            "Resuming ${controller.packageName} after opening $targetPackage",
                        )
                    }
            }
        }
    }

    /**
     * Con el ajuste activo, da al play a la fuente activa (o la predeterminada) tras arrancar el
     * coche. Espera a que la ROM restaure su audio y a que las apps publiquen su MediaSession; si
     * algo ya suena no toca nada. La radio de fábrica se excluye: la ROM la reanuda sola y abrirla
     * quitaría el panel derecho.
     */
    fun autoPlayOnCarStart(context: Context, trigger: String) {
        val appContext = context.applicationContext
        if (!DashboardPreferences.current(appContext).autoPlayMediaOnStart) return
        val now = SystemClock.elapsedRealtime()
        // ACC_ON llega a la vez por el receptor del manifiesto y por el del runtime.
        if (playbackStartJob?.isActive == true ||
            (lastStartupAutoPlayElapsedMs != 0L && now - lastStartupAutoPlayElapsedMs < AUTO_PLAY_DEBOUNCE_MS)
        ) {
            return
        }
        lastStartupAutoPlayElapsedMs = now
        playbackStartedByButton = false
        if (trigger != TRIGGER_PROCESS_START) ignitionWaitJob?.cancel()
        playbackStartJob = LauncherStore.scope.launch {
            delay(AUTO_PLAY_START_DELAY_MS)
            // La ROM también reinicia el proceso al quitar el contacto: con la pantalla apagada el
            // coche sigue parado y el arranque queda pendiente.
            if (trigger == TRIGGER_PROCESS_START &&
                appContext.getSystemService(PowerManager::class.java)?.isInteractive == false
            ) {
                lastStartupAutoPlayElapsedMs = 0L
                TelemetryLog.event("MEDIA_AUTOPLAY", "postponed trigger=$trigger: screen off")
                return@launch
            }
            val packageName = if (qfRadioActive || qfBluetoothActive) {
                activeMediaPackage(appContext)
            } else {
                DashboardPreferences.current(appContext).mediaPackage ?: activeMediaPackage(appContext)
            }
            if (packageName == null || packageName in QF_RADIO_PACKAGES) {
                TelemetryLog.event("MEDIA_AUTOPLAY", "skipped trigger=$trigger source=${packageName ?: "none"}")
            } else {
                runPlaybackStart(appContext, packageName, trigger, AUTO_PLAY_OPEN_ATTEMPT) { isAnyMediaPlaying() }
            }
            setAutoPlayPending(appContext, false)
        }
    }

    /**
     * Tras quitar el contacto la ROM mata las apps y congela el proceso nuevo. Al volver a dar el
     * contacto ACC_ON suele llegar, pero a veces se pierde (23/12). El arranque no puede intentarse
     * ya: el coche sigue apagado y se gastaba despertando Spotify antes de la congelación (31/12).
     */
    fun autoPlayAfterMissedCarStart(context: Context) {
        val appContext = context.applicationContext
        if (!mediaStatePreferences(appContext).getBoolean(KEY_AUTO_PLAY_PENDING, false)) return
        ignitionWaitJob?.cancel()
        ignitionWaitJob = LauncherStore.scope.launch {
            TelemetryLog.event("MEDIA_AUTOPLAY", "waiting for ignition")
            val wait = IgnitionWait()
            val power = appContext.getSystemService(PowerManager::class.java)
            while (!wait.accept(SystemClock.elapsedRealtime(), power?.isInteractive != false, isEngineRunning())) {
                delay(IGNITION_POLL_MS)
            }
            autoPlayOnCarStart(appContext, TRIGGER_PROCESS_START)
        }
    }

    private fun isEngineRunning(): Boolean = Esp32CanClient.state.value.let { can ->
        can.connected && (can.hsEngineRpm ?: 0) > MIN_ENGINE_RPM &&
            SystemClock.elapsedRealtime() - can.hsEngineUpdatedElapsedMs <= ENGINE_SIGNAL_MAX_AGE_MS
    }

    fun onAccessoryOff(context: Context) {
        playbackStartJob?.cancel()
        ignitionWaitJob?.cancel()
        lastStartupAutoPlayElapsedMs = 0L
        lastPlayingPackage = null
        setAutoPlayPending(context, true)
    }

    /** Escritura síncrona: la ROM puede matar el proceso justo después de quitar el contacto. */
    private fun setAutoPlayPending(context: Context, pending: Boolean) {
        mediaStatePreferences(context).edit().putBoolean(KEY_AUTO_PLAY_PENDING, pending).commit()
    }

    private fun mediaStatePreferences(context: Context) =
        context.applicationContext.getSharedPreferences("media_runtime", Context.MODE_PRIVATE)

    /** El usuario toma el mando: tampoco debe sonar sola si el proceso se reinicia después. */
    private fun cancelPlaybackStart(context: Context) {
        playbackStartJob?.cancel()
        ignitionWaitJob?.cancel()
        setAutoPlayPending(context, false)
    }

    /** Botón de play: insiste hasta que suene y, si la app no responde cerrada, la abre en el panel. */
    private fun startPlayback(context: Context, packageName: String) {
        if (playbackStartJob?.isActive == true && playbackStartedByButton) return
        cancelPlaybackStart(context)
        playbackStartedByButton = true
        val appContext = context.applicationContext
        playbackStartJob = LauncherStore.scope.launch {
            runPlaybackStart(appContext, packageName, "button", BUTTON_OPEN_ATTEMPT) { isMediaPlaying(packageName) }
        }
    }

    /** La app que sonaba ha muerto sin pausa previa (el 23/12 cayeron Spotify y Waze a la vez). */
    private fun resumeAfterSessionLost() {
        val packageName = lastPlayingPackage ?: return
        if (mediaControllers.any { it.packageName == packageName }) return
        lastPlayingPackage = null
        val context = LauncherStore.applicationContext ?: return
        if (!LauncherStore.accessoryOn || !DashboardPreferences.current(context).autoPlayMediaOnStart) return
        val now = SystemClock.elapsedRealtime()
        if (playbackStartJob?.isActive == true ||
            (lastSessionLostElapsedMs != 0L && now - lastSessionLostElapsedMs < SESSION_LOST_DEBOUNCE_MS)
        ) {
            return
        }
        lastSessionLostElapsedMs = now
        playbackStartedByButton = false
        playbackStartJob = LauncherStore.scope.launch {
            delay(SESSION_LOST_DELAY_MS)
            // En marcha no se quita el navegador del panel para abrir la app de música.
            runPlaybackStart(context, packageName, "session_lost", openAttempt = null) { isAnyMediaPlaying() }
        }
    }

    private suspend fun runPlaybackStart(
        appContext: Context,
        packageName: String,
        trigger: String,
        openAttempt: Int?,
        isPlaying: () -> Boolean,
    ) {
        var mediaButtonSent = false
        var openedInPanel = false
        var panelToRestore: String? = null
        var openedAttempt = 0
        var loggedState: String? = null
        for (attempt in 1..AUTO_PLAY_ATTEMPTS) {
            if (isPlaying()) {
                TelemetryLog.event(
                    "MEDIA_AUTOPLAY",
                    "playing trigger=$trigger source=$packageName attempt=$attempt openedInPanel=$openedInPanel",
                )
                restorePanelAfterAutoPlay(appContext, packageName, panelToRestore)
                return
            }
            if (packageName == QF_BLUETOOTH_PACKAGE) {
                sendQfBluetoothMusicCommand(appContext, QF_BT_MUSIC_PLAY)
                LauncherStore.state.update { it.copy(mediaPlaying = true) }
                TelemetryLog.event("MEDIA_AUTOPLAY", "bluetooth play trigger=$trigger")
                return
            }
            if (packageName == QF_MUSIC_PACKAGE) {
                sendQfMusicCommand(appContext, switch = 0, play = true)
                TelemetryLog.event("MEDIA_AUTOPLAY", "usb music play trigger=$trigger")
                return
            }
            val controller = mediaControllers.firstOrNull { it.packageName == packageName }
            val playback = controller?.playbackState
            val stateSummary = "session=${controller != null} state=${playback?.state ?: "--"} " +
                "error=${playback?.errorMessage ?: "--"} metadata=${controller?.metadata != null}"
            if (stateSummary != loggedState) {
                loggedState = stateSummary
                TelemetryLog.event("MEDIA_AUTOPLAY", "attempt=$attempt $stateSummary")
            }
            // Spotify puede tardar más en arrancar, pero el navegador no debe quedarse tapado.
            if (panelToRestore != null && attempt - openedAttempt >= PANEL_BORROWED_ATTEMPTS) {
                restorePanelAfterAutoPlay(appContext, packageName, panelToRestore)
                panelToRestore = null
            }
            val step = nextPlaybackStep(
                hasSession = controller != null,
                buffering = controller?.playbackState?.state == PlaybackState.STATE_BUFFERING,
                mediaButtonSent = mediaButtonSent,
                openedInPanel = openedInPanel,
                attempt = attempt,
                openAttempt = openAttempt,
            )
            when (step) {
                PlaybackStep.WAIT -> Unit
                // Una sesión que ignora play() a veces atiende el botón multimedia.
                PlaybackStep.PLAY -> if (attempt % MEDIA_BUTTON_EVERY_ATTEMPTS == 0) {
                    sendMediaButtonToPackage(appContext, packageName, KeyEvent.KEYCODE_MEDIA_PLAY)
                } else {
                    runCatching { controller?.transportControls?.play() }
                }
                PlaybackStep.MEDIA_BUTTON -> {
                    mediaButtonSent = true
                    sendMediaButtonToPackage(appContext, packageName, KeyEvent.KEYCODE_MEDIA_PLAY)
                }
                PlaybackStep.OPEN_IN_PANEL -> {
                    val blockReason = panelAutomaticRestoreBlockReason(appContext)
                    if (blockReason == null) {
                        openedInPanel = true
                        openedAttempt = attempt
                        panelToRestore = PanelApplicationSession.rememberedPackage(appContext)
                            ?: DashboardPreferences.current(appContext).navigationPackage
                        TelemetryLog.event(
                            "MEDIA_AUTOPLAY",
                            "opening in panel source=$packageName session=${controller != null} " +
                                "restore=$panelToRestore",
                        )
                        withContext(Dispatchers.Main) { launchApplicationInContentArea(appContext, packageName) }
                    } else {
                        TelemetryLog.event("MEDIA_AUTOPLAY", "panel open blocked: $blockReason")
                        runCatching { controller?.transportControls?.play() }
                    }
                }
            }
            delay(AUTO_PLAY_RETRY_MS)
        }
        TelemetryLog.event(
            "MEDIA_AUTOPLAY",
            "gave up trigger=$trigger source=$packageName mediaButton=$mediaButtonSent " +
                "openedInPanel=$openedInPanel playing=${isAnyMediaPlaying()}",
        )
        restorePanelAfterAutoPlay(appContext, packageName, panelToRestore)
    }

    private suspend fun restorePanelAfterAutoPlay(context: Context, mediaPackage: String, panelPackage: String?) {
        if (panelPackage == null || panelPackage == mediaPackage) return
        // Si entretanto el usuario abrió otra app, el panel ya es suyo.
        if (PanelApplicationSession.rememberedPackage(context) != mediaPackage) return
        withContext(Dispatchers.Main) { launchApplicationInContentArea(context, panelPackage) }
    }

    private fun isAnyMediaPlaying(): Boolean = mediaControllers.any {
        it.playbackState?.state == PlaybackState.STATE_PLAYING
    }

    private fun isMediaPlaying(packageName: String): Boolean = mediaControllers.any {
        it.packageName == packageName && it.playbackState?.state == PlaybackState.STATE_PLAYING
    }

    private fun sendMediaButtonToPackage(context: Context, packageName: String, keyCode: Int) {
        val eventTime = SystemClock.uptimeMillis()
        val receiver = context.packageManager
            .queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(packageName), 0)
            .firstOrNull()?.activityInfo?.name
        listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).forEach { action ->
            context.sendBroadcast(
                Intent(Intent.ACTION_MEDIA_BUTTON)
                    .setPackage(packageName)
                    .apply { receiver?.let { component = ComponentName(packageName, it) } }
                    // Si la ROM la detuvo al quitar el contacto, sin este indicador no lo recibe.
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(eventTime, eventTime, action, keyCode, 0)),
            )
        }
        TelemetryLog.event("MEDIA_AUTOPLAY", "media button sent source=$packageName receiver=${receiver ?: "none"}")
    }

    private fun pauseCurrentMedia(context: Context, packageName: String) {
        when {
            packageName == QF_BLUETOOTH_PACKAGE -> {
                sendQfBluetoothMusicCommand(context, QF_BT_MUSIC_PAUSE)
                qfBluetoothActive = false
            }
            packageName == QF_MUSIC_PACKAGE -> sendQfMusicCommand(context, switch = 0, play = false)
            packageName in QF_RADIO_PACKAGES -> {
                qfRadioActive = false
                holdTemporaryMediaFocus(context)
                dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
            }
            mediaControllerForPackage(packageName) != null ->
                mediaControllerForPackage(packageName)?.transportControls?.pause()
            else -> dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
        }
    }

    /**
     * Factory Radio is not an Android MediaSession, so a pause transport command cannot stop it.
     * Holding transient audio focus silences it as soon as YouTube (or another normal player) is
     * selected. The external player takes that focus from us when playback begins.
     */
    private fun holdTemporaryMediaFocus(context: Context) {
        releaseTemporaryMediaFocus()
        val audioManager = context.getSystemService(AudioManager::class.java)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                    heldMediaFocusRequest = null
                }
            }
            .build()
        if (audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            heldMediaFocusRequest = request
        }
    }

    private fun releaseTemporaryMediaFocus() {
        val context = LauncherStore.applicationContext ?: return
        val request = heldMediaFocusRequest ?: return
        context.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(request)
        heldMediaFocusRequest = null
    }

    private fun sendQfMusicCommand(context: Context, switch: Int, play: Boolean = true) {
        val status = if (play) QF_MUSIC_PLAY else QF_MUSIC_PAUSE
        val intent = Intent(ACTION_QF_MEDIA_CONTROL)
            .setPackage(QF_MUSIC_PACKAGE)
            .putExtra(EXTRA_QF_MUSIC_STATUS, status)
            .putExtra(EXTRA_QF_MUSIC_SWITCH, switch)
        context.sendBroadcast(intent)
        QfDiagnosticsRecorder.addDiagnosticLog("Control Musica QF: status=$status switch=$switch")
    }

    private fun sendQfBluetoothMusicCommand(context: Context, command: Int) {
        context.sendBroadcast(
            Intent(ACTION_QF_BLUETOOTH_MUSIC_CONTROL)
                .setPackage(QF_BLUETOOTH_PACKAGE)
                .putExtra(EXTRA_QF_BLUETOOTH_COMMAND, command),
        )
        QfDiagnosticsRecorder.addDiagnosticLog("Control Bluetooth A2DP: command=$command")
    }

    fun launchMediaApplication(context: Context, packageName: String): Boolean =
        launchApplicationInContentArea(
            context = context,
            packageName = packageName,
            activityClassName = if (packageName == QF_BLUETOOTH_PACKAGE) {
                QF_BLUETOOTH_MUSIC_ACTIVITY
            } else {
                null
            },
        )

    private fun sendQfCommand(context: Context, action: String) {
        context.sendBroadcast(Intent(action).setPackage(QF_RADIO_PACKAGE))
        QfDiagnosticsRecorder.addDiagnosticLog("Control Radio QF: $action")
    }

    private fun mediaSourceLabel(packageName: String): String = when (packageName) {
        QF_RADIO_PACKAGE, LEGACY_RADIO_PACKAGE, QF_ORIGINAL_TUNER_PACKAGE -> "RADIO"
        QF_MUSIC_PACKAGE -> "MUSICA USB"
        QF_BLUETOOTH_PACKAGE -> "BLUETOOTH"
        YOUTUBE_PACKAGE -> "YOUTUBE"
        else -> LauncherStore.applicationContext?.let { context ->
            runCatching {
                context.packageManager.getApplicationLabel(
                    context.packageManager.getApplicationInfo(packageName, 0),
                ).toString().uppercase(Locale.getDefault())
            }.getOrNull()
        } ?: "MULTIMEDIA"
    }

    fun runMediaCustomAction(keyword: String) {
        val controller = mediaControllerForPackage(LauncherStore.state.value.mediaPackage) ?: return
        val action = controller.playbackState?.customActions?.firstOrNull {
            it.action.contains(keyword, ignoreCase = true) ||
                it.name.toString().contains(keyword, ignoreCase = true)
        } ?: return
        controller.transportControls.sendCustomAction(action.action, null)
    }

    private fun dispatchMediaKey(context: Context, keyCode: Int) {
        val audioManager = context.getSystemService(AudioManager::class.java)
        val eventTime = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0))
    }

    private const val ACTION_QF_BLUETOOTH_MUSIC_CONTROL = "com.qf.action.BT.MUSIC.CONTROL"
    private const val ACTION_QF_MEDIA_CONTROL = "com.qf.action.CONTROL_ACTION"
    private const val EXTRA_QF_RADIO_FREQUENCY = "com.qf.radio.update_action_key"
    private const val EXTRA_QF_RADIO_BAND = "com.qf.radio.update_action_band_key"
    private const val EXTRA_QF_RADIO_NAME = "com.qf.radio.update_action_name_key"
    private const val EXTRA_QF_MUSIC_STATUS = "music_player_status_key"
    private const val EXTRA_QF_MUSIC_SWITCH = "music_player_switch_key"
    private const val EXTRA_QF_BLUETOOTH_COMMAND = "command"
    private const val EXTRA_QF_BLUETOOTH_TITLE = "songName"
    private const val EXTRA_QF_BLUETOOTH_ARTIST = "songSinger"
    private const val QF_RADIO_PREVIOUS = "/customize/radio/pre"
    private const val QF_RADIO_NEXT = "/customize/radio/next"
    private const val QF_RADIO_PACKAGE = "com.android.fmradio.ext"
    private const val LEGACY_RADIO_PACKAGE = "com.android.fmradio"
    private const val QF_ORIGINAL_TUNER_PACKAGE = "com.qf.vehicle"
    private const val QF_MUSIC_PACKAGE = "com.qf.musicplayer"
    private const val QF_BLUETOOTH_PACKAGE = "com.qf.bluetooth"
    private const val QF_BLUETOOTH_MUSIC_ACTIVITY = "com.qf.bluetooth.MusicActivity"
    private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    private const val QF_MUSIC_PAUSE = 17
    private const val QF_MUSIC_PLAY = 18
    private const val QF_BT_MUSIC_PREVIOUS = 1
    private const val QF_BT_MUSIC_NEXT = 2
    private const val QF_BT_MUSIC_PLAY = 4
    private const val QF_BT_MUSIC_PAUSE = 5
    private val QF_RADIO_PACKAGES = setOf(
        QF_RADIO_PACKAGE,
        LEGACY_RADIO_PACKAGE,
        QF_ORIGINAL_TUNER_PACKAGE,
    )
    private const val MEDIA_RESUME_AFTER_APP_LAUNCH_MS = 1_000L
    /** Tras ACC_ON la ROM restaura su tarea y su audio en unos segundos; no pisarla. */
    private const val AUTO_PLAY_START_DELAY_MS = 8_000L
    private const val AUTO_PLAY_RETRY_MS = 2_000L
    private const val AUTO_PLAY_ATTEMPTS = 30
    /** Unos 20 s con la app de música ocupando el panel. */
    private const val PANEL_BORROWED_ATTEMPTS = 10
    private const val MEDIA_BUTTON_EVERY_ATTEMPTS = 3
    private const val IGNITION_POLL_MS = 1_000L
    private const val ENGINE_SIGNAL_MAX_AGE_MS = 3_000L
    private const val MIN_ENGINE_RPM = 400
    /** Unos 10 s de margen: antes, Waze aún se está colocando en el panel. */
    private const val AUTO_PLAY_OPEN_ATTEMPT = 6
    private const val BUTTON_OPEN_ATTEMPT = 3
    /** BOOT_COMPLETED llega hasta un minuto después de arrancar el proceso. */
    private const val AUTO_PLAY_DEBOUNCE_MS = 120_000L
    private const val SESSION_LOST_DELAY_MS = 4_000L
    private const val SESSION_LOST_DEBOUNCE_MS = 300_000L
    private const val TRIGGER_PROCESS_START = "process_start"
    private const val KEY_AUTO_PLAY_PENDING = "auto_play_pending"
}
