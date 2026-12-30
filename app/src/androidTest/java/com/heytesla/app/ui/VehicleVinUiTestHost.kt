package com.heytesla.app.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import com.heytesla.app.DiagnosticApp
import com.heytesla.app.DiagnosticRuntime
import com.heytesla.app.DiagnosticState
import com.heytesla.app.MainActivity
import com.heytesla.app.ServiceActivationPreference
import com.heytesla.app.speech.SpeechProbeState
import com.heytesla.app.speech.SpeechSupportProbe
import com.heytesla.app.speech.SpeechTrialState
import com.heytesla.app.vehicle.key.VehicleVinStatus
import com.heytesla.app.vehicle.key.VehicleVinStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/** instrumentation 안에서만 사용하는 저장소·키 alias. production VIN/키/설정은 쓰지 않는다. */
internal class VehicleVinUiTestHost(
    private val initiallyEnabledService: Boolean = false,
    isolatedVinStore: Boolean = false,
    private val fontScale: Float? = null,
) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as DiagnosticApp
    private val markerName = "vehicle_vin_ui_test_${UUID.randomUUID()}"
    val servicePreferenceName = "${markerName}_activation"
    private val vinFixtureName = if (initiallyEnabledService || isolatedVinStore) markerName else "ui-regression"
    val vinFile = File(app.noBackupFilesDir, "vehicle-vin-tests/$vinFixtureName.enc")
    val store = VehicleVinStore(
        app,
        vinFile,
        if (initiallyEnabledService || isolatedVinStore) "heytesla.vin.test.$markerName.v1"
        else "heytesla.vin.test.ui-regression.v1",
    )
    lateinit var runtime: DiagnosticRuntime
        private set
    lateinit var activity: MainActivity
        private set
    var startCount = 0
        private set
    var consentChangeCount = 0
        private set
    var foreignBlocked: String? = null
    private val revision = MutableStateFlow(0)
    val state = MutableStateFlow(DiagnosticState())
    private val supportState = MutableStateFlow(SpeechProbeState())
    private val supportProbe = SpeechSupportProbe(app, supportState) { event ->
        android.util.Log.i("VehicleVinUiTestHost", event)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var contentReady = false
    var diagnosticsExitCount = 0
        private set

    fun launch(): MainActivity {
        activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        instrumentation.runOnMainSync {
            if (initiallyEnabledService) {
                check(ServiceActivationPreference(app, servicePreferenceName).setEnabled(true))
            }
            runtime = DiagnosticRuntime(app, store, markerName)
            runtime.activityVisible = true
            scope.launch {
                runtime.state.collect { snapshot ->
                    state.value = snapshot.copy(notificationListenerGranted = true, bluetoothPermission = true)
                }
            }
            installContent()
        }
        await {
            contentReady &&
                runtime.state.value.vehicleVin.status != VehicleVinStatus.LOADING &&
                !runtime.state.value.productVoiceResultsLoading &&
                state.value.vehicleVin == runtime.state.value.vehicleVin
        }
        instrumentation.waitForIdleSync()
        return activity
    }

    fun invalidate() { revision.value += 1 }

    private fun createActions(): AppActions = AppActions(
        requestPermission = { forbidden() },
        openSystemSettings = { forbidden() },
        saveVehicleVin = runtime::saveVehicleVin,
        vehicleVinChangeBlockedReason = {
            foreignBlocked ?: if (state.value.serviceActive) "VIN_CHANGE_BLOCKED_ACTIVE_WORK"
            else runtime.vehicleVinChangeBlockedReason()
        },
        setVehicleServiceEnabled = { enabled ->
            if (enabled) { startCount++; forbidden() }
            else runtime.setVehicleServiceEnabled(false)
        },
        vehicleServiceBlockedReason = { foreignBlocked ?: runtime.vehicleServiceBlockedReason() },
        setProductVoiceConsent = { consent ->
            consentChangeCount++
            runtime.setProductVoiceConsent(consent)
        },
        setProductHaptics = runtime::setProductHaptics,
        canEditOpenAiKey = runtime::canEditOpenAiKey,
        updateOpenAiKey = runtime::updateOpenAiKey,
        canEditWakeWord = runtime::canEditWakeWord,
        wakeWordError = runtime::wakeWordError,
        saveWakeWord = runtime::saveWakeWord,
        canEditFleetConfig = runtime::canEditFleetConfig,
        saveFleetConfig = runtime::saveFleetConfig,
        copyFleetPublicKey = { false },
        changeFleetSigningKey = runtime::changeFleetSigningKey,
        startFleetLogin = { forbidden() },
        logoutFleet = { forbidden() },
        registerFleetPartnerDomain = { forbidden() },
        openFleetVirtualKeyPair = { forbidden() },
        queryFleetVehicleState = { forbidden() },
        refresh = { invalidate() },
        startMicrophone = { forbidden() },
        stopSession = { forbidden() },
        querySupport = supportProbe::query,
        cancelSupport = { supportProbe.cancel() },
        startTrial = { forbidden() },
        finishCapture = { forbidden() },
        cancelTrial = { forbidden() },
        leaveDiagnostics = {
            diagnosticsExitCount++
            supportProbe.cancel()
        },
    )

    fun installContent() {
        contentReady = false
        activity.setContent {
            val snapshot by state.collectAsState()
            val support by supportState.collectAsState()
            val marker by revision.collectAsState()
            val homeRequest by activity.voiceResultsHomeRequests.collectAsState()
            val actions = androidx.compose.runtime.remember(snapshot, marker) { createActions() }
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale ?: density.fontScale)) {
                HeyTeslaApp(snapshot, support, SpeechTrialState(), actions, homeRequest)
            }
            SideEffect { contentReady = true }
        }
    }

    fun seedRegisteredVin() {
        instrumentation.runOnMainSync { runtime.saveVehicleVin("00000000000000000") }
        await {
            runtime.state.value.vehicleVin.status == VehicleVinStatus.READY &&
                state.value.vehicleVin == runtime.state.value.vehicleVin
        }
    }

    fun await(predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var complete = false
            instrumentation.runOnMainSync { complete = predicate() }
            if (complete) return
            SystemClock.sleep(25)
        }
        throw AssertionError("격리 VIN consumer 상태 전이를 확인할 수 없습니다")
    }

    fun close() {
        instrumentation.runOnMainSync {
            if (!::runtime.isInitialized || !::activity.isInitialized) return@runOnMainSync
            runtime.activityVisible = false
            supportProbe.cancel()
            scope.cancel()
            activity.finish()
        }
    }

    private fun forbidden(): Nothing =
        throw AssertionError("VIN consumer 시험에서 실제 권한·네트워크·오디오 작업을 호출할 수 없습니다")
}
