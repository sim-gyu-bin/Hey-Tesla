package com.heytesla.app.ui

import com.heytesla.app.fleet.FleetConfig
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
    val canEditOpenAiKey: () -> Boolean,
    val updateOpenAiKey: (com.heytesla.app.speech.product.OpenAiKey?) -> Boolean,
    val canEditWakeWord: () -> Boolean,
    val wakeWordError: (String) -> String?,
    val saveWakeWord: (String) -> Boolean,
    val canEditFleetConfig: () -> Boolean,
    val saveFleetConfig: (FleetConfig?) -> Boolean,
    val copyFleetPublicKey: () -> Boolean,
    val changeFleetSigningKey: (ByteArray?) -> Unit,
    val startFleetLogin: () -> Unit,
    val logoutFleet: () -> Unit,
    val registerFleetPartnerDomain: () -> Unit,
    val openFleetVirtualKeyPair: () -> Unit,
    val queryFleetVehicleState: () -> Unit,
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
