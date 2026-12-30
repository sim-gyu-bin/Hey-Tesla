package com.heytesla.app.ui

import com.heytesla.app.DiagnosticState
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetStage
import com.heytesla.app.proximity.ProximityStage
import com.heytesla.app.speech.product.ProductVoiceGuardReason
import com.heytesla.app.speech.product.ProductVoiceSession
import com.heytesla.app.speech.product.ProductVoiceStage
import com.heytesla.app.speech.product.ProductVoiceState

internal enum class VehicleServiceStatus {
    RESTART_REQUIRED, STOPPING, OFF, FAILED, WAITING, PROXIMITY_NEAR,
    CONSENT_REQUIRED, ASSISTANT_REQUIRED, ASSISTANT_NOT_READY, MICROPHONE_REQUIRED,
    VOICE_PREPARING, LISTENING, RECOGNIZING, COMMAND_READY,
    CHECKING_VEHICLE, WAKING_VEHICLE, EXECUTING, BLOCKED, STOPPED,
    VOICE_PREFERENCE_FAILED, FLEET_FAILED, VOICE_FAILED,
}

internal enum class ProductFrunkResult { NONE, SENT, ACKNOWLEDGED, TIMEOUT_UNKNOWN }

internal data class VehicleServicePresentation(
    val kind: VehicleServiceStatus,
    val title: String,
    val description: String?,
    val frunkDescription: String?,
    val preferenceDescription: String?,
    val frunkResult: ProductFrunkResult = ProductFrunkResult.NONE,
    val voicePreferenceFailed: Boolean = false,
) {
    val text: String get() = buildString {
        append(title)
        description?.let { append(" · ").append(it) }
        frunkDescription?.let { append('\n').append(it) }
        preferenceDescription?.let { append('\n').append(it) }
    }

    val error: Boolean get() = voicePreferenceFailed || kind == VehicleServiceStatus.RESTART_REQUIRED ||
        kind == VehicleServiceStatus.FAILED || kind == VehicleServiceStatus.BLOCKED ||
        kind == VehicleServiceStatus.FLEET_FAILED || kind == VehicleServiceStatus.VOICE_FAILED
}

internal fun productCleanupUncertain(state: DiagnosticState): Boolean =
    state.serviceStopReason?.contains("RESTART_REQUIRED") == true ||
        state.productVoice.reason?.contains("RESTART_REQUIRED") == true

/** 표시 전용: 런타임 상태만 번역하며 마이크나 제어 권한을 부여하지 않는다. */
internal fun vehicleServicePresentation(state: DiagnosticState): VehicleServicePresentation {
    val fleet = state.fleet
    val voice = state.productVoice
    val frunkResult = when {
        fleet.stage == FleetStage.PREPARING -> ProductFrunkResult.NONE
        fleet.stage == FleetStage.TIMEOUT_UNKNOWN -> ProductFrunkResult.TIMEOUT_UNKNOWN
        fleet.frunkCommandAcknowledged -> ProductFrunkResult.ACKNOWLEDGED
        fleet.frunkCommandSent -> ProductFrunkResult.SENT
        else -> ProductFrunkResult.NONE
    }
    val preferenceFailed = state.productVoiceConsentSaveFailed || voice.reason == "VOICE_PREFERENCE_FAILED"

    fun status(kind: VehicleServiceStatus, text: String, subtitle: String? = null): VehicleServicePresentation {
        val latency = fleet.lastLatencyMs?.let { " (${it}ms)" }.orEmpty()
        val resultText = when (frunkResult) {
            ProductFrunkResult.NONE -> null
            ProductFrunkResult.SENT -> "이번 회차 프렁크 요청 전송 · 차량 응답 대기"
            ProductFrunkResult.ACKNOWLEDGED -> "이번 회차 차량 응답 확인$latency · 실제 열림은 직접 확인하세요"
            ProductFrunkResult.TIMEOUT_UNKNOWN -> "전송 후 응답 시간 초과 · 실제 열림 여부를 직접 확인하세요"
        }
        val preferenceText = if (preferenceFailed) {
            "음성 동의 설정 저장 실패 · 현재 음성·명령은 중지됐으며 저장 상태를 다시 확인해 주세요"
        } else null
        return VehicleServicePresentation(
            kind = kind,
            title = text.substringBefore(" · "),
            description = subtitle ?: text.substringAfter(" · ", "").ifEmpty { null },
            frunkDescription = resultText,
            preferenceDescription = preferenceText,
            frunkResult = frunkResult,
            voicePreferenceFailed = preferenceFailed,
        )
    }

    if (productCleanupUncertain(state)) {
        return status(VehicleServiceStatus.RESTART_REQUIRED, "자원 정리 불명 · 새 작업 차단 · 앱 프로세스 재시작 필요")
    }
    if (!state.serviceEnabled) {
        return status(VehicleServiceStatus.OFF, "서비스 OFF · 근접 감지·음성 대기 사용 안 함")
    }
    if (voice.stage == ProductVoiceStage.STOPPING) {
        return status(VehicleServiceStatus.STOPPING, "음성 중지 중 · 오디오 해제 확인 중")
    }
    if (!state.serviceActive) {
        if (state.serviceStopReason == "PROXIMITY_FGS_START_DENIED") {
            return status(VehicleServiceStatus.FAILED, "대기 서비스 시작 제한 · 앱에서 서비스를 껐다가 다시 켜 주세요")
        }
        return status(
            if (state.serviceStopReason != null) VehicleServiceStatus.FAILED else VehicleServiceStatus.STOPPED,
            "서비스 실행 안 됨 · 설정 확인 후 다시 켜 주세요",
        )
    }
    if (state.wakeWord.wakeWordPreferenceFailed) {
        return status(VehicleServiceStatus.BLOCKED, "호출어 설정 확인 필요 · 설정에서 다시 저장해 주세요")
    }
    val bleAvailable = state.bluetoothPermission && state.bluetoothScanPermission && fleet.bleKeyPresent == true
    if (!bleAvailable && fleet.configStatus != FleetConfigStatus.READY) {
        return status(VehicleServiceStatus.BLOCKED, "Fleet API 설정 필요 · 설정에서 OAuth 정보를 입력해 주세요")
    }
    if (!bleAvailable && fleet.authStatus != FleetAuthStatus.SIGNED_IN) {
        return status(VehicleServiceStatus.BLOCKED, "Tesla 로그인 필요 · 설정에서 다시 로그인해 주세요")
    }
    if (fleet.stage == FleetStage.CHECKING_VEHICLE) {
        return status(VehicleServiceStatus.CHECKING_VEHICLE, "차량 주차 상태 확인 중 · P 확인 전")
    }
    if (fleet.stage == FleetStage.WAKING_VEHICLE) {
        return status(VehicleServiceStatus.WAKING_VEHICLE, "차량 깨우기 요청 중 · 응답 대기")
    }
    if (fleet.stage == FleetStage.SENDING_COMMAND) {
        return status(VehicleServiceStatus.EXECUTING, "프렁크 개방 서명 명령 전송 중 · 물리 열림 확인 전")
    }
    if (fleet.stage == FleetStage.TIMEOUT_UNKNOWN) {
        return status(VehicleServiceStatus.FLEET_FAILED, "응답 시간 초과 · 자동 재시도 안 함")
    }
    if (fleet.stage == FleetStage.FAILED) {
        return status(VehicleServiceStatus.FLEET_FAILED, "Fleet API 오류 · ${fleetReasonLabel(fleet.reason)}")
    }
    if (fleet.stage == FleetStage.BLOCKED) {
        return status(VehicleServiceStatus.BLOCKED, "명령 차단 · ${fleetReasonLabel(fleet.reason)}")
    }

    if (voice.stage == ProductVoiceStage.FAILED ||
        (voice.stage == ProductVoiceStage.STOPPED && isVoiceFailureReason(voice.reason))
    ) {
        val voiceFailureText = voiceFailureLabel(voice.reason)
        if (voiceFailureText != null) return status(VehicleServiceStatus.VOICE_FAILED, voiceFailureText)
        if (voice.stage == ProductVoiceStage.FAILED) {
            return status(VehicleServiceStatus.VOICE_FAILED, "음성 오류 · 음성 명령 중지")
        }
    }
    if (preferenceFailed) {
        return status(VehicleServiceStatus.VOICE_PREFERENCE_FAILED, "음성 동의 저장 상태 확인 필요")
    }
    if (voice.stage == ProductVoiceStage.BLOCKED) {
        return when (voice.reason) {
            "PRODUCT_WAKE_WORD_UNAVAILABLE" ->
                status(VehicleServiceStatus.BLOCKED, "호출어 확인 전 시작됨 · 다음 접근부터 다시 시도해 주세요")
            "PRODUCT_VOICE_CONSENT_REQUIRED" ->
                status(VehicleServiceStatus.CONSENT_REQUIRED, "음성 프렁크 동의 필요 · 마이크 대기 안 함")
            "DEFAULT_ASSISTANT_REQUIRED" ->
                status(VehicleServiceStatus.ASSISTANT_REQUIRED, "기본 비서 설정에서 Hey Tesla를 선택해 주세요")
            "ASSISTANT_NOT_READY" ->
                status(VehicleServiceStatus.ASSISTANT_NOT_READY, "기본 비서 서비스 준비 안 됨 · 음성 대기 안 함")
            "MIC_PERMISSION_REQUIRED" ->
                status(VehicleServiceStatus.MICROPHONE_REQUIRED, "마이크 권한 필요 · 설정에서 허용해 주세요")
            else -> status(VehicleServiceStatus.BLOCKED, "음성 명령 차단 · 권한·설정 확인 필요")
        }
    }
    if (!state.productVoiceConsent) {
        return status(VehicleServiceStatus.CONSENT_REQUIRED, "서비스 ON · 음성 프렁크 동의 필요")
    }
    if (!state.assistant) {
        return status(VehicleServiceStatus.ASSISTANT_REQUIRED, "서비스 ON · 기본 비서 직접 선택 필요")
    }
    if (!state.microphonePermission) {
        return status(VehicleServiceStatus.MICROPHONE_REQUIRED, "서비스 ON · 마이크 권한 필요")
    }

    return when (voice.stage) {
        ProductVoiceStage.LISTENING -> status(
            VehicleServiceStatus.LISTENING,
            "음성 대기",
            when (state.productVoiceRecognitionOutcome) {
                "GRAMMAR_NO_MATCH", "EMPTY", "TRUNCATED" ->
                    "${productVoiceListeningText(state.productVoiceRecognitionOutcome)} · 폰 키 근접"
                else -> "폰 키 근접 · “프렁크 열어줘” 대기"
            },
        )
        ProductVoiceStage.RECOGNIZING -> status(VehicleServiceStatus.RECOGNIZING, "음성 인식 중 · 마이크 해제됨")
        ProductVoiceStage.COMMAND_READY -> status(VehicleServiceStatus.COMMAND_READY, "명령 확인 · 차량 연결 준비")
        ProductVoiceStage.PREPARING -> status(VehicleServiceStatus.VOICE_PREPARING,
            if (voice.reason == "PRODUCT_VOICE_AUDIO_MODE_BLOCKED" || voice.reason == "INPUT_SILENCED")
                "마이크 사용 중 · 자동 재개 대기" else "폰 키 근접 · 음성 준비 중")
        else -> when (state.proximity.stage) {
            ProximityStage.DEBOUNCING -> status(VehicleServiceStatus.PROXIMITY_NEAR, "근접 확인 중 · 폰 키 신호 감지")
            ProximityStage.NEAR -> status(VehicleServiceStatus.PROXIMITY_NEAR, "차량 근접 · 음성 준비 대기")
            ProximityStage.COOLDOWN -> status(VehicleServiceStatus.WAITING, "서비스 ON · 이탈 후 재대기")
            ProximityStage.IDLE -> status(VehicleServiceStatus.WAITING, "서비스 ON · 폰 키 근접 대기")
        }
    }
}

private fun isVoiceFailureReason(reason: String?): Boolean = voiceFailureLabel(reason) != null

private fun voiceFailureLabel(reason: String?): String? = when (reason) {
    "PRODUCT_VOICE_MODEL_MISSING" -> "앱 내 음성 모델 누락 · 음성 명령 중지"
    "PRODUCT_VOICE_MODEL_LOAD_FAILED" -> "앱 내 음성 모델 로드 실패 · 음성 명령 중지"
    "PRODUCT_VOICE_DECODE_FAILED" -> "로컬 음성 인식 실패 · 음성 명령 중지"
    "PRODUCT_VOICE_UTTERANCE_TRUNCATED" -> "발화 길이 초과 · 음성 명령 중지"
    ProductVoiceGuardReason.INTERNAL_GAP.code,
    ProductVoiceGuardReason.TRAILING_RELATIVE_LEVEL.code,
    ProductVoiceGuardReason.TRAILING_ABSOLUTE_LEVEL.code,
    ProductVoiceGuardReason.SECONDARY_MULTIPLE_REGIONS.code -> "추가 발화 가능성 · 음성 명령 중지"
    ProductVoiceGuardReason.SECONDARY_NO_SPEECH.code,
    ProductVoiceGuardReason.TAIL_OBSERVATION_INCOMPLETE.code,
    "PRODUCT_VOICE_UTTERANCE_INCOMPLETE",
    "PRODUCT_VOICE_PCM_INCOMPLETE" -> "음성 입력 불완전 · 음성 명령 중지"
    "AUDIO_READ_FAILED", "AUDIO_CAPTURE_FAILED", "PRODUCT_VOICE_FAILED",
    "PRODUCT_VOICE_CLOCK_REVERSED", "PRODUCT_VOICE_DIAGNOSTIC_FAILED",
    "PRODUCT_VOICE_STATE_FAILED" -> "음성 처리 실패 · 음성 명령 중지"
    else -> null
}

internal fun fleetReasonLabel(reason: String?): String = when (reason) {
    "NETWORK_OFFLINE" -> "네트워크 연결 없음 (음영 지역)"
    "GEAR_NOT_PARK" -> "주차(P) 상태가 아님"
    "VEHICLE_MOVING" -> "차량 이동 중"
    "DRIVE_STATE_UNAVAILABLE" -> "차량 기어 상태 확인 불가"
    "FRUNK_ALREADY_OPEN" -> "프렁크가 이미 열려 있음"
    "VIRTUAL_KEY_NOT_PAIRED" -> "차량에 가상 키 등록 필요"
    "AUTH_RELOGIN_REQUIRED", "NOT_SIGNED_IN" -> "Tesla 재로그인 필요"
    "WAKE_COOLDOWN_ACTIVE" -> "차량 깨우기 쿨다운 중"
    "WAKE_UP_FAILED", "VEHICLE_WAKE_TIMEOUT" -> "차량 깨우기 응답 없음"
    "COMMAND_TIMEOUT_UNKNOWN" -> "전송 후 응답 시간 초과"
    null -> "상태 확인 필요"
    else -> reason
}

internal fun vehicleServiceNotificationText(state: DiagnosticState): String = vehicleServicePresentation(state).text

private fun productVoiceListeningText(outcome: String?): String = when (outcome) {
    "GRAMMAR_NO_MATCH" -> "명령 불일치 · 음성 대기"
    "EMPTY" -> "음성 확인 안 됨 · 음성 대기"
    "TRUNCATED" -> "발화 잘림 · 다시 말해 주세요"
    else -> "마이크 음성 대기 중"
}

internal fun productMicrophoneNotificationText(voice: ProductVoiceState, outcome: String?): String =
    when (voice.stage) {
        ProductVoiceStage.LISTENING -> "폰 키 근접 · ${productVoiceListeningText(outcome)} · 녹음 저장 안 함"
        ProductVoiceStage.RECOGNIZING -> "마이크 해제됨 · 음성 인식 중"
        ProductVoiceStage.STOPPING -> "음성 입력 종료 · 자원 해제 확인 중"
        ProductVoiceStage.COMMAND_READY -> "음성 명령 확인 · 차량 요청 전"
        ProductVoiceStage.FAILED -> if (voice.reason == ProductVoiceSession.CLEANUP_FAILED)
            "오디오 정리 불명 · 재시작 필요" else "음성 처리 실패 · 종료 중"
        ProductVoiceStage.STOPPED, ProductVoiceStage.BLOCKED -> "음성 대기 중단"
        ProductVoiceStage.IDLE, ProductVoiceStage.PREPARING -> "음성 입력 준비 중"
    }
