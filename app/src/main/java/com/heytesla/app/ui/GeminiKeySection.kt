package com.heytesla.app.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import com.heytesla.app.DiagnosticState
import com.heytesla.app.speech.product.GeminiKey
import com.heytesla.app.speech.product.VoiceKeyStatus

@Composable
internal fun GeminiKeySection(state: DiagnosticState, actions: AppActions) {
    VoiceKeySection(
        "Gemini 음성 인식 (연속 스트리밍)", "Gemini", state.geminiKeyStatus, state.geminiKeyWriteFailed,
        actions.canEditGeminiKey, { GeminiKey.parse(it) }, actions.updateGeminiKey,
        "Google AI Studio 키 형식과 앞뒤 공백을 확인해 주세요.",
        "등록 시 폰 키 근접부터 주변 대화와 호출어를 포함해 최대 10분간 Google에 연속 전송합니다. 요금이 발생할 수 있어요. 연결 실패 시 기기에서 인식합니다.",
        saveLabel = "연속 전송에 동의하고 저장",
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <K : Any> VoiceKeySection(
    title: String, provider: String, status: VoiceKeyStatus, writeFailed: Boolean,
    editable: () -> Boolean, parse: (String) -> K?, submit: (K?) -> Boolean,
    formatError: String, notice: String, saveLabel: String? = null,
) {
    val pending = status == VoiceKeyStatus.CHECKING || status == VoiceKeyStatus.SAVING
    val registered = status == VoiceKeyStatus.REGISTERED
    var editing by remember { mutableStateOf(false) }
    AppRow(title, when (status) {
        VoiceKeyStatus.CHECKING -> "설정 확인 중"
        VoiceKeyStatus.SAVING -> "저장 중"
        VoiceKeyStatus.REGISTERED -> "등록됨"
        VoiceKeyStatus.ABSENT -> "미등록"
        VoiceKeyStatus.UNREADABLE -> "키 확인 필요"
    }, AppSymbol.ASSISTANT, enabled = !pending,
        subtitleColor = if (status == VoiceKeyStatus.UNREADABLE) Coral else SecondaryText,
        onClick = { editing = true })
    if (!editing) {
        if (writeFailed) {
            Text("키 변경 실패 · 등록 상태를 확인해 주세요.", Modifier.padding(horizontal = 14.dp), color = AppWarningColor)
        }
        return
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // rememberTextFieldState는 저장 가능한 상태다. 이 입력만은 회전·복원·재진입에 남기지 않는다.
    val field = remember { TextFieldState() }
    var deleting by remember { mutableStateOf(false) }
    var invalid by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    val canEdit = !pending && editable()
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) {
                field.clearText(); editing = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); field.clearText() }
    }
    LaunchedEffect(status, writeFailed, submitted) {
        if (submitted && !pending && !writeFailed) editing = false
    }
    ModalBottomSheet(
        onDismissRequest = { if (!pending) editing = false },
        containerColor = Carbon,
        scrimColor = Color.Black.copy(alpha = .7f),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("$provider API 키", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            StatusBadge(
                when (status) {
                    VoiceKeyStatus.REGISTERED -> "키 저장됨"
                    VoiceKeyStatus.ABSENT -> "미등록"
                    VoiceKeyStatus.UNREADABLE -> "키 복원 오류 · 재등록 필요"
                    VoiceKeyStatus.SAVING -> "암호화 저장 중"
                    VoiceKeyStatus.CHECKING -> "설정 확인 중"
                },
                color = when (status) {
                    VoiceKeyStatus.REGISTERED -> AppSuccessColor
                    VoiceKeyStatus.UNREADABLE -> Coral
                    else -> CoolBlue
                },
            )
            if (!canEdit && !pending) {
                Text("음성 대기 종료 후 잠금 해제 상태에서 변경해 주세요.", color = AppWarningColor, style = MaterialTheme.typography.bodySmall)
            }
            if (deleting) {
                Text("이 기기에 저장된 키만 삭제합니다. 발급된 키 자체는 해지되지 않아요.",
                    color = AppWarningColor, style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(if (registered) "새 API 키" else "$provider API 키", style = MaterialTheme.typography.labelLarge, color = SecondaryText)
                BasicSecureTextField(
                    state = field,
                    enabled = canEdit,
                    textObfuscationMode = TextObfuscationMode.Hidden,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(CoolBlue),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .semantics { contentDescription = "$provider API 키" }
                        .border(1.dp, if (invalid) MaterialTheme.colorScheme.error else if (canEdit) CoolBlue else Hairline, MaterialTheme.shapes.medium)
                        .padding(14.dp),
                )
                Text(
                    if (invalid) formatError
                    else "기기 내부 암호화 저장소에만 보관됩니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (invalid) MaterialTheme.colorScheme.error else SecondaryText,
                )
                Text(
                    notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = SecondaryText,
                )
            }
            if (writeFailed) {
                Text("변경하지 못했어요. 등록 상태를 확인해 주세요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            RelayDivider(start = 0, end = 0)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (!deleting && (registered || status == VoiceKeyStatus.UNREADABLE)) {
                    TextButton(onClick = { field.clearText(); deleting = true }, enabled = canEdit,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("키 삭제", color = Coral) }
                } else {
                    TextButton(onClick = { if (deleting) deleting = false else editing = false }, enabled = !pending,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(if (deleting) "뒤로" else "취소") }
                }
                if (!deleting && (registered || status == VoiceKeyStatus.UNREADABLE)) {
                    TextButton(onClick = { editing = false }, enabled = !pending,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("취소") }
                }
            }
            Button(
                onClick = {
                    val key = if (deleting) null else parse(field.text.toString())
                    invalid = !deleting && key == null
                    if (!invalid && submit(key)) {
                        field.clearText(); submitted = true
                    }
                },
                enabled = canEdit && (deleting || field.text.isNotEmpty()),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(when {
                    pending -> "저장 중"
                    deleting -> "이 기기에서 키 삭제"
                    saveLabel != null -> saveLabel
                    registered -> "API 키 변경"
                    else -> "API 키 암호화 저장"
                })
            }
        }
    }
}
