package com.heytesla.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import com.heytesla.app.speech.SpeechProbeState
import com.heytesla.app.speech.SpeechProbeStatus
import com.heytesla.app.speech.SpeechRecognitionProbe
import com.heytesla.app.speech.SpeechSupportProbe
import com.heytesla.app.speech.SpeechTrialState
import com.heytesla.app.speech.SpeechTrialStatus
import com.heytesla.app.ui.AppActions
import com.heytesla.app.ui.HeyTeslaApp
import com.heytesla.app.vehicle.key.VehicleVinStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_SHOW_VOICE_RESULTS = "com.heytesla.app.action.SHOW_VOICE_RESULTS"
    }

    private val voiceResultsHomeRequest = MutableStateFlow(0L)
    internal val voiceResultsHomeRequests = voiceResultsHomeRequest.asStateFlow()
    private val runtime get() = (application as DiagnosticApp).runtime
    private val speechSupportState = MutableStateFlow(SpeechProbeState())
    private val speechSupport = speechSupportState.asStateFlow()
    private lateinit var speechSupportProbe: SpeechSupportProbe
    private val speechTrialState = MutableStateFlow(SpeechTrialState())
    private val speechTrial = speechTrialState.asStateFlow()
    private lateinit var speechRecognitionProbe: SpeechRecognitionProbe
    private var permissionRequestInFlight = false
    private var permissionReturnPending = false

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionRequestInFlight = false
        permissionReturnPending = !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        runtime.refresh()
        runtime.event("RUNTIME_PERMISSION_RESULT")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionRequestInFlight = savedInstanceState?.getBoolean("permissionRequestInFlight") ?: false
        permissionReturnPending = savedInstanceState?.getBoolean("permissionReturnPending") ?: false
        if (intent?.action == ACTION_SHOW_VOICE_RESULTS) voiceResultsHomeRequest.value += 1
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        speechSupportProbe = SpeechSupportProbe(applicationContext, speechSupportState) { runtime.event(it) }
        speechRecognitionProbe = SpeechRecognitionProbe(applicationContext, speechTrialState, runtime)
        setContent {
            val state by runtime.state.collectAsState()
            val support by speechSupport.collectAsState()
            val trial by speechTrial.collectAsState()
            val homeRequest by voiceResultsHomeRequests.collectAsState()
            val actions = androidx.compose.runtime.remember(state, support, trial) { createActions() }
            HeyTeslaApp(state, support, trial, actions, homeRequest)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_SHOW_VOICE_RESULTS) voiceResultsHomeRequest.value += 1
    }

    private fun createActions(): AppActions = AppActions(
        requestPermission = { permission ->
            permissionRequestInFlight = true
            permissionRequest.launch(if (permission == android.Manifest.permission.BLUETOOTH_CONNECT)
                arrayOf(permission, android.Manifest.permission.BLUETOOTH_SCAN) else arrayOf(permission))
        },
        openSystemSettings = { action ->
            if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) permissionReturnPending = true
            openIntent(
                Intent(action).apply {
                    if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                        data = "package:$packageName".toUri()
                    }
                },
            )
        },
        saveVehicleVin = { input ->
            if (vehicleVinChangeBlockedReason() == null) runtime.saveVehicleVin(input)
            else runtime.event("VEHICLE_VIN_CHANGE_BLOCKED")
        },
        vehicleVinChangeBlockedReason = ::vehicleVinChangeBlockedReason,
        setVehicleServiceEnabled = ::setVehicleServiceEnabled,
        vehicleServiceBlockedReason = ::vehicleServiceBlockedReason,
        setProductVoiceConsent = runtime::setProductVoiceConsent,
        setProductHaptics = runtime::setProductHaptics,
        canEditOpenAiKey = runtime::canEditOpenAiKey,
        updateOpenAiKey = runtime::updateOpenAiKey,
        canEditWakeWord = runtime::canEditWakeWord,
        wakeWordError = runtime::wakeWordError,
        saveWakeWord = runtime::saveWakeWord,
        canEditFleetConfig = runtime::canEditFleetConfig,
        saveFleetConfig = runtime::saveFleetConfig,
        copyFleetPublicKey = ::copyFleetPublicKey,
        changeFleetSigningKey = runtime::changeFleetSigningKey,
        startFleetLogin = ::startFleetLogin,
        logoutFleet = runtime::logoutFleet,
        registerFleetPartnerDomain = runtime::registerFleetPartnerDomain,
        openFleetVirtualKeyPair = ::openFleetVirtualKeyPair,
        queryFleetVehicleState = runtime::runDiagnosticVehicleQuery,
        refresh = runtime::refresh,
        startMicrophone = { if (cancelSupportForStart()) runtime.manualStart(this) },
        stopSession = {
            speechSupportProbe.cancel()
            speechRecognitionProbe.cancel()
            runtime.stop("USER_STOP")
        },
        querySupport = ::querySupport,
        cancelSupport = { speechSupportProbe.cancel() },
        startTrial = { mode ->
            val support = speechSupportState.value
            if (cancelSupportForStart()) {
                speechRecognitionProbe.start(
                    mode,
                    support.status == SpeechProbeStatus.COMPLETE && support.metadata?.koKrInstalled == true,
                )
            }
        },
        finishCapture = { speechRecognitionProbe.finishCapture() },
        cancelTrial = { speechRecognitionProbe.cancel() },
        leaveDiagnostics = ::leaveDiagnostics,
    )

    private fun copyFleetPublicKey(): Boolean {
        val pem = runtime.fleetPublicKeyPem() ?: return false
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("Tesla Fleet Public Key", pem))
        return true
    }

    private fun startFleetLogin() {
        val url = runtime.createFleetAuthUrl() ?: return
        openIntent(Intent(Intent.ACTION_VIEW, url.toUri()))
    }

    private fun openFleetVirtualKeyPair() {
        val url = runtime.fleetVirtualKeyPairUrl() ?: return
        openIntent(Intent(Intent.ACTION_VIEW, url.toUri()))
    }

    override fun onResume() {
        super.onResume()
        runtime.activityVisible = true
        runtime.refresh()
        val returningFromPermission = permissionRequestInFlight || permissionReturnPending
        permissionReturnPending = false
        if (!returningFromPermission) runtime.restoreServiceIfEnabled()
        runtime.event("UI_RESUMED")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("permissionRequestInFlight", permissionRequestInFlight)
        outState.putBoolean("permissionReturnPending", permissionReturnPending)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        runtime.activityVisible = false
        speechSupportProbe.cancel()
        speechRecognitionProbe.cancel()
        if (runtime.policy.current?.let { !it.diagnostic } == true) runtime.stop("MANUAL_UI_HIDDEN")
        runtime.event("UI_PAUSED")
        super.onPause()
    }

    override fun onDestroy() {
        runtime.activityVisible = false
        speechSupportProbe.cancel()
        speechRecognitionProbe.cancel()
        super.onDestroy()
    }

    private fun leaveDiagnostics() {
        speechSupportProbe.cancel()
        speechRecognitionProbe.cancel()
        if (runtime.policy.current?.let { !it.diagnostic } == true) runtime.stop("MANUAL_DIAGNOSTICS_HIDDEN")
    }

    private fun querySupport() {
        if (runtime.diagnosticCleanupUncertain) {
            speechSupportState.value = SpeechProbeState(
                status = SpeechProbeStatus.FAILED,
                reason = "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED",
            )
            return
        }
        if (runtime.state.value.vehicleVin.status == VehicleVinStatus.SAVING) {
            runtime.event("SPEECH_SUPPORT_VIN_SAVING_BLOCKED")
            return
        }
        runtime.refresh()
        val state = runtime.state.value
        if (speechSupportState.value.reason == "DESTROY_FAILED") return
        if (!runtime.activityVisible || state.serviceActive ||
            speechTrialState.value.active || state.speechDiagnosticActive ||
            runtime.policy.current != null || runtime.microphone != null
        ) {
            if (speechSupportState.value.status != SpeechProbeStatus.RUNNING) {
                speechSupportState.value = SpeechProbeState(
                    status = SpeechProbeStatus.FAILED,
                    reason = "DIAGNOSTIC_BUSY",
                )
            }
            runtime.event("SPEECH_SUPPORT_DIAGNOSTIC_BUSY")
            return
        }
        speechSupportProbe.query()
    }

    private fun setVehicleServiceEnabled(enabled: Boolean) {
        if (!enabled) {
            runtime.setVehicleServiceEnabled(false)
            return
        }
        speechSupportProbe.cancel()
        if (speechSupportState.value.reason == "DESTROY_FAILED") {
            runtime.event("SPEECH_SUPPORT_CLEANUP_BLOCKED")
            return
        }
        runtime.setVehicleServiceEnabled(true)
    }

    private fun vehicleServiceBlockedReason(): String? = when {
        speechSupportState.value.reason == "DESTROY_FAILED" ||
            speechSupportState.value.reason == "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED" ->
            "LOCAL_CLEANUP_FAILED_RESTART_REQUIRED"
        else -> runtime.vehicleServiceBlockedReason()
    }

    private fun cancelSupportForStart(): Boolean {
        if (runtime.diagnosticCleanupUncertain) return false
        speechSupportProbe.cancel()
        if (runtime.state.value.serviceActive) return false
        if (speechSupportState.value.reason != "DESTROY_FAILED") return true
        runtime.event("SPEECH_SUPPORT_CLEANUP_BLOCKED")
        return false
    }

    private fun vehicleVinChangeBlockedReason(): String? = when {
        speechSupportState.value.reason == "DESTROY_FAILED" -> "SPEECH_SUPPORT_CLEANUP_FAILED"
        speechSupportState.value.status == SpeechProbeStatus.RUNNING -> "SPEECH_SUPPORT_RUNNING"
        speechTrialState.value.responseCleanupFailed -> "SPEECH_TRIAL_CLEANUP_FAILED"
        speechTrialState.value.active || speechTrialState.value.status == SpeechTrialStatus.CLEANING ->
            "SPEECH_TRIAL_RUNNING"
        else -> runtime.vehicleVinChangeBlockedReason()
    }

    private fun openIntent(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            runtime.event("SETTINGS_SCREEN_UNAVAILABLE")
        }
    }
}
