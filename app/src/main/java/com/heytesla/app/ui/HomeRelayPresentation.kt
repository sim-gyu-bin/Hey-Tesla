package com.heytesla.app.ui

import com.heytesla.app.DiagnosticState
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetStage
import com.heytesla.app.proximity.ProximityStage
import com.heytesla.app.speech.product.ProductVoiceStage

internal enum class RelaySignal {
    OFF, RADAR, BRIDGE, VOICE_PREPARING, LISTENING, RECOGNIZING,
    FRUNK_SENT, FRUNK_ACK, WARNING, ERROR,
}

internal enum class RelayNode(val label: String) {
    IDLE("비활성"), ACTIVE("진행 중"), OBSERVED("확인됨"), BLOCKED("차단 또는 오류"),
}

internal data class HomeRelayPresentation(
    val signal: RelaySignal = RelaySignal.OFF,
    val proximity: RelayNode = RelayNode.IDLE,
    val fleet: RelayNode = RelayNode.IDLE,
    val voice: RelayNode = RelayNode.IDLE,
    val frunk: RelayNode = RelayNode.IDLE,
    val frunkResult: ProductFrunkResult = ProductFrunkResult.NONE,
)

/** 표시 전용: 저장된 이전 결과나 과거 근접 상태로 단계를 승격하지 않는다. */
internal fun homeRelayPresentation(
    state: DiagnosticState,
    service: VehicleServicePresentation = vehicleServicePresentation(state),
): HomeRelayPresentation {
    val status = service.kind
    if (status == VehicleServiceStatus.RESTART_REQUIRED) {
        return HomeRelayPresentation(RelaySignal.ERROR, proximity = RelayNode.BLOCKED)
    }
    if (status == VehicleServiceStatus.OFF || status == VehicleServiceStatus.STOPPING) {
        return HomeRelayPresentation(if (service.error) RelaySignal.ERROR else RelaySignal.OFF)
    }
    if (!state.serviceActive) {
        return HomeRelayPresentation(
            if (service.error) RelaySignal.ERROR else RelaySignal.WARNING,
            proximity = RelayNode.BLOCKED,
        )
    }

    val proximityPermissionMissing = !state.notificationListenerGranted && !state.bluetoothPermission
    val proximityNode = when {
        proximityPermissionMissing -> RelayNode.BLOCKED
        state.proximity.stage == ProximityStage.NEAR -> RelayNode.OBSERVED
        state.proximity.stage == ProximityStage.DEBOUNCING -> RelayNode.ACTIVE
        else -> RelayNode.ACTIVE
    }

    val fleetConfigured = (state.fleet.configStatus == FleetConfigStatus.READY &&
        state.fleet.authStatus == FleetAuthStatus.SIGNED_IN) ||
        (state.bluetoothPermission && state.bluetoothScanPermission && state.fleet.bleKeyPresent == true)
    val fleetNode = when {
        !fleetConfigured || state.fleet.stage == FleetStage.FAILED ||
            state.fleet.stage == FleetStage.BLOCKED || state.fleet.stage == FleetStage.TIMEOUT_UNKNOWN ->
            RelayNode.BLOCKED
        state.fleet.stage == FleetStage.CHECKING_VEHICLE || state.fleet.stage == FleetStage.WAKING_VEHICLE ||
            state.fleet.stage == FleetStage.SENDING_COMMAND || state.fleet.stage == FleetStage.PREPARING ->
            RelayNode.ACTIVE
        fleetConfigured -> RelayNode.OBSERVED
        else -> RelayNode.IDLE
    }

    val voiceNode = when {
        status == VehicleServiceStatus.VOICE_FAILED || status == VehicleServiceStatus.CONSENT_REQUIRED ||
            status == VehicleServiceStatus.ASSISTANT_REQUIRED || status == VehicleServiceStatus.ASSISTANT_NOT_READY ||
            status == VehicleServiceStatus.MICROPHONE_REQUIRED || status == VehicleServiceStatus.VOICE_PREFERENCE_FAILED ->
            RelayNode.BLOCKED
        state.productVoice.stage == ProductVoiceStage.COMMAND_READY -> RelayNode.OBSERVED
        state.productVoice.stage == ProductVoiceStage.PREPARING ||
            state.productVoice.stage == ProductVoiceStage.LISTENING ||
            state.productVoice.stage == ProductVoiceStage.RECOGNIZING -> RelayNode.ACTIVE
        else -> RelayNode.IDLE
    }

    val result = service.frunkResult
    val frunkNode = when (result) {
        ProductFrunkResult.SENT -> RelayNode.ACTIVE
        ProductFrunkResult.ACKNOWLEDGED -> RelayNode.OBSERVED
        ProductFrunkResult.TIMEOUT_UNKNOWN -> RelayNode.BLOCKED
        ProductFrunkResult.NONE -> if (status == VehicleServiceStatus.EXECUTING) RelayNode.ACTIVE else RelayNode.IDLE
    }

    val signal = when {
        service.error -> RelaySignal.ERROR
        proximityNode == RelayNode.BLOCKED || fleetNode == RelayNode.BLOCKED || voiceNode == RelayNode.BLOCKED ->
            RelaySignal.WARNING
        result == ProductFrunkResult.SENT -> RelaySignal.FRUNK_SENT
        result == ProductFrunkResult.ACKNOWLEDGED -> RelaySignal.FRUNK_ACK
        else -> when (status) {
            VehicleServiceStatus.CHECKING_VEHICLE, VehicleServiceStatus.WAKING_VEHICLE,
            VehicleServiceStatus.EXECUTING -> RelaySignal.BRIDGE
            VehicleServiceStatus.VOICE_PREPARING -> RelaySignal.VOICE_PREPARING
            VehicleServiceStatus.LISTENING -> RelaySignal.LISTENING
            VehicleServiceStatus.RECOGNIZING, VehicleServiceStatus.COMMAND_READY -> RelaySignal.RECOGNIZING
            VehicleServiceStatus.PROXIMITY_NEAR -> RelaySignal.BRIDGE
            VehicleServiceStatus.WAITING -> RelaySignal.RADAR
            else -> RelaySignal.OFF
        }
    }
    return HomeRelayPresentation(signal, proximityNode, fleetNode, voiceNode, frunkNode, result)
}
