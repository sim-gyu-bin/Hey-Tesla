package com.heytesla.app.vehicle.ble

import android.content.Context
import com.heytesla.app.fleet.BleDiscovery
import com.heytesla.app.fleet.FleetCommandResult
import com.heytesla.app.fleet.FleetFrunkController
import com.heytesla.app.fleet.FleetVehicleSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** 명령 조각을 SDK에 넘기기 직전부터 이 접근의 다른 경로를 봉인한다. */
internal class BleAttempt(private val now: () -> Long, private val current: () -> Boolean) {
    private val started = now()
    var stage = "BLE_CONNECT_FAILED"
    var discovery: BleDiscovery? = null
    var snapshot: FleetVehicleSnapshot? = null
        private set
    var dispatched = false
        private set
    private var sendUntil = 0L

    fun requireCurrent() = check(current() && now() - started in 0 until 40_000L)

    fun beforeWrite(actuator: Boolean) {
        requireCurrent()
        if (actuator) {
            check(snapshot != null && now() < sendUntil)
            dispatched = true
        }
    }

    suspend fun authorize(body: Body, drive: suspend () -> FleetVehicleSnapshot?,
        open: suspend (Long) -> Unit): FleetCommandResult {
        requireCurrent()
        when (body.front) {
            0 -> Unit
            1, 2, 5 -> return FleetCommandResult.Blocked("FRUNK_ALREADY_OPEN")
            else -> return FleetCommandResult.Blocked("VEHICLE_STATE_UNAVAILABLE")
        }
        stage = "DRIVE_STATE_UNAVAILABLE"
        val state = when (body.sleep) {
            // 인증된 ASLEEP + CLOSED만 VCSEC 단독으로 처리한다. 기어·속도는 관측하지 않았다.
            2 -> FleetVehicleSnapshot(
                driveStatePresent = false, shiftState = null, speedPresent = false,
                frontTrunkOpen = false, locked = null, onlineState = "asleep",
                observedElapsedMs = body.receivedAt,
            )
            1 -> {
                val observed = drive() ?: return FleetCommandResult.Blocked(stage)
                if (observed.frontTrunkOpen == true) return FleetCommandResult.Blocked("FRUNK_ALREADY_OPEN", observed)
                if (!observed.driveStatePresent || observed.shiftState == null || observed.shiftState == "UNKNOWN")
                    return FleetCommandResult.Blocked(stage, observed)
                if (observed.shiftState != "P" || observed.moving)
                    return FleetCommandResult.Blocked("GEAR_NOT_PARK", observed)
                observed
            }
            else -> return FleetCommandResult.Blocked(stage)
        }
        val at = now()
        sendUntil = minOf(started + 40_000L, body.receivedAt + 5_000L, state.observedElapsedMs + 5_000L)
        if (at < body.receivedAt || at < state.observedElapsedMs || sendUntil - at < 1_000L)
            return FleetCommandResult.Blocked(stage, state)
        snapshot = state
        requireCurrent()
        open(sendUntil)
        check(dispatched)
        return FleetCommandResult.Acknowledged(now() - started, state)
    }

    suspend fun execute(operation: suspend (BleAttempt) -> FleetCommandResult,
        fallback: suspend (String) -> FleetCommandResult): FleetCommandResult {
        try {
            return withTimeout(25_000) { operation(this@BleAttempt) }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (dispatched) return FleetCommandResult.TimeoutUnknown(now() - started, checkNotNull(snapshot))
            if (!current() || now() - started !in 0 until 40_000L) return FleetCommandResult.Blocked("COMMAND_CANCELED")
            if (stage == "DRIVE_STATE_UNAVAILABLE") return FleetCommandResult.Blocked(stage)
            return fallback(stage)
        }
    }
}

internal suspend fun oneShotFrunk(context: Context, vin: String, now: () -> Long, attempt: BleAttempt,
    fleetRead: (suspend () -> FleetVehicleSnapshot?)?): FleetCommandResult = withContext(Dispatchers.IO) {
    AndroidBleLink.connect(context, vin, TeslaBleKeyStore(), attempt) { link, key ->
        attempt.stage = "BLE_SESSION_FAILED"
        TeslaBleKeySession(link, key, vin, now).use { session ->
            attempt.authorize(session.status(), {
                if (fleetRead != null && FleetFrunkController.isNetworkValidated(context)) {
                    fleetRead()
                } else session.drive()
            }, session::open)
        }
    }
}
