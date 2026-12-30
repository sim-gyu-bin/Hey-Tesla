package com.heytesla.app.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.boltfortesla.teslafleetsdk.TeslaFleetApi
import com.heytesla.app.DiagnosticState
import com.heytesla.app.fleet.FleetAuthStatus
import com.heytesla.app.fleet.FleetConfig
import com.heytesla.app.fleet.FleetConfigStatus
import com.heytesla.app.fleet.FleetSigningPem
import com.heytesla.app.fleet.FleetState

internal fun FleetState.signingKeyLabel(): String {
    val source = if (usingImportedKey) "공용 키(가져옴)" else "기기 기본 키"
    return "${publicKeyFingerprint ?: "미확인"} · $source"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun FleetSettingsSection(state: DiagnosticState, actions: AppActions) {
    val fleet = state.fleet
    val pending = fleet.configStatus == FleetConfigStatus.CHECKING || fleet.configStatus == FleetConfigStatus.SAVING
    var editing by remember { mutableStateOf(false) }

    val rowSubtitle = when {
        pending -> "설정 확인 중"
        fleet.configStatus == FleetConfigStatus.UNREADABLE -> "설정 복원 오류 · 재입력 필요"
        fleet.configStatus != FleetConfigStatus.READY -> "미설정 · OAuth 등록 필요"
        fleet.authStatus == FleetAuthStatus.SIGNED_IN -> "로그인됨 · ${fleet.domain.orEmpty()}"
        fleet.authStatus == FleetAuthStatus.EXPIRED_NEEDS_LOGIN -> "재로그인 필요 · ${fleet.domain.orEmpty()}"
        else -> "설정됨 · Tesla 로그인 필요"
    }
    AppRow(
        title = "Tesla Fleet API",
        subtitle = rowSubtitle,
        symbol = AppSymbol.VEHICLE,
        enabled = !pending,
        subtitleColor = if (fleet.configStatus == FleetConfigStatus.UNREADABLE ||
            fleet.authStatus == FleetAuthStatus.EXPIRED_NEEDS_LOGIN
        ) Coral else SecondaryText,
        onClick = { editing = true },
    )
    if (!editing) {
        if (fleet.writeFailed) {
            Text(
                "Fleet 설정 저장 실패 · 상태를 확인해 주세요.",
                Modifier.padding(horizontal = 14.dp),
                color = AppWarningColor,
            )
        }
        return
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // 민감 입력은 RAM 전용으로 보관하고 화면 이탈 시 즉시 지운다.
    val clientIdField = remember { TextFieldState() }
    val clientSecretField = remember { TextFieldState() }
    val signingPem = remember { TextFieldState() }
    val domainField = remember(fleet.domain) { TextFieldState(fleet.domain.orEmpty()) }
    var selectedRegion by remember(fleet.region) { mutableStateOf(fleet.region) }
    var invalid by remember { mutableStateOf(false) }
    var copiedNotice by remember { mutableStateOf<String?>(null) }
    val canEdit = !pending && actions.canEditFleetConfig()

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) {
                signingPem.clearText()
                clientIdField.clearText()
                clientSecretField.clearText()
                editing = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            signingPem.clearText()
            clientIdField.clearText()
            clientSecretField.clearText()
        }
    }

    ModalBottomSheet(
        onDismissRequest = { signingPem.clearText(); if (!pending) editing = false },
        containerColor = Carbon,
        scrimColor = Color.Black.copy(alpha = .7f),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Tesla Fleet API", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            StatusBadge(
                when {
                    fleet.configStatus == FleetConfigStatus.READY && fleet.authStatus == FleetAuthStatus.SIGNED_IN ->
                        "연결됨 · ${fleet.domain.orEmpty()}"
                    fleet.configStatus == FleetConfigStatus.READY -> "설정됨 · 로그인 필요"
                    fleet.configStatus == FleetConfigStatus.UNREADABLE -> "복원 오류 · 재설정 필요"
                    else -> "미설정"
                },
                color = when {
                    fleet.authStatus == FleetAuthStatus.SIGNED_IN -> AppSuccessColor
                    fleet.configStatus == FleetConfigStatus.UNREADABLE ||
                        fleet.authStatus == FleetAuthStatus.EXPIRED_NEEDS_LOGIN -> Coral
                    else -> CoolBlue
                },
            )
            Text(
                "중계 서버 없이 앱에서 Tesla Fleet API를 직접 호출합니다. 자격 증명은 기기 암호화 저장소에만 보관됩니다.",
                style = MaterialTheme.typography.bodySmall,
                color = SecondaryText,
            )
            Text("앱 공개키 지문: ${fleet.signingKeyLabel()}", style = MaterialTheme.typography.bodySmall, color = SecondaryText)
            if (!canEdit && !pending) {
                Text(
                    "음성 대기 종료 후 잠금 해제 상태에서 변경해 주세요.",
                    color = AppWarningColor,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Text("Client ID", style = MaterialTheme.typography.labelLarge, color = SecondaryText)
            BasicTextField(
                state = clientIdField,
                enabled = canEdit,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(CoolBlue),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .semantics { contentDescription = "Tesla Client ID" }
                    .border(
                        1.dp,
                        if (invalid) MaterialTheme.colorScheme.error else if (canEdit) CoolBlue else Hairline,
                        MaterialTheme.shapes.medium,
                    )
                    .padding(14.dp),
            )

            Text("Client Secret", style = MaterialTheme.typography.labelLarge, color = SecondaryText)
            BasicSecureTextField(
                state = clientSecretField,
                enabled = canEdit,
                textObfuscationMode = TextObfuscationMode.Hidden,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(CoolBlue),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .semantics { contentDescription = "Tesla Client Secret" }
                    .border(
                        1.dp,
                        if (invalid) MaterialTheme.colorScheme.error else if (canEdit) CoolBlue else Hairline,
                        MaterialTheme.shapes.medium,
                    )
                    .padding(14.dp),
            )

            Text("공개키 도메인 (예: user.github.io)", style = MaterialTheme.typography.labelLarge, color = SecondaryText)
            BasicTextField(
                state = domainField,
                enabled = canEdit,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(CoolBlue),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .semantics { contentDescription = "공개키 호스팅 도메인" }
                    .border(
                        1.dp,
                        if (invalid) MaterialTheme.colorScheme.error else if (canEdit) CoolBlue else Hairline,
                        MaterialTheme.shapes.medium,
                    )
                    .padding(14.dp),
            )

            Text("리전", style = MaterialTheme.typography.labelLarge, color = SecondaryText)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (region in TeslaFleetApi.Region.entries) {
                    FilterChip(
                        selected = selectedRegion == region,
                        onClick = { if (canEdit) selectedRegion = region },
                        enabled = canEdit,
                        modifier = Modifier.heightIn(min = 48.dp),
                        label = { Text(region.name) },
                    )
                }
            }

            if (invalid) {
                Text(
                    "Client ID, Client Secret, 도메인 형식을 확인해 주세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            copiedNotice?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = AppSuccessColor)
            }
            fleet.partnerRegistrationStatus?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = CoolBlue)
            }
            fleet.reason?.let {
                Text("최근 상태: $it", style = MaterialTheme.typography.bodySmall, color = AppWarningColor)
            }

            Button(
                onClick = {
                    val parsed = FleetConfig.parse(
                        clientId = clientIdField.text.toString(),
                        clientSecret = clientSecretField.text.toString(),
                        domain = domainField.text.toString(),
                        region = selectedRegion,
                    )
                    invalid = parsed == null
                    if (parsed != null && actions.saveFleetConfig(parsed)) {
                        clientIdField.clearText()
                        clientSecretField.clearText()
                    }
                },
                enabled = canEdit && clientIdField.text.isNotEmpty() &&
                    clientSecretField.text.isNotEmpty() && domainField.text.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(if (fleet.configStatus == FleetConfigStatus.READY) "OAuth 설정 변경" else "OAuth 설정 저장")
            }

            RelayDivider(start = 0, end = 0)

            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        copiedNotice = if (actions.copyFleetPublicKey()) {
                            "공개키 PEM을 복사했어요. /.well-known/appspecific/com.tesla.3p.public-key.pem에 올려 주세요."
                        } else {
                            "공개키 생성에 실패했어요."
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("공개키 복사") }

                OutlinedButton(
                    onClick = actions.registerFleetPartnerDomain,
                    enabled = fleet.configStatus == FleetConfigStatus.READY,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("도메인 등록") }

                OutlinedButton(
                    onClick = actions.startFleetLogin,
                    enabled = fleet.configStatus == FleetConfigStatus.READY,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Tesla 로그인") }

                OutlinedButton(
                    onClick = actions.openFleetVirtualKeyPair,
                    enabled = fleet.configStatus == FleetConfigStatus.READY,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("가상 키 등록") }
            }

            RelayDivider(start = 0, end = 0)
            Text("공용 서명 개인키 가져오기 (MCP 공유)", style = MaterialTheme.typography.titleMedium)
            Text("P-256 개인키 PEM을 붙여넣으세요. 적용 후 차량에 등록한 공개키와 지문을 대조하세요.",
                style = MaterialTheme.typography.bodySmall, color = SecondaryText)
            val keyEditable = canEdit && !state.diagnosticQueryRunning
            BasicSecureTextField(
                state = signingPem,
                enabled = keyEditable,
                textObfuscationMode = TextObfuscationMode.Hidden,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = PrimaryText),
                cursorBrush = SolidColor(CoolBlue),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    .semantics { contentDescription = "Fleet 서명 개인키 PEM" }
                    .border(1.dp, if (keyEditable) CoolBlue else Hairline, MaterialTheme.shapes.medium)
                    .padding(14.dp),
            )
            if (fleet.signingKeyFailed || signingPem.text.length > FleetSigningPem.MAX_SIZE) {
                Text("서명 키 확인 실패 · PEM 형식과 키를 확인해 주세요.",
                    style = MaterialTheme.typography.bodySmall, color = Coral)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = keyEditable && signingPem.text.length in 1..FleetSigningPem.MAX_SIZE,
                    onClick = {
                        val text = signingPem.text
                        val bytes = ByteArray(text.length) { i ->
                            val code = text[i].code
                            if (code <= 127) code.toByte() else 0
                        }
                        signingPem.clearText()
                        copiedNotice = null
                        actions.changeFleetSigningKey(bytes)
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (fleet.signingKeyPending) "키 적용 중" else "개인키 가져오기") }
                if (fleet.usingImportedKey) {
                    TextButton(
                        enabled = keyEditable,
                        onClick = {
                            signingPem.clearText()
                            copiedNotice = null
                            actions.changeFleetSigningKey(null)
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("기기 기본 키로 복원") }
                }
            }

            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (fleet.authStatus == FleetAuthStatus.SIGNED_IN) {
                    TextButton(
                        onClick = actions.logoutFleet,
                        enabled = canEdit,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("로그아웃", color = Coral) }
                }
                if (fleet.configStatus == FleetConfigStatus.READY ||
                    fleet.configStatus == FleetConfigStatus.UNREADABLE
                ) {
                    TextButton(
                        onClick = {
                            clientIdField.clearText()
                            clientSecretField.clearText()
                            actions.saveFleetConfig(null)
                        },
                        enabled = canEdit,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("설정 초기화", color = Coral) }
                }
                TextButton(
                    onClick = { signingPem.clearText(); editing = false },
                    enabled = !pending,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("닫기") }
            }
        }
    }
}
