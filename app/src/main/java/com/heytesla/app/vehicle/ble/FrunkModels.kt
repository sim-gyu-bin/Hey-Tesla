package com.heytesla.app.vehicle.ble

/** 로그에 외부 메시지나 기기 식별자를 전달하지 않는다. */
internal fun safeFrunkReason(code: String?): String = when (code) {
    "BLE_SCAN_PERMISSION_REQUIRED", "BLE_CONNECT_PERMISSION_REQUIRED", "BLE_ADAPTER_OFF",
    "BLE_KEY_NOT_PAIRED", "BLE_SCAN_FAILED", "BLE_CONNECT_FAILED", "BLE_DISCOVERY_FAILED",
    "BLE_MTU_FAILED", "BLE_SUBSCRIBE_FAILED", "BLE_SESSION_FAILED", "COMMAND_CANCELED",
    "DRIVE_STATE_UNAVAILABLE", "GEAR_NOT_PARK", "VEHICLE_MOVING", "FRUNK_ALREADY_OPEN",
    "VEHICLE_STATE_UNAVAILABLE", "COMMAND_TIMEOUT_UNKNOWN" -> code
    else -> "BLE_COMMAND_FAILED"
}

enum class FrunkStage {
    IDLE,
    PREPARING,
    CHECKING_VEHICLE,
    SENDING_COMMAND,
    ACKNOWLEDGED,
    BLOCKED,
    FAILED,
    TIMEOUT_UNKNOWN,
}

/** 차량 응답은 보관하지 않는다. 속도는 수신 여부만, 문자열은 알려진 상태만 남긴다. */
class VehicleStatusSnapshot(
    val driveStatePresent: Boolean,
    shiftState: String?,
    val speedPresent: Boolean,
    val frontTrunkOpen: Boolean?,
    val locked: Boolean?,
    onlineState: String?,
    val observedElapsedMs: Long,
    val moving: Boolean = false,
) {
    val shiftState = when (val gear = shiftState?.trim()?.uppercase()) {
        null -> null
        "P", "R", "N", "D" -> gear
        else -> "UNKNOWN"
    }
    val onlineState = when (val state = onlineState?.lowercase()) {
        null -> null
        "online", "offline", "asleep" -> state
        else -> "unknown"
    }
}

/** 해당 요청에서 직접 관측한 상태만 연결한다. 조회 전 실패는 snapshot이 없다. */
class FrunkDiagnosticOutcome(reason: String?, val snapshot: VehicleStatusSnapshot? = null,
    val route: FrunkRoute? = null, val elapsedMs: Long? = null, val discovery: BleDiscovery? = null) {
    val reason = reason?.let(::safeFrunkReason)
}

enum class FrunkRoute { BLE_ONESHOT }
enum class BleDiscovery { CONNECTED_GATT, BLE_SCAN }

data class FrunkState(
    val bleKeyChecked: Boolean = false,
    val lastDiscovery: BleDiscovery? = null,
    val stage: FrunkStage = FrunkStage.IDLE,
    val lastShiftState: String? = null,
    val frunkCommandSent: Boolean = false,
    val frunkCommandAcknowledged: Boolean = false,
    val lastLatencyMs: Long? = null,
    val reason: String? = null,
    val bleKeyPresent: Boolean? = null,
    val lastRoute: FrunkRoute? = null,
) {
    internal fun beginApproach(explicitStart: Boolean = false) = copy(
        stage = FrunkStage.IDLE,
        frunkCommandSent = false,
        frunkCommandAcknowledged = false,
        reason = if (explicitStart) null else reason,
    )
}

sealed class FrunkCommandResult(reason: String?, snapshot: VehicleStatusSnapshot?) {
    val diagnostic = FrunkDiagnosticOutcome(reason, snapshot)

    class Acknowledged(val totalMs: Long, snapshot: VehicleStatusSnapshot) :
        FrunkCommandResult(null, snapshot)
    class TimeoutUnknown(val totalMs: Long, snapshot: VehicleStatusSnapshot) :
        FrunkCommandResult("COMMAND_TIMEOUT_UNKNOWN", snapshot)
    class Blocked(reason: String, snapshot: VehicleStatusSnapshot? = null) :
        FrunkCommandResult(reason, snapshot)
    class Failed(reason: String, snapshot: VehicleStatusSnapshot? = null) :
        FrunkCommandResult(reason, snapshot)
}
