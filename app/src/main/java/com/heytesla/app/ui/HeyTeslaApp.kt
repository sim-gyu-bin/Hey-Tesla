package com.heytesla.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.heytesla.app.DiagnosticState
import com.heytesla.app.speech.SpeechProbeState
import com.heytesla.app.speech.SpeechTrialState

private enum class Destination { HOME, SETTINGS, DIAGNOSTICS, DIAGNOSTIC_JOB }

@Composable
internal fun HeyTeslaApp(
    state: DiagnosticState,
    support: SpeechProbeState,
    trial: SpeechTrialState,
    actions: AppActions,
    voiceResultsHomeRequest: Long = 0L,
) {
    var destination by rememberSaveable { mutableStateOf(Destination.HOME) }
    var diagnosticJob by rememberSaveable { mutableStateOf<DiagnosticJob?>(null) }

    fun navigate(next: Destination) {
        if (destination == next) return
        if (destination == Destination.DIAGNOSTIC_JOB) actions.leaveDiagnostics()
        destination = next
    }

    LaunchedEffect(voiceResultsHomeRequest) {
        if (voiceResultsHomeRequest > 0L) navigate(Destination.HOME)
    }

    fun back() = navigate(
        when (destination) {
            Destination.DIAGNOSTICS -> Destination.SETTINGS
            Destination.DIAGNOSTIC_JOB -> Destination.DIAGNOSTICS
            else -> Destination.HOME
        },
    )

    BackHandler(enabled = destination != Destination.HOME) { back() }

    HeyTeslaTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            AppFrame {
                if (destination != Destination.HOME) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 58.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { back() },
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(start = 0.dp, end = 12.dp),
                        ) {
                            Text("뒤로", color = SecondaryText)
                        }
                        Text(
                            text = when (destination) {
                                Destination.HOME, Destination.SETTINGS -> "설정"
                                Destination.DIAGNOSTICS -> "개발자 진단"
                                Destination.DIAGNOSTIC_JOB -> requireNotNull(diagnosticJob).title
                            },
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.weight(1f).semantics { heading() },
                        )
                        if (destination != Destination.SETTINGS) {
                            TextButton(
                                onClick = { navigate(Destination.HOME) },
                                modifier = Modifier.heightIn(min = 48.dp),
                                contentPadding = PaddingValues(start = 12.dp, end = 0.dp),
                            ) {
                                Text("홈", color = SecondaryText)
                            }
                        }
                    }
                }
                if (destination != Destination.HOME && productCleanupUncertain(state)) {
                    Text(
                        "자원 정리 불명 · 새 작업 차단 · 앱 프로세스 재시작 필요",
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
                Box(Modifier.weight(1f)) {
                    when (destination) {
                        Destination.HOME -> HomeScreen(
                            state = state,
                            trial = trial,
                            onOpenSettings = { navigate(Destination.SETTINGS) },
                            onOpenDiagnostics = { navigate(Destination.DIAGNOSTICS) },
                            onStopSession = actions.stopSession,
                            onSetServiceEnabled = actions.setVehicleServiceEnabled,
                            serviceBlockedReason = actions.vehicleServiceBlockedReason(),
                        )
                        Destination.SETTINGS -> SettingsScreen(
                            state = state,
                            actions = actions,
                            onOpenDiagnostics = { navigate(Destination.DIAGNOSTICS) },
                        )
                        Destination.DIAGNOSTICS, Destination.DIAGNOSTIC_JOB -> DiagnosticsScreen(
                            state,
                            support,
                            trial,
                            actions,
                            job = diagnosticJob.takeIf { destination == Destination.DIAGNOSTIC_JOB },
                            onOpenJob = {
                                diagnosticJob = it
                                navigate(Destination.DIAGNOSTIC_JOB)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppFrame(content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        val gutter = if (maxWidth < 340.dp) 16.dp else 20.dp
        Column(Modifier.widthIn(max = 600.dp).fillMaxSize().padding(horizontal = gutter), content = content)
    }
}
