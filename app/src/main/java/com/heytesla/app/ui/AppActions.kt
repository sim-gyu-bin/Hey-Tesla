package com.heytesla.app.ui

import com.heytesla.app.speech.SpeechTrialMode

/** UI events only; the Activity and runtime retain ownership of side effects. */
internal class AppActions(
    val requestPermission: (String) -> Unit,
    val openSystemSettings: (String) -> Unit,
    val saveVehicleVin: (String) -> Unit,
    val vehicleVinChangeBlockedReason: () -> String?,
    val setVehicleServiceEnabled: (Boolean) -> Unit,
    val vehicleServiceBlockedReason: () -> String?,
    val setProductVoiceConsent: (Boolean) -> Unit,
    val setProductHaptics: (Boolean) -> Unit,
    val canEditGeminiKey: () -> Boolean,
    val updateGeminiKey: (com.heytesla.app.speech.product.GeminiKey?) -> Boolean,
    val canEditWakeWord: () -> Boolean,
    val wakeWordError: (String) -> String?,
    val saveWakeWord: (String) -> Boolean,
    val refresh: () -> Unit,
    val startMicrophone: () -> Unit,
    val stopSession: () -> Unit,
    val querySupport: () -> Unit,
    val cancelSupport: () -> Unit,
    val startTrial: (SpeechTrialMode) -> Unit,
    val finishCapture: () -> Unit,
    val cancelTrial: () -> Unit,
    val leaveDiagnostics: () -> Unit,
)
