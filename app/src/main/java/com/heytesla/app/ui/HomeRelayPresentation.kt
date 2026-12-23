package com.heytesla.app.ui

import com.heytesla.app.DiagnosticState
import com.heytesla.app.vehicle.connection.TeslaConnectionStage
import com.heytesla.app.vehicle.protocol.TeslaGear

internal enum class RelaySignal {
    OFF, RADAR, BRIDGE, VOICE_PREPARING, LISTENING, RECOGNIZING,
    FRUNK_SENT, FRUNK_ACK, FRUNK_OPEN_REPORT, WARNING, ERROR,
}

internal enum class RelayNode(val label: String) {
    IDLE("비활성"), ACTIVE("진행 중"), OBSERVED("확인됨"), BLOCKED("차단 또는 오류"),
}

internal data class HomeRelayPresentation(
    val signal: RelaySignal = RelaySignal.OFF,
    val detection: RelayNode = RelayNode.IDLE,
    val connection: RelayNode = RelayNode.IDLE,
    val voice: RelayNode = RelayNode.IDLE,
    val frunk: RelayNode = RelayNode.IDLE,
    val frunkResult: ProductFrunkResult = ProductFrunkResult.NONE,
)

/** Display only: no stage is carried forward or derived from saved transcript/gear history. */
internal fun homeRelayPresentation(
    state: DiagnosticState,
    service: VehicleServicePresentation = vehicleServicePresentation(state),
): HomeRelayPresentation {
    val status = service.kind
    val connectionStage = state.vehicleConnection.stage
    if (status == VehicleServiceStatus.RESTART_REQUIRED) {
        return HomeRelayPresentation(RelaySignal.ERROR, detection = RelayNode.BLOCKED)
    }
    if (status == VehicleServiceStatus.OFF) {
        return HomeRelayPresentation(if (service.error) RelaySignal.ERROR else RelaySignal.OFF)
    }
    if (status == VehicleServiceStatus.STOPPING) {
        return HomeRelayPresentation(if (service.error) RelaySignal.ERROR else RelaySignal.OFF)
    }
    if (status == VehicleServiceStatus.FAILED) {
        return HomeRelayPresentation(RelaySignal.ERROR, detection = RelayNode.BLOCKED)
    }
    val detectionPermissionMissing = !state.bluetoothPermission || !state.bluetoothScanPermission ||
        !state.locationPermission || !state.notificationPermission
    if (status == VehicleServiceStatus.STARTING) {
        return if (service.error || detectionPermissionMissing) HomeRelayPresentation(
            if (service.error) RelaySignal.ERROR else RelaySignal.WARNING, detection = RelayNode.BLOCKED,
        ) else HomeRelayPresentation(RelaySignal.RADAR, detection = RelayNode.ACTIVE)
    }
    if (!state.observationServiceRunning || !state.bleFieldTrialActive) {
        return HomeRelayPresentation(if (service.error) RelaySignal.ERROR else RelaySignal.WARNING,
            detection = RelayNode.BLOCKED)
    }

    val liveConnection = when (connectionStage) {
        TeslaConnectionStage.PREPARING, TeslaConnectionStage.CONNECTING, TeslaConnectionStage.CHECKING_VEHICLE,
        TeslaConnectionStage.WAKING_VEHICLE, TeslaConnectionStage.AUTHENTICATING,
        TeslaConnectionStage.MONITORING, TeslaConnectionStage.EXECUTING -> true
        else -> false
    }
    val freshPark = (connectionStage == TeslaConnectionStage.MONITORING ||
        connectionStage == TeslaConnectionStage.EXECUTING) &&
        state.vehicleConnection.parkFresh && state.vehicleConnection.gear == TeslaGear.P
    val detection = when {
        detectionPermissionMissing -> RelayNode.BLOCKED
        state.present || liveConnection -> RelayNode.OBSERVED
        state.bleFieldScanRunning -> RelayNode.ACTIVE
        else -> RelayNode.IDLE
    }
    val result = service.frunkResult.takeIf { connectionStage == TeslaConnectionStage.EXECUTING ||
        connectionStage == TeslaConnectionStage.STOPPED || connectionStage == TeslaConnectionStage.FAILED ||
        connectionStage == TeslaConnectionStage.BLOCKED } ?: ProductFrunkResult.NONE
    val frunk = when (result) {
        ProductFrunkResult.SENT -> RelayNode.ACTIVE
        ProductFrunkResult.ACKNOWLEDGED, ProductFrunkResult.OPEN_REPORTED -> RelayNode.OBSERVED
        ProductFrunkResult.NONE -> if (status == VehicleServiceStatus.EXECUTING) RelayNode.ACTIVE else RelayNode.IDLE
    }
    val connection = when {
        detection == RelayNode.BLOCKED || status == VehicleServiceStatus.PARK_REQUIRED ||
            status == VehicleServiceStatus.CONNECTION_FAILED || connectionStage == TeslaConnectionStage.BLOCKED ->
            RelayNode.BLOCKED
        freshPark -> RelayNode.OBSERVED
        liveConnection -> RelayNode.ACTIVE
        else -> RelayNode.IDLE
    }
    val voice = when {
        detection == RelayNode.BLOCKED -> RelayNode.IDLE
        status == VehicleServiceStatus.VOICE_FAILED || status == VehicleServiceStatus.BLOCKED ||
            status == VehicleServiceStatus.CONSENT_REQUIRED || status == VehicleServiceStatus.ASSISTANT_REQUIRED ||
            status == VehicleServiceStatus.ASSISTANT_NOT_READY || status == VehicleServiceStatus.MICROPHONE_REQUIRED ||
            status == VehicleServiceStatus.VOICE_PREFERENCE_FAILED -> RelayNode.BLOCKED
        !freshPark -> RelayNode.IDLE
        status == VehicleServiceStatus.COMMAND_READY -> RelayNode.OBSERVED
        status == VehicleServiceStatus.VOICE_PREPARING || status == VehicleServiceStatus.LISTENING ||
            status == VehicleServiceStatus.RECOGNIZING -> RelayNode.ACTIVE
        else -> RelayNode.IDLE
    }
    val signal = when {
        service.error -> RelaySignal.ERROR
        detection == RelayNode.BLOCKED || voice == RelayNode.BLOCKED -> RelaySignal.WARNING
        result == ProductFrunkResult.SENT -> RelaySignal.FRUNK_SENT
        result == ProductFrunkResult.ACKNOWLEDGED -> RelaySignal.FRUNK_ACK
        result == ProductFrunkResult.OPEN_REPORTED -> RelaySignal.FRUNK_OPEN_REPORT
        else -> when (status) {
            VehicleServiceStatus.CONNECTING, VehicleServiceStatus.CHECKING_VEHICLE,
            VehicleServiceStatus.WAKING_VEHICLE, VehicleServiceStatus.AUTHENTICATING,
            VehicleServiceStatus.PARK_REQUIRED, VehicleServiceStatus.EXECUTING -> RelaySignal.BRIDGE
            VehicleServiceStatus.VOICE_PREPARING -> RelaySignal.VOICE_PREPARING
            VehicleServiceStatus.LISTENING -> RelaySignal.LISTENING
            VehicleServiceStatus.RECOGNIZING, VehicleServiceStatus.COMMAND_READY -> RelaySignal.RECOGNIZING
            VehicleServiceStatus.WAITING -> if (freshPark) RelaySignal.BRIDGE else RelaySignal.RADAR
            else -> RelaySignal.OFF
        }
    }
    return HomeRelayPresentation(signal, detection, connection, voice, frunk, result)
}
