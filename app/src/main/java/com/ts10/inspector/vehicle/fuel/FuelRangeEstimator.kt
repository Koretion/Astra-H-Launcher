package com.ts10.inspector.vehicle.fuel

import com.ts10.inspector.vehicle.can.profile.CanSignals
import com.ts10.inspector.vehicle.can.profile.VehicleCanProfiles
import com.ts10.inspector.ui.UiText
import com.ts10.inspector.R
import com.ts10.inspector.diagnostics.TelemetryLog
import android.content.Context
import android.os.SystemClock
import com.ts10.inspector.vehicle.VehicleMileageTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val FUEL_TANK_CAPACITY_LITERS = 52f
internal const val INITIAL_CONSUMPTION_L_PER_100_KM = 7f

internal data class FuelRangeState(
    val rangeKm: Int? = null,
    val fuelLiters: Float? = null,
    val fuelPercent: Int? = null,
    val fuelSource: UiText = UiText.of(R.string.fuelsrc_unconfirmed),
    val hsFuelRawByte: Int? = null,
    val hsFuelSenderLevel: Int? = null,
    val hsLowFuel: Boolean? = null,
    val senderFaultSuspected: Boolean = false,
    val calibrationPointCount: Int = 0,
    val lastRefuelLiters: Float? = null,
    val lastRefuelWasFull: Boolean = false,
    val averageLitersPer100Km: Float = INITIAL_CONSUMPTION_L_PER_100_KM,
    val learnedDistanceKm: Float = 0f,
    /** Measured between full tanks; null until two of them are known. */
    val tankLitersPer100Km: Float? = null,
    val tankKm: Double? = null,
    /** Burnt since the last full tank by the injection counter; null without counter or full tank. */
    val burntSinceFullLiters: Float? = null,
    val injectedMlPerCount: Float = INITIAL_ML_PER_COUNT,
    /** Burnt since the ignition was turned on; null without injection counter. */
    val tripLiters: Float? = null,
    val lowRange: Boolean = false,
    val criticalRange: Boolean = false,
    val popupVisible: Boolean = false,
)

/**
 * Estimates the range from the fuel left and the consumption measured between full tanks. The level
 * comes from [InjectedFuelLedger] when the car sends its counter, and from the sender otherwise. The
 * consumption mixes the last full tank with an average of recent driving, idling included.
 *
 * CAN litres take precedence over the standard OBD fuel-level percentage. A sender increase must
 * remain present for two minutes after settling while stopped before suggesting a refuel; if the
 * ignition was off during the fill, one minute after starting is enough.
 * Only a user-recorded fill resets the distance since refuel.
 */
internal object FuelRangeEstimator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableState = MutableStateFlow(FuelRangeState())
    val state: StateFlow<FuelRangeState> = mutableState.asStateFlow()

    private var context: Context? = null
    private val hsFuelFilter = HsFuelGaugeFilter()
    private val sustainedRefuelDetector = SustainedRefuelDetector()
    private val ignitionOffRefuelDetector = IgnitionOffRefuelDetector()
    private val reserveConfirmation = FuelReserveConfirmation()
    private var lastHsFuelElapsedMs: Long? = null
    private var tank = TankConsumption()
    private var averageWeightKm = 0f
    private var lastCanSpeedKmh: Int? = null
    private var lastCanSpeedElapsedMs: Long? = null
    private var lastCanFuelElapsedMs: Long? = null
    private var lastObdFuelElapsedMs: Long? = null
    private var lastFuelLiters: Float? = null
    private var lastPersistedFuelLiters: Float? = null
    private var lastSampleElapsedMs: Long? = null
    private var bucketDistanceKm = 0f
    private var bucketFuelLiters = 0f
    private var learnedDistanceKm = 0f
    private var averageLitersPer100Km = INITIAL_CONSUMPTION_L_PER_100_KM
    private var distanceAtLastSaveKm = 0f
    private var lowWarningIssued = false
    private var hsFuelRawByte: Int? = null
    private var hsFuelSenderLevel: Int? = null
    private var hsLowFuel: Boolean? = null
    private var senderFaultSuspected = false
    private var fuelAnchorLiters: Float? = null
    private var fuelAnchorOdometerKm: Double? = null
    private var calibrationCurve = FuelCalibrationCurve.initial(FUEL_TANK_CAPACITY_LITERS)
    private var previousSessionSenderLevel: Int? = null
    private var pendingPreRefuelSenderLevel: Int? = null
    private var lastPreRefuelSenderLevel: Int? = null
    private var lastSenderPersistElapsedMs = 0L
    private var lastRefuelLiters: Float? = null
    private var lastRefuelWasFull = false
    private var lastVehicleSpeedKmh: Int? = null
    private var lastSpeedElapsedMs: Long? = null
    private var popupJob: Job? = null
    private val ledger = InjectedFuelLedger()
    private val senderDisagreement = SenderDisagreement()
    private var lastCounterElapsedMs: Long? = null
    private val curveLearner = SenderCurveLearner()
    private var injectedTotalLiters = 0.0
    private var tripStartTotalLiters = 0.0
    private var learningOdometerKm: Double? = null
    private var learningCounts: Long? = null
    private var lastLedgerSaveElapsedMs = 0L

    @Synchronized
    fun start(context: Context) {
        if (this.context != null) return
        this.context = context.applicationContext
        preferences()?.let { preferences ->
            averageLitersPer100Km = preferences
                .getFloat(KEY_AVERAGE_CONSUMPTION, INITIAL_CONSUMPTION_L_PER_100_KM)
                .takeIf { it in MIN_PLAUSIBLE_CONSUMPTION..MAX_PLAUSIBLE_CONSUMPTION }
                ?: INITIAL_CONSUMPTION_L_PER_100_KM
            learnedDistanceKm = preferences.getFloat(KEY_LEARNED_DISTANCE, 0f).coerceAtLeast(0f)
            averageWeightKm = preferences.getFloat(KEY_AVERAGE_WEIGHT_KM, 0f).coerceAtLeast(0f)
            migrateTankCapacity(preferences)
            tank = TankConsumption(
                lastFullOdometerKm = preferences.readDouble(KEY_LAST_FULL_ODOMETER_KM),
                partialLiters = preferences.getFloat(KEY_PARTIAL_LITERS, 0f).coerceAtLeast(0f),
                tankLiters = preferences.getFloat(KEY_TANK_LITERS, -1f).takeIf { it > 0f },
                tankKm = preferences.readDouble(KEY_TANK_KM),
                litersPer100Km = preferences.getFloat(KEY_TANK_CONSUMPTION, -1f).takeIf { it > 0f },
            )
            pendingPreRefuelSenderLevel = preferences.getInt(KEY_PENDING_PRE_REFUEL_SENDER, -1)
                .takeIf { it in 0..0xff }
            lastPreRefuelSenderLevel = preferences.getInt(KEY_LAST_PRE_REFUEL_SENDER, -1).takeIf { it in 0..0xff }
            bucketDistanceKm = preferences.getFloat(KEY_BUCKET_DISTANCE, 0f).coerceAtLeast(0f)
            bucketFuelLiters = preferences.getFloat(KEY_BUCKET_FUEL, 0f).coerceAtLeast(0f)
            lastFuelLiters = preferences.getFloat(KEY_LAST_FUEL_LITERS, -1f).takeIf { it >= 0f }
            lastPersistedFuelLiters = lastFuelLiters
            // Sin ancla guardada se crea una nueva con la primera lectura del aforador.
            fuelAnchorOdometerKm = preferences.readDouble(KEY_FUEL_ANCHOR_ODOMETER_KM)
            fuelAnchorLiters = preferences.getFloat(KEY_FUEL_ANCHOR_LITERS, -1f)
                .takeIf { it >= 0f && fuelAnchorOdometerKm != null }
            calibrationCurve = FuelCalibrationCurve.decode(
                preferences.getString(KEY_CALIBRATION_POINTS, null),
                FUEL_TANK_CAPACITY_LITERS,
            )
            previousSessionSenderLevel = preferences.getInt(KEY_LAST_HS_SENDER_LEVEL, -1)
                .takeIf { it in 0..0xff }
            lastRefuelLiters = preferences.getFloat(KEY_LAST_REFUEL_LITERS, -1f).takeIf { it > 0f }
            lastRefuelWasFull = preferences.getBoolean(KEY_LAST_REFUEL_WAS_FULL, false)
            distanceAtLastSaveKm = learnedDistanceKm + bucketDistanceKm
            ledger.state = readLedger(preferences)
            learningOdometerKm = preferences.readDouble(KEY_LEARNING_ODOMETER_KM)
            learningCounts = preferences.getLong(KEY_LEARNING_COUNTS, 0L).takeIf { preferences.contains(KEY_LEARNING_COUNTS) }
            curveLearner.restore(preferences.getString(KEY_CURVE_SAMPLES, null))
        }
        publish(lastFuelLiters, if (lastFuelLiters == null) UiText.of(R.string.fuelsrc_unconfirmed) else UiText.of(R.string.fuelsrc_saved))
    }

    /**
     * Hasta la 0.5.19 el depósito se daba por 42 L. Los litros guardados con esa capacidad no valen;
     * el ancla del último lleno sirve de partida para medir el consumo del siguiente.
     */
    private fun migrateTankCapacity(preferences: android.content.SharedPreferences) {
        val savedCapacity = preferences.getFloat(KEY_TANK_CAPACITY, LEGACY_TANK_CAPACITY_LITERS)
        if (savedCapacity == FUEL_TANK_CAPACITY_LITERS) return
        val editor = preferences.edit().putFloat(KEY_TANK_CAPACITY, FUEL_TANK_CAPACITY_LITERS)
        preferences.getString(KEY_CALIBRATION_POINTS, null)?.let {
            val curve = FuelCalibrationCurve.migrate(it, savedCapacity, FUEL_TANK_CAPACITY_LITERS)
            editor.putString(KEY_CALIBRATION_POINTS, curve.encode())
        }
        val anchorOdometerKm = preferences.readDouble(KEY_FUEL_ANCHOR_ODOMETER_KM)
        if (anchorOdometerKm != null && preferences.getBoolean(KEY_LAST_REFUEL_WAS_FULL, false)) {
            editor.putDouble(KEY_LAST_FULL_ODOMETER_KM, anchorOdometerKm)
            editor.putFloat(KEY_FUEL_ANCHOR_LITERS, FUEL_TANK_CAPACITY_LITERS)
        } else {
            editor.remove(KEY_FUEL_ANCHOR_LITERS).putDouble(KEY_FUEL_ANCHOR_ODOMETER_KM, null)
        }
        editor.remove(KEY_LAST_FUEL_LITERS).commit()
    }

    /** Prices kilometres nobody listened to, so it must not follow the last few minutes. */
    private fun tankConsumption(): Float = tank.litersPer100Km ?: averageLitersPer100Km

    private fun effectiveConsumption(): Float =
        blendedConsumption(tank.litersPer100Km, averageLitersPer100Km, averageWeightKm)

    /** Without a saved account, the last full tank opens it: the kilometres since are charged on average. */
    private fun readLedger(preferences: android.content.SharedPreferences): InjectedFuelState {
        if (!preferences.contains(KEY_LEDGER_SCALE)) {
            val fullOdometerKm = tank.lastFullOdometerKm?.takeIf { lastRefuelWasFull } ?: return InjectedFuelState()
            return InjectedFuelState(
                baseLiters = FUEL_TANK_CAPACITY_LITERS,
                sinceFull = true,
                lastOdometerKm = fullOdometerKm,
            )
        }
        return InjectedFuelState(
            mlPerCount = preferences.getFloat(KEY_LEDGER_SCALE, INITIAL_ML_PER_COUNT),
            baseLiters = preferences.getFloat(KEY_LEDGER_BASE_LITERS, -1f).takeIf { it >= 0f },
            baseCounts = preferences.getLong(KEY_LEDGER_BASE_COUNTS, 0L),
            baseUncoveredKm = preferences.readDouble(KEY_LEDGER_BASE_UNCOVERED_KM) ?: 0.0,
            counts = preferences.getLong(KEY_LEDGER_COUNTS, 0L),
            uncoveredKm = preferences.readDouble(KEY_LEDGER_UNCOVERED_KM) ?: 0.0,
            sinceFull = preferences.getBoolean(KEY_LEDGER_SINCE_FULL, false),
            lastCounter = preferences.getInt(KEY_LEDGER_LAST_COUNTER, -1).takeIf { it >= 0 },
            lastOdometerKm = preferences.readDouble(KEY_LEDGER_LAST_ODOMETER_KM),
            closedCounts = preferences.getLong(KEY_LEDGER_CLOSED_COUNTS, 0L),
            closedUncoveredKm = preferences.readDouble(KEY_LEDGER_CLOSED_UNCOVERED_KM) ?: 0.0,
            closedMlPerCount = preferences.getFloat(KEY_LEDGER_CLOSED_SCALE, INITIAL_ML_PER_COUNT),
        )
    }

    private fun persistLedger() {
        val saved = ledger.state
        lastLedgerSaveElapsedMs = SystemClock.elapsedRealtime()
        preferences()?.edit()
            ?.putFloat(KEY_LEDGER_SCALE, saved.mlPerCount)
            ?.putFloat(KEY_LEDGER_BASE_LITERS, saved.baseLiters ?: -1f)
            ?.putLong(KEY_LEDGER_BASE_COUNTS, saved.baseCounts)
            ?.putDouble(KEY_LEDGER_BASE_UNCOVERED_KM, saved.baseUncoveredKm)
            ?.putLong(KEY_LEDGER_COUNTS, saved.counts)
            ?.putDouble(KEY_LEDGER_UNCOVERED_KM, saved.uncoveredKm)
            ?.putBoolean(KEY_LEDGER_SINCE_FULL, saved.sinceFull)
            ?.putInt(KEY_LEDGER_LAST_COUNTER, saved.lastCounter ?: -1)
            ?.putDouble(KEY_LEDGER_LAST_ODOMETER_KM, saved.lastOdometerKm)
            ?.putLong(KEY_LEDGER_CLOSED_COUNTS, saved.closedCounts)
            ?.putDouble(KEY_LEDGER_CLOSED_UNCOVERED_KM, saved.closedUncoveredKm)
            ?.putFloat(KEY_LEDGER_CLOSED_SCALE, saved.closedMlPerCount)
            ?.putDouble(KEY_LEARNING_ODOMETER_KM, learningOdometerKm)
            ?.apply { learningCounts?.let { putLong(KEY_LEARNING_COUNTS, it) } ?: remove(KEY_LEARNING_COUNTS) }
            ?.putFloat(KEY_BUCKET_DISTANCE, bucketDistanceKm)
            ?.putFloat(KEY_BUCKET_FUEL, bucketFuelLiters)
            ?.apply()
    }

    private fun counterActive(now: Long): Boolean = ledger.state.baseLiters != null &&
        lastCounterElapsedMs?.let { now - it <= COUNTER_TIMEOUT_MS } == true

    @Synchronized
    fun updateInjectedFuelCounter(counter: Int, injectionCut: Boolean, totalLiters: Double) {
        val now = SystemClock.elapsedRealtime()
        lastCounterElapsedMs = now
        injectedTotalLiters = totalLiters
        val before = ledger.state
        val odometerKm = VehicleMileageTracker.state.value.vehicleOdometerKm
        if (!ledger.accept(counter, injectionCut, odometerKm, tankConsumption(), now)) return
        val after = ledger.state
        learnFromCounter(odometerKm, missedKilometres = after.uncoveredKm != before.uncoveredKm)
        if (after.uncoveredKm != before.uncoveredKm || before.lastCounter?.let { counter < it } != false) {
            TelemetryLog.event(
                "FUEL",
                "counter ${before.lastCounter}->$counter counts=${after.counts} " +
                    "uncoveredKm=${after.uncoveredKm} left=${ledger.litersLeft(tankConsumption())}",
            )
        }
        if (now - lastLedgerSaveElapsedMs < LEDGER_SAVE_INTERVAL_MS) return
        persistLedger()
        if (listOfNotNull(lastCanFuelElapsedMs, lastObdFuelElapsedMs).any { now - it <= TRUSTED_FUEL_PRIORITY_MS }) return
        ledger.litersLeft(tankConsumption())?.let { updateFuelLiters(it, COUNTER_FUEL_SOURCE) }
    }

    private fun counterFresh(now: Long): Boolean =
        lastCounterElapsedMs?.let { now - it <= COUNTER_GAP_MS } == true

    /**
     * The odometer advances in whole kilometres: fuel is assigned when it does, and a kilometre left
     * halfway goes on in the next trip. Otherwise short trips would look cheaper than they are.
     */
    private fun learnFromCounter(odometerKm: Double?, missedKilometres: Boolean) {
        if (odometerKm == null || odometerKm == learningOdometerKm) return
        val previousKm = learningOdometerKm
        val previousCounts = learningCounts
        learningOdometerKm = odometerKm
        // The first kilometre seen has already begun: it only marks where the next one starts.
        learningCounts = if (previousKm == null || missedKilometres) null else ledger.state.counts
        if (previousKm == null || previousCounts == null || missedKilometres) return
        val distanceKm = (odometerKm - previousKm).toFloat()
        if (distanceKm !in 0f..MAX_ODOMETER_STEP_KM) return
        learnConsumption(distanceKm, (ledger.state.counts - previousCounts) * ledger.state.mlPerCount / 1_000f)
    }

    @Synchronized
    fun onTripStarted() {
        tripStartTotalLiters = injectedTotalLiters
        publish(lastFuelLiters, mutableState.value.fuelSource)
    }

    /** Opens the account with the first sender level and corrects it after a lasting disagreement. */
    private fun reconcileLedger(senderLiters: Float, senderLevel: Int, now: Long) {
        val left = ledger.litersLeft(tankConsumption())
        if (left != null) {
            // Past its last known level the curve is flat: it cannot prove that there is more fuel.
            val mayRaise = pendingPreRefuelSenderLevel == null && !ignitionOffRefuelDetector.comparing &&
                senderLevel < calibrationCurve.points.last().senderLevel
            if (!senderDisagreement.accept(senderLiters, left, mayRaise, now)) return
        } else if (ledger.state.lastCounter == null &&
            lastCounterElapsedMs?.let { now - it <= COUNTER_TIMEOUT_MS } == true
        ) {
            // The first counter reading includes fuel already missing from this level.
            return
        }
        TelemetryLog.event("FUEL", "level from sender=$senderLevel liters=$left->$senderLiters")
        ledger.rebase(senderLiters)
        persistLedger()
    }

    @Synchronized
    fun updateCanFuelLiters(liters: Float) {
        if (liters !in MIN_VALID_FUEL_LITERS..MAX_TANK_READING_LITERS) return
        lastCanFuelElapsedMs = SystemClock.elapsedRealtime()
        updateFuelLiters(liters, UiText.Raw("CAN Box"), refreshAnchor = true)
    }

    @Synchronized
    fun updateObdFuelPercent(percent: Int) {
        if (percent !in 0..100) return
        val canAge = lastCanFuelElapsedMs?.let { SystemClock.elapsedRealtime() - it }
        if (canAge != null && canAge <= CAN_FUEL_PRIORITY_MS) return
        lastObdFuelElapsedMs = SystemClock.elapsedRealtime()
        updateFuelLiters(percent * FUEL_TANK_CAPACITY_LITERS / 100f, UiText.Raw("OBD2 PID 2F"), refreshAnchor = true)
    }

    /** Updates the sender mirrored in HS-CAN 0x381 byte 5 and SW-CAN 0x375 byte 1. */
    @Synchronized
    fun updateHsFuelRawByte(rawByte: Int) {
        if (rawByte !in MIN_VALID_HS_RAW..MAX_VALID_HS_RAW) return
        val frameElapsedMs = SystemClock.elapsedRealtime()
        if (lastHsFuelElapsedMs?.let { frameElapsedMs - it < IGNITION_OFF_GAP_MS } != true) {
            hsFuelFilter.reset()
            ignitionOffRefuelDetector.onStreamResumed(previousSessionSenderLevel, frameElapsedMs)
        }
        lastHsFuelElapsedMs = frameElapsedMs
        val reading = hsFuelFilter.accept(rawByte) ?: return
        val previousSenderLevel = hsFuelSenderLevel
        val senderBeforeRefuel = when {
            previousSenderLevel != null && previousSenderLevel - reading.senderLevel >= REFUEL_SENDER_JUMP ->
                previousSenderLevel
            // A persisted sender may have been saved in a bend or on a slope. It is not
            // evidence of a fill across process restarts.
            else -> null
        }
        hsFuelRawByte = reading.rawByte
        hsFuelSenderLevel = reading.senderLevel

        val now = SystemClock.elapsedRealtime()
        hsLowFuel = reserveConfirmation.accept(reading.senderLevel, now)
        val trustedFuelIsFresh = listOfNotNull(lastCanFuelElapsedMs, lastObdFuelElapsedMs)
            .any { now - it <= TRUSTED_FUEL_PRIORITY_MS }
        val estimatedLiters = calibrationCurve.estimate(reading.senderLevel)
        val distanceEstimate = estimateFuelFromDistance(
            anchorLiters = fuelAnchorLiters,
            anchorOdometerKm = fuelAnchorOdometerKm,
            currentOdometerKm = VehicleMileageTracker.state.value.vehicleOdometerKm,
            averageLitersPer100Km = tankConsumption(),
        )
        val ignitionOffPreRefuelSender = ignitionOffRefuelDetector.accept(reading.senderLevel, now)
        val stationaryPreRefuelSender = sustainedRefuelDetector.accept(
            possibleBefore = senderBeforeRefuel,
            current = reading.senderLevel,
            vehicleMoving = !isFuelVehicleStationary(
                if (lastCanSpeedElapsedMs?.let { now - it <= 3_000 } == true) lastCanSpeedKmh else lastVehicleSpeedKmh,
                (lastCanSpeedElapsedMs?.takeIf { now - it <= 3_000 } ?: lastSpeedElapsedMs)?.let { now - it },
            ),
            nowElapsedMs = now,
        )
        val confirmedPreRefuelSender = ignitionOffPreRefuelSender ?: stationaryPreRefuelSender
        val detectedRefuelLiters = confirmedPreRefuelSender
            ?.let(calibrationCurve::estimate)
            ?.let { before -> estimatedLiters?.minus(before) }
            ?.takeIf { it >= REFUEL_INCREASE_LITERS }
        if (detectedRefuelLiters != null) {
            pendingPreRefuelSenderLevel = confirmedPreRefuelSender
            preferences()?.edit()?.putInt(KEY_PENDING_PRE_REFUEL_SENDER, confirmedPreRefuelSender)?.apply()
            TelemetryLog.event(
                "FUEL",
                "refuel detected ignitionOff=${ignitionOffPreRefuelSender != null} " +
                    "sender=$confirmedPreRefuelSender->${reading.senderLevel} liters=$detectedRefuelLiters",
            )
            FuelTrackingRepository.onRefuelDetected(detectedRefuelLiters)
            // Only the user's confirmation may reset consumption and trip history.
            previousSessionSenderLevel = reading.senderLevel
        }
        if (!ignitionOffRefuelDetector.comparing &&
            (lastSenderPersistElapsedMs == 0L || now - lastSenderPersistElapsedMs >= SENDER_SAVE_INTERVAL_MS)
        ) {
            preferences()?.edit()?.putInt(KEY_LAST_HS_SENDER_LEVEL, reading.senderLevel)?.apply()
            lastSenderPersistElapsedMs = now
            if (confirmedPreRefuelSender == null) previousSessionSenderLevel = reading.senderLevel
        }
        if (!trustedFuelIsFresh && estimatedLiters != null) {
            val implausibleDrop = distanceEstimate != null && isSenderImplausiblyLow(
                senderLiters = estimatedLiters,
                anchorLiters = fuelAnchorLiters,
                anchorOdometerKm = fuelAnchorOdometerKm,
                currentOdometerKm = VehicleMileageTracker.state.value.vehicleOdometerKm,
            )
            senderFaultSuspected = implausibleDrop
            if (!implausibleDrop) reconcileLedger(estimatedLiters, reading.senderLevel, now)
            if (!implausibleDrop && counterActive(now) && ledger.state.sinceFull && tank.partialLiters == 0f &&
                curveLearner.sample(reading.senderLevel, ledger.burntLiters(tankConsumption()), now)
            ) {
                preferences()?.edit()?.putString(KEY_CURVE_SAMPLES, curveLearner.encode())?.apply()
            }
            if (counterActive(now)) {
                ledger.litersLeft(tankConsumption())
                    ?.let { updateFuelLiters(it, COUNTER_FUEL_SOURCE) }
            } else if (implausibleDrop) {
                updateFuelLiters(requireNotNull(distanceEstimate), DISTANCE_FUEL_SOURCE, refreshAnchor = false)
            } else {
                // Keep a long-lived distance anchor. Re-anchoring every sender frame would let a
                // slowly failing sender drag the estimate down while still appearing plausible.
                updateFuelLiters(
                    estimatedLiters,
                    UiText.of(R.string.fuelsrc_hs, VehicleCanProfiles.active.sourceLabel(CanSignals.FUEL_SENDER_RAW)),
                    refreshAnchor = fuelAnchorOdometerKm == null,
                )
            }
        } else {
            publish(lastFuelLiters, mutableState.value.fuelSource)
        }
    }

    @Synchronized
    fun resetHsFuelSamples() {
        hsFuelFilter.reset()
        sustainedRefuelDetector.reset()
        reserveConfirmation.reset()
        lastCanSpeedElapsedMs = null
        hsLowFuel = null
    }

    @Synchronized
    fun updateCanSpeed(speedKmh: Int) {
        lastCanSpeedKmh = speedKmh
        lastCanSpeedElapsedMs = SystemClock.elapsedRealtime()
        if (speedKmh > REFUEL_MAX_STATIONARY_SPEED_KMH) sustainedRefuelDetector.reset()
    }

    /** Records a user-observed fill and refreshes the full sender reference when appropriate. */
    @Synchronized
    fun recordRefuel(liters: Float, filledToFull: Boolean, kmSinceFull: Double? = null): Boolean {
        if (liters !in MIN_REFUEL_LITERS..MAX_REFUEL_LITERS) return false
        val postRefuelSender = hsFuelSenderLevel
        val preRefuelSender = pendingPreRefuelSenderLevel ?: previousSessionSenderLevel
        val estimatedPreRefuelLiters = preRefuelSender?.let(calibrationCurve::estimate)
        if (filledToFull) {
            // Before the points of this fill, which are exact and must prevail.
            if (ledger.state.sinceFull && ledger.mostlyHeard(tankConsumption())) {
                val learnt = curveLearner.teach(calibrationCurve, ledger.burntLiters(tankConsumption()), tank.partialLiters + liters)
                if (learnt > 0) TelemetryLog.event("FUEL", "sender curve learnt=$learnt ${calibrationCurve.encode()}")
            }
            curveLearner.reset()
            preRefuelSender
                ?.takeIf { postRefuelSender == null || it - postRefuelSender >= REFUEL_SENDER_JUMP }
                ?.let {
                    calibrationCurve.add(
                        it,
                        (FUEL_TANK_CAPACITY_LITERS - liters).coerceAtLeast(0f),
                        FUEL_TANK_CAPACITY_LITERS,
                    )
                }
            postRefuelSender?.let {
                calibrationCurve.add(it, FUEL_TANK_CAPACITY_LITERS, FUEL_TANK_CAPACITY_LITERS)
            }
        } else if (postRefuelSender != null) {
            val calibrationBeforeLiters = preRefuelSender
                ?.takeIf { it - postRefuelSender >= REFUEL_SENDER_JUMP }
                ?.let(calibrationCurve::estimate)
            calibrationBeforeLiters?.let {
                calibrationCurve.add(
                    postRefuelSender,
                    (it + liters).coerceAtMost(FUEL_TANK_CAPACITY_LITERS),
                    FUEL_TANK_CAPACITY_LITERS,
                )
            }
        }
        pendingPreRefuelSenderLevel = null
        lastPreRefuelSenderLevel = preRefuelSender
            ?.takeIf { postRefuelSender != null && it - postRefuelSender >= REFUEL_SENDER_JUMP }
        previousSessionSenderLevel = postRefuelSender
        ignitionOffRefuelDetector.onStreamResumed(null, SystemClock.elapsedRealtime())
        tank = tank.afterRefuel(
            liters,
            filledToFull,
            VehicleMileageTracker.state.value.vehicleOdometerKm,
            kmSinceFull,
        )
        if (filledToFull) {
            learningCounts = learningCounts?.minus(ledger.state.counts)
            ledger.onFullTank(tank.tankLiters, tankConsumption(), VehicleMileageTracker.state.value.vehicleOdometerKm)
        } else {
            ledger.litersLeft(tankConsumption())?.let { ledger.rebase(it + liters) }
        }
        lastRefuelLiters = liters
        lastRefuelWasFull = filledToFull
        hsLowFuel = if (filledToFull) false else hsLowFuel
        resetLearningAfterRefuel()
        VehicleMileageTracker.resetSinceRefuel()
        val updatedLiters = if (filledToFull) {
            FUEL_TANK_CAPACITY_LITERS
        } else if (counterActive(SystemClock.elapsedRealtime())) {
            ledger.litersLeft(tankConsumption()) ?: FUEL_TANK_CAPACITY_LITERS
        } else {
            ((estimatedPreRefuelLiters ?: lastFuelLiters ?: 0f) + liters)
                .coerceAtMost(FUEL_TANK_CAPACITY_LITERS)
        }
        preferences()?.edit()
            ?.putString(KEY_CALIBRATION_POINTS, calibrationCurve.encode())
            ?.putString(KEY_CURVE_SAMPLES, curveLearner.encode())
            ?.putInt(KEY_LAST_HS_SENDER_LEVEL, postRefuelSender ?: -1)
            ?.putFloat(KEY_LAST_REFUEL_LITERS, liters)
            ?.putBoolean(KEY_LAST_REFUEL_WAS_FULL, filledToFull)
            ?.putInt(KEY_LAST_PRE_REFUEL_SENDER, lastPreRefuelSenderLevel ?: -1)
            ?.remove(KEY_PENDING_PRE_REFUEL_SENDER)
            ?.apply()
        persistTank()
        persistLedger()
        logRefuel("recorded", liters, filledToFull)
        senderFaultSuspected = false
        updateFuelLiters(updatedLiters, USER_REFUEL_SOURCE, refreshAnchor = true)
        return true
    }

    @Synchronized
    fun discardPendingRefuel() {
        pendingPreRefuelSenderLevel = null
        preferences()?.edit()?.remove(KEY_PENDING_PRE_REFUEL_SENDER)?.apply()
    }

    /** Fixes the litres of the last recorded fill without restarting any counter. */
    @Synchronized
    fun correctLastRefuel(oldLiters: Float, liters: Float, full: Boolean, kmSinceFull: Double?): Boolean {
        if (liters !in MIN_REFUEL_LITERS..MAX_REFUEL_LITERS) return false
        tank = tank.afterCorrection(oldLiters, liters, full, kmSinceFull)
        if (full) {
            lastPreRefuelSenderLevel?.let {
                calibrationCurve.add(
                    it,
                    (FUEL_TANK_CAPACITY_LITERS - liters).coerceAtLeast(0f),
                    FUEL_TANK_CAPACITY_LITERS,
                )
            }
            tank.tankLiters?.let { ledger.onFullTankCorrected(it, tankConsumption()) }
        } else {
            ledger.litersLeft(tankConsumption())?.let { ledger.rebase(it + liters - oldLiters) }
        }
        persistLedger()
        lastRefuelLiters = liters
        preferences()?.edit()
            ?.putString(KEY_CALIBRATION_POINTS, calibrationCurve.encode())
            ?.putFloat(KEY_LAST_REFUEL_LITERS, liters)
            ?.apply()
        persistTank()
        logRefuel("corrected", liters, full)
        if (counterActive(SystemClock.elapsedRealtime())) lastFuelLiters = ledger.litersLeft(tankConsumption())
        publish(lastFuelLiters, mutableState.value.fuelSource)
        return true
    }

    private fun logRefuel(action: String, liters: Float, full: Boolean) = TelemetryLog.event(
        "FUEL",
        "refuel $action liters=$liters full=$full sender=$lastPreRefuelSenderLevel->$hsFuelSenderLevel " +
            "tankKm=${tank.tankKm} tankConsumption=${tank.litersPer100Km} " +
            "counts=${ledger.state.closedCounts} uncoveredKm=${ledger.state.closedUncoveredKm} mlPerCount=${ledger.state.mlPerCount}",
    )

    /** [fuelRateLitersPerHour] also counts while idling: that fuel is part of the trip. */
    @Synchronized
    fun addConsumptionSample(speedKmh: Int?, fuelRateLitersPerHour: Float?) {
        val now = SystemClock.elapsedRealtime()
        lastVehicleSpeedKmh = speedKmh
        lastSpeedElapsedMs = now
        val previous = lastSampleElapsedMs
        lastSampleElapsedMs = now
        if (previous == null || speedKmh == null || fuelRateLitersPerHour == null) return
        val elapsedMs = now - previous
        if (elapsedMs !in 1..MAX_SAMPLE_GAP_MS ||
            fuelRateLitersPerHour !in 0f..MAX_PLAUSIBLE_FUEL_RATE
        ) {
            return
        }

        if (senderFaultSuspected && !counterActive(now)) {
            estimateFuelFromDistance(
                anchorLiters = fuelAnchorLiters,
                anchorOdometerKm = fuelAnchorOdometerKm,
                currentOdometerKm = VehicleMileageTracker.state.value.vehicleOdometerKm,
                averageLitersPer100Km = tankConsumption(),
            )?.let { estimated ->
                updateFuelLiters(estimated, DISTANCE_FUEL_SOURCE, refreshAnchor = false)
            }
        }

        // The injection counter measures what the air flow only estimates.
        if (counterFresh(now)) return
        learnConsumption(
            distanceKm = speedKmh * elapsedMs / 3_600_000f,
            liters = fuelRateLitersPerHour * elapsedMs / 3_600_000f,
        )
    }

    private fun learnConsumption(distanceKm: Float, liters: Float) {
        bucketDistanceKm += distanceKm
        bucketFuelLiters += liters
        if (bucketDistanceKm >= LEARNING_BLOCK_KM) {
            val blockAverage = bucketFuelLiters * 100f / bucketDistanceKm
            if (blockAverage in MIN_PLAUSIBLE_CONSUMPTION..MAX_PLAUSIBLE_CONSUMPTION) {
                averageLitersPer100Km =
                    (averageLitersPer100Km * averageWeightKm + blockAverage * bucketDistanceKm) /
                    (averageWeightKm + bucketDistanceKm)
                averageWeightKm = (averageWeightKm + bucketDistanceKm).coerceAtMost(MAX_AVERAGE_WEIGHT_KM)
                learnedDistanceKm += bucketDistanceKm
            }
            bucketDistanceKm = 0f
            bucketFuelLiters = 0f
            persist()
            distanceAtLastSaveKm = learnedDistanceKm
            publish(lastFuelLiters, mutableState.value.fuelSource)
        } else if (learnedDistanceKm + bucketDistanceKm - distanceAtLastSaveKm >= SAVE_INTERVAL_KM) {
            persist()
            distanceAtLastSaveKm = learnedDistanceKm + bucketDistanceKm
        }
    }

    @Synchronized
    private fun updateFuelLiters(liters: Float, source: UiText, refreshAnchor: Boolean = false) {
        // A change of source or a single OBD/CAN level jump cannot prove a refuel.
        lastFuelLiters = liters
        if (refreshAnchor) {
            val odometer = VehicleMileageTracker.state.value.vehicleOdometerKm
            fuelAnchorLiters = liters
            fuelAnchorOdometerKm = odometer
            preferences()?.edit()
                ?.putFloat(KEY_FUEL_ANCHOR_LITERS, liters)
                ?.putDouble(KEY_FUEL_ANCHOR_ODOMETER_KM, odometer)
                ?.apply()
        }
        if (lastPersistedFuelLiters?.let { abs(liters - it) >= FUEL_SAVE_DELTA_LITERS } != false) {
            preferences()?.edit()?.putFloat(KEY_LAST_FUEL_LITERS, liters)?.apply()
            lastPersistedFuelLiters = liters
        }
        publish(liters, source)
    }

    private fun resetLearningAfterRefuel() {
        learnedDistanceKm = 0f
        bucketDistanceKm = 0f
        bucketFuelLiters = 0f
        distanceAtLastSaveKm = 0f
        lowWarningIssued = false
        persist()
    }

    private fun publish(fuelLiters: Float?, source: UiText) {
        val rangeKm = fuelLiters
            ?.let { (it * 100f / effectiveConsumption()).roundToInt().coerceAtLeast(0) }
        // Reserve derived from the sender remains diagnostic: the sender can fail just like the
        // dashboard needle. Driver warnings follow the independently calculated range.
        val low = rangeKm?.let { it < LOW_RANGE_KM } == true
        val critical = rangeKm?.let { it < CRITICAL_RANGE_KM } == true

        if (!low && (rangeKm == null || rangeKm >= LOW_RANGE_REARM_KM)) lowWarningIssued = false
        mutableState.update {
            it.copy(
                rangeKm = rangeKm,
                fuelLiters = fuelLiters,
                fuelPercent = fuelLiters
                    ?.let { (it * 100f / FUEL_TANK_CAPACITY_LITERS).roundToInt().coerceIn(0, 100) },
                fuelSource = source,
                hsFuelRawByte = hsFuelRawByte,
                hsFuelSenderLevel = hsFuelSenderLevel,
                hsLowFuel = hsLowFuel,
                senderFaultSuspected = senderFaultSuspected,
                calibrationPointCount = calibrationCurve.points.size,
                lastRefuelLiters = lastRefuelLiters,
                lastRefuelWasFull = lastRefuelWasFull,
                averageLitersPer100Km = averageLitersPer100Km,
                learnedDistanceKm = learnedDistanceKm + bucketDistanceKm,
                tankLitersPer100Km = tank.litersPer100Km,
                tankKm = tank.tankKm,
                burntSinceFullLiters = ledger.takeIf { it.state.sinceFull && it.state.lastCounter != null }
                    ?.burntLiters(tankConsumption()),
                injectedMlPerCount = ledger.state.mlPerCount,
                tripLiters = (injectedTotalLiters - tripStartTotalLiters).toFloat().takeIf { lastCounterElapsedMs != null },
                lowRange = low,
                criticalRange = critical,
            )
        }
        if (low && !lowWarningIssued) showLowFuelPopup()
    }

    private fun showLowFuelPopup() {
        lowWarningIssued = true
        popupJob?.cancel()
        mutableState.update { it.copy(popupVisible = true) }
        popupJob = scope.launch {
            delay(LOW_FUEL_POPUP_DURATION_MS)
            mutableState.update { it.copy(popupVisible = false) }
        }
    }

    private fun persistTank() {
        preferences()?.edit()
            ?.putDouble(KEY_LAST_FULL_ODOMETER_KM, tank.lastFullOdometerKm)
            ?.putFloat(KEY_PARTIAL_LITERS, tank.partialLiters)
            ?.putFloat(KEY_TANK_LITERS, tank.tankLiters ?: -1f)
            ?.putDouble(KEY_TANK_KM, tank.tankKm)
            ?.putFloat(KEY_TANK_CONSUMPTION, tank.litersPer100Km ?: -1f)
            ?.apply()
    }

    private fun persist() {
        preferences()?.edit()
            ?.putFloat(KEY_AVERAGE_WEIGHT_KM, averageWeightKm)
            ?.putFloat(KEY_AVERAGE_CONSUMPTION, averageLitersPer100Km)
            ?.putFloat(KEY_LEARNED_DISTANCE, learnedDistanceKm)
            ?.putFloat(KEY_BUCKET_DISTANCE, bucketDistanceKm)
            ?.putFloat(KEY_BUCKET_FUEL, bucketFuelLiters)
            ?.apply()
    }

    private fun preferences() =
        context?.getSharedPreferences(PREFERENCES_FILE, Context.MODE_PRIVATE)

    private const val PREFERENCES_FILE = "fuel_range_preferences"
    private const val KEY_AVERAGE_CONSUMPTION = "average_consumption"
    private const val KEY_LEARNED_DISTANCE = "learned_distance"
    private const val KEY_BUCKET_DISTANCE = "bucket_distance"
    private const val KEY_BUCKET_FUEL = "bucket_fuel"
    private const val KEY_LAST_FUEL_LITERS = "last_fuel_liters"
    private const val KEY_FUEL_ANCHOR_LITERS = "fuel_anchor_liters"
    private const val KEY_FUEL_ANCHOR_ODOMETER_KM = "fuel_anchor_odometer_km"
    private const val KEY_CALIBRATION_POINTS = "hs_calibration_points"
    private const val KEY_LAST_HS_SENDER_LEVEL = "last_hs_sender_level"
    private const val KEY_LAST_REFUEL_LITERS = "last_refuel_liters"
    private const val KEY_LAST_REFUEL_WAS_FULL = "last_refuel_was_full"
    private const val KEY_TANK_CAPACITY = "tank_capacity_liters"
    private const val KEY_AVERAGE_WEIGHT_KM = "average_weight_km"
    private const val KEY_LAST_FULL_ODOMETER_KM = "last_full_odometer_km"
    private const val KEY_PARTIAL_LITERS = "partial_liters_since_full"
    private const val KEY_TANK_LITERS = "last_tank_liters"
    private const val KEY_TANK_KM = "last_tank_km"
    private const val KEY_TANK_CONSUMPTION = "last_tank_consumption"
    private const val KEY_PENDING_PRE_REFUEL_SENDER = "pending_pre_refuel_sender"
    private const val KEY_LAST_PRE_REFUEL_SENDER = "last_pre_refuel_sender"
    private const val KEY_LEDGER_SCALE = "ledger_ml_per_count"
    private const val KEY_LEDGER_BASE_LITERS = "ledger_base_liters"
    private const val KEY_LEDGER_BASE_COUNTS = "ledger_base_counts"
    private const val KEY_LEDGER_BASE_UNCOVERED_KM = "ledger_base_uncovered_km"
    private const val KEY_LEDGER_COUNTS = "ledger_counts"
    private const val KEY_LEDGER_UNCOVERED_KM = "ledger_uncovered_km"
    private const val KEY_LEDGER_SINCE_FULL = "ledger_since_full"
    private const val KEY_LEDGER_LAST_COUNTER = "ledger_last_counter"
    private const val KEY_LEDGER_LAST_ODOMETER_KM = "ledger_last_odometer_km"
    private const val KEY_LEDGER_CLOSED_COUNTS = "ledger_closed_counts"
    private const val KEY_LEDGER_CLOSED_UNCOVERED_KM = "ledger_closed_uncovered_km"
    private const val KEY_LEDGER_CLOSED_SCALE = "ledger_closed_ml_per_count"
    private const val KEY_LEARNING_ODOMETER_KM = "learning_odometer_km"
    private const val KEY_LEARNING_COUNTS = "learning_counts"
    private const val KEY_CURVE_SAMPLES = "sender_curve_samples"
    private const val COUNTER_GAP_MS = 5_000L
    private const val MAX_ODOMETER_STEP_KM = 2.5f
    private const val COUNTER_TIMEOUT_MS = 60_000L
    private const val LEDGER_SAVE_INTERVAL_MS = 10_000L
    private const val LEGACY_TANK_CAPACITY_LITERS = 42f
    /** Sin tramas del aforador durante este tiempo se supone que se quitó el contacto. */
    private const val IGNITION_OFF_GAP_MS = 30_000L
    /** Los últimos 100 km pesan en la media; antes mandaban los últimos 10-15. */
    private const val MAX_AVERAGE_WEIGHT_KM = 100f
    private const val MAX_PLAUSIBLE_FUEL_RATE = 60f
    private const val LEARNING_BLOCK_KM = 5f
    private const val SAVE_INTERVAL_KM = 1f
    private const val REFUEL_INCREASE_LITERS = 2f
    private const val MIN_VALID_FUEL_LITERS = 0.1f
    private const val MAX_TANK_READING_LITERS = 60f
    private const val FUEL_SAVE_DELTA_LITERS = 0.1f
    private const val CAN_FUEL_PRIORITY_MS = 10_000L
    private const val TRUSTED_FUEL_PRIORITY_MS = 10_000L
    private const val MIN_PLAUSIBLE_CONSUMPTION = 1f
    private const val MAX_PLAUSIBLE_CONSUMPTION = 40f
    private const val MAX_SAMPLE_GAP_MS = 10_000L
    private const val LOW_RANGE_KM = 50
    private const val LOW_RANGE_REARM_KM = 55
    private const val CRITICAL_RANGE_KM = 10
    private const val LOW_FUEL_POPUP_DURATION_MS = 6_000L
    private const val MIN_VALID_HS_RAW = 0x20
    private const val MAX_VALID_HS_RAW = 0xF0
    private const val MIN_REFUEL_LITERS = 0.1f
    private const val MAX_REFUEL_LITERS = 80f
    private const val REFUEL_SENDER_JUMP = 5
    private const val REFUEL_MAX_STATIONARY_SPEED_KMH = 3
    private const val SENDER_SAVE_INTERVAL_MS = 60_000L
    private val COUNTER_FUEL_SOURCE = UiText.of(R.string.fuelsrc_counter)
    private val DISTANCE_FUEL_SOURCE = UiText.of(R.string.fuelsrc_distance)
    private val USER_REFUEL_SOURCE = UiText.of(R.string.fuelsrc_refuel)

    private fun android.content.SharedPreferences.readDouble(key: String): Double? =
        if (contains(key)) Double.fromBits(getLong(key, 0L)).takeIf(Double::isFinite) else null

    private fun android.content.SharedPreferences.Editor.putDouble(key: String, value: Double?) =
        if (value == null) remove(key) else putLong(key, value.toBits())
}

internal fun estimateFuelFromDistance(
    anchorLiters: Float?,
    anchorOdometerKm: Double?,
    currentOdometerKm: Double?,
    averageLitersPer100Km: Float,
): Float? {
    if (anchorLiters == null || anchorLiters !in 0f..FUEL_TANK_CAPACITY_LITERS ||
        anchorOdometerKm == null || currentOdometerKm == null ||
        !anchorOdometerKm.isFinite() || !currentOdometerKm.isFinite() ||
        currentOdometerKm < anchorOdometerKm || averageLitersPer100Km <= 0f
    ) return null
    val consumed = ((currentOdometerKm - anchorOdometerKm) * averageLitersPer100Km / 100.0).toFloat()
    return (anchorLiters - consumed).coerceIn(0f, FUEL_TANK_CAPACITY_LITERS)
}

private const val SENDER_FAULT_MARGIN_LITERS = 8f
private const val MAX_REAL_CONSUMPTION_L_PER_100_KM = 15f

/**
 * La curva entre lleno y medio depósito aún se desvía varios litros: de ahí el margen.
 * El aforador solo se descarta si marca menos de lo que quedaría gastando
 * [MAX_REAL_CONSUMPTION_L_PER_100_KM] desde el ancla. No se compara con la media aprendida: es una
 * media móvil de los últimos kilómetros y, al bajar de 9,7 a 8,7 L/100 el 19/12, daba por averiado
 * un aforador que leía bien tras 180 km.
 */
internal fun isSenderImplausiblyLow(
    senderLiters: Float,
    anchorLiters: Float?,
    anchorOdometerKm: Double?,
    currentOdometerKm: Double?,
): Boolean {
    val lowestPlausible = estimateFuelFromDistance(
        anchorLiters, anchorOdometerKm, currentOdometerKm, MAX_REAL_CONSUMPTION_L_PER_100_KM,
    ) ?: return false
    return senderLiters < lowestPlausible - SENDER_FAULT_MARGIN_LITERS
}
