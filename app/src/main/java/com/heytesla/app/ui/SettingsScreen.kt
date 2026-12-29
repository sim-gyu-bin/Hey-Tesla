package com.heytesla.app.ui

import android.Manifest
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.heytesla.app.BuildConfig
import com.heytesla.app.DiagnosticState
import com.heytesla.app.vehicle.key.VehicleVinState
import com.heytesla.app.vehicle.key.VehicleVinStatus

private enum class SettingsDetail { VEHICLE, PERMISSIONS, VOICE, APP }

@Composable
internal fun SettingsScreen(
    state: DiagnosticState,
    actions: AppActions,
    onOpenDiagnostics: () -> Unit,
    onOpenKeyRegistration: () -> Unit,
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
        val serviceOwned = state.bleDetectionEnabled || state.bleFieldBusy()
        if (serviceOwned || presentation.error || state.teslaKeyDiagnosticActive ||
            presentation.kind == VehicleServiceStatus.MICROPHONE_REQUIRED
        ) {
            Text(presentation.title, style = MaterialTheme.typography.titleMedium,
                color = if (presentation.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            presentation.description?.let { RowNote(it) }
            presentation.frunkDescription?.let { RowNote(it) }
            presentation.preferenceDescription?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (serviceOwned || state.teslaKeyDiagnosticActive) {
                OutlinedButton(
                    onClick = if (serviceOwned) ({ actions.setVehicleServiceEnabled(false) }) else actions.cancelTeslaKey,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (serviceOwned) "서비스 끄기" else "차량 키 진단 취소") }
            }
        }
        if (serviceOwned) ServicePermissionWarning(state)
        if (state.sessionId != null) {
            OutlinedButton(onClick = actions.stopSession, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("진행 중인 세션 중지")
            }
        }
        val version = "${BuildConfig.VERSION_NAME} (빌드 ${BuildConfig.VERSION_CODE})"
        Column {
            SectionHeader("준비 설정")
            RelayPanel {
                AppRow("차량", when (state.associationCount) {
                    0 -> "시스템 등록 필요"
                    1 -> "시스템 등록됨"
                    else -> "시스템 등록 1대 필요"
                }, AppSymbol.VEHICLE, expanded = expanded == SettingsDetail.VEHICLE,
                    onClick = { toggle(SettingsDetail.VEHICLE) })
                if (expanded == SettingsDetail.VEHICLE) {
                    RelayDivider(start = 14)
                    SettingsDetailContent {
                        Text("시스템 차량 등록", style = MaterialTheme.typography.titleMedium)
                        VehicleDetail(state.associationCount, state.vehicleVin,
                            actions.vehicleVinChangeBlockedReason(), actions.associateVehicle)
                    }
                    RelayDivider(start = 14)
                    SettingsDetailContent { VehicleVinSection(state.vehicleVin, actions) }
                    RelayDivider(start = 14)
                    AppRow("차량에 앱 키 등록", "키카드로 직접 승인", AppSymbol.VEHICLE,
                        onClick = onOpenKeyRegistration)
                }
                RelayDivider()
                AppRow("권한·기본 비서", "${permissionMenuSummary(state)} · " +
                    if (state.assistant) "Hey Tesla 선택됨" else "기본 비서 선택 필요",
                    AppSymbol.PERMISSIONS, expanded = expanded == SettingsDetail.PERMISSIONS,
                    onClick = { toggle(SettingsDetail.PERMISSIONS) })
                if (expanded == SettingsDetail.PERMISSIONS) {
                    RelayDivider(start = 14)
                    PermissionDetail(state, actions)
                    AssistantDetail(state.assistant, actions)
                }
                RelayDivider()
                AppRow("음성 프렁크",
                    if (state.productVoiceConsentSaveFailed) "동의 저장 실패 · 상태 확인 필요"
                    else if (state.productVoiceConsent) "동의됨 · 실행 상태와 별개" else "미동의",
                    AppSymbol.ASSISTANT, expanded = expanded == SettingsDetail.VOICE,
                    onClick = { toggle(SettingsDetail.VOICE) })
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
                                value = enabled, enabled = !state.productHapticsPending,
                                role = Role.Switch, onValueChange = actions.setProductHaptics,
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("무터치 진동 안내", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            Switch(checked = enabled, onCheckedChange = null, enabled = !state.productHapticsPending)
                        }
                        RowNote("짧게 한 번은 말할 준비, 두 번은 다시 말하기입니다. 진동이 끝난 뒤 말해 주세요.")
                        RowNote("길게 한 번은 차량 응답, 두 번은 실패입니다. 실제로 열렸는지는 직접 확인하세요.")
                        if (state.productHapticsPreferenceFailed) {
                            Text("진동 설정을 읽거나 저장하지 못했어요. 다시 시도해 주세요.",
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            SectionHeader("앱·진단")
            RelayPanel {
                AppRow("앱 정보", version, AppSymbol.INFO, expanded = expanded == SettingsDetail.APP,
                    onClick = { toggle(SettingsDetail.APP) })
                if (expanded == SettingsDetail.APP) {
                    AppRow("앱 권한 설정", "시스템 앱 설정 열기", AppSymbol.INFO,
                        onClick = { actions.openSystemSettings(appSettings) })
                }
                RelayDivider()
                AppRow("개발자 진단", "음성·차량·마이크·이벤트", AppSymbol.DIAGNOSTICS, onClick = onOpenDiagnostics)
            }
        }
    }
}

@Composable
private fun SettingsDetailContent(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun VehicleDetail(
    associationCount: Int,
    vinState: VehicleVinState,
    blocked: String?,
    onAssociate: () -> Unit,
) {
    if (associationCount != 0) {
        RowNote(if (associationCount == 1) "시스템 차량 등록됨 · 앱 키 인증과 별개"
            else "시스템에 여러 대가 등록돼 있어요. 이 앱은 한 대만 사용합니다.")
        return
    }
    Text(
        text = "시스템 기기 선택 화면에서 차량 등록을 직접 승인합니다.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Button(
        onClick = onAssociate,
        enabled = vinState.status == VehicleVinStatus.READY && blocked == null,
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        Text("차량 선택 시작")
    }
    Text(
        text = "명시적으로 등록한 공통 VIN으로 차량을 선택합니다. 시스템 등록은 앱 키 인증·차량 제어 가능을 뜻하지 않습니다.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    blocked?.let { Text(vehicleVinBlockedLabel(it), color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun PermissionDetail(
    state: DiagnosticState,
    actions: AppActions,
) {
    PermissionRow(
        title = "음성 대기·수동 마이크 진단",
        granted = state.microphonePermission,
        requestPermission = Manifest.permission.RECORD_AUDIO,
        actions = actions,
    )
    PermissionRow(
        title = "Bluetooth 연결 및 상태",
        granted = state.bluetoothPermission,
        requestPermission = Manifest.permission.BLUETOOTH_CONNECT,
        actions = actions,
    )
    PermissionRow(
        title = "Bluetooth 차량 감지 스캔",
        granted = state.bluetoothScanPermission,
        requestPermission = Manifest.permission.BLUETOOTH_SCAN,
        actions = actions,
    )
    PermissionRow(
        title = "Bluetooth 차량 감지의 정확한 위치",
        granted = state.locationPermission,
        requestPermission = Manifest.permission.ACCESS_FINE_LOCATION,
        actions = actions,
    )
    PermissionRow(
        title = "서비스·진단 알림",
        granted = state.notificationPermission,
        requestPermission = Manifest.permission.POST_NOTIFICATIONS,
        actions = actions,
    )
    AppRow(
        title = "Bluetooth 설정",
        subtitle = if (state.bluetooth) "켜져 있음" else "꺼져 있거나 상태 확인 불가",
        symbol = AppSymbol.BLUETOOTH,
        onClick = { actions.openSystemSettings(Settings.ACTION_BLUETOOTH_SETTINGS) },
    )
    AppRow(
        title = "시스템 위치 서비스",
        subtitle = if (state.locationEnabled) "켜짐" else "꺼짐 · 차량 감지 시작 불가",
        symbol = AppSymbol.PERMISSIONS,
        onClick = { actions.openSystemSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS) },
    )
    SettingsDetailContent {
        RowNote("정확한 위치 권한은 Bluetooth 차량 감지에 사용합니다. 좌표·거리·방향 안내는 제공하지 않습니다.")
    }
}

@Composable
private fun AssistantDetail(assistant: Boolean, actions: AppActions) {
    AppRow(
        title = "기본 디지털 비서 설정",
        subtitle = if (assistant) "기존 비서를 대체 중" else "현재 기본 비서 아님",
        symbol = AppSymbol.ASSISTANT,
        onClick = { actions.openSystemSettings(Settings.ACTION_VOICE_INPUT_SETTINGS) },
    )
    SettingsDetailContent {
        RowNote(
            if (assistant) {
                "연결 기반 음성 대기에 사용합니다. 일반 비서 인식은 제공하지 않습니다. 필요하면 시스템 설정에서 이전 비서를 직접 복원하세요."
            } else {
                "음성 대기에는 Hey Tesla를 직접 선택해야 하며 기존 비서를 대체합니다. 선택만으로 음성 프렁크에 동의한 것은 아닙니다. 일반 비서 인식은 제공하지 않습니다."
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
    val granted = (if (state.microphonePermission) 1 else 0) +
        (if (state.bluetoothPermission) 1 else 0) +
        (if (state.bluetoothScanPermission) 1 else 0) +
        (if (state.locationPermission) 1 else 0) +
        (if (state.notificationPermission) 1 else 0)
    return when (granted) {
        5 -> "모두 허용됨"
        0 -> "허용 필요"
        else -> "허용 $granted/5"
    }
}

/** Opening a dialog, restoring ON, or selecting the assistant never grants consent. */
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
            "음성 동의 설정을 저장하지 못했어요. 철회 요청으로 현재 음성·명령은 중지됐지만, 다음 실행 전 저장 상태를 다시 확인해 주세요.",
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
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("마이크 권한과 기본 비서 직접 선택 후, 차량 연결·앱 키 인증·신선한 P가 확인되는 동안 마이크로 음성을 대기합니다. 잠금·주머니 안에서도 대기할 수 있습니다.")
                    Text("인증된 차량 상태가 수면 중이면 접근 회차당 BLE 깨우기를 1회 시도합니다. 상태 미확인에는 깨우지 않으며 차량 전력 사용이 늘 수 있습니다. 깨움 응답만으로 기상이나 P를 확정하지 않습니다.")
                    Text("명령이 인정되면 오디오를 해제하고 신선한 P를 다시 확인한 뒤 프렁크 열기를 한 번 요청합니다. 인식이나 전송은 실제 열림이 아닙니다.")
                    Text("타인의 말이나 재생음도 인식할 수 있습니다. 음성은 화자 인증이 아닙니다.")
                    Text("P가 아니거나 상태를 확인할 수 없으면 음성을 중지합니다. 기어 조회에 통신 지연이 있어 즉시 중지는 보장하지 않습니다.")
                    Text("별도로 API 키를 등록하면 온라인에서 짧은 발화와 호출어를 OpenAI에 전송합니다. 주변 대화나 거절된 발화도 포함될 수 있습니다. 키가 없거나 통신할 수 없으면 기기에서 인식합니다.")
                    Text("개발 확인용 인식 텍스트와 종료 결과는 앱 내부 백업 제외 영역에 자동 보관하고 홈에 최근 결과를 표시합니다. 제품 음성 파일이나 일반 로그에 원문은 남기지 않습니다. 직접 시작하는 개발자 음성 진단의 저장 정책과는 별개입니다.")
                    Text("동의는 다음 새 차량 접근부터 적용됩니다. 현재 접근을 자동으로 다시 시작하지 않습니다. 서비스 OFF 또는 동의 철회는 언제든 가능합니다.")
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
