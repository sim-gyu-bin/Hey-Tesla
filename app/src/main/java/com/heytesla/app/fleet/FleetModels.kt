package com.heytesla.app.fleet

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

data class FleetVehicleSnapshot(
    val shiftState: String?,
    val speed: String?,
    val frontTrunkOpen: Boolean?,
    val locked: Boolean?,
    val onlineState: String?,
    val observedElapsedMs: Long,
)

data class FleetState(
    val configStatus: FleetConfigStatus = FleetConfigStatus.CHECKING,
    val authStatus: FleetAuthStatus = FleetAuthStatus.CHECKING,
    val virtualKeyReady: Boolean = false,
    val publicKeyFingerprint: String? = null,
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
)

sealed interface FleetCommandResult {
    data class Acknowledged(val totalMs: Long, val shiftState: String?) : FleetCommandResult
    data class TimeoutUnknown(val totalMs: Long) : FleetCommandResult
    data class Blocked(val reason: String) : FleetCommandResult
    data class Failed(val reason: String, val authInvalid: Boolean = false) : FleetCommandResult
}
