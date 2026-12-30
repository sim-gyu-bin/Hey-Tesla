package com.heytesla.app.ui

import android.Manifest
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.heytesla.app.BuildConfig
import com.heytesla.app.DiagnosticState
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.vehicle.key.VehicleVinStatus

private enum class SettingsDetail { VEHICLE, PERMISSIONS, VOICE, APP }

@Composable
internal fun SettingsScreen(
    state: DiagnosticState,
    actions: AppActions,
    onOpenDiagnostics: () -> Unit,
) {
    var expanded by remember { mutableStateOf<SettingsDetail?>(null) }
    val appSettings = Settings.ACTION_APPLICATION_DETAILS_SETTINGS

    fun toggle(detail: SettingsDetail) {
        expanded = if (expanded == detail) null else detail
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val presentation = vehicleServicePresentation(state)
        val serviceOwned = state.serviceEnabled || state.serviceActive
        if (serviceOwned || presentation.error || presentation.kind == VehicleServiceStatus.MICROPHONE_REQUIRED) {
            Text(
                presentation.title,
                style = MaterialTheme.typography.titleMedium,
                color = if (presentation.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            presentation.description?.let { RowNote(it) }
            presentation.frunkDescription?.let { RowNote(it) }
            presentation.preferenceDescription?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (serviceOwned) {
                OutlinedButton(
                    onClick = { actions.setVehicleServiceEnabled(false) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("서비스 끄기") }
            }
        }
        if (serviceOwned) ServicePermissionWarning(state)
        if (state.sessionId != null) {
            OutlinedButton(onClick = actions.stopSession, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("진행 중인 세션 중지")
            }
        }
        val version = "${BuildConfig.VERSION_NAME} (빌드 ${BuildConfig.VERSION_CODE})"
        val vehicleSummary = when {
            state.vehicleVin.status != VehicleVinStatus.READY -> "VIN 등록 필요"
            state.fleet.configStatus != FleetConfigStatus.READY -> "Fleet API 설정 필요"
            state.fleet.authStatus != FleetAuthStatus.SIGNED_IN -> "Tesla 로그인 필요"
            else -> "VIN · Fleet API 준비됨"
        }
        Column {
            SectionHeader("준비 설정")
            RelayPanel {
                AppRow(
                    "차량 · Fleet API",
                    vehicleSummary,
                    AppSymbol.VEHICLE,
                    expanded = expanded == SettingsDetail.VEHICLE,
                    onClick = { toggle(SettingsDetail.VEHICLE) },
                )
                if (expanded == SettingsDetail.VEHICLE) {
                    RelayDivider(start = 14)
                    SettingsDetailContent { VehicleVinSection(state.vehicleVin, actions) }
                    RelayDivider(start = 14)
                    FleetSettingsSection(state, actions)
                }
                RelayDivider()
                AppRow(
                    "권한·기본 비서",
                    "${permissionMenuSummary(state)} · " +
                        if (state.assistant) "Hey Tesla 선택됨" else "기본 비서 선택 필요",
                    AppSymbol.PERMISSIONS,
                    expanded = expanded == SettingsDetail.PERMISSIONS,
                    onClick = { toggle(SettingsDetail.PERMISSIONS) },
                )
                if (expanded == SettingsDetail.PERMISSIONS) {
                    RelayDivider(start = 14)
                    PermissionDetail(state, actions)
                    AssistantDetail(state.assistant, actions)
                }
                RelayDivider()
                AppRow(
                    "음성 프렁크",
                    if (state.productVoiceConsentSaveFailed) "동의 저장 실패 · 상태 확인 필요"
                    else if (state.productVoiceConsent) "동의됨 · 실행 상태와 별개" else "미동의",
                    AppSymbol.ASSISTANT,
                    expanded = expanded == SettingsDetail.VOICE,
                    onClick = { toggle(SettingsDetail.VOICE) },
                )
                if (expanded == SettingsDetail.VOICE) {
                    RelayDivider(start = 14)
                    SettingsDetailContent { ProductVoiceConsentSection(state, actions.setProductVoiceConsent) }
                    RelayDivider(start = 14)
                    WakeWordSection(state, actions)
                    RelayDivider(start = 14)
                    OpenAiKeySection(state, actions)
                    RelayDivider(start = 14)
                    SettingsDetailContent {
                        val enabled = state.productHapticsEnabled
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                                value = enabled,
                                enabled = !state.productHapticsPending,
                                role = Role.Switch,
                                onValueChange = actions.setProductHaptics,
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("무터치 진동 안내", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            Switch(checked = enabled, onCheckedChange = null, enabled = !state.productHapticsPending)
                        }
                        RowNote("처음 두 번 진동한 뒤 말해 주세요. 다시 들을 때는 진동하지 않습니다.")
                        RowNote("길게 한 번은 차량 응답, 두 번은 실패입니다. 실제로 열렸는지는 직접 확인하세요.")
                        if (state.productHapticsPreferenceFailed) {
                            Text(
                                "진동 설정을 읽거나 저장하지 못했어요. 다시 시도해 주세요.",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
            if (state.fleet.configStatus == FleetConfigStatus.READY) {
                state.fleet.usage?.let { usage ->
                    SectionHeader("Fleet API 사용량")
                    FleetUsageSummary(usage)
                }
            }
            SectionHeader("앱·진단")
            RelayPanel {
                AppRow(
                    "앱 정보",
                    version,
                    AppSymbol.INFO,
                    expanded = expanded == SettingsDetail.APP,
                    onClick = { toggle(SettingsDetail.APP) },
                )
                if (expanded == SettingsDetail.APP) {
                    AppRow(
                        "앱 권한 설정",
                        "시스템 앱 설정 열기",
                        AppSymbol.INFO,
                        onClick = { actions.openSystemSettings(appSettings) },
                    )
                }
                RelayDivider()
                AppRow("개발자 진단", "음성·Fleet 상태·마이크·이벤트", AppSymbol.DIAGNOSTICS, onClick = onOpenDiagnostics)
            }
        }
    }
}

@Composable
private fun SettingsDetailContent(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun PermissionDetail(state: DiagnosticState, actions: AppActions) {
    AppRow(
        title = "알림 접근 (Tesla 폰 키 감지)",
        subtitle = if (state.notificationListenerGranted) "허용됨 · BLE 스캔 없음" else "허용 필요 · 공식 앱 연결 알림 관찰",
        symbol = AppSymbol.PERMISSIONS,
        onClick = { actions.openSystemSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) },
    )
    PermissionRow(
        title = "음성 대기·수동 마이크 진단",
        granted = state.microphonePermission,
        requestPermission = Manifest.permission.RECORD_AUDIO,
        actions = actions,
    )
    PermissionRow(
        title = "서비스·진단 알림",
        granted = state.notificationPermission,
        requestPermission = Manifest.permission.POST_NOTIFICATIONS,
        actions = actions,
    )
    PermissionRow(
        title = "Bluetooth 검색·연결 (선택)",
        granted = state.bluetoothPermission && state.bluetoothScanPermission,
        requestPermission = Manifest.permission.BLUETOOTH_CONNECT,
        actions = actions,
    )
    SettingsDetailContent {
        RowNote("대기 중에는 스캔하지 않습니다. 명령을 확인한 뒤에만 차량을 검색하며, 권한이 없으면 Fleet API를 사용합니다.")
    }
}

@Composable
private fun AssistantDetail(assistant: Boolean, actions: AppActions) {
    AppRow(
        title = "기본 디지털 비서 설정",
        subtitle = if (assistant) "Hey Tesla 선택됨" else "현재 기본 비서 아님",
        symbol = AppSymbol.ASSISTANT,
        onClick = { actions.openSystemSettings(Settings.ACTION_VOICE_INPUT_SETTINGS) },
    )
    SettingsDetailContent {
        RowNote(
            if (assistant) {
                "화면 잠금·주머니 상태의 음성 대기에 사용합니다. 필요하면 시스템 설정에서 이전 비서를 복원하세요."
            } else {
                "백그라운드 음성 대기에는 Hey Tesla를 기본 비서로 직접 선택해야 합니다."
            },
        )
    }
}

@Composable
private fun RowNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean?,
    requestPermission: String,
    actions: AppActions,
) {
    AppRow(
        title = title,
        subtitle = when (granted) {
            true -> "허용됨"
            false -> "허용 필요 · 직접 승인"
            null -> "권한 확인 전 · 직접 확인"
        },
        symbol = AppSymbol.PERMISSIONS,
        onClick = {
            if (granted == true) actions.openSystemSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            else actions.requestPermission(requestPermission)
        },
    )
}

private fun permissionMenuSummary(state: DiagnosticState): String {
    val granted = (if (state.notificationListenerGranted) 1 else 0) +
        (if (state.microphonePermission) 1 else 0) +
        (if (state.notificationPermission) 1 else 0) +
        (if (state.bluetoothPermission && state.bluetoothScanPermission) 1 else 0)
    return when (granted) {
        4 -> "모두 허용됨"
        0 -> "허용 필요"
        else -> "허용 $granted/4"
    }
}

@Composable
private fun ProductVoiceConsentSection(state: DiagnosticState, onSetConsent: (Boolean) -> Unit) {
    var showConsent by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) showConsent = false
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    if (state.productVoiceConsentSaveFailed) {
        Text(
            "음성 동의 설정을 저장하지 못했어요. 현재 음성·명령은 중지됐으며 저장 상태를 다시 확인해 주세요.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
    OutlinedButton(
        onClick = { if (state.productVoiceConsent) onSetConsent(false) else showConsent = true },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Text(if (state.productVoiceConsent) "음성 동의 철회·중지" else "음성 프렁크 사용 안내")
    }
    if (showConsent && !state.productVoiceConsent) {
        AlertDialog(
            onDismissRequest = { showConsent = false },
            title = { Text("음성 프렁크 사용 동의") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("공식 Tesla 앱의 폰 키 연결이 감지되면 마이크 음성 대기를 시작합니다. 잠금·주머니 안에서도 대기할 수 있습니다.")
                    Text("통화가 끝나면 다시 듣습니다. 폰 키 연결이 유지되면 탑승 후에도 대기할 수 있습니다.")
                    Text("명령 확인 후에만 Bluetooth로 차량을 찾습니다. 연결 준비 실패 시 Fleet API로 전환하며 차량을 깨울 수 있습니다.")
                    Text("주차(P)를 확인한 뒤에만 개방을 요청합니다. 실제 열림은 직접 확인하세요.")
                    Text("타인의 말이나 재생음도 인식할 수 있습니다. 음성은 화자 인증이 아닙니다.")
                    Text("OpenAI API 키를 등록하면 온라인에서 짧은 발화를 OpenAI(gpt-live-transcribe)로 전송합니다. 음영 지역에서는 기기 로컬 모델로 전환됩니다.")
                    Text("개발 확인용 인식 텍스트는 앱 내부 백업 제외 영역에 자동 보관하고 홈에 최근 결과를 표시합니다. 서비스 OFF 또는 동의 철회는 언제든 가능합니다.")
                }
            },
            confirmButton = {
                TextButton(onClick = { showConsent = false; onSetConsent(true) }) { Text("동의하고 사용") }
            },
            dismissButton = {
                TextButton(onClick = { showConsent = false }) { Text("동의하지 않음") }
            },
        )
    }
}
