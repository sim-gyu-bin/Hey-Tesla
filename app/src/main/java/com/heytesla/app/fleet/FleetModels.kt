package com.heytesla.app.fleet

import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E as MessageFault

import com.boltfortesla.teslafleetsdk.TeslaFleetApi

/** 현재 지원 명령 1종("프렁크 열어줘"). 향후 트렁크/잠금/공조 등으로 확장 가능한 경계다. */
enum class VehicleCommandIntent {
    FRUNK_OPEN,
}

enum class FleetMetricStep {
    TOKEN_REFRESH,
    VEHICLE_DATA,
    WAKE_UP,
    SESSION_HANDSHAKE,
    SIGNED_COMMAND,
    FRUNK_TOTAL,
}

data class FleetMetric(
    val step: FleetMetricStep,
    val elapsedMs: Long,
)

/** 임의의 예외 메시지·응답 본문은 진단 화면과 보존 로그 양쪽에서 차단한다. */
private val queryHttpReason = Regex("(?:FLEET|AUTH|TOKEN)_HTTP_[1-5][0-9]{2}")

internal fun MessageFault.fleetReason() = "FLEET_FAULT_${name.removePrefix("MESSAGEFAULT_ERROR_")}"

// 임의의 접두사 일치 문자열이 아닌 SDK에서 정의한 사유만 로그에 허용한다.
private val fleetFaultReasons = MessageFault.values().mapTo(mutableSetOf()) { it.fleetReason() }

internal fun safeFleetReason(code: String?): String = when (code) {
    "BLE_SCAN_PERMISSION_REQUIRED", "BLE_CONNECT_PERMISSION_REQUIRED", "BLE_ADAPTER_OFF",
    "BLE_KEY_NOT_PAIRED", "BLE_SCAN_FAILED", "BLE_CONNECT_FAILED", "BLE_DISCOVERY_FAILED",
    "BLE_MTU_FAILED", "BLE_SUBSCRIBE_FAILED", "BLE_SESSION_FAILED", "COMMAND_CANCELED",
    "FLEET_CONFIG_REQUIRED", "FLEET_LOGIN_REQUIRED", "FLEET_QUERY_FAILED",
    "OAUTH_DENIED", "OAUTH_STATE_MISSING", "OAUTH_STATE_EXPIRED", "OAUTH_STATE_MISMATCH",
    "DRIVE_STATE_UNAVAILABLE", "GEAR_NOT_PARK", "VEHICLE_MOVING", "FRUNK_ALREADY_OPEN",
    "WAKE_COOLDOWN_ACTIVE", "UNSUPPORTED_COMMAND", "AUTH_RELOGIN_REQUIRED",
    "WAKE_UP_FAILED", "VEHICLE_WAKE_TIMEOUT",
    "FLEET_QUERY_NOT_READY", "NETWORK_OFFLINE", "NOT_SIGNED_IN", "TOKEN_STORE_UNREADABLE",
    "TOKEN_ACCESS_MISSING", "TOKEN_REFRESH_MISSING", "TOKEN_SAVE_FAILED", "TOKEN_NETWORK_ERROR",
    "VEHICLE_DATA_EMPTY", "VEHICLE_STATE_UNAVAILABLE", "VEHICLE_ASLEEP", "VIRTUAL_KEY_NOT_PAIRED", "COMMAND_TIMEOUT_UNKNOWN",
    "FLEET_NETWORK_ERROR", "FLEET_UNKNOWN_ERROR", "FLEET_COMMAND_FAILED",
    "FLEET_ACTION_FAILED", "FLEET_SECURITY_FAILED", "FLEET_INFOTAINMENT_FAILED" -> code
    else -> code?.takeIf { it in fleetFaultReasons || queryHttpReason.matches(it) } ?: "FLEET_QUERY_FAILED"
}

enum class FleetConfigStatus {
    CHECKING,
    UNCONFIGURED,
    READY,
    UNREADABLE,
    SAVING,
}

enum class FleetAuthStatus {
    CHECKING,
    SIGNED_OUT,
    SIGNED_IN,
    EXPIRED_NEEDS_LOGIN,
    UNREADABLE,
}

enum class FleetStage {
    IDLE,
    PREPARING,
    CHECKING_VEHICLE,
    WAKING_VEHICLE,
    SENDING_COMMAND,
    ACKNOWLEDGED,
    BLOCKED,
    FAILED,
    TIMEOUT_UNKNOWN,
}

/** SDK 응답은 보관하지 않는다. 속도는 수신 여부만, 문자열은 알려진 상태만 남긴다. */
class FleetVehicleSnapshot(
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
class FleetDiagnosticOutcome(reason: String?, val snapshot: FleetVehicleSnapshot? = null,
    val route: FrunkRoute? = null, val elapsedMs: Long? = null, val discovery: BleDiscovery? = null) {
    val reason = reason?.let(::safeFleetReason)
}

enum class FrunkRoute { BLE_ONESHOT, FLEET_FALLBACK, FLEET }
enum class BleDiscovery { CONNECTED_GATT, BLE_SCAN }

data class FleetState(
    val configStatus: FleetConfigStatus = FleetConfigStatus.CHECKING,
    val authStatus: FleetAuthStatus = FleetAuthStatus.CHECKING,
    val grantedScopes: List<String> = emptyList(),
    val virtualKeyReady: Boolean = false,
    val publicKeyFingerprint: String? = null,
    val usingImportedKey: Boolean = false,
    val signingKeyPending: Boolean = false,
    val signingKeyFailed: Boolean = false,
    val domain: String? = null,
    val region: TeslaFleetApi.Region = TeslaFleetApi.Region.NA_APAC,
    val stage: FleetStage = FleetStage.IDLE,
    val lastShiftState: String? = null,
    val lastFrontTrunkOpen: Boolean? = null,
    val frunkCommandSent: Boolean = false,
    val frunkCommandAcknowledged: Boolean = false,
    val lastLatencyMs: Long? = null,
    val reason: String? = null,
    val writeFailed: Boolean = false,
    val partnerRegistrationStatus: String? = null,
    val usage: FleetUsageSnapshot? = null,
    val bleKeyPresent: Boolean? = null,
    val lastRoute: FrunkRoute? = null,
) {
    internal fun beginApproach(explicitStart: Boolean = false) = copy(
        stage = FleetStage.IDLE,
        frunkCommandSent = false,
        frunkCommandAcknowledged = false,
        reason = if (explicitStart) null else reason,
    )
}

sealed class FleetCommandResult(reason: String?, snapshot: FleetVehicleSnapshot?) {
    val diagnostic = FleetDiagnosticOutcome(reason, snapshot)

    class Acknowledged(val totalMs: Long, snapshot: FleetVehicleSnapshot) :
        FleetCommandResult(null, snapshot)
    class TimeoutUnknown(val totalMs: Long, snapshot: FleetVehicleSnapshot) :
        FleetCommandResult("COMMAND_TIMEOUT_UNKNOWN", snapshot)
    class Blocked(reason: String, snapshot: FleetVehicleSnapshot? = null) :
        FleetCommandResult(reason, snapshot)
    class Failed(reason: String, val authInvalid: Boolean = false, snapshot: FleetVehicleSnapshot? = null) :
        FleetCommandResult(reason, snapshot)
}
