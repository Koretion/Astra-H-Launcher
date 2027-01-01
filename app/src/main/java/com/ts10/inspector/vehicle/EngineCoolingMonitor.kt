package com.ts10.inspector.vehicle

import android.os.SystemClock
import com.ts10.inspector.diagnostics.TelemetryLog
import com.ts10.inspector.vehicle.can.Esp32CanClient
import com.ts10.inspector.vehicle.obd.Obd2Client
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class CoolingStatus { NORMAL, RUNS_COLD, OVERHEATING }

internal data class EngineCoolingState(
    val status: CoolingStatus = CoolingStatus.NORMAL,
    val temperatureCelsius: Int? = null,
    val popupVisible: Boolean = false,
)

/**
 * Finds a cooling system that does not hold the engine temperature.
 *
 * Cold: a thermostat stuck open lets the coolant drop while driving. On 2026-12-25 the engine stayed
 * at 63-78 °C for 14 minutes at 80-97 km/h; the healthy captures never averaged below 78 °C over five
 * minutes once warm. Idling is ignored because any engine warms up when stopped.
 *
 * Hot: 110 °C, six more than the maximum of 50 captures. The cause may be the thermostat stuck
 * closed, the fan, the radiator, the pump or the coolant level: the temperature cannot tell.
 */
internal class EngineCoolingDetector {
    private class Sample(val atMs: Long, val celsius: Int)

    private val driving = ArrayDeque<Sample>()
    private var engineOnMs = 0L
    private var lastSampleMs: Long? = null
    private var hotSinceMs: Long? = null
    var status = CoolingStatus.NORMAL
        private set

    fun accept(nowMs: Long, coolantCelsius: Int, speedKmh: Int): CoolingStatus {
        val elapsed = lastSampleMs?.let { nowMs - it } ?: 0L
        lastSampleMs = nowMs
        if (elapsed in 1..MAX_SAMPLE_GAP_MS) engineOnMs += elapsed else hotSinceMs = null
        if (elapsed > ENGINE_OFF_GAP_MS) {
            engineOnMs = 0L
            driving.clear()
            status = CoolingStatus.NORMAL
        }

        if (coolantCelsius >= HOT_CELSIUS) {
            val since = hotSinceMs ?: nowMs.also { hotSinceMs = it }
            if (nowMs - since >= HOT_CONFIRMATION_MS) status = CoolingStatus.OVERHEATING
        } else {
            hotSinceMs = null
            if (status == CoolingStatus.OVERHEATING && coolantCelsius < HOT_CLEARED_CELSIUS) {
                status = CoolingStatus.NORMAL
            }
        }

        if (speedKmh >= MIN_DRIVING_SPEED_KMH) {
            if (driving.lastOrNull()?.let { nowMs - it.atMs > MAX_DRIVING_PAUSE_MS } == true) driving.clear()
            driving.addLast(Sample(nowMs, coolantCelsius))
            while (nowMs - driving.first().atMs > WINDOW_MS) driving.removeFirst()
            if (status != CoolingStatus.OVERHEATING && engineOnMs >= WARM_UP_MS &&
                nowMs - driving.first().atMs >= WINDOW_MS - MAX_SAMPLE_GAP_MS
            ) {
                val average = driving.sumOf { it.celsius } / driving.size.toDouble()
                if (average < COLD_CELSIUS) status = CoolingStatus.RUNS_COLD
                else if (average >= COLD_CLEARED_CELSIUS) status = CoolingStatus.NORMAL
            }
        }
        return status
    }

    private companion object {
        const val MAX_SAMPLE_GAP_MS = 5_000L
        const val ENGINE_OFF_GAP_MS = 120_000L
        const val WARM_UP_MS = 12 * 60_000L
        const val WINDOW_MS = 5 * 60_000L
        const val MAX_DRIVING_PAUSE_MS = 60_000L
        const val MIN_DRIVING_SPEED_KMH = 50
        const val COLD_CELSIUS = 76.0
        const val COLD_CLEARED_CELSIUS = 80.0
        const val HOT_CELSIUS = 110
        const val HOT_CLEARED_CELSIUS = 105
        const val HOT_CONFIRMATION_MS = 5_000L
    }
}

internal object EngineCoolingMonitor {
    private val mutableState = MutableStateFlow(EngineCoolingState())
    val state: StateFlow<EngineCoolingState> = mutableState.asStateFlow()
    private val detector = EngineCoolingDetector()
    private val chimeSchedule = OverheatChimeSchedule()
    private var started = false

    fun start(scope: CoroutineScope, speedKmh: () -> Int) {
        if (started) return
        started = true
        scope.launch {
            var coldPopupUntilMs = 0L
            while (true) {
                delay(SAMPLE_INTERVAL_MS)
                val now = SystemClock.elapsedRealtime()
                val previous = mutableState.value
                val coolant = freshCoolant(now)
                val engineOn = (VehicleSignalHub.state.value.engineRpm?.value ?: 0) > MIN_ENGINE_RPM
                if (coolant == null || !engineOn) {
                    if (previous.popupVisible) mutableState.value = previous.copy(popupVisible = false)
                    continue
                }
                val status = detector.accept(now, coolant, speedKmh())
                if (status != previous.status) {
                    TelemetryLog.event("COOLING", "status=$status coolant=$coolant speedKmh=${speedKmh()}")
                    if (status == CoolingStatus.RUNS_COLD) coldPopupUntilMs = now + COLD_POPUP_MS
                }
                if (chimeSchedule.due(now, status)) scope.launch { OverheatChime.play() }
                mutableState.value = EngineCoolingState(
                    status = status,
                    temperatureCelsius = coolant,
                    popupVisible = status == CoolingStatus.OVERHEATING ||
                        (status == CoolingStatus.RUNS_COLD && now < coldPopupUntilMs),
                )
            }
        }
    }

    /** The clients keep their last reading after losing the source. */
    private fun freshCoolant(now: Long): Int? {
        val can = Esp32CanClient.state.value
        if (can.connected && now - can.hsCoolantUpdatedElapsedMs <= MAX_AGE_MS) return can.hsCoolantCelsius
        val obd = Obd2Client.state.value
        return obd.coolantCelsius?.takeIf { obd.lastUpdateElapsedMs?.let { now - it <= MAX_AGE_MS } == true }
    }

    private const val SAMPLE_INTERVAL_MS = 1_000L
    private const val MAX_AGE_MS = 5_000L
    private const val MIN_ENGINE_RPM = 400
    private const val COLD_POPUP_MS = 15_000L
}
