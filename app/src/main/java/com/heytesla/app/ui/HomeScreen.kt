package com.heytesla.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.heytesla.app.vehicle.ble.BleProbeState
import com.heytesla.app.vehicle.ble.BleProbeStatus
import com.heytesla.app.DiagnosticState
import com.heytesla.app.speech.SpeechTrialState
import com.heytesla.app.speech.product.ProductVoiceTranscriptRecord
import com.heytesla.app.vehicle.key.VehicleVinStatus
import java.text.DateFormat
import java.util.Date

@Composable
internal fun HomeScreen(
    state: DiagnosticState,
    trial: SpeechTrialState,
    ble: BleProbeState,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onStopSession: () -> Unit,
    onSetServiceEnabled: (Boolean) -> Unit,
    serviceBlockedReason: String?,
) {
    val cleanupFailed = ble.status == BleProbeStatus.CLEANUP_FAILED || productCleanupUncertain(state)
    val presentation = vehicleServicePresentation(state)
    val startBlocked = serviceBlockedReason.takeIf { !state.bleDetectionEnabled }
    val audioCleanupFailed = trial.reason?.contains("RESTART_REQUIRED") == true
    val hasServiceError = cleanupFailed || audioCleanupFailed || presentation.error
    val status = if (cleanupFailed || audioCleanupFailed) "자원 정리 불명" else presentation.title
    val permissionWarning = if (state.bleDetectionEnabled) servicePermissionWarningText(state) else null
    val processing = state.sessionId != null || state.speechDiagnosticActive || trial.active
    val relay = if (cleanupFailed || audioCleanupFailed) {
        HomeRelayPresentation(RelaySignal.ERROR, detection = RelayNode.BLOCKED)
    } else homeRelayPresentation(state, presentation)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            HomeHeader(
                if (state.vehicleVin.status == VehicleVinStatus.READY) state.vehicleVin.maskedVin ?: "VIN 확인 필요"
                else "VIN 등록 필요", status, if (relay.signal == RelaySignal.OFF) SecondaryText else relayColor(relay),
                onOpenSettings,
            )
            if (cleanupFailed || audioCleanupFailed || permissionWarning != null || processing) {
                RelayPanel(border = (if (cleanupFailed || audioCleanupFailed) Coral else AppWarningColor).copy(alpha = .56f)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (cleanupFailed || audioCleanupFailed) {
                            Text(if (audioCleanupFailed) "오디오 정리 불명 · 앱 프로세스를 다시 시작해 주세요."
                                else "연결 정리 불명 · 새 작업 차단 · 앱 프로세스 재시작 필요", color = Coral)
                        }
                        permissionWarning?.let { Text(it, color = AppWarningColor) }
                        if (processing) {
                            Text(if (state.speechDiagnosticActive && !trial.active && state.sessionId == null)
                                "오디오 사용 종료를 기다리고 있어요." else "마이크·음성 진단이 진행 중이에요.",
                                color = SecondaryText)
                            OutlinedButton(onClick = onStopSession, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text("진행 중인 세션 중지")
                            }
                        }
                    }
                }
            }
            VehicleRelayHero(relay)
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(status, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
                    color = if (hasServiceError) Coral else PrimaryText,
                    modifier = Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                        if (hasServiceError) error(status)
                    })
                if (!cleanupFailed && !audioCleanupFailed) presentation.description?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = SecondaryText, textAlign = TextAlign.Center)
                }
                presentation.frunkDescription?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = SecondaryText, textAlign = TextAlign.Center)
                }
                presentation.preferenceDescription?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = Coral, textAlign = TextAlign.Center)
                }
                if (startBlocked != null && !cleanupFailed && !audioCleanupFailed) {
                    Text(vehicleServiceReasonLabel(startBlocked), style = MaterialTheme.typography.bodyMedium,
                        color = AppWarningColor, textAlign = TextAlign.Center)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CircularQuickAction(if (state.bleDetectionEnabled) "서비스 끄기" else "서비스 켜기",
                    AppSymbol.POWER, Modifier.weight(1f), checked = state.bleDetectionEnabled,
                    enabled = state.bleDetectionEnabled || startBlocked == null,
                    onClick = { onSetServiceEnabled(!state.bleDetectionEnabled) })
                CircularQuickAction("서비스 설정", AppSymbol.SETTINGS, Modifier.weight(1f), onClick = onOpenSettings)
                CircularQuickAction("개발자 진단 보기", AppSymbol.DIAGNOSTICS, Modifier.weight(1f), onClick = onOpenDiagnostics)
            }
            RelayPipeline(relay)
            RecentProductVoiceResults(state)
        }
    }
}

@Composable
private fun HomeHeader(vehicleId: String, status: String, statusColor: androidx.compose.ui.graphics.Color,
    onOpenSettings: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth.value / LocalDensity.current.fontScale < 340f
        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Hey Tesla", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge)
                    Text("Model Y 주니퍼 · $vehicleId", style = MaterialTheme.typography.bodySmall, color = SecondaryText)
                }
                if (!compact) StatusBadge(status, statusColor, Modifier.widthIn(max = 146.dp))
                IconButton(onClick = onOpenSettings) { AppIcon(AppSymbol.SETTINGS, "설정") }
            }
            if (compact) StatusBadge(status, statusColor, Modifier.padding(top = 8.dp).align(Alignment.End))
        }
    }
}

/** 복원된 결과는 표시만 한다. 이 영역에는 음성·차량 실행 콜백을 전달하지 않는다. */
@Composable
private fun RecentProductVoiceResults(state: DiagnosticState) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column {
        SectionHeader("최근 음성 결과")
        RelayPanel {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.productVoiceResultsLoading) {
                    Text("저장된 음성 결과를 불러오는 중이에요.",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                } else if (state.productVoiceResults.isEmpty() && state.productVoiceResultsReadFailure == null) {
                    Text("아직 음성 결과가 없어요.", style = MaterialTheme.typography.bodyLarge, color = SecondaryText)
                }
                state.productVoiceResultsReadFailure?.let { failure ->
                    Text(
                        when (failure) {
                            "LIMIT_REACHED" -> "음성 결과 읽기 실패 · 보관 용량 한도로 이전 결과를 불러오지 못했어요."
                            "INVALID_RECORD" -> "음성 결과 읽기 실패 · 일부 보관 파일을 확인할 수 없어요."
                            else -> "음성 결과 읽기 실패 · 이전 결과를 불러오지 못했어요."
                        },
                        color = Coral, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                state.productTranscriptWriteFailure?.let { failure ->
                    Text(
                        "음성 결과 저장 실패 · 이번 실행에서 일부 결과를 보관하지 못했어요. " +
                            when (failure) {
                                "LIMIT_REACHED" -> "보관 용량 한도에 도달했어요. 기존 파일은 자동 삭제하지 않아요."
                                "QUEUE_FULL" -> "저장 대기열 한도로 누락된 결과가 있어요."
                                "INVALID_RECORD" -> "보관 항목을 확인하지 못했어요."
                                else -> "파일 보관 중 오류가 있었어요."
                            } + " 일부 결과는 앱 종료 후 남지 않을 수 있어요.",
                        color = Coral, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                state.productVoiceResults.firstOrNull()?.let { latest ->
                    ProductVoiceResult(latest, showReason = expanded)
                    AppDisclosure(
                        expanded = expanded,
                        expandLabel = "최근 결과 더 보기",
                        collapseLabel = "최근 결과 접기",
                        onToggle = { expanded = !expanded },
                    ) {
                        for (index in 1 until minOf(5, state.productVoiceResults.size)) {
                            RelayDivider(start = 12)
                            ProductVoiceResult(state.productVoiceResults[index], showReason = true)
                        }
                        Text("이번 실행 파일 저장 ${state.productTranscriptSavedCount}건",
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProductVoiceResult(record: ProductVoiceTranscriptRecord, showReason: Boolean) {
    val timestamp = remember(record.wallTimeMs) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(record.wallTimeMs))
    }
    val failed = record.diagnostic.outcome == "FAILURE" || record.diagnostic.outcome == "SEALED"
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("시각: $timestamp", modifier = Modifier.padding(top = 5.dp),
                style = MaterialTheme.typography.bodySmall, color = SecondaryText)
            StatusBadge(
                when (record.diagnostic.outcome) {
                    "EMPTY" -> "빈 인식 결과 · 명령 불일치"
                    "GRAMMAR_NO_MATCH" -> "명령 불일치"
                    "ACCEPTED" -> "명령 문장 인정 · 차량 실행 결과 아님"
                    "SEALED" -> "음성 회차 중단 · 명령 실행 허가 아님"
                    "FAILURE" -> "음성 처리 실패 · 명령 실행 허가 아님"
                    else -> "인식 판정 확인 안 됨"
                },
                color = if (failed) Coral else SecondaryText,
            )
        }
        Text(
            when {
                record.text == null && record.reason == "PRODUCT_VOICE_UTTERANCE_TRUNCATED" ->
                    "인식 전 발화 잘림 · 원문 없음"
                record.text == null -> "인식 원문 없음 · 종료 결과만 보관"
                record.text.isEmpty() -> "인식 원문: (빈 결과)"
                else -> record.text
            },
            style = MaterialTheme.typography.bodyLarge,
        )
        if (showReason) Text("사유: ${record.reason ?: "사유 기록 없음"}",
            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun vehicleServiceReasonLabel(reason: String): String = when (reason) {
    "VIN_LOADING" -> "차량 VIN을 복원하고 있어요."
    "VIN_NOT_REGISTERED", "VIN_NOT_READY" -> "설정에서 차량 VIN을 등록해 주세요."
    "VIN_SAVING" -> "차량 VIN 저장이 끝나야 해요."
    "VIN_LOAD_FAILED", "VIN_SAVE_FAILED", "VIN_STORE_FAILED" -> "차량 VIN 저장 상태를 설정에서 확인해 주세요."
    "ASSOCIATION_REQUIRED" -> "설정에서 차량을 등록해 주세요."
    "MULTIPLE_ASSOCIATIONS_UNSUPPORTED" -> "시스템 차량 등록이 하나여야 해요."
    "BLUETOOTH_OFF" -> "설정에서 Bluetooth를 켜 주세요."
    "OBSERVATION_BLUETOOTH_PERMISSION_REQUIRED" -> "설정에서 Bluetooth 연결 권한을 허용해 주세요."
    "BLUETOOTH_SCAN_PERMISSION_REQUIRED" -> "설정에서 Bluetooth 스캔 권한을 허용해 주세요."
    "BLE_LOCATION_PERMISSION_REQUIRED" -> "설정에서 정확한 위치 권한을 허용해 주세요."
    "BLE_LOCATION_DISABLED" -> "설정에서 시스템 위치 서비스를 켜 주세요."
    "OBSERVATION_NOTIFICATION_PERMISSION_REQUIRED", "OBSERVATION_NOTIFICATIONS_BLOCKED" ->
        "설정에서 서비스 알림을 허용해 주세요."
    "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED", "LOCAL_CLOSE_FAILED_RESTART_REQUIRED" ->
        "자원 정리 실패로 앱 재시작이 필요해요."
    "LEASE_UNAVAILABLE", "OBSERVATION_ACTIVE", "SPEECH_SUPPORT_RUNNING" ->
        "진행 중인 진단을 먼저 종료해 주세요."
    "VISIBLE_UI_REQUIRED" -> "앱 화면에서 직접 켜 주세요."
    "BLE_DETECTION_USER_STOP_REQUIRES_START" -> "OS에서 중지된 서비스예요. 끈 뒤 앱 화면에서 다시 켜 주세요."
    "OBSERVATION_FGS_BACKGROUND_START_DENIED" -> "OS가 백그라운드 시작을 제한했어요. 끈 뒤 앱 화면에서 다시 켜 주세요."
    "OBSERVATION_FGS_START_FAILED", "OBSERVATION_FGS_START_TIMEOUT", "OBSERVATION_FGS_SECURITY_DENIED" ->
        "서비스 시작에 실패했어요. 설정을 확인한 뒤 다시 켜 주세요."
    "BLE_DETECTION_PREFERENCE_FAILED" -> "서비스 사용 설정을 저장하지 못했어요."
    "CDM_UNSUPPORTED", "CDM_UNAVAILABLE" -> "이 기기에서 차량 등록 서비스를 사용할 수 없어요."
    else -> "설정 확인이 필요해요 ($reason)."
}
