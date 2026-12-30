package com.heytesla.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.heytesla.app.DiagnosticState
import com.heytesla.app.fleet.FleetUsageMeter
import com.heytesla.app.fleet.FleetUsageSnapshot
import com.heytesla.app.speech.SpeechTrialState
import com.heytesla.app.speech.product.ProductVoiceTranscriptRecord
import com.heytesla.app.vehicle.key.VehicleVinStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun HomeScreen(
    state: DiagnosticState,
    trial: SpeechTrialState,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onStopSession: () -> Unit,
    onSetServiceEnabled: (Boolean) -> Unit,
    serviceBlockedReason: String?,
) {
    val cleanupFailed = productCleanupUncertain(state)
    val presentation = vehicleServicePresentation(state)
    val startBlocked = serviceBlockedReason.takeIf { !state.serviceEnabled }
    val audioCleanupFailed = trial.reason?.contains("RESTART_REQUIRED") == true
    val hasServiceError = cleanupFailed || audioCleanupFailed || presentation.error
    val status = if (cleanupFailed || audioCleanupFailed) "자원 정리 불명" else presentation.title
    val permissionWarning = if (state.serviceEnabled) servicePermissionWarningText(state) else null
    val processing = state.sessionId != null || state.speechDiagnosticActive || trial.active
    val relay = if (cleanupFailed || audioCleanupFailed) {
        HomeRelayPresentation(RelaySignal.ERROR, proximity = RelayNode.BLOCKED)
    } else homeRelayPresentation(state, presentation)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HomeHeader(
                if (state.vehicleVin.status == VehicleVinStatus.READY) state.vehicleVin.maskedVin ?: "VIN 확인 필요"
                else "VIN 등록 필요",
                status,
                if (relay.signal == RelaySignal.OFF) SecondaryText else relayColor(relay),
                onOpenSettings,
            )
            if (cleanupFailed || audioCleanupFailed || permissionWarning != null || processing) {
                RelayPanel(border = (if (cleanupFailed || audioCleanupFailed) Coral else AppWarningColor).copy(alpha = .56f)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (cleanupFailed || audioCleanupFailed) {
                            Text(
                                if (audioCleanupFailed) "오디오 정리 불명 · 앱 프로세스를 다시 시작해 주세요."
                                else "자원 정리 불명 · 새 작업 차단 · 앱 프로세스 재시작 필요",
                                color = Coral,
                            )
                        }
                        permissionWarning?.let { Text(it, color = AppWarningColor) }
                        if (processing) {
                            Text(
                                if (state.speechDiagnosticActive && !trial.active && state.sessionId == null)
                                    "오디오 사용 종료를 기다리고 있어요." else "마이크·음성 진단이 진행 중이에요.",
                                color = SecondaryText,
                            )
                            OutlinedButton(onClick = onStopSession, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text("진행 중인 세션 중지")
                            }
                        }
                    }
                }
            }
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                VehicleRelayHero(relay)
                Text(
                    status,
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                    color = if (hasServiceError) Coral else PrimaryText,
                    modifier = Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                        if (hasServiceError) error(if (cleanupFailed || audioCleanupFailed) status else presentation.text)
                    },
                )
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
                    Text(
                        vehicleServiceReasonLabel(startBlocked),
                        style = MaterialTheme.typography.bodyMedium,
                        color = AppWarningColor,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CircularQuickAction(
                    if (state.serviceEnabled) "서비스 끄기" else "서비스 켜기",
                    AppSymbol.POWER,
                    Modifier.weight(1f),
                    checked = state.serviceEnabled,
                    enabled = state.serviceEnabled || startBlocked == null,
                    onClick = { onSetServiceEnabled(!state.serviceEnabled) },
                )
                CircularQuickAction("설정", AppSymbol.SETTINGS, Modifier.weight(1f), onClick = onOpenSettings)
                CircularQuickAction("개발자 진단", AppSymbol.DIAGNOSTICS, Modifier.weight(1f), onClick = onOpenDiagnostics)
            }
            RelayPipeline(relay)
            RecentProductVoiceResults(state)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FleetUsageSummary(usage: FleetUsageSnapshot) {
    val remaining = usage.remainingFraction
    val statusColor = when {
        usage.proactiveWakePaused -> Coral
        remaining < 0.30f -> AppWarningColor
        else -> null
    }
    val typography = MaterialTheme.typography
    // Carbon 위 작은 글씨는 MutedText 원색보다 밝게 유지한다.
    val metadataColor = lerp(MutedText, SecondaryText, 0.6f)
    RelayPanel {
        Column(
            Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("월 무료 한도 (추정)", style = typography.labelLarge, color = SecondaryText)
                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(usage.remainingAmountLabel(), style = typography.titleMedium, color = statusColor ?: PrimaryText)
                    Text(monthlyBudgetLabel(), style = typography.labelMedium, color = metadataColor)
                }
            }
            FleetUsageProgress(remaining, statusColor ?: AppSuccessColor)
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(usage.usageBreakdownLabel(), style = typography.labelMedium, color = metadataColor)
                if (usage.proactiveWakePaused) {
                    Text("추정 잔여 한도 15% 이하", style = typography.labelMedium, color = Coral)
                } else {
                    Text("${usage.remainingPercentLabel()} 남음", style = typography.labelMedium, color = SecondaryText)
                }
            }
        }
    }
}

@Composable
internal fun FleetUsageProgress(remaining: Float, fillColor: Color) {
    val threshold = FleetUsageMeter.safetyThresholdFraction
    Canvas(
        Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp)).semantics {
            // 잔여 비율은 바로 아래 텍스트에서 읽으므로 여기서는 눈금의 의미만 읽는다.
            contentDescription = "잔여 한도 주의 기준선: ${(threshold * 100).toInt()}%"
        },
    ) {
        drawRect(Elevated)
        if (remaining > 0f) {
            val fillWidth = (size.width * remaining).coerceAtLeast(4.dp.toPx()).coerceAtMost(size.width)
            drawRoundRect(
                color = fillColor,
                size = Size(fillWidth, size.height),
                cornerRadius = CornerRadius(minOf(fillWidth, size.height) / 2),
            )
        }
        val tickWidth = 1.5.dp.toPx()
        drawRect(
            color = PrimaryText.copy(alpha = 0.4f),
            topLeft = Offset(size.width * threshold - tickWidth / 2, 0f),
            size = Size(tickWidth, size.height),
        )
    }
}

@Composable
private fun HomeHeader(
    vehicleId: String,
    status: String,
    statusColor: Color,
    onOpenSettings: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth.value / LocalDensity.current.fontScale < 330f
        Column {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Hey Tesla",
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.headlineLarge,
                )
                if (!compact) StatusBadge(status, statusColor, Modifier.widthIn(max = 146.dp))
                Box(
                    Modifier.size(48.dp).clickable(role = Role.Button, onClick = onOpenSettings)
                        .semantics { contentDescription = "설정" },
                    contentAlignment = Alignment.CenterEnd,
                ) { AppIcon(AppSymbol.SETTINGS) }
            }
            Text("Model Y 주니퍼 · $vehicleId", style = MaterialTheme.typography.bodySmall, color = SecondaryText)
            if (compact) StatusBadge(status, statusColor, Modifier.padding(top = 8.dp).align(Alignment.End))
        }
    }
}

@Composable
private fun RecentProductVoiceResults(state: DiagnosticState) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<ProductVoiceTranscriptRecord?>(null) }
    val records = state.productVoiceResults
    val count = minOf(records.size, 5)
    val showAll = expanded && count > 3
    val visibleCount = if (showAll) count else minOf(count, 3)
    val detail = selected?.let { records.firstOrNull { record -> record == it } }
    LaunchedEffect(selected, detail) { if (detail == null) selected = null }
    LaunchedEffect(count > 3) { if (count <= 3) expanded = false }
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val hasNotice = state.productVoiceResultsLoading ||
        state.productVoiceResultsReadFailure != null || state.productTranscriptWriteFailure != null || count == 0
    Column {
        SectionHeader("최근 음성 결과", topSpacing = 12.dp)
        RelayPanel {
            if (hasNotice) {
                VoiceResultNotices(state)
                if (count > 0) RelayDivider(start = 18)
            }
            for (index in 0 until visibleCount) {
                if (index != 0) RelayDivider(start = 18)
                val record = records[index]
                ProductVoiceResultRow(record, zone, today, onOpen = { selected = record })
            }
            if (count > 3) {
                RelayDivider(start = 18)
                TextButton(
                    onClick = { expanded = !showAll },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                ) {
                    Text(if (showAll) "3건만 보기" else "전체 ${count}건 보기", color = CoolBlue)
                }
            }
        }
    }
    if (detail != null) ProductVoiceResultSheet(detail, zone, state.productTranscriptSavedCount) { selected = null }
}

@Composable
private fun VoiceResultNotices(state: DiagnosticState) {
    Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.productVoiceResultsLoading) {
            Text(
                "저장된 음성 결과를 불러오는 중이에요.",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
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
                color = Coral,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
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
                color = Coral,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

private enum class VoiceResultVerdict(val short: String, val explanation: String, val tint: Color) {
    ACCEPTED("문장 인정 · 실행 별개", "명령 문장 인정 · 차량 실행 결과 아님", CoolBlue),
    GRAMMAR_NO_MATCH("명령 불일치", "명령 불일치", SecondaryText),
    EMPTY("빈 결과", "빈 인식 결과 · 명령 불일치", SecondaryText),
    TRUNCATED("발화 잘림", "길이 제한으로 인식하지 않음", SecondaryText),
    SEALED("회차 중단", "음성 회차 중단 · 명령 실행 허가 아님", Coral),
    FAILURE("처리 실패", "음성 처리 실패 · 명령 실행 허가 아님", Coral),
    UNKNOWN("확인 안 됨", "인식 판정 확인 안 됨", SecondaryText),
}

private fun ProductVoiceTranscriptRecord.verdict() = when (diagnostic.outcome) {
    "ACCEPTED" -> VoiceResultVerdict.ACCEPTED
    "GRAMMAR_NO_MATCH" -> VoiceResultVerdict.GRAMMAR_NO_MATCH
    "EMPTY" -> VoiceResultVerdict.EMPTY
    "TRUNCATED" -> VoiceResultVerdict.TRUNCATED
    "SEALED" -> VoiceResultVerdict.SEALED
    "FAILURE" -> VoiceResultVerdict.FAILURE
    else -> VoiceResultVerdict.UNKNOWN
}

private fun ProductVoiceTranscriptRecord.displayText(): String {
    val original = text
    return when {
        original == null && reason == "PRODUCT_VOICE_UTTERANCE_TRUNCATED" -> "인식 전 발화 잘림 · 원문 없음"
        original == null -> "인식 원문 없음 · 종료 결과만 보관"
        original.isEmpty() -> "(빈 인식 결과)"
        else -> original
    }
}

private val voiceResultClock = DateTimeFormatter.ofPattern("HH:mm")
private val voiceResultDayClock = DateTimeFormatter.ofPattern("M/d HH:mm")
private val voiceResultFullClock = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProductVoiceResultRow(
    record: ProductVoiceTranscriptRecord,
    zone: ZoneId,
    today: LocalDate,
    onOpen: () -> Unit,
) {
    val verdict = record.verdict()
    val time = remember(record.wallTimeMs, zone, today) {
        val value = Instant.ofEpochMilli(record.wallTimeMs).atZone(zone)
        (if (value.toLocalDate() == today) voiceResultClock else voiceResultDayClock).format(value)
    }
    Column(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onOpen)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            record.displayText(),
            style = MaterialTheme.typography.bodyLarge,
            color = PrimaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StatusBadge(verdict.short, verdict.tint, Modifier.align(Alignment.CenterVertically).padding(end = 8.dp))
            Row(
                Modifier.align(Alignment.CenterVertically),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(time, style = MaterialTheme.typography.bodySmall, color = SecondaryText)
                AppIcon(AppSymbol.CHEVRON, modifier = Modifier.size(16.dp), tint = SecondaryText)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProductVoiceResultSheet(
    record: ProductVoiceTranscriptRecord,
    zone: ZoneId,
    savedCount: Int,
    dismiss: () -> Unit,
) {
    val verdict = record.verdict()
    val fullTimestamp = remember(record.wallTimeMs, zone) {
        voiceResultFullClock.format(Instant.ofEpochMilli(record.wallTimeMs).atZone(zone))
    }
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Carbon,
        scrimColor = Color.Black.copy(alpha = .7f),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "음성 결과 상세",
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                )
                TextButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("닫기") }
            }
            StatusBadge(verdict.short, verdict.tint)
            Text(verdict.explanation, style = MaterialTheme.typography.bodyMedium, color = SecondaryText)
            Text("인식 원문", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Text(record.displayText(), style = MaterialTheme.typography.bodyLarge, color = PrimaryText)
            RelayDivider(start = 0, end = 0)
            DetailRow("시각", fullTimestamp)
            DetailRow("사유 코드", record.reason ?: "사유 기록 없음", technical = true)
            DetailRow("이번 실행 파일 저장", "${savedCount}건")
        }
    }
}

private fun vehicleServiceReasonLabel(reason: String): String = when (reason) {
    "VIN_LOADING" -> "차량 VIN을 복원하고 있어요."
    "VIN_NOT_REGISTERED", "VIN_NOT_READY" -> "설정에서 차량 VIN을 등록해 주세요."
    "VIN_SAVING" -> "차량 VIN 저장이 끝나야 해요."
    "VIN_LOAD_FAILED", "VIN_SAVE_FAILED", "VIN_STORE_FAILED", "VIN_RESTORE_FAILED" ->
        "차량 VIN 저장 상태를 설정에서 확인해 주세요."
    "PROXIMITY_ACCESS_REQUIRED" -> "설정에서 알림 접근(Tesla 폰 키 감지)을 허용해 주세요."
    "FLEET_CONFIG_REQUIRED" -> "설정에서 Tesla Fleet API OAuth 정보를 등록해 주세요."
    "FLEET_LOGIN_REQUIRED" -> "설정에서 Tesla 계정 로그인을 완료해 주세요."
    "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED" -> "자원 정리 실패로 앱 재시작이 필요해요."
    "LEASE_UNAVAILABLE", "SPEECH_SUPPORT_RUNNING" -> "진행 중인 진단을 먼저 종료해 주세요."
    "VISIBLE_UI_REQUIRED" -> "앱 화면에서 직접 켜 주세요."
    "USER_STOP" -> "이전 종료 기록이 있어요. 앱 화면에서 다시 켜 주세요."
    "SETTINGS_READ_FAILED", "SETTINGS_WRITE_FAILED" -> "서비스 사용 설정을 저장하지 못했어요."
    else -> "설정 확인이 필요해요 ($reason)."
}
