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
import com.heytesla.app.speech.product.OpenAiKey
import com.heytesla.app.speech.product.OpenAiKeyStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OpenAiKeySection(state: DiagnosticState, actions: AppActions) {
    val status = state.openAiKeyStatus
    val pending = status == OpenAiKeyStatus.CHECKING || status == OpenAiKeyStatus.SAVING
    val registered = status == OpenAiKeyStatus.REGISTERED
    var editing by remember { mutableStateOf(false) }
    AppRow("OpenAI 음성 인식", when (status) {
        OpenAiKeyStatus.CHECKING -> "설정 확인 중"
        OpenAiKeyStatus.SAVING -> "저장 중"
        OpenAiKeyStatus.REGISTERED -> "등록됨 · 온라인 우선"
        OpenAiKeyStatus.ABSENT -> "미등록 · 로컬 모델 사용"
        OpenAiKeyStatus.UNREADABLE -> "키 확인 필요 · 로컬 모델 사용"
    }, AppSymbol.ASSISTANT, enabled = !pending,
        subtitleColor = if (status == OpenAiKeyStatus.UNREADABLE) Coral else SecondaryText,
        onClick = { editing = true })
    if (!editing) {
        if (state.openAiKeyWriteFailed) {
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
    val canEdit = !pending && actions.canEditOpenAiKey()
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) {
                field.clearText(); editing = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); field.clearText() }
    }
    LaunchedEffect(status, state.openAiKeyWriteFailed, submitted) {
        if (submitted && !pending && !state.openAiKeyWriteFailed) editing = false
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
            Text("OpenAI API 키", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            StatusBadge(
                when (status) {
                    OpenAiKeyStatus.REGISTERED -> "키 저장됨 · 온라인 우선"
                    OpenAiKeyStatus.ABSENT -> "미등록 · 로컬 전용"
                    OpenAiKeyStatus.UNREADABLE -> "키 복원 오류 · 재등록 필요"
                    OpenAiKeyStatus.SAVING -> "암호화 저장 중"
                    OpenAiKeyStatus.CHECKING -> "설정 확인 중"
                },
                color = when (status) {
                    OpenAiKeyStatus.REGISTERED -> AppSuccessColor
                    OpenAiKeyStatus.UNREADABLE -> Coral
                    else -> CoolBlue
                },
            )
            if (!canEdit && !pending) {
                Text("음성 대기 종료 후 잠금 해제 상태에서 변경해 주세요.", color = AppWarningColor, style = MaterialTheme.typography.bodySmall)
            }
            if (deleting) {
                Text("이 기기에 저장된 키만 삭제합니다. OpenAI 콘솔의 키 자체는 해지되지 않아요.",
                    color = AppWarningColor, style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(if (registered) "새 API 키" else "OpenAI API 키", style = MaterialTheme.typography.labelLarge, color = SecondaryText)
                BasicSecureTextField(
                    state = field,
                    enabled = canEdit,
                    textObfuscationMode = TextObfuscationMode.Hidden,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(CoolBlue),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .semantics { contentDescription = "OpenAI API 키" }
                        .border(1.dp, if (invalid) MaterialTheme.colorScheme.error else if (canEdit) CoolBlue else Hairline, MaterialTheme.shapes.medium)
                        .padding(14.dp),
                )
                Text(
                    if (invalid) "sk-로 시작하는 키 형식과 앞뒤 공백을 확인해 주세요."
                    else "기기 내부 암호화 저장소에만 보관됩니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (invalid) MaterialTheme.colorScheme.error else SecondaryText,
                )
                Text(
                    "온라인일 때 짧은 발화를 OpenAI(gpt-live-transcribe)로 전송하며 API 요금이 발생할 수 있어요. 음영 지역이거나 키가 없으면 로컬 모델로 전환됩니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = SecondaryText,
                )
            }
            if (state.openAiKeyWriteFailed) {
                Text("변경하지 못했어요. 등록 상태를 확인해 주세요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            RelayDivider(start = 0, end = 0)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (!deleting && (registered || status == OpenAiKeyStatus.UNREADABLE)) {
                    TextButton(onClick = { field.clearText(); deleting = true }, enabled = canEdit,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("키 삭제", color = Coral) }
                } else {
                    TextButton(onClick = { if (deleting) deleting = false else editing = false }, enabled = !pending,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(if (deleting) "뒤로" else "취소") }
                }
                if (!deleting && (registered || status == OpenAiKeyStatus.UNREADABLE)) {
                    TextButton(onClick = { editing = false }, enabled = !pending,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("취소") }
                }
            }
            Button(
                onClick = {
                    val key = if (deleting) null else OpenAiKey.parse(field.text.toString())
                    invalid = !deleting && key == null
                    if (!invalid && actions.updateOpenAiKey(key)) {
                        field.clearText(); submitted = true
                    }
                },
                enabled = canEdit && (deleting || field.text.isNotEmpty()),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(when {
                    pending -> "저장 중"
                    deleting -> "이 기기에서 키 삭제"
                    registered -> "API 키 변경"
                    else -> "API 키 암호화 저장"
                })
            }
        }
    }
}
