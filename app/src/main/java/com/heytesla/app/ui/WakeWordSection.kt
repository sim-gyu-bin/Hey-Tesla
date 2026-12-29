package com.heytesla.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.heytesla.app.DiagnosticState
import com.heytesla.app.speech.SpeechCommandPhrases
import com.heytesla.app.speech.WakeWordValidator
import com.heytesla.app.speech.product.WakeWordState

@Composable
internal fun WakeWordSection(state: DiagnosticState, actions: AppActions) {
    val current = state.wakeWord
    val confirmed = current.phrases
    var editing by remember { mutableStateOf(false) }
    AppRow("호출어", confirmed?.let {
        if (it.displayWakeWord.isEmpty()) "없음 (기본) · ${it.displayCommand}" else it.displaySentence
    }
        ?: if (current.pending) "설정 확인 중" else "호출어 설정 확인 필요",
        AppSymbol.ASSISTANT, enabled = !current.pending,
        subtitleColor = if (current.wakeWordPreferenceFailed) MaterialTheme.colorScheme.error else SecondaryText,
        onClick = { if (actions.canEditWakeWord()) editing = true })
    if (!editing && current.saveError != null) {
        Text(current.saveError, Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.error)
    }
    if (editing) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) editing = false
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
        WakeWordSheet(current, state.bleDetectionEnabled || state.bleFieldBusy(), actions) { editing = false }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WakeWordSheet(current: WakeWordState, serviceOn: Boolean, actions: AppActions, dismiss: () -> Unit) {
    val default = SpeechCommandPhrases.displayWakeWord
    var draft by remember { mutableStateOf(current.phrases?.displayWakeWord ?: default) }
    var submitted by remember { mutableStateOf<WakeWordState?>(null) }
    val error = remember(draft, current) { actions.wakeWordError(draft) }
    val normalized = remember(draft) { WakeWordValidator.normalize(draft) }
    val saving = current.pending || submitted === current
    val completed = submitted != null && !saving
    val blockHide by rememberUpdatedState(saving)
    LaunchedEffect(completed) {
        if (completed && current.saveError == null) dismiss()
    }
    ModalBottomSheet(
        onDismissRequest = { if (!saving) dismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || !blockHide }),
        containerColor = Carbon,
        scrimColor = Color.Black.copy(alpha = .7f),
    ) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("호출어 변경", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            OutlinedTextField(
                value = draft, onValueChange = { draft = it; submitted = null },
                modifier = Modifier.fillMaxWidth(), enabled = !saving, label = { Text("한글 호출어") },
                isError = error != null, maxLines = 2,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = CoolBlue,
                    focusedLabelColor = CoolBlue, cursorColor = CoolBlue, unfocusedBorderColor = Hairline),
                supportingText = { Text(error ?: "비우면 호출어 없음 · 한글 4~12음절") },
            )
            Text("전체 명령 문장", style = MaterialTheme.typography.bodySmall, color = SecondaryText)
            Text(SpeechCommandPhrases.copy(displayWakeWord = normalized).displaySentence,
                style = MaterialTheme.typography.titleMedium)
            if (normalized.isEmpty()) Text("음성 대기 중에는 이 문장만으로 명령 후보가 됩니다. 타인이나 재생음도 인식될 수 있어요.",
                color = AppWarningColor, style = MaterialTheme.typography.bodyMedium)
            if (serviceOn) Text("진행 중인 회차는 기존 호출어를 유지하며 다음 회차부터 적용돼요.",
                color = SecondaryText, style = MaterialTheme.typography.bodyMedium)
            if (current.phrases == null) Text("호출어를 저장하기 전에는 음성 명령을 사용할 수 없어요.", color = AppWarningColor)
            if (completed && current.saveError != null) {
                Text(current.saveError, color = MaterialTheme.colorScheme.error)
                current.phrases?.let { Text("기존 명령 문장 ‘${it.displaySentence}’을 유지합니다.") }
            }
            RelayDivider(start = 0, end = 0)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { draft = default; submitted = null }, enabled = !saving,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("기본값 복원", color = CoolBlue) }
                TextButton(onClick = dismiss, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text("취소") }
            }
            Button(onClick = { if (actions.saveWakeWord(draft)) submitted = current },
                enabled = !saving && error == null && normalized != current.phrases?.displayWakeWord,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (saving) "저장 중" else "저장")
            }
        }
    }
}
