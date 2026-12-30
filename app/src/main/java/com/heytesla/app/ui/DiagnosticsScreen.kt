package com.heytesla.app.ui

import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.heytesla.app.DiagnosticState
import com.heytesla.app.diagnostics.DiagnosticCommandResult
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetVehicleSnapshot
import com.heytesla.app.logging.FieldLogFailureCode
import com.heytesla.app.logging.FieldLogHealth
import com.heytesla.app.logging.FieldLogStatus
import com.heytesla.app.speech.ShadowTranscript
import com.heytesla.app.speech.SpeechCommandDecision
import com.heytesla.app.speech.SpeechProbeState
import com.heytesla.app.speech.SpeechProbeStatus
import com.heytesla.app.speech.SpeechResponseStatus
import com.heytesla.app.speech.SpeechTrialMode
import com.heytesla.app.speech.SpeechTrialState
import com.heytesla.app.speech.SpeechTrialStatus
import com.heytesla.app.speech.SttTranscript
import com.heytesla.app.vehicle.key.VehicleVinStatus
import java.util.Locale

internal enum class DiagnosticJob(val title: String) {
    SPEECH("음성 인식 시험"),
    FLEET_STATUS("Fleet 상태·근접"),
    MICROPHONE("마이크"),
    EVENTS("이벤트"),
}

private val trialModes = listOf(
    SpeechTrialMode.TTS_PCM,
    SpeechTrialMode.SILENT_PCM,
    SpeechTrialMode.DIRECT_MIC,
    SpeechTrialMode.BUFFERED_PCM,
)

@Composable
internal fun DiagnosticsScreen(
    state: DiagnosticState,
    support: SpeechProbeState,
    trial: SpeechTrialState,
    actions: AppActions,
    job: DiagnosticJob?,
    onOpenJob: (DiagnosticJob) -> Unit,
) {
    val serviceOwned = state.serviceEnabled || state.serviceActive
    key(job) {
        val speechJob = job == DiagnosticJob.SPEECH
        val supportBlocked = if (speechJob) supportQueryBlockedReason(state, support, trial) else null
        if (speechJob) {
            SpeechSupportAutoQuery(state.microphonePermission, support.status, supportBlocked, actions.querySupport)
        }
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            if (serviceOwned || productCleanupUncertain(state)) {
                DiagnosticServiceStatus(state, serviceOwned, actions)
            }
            DiagnosticPendingAction(state, support, trial, actions, job)
            when (job) {
                null -> DiagnosticJobs(state, support, trial, onOpenJob)
                DiagnosticJob.SPEECH -> SpeechDiagnostics(state, support, trial, actions, supportBlocked)
                DiagnosticJob.FLEET_STATUS -> FleetStatusDiagnostics(state, actions)
                DiagnosticJob.MICROPHONE -> MicrophoneDiagnostics(state, actions)
                DiagnosticJob.EVENTS -> EventDiagnostics(state, actions)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticJobs(
    state: DiagnosticState,
    support: SpeechProbeState,
    trial: SpeechTrialState,
    onOpenJob: (DiagnosticJob) -> Unit,
) {
    Column {
        SectionHeader("진단 작업")
        val (fleetLabel, fleetColor) = fleetStatusBadge(state)
        FlowRow(
            Modifier.fillMaxWidth().padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            StatusBadge(
                if (state.notificationListenerGranted) "알림 접근 허용" else "알림 접근 필요",
                if (state.notificationListenerGranted) AppSuccessColor else AppWarningColor,
            )
            StatusBadge("Fleet · $fleetLabel", fleetColor)
            StatusBadge(if (state.networkValidated) "네트워크 온라인" else "네트워크 오프라인",
                if (state.networkValidated) AppSuccessColor else AppWarningColor)
        }
        RelayPanel {
            for (job in DiagnosticJob.entries) {
                if (job != DiagnosticJob.SPEECH) RelayDivider()
                val (subtitle, subtitleColor) = when (job) {
                    DiagnosticJob.SPEECH -> speechDiagnosticSummary(support, trial)
                    DiagnosticJob.FLEET_STATUS ->
                        (if (state.fleet.authStatus == FleetAuthStatus.SIGNED_IN &&
                            state.fleet.configStatus == FleetConfigStatus.READY
                        ) "$fleetLabel · 근접 ${state.proximity.stage.name}" else if (
                            state.fleet.configStatus == FleetConfigStatus.READY &&
                            state.fleet.authStatus == FleetAuthStatus.SIGNED_OUT
                        ) "$fleetLabel · 로그인 필요" else fleetLabel) to fleetColor
                    DiagnosticJob.MICROPHONE -> when {
                        productCleanupUncertain(state) -> "정리 불명 · 앱 프로세스 재시작 필요" to Coral
                        !state.microphonePermission -> "마이크 권한 필요" to AppWarningColor
                        else -> state.session to CoolBlue
                    }
                    DiagnosticJob.EVENTS -> "최근 ${state.events.size}건 · ${fieldLogStateLabel(state.fieldLog)}" to
                        if (state.fieldLog.failed) Coral else AppSuccessColor
                }
                AppRow(
                    title = job.title,
                    subtitle = subtitle,
                    subtitleColor = subtitleColor,
                    symbol = when (job) {
                        DiagnosticJob.SPEECH -> AppSymbol.ASSISTANT
                        DiagnosticJob.FLEET_STATUS -> AppSymbol.VEHICLE
                        DiagnosticJob.MICROPHONE -> AppSymbol.PERMISSIONS
                        DiagnosticJob.EVENTS -> AppSymbol.DIAGNOSTICS
                    },
                    onClick = { onOpenJob(job) },
                )
            }
        }
    }
}

private fun fleetStatusBadge(state: DiagnosticState): Pair<String, Color> = when (state.fleet.configStatus) {
    FleetConfigStatus.CHECKING -> "설정 확인 중" to SecondaryText
    FleetConfigStatus.SAVING -> "설정 저장 중" to CoolBlue
    FleetConfigStatus.UNCONFIGURED -> "미설정" to AppWarningColor
    FleetConfigStatus.UNREADABLE -> "설정 확인 필요" to Coral
    FleetConfigStatus.READY -> when (state.fleet.authStatus) {
        FleetAuthStatus.SIGNED_IN -> "로그인됨" to AppSuccessColor
        FleetAuthStatus.EXPIRED_NEEDS_LOGIN -> "재로그인 필요" to AppWarningColor
        FleetAuthStatus.UNREADABLE -> "로그인 확인 필요" to Coral
        FleetAuthStatus.CHECKING -> "로그인 확인 중" to SecondaryText
        FleetAuthStatus.SIGNED_OUT -> "설정됨" to CoolBlue
    }
}

private fun speechDiagnosticSummary(support: SpeechProbeState, trial: SpeechTrialState): Pair<String, Color> {
    if (supportCleanupUncertain(support) || speechCleanupUncertain(trial)) {
        return "정리 불명 · 앱 프로세스 재시작 필요" to Coral
    }
    if (trial.status != SpeechTrialStatus.IDLE) {
        val color = when (trial.status) {
            SpeechTrialStatus.FAILED, SpeechTrialStatus.TIMED_OUT -> Coral
            SpeechTrialStatus.COMPLETE, SpeechTrialStatus.CANCELED -> SecondaryText
            else -> CoolBlue
        }
        return trial.status.label to color
    }
    val color = when (support.status) {
        SpeechProbeStatus.FAILED, SpeechProbeStatus.TIMED_OUT -> Coral
        SpeechProbeStatus.PERMISSION_REQUIRED, SpeechProbeStatus.UNAVAILABLE -> AppWarningColor
        SpeechProbeStatus.COMPLETE, SpeechProbeStatus.RUNNING -> CoolBlue
        else -> SecondaryText
    }
    return support.status.label to color
}

internal fun diagnosticShiftLabel(snapshot: FleetVehicleSnapshot): String =
    if (!snapshot.driveStatePresent) "미수신 (drive_state 없음 · vehicle_location 권한 확인)"
    else snapshot.shiftState ?: "null (정차 무탑승)"

internal fun diagnosticQueryMessage(reason: String): String = when (reason) {
    "FLEET_HTTP_408" -> "조회 결과: 차량 절전 또는 응답 지연(HTTP 408) · 프렁크 명령 시 깨우기를 시도합니다."
    "VEHICLE_ASLEEP" -> "조회 결과: 차량 절전 중 · 프렁크 명령 시 깨우기를 시도합니다."
    "FLEET_QUERY_NOT_READY" -> "조회 실패: VIN 또는 Fleet 설정이 준비되지 않았습니다."
    else -> "조회 실패: $reason"
}

@Composable
private fun FleetStatusDiagnostics(state: DiagnosticState, actions: AppActions) {
    val canQuery = !state.diagnosticQueryRunning &&
        state.vehicleVin.status == VehicleVinStatus.READY &&
        state.fleet.configStatus == FleetConfigStatus.READY &&
        state.fleet.authStatus == FleetAuthStatus.SIGNED_IN

    val listenerConnected = state.proximity.notificationListenerConnected
    val listenerLabel = if (listenerConnected) "연결됨" else "미연결"
    val listenerColor = if (listenerConnected) AppSuccessColor else AppWarningColor
    AppSection("스캔 없는 근접 감지", badge = listenerLabel to listenerColor) {
        DetailRow("알림 접근 권한", if (state.notificationListenerGranted) "허용됨" else "허용 필요",
            valueColor = if (state.notificationListenerGranted) AppSuccessColor else AppWarningColor)
        DetailRow("알림 리스너 연결", listenerLabel, valueColor = listenerColor, showDivider = true)
        DetailRow("공식 앱 폰 키 알림", if (state.proximity.phoneKeyConnected) "연결됨 관측" else "미관측",
            valueColor = if (state.proximity.phoneKeyConnected) AppSuccessColor else SecondaryText, showDivider = true)
        DetailRow("기존 연결 GATT 장치 수", "${state.proximity.gattConnectedCount}개 (스캔 0회)", showDivider = true)
        DetailRow("근접 단계", state.proximity.stage.name, technical = true, showDivider = true)
        DetailRow("BLE 원샷 키", when (state.fleet.bleKeyPresent) {
            true -> "감지됨"
            false -> "미등록"
            null -> "미확인"
        }, showDivider = true)
        DetailRow("최근 프렁크 경로", when (state.fleet.lastRoute) {
            com.heytesla.app.fleet.FrunkRoute.BLE_ONESHOT -> "BLE 원샷"
            com.heytesla.app.fleet.FrunkRoute.FLEET_FALLBACK -> "Fleet 폴백"
            com.heytesla.app.fleet.FrunkRoute.FLEET -> "Fleet"
            null -> "기록 없음"
        }, showDivider = true)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        AppSection("Tesla Fleet API 상태", badge = fleetStatusBadge(state)) {
            DetailRow("VIN", state.vehicleVin.maskedVin ?: "미등록")
            DetailRow("OAuth 설정", state.fleet.configStatus.name, technical = true)
            DetailRow("로그인 상태", state.fleet.authStatus.name, technical = true)
            FleetGrantedScopes(state.fleet.grantedScopes)
            DetailRow("도메인 / 리전", "${state.fleet.domain ?: "-"} / ${state.fleet.region.name}")
            DetailRow("가상 키 지문", state.fleet.publicKeyFingerprint ?: "미생성", technical = true)
            DetailRow("네트워크 검증", if (state.networkValidated) "온라인" else "오프라인",
                valueColor = if (state.networkValidated) AppSuccessColor else AppWarningColor)
            state.fleet.lastLatencyMs?.let { DetailRow("최근 명령 지연", "${it}ms") }
            state.fleet.reason?.let { DetailRow("최근 사유", it, technical = true) }
        }
        if (state.fleet.configStatus == FleetConfigStatus.READY) {
            state.fleet.usage?.let { FleetUsageSummary(it) }
        }
    }

    AppSection("차량 상태 1회 읽기 조회") {
        Text(
            "읽기 전용 vehicle_data 조회만 수행합니다. 차량 깨우기나 프렁크 명령을 전송하지 않습니다.",
            style = MaterialTheme.typography.bodySmall,
            color = SecondaryText,
        )
        Button(
            onClick = actions.queryFleetVehicleState,
            enabled = canQuery,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text(if (state.diagnosticQueryRunning) "조회 중..." else "차량 상태 1회 조회")
        }
        state.diagnosticQueryError?.let { reason ->
            val asleep = reason == "FLEET_HTTP_408" || reason == "VEHICLE_ASLEEP"
            Text(
                diagnosticQueryMessage(reason),
                modifier = Modifier.fillMaxWidth().background(Elevated, RoundedCornerShape(12.dp)).padding(12.dp),
                color = if (asleep) CoolBlue else Coral,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        state.diagnosticSnapshot?.let { snap ->
            DetailRow("온라인 상태", snap.onlineState ?: "확인 안 됨",
                valueColor = if (snap.onlineState == "online") AppSuccessColor else SecondaryText, showDivider = true)
            val gearColor = if (snap.driveStatePresent && (snap.shiftState == null || snap.shiftState == "P"))
                AppSuccessColor else AppWarningColor
            DetailRow("기어(shift_state)", diagnosticShiftLabel(snap), valueColor = gearColor, showDivider = true)
            DetailRow("프렁크", when (snap.frontTrunkOpen) {
                true -> "열림 보고"
                false -> "닫힘 보고"
                null -> "확인 안 됨"
            }, valueColor = if (snap.frontTrunkOpen == true) AppWarningColor else PrimaryText, showDivider = true)
            DetailRow("잠금", when (snap.locked) {
                true -> "잠김 보고"
                false -> "해제 보고"
                null -> "확인 안 됨"
            }, valueColor = if (snap.locked == true) CoolBlue else PrimaryText, showDivider = true)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FleetGrantedScopes(scopes: List<String>) {
    if (scopes.isEmpty()) {
        DetailRow("부여된 권한", "미확인", valueColor = SecondaryText)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("부여된 권한", style = MaterialTheme.typography.bodyMedium, color = SecondaryText)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val pill = RoundedCornerShape(999.dp)
            for (scope in scopes) {
                val required = scope == "vehicle_device_data" || scope == "vehicle_location" || scope == "vehicle_cmds"
                Text(
                    scope,
                    modifier = Modifier
                        .background(if (required) AppSuccessColor.copy(alpha = 0.14f) else Elevated, pill)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (required) AppSuccessColor else SecondaryText,
                )
            }
        }
        if ("vehicle_location" !in scopes) {
            StatusBadge("vehicle_location 누락 · Tesla 재로그인 필요", Coral)
        }
    }
}

@Composable
private fun DiagnosticServiceStatus(state: DiagnosticState, serviceOwned: Boolean, actions: AppActions) {
    var expanded by remember { mutableStateOf(false) }
    AppSection("근접·Fleet 음성 서비스") {
        val service = vehicleServicePresentation(state)
        StatusBadge(service.title, relayColor(homeRelayPresentation(state, service)))
        service.description?.let { Text(it, color = SecondaryText, style = MaterialTheme.typography.bodyMedium) }
        service.frunkDescription?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        service.preferenceDescription?.let { Text(it, color = Coral, style = MaterialTheme.typography.bodyMedium) }
        if (serviceOwned) ServicePermissionWarning(state)
        if (productCleanupUncertain(state)) {
            Text("자원 정리 불명 · 예약 유지 · 앱 프로세스 재시작 필요", color = MaterialTheme.colorScheme.error)
        }
        if (serviceOwned) {
            OutlinedButton(
                onClick = { actions.setVehicleServiceEnabled(false) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("서비스 끄기") }
        }
        if (state.fleet.reason != null || state.productVoice.reason != null) {
            AppDisclosure(
                expanded = expanded,
                expandLabel = "서비스 진단 상세 보기",
                collapseLabel = "서비스 진단 상세 접기",
                onToggle = { expanded = !expanded },
            ) {
                state.fleet.reason?.let { DetailRow("Fleet 차단·종료 근거", it, technical = true) }
                state.productVoice.reason?.let { DetailRow("제품 음성 차단·종료 근거", it, technical = true) }
            }
        }
    }
}

@Composable
private fun DiagnosticPendingAction(
    state: DiagnosticState,
    support: SpeechProbeState,
    trial: SpeechTrialState,
    actions: AppActions,
    job: DiagnosticJob?,
) {
    when {
        trial.active -> if (job != DiagnosticJob.SPEECH) SpeechStopActions(trial, actions)
        state.sessionId != null -> if (job != DiagnosticJob.MICROPHONE) {
            DiagnosticStopButton("진행 중인 세션 중지", actions.stopSession)
        }
        support.status == SpeechProbeStatus.RUNNING -> if (job != DiagnosticJob.SPEECH) {
            DiagnosticStopButton("지원 조회 취소", actions.cancelSupport)
        }
    }
}

@Composable
private fun DiagnosticStopButton(label: String, stop: () -> Unit) {
    OutlinedButton(onClick = stop, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(label)
    }
}

private fun supportCleanupUncertain(support: SpeechProbeState) =
    support.reason == "DESTROY_FAILED" || support.reason == "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED"

private fun koreanModelReady(support: SpeechProbeState) =
    support.status == SpeechProbeStatus.COMPLETE && support.metadata?.koKrInstalled == true

private fun speechCleanupUncertain(trial: SpeechTrialState) =
    trial.reason?.contains("RESTART_REQUIRED") == true ||
        (!trial.active && trial.status != SpeechTrialStatus.IDLE && (!trial.outputReleased || !trial.audioFocusReleased))

private fun supportQueryBlockedReason(
    state: DiagnosticState,
    support: SpeechProbeState,
    trial: SpeechTrialState,
): String? = when {
    supportCleanupUncertain(support) || speechCleanupUncertain(trial) -> "진단 자원 정리 실패 · 앱 프로세스 재시작 필요"
    state.vehicleVin.status == VehicleVinStatus.SAVING -> "VIN 저장이 끝난 뒤 지원 조회를 시작하세요."
    state.serviceActive -> "홈에서 차량 음성 서비스를 먼저 꺼 주세요."
    trial.active || state.speechDiagnosticActive -> "음성 진단을 먼저 취소하세요."
    state.sessionId != null -> "진행 중인 마이크·진단을 먼저 중지하세요."
    else -> null
}

@Composable
private fun SpeechSupportAutoQuery(
    microphonePermission: Boolean,
    status: SpeechProbeStatus,
    blocked: String?,
    query: () -> Unit,
) {
    val owner = LocalLifecycleOwner.current
    val currentQuery by rememberUpdatedState(query)
    var resumed by remember(owner) { mutableStateOf(false) }
    var attempted by remember(owner) { mutableStateOf(false) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_DESTROY -> {
                    resumed = false
                    attempted = false
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(resumed, blocked, microphonePermission) {
        if (resumed && blocked == null &&
            (!attempted || (status == SpeechProbeStatus.PERMISSION_REQUIRED && microphonePermission))
        ) {
            attempted = true
            if (status != SpeechProbeStatus.RUNNING) currentQuery()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeechDiagnostics(
    state: DiagnosticState,
    support: SpeechProbeState,
    trial: SpeechTrialState,
    actions: AppActions,
    supportBlocked: String?,
) {
    var selectedMode by remember { mutableStateOf(SpeechTrialMode.TTS_PCM) }
    var supportDetailsExpanded by remember { mutableStateOf(false) }
    var conditionsExpanded by remember { mutableStateOf(false) }
    val cleanupUncertain = speechCleanupUncertain(trial)
    val expected = selectedMode.phrasesFor(state.wakeWord.phrases)
    val canStartTrial = koreanModelReady(support) &&
        state.microphonePermission &&
        !trial.active &&
        !state.speechDiagnosticActive &&
        !state.serviceActive &&
        state.sessionId == null

    AppSection("현재 상태") {
        DetailRow("온디바이스 한국어 지원", support.status.label)
        if (support.status == SpeechProbeStatus.COMPLETE) {
            Text(if (koreanModelReady(support)) "한국어 모델 설치 확인" else "한국어 모델 설치 확인 안 됨")
        }
        DetailRow(
            "음성 시험",
            if (cleanupUncertain) "자원 정리 불명 · 앱 프로세스 재시작 필요" else trial.status.label,
        )
        if (!state.microphonePermission) Text("마이크 권한이 필요합니다.", color = AppWarningColor)
        if (cleanupUncertain || supportCleanupUncertain(support)) {
            Text("새 음성 시험을 시작하려면 앱 프로세스를 재시작하세요.", color = MaterialTheme.colorScheme.error)
        }
    }

    if (trial.active) {
        trial.phrases?.let { Text("이번 시험 문장: ${it.displaySentence}") }
        SpeechStopActions(trial, actions)
    } else {
        SpeechSupportAction(support, supportBlocked, actions)
        AppSection("시험 입력") {
            if (!state.microphonePermission) {
                OutlinedButton(
                    onClick = { actions.requestPermission(Manifest.permission.RECORD_AUDIO) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("마이크 권한 요청") }
            }
            FlowRow(
                modifier = Modifier.selectableGroup(),
                maxItemsInEachRow = 2,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                trialModes.forEach { mode ->
                    FilterChip(
                        selected = selectedMode == mode,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { role = Role.RadioButton },
                        onClick = { selectedMode = mode },
                        label = { Text(modeChipLabel(mode)) },
                    )
                }
            }
            if (expected != null) Text("시험 문장: ${expected.displaySentence}")
            else Text("설정에서 호출어를 확인해 주세요.", color = MaterialTheme.colorScheme.error)
            Text("실제 차량 명령은 전송하지 않습니다.")
            Button(
                onClick = { actions.startTrial(selectedMode) },
                enabled = canStartTrial && !cleanupUncertain && expected != null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("선택한 입력으로 진단 시작") }
            if (!canStartTrial && !cleanupUncertain) {
                Text(trialStartBlockedReason(state, support, trial), style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    SpeechResult(trial, state.speechDiagnosticActive)
    AppDisclosure(
        expanded = supportDetailsExpanded,
        expandLabel = "지원 상세 보기",
        collapseLabel = "지원 상세 접기",
        onToggle = { supportDetailsExpanded = !supportDetailsExpanded },
    ) {
        SupportDetails(support)
    }
    AppDisclosure(
        expanded = conditionsExpanded,
        expandLabel = "입력 조건 보기",
        collapseLabel = "입력 조건 접기",
        onToggle = { conditionsExpanded = !conditionsExpanded },
    ) {
        Text(
            selectedModeDescription(trial.mode?.takeIf { trial.active } ?: selectedMode),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun SpeechSupportAction(support: SpeechProbeState, blocked: String?, actions: AppActions) {
    if (support.status == SpeechProbeStatus.RUNNING) {
        DiagnosticStopButton("지원 조회 취소", actions.cancelSupport)
    } else {
        AppSection("한국어 지원 조회") {
            OutlinedButton(
                onClick = actions.querySupport,
                enabled = blocked == null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(if (support.status == SpeechProbeStatus.COMPLETE) "한국어 지원 다시 확인" else "한국어 지원 확인") }
            Text(blocked ?: "지원 확인은 마이크 녹음이나 차량 제어를 시작하지 않습니다.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SpeechStopActions(trial: SpeechTrialState, actions: AppActions) {
    AppSection("진행 중인 음성 시험") {
        if (trial.status == SpeechTrialStatus.CAPTURING) {
            Button(onClick = actions.finishCapture, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("입력 종료")
            }
        }
        DiagnosticStopButton("음성 진단 취소", actions.cancelTrial)
    }
}

@Composable
private fun ColumnScope.SupportDetails(support: SpeechProbeState) {
    DetailRow("온디바이스 서비스", when (support.available) { true -> "있음"; false -> "없음"; null -> "미확인" })
    support.metadata?.let { metadata ->
        DetailRow("ko-KR 설치 완료", reported(metadata.koKrInstalled))
        DetailRow("ko-KR 다운로드 대기", reported(metadata.pending.exactKoKr))
        DetailRow("ko-KR 다운로드 가능·미설치", reported(metadata.downloadable.exactKoKr))
        DetailRow("ko-KR 온라인", reported(metadata.online.exactKoKr))
    }
    support.reason?.let { DetailRow("진단 코드", it) }
}

@Composable
private fun SpeechResult(trial: SpeechTrialState, speechDiagnosticActive: Boolean) {
    var detailsExpanded by remember { mutableStateOf(false) }
    AppSection("결과 요약") {
        if (trial.status == SpeechTrialStatus.IDLE) {
            Text("시험 전입니다. 입력을 선택한 뒤 시작하세요.", style = MaterialTheme.typography.bodyMedium)
        } else {
            DetailRow("최종 결과 수신", if (trial.finalReceived) "예" else "아니오")
            DetailRow("시험 문장 일치", when (trial.phraseMatched) { true -> "예"; false -> "아니오"; null -> "미판정" })
            DetailRow("호출어·명령 판정", commandDecisionLabel(trial.decision))
            DetailRow("로컬 dry-run", dryRunResultLabel(trial.commandResult))
            DetailRow("음성 안내", speechResponseLabel(trial.responseStatus))
            Text("차량 전송 안 함", style = MaterialTheme.typography.bodyMedium)
            AppDisclosure(
                expanded = detailsExpanded,
                expandLabel = "결과 상세 보기",
                collapseLabel = "결과 상세 접기",
                onToggle = { detailsExpanded = !detailsExpanded },
            ) {
                trial.transcript?.let { TranscriptRows(it) }
                trial.shadow?.let { ShadowRows(it) }
                DetailRow("입력 경로", trial.mode?.label ?: "미선택")
                DetailRow("진단 코드", trial.reason ?: "없음", technical = true)
                DetailRow("오디오 예약", speechDiagnosticActive.toString())
            }
        }
    }
}

@Composable
private fun TranscriptRows(transcript: SttTranscript) {
    if (transcript.candidates.isEmpty()) {
        DetailRow("인식 후보", "후보 없음")
    } else {
        transcript.candidates.forEachIndexed { index, candidate ->
            DetailRow("후보 ${index + 1}", "${transcriptText(candidate.text)} · ${transcriptScoreLabel(candidate.confidence)}")
        }
    }
}

private fun transcriptText(text: String) = if (text.isEmpty()) "(빈 문자열)" else "\"$text\""

@Composable
private fun ShadowRows(shadow: ShadowTranscript) {
    DetailRow("제품 모델 비교 인식", "sherpa-onnx · 이 진단 결과로 차량을 제어하지 않음")
    DetailRow("로컬 인식 원문", when {
        shadow.failure != null -> "결과 없음 · ${shadow.failure}"
        else -> shadow.text?.let(::transcriptText) ?: "결과 없음"
    })
    DetailRow("로컬 호출어·명령 판정", commandDecisionLabel(shadow.decision))
    DetailRow("로컬 처리 시간", "모델 로드 ${shadowMs(shadow.loadMs)} · 인식 ${shadowMs(shadow.decodeMs)}")
}

private fun shadowMs(ms: Long?) = ms?.let { "$it ms" } ?: "측정 안 됨"

private fun transcriptScoreLabel(score: Float?) = when {
    score == null -> "점수 없음"
    score.isFinite() && score > 0f -> String.format(Locale.ROOT, "점수 %.4f", score)
    else -> "점수 미제공(원값 $score)"
}

@Composable
private fun MicrophoneDiagnostics(state: DiagnosticState, actions: AppActions) {
    var detailsExpanded by remember { mutableStateOf(false) }
    val active = state.sessionId != null
    val busy = state.speechDiagnosticActive || state.serviceActive

    AppSection("현재 상태") {
        DetailRow("세션", state.session)
        if (!state.microphonePermission) Text("마이크 권한이 필요합니다.", color = AppWarningColor)
        if (state.silenced == true) Text("마이크 입력이 음소거되었습니다.", color = AppWarningColor)
        if (!active && busy) Text("진행 중인 다른 진단이나 서비스를 먼저 종료하세요.", color = AppWarningColor)
    }
    if (active) {
        DiagnosticStopButton("진단 세션 즉시 종료", actions.stopSession)
    } else if (!state.microphonePermission) {
        OutlinedButton(
            onClick = { actions.requestPermission(Manifest.permission.RECORD_AUDIO) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("마이크 권한 요청") }
    } else {
        Button(
            onClick = actions.startMicrophone,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("수동 마이크 10초 시험 시작") }
    }
    AppSection("결과") {
        DetailRow("최근 종료 사유", state.stopReason)
        DetailRow("마이크 입력", if (state.samples > 0) "샘플 수신 기록 있음" else "수신된 샘플 없음")
    }
    AppDisclosure(
        expanded = detailsExpanded,
        expandLabel = "측정 상세 보기",
        collapseLabel = "측정 상세 접기",
        onToggle = { detailsExpanded = !detailsExpanded },
    ) {
        DetailRow("세션 ID", state.sessionId?.toString() ?: "없음")
        DetailRow("실제 읽은 샘플", state.samples.toString())
        DetailRow("RMS (0~1)", String.format(Locale.ROOT, "%.5f", state.rms))
        DetailRow("silenced", state.silenced?.toString() ?: "구성 콜백 미확인")
    }
}

@Composable
private fun EventDiagnostics(state: DiagnosticState, actions: AppActions) {
    var eventsExpanded by remember { mutableStateOf(false) }
    var logExpanded by remember { mutableStateOf(false) }
    val status = state.fieldLog
    AppSection("현재 상태") {
        DetailRow("서비스·진단 로그 파일", fieldLogStateLabel(status))
        if (status.failed) {
            Text(fieldLogFailureLabel(status), color = MaterialTheme.colorScheme.error)
        }
    }
    OutlinedButton(
        onClick = actions.refresh,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) { Text("상태 새로고침") }
    AppSection("결과") {
        Text(if (state.events.isEmpty()) "표시할 RAM 이벤트가 없습니다." else "최근 비민감 이벤트 ${state.events.size}건")
        DetailRow("이번 프로세스 확정 기록", "${status.written}건")
        DetailRow("유실 기록", "${status.dropped}건")
    }
    if (state.events.isNotEmpty()) {
        AppDisclosure(
            expanded = eventsExpanded,
            expandLabel = "최근 이벤트 상세 보기",
            collapseLabel = "최근 이벤트 상세 접기",
            onToggle = { eventsExpanded = !eventsExpanded },
        ) {
            RelayPanel {
                state.events.forEachIndexed { index, event ->
                    if (index > 0) RelayDivider(start = 14)
                    DiagnosticEventRow(event)
                }
            }
        }
    }
    AppDisclosure(
        expanded = logExpanded,
        expandLabel = "로그 파일 상세 보기",
        collapseLabel = "로그 파일 상세 접기",
        onToggle = { logExpanded = !logExpanded },
    ) {
        DetailRow("저장 위치", status.path)
        DetailRow("크기 / 상한", "${mebibytes(status.fileBytes)} / ${mebibytes(status.limitBytes)}")
        DetailRow("대기 기록", "${status.pending}건")
        DetailRow("거부 코드", "${status.rejected}건")
    }
}

private const val EVENT_SEPARATOR = " ms · "
private val eventFailureToken = Regex("(?:^|_)(?:FAILED|BLOCKED|DENIED|ERROR)(?:_|$)")

@Composable
private fun DiagnosticEventRow(event: String) {
    val elapsed = event.substringBefore(EVENT_SEPARATOR, "").toLongOrNull()
    val code = if (elapsed != null) event.substringAfter(EVENT_SEPARATOR) else event
    val dotColor = when {
        eventFailureToken.containsMatchIn(code) -> Coral
        code == "FLEET_ON" || code == "SIGNED_IN" || code.endsWith("_SIGNED_IN") -> AppSuccessColor
        code == "PROXIMITY_ENTER" -> CoolBlue
        else -> when (code.substringAfterLast('_')) {
            "ACKNOWLEDGED", "ACCEPTED" -> AppSuccessColor
            "CONNECTED" -> CoolBlue
            else -> SecondaryText
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.padding(top = 6.dp).size(7.dp).background(dotColor, CircleShape))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(code, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = PrimaryText)
            if (elapsed != null) {
                Text("$elapsed ms", style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace, color = SecondaryText)
            }
        }
    }
}

private fun fieldLogStateLabel(status: FieldLogStatus) = when (status.health) {
    FieldLogHealth.OK -> "기록 중"
    FieldLogHealth.LIMIT_REACHED -> "상한 도달 · 기록 중단"
    FieldLogHealth.QUEUE_OVERFLOW -> "대기 큐 초과 · 기록 중단"
    FieldLogHealth.WRITE_FAILED -> "쓰기 실패 · 기록 중단"
}

private fun fieldLogFailureLabel(status: FieldLogStatus) = when (status.failureCode) {
    FieldLogFailureCode.OPEN_FAILED -> "파일을 열 수 없음 · OPEN_FAILED"
    FieldLogFailureCode.WRITE_FAILED -> "파일 쓰기 실패 · WRITE_FAILED"
    FieldLogFailureCode.SYNC_FAILED -> "디스크 동기화 실패 · SYNC_FAILED"
    FieldLogFailureCode.LIMIT_REACHED -> "2 MiB 상한 도달 · LIMIT_REACHED"
    FieldLogFailureCode.QUEUE_OVERFLOW -> "대기 큐 초과 · QUEUE_OVERFLOW"
    else -> "알 수 없는 실패"
}

private fun mebibytes(bytes: Long) = String.format(Locale.US, "%.2f MiB", bytes / 1048576.0)
private fun reported(value: Boolean) = if (value) "보고됨" else "보고되지 않음"

private fun commandDecisionLabel(decision: SpeechCommandDecision?) = when (decision) {
    null -> "확인 안 됨 · 판정 없음"
    SpeechCommandDecision.WAKE_MISSING -> "설정한 호출어 불일치"
    SpeechCommandDecision.COMMAND_MISSING -> "명령 없음"
    SpeechCommandDecision.COMMAND_UNSUPPORTED -> "허용 문장 아님"
    SpeechCommandDecision.COMMAND_CANCELED -> "취소·부정 거절"
    SpeechCommandDecision.FRUNK_OPEN_CANDIDATE -> "명령 후보 (전송 안 함)"
}

private fun dryRunResultLabel(result: DiagnosticCommandResult) = when (result) {
    DiagnosticCommandResult.NOT_ATTEMPTED -> "처리 전"
    DiagnosticCommandResult.REJECTED -> "거절 · 실행 안 함"
    DiagnosticCommandResult.CANCELED -> "취소 · 실행 안 함"
    DiagnosticCommandResult.EXPIRED -> "만료 · 실행 안 함"
    DiagnosticCommandResult.PROCESSED -> "로컬 처리됨 · 차량 승인 아님"
    DiagnosticCommandResult.UNKNOWN -> "결과 불명 · 재시도 안 함"
}

private fun speechResponseLabel(status: SpeechResponseStatus) = when (status) {
    SpeechResponseStatus.NOT_STARTED -> "시작 전"
    SpeechResponseStatus.INITIALIZING -> "한국어 오프라인 음성 준비 중"
    SpeechResponseStatus.SPEAKING -> "음성 안내 중"
    SpeechResponseStatus.COMPLETE -> "음성 안내 완료"
    SpeechResponseStatus.FAILED -> "음성 안내 실패"
    SpeechResponseStatus.CANCELED -> "음성 안내 취소됨"
    SpeechResponseStatus.EXPIRED -> "만료로 음성 안내 중단"
    SpeechResponseStatus.SKIPPED -> "입력 해제 미확인 · 안내 안 함"
}

private fun modeChipLabel(mode: SpeechTrialMode) = when (mode) {
    SpeechTrialMode.TTS_PCM -> "합성 음성"
    SpeechTrialMode.SILENT_PCM -> "무음 대조"
    SpeechTrialMode.DIRECT_MIC -> "직접 마이크"
    SpeechTrialMode.BUFFERED_PCM -> "녹음 후 PCM"
}

private fun selectedModeDescription(mode: SpeechTrialMode) = when (mode) {
    SpeechTrialMode.TTS_PCM -> "합성 파일을 Android 온디바이스 STT로 인식합니다."
    SpeechTrialMode.SILENT_PCM -> "무음 입력 대조 시험입니다."
    SpeechTrialMode.DIRECT_MIC -> "최대 10초 PCM 캡처 후 마이크를 해제하고 인식합니다."
    SpeechTrialMode.BUFFERED_PCM -> "녹음 후 PCM을 전달해 인식합니다."
}

private fun trialStartBlockedReason(
    state: DiagnosticState,
    support: SpeechProbeState,
    trial: SpeechTrialState,
) = when {
    trial.reason?.contains("RESTART_REQUIRED") == true -> "자원 정리 실패가 남아 앱 재시작이 필요합니다"
    support.reason == "DESTROY_FAILED" || support.reason == "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED" ->
        "진단 자원 정리 실패 · 앱 프로세스 재시작 필요"
    state.serviceActive -> "홈에서 차량 음성 서비스를 먼저 꺼 주세요"
    trial.active -> "진행 중인 음성 시험을 먼저 취소하거나 종료하세요"
    state.speechDiagnosticActive -> "음성 진단 오디오 예약이 남아 있습니다"
    state.sessionId != null -> "기존 마이크 세션이 점유 중입니다"
    support.status != SpeechProbeStatus.COMPLETE -> "먼저 지원 조회를 완료하세요"
    support.metadata?.koKrInstalled != true -> "정확한 ko-KR 설치 보고가 필요합니다"
    !state.microphonePermission -> "마이크 권한이 필요합니다"
    else -> "현재 시작할 수 없습니다"
}
